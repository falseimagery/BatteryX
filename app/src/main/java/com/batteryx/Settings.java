package com.batteryx;

import android.content.Context;
import android.content.SharedPreferences;

/** Typed access to user preferences. Defaults follow the product decisions in one place. */
final class Settings {
    static final String PREFS = "batteryx";

    static final int METHOD_MAH = 0;
    static final int METHOD_PCT = 1;

    static final int TEMP_C = 0;
    static final int TEMP_F = 1;

    private static final String SOT_METHOD = "sot_method";
    private static final String SOT_WINDOW_DAYS = "sot_window_days";
    private static final String HEALTH_WINDOW_DAYS = "health_window_days";
    private static final String MIN_CHARGE_PCT = "min_charge_pct";
    private static final String RATED_CYCLES = "rated_cycles";
    private static final String DESIGN_OVERRIDE = "design_override";
    private static final String TEMP_UNIT = "temp_unit";
    private static final String DETAILED_MODE = "detailed_mode";

    private final SharedPreferences prefs;

    Settings(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    SharedPreferences prefs() {
        return prefs;
    }

    /** Measured current by default: it resolves far finer than whole-% level steps. */
    int sotMethod() {
        return prefs.getInt(SOT_METHOD, METHOD_MAH);
    }

    void setSotMethod(int method) {
        prefs.edit().putInt(SOT_METHOD, method).apply();
    }

    int sotWindowDays() {
        return prefs.getInt(SOT_WINDOW_DAYS, 7);
    }

    void setSotWindowDays(int days) {
        prefs.edit().putInt(SOT_WINDOW_DAYS, days).apply();
    }

    long sotWindowMs() {
        return sotWindowDays() * 86_400_000L;
    }

    int healthWindowDays() {
        return prefs.getInt(HEALTH_WINDOW_DAYS, 30);
    }

    void setHealthWindowDays(int days) {
        prefs.edit().putInt(HEALTH_WINDOW_DAYS, days).apply();
    }

    long healthWindowMs() {
        return healthWindowDays() * 86_400_000L;
    }

    /** Minimum % gained for a charge session to count toward health. */
    int minChargePct() {
        return prefs.getInt(MIN_CHARGE_PCT, 60);
    }

    void setMinChargePct(int pct) {
        prefs.edit().putInt(MIN_CHARGE_PCT, pct).apply();
    }

    /** Full cycles until the battery is expected to reach 80% health. */
    int ratedCycles() {
        return prefs.getInt(RATED_CYCLES, 1000);
    }

    void setRatedCycles(int cycles) {
        prefs.edit().putInt(RATED_CYCLES, cycles).apply();
    }

    int designOverride() {
        return prefs.getInt(DESIGN_OVERRIDE, 0);
    }

    void setDesignOverride(int mah) {
        prefs.edit().putInt(DESIGN_OVERRIDE, mah).apply();
    }

    int tempUnit() {
        return prefs.getInt(TEMP_UNIT, TEMP_C);
    }

    boolean fahrenheit() {
        return tempUnit() == TEMP_F;
    }

    void setTempUnit(int unit) {
        prefs.edit().putInt(TEMP_UNIT, unit == TEMP_F ? TEMP_F : TEMP_C).apply();
    }

    boolean detailedMode() {
        return prefs.getBoolean(DETAILED_MODE, false);
    }

    void setDetailedMode(boolean enabled) {
        prefs.edit().putBoolean(DETAILED_MODE, enabled).apply();
    }

    /** Clears every preference except the chosen language, which is how the user reads the app. */
    void eraseAll() {
        String language = prefs.getString(Lang.PREF, null);
        SharedPreferences.Editor e = prefs.edit().clear();
        if (language != null) {
            e.putString(Lang.PREF, language);
        }
        e.commit();
    }
}
