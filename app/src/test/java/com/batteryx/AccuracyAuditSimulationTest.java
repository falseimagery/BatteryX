package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Large-scale multi-phone physics audit simulating hundreds of diverse Android handsets across every measurement
 * pipeline: dual-cell / over-design / aging battery health, 3-mode SoT & rolling accuracy, standby deep-sleep
 * split, learned charge ETA under charger swaps, and adversarial OEM sensor quirks.
 */
public class AccuracyAuditSimulationTest {
    private static final long MIN = 60_000L;
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 86_400_000L;

    // ---------------------------------------------------------------- 1. Dual-cell (2S) health cohort (150 phones)

    @Test
    public void dualCellTwoSHealthCohortIsAccurateAcross150Phones() {
        Random r = new Random(101);
        int design = 5400; // 1S-equivalent design (two 2700 mAh cells in series)
        double sumErr = 0;
        double sumSq = 0;
        int n = 0;
        double worst = 0;

        for (int i = 0; i < 150; i++) {
            HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
            double trueHealth = 0.76 + 0.24 * r.nextDouble(); // 76%..100%
            double truePackHalfMah = (design / 2.0) * trueHealth; // 2S sensor sees half-scale mAh
            double restFrac = 0.02 + 0.12 * r.nextDouble();
            p.shownMah = truePackHalfMah / (1.0 + restFrac);
            p.restMah = truePackHalfMah - p.shownMah;
            p.fastMa = 1500 + 2500 * r.nextDouble();
            p.stopMa = 45 + 70 * r.nextDouble();
            p.full = r.nextInt(3);
            p.gain = 1.0 + r.nextGaussian() * 0.01;
            p.offsetMa = r.nextGaussian() * 5;
            p.noiseMa = 35;
            p.random = r;

            List<Db.Charge> list = new ArrayList<>();
            for (int c = 0; c < 8; c++) {
                HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 8 + 30 * r.nextDouble());
                s.m.configure(design / 2.0, 1, false);
                if (c < 3) {
                    s.chargeToTheEnd();
                } else {
                    s.chargeTo(80 + 20 * r.nextDouble());
                }
                list.add(s.unplug((c + 1) * DAY));
            }
            Reserve reserve = Reserve.learn(list);
            reserve.applyAll(list);
            List<Calc.HealthInput> in = new ArrayList<>();
            for (Db.Charge ch : list) {
                if (!Stats.countsForHealth(ch, 50) || !Calc.plausible(ch.capacity, design, true)) {
                    continue;
                }
                Calc.HealthInput h = new Calc.HealthInput();
                h.id = ch.id;
                h.endWall = ch.end;
                h.measuredPct = ch.measuredPct;
                h.capacityMah = ch.capacity;
                h.displayMah = ch.displayMah;
                h.reserveKnown = ch.reserveKnown;
                h.complete = ch.complete;
                in.add(h);
            }
            // Verify inferCellScale picks ×2 cleanly
            double rawMed = in.isEmpty() ? 0 : in.get(0).capacityMah;
            int scale = SensorNormalizer.inferCellScale(true, 0, rawMed, design, false);
            assertEquals("2S phone " + i + " must auto-scale ×2", 2, scale);

            Calc.HealthSessionResult res = Calc.evaluateHealthSessions(in, design, scale, false, reserve.charges,
                    reserve.spreadSd);
            if (!Double.isNaN(res.healthPct) && res.reserveKnown) {
                double err = res.healthPct - trueHealth * 100.0;
                sumErr += err;
                sumSq += err * err;
                worst = Math.max(worst, Math.abs(err));
                n++;
            }
        }
        double bias = sumErr / n;
        double rms = Math.sqrt(sumSq / n);
        String msg = "2S cohort: n=" + n + ", bias=" + bias + ", rms=" + rms + ", worst=" + worst;
        System.out.println(msg);
        assertTrue(msg, n >= 145);
        assertTrue(msg, Math.abs(bias) < 0.5);
        assertTrue(msg, rms < 1.3);
        assertTrue(msg, worst < 4.5);
    }

    // ---------------------------------------------------------------- 2. Multi-year aging + seasonal temp + reserve drift

    @Test
    public void multiYearAgingWithSeasonalTempAndReserveDriftRecoversTrueWear() {
        Random r = new Random(202);
        int design = 5000;
        double sumSlopeErr = 0;
        double sumSqSlopeErr = 0;
        int preciseCount = 0;

        for (int phone = 0; phone < 80; phone++) {
            double startPct = 96.0 + 3.0 * r.nextDouble();
            double trueLossPerYr = 4.0 + 6.0 * r.nextDouble(); // -4 to -10 pts/yr
            double trueTempCoeff = 0.12 + 0.16 * r.nextDouble(); // +0.12 to +0.28 pts/°C
            List<Db.Charge> history = new ArrayList<>();

            // 18 months (540 days), ~1 charge every 5 days = 108 charges; reserve shrinks 11% -> 5% over time
            for (int day = 0; day <= 540; day += 5) {
                double yr = day / 365.0;
                double tempC = 28.0 + 7.5 * Math.sin(2.0 * Math.PI * yr) + r.nextGaussian() * 2.0;
                double truePct = startPct - trueLossPerYr * yr + trueTempCoeff * (tempC - 28.0)
                        + r.nextGaussian() * 0.45;
                double trueCap = design * truePct / 100.0;
                double reserveFrac = 0.11 - 0.06 * (day / 540.0);
                double disp = trueCap / (1.0 + reserveFrac);
                double tail = trueCap - disp;

                Db.Charge ch = new Db.Charge();
                ch.id = day + 1;
                ch.end = (day + 1L) * DAY;
                ch.startLevel = 15;
                ch.endLevel = (day % 20 == 0) ? 100 : 85;
                ch.measuredPct = ch.endLevel - ch.startLevel - 1;
                ch.displayMah = disp;
                ch.complete = (day % 20 == 0);
                ch.tailMah = ch.complete ? tail : -1;
                ch.source = ChargeMeter.SOURCE_CURRENT;
                ch.tempC = tempC;
                history.add(ch);
            }
            Reserve.applyHistory(history);

            int n = history.size();
            double[] x = new double[n];
            double[] y = new double[n];
            double[] t = new double[n];
            for (int i = 0; i < n; i++) {
                Db.Charge ch = history.get(i);
                x[i] = ch.end;
                y[i] = ch.capacity / design * 100.0;
                t[i] = ch.tempC;
            }
            Calc.LineFit fit = Calc.LineFit.ofRobust(x, y, t);
            assertTrue("fit must succeed", fit != null && fit.precise());
            double estLossPerYr = -fit.slopePerDay * 365.0;
            double err = estLossPerYr - trueLossPerYr;
            sumSlopeErr += err;
            sumSqSlopeErr += err * err;
            preciseCount++;
        }
        double bias = sumSlopeErr / preciseCount;
        double rms = Math.sqrt(sumSqSlopeErr / preciseCount);
        String msg = "Multi-year wear audit: phones=" + preciseCount + ", slope bias=" + bias + " pts/yr, RMS=" + rms;
        System.out.println(msg);
        assertEquals(80, preciseCount);
        assertTrue(msg, Math.abs(bias) < 0.4);
        assertTrue(msg, rms < 0.8);
    }

    // ---------------------------------------------------------------- 3. SoT 3-mode + mA/% ratio + sensor-bias cancellation (200 phones)

    @Test
    public void sotModesCancelSensorBiasAndComputeExactRatioAcross200Phones() {
        Random r = new Random(303);
        double mahErrSq = 0, pctErrSq = 0, avgErrSq = 0;
        double avgAccSum = 0;
        int n = 200;

        for (int i = 0; i < n; i++) {
            double trueCap = 3800 + 1800 * r.nextDouble(); // 3800..5600 mAh 0-100%
            double trueMa = 320 + 480 * r.nextDouble();    // 320..800 mA screen-on
            double sensorGain = 0.88 + 0.24 * r.nextDouble(); // -12% to +12% hardware gain bias!
            double truePctPerHour = trueMa / (trueCap / 100.0);
            double trueFullHours = 100.0 / truePctPerHour;

            // Charge-measured display capacity uses the SAME biased sensor, cancelling sensorGain cleanly!
            double measuredDisplayCap = trueCap * sensorGain;
            double perPctMah = Stats.resolvePerPct(measuredDisplayCap, Snapshot.HEALTH_SRC_CHARGES,
                    measuredDisplayCap, false, Double.NaN, false, false, -1, 5000, 1)[0];
            assertTrue(perPctMah > 0);

            // Simulate 14 days of screen-on usage with realistic ±8% daily variation
            long[] dayOnMs = new long[14];
            double[] dayOnMah = new double[14];
            long[] dayOnDur = new long[14];
            double[] dayOnPct = new double[14];

            long winOnMs = 0;
            double winOnMah = 0;
            long winDur = 0;
            double winPct = 0;

            for (int d = 0; d < 14; d++) {
                double dayFactor = 1.0 + r.nextGaussian() * 0.08;
                double dayHours = 2.0 + 3.0 * r.nextDouble();
                double dayMa = trueMa * dayFactor;
                double dayPct = dayHours * (dayMa / (trueCap / 100.0));
                long durMs = Math.round(dayHours * HOUR);
                double measMah = (dayMa * dayHours) * sensorGain;
                // Whole-% quantization per day
                double quantPct = Math.max(5.0, Math.round(dayPct));
                dayOnMs[d] = durMs;
                dayOnMah[d] = measMah;
                dayOnDur[d] = durMs;
                dayOnPct[d] = quantPct;
                if (d >= 7) {
                    winOnMs += durMs;
                    winOnMah += measMah;
                    winDur += durMs;
                    winPct += quantPct;
                }
            }

            Calc.Sot sMah = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_MAH, perPctMah, 100);
            Calc.Sot sPct = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_PCT, perPctMah, 100);
            Calc.Sot sAvg = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_AVG, perPctMah, 100);

            assertTrue(sAvg.fromAvg);
            assertEquals("mA/% ratio must equal fullSot_mA / fullSot_pct",
                    (double) sMah.fullMs / sPct.fullMs, sAvg.maPctRatio, 0.005);
            assertEquals("Average rate must be exact mean of mA and % rates",
                    0.5 * (sMah.pctPerHour + sPct.pctPerHour), sAvg.pctPerHour, 1e-9);

            double eMah = (sMah.fullMs / (double) HOUR - trueFullHours) / trueFullHours * 100.0;
            double ePct = (sPct.fullMs / (double) HOUR - trueFullHours) / trueFullHours * 100.0;
            double eAvg = (sAvg.fullMs / (double) HOUR - trueFullHours) / trueFullHours * 100.0;
            mahErrSq += eMah * eMah;
            pctErrSq += ePct * ePct;
            avgErrSq += eAvg * eAvg;

            Calc.ScreenTimeAccuracy acc = Calc.rollingScreenTimeAccuracy(
                    7, dayOnMs, dayOnMah, dayOnDur, dayOnPct, 0.0,
                    true, Settings.METHOD_MAH, perPctMah);
            assertTrue(acc.ready);
            assertTrue(acc.accuracyPct >= 75.0 && acc.accuracyPct <= 100.0);
            avgAccSum += acc.accuracyPct;
        }
        double rmsMah = Math.sqrt(mahErrSq / n);
        double rmsPct = Math.sqrt(pctErrSq / n);
        double rmsAvg = Math.sqrt(avgErrSq / n);
        String msg = "SoT 200-phone audit: RMS mA=" + rmsMah + "%, pct=" + rmsPct + "%, avg=" + rmsAvg
                + "%, mean rolling acc=" + (avgAccSum / n) + "%";
        System.out.println(msg);
        assertTrue(msg, rmsMah < 4.5);
        assertTrue(msg, rmsPct < 4.5);
        assertTrue(msg, rmsAvg < 4.5);
        assertTrue(msg, avgAccSum / n > 90.0);
    }

    // ---------------------------------------------------------------- 4. Standby & Deep-Sleep Split Audit (100 phones)

    @Test
    public void standbySplitRecoversAwakeAndDeepSleepMaAcross100Phones() {
        Random r = new Random(404);
        double sleepErrSq = 0;
        int n = 100;
        for (int i = 0; i < n; i++) {
            double awakeMa = 90 + 220 * r.nextDouble();
            double sleepMa = 6 + 24 * r.nextDouble();
            double sleepShare = 0.55 + 0.40 * r.nextDouble(); // 55%..95% deep sleep
            long offDurMs = Math.round((4.0 + 8.0 * r.nextDouble()) * HOUR);
            long sleepMs = Math.round(offDurMs * sleepShare);
            long awakeMs = offDurMs - sleepMs;
            double awakeMah = awakeMa * (awakeMs / (double) HOUR);
            double totalOffMah = awakeMah + sleepMa * (sleepMs / (double) HOUR);
            double totalOffMa = totalOffMah / (offDurMs / (double) HOUR);

            double[] split = Calc.standbySplit(offDurMs, sleepMs, awakeMs, awakeMah, totalOffMa);
            assertEquals(awakeMa, split[0], 1e-6);
            assertEquals(sleepMa, split[1], 1e-6);
            assertTrue(split[1] <= split[0]);
            double e = split[1] - sleepMa;
            sleepErrSq += e * e;
        }
        assertEquals(0.0, Math.sqrt(sleepErrSq / n), 1e-5);
    }

    // ---------------------------------------------------------------- 5. Charge ETA Accuracy & Charger Swap Audit (100 phones)

    @Test
    public void learnedChargeEtaTracksFastAndSlowChargerSwapsAcross100Phones() {
        Random r = new Random(505);
        double relErrSq = 0;
        int samples = 0;

        for (int i = 0; i < 100; i++) {
            double perPctMah = 40 + 20 * r.nextDouble(); // 4000..6000 mAh
            double fastMa = 3000 + 3000 * r.nextDouble(); // 3..6 A learned fast charger
            long[] bMs = new long[Calc.CHARGE_ETA_BUCKETS];
            double[] bMa = new double[Calc.CHARGE_ETA_BUCKETS];
            for (int b = 0; b < Calc.CHARGE_ETA_BUCKETS; b++) {
                int midSoc = b * 5 + 2;
                double ma = midSoc < 75 ? fastMa : fastMa * Math.max(0.18, (100 - midSoc) / 28.0);
                bMa[b] = ma;
                bMs[b] = Math.round(5.0 * perPctMah / ma * HOUR);
            }

            // Test on same charger and on a slower 1.2 A charger (slow charger only slows buckets where fastMa > 1.2A)
            for (double liveMa : new double[]{fastMa, 1200.0}) {
                int lvl = 15 + r.nextInt(65);
                long est = Calc.learnedChargeEtaMs(lvl, liveMa, perPctMah, bMs, bMa);
                assertTrue(est > 0);
                // Compute true remaining ms under liveMa cap per bucket
                double trueMs = 0;
                int sb = lvl / 5;
                for (int b = sb; b < Calc.CHARGE_ETA_BUCKETS; b++) {
                    int bStart = b == sb ? lvl : b * 5;
                    int bEnd = (b + 1) * 5;
                    double actualMa = Math.min(bMa[b], liveMa);
                    trueMs += (bEnd - bStart) * perPctMah / actualMa * HOUR;
                }
                double rel = (est - trueMs) / trueMs;
                relErrSq += rel * rel;
                samples++;
            }
        }
        double rmsPct = Math.sqrt(relErrSq / samples) * 100.0;
        String msg = "Charge ETA 100-phone audit: samples=" + samples + ", RMS=" + rmsPct + "%";
        System.out.println(msg);
        assertTrue(msg, rmsPct < 3.0);
    }

    // ---------------------------------------------------------------- 6. Adversarial OEM Sensor & Gauge Fuzzing (100 phones)

    @Test
    public void adversarialOemSensorsCalibrateCleanlyAcross100Phones() {
        Random r = new Random(606);
        for (int i = 0; i < 100; i++) {
            final boolean isMa = r.nextBoolean();
            final boolean isInverted = r.nextBoolean();
            final int[] raw = {0};
            CurrentReader reader = new CurrentReader(new CurrentReader.Source() {
                @Override
                public int currentNow() {
                    return raw[0];
                }
            }, new CurrentReaderTest.FakePrefs());

            // Simulate 50 unplugged screen-on ticks (30 to lock unit + 15 to lock polarity on mA phones)
            for (int t = 0; t < 50; t++) {
                int magMa = 250 + r.nextInt(350);
                int mag = isMa ? magMa : magMa * 1000;
                raw[0] = isInverted ? mag : -mag;
                reader.read(false, true, 75, 3);
            }
            assertTrue("phone " + i + " should calibrate", reader.isCalibrated());
            assertEquals("phone " + i + " unit", isMa ? 1000 : 1, reader.unitMul());
            assertEquals("phone " + i + " polarity", isInverted ? 1 : 0, reader.inverted());

            // Verify charging reading comes out strictly positive in µA
            int chgMa = 2000 + r.nextInt(4000);
            int chgMag = isMa ? chgMa : chgMa * 1000;
            raw[0] = isInverted ? -chgMag : chgMag;
            long outUa = reader.read(true, false, 45, 2);
            assertEquals(chgMa * 1000L, outUa);

            // GaugeTracker: real live counter vs synthetic level*design stub walking consecutive 1% steps
            GaugeTracker liveGt = new GaugeTracker();
            GaugeTracker fakeGt = new GaugeTracker();
            long ts = 1_000_000L;
            double cap = 4850 + r.nextDouble() * 300; // includes brand-new 97%..103% cells!
            for (int lvl = 20; lvl <= 35; lvl++) {
                double jitter = cap * (1.0 + (r.nextDouble() - 0.5) * 0.015);
                for (int step = 0; step < 6; step++) {
                    liveGt.record(lvl, jitter * (lvl + step * 0.16) / 100.0, ts);
                    fakeGt.record(lvl, 5000.0 * lvl / 100.0, ts);
                    ts += 18_000L;
                }
            }
            GaugeTracker.Summary ls = liveGt.evaluate(5000, false);
            GaugeTracker.Summary fs = fakeGt.evaluate(5000, false);
            assertTrue("real live counter phone " + i + " must stay live", ls.live);
            assertFalse("real live counter with scatter must not be flagged as design stub", ls.reportsDesign);
            assertTrue("real live counter must be usable", ls.usable);
            assertFalse("synthetic stub phone " + i + " must NOT be live", fs.live);
            assertFalse("synthetic stub phone " + i + " must NOT be usable", fs.usable);
        }
    }

    // ---------------------------------------------------------------- 7. Slow/Adaptive USB + DC Offset Cohort (100 phones)

    @Test
    public void slowUsbAndOffsetPhonesMeasureAccurateHealthWithoutWipingTails() {
        Random r = new Random(707);
        int design = 5000;
        double slowSumErr = 0;
        double slowSumSq = 0;
        double slowWorst = 0;
        int slowN = 0;
        double offTailErrSq = 0;
        int offTailN = 0;

        for (int i = 0; i < 100; i++) {
            HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
            double trueCap = design * (0.80 + 0.20 * r.nextDouble());
            double restFrac = 0.04 + 0.09 * r.nextDouble();
            p.shownMah = trueCap / (1.0 + restFrac);
            p.restMah = trueCap - p.shownMah;
            // First 50: slow 5W USB chargers (680–1100 mA, many tapering >3h at 100%) with zero DC offset.
            // Next 50: fast chargers with noisy 80–160 mA DC sensor offset (testing END_FLAT tail recovery).
            boolean slowUsb = i < 50;
            p.fastMa = slowUsb ? (680 + 420 * r.nextDouble()) : (2000 + 1500 * r.nextDouble());
            p.stopMa = slowUsb ? (35 + 25 * r.nextDouble()) : (80 + 80 * r.nextDouble());
            p.offsetMa = slowUsb ? 0.0 : (80 + 80 * r.nextDouble());
            p.full = slowUsb ? HealthSimulationTest.FULL_AT_END : HealthSimulationTest.FULL_NEVER;
            p.noiseMa = 20;
            p.random = r;

            List<Db.Charge> list = new ArrayList<>();
            for (int c = 0; c < 6; c++) {
                HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 15 + 20 * r.nextDouble());
                if (c < 3) {
                    if (slowUsb) {
                        s.chargeToTheEnd();
                    } else {
                        s.chargeToTheEnd();
                        s.chargeFor(45 * 60); // overnight hold past EMA settle + 30-min END_FLAT window
                    }
                } else {
                    s.chargeTo(82 + 16 * r.nextDouble());
                }
                Db.Charge ch = s.unplug((c + 1) * DAY);
                if (!slowUsb && c < 3) {
                    assertEquals("offset phone " + i + " charge " + c + " must detect END_FLAT (fast=" + p.fastMa
                                    + " stop=" + p.stopMa + " off=" + p.offsetMa + " rest=" + p.restMah
                                    + " stopped=" + s.stopped + " tail=" + ch.tailMah + ")",
                            ChargeMeter.END_FLAT, ch.endReason);
                    assertTrue("offset phone " + i + " charge " + c + " must be complete", ch.complete);
                    double tailErr = ch.tailMah - p.restMah;
                    offTailErrSq += tailErr * tailErr;
                    offTailN++;
                }
                list.add(ch);
            }
            Calc.HealthSessionResult res = HealthSimulationTest.health(list, 50);
            assertTrue("phone " + i + " (slowUsb=" + slowUsb + ") should have known reserve", res.reserveKnown);
            if (slowUsb) {
                double err = res.healthPct - p.truePct();
                slowSumErr += err;
                slowSumSq += err * err;
                slowWorst = Math.max(slowWorst, Math.abs(err));
                slowN++;
            }
        }
        double bias = slowSumErr / slowN;
        double rms = Math.sqrt(slowSumSq / slowN);
        double offTailRms = Math.sqrt(offTailErrSq / offTailN);
        String msg = "Slow USB (n=" + slowN + ", bias=" + bias + ", rms=" + rms + ", worst=" + slowWorst
                + ") + DC Offset tail recovery (n=" + offTailN + ", tailRms=" + offTailRms + " mAh)";
        System.out.println(msg);
        assertEquals(50, slowN);
        assertEquals(150, offTailN);
        assertTrue(msg, Math.abs(bias) < 0.6);
        assertTrue(msg, rms < 1.2);
        assertTrue(msg, slowWorst < 3.5);
        assertTrue(msg, offTailRms < 18.0);
    }

    // ---------------------------------------------------------------- 8. Non-Linear % Curve SoT Audit (100 phones)

    @Test
    public void nonLinearPercentCurveSotAndAverageModeStayBoundedAcross100Phones() {
        Random r = new Random(808);
        double avgErrSq = 0;
        double pctErrSq = 0;
        double mahErrSq = 0;
        int n = 100;

        for (int i = 0; i < n; i++) {
            double trueCap = 4500.0;
            double trueMa = 450.0; // true full SoT = 10.0 hours (10 %/h average across 0..100%)
            double trueFullH = trueCap / trueMa;
            // Realistic non-linear SoC curve: top half holds +12% more mAh/% than bottom half
            double topPerPct = (trueCap / 100.0) * (1.06 + 0.08 * r.nextDouble());
            double botPerPct = (trueCap - 50.0 * topPerPct) / 50.0;

            long winOnMs = 0;
            double winOnMah = 0;
            long winDur = 0;
            double winPct = 0;

            // 7 days: user spends most time in top half (80% -> 35%), a common daily pattern
            for (int d = 0; d < 7; d++) {
                double hrsTop = 1.5 + 1.5 * r.nextDouble();
                double hrsBot = 0.8 + 1.2 * r.nextDouble();
                double ma = trueMa * (1.0 + r.nextGaussian() * 0.05);
                double mahTop = ma * hrsTop;
                double mahBot = ma * hrsBot;
                double pctDrop = mahTop / topPerPct + mahBot / botPerPct;
                long dur = Math.round((hrsTop + hrsBot) * HOUR);
                winOnMs += dur;
                winOnMah += mahTop + mahBot;
                winDur += dur;
                winPct += pctDrop;
            }
            // Using stable full-pack charge health perPctMah (unaffected by top-half discharge bias):
            double perPctMah = Stats.resolvePerPct(trueCap, Snapshot.HEALTH_SRC_CHARGES, trueCap,
                    false, Double.NaN, false, false, -1, 5000, 1)[0];
            Calc.Sot sMah = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_MAH, perPctMah, 100);
            Calc.Sot sPct = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_PCT, perPctMah, 100);
            Calc.Sot sAvg = Calc.sot(winOnMs, winOnMah, winDur, winPct, true, Settings.METHOD_AVG, perPctMah, 100);

            assertFalse(Double.isNaN(sAvg.maPctRatio));
            double eMah = (sMah.fullMs / (double) HOUR - trueFullH) / trueFullH * 100.0;
            double ePct = (sPct.fullMs / (double) HOUR - trueFullH) / trueFullH * 100.0;
            double eAvg = (sAvg.fullMs / (double) HOUR - trueFullH) / trueFullH * 100.0;
            mahErrSq += eMah * eMah;
            pctErrSq += ePct * ePct;
            avgErrSq += eAvg * eAvg;
        }
        String msg = "Non-linear % SoT audit: RMS mA=" + Math.sqrt(mahErrSq / n) + "%, pct="
                + Math.sqrt(pctErrSq / n) + "%, avg=" + Math.sqrt(avgErrSq / n) + "%";
        System.out.println(msg);
        assertTrue(msg, Math.sqrt(mahErrSq / n) < 2.0);
        assertTrue(msg, Math.sqrt(mahErrSq / n) < Math.sqrt(pctErrSq / n));
        assertTrue(msg, Math.sqrt(avgErrSq / n) < 5.0);
    }

    // ---------------------------------------------------------------- 9. Fresh Over-Design Battery Cohort (50 phones)

    @Test
    public void freshOverDesignBatteriesNeverDropSessionsOrFalselyVerify() {
        Random r = new Random(909);
        int design = 5000;
        for (int i = 0; i < 50; i++) {
            double truePct = 101.0 + 11.0 * r.nextDouble(); // 101%..112%
            double trueCap = design * truePct / 100.0;
            List<Calc.HealthInput> list = new ArrayList<>();
            for (int c = 0; c < 5; c++) {
                Calc.HealthInput in = new Calc.HealthInput();
                in.id = c + 1;
                in.endWall = (c + 1L) * DAY;
                in.measuredPct = 80;
                in.capacityMah = trueCap * (1.0 + r.nextGaussian() * 0.008);
                in.displayMah = in.capacityMah * 0.93;
                in.reserveKnown = true;
                in.complete = true;
                list.add(in);
            }
            Calc.HealthSessionResult res = Calc.evaluateHealthSessions(list, design, 1, false, 5);
            assertEquals("phone " + i + " must keep all 5 sessions", 5, res.sessionsUsed);
            assertEquals("capacity must track true over-design capacity", trueCap, res.capacityMah, trueCap * 0.02);
            assertTrue("display health capped at 105%", res.healthPct <= Calc.HEALTH_MAX_DISPLAY_PCT);
            assertTrue("over-100% must never claim VERIFIED", res.confidenceTier != Calc.HEALTH_CONF_VERIFIED);
        }
    }

    // ---------------------------------------------------------------- 10. Hardware Normalizer & Curve Replay Sweep (100 phones)

    @Test
    public void hardwareNormalizersAndCurveReplayStayAccurateAcross100Phones() {
        Random r = new Random(1010);
        double replayErrSq = 0;
        int replayN = 0;

        for (int i = 0; i < 100; i++) {
            int trueDesign = 3200 + r.nextInt(4800); // 3200..8000 mAh
            boolean rawUah = r.nextBoolean();
            assertEquals(trueDesign, SensorNormalizer.normalizeDesignMah(rawUah ? trueDesign * 1000.0 : trueDesign));

            int lvl = 15 + r.nextInt(86);
            double trueCcMah = trueDesign * (0.75 + 0.25 * r.nextDouble()) * (lvl / 100.0);
            boolean ccInMah = r.nextBoolean();
            int rawCc = (int) Math.round(ccInMah ? trueCcMah : trueCcMah * 1000.0);
            double normCc = SensorNormalizer.normalizeChargeCounterMah(rawCc, lvl, trueDesign);
            assertEquals("phone " + i + " CC unit norm", trueCcMah, normCc, 2.0);

            // Voltage normalisation across V, mV, µV and 1S/2S packs
            int trueMv = r.nextBoolean() ? (3600 + r.nextInt(850)) : (7400 + r.nextInt(1500));
            assertEquals(trueMv, SensorNormalizer.normalizeVoltageMv(trueMv));
            assertEquals(trueMv, SensorNormalizer.normalizeVoltageMv(trueMv / 1000.0), 1);
            assertEquals(trueMv, SensorNormalizer.normalizeVoltageMv(trueMv * 1000.0));
            // 9V USB-PD bus extra must NEVER spoof a 2S pack when primary is 4000 mV
            assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "vbus_voltage", 9000));
            assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "charger_voltage", 9000));
            assertEquals(4123, SensorNormalizer.resolveExtraVoltage(4000, "battery_voltage", 4123));

            // TempScale whole-°C detection and immediate revert on >100 tenths-°C reading
            SensorNormalizer.TempScale ts = new SensorNormalizer.TempScale(null);
            long wall = 1_000_000L;
            for (int k = 0; k < 60; k++) {
                wall += 8 * MIN; // 8 hours total (> 6h MIN_SPAN_MS)
                ts.normalize(28 + r.nextInt(12), wall);
            }
            assertTrue("phone " + i + " should detect whole-°C kernel", ts.isWhole());
            assertEquals(330, ts.normalize(33, wall + MIN));
            assertEquals(342, ts.normalize(342, wall + 2 * MIN));
            assertFalse("phone " + i + " must immediately revert on >100 tenths-°C", ts.isWhole());

            // CurveReplay across 50 noisy 30s-sampled curves
            if (i < 50) {
                double shown = 3600 + 1200 * r.nextDouble();
                double rest = 200 + 350 * r.nextDouble();
                int startL = 15 + r.nextInt(25);
                double maFast = 1800 + 1800 * r.nextDouble();
                double maTail = 500 + 400 * r.nextDouble();
                List<Long> tList = new ArrayList<>();
                List<Integer> lList = new ArrayList<>();
                List<Double> mList = new ArrayList<>();
                long t = 0;
                double q = shown * startL / 100.0;
                double storedMah = 0;
                tList.add(t);
                lList.add(startL);
                mList.add(maFast);
                // Charge startL -> 100% in 30s steps
                while (q < shown) {
                    double cur = maFast * (1.0 + (r.nextDouble() - 0.5) * 0.04);
                    q += cur * (30.0 / 3600.0);
                    storedMah += cur * (30.0 / 3600.0);
                    t += 30_000L;
                    int nl = (int) Math.min(100, Math.floor(q / shown * 100.0 + 1e-9));
                    tList.add(t);
                    lList.add(nl);
                    mList.add(cur);
                }
                // Taper at 100% until rest filled, then 10 min at 10 mA
                double rem = rest;
                while (rem > 5.0) {
                    double cur = Math.max(40.0, maTail * (rem / rest));
                    double add = Math.min(rem, cur * (30.0 / 3600.0));
                    rem -= add;
                    storedMah += add;
                    t += 30_000L;
                    tList.add(t);
                    lList.add(100);
                    mList.add(cur);
                }
                for (int k = 0; k < 20; k++) {
                    t += 30_000L;
                    tList.add(t);
                    lList.add(100);
                    mList.add(10.0);
                }
                int cn = tList.size();
                long[] tArr = new long[cn];
                int[] lArr = new int[cn];
                double[] mArr = new double[cn];
                for (int k = 0; k < cn; k++) {
                    tArr[k] = tList.get(k);
                    lArr[k] = lList.get(k);
                    mArr[k] = mList.get(k);
                }
                ChargeMeter.Result cr = CurveReplay.replay(tArr, lArr, mArr, cn, true, storedMah, 5000, false);
                assertTrue("curve " + i + " should replay", cr != null && cr.complete);
                double relErr = ((cr.displayMah + cr.tailMah) - (shown + rest)) / (shown + rest) * 100.0;
                replayErrSq += relErr * relErr;
                replayN++;
            }
        }
        double replayRms = Math.sqrt(replayErrSq / replayN);
        String msg = "Normalizer (100 phones) + CurveReplay (50 curves): RMS=" + replayRms + "%";
        System.out.println(msg);
        assertEquals(50, replayN);
        assertTrue(msg, replayRms < 2.5);
    }

    // ---------------------------------------------------------------- 11. Short-Unlock + Fuel-Gauge Lag SoT Stability (150 phones)

    @Test
    public void shortUnlocksWithFuelGaugeLagNeverCauseSotJumpsAcross150Phones() {
        Random r = new Random(1111);
        double mahErrSq = 0;
        double pctErrSq = 0;
        double ratioSum = 0;
        double maxJumpPct = 0;
        int n = 150;

        for (int i = 0; i < n; i++) {
            int design = 4000 + r.nextInt(2000); // 4000..6000 mAh
            double trueHealth = 0.80 + 0.20 * r.nextDouble();
            double reserveShare = 0.04 + 0.08 * r.nextDouble();
            double trueFullMah = design * trueHealth;
            double trueDisplayMah = trueFullMah / (1.0 + reserveShare);
            double sensorGain = 0.88 + 0.24 * r.nextDouble(); // ±12% hardware gain bias
            double trueScreenMa = 320 + 380 * r.nextDouble(); // 320..700 mA
            double trueStandbyMa = 18 + 25 * r.nextDouble();
            double trueFullSotH = trueFullMah / trueScreenMa;

            // Charge-measured display capacity uses the same sensor, so sensorGain cancels cleanly.
            double perPctMah = Stats.resolvePerPct(trueDisplayMah * sensorGain, Snapshot.HEALTH_SRC_CHARGES,
                    trueFullMah * sensorGain, true, reserveShare, false, false, -1, design, 1)[0];

            // Simulate 40 realistic unlock/standby cycles with a 45s first-order fuel-gauge SoC filter
            // pushing delayed 1% steps into standby (recharging back to 95% whenever battery drops below 15%).
            double trueSoc = 95.0;
            double filteredSoc = 95.0;
            int shownLevel = 95;
            double tauSec = 45.0;

            long onMs = 0;
            double onMah = 0;
            long onDur = 0;
            double onPct = 0;
            double prevFullH = -1;

            for (int cycle = 0; cycle < 40; cycle++) {
                if (trueSoc < 15.0) {
                    trueSoc = 95.0;
                    filteredSoc = 95.0;
                    shownLevel = 95;
                }
                // Short screen-on burst (90–240 s) or occasional longer session (20 min every 10th unlock)
                int onSec = (cycle % 10 == 9) ? 1200 : (90 + r.nextInt(151));
                double burstMa = trueScreenMa * (1.0 + r.nextGaussian() * 0.04);
                for (int s = 0; s < onSec; s++) {
                    trueSoc -= (burstMa / 3600.0) / (trueDisplayMah / 100.0);
                    filteredSoc += (trueSoc - filteredSoc) / tauSec;
                    int next = Math.max(0, (int) Math.floor(filteredSoc));
                    if (next < shownLevel) {
                        onPct += shownLevel - next;
                        shownLevel = next;
                    }
                }
                onMs += onSec * 1000L;
                onDur += onSec * 1000L;
                onMah += (burstMa * sensorGain) * (onSec / 3600.0);

                // Standby period (15 min): delayed fuel-gauge drops land here in screen_off!
                for (int s = 0; s < 900; s++) {
                    trueSoc -= (trueStandbyMa / 3600.0) / (trueDisplayMah / 100.0);
                    filteredSoc += (trueSoc - filteredSoc) / tauSec;
                    int next = Math.max(0, (int) Math.floor(filteredSoc));
                    if (next < shownLevel) {
                        shownLevel = next; // credited to screen_off, not screen_on
                    }
                }

                // Once >= 1 hour of screen-on data is collected, verify Full SoT is rock-steady (no cliff jumps!)
                if (onMs >= HOUR) {
                    Calc.Sot sot = Calc.sot(onMs, onMah, onDur, onPct, true, Settings.METHOD_MAH, perPctMah, 50);
                    long fullMs = Calc.timeLeftMs(100, reserveShare * 100.0, sot.pctPerHour);
                    double fullH = fullMs / (double) HOUR;
                    if (prevFullH > 0) {
                        double jumpPct = Math.abs(fullH - prevFullH) / prevFullH * 100.0;
                        maxJumpPct = Math.max(maxJumpPct, jumpPct);
                    }
                    prevFullH = fullH;
                }
            }

            Calc.Sot finalMah = Calc.sot(onMs, onMah, onDur, onPct, true, Settings.METHOD_MAH, perPctMah, 50);
            Calc.Sot finalPct = Calc.sot(onMs, onMah, onDur, onPct, true, Settings.METHOD_PCT, perPctMah, 50);
            double estMahH = Calc.timeLeftMs(100, reserveShare * 100.0, finalMah.pctPerHour) / (double) HOUR;
            double estPctH = Calc.timeLeftMs(100, reserveShare * 100.0, finalPct.pctPerHour) / (double) HOUR;
            double eMah = (estMahH - trueFullSotH) / trueFullSotH * 100.0;
            double ePct = (estPctH - trueFullSotH) / trueFullSotH * 100.0;
            mahErrSq += eMah * eMah;
            pctErrSq += ePct * ePct;
            assertFalse(Double.isNaN(finalMah.maPctRatio));
            ratioSum += finalMah.maPctRatio;
        }
        double rmsMah = Math.sqrt(mahErrSq / n);
        double rmsPct = Math.sqrt(pctErrSq / n);
        double meanRatio = ratioSum / n;
        String msg = "Short-unlock + 45s gauge-lag 150-phone SoT audit: mA RMS=" + rmsMah
                + "%, pct RMS=" + rmsPct + "%, mean mA/%=" + meanRatio + ", max step jump=" + maxJumpPct + "%";
        System.out.println(msg);
        assertTrue(msg, rmsMah < 1.5);
        assertTrue(msg, rmsMah < rmsPct);
        assertTrue(msg, meanRatio < 0.90);
        assertTrue(msg, maxJumpPct < 3.0);
    }
}
