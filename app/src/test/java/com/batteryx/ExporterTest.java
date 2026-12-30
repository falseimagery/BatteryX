package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.List;

public class ExporterTest {
    @Test
    public void decimalsAreWrittenInFull() {
        assertEquals("1234.5678", Exporter.number(1234.5678)); // Cursor.getString gives "1234.57"
        assertEquals("0.0", Exporter.number(-0.0));
        assertEquals("1.0E-5", Exporter.number(0.00001));
        double sum = 0.1 + 0.2;
        assertEquals(sum, Double.parseDouble(Exporter.number(sum)), 0); // reads back as the same double
    }

    @Test
    public void csvQuotesCarriageReturn() {
        assertEquals("plain", Exporter.csv("plain"));
        assertEquals("\"a\rb\"", Exporter.csv("a\rb"));
        assertEquals("\"a\"\"b\"", Exporter.csv("a\"b"));
    }

    @Test
    public void spansAreSplitAtLocalMidnight() {
        java.util.Calendar cal = java.util.Calendar.getInstance();
        cal.clear();
        cal.set(2026, java.util.Calendar.MARCH, 10, 0, 0, 0);
        long midnight = cal.getTimeInMillis();
        long hour = 3_600_000L;
        List<Exporter.DayPart> two = Exporter.splitByDay(midnight - hour, midnight + 3 * hour);
        assertEquals(2, two.size());
        assertEquals(0.25, two.get(0).share, 1e-9);
        assertEquals(midnight, two.get(1).day);
        assertEquals(3 * hour, two.get(1).ms);
        List<Exporter.DayPart> none = Exporter.splitByDay(midnight, midnight);
        assertEquals(1, none.size());
        assertEquals(midnight, none.get(0).day);
        assertEquals(1.0, none.get(0).share, 0);
    }

    @Test
    public void healthGradeNamesCoverAllGrades() {
        assertEquals("good", Exporter.healthGradeName(Calc.HEALTH_GRADE_GOOD));
        assertEquals("fair", Exporter.healthGradeName(Calc.HEALTH_GRADE_FAIR));
        assertEquals("degraded", Exporter.healthGradeName(Calc.HEALTH_GRADE_DEGRADED));
        assertEquals("unscaled_dual_cell", Exporter.healthGradeName(Calc.HEALTH_GRADE_UNSCALED_2S));
        assertEquals("unknown", Exporter.healthGradeName(Calc.HEALTH_GRADE_UNKNOWN));

        assertEquals("none", Exporter.chargePhaseName(Calc.CHARGE_PHASE_NONE));
        assertEquals("fast_cc", Exporter.chargePhaseName(Calc.CHARGE_PHASE_FAST_CC));
        assertEquals("cv_taper", Exporter.chargePhaseName(Calc.CHARGE_PHASE_CV_TAPER));
        assertEquals("thermal_throttle", Exporter.chargePhaseName(Calc.CHARGE_PHASE_THERMAL));
        assertEquals("bypass_hold", Exporter.chargePhaseName(Calc.CHARGE_PHASE_BYPASS));
        assertEquals("full", Exporter.chargePhaseName(Calc.CHARGE_PHASE_FULL));
    }

    @Test
    public void diagnosticFlagsDetectRestrictedOptDegradedHealthAndThermalStress() {
        Snapshot s = new Snapshot();
        s.currentSupported = true;
        s.designMah = 5000;
        s.healthPct = 78.5;
        s.healthReserveKnown = true;
        s.healthConfidenceTier = Calc.HEALTH_CONF_VERIFIED;
        s.fuelGaugeMah = 4900;
        s.gaugeTrusted = false;
        s.healthCrossExcess = 0.08;

        DetailedData d = new DetailedData();
        d.totalTempMs30d = 100_000L;
        d.over40Ms30d = 8_000L; // 8% >= 5%
        d.charges30dAvgTempC = 39.2;

        List<String> flags = Exporter.diagnosticFlags(s, d, false, false, false);
        assertTrue(flags.contains("battery_optimisation_restricted"));
        assertTrue(flags.contains("service_not_running"));
        assertTrue(flags.contains("current_sensor_uncalibrated"));
        assertTrue(flags.contains("fuel_gauge_untrusted"));
        assertTrue(flags.contains("health_degraded_below_80pct"));
        assertTrue(flags.contains("health_cross_check_mismatch"));
        assertTrue(flags.contains("thermal_stress_elevated_30d"));
        assertTrue(flags.contains("high_charging_temp_30d"));
        assertFalse(flags.contains("dual_cell_unscaled_suspected"));

        // The same 78.5% without the charge after 100%: flagged as too low, not as a worn battery.
        s.healthReserveKnown = false;
        s.healthConfidenceTier = Calc.HEALTH_CONF_CALIBRATING;
        List<String> early = Exporter.diagnosticFlags(s, d, false, false, false);
        assertFalse(early.contains("health_degraded_below_80pct"));
        assertTrue(early.contains("health_low_until_one_complete_charge"));

        // Healthy, properly configured phone produces zero flags.
        Snapshot ok = new Snapshot();
        ok.currentSupported = true;
        ok.designMah = 5000;
        ok.healthPct = 94.0;
        ok.healthReserveKnown = true;
        ok.gaugeTrusted = true;
        DetailedData dOk = new DetailedData();
        dOk.totalTempMs30d = 100_000L;
        dOk.over40Ms30d = 1_000L;
        dOk.charges30dAvgTempC = 33.0;
        assertTrue(Exporter.diagnosticFlags(ok, dOk, true, true, true).isEmpty());
    }
}
