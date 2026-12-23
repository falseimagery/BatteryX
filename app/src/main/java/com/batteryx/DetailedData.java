package com.batteryx;

import android.os.SystemClock;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Aggregated history series and summary telemetry backing the dashboard's graphs and collapsible cards.
 * Cached off-thread by {@link Db#REVISION} and 60-second time buckets so 2-second live UI refreshes incur zero
 * redundant SQLite queries.
 */
final class DetailedData {
    private static final long HOUR_MS = 3_600_000L;
    private static final long DAY_MS = 86_400_000L;
    private static final long TEMP_CACHE_MS = 60_000L;
    private static final long CURVE_LIVE_CACHE_MS = 30_000L;
    private static final int MAX_CHART_POINTS = 96;
    private static final int RECENT_CHARGES_LIMIT = 5;

    static final class DailyBar {
        String label;
        double sotHours;
        double drainPctPerHour = Double.NaN;
    }

    static final class HealthPoint {
        long ts;
        String dateLabel;
        double healthPct;
        double capacityMah;
        int startLevel;
        int endLevel;
        boolean outlier;
    }

    static final class TempBucket {
        String label;
        double minC = Double.NaN;
        double avgC = Double.NaN;
        double maxC = Double.NaN;
    }

    // Overview series
    List<Db.EventPoint> level24H = Collections.emptyList();
    List<DailyBar> daily14D = Collections.emptyList();

    // Health series
    List<HealthPoint> healthPoints = Collections.emptyList();

    // Charges series + 30d summary
    List<Db.Charge> recentCharges = Collections.emptyList();
    /** All recorded charges newest-first (with live charge prepended if active), for Charge History Browser. */
    List<Db.Charge> allCharges = Collections.emptyList();
    long selectedChargeStart = -1;
    long liveChargeStart = -1;
    boolean selectedChargeLive;
    List<Db.ChargeSample> selectedCurve = Collections.emptyList();
    /** Temperature rise (°C) in the selected charge: hottest reading minus the first, or NaN if unavailable. */
    double selectedTempRiseC = Double.NaN;
    int charges30dCount;
    double charges30dCycles;
    long charges30dAvg0To100Ms = -1;
    double charges30dAvgTempC = Double.NaN;
    /** Hottest single reading during any of those charges. */
    double charges30dPeakTempC = Double.NaN;
    int charges30dFullCount;

    // Thermal series + 7d/30d stats
    List<Db.TempSample> temp24H = Collections.emptyList();
    List<TempBucket> temp7D = Collections.emptyList();
    List<TempBucket> temp30D = Collections.emptyList();
    long[] zoneMs7d = new long[4]; // <30, 30-35, 35-40, >=40
    long zoneTotalMs7d;
    long over40Ms30d;
    long over43Ms30d;
    long totalTempMs30d;
    // Time-weighted over the last 7 days
    double avgChargeTempC = Double.NaN;
    double maxChargeTempC = Double.NaN;
    double avgOnTempC = Double.NaN;
    double maxOnTempC = Double.NaN;
    double avgOffTempC = Double.NaN;
    double minOffTempC = Double.NaN;
    long todaySpanMs;

    // Live extras
    double liveChargeCounterMah = -1;
    String sensorCalibration = "";
    long nowWall;
    /** The charge after 100% as learned so far, for the charge still running. */
    private Reserve reserve = new Reserve();

    private static final class BaseCache {
        final int rev;
        final long key;
        final long builtAt;
        final DetailedData data;

        BaseCache(int rev, long key, long builtAt, DetailedData data) {
            this.rev = rev;
            this.key = key;
            this.builtAt = builtAt;
            this.data = data;
        }
    }

    private static final class CurveCache {
        final long chargeStart;
        final long builtAt;
        final boolean live;
        final List<Db.ChargeSample> samples;
        final double rawTempRiseC;
        final double firstTempC;
        final double maxTempC;

        CurveCache(long chargeStart, long builtAt, boolean live, List<Db.ChargeSample> samples,
                   double rawTempRiseC, double firstTempC, double maxTempC) {
            this.chargeStart = chargeStart;
            this.builtAt = builtAt;
            this.live = live;
            this.samples = samples;
            this.rawTempRiseC = rawTempRiseC;
            this.firstTempC = firstTempC;
            this.maxTempC = maxTempC;
        }
    }

    private static BaseCache baseCache;
    private static CurveCache curveCache;
    private static CurveCache liveCurveCache;
    private static List<DailyBar> lastDailyBars;

    // Closed-segment 14-day totals so rate & live open segments merge cleanly without invalidating SQLite cache.
    private long[] dayStarts;
    private String[] dayLabels;
    private long[] dayOnMs;
    private long[] dayMeasuredMs;
    private double[] dayOnMah;
    private double[] dayOnPct;
    private long[] dayAt100Ms;

    static synchronized void reset() {
        baseCache = null;
        curveCache = null;
        liveCurveCache = null;
        lastDailyBars = null;
    }

    static DetailedData compute(Engine engine, Snapshot snap, long requestedChargeStart) {
        Settings st = engine.settings;

        long now = 0;
        long todayStart = 0;
        DetailedData base = null;
        boolean activeCharge = false;
        long activeStart = 0;
        Db.Charge liveCharge = null;
        boolean liveSegOn = false;
        long liveSegDur = 0;
        long liveSegMs = 0;
        double liveSegMah = 0;
        double liveSegPct = 0;
        long liveSegAt100 = 0;

        // Capture live engine state and DB aggregates against the same Db.REVISION (mirroring Stats.compute)
        // so a segment or charge closing mid-read is neither double-counted nor dropped.
        for (int attempt = 0; attempt < 3; attempt++) {
            int rev;
            synchronized (engine) {
                rev = Db.REVISION.get();
                now = System.currentTimeMillis();
                todayStart = startOfDay(now);
                long nowElapsed = SystemClock.elapsedRealtime();
                activeCharge = engine.chargeActive;
                activeStart = engine.chStartWall;
                liveCharge = null;
                if (activeCharge && activeStart > 0) {
                    liveCharge = buildLiveCharge(engine, now, nowElapsed);
                }
                liveSegOn = false;
                liveSegDur = 0;
                liveSegMs = 0;
                liveSegMah = 0;
                liveSegPct = 0;
                liveSegAt100 = 0;
                if (engine.segOpen && engine.segScreenOn) {
                    liveSegOn = true;
                    liveSegDur = Math.max(0, nowElapsed - engine.segStartElapsed);
                    liveSegMs = engine.segMs;
                    liveSegMah = engine.segMas / 3600.0;
                    liveSegPct = Math.max(0, -engine.segPct - engine.segAt100Pct);
                    liveSegAt100 = engine.segAt100 ? liveSegDur : engine.segAt100DurMs;
                }
            }
            long key = ((long) st.minChargePct() << 48)
                    ^ ((long) st.healthWindowDays() << 38)
                    ^ ((long) st.sotWindowDays() << 28)
                    ^ ((long) snap.designMah << 8)
                    ^ ((long) snap.cellScale << 5)
                    ^ ((long) snap.healthSource << 2)
                    ^ (snap.healthUsedPartial ? 2L : 0L)
                    ^ (snap.dualCell ? 1L : 0L)
                    ^ (todayStart * 17L);
            base = getOrBuildBase(engine.db, st, snap, now, todayStart, rev, key);
            if (Db.REVISION.get() == rev) {
                break;
            }
        }

        DetailedData out = base.shallowCopy();
        if (liveCharge != null) {
            base.reserve.apply(liveCharge);
        }
        out.nowWall = now;
        out.liveChargeCounterMah = engine.chargeCounterMah();
        out.sensorCalibration = engine.currentCalibration();

        // Recompute daily 14D bars cheaply from cached raw arrays + live open segment + current perPctMah/method
        if (base.dayOnMs != null && base.dayOnMs.length > 0) {
            int nDays = base.dayOnMs.length;
            int sotMethod = st.sotMethod();
            long liveTodayDur = 0;
            long liveYestDur = 0;
            if (liveSegOn && liveSegDur > 0) {
                liveTodayDur = Math.min(liveSegDur, Math.max(0L, now - todayStart));
                long rem = liveSegDur - liveTodayDur;
                if (rem > 0 && nDays >= 2) {
                    long yestSpan = Math.max(0L, todayStart - base.dayStarts[nDays - 2]);
                    liveYestDur = Math.min(rem, yestSpan);
                }
            }
            List<DailyBar> bars = new ArrayList<>(nDays);
            for (int i = 0; i < nDays; i++) {
                DailyBar b = new DailyBar();
                b.label = base.dayLabels[i];
                long totOnMs = base.dayOnMs[i];
                long totMeasMs = base.dayMeasuredMs[i];
                double totMah = base.dayOnMah[i];
                double totPct = base.dayOnPct[i];
                long totAt100Ms = base.dayAt100Ms[i];
                long liveAdd = (i == nDays - 1) ? liveTodayDur : (i == nDays - 2) ? liveYestDur : 0L;
                if (liveAdd > 0 && liveSegDur > 0) {
                    double frac = (double) liveAdd / liveSegDur;
                    totOnMs += liveAdd;
                    totMeasMs += Math.round(liveSegMs * frac);
                    totMah += liveSegMah * frac;
                    totPct += liveSegPct * frac;
                    totAt100Ms += Math.round(liveSegAt100 * frac);
                }
                b.sotHours = totOnMs / (double) HOUR_MS;
                b.drainPctPerHour = computeBarDrainRate(totOnMs - totAt100Ms, totMeasMs, totMah, totPct,
                        snap.perPctMah, snap.currentSupported, sotMethod);
                bars.add(b);
            }
            out.daily14D = stableDailyBars(bars);
        }
        if (liveCharge != null) {
            boolean alreadyIn = false;
            for (Db.Charge ch : out.allCharges) {
                if (ch.start == liveCharge.start) {
                    alreadyIn = true;
                    break;
                }
            }
            if (!alreadyIn) {
                List<Db.Charge> mergedAll = new ArrayList<>(out.allCharges.size() + 1);
                mergedAll.add(liveCharge);
                mergedAll.addAll(out.allCharges);
                out.allCharges = mergedAll;

                List<Db.Charge> merged = new ArrayList<>(Math.min(RECENT_CHARGES_LIMIT, out.recentCharges.size() + 1));
                merged.add(liveCharge);
                for (int i = 0; i < out.recentCharges.size() && merged.size() < RECENT_CHARGES_LIMIT; i++) {
                    merged.add(out.recentCharges.get(i));
                }
                out.recentCharges = merged;
                out.liveChargeStart = liveCharge.start;
            }
        }

        // Pick active charge session for curve display (supports any charge chosen in Charge History Browser)
        long targetStart = requestedChargeStart;
        boolean found = false;
        if (targetStart > 0) {
            for (Db.Charge ch : out.allCharges) {
                if (ch.start == targetStart) {
                    found = true;
                    break;
                }
            }
        }
        CurveCache preloadedCurve = null;
        if (!found) {
            if (out.liveChargeStart > 0) {
                CurveCache liveCurve = getOrBuildCurve(engine.db, out.liveChargeStart, now, true);
                if (liveCurve.samples.size() >= 2 || out.recentCharges.size() == 1) {
                    targetStart = out.liveChargeStart;
                    preloadedCurve = liveCurve;
                } else {
                    targetStart = out.recentCharges.get(1).start;
                }
            } else if (!out.recentCharges.isEmpty()) {
                targetStart = out.recentCharges.get(0).start;
            } else {
                targetStart = -1;
            }
        }
        out.selectedChargeStart = targetStart;
        boolean isLive = activeCharge && targetStart > 0 && targetStart == activeStart;
        out.selectedChargeLive = isLive;
        CurveCache chosenCurve = null;
        if (preloadedCurve != null) {
            chosenCurve = preloadedCurve;
        } else if (targetStart > 0) {
            chosenCurve = getOrBuildCurve(engine.db, targetStart, now, isLive);
        }
        out.selectedCurve = chosenCurve != null ? chosenCurve.samples : Collections.<Db.ChargeSample>emptyList();
        if (isLive && !Double.isNaN(snap.chargeTempRiseC)) {
            out.selectedTempRiseC = snap.chargeTempRiseC;
        } else if (chosenCurve != null) {
            if (isLive && snap.tempReported && !Double.isNaN(chosenCurve.firstTempC)) {
                double maxT = Double.isNaN(chosenCurve.maxTempC)
                        ? snap.tempC : Math.max(chosenCurve.maxTempC, snap.tempC);
                out.selectedTempRiseC = maxT - chosenCurve.firstTempC;
            } else {
                out.selectedTempRiseC = chosenCurve.rawTempRiseC;
            }
        }
        return out;
    }

    private static synchronized List<DailyBar> stableDailyBars(List<DailyBar> next) {
        List<DailyBar> prev = lastDailyBars;
        if (prev != null && prev.size() == next.size()) {
            boolean same = true;
            for (int i = 0, n = next.size(); i < n; i++) {
                DailyBar a = prev.get(i);
                DailyBar b = next.get(i);
                if (!a.label.equals(b.label)
                        || Math.round(a.sotHours * 60.0) != Math.round(b.sotHours * 60.0)) {
                    same = false;
                    break;
                }
                boolean aNaN = Double.isNaN(a.drainPctPerHour);
                boolean bNaN = Double.isNaN(b.drainPctPerHour);
                if (aNaN != bNaN || (!aNaN && Math.round(a.drainPctPerHour * 10.0) != Math.round(b.drainPctPerHour * 10.0))) {
                    same = false;
                    break;
                }
            }
            if (same) {
                return prev;
            }
        }
        lastDailyBars = next;
        return next;
    }

    private static Db.Charge buildLiveCharge(Engine engine, long nowWall, long nowElapsed) {
        Db.Charge ch = new Db.Charge();
        ch.start = engine.chStartWall;
        ch.end = nowWall;
        ch.startLevel = engine.chStartLevel;
        ch.endLevel = Math.max(engine.chLastLevel, engine.meter.maxLevel);
        ch.mah = engine.meter.mas / 3600.0;
        ch.durMs = Math.max(0, nowElapsed - engine.chStartElapsed);
        ch.fullMs = engine.ch100Elapsed != Long.MIN_VALUE ? engine.ch100Elapsed - engine.chStartElapsed : -1;
        ch.t80to100Ms = (engine.ch80Elapsed != Long.MIN_VALUE && engine.ch100Elapsed != Long.MIN_VALUE)
                ? engine.ch100Elapsed - engine.ch80Elapsed : -1;
        ch.avgMa = engine.meter.averageMa();
        ch.avgW = engine.meter.countedMs > 0 ? engine.chMws / engine.meter.countedMs : 0;
        ch.peakMa = engine.chPeakMa;
        ch.peakW = engine.chPeakMw / 1000.0;
        ch.plug = engine.plugged;
        ch.edgeFrom = engine.meter.startLevel;
        ch.edgeTo = engine.meter.maxLevel;
        ch.edgeMah = engine.meter.measuredSpanMah();
        ch.activeMs = engine.meter.activeMs;
        ch.coveredMs = engine.meter.coveredMs;
        ch.edgeActiveMs = engine.meter.measuredSpanMs();
        ch.edgeCoveredMs = engine.meter.measuredSpanMs();
        ch.terminated = engine.chFullSeen;
        ch.gap = engine.chGap;
        ch.bypassMs = engine.meter.bypassMs;
        engine.measuredCapacity(ch);
        ch.ccStartMah = engine.meter.ccStartMah;
        ch.ccEndMah = engine.meter.ccEndMah > 0 ? engine.meter.ccEndMah : engine.meter.ccLastMah;
        ch.fullDetected = ch.endLevel >= 100;
        ch.overchargeMah = engine.ch100Mas >= 0
                ? Math.max(0.0, (engine.meter.mas - engine.ch100Mas) / 3600.0) : -1.0;
        ch.tempC = engine.tempReported ? engine.tempDeciC / 10.0 : Double.NaN;
        return ch;
    }

    private DetailedData shallowCopy() {
        DetailedData d = new DetailedData();
        d.reserve = reserve;
        d.level24H = level24H;
        d.daily14D = daily14D;
        d.healthPoints = healthPoints;
        d.recentCharges = recentCharges;
        d.allCharges = allCharges;
        d.charges30dCount = charges30dCount;
        d.charges30dCycles = charges30dCycles;
        d.charges30dAvg0To100Ms = charges30dAvg0To100Ms;
        d.charges30dAvgTempC = charges30dAvgTempC;
        d.charges30dPeakTempC = charges30dPeakTempC;
        d.charges30dFullCount = charges30dFullCount;
        d.temp24H = temp24H;
        d.temp7D = temp7D;
        d.temp30D = temp30D;
        d.zoneMs7d = zoneMs7d;
        d.zoneTotalMs7d = zoneTotalMs7d;
        d.over40Ms30d = over40Ms30d;
        d.over43Ms30d = over43Ms30d;
        d.totalTempMs30d = totalTempMs30d;
        d.avgChargeTempC = avgChargeTempC;
        d.maxChargeTempC = maxChargeTempC;
        d.avgOnTempC = avgOnTempC;
        d.maxOnTempC = maxOnTempC;
        d.avgOffTempC = avgOffTempC;
        d.minOffTempC = minOffTempC;
        d.todaySpanMs = todaySpanMs;
        return d;
    }

    private static synchronized CurveCache getOrBuildCurve(Db db, long chargeStart, long now, boolean live) {
        CurveCache cc = live ? liveCurveCache : curveCache;
        if (cc != null && cc.chargeStart == chargeStart
                && ((!live && !cc.live) || (live && now >= cc.builtAt && now - cc.builtAt < CURVE_LIVE_CACHE_MS))) {
            return cc;
        }
        List<Db.ChargeSample> raw = db.chargeSamples(chargeStart);
        double firstT = Double.NaN;
        double maxT = Double.NaN;
        int validTemps = 0;
        for (int i = 0, sz = raw.size(); i < sz; i++) {
            double tc = raw.get(i).tempC;
            if (!Double.isNaN(tc) && !Double.isInfinite(tc)) {
                if (Double.isNaN(firstT)) {
                    firstT = tc;
                }
                maxT = Double.isNaN(maxT) ? tc : Math.max(maxT, tc);
                validTemps++;
            }
        }
        double rise = validTemps >= 2 ? maxT - firstT : Double.NaN;
        List<Db.ChargeSample> ds = downsample(raw, MAX_CHART_POINTS);
        CurveCache next = new CurveCache(chargeStart, now, live, ds, rise, firstT, maxT);
        if (live) {
            if (ds.size() >= 2) {
                liveCurveCache = next;
            }
        } else {
            curveCache = next;
        }
        return next;
    }

    private static synchronized DetailedData getOrBuildBase(Db db, Settings st, Snapshot snap, long now,
                                                            long todayStart, int rev, long key) {
        BaseCache bc = baseCache;
        if (bc != null && bc.rev == rev && bc.key == key && now >= bc.builtAt && now - bc.builtAt < TEMP_CACHE_MS) {
            return bc.data;
        }
        DetailedData d = buildBase(db, st, snap, now, todayStart);
        baseCache = new BaseCache(rev, key, now, d);
        return d;
    }

    private static DetailedData buildBase(Db db, Settings st, Snapshot snap, long now, long todayStart) {
        DetailedData d = new DetailedData();

        // 1. Overview 24H events (with pre-boundary event for 7-day state temperatures)
        long since7 = now - 7 * DAY_MS;
        List<Db.EventPoint> events7d = db.recentEvents(since7);
        List<Db.EventPoint> events24 = new ArrayList<>();
        long since24 = now - DAY_MS;
        for (Db.EventPoint e : events7d) {
            if (e.ts >= since24 && e.level >= 0) {
                events24.add(e);
            }
        }
        d.level24H = downsampleEvents(events24, MAX_CHART_POINTS);
        Db.EventPoint pre7d = db.lastEventBefore(since7);
        List<Db.EventPoint> stateEvents7d = events7d;
        if (pre7d != null) {
            stateEvents7d = new ArrayList<>(events7d.size() + 1);
            stateEvents7d.add(pre7d);
            stateEvents7d.addAll(events7d);
        }

        // 2. Daily SoT bars (14 days, DST-safe local midnights)
        long[] days14 = recentDayStarts(todayStart, 14);
        List<Db.Segment> segs14 = db.segmentsSince(days14[0]);
        d.daily14D = buildDailyBars(d, segs14, days14, snap.perPctMah, snap.currentSupported, st.sotMethod());

        // 3. Health scatter points + all/recent charges + 30d charge summary (single DB query)
        List<Db.Charge> allCharges = db.charges();
        d.reserve = Reserve.learn(allCharges);
        List<Db.Charge> newestFirst = new ArrayList<>(allCharges.size());
        for (int i = allCharges.size() - 1; i >= 0; i--) {
            newestFirst.add(allCharges.get(i));
        }
        d.allCharges = newestFirst;
        int recentCount = Math.min(RECENT_CHARGES_LIMIT, newestFirst.size());
        d.recentCharges = new ArrayList<>(newestFirst.subList(0, recentCount));

        int minPct = st.minChargePct();
        boolean partialMode = snap.healthUsedPartial;
        boolean allowHalf = snap.dualCell || snap.cellScale > 1;
        boolean halfScale = snap.cellScale == 2;
        double scale = Math.max(1, snap.cellScale);
        SimpleDateFormat dayFmt = new SimpleDateFormat("MMM d", Locale.US);
        Date tmpDate = new Date();

        List<HealthPoint> hpts = new ArrayList<>();
        List<Long> hpChargeIds = new ArrayList<>();
        long since30 = now - 30 * DAY_MS;
        long est0To100Sum = 0;
        int est0To100Cnt = 0;
        double cTempSum = 0;
        int cTempCnt = 0;
        for (Db.Charge ch : allCharges) {
            if (ch.end >= since30) {
                d.charges30dCount++;
                d.charges30dCycles += Math.max(0, ch.endLevel - ch.startLevel) / 100.0;
                long est0 = estimate0To100Ms(ch.startLevel, ch.fullMs, ch.t80to100Ms, ch.gap);
                if (est0 > 0) {
                    est0To100Sum += est0;
                    est0To100Cnt++;
                }
                if (!Double.isNaN(ch.tempC)) {
                    cTempSum += ch.tempC;
                    cTempCnt++;
                }
                if (ch.fullDetected || ch.endLevel >= 100) {
                    d.charges30dFullCount++;
                }
            }
            boolean qualifies = partialMode
                    ? Stats.countsForHealthPartial(ch, minPct)
                    : Stats.countsForHealth(ch, minPct);
            if (qualifies && snap.designMah > 0 && Calc.plausible(ch.capacity, snap.designMah, allowHalf)
                    && !Calc.isBoundPinned(ch.capacity, snap.designMah, halfScale)) {
                HealthPoint hp = new HealthPoint();
                hp.ts = ch.end;
                tmpDate.setTime(ch.end);
                hp.dateLabel = dayFmt.format(tmpDate);
                hp.capacityMah = ch.capacity * scale;
                hp.healthPct = Math.min(Calc.HEALTH_MAX_DISPLAY_PCT, hp.capacityMah / snap.designMah * 100.0);
                hp.startLevel = ch.startLevel;
                hp.endLevel = ch.endLevel;
                hpts.add(hp);
                hpChargeIds.add(ch.id);
            }
        }
        d.charges30dAvg0To100Ms = est0To100Cnt > 0 ? Math.round((double) est0To100Sum / est0To100Cnt) : -1;
        d.charges30dAvgTempC = cTempCnt > 0 ? cTempSum / cTempCnt : Double.NaN;
        d.charges30dPeakTempC = db.peakChargeTempC(since30);
        // Match Stats.health() outlier verdicts exactly inside the active health window, and screen older
        // out-of-window sessions (shown on 90D / ALL) against the overall valid median so old glitches aren't
        // plotted as solid inliers.
        long healthSince = now - st.healthWindowMs();
        List<HealthPoint> outOfWindow = new ArrayList<>();
        for (int i = 0, sz = hpts.size(); i < sz; i++) {
            HealthPoint hp = hpts.get(i);
            if (hp.ts >= healthSince) {
                hp.outlier = snap.healthOutlierIds.contains(hpChargeIds.get(i));
            } else {
                hp.outlier = false;
                outOfWindow.add(hp);
            }
        }
        if (!outOfWindow.isEmpty()) {
            markHealthOutliers(outOfWindow, snap.designMah);
        }
        d.healthPoints = hpts;

        // 4. Thermal 24H, 7D, 30D & zones (include carry-in sample before earliest 30D midnight)
        long tempQuerySince = Math.min(since30, dayStartOffset(todayStart, -29)) - Db.TEMP_GAP_MS;
        List<Db.TempSample> temps30 = db.tempSamples(tempQuerySince);
        List<Db.TempSample> temps24 = new ArrayList<>();
        for (Db.TempSample ts : temps30) {
            if (ts.ts >= since24) {
                temps24.add(ts);
            }
        }
        d.temp24H = downsample(temps24, MAX_CHART_POINTS);
        computeThermalAnalytics(d, temps30, todayStart, now, snap.tempReported ? snap.tempC : Double.NaN);
        computeStateTemps(d, temps30, stateEvents7d, since7, now);
        return d;
    }

    /**
     * Temperature while charging, with the screen on and with it off, weighted by time: every reading counts for as
     * long as it held, split wherever the state changed meanwhile.
     */
    static void computeStateTemps(DetailedData d, List<Db.TempSample> temps, List<Db.EventPoint> events,
                                  long from, long now) {
        double[] sum = new double[3]; // charging, screen on, screen off
        double[] weight = new double[3];
        double[] min = {Double.NaN, Double.NaN, Double.NaN};
        double[] max = {Double.NaN, Double.NaN, Double.NaN};
        int ev = -1; // the event in force
        for (int i = 0, n = temps.size(); i < n; i++) {
            Db.TempSample t = temps.get(i);
            if (t.ts < from) {
                continue;
            }
            long end = Math.min(i + 1 < n ? temps.get(i + 1).ts : now, t.ts + Db.TEMP_GAP_MS);
            long at = t.ts;
            while (at < end) {
                while (ev + 1 < events.size() && events.get(ev + 1).ts <= at) {
                    ev++;
                }
                long next = ev + 1 < events.size() ? Math.min(end, events.get(ev + 1).ts) : end;
                if (ev >= 0) {
                    Db.EventPoint e = events.get(ev);
                    int state = e.plugged != 0 ? 0 : e.screenOn ? 1 : 2;
                    sum[state] += t.tempC * (next - at);
                    weight[state] += next - at;
                    min[state] = Double.isNaN(min[state]) ? t.tempC : Math.min(min[state], t.tempC);
                    max[state] = Double.isNaN(max[state]) ? t.tempC : Math.max(max[state], t.tempC);
                }
                at = next;
            }
        }
        d.avgChargeTempC = weight[0] > 0 ? sum[0] / weight[0] : Double.NaN;
        d.maxChargeTempC = max[0];
        d.avgOnTempC = weight[1] > 0 ? sum[1] / weight[1] : Double.NaN;
        d.maxOnTempC = max[1];
        d.avgOffTempC = weight[2] > 0 ? sum[2] / weight[2] : Double.NaN;
        d.minOffTempC = min[2];
    }

    static List<DailyBar> buildDailyBars(DetailedData holder, List<Db.Segment> segs, long[] dayStarts,
                                         double perPctMah, boolean sensorSupported, boolean preferPct) {
        return buildDailyBars(holder, segs, dayStarts, perPctMah, sensorSupported,
                preferPct ? Settings.METHOD_PCT : Settings.METHOD_MAH);
    }

    static List<DailyBar> buildDailyBars(DetailedData holder, List<Db.Segment> segs, long[] dayStarts,
                                         double perPctMah, boolean sensorSupported, int sotMethod) {
        int days = dayStarts.length;
        long[] onMs = new long[days];
        double[] onMah = new double[days];
        double[] onPct = new double[days];
        long[] measuredMs = new long[days];
        long[] at100Ms = new long[days];
        for (Db.Segment s : segs) {
            if (!s.screenOn || s.durMs <= 0) {
                continue;
            }
            long segEnd = s.end;
            long segStart = s.start > 0 ? Math.min(s.start, s.end) : segEnd - s.durMs;
            if (segEnd <= dayStarts[0]) {
                continue;
            }
            long wallSpan = segEnd - segStart;
            int first = Math.max(0, findDayBucket(dayStarts, segStart));
            double segMah = s.mas / 3600.0;
            double segPct = Math.max(0, -s.pct - s.at100Pct);
            for (int i = first; i < days; i++) {
                long bStart = dayStarts[i];
                if (bStart >= segEnd) {
                    break;
                }
                long bEnd = (i + 1 < days) ? dayStarts[i + 1] : segEnd;
                long ovStart = Math.max(segStart, bStart);
                long ovEnd = Math.min(segEnd, bEnd);
                long ov = ovEnd - ovStart;
                if (ov <= 0 && wallSpan > 0) {
                    continue;
                }
                double frac = wallSpan > 0 ? (double) ov / wallSpan : 1.0;
                onMs[i] += Math.round(s.durMs * frac);
                measuredMs[i] += Math.round(s.ms * frac);
                onMah[i] += segMah * frac;
                onPct[i] += segPct * frac;
                at100Ms[i] += Math.round(s.at100DurMs * frac);
            }
        }
        SimpleDateFormat wkFmt = new SimpleDateFormat("EEE", Locale.US);
        SimpleDateFormat mdFmt = new SimpleDateFormat("M/d", Locale.US);
        Date tmpDate = new Date();
        String[] labels = new String[days];
        List<DailyBar> out = new ArrayList<>(days);
        for (int i = 0; i < days; i++) {
            DailyBar b = new DailyBar();
            tmpDate.setTime(dayStarts[i] + 12 * HOUR_MS);
            if (i == days - 1) {
                labels[i] = "Today";
            } else if (i >= days - 7) {
                labels[i] = wkFmt.format(tmpDate);
            } else {
                labels[i] = mdFmt.format(tmpDate);
            }
            b.label = labels[i];
            b.sotHours = onMs[i] / (double) HOUR_MS;
            b.drainPctPerHour = computeBarDrainRate(onMs[i] - at100Ms[i], measuredMs[i], onMah[i], onPct[i],
                    perPctMah, sensorSupported, sotMethod);
            out.add(b);
        }
        if (holder != null && days > 0) {
            holder.dayStarts = dayStarts;
            holder.dayLabels = labels;
            holder.dayOnMs = onMs;
            holder.dayMeasuredMs = measuredMs;
            holder.dayOnMah = onMah;
            holder.dayOnPct = onPct;
            holder.dayAt100Ms = at100Ms;
        }
        return out;
    }

    private static double computeBarDrainRate(long onMs, long measuredMs, double onMah, double onPct,
                                              double perPctMah, boolean sensorSupported, int sotMethod) {
        boolean haveMah = sensorSupported && measuredMs >= 5 * 60_000L && onMah > 0 && perPctMah > 0;
        boolean havePct = onMs >= 15 * 60_000L && onPct >= 1.0;
        double rateMa = haveMah ? (onMah / (measuredMs / (double) HOUR_MS)) / perPctMah : Double.NaN;
        double ratePct = havePct ? onPct / (onMs / (double) HOUR_MS) : Double.NaN;
        if (sotMethod == Settings.METHOD_AVG) {
            if (haveMah && havePct) {
                return 0.5 * (rateMa + ratePct);
            }
            return haveMah ? rateMa : ratePct;
        }
        if (sotMethod == Settings.METHOD_PCT) {
            return ratePct;
        }
        return haveMah ? rateMa : ratePct;
    }

    static void computeThermalAnalytics(DetailedData d, List<Db.TempSample> samples, long todayStart, long now) {
        computeThermalAnalytics(d, samples, todayStart, now, Double.NaN);
    }

    static void computeThermalAnalytics(DetailedData d, List<Db.TempSample> samples, long todayStart, long now,
                                        double liveTempC) {
        long since7 = now - 7 * DAY_MS;
        long since30 = now - 30 * DAY_MS;
        long[] z7 = new long[4];
        long zTot7 = 0;
        long o40 = 0;
        long o43 = 0;
        long tot30 = 0;
        long todaySpan = 0;

        // Daily min/avg/max for 7D and 4 buckets covering the full 30 calendar days for 30D
        long[] days7 = recentDayStarts(todayStart, 7);
        double[] dMin = new double[7], dMax = new double[7], dSum = new double[7];
        long[] dDur = new long[7];
        Arrays.fill(dMin, Double.NaN);
        Arrays.fill(dMax, Double.NaN);

        long[] weekStarts = {
                dayStartOffset(todayStart, -29),
                dayStartOffset(todayStart, -22),
                dayStartOffset(todayStart, -15),
                dayStartOffset(todayStart, -7)
        };
        double[] wMin = new double[4], wMax = new double[4], wSum = new double[4];
        long[] wDur = new long[4];
        Arrays.fill(wMin, Double.NaN);
        Arrays.fill(wMax, Double.NaN);

        int n = samples.size();
        for (int i = 0; i < n; i++) {
            Db.TempSample cur = samples.get(i);
            long nextTs = (i + 1 < n) ? samples.get(i + 1).ts : now;
            long dt = Math.max(0, Math.min(nextTs - cur.ts, Db.TEMP_GAP_MS));
            if (dt == 0 && i == n - 1) {
                dt = 60_000L;
            }
            double c = cur.tempC;
            long segEnd = cur.ts + dt;
            if (dt > 0) {
                long ov30Start = Math.max(cur.ts, since30);
                long ov30End = Math.min(segEnd, now);
                if (ov30End > ov30Start) {
                    long ov30 = ov30End - ov30Start;
                    tot30 += ov30;
                    if (c >= 40.0) {
                        o40 += ov30;
                    }
                    if (c >= 43.0) {
                        o43 += ov30;
                    }
                }
                long ovTodayStart = Math.max(cur.ts, todayStart);
                long ovTodayEnd = Math.min(segEnd, now);
                if (ovTodayEnd > ovTodayStart) {
                    todaySpan += ovTodayEnd - ovTodayStart;
                }
                long ov7Start = Math.max(cur.ts, since7);
                long ov7End = Math.min(segEnd, now);
                if (ov7End > ov7Start) {
                    long ov7 = ov7End - ov7Start;
                    int zi = thermalZoneIndex(c);
                    z7[zi] += ov7;
                    zTot7 += ov7;
                }
                addTempToBuckets(cur.ts, Math.min(segEnd, now), c, days7, dMin, dMax, dSum, dDur);
                addTempToBuckets(cur.ts, Math.min(segEnd, now), c, weekStarts, wMin, wMax, wSum, wDur);
            } else {
                addInstantTempToBucket(cur.ts, c, days7, dMin, dMax, dSum, dDur);
                addInstantTempToBucket(cur.ts, c, weekStarts, wMin, wMax, wSum, wDur);
            }
        }
        // Fold live temperature into Today and the current 30D bucket so charts match the KPI strip immediately
        if (!Double.isNaN(liveTempC) && !Double.isInfinite(liveTempC) && now >= todayStart) {
            dMin[6] = Double.isNaN(dMin[6]) ? liveTempC : Math.min(dMin[6], liveTempC);
            dMax[6] = Double.isNaN(dMax[6]) ? liveTempC : Math.max(dMax[6], liveTempC);
            if (dDur[6] == 0) {
                dSum[6] = liveTempC;
                dDur[6] = 1L;
            }
            wMin[3] = Double.isNaN(wMin[3]) ? liveTempC : Math.min(wMin[3], liveTempC);
            wMax[3] = Double.isNaN(wMax[3]) ? liveTempC : Math.max(wMax[3], liveTempC);
            if (wDur[3] == 0) {
                wSum[3] = liveTempC;
                wDur[3] = 1L;
            }
        }
        d.zoneMs7d = z7;
        d.zoneTotalMs7d = zTot7;
        d.over40Ms30d = o40;
        d.over43Ms30d = o43;
        d.totalTempMs30d = tot30;
        d.todaySpanMs = todaySpan;

        SimpleDateFormat wkFmt = new SimpleDateFormat("EEE", Locale.US);
        Date tmpDate = new Date();
        List<TempBucket> b7 = new ArrayList<>(7);
        for (int i = 0; i < 7; i++) {
            TempBucket tb = new TempBucket();
            tmpDate.setTime(days7[i] + 12 * HOUR_MS);
            tb.label = i == 6 ? "Today" : wkFmt.format(tmpDate);
            tb.minC = dMin[i];
            tb.maxC = dMax[i];
            tb.avgC = dDur[i] > 0 ? dSum[i] / dDur[i] : Double.NaN;
            b7.add(tb);
        }
        d.temp7D = b7;

        List<TempBucket> b30 = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            TempBucket tb = new TempBucket();
            tb.label = "W" + (i + 1);
            tb.minC = wMin[i];
            tb.maxC = wMax[i];
            tb.avgC = wDur[i] > 0 ? wSum[i] / wDur[i] : Double.NaN;
            b30.add(tb);
        }
        d.temp30D = b30;
    }

    private static void addTempToBuckets(long from, long until, double c, long[] starts,
                                         double[] min, double[] max, double[] sum, long[] dur) {
        if (until <= starts[0] || until <= from) {
            return;
        }
        int first = Math.max(0, findDayBucket(starts, from));
        for (int b = first; b < starts.length; b++) {
            long bStart = starts[b];
            if (bStart >= until) {
                break;
            }
            long bEnd = (b + 1 < starts.length) ? starts[b + 1] : until;
            long ov = Math.min(until, bEnd) - Math.max(from, bStart);
            if (ov <= 0) {
                continue;
            }
            min[b] = Double.isNaN(min[b]) ? c : Math.min(min[b], c);
            max[b] = Double.isNaN(max[b]) ? c : Math.max(max[b], c);
            sum[b] += c * ov;
            dur[b] += ov;
        }
    }

    private static void addInstantTempToBucket(long ts, double c, long[] starts,
                                               double[] min, double[] max, double[] sum, long[] dur) {
        int b = findDayBucket(starts, ts);
        if (b >= 0 && b < starts.length) {
            min[b] = Double.isNaN(min[b]) ? c : Math.min(min[b], c);
            max[b] = Double.isNaN(max[b]) ? c : Math.max(max[b], c);
            sum[b] += c;
            dur[b] += 1L;
        }
    }

    /**
     * Estimates equivalent 0% → 100% full-charge duration for a session that reached 100%, or -1 if unsuitable.
     * Extrapolates only the linear CC phase down to 0% and preserves the actual measured 80% → 100% CV taper
     * when starting at ≤50%; falls back to direct scaling for near-0% (≤5%) charges without an 80% timestamp.
     * Rejects gapped sessions and >4h sessions (e.g. overnight Adaptive Charging pauses).
     */
    static long estimate0To100Ms(int startLevel, long fullMs, long t80to100Ms, boolean gap) {
        if (gap || startLevel < 0 || fullMs <= 0 || fullMs > 4 * HOUR_MS) {
            return -1;
        }
        long est;
        if (startLevel <= 50 && t80to100Ms > 0 && fullMs > t80to100Ms) {
            long ccMs = fullMs - t80to100Ms;
            est = Math.round(ccMs * 80.0 / (80 - startLevel) + t80to100Ms);
        } else if (startLevel <= 5) {
            est = Math.round(fullMs * 100.0 / (100 - startLevel));
        } else {
            return -1;
        }
        return (est >= 15 * 60_000L && est <= 6 * HOUR_MS) ? est : -1;
    }

    /** 0: Cool (<30°C), 1: Nominal (30–35°C), 2: Warm (35–40°C), 3: Hot (>=40°C). */
    static int thermalZoneIndex(double c) {
        if (c < 30.0) {
            return 0;
        }
        if (c < 35.0) {
            return 1;
        }
        if (c < 40.0) {
            return 2;
        }
        return 3;
    }

    /** Marks outliers using the exact same bounds + ±30% median rule as {@link Calc#filterSessionOutliers}. */
    static void markHealthOutliers(List<HealthPoint> pts, int designMah) {
        int n = pts.size();
        for (int i = 0; i < n; i++) {
            pts.get(i).outlier = false;
        }
        if (n == 0) {
            return;
        }
        double[] caps = new double[n];
        for (int i = 0; i < n; i++) {
            caps[i] = pts.get(i).capacityMah;
        }
        boolean[] keep = Calc.filterSessionOutliers(caps, designMah, false);
        for (int i = 0; i < n; i++) {
            pts.get(i).outlier = !keep[i];
        }
    }

    /**
     * Downsamples 24H event points while preserving every plug/screen-state transition so charging and sleep
     * background bands keep exact boundaries.
     */
    static List<Db.EventPoint> downsampleEvents(List<Db.EventPoint> src, int maxPoints) {
        int n = src.size();
        if (n <= maxPoints || maxPoints < 2) {
            return src;
        }
        boolean[] keep = new boolean[n];
        keep[0] = true;
        keep[n - 1] = true;
        int mandatory = 2;
        for (int i = 1; i < n - 1; i++) {
            Db.EventPoint prev = src.get(i - 1);
            Db.EventPoint cur = src.get(i);
            if (cur.plugged != prev.plugged || cur.screenOn != prev.screenOn) {
                keep[i] = true;
                mandatory++;
            }
        }
        if (mandatory >= maxPoints) {
            List<Db.EventPoint> trans = new ArrayList<>(mandatory);
            for (int i = 0; i < n; i++) {
                if (keep[i]) {
                    trans.add(src.get(i));
                }
            }
            return downsample(trans, maxPoints);
        }
        int remaining = maxPoints - mandatory;
        double step = (double) (n - 1) / (remaining + 1);
        for (int k = 1; k <= remaining; k++) {
            int idx = (int) Math.round(k * step);
            if (idx <= 0) {
                idx = 1;
            } else if (idx >= n - 1) {
                idx = n - 2;
            }
            if (!keep[idx]) {
                keep[idx] = true;
            } else {
                // Pick the nearest unkept neighbor so the budget stays well-distributed
                for (int d = 1; d < n; d++) {
                    if (idx + d < n - 1 && !keep[idx + d]) {
                        keep[idx + d] = true;
                        break;
                    }
                    if (idx - d > 0 && !keep[idx - d]) {
                        keep[idx - d] = true;
                        break;
                    }
                }
            }
        }
        List<Db.EventPoint> out = new ArrayList<>(maxPoints);
        for (int i = 0; i < n; i++) {
            if (keep[i]) {
                out.add(src.get(i));
            }
        }
        return out;
    }

    /** Keeps first, last, and evenly spaced interior points so curves render crisply without bogging down Canvas. */
    static <T> List<T> downsample(List<T> src, int maxPoints) {
        int n = src.size();
        if (n <= maxPoints || maxPoints < 2) {
            return src;
        }
        List<T> out = new ArrayList<>(maxPoints);
        double step = (double) (n - 1) / (maxPoints - 1);
        for (int i = 0; i < maxPoints; i++) {
            int idx = (int) Math.round(i * step);
            if (idx >= n) {
                idx = n - 1;
            }
            out.add(src.get(idx));
        }
        return out;
    }

    private static long startOfDay(long wall) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(wall);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static long dayStartOffset(long todayStart, int deltaDays) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(todayStart);
        cal.add(Calendar.DAY_OF_YEAR, deltaDays);
        return cal.getTimeInMillis();
    }

    private static long[] recentDayStarts(long todayStart, int count) {
        long[] out = new long[count];
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(todayStart);
        cal.add(Calendar.DAY_OF_YEAR, -(count - 1));
        for (int i = 0; i < count; i++) {
            out[i] = cal.getTimeInMillis();
            cal.add(Calendar.DAY_OF_YEAR, 1);
        }
        return out;
    }

    private static int findDayBucket(long[] dayStarts, long ts) {
        if (dayStarts.length == 0 || ts < dayStarts[0]) {
            return -1;
        }
        int lo = 0;
        int hi = dayStarts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (dayStarts[mid] <= ts) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }
}
