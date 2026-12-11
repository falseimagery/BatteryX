package com.batteryx;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The measurement math, free of Android so every rule can be unit tested: charge capacity between level
 * edges, the screen-on rate, the health average with its confidence, discharge capacity, the fuel gauge
 * verdict and the wear trend.
 */
final class Calc {
    /** A capacity estimate needs at least this many % between its two level edges. */
    static final int MIN_ESTIMATE_PCT = 5;
    /** Screen-on time needed before any rate is shown. */
    static final long MIN_ON_MS = 3 * 60_000L;
    /** With a current sensor, the % method waits for this much drop; before that mA gives the rate. */
    static final double MIN_SOT_PCT = 5;
    /** Without a current sensor the % drop is all there is, so it is used a little sooner. */
    static final double MIN_SOT_PCT_NO_SENSOR = 3;
    /** The discharge capacity estimate needs at least this much fully measured % drop. */
    static final double MIN_DISCHARGE_PCT = 10;
    /** Sessions further than this many robust standard deviations from the median are outliers. */
    static final double OUTLIER_SIGMA = 3;
    /**
     * Share of its time the integrator must have covered for a stretch's mAh to count (a charge between its
     * edges, a discharge segment). The missed part is restored at the stretch's average current; capped at 2%,
     * that restoration can't move a result by more than a fraction of a percent.
     */
    static final double MIN_COVERAGE = 0.98;
    /** Fuel gauge verdicts are taken only from this level up (see {@link #judgesGauge}). */
    static final int GAUGE_JUDGE_LEVEL = 80;
    /** A falling health trend counts as wear once its slope is this many standard errors below zero. */
    static final double TREND_PRECISION = 4;
    /**
     * Health points a battery loses a year from age alone, used and charged or not (typically 1-4 at room
     * temperature; the rated pace assumes the middle).
     */
    static final double CALENDAR_FADE_PER_YEAR = 2.5;

    private static final double HOUR_MS = 3_600_000.0;
    private static final double DAY_MS = 86_400_000.0;

    private Calc() {
    }

    /** Rejects estimates outside 30%-150% of design (no plausibility gate without a design value). */
    static boolean plausible(double capacityMah, int designMah) {
        return plausible(capacityMah, designMah, false);
    }

    /**
     * Rejects implausible capacity estimates. On 2S dual-cell packs, raw pack current measures half the
     * 1S-equivalent design capacity, so the lower floor relaxes from 30% to 20% before cell scaling.
     */
    static boolean plausible(double capacityMah, int designMah, boolean dualCell) {
        if (designMah <= 0) {
            return true;
        }
        double floor = dualCell ? 0.20 : 0.30;
        return capacityMah >= designMah * floor && capacityMah <= designMah * 1.5;
    }

    /**
     * Capacity from a charge measured between two level edges: the moments the level first reached fromLevel
     * and toLevel. Both edges share the gauge's rounding offset, so it cancels and whole-% quantisation no
     * longer enters the estimate (whole levels put ±1.7% on a 60% charge). Returns -1 when unusable.
     *
     * @param fromMas charge counted (mA·s) when fromLevel was first reached
     * @param toMas   charge counted when toLevel was first reached
     */
    static double edgeCapacity(int fromLevel, double fromMas, int toLevel, double toMas, int designMah) {
        return edgeCapacity(fromLevel, fromMas, toLevel, toMas, designMah, false);
    }

    static double edgeCapacity(int fromLevel, double fromMas, int toLevel, double toMas, int designMah,
                               boolean dualCell) {
        int pct = toLevel - fromLevel;
        if (fromLevel < 0 || pct < MIN_ESTIMATE_PCT) {
            return -1;
        }
        double mah = (toMas - fromMas) / 3600.0;
        if (mah <= 0) {
            return -1;
        }
        double est = mah / (pct / 100.0);
        return plausible(est, designMah, dualCell) ? est : -1;
    }

    /** Capacity from discharge: measured mAh ÷ (% dropped / 100), or -1 with too little data or implausible. */
    static double dischargeCapacity(double mah, double pct, int designMah) {
        return dischargeCapacity(mah, pct, designMah, false);
    }

    static double dischargeCapacity(double mah, double pct, int designMah, boolean dualCell) {
        if (pct < MIN_DISCHARGE_PCT || mah <= 0) {
            return -1;
        }
        double cap = mah / pct * 100.0;
        return plausible(cap, designMah, dualCell) ? cap : -1;
    }

    /** What the fuel gauge's charge counter implies about the full capacity, and whether it measures anything. */
    static final class Gauge {
        /** Remaining charge ÷ level: the full capacity the counter implies, or -1 when implausible. */
        double fullMah = -1;
        /** The counter is only level × design capacity, not a measurement. */
        boolean reportsDesign;
        /** A real measurement: not the design value, and close enough to design to be a capacity at all. */
        boolean usable;
    }

    /** @return null below 10% or without a counter reading, where the implied capacity is too coarse to judge */
    static Gauge gauge(double counterMah, int level, int designMah) {
        if (level < 10 || counterMah <= 0) {
            return null;
        }
        Gauge g = new Gauge();
        double full = counterMah / (level / 100.0);
        boolean plausible = designMah <= 0 || (full >= designMah * 0.4 && full <= designMah * 1.6);
        if (plausible && full >= 300) {
            g.fullMah = full;
            // Some gauges (Samsung's did in testing) report level x design capacity; at 100% that is exactly the
            // design value. The counter follows the gauge's finer SOC, so allow whole-% rounding.
            double tolerance = Math.max(0.01, 1.0 / level);
            g.reportsDesign = designMah > 0 && Math.abs(full - designMah) <= designMah * tolerance;
            // Some counters are level x a fixed number that isn't the capacity (a Galaxy S24 FE reads 2,375 mAh at
            // 100% on a 4,565 mAh battery); a gauge that far from design is not trusted.
            boolean nearDesign = designMah <= 0 || (full >= designMah * 0.7 && full <= designMah * 1.3);
            g.usable = !g.reportsDesign && nearDesign;
        }
        return g;
    }

    /**
     * Whether a gauge reading at this level may decide trust. The rounding tolerance widens as the level falls
     * (1% at 100%, 10% at 10%), so a real counter on a battery a few % below design looks like one reporting
     * design at low levels, and a verdict taken there would flip twice on every discharge. Verdicts are taken from
     * {@link #GAUGE_JUDGE_LEVEL} up and kept below it; only a phone with no verdict yet takes one lower down, and
     * the wider tolerance can only make that one err toward not trusting.
     */
    static boolean judgesGauge(int level, boolean judged) {
        return level >= GAUGE_JUDGE_LEVEL || !judged;
    }

    /** Screen-on rate and the times it implies. */
    static final class Sot {
        double drainMa = Double.NaN;
        double pctPerHour = Double.NaN;
        long etaMs = -1;
        long fullMs = -1;
        /** The rate came from the % drop rather than from measured current. */
        boolean fromPct;
    }

    /**
     * @param onMs      screen-on time the current integrator covered
     * @param onMah     mAh measured over onMs
     * @param onDurMs   wall-clock screen-on time (the % drop happened over all of it, measured or not)
     * @param onPct     % dropped with the screen on
     * @param sensor    a working current sensor
     * @param preferPct the user chose the % method
     * @param perPctMah mAh one displayed % is worth, to turn mA into %/h
     */
    static Sot sot(long onMs, double onMah, long onDurMs, double onPct, boolean sensor, boolean preferPct,
                   double perPctMah, int level) {
        Sot s = new Sot();
        boolean haveMah = sensor && onMs >= MIN_ON_MS && onMah > 0;
        double minPct = sensor ? MIN_SOT_PCT : MIN_SOT_PCT_NO_SENSOR;
        boolean havePct = onDurMs >= MIN_ON_MS && onPct >= minPct;
        if (haveMah) {
            s.drainMa = onMah / (onMs / HOUR_MS);
        }
        boolean usePct = preferPct ? havePct : !haveMah && havePct;
        if (usePct) {
            s.pctPerHour = onPct / (onDurMs / HOUR_MS);
            s.fromPct = true;
        } else if (haveMah && perPctMah > 0) {
            s.pctPerHour = s.drainMa / perPctMah;
        }
        if (s.pctPerHour > 0) {
            s.etaMs = Math.round(Math.max(0, level) / s.pctPerHour * HOUR_MS);
            s.fullMs = Math.round(100.0 / s.pctPerHour * HOUR_MS);
        }
        return s;
    }

    /**
     * Scatter expected between two charges' capacity estimates before any are seen (fraction of capacity), and
     * the degrees of freedom that expectation is worth. A few charges that happen to agree are pooled with it
     * rather than trusted alone, so two lucky charges can't claim near certainty. Chosen by simulation
     * (HealthSimulationTest with World.edgeJitter from 0.1 to 1.0 points): across that range 2% × 3 never
     * overstated confidence by more than 1.5 points in any band, at the cost of understating it by up to ~5 points
     * on the cleanest gauges; smaller priors read better on clean gauges and overconfident on poor ones.
     */
    static final double PRIOR_SCATTER = 0.02;
    static final double PRIOR_DF = 3;
    /**
     * Gain error of the current sensor (1 SD, fraction of capacity). It scales charging and discharging alike,
     * so no cross-check inside the phone can see it and no number of charges averages it away: it stays an
     * assumption, the one figure here that isn't measured.
     */
    static final double SENSOR_CALIBRATION = 0.01;
    /** From this many charges the scatter model is checked by leaving each charge out in turn. */
    static final int LOO_MIN = 8;
    /** Largest share of the cross-check difference put down to the charge method (see {@link #health}). */
    static final double MAX_OFFSET_SHARE = 3;
    /** Charge current must be at least this multiple of discharge current to model a current-sensor offset. */
    static final double MIN_CURRENT_RATIO = 2.0;
    /** Largest physically plausible current-sensor ADC offset (mA); wider gaps are not pure ADC offsets. */
    static final double MAX_OFFSET_MA = 50.0;
    /** Minimum degrees of freedom for a fitted wear trend to count as measured wear. */
    static final int TREND_MIN_DF = 2;
    /** Two-sided Student's t probability required for a wear slope in addition to {@link #TREND_PRECISION}. */
    static final double TREND_T_CONFIDENCE = 0.99;
    /** Battery voltage (mV) above which the pack is two cells in series (2S dual-cell architecture). */
    static final int DUAL_CELL_MV = 6000;

