package com.batteryx;

/**
 * Screen-on confidence from the app's own track record. The screen-on time left is a level's worth of battery
 * divided by the rate pooled over the data window. Replaying that rule over the history gives, at many past
 * moments of use, the time the app would have shown, and the history after each moment says how long that much
 * battery really lasted with the screen on. The confidence is how often the two agreed within the tolerance.
 *
 * <p>The outcome is measured the way the prediction is: by measured mAh for the measured-current method (whole-%
 * steps over a run of short sessions would be noisier than the error being judged), by % for the % method. For
 * the mAh method the mAh per % that turns mAh into time is uncertain too; that uncertainty widens each check.
 */
final class SotBacktest {
    private static final long DAY_MS = 86_400_000L;
    /** Minimum calendar spacing between checked origins, so one heavy-usage day cannot dominate the hit rate. */
    static final long ORIGIN_SPACING_MS = 60 * 60_000L;
    /** Minimum screen-on time between checked origins. */
    static final double ORIGIN_SPACING_H = 10 / 60.0;
    /**
     * Mature independent checks (no overlap in either training window or outcome). Once reached, Laplace's
     * standard (p·m + 1) / (m + 2) pull applies directly.
     */
    static final int MIN_INDEPENDENT = 4;
    /**
     * Non-overlapping future outcomes needed to show an early confidence score (typically 1–3 days of use
     * instead of 4+ weeks). Because early checks share part of their training window, they are discounted to an
     * effective sample size and pulled conservatively toward 50% so short records never overstate certainty.
     */
    static final int MIN_EARLY_OUTCOMES = 3;
    /** Minimum checked origins required before showing early confidence. */
    static final int EARLY_MIN_ORIGINS = 3;
    /** Conservative Beta prior weight (centered at 50%) applied while fewer than MIN_INDEPENDENT mature checks exist. */
    static final double EARLY_PRIOR_WEIGHT = 3.0;

    private SotBacktest() {
    }

    /**
     * How far back to replay predictions for a given data window: at least 60 days, scaled up to 5× the window
     * (capped at 400 days) so larger windows (14–90 days) can still fit {@link #MIN_INDEPENDENT} non-overlapping
     * checks.
     */
    static long spanMs(long windowMs) {
        return Math.min(400L * DAY_MS, Math.max(60L * DAY_MS, 5L * windowMs));
    }

    static final class Result {
        /**
         * Past moments checked, strictly window-independent checks (window + outcome share no data), and
         * outcome-independent checks (future outcomes share no data, used to unlock cautious early confidence).
         */
        int origins;
        int independent;
        int outcomeIndependent;
        /** True when confidencePct came from the early outcome-independent path before MIN_INDEPENDENT matured. */
        boolean earlyMode;
        /** Battery horizon evaluated by the backtest (full level horizon, or an early sub-horizon on fresh installs). */
        double horizonUsed = Double.NaN;
        /** Share of the checks that were right (each check's chance, with the mAh per % uncertainty). */
        double hitFraction = Double.NaN;
        /**
         * The confidence shown, 0-100: above 50%, pulled cautiously toward 50% (stronger prior while in early mode,
         * standard Laplace rule once mature); at or below 50%, left at the raw share right so erratic low-hit
         * records are never pulled upward. NaN until at least {@link #MIN_EARLY_OUTCOMES} non-overlapping outcomes exist.
         */
        double confidencePct = Double.NaN;
        /** 95% Wilson interval of the share right, over the effective independent checks. */
        double lowPct = Double.NaN;
        double highPct = Double.NaN;
    }

    /**
     * Replays predictions at the exact given {@code horizon} (without sub-horizon fallback).
     */
    static Result run(long[] end, double[] x, double[] y, long fromMs, long windowMs, double minX, double minY,
                      double horizon, double conversionSd, double tolerance) {
        return run(end, x, y, fromMs, windowMs, minX, minY, horizon, 0, conversionSd, tolerance);
    }

    /**
     * @param end             screen-on segments' end times, oldest first
     * @param x               each segment's time in the rate's base, hours (measured for mAh, wall-clock for %)
     * @param y               each segment's use (mAh or %, never negative)
     * @param fromMs          moments are checked from this time on; earlier segments only feed the window
     * @param windowMs        the data window the rate is pooled over
     * @param minX            time a window needs before the app shows a rate (hours)
     * @param minY            use a window needs (the % method's minimum drop; a sliver for mAh)
     * @param horizon         the battery the prediction is about: level × mAh per % (mAh) or level (%)
     * @param minEarlyHorizon optional smaller sub-horizon (> 0) used ONLY during early days when total history is
     *                        too short to fit {@link #MIN_EARLY_OUTCOMES} full-horizon checks; shorter horizons
     *                        exhibit higher session-to-session variance and therefore remain conservative
     * @param conversionSd    relative uncertainty (1 SD) of mAh per %; 0 for the % method
     * @param tolerance       relative error of the time that still counts as right
     */
    static Result run(long[] end, double[] x, double[] y, long fromMs, long windowMs, double minX, double minY,
                      double horizon, double minEarlyHorizon, double conversionSd, double tolerance) {
        int n = end.length;
        if (n == 0 || !(horizon > 0)) {
            return new Result();
        }
        double[] cx = new double[n + 1];
        double[] cy = new double[n + 1];
        for (int i = 0; i < n; i++) {
            cx[i + 1] = cx[i] + x[i];
            cy[i + 1] = cy[i] + y[i];
        }
        Result r = evaluate(end, x, y, cx, cy, fromMs, windowMs, minX, minY, horizon, conversionSd, tolerance, false);
        if (Double.isNaN(r.confidencePct) && minEarlyHorizon > 0 && horizon > minEarlyHorizon
                && cy[n] >= minEarlyHorizon * (MIN_EARLY_OUTCOMES + 0.25)) {
            // Fresh install at high battery (e.g. 85%): fall back to the largest sub-horizon that still fits
            // MIN_EARLY_OUTCOMES non-overlapping outcomes. Shorter horizons are noisier, never overoptimistic.
            double subHorizon = Math.min(horizon, Math.max(minEarlyHorizon, cy[n] / (MIN_EARLY_OUTCOMES + 1.0)));
            if (subHorizon < horizon * 0.95) {
                Result early = evaluate(end, x, y, cx, cy, fromMs, windowMs, minX, minY, subHorizon,
                        conversionSd, tolerance, true);
                if (!Double.isNaN(early.confidencePct)) {
                    return early;
                }
            }
        }
        return r;
    }

