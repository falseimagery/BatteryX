package com.batteryx;

import android.os.BatteryManager;
import android.os.SystemClock;

import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;

/** Turns stored history plus the engine's live state into a {@link Snapshot}. */
final class Stats {
    private static final long DAY_MS = 86_400_000L;
    private static final long HOUR_MS = 3_600_000L;
    private static final int FALLBACK_CAPACITY_MAH = 3000;
    /** Health confidence is the chance the true health lies within this many points of the shown average. */
    static final double CONFIDENCE_TOLERANCE_PCT = 2.0;
    /**
     * Screen-on confidence is how often past times shown were within this fraction of how long it really took.
     * ±20%: day-to-day use swings by more than ±10%, so at ±10% the figure only ever says "probably not";
     * at ±20% it sits near the middle, where it can show which use is predictable.
     */
    static final double SOT_TOLERANCE = 0.20;
    /**
     * Relative uncertainty (1 SD) of mAh per displayed % by where it came from, for the mA method's confidence.
     * The charge-measured capacity and the fuel gauge's: 3% for how differently the display maps % while charging
     * than while draining (the charge-measured one adds its own random error). Design capacity: 14%, the
     * root-mean-square error of using it for a battery anywhere from new to 80% health (0-25% too high). The
     * 3,000 mAh default: 35%. Measured discharge rests on its own data (see {@link #conversionSd}).
     */
    private static final double CONVERSION_SD_CHARGE_MAPPING = 0.03;
    private static final double CONVERSION_SD_UNVERIFIED_HEALTH = 0.08;
    private static final double CONVERSION_SD_DESIGN = 0.14;
    private static final double CONVERSION_SD_DEFAULT = 0.35;
    /** Windowed sums are rebuilt at least this often even when nothing new was written. */
    private static final long REFRESH_MS = 5 * 60_000L;
    /** Temperatures don't bump the revision, so today's figures are re-read this often. */
    private static final long TEMP_REFRESH_MS = 60_000L;
    /** Standby needs this much screen-off time before a rate is shown. */
    private static final long MIN_OFF_MS = 30 * 60_000L;

    static final int SOURCE_DISCHARGE = 0;
    static final int SOURCE_HEALTH = 1;
    static final int SOURCE_GAUGE = 2;
    static final int SOURCE_DESIGN = 3;
    static final int SOURCE_DEFAULT = 4;

    /** The engine's live state, copied under its lock so the rest runs without holding it. */
    private static final class Live {
        boolean haveBattery;
        int level;
        int status;
        int plugged;
        int voltageMv;
        boolean dualCell;
        int pairedCellScale;
        int nativeSohPct;
        boolean siliconCarbon;
        int tempDeciC;
        boolean tempReported;
        int phoneCycles;
        int firstPhoneCycles;
        long firstPhoneCyclesWall;
        boolean segOpen;
        boolean segScreenOn;
        long liveDur;
        long liveSleepMs;
        long segMs;
        double segMas;
        double segMasSinceLevel;
        double segPct;
        double segCcStartMah;
        boolean disOpen;
        long cycleStartWall;
        int cycleStartLevel;
        long cycleEstFullSotMs;
        boolean cycleEstChecked;
        long lastCycleStartWall;
        long lastCycleEndWall;
        int lastCycleStartLevel;
        long lastCycleEstFullSotMs;
        boolean chargeActive;
        int chStartLevel;
        boolean chFullSeen;
        boolean chargeStalled;
        double chPeakMa;
        double chStartTempC;
        double emaMa;
        boolean currentSupported;
        boolean gaugeTrusted;
        boolean gaugeJudged;
        GaugeTracker.Summary gaugeSummary;
        int designMah;
        int detectedDesignMah;
        long nowWall;

        static Live of(Engine e) {
            Live l = new Live();
            l.nowWall = System.currentTimeMillis();
            long now = SystemClock.elapsedRealtime();
            l.haveBattery = e.haveBattery;
            l.level = e.level;
            l.status = e.status;
            l.plugged = e.plugged;
            l.voltageMv = e.voltageMv;
            l.dualCell = e.dualCell;
            l.pairedCellScale = e.pairedCellScale;
            l.nativeSohPct = e.nativeSohPct;
            l.siliconCarbon = e.siliconCarbon;
            l.tempDeciC = e.tempDeciC;
            l.tempReported = e.tempReported;
            l.phoneCycles = e.phoneCycles;
            l.firstPhoneCycles = e.firstPhoneCycles;
            l.firstPhoneCyclesWall = e.firstPhoneCyclesWall;
            l.segOpen = e.segOpen;
            l.segScreenOn = e.segScreenOn;
            l.liveDur = e.segOpen ? Math.max(0, now - e.segStartElapsed) : 0;
            l.liveSleepMs = e.segOpen ? e.liveSegSleepMs(now) : 0;
            l.segMs = e.segMs;
            l.segMas = e.segMas;
            l.segMasSinceLevel = e.segMasSinceLevel;
            l.segPct = e.segPct;
            l.segCcStartMah = e.segCcStartMah;
            l.disOpen = e.disOpen;
            l.cycleStartWall = e.disOpen && e.cycleStartWall > 0 ? e.cycleStartWall : (e.disOpen ? e.disStartWall : -1);
            l.cycleStartLevel = e.disOpen && e.cycleStartWall > 0 ? e.cycleStartLevel : (e.disOpen ? e.disStartLevel : -1);
            l.cycleEstFullSotMs = e.cycleEstFullSotMs;
            l.cycleEstChecked = e.cycleEstChecked;
            l.lastCycleStartWall = e.lastCycleStartWall;
            l.lastCycleEndWall = e.lastCycleEndWall;
            l.lastCycleStartLevel = e.lastCycleStartLevel;
            l.lastCycleEstFullSotMs = e.lastCycleEstFullSotMs;
            l.chargeActive = e.chargeActive;
            l.chStartLevel = e.chStartLevel;
            l.chFullSeen = e.chFullSeen;
            l.chargeStalled = e.chargeStalled();
            l.chPeakMa = e.chPeakMa;
            l.chStartTempC = e.chStartTempC;
            l.emaMa = e.emaMa;
            l.currentSupported = e.currentSupported();
            l.gaugeTrusted = e.gaugeTrusted();
            l.gaugeJudged = e.gaugeJudged();
            l.designMah = e.designMah();
            l.detectedDesignMah = e.detectedDesignMah;
            l.gaugeSummary = e.gaugeTracker.evaluate(l.designMah, l.dualCell);
            return l;
        }
    }

