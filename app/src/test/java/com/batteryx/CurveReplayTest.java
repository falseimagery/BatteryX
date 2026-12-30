package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** Charges from before v5.2 are measured again from a point every 30 s and one at every level step. */
public class CurveReplayTest {
    private final List<long[]> points = new ArrayList<>();
    private final List<Double> current = new ArrayList<>();
    private double total;

    private void record(HealthSimulationTest.Session s, double ma, long[] last) {
        if (last[0] < 0 || s.now - last[0] >= 30_000 || s.level != last[1]) {
            points.add(new long[]{s.now, s.level});
            current.add(ma);
            last[0] = s.now;
            last[1] = s.level;
        }
    }

    private ChargeMeter.Result replay(double startPct, int secondsAfter100, int gapAt, boolean terminated) {
        HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
        Random r = new Random(4);
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, startPct);
        long[] last = {-1, -1};
        int after = 0;
        while (after < secondsAfter100) {
            double ma = s.chargerMa();
            if (gapAt == s.level) {
                s.unmeasured(400);
                gapAt = -1;
                continue;
            }
            s.second(ma, false);
            total += ma / 3600.0;
            record(s, ma + r.nextGaussian() * 60, last);
            after += s.level >= 100 ? 1 : 0;
        }
        int n = points.size();
        long[] ts = new long[n];
        int[] level = new int[n];
        double[] ma = new double[n];
        for (int i = 0; i < n; i++) {
            ts[i] = points.get(i)[0];
            level[i] = (int) points.get(i)[1];
            ma[i] = current.get(i);
        }
        return CurveReplay.replay(ts, level, ma, n, terminated, total);
    }

    @Test
    public void completeOldChargeGivesBothParts() {
        ChargeMeter.Result r = replay(18, 2 * 3600, -1, true);
        assertTrue(r.complete);
        assertEquals(4000, r.displayMah, 40);
        assertEquals(500, r.tailMah, 25);
    }

    @Test
    public void oldChargeUnpluggedAt100KeepsOnlyWhatItMeasured() {
        ChargeMeter.Result r = replay(25, 2, -1, false);
        assertFalse(r.complete);
        assertEquals(4000, r.displayMah, 40);
        assertTrue(r.tailMah < 10);
    }

    @Test
    public void gapInTheCurveIsLeftOut() {
        ChargeMeter.Result r = replay(20, 2 * 3600, 50, true);
        assertEquals(4000, r.displayMah, 50);
        assertTrue(r.measuredPct < 78);
    }

    @Test
    public void curveWithoutCurrentGivesNothing() {
        double[] none = {Double.NaN, Double.NaN, Double.NaN, Double.NaN};
        assertTrue(CurveReplay.replay(new long[]{0, 30_000, 60_000, 90_000}, new int[]{10, 20, 30, 40}, none, 4,
                false, 0) == null);
        assertTrue(CurveReplay.replay(new long[0], new int[0], new double[0], 0, false, 0) == null);
    }

    @Test
    public void halfScaleDualCellReplayUsesScaledDesignThreshold() {
        // 2S pack: 5400 mAh design -> 2700 mAh pack current space (halfScale = true)
        HealthSimulationTest.Phone p = new HealthSimulationTest.Phone();
        p.shownMah = 2200;
        p.restMah = 250;
        p.fastMa = 1400;
        p.stopMa = 60;
        HealthSimulationTest.Session s = new HealthSimulationTest.Session(p, 20);
        List<long[]> pts = new ArrayList<>();
        List<Double> cur = new ArrayList<>();
        long[] last = {-1, -1};
        double tot = 0;
        for (int sec = 0; sec < 4 * 3600 && !s.stopped; sec++) {
            double ma = s.chargerMa();
            s.second(ma, false);
            tot += ma / 3600.0;
            if (last[0] < 0 || s.now - last[0] >= 30_000 || s.level != last[1]) {
                pts.add(new long[]{s.now, s.level});
                cur.add(ma);
                last[0] = s.now;
                last[1] = s.level;
            }
        }
        // Add 10 minutes at 0 mA after cutoff
        for (int sec = 0; sec < 600; sec++) {
            s.second(0, false);
            if (s.now - last[0] >= 30_000) {
                pts.add(new long[]{s.now, s.level});
                cur.add(0.0);
                last[0] = s.now;
            }
        }
        int n = pts.size();
        long[] ts = new long[n];
        int[] lvl = new int[n];
        double[] ma = new double[n];
        for (int i = 0; i < n; i++) {
            ts[i] = pts.get(i)[0];
            lvl[i] = (int) pts.get(i)[1];
            ma[i] = cur.get(i);
        }
        ChargeMeter.Result r = CurveReplay.replay(ts, lvl, ma, n, true, tot, 5400, true);
        assertTrue(r != null && r.complete);
        assertEquals(2200, r.displayMah, 35);
        assertEquals(250, r.tailMah, 20);
    }
}
