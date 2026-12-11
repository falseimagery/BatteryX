package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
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

    @Test
    public void earlyConfidenceAppearsAfterThreeNonOverlappingOutcomes() {
        // 3 days of steady 400 mA use (60 sessions × 0.1h = 6h = 2400 mAh total):
        // With 600 mAh horizon (15% of 4000 mAh), 3 non-overlapping outcomes fit inside 3 days, even though
        // 0 or 1 window-independent (7-day separated) check exists.
        double[] ma = new double[60];
        java.util.Arrays.fill(ma, 400);
        int n = ma.length;
        long[] end = new long[n];
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            end[i] = i * (DAY / 20);
            x[i] = 0.1;
            y[i] = ma[i] * 0.1;
        }
        SotBacktest.Result r = SotBacktest.run(end, x, y, 0, 7 * DAY, 0.05, 1e-9, 600, 600, 0, 0.20);
        assertTrue("expected early mode", r.earlyMode);
        assertTrue("expected < MIN_INDEPENDENT mature checks, was " + r.independent,
                r.independent < SotBacktest.MIN_INDEPENDENT);
        assertTrue("expected >= MIN_EARLY_OUTCOMES outcomes, was " + r.outcomeIndependent,
                r.outcomeIndependent >= SotBacktest.MIN_EARLY_OUTCOMES);
        assertFalse("confidence should appear early", Double.isNaN(r.confidencePct));
        assertFalse("Wilson low CI must not be NaN", Double.isNaN(r.lowPct));
        assertFalse("Wilson high CI must not be NaN", Double.isNaN(r.highPct));
        // Conservative prior keeps early confidence below 85% with only ~3 outcomes (never overstates 99%).
        assertTrue("early confidence should stay conservative, was " + r.confidencePct,
                r.confidencePct > 55.0 && r.confidencePct < 85.0);
    }

    @Test
    public void earlySubHorizonFallbackUnlocksHighLevelConfidenceOnDayTwo() {
        // 2.5 days of steady 500 mA use (50 sessions × 0.1h = 2500 mAh total).
        // At 80% battery (3200 mAh horizon), full horizon can't fit even 1 outcome yet,
        // but with minEarlyHorizon = 600 mAh (15%), sub-horizon fallback unlocks cautious confidence.
        int n = 50;
        long[] end = new long[n];
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            end[i] = i * (DAY / 20);
            x[i] = 0.1;
            y[i] = 500.0 * 0.1;
        }
        SotBacktest.Result r = SotBacktest.run(end, x, y, 0, 7 * DAY, 0.05, 1e-9, 3200, 600, 0, 0.20);
        assertTrue("expected early sub-horizon mode", r.earlyMode);
        assertTrue("expected sub-horizon < 3200, was " + r.horizonUsed, r.horizonUsed < 3200);
        assertTrue("expected sub-horizon >= 600, was " + r.horizonUsed, r.horizonUsed >= 600);
        assertFalse("confidence should appear on Day 2-3", Double.isNaN(r.confidencePct));
        assertTrue("confidence should be conservative, was " + r.confidencePct,
                r.confidencePct > 55.0 && r.confidencePct < 85.0);
    }

    @Test
    public void earlyModeDoesNotInflateErraticLowHitRate() {
        java.util.Random rnd = new java.util.Random(19);
        int n = 100; // 5 days
        long[] end = new long[n];
        double[] x = new double[n];
        double[] y = new double[n];
        for (int i = 0; i < n; i++) {
            end[i] = i * (DAY / 20);
            x[i] = 0.1;
            y[i] = 400.0 * Math.exp(rnd.nextGaussian() * 0.9) * 0.1;
        }
        SotBacktest.Result r = SotBacktest.run(end, x, y, 0, 7 * DAY, 0.05, 1e-9, 300, 300, 0, 0.10);
        assertTrue("expected early mode", r.earlyMode);
        assertTrue("expected low hitFraction, was " + r.hitFraction, r.hitFraction < 0.5);
        assertEquals(100.0 * r.hitFraction, r.confidencePct, 1e-9);
    }
}