    /** Database aggregates; never changed once built, so readers on any thread may share one. */
    private static final class Cache {
        final int revision;
        final long key;
        final long builtAt;
        final Db.Agg onSot;
        final Db.Agg offSot;
        final List<Db.Charge> charges;
        final long firstData;
        /** Fuel-gauge discharge pool (used when gaugeTrusted is true). */
        final Db.DischargeAgg gaugeDischarge;
        /** Current-sensor-only discharge pool (same sensor as charging, for surgical offset cross-check). */
        final Db.DischargeAgg currentDischarge;
        /** Screen-on segments of the backtest span plus one data window before it, to replay predictions over. */
        final Db.OnHistory onHistory;
        /** Learned 5%-SoC charge ETA profile for the current plug type (empty when unplugged). */
        final Db.ChargeEtaProfile etaProfile;
        /** Cycle screen-time segments since last charge (or last completed cycle while charging). */
        final long cycleStart;
        final long cycleEnd;
        final long fallbackCycleStart;
        final long fallbackCycleEnd;
        final Db.Agg cycleOn;
        final Db.Agg cycleOff;
        /** Screen-on segments in [start - sotWin, start] for locking pre-unplug Full SoT, or null if not needed. */
        final Db.Agg preCycleOn;

        Cache(Db db, Settings st, long nowWall, int revision, long key, boolean trusted, int plug,
              long cycleStart, long cycleEnd, boolean wantFallbackLast, boolean wantPre) {
            this.revision = revision;
            this.key = key;
            this.builtAt = nowWall;
            this.cycleStart = cycleStart;
            this.cycleEnd = cycleEnd;
            long sotWin = st.sotWindowMs();
            long healthSince = nowWall - st.healthWindowMs();
            onSot = db.sumSegments(true, nowWall - sotWin);
            offSot = db.sumSegments(false, nowWall - sotWin);
            charges = db.charges();
            firstData = db.firstDataWall();
            gaugeDischarge = trusted ? db.discharges(true, healthSince) : new Db.DischargeAgg();
            currentDischarge = db.discharges(false, healthSince);
            onHistory = db.screenOnHistory(nowWall - SotBacktest.spanMs(sotWin) - sotWin);
            etaProfile = plug != 0 ? db.chargeEtaProfile(plug) : new Db.ChargeEtaProfile();
            long effStart = cycleStart;
            long effEnd = cycleEnd;
            long fbStart = -1;
            long fbEnd = -1;
            if (effStart > 0) {
                if (effEnd > 0) {
                    cycleOn = db.sumSegmentsRange(true, effStart, effEnd);
                    cycleOff = db.sumSegmentsRange(false, effStart, effEnd);
                } else {
                    cycleOn = db.sumSegmentsSince(true, effStart);
                    cycleOff = db.sumSegmentsSince(false, effStart);
                }
            } else if (wantFallbackLast) {
                long[] ld = db.lastDischarge();
                if (ld != null && ld[0] > 0 && ld[1] >= ld[0]) {
                    fbStart = ld[0];
                    fbEnd = ld[1];
                    effStart = fbStart;
                    effEnd = fbEnd;
                    cycleOn = db.sumSegmentsRange(true, fbStart, fbEnd);
                    cycleOff = db.sumSegmentsRange(false, fbStart, fbEnd);
                } else {
                    cycleOn = new Db.Agg();
                    cycleOff = new Db.Agg();
                }
            } else {
                cycleOn = new Db.Agg();
                cycleOff = new Db.Agg();
            }
            this.fallbackCycleStart = fbStart;
            this.fallbackCycleEnd = fbEnd;
            this.preCycleOn = wantPre && effStart > 0
                    ? db.sumSegmentsBetweenEnds(true, effStart - sotWin, effStart) : null;
        }
    }

    /** Cached backtest result so 2-second UI refreshes don't replay months of history when nothing changed. */
    private static final class BacktestCache {
        final int revision;
        final long cacheKey;
        final long builtAt;
        final int level;
        final boolean fromPct;
        final double minY;
        final double horizon;
        final double conversionSd;
        final SotBacktest.Result result;

        BacktestCache(int revision, long cacheKey, long builtAt, int level, boolean fromPct, double minY,
                      double horizon, double conversionSd, SotBacktest.Result result) {
            this.revision = revision;
            this.cacheKey = cacheKey;
            this.builtAt = builtAt;
            this.level = level;
            this.fromPct = fromPct;
            this.minY = minY;
            this.horizon = horizon;
            this.conversionSd = conversionSd;
            this.result = result;
        }

        boolean matches(Cache c, int level, boolean fromPct, double minY, double horizon, double conversionSd) {
            return revision == c.revision && cacheKey == c.key && builtAt == c.builtAt && this.level == level
                    && this.fromPct == fromPct && Math.abs(this.minY - minY) <= 1e-9
                    && Math.abs(this.horizon - horizon) <= Math.max(1e-6, 1e-4 * horizon)
                    && Math.abs(this.conversionSd - conversionSd) <= 1e-4;
        }
    }

    /** Holds both discharge pools computed for this snapshot. */
    private static final class DischargePools {
        double primaryCap = -1;
        double primaryStepSd = Double.NaN;
        double primaryMa = Double.NaN;
        boolean primaryFromGauge;
        double currentCap = -1;
        double currentStepSd = Double.NaN;
        double currentMa = Double.NaN;
    }

    private static Cache cache;
    private static BacktestCache backtestCache;
    private static double[] todayTemps;
    private static long todayTempsAt;
    private static long todayTempsDay = -1;

    private Stats() {
    }

    /** Clears every cached aggregate (called on Erase All Data so stale readings vanish immediately). */
    static synchronized void reset() {
        cache = null;
        backtestCache = null;
        todayTemps = null;
        todayTempsAt = 0;
        todayTempsDay = -1;
        DetailedData.reset();
    }

    /** Minimum % gained for the partial-charge fallback when no sessions meet the user's strict threshold yet. */
    static final int PARTIAL_FALLBACK_PCT = 20;

    /** A charge counts toward health when it is not excluded, has a valid estimate, and gained at least the minimum. */
    static boolean countsForHealth(Db.Charge ch, int minChargePct) {
        return !ch.excluded && ch.capacity > 0 && ch.endLevel - ch.startLevel >= minChargePct;
    }

    /** Fallback qualification when zero strict charges exist yet (e.g. 80%-limit users or first days after install). */
    static boolean countsForHealthPartial(Db.Charge ch, int minChargePct) {
        if (ch.excluded) {
            return false;
        }
        int threshold = Math.min(minChargePct, PARTIAL_FALLBACK_PCT);
        return ch.capacity > 0 && ch.endLevel - ch.startLevel >= threshold;
    }

