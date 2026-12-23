package com.batteryx;

import android.content.SharedPreferences;
import android.os.Bundle;

import java.util.Locale;

/**
 * Pure-Java hardware quirk normalisers for Android battery telemetry:
 * <ul>
 *   <li>{@link #normalizeDesignMah}: handles ROMs that store design capacity in µAh instead of mAh.</li>
 *   <li>{@link #normalizeChargeCounterMah}: detects whether CHARGE_COUNTER reports µAh or mAh and rejects
 *       sentinel values.</li>
 *   <li>{@link #normalizeVoltageMv} / {@link #extractVoltageMv}: scales volt-unit readings to mV and recovers
 *       real cell voltage from OEM broadcast extras when EXTRA_VOLTAGE is a 1000-mV stub.</li>
 *   <li>{@link TempScale}: detects kernels that report battery temperature in whole °C rather than tenths of °C.</li>
 *   <li>{@link #inferCellScale}: detects 2S/2P current-vs-design half-scale mismatches without false positives on
 *       genuinely degraded 1S cells.</li>
 * </ul>
 */
final class SensorNormalizer {
    /** Valid design capacity bounds after µAh→mAh normalisation (phones through large tablets). */
    static final int MIN_DESIGN_MAH = 500;
    static final int MAX_DESIGN_MAH = 30_000;
    /** Raw design capacities at or above this threshold are assumed to be in µAh and divided by 1,000. */
    static final double DESIGN_UAH_THRESHOLD = 100_000.0;

    /** Physically plausible current ceiling (40 A = 40,000,000 µA, covering 120–150 W 1S charge-pump phones). */
    static final long MAX_PLAUSIBLE_UA = 40_000_000L;

    /** Valid Android 14+ BATTERY_PROPERTY_STATE_OF_HEALTH range; 100 is excluded because OEMs often stub it. */
    static final int MIN_NATIVE_SOH = 1;
    static final int MAX_NATIVE_SOH = 99;

    private static final String[] VOLT_EXCLUDE = {
            "charg", "design", "ocv", "limit", "protect", "usb", "input", "adapter", "max", "min",
            "vbus", "bus", "pd", "qc", "pps", "hv", "dc", "wireless", "wls", "wired", "otg",
            "sink", "source", "thresh", "cutoff", "over", "under", "term", "float", "nominal",
            "rated", "target", "full", "empty"
    };

    private SensorNormalizer() {
    }

    /** Normalises a raw PowerProfile capacity (mAh or µAh) to whole mAh, or 0 if out of range. */
    static int normalizeDesignMah(double raw) {
        if (Double.isNaN(raw) || Double.isInfinite(raw) || raw <= 0) {
            return 0;
        }
        double mah = raw >= DESIGN_UAH_THRESHOLD ? raw / 1000.0 : raw;
        int rounded = (int) Math.round(mah);
        return rounded >= MIN_DESIGN_MAH && rounded <= MAX_DESIGN_MAH ? rounded : 0;
    }

    /**
     * Converts a raw {@code BATTERY_PROPERTY_CHARGE_COUNTER} reading to mAh, automatically handling devices
     * that report in mAh instead of the documented µAh. Returns -1 when invalid or sentinel.
     */
    static double normalizeChargeCounterMah(int raw, int level, int designMah) {
        if (raw <= 0 || raw == Integer.MIN_VALUE || raw == Integer.MAX_VALUE) {
            return -1;
        }
        double asUah = raw / 1000.0;
        double asMah = raw;
        if (designMah > 0 && level >= 1) {
            double expected = designMah * (level / 100.0);
            double rUah = asUah / expected;
            double rMah = asMah / expected;
            boolean uahOk = rUah >= 0.20 && rUah <= 2.00;
            boolean mahOk = rMah >= 0.20 && rMah <= 2.00;
            if (uahOk && !mahOk) {
                return asUah;
            }
            if (mahOk && !uahOk) {
                return asMah;
            }
            if (uahOk) {
                return Math.abs(Math.log(rUah)) <= Math.abs(Math.log(rMah)) ? asUah : asMah;
            }
            // Out of expected band for both units: still return standard µAh conversion if physically positive
            // and reasonable so downstream plausibility checks can judge it consistently.
            return raw >= 100_000 ? asUah : (raw >= 50 && raw <= MAX_DESIGN_MAH ? asMah : -1);
        }
        if (raw >= 100_000) {
            return asUah;
        }
        if (level >= 1 && raw >= 50 && raw <= MAX_DESIGN_MAH) {
            return asMah;
        }
        return asUah >= 10.0 ? asUah : -1;
    }

