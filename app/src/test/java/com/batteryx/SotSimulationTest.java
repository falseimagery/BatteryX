package com.batteryx;

import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Random;

/**
 * Proof by simulation that the screen-on confidence means what it says.
 *
 * <p>Each simulated user has 120 days of screen-on sessions: their own typical drain, sessions that differ from
 * one another and days that differ from the day before, the odd heavy session (a game, navigation), and one of
 * four habits: steady, a weekend pattern, a slow drift, or a sudden change. Their current sensor has an offset;
 * the app's mAh per % comes from their discharges as the app pools them. At random moments in the last 30 days
 * the time the app shows and the confidence {@link SotBacktest} gives are taken from history up to that moment
 * alone, then judged against the future the simulation actually played out: did that much battery really last
 * within ±{@link Stats#SOT_TOLERANCE} of the time shown? Of moments shown "X% sure", X% should have been right.
 *
 * <p>main() prints the full report, with the previous version's model-based confidence for comparison.
 */
public class SotSimulationTest {
    private static final long MIN = 60_000L;
    private static final long HOUR = 3_600_000L;
    private static final long DAY = 86_400_000L;
    private static final long WINDOW = 7 * DAY;
    private static final long BACKTEST = 60 * DAY;
    private static final int DAYS = 120;
    private static final int EVAL_FROM = 70;
    private static final int EVAL_TO = 100;
    static final String[] HABITS = {"steady", "weekends", "drifting", "sudden change"};

    /** One evaluated moment. */
    static final class Moment {
        int habit;
        double stated;
        double previous;
        boolean right;
        /** The backtest's raw share right and its independent checks, behind stated. */
        double share;
        int independent;
    }

    /** A user's sessions in order, with what the app knew and what really happened. */
    static final class Life {
        int habit;
        int n;
        long[] end = new long[16384];
        double[] hours = new double[16384];
        double[] trueMah = new double[16384];
        double[] measuredMah = new double[16384];
        int[] level = new int[16384];
        double cap;
        double perPctEst;
        double conversionSd;

        void add(long e, double h, double trueM, double measured, int lvl) {
            if (n == end.length) {
                end = Arrays.copyOf(end, n * 2);
                hours = Arrays.copyOf(hours, n * 2);
                trueMah = Arrays.copyOf(trueMah, n * 2);
                measuredMah = Arrays.copyOf(measuredMah, n * 2);
                level = Arrays.copyOf(level, n * 2);
            }
            end[n] = e;
            hours[n] = h;
            trueMah[n] = trueM;
            measuredMah[n] = measured;
            level[n] = lvl;
            n++;
        }
    }

