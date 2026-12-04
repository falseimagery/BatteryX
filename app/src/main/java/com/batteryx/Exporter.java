package com.batteryx;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes every log since install into one ZIP for external analysis: a README describing every file and
 * column, a summary.json with the device, settings, calibration and every computed figure, and one CSV per
 * table. Times are given both as epoch milliseconds and as local ISO-8601; numbers use a dot decimal.
 */
final class Exporter {
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String LOCAL = "'localtime'";

    private Exporter() {
    }

    static String fileName() {
        return "BatteryX-export-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".zip";
    }

    static void write(Context context, Engine engine, OutputStream out) throws IOException, JSONException {
        Snapshot s = Stats.compute(engine);
        ZipOutputStream zip = new ZipOutputStream(out);
        Writer w = new BufferedWriter(new OutputStreamWriter(zip, UTF8), 1 << 16);
        try {
            entry(zip, w, "README.md");
            w.write(readme());
            entry(zip, w, "summary.json");
            w.write(summary(context, engine, s).toString(2));
            table(zip, w, engine.db, "events.csv", "SELECT id, ts AS ts_ms, " + iso("ts") + " AS time_local, uptime_ms,"
                    + " type, level, status, CASE status WHEN 2 THEN 'charging' WHEN 3 THEN 'discharging'"
                    + " WHEN 4 THEN 'not_charging' WHEN 5 THEN 'full' ELSE 'unknown' END AS status_name, plugged,"
                    + " health, mv, deci / 10.0 AS temp_c, screen_on, ma, cc_mah, detail FROM events ORDER BY ts, id");
            table(zip, w, engine.db, "segments.csv", "SELECT id, screen_on, start AS start_ms,"
                    + " " + iso("start") + " AS start_local, end AS end_ms, " + iso("end") + " AS end_local,"
                    + " dur_ms, CASE WHEN sleep_ms >= 0 THEN sleep_ms END AS sleep_ms,"
                    + " ms AS measured_ms, CASE WHEN dur_ms > 0 THEN ms * 1.0 / dur_ms END AS coverage,"
                    + " mas / 3600.0 AS measured_mah, CASE WHEN ms > 0 THEN mas * 1000.0 / ms END AS avg_drain_ma,"
                    + " -pct AS pct_dropped,"
                    + " CASE WHEN cc_valid = 1 OR (cc_valid = -1 AND cc_mah >= 0) THEN cc_mah END AS gauge_drop_mah"
                    + " FROM segments ORDER BY start, id");
            table(zip, w, engine.db, "charges.csv", "SELECT id, start AS start_ms, " + iso("start") + " AS start_local,"
                    + " end AS end_ms, " + iso("end") + " AS end_local, start_level, end_level,"
                    + " end_level - start_level AS gained_pct, mah AS charged_mah,"
                    + " CASE WHEN overcharge_mah >= 0 THEN overcharge_mah END AS overcharge_mah,"
                    + " dur_ms, full_ms, t80_ms AS t80_to_100_ms,"
                    + " avg_ma, peak_ma, avg_w, peak_w, plug, edge_from, edge_to, edge_mah, active_ms, covered_ms,"
                    + " CASE WHEN active_ms > 0 THEN covered_ms * 1.0 / active_ms END AS coverage,"
                    + " CASE WHEN edge_active_ms >= 0 THEN edge_active_ms END AS edge_active_ms,"
                    + " CASE WHEN edge_covered_ms >= 0 THEN edge_covered_ms END AS edge_covered_ms,"
                    + " CASE WHEN edge_active_ms > 0 THEN edge_covered_ms * 1.0 / edge_active_ms END AS edge_coverage,"
                    + " terminated, gap,"
                    + " CASE WHEN capacity > 0 AND NOT (edge_active_ms < 0 AND active_ms > 0 AND covered_ms < "
                    + Double.toString(Calc.MIN_COVERAGE) + " * active_ms) THEN capacity END AS capacity_mah,"
                    + " full_detected,"
                    + " COALESCE(temp_c, CASE WHEN EXISTS (SELECT 1 FROM temps) THEN"
                    + " (SELECT AVG(deci) / 10.0 FROM charge_samples s"
                    + " WHERE s.charge_start = charges.start AND s.level < charges.end_level) END) AS charging_temp_c"
                    + " FROM charges ORDER BY start, id");
            table(zip, w, engine.db, "charge_samples.csv", "SELECT charge_start AS charge_start_ms, ts AS ts_ms,"
                    + " " + iso("ts") + " AS time_local, level, ma, mv, deci / 10.0 AS temp_c,"
                    + " CASE WHEN ma IS NOT NULL THEN ma * mv / 1000000.0 END AS watts"
                    + " FROM charge_samples ORDER BY ts");
            table(zip, w, engine.db, "discharges.csv", "SELECT id, start AS start_ms, " + iso("start") + " AS start_local,"
                    + " end AS end_ms, " + iso("end") + " AS end_local, dur_ms, drop_pct,"
                    + " CASE WHEN dur_ms > 0 THEN drop_pct * 3600000.0 / dur_ms END AS pct_per_hour"
                    + " FROM discharges ORDER BY start, id");
            table(zip, w, engine.db, "temperatures.csv", "SELECT ts AS ts_ms, " + iso("ts") + " AS time_local,"
                    + " deci / 10.0 AS temp_c FROM temps ORDER BY ts");
            w.flush();
            zip.closeEntry();
            zip.finish();
        } finally {
            w.close();
        }
    }