    /** Health estimation constants matching full-session weighted-median aggregation. */
    static final double HEALTH_BOUND_LOW = 0.50;
    static final double HEALTH_BOUND_HIGH = 1.10;
    static final double HEALTH_OUTLIER_LOW = 0.70;
    static final double HEALTH_OUTLIER_HIGH = 1.30;
    static final int HEALTH_MAX_RECENT_POOL = 25;
    static final int HEALTH_ESTIMATOR_WINDOW = 5;
    static final int HEALTH_CLEAN_MIN_COUNT = 3;
    static final int HEALTH_CLEAN_END_LEVEL = 90;
    static final int HEALTH_CLEAN_MIN_DELTA = 30;
    static final double HEALTH_CLEAN_MAX_BYPASS_FRAC = 0.20;
    static final long HEALTH_CLEAN_MIN_BYPASS_FLOOR_MS = 60_000L;
    static final double HEALTH_MAX_DISPLAY_PCT = 105.0;
    static final double HEALTH_VERIFIED_SPREAD = 0.15;

    /** Health confidence tiers. */
    static final int HEALTH_CONF_NONE = 0;
    static final int HEALTH_CONF_APPROXIMATE = 1;
    static final int HEALTH_CONF_CALIBRATING = 2;
    static final int HEALTH_CONF_ESTIMATED = 3;
    static final int HEALTH_CONF_VERIFIED = 4;

    /** One recorded charge session fed into {@link #evaluateHealthSessions}. */
    static final class HealthInput {
        long endWall;
        int startLevel;
        int endLevel;
        long durMs;
        long bypassMs;
        /** Session capacity in raw sensor space (mAh). */
        double capacityMah;
        /** Pure integrated capacity before any CHARGE_COUNTER reconciliation (mAh), or -1. */
        double intCapacityMah = -1;
        /** Hardware CHARGE_COUNTER start/end readings (mAh), or -1 when unavailable. */
        double ccStartMah = -1;
        double ccEndMah = -1;

        int deltaPct() {
            return Math.max(0, endLevel - startLevel);
        }
    }

    /** Multi-session weighted-median health evaluation result. */
    static final class HealthSessionResult {
        /** Final weighted-median capacity in design space (mAh), or -1 with no valid sessions. */
        double capacityMah = -1;
        /** Health % capped at {@link #HEALTH_MAX_DISPLAY_PCT}, or NaN without designMah or sessions. */
        double healthPct = Double.NaN;
        /** Number of latest sessions entering the weighted median (0..5). */
        int sessionsUsed;
        /** Total in-window inlier sessions available before taking the latest 5. */
        int sessionsInlier;
        /** Sessions rejected by the ±30% median outlier filter. */
        int outliersRejected;
        /** Clean sessions among inliers. */
        int cleanSessions;
        /** True when clean-session preference (≥3 clean sessions) was active. */
        boolean usedCleanOnly;
        /** Max relative deviation from the weighted median across the used sessions (fraction), NaN if <2. */
        double maxRelDev = Double.NaN;
        /** Weighted-median relative standard error proxy for chart ribbon (health points), NaN without design. */
        double spreadSePct = Double.NaN;
        /** Confidence tier ({@link #HEALTH_CONF_NONE} .. {@link #HEALTH_CONF_VERIFIED}). */
        int confidenceTier = HEALTH_CONF_NONE;
        /** Numeric confidence score (0–100), or NaN when none. */
        double confidencePct = Double.NaN;
    }

    /**
     * Weighted median of {@code values} weighted by {@code weights}: sorts pairs ascending by value and returns
     * the value where cumulative weight reaches {@code sum(weights) / 2}. Returns NaN when empty.
     */
    static double weightedMedian(double[] values, double[] weights) {
        int n = Math.min(values.length, weights.length);
        if (n == 0) {
            return Double.NaN;
        }
        if (n == 1) {
            return values[0];
        }
        Integer[] order = new Integer[n];
        double totalWeight = 0;
        for (int i = 0; i < n; i++) {
            order[i] = i;
            totalWeight += Math.max(1e-6, weights[i]);
        }
        final double[] vals = values;
        Arrays.sort(order, new java.util.Comparator<Integer>() {
            @Override
            public int compare(Integer a, Integer b) {
                return Double.compare(vals[a], vals[b]);
            }
        });
        double half = totalWeight / 2.0;
        double cum = 0;
        for (int i = 0; i < n; i++) {
            int idx = order[i];
            cum += Math.max(1e-6, weights[idx]);
            if (cum >= half) {
                return values[idx];
            }
        }
        return values[order[n - 1]];
    }

    /** True when {@code capMah} sits at or above the 1.10× effective-design bound ceiling. */
    static boolean isBoundPinned(double capMah, int designMah, boolean halfScale) {
        if (designMah <= 0 || !(capMah > 0)) {
            return false;
        }
        double designEff = designMah / (halfScale ? 2.0 : 1.0);
        return capMah >= designEff * HEALTH_BOUND_HIGH * 0.9995;
    }

    /**
     * True when a session's stored capacity was overwritten verbatim from CHARGE_COUNTER (matching CC-implied
     * capacity within 0.1%) while its non-zero pure integration disagreed by more than 5%. Blended sessions
     * (50/50 or 75/25) and pure CC rescues of a zero/broken sensor return false and remain eligible.
     */
    static boolean isCounterSourced(double estCapMah, double intCapMah, int deltaPct,
                                    double ccStartMah, double ccEndMah) {
        if (!(estCapMah > 0) || !(intCapMah > 0) || deltaPct < MIN_ESTIMATE_PCT
                || !(ccStartMah > 0) || !(ccEndMah > ccStartMah)) {
            return false;
        }
        double ccEst1 = ((ccEndMah - ccStartMah) / deltaPct) * 100.0;
        double ccEst2 = ccEst1 / 2.0;
        boolean matchesCc = Math.abs(estCapMah - ccEst1) <= estCapMah * 0.001
                || Math.abs(estCapMah - ccEst2) <= estCapMah * 0.001;
        if (!matchesCc) {
            return false;
        }
        return Math.abs(intCapMah - estCapMah) / estCapMah > 0.05;
    }

    /**
     * True when a session is a clean, high-confidence health sample: ended at ≥ 90%, gained ≥ 30%, spent at most
     * max(60 s, 20% of duration) in bypass/hold, is not bound-pinned, and is not unverified counter-sourced.
     */
    static boolean isSessionClean(HealthInput in, int designMah, boolean halfScale) {
        int delta = in.deltaPct();
        if (in.endLevel < HEALTH_CLEAN_END_LEVEL || delta < HEALTH_CLEAN_MIN_DELTA) {
            return false;
        }
        long maxBypass = Math.max(HEALTH_CLEAN_MIN_BYPASS_FLOOR_MS,
                Math.round(Math.max(0, in.durMs) * HEALTH_CLEAN_MAX_BYPASS_FRAC));
        if (in.bypassMs > maxBypass) {
            return false;
        }
        if (isBoundPinned(in.capacityMah, designMah, halfScale)) {
            return false;
        }
        return !isCounterSourced(in.capacityMah, in.intCapacityMah, delta, in.ccStartMah, in.ccEndMah);
    }

    /**
     * Detects synthetic level-derived {@code CHARGE_COUNTER} implementations across recorded charge sessions:
     * when at least 6 sessions have valid CC deltas and ≥ 60% of them yield the exact same implied full capacity
     * within 0.01%, the counter is mathematically computed as {@code level × constant} rather than measured.
     */
    static boolean isCounterLevelDerived(double[] ccStarts, double[] ccEnds, int[] deltas) {
        int n = Math.min(ccStarts.length, Math.min(ccEnds.length, deltas.length));
        double[] ests = new double[n];
        int count = 0;
        for (int i = 0; i < n; i++) {
            if (ccStarts[i] > 0 && ccEnds[i] > ccStarts[i] && deltas[i] >= MIN_ESTIMATE_PCT) {
                ests[count++] = ((ccEnds[i] - ccStarts[i]) / deltas[i]) * 100.0;
            }
        }
        if (count < 6) {
            return false;
        }
        int bestCluster = 0;
        for (int i = 0; i < count; i++) {
            double ref = ests[i];
            int matches = 0;
            for (int j = 0; j < count; j++) {
                if (Math.abs(ests[j] - ref) <= ref * 1.0e-4) {
                    matches++;
                }
            }
            if (matches > bestCluster) {
                bestCluster = matches;
            }
        }
        return (bestCluster / (double) count) >= 0.60;
    }

    /**
     * Filters session capacities against [0.50, 1.10] × effective design and, when at least 3 pass bounds,
     * rejects outliers outside [0.70, 1.30] × median. Returns a boolean mask of kept entries.
     */
    static boolean[] filterSessionOutliers(double[] caps, int designMah, boolean halfScale) {
        int n = caps.length;
        boolean[] keep = new boolean[n];
        double designEff = designMah > 0 ? designMah / (halfScale ? 2.0 : 1.0) : 0;
        double minBound = designEff > 0 ? designEff * HEALTH_BOUND_LOW : 0;
        double maxBound = designEff > 0 ? designEff * HEALTH_BOUND_HIGH : Double.MAX_VALUE;
        int boundPass = 0;
        for (int i = 0; i < n; i++) {
            if (caps[i] > 0 && caps[i] >= minBound && caps[i] <= maxBound) {
                keep[i] = true;
                boundPass++;
            }
        }
        if (boundPass < 3) {
            return keep;
        }
        double[] passed = new double[boundPass];
        for (int i = 0, j = 0; i < n; i++) {
            if (keep[i]) {
                passed[j++] = caps[i];
            }
        }
        double med = median(passed);
        double lo = med * HEALTH_OUTLIER_LOW;
        double hi = med * HEALTH_OUTLIER_HIGH;
        int medianKept = 0;
        boolean[] refined = new boolean[n];
        for (int i = 0; i < n; i++) {
            if (keep[i] && caps[i] >= lo && caps[i] <= hi) {
                refined[i] = true;
                medianKept++;
            }
        }
        return medianKept > 0 ? refined : keep;
    }