    private static synchronized Cache cache(Db db, Settings st, long nowWall, int rev, boolean trusted, int plug,
                                            long cycleStart, long cycleEnd, boolean wantFallbackLast, boolean wantPre) {
        long key = ((long) st.sotWindowDays() << 32) | ((long) st.healthWindowDays() << 8)
                | ((long) (plug & 0x3F) << 1) | (trusted ? 1 : 0);
        Cache c = cache;
        if (c != null && c.revision == rev && c.key == key && c.cycleStart == cycleStart && c.cycleEnd == cycleEnd
                && (!wantPre || c.preCycleOn != null || (cycleStart <= 0 && c.fallbackCycleStart <= 0))
                && nowWall >= c.builtAt && nowWall - c.builtAt < REFRESH_MS) {
            return c;
        }
        c = new Cache(db, st, nowWall, rev, key, trusted, plug, cycleStart, cycleEnd, wantFallbackLast, wantPre);
        cache = c;
        return c;
    }

    private static synchronized SotBacktest.Result runBacktestCached(Cache c, int level, boolean fromPct, long fromMs,
                                                                     long windowMs, double minX, double minY,
                                                                     double horizon, double minEarlyHorizon,
                                                                     double conversionSd) {
        BacktestCache bc = backtestCache;
        if (bc != null && bc.matches(c, level, fromPct, minY, horizon, conversionSd)) {
            return bc.result;
        }
        Db.OnHistory h = c.onHistory;
        SotBacktest.Result res = SotBacktest.run(h.end, fromPct ? h.wallH : h.measuredH, fromPct ? h.pct : h.mah,
                fromMs, windowMs, minX, minY, horizon, minEarlyHorizon, conversionSd, SOT_TOLERANCE);
        backtestCache = new BacktestCache(c.revision, c.key, c.builtAt, level, fromPct, minY, horizon, conversionSd, res);
        return res;
    }

