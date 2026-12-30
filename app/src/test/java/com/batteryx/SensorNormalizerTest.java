package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SensorNormalizerTest {
    private static final long HOUR = 3_600_000L;

    @Test
    public void designCapacityNormalizesUahAndRejectsBounds() {
        assertEquals(5000, SensorNormalizer.normalizeDesignMah(5000.4));
        assertEquals(5000, SensorNormalizer.normalizeDesignMah(5_000_000.0)); // µAh -> mAh
        assertEquals(4565, SensorNormalizer.normalizeDesignMah(4_565_000.0));
        assertEquals(0, SensorNormalizer.normalizeDesignMah(200)); // too small
        assertEquals(0, SensorNormalizer.normalizeDesignMah(50_000)); // too big for mAh, below µAh cutoff
        assertEquals(0, SensorNormalizer.normalizeDesignMah(Double.NaN));
        assertEquals(0, SensorNormalizer.normalizeDesignMah(-4000));
    }

    @Test
    public void chargeCounterNormalizesUahMahAndRejectsSentinels() {
        // Standard µAh at 80% of 5000 mAh = 4,000,000 µAh -> 4000 mAh
        assertEquals(4000.0, SensorNormalizer.normalizeChargeCounterMah(4_000_000, 80, 5000), 1e-6);
        // Broken OEM reporting mAh directly: 4000 at 80% of 5000 mAh -> 4000 mAh (not 4.0 mAh!)
        assertEquals(4000.0, SensorNormalizer.normalizeChargeCounterMah(4000, 80, 5000), 1e-6);
        // Without design capacity: >= 100,000 is µAh, 100..30,000 at level >= 10 is mAh
        assertEquals(3200.0, SensorNormalizer.normalizeChargeCounterMah(3_200_000, 70, 0), 1e-6);
        assertEquals(3200.0, SensorNormalizer.normalizeChargeCounterMah(3200, 70, 0), 1e-6);
        // Sentinels and non-positive values must return -1
        assertEquals(-1.0, SensorNormalizer.normalizeChargeCounterMah(0, 80, 5000), 0);
        assertEquals(-1.0, SensorNormalizer.normalizeChargeCounterMah(-5000, 80, 5000), 0);
        assertEquals(-1.0, SensorNormalizer.normalizeChargeCounterMah(Integer.MIN_VALUE, 80, 5000), 0);
        assertEquals(-1.0, SensorNormalizer.normalizeChargeCounterMah(Integer.MAX_VALUE, 80, 5000), 0);
    }

    @Test
    public void voltageNormalizesVoltsMicrovoltsAndMillivolts() {
        assertEquals(4230, SensorNormalizer.normalizeVoltageMv(4230));
        assertEquals(8400, SensorNormalizer.normalizeVoltageMv(8400));
        assertEquals(4000, SensorNormalizer.normalizeVoltageMv(4));
        assertEquals(8000, SensorNormalizer.normalizeVoltageMv(8));
        // Fractional Volts (OEM Float/Double extra) preserve millivolt precision
        assertEquals(4230, SensorNormalizer.normalizeVoltageMv(4.23));
        assertEquals(8420, SensorNormalizer.normalizeVoltageMv(8.42));
        // Microvolts scale down cleanly to millivolts
        assertEquals(4230, SensorNormalizer.normalizeVoltageMv(4_230_000));
        assertEquals(8450, SensorNormalizer.normalizeVoltageMv(8_450_000));
        assertEquals(0, SensorNormalizer.normalizeVoltageMv(0));
        assertEquals(0, SensorNormalizer.normalizeVoltageMv(Double.NaN));
        assertEquals(0, SensorNormalizer.normalizeVoltageMv(500)); // impossible 0.5 V
        assertEquals(0, SensorNormalizer.normalizeVoltageMv(50_000)); // impossible 50 V
        assertEquals(0, SensorNormalizer.normalizeVoltageMv(20_000_000)); // impossible 20 V in µV
    }

    @Test
    public void designCapacityPicksRealValueOverAospStub() {
        assertEquals(5000, DesignCapacity.pickBestDesignMah(5000, 1000, 1000));
        assertEquals(4500, DesignCapacity.pickBestDesignMah(1000, 4500, 1000));
        assertEquals(4800, DesignCapacity.pickBestDesignMah(0, 1000, 4800));
        assertEquals(1000, DesignCapacity.pickBestDesignMah(0, 0, 1000));
        assertEquals(0, DesignCapacity.pickBestDesignMah(0, 0, 0));
    }

    @Test
    public void nativeSohAccepts1To99AndIgnoresStub100() {
        assertEquals(94, SensorNormalizer.normalizeNativeSoh(94));
        assertEquals(1, SensorNormalizer.normalizeNativeSoh(1));
        assertEquals(99, SensorNormalizer.normalizeNativeSoh(99));
        assertEquals(-1, SensorNormalizer.normalizeNativeSoh(100)); // OEM stub
        assertEquals(-1, SensorNormalizer.normalizeNativeSoh(0));
        assertEquals(-1, SensorNormalizer.normalizeNativeSoh(-1));
        assertEquals(-1, SensorNormalizer.normalizeNativeSoh(Integer.MIN_VALUE));
    }

    @Test
    public void siliconCarbonDetectionMatchesAnodeTags() {
        assertTrue(SensorNormalizer.isSiliconCarbon("Si-C"));
        assertTrue(SensorNormalizer.isSiliconCarbon("Silicon-Carbon"));
        assertTrue(SensorNormalizer.isSiliconCarbon("Li-Si"));
        assertTrue(SensorNormalizer.isSiliconCarbon("SiC"));
        assertFalse(SensorNormalizer.isSiliconCarbon("Li-ion"));
        assertFalse(SensorNormalizer.isSiliconCarbon("Li-poly"));
        assertFalse(SensorNormalizer.isSiliconCarbon(null));
    }

    @Test
    public void cellScaleDoublesProvenDualCellNeverDyingSingleCell() {
        // 2S phone (voltage >= 6 V): 1S-equivalent design 5400 mAh, raw 2S pack current measures 2600 mAh -> ×2
        assertEquals(2, SensorNormalizer.inferCellScale(true, 0, 2600, 5400));
        // 2S phone where user already manually entered 2S pack capacity 2700 mAh -> ratio 0.96 -> stays ×1
        assertEquals(1, SensorNormalizer.inferCellScale(true, 0, 2600, 2700));
        // Single-cell phone with genuinely dying 50% battery (2500 / 5000, no 2S voltage, no 2× pairing) -> stays ×1!
        assertEquals(1, SensorNormalizer.inferCellScale(false, 0, 2500, 5000));
        // 2S phone reporting single-cell 4.2 V voltage, proven by CHARGE_COUNTER / CURRENT_NOW ≈ 2.0 pairing -> ×2
        assertEquals(2, SensorNormalizer.inferCellScale(false, 2, 2450, 5000));
        // Paired 2× overridden if measured capacity already matches design -> stays ×1
        assertEquals(1, SensorNormalizer.inferCellScale(false, 2, 4600, 5000));
    }

    @Test
    public void tempScaleDetectsWholeCelsiusAndRevertsImmediatelyOnDeci() {
        CurrentReaderTest.FakePrefs prefs = new CurrentReaderTest.FakePrefs();
        SensorNormalizer.TempScale ts = new SensorNormalizer.TempScale(prefs);
        long t = 1_000_000L;
        // 49 samples over 6 h is not enough yet
        for (int i = 0; i < 49; i++) {
            assertEquals(31, ts.normalize(31, t + i * 10 * 60_000L));
        }
        assertFalse(ts.isWhole());
        // 50th sample past 6 hours flips to whole °C -> 310 deci-°C
        assertEquals(310, ts.normalize(31, t + 7 * HOUR));
        assertTrue(ts.isWhole());
        assertTrue(prefs.getBoolean("cal_temp_whole", false));

        // Persisted across restarts
        SensorNormalizer.TempScale restored = new SensorNormalizer.TempScale(prefs);
        assertTrue(restored.isWhole());
        assertEquals(340, restored.normalize(34, t + 8 * HOUR));

        // A real deci-°C reading (> 100) reverts immediately
        assertEquals(285, restored.normalize(285, t + 9 * HOUR));
        assertFalse(restored.isWhole());
        assertFalse(prefs.contains("cal_temp_whole"));
    }

    @Test
    public void extraVoltageNeverPicksVbusOverExact4000MvPrimary() {
        // Exact 4000 mV crossing must NOT pick USB PD VBUS 8950 mV or generic charger voltage
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "vbus_voltage", 8950));
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "pd_voltage", 9000));
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "charger_voltage", 4120));
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(4000, "batt_voltage", 8400)); // >1000 mV jump
        // Genuine cell voltage key near 4000 mV IS accepted
        assertEquals(4015, SensorNormalizer.resolveExtraVoltage(4000, "batt_voltage", 4015));
        // Even with primary == 0, excluded charger/threshold keys are rejected
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(0, "hv_voltage", 9100));
        assertEquals(0, SensorNormalizer.resolveExtraVoltage(0, "max_voltage", 4450));
    }

    @Test
    public void chargeCounterNormalizesLowLevelMahDevices() {
        // 5% of 5000 mAh = 250 mAh on an mAh-reporting phone
        assertEquals(250.0, SensorNormalizer.normalizeChargeCounterMah(250, 5, 5000), 1e-6);
        assertEquals(150.0, SensorNormalizer.normalizeChargeCounterMah(150, 3, 0), 1e-6);
    }

    @Test
    public void wornBatteryPreviouslyHealthyNeverFlipsToDualCellScale() {
        // Battery previously sat > 70% unscaled, now degraded to 58% -> must NEVER flip 1 -> 2
        assertEquals(1, SensorNormalizer.inferCellScale(true, 0, 2900, 5000, true));
        // Without prior healthy unscaled history, genuine 2S pack at 2900/5000 scales ×2
        assertEquals(2, SensorNormalizer.inferCellScale(true, 0, 2900, 5000, false));
    }
}