    /** Cycle-count cross-check verdicts comparing session health against multi-level CHARGE_COUNTER health. */
    static final int CYCLE_VERDICT_NEUTRAL = 0;
    static final int CYCLE_VERDICT_COUNTER = 1;
    static final int CYCLE_VERDICT_INTEGRATION = 2;

    /**
     * Expected lower bound on plausible battery health fraction given hardware cycle count (for ≥ 10 cycles):
     * {@code 0.97 - 0.0004 * cycles}.
     */
    static double cycleExpectedFloor(int phoneCycles) {
        if (phoneCycles < 10) {
            return 0.0;
        }
        return Math.max(0.0, 0.97 - 0.0004 * phoneCycles);
    }

    /**
     * Cross-checks session health against multi-level CHARGE_COUNTER health using hardware cycle count when the
     * two disagree by more than 5 health points: if only one sits inside {@code [cycleExpectedFloor, 1.05]},
     * favors that source (blocking integration veto while sessions are still calibrating).
     */
    static int cycleHealthVerdict(boolean phoneCyclesValid, int phoneCycles, double sessionHealthPct,
                                  boolean sessionCalibrating, double gaugeHealthPct) {
        if (!phoneCyclesValid || phoneCycles < 10
                || Double.isNaN(sessionHealthPct) || !(sessionHealthPct > 0)
                || Double.isNaN(gaugeHealthPct) || !(gaugeHealthPct > 0)) {
            return CYCLE_VERDICT_NEUTRAL;
        }
        double sessFrac = sessionHealthPct / 100.0;
        double gaugeFrac = gaugeHealthPct / 100.0;
        if (Math.abs(sessFrac - gaugeFrac) <= 0.05) {
            return CYCLE_VERDICT_NEUTRAL;
        }
        double floor = cycleExpectedFloor(phoneCycles);
        boolean gaugePlausible = gaugeFrac >= floor && gaugeFrac <= 1.05;
        boolean sessPlausible = sessFrac >= floor && sessFrac <= 1.05;
        if (gaugePlausible && !sessPlausible) {
            return CYCLE_VERDICT_COUNTER;
        }
        if (sessPlausible && !gaugePlausible && !sessionCalibrating) {
            return CYCLE_VERDICT_INTEGRATION;
        }
        return CYCLE_VERDICT_NEUTRAL;
    }

    /**
     * Evaluates battery health from qualifying charge sessions (ordered oldest-first or arbitrary; sorted
     * internally by {@link HealthInput#endWall} newest-first):
     * <ol>
     *   <li>Excludes bound-pinned (≥ 1.10× design) and unverified counter-sourced sessions.</li>
     *   <li>Keeps up to the 25 most recent sessions.</li>
     *   <li>Filters bounds [0.50, 1.10]× design and rejects ±30% median outliers when ≥ 3 sessions exist.</li>
     *   <li>Prefers clean sessions (endLevel ≥ 90%, delta ≥ 30%, low bypass) once ≥ 3 clean sessions exist.</li>
     *   <li>Takes the latest 5 sessions and computes their %-weighted median.</li>
     * </ol>
     */
    static HealthSessionResult evaluateHealthSessions(List<HealthInput> inputs, int designMah, int cellScale,
                                                      boolean partialOnly) {
        HealthSessionResult r = new HealthSessionResult();
        if (inputs == null || inputs.isEmpty()) {
            return r;
        }
        int scale = cellScale == 2 ? 2 : 1;
        boolean halfScale = scale == 2;
        List<HealthInput> eligible = new ArrayList<>(inputs.size());
        for (int i = 0, sz = inputs.size(); i < sz; i++) {
            HealthInput in = inputs.get(i);
            if (!(in.capacityMah > 0)) {
                continue;
            }
            if (isBoundPinned(in.capacityMah, designMah, halfScale)) {
                continue;
            }
            if (isCounterSourced(in.capacityMah, in.intCapacityMah, in.deltaPct(), in.ccStartMah, in.ccEndMah)) {
                continue;
            }
            eligible.add(in);
        }
        if (eligible.isEmpty()) {
            return r;
        }
        // Sort newest-first and keep at most HEALTH_MAX_RECENT_POOL (25) sessions.
        eligible.sort(new java.util.Comparator<HealthInput>() {
            @Override
            public int compare(HealthInput a, HealthInput b) {
                return Long.compare(b.endWall, a.endWall);
            }
        });
        if (eligible.size() > HEALTH_MAX_RECENT_POOL) {
            eligible = new ArrayList<>(eligible.subList(0, HEALTH_MAX_RECENT_POOL));
        }

        int n = eligible.size();
        double[] caps = new double[n];
        for (int i = 0; i < n; i++) {
            caps[i] = eligible.get(i).capacityMah;
        }
        boolean[] keep = filterSessionOutliers(caps, designMah, halfScale);
        double designEff = designMah > 0 ? designMah / (halfScale ? 2.0 : 1.0) : 0;
        double minBound = designEff > 0 ? designEff * HEALTH_BOUND_LOW : 0;
        double maxBound = designEff > 0 ? designEff * HEALTH_BOUND_HIGH : Double.MAX_VALUE;

        List<HealthInput> inliers = new ArrayList<>(n);
        List<HealthInput> cleanInliers = new ArrayList<>(n);
        int outliers = 0;
        for (int i = 0; i < n; i++) {
            HealthInput in = eligible.get(i);
            if (keep[i]) {
                inliers.add(in);
                if (isSessionClean(in, designMah, halfScale)) {
                    cleanInliers.add(in);
                }
            } else if (in.capacityMah >= minBound && in.capacityMah <= maxBound) {
                outliers++;
            }
        }
        r.outliersRejected = outliers;
        r.sessionsInlier = inliers.size();
        r.cleanSessions = cleanInliers.size();
        if (inliers.isEmpty()) {
            return r;
        }

        List<HealthInput> pool;
        if (cleanInliers.size() >= HEALTH_CLEAN_MIN_COUNT) {
            pool = cleanInliers;
            r.usedCleanOnly = true;
        } else {
            pool = inliers;
            r.usedCleanOnly = false;
        }
        int useCount = Math.min(HEALTH_ESTIMATOR_WINDOW, pool.size());
        double[] uCaps = new double[useCount];
        double[] uWeights = new double[useCount];
        for (int i = 0; i < useCount; i++) {
            HealthInput in = pool.get(i);
            uCaps[i] = in.capacityMah * scale;
            uWeights[i] = Math.max(1.0, in.deltaPct());
        }
        double estCap = weightedMedian(uCaps, uWeights);
        r.capacityMah = estCap;
        r.sessionsUsed = useCount;

        double maxDev = 0;
        if (useCount >= 2 && estCap > 0) {
            for (int i = 0; i < useCount; i++) {
                double rel = Math.abs(uCaps[i] - estCap) / estCap;
                if (rel > maxDev) {
                    maxDev = rel;
                }
            }
            r.maxRelDev = maxDev;
        }

        double rawPct = designMah > 0 && estCap > 0 ? (estCap / designMah) * 100.0 : Double.NaN;
        if (!Double.isNaN(rawPct)) {
            r.healthPct = Math.min(HEALTH_MAX_DISPLAY_PCT, rawPct);
            double spreadFrac = Double.isNaN(r.maxRelDev) ? PRIOR_SCATTER : Math.max(0.01, r.maxRelDev);
            r.spreadSePct = spreadFrac * r.healthPct;
        }

        boolean mixedUnclean = !r.usedCleanOnly && r.cleanSessions < r.sessionsInlier;
        if (partialOnly) {
            r.confidenceTier = HEALTH_CONF_APPROXIMATE;
            r.confidencePct = Math.min(45.0, 20.0 + useCount * 5.0);
        } else if (useCount < HEALTH_ESTIMATOR_WINDOW || (!Double.isNaN(rawPct) && rawPct >= HEALTH_MAX_DISPLAY_PCT)) {
            r.confidenceTier = HEALTH_CONF_CALIBRATING;
            r.confidencePct = Math.min(65.0, 30.0 + useCount * 8.0);
        } else if (maxDev > HEALTH_VERIFIED_SPREAD || (!Double.isNaN(rawPct) && rawPct >= 97.0) || mixedUnclean) {
            r.confidenceTier = HEALTH_CONF_ESTIMATED;
            r.confidencePct = Math.max(70.0, Math.min(84.0, 84.0 - maxDev * 50.0));
        } else {
            r.confidenceTier = HEALTH_CONF_VERIFIED;
            r.confidencePct = Math.max(85.0, Math.min(98.0, 98.0 - maxDev * 100.0));
        }
        return r;
    }

    /** Convenience overload inferring calibration state from session count. */
    static boolean shouldPreferGaugeHealth(double sessionHealthPct, int sessionCount, GaugeTracker.Summary gt,
                                           boolean ccSocDerived, boolean phoneCyclesValid, int phoneCycles) {
        int tier = sessionCount < HEALTH_ESTIMATOR_WINDOW ? HEALTH_CONF_CALIBRATING : HEALTH_CONF_ESTIMATED;
        return shouldPreferGaugeHealth(sessionHealthPct, sessionCount, tier, gt, ccSocDerived,
                phoneCyclesValid, phoneCycles);
    }

