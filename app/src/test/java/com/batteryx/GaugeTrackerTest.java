package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GaugeTrackerTest {

    /** A tracker that has already watched a real counter move through a few percent below its recorded levels. */
    private static GaugeTracker moving() {
        GaugeTracker gt = new GaugeTracker();
        passThrough(gt, 1, 8, 4500, true);
        return gt;
    }

    /** The battery fills from one level to another; the counter follows it, or only the displayed level. */
    private static void passThrough(GaugeTracker gt, int from, int to, double fullMah, boolean real) {
        for (int level = from; level <= to; level++) {
            for (int i = 0; i < 10; i++) {
                gt.record(level, fullMah * (real ? level + i / 10.0 : level) / 100.0);
            }
        }
    }

    @Test
    public void counterThatOnlyRepeatsTheLevelIsNeverTrusted() {
        // Level x 45 mAh: perfectly steady and close to design, and still no measurement.
        GaugeTracker fake = new GaugeTracker();
        passThrough(fake, 20, 70, 4500, false);
        GaugeTracker.Summary f = fake.evaluate(5000, false);
        assertFalse(f.live);
        assertFalse(f.usable);
        assertFalse(f.healthEligible);
        // It may run one step ahead of the level broadcast; that isn't movement either.
        GaugeTracker ahead = new GaugeTracker();
        for (int level = 20; level <= 70; level++) {
            for (int i = 0; i < 10; i++) {
                ahead.record(level, 45.0 * (i < 8 ? level : level + 1));
            }
        }
        assertFalse(ahead.isLive());

        GaugeTracker real = new GaugeTracker();
        passThrough(real, 20, 70, 4500, true);
        GaugeTracker.Summary r = real.evaluate(5000, false);
        assertTrue(r.live);
        assertTrue(r.usable);
        assertTrue(r.healthEligible);
    }

    @Test
    public void standingStillAtALimitSaysNothing() {
        GaugeTracker gt = new GaugeTracker();
        passThrough(gt, 70, 80, 4500, true);
        assertTrue(gt.isLive());
        for (int i = 0; i < 5000; i++) {
            gt.record(80, 3600); // held at 80% for hours
        }
        gt.record(79, 3560);
        gt.record(80, 3600);
        assertTrue(gt.isLive());
    }

    @Test
    public void requiresEightDistinctLevelsBeforeVerdict() {
        GaugeTracker gt = moving();
        for (int lvl = 20; lvl <= 26; lvl++) {
            gt.record(lvl, 4500 * lvl / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertEquals(7, s.levels);
        assertEquals(-1, s.fullMah, 0);
        assertFalse(s.usable);
    }

    @Test
    public void realCoulombCounterAcrossLevelsIsUsableAndAccurate() {
        GaugeTracker gt = moving();
        // Real 4500 mAh worn battery on a 5000 mAh design phone
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            gt.record(lvl, 4500.0 * lvl / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertEquals(8, s.levels);
        assertEquals(4500.0, s.fullMah, 1.0);
        assertFalse(s.reportsDesign);
        assertTrue(s.usable);
        assertEquals(1, s.cellScale);
    }

    @Test
    public void halfOffsetAlignmentCancelsFloorQuantizationBias() {
        GaugeTracker gt = moving();
        // Phone displays floor(trueSoC), so at displayed level L the true charge is (L + 0.5)% * 4400 mAh
        for (int lvl = 15; lvl <= 95; lvl += 10) {
            gt.record(lvl, 4400.0 * (lvl + 0.5) / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertTrue("expected half-percent alignment to win", s.halfOffsetBetter);
        assertEquals(4400.0, s.fullMah, 1.0);
        assertTrue(s.spreadPct < 0.1);
        assertTrue(s.usable);
    }

    @Test
    public void designReportingCounterIsNotUsable() {
        GaugeTracker gt = moving();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            gt.record(lvl, 5000.0 * lvl / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertTrue(s.reportsDesign);
        assertFalse(s.usable);
    }

    @Test
    public void dualCellSingleCellCounterAutoScalesByTwo() {
        GaugeTracker gt = moving();
        // 2S dual-cell phone (5400 mAh 1S-equivalent design) whose CHARGE_COUNTER reports one 2500 mAh cell
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            gt.record(lvl, 2500.0 * lvl / 100.0);
        }
        // On a 1S phone this half-capacity constant is rejected (like Galaxy S24 FE stub)
        GaugeTracker.Summary oneS = gt.evaluate(5400, false);
        assertFalse(oneS.usable);
        // On a proven 2S phone it scales ×2 cleanly to 5000 mAh
        GaugeTracker.Summary twoS = gt.evaluate(5400, true);
        assertEquals(2, twoS.cellScale);
        assertEquals(5000.0, twoS.fullMah, 1.0);
        assertTrue(twoS.usable);
    }

    @Test
    public void erraticCounterIsRejectedAndSingleGlitchIsTolerated() {
        // One rogue glitch out of 9 clean levels is tolerated cleanly
        GaugeTracker glitch = moving();
        for (int lvl = 15; lvl <= 95; lvl += 10) {
            double cap = lvl == 55 ? 8500.0 : 4400.0;
            glitch.record(lvl, cap * lvl / 100.0);
        }
        GaugeTracker.Summary gs = glitch.evaluate(5000, false);
        assertEquals(4400.0, gs.fullMah, 2.0);
        assertTrue(gs.usable);

        // Truly erratic readings (spread > 15%) are rejected
        GaugeTracker noisy = moving();
        double[] caps = {3500, 4800, 3600, 4900, 3400, 4700, 3550, 4850};
        for (int i = 0; i < caps.length; i++) {
            int lvl = 20 + i * 10;
            noisy.record(lvl, caps[i] * lvl / 100.0);
        }
        GaugeTracker.Summary ns = noisy.evaluate(5000, false);
        assertTrue(ns.spreadPct > GaugeTracker.MAX_SPREAD_PCT);
        assertFalse(ns.usable);
    }

    @Test
    public void emaUpdatesSmoothlyOnFreshVisitsOnly() {
        GaugeTracker gt = moving();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            gt.record(lvl, 4600.0 * lvl / 100.0);
        }
        // Repeated polling at the same level 90 does not double-weight it
        double before = gt.evaluate(5000, false).fullMah;
        for (int i = 0; i < 20; i++) {
            gt.record(90, 4200.0 * 0.90);
        }
        assertEquals(before, gt.evaluate(5000, false).fullMah, 1e-6);
        // Visiting 89 then returning to 90 blends smoothly
        gt.record(89, 4600.0 * 0.89);
        gt.record(90, 4200.0 * 0.90);
        assertTrue(gt.evaluate(5000, false).fullMah < before);
    }

    @Test
    public void healthEligibilityDistinguishesRealAccumulatorAndDesignStub() {
        // Real aged steady counter at 90% (within [0.72, 0.97)) is health-eligible.
        GaugeTracker steadyAged = moving();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            steadyAged.record(lvl, 4500.0 * lvl / 100.0);
        }
        GaugeTracker.Summary sa = steadyAged.evaluate(5000, false);
        assertTrue(sa.healthEligible);
        assertEquals(0.90, sa.impliedOverDesign, 0.005);

        // A real counter that drifts by a few % still counts.
        GaugeTracker drifting = moving();
        double[] caps = {4650, 5050, 4720, 5040, 4680, 5010, 4760, 4990};
        for (int i = 0; i < caps.length; i++) {
            int lvl = 20 + i * 10;
            drifting.record(lvl, caps[i] * lvl / 100.0);
        }
        GaugeTracker.Summary dr = drifting.evaluate(5000, false);
        assertTrue(dr.spreadPct > 3.0);
        assertTrue(dr.healthEligible);

        // Design-reporting stub (100% constant) is NEVER health-eligible.
        GaugeTracker stub = moving();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            stub.record(lvl, 5000.0 * lvl / 100.0);
        }
        GaugeTracker.Summary st = stub.evaluate(5000, false);
        assertTrue(st.reportsDesign);
        assertFalse(st.healthEligible);
    }

    @Test
    public void brandNewPhoneWithLiveCounterAndNaturalScatterIsUsable() {
        GaugeTracker gt = moving();
        // Brand-new 5000 mAh battery with real coulomb counter (natural ±0.4% scatter around 100%)
        double[] caps = {4980, 5015, 4990, 5025, 4970, 5010, 4985, 5020};
        for (int i = 0; i < caps.length; i++) {
            int lvl = 20 + i * 10;
            gt.record(lvl, caps[i] * lvl / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertTrue(s.live);
        assertFalse("live counter with natural scatter must not be flagged as design stub", s.reportsDesign);
        assertTrue(s.usable);
    }

    @Test
    public void slowFuelGaugePollingDuringFastChargeStaysLive() {
        GaugeTracker gt = new GaugeTracker();
        long t = 1_000_000L;
        // 36s per 1% during fast charging, FG updates every 25s (only 1 fractional move per percent)
        for (int lvl = 20; lvl < 28; lvl++) {
            for (int sec = 0; sec < 36; sec++) {
                double cc = 4500.0 * (lvl + (sec >= 25 ? 0.65 : 0.0)) / 100.0;
                gt.record(lvl, cc, t);
                t += 1000L;
            }
        }
        assertTrue("slow-updating FG showing fractional intra-level movement must be marked live", gt.isLive());
    }

    @Test
    public void slot100OnlyRecordedOnFreshTransitionFrom99() {
        GaugeTracker gt = moving();
        // Starting directly at 100% (restart on charger with post-taper reserve) must not poison slot 100
        gt.record(100, 5400.0, 1000L);
        for (int lvl = 20; lvl <= 80; lvl += 10) {
            gt.record(lvl, 4500.0 * lvl / 100.0, 2000L + lvl * 1000L);
        }
        assertEquals(7, gt.evaluate(5000, false).levels);

        // Fresh 99 -> 100 transition records slot 100 cleanly
        gt.record(99, 4500.0 * 0.99, 200_000L);
        gt.record(100, 4500.0, 210_000L);
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertEquals(9, s.levels);
        assertEquals(4500.0, s.fullMah, 1.0);
    }
}
