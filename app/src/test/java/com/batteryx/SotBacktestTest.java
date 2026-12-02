package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SotBacktestTest {
    private static final long DAY = 86_400_000L;

    /** 60 days of 20 sessions a day, 6 min each, the given mA per session. */
    private static SotBacktest.Result run(double[] maPerSession, double horizon) {
        int n = maPerSession.length;
        long[] end = new long[n];
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            end[i] = i * (DAY / 20);
            x[i] = 0.1;
            y[i] = maPerSession[i] * 0.1;
        }
        return SotBacktest.run(end, x, y, 7 * DAY, 7 * DAY, 0.05, 1e-9, horizon, 0, 0.10);
    }

    @Test
    public void steadyUseIsAlwaysRight() {
        double[] ma = new double[1200];
        java.util.Arrays.fill(ma, 400);
        SotBacktest.Result r = run(ma, 2000);
        assertEquals(1.0, r.hitFraction, 0);
        assertTrue(r.independent >= SotBacktest.MIN_INDEPENDENT);
        // Shown with Laplace's pull: (n + 1) / (n + 2).
        assertEquals(100.0 * (r.independent + 1) / (r.independent + 2), r.confidencePct, 1e-9);
    }

    @Test
    public void erraticUseIsOftenWrong() {
        java.util.Random rnd = new java.util.Random(7);
        double[] ma = new double[1200];
        for (int i = 0; i < ma.length; i++) {
            ma[i] = 400 * Math.exp(rnd.nextGaussian() * 0.8); // sessions differ wildly
        }
        SotBacktest.Result r = run(ma, 200); // a short horizon: half an hour of use
        assertTrue(r.hitFraction < 0.4);
        assertTrue(r.lowPct <= r.hitFraction * 100 && r.hitFraction * 100 <= r.highPct);
    }

    @Test
    public void tooShortARecordShowsNothing() {
        double[] ma = new double[200]; // 10 days
        java.util.Arrays.fill(ma, 400);
        SotBacktest.Result r = run(ma, 4000);
        assertTrue(r.independent < SotBacktest.MIN_INDEPENDENT);
        assertTrue(Double.isNaN(r.confidencePct));
    }

    @Test
    public void conversionUncertaintyWidensEachCheck() {
        assertEquals(1, SotBacktest.right(1.0, 0, 0.1), 0);
        assertEquals(0, SotBacktest.right(1.2, 0, 0.1), 0);
        // A perfect rate with a 10% SD mAh per %: right only as often as N(0, 0.1) lands within about ±10%.
        double p = SotBacktest.right(1.0, 0.1, 0.1);
        assertEquals(Calc.normalCdf(1.0) - Calc.normalCdf(-1.0), p, 1e-12);
    }

    @Test
    public void backtestSpanScalesWithLargeDataWindow() {
        assertEquals(60 * DAY, SotBacktest.spanMs(7 * DAY));
        assertEquals(105 * DAY, SotBacktest.spanMs(21 * DAY));
        assertEquals(150 * DAY, SotBacktest.spanMs(30 * DAY));
        assertEquals(400 * DAY, SotBacktest.spanMs(90 * DAY));
    }

    @Test
    public void asymmetricSmoothingDoesNotInflateLowHitRate() {
        java.util.Random rnd = new java.util.Random(7);
        double[] ma = new double[1200];
        for (int i = 0; i < ma.length; i++) {
            ma[i] = 400 * Math.exp(rnd.nextGaussian() * 0.8);
        }
        SotBacktest.Result r = run(ma, 200);
        assertTrue(r.independent >= SotBacktest.MIN_INDEPENDENT);
        assertTrue(r.hitFraction < 0.5);
        // Below 50%, confidence stays at the raw hit rate rather than being pulled upward toward 50%.
        assertEquals(100.0 * r.hitFraction, r.confidencePct, 1e-9);
    }

    @Test
    public void conversionSdRespectsCrossExcessAndUnverifiedHealthFloor() {
        // SOURCE_DISCHARGE: clamped ±50 mA offset must never understate below healthCrossExcess.
        Snapshot dis = new Snapshot();
        dis.perPctSource = Stats.SOURCE_DISCHARGE;
        dis.gaugeTrusted = false;
        dis.dischargeStepRelSd = 0.01;
        dis.healthOffsetMa = 50.0;
        dis.dischargeMa = 200.0;
        dis.drainMa = 400.0; // |50 * (1/200 - 1/400)| = 0.125 < crossExcess 0.32
        dis.healthCrossExcess = 0.32;
        assertEquals(Math.hypot(0.01, 0.32), Stats.conversionSd(dis), 1e-9);

        // SOURCE_HEALTH without discharge cross-check: uses 0.08 unverified-sensor floor.
        Snapshot unverified = new Snapshot();
        unverified.perPctSource = Stats.SOURCE_HEALTH;
        unverified.healthRandomRelSe = 0.015;
        assertEquals(Math.hypot(0.015, 0.08), Stats.conversionSd(unverified), 1e-9);

        // SOURCE_HEALTH with discharge cross-check: folds methodBias and methodShift into systematic uncertainty.
        Snapshot verified = new Snapshot();
        verified.perPctSource = Stats.SOURCE_HEALTH;
        verified.healthRandomRelSe = 0.015;
        verified.healthMethodBias = 0.06;
        verified.healthMethodShift = 0.04;
        double expected = Math.hypot(Math.hypot(0.015, 0.03), Math.hypot(0.06, 0.04));
        assertEquals(expected, Stats.conversionSd(verified), 1e-9);
    }
}