    /**
     * Decides whether a mature multi-level real {@code CHARGE_COUNTER} should supply headline health instead of
     * charge sessions (when no sessions exist yet, a verified coulomb accumulator disagrees with sessions above
     * 100% design, or hardware cycle count corroborates the gauge while rejecting out-of-band sessions).
     */
    static boolean shouldPreferGaugeHealth(double sessionHealthPct, int sessionCount, int sessionConfidenceTier,
                                           GaugeTracker.Summary gt, boolean ccSocDerived,
                                           boolean phoneCyclesValid, int phoneCycles) {
        if (gt == null || !gt.healthEligible || ccSocDerived || Double.isNaN(gt.impliedOverDesign)) {
            return false;
        }
        double gaugePct = gt.impliedOverDesign * 100.0;
        boolean calibrating = sessionConfidenceTier == HEALTH_CONF_CALIBRATING || sessionCount < HEALTH_ESTIMATOR_WINDOW;
        int verdict = cycleHealthVerdict(phoneCyclesValid, phoneCycles, sessionHealthPct, calibrating, gaugePct);
        if (verdict == CYCLE_VERDICT_INTEGRATION) {
            return false;
        }
        if (sessionCount <= 0 || Double.isNaN(sessionHealthPct)) {
            return true;
        }
        if (sessionHealthPct > 100.0 && gt.coulombAccumulator) {
            return true;
        }
        return verdict == CYCLE_VERDICT_COUNTER;
    }

    /** The health average and how sure it is. */
    static final class Health {
        /** Weighted mean capacity of the sessions kept, or -1 with none. */
        double capacityMah = -1;
        int sessions;
        int outliers;
        /** Scatter between charges (fraction of capacity), the observed one pooled with {@link #PRIOR_SCATTER}. */
        double scatter = Double.NaN;
        /** Standard error of the average from that scatter, as a fraction of capacity, and its degrees of freedom. */
        double randomRelSe = Double.NaN;
        double randomDf = Double.NaN;
        /**
         * Leave-one-out check: mean squared standardised error of each charge predicted from the others, over
         * what the model expects (1 when it describes the charges; NaN below {@link #LOO_MIN} charges). Above 1
         * the random part is widened by its square root; it is never narrowed.
         */
        double looRatio = Double.NaN;
        /**
         * Cross-check against the capacity measured while discharging: their relative difference (charge minus
         * discharge, over charge); the part of it chance doesn't explain; the current-reading offset it implies
         * (mA, signed, as an offset in the magnitude, the larger of the two readings); the midpoint correction
         * made to the charge capacity (relative, already applied to capacityMah); and the correction's own noise
         * (1 SD). NaN without one.
         */
        double crossDiff = Double.NaN;
        double crossExcess = Double.NaN;
        double offsetMa = Double.NaN;
        double offsetCorrection = Double.NaN;
        double methodBias = Double.NaN;
        /** The shift of unknown sign left after the midpoint correction (relative; see {@link #health}). */
        double methodShift = Double.NaN;
        /**
         * The errors in health points: random, systematic (gain and method bias), the ±shift and all three;
         * NaN without a design.
         */
        double randomSePct = Double.NaN;
        double systematicSePct = Double.NaN;
        double methodShiftPct = Double.NaN;
        double sePct = Double.NaN;
        /** Confidence 0-100 that the true health lies within ±tolerance points; NaN until cross-checked. */
        double confidencePct = Double.NaN;
    }

    /**
     * Weighted average of per-session capacities, each weighted by the % it charged (a longer charge measures
     * more precisely). With four or more sessions, any further than {@link #OUTLIER_SIGMA} robust standard
     * deviations (1.4826 × MAD) from the median is left out.
     *
     * <p>Its uncertainty is a budget. Random: the scatter between charges (weighted sample variance, Kish's
     * effective number of charges), pooled with {@link #PRIOR_SCATTER} worth {@link #PRIOR_DF} degrees of freedom,
     * over the effective number of charges, widened if the leave-one-out check finds the charges scatter more
     * than that. Systematic: {@link #SENSOR_CALIBRATION} for the sensor's gain, plus what the cross-check against
     * the discharge capacity leaves. A constant offset o in the current reading shifts each method by o ÷ its
     * average current, but which way depends on the sensor: an offset in the reading's magnitude raises charge and
     * discharge alike (the charge estimate is then off by −d × Ī_dis ÷ (Ī_ch − Ī_dis)), while an offset in the
     * signed reading, the usual fault, raises one and lowers the other, since charging is integrated signed and
     * discharging as a magnitude (off by +d × Ī_dis ÷ (Ī_ch + Ī_dis)). Nothing in the phone tells them apart, so
     * the estimate is corrected to the midpoint of the two and the half-distance stays as a shift of unknown sign
     * (simulation: correcting by either model alone overstates confidence by 7-49 points when the other one
     * holds). Plus that correction's own noise: the larger share times chance's part of d. A charge at ~2 A
     * carries only ~8% of a slow drain's shift, so the difference moves health little. Without the currents
     * nothing is corrected and all of the unexplained difference counts. The confidence is Student's t on all of
     * it (see {@link #confidence}); it is only given once that cross-check exists.
     *
     * @param crossMah    capacity measured while discharging, or ≤ 0 when there isn't one yet
     * @param crossRelSd  its own uncertainty from whole-% steps (fraction)
     * @param chargeMa    average current of the charges between their edges, NaN when unknown
     * @param dischargeMa average current of the discharge it rests on, NaN when unknown
     */
    static Health health(double[] caps, double[] weights, int designMah, double tolerancePct, double crossMah,
                         double crossRelSd, double chargeMa, double dischargeMa) {
        return health(caps, weights, designMah, tolerancePct, crossMah, crossRelSd, chargeMa, dischargeMa, true);
    }

    /**
     * @param crossFromSameSensor true when crossMah came from the same current sensor as the charges (so the
     *                            offset-vs-current model applies); false when crossMah came from a separate fuel
     *                            gauge charge counter, where any unexplained gap counts directly as methodBias
     */
    static Health health(double[] caps, double[] weights, int designMah, double tolerancePct, double crossMah,
                         double crossRelSd, double chargeMa, double dischargeMa, boolean crossFromSameSensor) {
        Health h = new Health();
        int n = caps.length;
        if (n == 0) {
            return h;
        }
        boolean[] keep = new boolean[n];
        Arrays.fill(keep, true);
        if (n == 3) {
            // Early 3-session outlier guard: when two sessions agree closely (≤ 3%) and the third sits > 12%
            // away from them, reject the lone rogue session instead of letting it drag the early health average.
            int lo = 0, hi = 0;
            for (int i = 1; i < 3; i++) {
                if (caps[i] < caps[lo]) {
                    lo = i;
                }
                if (caps[i] > caps[hi]) {
                    hi = i;
                }
            }
            if (lo != hi) {
                int midIdx = 3 - lo - hi;
                double dLo = caps[midIdx] - caps[lo];
                double dHi = caps[hi] - caps[midIdx];
                int loneIdx = dLo <= dHi ? hi : lo;
                double pairA = dLo <= dHi ? caps[lo] : caps[midIdx];
                double pairB = dLo <= dHi ? caps[midIdx] : caps[hi];
                double pairMid = (pairA + pairB) / 2.0;
                if (pairMid > 0
                        && Math.abs(pairB - pairA) / pairMid <= 0.03
                        && Math.abs(caps[loneIdx] - pairMid) / pairMid > 0.12) {
                    keep[loneIdx] = false;
                    h.outliers = 1;
                }
            }
        } else if (n >= 4) {
            double med = median(caps);
            double[] dev = new double[n];
            for (int i = 0; i < n; i++) {
                dev[i] = Math.abs(caps[i] - med);
            }
            double robustSd = 1.4826 * median(dev);
            // If more than half the sessions tie identically, MAD is zero: fall back to the prior scatter scale so
            // an extreme outlier isn't spared by the tie. Otherwise floor at 0.5% so quantized gauges with tiny
            // non-zero MAD don't falsely drop normal sessions.
            double scale = robustSd > 0 ? Math.max(robustSd, 0.005 * Math.abs(med)) : PRIOR_SCATTER * Math.abs(med);
            if (scale > 0) {
                for (int i = 0; i < n; i++) {
                    if (dev[i] > OUTLIER_SIGMA * scale) {
                        keep[i] = false;
                        h.outliers++;
                    }
                }
            }
        }
        int kept = 0;
        for (boolean k : keep) {
            kept += k ? 1 : 0;
        }
        double[] kc = new double[kept];
        double[] kw = new double[kept];
        for (int i = 0, j = 0; i < n; i++) {
            if (keep[i]) {
                kc[j] = caps[i];
                kw[j++] = weights[i] > 0 ? weights[i] : 1;
            }
        }
        double[] all = scatter(kc, kw, -1);
        double m = all[0];
        h.capacityMah = m;
        h.sessions = kept;
        h.scatter = Math.sqrt(all[1]);
        h.randomRelSe = Math.sqrt(all[1] / all[2]);
        h.randomDf = all[3];
        if (kept >= LOO_MIN) {
            double sum = 0;
            for (int i = 0; i < kept; i++) {
                double[] rest = scatter(kc, kw, i);
                double z = (kc[i] / rest[0] - 1) / Math.sqrt(rest[1] * (1 + 1 / rest[2]));
                sum += z * z / (rest[3] / (rest[3] - 2)); // E[t²] = df / (df - 2)
            }
            h.looRatio = sum / kept;
            if (h.looRatio > 1) {
                h.randomRelSe *= Math.sqrt(h.looRatio);
            }
        }
        double shift = 0;
        if (crossMah > 0 && !Double.isNaN(crossRelSd)) {
            h.crossDiff = (m - crossMah) / m;
            double chance = h.randomRelSe * h.randomRelSe + crossRelSd * crossRelSd;
            h.crossExcess = Math.sqrt(Math.max(0, h.crossDiff * h.crossDiff - chance));
            if (crossFromSameSensor && chargeMa >= MIN_CURRENT_RATIO * dischargeMa && dischargeMa > 0) {
                double d = h.crossDiff;
                double impliedOffset = -d / (1 / dischargeMa - 1 / chargeMa);
                if (Math.abs(impliedOffset) <= MAX_OFFSET_MA) {
                    double same = Math.min(MAX_OFFSET_SHARE, dischargeMa / (chargeMa - dischargeMa));
                    double signed = dischargeMa / (chargeMa + dischargeMa);
                    // When a very large offset shrinks measured dischargeMa toward zero (d > 0.25), smoothly recover
                    // an unshrunk effective discharge current for the shift budget while keeping corr symmetric
                    // and preserving tight calibration under normal/moderate offsets.
                    double shrink = d > 0.25 ? Math.min(0.5, 1.5 * (d - 0.25)) : 0;
                    double effDisMa = dischargeMa / (1.0 - shrink);
                    double effSame = chargeMa > effDisMa
                            ? Math.min(MAX_OFFSET_SHARE, effDisMa / (chargeMa - effDisMa))
                            : MAX_OFFSET_SHARE;
                    double effSigned = effDisMa / (chargeMa + effDisMa);
                    h.offsetMa = impliedOffset;
                    double corr = (d * same - d * signed) / 2;
                    double corrected = m * (1 + corr);
                    if (plausible(corrected, designMah)) {
                        h.offsetCorrection = corr;
                        h.methodShift = Math.abs(d) * (effSame + effSigned) / 2;
                        m = corrected;
                        h.capacityMah = m;
                        h.methodBias = same * Math.sqrt(chance);
                        shift = h.methodShift;
                    } else {
                        h.methodBias = h.crossExcess;
                    }
                } else {
                    // Too large to be a pure ADC offset: clamp implied offset for downstream checks and count the
                    // full unexplained disagreement as systematic method bias.
                    h.offsetMa = Math.copySign(MAX_OFFSET_MA, impliedOffset);
                    h.methodBias = h.crossExcess;
                }
            } else if (crossFromSameSensor && chargeMa > 0 && chargeMa < MIN_CURRENT_RATIO * dischargeMa
                    && dischargeMa > 0) {
                // Slow charger (chargeMa < 2 * dischargeMa): leave capacity uncorrected, but budget the amplified
                // same-direction offset shift since charge and discharge biases partially cancel in crossDiff.
                double same = chargeMa > dischargeMa
                        ? Math.min(MAX_OFFSET_SHARE, dischargeMa / (chargeMa - dischargeMa))
                        : MAX_OFFSET_SHARE;
                double signed = dischargeMa / (chargeMa + dischargeMa);
                h.methodBias = Math.max(h.crossExcess, same * Math.sqrt(chance));
                shift = Math.min(0.25, Math.abs(h.crossDiff) * (same + signed) / 2);
                h.methodShift = shift;
            } else {
                h.methodBias = h.crossExcess;
                if (!crossFromSameSensor) {
                    shift = h.crossExcess;
                    h.methodShift = shift;
                }
            }
        }
        finishHealthBudget(h, designMah, tolerancePct, shift);
        return h;
    }

