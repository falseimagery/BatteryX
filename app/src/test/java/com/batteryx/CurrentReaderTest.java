package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;

import org.junit.Test;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

public class CurrentReaderTest {
    private static final int CHARGING = 2;      // BatteryManager.BATTERY_STATUS_CHARGING
    private static final int NOT_CHARGING = 4;  // BatteryManager.BATTERY_STATUS_NOT_CHARGING

    private int raw;
    private final FakePrefs prefs = new FakePrefs();
    private final CurrentReader reader = new CurrentReader(new CurrentReader.Source() {
        @Override
        public int currentNow() {
            return raw;
        }
    }, prefs);

    @Test
    public void pausedChargeNeverLatchesZero() {
        raw = 0;
        for (int i = 0; i < 500; i++) {
            reader.read(true, false, 50, NOT_CHARGING); // a charge limit holding at 50%
        }
        assertFalse(reader.readsZero());
        assertTrue(reader.isSupported());
    }

    @Test
    public void zeroWhileChargingLatchesAndARealReadingClearsIt() {
        raw = 0;
        for (int i = 0; i < 60; i++) {
            reader.read(true, false, 50, CHARGING);
        }
        assertTrue(reader.readsZero());
        assertTrue(prefs.getBoolean("cal_reads_zero", false));
        raw = 1_200_000;
        reader.read(true, false, 50, CHARGING);
        assertFalse(reader.readsZero());
        assertFalse(prefs.contains("cal_reads_zero"));
    }

    @Test
    public void unitIsNotJudgedOnTheCharger() {
        raw = 5_000; // 5 mA in µA: a full battery on the charger
        for (int i = 0; i < 100; i++) {
            reader.read(true, false, 100, CHARGING);
            reader.read(true, true, 100, CHARGING);
        }
        assertEquals(0, reader.unitMul());
        raw = -350_000; // 350 mA in µA, screen on and unplugged
        for (int i = 0; i < 30; i++) {
            reader.read(false, true, 80, 3);
        }
        assertEquals(1, reader.unitMul());
    }

