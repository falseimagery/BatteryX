package com.batteryx;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Arrays;
import java.util.Iterator;

/**
 * Multi-level {@code CHARGE_COUNTER} full-capacity tracker covering distinct integer levels 15%–100%.
 *
 * <p>A single instantaneous {@code chargeCounter / level} snapshot carries ±1–5% whole-percent rounding error
 * and cannot tell an erratic counter from a steady one. Recording one smoothed reading per distinct integer
 * level, testing both {@code L} and {@code L + 0.5} quantization alignments, and checking cross-level spread
 * yields a clean full-capacity estimate that adapts gradually via EMA as the battery ages.
 */
final class GaugeTracker {
    static final int MIN_LEVEL = 15;
    static final int MAX_LEVEL = 100;
    static final int SLOTS = MAX_LEVEL - MIN_LEVEL + 1;
    /** Distinct integer levels required before a multi-level verdict is considered mature. */
    static final int MIN_DISTINCT_LEVELS = 8;
    /** Maximum allowed relative spread across distinct levels (%) for discharge gauge use. */
    static final double MAX_SPREAD_PCT = 15.0;
    /** Maximum allowed relative spread across distinct levels (%) for standalone battery health use. */
    static final double MAX_HEALTH_SPREAD_PCT = 10.0;
    /** Relative tolerance around designMah within which a counter is classified as reporting design capacity. */
    static final double DESIGN_TOLERANCE = 0.015;
    /** Weight given to a fresh reading when updating an existing level slot on a new level transition. */
    private static final double EMA_ALPHA = 0.25;

    static final class Summary {
        /** Distinct integer levels recorded (0..86). */
        int levels;
        /** Implied full capacity in design space (mAh), or -1 when insufficient or implausible. */
        double fullMah = -1;
        /** Raw unscaled implied full capacity before any dual-cell ×2 adjustment, or -1. */
        double rawFullMah = -1;
        /** Cell multiplier applied (1 or 2). */
        int cellScale = 1;
        /** Maximum relative deviation from the mean across kept levels (%), NaN without enough levels. */
        double spreadPct = Double.NaN;
        /** True when the L + 0.5 quantization offset produced tighter cross-level agreement than raw L. */
        boolean halfOffsetBetter;
        /** True when fullMah sits within DESIGN_TOLERANCE of designMah (likely level × design, not measured). */
        boolean reportsDesign;
        /** True when mature (≥ MIN_DISTINCT_LEVELS), steady, near design, and not just reporting design. */
        boolean usable;
        /** Implied full capacity ÷ design capacity, or NaN when unknown. */
        double impliedOverDesign = Double.NaN;
        /** True when mature with 3% < spread ≤ 10% (drifting real coulomb accumulator vs constant SOC scaling). */
        boolean coulombAccumulator;
        /** True when eligible as a steady-state multi-level health source (spread ≤ 10%, [0.72, 0.97) or [0.72, 1.00]). */
        boolean healthEligible;
    }

    private final double[] ccByLevel = new double[SLOTS];
    private int lastLevel = -1;

    /** Records a normalised charge-counter reading (mAh) at the given integer level (15..100). */
    void record(int level, double ccMah) {
        if (level < MIN_LEVEL || level > MAX_LEVEL || !(ccMah > 0) || Double.isNaN(ccMah) || Double.isInfinite(ccMah)) {
            return;
        }
        int idx = level - MIN_LEVEL;
        if (ccByLevel[idx] <= 0) {
            ccByLevel[idx] = ccMah;
            lastLevel = level;
        } else if (level != lastLevel) {
            // Only blend on a fresh visit to this level so polling at a stationary level never overweights it.
            double prev = ccByLevel[idx];
            if (ccMah >= prev * 0.5 && ccMah <= prev * 1.5) {
                ccByLevel[idx] = prev * (1.0 - EMA_ALPHA) + ccMah * EMA_ALPHA;
            } else {
                ccByLevel[idx] = ccMah;
            }
            lastLevel = level;
        }
    }

    int distinctLevels() {
        int count = 0;
        for (double v : ccByLevel) {
            if (v > 0) {
                count++;
            }
        }
        return count;
    }