    /**
     * Applies an additional cross-check from an independent sensor (e.g. a trusted fuel gauge charge counter on a
     * phone whose primary cross-check used the current sensor). It only widens systematic uncertainty when the
     * second sensor disagrees more than already budgeted; it never narrows confidence.
     */
    static void applySecondCrossCheck(Health h, double secondCrossMah, double secondCrossRelSd, int designMah,
                                      double tolerancePct) {
        if (h == null || !(h.capacityMah > 0) || !(secondCrossMah > 0) || Double.isNaN(secondCrossRelSd)) {
            return;
        }
        double diff = (h.capacityMah - secondCrossMah) / h.capacityMah;
        double chance = h.randomRelSe * h.randomRelSe + secondCrossRelSd * secondCrossRelSd;
        double excess = Math.sqrt(Math.max(0, diff * diff - chance));
        if (Double.isNaN(h.crossExcess) || excess > h.crossExcess) {
            h.crossExcess = excess;
        }
        double prevShift = Double.isNaN(h.methodShift) ? 0 : h.methodShift;
        boolean widenBias = Double.isNaN(h.methodBias) || excess > h.methodBias;
        boolean widenShift = excess > prevShift;
        if (widenBias || widenShift) {
            if (widenBias) {
                h.methodBias = excess;
            }
            double shift = Math.max(prevShift, excess);
            if (widenShift) {
                h.methodShift = shift;
            }
            finishHealthBudget(h, designMah, tolerancePct, shift);
        }
    }

    private static void finishHealthBudget(Health h, int designMah, double tolerancePct, double shift) {
        if (designMah <= 0 || !(h.capacityMah > 0)) {
            return;
        }
        double toPoints = h.capacityMah / designMah * 100.0;
        h.randomSePct = h.randomRelSe * toPoints;
        if (Double.isNaN(h.methodBias)) {
            return;
        }
        h.systematicSePct = Math.hypot(SENSOR_CALIBRATION, h.methodBias) * toPoints;
        h.methodShiftPct = shift * toPoints;
        h.sePct = Math.sqrt(h.randomSePct * h.randomSePct + h.systematicSePct * h.systematicSePct
                + h.methodShiftPct * h.methodShiftPct);
        h.confidencePct = 100.0 * confidence(tolerancePct, h.randomSePct, h.randomDf, h.systematicSePct,
                h.methodShiftPct);
    }

    /**
     * The weighted mean and the pooled scatter of the capacities, leaving index skip out (-1: none).
     *
     * @return {mean, pooled relative variance of one charge, Kish's effective number of charges, degrees of
     * freedom}. One charge has no observed scatter: the prior alone speaks for it.
     */
    private static double[] scatter(double[] caps, double[] weights, int skip) {
        double sw = 0;
        double sw2 = 0;
        double swx = 0;
        for (int i = 0; i < caps.length; i++) {
            if (i != skip) {
                sw += weights[i];
                sw2 += weights[i] * weights[i];
                swx += weights[i] * caps[i];
            }
        }
        double m = swx / sw;
        double ss = 0;
        for (int i = 0; i < caps.length; i++) {
            if (i != skip) {
                ss += weights[i] * (caps[i] - m) * (caps[i] - m);
            }
        }
        double nEff = sw * sw / sw2;
        double dfObserved = nEff > 1 ? nEff - 1 : 0;
        double observed = dfObserved > 0 ? ss / sw * nEff / (nEff - 1) / (m * m) : 0;
        double pooled = (PRIOR_DF * PRIOR_SCATTER * PRIOR_SCATTER + dfObserved * observed) / (PRIOR_DF + dfObserved);
        return new double[]{m, pooled, nEff, PRIOR_DF + dfObserved};
    }

    /**
     * Chance the true value lies within ±tolerance of an estimate whose error has a random part (standard error
     * randomSe, itself estimated with randomDf degrees of freedom) and an independent systematic part of known
     * standard deviation systematicSd: Student's t on the combined standard error, its degrees of freedom by
     * Welch–Satterthwaite (the known part has infinitely many). NaN when the random part is unknown.
     */
    static double confidence(double tolerance, double randomSe, double randomDf, double systematicSd) {
        return confidence(tolerance, randomSe, randomDf, systematicSd, 0);
    }

    /**
     * As above with the error also shifted by ±shift, either sign equally likely: the mean of the chances that
     * the error lies within ±tolerance when shifted each way.
     */
    static double confidence(double tolerance, double randomSe, double randomDf, double systematicSd, double shift) {
        if (Double.isNaN(randomSe) || Double.isNaN(systematicSd) || Double.isNaN(shift) || !(randomDf > 0)) {
            return Double.NaN;
        }
        double total = Math.hypot(randomSe, systematicSd);
        double s = Math.abs(shift);
        if (total == 0) {
            return s <= tolerance ? 1.0 : 0.0;
        }
        double df = randomSe == 0 ? 1e7 : Math.min(1e7, randomDf * Math.pow(total / randomSe, 4));
        if (s == 0) {
            return TDist.central(tolerance / total, df);
        }
        // P(|E + s| ≤ tol) = F((tol − s)/σ) − F((−tol − s)/σ), the same for −s, with F(−x) = 1 − F(x).
        return Math.max(0, tCdf((tolerance - s) / total, df) + tCdf((tolerance + s) / total, df) - 1);
    }

    /** Student's t distribution function. */
    static double tCdf(double x, double df) {
        double c = TDist.central(Math.abs(x), df);
        return x >= 0 ? 0.5 + c / 2 : 0.5 - c / 2;
    }

    /**
     * Relative uncertainty (1 SD) of the % pooled runs of segments dropped, from whole-% steps. A run's step count
     * is off its true drop by less than one step, within a range of one step, so its variance is at most 1/4
     * (Popoviciu); runs start and end independently, so √(runs / 4) bounds the total. NaN without data.
     */
    static double stepUncertainty(int runs, double pct) {
        return runs > 0 && pct > 0 ? Math.sqrt(runs / 4.0) / pct : Double.NaN;
    }

    /** The standard normal distribution function, from erfc (Numerical Recipes' erfcc, error below 1.2e-7). */
    static double normalCdf(double z) {
        double x = Math.abs(z) / Math.sqrt(2);
        double t = 1 / (1 + 0.5 * x);
        double erfc = t * Math.exp(-x * x - 1.26551223 + t * (1.00002368 + t * (0.37409196 + t * (0.09678418
                + t * (-0.18628806 + t * (0.27886807 + t * (-1.13520398 + t * (1.48851587 + t * (-0.82215223
                + t * 0.17087277)))))))));
        return z >= 0 ? 1 - erfc / 2 : erfc / 2;
    }

    static double median(double[] v) {
        double[] s = v.clone();
        Arrays.sort(s);
        int n = s.length;
        return n % 2 == 1 ? s[n / 2] : (s[n / 2 - 1] + s[n / 2]) / 2.0;
    }

