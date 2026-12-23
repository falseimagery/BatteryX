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
 *
 * <p>Some phones fake the counter as level × a fixed number. That is perfectly steady, so steadiness proves nothing;
 * but while the battery passes through one displayed percent, a real counter moves several times and a fake one
 * stands still. The tracker only trusts a counter it has seen moving.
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
    /** Implied capacity ÷ design a counter may show and still be used for health on its own. */
    static final double MIN_HEALTH_RATIO = 0.50;
    static final double MAX_HEALTH_RATIO = 1.05;
    /** Percents the counter must be seen moving through before it is believed. */
    static final int MIN_MOVING_VISITS = 3;
    /** Readings inside one percent needed to call the counter still. */
    private static final int MIN_STILL_READINGS = 5;
    /** Minimum time spent inside a percent before zero movement counts as a still visit (guards slow 20-30s FG polls). */
    private static final long MIN_STILL_MS = 60_000L;
    /** A change under this share of one percent's charge is only rounding. */
    private static final double MOVE_SHARE = 0.02;
    /** A single sub-percent move strictly below this share proves fine-grained coulomb movement (not a 1% integer jump). */
    private static final double FRAC_MOVE_MAX = 0.80;
    private static final int MAX_VISITS_KEPT = 50;
    /** Relative tolerance around designMah within which an unverified counter is classified as reporting design capacity. */
    static final double DESIGN_TOLERANCE = 0.015;
    /** Tight tolerance + spread threshold for catching smooth fine-SOC × design synthetic counters. */
    private static final double SYNTHETIC_DESIGN_TOL = 0.005;
    private static final double SYNTHETIC_MAX_SPREAD_PCT = 0.15;
    /** Weight given to a fresh reading when updating an existing level slot on a new level transition. */
    private static final double EMA_ALPHA = 0.25;
    private static final String KEY_MOVING = "moving";
    private static final String KEY_STILL = "still";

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
        /** True when mature (≥ MIN_DISTINCT_LEVELS), live, steady, near design, and not just reporting design. */
        boolean usable;
        /** Implied full capacity ÷ design capacity, or NaN when unknown. */
        double impliedOverDesign = Double.NaN;
        /** The counter was seen moving between level steps, so it isn't just level × a fixed number. */
        boolean live;
        /** True when it can stand in for battery health until a charge has been measured. */
        boolean healthEligible;
    }

    private final double[] ccByLevel = new double[SLOTS];
    private int lastLevel = -1;

    private int movingVisits;
    private int stillVisits;
    // The percent the battery is in now (transient)
    private int visitLevel = -1;
    private int visitCameFrom = -1;
    private int visitReadings;
    private int visitMoves;
    private int visitFracMoves;
    private double visitCcMah;
    private long visitStartMs = -1;

    /** Records a reading (mAh) at a displayed level and, over time, whether the counter moves inside one percent. */
    void record(int level, double ccMah) {
        record(level, ccMah, -1L);
    }

    /** Timestamped overload so brief fast-charged percents don't penalise slow-polling (20–30 s) hardware gauges. */
    void record(int level, double ccMah, long nowMs) {
        recordSlot(level, ccMah);
        if (level < 1 || level > 100 || !(ccMah > 0) || Double.isInfinite(ccMah)) {
            return;
        }
        if (level != visitLevel) {
            // Judge the percent just left, but only if the battery went right through it: then a whole percent of
            // charge flowed. A pause at a charge limit or at 100% leaves a real counter standing still too.
            boolean passedThrough = visitCameFrom >= 0 && Math.abs(level - visitLevel) == 1
                    && level - visitLevel == visitLevel - visitCameFrom;
            if (passedThrough) {
                boolean longEnough = nowMs < 0 || visitStartMs < 0 || (nowMs - visitStartMs) >= MIN_STILL_MS;
                // A real counter either moves 2+ times or shifts by a fractional percent (0.02..0.80 of 1%).
                // A fake 1-step-ahead counter moves at most once by ~1 full percent.
                if (visitMoves >= 2 || visitFracMoves >= 1) {
                    movingVisits++;
                } else if (visitReadings >= MIN_STILL_READINGS && (visitMoves == 1 || longEnough)) {
                    stillVisits++;
                }
                if (movingVisits + stillVisits > MAX_VISITS_KEPT) {
                    movingVisits /= 2;
                    stillVisits /= 2;
                }
            }
            visitCameFrom = visitLevel;
            visitLevel = level;
            visitReadings = 0;
            visitMoves = 0;
            visitFracMoves = 0;
            visitCcMah = ccMah;
            visitStartMs = nowMs;
        } else {
            double onePct = ccMah / level;
            double delta = Math.abs(ccMah - visitCcMah);
            if (delta > MOVE_SHARE * onePct) {
                visitMoves++;
                if (delta < FRAC_MOVE_MAX * onePct) {
                    visitFracMoves++;
                }
                visitCcMah = ccMah;
            }
        }
        visitReadings++;
    }

    /** The counter has proven to be a measurement of its own. */
    boolean isLive() {
        return movingVisits >= MIN_MOVING_VISITS && movingVisits > 2 * stillVisits;
    }

    /** One smoothed reading per integer level (15..100). Slot 100 only records fresh 99→100 crossings. */
    private void recordSlot(int level, double ccMah) {
        if (level < MIN_LEVEL || level > MAX_LEVEL || !(ccMah > 0) || Double.isNaN(ccMah) || Double.isInfinite(ccMah)) {
            return;
        }
        if (level == MAX_LEVEL && lastLevel != MAX_LEVEL - 1) {
            // Avoid mixing post-taper 100% reserve into slot 100 after a restart or prolonged top-off.
            lastLevel = level;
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
        s.live = isLive();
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
        boolean nearDesignBand = designMah > 0 && Math.abs(scaled - designMah) <= designMah * DESIGN_TOLERANCE;
        boolean syntheticConstant = designMah > 0
                && Math.abs(scaled - designMah) <= designMah * SYNTHETIC_DESIGN_TOL
                && spread < SYNTHETIC_MAX_SPREAD_PCT;
        // A proven live coulomb counter on a brand-new phone (98.5-101.5% health with natural scatter) is real,
        // not a design stub; only flag design-reporting when unlive or identically constant at designMah.
        s.reportsDesign = nearDesignBand && (!s.live || syntheticConstant);
        boolean nearDesign = designMah <= 0 || (scaled >= designMah * 0.65 && scaled <= designMah * 1.30);
        s.usable = s.live && !s.reportsDesign && nearDesign && spread <= MAX_SPREAD_PCT;
        if (designMah > 0) {
            s.impliedOverDesign = scaled / designMah;
            s.healthEligible = s.live && !s.reportsDesign && spread <= MAX_HEALTH_SPREAD_PCT
                    && s.impliedOverDesign >= MIN_HEALTH_RATIO && s.impliedOverDesign <= MAX_HEALTH_RATIO;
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
        movingVisits = 0;
        stillVisits = 0;
        visitLevel = -1;
        visitCameFrom = -1;
        visitReadings = 0;
        visitMoves = 0;
        visitFracMoves = 0;
        visitStartMs = -1;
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
        try {
            o.put(KEY_MOVING, movingVisits);
            o.put(KEY_STILL, stillVisits);
        } catch (JSONException ignored) {
            // Learned again.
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
                if (KEY_MOVING.equals(k) || KEY_STILL.equals(k)) {
                    continue;
                }
                int lvl = Integer.parseInt(k);
                double v = o.optDouble(k, -1);
                if (lvl >= MIN_LEVEL && lvl <= MAX_LEVEL && v > 0) {
                    ccByLevel[lvl - MIN_LEVEL] = v;
                }
            }
            movingVisits = o.optInt(KEY_MOVING, 0);
            stillVisits = o.optInt(KEY_STILL, 0);
        } catch (Exception ignored) {
            reset();
        }
    }
}
