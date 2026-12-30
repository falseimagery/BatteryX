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
    /** Windowed sums are rebuilt at least this often even when nothing new was written. */
    private static final long REFRESH_MS = 5 * 60_000L;
    /** Temperatures don't bump the revision, so today's figures are re-read this often. */
    private static final long TEMP_REFRESH_MS = 60_000L;
    /** Standby needs this much screen-off time before a rate is shown. */
    private static final long MIN_OFF_MS = 30 * 60_000L;
    /** A charge and the stretch after it are recorded within this of each other. */
    private static final long SAME_MOMENT_MS = 60_000L;
    /** Whole cycles the phone's own counter must gain before it sets the pace (10 keeps rounding under 10%). */
    private static final int MIN_PACE_CYCLES = 10;

    static final int SOURCE_HEALTH = 0;
    static final int SOURCE_GAUGE = 1;
    static final int SOURCE_DESIGN = 2;
    static final int SOURCE_DEFAULT = 3;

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
        long segStartWall;
        long liveDur;
        long liveSleepMs;
        long segMs;
        double segMas;
        double segMasSinceLevel;
        double segPct;
        double segCcStartMah;
        /** The part of the open segment that passed while the display showed 100% (see Db.Segment). */
        boolean segAt100;
        long at100DurMs;
        long at100Ms;
        double at100Mas;
        double at100Pct;
        double at100CcMah;
        long disStartWall;
        long disElapsedMs;
        long disAt100Ms;
        double disAt100Mah;
        long disAt100OnDurMs;
        long disAt100OffDurMs;
        /** Charge taken so far after 100% showed, on the charger; -1 before that or when unknown. */
        double chTailMah = -1;
        boolean chComplete;
        boolean chargeActive;
        int chStartLevel;
        boolean chFullSeen;
        boolean chargeStalled;
        double chPeakMa;
        double chStartTempC;
        double emaMa;
        double liveMa = Double.NaN;
        boolean currentSupported;
        boolean gaugeTrusted;
        boolean gaugeJudged;
        GaugeTracker.Summary gaugeSummary;
        int designMah;
        int detectedDesignMah;
        long nowWall;

        static Live of(Engine e, double ccNow) {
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
            l.segStartWall = e.segStartWall;
            l.liveDur = e.segOpen ? Math.max(0, now - e.segStartElapsed) : 0;
            l.liveSleepMs = e.segOpen ? e.liveSegSleepMs(now) : 0;
            l.segMs = e.segMs;
            l.segMas = e.segMas;
            l.segMasSinceLevel = e.segMasSinceLevel;
            l.segPct = e.segPct;
            l.segCcStartMah = e.segCcStartMah;
            l.segAt100 = e.segAt100;
            l.at100DurMs = e.segAt100 ? l.liveDur : e.segAt100DurMs;
            l.at100Ms = e.segAt100 ? e.segMs : e.segAt100Ms;
            l.at100Mas = e.segAt100 ? e.segMas : e.segAt100Mas;
            l.at100Pct = e.segAt100Pct;
            l.at100CcMah = !e.segAt100 ? e.segAt100CcMah
                    : e.segCcStartMah >= 0 && ccNow >= 0 ? e.segCcStartMah - ccNow : 0;
            l.disStartWall = e.disOpen ? e.disStartWall : -1;
            l.disElapsedMs = e.disOpen ? Math.max(0, now - e.disStartElapsed) : 0;
            l.disAt100Ms = e.disAt100Ms;
            l.disAt100Mah = e.disAt100Mas / 3600.0;
            l.disAt100OnDurMs = e.disAt100OnDurMs + (e.segOpen && e.segScreenOn ? l.at100DurMs : 0);
            l.disAt100OffDurMs = e.disAt100OffDurMs + (e.segOpen && !e.segScreenOn ? l.at100DurMs : 0);
            if (e.chargeActive) {
                ChargeMeter.Result r = e.meter.result();
                l.chTailMah = r.tailMah;
                l.chComplete = r.complete;
            }
            l.chargeActive = e.chargeActive;
            l.chStartLevel = e.chStartLevel;
            l.chFullSeen = e.chFullSeen;
            l.chargeStalled = e.chargeStalled();
            l.chPeakMa = e.chPeakMa;
            l.chStartTempC = e.chStartTempC;
            l.emaMa = e.emaMa;
            l.liveMa = e.liveMa();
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
        /** The charge after 100% as learned from complete charges, already part of each charge's capacity. */
        final Reserve reserve;
        /** True when CHARGE_COUNTER produces identical implied capacity across >=60% of 6+ charges (synthetic). */
        final boolean ccLevelDerivedHistory;
        final long firstData;
        /** Fuel-gauge discharge pool (used when gaugeTrusted is true). */
        final Db.DischargeAgg gaugeDischarge;
        /** Current-sensor-only discharge pool (same sensor as charging, for dual-cell inference). */
        final Db.DischargeAgg currentDischarge;
        /** Learned 5%-SoC charge ETA profile for the current plug type (empty when unplugged). */
        final Db.ChargeEtaProfile etaProfile;
        /** Local calendar midnight for today, daily bucket boundaries (2 × sotWindowDays), and pooled daily buckets. */
        final long todayStart;
        final long[] dayStarts;
        final Db.DailyScreenBuckets dailyBuckets;

        Cache(Db db, Settings st, long nowWall, long todayStart, int revision, long key, boolean trusted, int plug) {
            this.revision = revision;
            this.key = key;
            this.builtAt = nowWall;
            this.todayStart = todayStart;
            long sotWin = st.sotWindowMs();
            long healthSince = nowWall - st.healthWindowMs();
            onSot = db.sumSegments(true, nowWall - sotWin);
            offSot = db.sumSegments(false, nowWall - sotWin);
            charges = db.charges();
            reserve = Reserve.learn(charges);
            int cn = charges.size();
            double[] ccS = new double[cn];
            double[] ccE = new double[cn];
            int[] ccD = new int[cn];
            for (int i = 0; i < cn; i++) {
                Db.Charge ch = charges.get(i);
                ccS[i] = ch.ccStartMah;
                ccE[i] = ch.ccEndMah;
                ccD[i] = Math.max(0, ch.endLevel - ch.startLevel);
            }
            ccLevelDerivedHistory = Calc.isCounterLevelDerived(ccS, ccE, ccD);
            firstData = db.firstDataWall();
            gaugeDischarge = trusted ? db.discharges(true, healthSince) : new Db.DischargeAgg();
            currentDischarge = db.discharges(false, healthSince);
            etaProfile = plug != 0 ? db.chargeEtaProfile(plug) : new Db.ChargeEtaProfile();
            dayStarts = recentDayStarts(todayStart, 2 * st.sotWindowDays());
            dailyBuckets = db.dailyScreenBuckets(dayStarts, nowWall);
        }
    }

    /** Holds discharge pool metadata needed by health scaling. */
    private static final class DischargePools {
        boolean primaryFromGauge;
        /** mAh per 100 displayed % from discharging, by the current sensor and by the trusted gauge, or -1. */
        double currentCap = -1;
        double gaugeCap = -1;
    }

    private static Cache cache;
    private static double[] todayTemps;
    private static long todayTempsAt;
    private static long todayTempsDay = -1;

    private Stats() {
    }

    /** Clears every cached aggregate (called on Erase All Data so stale readings vanish immediately). */
    static synchronized void reset() {
        cache = null;
        todayTemps = null;
        todayTempsAt = 0;
        todayTempsDay = -1;
        DetailedData.reset();
    }

    /** Minimum % gained for the partial-charge fallback when no sessions meet the user's strict threshold yet. */
    static final int PARTIAL_FALLBACK_PCT = 20;

    /**
     * A charge counts toward health when it is not excluded, has a valid estimate, gained at least the minimum, and
     * at least half of that was actually measured.
     */
    static boolean countsForHealth(Db.Charge ch, int minChargePct) {
        return !ch.excluded && ch.capacity > 0 && ch.endLevel - ch.startLevel >= minChargePct
                && ch.measuredPct * 2 >= minChargePct;
    }

    /** Fallback qualification when zero strict charges exist yet (e.g. 80%-limit users or first days after install). */
    static boolean countsForHealthPartial(Db.Charge ch, int minChargePct) {
        if (ch.excluded) {
            return false;
        }
        return countsForHealth(ch, Math.min(minChargePct, PARTIAL_FALLBACK_PCT));
    }

    private static long startOfDay(long wallMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(wallMs);
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        return cal.getTimeInMillis();
    }

    private static long[] recentDayStarts(long todayStart, int totalDays) {
        int n = Math.max(2, totalDays);
        long[] starts = new long[n];
        Calendar cal = Calendar.getInstance();
        for (int i = 0; i < n; i++) {
            cal.setTimeInMillis(todayStart);
            cal.add(Calendar.DAY_OF_YEAR, -(n - 1 - i));
            starts[i] = cal.getTimeInMillis();
        }
        return starts;
    }

    private static synchronized Cache cache(Db db, Settings st, long nowWall, int rev, boolean trusted, int plug) {
        long key = ((long) st.sotWindowDays() << 32) | ((long) st.healthWindowDays() << 8)
                | ((long) (plug & 0x3F) << 1) | (trusted ? 1 : 0);
        long todayStart = startOfDay(nowWall);
        Cache c = cache;
        if (c != null && c.revision == rev && c.key == key && c.todayStart == todayStart
                && nowWall >= c.builtAt && nowWall - c.builtAt < REFRESH_MS) {
            return c;
        }
        c = new Cache(db, st, nowWall, todayStart, rev, key, trusted, plug);
        cache = c;
        return c;
    }

    private static synchronized double[] todayTemps(Db db, long nowWall) {
        long day = startOfDay(nowWall);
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
                l = Live.of(e, ccNow);
            }
            c = cache(e.db, st, l.nowWall, rev, l.gaugeTrusted, l.plugged);
            if (Db.REVISION.get() == rev) {
                break;
            }
        }

        Snapshot s = new Snapshot();
        s.haveBattery = l.haveBattery;
        s.level = l.level;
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
        s.liveMa = l.liveMa;
        s.liveWatts = Calc.watts(s.liveMa, l.voltageMv);
        double phaseMa = !Double.isNaN(l.emaMa) && l.emaMa > 0 ? l.emaMa : s.liveMa;
        s.chargePhase = Calc.chargePhase(s.charging, s.chargeFull, s.chargeStalled, s.level,
                phaseMa, l.chPeakMa, s.tempReported, s.tempC);
        if (s.charging && s.tempReported && !Double.isNaN(l.chStartTempC)) {
            s.chargeTempRiseC = s.tempC - l.chStartTempC;
        }

        e.updateCcSocDerived(c.revision, c.ccLevelDerivedHistory);
        boolean ccSocDerived = c.ccLevelDerivedHistory
                || (l.gaugeSummary != null && l.gaugeSummary.levels >= GaugeTracker.MIN_DISTINCT_LEVELS
                && l.gaugeSummary.reportsDesign);
        gauge(s, e, l, ccNow, ccSocDerived);
        // If gauge trust just changed on this compute pass, rebuild cache once with the matching trust flag & latest rev.
        if (s.gaugeTrusted != l.gaugeTrusted) {
            for (int attempt = 0; attempt < 3; attempt++) {
                int rev;
                synchronized (e) {
                    rev = Db.REVISION.get();
                    l = Live.of(e, ccNow);
                }
                c = cache(e.db, st, l.nowWall, rev, s.gaugeTrusted, l.plugged);
                if (Db.REVISION.get() == rev) {
                    break;
                }
            }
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
        health(s, e, c, l, st, pools, ccSocDerived);
        // On 2P parallel packs (or 2S packs reporting single-cell 4.2 V alongside half-pack current), scale wattage ×2.
        if (s.cellScale == 2 && !s.dualCell && !Double.isNaN(s.liveWatts)) {
            s.liveWatts *= 2.0;
        }
        perPct(s, c);
        if (s.charging && !s.chargeFull && !s.chargeStalled) {
            double rateMa = !Double.isNaN(l.emaMa) && l.emaMa > 0 ? l.emaMa : s.liveMa;
            s.chargeEtaMs = Calc.learnedChargeEtaMs(s.level, rateMa, s.perPctMah,
                    c.etaProfile.bucketMs, c.etaProfile.bucketMa);
        }
        standby(s, c, l, ccNow, pools);
        sot(s, c, l, st);
        screenTime(s, c, l, st);
        wear(s, c, l, st);
        temperature(s, e, l);
        return s;
    }

    /**
     * What the fuel gauge's charge counter says now, and whether it is trusted as a real measurement. Uses the
     * multi-level {@link GaugeTracker} once mature (≥ 8 distinct levels), falling back to the single-point ≥ 80%
     * rule early after install.
     */
    private static void gauge(Snapshot s, Engine e, Live l, double ccNow, boolean ccSocDerived) {
        GaugeTracker.Summary gt = l.gaugeSummary;
        if (gt != null) {
            s.gaugeDistinctLevels = gt.levels;
            s.gaugeSpreadPct = gt.spreadPct;
        }
        if (gt != null && gt.levels >= GaugeTracker.MIN_DISTINCT_LEVELS && gt.fullMah > 0) {
            s.fuelGaugeMah = gt.fullMah;
            s.fuelGaugeIsDesign = gt.reportsDesign;
            s.fuelGaugeUsable = gt.usable;
            boolean trusted = gt.usable && !ccSocDerived;
            e.rememberGaugeTrust(trusted);
            s.gaugeTrusted = trusted;
            return;
        }
        if (gt != null && !gt.live) {
            e.rememberGaugeTrust(false); // not seen moving between level steps yet
            s.gaugeTrusted = false;
        }
        Calc.Gauge g = Calc.gauge(ccNow, l.level, s.designMah);
        if (g != null) {
            s.fuelGaugeMah = g.fullMah;
            s.fuelGaugeIsDesign = g.reportsDesign;
            s.fuelGaugeUsable = g.usable;
        }
        if (gt != null && !gt.live) {
            return;
        }
        if (g != null && Calc.judgesGauge(l.level, l.gaugeJudged)) {
            boolean trusted = g.usable && !ccSocDerived;
            e.rememberGaugeTrust(trusted);
            s.gaugeTrusted = trusted;
        } else {
            s.gaugeTrusted = l.gaugeTrusted;
        }
    }

    private static void health(Snapshot s, Engine e, Cache c, Live l, Settings st, DischargePools pools,
                               boolean ccSocDerived) {
        long since = l.nowWall - st.healthWindowMs();
        int min = st.minChargePct();
        boolean allowHalf = l.dualCell || l.pairedCellScale == 2;

        // A counter that only repeats the level has no say in anything below.
        s.ccSocDerived = ccSocDerived;
        s.reservePct = c.reserve.share * 100.0;
        s.reserveCharges = c.reserve.charges;

        List<Db.Charge> matching = new ArrayList<>();
        boolean usedPartial = false;
        int excludedCount = 0;
        int healthyUnscaledCount = 0;
        for (Db.Charge ch : c.charges) {
            if (!ch.excluded && ch.displayMah > 0 && s.designMah > 0
                    && ch.displayMah / s.designMah > 0.70 && ch.measuredPct >= Calc.HEALTH_CLEAN_MIN_PCT) {
                healthyUnscaledCount++;
            }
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
        s.healthUsedPartial = usedPartial;

        int n = matching.size();
        double rawMedian = -1;
        double chgMahSum = 0;
        double chgHoursSum = 0;
        if (n > 0) {
            double[] rawCaps = new double[n];
            for (int i = 0; i < n; i++) {
                Db.Charge ch = matching.get(i);
                rawCaps[i] = ch.displayMah;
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

        boolean everHealthyUnscaled = healthyUnscaledCount >= 2;
        int cellScale = SensorNormalizer.inferCellScale(l.dualCell, l.pairedCellScale, rawMedian, s.designMah,
                everHealthyUnscaled);
        s.cellScale = cellScale;
        e.inferredCellScale = cellScale;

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
            in.id = ch.id;
            in.measuredPct = ch.measuredPct;
            in.capacityMah = ch.capacity;
            in.displayMah = ch.displayMah;
            in.reserveKnown = ch.reserveKnown;
            in.complete = ch.complete;
            in.extrapolated = ch.source == ChargeMeter.SOURCE_EXTRAPOLATED;
            inputs.add(in);
        }

        Calc.HealthSessionResult sr = Calc.evaluateHealthSessions(inputs, s.designMah, cellScale, usedPartial,
                c.reserve.charges, c.reserve.spreadSd);
        s.measuredCapacityMah = sr.capacityMah;
        s.measuredHealthPct = sr.healthPct;
        s.displayCapacityMah = sr.displayMah;
        s.healthReserveKnown = sr.reserveKnown;
        s.healthSamples = sr.sessionsUsed;
        s.healthInlierSessions = sr.sessionsInlier;
        s.healthOutliers = sr.outliersRejected;
        s.healthUsedCleanOnly = sr.usedCleanOnly;
        s.healthUsedIds = sr.usedIds;
        s.healthOutlierIds = sr.outlierIds;
        s.healthScatterPct = !Double.isNaN(sr.maxRelDev) ? sr.maxRelDev * 100.0 : Double.NaN;
        s.healthSePct = sr.sePct;
        s.healthRandomSePct = sr.randomSePct;
        s.gaugeDiffPoints = s.ccSocDerived ? Double.NaN
                : Calc.gaugeDifference(l.gaugeSummary, sr.displayMah, s.designMah);

        // Purely informational charge-vs-discharge cross-check (never shifts headline health capacity), by the same
        // sensor when discharging was measured with it. Both sides are mAh per 100 displayed %.
        double disCap = pools.currentCap > 0 ? pools.currentCap * cellScale : s.dischargeCapacityMah;
        if (sr.displayMah > 0 && disCap > 0) {
            s.healthCrossDiff = (sr.displayMah - disCap) / sr.displayMah;
            double chance = Double.isNaN(sr.randomSePct) ? 0.02 : sr.randomSePct / sr.healthPct;
            double disSd = Double.isNaN(s.dischargeStepRelSd) ? 0.02 : s.dischargeStepRelSd;
            double var = chance * chance + disSd * disSd;
            s.healthCrossExcess = Math.sqrt(Math.max(0, s.healthCrossDiff * s.healthCrossDiff - var));
        }

        // Priority 1: Android 14+ OEM native State of Health (1..99%, stubs excluded by SensorNormalizer).
        if (s.nativeSohPct > 0 && s.designMah > 0) {
            s.healthPct = s.nativeSohPct;
            s.healthCapacityMah = s.designMah * (s.nativeSohPct / 100.0);
            s.healthSource = Snapshot.HEALTH_SRC_OS;
            s.healthConfidenceTier = Calc.HEALTH_CONF_VERIFIED; // the manufacturer's own figure
            s.healthConfidencePct = 95.0;
            s.healthReserveKnown = true;
            return;
        }

        // Priority 2: a real, mature CHARGE_COUNTER, only until a charge has been measured.
        if (!s.ccSocDerived && Calc.useGaugeForHealth(sr.sessionsUsed, l.gaugeSummary)) {
            // The counter per displayed % leaves out what the battery takes after 100% shows, like a charge does.
            double full = l.gaugeSummary.fullMah * (1.0 + (c.reserve.known() ? c.reserve.share : 0));
            s.healthCapacityMah = full;
            s.healthPct = Math.min(Calc.HEALTH_MAX_DISPLAY_PCT, full / s.designMah * 100.0);
            s.healthSource = Snapshot.HEALTH_SRC_GAUGE;
            s.healthReserveKnown = c.reserve.known();
            s.healthConfidenceTier = s.healthReserveKnown
                    ? Calc.HEALTH_CONF_ESTIMATED : Calc.HEALTH_CONF_CALIBRATING;
            s.healthConfidencePct = s.healthReserveKnown ? 80.0 : Calc.HEALTH_CONF_NO_RESERVE_PCT;
            return;
        }

        // Priority 3: Measured charge-session %-weighted median (latest 5 clean/inlier sessions).
        if (sr.capacityMah > 0) {
            s.healthCapacityMah = sr.capacityMah;
            s.healthPct = sr.healthPct;
            s.healthSource = usedPartial ? Snapshot.HEALTH_SRC_CHARGES_PARTIAL : Snapshot.HEALTH_SRC_CHARGES;
            s.healthConfidenceTier = sr.confidenceTier;
            s.healthConfidencePct = sr.confidencePct;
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
        // The open segment without its time at 100%, like every closed one.
        double openPct = -l.segPct - l.at100Pct;
        long openDur = l.liveDur - l.at100DurMs;
        double openMah = l.segOpen && openPct >= 0 && s.currentSupported
                ? Calc.coveredMah(l.segMas - l.at100Mas, l.segMs - l.at100Ms, openDur) : Double.NaN;
        if (!Double.isNaN(openMah)) {
            curMah += openMah;
            curPct += openPct;
            curRuns++;
            curHours += openDur / (double) HOUR_MS;
        }
        p.currentCap = Calc.dischargeCapacity(curMah, curPct, s.designMah, allowHalf);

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
            if (l.segOpen && openPct >= 0 && openDur > 0 && l.segCcStartMah >= 0 && ccNow >= 0) {
                mah += l.segCcStartMah - ccNow - l.at100CcMah;
                pct += openPct;
                runs++;
                hours += openDur / (double) HOUR_MS;
            }
            p.primaryFromGauge = true;
            p.gaugeCap = Calc.dischargeCapacity(mah, pct, s.designMah, allowHalf);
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
        return p;
    }

    /**
     * mAh one displayed % is worth in current-sensor space (0–100% display span, excluding post-100% reserve).
     * Uses stable capacity sources — measured charge health, OS State of Health, verified multi-level fuel gauge,
     * then design capacity — never fragmented discharge segments whose whole-% steps lag behind short unlocks.
     * Because charge health uses the same current sensor, any hardware gain offset still cancels cleanly.
     */
    private static void perPct(Snapshot s, Cache c) {
        double[] res = resolvePerPct(s.displayCapacityMah, s.healthSource, s.healthCapacityMah,
                c.reserve.known(), c.reserve.share, s.gaugeTrusted, s.fuelGaugeUsable, s.fuelGaugeMah,
                s.designMah, s.cellScale);
        s.perPctMah = res[0];
        s.perPctSource = (int) res[1];
    }

    /** Pure-Java capacity resolver returning {perPctMah, SOURCE_*}; exposed for direct unit testing. */
    static double[] resolvePerPct(double displayCapacityMah, int healthSource, double healthCapacityMah,
                                  boolean reserveKnown, double reserveShare, boolean gaugeTrusted,
                                  boolean fuelGaugeUsable, double fuelGaugeMah, int designMah, int cellScale) {
        double scale = Math.max(1, cellScale);
        double reserveMul = reserveKnown && !Double.isNaN(reserveShare) && reserveShare > 0
                ? (1.0 + reserveShare) : 1.0;
        double cap;
        int source;
        if (displayCapacityMah > 0) {
            cap = displayCapacityMah / scale;
            source = SOURCE_HEALTH;
        } else if (healthSource == Snapshot.HEALTH_SRC_OS && healthCapacityMah > 0) {
            cap = (healthCapacityMah / reserveMul) / scale;
            source = SOURCE_HEALTH;
        } else if (fuelGaugeUsable && gaugeTrusted && fuelGaugeMah > 0) {
            cap = fuelGaugeMah / scale;
            source = SOURCE_GAUGE;
        } else if (designMah > 0) {
            cap = (designMah / reserveMul) / scale;
            source = SOURCE_DESIGN;
        } else {
            cap = FALLBACK_CAPACITY_MAH;
            source = SOURCE_DEFAULT;
        }
        return new double[]{cap / 100.0, source};
    }

    private static void sot(Snapshot s, Cache c, Live l, Settings st) {
        boolean liveOn = l.segOpen && l.segScreenOn;
        s.onMsWindow = c.onSot.ms + (liveOn ? l.segMs : 0);
        s.onDurWindow = c.onSot.durMs + (liveOn ? l.liveDur : 0);
        s.onMahWindow = (c.onSot.mas + (liveOn ? l.segMas : 0)) / 3600.0;
        s.onPctWindow = Math.max(0, -(c.onSot.pct + (liveOn ? l.segPct : 0)));
        // The % method must not count time during which the display could not move.
        long ratedDur = s.onDurWindow - c.onSot.at100DurMs - (liveOn ? l.at100DurMs : 0);
        double ratedPct = s.onPctWindow - c.onSot.at100Pct - (liveOn ? l.at100Pct : 0);
        Calc.Sot r = Calc.sot(s.onMsWindow, s.onMahWindow, ratedDur, ratedPct, s.currentSupported,
                st.sotMethod(), s.perPctMah, s.level);
        s.drainMa = r.drainMa;
        s.pctPerHour = r.pctPerHour;
        s.sotFromPct = r.fromPct;
        s.sotFromAvg = r.fromAvg;
        s.sotMaPctRatio = r.maPctRatio;
        s.extraPctAt100 = extraPctAt100(s, c, l);
        s.sotEtaMs = r.etaMs < 0 ? -1 : Calc.timeLeftMs(s.level, s.extraPctAt100, r.pctPerHour);
        // A full battery is one that finished charging, with the charge it takes after 100% shows.
        s.fullSotMs = r.fullMs < 0 ? -1
                : Calc.timeLeftMs(100, c.reserve.known() ? c.reserve.share * 100.0 : 0, r.pctPerHour);
        if (s.level >= 100) {
            s.fullSotMs = Math.max(s.fullSotMs, s.sotEtaMs); // the first charge to the end is learned at unplugging
        }
    }

    /** What the battery still holds beyond the displayed 100%, in displayed %. 0 below 100% or when unknown. */
    private static double extraPctAt100(Snapshot s, Cache c, Live l) {
        if (l.level < 100 || !(s.perPctMah > 0)) {
            return 0;
        }
        double learnedMah = c.reserve.known() ? c.reserve.share * 100.0 * s.perPctMah : 0;
        double mah;
        if (l.plugged != 0) {
            mah = l.chFullSeen && !l.chComplete ? Math.max(learnedMah, l.chTailMah) : l.chTailMah;
        } else {
            Db.Charge last = c.charges.isEmpty() ? null : c.charges.get(c.charges.size() - 1);
            if (last == null || Math.abs(last.end - l.disStartWall) > SAME_MOMENT_MS) {
                return 0;
            }
            mah = last.complete || !last.terminated ? last.tailMah : Math.max(learnedMah, last.tailMah);
            if (s.currentSupported) {
                // Gone since unplugging: what was measured awake, plus deep sleep at deepSleepMa (fallback offMa).
                double sleptHours = Math.max(0, l.disElapsedMs - l.disAt100Ms) / (double) HOUR_MS;
                double sleepRate = !Double.isNaN(s.deepSleepMa) ? s.deepSleepMa : s.offMa;
                mah -= l.disAt100Mah + (Double.isNaN(sleepRate) ? 0 : sleptHours * sleepRate);
            } else {
                // Without a current sensor, subtract screen-on and screen-off drain separately from % rates.
                double pctGone = 0;
                if (!Double.isNaN(s.pctPerHour) && l.disAt100OnDurMs > 0) {
                    pctGone += (l.disAt100OnDurMs / (double) HOUR_MS) * s.pctPerHour;
                }
                if (!Double.isNaN(s.offPctPerHour) && l.disAt100OffDurMs > 0) {
                    pctGone += (l.disAt100OffDurMs / (double) HOUR_MS) * s.offPctPerHour;
                }
                mah -= pctGone * s.perPctMah;
            }
        }
        return Math.max(0, Math.min(Reserve.MAX_SHARE * 100.0, mah / s.perPctMah));
    }

    /**
     * Screen-off drain. With a trusted fuel gauge its counter drop is exact mAh over the whole screen-off time,
     * deep sleep included; otherwise the % drop, once enough has accumulated to be more than rounding.
     */
    private static void standby(Snapshot s, Cache c, Live l, double ccNow, DischargePools p) {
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
        long splitDur = offDur;
        long splitAwakeMs = offMs;
        double splitAwakeMah = offAwakeMah;
        long splitSleepMs = !Double.isNaN(s.deepSleepFraction) ? Math.round(offDur * s.deepSleepFraction) : 0;
        if (s.gaugeTrusted) {
            double ccMah = c.offSot.ccMah;
            long ccDur = c.offSot.ccDurMs;
            long ccAwakeMs = c.offSot.ccAwakeMs;
            double ccAwakeMas = c.offSot.ccAwakeMas;
            long ccSleepMs = c.offSot.ccSleepMs;
            long ccSleepDur = c.offSot.ccSleepDurMs;
            if (liveOff && l.liveDur >= Db.MIN_OFF_CC_MS && l.segCcStartMah >= 0 && ccNow >= 0) {
                ccMah += l.segCcStartMah - ccNow;
                ccDur += l.liveDur;
                ccAwakeMs += l.segMs;
                ccAwakeMas += l.segMas;
                ccSleepMs += l.liveSleepMs;
                ccSleepDur += l.liveDur;
            }
            if (ccDur >= MIN_OFF_MS && ccMah > 0) {
                double gaugeScale = l.gaugeSummary != null && l.gaugeSummary.cellScale > 1
                        ? l.gaugeSummary.cellScale : 1.0;
                double ccSensorMah = ccMah * gaugeScale / Math.max(1, s.cellScale);
                s.offMa = ccSensorMah / (ccDur / (double) HOUR_MS);
                // Counter mAh over the counter's own mAh per %, for the same reason as in perPct.
                double counterPerPct = p.gaugeCap > 0 ? p.gaugeCap / 100.0
                        : s.fuelGaugeMah > 0 ? s.fuelGaugeMah / gaugeScale / 100.0 : -1;
                s.offPctPerHour = counterPerPct > 0 ? ccMah / (ccDur / (double) HOUR_MS) / counterPerPct
                        : s.perPctMah > 0 ? s.offMa / s.perPctMah : Double.NaN;
                s.offFromGauge = true;
                resolved = true;
                // Match the exact >=10-min CC segment population when splitting awake vs. deep-sleep mA.
                splitDur = ccDur;
                splitAwakeMs = ccAwakeMs;
                splitAwakeMah = ccAwakeMas / 3600.0;
                double ccSleepFrac = ccSleepDur >= 10 * 60_000L
                        ? Math.max(0.0, Math.min(1.0, ccSleepMs / (double) ccSleepDur))
                        : (ccDur >= 10 * 60_000L ? Math.max(0.0, Math.min(1.0, (ccDur - ccAwakeMs) / (double) ccDur)) : Double.NaN);
                splitSleepMs = !Double.isNaN(ccSleepFrac) ? Math.round(ccDur * ccSleepFrac) : 0;
            }
        }
        // As with the screen on, time at 100% can't show a drop and doesn't count.
        long ratedDur = offDur - c.offSot.at100DurMs - (liveOff ? l.at100DurMs : 0);
        double ratedPct = Math.max(0, offPct - c.offSot.at100Pct - (liveOff ? l.at100Pct : 0));
        if (!resolved && ratedDur >= MIN_OFF_MS && (ratedPct >= 2 || ratedDur >= 6 * HOUR_MS)) {
            s.offPctPerHour = ratedPct / (ratedDur / (double) HOUR_MS);
            s.offMa = s.offPctPerHour * s.perPctMah;
        }
        if (s.currentSupported) {
            double[] split = Calc.standbySplit(splitDur, splitSleepMs, splitAwakeMs, splitAwakeMah, s.offMa);
            s.offAwakeMa = split[0];
            s.deepSleepMa = split[1];
        }
    }

    /**
     * Rolling data-window screen-on time accuracy: merges any live open segment into the cached calendar-day
     * buckets (splitting across midnight if needed) and scores each qualifying day inside the active window
     * strictly against the {@code sotWindowDays} prior days.
     */
    private static void screenTime(Snapshot s, Cache c, Live l, Settings st) {
        int winDays = st.sotWindowDays();
        s.stWindowDays = winDays;
        int n = c.dayStarts.length;
        if (n == 0) {
            return;
        }
        long[] onDurMs = c.dailyBuckets.onDurMs.clone();
        long[] offDurMs = c.dailyBuckets.offDurMs.clone();
        long[] onMs = c.dailyBuckets.onMs.clone();
        double[] onMah = c.dailyBuckets.onMah.clone();
        double[] onPct = c.dailyBuckets.onPct.clone();
        // For the score, without the time at 100%: no displayed % was used up in it.
        double[] at100Ms = c.dailyBuckets.onAt100Ms.clone();
        double[] at100Pct = c.dailyBuckets.onAt100Pct.clone();

        int last = n - 1;
        if (l.segOpen && l.liveDur > 0) {
            long segEnd = l.nowWall;
            long segStart = l.segStartWall > 0 && l.segStartWall <= segEnd
                    ? l.segStartWall : segEnd - l.liveDur;
            long wallSpan = segEnd - segStart;
            double liveMah = Math.max(0.0, l.segMas / 3600.0);
            double liveDropPct = Math.max(0.0, -l.segPct);
            if (wallSpan <= 0 || segStart >= c.todayStart) {
                if (l.segScreenOn) {
                    onDurMs[last] += l.liveDur;
                    onMs[last] += Math.max(0L, l.segMs);
                    onMah[last] += liveMah;
                    onPct[last] += liveDropPct;
                    at100Ms[last] += l.at100DurMs;
                    at100Pct[last] += l.at100Pct;
                } else {
                    offDurMs[last] += l.liveDur;
                }
            } else {
                for (int i = 0; i < n && c.dayStarts[i] <= segEnd; i++) {
                    long dStart = c.dayStarts[i];
                    long dEnd = i + 1 < n ? c.dayStarts[i + 1] : Math.max(segEnd, dStart);
                    long ovStart = Math.max(segStart, dStart);
                    long ovEnd = Math.min(segEnd, dEnd);
                    if (ovEnd > ovStart) {
                        double frac = Math.min(1.0, (ovEnd - ovStart) / (double) wallSpan);
                        if (l.segScreenOn) {
                            onDurMs[i] += Math.round(l.liveDur * frac);
                            onMs[i] += Math.round(Math.max(0L, l.segMs) * frac);
                            onMah[i] += liveMah * frac;
                            onPct[i] += liveDropPct * frac;
                            at100Ms[i] += l.at100DurMs * frac;
                            at100Pct[i] += l.at100Pct * frac;
                        } else {
                            offDurMs[i] += Math.round(l.liveDur * frac);
                        }
                    }
                }
            }
        }

        s.stTodayOnMs = onDurMs[last];
        s.stTodayOffMs = offDurMs[last];

        long[] ratedMs = new long[n];
        double[] ratedPct = new double[n];
        for (int i = 0; i < n; i++) {
            ratedMs[i] = Math.max(0, Math.round(onDurMs[i] - at100Ms[i]));
            ratedPct[i] = Math.max(0, onPct[i] - at100Pct[i]);
        }
        s.stTodayActivePct = ratedPct[last];

        double liveSubPct = 0.0;
        if (l.segOpen && l.segScreenOn && !l.segAt100 && !s.sotFromPct && s.currentSupported
                && s.perPctMah > 0 && l.segMasSinceLevel > 0) {
            liveSubPct = (l.segMasSinceLevel / 3600.0) / s.perPctMah;
        }

        Calc.ScreenTimeAccuracy r = Calc.rollingScreenTimeAccuracy(
                winDays, onMs, onMah, ratedMs, ratedPct, liveSubPct,
                s.currentSupported, st.sotMethod(), s.perPctMah);
        s.stScoredDays = r.scoredDays;
        s.stActualOnMs = r.actualOnMs;
        s.stEstForUsedMs = r.estForUsedMs;
        s.stActivePctUsed = r.activePctUsed;
        s.stDiffMs = r.diffMs;
        s.stSignedRelDiff = r.signedRelDiff;
        s.stAccuracyPct = r.accuracyPct;
        s.stAccuracyGrade = r.grade;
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
            // The counter only shows whole cycles, so a few of them say little about the pace.
            if (hwDays >= 7 && l.phoneCycles - l.firstPhoneCycles >= MIN_PACE_CYCLES) {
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

        // No projection before health is known, or while the charge after 100% is missing from it: health then reads
        // too low, and "80%" would seem far closer than it is.
        boolean projectable = !Double.isNaN(s.healthPct) && s.healthReserveKnown;
        if (projectable) {
            s.ratedDaysTo80 = Calc.daysTo80(s.healthPct, s.cyclesPerDay, st.ratedCycles());
        }

        if (s.designMah > 0 && c.reserve.known()) {
            int min = st.minChargePct();
            boolean allowHalf = l.dualCell || l.pairedCellScale == 2;
            boolean halfScale = s.cellScale == 2;
            List<Db.Charge> pts = new ArrayList<>();
            List<Db.Charge> warm = new ArrayList<>();
            for (Db.Charge ch : c.charges) {
                if (countsForHealth(ch, min) && ch.measuredPct >= Calc.HEALTH_CLEAN_MIN_PCT
                        && ch.source != ChargeMeter.SOURCE_EXTRAPOLATED
                        && Calc.plausible(ch.capacity, s.designMah, allowHalf)
                        && !Calc.isBoundPinned(ch.capacity, s.designMah, halfScale)) {
                    pts.add(ch);
                    if (!Double.isNaN(ch.tempC)) {
                        warm.add(ch);
                    }
                }
            }
            double scale = Math.max(1, s.cellScale);
            // Only prefer the temperature-adjusted subset when it has >=10 points, spans >=30 days, and yields a
            // physically plausible reversible Li-ion temperature coefficient.
            Calc.LineFit warmFit = warm.size() >= 10 ? trend(warm, true, s.designMah, scale) : null;
            Calc.LineFit fit;
            if (warmFit != null && warmFit.spanDays >= 30
                    && warmFit.perDegree >= Calc.MIN_TEMP_COEFF && warmFit.perDegree <= Calc.MAX_TEMP_COEFF) {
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
            if (s.healthSource == Snapshot.HEALTH_SRC_OS && fit != null && fit.n >= 3 && fit.spanDays >= 30
                    && fit.precise() && !Double.isNaN(s.healthPct)) {
                // Anchor measured slope to OS SOH so headline health and To 80% never contradict each other.
                s.trendDaysTo80 = s.healthPct <= 80 ? 0 : Math.round((80.0 - s.healthPct) / fit.slopePerDay);
            } else {
                s.trendDaysTo80 = Calc.trendDaysTo80(fit, l.nowWall);
            }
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
