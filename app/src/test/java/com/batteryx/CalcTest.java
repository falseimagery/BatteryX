package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalcTest {
    private static final long MIN = 60_000L;
    private static final long HOUR = 3_600_000L;
    private static final double DAY = 86_400_000.0;

    // ---------------------------------------------------------------- charge capacity

    @Test
    public void edgeCapacityIsMahBetweenEdgesPerPercent() {
        // 2,700 mAh between the 21% and 81% edges is 4,500 mAh per 100%.
        assertEquals(4500, Calc.edgeCapacity(21, 0, 81, 2700 * 3600.0, 4500), 1e-9);
    }

    @Test
    public void edgeCapacityIgnoresTheRoundingOffset() {
        // The same charge seen with the gauge's whole % offset by any fraction lands on the same edges, so the
        // estimate doesn't move; only the edge-to-edge mAh enters it.
        double perPct = 45 * 3600.0; // 45 mAh per %
        double a = Calc.edgeCapacity(30, 10 * perPct, 90, 70 * perPct, 4500);
        double b = Calc.edgeCapacity(30, 10.7 * perPct, 90, 70.7 * perPct, 4500);
        assertEquals(a, b, 1e-9);
        assertEquals(4500, a, 1e-9);
    }

    @Test
    public void edgeCapacityRejectsTooLittleOrImplausible() {
        assertEquals(-1, Calc.edgeCapacity(50, 0, 54, 200 * 3600.0, 4500), 0); // 4% span
        assertEquals(-1, Calc.edgeCapacity(-1, 0, 80, 3000 * 3600.0, 4500), 0); // no first edge
        assertEquals(-1, Calc.edgeCapacity(20, 0, 80, 6000 * 3600.0, 4500), 0); // 10,000 mAh
        assertEquals(-1, Calc.edgeCapacity(20, 100, 80, 50, 4500), 0); // net loss
    }

    @Test
    public void dischargeCapacityIsMahPerPercentDropped() {
        assertEquals(4000, Calc.dischargeCapacity(100_000, 2500, 4000), 1e-9);
        assertEquals(-1, Calc.dischargeCapacity(300, 9, 4000), 0); // under the 10% minimum
        assertEquals(-1, Calc.dischargeCapacity(100_000, 1000, 4000), 0); // 10,000 mAh: implausible
        assertEquals(3000, Calc.dischargeCapacity(1500, 50, 0), 1e-9); // no design: no plausibility gate
    }

    // ---------------------------------------------------------------- screen-on rate

    @Test
    public void pctRateUsesWallClockTimeNotMeasuredTime() {
        // 10% over 2 h of screen-on, of which the integrator covered only 1 h: 5 %/h, not 10 %/h.
        Calc.Sot s = Calc.sot(HOUR, 400, 2 * HOUR, 10, true, true, 45, 50);
        assertTrue(s.fromPct);
        assertEquals(5, s.pctPerHour, 1e-9);
        assertEquals(10 * HOUR, s.etaMs);
        assertEquals(20 * HOUR, s.fullMs);
    }

    @Test
    public void currentRateDividesByMahPerPercent() {
        // 450 mAh over 1 h is 450 mA; at 45 mAh per % that is 10 %/h.
        Calc.Sot s = Calc.sot(HOUR, 450, HOUR, 3, true, false, 45, 80);
        assertFalse(s.fromPct);
        assertEquals(450, s.drainMa, 1e-9);
        assertEquals(10, s.pctPerHour, 1e-9);
        assertEquals(8 * HOUR, s.etaMs);
    }

    @Test
    public void pctMethodWaitsForFivePercentWhileCurrentIsAvailable() {
        Calc.Sot early = Calc.sot(20 * MIN, 150, 20 * MIN, 1, true, true, 45, 80);
        assertFalse(early.fromPct); // 1% after 20 min would be wildly off; mA stands in
        assertEquals(450, early.drainMa, 1e-9);
        assertTrue(early.etaMs > 0);
        Calc.Sot noSensor = Calc.sot(0, 0, 20 * MIN, 2, false, true, 45, 80);
        assertEquals(-1, noSensor.etaMs); // no sensor: waits for 3%
    }

    @Test
    public void noRateBeforeMinimumScreenOn() {
        Calc.Sot s = Calc.sot(MIN, 10, MIN, 0, true, false, 45, 80);
        assertEquals(-1, s.etaMs);
        assertTrue(Double.isNaN(s.drainMa));
    }

    // ---------------------------------------------------------------- health

    @Test
    public void twoAgreeingChargesAreNotCertain() {
        // Two identical charges: no observed scatter, so the prior (2%, 3 df) speaks: pooled variance
        // 3 x 0.02^2 / 4, over 2 charges, plus 1 point of calibration (the cross-check agrees, so no method bias).
        Calc.Health h = Calc.health(new double[]{4000, 4000}, new double[]{60, 60}, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN);
        double random = Math.sqrt(3 * 0.0004 / 4 / 2) * 100;
        assertEquals(random, h.randomSePct, 1e-9);
        assertEquals(4, h.randomDf, 1e-12);
        assertEquals(1.0, h.systematicSePct, 1e-12);
        double total = Math.hypot(random, 1.0);
        double df = 4 * Math.pow(total / random, 4);
        assertEquals(100 * TDist.central(2.0 / total, df), h.confidencePct, 1e-9);
        assertTrue(h.confidencePct > 65 && h.confidencePct < 85);
    }

    @Test
    public void oneChargeGivesALowConfidence() {
        Calc.Health h = Calc.health(new double[]{4000}, new double[]{60}, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN);
        assertEquals(0.02, h.randomRelSe, 1e-12); // the prior alone
        assertTrue(h.confidencePct > 45 && h.confidencePct < 70);
        Calc.Health noDesign = Calc.health(new double[]{4000, 4100}, new double[]{60, 60}, 0, 2.0, 4000, 0, Double.NaN, Double.NaN);
        assertTrue(Double.isNaN(noDesign.confidencePct));
        assertTrue(noDesign.randomRelSe > 0); // still known as a fraction of capacity
    }

    @Test
    public void noConfidenceUntilCrossChecked() {
        Calc.Health h = Calc.health(new double[]{4000, 4010, 3990}, new double[]{60, 60, 60}, 4000, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertTrue(Double.isNaN(h.confidencePct)); // the charge method's own bias is unknown without it
        assertTrue(h.capacityMah > 0);
    }

    @Test
    public void crossCheckDisagreementBecomesBias() {
        // 10 agreeing charges at 4,000 against a discharge capacity of 3,800: 5% apart, far more than either
        // method's random error explains, so the excess is taken as the charge method's bias.
        double[] caps = new double[10];
        double[] w = new double[10];
        java.util.Arrays.fill(caps, 4000);
        java.util.Arrays.fill(w, 60);
        Calc.Health agree = Calc.health(caps, w, 4000, 2.0, 4000, 0.005, Double.NaN, Double.NaN);
        Calc.Health apart = Calc.health(caps, w, 4000, 2.0, 3800, 0.005, Double.NaN, Double.NaN);
        assertEquals(0, agree.methodBias, 0);
        assertEquals(0.05, apart.crossDiff, 1e-12);
        double chance = apart.randomRelSe * apart.randomRelSe + 0.005 * 0.005;
        assertEquals(Math.sqrt(0.0025 - chance), apart.methodBias, 1e-12);
        assertTrue(apart.confidencePct < agree.confidencePct - 40);
    }

    @Test
    public void leaveOneOutWidensForHeavierScatter() {
        // Charges spread ~10%, far wider than the prior's 3% (none far enough out to be outliers): pooling with
        // the prior understates their scatter, the check sees it and widens the random part. Consistent charges
        // are left alone.
        double[] wide = {3400, 3600, 3800, 3920, 4080, 4200, 4400, 4600};
        double[] w = new double[wide.length];
        java.util.Arrays.fill(w, 60);
        Calc.Health h = Calc.health(wide, w, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN);
        assertEquals(0, h.outliers);
        assertTrue(h.looRatio > 1);
        assertEquals(h.scatter / Math.sqrt(8) * Math.sqrt(h.looRatio), h.randomRelSe, 1e-12);
        double[] calm = {4000, 4010, 3990, 4005, 3995, 4002, 3998, 4008};
        Calc.Health c = Calc.health(calm, w, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN);
        assertTrue(c.looRatio < 1);
        assertEquals(c.scatter / Math.sqrt(8), c.randomRelSe, 1e-12); // never narrowed
    }

    @Test
    public void stepUncertaintyBound() {
        assertEquals(Math.sqrt(100 / 4.0) / 500, Calc.stepUncertainty(100, 500), 1e-15);
        assertTrue(Double.isNaN(Calc.stepUncertainty(0, 500)));
    }

    @Test
    public void normalCdf() {
        assertEquals(0.5, Calc.normalCdf(0), 1e-7);
        assertEquals(0.975000, Calc.normalCdf(1.959964), 1e-6);
        assertEquals(0.158655, Calc.normalCdf(-1), 1e-6);
    }

    @Test
    public void calibrationCapsConfidence() {
        // However many charges agree, the shared 1% calibration remains: P(|Z| <= 2) = 95.45% on a new battery.
        double[] caps = new double[200];
        double[] w = new double[200];
        java.util.Arrays.fill(caps, 4000);
        java.util.Arrays.fill(w, 60);
        assertEquals(95.45, Calc.health(caps, w, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN).confidencePct, 0.05);
    }

    @Test
    public void combinedConfidence() {
        assertEquals(0.9545, Calc.confidence(2, 0, 5, 1), 1e-4); // systematic part only: the normal
        assertEquals(1.0, Calc.confidence(2, 0, 5, 0), 0);
        assertTrue(Double.isNaN(Calc.confidence(2, 1, 0, 1)));
        assertTrue(Calc.confidence(2, 1, 3, 0) < Calc.confidence(2, 1, 30, 0)); // fewer df, wider
    }

    @Test
    public void longerChargesWeighMore() {
        Calc.Health h = Calc.health(new double[]{4000, 4300}, new double[]{90, 30}, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals((4000 * 90 + 4300 * 30) / 120.0, h.capacityMah, 1e-9);
    }

    @Test
    public void outlierIsRejected() {
        Calc.Health h = Calc.health(new double[]{4000, 4010, 3990, 4005, 3995, 4600},
                new double[]{60, 60, 60, 60, 60, 60}, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(1, h.outliers);
        assertEquals(5, h.sessions);
        assertEquals(4000, h.capacityMah, 1e-9);
    }

    @Test
    public void confidenceGrowsWithAgreementAndCharges() {
        double[] w = {60, 60, 60, 60};
        double loose = Calc.health(new double[]{3700, 4300, 3800, 4200}, w, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN).confidencePct;
        double tight = Calc.health(new double[]{3980, 4020, 3990, 4010}, w, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN).confidencePct;
        assertTrue(loose < tight);
        assertTrue(tight < 95.45);
        double two = Calc.health(new double[]{3980, 4020}, new double[]{60, 60}, 4000, 2.0, 4000, 0, Double.NaN, Double.NaN).confidencePct;
        assertTrue(two < tight);
    }

    // ---------------------------------------------------------------- wear

    @Test
    public void ratedProjection() {
        // 90% health, 1000 rated cycles at 0.5 a day: 0.01 points a day from cycles, plus 2.5 ÷ 365 from age:
        // 10 ÷ 0.016849 = 593.5, 593 days (cycles alone would say 1000).
        assertEquals(593, Calc.daysTo80(90, 0.5, 1000));
        // A phone that's barely charged still ages: 10 points at 2.5 a year is 4 years.
        assertEquals(1460, Calc.daysTo80(90, 0, 1000));
        assertEquals(0, Calc.daysTo80(79.5, 0.5, 1000));
        assertEquals(-1, Calc.daysTo80(Double.NaN, 0.5, 1000));
        assertEquals(-1, Calc.daysTo80(95, Double.NaN, 1000));
    }

    @Test
    public void temperatureIsTakenOutOfTheTrend() {
        // No wear at all, but charges in the warm second month read 0.2 points per °C higher: time alone sees
        // a rise, with temperature in the fit the slope is flat and the temperature effect is found.
        double[] x = new double[12];
        double[] y = new double[12];
        double[] t = new double[12];
        for (int i = 0; i < 12; i++) {
            x[i] = i * 5 * DAY;
            t[i] = 25 + (i < 6 ? 0 : 8) + (i % 3 - 1) * 2; // a step in season plus day-to-day spread
            y[i] = 95 + 0.2 * (t[i] - 25);
        }
        Calc.LineFit plain = Calc.LineFit.of(x, y);
        Calc.LineFit warm = Calc.LineFit.of(x, y, t);
        assertTrue(plain.slopePerDay > 0.01);
        assertEquals(0, warm.slopePerDay, 1e-9);
        assertEquals(0.2, warm.perDegree, 1e-9);
        // Temperature moving in lockstep with time can't be separated from it.
        assertTrue(Calc.LineFit.of(x, y, x.clone()) == null);
    }

    @Test
    public void trendNeedsAMonthAndADecline() {
        long now = (long) (100 * DAY);
        // -0.1 points a day from 100% at day 0: at day 100 it is 90%, so 80% is 100 days away.
        double[] x = {0, 15 * DAY, 30 * DAY, 45 * DAY};
        double[] y = {100, 98.5, 97, 95.5};
        assertEquals(100, Calc.trendDaysTo80(Calc.LineFit.of(x, y), now));
        assertEquals(-1, Calc.trendDaysTo80(Calc.LineFit.of(new double[]{0, 10 * DAY, 20 * DAY},
                new double[]{100, 99, 98}), now));
        assertEquals(-1, Calc.trendDaysTo80(Calc.LineFit.of(x, new double[]{95, 96, 97, 98}), now)); // rising
    }

    @Test
    public void scatterIsNotWear() {
        // A flat battery whose charges scatter by about a point: the fitted slope happens to point down
        // (-0.011 points a day, which would have read "~3 yrs 9 mo"), but scatter explains it (t = -0.53).
        double[] x = {0, 8 * DAY, 16 * DAY, 24 * DAY, 32 * DAY, 40 * DAY};
        Calc.LineFit flat = Calc.LineFit.of(x, new double[]{95.2, 94.1, 95.8, 94.6, 95.0, 94.3});
        assertEquals(-12.0 / 1120, flat.slopePerDay, 1e-12);
        assertEquals(-0.528, flat.slopePerDay / flat.slopeSePerDay, 0.001);
        assertFalse(flat.precise());
        assertEquals(-1, Calc.trendDaysTo80(flat, (long) (40 * DAY)));
        // A real decline of 0.1 points a day shows through the same amount of noise.
        Calc.LineFit wearing = Calc.LineFit.of(new double[]{0, 10 * DAY, 20 * DAY, 30 * DAY, 40 * DAY},
                new double[]{100.1, 98.9, 98.1, 96.9, 96.0});
        assertTrue(wearing.precise());
        assertTrue(Calc.trendDaysTo80(wearing, (long) (40 * DAY)) > 0);
        // Significant at 95% (t = -3.25, above 3.18 on 3 degrees of freedom) but not yet precise: projecting from
        // it could be far off.
        Calc.LineFit early = Calc.LineFit.of(new double[]{0, 10 * DAY, 20 * DAY, 30 * DAY, 40 * DAY},
                new double[]{100.0, 99.3, 99.6, 98.8, 98.8});
        assertEquals(-3.25, early.slopePerDay / early.slopeSePerDay, 0.01);
        assertTrue(TDist.central(early.slopePerDay / early.slopeSePerDay, 3) >= 0.95);
        assertFalse(early.precise());
        assertEquals(-1, Calc.trendDaysTo80(early, (long) (40 * DAY)));
    }

    // ---------------------------------------------------------------- fuel gauge

    @Test
    public void realGaugeVerdictHoldsThroughADischarge() {
        // A real counter on a 95%-health 5,000 mAh battery. At 20% the rounding tolerance (5%) would call it
        // "design"; the verdict taken high up holds all the way down instead of flipping.
        assertTrue(Calc.gauge(4750 * 0.2, 20, 5000).reportsDesign);
        boolean judged = false;
        boolean trusted = false;
        for (int level = 100; level >= 10; level--) {
            Calc.Gauge g = Calc.gauge(4750 * level / 100.0, level, 5000);
            if (Calc.judgesGauge(level, judged)) {
                trusted = g.usable;
                judged = true;
            }
            assertTrue("level " + level, trusted);
        }
    }

    @Test
    public void counterThatIsNotAMeasurementIsNeverTrusted() {
        for (int level = 10; level <= 100; level++) {
            // level x design, the gauge's finer SOC 0.4% off the displayed level
            Calc.Gauge design = Calc.gauge(5000 * (level - 0.4) / 100.0, level, 5000);
            assertTrue(design.reportsDesign);
            assertFalse(design.usable);
            // level x a fixed number far from design (a Galaxy S24 FE reads 2,375 mAh at 100% on 4,565 mAh)
            assertFalse(Calc.gauge(2375 * level / 100.0, level, 4565).usable);
        }
        assertTrue(Calc.gauge(500, 9, 5000) == null); // too coarse below 10%
    }

    @Test
    public void gaugeIsJudgedFrom80PercentOrWhenUnjudged() {
        assertTrue(Calc.judgesGauge(30, false)); // a new install isn't left without a verdict until 80%
        assertFalse(Calc.judgesGauge(79, true));
        assertTrue(Calc.judgesGauge(80, true));
    }

    // ---------------------------------------------------------------- temperature

    @Test
    public void temperatureAverageIsTimeWeighted() {
        // 20 °C for 3 h then 40 °C for 1 h: 25 °C, not the 30 °C a plain mean of two samples gives.
        long[] ts = {0, 3 * HOUR};
        int[] deci = {200, 400};
        double[] r = Calc.tempStats(ts, deci, 2, 0, 4 * HOUR, 4 * HOUR);
        assertEquals(20, r[0], 1e-9);
        assertEquals(25, r[1], 1e-9);
        assertEquals(40, r[2], 1e-9);
    }

    @Test
    public void temperatureGapIsNotHeld() {
        // A reading 5 h before the next one only holds for the 90 min gap limit.
        long[] ts = {0, 5 * HOUR};
        int[] deci = {300, 300};
        double[] r = Calc.tempStats(ts, deci, 2, 0, 5 * HOUR + 30 * MIN, 90 * MIN);
        assertEquals(30, r[1], 1e-9);
        assertTrue(Calc.tempStats(new long[0], new int[0], 0, 0, HOUR, 90 * MIN) == null);
    }

    // ---------------------------------------------------------------- health confidence & wear tests

    @Test
    public void tiedCapacitiesStillRejectExtremeOutlier() {
        Calc.Health h = Calc.health(new double[]{4000, 4000, 4000, 4000, 5200},
                new double[]{60, 60, 60, 60, 60}, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(1, h.outliers);
        assertEquals(4, h.sessions);
        assertEquals(4000, h.capacityMah, 1e-9);
    }

    @Test
    public void differentSensorCrossCheckNeverShrinksDisagreement() {
        double[] caps = {4000, 4000, 4000, 4000, 4000, 4000};
        double[] w = {60, 60, 60, 60, 60, 60};
        // Charge vs fuel-gauge (different sensor): 10% apart must NOT be shrunk by 80/2000.
        Calc.Health h = Calc.health(caps, w, 4000, 2.0, 3600, 0.005, 2000, 80, false);
        assertTrue("methodBias should stay ~0.10, was " + h.methodBias, h.methodBias > 0.09);
        assertTrue("confidence should be low when sensors disagree by 10%, was " + h.confidencePct,
                h.confidencePct < 30);
    }

    @Test
    public void applySecondCrossCheckWidensWhenGaugeDisagrees() {
        double[] caps = {4000, 4000, 4000, 4000, 4000, 4000};
        double[] w = {60, 60, 60, 60, 60, 60};
        Calc.Health h = Calc.health(caps, w, 4000, 2.0, 4000, 0.005, 2000, 400, true);
        double before = h.confidencePct;
        Calc.applySecondCrossCheck(h, 3600, 0.005, 4000, 2.0);
        assertTrue(h.confidencePct < before - 50);
    }

    @Test
    public void offsetModelRejectsSlowChargerAndHugeOffset() {
        double[] caps = {4000, 4000, 4000, 4000};
        double[] w = {60, 60, 60, 60};
        // Slow USB charger (chargeMa 500 < 2 * dischargeMa 400): must not overshoot capacity above 4000.
        Calc.Health slow = Calc.health(caps, w, 4000, 2.0, 3600, 0.005, 500, 400, true);
        assertEquals(4000, slow.capacityMah, 1e-9);
        assertTrue(slow.methodBias > 0.09);
        // Huge 20% gap at 300 mA implies ~70 mA offset (> 50 mA cap): clamped and treated as methodBias.
        Calc.Health huge = Calc.health(caps, w, 4000, 2.0, 3200, 0.005, 2000, 300, true);
        assertEquals(4000, huge.capacityMah, 1e-9);
        assertTrue(Math.abs(huge.offsetMa) <= Calc.MAX_OFFSET_MA + 1e-9);
        assertTrue(huge.methodBias > 0.19);
    }

    @Test
    public void robustTrendRejectsOutlierAndSmallDfTempFit() {
        // 4 points with temperature has df = 1: even a 4.5-SE slope must NOT count as precise wear.
        double[] x4 = {0, 12 * DAY, 24 * DAY, 36 * DAY};
        double[] t4 = {25, 30, 26, 31};
        double[] y4 = {96.0, 96.4, 95.3, 95.8};
        Calc.LineFit smallDf = Calc.LineFit.of(x4, y4, t4);
        assertFalse(smallDf != null && smallDf.precise());

        // 7 points with a single gross leverage outlier at the end: robust fit ignores the outlier.
        double[] x7 = {0, 10 * DAY, 20 * DAY, 30 * DAY, 40 * DAY, 50 * DAY, 60 * DAY};
        double[] y7 = {96.0, 95.5, 95.0, 94.5, 94.0, 93.5, 82.0};
        Calc.LineFit robust = Calc.LineFit.ofRobust(x7, y7, null);
        assertEquals(-0.05, robust.slopePerDay, 1e-6);
        assertEquals(6, robust.n);
    }

    @Test
    public void chargingTempAvgIsTimeWeighted() {
        // 30 °C for 5 min, then 40 °C sampled 10 times in 1 min: time-weighted mean is ~31.4 °C, not ~39 °C.
        long[] ts = {0, 5 * MIN, 5 * MIN + 6000, 5 * MIN + 12000, 5 * MIN + 18000, 6 * MIN};
        int[] deci = {300, 300, 400, 400, 400, 400};
        double avg = Calc.chargingTempAvg(ts, deci, ts.length, 10 * MIN);
        assertTrue("expected ~31.6, got " + avg, avg > 30.5 && avg < 32.5);
    }

    @Test
    public void chargeEtaAccountsForCvTaper() {
        // 50% -> 100% at 45 mAh/%: 30% CC + 20% CV × ((e^(20/15)-1)/(20/15)) ≈ 71.905% effective; at 3235.7 mA -> 1 h.
        double cvFactor = (Math.exp(20.0 / 15.0) - 1.0) / (20.0 / 15.0);
        double maForOneHour = (30.0 + 20.0 * cvFactor) * 45.0;
        assertEquals(HOUR, Calc.chargeEtaMs(50, maForOneHour, 45), 1000);
        assertEquals(-1, Calc.chargeEtaMs(100, 500, 45));
        assertEquals(-1, Calc.chargeEtaMs(50, 0, 45));
    }

    // ---------------------------------------------------------------- edge-case regression tests

    @Test
    public void tinyNonZeroMadFloorPreservesNormalSession() {
        // Quantized gauge with tiny non-zero MAD (1 mAh) must not drop a normal +1.5% charge, while still
        // rejecting a gross outlier.
        double[] caps = {4000, 4000, 4001, 4002, 4060};
        double[] w = {60, 60, 60, 60, 60};
        Calc.Health h = Calc.health(caps, w, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(0, h.outliers);
        assertEquals(5, h.sessions);

        double[] withOutlier = {4000, 4000, 4001, 4002, 4060, 4500};
        double[] w6 = {60, 60, 60, 60, 60, 60};
        Calc.Health ho = Calc.health(withOutlier, w6, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(1, ho.outliers);
        assertEquals(5, ho.sessions);
    }

    @Test
    public void slowChargerSameDirOffsetBudgetsShift() {
        double[] caps = {4000, 4000, 4000, 4000, 4000};
        double[] w = {60, 60, 60, 60, 60};
        // Slow USB (600 mA vs 400 mA discharge, ratio 1.5 < 2.0) with 2% crossDiff: partial same-dir
        // cancellation amplifies true charge shift by discharge/(charge-discharge) = 2x, so methodShift must
        // reflect that rather than staying 0.
        Calc.Health slow = Calc.health(caps, w, 4000, 2.0, 3920, 0.004, 600, 400, true);
        assertEquals(4000, slow.capacityMah, 1e-9);
        assertTrue("expected methodShift > 0.02, was " + slow.methodShift, slow.methodShift > 0.02);
        assertTrue("slow charger confidence should drop cautiously, was " + slow.confidencePct,
                slow.confidencePct < 55);
    }

    @Test
    public void independentSensorDisagreementSetsShift() {
        double[] caps = {4000, 4000, 4000, 4000, 4000, 4000};
        double[] w = {60, 60, 60, 60, 60, 60};
        // Gauge-only (crossFromSameSensor = false) with 8% disagreement: both methodBias and methodShift carry
        // the excess so confidence drops substantially below Gaussian-only (~22%).
        Calc.Health gaugeOnly = Calc.health(caps, w, 4000, 2.0, 3680, 0.005, 2000, 200, false);
        assertTrue("methodShift should be ~0.08, was " + gaugeOnly.methodShift, gaugeOnly.methodShift > 0.075);
        assertTrue("confidence should be < 15% on 8% independent disagreement, was " + gaugeOnly.confidencePct,
                gaugeOnly.confidencePct < 15);

        // Dual cross-check: agreeing current sensor + 8% disagreeing fuel gauge via applySecondCrossCheck.
        Calc.Health dual = Calc.health(caps, w, 4000, 2.0, 4000, 0.005, 2000, 200, true);
        Calc.applySecondCrossCheck(dual, 3680, 0.005, 4000, 2.0);
        assertTrue("second cross-check methodShift should be ~0.08, was " + dual.methodShift,
                dual.methodShift > 0.075);
        assertTrue("second cross-check confidence should be < 15%, was " + dual.confidencePct,
                dual.confidencePct < 15);
    }

    @Test
    public void shrunkMeasuredDischargeDoesNotUnderstateOffsetShift() {
        double[] caps = {4100, 4100, 4100, 4100, 4100, 4100};
        double[] w = {60, 60, 60, 60, 60, 60};
        // Large positive signed offset shrinks measured dischargeMa from 100 mA to 60 mA (d = +0.415).
        // Unshrunk effDisMa widens methodShift above the raw dischargeMa/(chargeMa±dischargeMa) value (~0.015).
        Calc.Health h = Calc.health(caps, w, 4000, 2.0, 2400, 0.005, 1640, 60, true);
        assertTrue("methodShift should reflect unshrunk discharge current (> 0.02), was " + h.methodShift,
                h.methodShift > 0.02);
        assertTrue("confidence should drop below 55%, was " + h.confidencePct, h.confidencePct < 55);
    }

    @Test
    public void chargeEtaIsSmoothAcross80Percent() {
        long at79 = Calc.chargeEtaMs(79, 2000, 45);
        long at80 = Calc.chargeEtaMs(80, 2000, 45);
        long at90 = Calc.chargeEtaMs(90, 1000, 45);
        long at99 = Calc.chargeEtaMs(99, 500, 45);
        // 79% -> 80% drops by only ~1% CC (~2.3%), never a -24% discontinuity cliff.
        double dropFrac = (at79 - at80) / (double) at79;
        assertTrue("79->80 drop should be ~2.3%, was " + dropFrac, dropFrac > 0.01 && dropFrac < 0.04);
        assertTrue(at80 > 0 && at90 > 0 && at99 > 0);
        // At 99%, cvFactor is close to 1.0 (~1.034x): 1% * 45 mAh / 500 mA ≈ 324 s -> ~335 s.
        assertEquals(Math.round(45.0 * ((Math.exp(1.0 / 15.0) - 1.0) / (1.0 / 15.0)) / 500.0 * HOUR), at99, 500);
    }

    @Test
    public void chargingTempAvgSkipsPauseGaps() {
        // 30 °C for 5 min, then a 25-min pause gap (> 10-min maxHoldMs), then 40 °C for 5 min:
        // skipping the gap gives an exact 35.0 °C average rather than weighting the pause transition.
        long[] ts = {0, 5 * MIN, 30 * MIN, 35 * MIN};
        int[] deci = {300, 300, 400, 400};
        assertEquals(35.0, Calc.chargingTempAvg(ts, deci, 4, 10 * MIN), 1e-9);

        // Asymmetric: 30 °C for 2 min, 25-min pause, 30 °C -> 40 °C jump across pause, 40 °C for 8 min -> 38.0 °C.
        long[] ts2 = {0, 2 * MIN, 27 * MIN, 35 * MIN};
        int[] deci2 = {300, 300, 400, 400};
        assertEquals(38.0, Calc.chargingTempAvg(ts2, deci2, 4, 10 * MIN), 1e-9);
    }

    @Test
    public void wattsConvertsMilliampsAndMillivoltsToWatts() {
        assertEquals(-0.72333, Calc.watts(-171.0, 4230), 1e-5);
        assertEquals(26.70122, Calc.watts(6041.0, 4420), 1e-5);
        assertTrue(Double.isNaN(Calc.watts(Double.NaN, 4200)));
        assertTrue(Double.isNaN(Calc.watts(500.0, 0)));
    }

    @Test
    public void secondCrossCheckWidensCrossExcess() {
        Calc.Health h = Calc.health(new double[]{4500, 4500, 4500, 4500},
                new double[]{60, 60, 60, 60}, 4500, 2.0, 4500, 0.01, 2000, 300);
        assertEquals(0.0, h.crossExcess, 1e-9);
        // Second independent sensor (e.g. trusted fuel gauge) disagrees sharply (3900 vs 4500 mAh).
        Calc.applySecondCrossCheck(h, 3900, 0.01, 4500, 2.0);
        assertTrue("crossExcess should reflect second sensor disagreement, was " + h.crossExcess,
                h.crossExcess > 0.10);
        assertEquals(h.methodBias, h.crossExcess, 1e-9);
    }

    @Test
    public void threeSampleEarlyOutlierGuardRejectsLoneGlitchAndKeepsNormalScatter() {
        // Two agreeing sessions (4200, 4220) + one rogue 5400 mAh glitch -> rejects the glitch
        Calc.Health guarded = Calc.health(new double[]{4200, 4220, 5400}, new double[]{60, 60, 60},
                4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(1, guarded.outliers);
        assertEquals(2, guarded.sessions);
        assertEquals(4210.0, guarded.capacityMah, 1e-6);

        // Normal 3-session scatter (±3%) must NOT drop any session
        Calc.Health normal = Calc.health(new double[]{4100, 4200, 4320}, new double[]{60, 60, 60},
                4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(0, normal.outliers);
        assertEquals(3, normal.sessions);
    }

    @Test
    public void dualCellPlausibilityAllowsHalfPackCapacities() {
        assertFalse(Calc.plausible(1300, 5400, false)); // 24% rejected for 1S
        assertTrue(Calc.plausible(1300, 5400, true));   // 24% (48% real health on 2S) allowed before ×2 scaling
    }

    @Test
    public void learnedChargeEtaUsesBucketsAndScalesWithChargerSpeed() {
        long[] bMs = new long[Calc.CHARGE_ETA_BUCKETS];
        double[] bMa = new double[Calc.CHARGE_ETA_BUCKETS];
        // Learned 60W curve: 3 min per 5% up to 80% (3000 mA), 6 min per 5% from 80..95%, 12 min for 95..100%
        for (int b = 0; b < 16; b++) {
            bMs[b] = 3 * MIN;
            bMa[b] = 3000;
        }
        for (int b = 16; b < 19; b++) {
            bMs[b] = 6 * MIN;
            bMa[b] = 1500;
        }
        bMs[19] = 12 * MIN;
        bMa[19] = 600;

        // At 75% on same 3000 mA charger: 3 + 6 + 6 + 6 + 12 = 33 min
        assertEquals(33 * MIN, Calc.learnedChargeEtaMs(75, 3000, 45, bMs, bMa), 1000);
        // On a half-speed 1500 mA charger at 75%: scales ×2 -> 66 min
        assertEquals(66 * MIN, Calc.learnedChargeEtaMs(75, 1500, 45, bMs, bMa), 1000);
        // Empty buckets fall back seamlessly to analytical CV formula
        assertEquals(Calc.chargeEtaMs(75, 3000, 45),
                Calc.learnedChargeEtaMs(75, 3000, 45, new long[Calc.CHARGE_ETA_BUCKETS], new double[Calc.CHARGE_ETA_BUCKETS]));
    }

    @Test
    public void wearCyclesReflectHighSocStressAndSiliconCarbonKnee() {
        // Exact normalisation: a full 0% -> 100% nominal-temp charge is 1.00 wear cycle for both chemistries.
        assertEquals(1.0, Calc.wearCycles(0, 100, false), 1e-9);
        assertEquals(1.0, Calc.wearCycles(0, 100, true), 1e-9);
        assertEquals(0.0, Calc.wearCycles(80, 80, false), 1e-9);
        assertEquals(0.0, Calc.wearCycles(80, 50, false), 1e-9);

        // Stopping at 80% avoids ~80% of cyclic wear; charging 80% -> 100% carries >0.80 cycles (and even more on Si-C).
        double liIonTo80 = Calc.wearCycles(0, 80, false);
        double liIonTop = Calc.wearCycles(80, 100, false);
        double siCTop = Calc.wearCycles(80, 100, true);
        assertTrue("expected Li-ion 0->80 wear in [0.15, 0.25], was " + liIonTo80,
                liIonTo80 >= 0.15 && liIonTo80 <= 0.25);
        assertTrue("expected Li-ion 80->100 wear > 0.75, was " + liIonTop, liIonTop > 0.75);
        assertEquals(1.0, liIonTo80 + liIonTop, 1e-9);
        assertTrue("expected Si-C 80->100 wear > Li-ion wear", siCTop > liIonTop);

        // Strictly monotonic across every 1% step for both chemistries
        for (int p = 1; p <= 100; p++) {
            assertTrue("Li-ion monotonic at " + p, Calc.cumulativeWear(p, false) > Calc.cumulativeWear(p - 1, false));
            assertTrue("Si-C monotonic at " + p, Calc.cumulativeWear(p, true) > Calc.cumulativeWear(p - 1, true));
        }
    }

    @Test
    public void thermalWearMultiplierPenalizesHeatAndCold() {
        assertEquals(1.0, Calc.thermalWearMultiplier(Double.NaN), 1e-9);
        assertEquals(1.0, Calc.thermalWearMultiplier(10.0), 1e-9);
        assertEquals(1.0, Calc.thermalWearMultiplier(25.0), 1e-9);
        assertEquals(1.0, Calc.thermalWearMultiplier(32.0), 1e-9);
        // +15 °C above 32 °C doubles wear; extreme heat caps at 3.0×
        assertEquals(2.0, Calc.thermalWearMultiplier(47.0), 1e-9);
        assertEquals(3.0, Calc.thermalWearMultiplier(70.0), 1e-9);
        // Cold charging below 10 °C penalises lithium plating and caps at 2.5×
        assertEquals(1.8, Calc.thermalWearMultiplier(0.0), 1e-9);
        assertEquals(2.5, Calc.thermalWearMultiplier(-25.0), 1e-9);
        // Hot 0% -> 100% charge at 47 °C counts as 2.0 equivalent wear cycles
        assertEquals(2.0, Calc.wearCycles(0, 100, false, 47.0), 1e-9);
    }

    @Test
    public void standbySplitComputesAwakeAndCapsDeepSleepRate() {
        // 8 h screen-off: 7 h deep sleep, 1 h awake at 120 mA (120 mAh), total standby 25 mA (200 mAh)
        // Residual deep-sleep mAh = 80 mAh over 7 h = 11.4286 mA
        double[] normal = Calc.standbySplit(8 * HOUR, 7 * HOUR, HOUR, 120.0, 25.0);
        assertEquals(120.0, normal[0], 1e-6);
        assertEquals(80.0 / 7.0, normal[1], 1e-6);

        // Noisy whole-% drop inflates totalOffMa (200 mA > 120 mA awake): deep-sleep rate is capped at awakeMa
        double[] capped = Calc.standbySplit(8 * HOUR, 7 * HOUR, HOUR, 120.0, 200.0);
        assertEquals(120.0, capped[0], 1e-6);
        assertEquals(120.0, capped[1], 1e-6);

        // Residual <= 0 clamps cleanly to 0 mA (never negative)
        double[] zero = Calc.standbySplit(8 * HOUR, 7 * HOUR, HOUR, 120.0, 10.0);
        assertEquals(120.0, zero[0], 1e-6);
        assertEquals(0.0, zero[1], 1e-6);

        // Too little awake measurement (< 5 min) or sleep (< 10 min) returns NaN
        double[] shortAwake = Calc.standbySplit(8 * HOUR, 7 * HOUR, 4 * MIN, 10.0, 25.0);
        assertTrue(Double.isNaN(shortAwake[0]));
        assertTrue(Double.isNaN(shortAwake[1]));
        double[] shortSleep = Calc.standbySplit(HOUR, 5 * MIN, 50 * MIN, 100.0, 110.0);
        assertEquals(120.0, shortSleep[0], 1e-6);
        assertTrue(Double.isNaN(shortSleep[1]));
    }

    @Test
    public void healthGradeClassifiesThresholdsAndGuardsUnscaledDualCell() {
        assertEquals(Calc.HEALTH_GRADE_UNKNOWN, Calc.healthGrade(Double.NaN, false, 1));
        assertEquals(Calc.HEALTH_GRADE_UNKNOWN, Calc.healthGrade(Double.POSITIVE_INFINITY, false, 1));
        assertEquals(Calc.HEALTH_GRADE_GOOD, Calc.healthGrade(95.0, false, 1));
        assertEquals(Calc.HEALTH_GRADE_GOOD, Calc.healthGrade(85.0, false, 1));
        assertEquals(Calc.HEALTH_GRADE_FAIR, Calc.healthGrade(84.9, false, 1));
        assertEquals(Calc.HEALTH_GRADE_FAIR, Calc.healthGrade(80.1, false, 1));
        assertEquals(Calc.HEALTH_GRADE_DEGRADED, Calc.healthGrade(80.0, false, 1));
        assertEquals(Calc.HEALTH_GRADE_DEGRADED, Calc.healthGrade(72.5, false, 1));
        assertTrue(Calc.isHealthDegraded(80.0, false, 1));
        assertTrue(Calc.isHealthDegraded(60.0, false, 1));
        assertFalse(Calc.isHealthDegraded(80.1, false, 1));
        assertFalse(Calc.isHealthDegraded(Double.NaN, false, 1));

        // Unscaled 2S dual-cell packs reading ~48% must NOT trigger the degraded battery warning.
        assertEquals(Calc.HEALTH_GRADE_UNSCALED_2S, Calc.healthGrade(48.0, true, 1));
        assertFalse(Calc.isHealthDegraded(48.0, true, 1));
        // Once scaled (cellScale=2), genuine <=80% wear DOES trigger the degraded battery warning.
        assertEquals(Calc.HEALTH_GRADE_DEGRADED, Calc.healthGrade(78.0, true, 2));
        assertTrue(Calc.isHealthDegraded(78.0, true, 2));
    }

    @Test
    public void chargePhaseDetectsCcCvThermalBypassAndFull() {
        assertEquals(Calc.CHARGE_PHASE_NONE,
                Calc.chargePhase(false, false, false, 50, -400, 0, true, 32.0));
        assertEquals(Calc.CHARGE_PHASE_FULL,
                Calc.chargePhase(true, true, false, 100, 30, 3000, true, 30.0));
        assertEquals(Calc.CHARGE_PHASE_BYPASS,
                Calc.chargePhase(true, false, true, 80, 5, 3000, true, 30.0));
        // Peak CC charging at 50% and 35°C
        assertEquals(Calc.CHARGE_PHASE_FAST_CC,
                Calc.chargePhase(true, false, false, 50, 3200, 3400, true, 35.0));
        // Thermal throttling at >=42°C OR >=40°C with significant current drop
        assertEquals(Calc.CHARGE_PHASE_THERMAL,
                Calc.chargePhase(true, false, false, 50, 3000, 3400, true, 42.5));
        assertEquals(Calc.CHARGE_PHASE_THERMAL,
                Calc.chargePhase(true, false, false, 50, 1500, 3400, true, 40.5));
        // CV Taper above 80% (or >=75% with <65% of peak current)
        assertEquals(Calc.CHARGE_PHASE_CV_TAPER,
                Calc.chargePhase(true, false, false, 85, 1600, 3400, true, 34.0));
        assertEquals(Calc.CHARGE_PHASE_CV_TAPER,
                Calc.chargePhase(true, false, false, 76, 1800, 3400, true, 34.0));
    }

    @Test
    public void chargeLimitWearSavingsAndManualExclusion() {
        assertEquals(0, Calc.chargeLimitWearSavingsPct(0, false));
        assertEquals(0, Calc.chargeLimitWearSavingsPct(100, false));
        int save80 = Calc.chargeLimitWearSavingsPct(80, false);
        assertTrue("expected ~81% wear savings at 80%, was " + save80, save80 >= 75 && save80 <= 85);
        int save90 = Calc.chargeLimitWearSavingsPct(90, false);
        assertTrue("expected lower savings at 90% than 80%", save90 > 20 && save90 < save80);

        Db.Charge ch = new Db.Charge();
        ch.startLevel = 20;
        ch.endLevel = 80;
        ch.capacity = 4200;
        ch.excluded = false;
        assertTrue(Stats.countsForHealth(ch, 50));
        assertTrue(Stats.countsForHealthPartial(ch, 50));
        ch.excluded = true;
        assertFalse(Stats.countsForHealth(ch, 50));
        assertFalse(Stats.countsForHealthPartial(ch, 50));
    }

    @Test
    public void screenTimeAccuracyComputesSpotOnFairOffPaceAndGates() {
        long fullSot = 478 * MIN; // 7h 58m

        // Spot-on: 56% active used -> est = 267.68m (~4h 28m), actual = 252m (4h 12m) -> ~94.1%
        Calc.ScreenTimeAccuracy spot = Calc.screenTimeAccuracy(252 * MIN, 680 * MIN, 56.0, 12.0, 0.0, fullSot);
        assertTrue(spot.ready);
        assertEquals(252 * MIN, spot.actualOnMs);
        assertEquals(680 * MIN, spot.offMs);
        assertEquals(56.0, spot.activePctUsed, 1e-9);
        assertEquals(12.0, spot.standbyPctUsed, 1e-9);
        assertEquals(Math.round(fullSot * 0.56), spot.estForUsedMs);
        assertEquals(94.14, spot.accuracyPct, 0.1);
        assertEquals(Calc.ACCURACY_GRADE_GOOD, spot.grade);
        assertTrue(spot.diffMs < 0);
        assertTrue(spot.signedRelDiff < 0);

        // Standby drain must not alter active screen-on accuracy at all
        Calc.ScreenTimeAccuracy highStandby = Calc.screenTimeAccuracy(252 * MIN, 1440 * MIN, 56.0, 35.0, 0.0, fullSot);
        assertEquals(spot.accuracyPct, highStandby.accuracyPct, 1e-9);
        assertEquals(spot.estForUsedMs, highStandby.estForUsedMs);

        // Exact match -> 100% Spot-on
        Calc.ScreenTimeAccuracy exact = Calc.screenTimeAccuracy(240 * MIN, 60 * MIN, 50.0, 4.0, 0.0, 480 * MIN);
        assertTrue(exact.ready);
        assertEquals(100.0, exact.accuracyPct, 1e-9);
        assertEquals(0L, exact.diffMs);
        assertEquals(Calc.ACCURACY_GRADE_GOOD, exact.grade);

        // Heavy use (gaming): 48% of 458m = 219.84m est, actual 167m -> ~75.96% Fair
        Calc.ScreenTimeAccuracy heavy = Calc.screenTimeAccuracy(167 * MIN, 420 * MIN, 48.0, 8.0, 0.0, 458 * MIN);
        assertTrue(heavy.ready);
        assertEquals(75.96, heavy.accuracyPct, 0.1);
        assertEquals(Calc.ACCURACY_GRADE_FAIR, heavy.grade);

        // Light use (lasted 12% longer than estimated): 44% of 455m = 200.2m est, actual 224m -> ~88.1% Spot-on
        Calc.ScreenTimeAccuracy light = Calc.screenTimeAccuracy(224 * MIN, 740 * MIN, 44.0, 10.0, 0.0, 455 * MIN);
        assertTrue(light.ready);
        assertEquals(88.11, light.accuracyPct, 0.1);
        assertEquals(Calc.ACCURACY_GRADE_GOOD, light.grade);
        assertTrue(light.diffMs > 0);

        // Extreme light use (>2x estimated) clamps cleanly to 0% Off pace (never negative)
        Calc.ScreenTimeAccuracy extreme = Calc.screenTimeAccuracy(300 * MIN, 0L, 25.0, 0.0, 0.0, 480 * MIN);
        assertTrue(extreme.ready);
        assertEquals(0.0, extreme.accuracyPct, 1e-9);
        assertEquals(Calc.ACCURACY_GRADE_OFF, extreme.grade);

        // Collecting gates: < 15m OR < 5% displayed drop OR no Full SoT estimate
        Calc.ScreenTimeAccuracy tooShort = Calc.screenTimeAccuracy(14 * MIN, 20 * MIN, 6.0, 1.0, 0.0, fullSot);
        assertFalse(tooShort.ready);
        assertTrue(Double.isNaN(tooShort.accuracyPct));
        assertEquals(Calc.ACCURACY_GRADE_NONE, tooShort.grade);

        // Sub-1% progress must NEVER push 4% displayed drop across the 5% gate
        Calc.ScreenTimeAccuracy tooSmallPct = Calc.screenTimeAccuracy(30 * MIN, 20 * MIN, 4.0, 1.0, 0.9, fullSot);
        assertFalse(tooSmallPct.ready);
        assertEquals(4.0, tooSmallPct.activePctUsed, 1e-9);
        assertTrue(Double.isNaN(tooSmallPct.accuracyPct));

        // Once >= 5% displayed drop is reached, live sub-1% progress removes sawtooth and caps at 0.95%
        Calc.ScreenTimeAccuracy smooth = Calc.screenTimeAccuracy(27 * MIN, 10 * MIN, 5.0, 0.0, 0.625, 480 * MIN);
        assertTrue(smooth.ready);
        assertEquals(5.625, smooth.activePctUsed, 1e-9);
        assertEquals(100.0, smooth.accuracyPct, 1e-6);

        Calc.ScreenTimeAccuracy cappedSub = Calc.screenTimeAccuracy(60 * MIN, 0L, 10.0, 0.0, 4.5, 480 * MIN);
        assertTrue(cappedSub.ready);
        assertEquals(10.95, cappedSub.activePctUsed, 1e-9);

        // Missing Full SoT or NaN/negative inputs fail safely
        Calc.ScreenTimeAccuracy noEst = Calc.screenTimeAccuracy(40 * MIN, 10 * MIN, 10.0, 2.0, 0.0, -1L);
        assertFalse(noEst.ready);
        assertEquals(-1L, noEst.estForUsedMs);
        assertEquals(Calc.ACCURACY_GRADE_NONE, noEst.grade);

        Calc.ScreenTimeAccuracy sanitized = Calc.screenTimeAccuracy(-5L, -10L, Double.NaN, -3.0, Double.POSITIVE_INFINITY, 0L);
        assertFalse(sanitized.ready);
        assertEquals(0L, sanitized.actualOnMs);
        assertEquals(0L, sanitized.offMs);
        assertEquals(0.0, sanitized.activePctUsed, 1e-9);
        assertEquals(0.0, sanitized.standbyPctUsed, 1e-9);
    }

    @Test
    public void accuracyGradeBoundaries() {
        assertEquals(Calc.ACCURACY_GRADE_NONE, Calc.accuracyGrade(Double.NaN));
        assertEquals(Calc.ACCURACY_GRADE_GOOD, Calc.accuracyGrade(100.0));
        assertEquals(Calc.ACCURACY_GRADE_GOOD, Calc.accuracyGrade(85.0));
        assertEquals(Calc.ACCURACY_GRADE_FAIR, Calc.accuracyGrade(84.9));
        assertEquals(Calc.ACCURACY_GRADE_FAIR, Calc.accuracyGrade(70.0));
        assertEquals(Calc.ACCURACY_GRADE_OFF, Calc.accuracyGrade(69.9));
        assertEquals(Calc.ACCURACY_GRADE_OFF, Calc.accuracyGrade(0.0));
    }

    // ---------------------------------------------------------------- full-session health aggregation

    @Test
    public void weightedMedianFavorsLargerChargesAndResistsExtremes() {
        // 80%-gain charge at 4550 mAh dominates two tiny 15% charges at 4100 and 4200
        double wm = Calc.weightedMedian(new double[]{4100, 4200, 4550}, new double[]{15, 15, 80});
        assertEquals(4550.0, wm, 1e-9);
        // Equal weights pick exact median cleanly
        assertEquals(4500.0, Calc.weightedMedian(new double[]{4200, 4500, 4900}, new double[]{50, 50, 50}), 1e-9);
    }

    @Test
    public void isCounterSourcedFlagsUnverifiedOverwriteOnly() {
        // Pure integration (est == int) is NOT counter-sourced
        assertFalse(Calc.isCounterSourced(4550, 4550, 82, 819, 4550));
        // 50/50 blend between int=4400 and cc=4600 => est=4500 does not match cc=4600 within 0.1% -> NOT counter-sourced
        assertFalse(Calc.isCounterSourced(4500, 4400, 80, 920, 4600));
        // Overwrite with dead/zero integration (int == -1) rescues broken sensor -> NOT counter-sourced
        assertFalse(Calc.isCounterSourced(4600, -1, 80, 920, 4600));
        // Overwrite matching CC within 0.1% while non-zero integration disagreed by > 5% -> flagged!
        assertTrue(Calc.isCounterSourced(4600, 4100, 80, 920, 4600));
    }

    @Test
    public void isCounterLevelDerivedDetectsSyntheticConstantRatio() {
        double[] starts = {1000, 1500, 2000, 500, 1250, 1750};
        double[] ends = {4500, 5000, 4500, 4000, 4750, 4750};
        int[] deltas = {70, 70, 50, 70, 70, 60}; // every session yields exact 5000.0 mAh
        assertTrue(Calc.isCounterLevelDerived(starts, ends, deltas));

        // Real coulomb counter varies naturally by 1-4% across sessions
        double[] realEnds = {4220, 4610, 4250, 3690, 4480, 4410};
        assertFalse(Calc.isCounterLevelDerived(starts, realEnds, deltas));
    }

    @Test
    public void evaluateHealthSessionsPrefersCleanLatestFiveAndGradesConfidence() {
        java.util.List<Calc.HealthInput> list = new java.util.ArrayList<>();
        // 2 old messy partial/bypass sessions (end 85% or heavy bypass)
        for (int i = 0; i < 2; i++) {
            Calc.HealthInput dirty = new Calc.HealthInput();
            dirty.endWall = (i + 1) * 86_400_000L;
            dirty.startLevel = 30;
            dirty.endLevel = 82; // < 90% -> not clean
            dirty.durMs = 3_600_000L;
            dirty.bypassMs = 2_000_000L; // > 20% bypass -> not clean
            dirty.capacityMah = 3900;
            dirty.intCapacityMah = 3900;
            list.add(dirty);
        }
        // 6 clean full charges at ~4550 mAh (91% of 5000), oldest one lower (4300) should drop out of latest-5
        double[] cleanCaps = {4300, 4520, 4550, 4580, 4540, 4560};
        for (int i = 0; i < cleanCaps.length; i++) {
            Calc.HealthInput clean = new Calc.HealthInput();
            clean.endWall = (10 + i) * 86_400_000L;
            clean.startLevel = 18;
            clean.endLevel = 100;
            clean.durMs = 5_400_000L;
            clean.bypassMs = 0;
            clean.capacityMah = cleanCaps[i];
            clean.intCapacityMah = cleanCaps[i];
            list.add(clean);
        }
        // Plus one wild outlier at 2600 mAh (< 70% of median) and one bound-pinned at 5500 mAh (1.10x design)
        Calc.HealthInput outlier = new Calc.HealthInput();
        outlier.endWall = 20 * 86_400_000L;
        outlier.startLevel = 20;
        outlier.endLevel = 100;
        outlier.durMs = 5_400_000L;
        outlier.capacityMah = 2600;
        outlier.intCapacityMah = 2600;
        list.add(outlier);

        Calc.HealthInput pinned = new Calc.HealthInput();
        pinned.endWall = 21 * 86_400_000L;
        pinned.startLevel = 20;
        pinned.endLevel = 100;
        pinned.durMs = 5_400_000L;
        pinned.capacityMah = 5500;
        pinned.intCapacityMah = 5500;
        list.add(pinned);

        Calc.HealthSessionResult r = Calc.evaluateHealthSessions(list, 5000, 1, false);
        assertTrue(r.usedCleanOnly);
        assertEquals(5, r.sessionsUsed);
        assertEquals(1, r.outliersRejected);
        assertEquals(4550.0, r.capacityMah, 15.0);
        assertEquals(91.0, r.healthPct, 0.3);
        assertEquals(Calc.HEALTH_CONF_VERIFIED, r.confidenceTier);
        assertTrue(r.confidencePct >= 85.0);

        // Single partial session -> Approximate
        Calc.HealthSessionResult approx = Calc.evaluateHealthSessions(
                java.util.Collections.singletonList(list.get(2)), 5000, 1, true);
        assertEquals(Calc.HEALTH_CONF_APPROXIMATE, approx.confidenceTier);

        // Two strict sessions -> Calibrating
        Calc.HealthSessionResult cal = Calc.evaluateHealthSessions(list.subList(2, 4), 5000, 1, false);
        assertEquals(Calc.HEALTH_CONF_CALIBRATING, cal.confidenceTier);
    }

    @Test
    public void dualCellHalfScaleSessionsAreScaledWithoutFalsePinning() {
        java.util.List<Calc.HealthInput> list = new java.util.ArrayList<>();
        // 2S pack: 5400 mAh 1S-equivalent design, raw pack current yields ~2430 mAh (90% of 2700 mAh cell)
        for (int i = 0; i < 5; i++) {
            Calc.HealthInput in = new Calc.HealthInput();
            in.endWall = (i + 1) * 86_400_000L;
            in.startLevel = 15;
            in.endLevel = 100;
            in.durMs = 3_600_000L;
            in.capacityMah = 2430.0;
            in.intCapacityMah = 2430.0;
            list.add(in);
        }
        Calc.HealthSessionResult r = Calc.evaluateHealthSessions(list, 5400, 2, false);
        assertEquals(4860.0, r.capacityMah, 1.0);
        assertEquals(90.0, r.healthPct, 0.1);
        assertEquals(Calc.HEALTH_CONF_VERIFIED, r.confidenceTier);
    }

    @Test
    public void shouldPreferGaugeHealthHandlesFallbackAndCycleCountOverride() {
        GaugeTracker.Summary gt = new GaugeTracker.Summary();
        gt.levels = 10;
        gt.fullMah = 4400.0;
        gt.impliedOverDesign = 0.88;
        gt.coulombAccumulator = true;
        gt.healthEligible = true;

        // No sessions yet -> prefer real multi-level gauge
        assertTrue(Calc.shouldPreferGaugeHealth(Double.NaN, 0, gt, false, false, -1));
        // Synthetic SOC-derived CC -> NEVER prefer gauge
        assertFalse(Calc.shouldPreferGaugeHealth(Double.NaN, 0, gt, true, false, -1));
        // Normal agreeing sessions (89%) -> keep sessions
        assertFalse(Calc.shouldPreferGaugeHealth(89.0, 5, gt, false, true, 150));
        // Sessions above 100% design with verified coulomb accumulator -> prefer real gauge
        assertTrue(Calc.shouldPreferGaugeHealth(102.0, 3, gt, false, false, -1));
        // Hardware cycles = 150 => expected floor = 91%. Sessions severely under-reporting at 78% while gauge at 93%
        // sits cleanly inside [91%, 105%] -> cycle cross-check favors gauge.
        gt.impliedOverDesign = 0.93;
        assertTrue(Calc.shouldPreferGaugeHealth(78.0, 5, Calc.HEALTH_CONF_VERIFIED, gt, false, true, 150));
        // Conversely, established sessions at 94% inside [91%, 105%] while gauge drops to 82% -> cycle cross-check
        // vetoes gauge even if another trigger fired.
        gt.impliedOverDesign = 0.82;
        assertFalse(Calc.shouldPreferGaugeHealth(94.0, 5, Calc.HEALTH_CONF_VERIFIED, gt, false, true, 150));
    }
}