    /**
     * Least-squares health trend through (time, value) points, optionally with each charge's battery temperature
     * as a second variable: measured capacity rises and falls with temperature, and over seasons that alone looks
     * like wear (in the simulation a ±8 °C seasonal swing made the time-only trend 40-55% wrong for months; with
     * temperature in the fit 12-19%).
     */
    static final class LineFit {
        final int n;
        final int df;
        final double slopePerDay;
        /**
         * Standard error of the slope from the residual scatter (n - 2 degrees of freedom, n - 3 with
         * temperature); NaN without spare points.
         */
        final double slopeSePerDay;
        final double spanDays;
        /** Change per °C, NaN when temperature isn't in the fit. */
        final double perDegree;
        private final double meanDay;
        private final double meanY;
        private final double meanTemp;

        private LineFit(int n, int df, double slopePerDay, double slopeSePerDay, double spanDays, double perDegree,
                        double meanDay, double meanY, double meanTemp) {
            this.n = n;
            this.df = df;
            this.slopePerDay = slopePerDay;
            this.slopeSePerDay = slopeSePerDay;
            this.spanDays = spanDays;
            this.perDegree = perDegree;
            this.meanDay = meanDay;
            this.meanY = meanY;
            this.meanTemp = meanTemp;
        }

        /** @return the fit, or null with fewer than two points or all points at the same moment */
        static LineFit of(double[] xMs, double[] y) {
            return of(xMs, y, null);
        }

        /**
         * With temp (°C per point, or null) the fit also takes temperature out, and its value at a moment is the
         * health at the charges' mean temperature. Null when the points can't separate time from temperature.
         */
        static LineFit of(double[] xMs, double[] y, double[] temp) {
            int n = Math.min(xMs.length, y.length);
            boolean withTemp = temp != null;
            if (n < (withTemp ? 3 : 2)) {
                return null;
            }
            double mx = 0;
            double my = 0;
            double mt = 0;
            double minDay = Double.MAX_VALUE;
            double maxDay = -Double.MAX_VALUE;
            for (int i = 0; i < n; i++) {
                double d = xMs[i] / DAY_MS;
                mx += d;
                my += y[i];
                mt += withTemp ? temp[i] : 0;
                minDay = Math.min(minDay, d);
                maxDay = Math.max(maxDay, d);
            }
            mx /= n;
            my /= n;
            mt /= n;
            double sxx = 0;
            double sxy = 0;
            double syy = 0;
            double stt = 0;
            double sxt = 0;
            double sty = 0;
            for (int i = 0; i < n; i++) {
                double dx = xMs[i] / DAY_MS - mx;
                double dy = y[i] - my;
                sxx += dx * dx;
                sxy += dx * dy;
                syy += dy * dy;
                if (withTemp) {
                    double dt = temp[i] - mt;
                    stt += dt * dt;
                    sxt += dx * dt;
                    sty += dt * dy;
                }
            }
            if (sxx <= 1e-9) {
                return null;
            }
            if (!withTemp) {
                double slope = sxy / sxx;
                double rss = Math.max(0, syy - slope * sxy);
                double se = n > 2 ? Math.sqrt(rss / (n - 2) / sxx) : Double.NaN;
                return new LineFit(n, n - 2, slope, se, maxDay - minDay, Double.NaN, mx, my, Double.NaN);
            }
            double det = sxx * stt - sxt * sxt;
            if (!(det > 1e-9 * sxx * stt) || stt <= 1e-9) {
                return null; // no temperature spread, or temperature moving in lockstep with time
            }
            double slope = (stt * sxy - sxt * sty) / det;
            double perDegree = (sxx * sty - sxt * sxy) / det;
            double rss = Math.max(0, syy - slope * sxy - perDegree * sty);
            double se = n > 3 ? Math.sqrt(rss / (n - 3) * stt / det) : Double.NaN;
            return new LineFit(n, n - 3, slope, se, maxDay - minDay, perDegree, mx, my, mt);
        }

        /**
         * Robust fit that rejects gross outliers before fitting: with 5 or more points, any point whose residual
         * from a MAD-screened pass lies more than {@link #OUTLIER_SIGMA} robust SDs from the median residual is
         * dropped, then OLS is refit on the remaining points.
         */
        static LineFit ofRobust(double[] xMs, double[] y, double[] temp) {
            int n = Math.min(xMs.length, y.length);
            boolean withTemp = temp != null;
            if (n < 5) {
                return of(xMs, y, temp);
            }
            // First screen extreme y outliers relative to the median so a single wild leverage point cannot pull
            // the initial OLS fit toward itself.
            double medY = median(y);
            double[] absDevY = new double[n];
            for (int i = 0; i < n; i++) {
                absDevY[i] = Math.abs(y[i] - medY);
            }
            double yScale = Math.max(1.4826 * median(absDevY), 1.5);
            boolean[] keep = new boolean[n];
            int kept = 0;
            for (int i = 0; i < n; i++) {
                keep[i] = absDevY[i] <= 4.0 * yScale;
                if (keep[i]) {
                    kept++;
                }
            }
            LineFit init = kept >= (withTemp ? 4 : 3) ? fitSubset(xMs, y, temp, keep, kept) : of(xMs, y, temp);
            if (init == null) {
                return of(xMs, y, temp);
            }
            double[] res = new double[n];
            for (int i = 0; i < n; i++) {
                double pred = withTemp ? init.at(xMs[i], temp[i]) : init.at(xMs[i]);
                res[i] = y[i] - pred;
            }
            double medR = median(res);
            double[] absR = new double[n];
            for (int i = 0; i < n; i++) {
                absR[i] = Math.abs(res[i] - medR);
            }
            // Floor at 0.5 health points so a near-exact line doesn't discard normal 0.1-point jitter.
            double rScale = Math.max(1.4826 * median(absR), 0.5);
            kept = 0;
            for (int i = 0; i < n; i++) {
                keep[i] = absR[i] <= OUTLIER_SIGMA * rScale;
                if (keep[i]) {
                    kept++;
                }
            }
            if (kept < (withTemp ? 4 : 3) || kept == n) {
                return of(xMs, y, temp);
            }
            LineFit clean = fitSubset(xMs, y, temp, keep, kept);
            return clean != null ? clean : of(xMs, y, temp);
        }

        private static LineFit fitSubset(double[] xMs, double[] y, double[] temp, boolean[] keep, int kept) {
            double[] sx = new double[kept];
            double[] sy = new double[kept];
            double[] st = temp != null ? new double[kept] : null;
            for (int i = 0, j = 0; i < keep.length; i++) {
                if (keep[i]) {
                    sx[j] = xMs[i];
                    sy[j] = y[i];
                    if (st != null) {
                        st[j] = temp[i];
                    }
                    j++;
                }
            }
            return of(sx, sy, st);
        }

        /** The trend's value at a moment (at the charges' mean temperature when temperature is in the fit). */
        double at(double xMs) {
            return meanY + slopePerDay * (xMs / DAY_MS - meanDay);
        }

        /** The trend's predicted value at a specific moment and temperature. */
        double at(double xMs, double tempC) {
            double v = at(xMs);
            return Double.isNaN(perDegree) ? v : v + perDegree * (tempC - meanTemp);
        }

        /**
         * The slope is below zero and known well enough to project from: at least {@link #TREND_PRECISION}
         * standard errors from zero, at least {@link #TREND_MIN_DF} degrees of freedom, and significant at
         * {@link #TREND_T_CONFIDENCE} on Student's t (preventing small-df false positives such as 4-point
         * temperature fits with only 1 degree of freedom).
         */
        boolean precise() {
            if (!(slopePerDay < 0) || Double.isNaN(slopeSePerDay) || df < TREND_MIN_DF) {
                return false;
            }
            if (-slopePerDay < TREND_PRECISION * slopeSePerDay) {
                return false;
            }
            return slopeSePerDay == 0 || TDist.central(-slopePerDay / slopeSePerDay, df) >= TREND_T_CONFIDENCE;
        }
    }

    /**
     * Days until health reaches 80% at the rated pace: 100% → 80% over ratedCycles full cycles, plus
     * {@link #CALENDAR_FADE_PER_YEAR} of ageing that happens whether the phone is used or not (without it the
     * simulated projections read 35-67% too long). 0 when already there, -1 when unknown.
     */
    static long daysTo80(double healthPct, double cyclesPerDay, int ratedCycles) {
        if (Double.isNaN(healthPct)) {
            return -1;
        }
        if (healthPct <= 80) {
            return 0;
        }
        if (Double.isNaN(cyclesPerDay) || cyclesPerDay < 0 || ratedCycles <= 0) {
            return -1;
        }
        double perDay = 20.0 * cyclesPerDay / ratedCycles + CALENDAR_FADE_PER_YEAR / 365.0;
        return Math.round((Math.min(healthPct, 100) - 80) / perDay);
    }

    /**
     * Days until the fitted health trend reaches 80%, once it rests on at least three sessions spanning 30 days
     * and is {@link LineFit#precise precise}: a slope that scatter between charges could produce is not wear.
     * 0 when already there, -1 when there is no such trend.
     */
    static long trendDaysTo80(LineFit fit, long nowWall) {
        if (fit == null || fit.n < 3 || fit.spanDays < 30 || !fit.precise()) {
            return -1;
        }
        double fitNow = fit.at(nowWall);
        return fitNow <= 80 ? 0 : Math.round((80 - fitNow) / fit.slopePerDay);
    }

    /**
     * Time-weighted temperature over [from, to]: each reading holds until the next one, at most maxHoldMs (a
     * longer silence is a gap in the log, not a constant temperature). Returns {min, avg, max} in °C, or null
     * with no readings.
     */
    static double[] tempStats(long[] ts, int[] deci, int n, long from, long to, long maxHoldMs) {
        if (n == 0) {
            return null;
        }
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        double weighted = 0;
        double weight = 0;
        for (int i = 0; i < n; i++) {
            double c = deci[i] / 10.0;
            min = Math.min(min, c);
            max = Math.max(max, c);
            long start = Math.max(ts[i], from);
            long end = i + 1 < n ? ts[i + 1] : to;
            long hold = Math.min(Math.max(0, end - start), maxHoldMs);
            weighted += c * hold;
            weight += hold;
        }
        double avg = weight > 0 ? weighted / weight : deci[n - 1] / 10.0;
        return new double[]{min, avg, max};
    }

