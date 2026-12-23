package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** Each case is one way a charge used to come out wrong. The battery is always 4,000 mAh shown plus 500 after 100%. */
public class ChargeMeterTest {
    private static final int DESIGN = HealthSimulationTest.DESIGN;

    private static HealthSimulationTest.Session charge(double startPct) {
        return new HealthSimulationTest.Session(new HealthSimulationTest.Phone(), startPct);
    }

    @Test
    public void bothPartsOfACompleteChargeAreMeasured() {
        HealthSimulationTest.Session s = charge(18.4);
        s.chargeToTheEnd();
        assertTrue(s.ended);
        assertEquals(ChargeMeter.END_TAPER, s.m.endReason);
        Db.Charge ch = s.unplug(1);
        assertTrue(ch.complete);
        assertEquals(4000, ch.displayMah, 15);
        assertEquals(500, ch.tailMah, 10);
        assertEquals(81, ch.measuredPct); // from the step to 19% up to 100%
    }

    @Test
    public void wholePercentRoundingDoesNotMatter() {
        // 20.9% to 41.0% is shown as 20 -> 41: 21% on the display for 20.1% of charge.
        for (double[] span : new double[][]{{20.9, 41.0}, {20.0, 40.99}, {33.3, 50.7}}) {
            HealthSimulationTest.Session s = charge(span[0]);
            s.chargeTo(span[1]);
            assertEquals(4000, s.unplug(1).displayMah, 12);
        }
    }

    @Test
    public void topUpsAtAChargeLimitAddNothing() {
        HealthSimulationTest.Session s = charge(30);
        s.chargeTo(80.5);
        s.holdAtLimit(10);
        Db.Charge ch = s.unplug(1);
        assertEquals(4000, ch.displayMah, 20);
    }

    @Test
    public void drainWhilePluggedInCountsAgainstTheCharge() {
        HealthSimulationTest.Session dip = charge(50.5);
        dip.drain(900, 900); // down to about 45%
        dip.chargeTo(95);
        assertEquals(4000, dip.unplug(1).displayMah, 15);

        // Net current switching between +1,500 and -600 mA every few seconds.
        HealthSimulationTest.Session gaming = charge(20.5);
        for (int i = 0; gaming.q < 3600; i++) {
            gaming.second((i / 3) % 10 < 7 ? 1500 : -600, true);
        }
        assertEquals(4000, gaming.unplug(1).displayMah, 20);
    }

    @Test
    public void unmeasuredTimeIsLeftOutWithItsPercent() {
        for (int gap : new int[]{11, 120, 600, 3000}) {
            HealthSimulationTest.Session s = charge(20.5);
            s.chargeTo(50);
            s.unmeasured(gap);
            s.chargeTo(98);
            Db.Charge ch = s.unplug(1);
            assertEquals("gap " + gap + " s", 4000, ch.displayMah, 20);
            assertTrue(ch.measuredPct < 78);
            assertEquals(1, s.m.gapCount);
        }
    }

    @Test
    public void aGapAfter100PercentVoidsThatPartOnly() {
        HealthSimulationTest.Session s = charge(20.5);
        s.chargeTo(100);
        s.chargeFor(120);
        s.unmeasured(300);
        s.chargeToTheEnd();
        Db.Charge ch = s.unplug(1);
        assertFalse(ch.complete);
        assertEquals(-1, ch.tailMah, 0);
        assertEquals(4000, ch.displayMah, 15);
    }