    /**
     * Normalises a raw voltage reading to millivolts: scales volt-unit values ((0, 15] V, preserving fractional
     * volts) by 1,000, scales microvolt values ([1,000,000, 15,000,000] µV) by 1/1,000, and rejects impossible
     * values outside [2,000, 15,000] mV. Returns 0 when invalid.
     */
    static int normalizeVoltageMv(double raw) {
        if (Double.isNaN(raw) || Double.isInfinite(raw) || raw <= 0) {
            return 0;
        }
        double mv;
        if (raw <= 15.0) {
            mv = raw * 1000.0;
        } else if (raw >= 1_000_000.0 && raw <= 15_000_000.0) {
            mv = raw / 1000.0;
        } else {
            mv = raw;
        }
        int rounded = (int) Math.round(mv);
        return rounded >= 2000 && rounded <= 15_000 ? rounded : 0;
    }

    /** Integer overload of {@link #normalizeVoltageMv(double)}. */
    static int normalizeVoltageMv(int raw) {
        return normalizeVoltageMv((double) raw);
    }

    /**
     * Extracts pack voltage (mV) from {@code ACTION_BATTERY_CHANGED} extras. Handles OEM ROMs that store
     * {@code "voltage"} as a Float/Double/Long or in microvolts/volts. When EXTRA_VOLTAGE is missing or a low
     * stub (≤ 2000 mV), scans non-excluded "*volt*" extras; when EXTRA_VOLTAGE is an exact multiple of 1000 mV
     * above 2000 mV (e.g. a real 4000 mV crossing), only prefers explicit battery/cell voltage extras so charger
     * bus voltages (such as 9 V USB-PD) can never spoof a 2S pack.
     */
    static int extractVoltageMv(int primaryRaw, Bundle extras) {
        int primary = normalizeVoltageMv(primaryRaw);
        if (primary == 0 && extras != null && extras.containsKey("voltage")) {
            primary = normalizeVoltageMv(readBundleNumber(extras, "voltage"));
        }
        if (primary > 0 && primary % 1000 != 0) {
            return primary;
        }
        if (extras != null) {
            for (String key : extras.keySet()) {
                int candidate = resolveExtraVoltage(primary, key, readBundleNumber(extras, key));
                if (candidate > 0) {
                    return candidate;
                }
            }
        }
        return primary;
    }

    /** Evaluates one vendor extra voltage candidate against primary voltage and key safety rules; 0 if rejected. */
    static int resolveExtraVoltage(int primary, String key, double rawNum) {
        if (key == null || "voltage".equals(key) || Double.isNaN(rawNum)) {
            return 0;
        }
        String lower = key.toLowerCase(Locale.ROOT);
        if (!lower.contains("volt") || excludedVoltKey(lower)) {
            return 0;
        }
        boolean requireCellKey = primary > 2000;
        if (requireCellKey && !lower.contains("batt") && !lower.contains("cell") && !lower.contains("pack")) {
            return 0;
        }
        int candidate = normalizeVoltageMv(rawNum);
        if (candidate >= 2500 && candidate <= 10_000 && candidate % 1000 != 0) {
            if (!requireCellKey || Math.abs(candidate - primary) <= 1000) {
                return candidate;
            }
        }
        return 0;
    }

    @SuppressWarnings("deprecation")
    private static double readBundleNumber(Bundle extras, String key) {
        Object obj = extras.get(key);
        if (obj instanceof Number) {
            return ((Number) obj).doubleValue();
        }
        if (obj instanceof String) {
            try {
                return Double.parseDouble(((String) obj).trim());
            } catch (NumberFormatException ignored) {
                return Double.NaN;
            }
        }
        return Double.NaN;
    }

    private static boolean excludedVoltKey(String lowerKey) {
        for (String bad : VOLT_EXCLUDE) {
            if (lowerKey.contains(bad)) {
                return true;
            }
        }
        return false;
    }

    /** Validates Android 14+ BATTERY_PROPERTY_STATE_OF_HEALTH: accepts 1..99 and ignores 100/sentinel stubs. */
    static int normalizeNativeSoh(int raw) {
        return raw >= MIN_NATIVE_SOH && raw <= MAX_NATIVE_SOH ? raw : -1;
    }

    /** Detects Silicon-Carbon anode battery chemistry from {@code BatteryManager.EXTRA_TECHNOLOGY}. */
    static boolean isSiliconCarbon(String technology) {
        if (technology == null || technology.isEmpty()) {
            return false;
        }
        String t = technology.toLowerCase(Locale.ROOT);
        return t.contains("silicon") || t.contains("si-") || t.contains("-si") || t.contains("sic");
    }

