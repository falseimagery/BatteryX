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
        int tempDeciC;
        boolean tempReported;
        int phoneCycles;
        int firstPhoneCycles;
        long firstPhoneCyclesWall;
        boolean segOpen;
        boolean segScreenOn;
        long liveDur;
        long segMs;
        double segMas;
        double segPct;
        double segCcStartMah;
        boolean chargeActive;
        int chStartLevel;
        boolean chFullSeen;
        boolean chargeStalled;
        double emaMa;
        boolean currentSupported;
        boolean gaugeTrusted;
        boolean gaugeJudged;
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
            l.tempDeciC = e.tempDeciC;
            l.tempReported = e.tempReported;
            l.phoneCycles = e.phoneCycles;
            l.firstPhoneCycles = e.firstPhoneCycles;
            l.firstPhoneCyclesWall = e.firstPhoneCyclesWall;
            l.segOpen = e.segOpen;
            l.segScreenOn = e.segScreenOn;
            l.liveDur = e.segOpen ? Math.max(0, now - e.segStartElapsed) : 0;
            l.segMs = e.segMs;
            l.segMas = e.segMas;
            l.segPct = e.segPct;
            l.segCcStartMah = e.segCcStartMah;
            l.chargeActive = e.chargeActive;
            l.chStartLevel = e.chStartLevel;
            l.chFullSeen = e.chFullSeen;
            l.chargeStalled = e.chargeStalled();
            l.emaMa = e.emaMa;
            l.currentSupported = e.currentSupported();
            l.gaugeTrusted = e.gaugeTrusted();
            l.gaugeJudged = e.gaugeJudged();
            l.designMah = e.designMah();
            l.detectedDesignMah = e.detectedDesignMah;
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

        Cache(Db db, Settings st, long nowWall, int revision, long key, boolean trusted) {
            this.revision = revision;
            this.key = key;
            this.builtAt = nowWall;
            long sotWin = st.sotWindowMs();
            long healthSince = nowWall - st.healthWindowMs();
            onSot = db.sumSegments(true, nowWall - sotWin);
            offSot = db.sumSegments(false, nowWall - sotWin);
            charges = db.charges();
            firstData = db.firstDataWall();
            gaugeDischarge = trusted ? db.discharges(true, healthSince) : new Db.DischargeAgg();
            currentDischarge = db.discharges(false, healthSince);
            onHistory = db.screenOnHistory(nowWall - SotBacktest.spanMs(sotWin) - sotWin);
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

    /** A charge counts toward health when it has a valid estimate and gained at least the minimum in one go. */
    static boolean countsForHealth(Db.Charge ch, int minChargePct) {
        return ch.capacity > 0 && ch.endLevel - ch.startLevel >= minChargePct;
    }

    private static synchronized Cache cache(Db db, Settings st, long nowWall, int rev, boolean trusted) {
        long key = ((long) st.sotWindowDays() << 32) | ((long) st.healthWindowDays() << 1) | (trusted ? 1 : 0);
        Cache c = cache;
        if (c != null && c.revision == rev && c.key == key && nowWall >= c.builtAt && nowWall - c.builtAt < REFRESH_MS) {
            return c;
        }
        c = new Cache(db, st, nowWall, rev, key, trusted);
        cache = c;
        return c;
    }

    private static synchronized SotBacktest.Result runBacktestCached(Cache c, int level, boolean fromPct, long fromMs,
                                                                     long windowMs, double minX, double minY,
                                                                     double horizon, double conversionSd) {
        BacktestCache bc = backtestCache;
        if (bc != null && bc.matches(c, level, fromPct, minY, horizon, conversionSd)) {
            return bc.result;
        }
        Db.OnHistory h = c.onHistory;
        SotBacktest.Result res = SotBacktest.run(h.end, fromPct ? h.wallH : h.measuredH, fromPct ? h.pct : h.mah,
                fromMs, windowMs, minX, minY, horizon, conversionSd, SOT_TOLERANCE);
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
        for (int attempt = 0; attempt < 3; attempt++) {
            int rev;
            synchronized (e) {
                rev = Db.REVISION.get();
                l = Live.of(e);
            }
            c = cache(e.db, st, l.nowWall, rev, l.gaugeTrusted);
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

        gauge(s, e, l, ccNow);
        // If gauge trust just changed on this compute pass, rebuild cache once with the matching trust flag.
        if (s.gaugeTrusted != l.gaugeTrusted) {
            c = cache(e.db, st, l.nowWall, c.revision, s.gaugeTrusted);
        }
        DischargePools pools = discharge(s, c, l, ccNow); // before health, which is cross-checked against it
        health(s, c, l, st, pools);
        perPct(s);
        if (s.charging && !s.chargeFull && !s.chargeStalled) {
            double rateMa = !Double.isNaN(l.emaMa) && l.emaMa > 0 ? l.emaMa : s.liveMa;
            s.chargeEtaMs = Calc.chargeEtaMs(s.level, rateMa, s.perPctMah);
        }
        sot(s, c, l, st);
        standby(s, c, l, ccNow);
        wear(s, c, l, st);
        temperature(s, e, l);
        return s;
    }

    /**
     * What the fuel gauge's charge counter says now, and whether it is trusted as a real measurement. The verdict
     * is remembered (see {@link Calc#judgesGauge}), so drained-mAh figures keep one method as the level falls.
     */
    private static void gauge(Snapshot s, Engine e, Live l, double ccNow) {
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
        List<double[]> rows = new ArrayList<>();
        double edgeMah = 0;
        double edgeHours = 0;
        for (Db.Charge ch : c.charges) {
            if (ch.end >= since && countsForHealth(ch, min)) {
                // Weight by actual measured edge span when known, falling back to whole-charge % gained.
                double w = ch.edgeFrom >= 0 && ch.edgeTo > ch.edgeFrom
                        ? (ch.edgeTo - ch.edgeFrom) : (ch.endLevel - ch.startLevel);
                rows.add(new double[]{ch.capacity, w});
                if (ch.edgeMah > 0 && ch.edgeActiveMs > 0) {
                    edgeMah += ch.edgeMah;
                    edgeHours += ch.edgeActiveMs / (double) HOUR_MS;
                }
            }
        }
        int n = rows.size();
        if (n == 0) {
            return;
        }
        s.chargeMa = edgeHours > 0 ? edgeMah / edgeHours : Double.NaN;
        double[] caps = new double[n];
        double[] weights = new double[n];
        for (int i = 0; i < n; i++) {
            caps[i] = rows.get(i)[0];
            weights[i] = rows.get(i)[1];
        }

        // Surgical cross-check: use the same-sensor (CurrentReader) discharge pool to model any current-sensor
        // offset; when a trusted fuel gauge is also present, cross-check against it directly as an independent
        // sensor without shrinking disagreements by chargeMa / dischargeMa.
        Calc.Health h;
        if (pools.currentCap > 0) {
            h = Calc.health(caps, weights, s.designMah, CONFIDENCE_TOLERANCE_PCT, pools.currentCap,
                    pools.currentStepSd, s.chargeMa, pools.currentMa, true);
            if (pools.primaryFromGauge && pools.primaryCap > 0) {
                Calc.applySecondCrossCheck(h, pools.primaryCap, pools.primaryStepSd, s.designMah,
                        CONFIDENCE_TOLERANCE_PCT);
            }
        } else if (pools.primaryCap > 0) {
            h = Calc.health(caps, weights, s.designMah, CONFIDENCE_TOLERANCE_PCT, pools.primaryCap,
                    pools.primaryStepSd, s.chargeMa, pools.primaryMa, !pools.primaryFromGauge);
        } else {
            h = Calc.health(caps, weights, s.designMah, CONFIDENCE_TOLERANCE_PCT, -1, Double.NaN, s.chargeMa,
                    Double.NaN, false);
        }

        s.healthOffsetMa = h.offsetMa;
        s.healthOffsetCorrection = h.offsetCorrection;
        s.healthMethodShift = h.methodShift;
        s.healthMethodShiftPct = h.methodShiftPct;
        s.healthCrossExcess = h.crossExcess;
        s.healthSamples = h.sessions;
        s.healthOutliers = h.outliers;
        s.healthCapacityMah = h.capacityMah;
        s.healthScatterPct = h.scatter * 100.0;
        s.healthRandomRelSe = h.randomRelSe;
        s.healthRandomDf = h.randomDf;
        s.healthLooRatio = h.looRatio;
        s.healthCrossDiff = h.crossDiff;
        s.healthMethodBias = h.methodBias;
        s.healthRandomSePct = h.randomSePct;
        s.healthSystematicSePct = h.systematicSePct;
        s.healthSePct = h.sePct;
        s.healthConfidencePct = h.confidencePct;
        if (s.designMah > 0 && h.capacityMah > 0) {
            s.healthPct = h.capacityMah / s.designMah * 100.0;
        }
    }

    /**
     * Capacity from discharging inside the health window. Builds both the current-sensor-only pool (for the
     * same-sensor offset cross-check) and, when the fuel gauge is trusted, the charge-counter pool (which covers
     * deep sleep too and sets mAh per displayed %).
     */
    private static DischargePools discharge(Snapshot s, Cache c, Live l, double ccNow) {
        DischargePools p = new DischargePools();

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
        p.currentCap = Calc.dischargeCapacity(curMah, curPct, s.designMah);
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
        s.dischargeCapacityMah = Calc.dischargeCapacity(mah, pct, s.designMah);
        s.dischargeStepRelSd = Calc.stepUncertainty(runs, pct);
        p.primaryCap = s.dischargeCapacityMah;
        p.primaryStepSd = s.dischargeStepRelSd;
        p.primaryMa = s.dischargeMa;
        return p;
    }

    /** mAh per displayed %: measured discharge first, then measured health, the gauge, design, a default. */
    private static void perPct(Snapshot s) {
        double cap;
        if (s.dischargeCapacityMah > 0) {
            cap = s.dischargeCapacityMah;
            s.perPctSource = SOURCE_DISCHARGE;
        } else if (s.healthCapacityMah > 0) {
            cap = s.healthCapacityMah;
            s.perPctSource = SOURCE_HEALTH;
        } else if (s.fuelGaugeUsable) {
            cap = s.fuelGaugeMah;
            s.perPctSource = SOURCE_GAUGE;
        } else if (s.designMah > 0) {
            cap = s.designMah;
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
        SotBacktest.Result b = runBacktestCached(c, s.level, pct, fromMs, winMs, Calc.MIN_ON_MS / (double) HOUR_MS,
                minY, horizon, s.sotConversionRelSd);
        s.sotConfidencePct = b.confidencePct;
        s.sotChecks = b.origins;
        s.sotIndependentChecks = b.independent;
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
                if (!Double.isNaN(s.healthMethodBias)) {
                    double sys = Math.hypot(s.healthMethodBias,
                            Double.isNaN(s.healthMethodShift) ? 0 : s.healthMethodShift);
                    return Math.hypot(Math.hypot(s.healthRandomRelSe, CONVERSION_SD_CHARGE_MAPPING), sys);
                }
                return Math.hypot(s.healthRandomRelSe, CONVERSION_SD_UNVERIFIED_HEALTH);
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
        double offPct = Math.max(0, -(c.offSot.pct + (liveOff ? l.segPct : 0)));
        s.offDurWindow = offDur;
        if (s.currentSupported && offDur >= 10 * 60_000L) {
            s.deepSleepFraction = Math.max(0, offDur - offMs) / (double) offDur;
        }
        if (s.gaugeTrusted) {
            double ccMah = c.offSot.ccMah;
            long ccDur = c.offSot.ccDurMs;
            if (liveOff && l.liveDur >= Db.MIN_OFF_CC_MS && l.segCcStartMah >= 0 && ccNow >= 0) {
                ccMah += l.segCcStartMah - ccNow;
                ccDur += l.liveDur;
            }
            if (ccDur >= MIN_OFF_MS && ccMah > 0) {
                s.offMa = ccMah / (ccDur / (double) HOUR_MS);
                s.offPctPerHour = s.offMa / s.perPctMah;
                s.offFromGauge = true;
                return;
            }
        }
        if (offDur >= MIN_OFF_MS && (offPct >= 2 || offDur >= 6 * HOUR_MS)) {
            s.offPctPerHour = offPct / (offDur / (double) HOUR_MS);
            s.offMa = s.offPctPerHour * s.perPctMah;
        }
    }

    private static void wear(Snapshot s, Cache c, Live l, Settings st) {
        double total = 0;
        for (Db.Charge ch : c.charges) {
            total += Math.max(0, ch.endLevel - ch.startLevel) / 100.0;
        }
        if (l.chargeActive) {
            total += Math.max(0, l.level - l.chStartLevel) / 100.0;
        }
        s.cyclesTotal = total;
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
        if (Double.isNaN(s.cyclesPerDay) && c.firstData >= 0) {
            double spanDays = (l.nowWall - c.firstData) / (double) DAY_MS;
            if (spanDays >= 1) {
                s.cyclesPerDay = total / spanDays;
            }
        }

        // Only project "80% health in" once battery health has actually been measured from charges, so noisy
        // early discharges don't show a projection while Battery Health still reads "Learning".
        if (!Double.isNaN(s.healthPct)) {
            s.ratedDaysTo80 = Calc.daysTo80(s.healthPct, s.cyclesPerDay, st.ratedCycles());
        }

        if (s.designMah > 0) {
            int min = st.minChargePct();
            List<Db.Charge> pts = new ArrayList<>();
            List<Db.Charge> warm = new ArrayList<>();
            for (Db.Charge ch : c.charges) {
                if (countsForHealth(ch, min)) {
                    pts.add(ch);
                    if (!Double.isNaN(ch.tempC)) {
                        warm.add(ch);
                    }
                }
            }
            // The same midpoint offset correction as the health shown, so the trend projects from that level.
            double scale = Double.isNaN(s.healthOffsetCorrection) ? 1 : 1 + s.healthOffsetCorrection;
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