    private static String iso(String column) {
        return "strftime('%Y-%m-%dT%H:%M:%S', " + column + " / 1000, 'unixepoch', " + LOCAL + ")";
    }

    private static void entry(ZipOutputStream zip, Writer w, String name) throws IOException {
        w.flush();
        zip.putNextEntry(new ZipEntry(name));
    }

    private static void table(ZipOutputStream zip, Writer w, Db db, String name, String sql) throws IOException {
        entry(zip, w, name);
        try (Cursor c = db.exportQuery(sql)) {
            int cols = c.getColumnCount();
            for (int i = 0; i < cols; i++) {
                if (i > 0) {
                    w.write(',');
                }
                w.write(c.getColumnName(i));
            }
            w.write('\n');
            while (c.moveToNext()) {
                for (int i = 0; i < cols; i++) {
                    if (i > 0) {
                        w.write(',');
                    }
                    int type = c.getType(i);
                    if (type == Cursor.FIELD_TYPE_FLOAT) {
                        w.write(number(c.getDouble(i)));
                    } else if (type != Cursor.FIELD_TYPE_NULL) {
                        w.write(csv(c.getString(i)));
                    }
                }
                w.write('\n');
            }
        }
    }

    /**
     * A REAL in full: the shortest decimal that reads back as the same double, where Cursor.getString would cut it
     * to 6 significant digits. Very large or small values use E notation (1.0E-5); -0.0 is written as 0.0.
     */
    static String number(double v) {
        return Double.toString(v == 0 ? 0.0 : v);
    }

    static String csv(String v) {
        if (v.indexOf(',') < 0 && v.indexOf('"') < 0 && v.indexOf('\n') < 0 && v.indexOf('\r') < 0) {
            return v;
        }
        return '"' + v.replace("\"", "\"\"") + '"';
    }

    private static JSONObject summary(Context context, Engine e, Snapshot s) throws JSONException {
        JSONObject root = new JSONObject();
        long now = System.currentTimeMillis();
        root.put("export_time_ms", now);
        root.put("export_time_local", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).format(new Date(now)));
        TimeZone tz = TimeZone.getDefault();
        root.put("timezone", tz.getID());
        root.put("utc_offset_minutes", tz.getOffset(now) / 60_000);