    @Test
    public void fullStatusAt100ShownIsNotTheEnd() {
        HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
        p.full = HealthSimulationTest.FULL_AT_100_SHOWN;
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 20);
        s.chargeToTheEnd();
        Db.Charge ch = s.unplug(1);
        assertTrue(ch.complete);
        assertEquals(500, ch.tailMah, 15);
    }

    @Test
    public void unpluggedPartWayThroughTheRestIsNotComplete() {
        HealthSimulationTest.Session s = charge(20);
        s.chargeTo(100);
        s.chargeFor(600);
        Db.Charge ch = s.unplug(1);
        assertFalse(ch.complete);
        assertEquals(ChargeMeter.END_AT_100, s.m.endReason);
        assertTrue(ch.tailMah > 50 && ch.tailMah < 450);

        HealthSimulationTest.Session below = charge(20);
        below.chargeTo(85);
        Db.Charge b = below.unplug(1);
        assertEquals(ChargeMeter.END_BELOW_100, below.m.endReason);
        assertEquals(-1, b.tailMah, 0);
    }

    @Test
    public void aSensorOffsetAt100PercentIsNotCharge() {
        // Reads 150 mA too much for ever: taken at face value, that would add over 200 mAh.
        HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
        p.offsetMa = 150;
        p.full = HealthSimulationTest.FULL_NEVER;
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 20);
        s.chargeTo(100);
        s.chargeFor(2 * 3600);
        assertEquals(ChargeMeter.END_FLAT, s.m.endReason);
        Db.Charge ch = s.unplug(1);
        assertTrue(ch.complete);
        assertEquals(500, ch.tailMah, 15);
    }

    @Test
    public void averageCurrentLeavesOutChargeFilledInFromTheCounter() {
        ChargeMeter m = new ChargeMeter();
        m.start(20, 900);
        m.configure(DESIGN, false, true);
        long t = 0;
        double cc = 900;
        for (int i = 0; i <= 1800; i++, t += 1000, cc += 2000 / 3600.0) {
            m.integrate(t, 2_000_000L, true, false, cc);
        }
        t += 1_800_000L;
        cc += 1000;
        m.level(62);
        for (int i = 0; i <= 1200; i++, t += 1000, cc += 2000 / 3600.0) {
            m.integrate(t, 2_000_000L, true, false, cc);
        }
        assertEquals(1000, m.ccGapFilledMah, 5);
        assertEquals(1000 + 1000 + 667, m.mas / 3600.0, 10);
        assertEquals(2000, m.averageMa(), 1);
    }

    @Test
    public void counterTakesOverWhenTheSensorDiesWithTheScreen() {
        for (boolean trusted : new boolean[]{true, false}) {
            ChargeMeter m = new ChargeMeter();
            double cc = 820;
            m.start(20, cc);
            m.configure(DESIGN, false, trusted);
            long t = 0;
            int level = 20;
            // 5 minutes with the screen on, then 90 with it off and the current stuck near zero.
            for (int i = 0; i < 95 * 60; i++) {
                t += 1000;
                cc += 2000 / 3600.0;
                boolean on = i < 300;
                int next = (int) (cc / 40);
                if (next != level) {
                    level = next;
                    m.credit(t, level, cc);
                    m.level(level);
                }
                m.integrate(t, on ? 2_000_000L : 20_000L, true, on, cc);
            }
            m.finish(t);
            ChargeMeter.Result r = m.result();
            assertEquals(trusted ? ChargeMeter.SOURCE_COUNTER : ChargeMeter.SOURCE_EXTRAPOLATED, r.source);
            assertEquals(4000, r.displayMah, trusted ? 15 : 200);
        }
    }

    @Test
    public void aFewMinutesOfScreenOffDoNotLookLikeADeadSensor() {
        HealthSimulationTest.Session s = charge(20);
        s.screenOn = true;
        s.chargeTo(80);
        s.screenOn = false;
        s.chargeFor(150);
        ChargeMeter.Result r = s.m.result();
        assertEquals(ChargeMeter.SOURCE_CURRENT, r.source);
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
    public void counterDropMarksItUnreliable() {
        ChargeMeter m = new ChargeMeter();
        m.start(20, 1500.0);
        m.configure(DESIGN, false, true);
        m.recordCc(1800.0);
        assertFalse(m.ccDropped);
        m.recordCc(1550.0);
        assertTrue(m.ccDropped);
        assertEquals(0.0, m.fillGap(120_000L, 20, 25, 1550.0, 1800.0), 0.0);
    }

    @Test
    public void slowChargerAt100WithoutPriorTaperDoesNotTriggerEndFlat() {
        // Constant 200 mA USB/Adaptive trickle at 100% with no prior taper must NOT wipe tailMah via END_FLAT
        ChargeMeter m = new ChargeMeter();
        m.start(70);
        m.configure(DESIGN, false, false);
        long t = 0;
        // Charge 70 -> 100% at constant 200 mA (1% every 720s = 40 mAh/% -> 4000 mAh display capacity)
        for (int lvl = 71; lvl <= 100; lvl++) {
            for (int sec = 0; sec < 720; sec++) {
                t += 1000;
                m.integrate(t, 200_000L, true, false, -1);
                m.trackEnd(t, 200.0, false, false);
            }
            m.credit(t, lvl, -1);
            m.level(lvl);
        }
        for (int i = 0; i < 40 * 60; i++) {
            t += 1000;
            m.integrate(t, 200_000L, true, false, -1);
            assertFalse("slow constant trickle must not trigger END_FLAT", m.trackEnd(t, 200.0, false, false));
        }
        m.finish(t);
        ChargeMeter.Result r = m.result();
        assertFalse(r.complete);
        assertEquals(ChargeMeter.END_AT_100, r.endReason);
        assertEquals(200.0 * (40.0 / 60.0), r.tailMah, 5.0);
    }

    @Test
    public void screenOnLoadAt100DoesNotFalselyEndCharge() {
        ChargeMeter m = new ChargeMeter();
        m.start(99);
        m.configure(DESIGN, false, false);
        long t = 0;
        m.integrate(t, 800_000L, true, true, -1);
        t += 1000;
        m.credit(t, 100, -1);
        m.level(100);
        // Peak at 100% is 800 mA, then heavy screen-on load starves net current to 20 mA for 6 min (no FULL)
        for (int i = 0; i < 120; i++) {
            t += 1000;
            m.integrate(t, 800_000L, true, true, -1);
            m.trackEnd(t, 800.0, false, true);
        }
        for (int i = 0; i < 400; i++) {
            t += 1000;
            m.integrate(t, 20_000L, true, true, -1);
            assertFalse("screen-on load starvation must not declare END_TAPER", m.trackEnd(t, 20.0, false, true));
        }
    }

    @Test
    public void noSensorUnplugAfter60sAt100IsNotComplete() {
        ChargeMeter m = new ChargeMeter();
        m.start(50, 2000);
        m.configure(DESIGN, false, true);
        long t = 0;
        m.level(100);
        for (int i = 0; i < 60; i++) {
            t += 1000;
            m.recordCc(4500);
            assertFalse(m.trackEnd(t, Double.NaN, true, false));
        }
        m.finish(t);
        assertFalse("60s at 100% without sensor is not enough to prove termination", m.result().complete);
    }

    @Test
    public void screenOnChargingThenScreenOffHoldDoesNotTripDeadSensor() {
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        m.configure(DESIGN, false, false);
        long t = 0;
        // 30 min screen-on charging 20->80%
        for (int s = 0; s < 1800; s++) {
            t += 1000;
            m.integrate(t, 2_000_000L, true, true, -1);
            int lvl = 20 + (s + 1) * 60 / 1800;
            if (lvl != m.currentLevel) {
                m.credit(t, lvl, -1);
                m.level(lvl);
            }
        }
        // 45 min screen-off at 80% hold with 10 mA trickle and ZERO level gain
        for (int s = 0; s < 2700; s++) {
            t += 1000;
            m.integrate(t, 10_000L, true, false, -1);
        }
        assertFalse("screen-off hold with 0% gain must not look like a dead sensor", m.screenOffSensorDead());
        m.finish(t);
        assertEquals(ChargeMeter.SOURCE_CURRENT, m.result().source);
    }

    @Test
    public void multiPercentChargeLimitHysteresisDoesNotDoubleCountSpan() {
        HealthSimulationTest.Session s = charge(20.5);
        s.chargeTo(80.5);
        // Simulate 5 overnight 4% hysteresis dips (80 -> 76 -> 80) while plugged in
        for (int i = 0; i < 5; i++) {
            s.drain(600, 1000); // drops ~4%
            s.chargeTo(80.5);
        }
        Db.Charge ch = s.unplug(1);
        assertTrue("measuredPct should never exceed actual monotonic gain (~60%), got " + ch.measuredPct,
                ch.measuredPct <= 60);
        assertEquals(4000, ch.displayMah, 30);
    }

    @Test
    public void restartGapGuardAndDipBelow98ResetTailCleanly() {
        ChargeMeter m = new ChargeMeter();
        m.start(70);
        m.configure(DESIGN, false, false);
        // Restart gap <= 10s must not inflate gapCount; gap > 10s must increment it
        m.onRestartGap(5_000L, 70, 70, -1, -1);
        assertEquals(0, m.gapCount);
        m.onRestartGap(15_000L, 70, 71, -1, -1);
        assertEquals(1, m.gapCount);

        // Reaching 100%, then dipping to 98% mid-charge, resets post-100% tail tracking cleanly
        long t = 1_000_000L;
        for (int lvl = 71; lvl <= 100; lvl++) {
            for (int sec = 0; sec < 72; sec++) {
                t += 1000;
                m.integrate(t, 2_000_000L, true, false, -1);
            }
            m.credit(t, lvl, -1);
            m.level(lvl);
        }
        // Accumulate 50 mAh at 100%, then dip to 98%
        for (int sec = 0; sec < 300; sec++) {
            t += 1000;
            m.integrate(t, 600_000L, true, false, -1);
        }
        m.level(98);
        assertEquals("dip to 98% should clear post-100% tail", -1.0, m.result().tailMah, 0.0);
        // Re-reach 100% and accumulate fresh 80 mAh tail + taper end
        m.credit(t, 100, -1);
        m.level(100);
        for (int sec = 0; sec < 480; sec++) {
            t += 1000;
            m.integrate(t, 600_000L, true, false, -1);
            m.trackEnd(t, 600.0, false, false);
        }
        for (int sec = 0; sec < 360; sec++) {
            t += 1000;
            m.integrate(t, 20_000L, true, false, -1);
            m.trackEnd(t, 20.0, true, false);
        }
        m.finish(t);
        ChargeMeter.Result r = m.result();
        assertTrue(r.complete);
        assertEquals(80.0, r.tailMah, 8.0);
    }

    @Test
    public void independentDesignEffAndCcDivisorWorkFor2S() {
        ChargeMeter m = new ChargeMeter();
        // 2S pack: 5400 mAh design (designEff = 2700 mAh in 2S pack current space), counter ALSO in 2S space (ccDiv=1)
        m.start(20, 540);
        m.configure(2700.0, 1, true);
        double filled = m.fillGap(120_000L, 20, 25, 540.0, 675.0);
        assertEquals(135.0, filled, 1e-6); // not divided by 2!
    }

    @Test
    public void slowChargerWithEarlyFullStatusDoesNotFalselyTriggerEndFlat() {
        // Constant 200 mA USB/Adaptive trickle at 100% WITH early BATTERY_STATUS_FULL must NOT wipe tailMah.
        ChargeMeter m = new ChargeMeter();
        m.start(70);
        m.configure(DESIGN, false, false);
        long t = 0;
        for (int lvl = 71; lvl <= 100; lvl++) {
            for (int sec = 0; sec < 720; sec++) {
                t += 1000;
                m.integrate(t, 200_000L, true, false, -1);
                m.trackEnd(t, 200.0, false, false);
            }
            m.credit(t, lvl, -1);
            m.level(lvl);
        }
        for (int i = 0; i < 40 * 60; i++) {
            t += 1000;
            m.integrate(t, 200_000L, true, false, -1);
            assertFalse("slow constant trickle with FULL must not trigger END_FLAT",
                    m.trackEnd(t, 200.0, true, false));
        }
        m.finish(t);
        ChargeMeter.Result r = m.result();
        assertFalse(r.complete);
        assertEquals(ChargeMeter.END_AT_100, r.endReason);
        assertEquals(200.0 * (40.0 / 60.0), r.tailMah, 5.0);
    }

    @Test
    public void slowUsbTaperOverFourHoursCompletesWhileStuckHighTimesOutAtThreeHours() {
        // 1) Slow 5W USB taper taking ~4.0 h at 100% (past 3h) must complete cleanly instead of timing out at 3h.
        HealthSimulationTest.Phone slow = new HealthSimulationTest.Phone();
        slow.fastMa = 720; // I0 at 100% = 252 mA
        slow.stopMa = 40;
        slow.restMah = 480;
        slow.full = HealthSimulationTest.FULL_AT_END;
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(slow, 20);
        s.chargeToTheEnd();
        assertTrue("4-hour slow USB taper should complete cleanly", s.ended);
        assertEquals(ChargeMeter.END_TAPER, s.m.endReason);
        Db.Charge ch = s.unplug(1);
        assertTrue(ch.complete);
        // END_MA (50 mA) terminates ~18 mAh before the asymptotic 40 mA stopMa cutoff (~0.4% of pack).
        assertEquals(480.0, ch.tailMah, 25.0);

        // 2) Stuck high sensor (1000 mA constant at 100%, never tapering) must still time out at 3 hours.
        ChargeMeter stuck = new ChargeMeter();
        stuck.start(99);
        stuck.configure(DESIGN, false, false);
        long t = 0;
        stuck.integrate(t, 1_000_000L, true, false, -1);
        t += 1000;
        stuck.credit(t, 100, -1);
        stuck.level(100);
        boolean timedOut = false;
        long timedOutAt = -1;
        for (int sec = 0; sec < 4 * 3600; sec++) {
            t += 1000;
            stuck.integrate(t, 1_000_000L, true, false, -1);
            if (stuck.trackEnd(t, 1000.0, false, false)) {
                timedOut = true;
                timedOutAt = sec + 1;
                break;
            }
        }
        assertTrue("stuck high sensor must time out", timedOut);
        assertEquals(ChargeMeter.END_TIMEOUT, stuck.endReason);
        assertEquals(3 * 3600L, timedOutAt, 5);
        assertFalse(stuck.complete);
    }

    @Test
    public void noisyLowDcOffsetStillTriggersEndFlatCleanly() {
        // 80 mA DC offset with 25 mA noise: 90s flatEma keeps noise well inside flatTol without false resets.
        HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
        p.offsetMa = 80;
        p.noiseMa = 25;
        p.full = HealthSimulationTest.FULL_NEVER;
        p.random = new java.util.Random(42);
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 20);
        s.chargeTo(100);
        s.chargeFor(2 * 3600 + 1800);
        assertEquals(ChargeMeter.END_FLAT, s.m.endReason);
        Db.Charge ch = s.unplug(1);
        assertTrue(ch.complete);
        assertEquals(500.0, ch.tailMah, 20.0);
    }
}
