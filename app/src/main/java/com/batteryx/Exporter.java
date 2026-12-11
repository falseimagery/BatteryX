package com.batteryx;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.os.BatteryManager;
import android.os.Build;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.Charset;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Writes every log since install into one ZIP for external analysis: a README describing every file and
 * column, a summary.json with device info, settings, calibration, diagnostics, 30-day rollups, learned charge
 * curves and every computed metric, a per-day rollup CSV, and one CSV per raw table. Times are given both as
 * epoch milliseconds and as local ISO-8601; numbers use a dot decimal.
 */
final class Exporter {
    static final int SCHEMA_VERSION = 2;
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String LOCAL = "'localtime'";
    private static final double DAY_MS = 86_400_000.0;
    private static final double HOUR_MS = 3_600_000.0;

    private Exporter() {
    }

    static String fileName() {
        return "BatteryX-export-" + new SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(new Date()) + ".zip";
    }

    static void write(Context context, Engine engine, OutputStream out) throws IOException, JSONException {
        Snapshot s = Stats.compute(engine);
        DetailedData d = DetailedData.compute(engine, s, -1);
        long now = System.currentTimeMillis();
        ZipOutputStream zip = new ZipOutputStream(out);
        Writer w = new BufferedWriter(new OutputStreamWriter(zip, UTF8), 1 << 16);
        try {
            entry(zip, w, "README.md");
            w.write(readme());
            entry(zip, w, "summary.json");
            w.write(summary(context, engine, s, d, now).toString(2));
            writeDailySummaryCsv(zip, w, engine.db, s);
            table(zip, w, engine.db, "events.csv", "SELECT id, ts AS ts_ms, " + iso("ts") + " AS time_local, uptime_ms,"
                    + " type, level, status, CASE status WHEN 2 THEN 'charging' WHEN 3 THEN 'discharging'"
                    + " WHEN 4 THEN 'not_charging' WHEN 5 THEN 'full' ELSE 'unknown' END AS status_name, plugged,"
                    + " health, mv, deci / 10.0 AS temp_c, screen_on, ma, cc_mah, detail FROM events ORDER BY ts, id");
            table(zip, w, engine.db, "segments.csv", "SELECT id, screen_on, start AS start_ms,"
                    + " " + iso("start") + " AS start_local, end AS end_ms, " + iso("end") + " AS end_local,"
                    + " dur_ms, CASE WHEN sleep_ms >= 0 THEN sleep_ms END AS sleep_ms,"
                    + " CASE WHEN sleep_ms >= 0 THEN MAX(0, dur_ms - sleep_ms) END AS awake_ms,"
                    + " CASE WHEN sleep_ms >= 0 AND dur_ms > 0 THEN MIN(1.0, sleep_ms * 1.0 / dur_ms) END"
                    + " AS deep_sleep_fraction,"
                    + " ms AS measured_ms, CASE WHEN dur_ms > 0 THEN ms * 1.0 / dur_ms END AS coverage,"
                    + " mas / 3600.0 AS measured_mah, CASE WHEN ms > 0 THEN mas * 1000.0 / ms END AS avg_drain_ma,"
                    + " -pct AS pct_dropped,"
                    + " CASE WHEN cc_valid = 1 OR (cc_valid = -1 AND cc_mah >= 0) THEN cc_mah END AS gauge_drop_mah"
                    + " FROM segments ORDER BY start, id");
            writeChargesCsv(zip, w, engine.db, engine.settings, s, now);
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

    private static String localDay(String column) {
        return "strftime('%Y-%m-%d', " + column + " / 1000, 'unixepoch', " + LOCAL + ")";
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
                    writeCursorCell(w, c, i);
                }
                w.write('\n');
            }
        }
    }

    private static void writeCursorCell(Writer w, Cursor c, int col) throws IOException {
        int type = c.getType(col);
        if (type == Cursor.FIELD_TYPE_FLOAT) {
            w.write(number(c.getDouble(col)));
        } else if (type != Cursor.FIELD_TYPE_NULL) {
            w.write(csv(c.getString(col)));
        }
    }

    private static void writeChargesCsv(ZipOutputStream zip, Writer w, Db db, Settings st, Snapshot s, long now)
            throws IOException {
        String minCov = Double.toString(Calc.MIN_COVERAGE);
        String sql = "SELECT id, start AS start_ms, " + iso("start") + " AS start_local,"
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
                + " CASE WHEN capacity > 0 AND NOT (int_capacity < 0 AND edge_active_ms < 0 AND active_ms > 0"
                + " AND covered_ms < " + minCov + " * active_ms) THEN capacity END AS capacity_mah,"
                + " CASE WHEN int_capacity > 0 THEN int_capacity END AS int_capacity_mah,"
                + " CASE WHEN cc_start_mah > 0 THEN cc_start_mah END AS cc_start_mah,"
                + " CASE WHEN cc_end_mah > 0 THEN cc_end_mah END AS cc_end_mah,"
                + " bypass_ms,"
                + " full_detected,"
                + " COALESCE(temp_c, CASE WHEN EXISTS (SELECT 1 FROM temps) THEN"
                + " (SELECT AVG(deci) / 10.0 FROM charge_samples s"
                + " WHERE s.charge_start = charges.start AND s.level < charges.end_level) END) AS charging_temp_c,"
                + " excluded"
                + " FROM charges ORDER BY start, id";

        // Identify exact in-window health sessions and ±30% median outliers matching Stats.health().
        long healthSince = now - st.healthWindowMs();
        int minPct = st.minChargePct();
        boolean partialMode = s.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL;
        boolean allowHalf = s.dualCell || s.cellScale > 1;
        boolean halfScale = s.cellScale == 2;
        int cellScale = Math.max(1, s.cellScale);
        List<DetailedData.HealthPoint> inWindow = new ArrayList<>();
        try (Cursor pre = db.exportQuery(
                "SELECT id, end, start_level, end_level, edge_from, edge_to,"
                        + " CASE WHEN capacity > 0 AND NOT (int_capacity < 0 AND edge_active_ms < 0 AND active_ms > 0"
                        + " AND covered_ms < " + minCov + " * active_ms) THEN capacity ELSE -1 END,"
                        + " excluded, int_capacity, cc_start_mah, cc_end_mah"
                        + " FROM charges WHERE end >= " + healthSince + " ORDER BY start, id")) {
            Db.Charge tmp = new Db.Charge();
            while (pre.moveToNext()) {
                long id = pre.getLong(0);
                tmp.startLevel = pre.getInt(2);
                tmp.endLevel = pre.getInt(3);
                tmp.edgeFrom = pre.getInt(4);
                tmp.edgeTo = pre.getInt(5);
                tmp.capacity = pre.getDouble(6);
                tmp.excluded = pre.getInt(7) != 0;
                tmp.intCapacity = pre.getDouble(8);
                tmp.ccStartMah = pre.getDouble(9);
                tmp.ccEndMah = pre.getDouble(10);
                boolean qualifies = partialMode
                        ? Stats.countsForHealthPartial(tmp, minPct)
                        : Stats.countsForHealth(tmp, minPct);
                if (qualifies && Calc.plausible(tmp.capacity, s.designMah, allowHalf)
                        && !Calc.isBoundPinned(tmp.capacity, s.designMah, halfScale)
                        && !Calc.isCounterSourced(tmp.capacity, tmp.intCapacity,
                        Math.max(0, tmp.endLevel - tmp.startLevel), tmp.ccStartMah, tmp.ccEndMah)) {
                    DetailedData.HealthPoint hp = new DetailedData.HealthPoint();
                    hp.ts = id; // store row id for exact O(1) lookup
                    hp.capacityMah = tmp.capacity * cellScale;
                    inWindow.add(hp);
                }
            }
        }
        DetailedData.markHealthOutliers(inWindow, s.designMah);
        Set<Long> usedHealthIds = new HashSet<>();
        Set<Long> outlierIds = new HashSet<>();
        for (DetailedData.HealthPoint hp : inWindow) {
            if (hp.outlier) {
                outlierIds.add(hp.ts);
            } else {
                usedHealthIds.add(hp.ts);
            }
        }

        entry(zip, w, "charges.csv");
        try (Cursor c = db.exportQuery(sql)) {
            int cols = c.getColumnCount();
            int colId = c.getColumnIndex("id");
            int colStartLevel = c.getColumnIndex("start_level");
            int colEndLevel = c.getColumnIndex("end_level");
            int colPlug = c.getColumnIndex("plug");
            int colCap = c.getColumnIndex("capacity_mah");
            int colTemp = c.getColumnIndex("charging_temp_c");
            for (int i = 0; i < cols; i++) {
                if (i > 0) {
                    w.write(',');
                }
                w.write(c.getColumnName(i));
            }
            w.write(",plug_name,capacity_scaled_mah,health_pct,wear_cycles,charge_efficiency,"
                    + "used_for_health,is_outlier\n");
            while (c.moveToNext()) {
                for (int i = 0; i < cols; i++) {
                    if (i > 0) {
                        w.write(',');
                    }
                    writeCursorCell(w, c, i);
                }
                long id = c.getLong(colId);
                int startLevel = c.getInt(colStartLevel);
                int endLevel = c.getInt(colEndLevel);
                int gained = Math.max(0, endLevel - startLevel);
                int plug = c.getInt(colPlug);
                double cap = c.isNull(colCap) ? Double.NaN : c.getDouble(colCap);
                double tempC = c.isNull(colTemp) ? Double.NaN : c.getDouble(colTemp);
                double capScaled = !Double.isNaN(cap) && cap > 0 ? cap * cellScale : Double.NaN;
                double healthPct = !Double.isNaN(capScaled) && s.designMah > 0
                        ? capScaled / s.designMah * 100.0 : Double.NaN;
                double wear = Calc.wearCycles(startLevel, endLevel, s.siliconCarbon, tempC);
                double eff = wear > 0 && gained > 0 ? (gained / 100.0) / wear : Double.NaN;

                w.write(',');
                w.write(plugName(plug));
                w.write(',');
                if (!Double.isNaN(capScaled)) {
                    w.write(number(capScaled));
                }
                w.write(',');
                if (!Double.isNaN(healthPct)) {
                    w.write(number(healthPct));
                }
                w.write(',');
                w.write(number(wear));
                w.write(',');
                if (!Double.isNaN(eff)) {
                    w.write(number(eff));
                }
                w.write(',');
                w.write(usedHealthIds.contains(id) ? "1" : "0");
                w.write(',');
                w.write(outlierIds.contains(id) ? "1" : "0");
                w.write('\n');
            }
        }
    }

    private static final class DailyRow {
        long onMs;
        long onMeasMs;
        double onMah;
        double onPct;
        long offMs;
        long offSleepMs;
        long offSleepDurMs;
        double offPct;
        int chargesCount;
        int chargedPct;
        double chargedMah;
        double wearCycles;
        double tempMinC = Double.NaN;
        double tempAvgC = Double.NaN;
        double tempMaxC = Double.NaN;
        long tempSamples;
    }

    private static DailyRow dailyRow(Map<String, DailyRow> map, String day) {
        DailyRow r = map.get(day);
        if (r == null) {
            r = new DailyRow();
            map.put(day, r);
        }
        return r;
    }

    private static void writeDailySummaryCsv(ZipOutputStream zip, Writer w, Db db, Snapshot s) throws IOException {
        Map<String, DailyRow> days = new TreeMap<>();
        try (Cursor c = db.exportQuery(
                "SELECT " + localDay("end") + " AS day,"
                        + " SUM(CASE WHEN screen_on != 0 THEN dur_ms ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on != 0 THEN ms ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on != 0 THEN mas ELSE 0 END) / 3600.0,"
                        + " SUM(CASE WHEN screen_on != 0 AND pct < 0 THEN -pct ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on = 0 THEN dur_ms ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on = 0 AND sleep_ms >= 0 THEN sleep_ms ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on = 0 AND sleep_ms >= 0 THEN dur_ms ELSE 0 END),"
                        + " SUM(CASE WHEN screen_on = 0 AND pct < 0 THEN -pct ELSE 0 END)"
                        + " FROM segments GROUP BY day ORDER BY day")) {
            while (c.moveToNext()) {
                String day = c.getString(0);
                if (day == null) {
                    continue;
                }
                DailyRow r = dailyRow(days, day);
                r.onMs = c.getLong(1);
                r.onMeasMs = c.getLong(2);
                r.onMah = c.getDouble(3);
                r.onPct = c.getDouble(4);
                r.offMs = c.getLong(5);
                r.offSleepMs = c.getLong(6);
                r.offSleepDurMs = c.getLong(7);
                r.offPct = c.getDouble(8);
            }
        }
        try (Cursor c = db.exportQuery(
                "SELECT " + localDay("end") + " AS day, start_level, end_level, mah, temp_c"
                        + " FROM charges ORDER BY end, id")) {
            while (c.moveToNext()) {
                String day = c.getString(0);
                if (day == null) {
                    continue;
                }
                DailyRow r = dailyRow(days, day);
                int startLvl = c.getInt(1);
                int endLvl = c.getInt(2);
                double mah = c.getDouble(3);
                double tempC = c.isNull(4) ? Double.NaN : c.getDouble(4);
                r.chargesCount++;
                r.chargedPct += Math.max(0, endLvl - startLvl);
                if (mah > 0) {
                    r.chargedMah += mah;
                }
                r.wearCycles += Calc.wearCycles(startLvl, endLvl, s.siliconCarbon, tempC);
            }
        }
        try (Cursor c = db.exportQuery(
                "SELECT " + localDay("ts") + " AS day, MIN(deci) / 10.0, AVG(deci) / 10.0, MAX(deci) / 10.0, COUNT(*)"
                        + " FROM temps GROUP BY day ORDER BY day")) {
            while (c.moveToNext()) {
                String day = c.getString(0);
                if (day == null) {
                    continue;
                }
                DailyRow r = dailyRow(days, day);
                r.tempMinC = c.getDouble(1);
                r.tempAvgC = c.getDouble(2);
                r.tempMaxC = c.getDouble(3);
                r.tempSamples = c.getLong(4);
            }
        }

        entry(zip, w, "daily_summary.csv");
        w.write("date_local,screen_on_ms,screen_on_measured_ms,screen_on_mah,screen_on_pct,screen_on_avg_ma,"
                + "screen_off_ms,screen_off_sleep_ms,screen_off_pct,deep_sleep_fraction,"
                + "charges_count,charged_pct,charged_mah,wear_cycles,"
                + "temp_min_c,temp_avg_c,temp_max_c,temp_samples\n");
        for (Map.Entry<String, DailyRow> e : days.entrySet()) {
            DailyRow r = e.getValue();
            w.write(e.getKey());
            w.write(',');
            w.write(Long.toString(r.onMs));
            w.write(',');
            w.write(Long.toString(r.onMeasMs));
            w.write(',');
            w.write(number(r.onMah));
            w.write(',');
            w.write(number(r.onPct));
            w.write(',');
            if (r.onMeasMs > 0) {
                w.write(number(r.onMah / (r.onMeasMs / HOUR_MS)));
            }
            w.write(',');
            w.write(Long.toString(r.offMs));
            w.write(',');
            if (r.offSleepDurMs > 0) {
                w.write(Long.toString(r.offSleepMs));
            }
            w.write(',');
            w.write(number(r.offPct));
            w.write(',');
            if (r.offSleepDurMs > 0) {
                w.write(number(Math.min(1.0, (double) r.offSleepMs / r.offSleepDurMs)));
            }
            w.write(',');
            w.write(Integer.toString(r.chargesCount));
            w.write(',');
            w.write(Integer.toString(r.chargedPct));
            w.write(',');
            w.write(number(r.chargedMah));
            w.write(',');
            w.write(number(r.wearCycles));
            w.write(',');
            if (r.tempSamples > 0) {
                w.write(number(r.tempMinC));
            }
            w.write(',');
            if (r.tempSamples > 0) {
                w.write(number(r.tempAvgC));
            }
            w.write(',');
            if (r.tempSamples > 0) {
                w.write(number(r.tempMaxC));
            }
            w.write(',');
            w.write(Long.toString(r.tempSamples));
            w.write('\n');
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

    static String chargePhaseName(int phase) {
        switch (phase) {
            case Calc.CHARGE_PHASE_FAST_CC:
                return "fast_cc";
            case Calc.CHARGE_PHASE_CV_TAPER:
                return "cv_taper";
            case Calc.CHARGE_PHASE_THERMAL:
                return "thermal_throttle";
            case Calc.CHARGE_PHASE_BYPASS:
                return "bypass_hold";
            case Calc.CHARGE_PHASE_FULL:
                return "full";
            default:
                return "none";
        }
    }

    static String healthGradeName(int grade) {
        switch (grade) {
            case Calc.HEALTH_GRADE_GOOD:
                return "good";
            case Calc.HEALTH_GRADE_FAIR:
                return "fair";
            case Calc.HEALTH_GRADE_DEGRADED:
                return "degraded";
            case Calc.HEALTH_GRADE_UNSCALED_2S:
                return "unscaled_dual_cell";
            default:
                return "unknown";
        }
    }

    static String accuracyGradeName(int grade) {
        switch (grade) {
            case Calc.ACCURACY_GRADE_GOOD:
                return "spot_on";
            case Calc.ACCURACY_GRADE_FAIR:
                return "fair";
            case Calc.ACCURACY_GRADE_OFF:
                return "off_pace";
            default:
                return "collecting";
        }
    }

    static String plugName(int plug) {
        switch (plug) {
            case 0:
                return "battery";
            case BatteryManager.BATTERY_PLUGGED_AC:
                return "ac";
            case BatteryManager.BATTERY_PLUGGED_USB:
                return "usb";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return "wireless";
            case 8: // BatteryManager.BATTERY_PLUGGED_DOCK (API 33)
                return "dock";
            default:
                return "other";
        }
    }

    static String batteryHealthName(int status) {
        switch (status) {
            case BatteryManager.BATTERY_HEALTH_GOOD:
                return "good";
            case BatteryManager.BATTERY_HEALTH_OVERHEAT:
                return "overheat";
            case BatteryManager.BATTERY_HEALTH_DEAD:
                return "dead";
            case BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE:
                return "over_voltage";
            case BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE:
                return "failure";
            case BatteryManager.BATTERY_HEALTH_COLD:
                return "cold";
            default:
                return "unknown";
        }
    }

    /** Machine-readable diagnostic flags highlighting measurement gaps, sensor quirks, wear, and thermal stress. */
    static List<String> diagnosticFlags(Snapshot s, DetailedData d, boolean optExempt,
                                        boolean serviceRunning, boolean currentCalibrated) {
        List<String> flags = new ArrayList<>();
        if (!optExempt) {
            flags.add("battery_optimisation_restricted");
        }
        if (!serviceRunning) {
            flags.add("service_not_running");
        }
        if (s != null) {
            if (!s.currentSupported) {
                flags.add("current_sensor_unsupported");
            } else if (!currentCalibrated) {
                flags.add("current_sensor_uncalibrated");
            }
            if (s.fuelGaugeMah > 0 && !s.gaugeTrusted) {
                flags.add("fuel_gauge_untrusted");
            }
            if (s.designMah <= 0) {
                flags.add("design_capacity_unknown");
            }
            int grade = Calc.healthGrade(s.healthPct, s.dualCell, s.cellScale);
            if (grade == Calc.HEALTH_GRADE_UNSCALED_2S) {
                flags.add("dual_cell_unscaled_suspected");
            } else if (grade == Calc.HEALTH_GRADE_DEGRADED) {
                flags.add("health_degraded_below_80pct");
            }
            if (!Double.isNaN(s.healthCrossExcess) && s.healthCrossExcess > 0.05) {
                flags.add("health_cross_check_mismatch");
            }
            if (s.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL) {
                flags.add("health_early_partial_fallback");
            }
            if (s.sotEarlyConfidence) {
                flags.add("sot_confidence_early_mode");
            }
        }
        if (d != null) {
            if (d.totalTempMs30d > 0 && (d.over40Ms30d * 100.0 / d.totalTempMs30d) >= 5.0) {
                flags.add("thermal_stress_elevated_30d");
            }
            if (!Double.isNaN(d.charges30dAvgTempC) && d.charges30dAvgTempC >= 38.0) {
                flags.add("high_charging_temp_30d");
            }
        }
        return flags;
    }

    private static JSONObject summary(Context context, Engine e, Snapshot s, DetailedData d, long now)
            throws JSONException {
        JSONObject root = new JSONObject();
        root.put("export_schema_version", SCHEMA_VERSION);
        root.put("export_time_ms", now);
        root.put("export_time_local", new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).format(new Date(now)));
        TimeZone tz = TimeZone.getDefault();
        root.put("timezone", tz.getID());
        root.put("utc_offset_minutes", tz.getOffset(now) / 60_000);

        boolean serviceRunning = MonitorService.isRunning();
        PowerManager pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
        boolean optExempt = pm != null && pm.isIgnoringBatteryOptimizations(context.getPackageName());
        boolean currentCalibrated = e.currentCalibrated();
        int pairedCellScale;
        int batteryHealthCode;
        synchronized (e) {
            pairedCellScale = e.pairedCellScale;
            batteryHealthCode = e.healthStatus;
        }

        JSONObject app = new JSONObject();
        try {
            PackageInfo p = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
            app.put("version_name", p.versionName);
            long versionCode = Build.VERSION.SDK_INT >= 28 ? p.getLongVersionCode() : p.versionCode;
            app.put("version_code", versionCode);
            app.put("first_install_ms", p.firstInstallTime);
            app.put("last_update_ms", p.lastUpdateTime);
        } catch (Exception ignored) {
            // Leave the version out.
        }
        app.put("measuring_service_running", serviceRunning);
        app.put("battery_optimisation_exempt", optExempt);
        root.put("app", app);

        // Database coverage & history span
        List<Db.TableCoverage> covList = e.db.tableCoverage();
        JSONObject cov = new JSONObject();
        JSONObject covTables = new JSONObject();
        long minTs = Long.MAX_VALUE;
        long maxTs = Long.MIN_VALUE;
        for (Db.TableCoverage tc : covList) {
            JSONObject to = new JSONObject();
            to.put("rows", tc.rows);
            to.put("first_ts_ms", tc.firstTs > 0 ? tc.firstTs : JSONObject.NULL);
            to.put("last_ts_ms", tc.lastTs > 0 ? tc.lastTs : JSONObject.NULL);
            covTables.put(tc.name, to);
            if (tc.firstTs > 0 && tc.firstTs < minTs) {
                minTs = tc.firstTs;
            }
            if (tc.lastTs > 0 && tc.lastTs > maxTs) {
                maxTs = tc.lastTs;
            }
        }
        cov.put("history_first_ts_ms", minTs < Long.MAX_VALUE ? minTs : JSONObject.NULL);
        cov.put("history_last_ts_ms", maxTs > Long.MIN_VALUE ? maxTs : JSONObject.NULL);
        cov.put("history_span_days", minTs < Long.MAX_VALUE && maxTs >= minTs
                ? (maxTs - minTs) / DAY_MS : JSONObject.NULL);
        cov.put("tables", covTables);
        root.put("data_coverage", cov);

        // High-level structured diagnostics
        int healthGrade = Calc.healthGrade(s.healthPct, s.dualCell, s.cellScale);
        JSONObject diag = new JSONObject();
        diag.put("battery_optimisation_exempt", optExempt);
        diag.put("measuring_service_running", serviceRunning);
        diag.put("health_grade", healthGradeName(healthGrade));
        diag.put("health_degraded_warning", healthGrade == Calc.HEALTH_GRADE_DEGRADED);
        String sotConfMode = Double.isNaN(s.sotConfidencePct) ? "none" : s.sotEarlyConfidence ? "early" : "mature";
        diag.put("sot_confidence_mode", sotConfMode);
        JSONArray flagArr = new JSONArray();
        for (String flag : diagnosticFlags(s, d, optExempt, serviceRunning, currentCalibrated)) {
            flagArr.put(flag);
        }
        diag.put("flags", flagArr);
        root.put("diagnostics", diag);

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
        set.put("live_status_notification", st.liveNotif());
        set.put("charge_limit_alert_pct", st.chargeLimitPct());
        set.put("overheat_alert_c", st.overheatAlertC());
        root.put("settings", set);

        JSONObject sensor = new JSONObject();
        sensor.put("calibration", e.calibrationDetail());
        sensor.put("calibrated", currentCalibrated);
        sensor.put("supported", s.currentSupported);
        sensor.put("gauge_trusted", s.gaugeTrusted);
        sensor.put("gauge_distinct_levels", s.gaugeDistinctLevels);
        sensor.put("gauge_spread_pct", nan(s.gaugeSpreadPct));
        sensor.put("dual_cell_detected", s.dualCell);
        sensor.put("paired_cell_scale", pairedCellScale);
        sensor.put("cell_scale_applied", s.cellScale);
        sensor.put("silicon_carbon_chemistry", s.siliconCarbon);
        sensor.put("battery_health_code", batteryHealthCode);
        sensor.put("battery_health_name", batteryHealthName(batteryHealthCode));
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
        now0.put("charge_phase", chargePhaseName(s.chargePhase));
        now0.put("charge_temp_rise_c", nan(s.chargeTempRiseC));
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
        sot.put("backtest_outcome_independent_checks", s.sotOutcomeIndependentChecks);
        sot.put("backtest_early_mode", s.sotEarlyConfidence);
        sot.put("backtest_horizon_used", nan(s.sotHorizonUsed));
        sot.put("backtest_min_independent_checks", SotBacktest.MIN_INDEPENDENT);
        sot.put("backtest_min_early_outcomes", SotBacktest.MIN_EARLY_OUTCOMES);
        sot.put("backtest_right_pct", nan(s.sotHitPct));
        sot.put("backtest_right_pct_95_low", nan(s.sotHitLowPct));
        sot.put("backtest_right_pct_95_high", nan(s.sotHitHighPct));
        sot.put("mah_per_pct_relative_sd", nan(s.sotConversionRelSd));
        sot.put("live_current_ma", nan(s.liveMa));
        JSONObject cycle = new JSONObject();
        cycle.put("available", s.cycleAvailable);
        cycle.put("is_last_cycle", s.cycleIsLast);
        cycle.put("estimate_locked_at_unplug", s.cycleEstLocked);
        cycle.put("start_ms", s.cycleStartWall > 0 ? s.cycleStartWall : JSONObject.NULL);
        cycle.put("end_ms", s.cycleEndWall > 0 ? s.cycleEndWall : JSONObject.NULL);
        cycle.put("start_level_pct", s.cycleStartLevel >= 0 ? s.cycleStartLevel : JSONObject.NULL);
        cycle.put("actual_screen_on_ms", s.cycleOnMs);
        cycle.put("screen_off_ms", s.cycleOffMs);
        cycle.put("active_pct_used", s.cycleActivePctUsed);
        cycle.put("active_displayed_pct", s.cycleActiveDisplayedPct);
        cycle.put("standby_pct_used", s.cycleStandbyPctUsed);
        cycle.put("est_full_sot_ms", s.cycleEstFullSotMs > 0 ? s.cycleEstFullSotMs : JSONObject.NULL);
        cycle.put("est_for_used_ms", s.cycleEstForUsedMs > 0 ? s.cycleEstForUsedMs : JSONObject.NULL);
        cycle.put("diff_ms", !Double.isNaN(s.cycleAccuracyPct) ? s.cycleDiffMs : JSONObject.NULL);
        cycle.put("signed_relative_diff", nan(s.cycleSignedRelDiff));
        cycle.put("accuracy_pct", nan(s.cycleAccuracyPct));
        cycle.put("accuracy_grade", accuracyGradeName(s.cycleAccuracyGrade));
        sot.put("screen_time_cycle", cycle);
        if (d != null && d.daily14D != null && !d.daily14D.isEmpty()) {
            JSONArray bars = new JSONArray();
            for (DetailedData.DailyBar b : d.daily14D) {
                JSONObject bo = new JSONObject();
                bo.put("label", b.label);
                bo.put("sot_hours", nan(b.sotHours));
                bo.put("drain_pct_per_hour", nan(b.drainPctPerHour));
                bars.put(bo);
            }
            sot.put("daily_sot_14d", bars);
        }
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
        health.put("health_grade", healthGradeName(healthGrade));
        health.put("capacity_mah", nan(s.healthCapacityMah > 0 ? s.healthCapacityMah : Double.NaN));
        health.put("measured_health_pct", nan(s.measuredHealthPct));
        health.put("measured_capacity_mah", nan(s.measuredCapacityMah > 0 ? s.measuredCapacityMah : Double.NaN));
        health.put("health_source", new String[]{"none", "charges", "charges_partial", "os_soh", "fuel_gauge"}[s.healthSource]);
        health.put("confidence_tier", new String[]{"none", "approximate", "calibrating", "estimated", "verified"}[s.healthConfidenceTier]);
        health.put("sessions_used", s.healthSamples);
        health.put("sessions_inlier", s.healthInlierSessions);
        health.put("used_clean_sessions_only", s.healthUsedCleanOnly);
        health.put("cc_soc_derived", s.ccSocDerived);
        health.put("outliers_rejected", s.healthOutliers);
        health.put("sessions_excluded", s.healthExcluded);
        health.put("max_session_deviation_pct", nan(s.healthScatterPct));
        health.put("standard_error_pct_points", nan(s.healthSePct));
        health.put("random_standard_error_pct_points", nan(s.healthRandomSePct));
        health.put("cross_check_relative_difference", nan(s.healthCrossDiff));
        health.put("cross_check_unexplained", nan(s.healthCrossExcess));
        health.put("charge_average_ma", nan(s.chargeMa));
        health.put("discharge_average_ma", nan(s.dischargeMa));
        health.put("discharge_step_relative_sd", nan(s.dischargeStepRelSd));
        health.put("discharge_runs", s.dischargeRuns);
        health.put("confidence_pct", nan(s.healthConfidencePct));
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

        // 30-day charging summary, learned ETA profiles & recent sessions
        JSONObject chg = new JSONObject();
        if (d != null) {
            chg.put("sessions_count", d.charges30dCount);
            chg.put("cycles_total", nan(d.charges30dCycles));
            chg.put("full_sessions_count", d.charges30dFullCount);
            chg.put("full_sessions_ratio", d.charges30dCount > 0
                    ? (double) d.charges30dFullCount / d.charges30dCount : JSONObject.NULL);
            chg.put("avg_0_to_100_ms", d.charges30dAvg0To100Ms > 0 ? d.charges30dAvg0To100Ms : JSONObject.NULL);
            chg.put("avg_temp_c", nan(d.charges30dAvgTempC));
            chg.put("peak_temp_c", nan(d.charges30dPeakTempC));
        }
        JSONObject etaProfiles = new JSONObject();
        int[] plugs = {BatteryManager.BATTERY_PLUGGED_AC, BatteryManager.BATTERY_PLUGGED_USB,
                BatteryManager.BATTERY_PLUGGED_WIRELESS};
        for (int plug : plugs) {
            Db.ChargeEtaProfile prof = e.db.chargeEtaProfile(plug);
            boolean any = false;
            for (long ms : prof.bucketMs) {
                if (ms > 0) {
                    any = true;
                    break;
                }
            }
            if (any) {
                JSONObject po = new JSONObject();
                JSONArray msArr = new JSONArray();
                JSONArray maArr = new JSONArray();
                for (int b = 0; b < Calc.CHARGE_ETA_BUCKETS; b++) {
                    msArr.put(prof.bucketMs[b] > 0 ? prof.bucketMs[b] : JSONObject.NULL);
                    maArr.put(prof.bucketMa[b] > 0 ? prof.bucketMa[b] : JSONObject.NULL);
                }
                po.put("bucket_5pct_ms", msArr);
                po.put("bucket_5pct_ma", maArr);
                etaProfiles.put(plugName(plug), po);
            }
        }
        chg.put("learned_eta_profiles", etaProfiles);

        List<Db.Charge> recent = e.db.recentChargesFull(10);
        JSONArray recentArr = new JSONArray();
        int cellScale = Math.max(1, s.cellScale);
        for (Db.Charge ch : recent) {
            JSONObject co = new JSONObject();
            co.put("start_ms", ch.start);
            co.put("end_ms", ch.end);
            co.put("start_level", ch.startLevel);
            co.put("end_level", ch.endLevel);
            co.put("gained_pct", Math.max(0, ch.endLevel - ch.startLevel));
            co.put("plug", ch.plug);
            co.put("plug_name", plugName(ch.plug));
            co.put("charged_mah", nan(ch.mah));
            co.put("overcharge_mah", ch.overchargeMah >= 0 ? nan(ch.overchargeMah) : JSONObject.NULL);
            co.put("dur_ms", ch.durMs);
            co.put("full_ms", ch.fullMs > 0 ? ch.fullMs : JSONObject.NULL);
            co.put("t80_to_100_ms", ch.t80to100Ms > 0 ? ch.t80to100Ms : JSONObject.NULL);
            co.put("avg_ma", nan(ch.avgMa));
            co.put("peak_ma", nan(ch.peakMa));
            co.put("avg_w", nan(ch.avgW));
            co.put("peak_w", nan(ch.peakW));
            double capScaled = ch.capacity > 0 ? ch.capacity * cellScale : Double.NaN;
            co.put("capacity_mah", ch.capacity > 0 ? nan(ch.capacity) : JSONObject.NULL);
            co.put("int_capacity_mah", ch.intCapacity > 0 ? nan(ch.intCapacity) : JSONObject.NULL);
            co.put("cc_start_mah", ch.ccStartMah > 0 ? nan(ch.ccStartMah) : JSONObject.NULL);
            co.put("cc_end_mah", ch.ccEndMah > 0 ? nan(ch.ccEndMah) : JSONObject.NULL);
            co.put("bypass_ms", ch.bypassMs);
            co.put("capacity_scaled_mah", nan(capScaled));
            co.put("health_pct", !Double.isNaN(capScaled) && s.designMah > 0
                    ? nan(capScaled / s.designMah * 100.0) : JSONObject.NULL);
            co.put("wear_cycles", nan(Calc.wearCycles(ch.startLevel, ch.endLevel, s.siliconCarbon, ch.tempC)));
            co.put("temp_c", nan(ch.tempC));
            co.put("full_detected", ch.fullDetected);
            co.put("terminated", ch.terminated);
            co.put("gap", ch.gap);
            co.put("excluded", ch.excluded);
            recentArr.put(co);
        }
        chg.put("recent_charges", recentArr);
        root.put("charging_summary_30d", chg);

        JSONObject temp = new JSONObject();
        temp.put("today_min_c", nan(s.todayMinC));
        temp.put("today_avg_c_time_weighted", nan(s.todayAvgC));
        temp.put("today_max_c", nan(s.todayMaxC));
        if (d != null) {
            temp.put("today_span_ms", d.todaySpanMs);
            JSONObject zones = new JSONObject();
            zones.put("total_ms", d.zoneTotalMs7d);
            zones.put("cool_lt_30c_ms", d.zoneMs7d[0]);
            zones.put("nominal_30_35c_ms", d.zoneMs7d[1]);
            zones.put("warm_35_40c_ms", d.zoneMs7d[2]);
            zones.put("hot_ge_40c_ms", d.zoneMs7d[3]);
            zones.put("optimal_pct", d.zoneTotalMs7d > 0
                    ? (d.zoneMs7d[0] + d.zoneMs7d[1]) * 100.0 / d.zoneTotalMs7d : JSONObject.NULL);
            temp.put("zones_7d", zones);

            JSONObject states = new JSONObject();
            states.put("charging_avg_c", nan(d.avgChargeTempC));
            states.put("charging_max_c", nan(d.maxChargeTempC));
            states.put("screen_on_avg_c", nan(d.avgOnTempC));
            states.put("screen_on_max_c", nan(d.maxOnTempC));
            states.put("screen_off_avg_c", nan(d.avgOffTempC));
            states.put("screen_off_min_c", nan(d.minOffTempC));
            temp.put("by_state_24h", states);

            JSONObject stress = new JSONObject();
            stress.put("total_ms", d.totalTempMs30d);
            stress.put("over_40c_ms", d.over40Ms30d);
            stress.put("over_40c_pct", d.totalTempMs30d > 0
                    ? d.over40Ms30d * 100.0 / d.totalTempMs30d : JSONObject.NULL);
            stress.put("over_43c_ms", d.over43Ms30d);
            stress.put("over_43c_pct", d.totalTempMs30d > 0
                    ? d.over43Ms30d * 100.0 / d.totalTempMs30d : JSONObject.NULL);
            temp.put("stress_30d", stress);

            if (d.temp7D != null && !d.temp7D.isEmpty()) {
                JSONArray tdArr = new JSONArray();
                for (DetailedData.TempBucket tb : d.temp7D) {
                    JSONObject to = new JSONObject();
                    to.put("label", tb.label);
                    to.put("min_c", nan(tb.minC));
                    to.put("avg_c", nan(tb.avgC));
                    to.put("max_c", nan(tb.maxC));
                    tdArr.put(to);
                }
                temp.put("daily_7d", tdArr);
            }
        }
        root.put("temperature", temp);
        return root;
    }

    private static Object nan(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? JSONObject.NULL : v;
    }

    private static String readme() {
        return "# BatteryX export (schema v" + SCHEMA_VERSION + ")\n\n"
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
                + "- A foreground service reads the battery current every 1 s while a charge is measured (CPU kept"
                + " awake), every 2 s while unplugged with the screen on, and every 10 s otherwise without a wake"
                + " lock, so deep sleep shows up as unmeasured time. Charging current is smoothed with a 1D Kalman"
                + " filter (Q = 0.01, R = 0.05) per screen state; unplugged current is integrated with the trapezoid"
                + " rule. Readings before the sensor's unit and sign are calibrated are not integrated.\n"
                + "- Unplugged time is split into segments, one per screen state, using a DisplayListener and syncing"
                + " live capacity before closing each segment so delayed overnight % drops land on screen-off."
                + " `coverage` = measured_ms / dur_ms; `awake_ms` and `deep_sleep_fraction` reflect kernel deep sleep.\n"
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
                + " method each check is widened by `mah_per_pct_relative_sd`. Mature confidence uses Laplace"
                + " smoothing (right × n + 1) ÷ (n + 2) once " + SotBacktest.MIN_INDEPENDENT + " window-independent"
                + " checks exist. Earlier after install (`backtest_early_mode: true`), once at least "
                + SotBacktest.MIN_EARLY_OUTCOMES + " non-overlapping outcomes exist (evaluating at a shorter"
                + " sub-horizon down to 15% if full-level history has not accumulated yet), confidence uses a"
                + " conservative Beta prior over discounted outcome-independent checks.\n"
                + "- Screen time since last charge (`screen_on.screen_time_cycle`) compares measured screen-on time"
                + " since unplugging against `est_full_sot_ms × (active_pct_used / 100)`, where `est_full_sot_ms`"
                + " is locked to the pre-unplug Full SoT estimate (preventing rolling-window hindsight bias) and"
                + " standby drain while the screen is off is excluded. Accuracy = `max(0, 100 × (1 − |actual − est|"
                + " / est))` once ≥15 min screen-on and ≥5% active drop have accumulated; while charging, the last"
                + " completed cycle remains visible until the next unplug.\n"
                + "- Screen-off drain (`screen_off` in summary.json) uses the trusted fuel gauge's counter drop over"
                + " all screen-off time, otherwise the % dropped once at least 2% (or 6 h) has accumulated, and splits"
                + " screen-off awake mA from residual deep-sleep mA (capped at the awake drain rate).\n"
                + "- Charge capacity = full-span integrated charge from plug-in to peak level (including CV taper up"
                + " to `BATTERY_STATUS_FULL`, subtracting only post-FULL trickle), capped at 1.10× design capacity."
                + " Short background gaps (10 s–1 h) are bridged via `CHARGE_COUNTER` delta when trustworthy; at"
                + " unplug, sessions with gaps, stalled screen-off current, or out-of-band integration are reconciled"
                + " against `CHARGE_COUNTER` (or screen-on rate extrapolation), while synthetic level-derived"
                + " counters are automatically excluded.\n"
                + "- Battery health prioritizes Android 14+ OEM State of Health (`1–99%`, ignoring `100%` stubs) when"
                + " present, then verified multi-level `CHARGE_COUNTER` when sessions are absent or contradicted by"
                + " cycle count, and otherwise takes the %-weighted median of the latest 5 qualifying sessions (from"
                + " up to 25 recent in-window sessions, filtering `[0.50, 1.10]× design` and `±30%` median outliers,"
                + " and preferring clean sessions ending ≥90% with ≥30% gain and low bypass hold once 3+ exist)."
                + " Displayed health is capped at 105%. Health grades: `good` (≥85%), `fair` (80–85%), `degraded`"
                + " (≤80%), `unscaled_dual_cell` (2S pack reading <65% before scaling).\n"
                + "- 80% health in: robust outlier-screened least-squares trend on time (and time-weighted charging"
                + " temperature when 6+ warm charges span ≥30 days), requiring ≥30 days, ≥4 SE below zero, ≥2 df and"
                + " 99% Student's t significance; otherwise the rated pace plus 2.5%/yr calendar fade.\n\n"
                + "## Files\n\n"
                + "- `summary.json`: schema v" + SCHEMA_VERSION + " snapshot with device, app, database coverage"
                + " (`data_coverage`), machine-readable health/sensor/thermal flags (`diagnostics`), settings, sensor"
                + " calibration, 14-day SoT series, 30-day charging summary, learned 5%-bucket ETA profiles, last 10"
                + " charge summaries, 7-day thermal zones, 30-day thermal stress, and every computed figure.\n"
                + "- `daily_summary.csv`: one row per local calendar day combining screen-on/off duration, mAh, % drop,"
                + " deep sleep fraction, charge count/energy/wear cycles, and min/avg/max temperature.\n"
                + "- `events.csv`: every state change, in order.\n"
                + "- `segments.csv`: every unplugged stretch of one screen state, including `awake_ms` and"
                + " `deep_sleep_fraction`.\n"
                + "- `charges.csv`: every charge session, including `plug_name`, `capacity_scaled_mah`, `health_pct`,"
                + " `wear_cycles`, `charge_efficiency`, `used_for_health`, and `is_outlier`.\n"
                + "- `charge_samples.csv`: each charge's curve (every 30 s, at every level step, 5 min after"
                + " termination), joined to charges by `charge_start_ms` = charges.start_ms.\n"
                + "- `discharges.csv`: every unplugged stretch from unplug to plug-in.\n"
                + "- `temperatures.csv`: battery temperature every minute, and at once on a 1 °C jump.\n";
    }
}
