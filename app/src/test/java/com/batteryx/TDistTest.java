package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TDistTest {
    @Test
    public void cauchyHasClosedForm() {
        // df = 1 is the Cauchy distribution: P(|T| <= t) = 2/pi * atan(t).
        assertEquals(0.5, TDist.central(1, 1), 1e-12);
        assertEquals(2 / Math.PI * Math.atan(3), TDist.central(3, 1), 1e-12);
    }

    @Test
    public void twoDegreesHaveClosedForm() {
        // df = 2: P(|T| <= t) = t / sqrt(2 + t^2).
        for (double t : new double[]{0.3, 1, 2.5, 7}) {
            assertEquals(t / Math.sqrt(2 + t * t), TDist.central(t, 2), 1e-12);
        }
    }

    @Test
    public void largeDegreesApproachTheNormal() {
        assertEquals(0.9500, TDist.central(1.959964, 1e7), 1e-5);
    }

    @Test
    public void fractionalDegreesLieBetween() {
        assertTrue(TDist.central(2, 1.5) > TDist.central(2, 1));
        assertTrue(TDist.central(2, 1.5) < TDist.central(2, 2));
    }
}
