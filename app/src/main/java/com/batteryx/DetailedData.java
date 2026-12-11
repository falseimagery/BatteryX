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
        double tempC = Double.NaN;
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
    /** Temperature rise (°C) during the selected charge session (peak minus start), or NaN if unavailable. */
    double selectedTempRiseC = Double.NaN;
    int charges30dCount;
    double charges30dCycles;
    long charges30dAvg0To100Ms = -1;
    double charges30dAvgTempC = Double.NaN;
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

        CurveCache(long chargeStart, long builtAt, boolean live, List<Db.ChargeSample> samples) {
            this.chargeStart = chargeStart;
            this.builtAt = builtAt;
            this.live = live;
            this.samples = samples;
        }
    }

    private static BaseCache baseCache;
    private static CurveCache curveCache;
    private static CurveCache liveCurveCache;

    // Closed-segment totals for Today and Yesterday so live open segments (even across midnight) merge cleanly.
    private long todayClosedOnMs;
    private long todayClosedMeasuredMs;
    private double todayClosedOnMah;
    private double todayClosedOnPct;
    private long yestClosedOnMs;
    private long yestClosedMeasuredMs;
    private double yestClosedOnMah;
    private double yestClosedOnPct;

    static synchronized void reset() {
        baseCache = null;
        curveCache = null;
        liveCurveCache = null;
    }

    static DetailedData compute(Engine engine, Snapshot snap, long requestedChargeStart) {
        Settings st = engine.settings;
        long perPctKey = Double.isNaN(snap.perPctMah) ? 0L : Math.round(snap.perPctMah * 100.0);
        long offsetKey = Double.isNaN(snap.healthOffsetCorrection) ? 0L
                : Math.round(snap.healthOffsetCorrection * 10_000.0);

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
                    long durMs = Math.max(0, nowElapsed - engine.chStartElapsed);
                    if (durMs >= 60_000L || engine.chLastLevel > engine.chStartLevel) {
                        liveCharge = buildLiveCharge(engine, now, nowElapsed);
                    }
                }
                liveSegOn = false;
                liveSegDur = 0;
                liveSegMs = 0;
                liveSegMah = 0;
                liveSegPct = 0;
                if (engine.segOpen && engine.segScreenOn) {
                    liveSegOn = true;
                    liveSegDur = Math.max(0, nowElapsed - engine.segStartElapsed);
                    liveSegMs = engine.segMs;
                    liveSegMah = engine.segMas / 3600.0;
                    liveSegPct = Math.max(0, -engine.segPct);
                }
            }
            long key = ((long) st.minChargePct() << 48)
                    ^ ((long) st.healthWindowDays() << 38)
                    ^ ((long) st.sotWindowDays() << 28)
                    ^ ((long) snap.designMah << 8)
                    ^ ((long) snap.cellScale << 5)
                    ^ ((long) snap.healthSource << 2)
                    ^ (perPctKey * 31L)
                    ^ (offsetKey * 131L)
                    ^ (todayStart * 17L)
                    ^ ((long) st.sotMethod() << 3)
                    ^ (snap.currentSupported ? 2L : 0L);
            base = getOrBuildBase(engine.db, st, snap, now, todayStart, rev, key);
            if (Db.REVISION.get() == rev) {
                break;
            }
        }

        DetailedData out = base.shallowCopy();
        out.nowWall = now;
        out.liveChargeCounterMah = engine.chargeCounterMah();
        out.sensorCalibration = engine.currentCalibration();

        if (liveSegOn && liveSegDur > 0 && !out.daily14D.isEmpty()) {
            List<DailyBar> mergedBars = new ArrayList<>(out.daily14D);
            int lastIdx = mergedBars.size() - 1;
            long liveTodayDur = Math.min(liveSegDur, Math.max(0L, now - todayStart));
            long liveYestDur = liveSegDur - liveTodayDur;
            boolean preferPct = st.sotMethod() == Settings.METHOD_PCT;

            if (liveTodayDur > 0) {
                double frac = (double) liveTodayDur / liveSegDur;
                DailyBar prevToday = mergedBars.get(lastIdx);
                DailyBar liveToday = new DailyBar();
                liveToday.label = prevToday.label;
                long totOnMs = base.todayClosedOnMs + liveTodayDur;
                long totMeasMs = base.todayClosedMeasuredMs + Math.round(liveSegMs * frac);
                double totMah = base.todayClosedOnMah + liveSegMah * frac;
                double totPct = base.todayClosedOnPct + liveSegPct * frac;
                liveToday.sotHours = totOnMs / (double) HOUR_MS;
                liveToday.drainPctPerHour = computeBarDrainRate(totOnMs, totMeasMs, totMah, totPct,
                        snap.perPctMah, snap.currentSupported, preferPct);
                mergedBars.set(lastIdx, liveToday);
            }
            if (liveYestDur > 0 && lastIdx >= 1) {
                double frac = (double) liveYestDur / liveSegDur;
                DailyBar prevYest = mergedBars.get(lastIdx - 1);
                DailyBar liveYest = new DailyBar();
                liveYest.label = prevYest.label;
                long totOnMs = base.yestClosedOnMs + liveYestDur;
                long totMeasMs = base.yestClosedMeasuredMs + Math.round(liveSegMs * frac);
                double totMah = base.yestClosedOnMah + liveSegMah * frac;
                double totPct = base.yestClosedOnPct + liveSegPct * frac;
                liveYest.sotHours = totOnMs / (double) HOUR_MS;
                liveYest.drainPctPerHour = computeBarDrainRate(totOnMs, totMeasMs, totMah, totPct,
                        snap.perPctMah, snap.currentSupported, preferPct);
                mergedBars.set(lastIdx - 1, liveYest);
            }
            out.daily14D = mergedBars;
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
        List<Db.ChargeSample> preloadedCurve = null;
        if (!found) {
            if (out.liveChargeStart > 0) {
                List<Db.ChargeSample> liveCurve = getOrBuildCurve(engine.db, out.liveChargeStart, now, true);
                if (liveCurve.size() >= 2 || out.recentCharges.size() == 1) {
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
        if (preloadedCurve != null) {
            out.selectedCurve = preloadedCurve;
        } else if (targetStart > 0) {
            out.selectedCurve = getOrBuildCurve(engine.db, targetStart, now, isLive);
        } else {
            out.selectedCurve = Collections.emptyList();
        }
        if (isLive && !Double.isNaN(snap.chargeTempRiseC)) {
            out.selectedTempRiseC = snap.chargeTempRiseC;
        } else if (out.selectedCurve != null && out.selectedCurve.size() >= 2) {
            double firstT = Double.NaN;
            double maxT = Double.NaN;
            for (int i = 0, sz = out.selectedCurve.size(); i < sz; i++) {
                double tc = out.selectedCurve.get(i).tempC;
                if (!Double.isNaN(tc) && !Double.isInfinite(tc)) {
                    if (Double.isNaN(firstT)) {
                        firstT = tc;
                    }
                    maxT = Double.isNaN(maxT) ? tc : Math.max(maxT, tc);
                }
            }
            if (!Double.isNaN(firstT) && !Double.isNaN(maxT)) {
                out.selectedTempRiseC = maxT - firstT;
            }
        }
        return out;
    }

    private static Db.Charge buildLiveCharge(Engine engine, long nowWall, long nowElapsed) {
        Db.Charge ch = new Db.Charge();
        ch.start = engine.chStartWall;
        ch.end = nowWall;
        ch.startLevel = engine.chStartLevel;
        ch.endLevel = engine.chLastLevel;
        ch.mah = engine.meter.mas / 3600.0;
        ch.durMs = Math.max(0, nowElapsed - engine.chStartElapsed);
        ch.fullMs = engine.ch100Elapsed != Long.MIN_VALUE ? engine.ch100Elapsed - engine.chStartElapsed : -1;
        ch.t80to100Ms = (engine.ch80Elapsed != Long.MIN_VALUE && engine.ch100Elapsed != Long.MIN_VALUE)
                ? engine.ch100Elapsed - engine.ch80Elapsed : -1;
        double hours = engine.meter.countedMs / 3_600_000.0;
        ch.avgMa = hours > 0 ? ch.mah / hours : 0;
        ch.avgW = engine.meter.countedMs > 0 ? engine.chMws / engine.meter.countedMs : 0;
        ch.peakMa = engine.chPeakMa;
        ch.peakW = engine.chPeakMw / 1000.0;
        ch.plug = engine.plugged;
        ch.edgeFrom = engine.meter.startLevel;
        ch.edgeTo = engine.meter.maxLevel;
        ch.edgeMah = engine.meter.netMah();
        ch.activeMs = engine.meter.activeMs;
        ch.coveredMs = engine.meter.coveredMs;
        ch.edgeActiveMs = engine.meter.activeMs;
        ch.edgeCoveredMs = engine.meter.coveredMs;
        ch.terminated = engine.chFullSeen;
        ch.gap = engine.chGap;
        ch.bypassMs = engine.meter.bypassMs;
        boolean halfScale = engine.pairedCellScale == 2;
        double liveCap = engine.meter.liveIntegratedCapacity(engine.designMah(), halfScale);
        ch.intCapacity = liveCap;
        ch.ccStartMah = engine.meter.ccStartMah;
        ch.ccEndMah = engine.meter.ccLastMah;
        ch.capacity = engine.chGap ? -1 : liveCap;
        ch.fullDetected = ch.endLevel >= 100;
        ch.overchargeMah = engine.ch100Mas >= 0
                ? Math.max(0.0, (engine.meter.mas - engine.ch100Mas) / 3600.0) : -1.0;
        ch.tempC = engine.tempReported ? engine.tempDeciC / 10.0 : Double.NaN;
        return ch;
    }

    private DetailedData shallowCopy() {
        DetailedData d = new DetailedData();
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

    private static synchronized List<Db.ChargeSample> getOrBuildCurve(Db db, long chargeStart, long now, boolean live) {
        CurveCache cc = live ? liveCurveCache : curveCache;
        if (cc != null && cc.chargeStart == chargeStart
                && ((!live && !cc.live) || (live && now >= cc.builtAt && now - cc.builtAt < CURVE_LIVE_CACHE_MS))) {
            return cc.samples;
        }
        List<Db.ChargeSample> raw = db.chargeSamples(chargeStart);
        List<Db.ChargeSample> ds = downsample(raw, MAX_CHART_POINTS);
        CurveCache next = new CurveCache(chargeStart, now, live, ds);
        if (live) {
            if (ds.size() >= 2) {
                liveCurveCache = next;
            }
        } else {
            curveCache = next;
        }
        return ds;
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

        // 1. Overview 24H events + state temp averages
        List<Db.EventPoint> events7d = db.recentEvents(now - 7 * DAY_MS);
        List<Db.EventPoint> events24 = new ArrayList<>();
        long since24 = now - DAY_MS;
        double onSum = 0, offSum = 0, chgSum = 0;
        int onCnt = 0, offCnt = 0, chgCnt = 0;
        double onMax = Double.NaN, offMin = Double.NaN, chgMax = Double.NaN;
        for (Db.EventPoint e : events7d) {
            if (e.ts >= since24 && e.level >= 0) {
                events24.add(e);
            }
            if (!Double.isNaN(e.tempC)) {
                if (e.plugged != 0) {
                    chgSum += e.tempC;
                    chgCnt++;
                    chgMax = Double.isNaN(chgMax) ? e.tempC : Math.max(chgMax, e.tempC);
                } else if (e.screenOn) {
                    onSum += e.tempC;
                    onCnt++;
                    onMax = Double.isNaN(onMax) ? e.tempC : Math.max(onMax, e.tempC);
                } else {
                    offSum += e.tempC;
                    offCnt++;
                    offMin = Double.isNaN(offMin) ? e.tempC : Math.min(offMin, e.tempC);
                }
            }
        }
        d.level24H = downsample(events24, MAX_CHART_POINTS);
        d.avgOnTempC = onCnt > 0 ? onSum / onCnt : Double.NaN;
        d.maxOnTempC = onMax;
        d.avgOffTempC = offCnt > 0 ? offSum / offCnt : Double.NaN;
        d.minOffTempC = offMin;
        d.avgChargeTempC = chgCnt > 0 ? chgSum / chgCnt : Double.NaN;
        d.maxChargeTempC = chgMax;

        // 2. Daily SoT bars (14 days, DST-safe local midnights)
        long[] days14 = recentDayStarts(todayStart, 14);
        List<Db.Segment> segs14 = db.segmentsSince(days14[0]);
        d.daily14D = buildDailyBars(d, segs14, days14, snap.perPctMah, snap.currentSupported,
                st.sotMethod() == Settings.METHOD_PCT);

        // 3. Health scatter points + all/recent charges + 30d charge summary (single DB query)
        List<Db.Charge> allCharges = db.chargesSinceFull(0);
        List<Db.Charge> newestFirst = new ArrayList<>(allCharges.size());
        for (int i = allCharges.size() - 1; i >= 0; i--) {
            newestFirst.add(allCharges.get(i));
        }
        d.allCharges = newestFirst;
        int recentCount = Math.min(RECENT_CHARGES_LIMIT, newestFirst.size());
        d.recentCharges = new ArrayList<>(newestFirst.subList(0, recentCount));

        int minPct = st.minChargePct();
        boolean partialMode = snap.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL;
        boolean allowHalf = snap.dualCell || snap.cellScale > 1;
        boolean halfScale = snap.cellScale == 2;
        double scale = Math.max(1, snap.cellScale);
        SimpleDateFormat dayFmt = new SimpleDateFormat("MMM d", Locale.US);
        Date tmpDate = new Date();

        List<HealthPoint> hpts = new ArrayList<>();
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
                    d.charges30dPeakTempC = Double.isNaN(d.charges30dPeakTempC)
                            ? ch.tempC : Math.max(d.charges30dPeakTempC, ch.tempC);
                }
                if (ch.fullDetected || ch.endLevel >= 100) {
                    d.charges30dFullCount++;
                }
            }
            boolean qualifies = partialMode
                    ? Stats.countsForHealthPartial(ch, minPct)
                    : Stats.countsForHealth(ch, minPct);
            if (qualifies && snap.designMah > 0 && Calc.plausible(ch.capacity, snap.designMah, allowHalf)
                    && !Calc.isBoundPinned(ch.capacity, snap.designMah, halfScale)
                    && !Calc.isCounterSourced(ch.capacity, ch.intCapacity,
                    Math.max(0, ch.endLevel - ch.startLevel), ch.ccStartMah, ch.ccEndMah)) {
                HealthPoint hp = new HealthPoint();
                hp.ts = ch.end;
                tmpDate.setTime(ch.end);
                hp.dateLabel = dayFmt.format(tmpDate);
                hp.capacityMah = ch.capacity * scale;
                hp.healthPct = Math.min(Calc.HEALTH_MAX_DISPLAY_PCT, hp.capacityMah / snap.designMah * 100.0);
                hp.startLevel = ch.startLevel;
                hp.endLevel = ch.endLevel;
                hp.tempC = ch.tempC;
                hpts.add(hp);
            }
        }
        d.charges30dAvg0To100Ms = est0To100Cnt > 0 ? Math.round((double) est0To100Sum / est0To100Cnt) : -1;
        d.charges30dAvgTempC = cTempCnt > 0 ? cTempSum / cTempCnt : Double.NaN;
        if (Double.isNaN(d.avgChargeTempC) && !Double.isNaN(d.charges30dAvgTempC)) {
            d.avgChargeTempC = d.charges30dAvgTempC;
        }
        if (Double.isNaN(d.maxChargeTempC) && !Double.isNaN(d.charges30dPeakTempC)) {
            d.maxChargeTempC = d.charges30dPeakTempC;
        }
        // Mark ±30% median outliers strictly within the active health window so chart markers match Stats.health().
        long healthSince = now - st.healthWindowMs();
        List<HealthPoint> inWindow = new ArrayList<>();
        for (HealthPoint hp : hpts) {
            hp.outlier = false;
            if (hp.ts >= healthSince) {
                inWindow.add(hp);
            }
        }
        markHealthOutliers(inWindow, snap.designMah);
        d.healthPoints = hpts;

        // 4. Thermal 24H, 7D, 30D & zones
        List<Db.TempSample> temps30 = db.tempSamples(now - 30 * DAY_MS);
        List<Db.TempSample> temps24 = new ArrayList<>();
        for (Db.TempSample ts : temps30) {
            if (ts.ts >= since24) {
                temps24.add(ts);
            }
        }
        d.temp24H = downsample(temps24, MAX_CHART_POINTS);
        computeThermalAnalytics(d, temps30, todayStart, now);
        return d;
    }

    static List<DailyBar> buildDailyBars(DetailedData holder, List<Db.Segment> segs, long[] dayStarts,
                                         double perPctMah, boolean sensorSupported, boolean preferPct) {
        int days = dayStarts.length;
        long[] onMs = new long[days];
        double[] onMah = new double[days];
        double[] onPct = new double[days];
        long[] measuredMs = new long[days];
        for (Db.Segment s : segs) {
            if (!s.screenOn || s.durMs <= 0) {
                continue;
            }
            long segEnd = s.end;
            long segStart = segEnd - s.durMs;
            if (segEnd <= dayStarts[0]) {
                continue;
            }
            int first = Math.max(0, findDayBucket(dayStarts, segStart));
            double segMah = s.mas / 3600.0;
            double segPct = Math.max(0, -s.pct);
            for (int i = first; i < days; i++) {
                long bStart = dayStarts[i];
                if (bStart >= segEnd) {
                    break;
                }
                long bEnd = (i + 1 < days) ? dayStarts[i + 1] : segEnd;
                long ovStart = Math.max(segStart, bStart);
                long ovEnd = Math.min(segEnd, bEnd);
                long ov = ovEnd - ovStart;
                if (ov <= 0) {
                    continue;
                }
                double frac = (double) ov / s.durMs;
                onMs[i] += ov;
                measuredMs[i] += Math.round(s.ms * frac);
                onMah[i] += segMah * frac;
                onPct[i] += segPct * frac;
            }
        }
        if (holder != null && days > 0) {
            int last = days - 1;
            holder.todayClosedOnMs = onMs[last];
            holder.todayClosedMeasuredMs = measuredMs[last];
            holder.todayClosedOnMah = onMah[last];
            holder.todayClosedOnPct = onPct[last];
            if (days >= 2) {
                int yest = days - 2;
                holder.yestClosedOnMs = onMs[yest];
                holder.yestClosedMeasuredMs = measuredMs[yest];
                holder.yestClosedOnMah = onMah[yest];
                holder.yestClosedOnPct = onPct[yest];
            }
        }
        SimpleDateFormat wkFmt = new SimpleDateFormat("EEE", Locale.US);
        SimpleDateFormat mdFmt = new SimpleDateFormat("M/d", Locale.US);
        Date tmpDate = new Date();
        List<DailyBar> out = new ArrayList<>(days);
        for (int i = 0; i < days; i++) {
            DailyBar b = new DailyBar();
            tmpDate.setTime(dayStarts[i] + 12 * HOUR_MS);
            if (i == days - 1) {
                b.label = "Today";
            } else if (i >= days - 7) {
                b.label = wkFmt.format(tmpDate);
            } else {
                b.label = mdFmt.format(tmpDate);
            }
            b.sotHours = onMs[i] / (double) HOUR_MS;
            b.drainPctPerHour = computeBarDrainRate(onMs[i], measuredMs[i], onMah[i], onPct[i],
                    perPctMah, sensorSupported, preferPct);
            out.add(b);
        }
        return out;
    }

    private static double computeBarDrainRate(long onMs, long measuredMs, double onMah, double onPct,
                                              double perPctMah, boolean sensorSupported, boolean preferPct) {
        boolean haveMah = sensorSupported && measuredMs >= 5 * 60_000L && onMah > 0 && perPctMah > 0;
        boolean havePct = onMs >= 15 * 60_000L && onPct >= 1.0;
        if (preferPct) {
            return havePct ? onPct / (onMs / (double) HOUR_MS) : Double.NaN;
        }
        if (haveMah) {
            double ma = onMah / (measuredMs / (double) HOUR_MS);
            return ma / perPctMah;
        }
        return havePct ? onPct / (onMs / (double) HOUR_MS) : Double.NaN;
    }

    static void computeThermalAnalytics(DetailedData d, List<Db.TempSample> samples, long todayStart, long now) {
        long since7 = now - 7 * DAY_MS;
        long[] z7 = new long[4];
        long zTot7 = 0;
        long o40 = 0;
        long o43 = 0;
        long tot30 = 0;
        long todaySpan = 0;

        // Daily min/avg/max for 7D and weekly buckets (4 weeks) for 30D
        long[] days7 = recentDayStarts(todayStart, 7);
        double[] dMin = new double[7], dMax = new double[7], dSum = new double[7];
        long[] dDur = new long[7];
        Arrays.fill(dMin, Double.NaN);
        Arrays.fill(dMax, Double.NaN);

        long[] weekStarts = new long[4];
        for (int i = 0; i < 4; i++) {
            weekStarts[i] = dayStartOffset(todayStart, -27 + i * 7);
        }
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
            if (dt > 0) {
                tot30 += dt;
                long segEnd = cur.ts + dt;
                long ovStart = Math.max(cur.ts, todayStart);
                long ovEnd = Math.min(segEnd, now);
                if (ovEnd > ovStart) {
                    todaySpan += ovEnd - ovStart;
                }
                if (c >= 40.0) {
                    o40 += dt;
                }
                if (c >= 43.0) {
                    o43 += dt;
                }
                if (cur.ts >= since7) {
                    int zi = thermalZoneIndex(c);
                    z7[zi] += dt;
                    zTot7 += dt;
                }
            }
            if (cur.ts >= days7[0]) {
                int di = findDayBucket(days7, cur.ts);
                if (di >= 0 && di < 7) {
                    dMin[di] = Double.isNaN(dMin[di]) ? c : Math.min(dMin[di], c);
                    dMax[di] = Double.isNaN(dMax[di]) ? c : Math.max(dMax[di], c);
                    long w = Math.max(1L, dt);
                    dSum[di] += c * w;
                    dDur[di] += w;
                }
            }
            if (cur.ts >= weekStarts[0]) {
                int wi = findDayBucket(weekStarts, cur.ts);
                if (wi >= 0 && wi < 4) {
                    wMin[wi] = Double.isNaN(wMin[wi]) ? c : Math.min(wMin[wi], c);
                    wMax[wi] = Double.isNaN(wMax[wi]) ? c : Math.max(wMax[wi], c);
                    long w = Math.max(1L, dt);
                    wSum[wi] += c * w;
                    wDur[wi] += w;
                }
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
    static void markHealthOutliers(List<HealthPoint> pts) {
        markHealthOutliers(pts, 0);
    }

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