    /**
     * Time-weighted mean charging temperature (°C) from ordered samples (ts, deci°C), skipping intervals longer
     * than maxHoldMs (gaps/pauses are not held constant) so fast-charging level steps don't overweight the
     * average. NaN with no samples.
     */
    static double chargingTempAvg(long[] ts, int[] deci, int n, long maxHoldMs) {
        if (n <= 0) {
            return Double.NaN;
        }
        if (n == 1) {
            return deci[0] / 10.0;
        }
        double weighted = 0;
        double weight = 0;
        for (int i = 0; i < n - 1; i++) {
            long dt = ts[i + 1] - ts[i];
            if (dt > 0 && dt <= maxHoldMs) {
                // Trapezoid between consecutive samples for smooth time-weighting; gaps > maxHoldMs are skipped.
                weighted += ((deci[i] + deci[i + 1]) / 20.0) * dt;
                weight += dt;
            }
        }
        if (weight > 0) {
            return weighted / weight;
        }
        double sum = 0;
        for (int i = 0; i < n; i++) {
            sum += deci[i] / 10.0;
        }
        return sum / n;
    }

    /**
     * Estimated milliseconds remaining until 100% while actively charging, using a smooth exponential CV taper
     * model above 80% (continuous across 79%→80% and tapering smoothly toward 1× as level approaches 100%).
     * Returns -1 when not actively charging or when current/capacity is unknown.
     */
    static long chargeEtaMs(int level, double chargeMa, double perPctMah) {
        if (level < 0 || level >= 100 || !(chargeMa > 25) || !(perPctMah > 0)) {
            return -1;
        }
        double ccPct = Math.max(0, 80 - level);
        double cvPct = Math.min(20, 100 - level);
        double cvFactor = cvPct > 0 ? (Math.exp(cvPct / 15.0) - 1.0) / (cvPct / 15.0) : 1.0;
        double effectiveMah = (ccPct + cvPct * cvFactor) * perPctMah;
        return Math.round(effectiveMah / chargeMa * HOUR_MS);
    }

    /** Number of 5%-SoC buckets spanning 0%–100% for learned non-linear charge ETA. */
    static final int CHARGE_ETA_BUCKETS = 20;

    /**
     * Learned charging ETA using median per-5%-SoC durations from recent clean sessions of the same plug type,
     * rescaled dynamically when the live charging current differs from the historical bucket current (so plugging
     * into a slower or faster brick still predicts accurately while keeping the phone's real taper curve).
     * Falls back seamlessly to {@link #chargeEtaMs} when fewer than half of the remaining buckets are learned.
     */
    static long learnedChargeEtaMs(int level, double liveMa, double perPctMah, long[] bucketMs, double[] bucketMa) {
        if (level < 0 || level >= 100 || !(liveMa > 25)) {
            return -1;
        }
        long fallback = chargeEtaMs(level, liveMa, perPctMah);
        if (bucketMs == null || bucketMs.length != CHARGE_ETA_BUCKETS) {
            return fallback;
        }
        int startBucket = Math.min(CHARGE_ETA_BUCKETS - 1, level / 5);
        int totalBuckets = CHARGE_ETA_BUCKETS - startBucket;
        int known = 0;
        for (int b = startBucket; b < CHARGE_ETA_BUCKETS; b++) {
            if (bucketMs[b] > 0) {
                known++;
            }
        }
        if (known * 2 < totalBuckets) {
            return fallback;
        }
        // Compute live-vs-historical current scale from the current bucket (or nearest learned bucket).
        double speedScale = 1.0;
        if (bucketMa != null && bucketMa.length == CHARGE_ETA_BUCKETS) {
            double refMa = 0;
            if (bucketMa[startBucket] > 50) {
                refMa = bucketMa[startBucket];
            } else {
                for (int d = 1; d < CHARGE_ETA_BUCKETS; d++) {
                    if (startBucket - d >= 0 && bucketMa[startBucket - d] > 50) {
                        refMa = bucketMa[startBucket - d];
                        break;
                    }
                    if (startBucket + d < CHARGE_ETA_BUCKETS && bucketMa[startBucket + d] > 50) {
                        refMa = bucketMa[startBucket + d];
                        break;
                    }
                }
            }
            if (refMa > 50) {
                double ratio = refMa / liveMa;
                speedScale = Math.max(0.4, Math.min(3.0, ratio));
            }
        }
        double totalMs = 0;
        for (int b = startBucket; b < CHARGE_ETA_BUCKETS; b++) {
            int bStart = b == startBucket ? level : b * 5;
            int bEnd = (b + 1) * 5;
            double frac = (bEnd - bStart) / 5.0;
            if (bucketMs[b] > 0) {
                totalMs += bucketMs[b] * frac * speedScale;
            } else if (perPctMah > 0) {
                // Fill any unlearned bucket using the analytical CV model over just that 5% slice.
                long toEnd = chargeEtaMs(bStart, liveMa, perPctMah);
                long afterEnd = bEnd < 100 ? chargeEtaMs(bEnd, liveMa, perPctMah) : 0;
                if (toEnd > afterEnd) {
                    totalMs += (toEnd - afterEnd);
                } else {
                    return fallback;
                }
            } else {
                return fallback;
            }
        }
        return totalMs > 0 ? Math.round(totalMs) : fallback;
    }

    // Reference open-circuit voltage curves (V) at 0%, 10%, ..., 100% SoC for modern smartphone Li-ion (4.40 V)
    // and Silicon-Carbon (4.45 V) cells, grounding the 0.1 V ≈ 2× cathode-voltage cyclic wear law.
    private static final double[] OCV_LI_ION = {
            3.40, 3.66, 3.74, 3.79, 3.83, 3.88, 3.95, 4.05, 4.16, 4.28, 4.40
    };
    private static final double[] OCV_SI_C = {
            3.20, 3.55, 3.70, 3.78, 3.85, 3.93, 4.03, 4.12, 4.21, 4.33, 4.45
    };

    /** Interpolated reference cell open-circuit voltage (V) at {@code soc} (0–100%). */
    static double cellOcvVolts(int soc, boolean siliconCarbon) {
        int p = Math.max(0, Math.min(100, soc));
        double[] tbl = siliconCarbon ? OCV_SI_C : OCV_LI_ION;
        int idx = p / 10;
        if (idx >= 10) {
            return tbl[10];
        }
        double frac = (p - idx * 10) / 10.0;
        return tbl[idx] + frac * (tbl[idx + 1] - tbl[idx]);
    }

    /**
     * Cumulative normalised cyclic wear W(p) from 0% to {@code soc} at nominal room temperature:
     * W(0) = 0.0 and W(100) = 1.00 full wear cycle. Above the cathode-stress knee (65% Li-ion, 60% Si-C),
     * wear doubles with each +0.10 V (+0.09 V for Si-C); below the knee it rises linearly from 0.
     */
    static double cumulativeWear(int soc, boolean siliconCarbon) {
        int p = Math.max(0, Math.min(100, soc));
        if (p == 0) {
            return 0.0;
        }
        int knee = siliconCarbon ? 60 : 65;
        double vMax = siliconCarbon ? OCV_SI_C[10] : OCV_LI_ION[10];
        double vDouble = siliconCarbon ? 0.09 : 0.10;
        if (p >= knee) {
            return Math.pow(2.0, (cellOcvVolts(p, siliconCarbon) - vMax) / vDouble);
        }
        double wKnee = Math.pow(2.0, (cellOcvVolts(knee, siliconCarbon) - vMax) / vDouble);
        return wKnee * (p / (double) knee);
    }

    /**
     * Arrhenius thermal aging multiplier during charging: 1.0× across 10–32 °C (or when temperature is unknown),
     * doubling every 15 °C above 32 °C (capped at 3.0×) and penalising cold lithium-plating risk below 10 °C
     * (capped at 2.5×).
     */
    static double thermalWearMultiplier(double tempC) {
        if (Double.isNaN(tempC)) {
            return 1.0;
        }
        if (tempC > 32.0) {
            return Math.min(3.0, Math.pow(2.0, (tempC - 32.0) / 15.0));
        }
        if (tempC < 10.0) {
            return Math.min(2.5, 1.0 + (10.0 - tempC) * 0.08);
        }
        return 1.0;
    }

    /**
     * Normalised chemistry-aware wear cycles for charging from {@code startLevel} to {@code endLevel} at nominal
     * temperature (0% → 100% = 1.00 wear cycle; 0% → 80% ≈ 0.19 wear cycles).
     */
    static double wearCycles(int startLevel, int endLevel, boolean siliconCarbon) {
        return wearCycles(startLevel, endLevel, siliconCarbon, Double.NaN);
    }

    /**
     * Normalised voltage-stress wear cycles scaled by charging temperature ({@link #thermalWearMultiplier}).
     */
    static double wearCycles(int startLevel, int endLevel, boolean siliconCarbon, double tempC) {
        int s = Math.max(0, Math.min(100, startLevel));
        int e = Math.max(0, Math.min(100, endLevel));
        if (e <= s) {
            return 0.0;
        }
        double base = cumulativeWear(e, siliconCarbon) - cumulativeWear(s, siliconCarbon);
        return Math.max(0.0, base) * thermalWearMultiplier(tempC);
    }

