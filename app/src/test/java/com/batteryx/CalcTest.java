package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class CalcTest {
    private static final long MIN = 60_000L;
    private static final long HOUR = 3_600_000L;
    private static final double DAY = 86_400_000.0;

    // ---------------------------------------------------------------- discharge capacity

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

    @Test
    public void timeLeftAt100IncludesWhatTheDisplayCannotShow() {
        // 10 %/h. A battery that takes 12% more after 100% shows lasts 11.2 h from full, and 10 h once 99% is next.
        assertEquals(Math.round(11.2 * HOUR), Calc.timeLeftMs(100, 12, 10));
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, 0, 10));
        assertEquals(Math.round(9.9 * HOUR), Calc.timeLeftMs(99, 12, 10)); // by then that part is gone
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, -3, 10));
        assertEquals(-1, Calc.timeLeftMs(50, 0, Double.NaN));
    }

    @Test
    public void onlyAlmostFullyMeasuredStretchesCount() {
        assertEquals(500, Calc.coveredMah(490 * 3600.0, 98 * MIN, 100 * MIN), 1e-9); // the missed 2% at the average
        assertTrue(Double.isNaN(Calc.coveredMah(490 * 3600.0, 97 * MIN, 100 * MIN)));
        assertTrue(Double.isNaN(Calc.coveredMah(0, 0, 0)));
    }

    // ---------------------------------------------------------------- step uncertainty

    @Test
    public void stepUncertaintyBound() {
        assertEquals(Math.sqrt(100 / 4.0) / 500, Calc.stepUncertainty(100, 500), 1e-15);
        assertTrue(Double.isNaN(Calc.stepUncertainty(0, 500)));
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

    // ---------------------------------------------------------------- wear & ETA regression tests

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
        // On a half-speed 1500 mA charger only 75-80% takes twice as long. Above that the battery takes 1500 mA or
        // less from any charger: 6 + 6 + 6 + 6 + 12 = 36 min, not 66.
        assertEquals(36 * MIN, Calc.learnedChargeEtaMs(75, 1500, 45, bMs, bMa), 1000);
        // On a 750 mA one the parts that usually run faster are stretched to it: 12 + 3 x 12 + 12 (600 mA) = 60 min.
        assertEquals(60 * MIN, Calc.learnedChargeEtaMs(75, 750, 45, bMs, bMa), 1000);
        // Twice as fast a charger halves the full-current part only: 1.5 + 18 + 12 = 31.5 min.
        assertEquals(Math.round(31.5 * MIN), Calc.learnedChargeEtaMs(75, 6000, 45, bMs, bMa), 1000);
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
        // 0 -> 80% wears 0.19 as much as 0 -> 100% but holds 0.8 of the energy: 1 - 0.19 / 0.8.
        assertEquals(76, save80);
        int save90 = Calc.chargeLimitWearSavingsPct(90, false);
        assertTrue("expected lower savings at 90% than 80%", save90 > 20 && save90 < save80);

        Db.Charge ch = new Db.Charge();
        ch.startLevel = 20;
        ch.endLevel = 80;
        ch.capacity = 4200;
        ch.measuredPct = 58;
        ch.excluded = false;
        assertTrue(Stats.countsForHealth(ch, 50));
        assertTrue(Stats.countsForHealthPartial(ch, 50));
        ch.excluded = true;
        assertFalse(Stats.countsForHealth(ch, 50));
        assertFalse(Stats.countsForHealthPartial(ch, 50));
        ch.excluded = false;
        ch.measuredPct = 20; // most of the charge went unmeasured
        assertFalse(Stats.countsForHealth(ch, 50));
    }

    @Test
    public void rollingScreenTimeAccuracyScoresOutOfSampleWithoutCancellation() {
        double perPctMah = 50.0; // 5000 mAh pack
        int w = 7;
        int n = 2 * w; // 14 calendar days: 0..6 prior history, 7..13 active 7d window

        // 1. Steady 10%/h usage (500 mA -> 10h full SoT): 50% active = 5h every day -> 100% Spot-on
        long[] steadyMs = new long[n];
        double[] steadyMah = new double[n];
        long[] steadyDur = new long[n];
        double[] steadyPct = new double[n];
        for (int i = 0; i < n; i++) {
            steadyMs[i] = 5 * HOUR;
            steadyMah[i] = 2500.0;
            steadyDur[i] = 5 * HOUR;
            steadyPct[i] = 50.0;
        }
        Calc.ScreenTimeAccuracy steady = Calc.rollingScreenTimeAccuracy(
                w, steadyMs, steadyMah, steadyDur, steadyPct, 0.0, true, false, perPctMah);
        assertTrue(steady.ready);
        assertEquals(7, steady.windowDays);
        assertEquals(7, steady.scoredDays);
        assertEquals(35 * HOUR, steady.actualOnMs);
        assertEquals(35 * HOUR, steady.estForUsedMs);
        assertEquals(350.0, steady.activePctUsed, 1e-9);
        assertEquals(0L, steady.diffMs);
        assertEquals(100.0, steady.accuracyPct, 1e-6);
        assertEquals(Calc.ACCURACY_GRADE_GOOD, steady.grade);

        // 2. Non-circularity in % drop mode: prior days 10%/h (10h full), today drops 50% in 2.5h (20%/h -> 50% acc)
        long[] pctMs = new long[n];
        double[] pctMah = new double[n];
        long[] pctDur = new long[n];
        double[] pctDrop = new double[n];
        pctDur[n - 2] = 5 * HOUR;
        pctDrop[n - 2] = 50.0; // yesterday: 10h full SoT
        pctDur[n - 1] = 150 * MIN; // today: 2.5h for 50% -> est 5h -> exact 50% accuracy (never circular 100%)
        pctDrop[n - 1] = 50.0;
        Calc.ScreenTimeAccuracy pctMode = Calc.rollingScreenTimeAccuracy(
                w, pctMs, pctMah, pctDur, pctDrop, 0.0, false, true, perPctMah);
        assertTrue(pctMode.ready);
        assertEquals(1, pctMode.scoredDays);
        assertEquals(150 * MIN, pctMode.actualOnMs);
        assertEquals(300 * MIN, pctMode.estForUsedMs);
        assertEquals(50.0, pctMode.accuracyPct, 1e-6);
        assertEquals(Calc.ACCURACY_GRADE_OFF, pctMode.grade);

        // 3. No error cancellation across days: prior 3 days at 10%/h (10h full); day A is +30% longer, day B is -30% shorter
        // Window totals cancel (actual == est), yet day-by-day weighted accuracy must reflect real ~70% error!
        long[] canMs = new long[6];
        double[] canMah = new double[6];
        long[] canDur = new long[6];
        double[] canPct = new double[6];
        // Days 0..2: steady 10%/h (10h full SoT) -> baseline for day 3
        for (int i = 0; i < 3; i++) {
            canMs[i] = 5 * HOUR;
            canMah[i] = 2500.0;
            canDur[i] = 5 * HOUR;
            canPct[i] = 50.0;
        }
        // Day 3 (scored against 0..2 = 10h full): 50% took 6.5h (+30% -> 70% acc)
        canDur[3] = 390 * MIN;
        canPct[3] = 50.0;
        // Day 4 (scored against 1..3 = 100%+50%=150% over 16.5h -> 11h full): 50% took 3.5h (~36% short -> ~63.6% acc)
        canDur[4] = 210 * MIN;
        canPct[4] = 50.0;
        // Day 5: idle (<5% drop -> skipped)
        canDur[5] = 5 * MIN;
        canPct[5] = 1.0;
        Calc.ScreenTimeAccuracy noCancel = Calc.rollingScreenTimeAccuracy(
                3, canMs, canMah, canDur, canPct, 0.0, false, true, perPctMah);
        assertTrue(noCancel.ready);
        assertEquals(2, noCancel.scoredDays);
        assertEquals(600 * MIN, noCancel.actualOnMs);
        assertTrue("Errors on opposite days must not cancel to ~100%", noCancel.accuracyPct < 75.0);
        assertEquals(Calc.ACCURACY_GRADE_OFF, noCancel.grade);

        // 4. Day 1 (only today has data, zero prior days) -> collecting, never circular
        long[] day1Ms = new long[n];
        double[] day1Mah = new double[n];
        long[] day1Dur = new long[n];
        double[] day1Pct = new double[n];
        day1Ms[n - 1] = 4 * HOUR;
        day1Mah[n - 1] = 2000.0;
        day1Dur[n - 1] = 4 * HOUR;
        day1Pct[n - 1] = 40.0;
        Calc.ScreenTimeAccuracy day1 = Calc.rollingScreenTimeAccuracy(
                w, day1Ms, day1Mah, day1Dur, day1Pct, 0.0, true, false, perPctMah);
        assertFalse(day1.ready);
        assertEquals(0, day1.scoredDays);
        assertTrue(Double.isNaN(day1.accuracyPct));
        assertEquals(Calc.ACCURACY_GRADE_NONE, day1.grade);

        // 5. Sub-1% live progress must NEVER push 4% displayed drop across the 5% gate, and caps at 0.95% once >= 5%
        long[] gateMs = new long[4];
        double[] gateMah = new double[4];
        long[] gateDur = new long[4];
        double[] gatePct = new double[4];
        // Day 0 is outside the 2-day prior window for day 3 (day 3 uses days [1..2])
        gateMs[0] = 5 * HOUR;
        gateMah[0] = 5000.0; // would distort rate if erroneously included
        gateDur[0] = 5 * HOUR;
        gatePct[0] = 50.0;
        gateMs[1] = 5 * HOUR;
        gateMah[1] = 2500.0;
        gateDur[1] = 5 * HOUR;
        gatePct[1] = 50.0; // prior baseline for day 3 = 10h full SoT
        gateDur[3] = 30 * MIN;
        gatePct[3] = 4.0; // < 5% displayed
        Calc.ScreenTimeAccuracy belowGate = Calc.rollingScreenTimeAccuracy(
                2, gateMs, gateMah, gateDur, gatePct, 0.9, true, false, perPctMah);
        assertFalse(belowGate.ready);

        gateDur[3] = 14 * MIN; // < 15m duration
        gatePct[3] = 6.0;
        Calc.ScreenTimeAccuracy tooShort = Calc.rollingScreenTimeAccuracy(
                2, gateMs, gateMah, gateDur, gatePct, 0.0, true, false, perPctMah);
        assertFalse(tooShort.ready);

        // Once today >= 15m and >= 5% displayed, liveSubPct adds smoothly and caps at 0.95%
        gateDur[3] = 60 * MIN;
        gatePct[3] = 10.0;
        Calc.ScreenTimeAccuracy cappedSub = Calc.rollingScreenTimeAccuracy(
                2, gateMs, gateMah, gateDur, gatePct, 4.5, true, false, perPctMah);
        assertTrue(cappedSub.ready);
        assertEquals(1, cappedSub.scoredDays);
        assertEquals(10.95, cappedSub.activePctUsed, 1e-9);
        // Verify day 0 did NOT leak into day 3's prior window: est for 10.95% of 10h = 65.7m
        assertEquals(Math.round(10 * HOUR * 0.1095), cappedSub.estForUsedMs);

        // 6. Null, short, NaN, and negative inputs fail safely
        assertFalse(Calc.rollingScreenTimeAccuracy(7, null, null, null, null, 0.0, true, false, perPctMah).ready);
        assertFalse(Calc.rollingScreenTimeAccuracy(7, new long[]{HOUR}, new double[]{500},
                new long[]{HOUR}, new double[]{10}, 0.0, true, false, perPctMah).ready);
        Calc.ScreenTimeAccuracy nanSafe = Calc.rollingScreenTimeAccuracy(
                2, new long[]{-5, -5}, new double[]{Double.NaN, Double.POSITIVE_INFINITY},
                new long[]{-10, 60 * MIN}, new double[]{Double.NaN, Double.NaN},
                Double.POSITIVE_INFINITY, true, false, perPctMah);
        assertFalse(nanSafe.ready);
        assertEquals(Calc.ACCURACY_GRADE_NONE, nanSafe.grade);
    }

    @Test
    public void resolvePerPctUsesStableCapacityHierarchyAndConsistentFullSot() {
        // 1. Charge-measured health (displayCapacityMah) wins and produces exact Full SoT = fullHealthMah / drainMa.
        // 4200 mAh display + 10% reserve = 4620 mAh full; at 462 mA drain -> exact 10.0 h Full SoT.
        double[] h1 = Stats.resolvePerPct(4200, Snapshot.HEALTH_SRC_CHARGES, 4620, true, 0.10,
                true, true, 4800, 5000, 1);
        assertEquals(42.0, h1[0], 1e-9);
        assertEquals(Stats.SOURCE_HEALTH, (int) h1[1]);
        Calc.Sot sot1 = Calc.sot(HOUR, 462, HOUR, 10, true, Settings.METHOD_MAH, h1[0], 100);
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, 10.0, sot1.pctPerHour));

        // 2. 2S dual-cell scales perPctMah into current-sensor space so half-scale drainMa still gives exact 10.0 h.
        double[] h2s = Stats.resolvePerPct(4200, Snapshot.HEALTH_SRC_CHARGES, 4620, true, 0.10,
                false, false, -1, 5000, 2);
        assertEquals(21.0, h2s[0], 1e-9);
        Calc.Sot sot2s = Calc.sot(HOUR, 231, HOUR, 10, true, Settings.METHOD_MAH, h2s[0], 100);
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, 10.0, sot2s.pctPerHour));

        // 3. OS State of Health before any recorded charge divides out learned reserve so Full SoT = osCap / drainMa.
        double[] os = Stats.resolvePerPct(-1, Snapshot.HEALTH_SRC_OS, 4400, true, 0.10,
                true, true, 4800, 5000, 1);
        assertEquals(40.0, os[0], 1e-9);
        assertEquals(Stats.SOURCE_HEALTH, (int) os[1]);
        Calc.Sot sotOs = Calc.sot(HOUR, 440, HOUR, 10, true, Settings.METHOD_MAH, os[0], 100);
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, 10.0, sotOs.pctPerHour));

        // 4. Verified multi-level fuel gauge stands in before charges or OS SOH exist.
        double[] fg = Stats.resolvePerPct(-1, Snapshot.HEALTH_SRC_NONE, -1, false, Double.NaN,
                true, true, 4600, 5000, 1);
        assertEquals(46.0, fg[0], 1e-9);
        assertEquals(Stats.SOURCE_GAUGE, (int) fg[1]);

        // 5. Design capacity fallback divides out learned reserve so Full SoT never exceeds design / drainMa.
        double[] des = Stats.resolvePerPct(-1, Snapshot.HEALTH_SRC_NONE, -1, true, 0.10,
                false, false, -1, 5000, 1);
        assertEquals(5000.0 / 1.10 / 100.0, des[0], 1e-9);
        assertEquals(Stats.SOURCE_DESIGN, (int) des[1]);
        Calc.Sot sotDes = Calc.sot(HOUR, 500, HOUR, 10, true, Settings.METHOD_MAH, des[0], 100);
        assertEquals(10 * HOUR, Calc.timeLeftMs(100, 10.0, sotDes.pctPerHour));

        // 6. Unknown design falls back cleanly to 3000 mAh (30 mAh/%).
        double[] def = Stats.resolvePerPct(-1, Snapshot.HEALTH_SRC_NONE, -1, false, Double.NaN,
                false, false, -1, 0, 1);
        assertEquals(30.0, def[0], 1e-9);
        assertEquals(Stats.SOURCE_DEFAULT, (int) def[1]);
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
    public void isCounterLevelDerivedDetectsSyntheticConstantRatio() {
        double[] starts = {1000, 1500, 2000, 500, 1250, 1750};
        double[] ends = {4500, 5000, 4500, 4000, 4750, 4750};
        int[] deltas = {70, 70, 50, 70, 70, 60}; // every session yields exact 5000.0 mAh
        assertTrue(Calc.isCounterLevelDerived(starts, ends, deltas));

        // Real coulomb counter varies naturally by 1-4% across sessions
        double[] realEnds = {4220, 4610, 4250, 3690, 4480, 4410};
        assertFalse(Calc.isCounterLevelDerived(starts, realEnds, deltas));
    }

    private static Calc.HealthInput session(long day, double capacityMah, int measuredPct, boolean reserveKnown) {
        Calc.HealthInput in = new Calc.HealthInput();
        in.id = day;
        in.endWall = day * 86_400_000L;
        in.measuredPct = measuredPct;
        in.capacityMah = capacityMah;
        in.displayMah = capacityMah * 0.92;
        in.reserveKnown = reserveKnown;
        return in;
    }

    @Test
    public void healthIsTheMedianOfTheLatestFiveCleanCharges() {
        java.util.List<Calc.HealthInput> list = new java.util.ArrayList<>();
        list.add(session(1, 3900, 25, true)); // under 30% measured: not clean
        list.add(session(2, 3900, 50, false)); // charge after 100% unknown: not clean
        double[] clean = {4300, 4520, 4550, 4580, 4540, 4560}; // the oldest drops out of the latest five
        for (int i = 0; i < clean.length; i++) {
            list.add(session(10 + i, clean[i], 80, true));
        }
        list.add(session(20, 2600, 80, true)); // under 70% of the median
        list.add(session(21, 5900, 80, true)); // at the 1.18x ceiling

        Calc.HealthSessionResult r = Calc.evaluateHealthSessions(list, 5000, 1, false, 3);
        assertTrue(r.usedCleanOnly);
        assertEquals(5, r.sessionsUsed);
        assertEquals(new java.util.HashSet<>(java.util.Arrays.asList(11L, 12L, 13L, 14L, 15L)), r.usedIds);
        assertEquals(java.util.Collections.singleton(20L), r.outlierIds);
        assertEquals(4550.0, r.capacityMah, 1e-9);
        assertEquals(4550.0 * 0.92, r.displayMah, 1e-9);
        assertEquals(91.0, r.healthPct, 1e-9);
        assertEquals(Calc.HEALTH_CONF_VERIFIED, r.confidenceTier);
        assertTrue(r.confidencePct > 80.0 && r.confidencePct < 100.0);
    }

    @Test
    public void agreementAloneIsNotVerified() {
        java.util.List<Calc.HealthInput> same = new java.util.ArrayList<>();
        java.util.List<Calc.HealthInput> spread = new java.util.ArrayList<>();
        java.util.List<Calc.HealthInput> unknown = new java.util.ArrayList<>();
        double[] wide = {4500, 4100, 4800, 4450, 4550};
        for (int i = 0; i < 5; i++) {
            same.add(session(i + 1, 4500, 80, true));
            spread.add(session(i + 1, wide[i], 80, true));
            unknown.add(session(i + 1, 4000, 80, false));
        }
        assertEquals(Calc.HEALTH_CONF_VERIFIED, Calc.evaluateHealthSessions(same, 5000, 1, false, 2).confidenceTier);
        // One complete charge could have been a fluke, and 9% apart isn't agreement.
        assertEquals(Calc.HEALTH_CONF_ESTIMATED, Calc.evaluateHealthSessions(same, 5000, 1, false, 1).confidenceTier);
        assertEquals(Calc.HEALTH_CONF_ESTIMATED, Calc.evaluateHealthSessions(spread, 5000, 1, false, 5).confidenceTier);
        // Five identical charges, all missing what goes in after 100%: 80% shown, no replacement advice.
        Calc.HealthSessionResult low = Calc.evaluateHealthSessions(unknown, 5000, 1, false, 0);
        assertEquals(Calc.HEALTH_CONF_CALIBRATING, low.confidenceTier);
        assertTrue(low.confidencePct <= Calc.HEALTH_CONF_NO_RESERVE_PCT);
        assertFalse(Calc.healthTrusted(low.confidenceTier));

        assertEquals(Calc.HEALTH_CONF_APPROXIMATE,
                Calc.evaluateHealthSessions(same.subList(0, 1), 5000, 1, true, 2).confidenceTier);
        assertEquals(Calc.HEALTH_CONF_CALIBRATING,
                Calc.evaluateHealthSessions(same.subList(0, 2), 5000, 1, false, 2).confidenceTier);
    }

    @Test
    public void dualCellHalfScaleSessionsAreScaledWithoutFalsePinning() {
        java.util.List<Calc.HealthInput> list = new java.util.ArrayList<>();
        // 2S pack: 5400 mAh 1S-equivalent design, raw pack current yields about 2430 mAh (90% of 2700 mAh cell)
        for (int i = 0; i < 5; i++) {
            list.add(session(i + 1, 2430.0, 85, true));
        }
        Calc.HealthSessionResult r = Calc.evaluateHealthSessions(list, 5400, 2, false, 3);
        assertEquals(4860.0, r.capacityMah, 1.0);
        assertEquals(90.0, r.healthPct, 0.1);
        assertEquals(Calc.HEALTH_CONF_VERIFIED, r.confidenceTier);
    }

    @Test
    public void gaugeNeverReplacesMeasuredCharges() {
        GaugeTracker.Summary gt = new GaugeTracker.Summary();
        gt.fullMah = 4800;
        gt.impliedOverDesign = 0.96;
        gt.healthEligible = true;
        assertTrue(Calc.useGaugeForHealth(0, gt)); // nothing measured yet
        assertFalse(Calc.useGaugeForHealth(1, gt)); // 88% measured against a gauge at 96% stays 88%
        assertEquals(8.0, Calc.gaugeDifference(gt, 4400, 5000), 1e-9);
        gt.healthEligible = false;
        assertFalse(Calc.useGaugeForHealth(0, gt));
        assertTrue(Double.isNaN(Calc.gaugeDifference(gt, 4400, 5000)));
    }

    @Test
    public void weightedMedianAveragesExactEvenWeightTie() {
        assertEquals(4500.0, Calc.weightedMedian(new double[]{4400, 4600}, new double[]{50, 50}), 1e-9);
        assertEquals(4550.0, Calc.weightedMedian(
                new double[]{4200, 4500, 4600, 4900}, new double[]{50, 50, 50, 50}), 1e-9);
    }

    @Test
    public void freshOverDesignBatteryUpTo115PctIsAccepted() {
        java.util.List<Calc.HealthInput> list = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Calc.HealthInput in = session(i + 1, 5400, 80, true); // 108% of 5000 mAh design
            in.complete = true;
            list.add(in);
        }
        Calc.HealthSessionResult r = Calc.evaluateHealthSessions(list, 5000, 1, false, 5);
        assertEquals(5, r.sessionsUsed);
        assertEquals(5400.0, r.capacityMah, 1e-9);
        assertEquals(Calc.HEALTH_MAX_DISPLAY_PCT, r.healthPct, 1e-9); // display capped at 105%
        assertEquals(Calc.HEALTH_CONF_CALIBRATING, r.confidenceTier); // ceiling-capped stays calibrating

        // 103% (between 100% and 105%) stays ESTIMATED rather than VERIFIED
        java.util.List<Calc.HealthInput> mild = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Calc.HealthInput in = session(i + 1, 5150, 80, true);
            in.complete = true;
            mild.add(in);
        }
        Calc.HealthSessionResult rm = Calc.evaluateHealthSessions(mild, 5000, 1, false, 5);
        assertEquals(Calc.HEALTH_CONF_ESTIMATED, rm.confidenceTier);
    }

    @Test
    public void slowChargerEtaDampensCvTaperAndUnlearnedBucketsUseProjectedIntegral() {
        // Slow 0.15C USB charger (750 mA on 5000 mAh pack -> perPctMah = 50) shouldn't suffer heavy CV penalty at 80%
        long slowEta = Calc.chargeEtaMs(80, 750, 50.0);
        long linearMs = Math.round(20.0 * 50.0 / 750.0 * 3_600_000.0);
        assertTrue("slow USB 80->100 should be close to linear, got " + slowEta + " vs " + linearMs,
                slowEta < linearMs * 1.45);

        // Learned ETA with buckets only up to 80% (unlearned 80..100%) must include CV taper via chargeSliceMs
        long[] bMs = new long[Calc.CHARGE_ETA_BUCKETS];
        double[] bMa = new double[Calc.CHARGE_ETA_BUCKETS];
        for (int b = 0; b < 16; b++) {
            bMs[b] = 180_000L; // 3 min per 5%
            bMa[b] = 5000.0;
        }
        long etaWithTaper = Calc.learnedChargeEtaMs(70, 5000, 50.0, bMs, bMa);
        long rawLinearTail = 2 * 180_000L + Math.round(20.0 * 50.0 / 5000.0 * 3_600_000.0);
        assertTrue("unlearned upper buckets must include CV taper", etaWithTaper > rawLinearTail * 1.3);
    }

    @Test
    public void robustLineFitHandlesUnevenSamplingDensity() {
        // 30 early charges near day 0..10 at ~95% + 3 late charges near day 180..190 at ~90% (-10%/yr)
        double dayMs = 86_400_000.0;
        double[] x = new double[33];
        double[] y = new double[33];
        for (int i = 0; i < 30; i++) {
            double d = i * 0.3;
            x[i] = d * dayMs;
            y[i] = 95.0 - 0.0274 * d;
        }
        x[30] = 180 * dayMs; y[30] = 95.0 - 0.0274 * 180;
        x[31] = 185 * dayMs; y[31] = 95.0 - 0.0274 * 185;
        x[32] = 190 * dayMs; y[32] = 95.0 - 0.0274 * 190;
        Calc.LineFit fit = Calc.LineFit.ofRobust(x, y, null);
        assertEquals(-0.0274, fit.slopePerDay, 0.002);
        assertEquals(33, fit.n);
    }

    @Test
    public void rollingScreenTimeAccuracyMatchesMeasuredCurrentAndAverageModes() {
        long[] onMs = {2 * HOUR, 2 * HOUR, 2 * HOUR, 2 * HOUR};
        double[] onMah = {1000, 1000, 1000, 1000}; // 500 mA -> 10%/h at 50 mAh/%
        double[] onPct = {20, 20, 20, 20};         // 10%/h
        Calc.ScreenTimeAccuracy rMah = Calc.rollingScreenTimeAccuracy(
                7, onMs, onMah, onMs, onPct, 0.0, true, Settings.METHOD_MAH, 50.0);
        Calc.ScreenTimeAccuracy rAvg = Calc.rollingScreenTimeAccuracy(
                7, onMs, onMah, onMs, onPct, 0.0, true, Settings.METHOD_AVG, 50.0);
        assertTrue(rMah.ready && rAvg.ready);
        assertEquals(100.0, rMah.accuracyPct, 1e-6);
        assertEquals(100.0, rAvg.accuracyPct, 1e-6);
    }

    @Test
    public void completeSessionsHaveLowerReserveUncertaintyThanIncomplete() {
        java.util.List<Calc.HealthInput> complete = new java.util.ArrayList<>();
        java.util.List<Calc.HealthInput> incomplete = new java.util.ArrayList<>();
        double[] caps = {4500, 4510, 4490, 4505, 4495};
        for (int i = 0; i < 5; i++) {
            Calc.HealthInput c = session(i + 1, caps[i], 80, true);
            c.complete = true;
            complete.add(c);
            Calc.HealthInput inc = session(i + 1, caps[i], 80, true);
            inc.complete = false;
            incomplete.add(inc);
        }
        Calc.HealthSessionResult rc = Calc.evaluateHealthSessions(complete, 5000, 1, false, 5, 0.03);
        Calc.HealthSessionResult ri = Calc.evaluateHealthSessions(incomplete, 5000, 1, false, 5, 0.03);
        assertTrue("complete charges should have lower SE than reserve-extrapolated ones", rc.sePct < ri.sePct);
    }

    @Test
    public void sotAverageModeBlendsRatesAndReportsMaToPctRatio() {
        // Measured current: 500 mA / 50 mAh/% = 10 %/h (600m full SoT)
        // Battery % drop: 20% in 1h = 20 %/h (300m full SoT)
        // Ratio = 600m / 300m = 2.00; Average rate = (10 + 20) / 2 = 15 %/h
        Calc.Sot avg = Calc.sot(HOUR, 500, HOUR, 20, true, Settings.METHOD_AVG, 50.0, 100);
        assertTrue(avg.fromAvg);
        assertFalse(avg.fromPct);
        assertEquals(2.0, avg.maPctRatio, 1e-9);
        assertEquals(15.0, avg.pctPerHour, 1e-9);
        assertEquals(Math.round(100.0 / 15.0 * HOUR), avg.fullMs);

        // Before 5% has dropped, Average falls back smoothly to Measured current and ratio stays NaN
        Calc.Sot early = Calc.sot(20 * MIN, 166.6667, 20 * MIN, 2, true, Settings.METHOD_AVG, 50.0, 100);
        assertFalse(early.fromAvg);
        assertFalse(early.fromPct);
        assertTrue(Double.isNaN(early.maPctRatio));
        assertEquals(10.0, early.pctPerHour, 0.05);

        // Without a working current sensor, Average falls back to Battery % drop
        Calc.Sot noSensor = Calc.sot(0, 0, HOUR, 12, false, Settings.METHOD_AVG, 50.0, 100);
        assertFalse(noSensor.fromAvg);
        assertTrue(noSensor.fromPct);
        assertTrue(Double.isNaN(noSensor.maPctRatio));
        assertEquals(12.0, noSensor.pctPerHour, 1e-9);
    }
}
