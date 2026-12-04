package com.batteryx;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class DetailedDataTest {
    private static final long MIN = 60_000L;
    private static final long HOUR = 3_600_000L;

    // ---------------------------------------------------------------- estimate0To100Ms

    @Test
    public void estimate0To100PiecewiseCcPlusTaper() {
        // 20% -> 100% in 70 min with 25 min 80->100% taper:
        // CC (20->80%) = 45 min => 0->80% = 45 * 80 / 60 = 60 min + 25 min taper = 85 min
        assertEquals(85 * MIN, DetailedData.estimate0To100Ms(20, 70 * MIN, 25 * MIN, false));

        // 0% -> 100% with taper returns fullMs unchanged
        assertEquals(64 * MIN, DetailedData.estimate0To100Ms(0, 64 * MIN, 22 * MIN, false));

        // Boundary startLevel = 50% with valid taper:
        // CC (50->80%) = 30 min => 0->80% = 30 * 80 / 30 = 80 min + 20 min taper = 100 min
        assertEquals(100 * MIN, DetailedData.estimate0To100Ms(50, 50 * MIN, 20 * MIN, false));
    }

    @Test
    public void estimate0To100NearEmptyFallback() {
        // Near-0% charge without observed 80->100% taper uses direct linear scaling
        assertEquals(100 * MIN, DetailedData.estimate0To100Ms(5, 95 * MIN, -1, false));
        assertEquals(60 * MIN, DetailedData.estimate0To100Ms(0, 60 * MIN, 0, false));
        // startLevel = 6 without taper is rejected
        assertEquals(-1, DetailedData.estimate0To100Ms(6, 94 * MIN, -1, false));
    }

    @Test
    public void estimate0To100RejectsInvalidAndOvernightSessions() {
        // Gap voids estimate
        assertEquals(-1, DetailedData.estimate0To100Ms(20, 70 * MIN, 25 * MIN, true));
        // Negative startLevel or non-positive fullMs
        assertEquals(-1, DetailedData.estimate0To100Ms(-1, 70 * MIN, 25 * MIN, false));
        assertEquals(-1, DetailedData.estimate0To100Ms(20, 0, 25 * MIN, false));
        assertEquals(-1, DetailedData.estimate0To100Ms(20, -1, -1, false));
        // Overnight Adaptive Charging pause (> 4h fullMs) rejected
        assertEquals(-1, DetailedData.estimate0To100Ms(20, 4 * HOUR + 1, 25 * MIN, false));
        assertEquals(-1, DetailedData.estimate0To100Ms(15, 8 * HOUR, 30 * MIN, false));
        // startLevel > 50 rejected even with taper
        assertEquals(-1, DetailedData.estimate0To100Ms(51, 45 * MIN, 20 * MIN, false));
        // Taper >= fullMs cannot compute CC phase for startLevel > 5
        assertEquals(-1, DetailedData.estimate0To100Ms(20, 25 * MIN, 25 * MIN, false));
        assertEquals(-1, DetailedData.estimate0To100Ms(20, 20 * MIN, 25 * MIN, false));
    }

    @Test
    public void estimate0To100PlausibilityBounds() {
        // Under 15 min rejected, exactly 15 min accepted
        assertEquals(-1, DetailedData.estimate0To100Ms(0, 15 * MIN - 1, -1, false));
        assertEquals(15 * MIN, DetailedData.estimate0To100Ms(0, 15 * MIN, -1, false));

        // Extrapolation exceeding 6h rejected (50->100 in 4h with 30m taper => CC=210m => 560+30=590m > 360m)
        assertEquals(-1, DetailedData.estimate0To100Ms(50, 4 * HOUR, 30 * MIN, false));
        // Exactly 6h accepted (50->100 in 180m with 60m taper => CC=120m => 320+60=380m rejected;
        // 50->100 in 165m with 60m taper => CC=105m => 280+60=340m accepted;
        // 20->100 in 285m -> >4h rejected; 50->100 in 180m with 90m taper => CC=90m => 240+90=330m accepted;
        // 40->100 in 240m with 120m taper => CC=120m => 120*80/40 + 120 = 360m = exactly 6h accepted)
        assertEquals(6 * HOUR, DetailedData.estimate0To100Ms(40, 4 * HOUR, 2 * HOUR, false));
    }

    // ---------------------------------------------------------------- markHealthOutliers

    @Test
    public void markHealthOutliersFlagsExtremeSession() {
        double[] caps = {4510, 4520, 4505, 4515, 4525, 3900};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(caps);
        DetailedData.markHealthOutliers(pts);
        for (int i = 0; i < 5; i++) {
            assertFalse("normal point " + i, pts.get(i).outlier);
        }
        assertTrue("extreme outlier", pts.get(5).outlier);
    }

    @Test
    public void markHealthOutliersTiedMedianMatchesCalcPriorScatter() {
        // 4 tied points at 4000 mAh => MAD == 0, fallback scale = Calc.PRIOR_SCATTER (0.02) * 4000 = 80.
        // Threshold = Calc.OUTLIER_SIGMA (3) * 80 = 240 mAh.
        // A point at 3740 (dev = 260) MUST be flagged (old 0.025 fallback had 300 threshold and missed it).
        // A point at 3780 (dev = 220) MUST NOT be flagged.
        double[] caps = {4000, 4000, 4000, 4000, 3780, 3740};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(caps);
        DetailedData.markHealthOutliers(pts);
        for (int i = 0; i < 5; i++) {
            assertFalse("inlier " + i, pts.get(i).outlier);
        }
        assertTrue("outlier at dev=260 (> 3 * 0.02 * 4000)", pts.get(5).outlier);

        // Exact parity with Calc.health() outlier count
        double[] weights = {60, 60, 60, 60, 60, 60};
        Calc.Health h = Calc.health(caps, weights, 4500, 2.0, -1, Double.NaN, Double.NaN, Double.NaN);
        assertEquals(1, h.outliers);
    }

    @Test
    public void markHealthOutliersBelowThreeClearsAndThreePointGuardMatchesCalc() {
        List<DetailedData.HealthPoint> two = makeHealthPoints(new double[]{4500, 2000});
        two.get(1).outlier = true;
        DetailedData.markHealthOutliers(two);
        for (DetailedData.HealthPoint p : two) {
            assertFalse(p.outlier);
        }

        // 3-point early outlier guard matches Calc.health(): tight pair + lone >12% glitch flags the glitch
        double[] threeWithGlitch = {4500, 4520, 2000};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(threeWithGlitch);
        DetailedData.markHealthOutliers(pts);
        assertFalse(pts.get(0).outlier);
        assertFalse(pts.get(1).outlier);
        assertTrue(pts.get(2).outlier);
        Calc.Health h = Calc.health(threeWithGlitch, new double[]{60, 60, 60}, 4500, 2.0, -1, 0, Double.NaN, Double.NaN);
        assertEquals(1, h.outliers);
    }

    @Test
    public void markHealthOutliersRespectsQuantizedFloor() {
        // Tiny non-zero MAD (1 mAh) floors at 0.005 * 4500 = 22.5 mAh => threshold 67.5 mAh.
        // Deviation of 40 mAh must NOT be flagged as outlier.
        double[] caps = {4500, 4500, 4501, 4501, 4540};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(caps);
        DetailedData.markHealthOutliers(pts);
        for (int i = 0; i < pts.size(); i++) {
            assertFalse("point " + i + " should stay inlier", pts.get(i).outlier);
        }
    }

    // ---------------------------------------------------------------- thermalZoneIndex

    @Test
    public void thermalZoneIndexBoundaries() {
        assertEquals(0, DetailedData.thermalZoneIndex(-5.0));
        assertEquals(0, DetailedData.thermalZoneIndex(24.0));
        assertEquals(0, DetailedData.thermalZoneIndex(29.99));
        assertEquals(1, DetailedData.thermalZoneIndex(30.0));
        assertEquals(1, DetailedData.thermalZoneIndex(34.99));
        assertEquals(2, DetailedData.thermalZoneIndex(35.0));
        assertEquals(2, DetailedData.thermalZoneIndex(39.99));
        assertEquals(3, DetailedData.thermalZoneIndex(40.0));
        assertEquals(3, DetailedData.thermalZoneIndex(45.5));
    }

    // ---------------------------------------------------------------- downsample

    @Test
    public void downsamplePreservesEndpointsAndHandlesEdgeCases() {
        List<Integer> src = new ArrayList<>();
        for (int i = 0; i < 500; i++) {
            src.add(i);
        }
        List<Integer> ds = DetailedData.downsample(src, 96);
        assertEquals(96, ds.size());
        assertEquals(Integer.valueOf(0), ds.get(0));
        assertEquals(Integer.valueOf(499), ds.get(95));

        List<Integer> two = DetailedData.downsample(src, 2);
        assertEquals(Arrays.asList(0, 499), two);

        List<Integer> small = DetailedData.downsample(src.subList(0, 10), 96);
        assertEquals(10, small.size());

        assertTrue(DetailedData.downsample(Collections.<Integer>emptyList(), 96).isEmpty());
        assertEquals(Collections.singletonList(42), DetailedData.downsample(Collections.singletonList(42), 96));
        assertEquals(500, DetailedData.downsample(src, 1).size());
    }

    // ---------------------------------------------------------------- midnight splitting & today thermal span

    @Test
    public void buildDailyBarsSplitsSegmentCrossingMidnight() {
        long day0 = 1_700_000_000_000L;
        long day1 = day0 + 24 * HOUR;
        long[] days = {day0, day1};

        // 2-hour screen-on segment from 23:00 on day0 to 01:00 on day1 (1h in each day)
        Db.Segment seg = new Db.Segment();
        seg.screenOn = true;
        seg.end = day1 + HOUR;
        seg.durMs = 2 * HOUR;
        seg.ms = 2 * HOUR;
        seg.mas = 600.0 * 7200.0; // 1200 mAh total -> 600 mAh/day
        seg.pct = -20;            // 20% total -> 10%/day

        DetailedData holder = new DetailedData();
        List<DetailedData.DailyBar> bars = DetailedData.buildDailyBars(
                holder, Collections.singletonList(seg), days, 50.0, true, false);
        assertEquals(2, bars.size());
        assertEquals(1.0, bars.get(0).sotHours, 1e-6);
        assertEquals(1.0, bars.get(1).sotHours, 1e-6);
        assertEquals(12.0, bars.get(0).drainPctPerHour, 1e-6);
        assertEquals(12.0, bars.get(1).drainPctPerHour, 1e-6);
    }

    @Test
    public void thermalTodaySpanCountsMeasuredCoverageAndExcludesLongGaps() {
        long todayStart = 1_700_086_400_000L;
        long now = todayStart + 10 * HOUR;

        List<Db.TempSample> samples = new ArrayList<>();
        // Sample 5 min before midnight, next sample 5 min after midnight (<= 10m gap -> 5m carry-in today)
        Db.TempSample s0 = new Db.TempSample();
        s0.ts = todayStart - 5 * MIN;
        s0.tempC = 30.0;
        samples.add(s0);

        // Sample at 00:05, then huge 8-hour gap until 08:05 -> capped at Db.TEMP_GAP_MS (90 min)
        Db.TempSample s1 = new Db.TempSample();
        s1.ts = todayStart + 5 * MIN;
        s1.tempC = 31.0;
        samples.add(s1);

        // Sample at 08:05, then 1h 52m gap until 09:57 -> capped at Db.TEMP_GAP_MS (90 min)
        Db.TempSample s2 = new Db.TempSample();
        s2.ts = todayStart + 8 * HOUR + 5 * MIN;
        s2.tempC = 32.0;
        samples.add(s2);

        // Last sample at 09:57 (3 min before now -> 3 min)
        Db.TempSample s3 = new Db.TempSample();
        s3.ts = now - 3 * MIN;
        s3.tempC = 33.0;
        samples.add(s3);

        DetailedData d = new DetailedData();
        DetailedData.computeThermalAnalytics(d, samples, todayStart, now);
        // Expected todaySpanMs = 5m (carry-in) + TEMP_GAP_MS (s1 capped) + TEMP_GAP_MS (s2 capped) + 3m (s3 to now)
        assertEquals(5 * MIN + Db.TEMP_GAP_MS + Db.TEMP_GAP_MS + 3 * MIN, d.todaySpanMs);
    }

    private static List<DetailedData.HealthPoint> makeHealthPoints(double[] caps) {
        List<DetailedData.HealthPoint> pts = new ArrayList<>(caps.length);
        for (double c : caps) {
            DetailedData.HealthPoint hp = new DetailedData.HealthPoint();
            hp.capacityMah = c;
            pts.add(hp);
        }
        return pts;
    }
}