    private static Result evaluate(long[] end, double[] x, double[] y, double[] cx, double[] cy, long fromMs,
                                   long windowMs, double minX, double minY, double horizon, double conversionSd,
                                   double tolerance, boolean forceEarly) {
        Result r = new Result();
        r.horizonUsed = horizon;
        int n = end.length;
        int lo = 0;
        double nextOriginH = Double.NaN;
        long nextOriginMs = Long.MIN_VALUE;
        long freeWindowFrom = Long.MIN_VALUE;
        long freeOutcomeFrom = Long.MIN_VALUE;
        double sum = 0;
        for (int k = 0; k < n; k++) {
            if (end[k] < fromMs) {
                continue;
            }
            double at = cx[k + 1];
            if ((!Double.isNaN(nextOriginH) && at < nextOriginH) || end[k] < nextOriginMs) {
                continue;
            }
            while (end[lo] < end[k] - windowMs) {
                lo++;
            }
            double wx = cx[k + 1] - cx[lo];
            double wy = cy[k + 1] - cy[lo];
            if (wx < minX || wy < minY || !(wy > 0)) {
                continue;
            }
            nextOriginH = at + ORIGIN_SPACING_H;
            nextOriginMs = end[k] + ORIGIN_SPACING_MS;
            double predicted = wy / wx;
            double target = cy[k + 1] + horizon;
            if (cy[n] < target) {
                break; // the history ends before this outcome does, and so before every later one
            }
            int t = firstAtLeast(cy, k + 2, n, target);
            double frac = y[t - 1] > 0 ? (target - cy[t - 1]) / y[t - 1] : 0;
            double lastedX = cx[t - 1] - cx[k + 1] + frac * x[t - 1];
            if (!(lastedX > 0)) {
                continue;
            }
            // Shown time ÷ the time it really took = the rate that followed ÷ the rate predicted.
            double ratio = horizon / lastedX / predicted;
            sum += right(ratio, conversionSd, tolerance);
            r.origins++;
            if (end[k] - windowMs >= freeWindowFrom) {
                r.independent++;
                freeWindowFrom = end[t - 1];
            }
            if (end[k] >= freeOutcomeFrom) {
                r.outcomeIndependent++;
                freeOutcomeFrom = end[t - 1];
            }
        }
        if (r.origins == 0) {
            return r;
        }
        r.hitFraction = sum / r.origins;
        double p = r.hitFraction;
        boolean mature = !forceEarly && r.independent >= MIN_INDEPENDENT;
        double effM = mature ? r.independent
                : Math.min(MIN_INDEPENDENT, r.independent + 0.5 * (r.outcomeIndependent - r.independent));
        double ciN = Math.max(1.0, effM);
        double z = 1.959964;
        double centre = (p + z * z / (2 * ciN)) / (1 + z * z / ciN);
        double half = z / (1 + z * z / ciN) * Math.sqrt(p * (1 - p) / ciN + z * z / (4.0 * ciN * ciN));
        r.lowPct = 100 * Math.max(0, centre - half);
        r.highPct = 100 * Math.min(1, centre + half);
        if (mature) {
            r.earlyMode = false;
            double smoothed = (p * r.independent + 1.0) / (r.independent + 2.0);
            r.confidencePct = 100 * (p <= 0.5 ? p : smoothed);
        } else if (r.outcomeIndependent >= MIN_EARLY_OUTCOMES && r.origins >= EARLY_MIN_ORIGINS && effM > 0) {
            r.earlyMode = true;
            double smoothed = (p * effM + 0.5 * EARLY_PRIOR_WEIGHT) / (effM + EARLY_PRIOR_WEIGHT);
            r.confidencePct = 100 * (p <= 0.5 ? p : smoothed);
        }
        return r;
    }

    /**
     * Chance a prediction was right when shown ÷ true is ratio × (1 + ε), ε the mAh per % error ~ N(0, sd²):
     * P(1 - tolerance ≤ ratio (1 + ε) ≤ 1 + tolerance). With sd 0 it is 1 or 0.
     */
    static double right(double ratio, double sd, double tolerance) {
        double lo = (1 - tolerance) / ratio - 1;
        double hi = (1 + tolerance) / ratio - 1;
        if (!(sd > 0)) {
            return lo <= 0 && 0 <= hi ? 1 : 0;
        }
        return Calc.normalCdf(hi / sd) - Calc.normalCdf(lo / sd);
    }

    /** Smallest index t in [from, to] with sums[t] ≥ target (sums never decrease); to when none earlier. */
    private static int firstAtLeast(double[] sums, int from, int to, double target) {
        int a = from;
        int b = to;
        while (a < b) {
            int mid = (a + b) >>> 1;
            if (sums[mid] >= target) {
                b = mid;
            } else {
                a = mid + 1;
            }
        }
        return a;
    }
}
