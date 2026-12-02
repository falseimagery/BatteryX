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
     * Below this many checks that share no data, the record says too little to show. With a 7-day window that
     * takes about four weeks of use; in the simulation a record this short came out cautious, not optimistic.
     */
    static final int MIN_INDEPENDENT = 4;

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
         * Past moments checked, and how many of those share no data with one another: a check counts only when
         * the window its prediction was pooled over starts after the previous counted check's outcome ended.
         * Checks whose outcomes merely don't overlap still predict from mostly the same window, so their errors
         * move together; counting them made a good record look surer than it was (a record of 70-80% came true
         * 66% of the time in the simulation).
         */
        int origins;
        int independent;
        /** Share of the checks that were right (each check's chance, with the mAh per % uncertainty). */
        double hitFraction = Double.NaN;
        /**
         * The confidence shown, 0-100: above 50%, pulled cautiously toward 50% by Laplace's rule over the
         * independent checks (a short record can't claim near certainty); at or below 50%, left at the raw
         * share right so erratic low-hit records are never pulled upward. NaN below {@link #MIN_INDEPENDENT}.
         */
        double confidencePct = Double.NaN;
        /** 95% Wilson interval of the share right, over the independent checks. */
        double lowPct = Double.NaN;
        double highPct = Double.NaN;
    }

    /**
     * @param end          screen-on segments' end times, oldest first
     * @param x            each segment's time in the rate's base, hours (measured for mAh, wall-clock for %)
     * @param y            each segment's use (mAh or %, never negative)
     * @param fromMs       moments are checked from this time on; earlier segments only feed the window
     * @param windowMs     the data window the rate is pooled over
     * @param minX         time a window needs before the app shows a rate (hours)
     * @param minY         use a window needs (the % method's minimum drop; a sliver for mAh)
     * @param horizon      the battery the prediction is about: level × mAh per % (mAh) or level (%)
     * @param conversionSd relative uncertainty (1 SD) of mAh per %; 0 for the % method
     * @param tolerance    relative error of the time that still counts as right
     */
    static Result run(long[] end, double[] x, double[] y, long fromMs, long windowMs, double minX, double minY,
                      double horizon, double conversionSd, double tolerance) {
        Result r = new Result();
        int n = end.length;
        if (n == 0 || !(horizon > 0)) {
            return r;
        }
        double[] cx = new double[n + 1];
        double[] cy = new double[n + 1];
        for (int i = 0; i < n; i++) {
            cx[i + 1] = cx[i] + x[i];
            cy[i + 1] = cy[i] + y[i];
        }
        int lo = 0;
        double nextOriginH = Double.NaN;
        long nextOriginMs = Long.MIN_VALUE;
        long freeFrom = Long.MIN_VALUE;
        double sum = 0;
        for (int k = 0; k < n; k++) {
            if (end[k] < fromMs) {
                continue;
            }
            double at = cx[k + 1];
            if ((!Double.isNaN(nextOriginH) && at < nextOriginH) || end[k] < nextOriginMs) {
                continue;
            }
            nextOriginH = at + ORIGIN_SPACING_H;
            nextOriginMs = end[k] + ORIGIN_SPACING_MS;
            while (end[lo] < end[k] - windowMs) {
                lo++;
            }
            double wx = cx[k + 1] - cx[lo];
            double wy = cy[k + 1] - cy[lo];
            if (wx < minX || wy < minY || !(wy > 0)) {
                continue;
            }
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
            if (end[k] - windowMs >= freeFrom) {
                r.independent++;
                freeFrom = end[t - 1]; // the outcome ends within this segment; its end is the safe side
            }
        }
        if (r.origins == 0) {
            return r;
        }
        r.hitFraction = sum / r.origins;
        int m = r.independent;
        double z = 1.959964;
        double p = r.hitFraction;
        double centre = (p + z * z / (2 * m)) / (1 + z * z / m);
        double half = z / (1 + z * z / m) * Math.sqrt(p * (1 - p) / m + z * z / (4.0 * m * m));
        r.lowPct = 100 * Math.max(0, centre - half);
        r.highPct = 100 * Math.min(1, centre + half);
        if (m >= MIN_INDEPENDENT) {
            double smoothed = (p * m + 1) / (m + 2);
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
