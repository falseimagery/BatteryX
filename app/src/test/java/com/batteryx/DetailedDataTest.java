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
    public void markHealthOutliersFlagsBeyondThirtyPctOfMedian() {
        double[] caps = {4510, 4520, 4505, 4515, 4525, 2900}; // 2900 < 0.70 * 4512.5 (3158.75)
        List<DetailedData.HealthPoint> pts = makeHealthPoints(caps);
        DetailedData.markHealthOutliers(pts, 5000);
        for (int i = 0; i < 5; i++) {
            assertFalse("normal point " + i, pts.get(i).outlier);
        }
        assertTrue("extreme outlier below 70% of median", pts.get(5).outlier);
    }

    @Test
    public void markHealthOutliersEnforcesDesignBoundsAndThirtyPctBand() {
        // Design 5000 => [2500, 5900] bounds. 6000 exceeds 1.18x design; 3000 is inside bounds but < 0.70 * 4500.
        double[] caps = {4500, 4520, 4480, 4510, 3000, 6000};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(caps);
        DetailedData.markHealthOutliers(pts, 5000);
        for (int i = 0; i < 4; i++) {
            assertFalse("inlier " + i, pts.get(i).outlier);
        }
        assertTrue("below 0.70x median", pts.get(4).outlier);
        assertTrue("above 1.18x design", pts.get(5).outlier);
    }

    @Test
    public void markHealthOutliersKeepsNormalScatterAndBelowThreePoints() {
        List<DetailedData.HealthPoint> two = makeHealthPoints(new double[]{4500, 3800});
        two.get(1).outlier = true;
        DetailedData.markHealthOutliers(two, 5000);
        for (DetailedData.HealthPoint p : two) {
            assertFalse(p.outlier);
        }

        // Normal ±10% session variation stays inlier (inside ±30% median band)
        double[] normal = {4300, 4500, 4650, 4420, 4580};
        List<DetailedData.HealthPoint> pts = makeHealthPoints(normal);
        DetailedData.markHealthOutliers(pts, 5000);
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
    public void dailyPercentRateLeavesOutTimeAt100() {
        // 3 h of screen-on after a full charge: 1 h showing 100% (and the step to 99%), then 20% in 2 h: 10 %/h.
        long day = 1_700_000_000_000L;
        Db.Segment seg = new Db.Segment();
        seg.screenOn = true;
        seg.end = day + 4 * HOUR;
        seg.durMs = 3 * HOUR;
        seg.pct = -21;
        seg.at100DurMs = HOUR;
        seg.at100Pct = 1;
        List<DetailedData.DailyBar> bars = DetailedData.buildDailyBars(
                null, Collections.singletonList(seg), new long[]{day}, 0, false, true);
        assertEquals(3.0, bars.get(0).sotHours, 1e-9); // still counted as screen-on time
        assertEquals(10.0, bars.get(0).drainPctPerHour, 1e-6);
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

    @Test
    public void stateTemperaturesAreWeightedByTime() {
        long t0 = 1_700_000_000_000L;
        // 3 h screen off at 25 °C, then 1 h charging: 30 °C for 50 min and 44 °C for 10, with many events in between.
        List<Db.TempSample> temps = new ArrayList<>();
        for (int m = 0; m < 240; m++) {
            Db.TempSample s = new Db.TempSample();
            s.ts = t0 + m * MIN;
            s.tempC = m < 180 ? 25 : m < 230 ? 30 : 44;
            temps.add(s);
        }
        List<Db.EventPoint> events = new ArrayList<>();
        events.add(event(t0, 0, false));
        events.add(event(t0 + 180 * MIN, 1, false));
        for (int i = 0; i < 50; i++) {
            events.add(event(t0 + 231 * MIN + i * 1000, 1, true)); // a burst while hot must not raise the average
        }
        DetailedData d = new DetailedData();
        DetailedData.computeStateTemps(d, temps, events, t0, t0 + 240 * MIN);
        assertEquals((30 * 50 + 44 * 10) / 60.0, d.avgChargeTempC, 1e-6);
        assertEquals(44, d.maxChargeTempC, 0);
        assertEquals(25, d.avgOffTempC, 1e-9);
        assertTrue(Double.isNaN(d.avgOnTempC));
    }

    @Test
    public void downsampleEventsPreservesPlugAndScreenTransitions() {
        List<Db.EventPoint> src = new ArrayList<>();
        for (int i = 0; i < 300; i++) {
            int plug = (i >= 120 && i < 125) ? 1 : 0; // brief 5-sample charge burst
            boolean screen = i >= 200;
            src.add(event(i * 1000L, plug, screen));
        }
        List<Db.EventPoint> ds = DetailedData.downsampleEvents(src, 40);
        assertEquals(40, ds.size());
        boolean sawChargeStart = false;
        boolean sawChargeEnd = false;
        boolean sawScreenOn = false;
        for (Db.EventPoint e : ds) {
            if (e.ts == 120_000L && e.plugged == 1) sawChargeStart = true;
            if (e.ts == 125_000L && e.plugged == 0) sawChargeEnd = true;
            if (e.ts == 200_000L && e.screenOn) sawScreenOn = true;
        }
        assertTrue("must preserve plug-in transition", sawChargeStart);
        assertTrue("must preserve unplug transition", sawChargeEnd);
        assertTrue("must preserve screen-on transition", sawScreenOn);
    }

    @Test
    public void thermalAnalyticsSplitsMidnightAndFoldsLiveTemp() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.clear();
        cal.set(2026, java.util.Calendar.MARCH, 15, 0, 0, 0);
        long todayStart = cal.getTimeInMillis();
        long now = todayStart + 10 * MIN;

        Db.TempSample s0 = new Db.TempSample();
        s0.ts = todayStart - 5 * MIN;
        s0.tempC = 32.0; // holds 5 min before midnight + 5 min after midnight
        Db.TempSample s1 = new Db.TempSample();
        s1.ts = todayStart + 5 * MIN;
        s1.tempC = 36.0;

        DetailedData d = new DetailedData();
        DetailedData.computeThermalAnalytics(d, Arrays.asList(s0, s1), todayStart, now, 41.5);
        // Yesterday bucket (index 5) got the pre-midnight 32.0°C sample
        assertEquals(32.0, d.temp7D.get(5).avgC, 1e-6);
        // Today bucket (index 6) got carry-in 32.0 (5m) + 36.0 (5m) -> avg 34.0, plus live 41.5 -> max 41.5
        assertEquals(34.0, d.temp7D.get(6).avgC, 1e-6);
        assertEquals(32.0, d.temp7D.get(6).minC, 1e-6);
        assertEquals(41.5, d.temp7D.get(6).maxC, 1e-6);
        assertEquals(41.5, d.temp30D.get(3).maxC, 1e-6);
    }

    @Test
    public void buildDailyBarsSupportsAverageSotMethod() {
        long day = 1_700_000_000_000L;
        Db.Segment seg = new Db.Segment();
        seg.screenOn = true;
        seg.start = day + HOUR;
        seg.end = day + 3 * HOUR;
        seg.durMs = 2 * HOUR;
        seg.ms = 2 * HOUR;
        seg.mas = 500.0 * 7200.0; // 500 mA / 50 mAh/% = 10 %/h
        seg.pct = -30;            // 30% / 2h = 15 %/h
        List<DetailedData.DailyBar> bars = DetailedData.buildDailyBars(
                null, Collections.singletonList(seg), new long[]{day}, 50.0, true, Settings.METHOD_AVG);
        assertEquals(12.5, bars.get(0).drainPctPerHour, 1e-6);
    }

    private static Db.EventPoint event(long ts, int plugged, boolean screenOn) {
        Db.EventPoint e = new Db.EventPoint();
        e.ts = ts;
        e.plugged = plugged;
        e.screenOn = screenOn;
        return e;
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