        JSONObject app = new JSONObject();
        try {
            PackageInfo p = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            app.put("version_name", p.versionName);
            app.put("first_install_ms", p.firstInstallTime);
            app.put("last_update_ms", p.lastUpdateTime);
        } catch (Exception ignored) {
            // Leave the version out.
        }
        app.put("measuring_service_running", MonitorService.isRunning());
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        app.put("battery_optimisation_exempt", pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName()));
        root.put("app", app);

        JSONObject dev = new JSONObject();
        dev.put("manufacturer", Build.MANUFACTURER);
        dev.put("brand", Build.BRAND);
        dev.put("model", Build.MODEL);
        dev.put("device", Build.DEVICE);
        dev.put("product", Build.PRODUCT);
        dev.put("hardware", Build.HARDWARE);
        if (Build.VERSION.SDK_INT >= 31) {
            dev.put("soc_manufacturer", Build.SOC_MANUFACTURER);
            dev.put("soc_model", Build.SOC_MODEL);
        }
        dev.put("android_release", Build.VERSION.RELEASE);
        dev.put("sdk_int", Build.VERSION.SDK_INT);
        dev.put("security_patch", Build.VERSION.SECURITY_PATCH);
        dev.put("build_id", Build.DISPLAY);
        root.put("device", dev);

        Settings st = e.settings;
        JSONObject set = new JSONObject();
        set.put("sot_method", st.sotMethod() == Settings.METHOD_PCT ? "pct_drop" : "measured_current");
        set.put("sot_window_days", st.sotWindowDays());
        set.put("health_window_days", st.healthWindowDays());
        set.put("min_charge_pct_for_health", st.minChargePct());
        set.put("rated_cycles_to_80pct", st.ratedCycles());
        set.put("design_override_mah", st.designOverride());
        set.put("temp_unit", st.fahrenheit() ? "F" : "C");
        set.put("language", Lang.code());
        root.put("settings", set);

        JSONObject sensor = new JSONObject();
        sensor.put("calibration", e.calibrationDetail());
        sensor.put("calibrated", e.currentCalibrated());
        sensor.put("supported", s.currentSupported);
        sensor.put("gauge_trusted", s.gaugeTrusted);
        sensor.put("gauge_distinct_levels", s.gaugeDistinctLevels);
        sensor.put("gauge_spread_pct", nan(s.gaugeSpreadPct));
        sensor.put("dual_cell_detected", s.dualCell);
        sensor.put("cell_scale_applied", s.cellScale);
        sensor.put("silicon_carbon_chemistry", s.siliconCarbon);
        sensor.put("native_soh_pct", s.nativeSohPct > 0 ? s.nativeSohPct : JSONObject.NULL);
        sensor.put("design_capacity_detected_mah", s.detectedDesignMah);
        sensor.put("design_capacity_used_mah", s.designMah);
        sensor.put("fuel_gauge_full_mah", nan(s.fuelGaugeMah > 0 ? s.fuelGaugeMah : Double.NaN));
        sensor.put("fuel_gauge_reports_design", s.fuelGaugeIsDesign);
        sensor.put("fuel_gauge_usable", s.fuelGaugeUsable);
        sensor.put("charge_counter_now_mah", nan(e.chargeCounterMah()));
        root.put("sensors", sensor);

        JSONObject now0 = new JSONObject();
        now0.put("level_pct", s.level);
        now0.put("charging", s.charging);
        now0.put("charge_stalled", s.chargeStalled);
        now0.put("charge_full", s.chargeFull);
        now0.put("voltage_mv", s.voltageMv);
        now0.put("live_watts", nan(s.liveWatts));
        now0.put("charge_eta_ms", s.chargeEtaMs);
        now0.put("temp_c", s.tempReported ? s.tempC : JSONObject.NULL);
        now0.put("phone_reported_cycles", s.phoneCycles);
        root.put("battery_now", now0);

        JSONObject sot = new JSONObject();
        sot.put("screen_on_time_left_ms", s.sotEtaMs);
        sot.put("full_charge_screen_on_time_ms", s.fullSotMs);
        sot.put("screen_on_drain_ma", nan(s.drainMa));
        sot.put("screen_on_drain_pct_per_hour", nan(s.pctPerHour));
        sot.put("rate_from", s.sotFromPct ? "pct_drop" : "measured_current");
        sot.put("window_measured_ms", s.onMsWindow);
        sot.put("window_wall_ms", s.onDurWindow);
        sot.put("window_mah", s.onMahWindow);
        sot.put("window_pct_dropped", s.onPctWindow);
        sot.put("mah_per_pct", s.perPctMah);
        sot.put("mah_per_pct_source", new String[]{"discharge", "health", "fuel_gauge", "design", "default"}[s.perPctSource]);
        sot.put("confidence_pct", nan(s.sotConfidencePct));
        sot.put("confidence_tolerance_fraction", Stats.SOT_TOLERANCE);
        sot.put("backtest_checks", s.sotChecks);
        sot.put("backtest_independent_checks", s.sotIndependentChecks);
        sot.put("backtest_min_independent_checks", SotBacktest.MIN_INDEPENDENT);
        sot.put("backtest_right_pct", nan(s.sotHitPct));
        sot.put("backtest_right_pct_95_low", nan(s.sotHitLowPct));
        sot.put("backtest_right_pct_95_high", nan(s.sotHitHighPct));
        sot.put("mah_per_pct_relative_sd", nan(s.sotConversionRelSd));
        sot.put("live_current_ma", nan(s.liveMa));
        root.put("screen_on", sot);

        JSONObject off = new JSONObject();
        off.put("screen_off_drain_pct_per_hour", nan(s.offPctPerHour));
        off.put("screen_off_drain_ma", nan(s.offMa));
        off.put("screen_off_awake_drain_ma", nan(s.offAwakeMa));
        off.put("deep_sleep_drain_ma", nan(s.deepSleepMa));
        off.put("rate_from", s.offFromGauge ? "fuel_gauge" : "pct_drop");
        off.put("window_wall_ms", s.offDurWindow);
        off.put("deep_sleep_fraction", nan(s.deepSleepFraction));
        root.put("screen_off", off);

        JSONObject health = new JSONObject();
        health.put("health_pct", nan(s.healthPct));
        health.put("capacity_mah", nan(s.healthCapacityMah > 0 ? s.healthCapacityMah : Double.NaN));
        health.put("health_source", new String[]{"none", "charges", "charges_partial", "os_soh", "fuel_gauge"}[s.healthSource]);
        health.put("sessions_used", s.healthSamples);
        health.put("outliers_rejected", s.healthOutliers);
        health.put("standard_error_pct_points", nan(s.healthSePct));
        health.put("random_standard_error_pct_points", nan(s.healthRandomSePct));
        health.put("random_degrees_of_freedom", nan(s.healthRandomDf));
        health.put("systematic_standard_error_pct_points", nan(s.healthSystematicSePct));
        health.put("leave_one_out_variance_ratio", nan(s.healthLooRatio));
        health.put("cross_check_relative_difference", nan(s.healthCrossDiff));
        health.put("cross_check_unexplained", nan(s.healthCrossExcess));
        health.put("cross_check_implied_offset_ma", nan(s.healthOffsetMa));
        health.put("offset_correction_applied", nan(s.healthOffsetCorrection));
        health.put("cross_check_method_bias_sd", nan(s.healthMethodBias));
        health.put("cross_check_unknown_sign_shift", nan(s.healthMethodShift));
        health.put("unknown_sign_shift_pct_points", nan(s.healthMethodShiftPct));
        health.put("charge_average_ma", nan(s.chargeMa));
        health.put("discharge_average_ma", nan(s.dischargeMa));
        health.put("discharge_step_relative_sd", nan(s.dischargeStepRelSd));
        health.put("discharge_runs", s.dischargeRuns);
        health.put("scatter_between_charges_pct_of_capacity", nan(s.healthScatterPct));
        health.put("prior_scatter_pct_of_capacity", Calc.PRIOR_SCATTER * 100.0);
        health.put("prior_degrees_of_freedom", Calc.PRIOR_DF);
        health.put("sensor_calibration_sd_pct_of_capacity", Calc.SENSOR_CALIBRATION * 100.0);
        health.put("confidence_pct", nan(s.healthConfidencePct));
        health.put("confidence_tolerance_pct_points", Stats.CONFIDENCE_TOLERANCE_PCT);
        health.put("discharge_capacity_mah", nan(s.dischargeCapacityMah > 0 ? s.dischargeCapacityMah : Double.NaN));
        health.put("discharge_measured_mah", s.dischargeMeasuredMah);
        health.put("discharge_measured_pct", s.dischargeMeasuredPct);
        root.put("health", health);

        JSONObject wear = new JSONObject();
        wear.put("cycles_counted_by_batteryx", s.cyclesTotal);
        wear.put("wear_cycles_counted_by_batteryx", s.wearCyclesTotal);
        wear.put("wear_cycles_per_day", nan(s.wearCyclesPerDay));
        wear.put("charge_wear_efficiency", nan(s.chargeEfficiency));
        wear.put("cycles_per_day", nan(s.cyclesPerDay));
        wear.put("first_data_ms", s.firstDataWall);
        wear.put("days_to_80pct", s.daysTo80);
        wear.put("days_to_80pct_rated", s.ratedDaysTo80);
        wear.put("days_to_80pct_trend", s.trendDaysTo80);
        wear.put("trend_points", s.trendPoints);
        wear.put("trend_span_days", nan(s.trendSpanDays));
        wear.put("trend_slope_health_pct_per_day", nan(s.trendSlopePerDay));
        wear.put("trend_slope_se_health_pct_per_day", nan(s.trendSlopeSePerDay));
        wear.put("trend_precise", s.trendPrecise);
        wear.put("trend_precision_min_standard_errors", Calc.TREND_PRECISION);
        wear.put("trend_with_temperature", s.trendWithTemperature);
        wear.put("trend_health_pct_per_degree_c", nan(s.trendPerDegree));
        wear.put("calendar_fade_pct_per_year", Calc.CALENDAR_FADE_PER_YEAR);
        root.put("wear", wear);

        JSONObject temp = new JSONObject();
        temp.put("today_min_c", nan(s.todayMinC));
        temp.put("today_avg_c_time_weighted", nan(s.todayAvgC));
        temp.put("today_max_c", nan(s.todayMaxC));
        root.put("temperature", temp);
        return root;
    }

    private static Object nan(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? JSONObject.NULL : v;
    }

    private static String readme() {
        return "# BatteryX export\n\n"
                + "Everything BatteryX recorded on this phone since it was installed, packaged for offline"
                + " analysis. All files are UTF-8. CSVs use a comma separator, a dot decimal, a header row and an empty"
                + " field for a missing value. Decimal values are written in full: the shortest form that reads back"
                + " as the same double, with E notation for very large or small values (e.g. `1.0E-5`). Every time"
                + " is given as epoch milliseconds (`*_ms`, UTC) and, where useful, as local ISO-8601 (`*_local`, the"
                + " phone's time zone, see summary.json `timezone`).\n\n"
                + "## Conventions\n\n"
                + "- Current (`ma`) is in milliamps, positive = flowing into the battery (charging), negative = out.\n"
                + "- Drain figures (`avg_drain_ma`, `measured_mah` on segments) are magnitudes (positive = drained).\n"
                + "- Levels are the whole percent Android displays. `status`: 2 charging, 3 discharging, 4 not"
                + " charging, 5 full, 1 unknown. `plugged`: 0 battery, 1 AC, 2 USB, 4 wireless, 8 dock. `health`:"
                + " 2 good, 3 overheat, 4 dead, 5 over-voltage, 6 failure, 7 cold, 1 unknown.\n"
                + "- `mv` is battery voltage in millivolts, `temp_c` battery temperature in °C.\n"
                + "- `cc_mah` is the fuel gauge's remaining-charge counter. On some phones (e.g. Samsung) it is only"
                + " level × a fixed number, not a measurement; summary.json `sensors.gauge_trusted` says which. That"
                + " verdict is taken while the level is 80% or more (the first one at any level from 10%) and kept"
                + " below 80%, where whole-% rounding is too coarse to tell a real counter from level × design;"
                + " `sensors.fuel_gauge_usable` is what the counter looks like at export time.\n\n"
                + "## How BatteryX measures\n\n"
                + "- A foreground service reads the battery current every 2 s with the screen on, every 5 s while a"
                + " charge is measured (CPU kept awake), and every 10 s otherwise without a wake lock, so deep"
                + " sleep shows up as unmeasured time. Current is integrated with the trapezoid rule; a gap longer"
                + " than 60 s is left unmeasured, never guessed. Readings before the sensor's unit and sign are"
                + " calibrated are not integrated.\n"
                + "- Unplugged time is split into segments, one per screen state, using a DisplayListener and syncing"
                + " live capacity before closing each segment so delayed overnight % drops land on screen-off."
                + " `coverage` = measured_ms / dur_ms.\n"
                + "- Pure continuous screen-on time left = level ÷ screen-on %/h, pooled over every screen-on segment"
                + " in the SoT window. With the measured-current method %/h = mA ÷ (mAh per displayed %), where mAh"
                + " per % comes from fully measured discharge in the health window (fallbacks: health capacity, fuel"
                + " gauge, design). The % method divides the % dropped by wall-clock screen-on time and is only used"
                + " once 5% has dropped (3% without a working current sensor). Either rate needs 3 minutes of"
                + " screen-on time first.\n"
                + "- Screen-on confidence (`screen_on.confidence_pct`) = how often the app's own past predictions were"
                + " right: the rule above is replayed over at least 60 days (scaled to 5× the data window up to 400"
                + " days), spaced at least 1 calendar hour and 10 screen-on minutes apart so heavy days cannot skew"
                + " the rate. Each time shown for the level then is compared with how many screen-on hours that much"
                + " battery really lasted afterwards; right = within ±"
                + Math.round(Stats.SOT_TOLERANCE * 100) + "% (`confidence_tolerance_fraction`). Outcomes are"
                + " measured as the prediction is (measured mAh, or % for the % method). For the measured-current"
                + " method each check is widened by `mah_per_pct_relative_sd`. Shown as (right × n + 1) ÷ (n + 2)"
                + " over the n non-overlapping independent checks, from " + SotBacktest.MIN_INDEPENDENT + " of those.\n"
                + "- Screen-off drain (`screen_off` in summary.json) uses the trusted fuel gauge's counter drop over"
                + " all screen-off time, otherwise the % dropped once at least 2% (or 6 h) has accumulated, and splits"
                + " screen-off awake mA from residual deep-sleep mA (capped at the awake drain rate).\n"
                + "- Charge capacity = mAh charged between the widest pause-free interior level edges (second edge"
                + " after start/resume to the one before the last) ÷ the % between them × 100. Post-100% CV top-off"
                + " (`overcharge_mah`) is logged separately so it never biases partial-vs-full capacity estimates."
                + " Pauses longer than 60 s (e.g. Adaptive Charging overnight holds) split the run so unmeasured standby"
                + " drain never inflates capacity. The integrator must cover at least 98% between edges (`edge_coverage`).\n"
                + "- Battery health = weighted mean of the capacities of charges in the health window that gained at"
                + " least the minimum %, each weighted by its measured edge span, with MAD outlier rejection (≥4"
                + " sessions), ÷ design capacity. Confidence = Student's t uncertainty budget (±2 pts): random scatter"
                + " pooled with a 2% × 3 df prior and LOO self-check, plus systematic 1% sensor gain error and"
                + " cross-check against discharge capacity (current-sensor offset model only when discharge used the"
                + " same sensor with chargeMa ≥ 2× dischargeMa and |offset| ≤ 50 mA; trusted fuel-gauge disagreements"
                + " count directly as methodBias without shrinking).\n"
                + "- 80% health in: robust outlier-screened least-squares trend on time (and time-weighted charging"
                + " temperature when 6+ warm charges span ≥30 days), requiring ≥30 days, ≥4 SE below zero, ≥2 df and"
                + " 99% Student's t significance; otherwise the rated pace plus 2.5%/yr calendar fade.\n\n"
                + "## Files\n\n"
                + "- `summary.json`: device, app, settings, sensor calibration and every figure BatteryX computed at"
                + " export time.\n"
                + "- `events.csv`: every state change, in order.\n"
                + "- `segments.csv`: every unplugged stretch of one screen state.\n"
                + "- `charges.csv`: every charge session; `capacity_mah` empty when not valid for health;"
                + " `charging_temp_c` the time-weighted mean battery temperature below end_level.\n"
                + "- `charge_samples.csv`: each charge's curve (every 30 s, at every level step, 5 min after"
                + " termination), joined to charges by `charge_start_ms` = charges.start_ms.\n"
                + "- `discharges.csv`: every unplugged stretch from unplug to plug-in.\n"
                + "- `temperatures.csv`: battery temperature every minute, and at once on a 1 °C jump.\n";
    }
}