    /**
     * Splits total screen-off standby drain into screen-off awake mA (directly measured while the CPU was awake
     * with the screen off) and residual deep-sleep mA, bounded so deep-sleep drain rate can never exceed the
     * screen-off awake drain rate. Returns {awakeMa, deepSleepMa}, either NaN when data is insufficient.
     */
    static double[] standbySplit(long offDurMs, long sleepMs, long awakeMeasMs, double awakeMah, double totalOffMa) {
        double awakeMa = Double.NaN;
        if (awakeMeasMs >= 5 * 60_000L && awakeMah > 0) {
            awakeMa = awakeMah / (awakeMeasMs / HOUR_MS);
        }
        double deepSleepMa = Double.NaN;
        if (!Double.isNaN(totalOffMa) && totalOffMa >= 0 && !Double.isNaN(awakeMa)
                && offDurMs >= 30 * 60_000L && sleepMs >= 10 * 60_000L && sleepMs <= offDurMs) {
            long awakeDurMs = offDurMs - sleepMs;
            double totalOffMah = totalOffMa * (offDurMs / HOUR_MS);
            double awakeEstMah = awakeMa * (awakeDurMs / HOUR_MS);
            double residualMah = Math.max(0.0, totalOffMah - awakeEstMah);
            double rawSleepMa = residualMah / (sleepMs / HOUR_MS);
            deepSleepMa = Math.min(rawSleepMa, awakeMa);
        }
        return new double[]{awakeMa, deepSleepMa};
    }

    /** Instantaneous battery power in Watts from current (mA, signed) and pack voltage (mV); NaN if unavailable. */
    static double watts(double ma, int voltageMv) {
        if (Double.isNaN(ma) || voltageMv <= 0) {
            return Double.NaN;
        }
        return ma * voltageMv / 1_000_000.0;
    }

    /** Health status classification thresholds (in % of design capacity). */
    static final double HEALTH_GOOD_PCT = 85.0;
    static final double HEALTH_DEGRADED_PCT = 80.0;
    static final double DUAL_CELL_UNSCALED_FLOOR_PCT = 65.0;

    static final int HEALTH_GRADE_UNKNOWN = 0;
    static final int HEALTH_GRADE_GOOD = 1;
    static final int HEALTH_GRADE_FAIR = 2;
    static final int HEALTH_GRADE_DEGRADED = 3;
    static final int HEALTH_GRADE_UNSCALED_2S = 4;

    /**
     * Classifies battery health % into good (>=85%), fair (80–85%), or degraded (<=80%), while guarding unscaled
     * 2S dual-cell packs (which read ~50% before cell scaling) from triggering false degraded warnings.
     */
    static int healthGrade(double healthPct, boolean dualCell, int cellScale) {
        if (Double.isNaN(healthPct) || Double.isInfinite(healthPct)) {
            return HEALTH_GRADE_UNKNOWN;
        }
        if (dualCell && cellScale <= 1 && healthPct < DUAL_CELL_UNSCALED_FLOOR_PCT) {
            return HEALTH_GRADE_UNSCALED_2S;
        }
        if (healthPct >= HEALTH_GOOD_PCT) {
            return HEALTH_GRADE_GOOD;
        }
        if (healthPct > HEALTH_DEGRADED_PCT) {
            return HEALTH_GRADE_FAIR;
        }
        return HEALTH_GRADE_DEGRADED;
    }

    /** True when battery health has reached 80% or lower (excluding unscaled 2S dual-cell readings). */
    static boolean isHealthDegraded(double healthPct, boolean dualCell, int cellScale) {
        return healthGrade(healthPct, dualCell, cellScale) == HEALTH_GRADE_DEGRADED;
    }

    /** Active charging stage classification for live telemetry display. */
    static final int CHARGE_PHASE_NONE = 0;
    static final int CHARGE_PHASE_FAST_CC = 1;
    static final int CHARGE_PHASE_CV_TAPER = 2;
    static final int CHARGE_PHASE_THERMAL = 3;
    static final int CHARGE_PHASE_BYPASS = 4;
    static final int CHARGE_PHASE_FULL = 5;

    /**
     * Classifies the live charging stage from power delivery, battery level, and pack temperature.
     */
    static int chargePhase(boolean charging, boolean chargeFull, boolean chargeStalled, int level,
                           double liveMa, double peakMa, boolean tempReported, double tempC) {
        if (!charging) {
            return CHARGE_PHASE_NONE;
        }
        if (chargeFull) {
            return CHARGE_PHASE_FULL;
        }
        if (chargeStalled) {
            return CHARGE_PHASE_BYPASS;
        }
        boolean thermalThrottle = tempReported && !Double.isNaN(tempC)
                && (tempC >= 42.0 || (tempC >= 40.0 && peakMa > 500 && !Double.isNaN(liveMa) && liveMa > 0
                && liveMa < peakMa * 0.78));
        if (thermalThrottle) {
            return CHARGE_PHASE_THERMAL;
        }
        if (level >= 80 || (level >= 75 && peakMa > 500 && !Double.isNaN(liveMa) && liveMa > 0
                && liveMa < peakMa * 0.65)) {
            return CHARGE_PHASE_CV_TAPER;
        }
        return CHARGE_PHASE_FAST_CC;
    }

    /** Approximate cyclic wear savings (%) when unplugging at {@code limitPct} instead of charging to 100%. */
    static int chargeLimitWearSavingsPct(int limitPct, boolean siliconCarbon) {
        if (limitPct <= 0 || limitPct >= 100) {
            return 0;
        }
        double w = cumulativeWear(limitPct, siliconCarbon);
        return (int) Math.max(0, Math.min(99, Math.round((1.0 - w) * 100.0)));
    }

    /** Minimum screen-on time since last charge before scoring estimation accuracy. */
    static final long SCREEN_TIME_MIN_ON_MS = 15 * 60_000L;
    /** Minimum displayed active screen-on battery % drop before scoring estimation accuracy. */
    static final double SCREEN_TIME_MIN_ACTIVE_PCT = 5.0;
    /** Accuracy grade thresholds (%): >=85% spot-on, 70–84% fair, <70% off pace. */
    static final double SCREEN_TIME_GOOD_PCT = 85.0;
    static final double SCREEN_TIME_FAIR_PCT = 70.0;

    static final int ACCURACY_GRADE_NONE = 0;
    static final int ACCURACY_GRADE_GOOD = 1;
    static final int ACCURACY_GRADE_FAIR = 2;
    static final int ACCURACY_GRADE_OFF = 3;

    /** Screen-on time since last charge compared against BatteryX's estimated screen-on time for active % used. */
    static final class ScreenTimeAccuracy {
        boolean ready;
        long actualOnMs;
        long offMs;
        double activePctUsed;
        double activeDisplayedPct;
        double standbyPctUsed;
        long estFullSotMs = -1;
        long estForUsedMs = -1;
        long diffMs;
        double signedRelDiff = Double.NaN;
        double accuracyPct = Double.NaN;
        int grade = ACCURACY_GRADE_NONE;
    }

    /** Classifies screen-time estimation accuracy (0–100%) into good (>=85%), fair (70–84%), or off pace (<70%). */
    static int accuracyGrade(double accuracyPct) {
        if (Double.isNaN(accuracyPct) || Double.isInfinite(accuracyPct)) {
            return ACCURACY_GRADE_NONE;
        }
        if (accuracyPct >= SCREEN_TIME_GOOD_PCT) {
            return ACCURACY_GRADE_GOOD;
        }
        if (accuracyPct >= SCREEN_TIME_FAIR_PCT) {
            return ACCURACY_GRADE_FAIR;
        }
        return ACCURACY_GRADE_OFF;
    }

    /**
     * Compares actual screen-on time since the last charge against BatteryX's estimated screen-on time for the
     * active screen-on battery percentage actually consumed.
     *
     * <p>Standby drain while the screen is off is excluded from {@code onDisplayedPct} so overnight idle time
     * never distorts screen-on accuracy. Once at least {@link #SCREEN_TIME_MIN_ACTIVE_PCT} real displayed % have
     * dropped, an optional bounded live sub-1% progress ({@code liveSubPct}, capped below 1%) removes integer-%
     * sawtooth without ever hiding capacity calibration error.
     */
    static ScreenTimeAccuracy screenTimeAccuracy(long actualOnMs, long offMs, double onDisplayedPct,
                                                 double offDisplayedPct, double liveSubPct, long estFullSotMs) {
        ScreenTimeAccuracy r = new ScreenTimeAccuracy();
        long onMs = Math.max(0L, actualOnMs);
        long standbyMs = Math.max(0L, offMs);
        double onPct = Double.isNaN(onDisplayedPct) || Double.isInfinite(onDisplayedPct) || onDisplayedPct < 0
                ? 0.0 : Math.min(100.0, onDisplayedPct);
        double offPct = Double.isNaN(offDisplayedPct) || Double.isInfinite(offDisplayedPct) || offDisplayedPct < 0
                ? 0.0 : Math.min(100.0, offDisplayedPct);
        double sub = Double.isNaN(liveSubPct) || Double.isInfinite(liveSubPct) || liveSubPct <= 0
                ? 0.0 : Math.min(0.95, liveSubPct);
        double activePct = Math.min(100.0, onPct + (onPct >= SCREEN_TIME_MIN_ACTIVE_PCT ? sub : 0.0));

        r.actualOnMs = onMs;
        r.offMs = standbyMs;
        r.activeDisplayedPct = onPct;
        r.standbyPctUsed = offPct;
        r.activePctUsed = activePct;
        r.estFullSotMs = estFullSotMs > 0 ? estFullSotMs : -1;

        if (r.estFullSotMs > 0 && activePct > 0) {
            double estExactMs = r.estFullSotMs * (activePct / 100.0);
            r.estForUsedMs = Math.max(1L, Math.round(estExactMs));
            if (onMs >= SCREEN_TIME_MIN_ON_MS && onPct >= SCREEN_TIME_MIN_ACTIVE_PCT) {
                r.ready = true;
                r.diffMs = onMs - r.estForUsedMs;
                r.signedRelDiff = (onMs - estExactMs) / estExactMs;
                r.accuracyPct = Math.max(0.0, Math.min(100.0, (1.0 - Math.abs(r.signedRelDiff)) * 100.0));
                r.grade = accuracyGrade(r.accuracyPct);
            }
        }
        return r;
    }
}