    @Test
    public void wrongMilliampCalibrationHealsItself() {
        prefs.edit().putInt("cal_unit_mul", 1000).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return -350_000;
            }
        }, prefs);
        assertEquals(-350_000L, r.read(false, true, 80, 3));
        assertEquals(1, r.unitMul());
        assertEquals(1, prefs.getInt("cal_unit_mul", 0));
    }

    @Test
    public void largeChargingCurrentStaysMilliamps() {
        prefs.edit().putInt("cal_unit_mul", 1000).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return 12_000; // 12 A into a dual-cell battery on a fast charger is real
            }
        }, prefs);
        assertEquals(12_000_000L, r.read(true, false, 30, CHARGING));
        assertEquals(1000, r.unitMul());
    }

    @Test
    public void firstChargeLearnsUnitAndSign() {
        raw = -1_500_000; // an inverted µA sensor, actively charging at 1.5 A right after install
        for (int i = 0; i < 29; i++) {
            reader.read(true, false, 40, CHARGING);
            assertFalse(reader.lastValid()); // never integrated with a guessed unit
        }
        for (int i = 0; i < 25; i++) {
            reader.read(true, false, 40, CHARGING);
        }
        assertEquals(1, reader.unitMul());
        assertTrue(reader.signKnown());
        assertEquals(1, reader.inverted());
        assertEquals(1_500_000L, reader.read(true, false, 40, CHARGING));
        assertTrue(reader.lastValid());
    }

    @Test
    public void ambiguousReadingIsNotTrustedBeforeCalibration() {
        raw = 5_000; // 5 mA in µA, or 5 A in mA: can't tell yet
        reader.read(true, false, 100, CHARGING);
        assertFalse(reader.lastValid());
        raw = -400_000; // out of the battery, over 10,000: µA for certain
        reader.read(false, false, 50, 3);
        assertTrue(reader.lastValid());
        assertFalse(reader.signKnown());
    }

    @Test
    public void missingPropertyIsUnsupported() {
        raw = Integer.MIN_VALUE;
        assertEquals(0, reader.read(false, true, 50, 3));
        assertFalse(reader.isSupported());
        assertFalse(reader.reported());
    }

    @Test
    public void fastChargerInMilliampsNeverLatchesMicroamps() {
        raw = 12_000; // 12 A fast charger on an mA-reporting phone
        for (int i = 0; i < 35; i++) {
            reader.read(true, false, 40, CHARGING);
        }
        assertEquals(1000, reader.unitMul());
        assertEquals(12_000_000L, reader.read(true, false, 40, CHARGING));
    }

    @Test
    public void wrongMicroampCalibrationHealsItself() {
        prefs.edit().putInt("cal_unit_mul", 1).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return -420; // 420 mA in mA, impossibly tiny if treated as µA
            }
        }, prefs);
        for (int i = 0; i < 30; i++) {
            r.read(false, true, 70, 3);
        }
        assertEquals(1000, r.unitMul());
        assertEquals(1000, prefs.getInt("cal_unit_mul", 0));
    }

    @Test
    public void wrongSignCalibrationHealsWhenUnplugged() {
        prefs.edit().putInt("cal_unit_mul", 1).putInt("cal_inverted", 1).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return -400_000; // normal sensor (-400 mA unplugged), wrongly marked inverted
            }
        }, prefs);
        for (int i = 0; i < 20; i++) {
            r.read(false, true, 70, 3);
        }
        assertEquals(0, r.inverted());
        assertEquals(-400_000L, r.read(false, true, 70, 3));
    }

    @Test
    public void unsafeChargeDoesNotVoteSign() {
        prefs.edit().putInt("cal_unit_mul", 1).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return -700_000; // gaming on weak USB charger: net drain while status is CHARGING
            }
        }, prefs);
        for (int i = 0; i < 30; i++) {
            r.read(true, true, 50, CHARGING, false);
        }
        assertFalse(r.signKnown());
    }

    @Test
    public void unsafeChargeDoesNotVoteUnit() {
        raw = 15_000; // 15 mA trickle/weak-USB reading on an uncalibrated µA sensor
        for (int i = 0; i < 40; i++) {
            reader.read(true, true, 50, CHARGING, false);
        }
        assertEquals(0, reader.unitMul());
        assertFalse(reader.lastValid());
    }

    @Test
    public void wrongMilliampCalibrationHealsWhilePlugged() {
        prefs.edit().putInt("cal_unit_mul", 1000).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return 1_500_000; // 1.5 A in µA (> 50 A if treated as mA)
            }
        }, prefs);
        assertEquals(1_500_000L, r.read(true, false, 40, CHARGING));
        assertEquals(1, r.unitMul());
        assertEquals(1, prefs.getInt("cal_unit_mul", 0));
    }

    @Test
    public void maxValueSentinelAndSpikeAreRejectedAndFallbackToAverageWorks() {
        // Integer.MAX_VALUE without CURRENT_AVERAGE marks unsupported (never treated as 2,147 A!)
        raw = Integer.MAX_VALUE;
        assertEquals(0, reader.read(false, true, 50, 3));
        assertFalse(reader.isSupported());
        assertFalse(reader.lastValid());

        // When CURRENT_NOW returns Integer.MAX_VALUE or stays 0 during active flow, CURRENT_AVERAGE rescues it
        final int[] nowVal = {Integer.MAX_VALUE};
        final int[] avgVal = {-450_000};
        CurrentReader withAvg = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return nowVal[0];
            }

            @Override
            public int currentAverage() {
                return avgVal[0];
            }
        }, new FakePrefs());
        assertEquals(-450_000L, withAvg.read(false, true, 70, 3));
        assertTrue(withAvg.isSupported());
        assertTrue(withAvg.lastValid());

        // Paused charge (NOT_CHARGING) with CURRENT_NOW == 0 must NOT leak stale CURRENT_AVERAGE
        nowVal[0] = 0;
        avgVal[0] = 2_000_000;
        for (int i = 0; i < 10; i++) {
            assertEquals(0L, withAvg.read(true, false, 80, NOT_CHARGING));
        }

        // Actively charging with CURRENT_NOW == 0 falls back immediately to CURRENT_AVERAGE (including 95–100% CV taper)
        assertEquals(2_000_000L, withAvg.read(true, false, 50, CHARGING));
        avgVal[0] = 450_000;
        assertEquals(450_000L, withAvg.read(true, false, 98, CHARGING));

        // Single 100 A HAL spike (> 40 A cap) is rejected with lastValid == false
        nowVal[0] = 100_000_000;
        assertEquals(0L, withAvg.read(true, false, 50, CHARGING));
        assertFalse(withAvg.lastValid());
    }

    @Test
    public void workingCurrentNowAtZeroDoesNotLeakStaleAverageImmediately() {
        final int[] nowVal = {1_200_000};
        final int[] avgVal = {2_000_000};
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return nowVal[0];
            }

            @Override
            public int currentAverage() {
                return avgVal[0];
            }
        }, new FakePrefs());
        // Establish working CURRENT_NOW sensor
        for (int i = 0; i < 35; i++) {
            r.read(true, false, 50, CHARGING);
        }
        assertEquals(1, r.unitMul());
        // Legitimate 0 reading at 99% CV taper must NEVER leak stale CURRENT_AVERAGE
        nowVal[0] = 0;
        for (int i = 0; i < 10; i++) {
            assertEquals("CV taper zero at 99% must stay 0", 0L, r.read(true, false, 99, CHARGING));
        }
        // Below taper (50% mustFlow), tolerate 4 transient zeros and rescue on the 5th consecutive zero
        for (int i = 0; i < 4; i++) {
            assertEquals("tick " + i + " must not inject stale CURRENT_AVERAGE", 0L,
                    r.read(true, false, 50, CHARGING));
        }
        assertEquals(2_000_000L, r.read(true, false, 50, CHARGING));
    }

    @Test
    public void pluggedMilliampStuckCalibrationHealsWhenLevelNeverRises() {
        prefs.edit().putInt("cal_unit_mul", 1000).putInt("cal_inverted", 0).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return 10_000; // 10 mA in µA, wrongly scaled to 10 A in mA
            }
        }, prefs);
        // 220 ticks at 10 A = ~611 mAh with flat level=50 -> impossible unless unit is µA
        for (int i = 0; i < 220; i++) {
            r.read(true, false, 50, CHARGING);
        }
        assertEquals(1, r.unitMul());
    }

    @Test
    public void pluggedSignHealsWhenLevelRisesUnderNegativeCurrent() {
        prefs.edit().putInt("cal_unit_mul", 1).putInt("cal_inverted", 0).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return -1_500_000; // actually inverted sensor, wrongly marked normal
            }
        }, prefs);
        for (int lvl = 40; lvl <= 43; lvl++) {
            for (int t = 0; t < 5; t++) {
                r.read(true, false, lvl, CHARGING);
            }
        }
        assertEquals(1, r.inverted());
        assertEquals(1_500_000L, r.read(true, false, 44, CHARGING));
    }

    @Test
    public void ultraFast120WOneSCurrentIsAcceptedUpTo40A() {
        prefs.edit().putInt("cal_unit_mul", 1).putInt("cal_inverted", 0).apply();
        CurrentReader r = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return 30_000_000; // 30 A into 1S cell at 4V = 120W
            }
        }, prefs);
        assertEquals(30_000_000L, r.read(true, false, 30, CHARGING));
        assertTrue(r.lastValid());
    }

    /** In-memory SharedPreferences. */
    static final class FakePrefs implements SharedPreferences {
        final Map<String, Object> values = new HashMap<>();

        @Override
        public Map<String, ?> getAll() {
            return values;
        }

        @Override
        public String getString(String key, String defValue) {
            return values.containsKey(key) ? (String) values.get(key) : defValue;
        }

        @SuppressWarnings("unchecked")
        @Override
        public Set<String> getStringSet(String key, Set<String> defValues) {
            return values.containsKey(key) ? (Set<String>) values.get(key) : defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            return values.containsKey(key) ? (Integer) values.get(key) : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            return values.containsKey(key) ? (Long) values.get(key) : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            return values.containsKey(key) ? (Float) values.get(key) : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            return values.containsKey(key) ? (Boolean) values.get(key) : defValue;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new Editor() {
                @Override
                public Editor putString(String key, String value) {
                    values.put(key, value);
                    return this;
                }

                @Override
                public Editor putStringSet(String key, Set<String> v) {
                    values.put(key, v);
                    return this;
                }

                @Override
                public Editor putInt(String key, int value) {
                    values.put(key, value);
                    return this;
                }

                @Override
                public Editor putLong(String key, long value) {
                    values.put(key, value);
                    return this;
                }

                @Override
                public Editor putFloat(String key, float value) {
                    values.put(key, value);
                    return this;
                }

                @Override
                public Editor putBoolean(String key, boolean value) {
                    values.put(key, value);
                    return this;
                }

                @Override
                public Editor remove(String key) {
                    values.remove(key);
                    return this;
                }

                @Override
                public Editor clear() {
                    values.clear();
                    return this;
                }

                @Override
                public boolean commit() {
                    return true;
                }

                @Override
                public void apply() {
                }
            };
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }
    }
}