    static Life life(Random r, int habit) {
        Life lf = new Life();
        lf.habit = habit;
        lf.cap = 3800 + 1200 * r.nextDouble();
        double offset = r.nextGaussian() * 5;
        double base = 250 + 450 * r.nextDouble();
        double perDay = 30 + 60 * r.nextDouble();
        double medianMin = 1.5 + 4.5 * r.nextDouble();
        double sessionSd = 0.25 + 0.45 * r.nextDouble();
        double standbyMa = 8 + 10 * r.nextDouble();
        double soc = 100;
        double rechargeAt = 15 + 15 * r.nextDouble();
        double dayLog = 0;
        // The app's discharge pool, over days 40-70: measured mAh, hours and displayed % of each stretch.
        double poolMah = 0;
        double poolHours = 0;
        double poolPct = 0;
        int poolRuns = 0;
        double stretchMah = 0;
        double stretchHours = 0;
        int stretchFrom = 100;
        for (int d = 0; d < DAYS; d++) {
            dayLog = 0.6 * dayLog + r.nextGaussian() * 0.15;
            double habitFactor = habit == 1 && (d % 7 == 5 || d % 7 == 6) ? 1.35
                    : habit == 2 ? Math.pow(1.006, d)
                    : habit == 3 && d >= 85 ? 1.45 : 1;
            int count = poisson(r, perDay);
            double[] starts = new double[count];
            for (int i = 0; i < count; i++) {
                starts[i] = 7 + 17 * r.nextDouble();
            }
            Arrays.sort(starts);
            double clock = d * 24.0; // hours since the start
            for (int i = 0; i < count; i++) {
                double start = Math.max(d * 24.0 + starts[i], clock);
                double dur = Math.min(3, Math.max(5.0 / 3600, medianMin / 60 * Math.exp(r.nextGaussian() * 1.1)));
                if (start + dur > (d + 1) * 24.0) {
                    break;
                }
                // Screen off since the last session.
                double off = start - clock;
                soc -= standbyMa * off / lf.cap * 100;
                stretchMah += (standbyMa + offset) * off;
                stretchHours += off;
                double factor = Math.exp(dayLog + r.nextGaussian() * sessionSd - sessionSd * sessionSd / 2);
                if (r.nextDouble() < 0.05) {
                    factor *= 2.5;
                }
                double ma = base * habitFactor * factor;
                double used = ma * dur;
                soc -= used / lf.cap * 100;
                stretchMah += (ma + offset) * dur;
                stretchHours += dur;
                clock = start + dur;
                int shown = (int) Math.max(0, Math.min(100, Math.round(soc)));
                lf.add((long) (clock * HOUR), dur, used, (ma + offset) * dur, shown);
                if (soc < rechargeAt) {
                    if (d >= 40 && d < EVAL_FROM) {
                        poolMah += stretchMah;
                        poolHours += stretchHours;
                        poolPct += stretchFrom - shown;
                        poolRuns++;
                    }
                    soc = 100;
                    stretchMah = 0;
                    stretchHours = 0;
                    stretchFrom = 100;
                }
            }
        }
        // mAh per % as the app has it, and its uncertainty as Stats.conversionSd works it out: the step bound,
        // and the offset the health cross-check implies (a charge at ~2 A measured with ~0.6% random error).
        lf.perPctEst = poolMah / poolPct;
        double step = Calc.stepUncertainty(poolRuns, poolPct);
        double chargeCap = lf.cap * (1 + offset / 2000 + r.nextGaussian() * 0.006);
        double diff = (chargeCap - lf.perPctEst * 100) / chargeCap;
        double dischargeMa = poolMah / poolHours;
        double offsetMa = -diff / (1 / dischargeMa - 1 / 2000.0); // as Calc.health estimates it
        double onMa = base + offset;
        lf.conversionSd = Math.hypot(step, Math.abs(offsetMa * (1 / dischargeMa - 1 / onMa)));
        return lf;
    }

    static List<Moment> run(int users, int momentsEach, long seed) {
        Random r = new Random(seed);
        List<Moment> out = new ArrayList<>();
        for (int u = 0; u < users; u++) {
            int habit = u % HABITS.length;
            Life lf = life(r, habit);
            for (int m = 0; m < momentsEach; m++) {
                Moment mo = moment(lf, r);
                if (mo != null) {
                    out.add(mo);
                }
            }
        }
        return out;
    }