    private static synchronized double[] todayTemps(Db db, long nowWall) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(nowWall);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long day = cal.getTimeInMillis();
        if (day != todayTempsDay || nowWall - todayTempsAt >= TEMP_REFRESH_MS || nowWall < todayTempsAt) {
            todayTemps = db.tempStats(day, nowWall);
            todayTempsAt = nowWall;
            todayTempsDay = day;
        }
        return todayTemps;
    }

    static Snapshot compute(Engine e) {
        Settings st = e.settings;
        Live l = null;
        Cache c = null;
        double ccNow = e.chargeCounterMah();
        // Live state and aggregates must describe the same moment, or a segment closing in between is counted
        // twice (or not at all).
        long cStart = -1;
        long cEnd = -1;
        boolean wantFallback = false;
        boolean wantPre = false;
        for (int attempt = 0; attempt < 3; attempt++) {
            int rev;
            synchronized (e) {
                rev = Db.REVISION.get();
                l = Live.of(e);
            }
            cStart = l.disOpen ? l.cycleStartWall : l.lastCycleStartWall;
            cEnd = l.disOpen ? -1L : l.lastCycleEndWall;
            wantFallback = !l.disOpen && cStart <= 0;
            wantPre = (l.disOpen && l.cycleStartWall > 0 && !l.cycleEstChecked && l.cycleEstFullSotMs <= 0)
                    || (!l.disOpen && (l.lastCycleStartWall <= 0 || l.lastCycleEstFullSotMs <= 0));
            c = cache(e.db, st, l.nowWall, rev, l.gaugeTrusted, l.plugged, cStart, cEnd, wantFallback, wantPre);
            if (Db.REVISION.get() == rev) {
                break;
            }
        }

        Snapshot s = new Snapshot();
        s.haveBattery = l.haveBattery;
        s.level = l.level;
        s.status = l.status;
        s.voltageMv = l.voltageMv;
        s.dualCell = l.dualCell;
        s.siliconCarbon = l.siliconCarbon;
        s.nativeSohPct = l.nativeSohPct;
        s.charging = l.plugged != 0;
        s.chargeStalled = l.chargeStalled;
        s.chargeFull = l.plugged != 0 && (l.chFullSeen
                || (l.level >= 100 && l.status == BatteryManager.BATTERY_STATUS_FULL));
        s.tempC = l.tempDeciC / 10f;
        s.tempReported = l.tempReported;
        s.phoneCycles = l.phoneCycles;
        s.currentSupported = l.currentSupported;
        s.designMah = l.designMah;
        s.detectedDesignMah = l.detectedDesignMah;
        s.liveMa = e.liveMa();
        s.liveWatts = Calc.watts(s.liveMa, l.voltageMv);
        double phaseMa = !Double.isNaN(l.emaMa) && l.emaMa > 0 ? l.emaMa : s.liveMa;
        s.chargePhase = Calc.chargePhase(s.charging, s.chargeFull, s.chargeStalled, s.level,
                phaseMa, l.chPeakMa, s.tempReported, s.tempC);
        if (s.charging && s.tempReported && !Double.isNaN(l.chStartTempC)) {
            s.chargeTempRiseC = s.tempC - l.chStartTempC;
        }

        gauge(s, e, l, ccNow);
        // If gauge trust just changed on this compute pass, rebuild cache once with the matching trust flag.
        if (s.gaugeTrusted != l.gaugeTrusted) {
            c = cache(e.db, st, l.nowWall, c.revision, s.gaugeTrusted, l.plugged, cStart, cEnd, wantFallback, wantPre);
        }
        // Precompute hardware cycle validity before health() so cycle-ceiling cross-checks have it immediately.
        double trackedCycles = 0;
        for (Db.Charge ch : c.charges) {
            trackedCycles += Math.max(0, ch.endLevel - ch.startLevel) / 100.0;
        }
        if (l.chargeActive) {
            trackedCycles += Math.max(0, l.level - l.chStartLevel) / 100.0;
        }
        s.phoneCyclesValid = l.phoneCycles > 0 || (l.phoneCycles == 0 && trackedCycles < 2.0);

        DischargePools pools = discharge(s, c, l, ccNow); // before health, which cross-checks against it
        health(s, c, l, st, pools);
        perPct(s, l, pools);
        if (s.charging && !s.chargeFull && !s.chargeStalled) {
            double rateMa = !Double.isNaN(l.emaMa) && l.emaMa > 0 ? l.emaMa : s.liveMa;
            s.chargeEtaMs = Calc.learnedChargeEtaMs(s.level, rateMa, s.perPctMah,
                    c.etaProfile.bucketMs, c.etaProfile.bucketMa);
        }
        sot(s, c, l, st);
        standby(s, c, l, ccNow);
        screenTime(s, e, c, l, st);
        wear(s, c, l, st);
        temperature(s, e, l);
        return s;
    }

    /**
     * What the fuel gauge's charge counter says now, and whether it is trusted as a real measurement. Uses the
     * multi-level {@link GaugeTracker} once mature (≥ 8 distinct levels), falling back to the single-point ≥ 80%
     * rule early after install.
     */
    private static void gauge(Snapshot s, Engine e, Live l, double ccNow) {
        GaugeTracker.Summary gt = l.gaugeSummary;
        if (gt != null) {
            s.gaugeDistinctLevels = gt.levels;
            s.gaugeSpreadPct = gt.spreadPct;
        }
        if (gt != null && gt.levels >= GaugeTracker.MIN_DISTINCT_LEVELS && gt.fullMah > 0) {
            s.fuelGaugeMah = gt.fullMah;
            s.fuelGaugeIsDesign = gt.reportsDesign;
            s.fuelGaugeUsable = gt.usable;
            e.rememberGaugeTrust(gt.usable);
            s.gaugeTrusted = gt.usable;
            return;
        }
        Calc.Gauge g = Calc.gauge(ccNow, l.level, s.designMah);
        if (g != null) {
            s.fuelGaugeMah = g.fullMah;
            s.fuelGaugeIsDesign = g.reportsDesign;
            s.fuelGaugeUsable = g.usable;
        }
        if (g != null && Calc.judgesGauge(l.level, l.gaugeJudged)) {
            e.rememberGaugeTrust(g.usable);
            s.gaugeTrusted = g.usable;
        } else {
            s.gaugeTrusted = l.gaugeTrusted;
        }
    }

    private static void health(Snapshot s, Cache c, Live l, Settings st, DischargePools pools) {
        long since = l.nowWall - st.healthWindowMs();
        int min = st.minChargePct();
        boolean allowHalf = l.dualCell || l.pairedCellScale == 2;

        // Detect whether CHARGE_COUNTER is level-computed (synthetic SOC × constant) across history or multi-level tracker.
        int allN = c.charges.size();
        double[] ccStarts = new double[allN];
        double[] ccEnds = new double[allN];
        int[] ccDeltas = new int[allN];
        for (int i = 0; i < allN; i++) {
            Db.Charge ch = c.charges.get(i);
            ccStarts[i] = ch.ccStartMah;
            ccEnds[i] = ch.ccEndMah;
            ccDeltas[i] = Math.max(0, ch.endLevel - ch.startLevel);
        }
        boolean ccSocDerived = (l.gaugeSummary != null
                && l.gaugeSummary.levels >= GaugeTracker.MIN_DISTINCT_LEVELS
                && l.gaugeSummary.reportsDesign)
                || Calc.isCounterLevelDerived(ccStarts, ccEnds, ccDeltas);
        s.ccSocDerived = ccSocDerived;

        List<Db.Charge> matching = new ArrayList<>();
        boolean usedPartial = false;
        int excludedCount = 0;
        for (Db.Charge ch : c.charges) {
            if (ch.end >= since && ch.excluded && ch.capacity > 0
                    && ch.endLevel - ch.startLevel >= Math.min(min, PARTIAL_FALLBACK_PCT)) {
                excludedCount++;
            }
            if (ch.end >= since && countsForHealth(ch, min) && Calc.plausible(ch.capacity, s.designMah, allowHalf)) {
                matching.add(ch);
            }
        }
        if (matching.isEmpty() && min > PARTIAL_FALLBACK_PCT) {
            for (Db.Charge ch : c.charges) {
                if (ch.end >= since && countsForHealthPartial(ch, min)
                        && Calc.plausible(ch.capacity, s.designMah, allowHalf)) {
                    matching.add(ch);
                }
            }
            usedPartial = !matching.isEmpty();
        }
        s.healthExcluded = excludedCount;

        int n = matching.size();
        double rawMedian = -1;
        int halfBandCount = 0;
        int bigHalfBandCount = 0;
        double chgMahSum = 0;
        double chgHoursSum = 0;
        if (n > 0) {
            double[] rawCaps = new double[n];
            for (int i = 0; i < n; i++) {
                Db.Charge ch = matching.get(i);
                rawCaps[i] = ch.capacity;
                if (s.designMah > 0) {
                    double ratio = ch.capacity / s.designMah;
                    if (ratio >= 0.35 && ratio <= 0.60) {
                        halfBandCount++;
                        if (ch.endLevel - ch.startLevel >= 80) {
                            bigHalfBandCount++;
                        }
                    }
                }
                if (ch.edgeMah > 0 && ch.edgeActiveMs > 0) {
                    chgMahSum += ch.edgeMah;
                    chgHoursSum += ch.edgeActiveMs / (double) HOUR_MS;
                } else if (ch.mah > 0 && ch.activeMs > 0) {
                    chgMahSum += ch.mah;
                    chgHoursSum += ch.activeMs / (double) HOUR_MS;
                }
            }
            rawMedian = Calc.median(rawCaps);
        } else if (pools.currentCap > 0) {
            rawMedian = pools.currentCap;
        }

        int cellScale = SensorNormalizer.inferCellScale(l.dualCell, l.pairedCellScale, rawMedian, s.designMah);
        if (cellScale == 1 && l.dualCell && s.designMah > 0 && (halfBandCount >= 4 || bigHalfBandCount >= 2)) {
            cellScale = 2;
        }
        s.cellScale = cellScale;

        // Normalize displayed discharge capacity into design space when dual-cell scaling is active.
        if (cellScale > 1 && !pools.primaryFromGauge && s.dischargeCapacityMah > 0) {
            s.dischargeCapacityMah *= cellScale;
        } else if (pools.primaryFromGauge && s.dischargeCapacityMah > 0 && l.gaugeSummary != null
                && l.gaugeSummary.cellScale > 1) {
            s.dischargeCapacityMah *= l.gaugeSummary.cellScale;
        }

        s.chargeMa = chgHoursSum > 0 ? chgMahSum / chgHoursSum : Double.NaN;

        List<Calc.HealthInput> inputs = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Db.Charge ch = matching.get(i);
            Calc.HealthInput in = new Calc.HealthInput();
            in.endWall = ch.end;
            in.startLevel = ch.startLevel;
            in.endLevel = ch.endLevel;
            in.durMs = ch.durMs;
            in.bypassMs = ch.bypassMs;
            in.capacityMah = ch.capacity;
            in.intCapacityMah = ch.intCapacity;
            in.ccStartMah = ch.ccStartMah;
            in.ccEndMah = ch.ccEndMah;
            inputs.add(in);
        }

        Calc.HealthSessionResult sr = Calc.evaluateHealthSessions(inputs, s.designMah, cellScale, usedPartial);
        s.measuredCapacityMah = sr.capacityMah;
        s.measuredHealthPct = sr.healthPct;
        s.healthSamples = sr.sessionsUsed;
        s.healthInlierSessions = sr.sessionsInlier;
        s.healthOutliers = sr.outliersRejected;
        s.healthUsedCleanOnly = sr.usedCleanOnly;
        s.healthScatterPct = !Double.isNaN(sr.maxRelDev) ? sr.maxRelDev * 100.0 : Double.NaN;
        s.healthSePct = sr.spreadSePct;
        if (sr.sessionsUsed > 0) {
            double spreadFrac = Double.isNaN(sr.maxRelDev) ? Calc.PRIOR_SCATTER : Math.max(0.01, sr.maxRelDev);
            s.healthRandomRelSe = spreadFrac / Math.sqrt(sr.sessionsUsed);
            if (!Double.isNaN(sr.healthPct)) {
                s.healthRandomSePct = s.healthRandomRelSe * sr.healthPct;
            }
        }

        // Purely informational charge-vs-discharge cross-check (never shifts headline health capacity).
        if (sr.capacityMah > 0 && s.dischargeCapacityMah > 0) {
            s.healthCrossDiff = (sr.capacityMah - s.dischargeCapacityMah) / sr.capacityMah;
            double chance = (Double.isNaN(s.healthRandomRelSe) ? 0.02 : s.healthRandomRelSe);
            double disSd = Double.isNaN(s.dischargeStepRelSd) ? 0.02 : s.dischargeStepRelSd;
            double var = chance * chance + disSd * disSd;
            s.healthCrossExcess = Math.sqrt(Math.max(0, s.healthCrossDiff * s.healthCrossDiff - var));
        }

        // Corroboration boost: when a verified coulomb accumulator agrees within 3% of calibrating sessions,
        // promote session confidence from Calibrating to Estimated.
        int sessionTier = sr.confidenceTier;
        double sessionConfPct = sr.confidencePct;
        if (sessionTier == Calc.HEALTH_CONF_CALIBRATING
                && l.gaugeSummary != null && l.gaugeSummary.coulombAccumulator && l.gaugeSummary.healthEligible
                && !ccSocDerived && !Double.isNaN(sr.healthPct)
                && Math.abs(l.gaugeSummary.impliedOverDesign * 100.0 - sr.healthPct) <= 3.0) {
            sessionTier = Calc.HEALTH_CONF_ESTIMATED;
            sessionConfPct = Math.max(sessionConfPct, 78.0);
        }

        // Priority 1: Android 14+ OEM native State of Health (1..99%, stubs excluded by SensorNormalizer).
        if (s.nativeSohPct > 0 && s.designMah > 0) {
            s.healthPct = s.nativeSohPct;
            s.healthCapacityMah = s.designMah * (s.nativeSohPct / 100.0);
            s.healthSource = Snapshot.HEALTH_SRC_OS;
            s.healthConfidenceTier = Calc.HEALTH_CONF_VERIFIED;
            s.healthConfidencePct = 95.0;
            return;
        }

        // Priority 2: Mature multi-level real CHARGE_COUNTER fallback / cycle-count override.
        if (Calc.shouldPreferGaugeHealth(sr.healthPct, sr.sessionsUsed, sessionTier, l.gaugeSummary,
                ccSocDerived, s.phoneCyclesValid, l.phoneCycles)) {
            s.healthCapacityMah = l.gaugeSummary.fullMah;
            s.healthPct = Math.min(Calc.HEALTH_MAX_DISPLAY_PCT, l.gaugeSummary.fullMah / s.designMah * 100.0);
            s.healthSource = Snapshot.HEALTH_SRC_GAUGE;
            s.healthConfidenceTier = l.gaugeSummary.coulombAccumulator
                    ? Calc.HEALTH_CONF_VERIFIED : Calc.HEALTH_CONF_ESTIMATED;
            s.healthConfidencePct = l.gaugeSummary.coulombAccumulator ? 90.0 : 80.0;
            return;
        }

        // Priority 3: Measured charge-session %-weighted median (latest 5 clean/inlier sessions).
        if (sr.capacityMah > 0) {
            s.healthCapacityMah = sr.capacityMah;
            s.healthPct = sr.healthPct;
            s.healthSource = usedPartial ? Snapshot.HEALTH_SRC_CHARGES_PARTIAL : Snapshot.HEALTH_SRC_CHARGES;
            s.healthConfidenceTier = sessionTier;
            s.healthConfidencePct = sessionConfPct;
        }
    }

    /**
     * Capacity from discharging inside the health window. Builds both the current-sensor-only pool (for the
     * same-sensor offset cross-check) and, when the fuel gauge is trusted, the charge-counter pool (which covers
     * deep sleep too and sets mAh per displayed %).
     */
    private static DischargePools discharge(Snapshot s, Cache c, Live l, double ccNow) {
        DischargePools p = new DischargePools();
        boolean allowHalf = l.dualCell || l.pairedCellScale == 2;

        // Current-sensor-only pool
        double curMah = c.currentDischarge.measuredMah;
        double curPct = c.currentDischarge.measuredPct;
        int curRuns = c.currentDischarge.runs;
        double curHours = c.currentDischarge.hours;
        if (l.segOpen && l.segPct <= 0 && s.currentSupported && l.segMas > 0 && l.segMs > 0 && l.liveDur > 0
                && l.segMs >= l.liveDur * Calc.MIN_COVERAGE) {
            curMah += l.segMas / 3600.0 * l.liveDur / l.segMs;
            curPct += -l.segPct;
            curRuns++;
            curHours += l.liveDur / (double) HOUR_MS;
        }
        p.currentMa = curHours > 0 ? curMah / curHours : Double.NaN;
        p.currentCap = Calc.dischargeCapacity(curMah, curPct, s.designMah, allowHalf);
        p.currentStepSd = Calc.stepUncertainty(curRuns, curPct);

        // Primary pool: fuel gauge when trusted, else current sensor
        double mah;
        double pct;
        int runs;
        double hours;
        if (s.gaugeTrusted) {
            mah = c.gaugeDischarge.measuredMah;
            pct = c.gaugeDischarge.measuredPct;
            runs = c.gaugeDischarge.runs;
            hours = c.gaugeDischarge.hours;
            if (l.segOpen && l.segPct <= 0 && l.segCcStartMah >= 0 && ccNow >= 0) {
                mah += l.segCcStartMah - ccNow;
                pct += -l.segPct;
                runs++;
                hours += l.liveDur / (double) HOUR_MS;
            }
            p.primaryFromGauge = true;
        } else {
            mah = curMah;
            pct = curPct;
            runs = curRuns;
            hours = curHours;
            p.primaryFromGauge = false;
        }

        s.dischargeMeasuredMah = mah;
        s.dischargeMeasuredPct = pct;
        s.dischargeRuns = runs;
        s.dischargeMa = hours > 0 ? mah / hours : Double.NaN;
        s.dischargeCapacityMah = Calc.dischargeCapacity(mah, pct, s.designMah, allowHalf);
        s.dischargeStepRelSd = Calc.stepUncertainty(runs, pct);
        p.primaryCap = s.dischargeCapacityMah;
        p.primaryStepSd = s.dischargeStepRelSd;
        p.primaryMa = s.dischargeMa;
        return p;
    }

    /**
     * mAh one displayed % is worth in current-sensor space (matching {@code drainMa} and charging {@code liveMa}),
     * dividing design-space capacities by {@code s.cellScale} on 2S/2P dual-cell packs so SoT and ETA stay exact.
     */
    private static void perPct(Snapshot s, Live l, DischargePools pools) {
        double scale = Math.max(1, s.cellScale);
        double cap;
        if (s.dischargeCapacityMah > 0) {
            cap = s.dischargeCapacityMah / scale;
            s.perPctSource = SOURCE_DISCHARGE;
        } else if (s.healthCapacityMah > 0) {
            cap = s.healthCapacityMah / scale;
            s.perPctSource = SOURCE_HEALTH;
        } else if (s.fuelGaugeUsable) {
            cap = s.fuelGaugeMah / scale;
            s.perPctSource = SOURCE_GAUGE;
        } else if (s.designMah > 0) {
            cap = s.designMah / scale;
            s.perPctSource = SOURCE_DESIGN;
        } else {
            cap = FALLBACK_CAPACITY_MAH;
            s.perPctSource = SOURCE_DEFAULT;
        }
        s.perPctMah = cap / 100.0;
    }

    private static void sot(Snapshot s, Cache c, Live l, Settings st) {
        boolean liveOn = l.segOpen && l.segScreenOn;
        s.onMsWindow = c.onSot.ms + (liveOn ? l.segMs : 0);
        s.onDurWindow = c.onSot.durMs + (liveOn ? l.liveDur : 0);
        s.onMahWindow = (c.onSot.mas + (liveOn ? l.segMas : 0)) / 3600.0;
        s.onPctWindow = Math.max(0, -(c.onSot.pct + (liveOn ? l.segPct : 0)));
        Calc.Sot r = Calc.sot(s.onMsWindow, s.onMahWindow, s.onDurWindow, s.onPctWindow, s.currentSupported,
                st.sotMethod() == Settings.METHOD_PCT, s.perPctMah, s.level);
        s.drainMa = r.drainMa;
        s.pctPerHour = r.pctPerHour;
        s.sotFromPct = r.fromPct;
        s.sotEtaMs = r.etaMs;
        s.fullSotMs = r.fullMs;
        if (r.etaMs < 0) {
            return;
        }
        // How often this rule's past predictions were right (see SotBacktest), for the battery left now.
        boolean pct = r.fromPct;
        s.sotConversionRelSd = pct ? 0 : conversionSd(s);
        double minY = pct ? (s.currentSupported ? Calc.MIN_SOT_PCT : Calc.MIN_SOT_PCT_NO_SENSOR) : 1e-9;
        long winMs = st.sotWindowMs();
        long fromMs = l.nowWall - SotBacktest.spanMs(winMs);
        double horizon = pct ? s.level : s.level * s.perPctMah;
        double minEarlyHorizon = pct ? 15.0 : 15.0 * s.perPctMah;
        SotBacktest.Result b = runBacktestCached(c, s.level, pct, fromMs, winMs, Calc.MIN_ON_MS / (double) HOUR_MS,
                minY, horizon, minEarlyHorizon, s.sotConversionRelSd);
        s.sotConfidencePct = b.confidencePct;
        s.sotChecks = b.origins;
        s.sotIndependentChecks = b.independent;
        s.sotOutcomeIndependentChecks = b.outcomeIndependent;
        s.sotEarlyConfidence = b.earlyMode;
        s.sotHorizonUsed = b.horizonUsed;
        s.sotHitPct = b.hitFraction * 100.0;
        s.sotHitLowPct = b.lowPct;
        s.sotHitHighPct = b.highPct;
    }

    /**
     * Relative uncertainty of the screen-on time from mAh per displayed %. Measured discharge: its whole-% step
     * uncertainty (see {@link Calc#stepUncertainty}), and what the current-reading offset the health cross-check
     * implies does to the time: clamped to a physically plausible range so slow chargers can't blow it up.
     */
    static double conversionSd(Snapshot s) {
        switch (s.perPctSource) {
            case SOURCE_DISCHARGE:
                double offset;
                if (!s.gaugeTrusted && !Double.isNaN(s.healthOffsetMa) && s.dischargeMa > 0 && s.drainMa > 0) {
                    double clampedOffset = Math.max(-Calc.MAX_OFFSET_MA, Math.min(Calc.MAX_OFFSET_MA, s.healthOffsetMa));
                    offset = Math.min(0.25, Math.abs(clampedOffset * (1 / s.dischargeMa - 1 / s.drainMa)));
                    if (!Double.isNaN(s.healthCrossExcess)) {
                        offset = Math.max(offset, s.healthCrossExcess);
                    }
                } else if (!Double.isNaN(s.healthCrossExcess)) {
                    offset = s.healthCrossExcess;
                } else {
                    offset = CONVERSION_SD_CHARGE_MAPPING;
                }
                return Math.hypot(s.dischargeStepRelSd, offset);
            case SOURCE_HEALTH:
                double randSe = Double.isNaN(s.healthRandomRelSe) ? Calc.PRIOR_SCATTER : s.healthRandomRelSe;
                if (!Double.isNaN(s.healthMethodBias)) {
                    double sys = Math.hypot(s.healthMethodBias,
                            Double.isNaN(s.healthMethodShift) ? 0 : s.healthMethodShift);
                    return Math.hypot(Math.hypot(randSe, CONVERSION_SD_CHARGE_MAPPING), sys);
                }
                return Math.hypot(randSe, CONVERSION_SD_UNVERIFIED_HEALTH);
            case SOURCE_GAUGE:
                return CONVERSION_SD_CHARGE_MAPPING;
            case SOURCE_DESIGN:
                return CONVERSION_SD_DESIGN;
            default:
                return CONVERSION_SD_DEFAULT;
        }
    }

    /**
     * Screen-off drain. With a trusted fuel gauge its counter drop is exact mAh over the whole screen-off time,
     * deep sleep included; otherwise the % drop, once enough has accumulated to be more than rounding.
     */
    private static void standby(Snapshot s, Cache c, Live l, double ccNow) {
        boolean liveOff = l.segOpen && !l.segScreenOn;
        long offDur = c.offSot.durMs + (liveOff ? l.liveDur : 0);
        long offMs = c.offSot.ms + (liveOff ? l.segMs : 0);
        double offAwakeMah = (c.offSot.mas + (liveOff ? l.segMas : 0)) / 3600.0;
        double offPct = Math.max(0, -(c.offSot.pct + (liveOff ? l.segPct : 0)));
        s.offDurWindow = offDur;
        long sleepDur = c.offSot.sleepDurMs + (liveOff ? l.liveDur : 0);
        long sleepMs = c.offSot.sleepMs + (liveOff ? l.liveSleepMs : 0);
        if (sleepDur >= 10 * 60_000L) {
            s.deepSleepFraction = Math.max(0.0, Math.min(1.0, sleepMs / (double) sleepDur));
        } else if (s.currentSupported && offDur >= 10 * 60_000L) {
            s.deepSleepFraction = Math.max(0.0, Math.min(1.0, (offDur - offMs) / (double) offDur));
        }
        boolean resolved = false;
        if (s.gaugeTrusted) {
            double ccMah = c.offSot.ccMah;
            long ccDur = c.offSot.ccDurMs;
            if (liveOff && l.liveDur >= Db.MIN_OFF_CC_MS && l.segCcStartMah >= 0 && ccNow >= 0) {
                ccMah += l.segCcStartMah - ccNow;
                ccDur += l.liveDur;
            }
            if (ccDur >= MIN_OFF_MS && ccMah > 0) {
                double gaugeScale = l.gaugeSummary != null && l.gaugeSummary.cellScale > 1
                        ? l.gaugeSummary.cellScale : 1.0;
                double ccSensorMah = ccMah * gaugeScale / Math.max(1, s.cellScale);
                s.offMa = ccSensorMah / (ccDur / (double) HOUR_MS);
                s.offPctPerHour = s.perPctMah > 0 ? s.offMa / s.perPctMah : Double.NaN;
                s.offFromGauge = true;
                resolved = true;
            }
        }
        if (!resolved && offDur >= MIN_OFF_MS && (offPct >= 2 || offDur >= 6 * HOUR_MS)) {
            s.offPctPerHour = offPct / (offDur / (double) HOUR_MS);
            s.offMa = s.offPctPerHour * s.perPctMah;
        }
        if (s.currentSupported) {
            long effectiveSleepMs = !Double.isNaN(s.deepSleepFraction)
                    ? Math.round(offDur * s.deepSleepFraction) : 0;
            double[] split = Calc.standbySplit(offDur, effectiveSleepMs, offMs, offAwakeMah, s.offMa);
            s.offAwakeMa = split[0];
            s.deepSleepMa = split[1];
        }
    }

    /**
     * Screen-on time since the last charge compared against BatteryX's estimated screen-on time for the active
     * screen-on battery percentage actually used. Locks the pre-unplug Full SoT baseline once per cycle so the
     * rolling window cannot retroactively adjust to match the current cycle.
     */
    private static void screenTime(Snapshot s, Engine e, Cache c, Live l, Settings st) {
        boolean isLast;
        long startWall;
        long endWall;
        int startLevel;
        long lockedEstMs;
        if (l.disOpen && l.cycleStartWall > 0) {
            isLast = false;
            startWall = l.cycleStartWall;
            endWall = -1L;
            startLevel = l.cycleStartLevel;
            lockedEstMs = l.cycleEstFullSotMs;
        } else if (l.lastCycleStartWall > 0 && l.lastCycleEndWall >= l.lastCycleStartWall) {
            isLast = true;
            startWall = l.lastCycleStartWall;
            endWall = l.lastCycleEndWall;
            startLevel = l.lastCycleStartLevel;
            lockedEstMs = l.lastCycleEstFullSotMs;
        } else if (c.fallbackCycleStart > 0 && c.fallbackCycleEnd >= c.fallbackCycleStart) {
            isLast = true;
            startWall = c.fallbackCycleStart;
            endWall = c.fallbackCycleEnd;
            startLevel = -1;
            lockedEstMs = -1L;
        } else {
            return;
        }

        boolean liveOn = !isLast && l.segOpen && l.segScreenOn;
        boolean liveOff = !isLast && l.segOpen && !l.segScreenOn;
        long onDurMs = c.cycleOn.durMs + (liveOn ? l.liveDur : 0);
        long offDurMs = c.cycleOff.durMs + (liveOff ? l.liveDur : 0);
        double onPct = Math.max(0.0, -(c.cycleOn.pct + (liveOn ? l.segPct : 0)));
        double offPct = Math.max(0.0, -(c.cycleOff.pct + (liveOff ? l.segPct : 0)));

        long estFullMs = lockedEstMs;
        boolean estLocked = lockedEstMs > 0;
        if (estFullMs <= 0 && c.preCycleOn != null) {
            Calc.Sot preSot = Calc.sot(c.preCycleOn.ms, c.preCycleOn.mas / 3600.0, c.preCycleOn.durMs,
                    Math.max(0.0, -c.preCycleOn.pct), s.currentSupported,
                    st.sotMethod() == Settings.METHOD_PCT, s.perPctMah, 100);
            if (preSot.fullMs > 0) {
                estFullMs = preSot.fullMs;
                estLocked = true;
            }
            if (!isLast && !l.cycleEstChecked) {
                e.lockCycleEstimate(startWall, estFullMs, true);
            } else if (isLast && startWall == l.lastCycleStartWall && estFullMs > 0) {
                e.lockCycleEstimate(startWall, estFullMs, true);
            }
        }
        if (estFullMs <= 0 && s.fullSotMs > 0) {
            estFullMs = s.fullSotMs;
            estLocked = false;
        }

        double liveSubPct = 0.0;
        if (liveOn && !s.sotFromPct && s.currentSupported && s.perPctMah > 0 && l.segMasSinceLevel > 0) {
            liveSubPct = (l.segMasSinceLevel / 3600.0) / s.perPctMah;
        }

        Calc.ScreenTimeAccuracy r = Calc.screenTimeAccuracy(onDurMs, offDurMs, onPct, offPct, liveSubPct, estFullMs);
        s.cycleAvailable = true;
        s.cycleIsLast = isLast;
        s.cycleEstLocked = estLocked;
        s.cycleStartWall = startWall;
        s.cycleEndWall = endWall;
        s.cycleStartLevel = startLevel;
        s.cycleOnMs = r.actualOnMs;
        s.cycleOffMs = r.offMs;
        s.cycleActivePctUsed = r.activePctUsed;
        s.cycleActiveDisplayedPct = r.activeDisplayedPct;
        s.cycleStandbyPctUsed = r.standbyPctUsed;
        s.cycleEstFullSotMs = r.estFullSotMs;
        s.cycleEstForUsedMs = r.estForUsedMs;
        s.cycleDiffMs = r.diffMs;
        s.cycleSignedRelDiff = r.signedRelDiff;
        s.cycleAccuracyPct = r.accuracyPct;
        s.cycleAccuracyGrade = r.grade;
    }

    private static void wear(Snapshot s, Cache c, Live l, Settings st) {
        double total = 0;
        double wearTotal = 0;
        for (Db.Charge ch : c.charges) {
            total += Math.max(0, ch.endLevel - ch.startLevel) / 100.0;
            wearTotal += Calc.wearCycles(ch.startLevel, ch.endLevel, l.siliconCarbon, ch.tempC);
        }
        if (l.chargeActive) {
            total += Math.max(0, l.level - l.chStartLevel) / 100.0;
            double liveTemp = l.tempReported ? l.tempDeciC / 10.0 : Double.NaN;
            wearTotal += Calc.wearCycles(l.chStartLevel, l.level, l.siliconCarbon, liveTemp);
        }
        s.cyclesTotal = total;
        s.wearCyclesTotal = wearTotal;
        if (wearTotal > 0.01 && total > 0) {
            s.chargeEfficiency = total / wearTotal;
        }
        // Guard against Android 14+ HAL stubs that permanently report EXTRA_CYCLE_COUNT = 0.
        s.phoneCyclesValid = l.phoneCycles > 0 || (l.phoneCycles == 0 && total < 2.0);
        s.firstDataWall = c.firstData;

        // Prefer hardware cycle-counter delta when available over at least 7 days (captures powered-off charges),
        // falling back to BatteryX's observed cycle pace since first data.
        if (s.phoneCyclesValid && l.firstPhoneCycles >= 0 && l.firstPhoneCyclesWall > 0
                && l.phoneCycles > l.firstPhoneCycles) {
            double hwDays = (l.nowWall - l.firstPhoneCyclesWall) / (double) DAY_MS;
            if (hwDays >= 7) {
                s.cyclesPerDay = (l.phoneCycles - l.firstPhoneCycles) / hwDays;
            }
        }
        if (c.firstData >= 0) {
            double spanDays = (l.nowWall - c.firstData) / (double) DAY_MS;
            if (spanDays >= 1) {
                if (Double.isNaN(s.cyclesPerDay)) {
                    s.cyclesPerDay = total / spanDays;
                }
                s.wearCyclesPerDay = wearTotal / spanDays;
            }
        }

        // Only project "80% health in" once battery health has actually been measured from charges, so noisy
        // early discharges don't show a projection while Battery Health still reads "Learning".
        if (!Double.isNaN(s.healthPct)) {
            s.ratedDaysTo80 = Calc.daysTo80(s.healthPct, s.cyclesPerDay, st.ratedCycles());
        }

        if (s.designMah > 0) {
            int min = st.minChargePct();
            boolean allowHalf = l.dualCell || l.pairedCellScale == 2;
            boolean halfScale = s.cellScale == 2;
            List<Db.Charge> pts = new ArrayList<>();
            List<Db.Charge> warm = new ArrayList<>();
            for (Db.Charge ch : c.charges) {
                if (countsForHealth(ch, min) && Calc.plausible(ch.capacity, s.designMah, allowHalf)
                        && !Calc.isBoundPinned(ch.capacity, s.designMah, halfScale)) {
                    pts.add(ch);
                    if (!Double.isNaN(ch.tempC)) {
                        warm.add(ch);
                    }
                }
            }
            double scale = Math.max(1, s.cellScale);
            // Only prefer the temperature-adjusted subset when it has enough points AND spans at least 30 days;
            // otherwise fall back to all valid charges so older history isn't thrown away.
            Calc.LineFit warmFit = warm.size() >= 6 ? trend(warm, true, s.designMah, scale) : null;
            Calc.LineFit fit;
            if (warmFit != null && warmFit.spanDays >= 30) {
                fit = warmFit;
                s.trendWithTemperature = true;
            } else {
                fit = trend(pts, false, s.designMah, scale);
                s.trendWithTemperature = false;
            }
            s.trendPoints = fit != null ? fit.n : pts.size();
            if (fit != null) {
                s.trendSpanDays = fit.spanDays;
                s.trendSlopePerDay = fit.slopePerDay;
                s.trendSlopeSePerDay = fit.slopeSePerDay;
                s.trendPerDegree = fit.perDegree;
                s.trendPrecise = fit.precise();
            }
            s.trendDaysTo80 = Calc.trendDaysTo80(fit, l.nowWall);
        }
        // A measured decline beats the rated assumption once there is one.
        if (s.trendDaysTo80 >= 0) {
            s.daysTo80 = s.trendDaysTo80;
            s.wearFromTrend = true;
        } else {
            s.daysTo80 = s.ratedDaysTo80;
            s.wearFromTrend = false;
        }
    }

    /** Robust health trend through these charges (health points, scaled), with their temperatures or without. */
    private static Calc.LineFit trend(List<Db.Charge> pts, boolean withTemp, int designMah, double scale) {
        int n = pts.size();
        double[] x = new double[n];
        double[] y = new double[n];
        double[] t = withTemp ? new double[n] : null;
        for (int i = 0; i < n; i++) {
            Db.Charge ch = pts.get(i);
            x[i] = ch.end;
            y[i] = ch.capacity * scale / designMah * 100.0;
            if (withTemp) {
                t[i] = ch.tempC;
            }
        }
        return Calc.LineFit.ofRobust(x, y, t);
    }

    private static void temperature(Snapshot s, Engine e, Live l) {
        double[] t = todayTemps(e.db, l.nowWall);
        double min = t != null ? t[0] : Double.NaN;
        double avg = t != null ? t[1] : Double.NaN;
        double max = t != null ? t[2] : Double.NaN;
        if (l.tempReported) {
            // The live reading may be newer than the last logged sample.
            double now = l.tempDeciC / 10.0;
            min = Double.isNaN(min) ? now : Math.min(min, now);
            max = Double.isNaN(max) ? now : Math.max(max, now);
            if (Double.isNaN(avg)) {
                avg = now;
            }
        }
        s.todayMinC = min;
        s.todayAvgC = avg;
        s.todayMaxC = max;
    }
}
