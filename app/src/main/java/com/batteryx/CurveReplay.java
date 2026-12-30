package com.batteryx;

/**
 * Re-measures a charge recorded before v5.2 from its saved curve (a point every 30 s and at every level step) with
 * today's {@link ChargeMeter}. Old charges stored one capacity that depended on when the phone was unplugged; left as
 * they are they would show up as wear next to new ones.
 */
final class CurveReplay {
    /** Points further apart than this leave the time between them unmeasured. */
    private static final long MAX_SPACING_MS = 90_000L;
    /** At 100% old versions went over to a point every 5 minutes, often while the current was still falling. */
    private static final long MAX_SPACING_AT_100_MS = 330_000L;
    private static final long STEP_MS = 5_000L;

    private CurveReplay() {
    }

    /**
     * @param ma         current per point (mA, positive into the battery), NaN when unknown
     * @param terminated the charge was seen to end back then, so a low current at 100% is its end
     * @param storedMah  the charge's total from its 1 s readings; sets the scale of the coarser curve
     * @return the result, or null when the curve is too thin to measure anything
     */
    static ChargeMeter.Result replay(long[] ts, int[] level, double[] ma, int n, boolean terminated, double storedMah) {
        return replay(ts, level, ma, n, terminated, storedMah, 0, false);
    }

    static ChargeMeter.Result replay(long[] ts, int[] level, double[] ma, int n, boolean terminated, double storedMah,
                                     int designMah, boolean halfScale) {
        if (n < 3) {
            return null;
        }
        ChargeMeter m = new ChargeMeter();
        m.start(level[0]);
        m.configure(designMah, halfScale, false);
        double total = 0;
        boolean gaps = false;
        boolean ended = false;
        m.integrate(ts[0], ua(ma[0]), !Double.isNaN(ma[0]), false, -1);
        for (int i = 1; i < n; i++) {
            long dt = ts[i] - ts[i - 1];
            if (dt <= 0) {
                m.level(level[i]);
                continue;
            }
            boolean known = !Double.isNaN(ma[i - 1]) && !Double.isNaN(ma[i]);
            boolean dense = dt <= MAX_SPACING_MS;
            if (!known || !dense && (level[i - 1] < 100 || level[i] < 100 || dt > MAX_SPACING_AT_100_MS)) {
                gaps |= !ended;
                if (!ended) {
                    m.integrate(ts[i], 0, false, false, -1);
                    m.level(level[i]);
                    m.integrate(ts[i], ua(ma[i]), !Double.isNaN(ma[i]), false, -1);
                }
                continue;
            }
            // The stored total used signed 1 s integration across dense intervals.
            total += !dense ? 0 : (ma[i - 1] + ma[i]) / 2.0 * dt / 3_600_000.0;
            if (ended) {
                continue;
            }
            // Only signal FULL once the old curve actually switched to sparse 5-minute post-termination logging
            // (or reached the final point), so active CV taper isn't truncated early at 0.02C.
            boolean statusFull = terminated && (!dense || i >= n - 2);
            for (long t = ts[i - 1] + STEP_MS; t < ts[i] && !ended; t += STEP_MS) {
                double at = ma[i - 1] + (ma[i] - ma[i - 1]) * (t - ts[i - 1]) / dt;
                m.integrate(t, ua(at), true, false, -1);
                ended = m.trackEnd(t, at, statusFull);
            }
            if (!ended) {
                m.integrate(ts[i], ua(ma[i]), true, false, -1);
                m.level(level[i]);
                ended = m.trackEnd(ts[i], ma[i], statusFull);
            }
        }
        m.finish(ts[n - 1]);
        ChargeMeter.Result r = m.result();
        if (!(r.displayMah > 0)) {
            return null;
        }
        // Readings 30 s apart miss short swings the 1 s total caught.
        double scale = !gaps && storedMah > 0 && total > 0 ? storedMah / total : 1;
        if (scale >= 0.85 && scale <= 1.18) {
            r.displayMah *= scale;
            r.currentMah *= scale;
            r.tailMah = r.tailMah > 0 ? r.tailMah * scale : r.tailMah;
        }
        return r;
    }

    private static long ua(double ma) {
        return Double.isNaN(ma) ? 0 : Math.round(ma * 1000.0);
    }
}