    /**
     * Determines whether current-sensor capacity readings should be multiplied by 2 to match {@code designMah}.
     *
     * <p>Returns 2 only with direct physical evidence:
     * <ul>
     *   <li>Either {@code dualCell} (voltage ≥ 6 V proved a 2S pack) AND observed sensor-space capacity sits in
     *       [0.30, 0.62] × designMah (meaning designMah is 1S-equivalent total capacity while CURRENT_NOW reads
     *       2S pack current), OR</li>
     *   <li>Paired CHARGE_COUNTER / CURRENT_NOW integration directly measured a ~2× ratio ({@code pairedScale == 2})
     *       AND observed sensor-space capacity sits in [0.30, 0.62] × designMah (or no capacity is measured yet).</li>
     * </ul>
     * Never doubles a genuinely worn single-cell battery whose voltage is < 6 V and has no 2× pairing proof.
     */
    static int inferCellScale(boolean dualCell, int pairedScale, double rawSensorCapMah, int designMah) {
        return inferCellScale(dualCell, pairedScale, rawSensorCapMah, designMah, false);
    }

    /**
     * Overload preventing a worn battery whose capacity previously sat in the healthy unscaled band (> 70% of
     * {@code designMah}) from flipping from ×1 to ×2 as it ages below 62%.
     */
    static int inferCellScale(boolean dualCell, int pairedScale, double rawSensorCapMah, int designMah,
                              boolean everHealthyUnscaled) {
        if (everHealthyUnscaled) {
            return 1;
        }
        if (designMah <= 0) {
            return pairedScale == 2 ? 2 : 1;
        }
        if (rawSensorCapMah > 0) {
            double ratio = rawSensorCapMah / designMah;
            boolean halfBand = ratio >= 0.30 && ratio <= 0.62;
            if ((dualCell || pairedScale == 2) && halfBand) {
                return 2;
            }
            return 1;
        }
        return pairedScale == 2 ? 2 : 1;
    }

    /**
     * Tracks raw {@code EXTRA_TEMPERATURE} readings to detect broken kernels that report whole °C (e.g. 32)
     * instead of Android's tenths of °C (320). Reverts immediately if any reading ever exceeds 100.
     */
    static final class TempScale {
        private static final String PREF_WHOLE = "cal_temp_whole";
        static final int MIN_SAMPLES = 50;
        static final long MIN_SPAN_MS = 6 * 3_600_000L;
        static final int MIN_WARM_SAMPLES = 10;

        private final SharedPreferences prefs;
        private boolean whole;
        private long firstWall = -1;
        private int samples;
        private int warmSamples;
        private int maxAbs;

        TempScale(SharedPreferences prefs) {
            this.prefs = prefs;
            this.whole = prefs != null && prefs.getBoolean(PREF_WHOLE, false);
        }

        boolean isWhole() {
            return whole;
        }

        /** Updates scale detection from a raw EXTRA_TEMPERATURE reading and returns normalised tenths of °C. */
        int normalize(int raw, long wallMs) {
            int abs = Math.abs(raw);
            if (abs > 100) {
                if (whole) {
                    whole = false;
                    if (prefs != null) {
                        prefs.edit().remove(PREF_WHOLE).apply();
                    }
                }
                firstWall = -1;
                samples = 0;
                warmSamples = 0;
                maxAbs = 0;
                return raw;
            }
            if (!whole) {
                if (firstWall < 0 || wallMs < firstWall) {
                    firstWall = wallMs;
                    samples = 0;
                    warmSamples = 0;
                    maxAbs = 0;
                }
                samples++;
                if (raw >= 15 && raw <= 55) {
                    warmSamples++;
                }
                if (abs > maxAbs) {
                    maxAbs = abs;
                }
                if (samples >= MIN_SAMPLES
                        && wallMs - firstWall >= MIN_SPAN_MS
                        && maxAbs >= 15 && maxAbs <= 55
                        && warmSamples >= MIN_WARM_SAMPLES) {
                    whole = true;
                    if (prefs != null) {
                        prefs.edit().putBoolean(PREF_WHOLE, true).apply();
                    }
                }
            }
            return whole ? raw * 10 : raw;
        }

        void reset() {
            whole = false;
            firstWall = -1;
            samples = 0;
            warmSamples = 0;
            maxAbs = 0;
            if (prefs != null) {
                prefs.edit().remove(PREF_WHOLE).apply();
            }
        }
    }
}