    /** A random moment of use in the evaluation days: what the app shows, and whether it came true. */
    static Moment moment(Life lf, Random r) {
        long from = EVAL_FROM * DAY;
        long to = EVAL_TO * DAY;
        int k;
        int tries = 0;
        do {
            k = r.nextInt(lf.n);
        } while ((lf.end[k] < from || lf.end[k] >= to) && ++tries < 1000);
        if (tries >= 1000 || lf.level[k] < 5) {
            return null;
        }
        long now = lf.end[k];
        int level = lf.level[k];
        double wx = 0;
        double wy = 0;
        double sxx = 0;
        double syy = 0;
        double sxy = 0;
        for (int i = k; i >= 0 && lf.end[i] >= now - WINDOW; i--) {
            double x = lf.hours[i];
            double y = lf.measuredMah[i];
            wx += x;
            wy += y;
            sxx += x * x;
            syy += y * y;
            sxy += x * y;
        }
        if (wx < 3.0 / 60) {
            return null;
        }
        double perHour = wy / wx / lf.perPctEst; // % per screen-on hour, as Calc.sot gives it
        double shown = level / perHour;
        // What really happened: screen-on hours until that much of the true battery was used by screen-on use.
        double target = level / 100.0 * lf.cap;
        double used = 0;
        double lasted = 0;
        int i = k + 1;
        for (; i < lf.n && used + lf.trueMah[i] < target; i++) {
            used += lf.trueMah[i];
            lasted += lf.hours[i];
        }
        if (i >= lf.n) {
            return null;
        }
        lasted += (target - used) / lf.trueMah[i] * lf.hours[i];
        Moment mo = new Moment();
        mo.habit = lf.habit;
        mo.right = Math.abs(shown / lasted - 1) <= Stats.SOT_TOLERANCE;
        int n = k + 1;
        SotBacktest.Result b = SotBacktest.run(Arrays.copyOf(lf.end, n), Arrays.copyOf(lf.hours, n),
                Arrays.copyOf(lf.measuredMah, n), now - BACKTEST, WINDOW, 3.0 / 60, 1e-9, level * lf.perPctEst,
                lf.conversionSd, Stats.SOT_TOLERANCE);
        mo.stated = b.confidencePct;
        mo.share = b.hitFraction;
        mo.independent = b.independent;
        mo.previous = previous(wx, wy, sxx, syy, sxy, lf.conversionSd);
        return Double.isNaN(mo.stated) ? null : mo;
    }

    /** The previous version: the window rate's own standard error (ratio estimator), t on it. */
    static double previous(double sx, double sy, double sxx, double syy, double sxy, double conversion) {
        double nEff = sx * sx / sxx;
        if (nEff < 1.0001) {
            return Double.NaN;
        }
        double rate = sy / sx;
        double residual = Math.max(0, syy - 2 * rate * sxy + rate * rate * sxx);
        double relSe = Math.sqrt(residual / (sx * sx) * nEff / (nEff - 1)) / rate;
        return 100 * Calc.confidence(Stats.SOT_TOLERANCE, relSe, nEff - 1, conversion);
    }

    private static int poisson(Random r, double mean) {
        double l = Math.exp(-mean);
        int k = 0;
        double p = 1;
        do {
            k++;
            p *= r.nextDouble();
        } while (p > l);
        return k - 1;
    }

    // ---------------------------------------------------------------- calibration

    /** 10-point bins: wider ones can average an optimistic stretch away against a cautious one. */
    static final double[] BINS = {0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100.0001};

