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
        s.fuelGaugeMah = 4900;
        s.gaugeTrusted = false;
        s.sotEarlyConfidence = true;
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
        assertTrue(flags.contains("sot_confidence_early_mode"));
        assertTrue(flags.contains("thermal_stress_elevated_30d"));
        assertTrue(flags.contains("high_charging_temp_30d"));
        assertFalse(flags.contains("dual_cell_unscaled_suspected"));

        // Healthy, properly configured phone produces zero flags.
        Snapshot ok = new Snapshot();
        ok.currentSupported = true;
        ok.designMah = 5000;
        ok.healthPct = 94.0;
        ok.gaugeTrusted = true;
        DetailedData dOk = new DetailedData();
        dOk.totalTempMs30d = 100_000L;
        dOk.over40Ms30d = 1_000L;
        dOk.charges30dAvgTempC = 33.0;
        assertTrue(Exporter.diagnosticFlags(ok, dOk, true, true, true).isEmpty());
    }
}
