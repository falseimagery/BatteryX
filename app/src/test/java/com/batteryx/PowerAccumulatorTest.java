package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class PowerAccumulatorTest {
    @Test
    public void constantCurrentIntegratesExactly() {
        PowerAccumulator a = new PowerAccumulator();
        assertFalse(a.onTick(0, 1_000_000)); // first tick only anchors
        assertTrue(a.onTick(1000, 1_000_000)); // 1 A for 1 s
        assertEquals(1000, a.addedMs);
        assertEquals(1000.0, a.addedMas, 1e-9);
    }

    @Test
    public void rampUsesTheTrapezoid() {
        PowerAccumulator a = new PowerAccumulator();
        a.onTick(0, 1_000_000);
        assertTrue(a.onTick(1000, 3_000_000)); // 1 A rising to 3 A over 1 s is 2 A·s, not 3
        assertEquals(2000.0, a.addedMas, 1e-9);
    }

    @Test
    public void discardsTimeSkips() {
        PowerAccumulator a = new PowerAccumulator();
        a.onTick(0, 500_000);
        assertFalse(a.onTick(PowerAccumulator.MAX_GAP_MS + 1, 500_000)); // deep sleep: unmeasured
        assertTrue(a.onTick(PowerAccumulator.MAX_GAP_MS + 1001, 500_000)); // and measuring resumes
    }

    @Test
    public void skippedIntervalStaysUnmeasured() {
        PowerAccumulator a = new PowerAccumulator();
        a.onTick(0, 1_000_000);
        a.skip(1000); // a reading that couldn't be trusted
        assertFalse(a.onStateChanged(1500)); // nothing fresh to credit
        assertTrue(a.onTick(2500, 2_000_000));
        assertEquals(1000, a.addedMs); // only from the state change on, with the new reading alone
        assertEquals(2000.0, a.addedMas, 1e-9);
    }

    @Test
    public void stateChangeCreditsThePartialInterval() {
        PowerAccumulator a = new PowerAccumulator();
        a.onTick(0, 2_000_000);
        assertTrue(a.onStateChanged(500));
        assertEquals(500, a.addedMs);
        assertEquals(1000.0, a.addedMas, 1e-9);
        assertFalse(new PowerAccumulator().onStateChanged(500)); // nothing to credit without a reading
    }
}
