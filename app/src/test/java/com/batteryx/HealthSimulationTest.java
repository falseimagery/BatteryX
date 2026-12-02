package com.batteryx;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Proof by simulation that the health figure is right and that its confidence means what it says.
 *
 * <p>Every simulated phone has a known battery: its true capacity, its current sensor's gain error and offset,
 * its fuel gauge's jitter where each displayed % begins, the odd stretch the service missed. Its charges run
 * second by second through the app's own {@link ChargeMeter} (CC then CV taper, a wandering system load, a
 * reading every 5 s, the level change credited the moment it lands); its discharges are pooled the way the app
 * pools them; {@link Calc#health} then gives the health and confidence the app would show. Over thousands of
 * phones the claims meet the truth: of phones shown "X% sure (±2)", X% should really be within 2 points.
 *
 * <p>main() prints the full report, with the two earlier versions' confidence on the same phones for comparison.
 */
public class HealthSimulationTest {
    static final int DESIGN = 4500;
    static final int MIN_CHARGE = 50;
    private static final long HOUR = 3_600_000L;

    /** The world a phone lives in. */
    static final class World {
        final String name;
        /** Current sensor gain error and offset across phones (1 SD). */
        double gainSd = 0.01;
        double offsetSdMa = 8;
        /**
         * How the offset acts. Signed (the usual sensor fault): it is in the signed reading, so it raises the
         * charge the app integrates and lowers the discharge magnitude. Otherwise it raises both.
         */
        boolean signedOffset = true;
        /** Jitter of the true state of charge at which each displayed % begins (1 SD, %-points). */
        double edgeJitter = 0.3;
        /** Chance a charge has a stretch of 61 s to 6 min the service missed. */
        double gapChance = 0.15;
        /** True state of charge at which the display shows 0% and 100%. */
        double displayFrom = 0;
        double displayTo = 100;

        World(String name) {
            this.name = name;
        }
    }

    /** One phone's figure as the app shows it, by this version and the two before, against its truth. */
    static final class Phone {
        int charges;
        double truth;
        double now = Double.NaN;
        double nowError;
        double previous = Double.NaN;
        double previousError;
        double original = Double.NaN;
    }

    static List<Phone> run(World w, int phones, long seed) {
        Random r = new Random(seed);
        List<Phone> out = new ArrayList<>();
        for (int p = 0; p < phones; p++) {
            Phone ph = phone(w, r);
            if (ph != null) {
                out.add(ph);
            }
        }
        return out;
    }

    /** A phone's lifetime in the health window: 1 to 14 charges, each after a discharge. */
    static Phone phone(World w, Random r) {
        double cap = DESIGN * (0.80 + 0.20 * r.nextDouble());
        double gain = 1 + r.nextGaussian() * w.gainSd;
        double offset = r.nextGaussian() * w.offsetSdMa;
        int n = 1 + r.nextInt(14);
        List<double[]> now = new ArrayList<>();
        List<double[]> old = new ArrayList<>();
        double dischargeMah = 0;
        double dischargePct = 0;
        double dischargeHours = 0;
        double edgeMah = 0;
        double edgeHours = 0;
        int runs = 0;
        for (int i = 0; i < n; i++) {
            // The discharge before it: pooled as one unbroken run, as the app pools a trusted gauge's segments.
            double from = 80 + 20 * r.nextDouble();
            double to = 10 + 30 * r.nextDouble();
            double[] th = thresholds(w, r);
            double mah = cap * (from - to) / 100;
            double hours = mah / (80 + 220 * r.nextDouble());
            dischargeMah += gain * mah + (w.signedOffset ? -offset : offset) * hours;
            dischargePct += shown(th, 0, from) - shown(th, 0, to);
            dischargeHours += hours;
            runs++;
            double[] c = charge(w, r, cap, gain, offset);
            if (c[1] >= MIN_CHARGE) {
                if (c[0] > 0) {
                    now.add(new double[]{c[0], c[1]});
                    edgeMah += c[3];
                    edgeHours += c[4];
                }
                if (c[2] > 0) {
                    old.add(new double[]{c[2], c[1]});
                }
            }
        }
        Phone ph = new Phone();
        ph.charges = now.size();
        ph.truth = cap / DESIGN * 100;
        double cross = Calc.dischargeCapacity(dischargeMah, dischargePct, DESIGN);
        double crossSd = Calc.stepUncertainty(runs, dischargePct);
        if (!now.isEmpty()) {
            Calc.Health h = Calc.health(col(now, 0), col(now, 1), DESIGN, 2.0, cross, crossSd, edgeMah / edgeHours,
                    dischargeMah / dischargeHours);
            ph.now = h.confidencePct;
            ph.nowError = h.capacityMah / DESIGN * 100 - ph.truth;
        }
        if (!old.isEmpty()) {
            // The version before: no cross-check (only the 1% calibration), the 90% whole-charge rule.
            double[] caps = col(old, 0);
            double[] wts = col(old, 1);
            double mean = Calc.health(caps, wts, DESIGN, 2.0, -1, 0, Double.NaN, Double.NaN).capacityMah;
            ph.previous = Calc.health(caps, wts, DESIGN, 2.0, mean, 0, Double.NaN, Double.NaN).confidencePct;
            ph.previousError = mean / DESIGN * 100 - ph.truth;
            ph.original = original(caps, wts);
        }
        return ph.charges == 0 && old.isEmpty() ? null : ph;
    }

    /**
     * One charge, second by second. @return {capacity by the app's rule (-1: rejected), % gained, capacity by
     * the earlier rule (whole-charge coverage of 90%, no restoring), mAh and measured hours between the edges}
     */
    static double[] charge(World w, Random r, double cap, double gain, double offset) {
        double[] th = thresholds(w, r);
        double soc = 10 + 30 * r.nextDouble();
        double target = 85 + 15 * r.nextDouble();
        double cc = 1500 + 2000 * r.nextDouble();
        double cv = 65 + 15 * r.nextDouble();
        long gapFrom = r.nextDouble() < w.gapChance ? (long) (r.nextDouble() * HOUR) : -1;
        long gapTo = gapFrom + 61_000 + (long) (r.nextDouble() * 300_000);
        int level = shown(th, 0, soc);
        int start = level;
        ChargeMeter m = new ChargeMeter();
        m.start(level);
        double load = 0;
        long t = 0;
        for (; t < 8 * HOUR; t += 1000) {
            double charger = soc < cv ? cc : Math.max(120, cc * Math.exp(-(soc - cv) / 12.0));
            load = 0.98 * load + r.nextGaussian() * 30; // the phone's own use wanders around ±150 mA
            double battery = charger - load;
            boolean missed = gapFrom >= 0 && t > gapFrom && t < gapTo;
            if (t % 5000 == 0 && !missed) {
                m.integrate(t, Math.round((gain * battery + offset + r.nextGaussian() * 15) * 1000), true);
                m.account(t, true);
            }
            int now = shown(th, level, soc);
            if (now != level) {
                level = now;
                m.credit(t);
                m.account(t, true);
                m.level(level);
            }
            if (soc >= target || level >= 100) {
                break;
            }
            soc += battery / 3600.0 / cap * 100.0;
        }
        m.credit(t);
        m.account(t, false);
        double oldCap = m.activeMs > 0 && m.coveredMs >= 0.9 * m.activeMs
                ? Calc.edgeCapacity(m.edgeFrom, m.edgeFromMas, m.edgeTo, m.edgeToMas, DESIGN) : -1;
        double edgeHours = (m.edgeToActiveMs - m.edgeFromActiveMs) / (double) HOUR;
        return new double[]{m.capacity(DESIGN), level - start, oldCap, m.edgeMah(), edgeHours};
    }

    /** True state of charge at which each displayed % begins, jittered, never decreasing. */
    static double[] thresholds(World w, Random r) {
        double[] th = new double[101];
        th[0] = Double.NEGATIVE_INFINITY;
        for (int k = 1; k <= 100; k++) {
            th[k] = w.displayFrom + (w.displayTo - w.displayFrom) * (k - 0.5) / 100 + r.nextGaussian() * w.edgeJitter;
            th[k] = Math.max(th[k], th[k - 1] + 0.01);
        }
        return th;
    }

    /** The displayed level for a true state of charge, never below from. */
    static int shown(double[] th, int from, double soc) {
        int k = Math.max(0, from);
        while (k < 100 && soc >= th[k + 1]) {
            k++;
        }
        return k;
    }

    /** The first version: Student's t on the charges' own scatter alone, from two charges. */
    static double original(double[] caps, double[] w) {
        if (caps.length < 2) {
            return Double.NaN;
        }
        double sw = 0;
        double sw2 = 0;
        double swx = 0;
        for (int i = 0; i < caps.length; i++) {
            sw += w[i];
            sw2 += w[i] * w[i];
            swx += w[i] * caps[i];
        }
        double m = swx / sw;
        double ss = 0;
        for (int i = 0; i < caps.length; i++) {
            ss += w[i] * (caps[i] - m) * (caps[i] - m);
        }
        double nEff = sw * sw / sw2;
        double se = Math.sqrt(ss / sw * nEff / (nEff - 1) / nEff) / DESIGN * 100;
        return se == 0 ? 100 : 100 * TDist.central(2.0 / se, nEff - 1);
    }

    private static double[] col(List<double[]> rows, int c) {
        double[] out = new double[rows.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = rows.get(i)[c];
        }
        return out;
    }

    // ---------------------------------------------------------------- calibration

    static final double[] BINS = {0, 50, 70, 80, 90, 95, 100.0001};

    /** Per confidence bin: {phones, mean stated %, % really within ±2}. */
    static double[][] calibration(List<Phone> phones, int version) {
        double[][] b = new double[BINS.length - 1][3];
        for (Phone p : phones) {
            double stated = version == 0 ? p.now : version == 1 ? p.previous : p.original;
            double error = version == 0 ? p.nowError : p.previousError;
            if (Double.isNaN(stated)) {
                continue;
            }
            for (int i = 0; i < b.length; i++) {
                if (stated >= BINS[i] && stated < BINS[i + 1]) {
                    b[i][0]++;
                    b[i][1] += stated;
                    b[i][2] += Math.abs(error) <= 2 ? 100 : 0;
                }
            }
        }
        for (double[] row : b) {
            if (row[0] > 0) {
                row[1] /= row[0];
                row[2] /= row[0];
            }
        }
        return b;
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

    // ---------------------------------------------------------------- the proof the build runs

    /**
     * What is claimed: within its one assumption (a 1% gain error), whichever way the sensor's offset acts, the
     * confidence never says more than it delivers beyond sampling noise. It errs cautious: by up to ~25 points
     * below 70% (phones with one or two charges, where the prior speaks for the scatter not yet seen), by at most
     * 10 above.
     */
    @Test
    public void confidenceIsCalibratedWithinItsAssumptions() {
        for (boolean signed : new boolean[]{true, false}) {
            World w = new World("realistic");
            w.signedOffset = signed;
            double[][] b = calibration(run(w, 1500, 1), 0);
            assertTrue("ECE " + ece(b), ece(b) <= 7);
            for (double[] row : b) {
                if (row[0] >= 150) {
                    double se = Math.sqrt(row[2] * (100 - row[2]) / row[0]);
                    assertTrue("over: bin " + row[1] + " -> " + row[2], row[1] - row[2] <= 3 * se + 2);
                    assertTrue("under: bin " + row[1] + " -> " + row[2], row[2] - row[1] <= (row[1] < 70 ? 30 : 10));
                }
            }
        }
    }

    /**
     * Large offsets are what the cross-check is for: whichever way they act, it must not overstate, where the
     * version without the cross-check failed.
     */
    @Test
    public void crossCheckHandlesLargeOffsets() {
        for (boolean signed : new boolean[]{true, false}) {
            World w = new World("offsets");
            w.offsetSdMa = 25;
            w.signedOffset = signed;
            List<Phone> phones = run(w, 1500, 4);
            double[][] b = calibration(phones, 0);
            assertTrue("ECE " + ece(b), ece(b) <= 6);
            for (double[] row : b) {
                if (row[0] >= 150) {
                    double se = Math.sqrt(row[2] * (100 - row[2]) / row[0]);
                    assertTrue("over: bin " + row[1] + " -> " + row[2], row[1] - row[2] <= 3 * se + 2);
                }
            }
            assertTrue(ece(calibration(phones, 1)) > 10);
        }
    }

    @Test
    public void healthIsUnbiased() {
        double sum = 0;
        int n = 0;
        for (Phone p : run(new World("realistic"), 600, 2)) {
            if (!Double.isNaN(p.nowError) && p.charges > 0) {
                sum += p.nowError;
                n++;
            }
        }
        assertTrue("bias " + sum / n, Math.abs(sum / n) < 0.25); // health points
    }

    // ---------------------------------------------------------------- the full report

    public static void main(String[] args) {
        World realistic = new World("Realistic: 1% gain SD, 8 mA offset SD in the signed reading, 0.3-point gauge"
                + " jitter, 15% charges with gaps");
        World perfect = new World("Perfect sensor: no gain error, no offset");
        perfect.gainSd = 0;
        perfect.offsetSdMa = 0;
        World worseGain = new World("Beyond the assumption: 2.5% gain SD (the app assumes 1%)");
        worseGain.gainSd = 0.025;
        World bigOffset = new World("Large offsets: 25 mA SD");
        bigOffset.offsetSdMa = 25;
        World sameDir = new World("Realistic, but the offset raises charge and discharge readings alike");
        sameDir.signedOffset = false;
        World bigSame = new World("Large offsets raising both readings: 25 mA SD");
        bigSame.offsetSdMa = 25;
        bigSame.signedOffset = false;
        World mapped = new World("Blind spot: display's 0-100% spans only 3-97% of the cell");
        mapped.displayFrom = 3;
        mapped.displayTo = 97;
        int phones = args.length > 0 ? Integer.parseInt(args[0]) : 4000;
        for (World w : new World[]{realistic, sameDir, perfect, bigOffset, bigSame, worseGain, mapped}) {
            List<Phone> list = run(w, phones, 42);
            report(w, list);
        }
    }

    static void report(World w, List<Phone> list) {
        System.out.println("\n=== " + w.name + " (" + list.size() + " phones)");
        String[] names = {"This version", "Previous version", "Original version"};
        for (int v = 0; v < 3; v++) {
            double[][] b = calibration(list, v);
            System.out.printf(Locale.ROOT, "%s: calibration error %.1f points%n", names[v], ece(b));
            System.out.println("   stated    phones   said (avg)   really within ±2");
            for (int i = 0; i < b.length; i++) {
                if (b[i][0] > 0) {
                    System.out.printf(Locale.ROOT, "   %3.0f-%3.0f%%  %6.0f   %8.1f%%   %8.1f%%%n", BINS[i],
                            Math.min(100, BINS[i + 1]), b[i][0], b[i][1], b[i][2]);
                }
            }
        }
        double sum = 0;
        double sq = 0;
        double sumOld = 0;
        double sqOld = 0;
        int n = 0;
        for (Phone p : list) {
            if (p.charges > 0 && !Double.isNaN(p.previous)) {
                sum += p.nowError;
                sq += p.nowError * p.nowError;
                sumOld += p.previousError;
                sqOld += p.previousError * p.previousError;
                n++;
            }
        }
        System.out.printf(Locale.ROOT, "Health error, points: this version mean %+.2f RMS %.2f; previous mean %+.2f RMS %.2f%n",
                sum / n, Math.sqrt(sq / n), sumOld / n, Math.sqrt(sqOld / n));
    }
}