    /** Evaluates multi-level implied full capacity, quantization alignment, spread, and trustworthiness. */
    Summary evaluate(int designMah, boolean dualCell) {
        Summary s = new Summary();
        int n = distinctLevels();
        s.levels = n;
        if (n < MIN_DISTINCT_LEVELS) {
            return s;
        }
        double[] rawEst = new double[n];
        double[] halfEst = new double[n];
        int k = 0;
        for (int i = 0; i < SLOTS; i++) {
            double cc = ccByLevel[i];
            if (cc > 0) {
                int lvl = MIN_LEVEL + i;
                rawEst[k] = cc / (lvl / 100.0);
                double adjLvl = lvl < 100 ? lvl + 0.5 : 100.0;
                halfEst[k] = cc / (adjLvl / 100.0);
                k++;
            }
        }
        double[] rawStats = robustMeanAndSpread(rawEst);
        double[] halfStats = robustMeanAndSpread(halfEst);
        double mean;
        double spread;
        if (halfStats[1] + 0.05 < rawStats[1]) {
            mean = halfStats[0];
            spread = halfStats[1];
            s.halfOffsetBetter = true;
        } else {
            mean = rawStats[0];
            spread = rawStats[1];
            s.halfOffsetBetter = false;
        }
        if (!(mean >= 300.0)) {
            return s;
        }
        s.rawFullMah = mean;
        s.spreadPct = spread;

        // On 2S dual-cell phones, CHARGE_COUNTER sometimes reports a single cell (half of 1S-equivalent design).
        int scale = 1;
        if (dualCell && designMah > 0) {
            double ratio = mean / designMah;
            if (ratio >= 0.35 && ratio <= 0.62) {
                scale = 2;
            }
        }
        double scaled = mean * scale;
        boolean plausible = designMah <= 0 || (scaled >= designMah * 0.40 && scaled <= designMah * 1.60);
        if (!plausible) {
            return s;
        }
        s.cellScale = scale;
        s.fullMah = scaled;
        s.reportsDesign = designMah > 0 && Math.abs(scaled - designMah) <= designMah * DESIGN_TOLERANCE;
        boolean nearDesign = designMah <= 0 || (scaled >= designMah * 0.65 && scaled <= designMah * 1.30);
        s.usable = !s.reportsDesign && nearDesign && spread <= MAX_SPREAD_PCT;
        s.coulombAccumulator = spread > 3.0 && spread <= MAX_HEALTH_SPREAD_PCT;
        if (designMah > 0) {
            double ratio = scaled / designMah;
            s.impliedOverDesign = ratio;
            boolean inHealthBand = s.coulombAccumulator
                    ? (ratio >= 0.72 && ratio <= 1.00)
                    : (ratio >= 0.72 && ratio < 0.97);
            s.healthEligible = !s.reportsDesign && spread <= MAX_HEALTH_SPREAD_PCT && inHealthBand;
        }
        return s;
    }

    /**
     * Computes {mean, maxRelDevPct} after dropping single extreme glitches (> 20% away from the median) so one
     * rogue broadcast does not poison the cross-level summary.
     */
    private static double[] robustMeanAndSpread(double[] vals) {
        double med = Calc.median(vals);
        if (!(med > 0)) {
            return new double[]{0, 100.0};
        }
        double sum = 0;
        int kept = 0;
        for (double v : vals) {
            if (Math.abs(v - med) / med <= 0.20) {
                sum += v;
                kept++;
            }
        }
        if (kept < MIN_DISTINCT_LEVELS / 2) {
            sum = 0;
            kept = vals.length;
            for (double v : vals) {
                sum += v;
            }
        }
        double mean = sum / kept;
        double maxDev = 0;
        for (double v : vals) {
            if (kept == vals.length || Math.abs(v - med) / med <= 0.20) {
                double rel = Math.abs(v - mean) / mean * 100.0;
                if (rel > maxDev) {
                    maxDev = rel;
                }
            }
        }
        return new double[]{mean, maxDev};
    }

    void reset() {
        Arrays.fill(ccByLevel, 0);
        lastLevel = -1;
    }

    String toJson() {
        JSONObject o = new JSONObject();
        for (int i = 0; i < SLOTS; i++) {
            if (ccByLevel[i] > 0) {
                try {
                    o.put(String.valueOf(MIN_LEVEL + i), Math.round(ccByLevel[i] * 10.0) / 10.0);
                } catch (JSONException ignored) {
                    // Skip malformed entry.
                }
            }
        }
        return o.toString();
    }

    void fromJson(String json) {
        reset();
        if (json == null || json.isEmpty()) {
            return;
        }
        try {
            JSONObject o = new JSONObject(json);
            Iterator<String> keys = o.keys();
            while (keys.hasNext()) {
                String k = keys.next();
                int lvl = Integer.parseInt(k);
                double v = o.optDouble(k, -1);
                if (lvl >= MIN_LEVEL && lvl <= MAX_LEVEL && v > 0) {
                    ccByLevel[lvl - MIN_LEVEL] = v;
                }
            }
        } catch (Exception ignored) {
            reset();
        }
    }
}
