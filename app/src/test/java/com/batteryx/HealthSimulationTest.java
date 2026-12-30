package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Phones with a known battery, charged the way people do: unplugged at any moment, paused at a charge limit, drained
 * while plugged in, with readings missing. Every charge goes through the real {@link ChargeMeter}, {@link Reserve}
 * and {@link Calc#evaluateHealthSessions}, in the order the service calls them, and the health that comes out is
 * compared with the truth.
 *
 * <p>The phones show 100% before the battery is full: the display runs from 0 to 100% over the first part of the
 * charge, and the rest goes in while it stays at 100%. How large that rest is differs per phone.
 */
public class HealthSimulationTest {
    static final int DESIGN = 5000;
    private static final long DAY = 86_400_000L;

    /** When Android reports FULL. */
    static final int FULL_AT_100_SHOWN = 0;
    static final int FULL_AT_END = 1;
    static final int FULL_NEVER = 2;

    /** One phone and its current sensor. */
    static final class Phone {
        /** mAh between empty and the moment 100% shows, and the mAh the battery takes after that. */
        double shownMah = 4000;
        double restMah = 500;
        double fastMa = 2500;
        /** The charger stops here at the end of the taper. */
        double stopMa = 120;
        int full = FULL_AT_END;
        double gain = 1.0;
        double offsetMa;
        double noiseMa;
        Random random = new Random(1);

        double truePct() {
            return (shownMah + restMah) / DESIGN * 100.0;
        }
    }

    /** One charge in progress, second by second. */
    static final class Session {
        final Phone p;
        final ChargeMeter m = new ChargeMeter();
        long now = 1_000_000L;
        /** True charge in the battery (mAh). */
        double q;
        int level;
        boolean screenOn;
        /** The charger has finished: no more current flows. */
        boolean stopped;
        boolean ended;

        Session(Phone p, double startPct) {
            this.p = p;
            q = p.shownMah * startPct / 100.0;
            level = shown();
            m.start(level);
            m.configure(DESIGN, false, false);
            tick(0);
        }

        int shown() {
            return (int) Math.min(100, Math.floor(q / p.shownMah * 100.0 + 1e-9));
        }

        /** What the charger pushes at this state of charge. */
        double chargerMa() {
            if (stopped) {
                return 0;
            }
            double pct = q / p.shownMah * 100.0;
            if (pct < 80) {
                return p.fastMa;
            }
            if (pct < 100) {
                return p.fastMa + (0.35 * p.fastMa - p.fastMa) * (pct - 80) / 20.0;
            }
            // The rest goes in at a falling current until the charger stops.
            double left = p.shownMah + p.restMah - q;
            double ma = p.restMah <= 0 ? 0 : p.stopMa + (0.35 * p.fastMa - p.stopMa) * left / p.restMah;
            if (left <= 0 || ma <= p.stopMa) {
                stopped = true;
                return 0;
            }
            return ma;
        }

        void tick(double trueMa) {
            double ma = p.gain * trueMa + p.offsetMa + (p.noiseMa > 0 ? p.random.nextGaussian() * p.noiseMa : 0);
            boolean full = level >= 100
                    && (p.full == FULL_AT_100_SHOWN || (p.full == FULL_AT_END && stopped));
            if (!ended) {
                m.integrate(now, Math.round(ma * 1000), true, screenOn, -1);
                ended = m.trackEnd(now, ma, full);
            }
            m.account(now, !ended);
        }

        /** Passes one second at a true battery current; measured or not. */
        void second(double trueMa, boolean measured) {
            now += 1000;
            q += trueMa / 3600.0;
            int next = shown();
            if (next != level) {
                level = next;
                if (!ended) {
                    m.credit(now, level, -1);
                }
                m.level(level);
            }
            if (measured) {
                tick(trueMa);
            }
        }

        void chargeTo(double pct) {
            while (q < p.shownMah * pct / 100.0) {
                second(chargerMa(), true);
            }
        }

        void chargeFor(int seconds) {
            for (int i = 0; i < seconds; i++) {
                second(chargerMa(), true);
            }
        }

        /** Stays plugged in until the current stops, and well beyond. */
        void chargeToTheEnd() {
            chargeTo(100);
            for (int i = 0; i < 5 * 3600 && !stopped; i++) {
                second(chargerMa(), true);
            }
            chargeFor(15 * 60);
        }

        void unmeasured(int seconds) {
            for (int i = 0; i < seconds; i++) {
                second(chargerMa(), false);
            }
        }

        void drain(double ma, int seconds) {
            for (int i = 0; i < seconds; i++) {
                second(-ma, true);
            }
        }

        /** The phone holds at a charge limit: it sleeps, drops a percent now and then, and tops it up again. */
        void holdAtLimit(int topUps) {
            for (int i = 0; i < topUps; i++) {
                double before = q;
                for (int s = 0; s < 1800; s++) {
                    second(-p.shownMah * 0.011 * 3600 / 1800 / 1.0, false);
                }
                while (q < before) {
                    second(1500, true);
                }
            }
        }

        Db.Charge unplug(long end) {
            m.finish(now);
            ChargeMeter.Result r = m.result();
            Db.Charge ch = new Db.Charge();
            ch.id = end;
            ch.end = end;
            ch.startLevel = m.startLevel;
            ch.endLevel = m.maxLevel;
            ch.displayMah = r.displayMah;
            ch.measuredPct = r.measuredPct;
            ch.tailMah = r.tailMah;
            ch.complete = r.complete;
            ch.source = r.source;
            ch.endReason = r.endReason;
            return ch;
        }
    }

    static Calc.HealthSessionResult health(List<Db.Charge> charges, int minPct) {
        Reserve reserve = Reserve.learn(charges);
        reserve.applyAll(charges);
        List<Calc.HealthInput> in = new ArrayList<>();
        for (Db.Charge ch : charges) {
            if (!Stats.countsForHealth(ch, minPct) || !Calc.plausible(ch.capacity, DESIGN)) {
                continue;
            }
            Calc.HealthInput h = new Calc.HealthInput();
            h.id = ch.id;
            h.endWall = ch.end;
            h.measuredPct = ch.measuredPct;
            h.capacityMah = ch.capacity;
            h.displayMah = ch.displayMah;
            h.reserveKnown = ch.reserveKnown;
            in.add(h);
        }
        return Calc.evaluateHealthSessions(in, DESIGN, 1, false, reserve.charges);
    }

    private static Phone randomPhone(Random r) {
        Phone p = new Phone();
        double truth = DESIGN * (0.74 + 0.25 * r.nextDouble());
        double rest = 0.14 * r.nextDouble(); // 0..14% goes in after 100% shows
        p.shownMah = truth / (1 + rest);
        p.restMah = truth - p.shownMah;
        p.fastMa = 1500 + 3500 * r.nextDouble();
        p.stopMa = 60 + 140 * r.nextDouble();
        p.full = r.nextInt(3);
        p.gain = 1 + r.nextGaussian() * 0.01;
        p.offsetMa = r.nextGaussian() * 8;
        p.noiseMa = 60;
        p.random = r;
        return p;
    }

    /** A charge by someone who pays no attention to how BatteryX measures. */
    private static Db.Charge everydayCharge(Phone p, Random r, long end) {
        Session s = new Session(p, 5 + 40 * r.nextDouble());
        double trouble = r.nextDouble();
        double at = 50 + 20 * r.nextDouble();
        if (trouble < 0.15) {
            s.chargeTo(at);
            s.unmeasured(30 + r.nextInt(1500));
        } else if (trouble < 0.30) {
            s.chargeTo(at);
            s.drain(300 + 600 * r.nextDouble(), 300 + r.nextInt(900)); // gaming on the charger
        } else if (trouble < 0.40) {
            s.chargeTo(80.5);
            s.holdAtLimit(1 + r.nextInt(6));
        }
        double how = r.nextDouble();
        if (how < 0.35) {
            s.chargeTo(75 + 24 * r.nextDouble());
        } else if (how < 0.50) {
            s.chargeTo(100);
        } else if (how < 0.65) {
            s.chargeTo(100);
            s.chargeFor(60 + r.nextInt(1200));
        } else {
            s.chargeToTheEnd();
        }
        return s.unplug(end);
    }

    /** {health error, stated confidence} per phone, or null without a result. */
    private static double[] simulate(Random r, int charges) {
        Phone p = randomPhone(r);
        List<Db.Charge> list = new ArrayList<>();
        for (int i = 0; i < charges; i++) {
            list.add(everydayCharge(p, r, (i + 1) * DAY));
        }
        Calc.HealthSessionResult h = health(list, 50);
        return Double.isNaN(h.healthPct) ? null
                : new double[]{h.healthPct - p.truePct(), h.confidencePct, h.reserveKnown ? 1 : 0, h.confidenceTier};
    }

    @Test
    public void healthIsAccurateHoweverThePhoneIsCharged() {
        Random r = new Random(42);
        double sum = 0;
        double sumSq = 0;
        double stated = 0;
        int within = 0;
        int n = 0;
        int verified = 0;
        double worstVerified = 0;
        for (int i = 0; i < 300; i++) {
            double[] e = simulate(r, 10);
            if (e == null || e[2] == 0) {
                continue;
            }
            n++;
            sum += e[0];
            sumSq += e[0] * e[0];
            stated += e[1];
            within += Math.abs(e[0]) <= Calc.HEALTH_TOLERANCE_POINTS ? 1 : 0;
            if (e[3] == Calc.HEALTH_CONF_VERIFIED) {
                verified++;
                worstVerified = Math.max(worstVerified, Math.abs(e[0]));
            }
        }
        double rms = Math.sqrt(sumSq / n);
        double actual = 100.0 * within / n;
        String report = "phones " + n + ", bias " + sum / n + ", RMS " + rms + ", stated " + stated / n + "%, came true "
                + actual + "%, verified " + verified + " (worst " + worstVerified + ")";
        System.out.println("Health simulation: " + report);
        assertTrue(report, n >= 280);
        assertTrue(report, Math.abs(sum / n) < 0.5);
        assertTrue(report, rms < 1.5);
        // The confidence figure may be cautious, but never promise more than comes true.
        assertTrue(report, actual >= stated / n - 2.0);
        assertTrue(report, verified >= n / 2);
        assertTrue(report, worstVerified < 5.0);
    }

    @Test
    public void unplugMomentDoesNotChangeHealth() {
        for (int full : new int[]{FULL_AT_100_SHOWN, FULL_AT_END, FULL_NEVER}) {
            Phone p = new Phone(); // 90%: 80% shows, 10% goes in after 100%
            p.full = full;
            List<Db.Charge> history = new ArrayList<>();
            Session complete = new Session(p, 18);
            complete.chargeToTheEnd();
            history.add(complete.unplug(DAY));
            assertTrue(history.get(0).complete);

            for (int how = 0; how < 5; how++) {
                Session s = new Session(p, 18.6);
                if (how == 0) {
                    s.chargeTo(80);
                } else if (how == 1) {
                    s.chargeTo(90.3);
                } else {
                    s.chargeTo(100);
                    if (how == 3) {
                        s.chargeFor(600);
                    } else if (how == 4) {
                        s.chargeToTheEnd();
                    }
                }
                history.add(s.unplug((how + 2) * DAY));
            }
            Reserve.learn(history).applyAll(history);
            for (Db.Charge ch : history) {
                assertTrue(ch.reserveKnown);
                assertEquals("FULL mode " + full + ", ended at " + ch.endLevel + "%", 90.0,
                        ch.capacity / DESIGN * 100.0, 0.7);
            }
        }
    }

    @Test
    public void startLevelDoesNotChangeHealth() {
        Phone p = new Phone();
        for (double start : new double[]{3.2, 18.9, 40.5, 60.1, 78.7}) {
            Session s = new Session(p, start);
            s.chargeToTheEnd();
            Db.Charge ch = s.unplug(1);
            new Reserve().apply(ch);
            assertEquals("from " + start, 90.0, ch.capacity / DESIGN * 100.0, 0.7);
        }
    }

    @Test
    public void withoutACompleteChargeHealthIsNeverPresentedAsCertain() {
        Phone p = new Phone();
        List<Db.Charge> list = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            Session s = new Session(p, 15 + i);
            s.chargeTo(100);
            list.add(s.unplug((i + 1) * DAY));
        }
        Calc.HealthSessionResult h = health(list, 50);
        assertEquals(80.0, h.healthPct, 0.7); // what 0-100% shown holds; the last 10 points aren't measured
        assertEquals(Calc.HEALTH_CONF_CALIBRATING, h.confidenceTier);
        assertTrue(h.confidencePct <= Calc.HEALTH_CONF_NO_RESERVE_PCT);
        assertTrue(!Calc.healthTrusted(h.confidenceTier));
    }

    @Test
    public void changingHabitsIsNotWear() {
        // Three months until full, then three months unplugged at 90%: the battery never changed.
        Random r = new Random(5);
        Phone p = new Phone();
        p.noiseMa = 60;
        p.random = r;
        List<Db.Charge> list = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            Session s = new Session(p, 10 + 20 * r.nextDouble());
            if (i < 20) {
                s.chargeToTheEnd();
            } else {
                s.chargeTo(90.5);
            }
            list.add(s.unplug((i * 4L + 1) * DAY));
        }
        Reserve.learn(list).applyAll(list);
        double[] x = new double[list.size()];
        double[] y = new double[list.size()];
        for (int i = 0; i < x.length; i++) {
            x[i] = list.get(i).end;
            y[i] = list.get(i).capacity / DESIGN * 100.0;
        }
        Calc.LineFit fit = Calc.LineFit.ofRobust(x, y, null);
        assertTrue("slope " + fit.slopePerDay * 365, Math.abs(fit.slopePerDay * 365) < 1.5);
    }
}
