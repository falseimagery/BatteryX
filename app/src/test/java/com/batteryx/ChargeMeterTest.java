package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ChargeMeterTest {
    private static final int DESIGN = 4000;
    /** 2 A for 75 s per %: 41.67 mAh per %, 4,166.7 mAh per 100%. */
    private static final long MS_PER_PCT = 75_000;
    private static final double CAPACITY = 2000.0 * 75 / 3600 * 100;

    /**
     * A charge at 2 A from 20%, ticks every 5 s. Each level step lands 35 s into its %, on a tick, as the battery
     * broadcast does in the app (the change is credited the moment it arrives), so the edges are exact.
     */
    private static ChargeMeter charge(long gapFrom, long gapTo) {
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        int level = 20;
        for (long t = 0; t <= 60 * MS_PER_PCT; t += 5000) {
            if (t > gapFrom && t < gapTo) {
                continue; // the service missed these ticks
            }
            m.integrate(t, 2_000_000, true);
            m.account(t, true);
            int now = 20 + (int) ((t + MS_PER_PCT - 35_000) / MS_PER_PCT);
            if (now != level) {
                level = now;
                m.credit(t);
                m.account(t, true);
                m.level(level);
            }
        }
        return m;
    }

    @Test
    public void fullyCoveredChargeMeasuresTheCapacity() {
        ChargeMeter m = charge(-1, -1);
        assertEquals(1.0, m.edgeCoverage(), 1e-9);
        assertEquals(CAPACITY, m.capacity(DESIGN), 1e-6);
    }

    @Test
    public void smallGapIsRestored() {
        // 65 s unmeasured (over the 60 s limit, so discarded) in ~70 min between the edges: 1.5% missing.
        ChargeMeter m = charge(30 * MS_PER_PCT, 30 * MS_PER_PCT + 65_000);
        assertTrue(m.edgeCoverage() > 0.98 && m.edgeCoverage() < 1);
        assertTrue(m.edgeMah() / ((m.edgeTo - m.edgeFrom) / 100.0) < CAPACITY - 50); // the raw edge mAh reads low
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-9); // restored exactly: the current was steady
    }

    @Test
    public void largeGapVoidsTheEstimate() {
        ChargeMeter m = charge(30 * MS_PER_PCT, 30 * MS_PER_PCT + 300_000); // 5 min missing: over 2%
        assertTrue(m.edgeCoverage() < 0.98);
        assertEquals(-1, m.capacity(DESIGN), 0);
    }

    @Test
    public void adaptiveChargingPauseSplitsRunInsteadOfInflatingHealth() {
        // 20% -> 75% at 2 A, then a 4-hour Adaptive Charging pause at 75% where unmeasured sleep lost 150 mAh,
        // then 75% -> 95% (refilling the 150 mAh plus 20%). ChargeMeter must keep the clean 22% -> 74% span.
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        long t = 0;
        int level = 20;
        for (int pct = 21; pct <= 75; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            level = pct;
            m.credit(t);
            m.account(t, true);
            m.level(level);
        }
        // Pause for 4 hours (measuring = false)
        m.account(t, false);
        t += 4 * 3_600_000L;
        m.integrate(t, 0, true);
        m.account(t, false);
        // Resume charging: extra 270 s to refill 150 mAh lost during sleep before 76% lands, then 76% -> 95%
        m.account(t, true);
        for (int step = 0; step < 54; step++) {
            t += 5000;
            m.integrate(t, 2_000_000, true);
            m.account(t, true);
        }
        for (int pct = 76; pct <= 95; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            level = pct;
            m.credit(t);
            m.account(t, true);
            m.level(level);
        }
        assertEquals(22, m.edgeFrom);
        assertEquals(74, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);
    }

    @Test
    public void shortChargeWithoutTwoEdgesReportsNegativeOneActiveMs() {
        ChargeMeter m = new ChargeMeter();
        m.start(50);
        m.integrate(0, 2_000_000, true);
        m.account(0, true);
        m.integrate(5000, 2_000_000, true);
        m.account(5000, true);
        m.level(52); // sets edgeFrom/curFrom only; edgeTo stays -1
        assertEquals(-1, m.edgeActiveMs());
        assertEquals(-1, m.edgeCoveredMs());
    }

    @Test
    public void briefSleepPauseUnder60sCreditsNoPhantomCharge() {
        // 20% -> 50% at 2 A, then a 45 s thermal pause where wake lock is released (CPU sleeps, no ticks),
        // then resume 50% -> 80% at 2 A. Neither credit() nor the first post-resume tick may inject phantom
        // pre-pause charging current across the 45 s pause.
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        long t = 0;
        int level = 20;
        for (int pct = 21; pct <= 50; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            level = pct;
            m.credit(t);
            m.account(t, true);
            m.level(level);
        }
        // Thermal pause begins: status -> NOT_CHARGING, wake lock released
        m.credit(t);
        m.account(t, false);
        double masBeforePause = m.mas;

        // 45 s sleep (<= MAX_GAP_MS = 60 s) with zero ticks
        t += 45_000;

        // Charging resumes: status -> CHARGING
        boolean credited = m.credit(t);
        assertEquals(false, credited);
        assertEquals(masBeforePause, m.mas, 1e-9);
        m.account(t, true);

        // Continue 50% -> 80% at 2 A
        for (int pct = 51; pct <= 80; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            level = pct;
            m.credit(t);
            m.account(t, true);
            m.level(level);
        }
        assertEquals(22, m.edgeFrom);
        assertEquals(79, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);
    }

    @Test
    public void lowCoverageWiderRunDoesNotOverwriteValidRun() {
        // Run 1: clean 20% -> 50% (100% coverage, 27% span) -> valid capacity.
        ChargeMeter m = new ChargeMeter();
        long t = 0;
        m.start(20);
        m.integrate(t, 2_000_000, true);
        m.account(t, true);
        for (int pct = 21; pct <= 50; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        assertEquals(22, m.edgeFrom);
        assertEquals(49, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);

        // Long pause splits the run (> 60 s): pause starts at t, then 5 min pass while paused.
        m.account(t, false);
        t += 5 * 60_000L;
        m.account(t, false);
        m.integrate(t, 2_000_000, true);
        m.account(t, true);

        // Run 2: wider 50% -> 90% (37% span > 27%), but with a 3-minute unmeasured gap (< 98% coverage).
        for (int pct = 51; pct <= 90; pct++) {
            if (pct == 70) {
                t += 180_000L; // > MAX_GAP_MS gap inside run 2 drops coverage below 98%
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        // Run 1's valid estimate must remain intact instead of being destroyed by invalid Run 2.
        assertEquals(22, m.edgeFrom);
        assertEquals(49, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);
    }

    @Test
    public void netDrainStallRecoveryInjectsZeroPhantomChargeAndPreservesAnchor() {
        // Charge 20% -> 40% at 2 A, hit a 30 s net-drain stall (measuring=false, no integrate ticks during stall),
        // then recover directly with integrate() + account(true). Must add zero phantom charge across the 30 s stall
        // AND keep the fresh anchor so the next 5 s tick integrates cleanly.
        ChargeMeter m = new ChargeMeter();
        m.start(20);
        long t = 0;
        for (int pct = 21; pct <= 40; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        // Enter net-drain stall (emaMa < 0 -> measuring = false)
        m.account(t, false);
        double masBeforeStall = m.mas;

        // 30 s stall (< 60 s MAX_GAP_MS)
        t += 30_000;
        // First tick back at +2 A (Engine calls integrate before account on stall recovery)
        m.integrate(t, 2_000_000, true);
        m.account(t, true);
        assertEquals(masBeforeStall, m.mas, 1e-9);

        // Next tick 5 s later MUST integrate the 5 s at 2 A (anchor was preserved, not wiped by account(true))
        t += 5000;
        m.integrate(t, 2_000_000, true);
        m.account(t, true);
        assertEquals(masBeforeStall + 2000.0 * 5.0, m.mas, 1e-6);

        // Finish charging 40% -> 70% at 2 A (remaining 14 steps of 5 s for 41%, then 42%..70%)
        for (int step = 1; step < 15; step++) {
            t += 5000;
            m.integrate(t, 2_000_000, true);
            m.account(t, true);
        }
        m.credit(t);
        m.account(t, true);
        m.level(41);
        for (int pct = 42; pct <= 70; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        assertEquals(22, m.edgeFrom);
        assertEquals(69, m.edgeTo);
        assertEquals(1.0, m.edgeCoverage(), 1e-9);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);
    }

    @Test
    public void sameStartPercentLowCoverageRunDoesNotOverwriteEarlierValidRun() {
        // Run 1: clean 20% -> 40% (edgeFrom=22, edgeTo=39, 100% coverage).
        ChargeMeter m = new ChargeMeter();
        long t = 0;
        m.start(20);
        m.integrate(t, 2_000_000, true);
        m.account(t, true);
        for (int pct = 21; pct <= 40; pct++) {
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        assertEquals(22, m.edgeFrom);
        assertEquals(39, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);

        // Split run after pause where level drained back down to 20%, then Run 2 starts at 20% too (curFrom=22!)
        m.account(t, false);
        t += 5 * 60_000L;
        m.splitRun();
        m.level(20);
        m.integrate(t, 2_000_000, true);
        m.account(t, true);

        // Run 2 climbs 20% -> 60% (wider span, same edgeFrom=22!) but suffers a 5-min gap at 30% (< 98% coverage
        // before it ever reaches Run 1's span).
        for (int pct = 21; pct <= 60; pct++) {
            if (pct == 30) {
                t += 5 * 60_000L;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            for (int step = 0; step < 15; step++) {
                t += 5000;
                m.integrate(t, 2_000_000, true);
                m.account(t, true);
            }
            m.credit(t);
            m.account(t, true);
            m.level(pct);
        }
        // Run 1 MUST remain preserved even though Run 2 shared edgeFrom == 22.
        assertEquals(22, m.edgeFrom);
        assertEquals(39, m.edgeTo);
        assertEquals(CAPACITY, m.capacity(DESIGN), CAPACITY * 1e-6);
    }
}
