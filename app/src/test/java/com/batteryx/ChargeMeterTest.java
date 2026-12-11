package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChargeMeterTest {
    private static final int DESIGN = 5000;

    @Test
    public void fullSpan18To100WithCvTaperMatchesTrue91PctHealth() {
        // Real 5000 mAh pack aged to 91.0% (4550 mAh true full capacity).
        // Charge from 18% -> 100% (82% gain => 3731 mAh total needed):
        //   - 18% -> 99% delivers 3231 mAh (~86.6% of the charge)
        //   - 99% -> 100% + CV taper BEFORE BATTERY_STATUS_FULL delivers 500 mAh
        //   - 30 min post-FULL trickle delivers 25 mAh (must be subtracted!)
        // Old edge-only logic threw away 18->20% and 99->100%+CV, landing around ~78%.
        // New full-span Kalman integrator must land right at ~4550 mAh (91.0%).
        double trueCap = 4550.0;
        ChargeMeter m = new ChargeMeter();
        double ccStart = trueCap * 0.18;
        m.start(18, ccStart);
        long t = 0;

        // Fast CC + initial taper: 18% -> 99% (81% display span), absorbing 3231 mAh at 2000 mA (~5816 s)
        int totalSecCc = (int) Math.round(3231.0 / 2000.0 * 3600.0);
        m.integrate(t, 2_000_000L, true, false, 18, ccStart, DESIGN, false, false, 1);
        m.account(t, true, false);
        for (int s = 1; s <= totalSecCc; s++) {
            t += 1000L;
            int lvl = 18 + (int) Math.min(81, (s * 81L) / totalSecCc);
            double cc = ccStart + 3231.0 * s / totalSecCc;
            m.integrate(t, 2_000_000L, true, false, lvl, cc, DESIGN, false, false, 1);
            m.account(t, true, false);
            m.level(lvl);
        }

        // 99% -> 100% + CV taper BEFORE BATTERY_STATUS_FULL: 500 mAh at 1000 mA (1800 s)
        m.level(100);
        for (int s = 1; s <= 1800; s++) {
            t += 1000L;
            double cc = ccStart + 3231.0 + 500.0 * s / 1800.0;
            m.integrate(t, 1_000_000L, true, false, 100, cc, DESIGN, false, false, 1);
            m.account(t, true, false);
        }

        // BATTERY_STATUS_FULL arrives now! Snapshot CC at full and subtract subsequent trickle.
        double ccAtFull = ccStart + 3731.0;
        m.onFullStatus(ccAtFull);
        assertTrue(m.fullStatusSeen);

        // 30 minutes of post-FULL trickle at 50 mA (25 mAh)
        for (int s = 1; s <= 1800; s++) {
            t += 1000L;
            m.integrate(t, 50_000L, true, false, 100, ccAtFull, DESIGN, false, false, 1);
            m.account(t, true, false);
        }

        ChargeMeter.ReconcileResult res = m.reconcile(DESIGN, false, false, 1, ccAtFull);
        assertEquals(ChargeMeter.BLEND_NONE, res.blendMode);
        assertEquals(trueCap, res.integrationCapacityMah, 10.0);
        assertEquals(trueCap, res.finalCapacityMah, 10.0);
        double healthPct = res.finalCapacityMah / DESIGN * 100.0;
        assertEquals(91.0, healthPct, 0.3);
        assertEquals(25.0, m.topOffMah, 1.0);
    }

    @Test
    public void kalmanSmootherIsExactOnSteadyCurrentAndDampsNoise() {
        ChargeMeter steady = new ChargeMeter();
        steady.start(20);
        long t = 0;
        steady.integrate(t, 2_000_000L, true, false, 20, -1, DESIGN, false, false, 1);
        steady.account(t, true, false);
        // 1800 s at 2000 mA = exactly 1000 mAh over 20% -> 5000 mAh
        for (int s = 1; s <= 1800; s++) {
            t += 1000L;
            steady.integrate(t, 2_000_000L, true, false, 20 + (s * 20) / 1800, -1, DESIGN, false, false, 1);
            steady.account(t, true, false);
        }
        steady.level(40);
        assertEquals(1000.0, steady.netMah(), 1e-6);
        assertEquals(5000.0, steady.liveIntegratedCapacity(DESIGN, false), 1e-6);

        // Alternating ±400 mA noise around 2000 mA still averages accurately to ~1000 mAh
        ChargeMeter noisy = new ChargeMeter();
        noisy.start(20);
        t = 0;
        noisy.integrate(t, 2_000_000L, true, false, 20, -1, DESIGN, false, false, 1);
        noisy.account(t, true, false);
        for (int s = 1; s <= 1800; s++) {
            t += 1000L;
            long ua = (s % 2 == 0) ? 2_400_000L : 1_600_000L;
            noisy.integrate(t, ua, true, false, 20 + (s * 20) / 1800, -1, DESIGN, false, false, 1);
            noisy.account(t, true, false);
        }
        noisy.level(40);
        assertEquals(5000.0, noisy.liveIntegratedCapacity(DESIGN, false), 5.0);
    }

    @Test
    public void ccGapFillBridgesBackgroundGapAndReconcilesCleanly() {
        double trueCap = 4500.0;
        ChargeMeter m = new ChargeMeter();
        double ccStart = trueCap * 0.20;
        m.start(20, ccStart);
        long t = 0;
        m.integrate(t, 2_000_000L, true, false, 20, ccStart, DESIGN, false, false, 1);
        m.account(t, true, false);

        // 20% -> 50%: 1350 mAh at 2000 mA (2430 s)
        for (int s = 1; s <= 2430; s++) {
            t += 1000L;
            int lvl = 20 + (s * 30) / 2430;
            double cc = ccStart + 1350.0 * s / 2430.0;
            m.integrate(t, 2_000_000L, true, false, lvl, cc, DESIGN, false, false, 1);
            m.account(t, true, false);
            m.level(lvl);
        }

        // 5-minute unmeasured gap (300 s > 10 s): battery gains 166.7 mAh (50% -> 54%)
        t += 300_000L;
        double ccAfterGap = ccStart + 1350.0 + 180.0;
        m.level(54);
        m.integrate(t, 2_000_000L, true, false, 54, ccAfterGap, DESIGN, false, false, 1);
        m.account(t, true, false);
        assertTrue(m.hadGap);
        assertEquals(180.0, m.ccGapFilledMah, 1.0);

        // 54% -> 80%: remaining 1170 mAh at 2000 mA (2106 s)
        for (int s = 1; s <= 2106; s++) {
            t += 1000L;
            int lvl = 54 + (s * 26) / 2106;
            double cc = ccAfterGap + 1170.0 * s / 2106.0;
            m.integrate(t, 2_000_000L, true, false, lvl, cc, DESIGN, false, false, 1);
            m.account(t, true, false);
            m.level(lvl);
        }

        double ccEnd = ccStart + trueCap * 0.60;
        ChargeMeter.ReconcileResult res = m.reconcile(DESIGN, false, false, 1, ccEnd);
        assertEquals(trueCap, res.integrationCapacityMah, 10.0);
        assertEquals(trueCap, res.finalCapacityMah, 10.0);
        // Bridged gap was already filled into integration, so reconcile trusts integration directly without CC overwrite.
        assertEquals(ChargeMeter.BLEND_NONE, res.blendMode);
    }

    @Test
    public void screenOffBrokenCurrentIsRescuedByChargeCounter() {
        double trueCap = 4600.0;
        ChargeMeter m = new ChargeMeter();
        double ccStart = trueCap * 0.20;
        m.start(20, ccStart);
        long t = 0;

        // 3 minutes screen ON charging normally at 2000 mA (100 mAh, 20% -> 22%)
        m.integrate(t, 2_000_000L, true, true, 20, ccStart, DESIGN, false, false, 1);
        m.account(t, true, true);
        for (int s = 1; s <= 180; s++) {
            t += 1000L;
            double cc = ccStart + 100.0 * s / 180.0;
            m.integrate(t, 2_000_000L, true, true, 22, cc, DESIGN, false, false, 1);
            m.account(t, true, true);
            m.level(22);
        }

        // 30 minutes screen OFF where OEM freezes CURRENT_NOW at 0 mA while CC climbs honestly to 80%
        for (int s = 1; s <= 1800; s++) {
            t += 1000L;
            int lvl = 22 + (s * 58) / 1800;
            double cc = ccStart + 100.0 + (trueCap * 0.60 - 100.0) * s / 1800.0;
            m.integrate(t, 0L, true, false, lvl, cc, DESIGN, false, false, 1);
            m.account(t, true, false);
            m.level(lvl);
        }

        double ccEnd = ccStart + trueCap * 0.60;
        ChargeMeter.ReconcileResult res = m.reconcile(DESIGN, false, false, 1, ccEnd);
        assertEquals(ChargeMeter.BLEND_SCREEN_OFF_BROKEN, res.blendMode);
        assertEquals(trueCap, res.finalCapacityMah, 5.0);
    }

    @Test
    public void socDerivedCounterCannotRescueAndFallsBackToExtrapolation() {
        ChargeMeter m = new ChargeMeter();
        double ccStart = 5000.0 * 0.20;
        m.start(20, ccStart);
        long t = 0;

        // 5 min screen-on at 2000 mA (166.7 mAh)
        m.integrate(t, 2_000_000L, true, true, 20, ccStart, DESIGN, false, true, 1);
        m.account(t, true, true);
        for (int s = 1; s <= 300; s++) {
            t += 1000L;
            m.integrate(t, 2_000_000L, true, true, 24, ccStart + 200, DESIGN, false, true, 1);
            m.account(t, true, true);
            m.level(24);
        }
        // 65 min screen-off with frozen 0 mA current while battery climbs 24% -> 70%
        for (int s = 1; s <= 3900; s++) {
            t += 1000L;
            int lvl = 24 + (s * 46) / 3900;
            m.integrate(t, 0L, true, false, lvl, 5000.0 * lvl / 100.0, DESIGN, false, true, 1);
            m.account(t, true, false);
            m.level(lvl);
        }

        // Fake CC (ccSocDerived=true) must be ignored; screen-on rate extrapolation rescues it instead.
        ChargeMeter.ReconcileResult res = m.reconcile(DESIGN, false, true, 1, 5000.0 * 0.70);
        assertEquals(ChargeMeter.BLEND_EXTRAPOLATED, res.blendMode);
        assertTrue(res.finalCapacityMah > 4000.0 && res.finalCapacityMah < 5000.0);
    }

    @Test
    public void ccDropOver200MahMarksCounterDroppedAndRejectsCcRescue() {
        ChargeMeter m = new ChargeMeter();
        m.start(20, 1500.0);
        m.recordCc(1800.0);
        assertFalse(m.ccDropped);
        m.recordCc(1550.0); // dropped 250 mAh > 200 mAh threshold
        assertTrue(m.ccDropped);
        assertEquals(0.0, m.tryFillGapWithCc(120_000L, 20, 25, 1550.0, 1800.0, DESIGN, false, false, 1), 0.0);
    }

    @Test
    public void bypassHoldBelow95AccumulatesBypassMs() {
        ChargeMeter m = new ChargeMeter();
        m.start(80);
        long t = 0;
        for (int i = 0; i < 65; i++) {
            t += 1000L;
            m.trackBypass(t, 12.0, 80, true);
        }
        // First 29 ticks warm up the 30-tick threshold; ticks 30..65 accumulate ~35 s of bypass time.
        assertTrue("expected >= 30 s bypassMs, got " + m.bypassMs, m.bypassMs >= 30_000L);
    }

    @Test
    public void boundPinnedAtOrAbove110PctDesignIsRejected() {
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        long t = 0;
        // Deliver 600 mAh over 10% gain => 6000 mAh >= 1.10 * 5000 (5500 mAh) -> capped & rejected (-1)
        m.integrate(t, 3_600_000L, true, false, 20, -1, DESIGN, false, false, 1);
        m.account(t, true, false);
        for (int s = 1; s <= 600; s++) {
            t += 1000L;
            m.integrate(t, 3_600_000L, true, false, 30, -1, DESIGN, false, false, 1);
            m.account(t, true, false);
        }
        m.level(30);
        assertEquals(-1.0, m.liveIntegratedCapacity(DESIGN, false), 0.0);
        assertEquals(-1.0, m.reconcile(DESIGN, false, true, 1, -1).finalCapacityMah, 0.0);
    }

    @Test
    public void pauseAndResumeInjectZeroPhantomCharge() {
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        long t = 0;
        m.integrate(t, 2_000_000L, true, false, 20, -1, DESIGN, false, false, 1);
        m.account(t, true, false);
        for (int s = 1; s <= 600; s++) {
            t += 1000L;
            m.integrate(t, 2_000_000L, true, false, 20 + s / 100, -1, DESIGN, false, false, 1);
            m.account(t, true, false);
        }
        // Enter pause (measuring = false) for 5 minutes
        m.account(t, false, false);
        double masBeforePause = m.mas;
        t += 300_000L;

        // Resume: first tick anchors cleanly without phantom charge or false gap flag
        assertFalse(m.credit(t, false));
        assertEquals(masBeforePause, m.mas, 1e-9);
        m.integrate(t, 2_000_000L, true, false, 26, -1, DESIGN, false, false, 1);
        m.account(t, true, false);
        assertEquals(masBeforePause, m.mas, 1e-9);
        assertFalse(m.hadGap);

        // Next 1 s tick integrates cleanly
        t += 1000L;
        m.integrate(t, 2_000_000L, true, false, 26, -1, DESIGN, false, false, 1);
        m.account(t, true, false);
        assertEquals(masBeforePause + 2000.0, m.mas, 1e-6);
    }
}