    /** Per confidence bin: {moments, mean stated %, % that came true}; habit -1 for all. */
    static double[][] calibration(List<Moment> list, boolean previous, int habit) {
        double[][] b = new double[BINS.length - 1][3];
        for (Moment m : list) {
            double stated = previous ? m.previous : m.stated;
            if (Double.isNaN(stated) || (habit >= 0 && m.habit != habit)) {
                continue;
            }
            for (int i = 0; i < b.length; i++) {
                if (stated >= BINS[i] && stated < BINS[i + 1]) {
                    b[i][0]++;
                    b[i][1] += stated;
                    b[i][2] += m.right ? 100 : 0;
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

    // ---------------------------------------------------------------- the proof the build runs

    @Test
    public void confidenceIsCalibrated() {
        List<Moment> list = run(160, 15, 3);
        double[][] b = calibration(list, false, -1);
        double ece = HealthSimulationTest.ece(b);
        assertTrue("ECE " + ece, ece <= 5);
        for (double[] row : b) {
            if (row[0] >= 150) {
                double se = Math.sqrt(row[2] * (100 - row[2]) / row[0]);
                assertTrue("bin " + row[1] + " -> " + row[2], Math.abs(row[1] - row[2]) <= 3 * se + 3);
            }
        }
    }

    @Test
    public void earlyDaysConfidenceAppearsQuicklyAndNeverOverstates() {
        // Fresh-install window: Days 2–14. With the old 4-window-independent rule, 0% of users got a score here.
        // Verify that early confidence unlocks rapidly (majority of Days 2–14 moments) and never overstates
        // real accuracy (mean stated confidence <= mean actual hit rate + 3 pts).
        Random r = new Random(17);
        int eligible = 0;
        int shown = 0;
        double sumStated = 0;
        double sumRight = 0;
        for (int u = 0; u < 120; u++) {
            Life lf = life(r, u % HABITS.length);
            for (int m = 0; m < 10; m++) {
                long from = 2 * DAY;
                long to = 14 * DAY;
                int k;
                int tries = 0;
                do {
                    k = r.nextInt(lf.n);
                } while ((lf.end[k] < from || lf.end[k] >= to) && ++tries < 1000);
                if (tries >= 1000 || lf.level[k] < 15) {
                    continue;
                }
                long now = lf.end[k];
                int level = lf.level[k];
                double wx = 0;
                double wy = 0;
                for (int i = k; i >= 0 && lf.end[i] >= now - WINDOW; i--) {
                    wx += lf.hours[i];
                    wy += lf.measuredMah[i];
                }
                if (wx < 3.0 / 60) {
                    continue;
                }
                double perHour = wy / wx / lf.perPctEst;
                double shownHrs = level / perHour;
                double target = level / 100.0 * lf.cap;
                double used = 0;
                double lasted = 0;
                int i = k + 1;
                for (; i < lf.n && used + lf.trueMah[i] < target; i++) {
                    used += lf.trueMah[i];
                    lasted += lf.hours[i];
                }
                if (i >= lf.n) {
                    continue;
                }
                lasted += (target - used) / lf.trueMah[i] * lf.hours[i];
                boolean right = Math.abs(shownHrs / lasted - 1) <= Stats.SOT_TOLERANCE;
                eligible++;
                int n = k + 1;
                SotBacktest.Result b = SotBacktest.run(Arrays.copyOf(lf.end, n), Arrays.copyOf(lf.hours, n),
                        Arrays.copyOf(lf.measuredMah, n), now - BACKTEST, WINDOW, 3.0 / 60, 1e-9,
                        level * lf.perPctEst, 15.0 * lf.perPctEst, lf.conversionSd, Stats.SOT_TOLERANCE);
                if (!Double.isNaN(b.confidencePct)) {
                    shown++;
                    sumStated += b.confidencePct;
                    sumRight += right ? 100.0 : 0.0;
                }
            }
        }
        double coverage = 100.0 * shown / Math.max(1, eligible);
        double meanStated = sumStated / Math.max(1, shown);
        double meanRight = sumRight / Math.max(1, shown);
        assertTrue("expected >= 65% early coverage on Days 2-14, was " + coverage + "%", coverage >= 65.0);
        assertTrue("early confidence overstated accuracy: stated=" + meanStated + "% actual=" + meanRight + "%",
                meanStated <= meanRight + 3.0);
    }

    // ---------------------------------------------------------------- the full report

    public static void main(String[] args) {
        int users = args.length > 0 ? Integer.parseInt(args[0]) : 800;
        List<Moment> list = run(users, 25, 42);
        System.out.println("=== Screen-on time: " + list.size() + " moments from " + users + " simulated users");
        print("This version (backtested), all habits", calibration(list, false, -1));
        for (int h = 0; h < HABITS.length; h++) {
            print("This version, " + HABITS[h], calibration(list, false, h));
        }
        print("Previous version (model-based), all habits", calibration(list, true, -1));
        int right = 0;
        for (Moment m : list) {
            right += m.right ? 1 : 0;
        }
        System.out.printf(Locale.ROOT, "Times shown within ±%.0f%% of what really happened: %.1f%%%n",
                Stats.SOT_TOLERANCE * 100, 100.0 * right / list.size());
    }

    static void print(String title, double[][] b) {
        System.out.printf(Locale.ROOT, "%s: calibration error %.1f points%n", title, HealthSimulationTest.ece(b));
        System.out.println("   stated    moments  said (avg)  came true");
        for (int i = 0; i < b.length; i++) {
            if (b[i][0] > 0) {
                System.out.printf(Locale.ROOT, "   %3.0f-%3.0f%%  %6.0f   %7.1f%%   %7.1f%%%n", BINS[i],
                        Math.min(100, BINS[i + 1]), b[i][0], b[i][1], b[i][2]);
            }
        }
    }
}
