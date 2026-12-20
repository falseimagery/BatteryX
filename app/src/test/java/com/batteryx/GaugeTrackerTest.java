package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class GaugeTrackerTest {

    @Test
    public void requiresEightDistinctLevelsBeforeVerdict() {
        GaugeTracker gt = new GaugeTracker();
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
        GaugeTracker gt = new GaugeTracker();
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
        GaugeTracker gt = new GaugeTracker();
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
        GaugeTracker gt = new GaugeTracker();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            gt.record(lvl, 5000.0 * lvl / 100.0);
        }
        GaugeTracker.Summary s = gt.evaluate(5000, false);
        assertTrue(s.reportsDesign);
        assertFalse(s.usable);
    }

    @Test
    public void dualCellSingleCellCounterAutoScalesByTwo() {
        GaugeTracker gt = new GaugeTracker();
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
        GaugeTracker glitch = new GaugeTracker();
        for (int lvl = 15; lvl <= 95; lvl += 10) {
            double cap = lvl == 55 ? 8500.0 : 4400.0;
            glitch.record(lvl, cap * lvl / 100.0);
        }
        GaugeTracker.Summary gs = glitch.evaluate(5000, false);
        assertEquals(4400.0, gs.fullMah, 2.0);
        assertTrue(gs.usable);

        // Truly erratic readings (spread > 15%) are rejected
        GaugeTracker noisy = new GaugeTracker();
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
        GaugeTracker gt = new GaugeTracker();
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
        GaugeTracker steadyAged = new GaugeTracker();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            steadyAged.record(lvl, 4500.0 * lvl / 100.0);
        }
        GaugeTracker.Summary sa = steadyAged.evaluate(5000, false);
        assertTrue(sa.healthEligible);
        assertEquals(0.90, sa.impliedOverDesign, 0.005);

        // Drifting real coulomb accumulator (spread ~4.1% in (3%, 15%]) up to 98% is classified coulombAccumulator.
        GaugeTracker drifting = new GaugeTracker();
        double[] caps = {4650, 5050, 4720, 5040, 4680, 5010, 4760, 4990};
        for (int i = 0; i < caps.length; i++) {
            int lvl = 20 + i * 10;
            drifting.record(lvl, caps[i] * lvl / 100.0);
        }
        GaugeTracker.Summary dr = drifting.evaluate(5000, false);
        assertTrue(dr.coulombAccumulator);
        assertTrue(dr.healthEligible);

        // Design-reporting stub (100% constant) is NEVER health-eligible.
        GaugeTracker stub = new GaugeTracker();
        for (int lvl = 20; lvl <= 90; lvl += 10) {
            stub.record(lvl, 5000.0 * lvl / 100.0);
        }
        GaugeTracker.Summary st = stub.evaluate(5000, false);
        assertTrue(st.reportsDesign);
        assertFalse(st.healthEligible);
    }
}
