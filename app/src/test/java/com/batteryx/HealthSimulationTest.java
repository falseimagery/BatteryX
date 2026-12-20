package com.batteryx;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * End-to-end Monte Carlo proof that the rewritten full-span 1 Hz Kalman {@link ChargeMeter} and
 * {@link Calc#evaluateHealthSessions} weighted-median pipeline recover true battery health accurately across
 * realistic phones, including heavy constant-voltage top-off tails before {@code BATTERY_STATUS_FULL},
 * post-full trickle charging, background gaps bridged by {@code CHARGE_COUNTER}, and sensor noise.
 */
public class HealthSimulationTest {
    static final int DESIGN = 5000;
    static final int MIN_CHARGE = 50;
    private static final long HOUR = 3_600_000L;

    static final class World {
        double gainSd = 0.01;
        double offsetSdMa = 8.0;
        double edgeJitter = 0.3;
        double gapChance = 0.15;
        /** Share of true full capacity absorbed during CV top-off at 100% before BATTERY_STATUS_FULL. */
        double cvTopOffTailPct = 8.0;
        /** Post-FULL trickle absorbed after BATTERY_STATUS_FULL (must be subtracted cleanly). */
        double postFullTrickleMah = 35.0;
    }

    private static double simulatePhoneError(World w, Random r) {
        double trueCap = DESIGN * (0.78 + 0.18 * r.nextDouble()); // 78%..96% real health
        double gain = 1.0 + r.nextGaussian() * w.gainSd;
        double offsetMa = r.nextGaussian() * w.offsetSdMa;
        int sessions = 5 + r.nextInt(5); // 5..9 charges in window
        List<Calc.HealthInput> inputs = new ArrayList<>();

        for (int i = 0; i < sessions; i++) {
            double startSoc = 12.0 + 25.0 * r.nextDouble(); // 12%..37%
            int startLvl = Math.max(5, Math.min(45, (int) Math.round(startSoc + r.nextGaussian() * w.edgeJitter)));
            boolean toFull = r.nextDouble() < 0.75;
            double endSoc = toFull ? 100.0 : (85.0 + 12.0 * r.nextDouble());
            int endLvl = toFull ? 100 : Math.min(99, (int) Math.round(endSoc + r.nextGaussian() * w.edgeJitter));
            if (endLvl - startLvl < MIN_CHARGE) {
                continue;
            }
            double totalChargeMah = trueCap * ((endSoc - startSoc) / 100.0);
            double tailMah = toFull ? Math.min(totalChargeMah * 0.25, trueCap * (w.cvTopOffTailPct / 100.0)) : 0.0;
            double mainMah = Math.max(50.0, totalChargeMah - tailMah);

            ChargeMeter m = new ChargeMeter();
            double ccStart = trueCap * (startSoc / 100.0);
            m.start(startLvl, ccStart);
            long t = 0;
            double cc = ccStart;
            double ccRateMa = 1800.0 + 1200.0 * r.nextDouble();
            int mainSec = Math.max(60, (int) Math.round(mainMah / ccRateMa * 3600.0));
            boolean hasGap = r.nextDouble() < w.gapChance;
            int gapStartSec = hasGap ? mainSec / 3 : -1;
            int gapDurSec = hasGap ? (60 + r.nextInt(240)) : 0;

            m.integrate(t, Math.round((gain * ccRateMa + offsetMa) * 1000.0), true, false,
                    startLvl, cc, DESIGN, false, false, 1);
            m.account(t, true, false);

            int mainEndLvl = toFull ? 100 : endLvl;
            for (int s = 1; s <= mainSec; s++) {
                t += 1000L;
                cc += ccRateMa / 3600.0;
                if (hasGap && s > gapStartSec && s < gapStartSec + gapDurSec) {
                    continue;
                }
                double measMa = gain * ccRateMa + offsetMa + r.nextGaussian() * 25.0;
                int lvl = startLvl + (int) Math.round((mainEndLvl - startLvl) * (s / (double) mainSec));
                m.integrate(t, Math.round(measMa * 1000.0), true, false, lvl, cc, DESIGN, false, false, 1);
                m.account(t, true, false);
                m.level(lvl);
            }

            if (toFull && tailMah > 0) {
                m.level(100);
                double tailMa = 700.0;
                int tailSec = Math.max(30, (int) Math.round(tailMah / tailMa * 3600.0));
                for (int s = 1; s <= tailSec; s++) {
                    t += 1000L;
                    cc += tailMa / 3600.0;
                    double measMa = gain * tailMa + offsetMa + r.nextGaussian() * 15.0;
                    m.integrate(t, Math.round(measMa * 1000.0), true, false, 100, cc, DESIGN, false, false, 1);
                    m.account(t, true, false);
                }
                m.onFullStatus(cc);
                // Post-FULL trickle (must be subtracted cleanly by topOffMah)
                double trickleMa = 70.0;
                int trickleSec = (int) Math.round(w.postFullTrickleMah / trickleMa * 3600.0);
                for (int s = 1; s <= trickleSec; s++) {
                    t += 1000L;
                    m.integrate(t, Math.round(trickleMa * 1000.0), true, false, 100, cc, DESIGN, false, false, 1);
                    m.account(t, true, false);
                }
            }

            ChargeMeter.ReconcileResult rec = m.reconcile(DESIGN, false, false, 1, cc);
            if (rec.finalCapacityMah > 0) {
                Calc.HealthInput in = new Calc.HealthInput();
                in.endWall = (i + 1L) * 24 * HOUR;
                in.startLevel = startLvl;
                in.endLevel = m.maxLevel;
                in.durMs = t;
                in.bypassMs = m.bypassMs;
                in.capacityMah = rec.finalCapacityMah;
                in.intCapacityMah = rec.integrationCapacityMah;
                in.ccStartMah = m.ccStartMah;
                in.ccEndMah = rec.ccUsedEndMah;
                inputs.add(in);
            }
        }

        Calc.HealthSessionResult res = Calc.evaluateHealthSessions(inputs, DESIGN, 1, false);
        if (Double.isNaN(res.healthPct)) {
            return Double.NaN;
        }
        double truePct = trueCap / DESIGN * 100.0;
        return res.healthPct - truePct;
    }

    /** Expected calibration error, % points: the phone-weighted mean |stated - actual| over bins. */
    static double ece(double[][] b) {
        double n = 0;
        double sum = 0;
        for (double[] row : b) {
            n += row[0];
            sum += row[0] * Math.abs(row[1] - row[2]);
        }
        return n > 0 ? sum / n : Double.NaN;
    }

    @Test
    public void fullSpanHealthIsUnbiasedAndAccurateAcrossRealisticPhones() {
        World w = new World();
        Random r = new Random(42L);
        double sum = 0;
        double sumSq = 0;
        int n = 0;
        for (int p = 0; p < 120; p++) {
            double err = simulatePhoneError(w, r);
            if (!Double.isNaN(err)) {
                sum += err;
                sumSq += err * err;
                n++;
            }
        }
        assertTrue("expected >= 100 phones evaluated, got " + n, n >= 100);
        double meanErr = sum / n;
        double rmsErr = Math.sqrt(sumSq / n);
        assertTrue("mean health bias too large: " + meanErr, Math.abs(meanErr) < 0.6);
        assertTrue("health RMS error too large: " + rmsErr, rmsErr < 2.0);
    }

    @Test
    public void heavyCvTopOffTailDoesNotUnderestimateHealth() {
        World w = new World();
        w.cvTopOffTailPct = 14.0; // Large 14% top-off at 100% before BATTERY_STATUS_FULL (where edge-only lost ~12%)
        w.postFullTrickleMah = 80.0; // Left plugged in after FULL
        Random r = new Random(7L);
        double sum = 0;
        int n = 0;
        for (int p = 0; p < 60; p++) {
            double err = simulatePhoneError(w, r);
            if (!Double.isNaN(err)) {
                sum += err;
                n++;
            }
        }
        assertTrue(n >= 50);
        double meanErr = sum / n;
        assertTrue("heavy CV tail caused systematic underestimate: " + meanErr, Math.abs(meanErr) < 0.7);
    }
}
