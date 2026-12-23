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
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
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
    static final int SCHEMA_VERSION = 5;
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
        List<Db.Charge> allCharges = engine.db.charges();
        long now = System.currentTimeMillis();
        ZipOutputStream zip = new ZipOutputStream(out);
        Writer w = new BufferedWriter(new OutputStreamWriter(zip, UTF8), 1 << 16);
        try {
            entry(zip, w, "README.md");
            w.write(readme());
            entry(zip, w, "summary.json");
            w.write(summary(context, engine, s, d, allCharges, now).toString(2));
            writeDailySummaryCsv(zip, w, engine.db, s, allCharges);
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
                    + " CASE WHEN cc_valid = 1 OR (cc_valid = -1 AND cc_mah >= 0) THEN cc_mah END AS gauge_drop_mah,"
                    + " at100_dur_ms AS at_100_ms, at100_ms AS at_100_measured_ms, at100_mas / 3600.0 AS at_100_mah,"
                    + " at100_pct AS at_100_pct_dropped,"
                    + " CASE WHEN cc_valid = 1 OR (cc_valid = -1 AND cc_mah >= 0) THEN at100_cc_mah END"
                    + " AS at_100_gauge_drop_mah"
                    + " FROM segments ORDER BY start, id");
            writeChargesCsv(zip, w, engine.db, s, allCharges);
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

    private static void writeChargesCsv(ZipOutputStream zip, Writer w, Db db, Snapshot s,
                                        List<Db.Charge> allCharges) throws IOException {
        String sql = "SELECT id, start AS start_ms, " + iso("start") + " AS start_local,"
                + " end AS end_ms, " + iso("end") + " AS end_local, start_level, end_level,"
                + " end_level - start_level AS gained_pct, mah AS charged_mah,"
                + " CASE WHEN overcharge_mah >= 0 THEN overcharge_mah END AS overcharge_mah,"
                + " dur_ms, full_ms, t80_ms AS t80_to_100_ms,"
                + " avg_ma, peak_ma, avg_w, peak_w, plug, edge_from, edge_to, edge_mah, active_ms, covered_ms,"
                + " CASE WHEN active_ms > 0 THEN covered_ms * 1.0 / active_ms END AS coverage,"
                + " CASE WHEN edge_active_ms >= 0 THEN edge_active_ms END AS edge_ms,"
                + " terminated, gap, gap_count, full_detected, full_status, end_reason,"
                + " CASE WHEN display_mah > 0 THEN display_mah END AS mah_per_100pct, measured_pct,"
                + " CASE WHEN tail_mah >= 0 THEN tail_mah END AS after_100_mah, complete,"
                + " CASE source WHEN 1 THEN 'current' WHEN 2 THEN 'charge_counter' WHEN 3 THEN 'extrapolated'"
                + " ELSE 'none' END AS source,"
                + " CASE WHEN int_capacity > 0 THEN int_capacity END AS current_mah_per_100pct,"
                + " CASE WHEN counter_mah > 0 THEN counter_mah END AS counter_mah_per_100pct,"
                + " CASE WHEN cc_start_mah > 0 THEN cc_start_mah END AS cc_start_mah,"
                + " CASE WHEN cc_end_mah > 0 THEN cc_end_mah END AS cc_end_mah,"
                + " bypass_ms, temp_c AS charging_temp_c, excluded, remeasured,"
                + " CASE WHEN capacity_before > 0 THEN capacity_before END AS capacity_before_v52_mah"
                + " FROM charges ORDER BY start, id";
        Map<Long, Db.Charge> byId = new HashMap<>(allCharges.size() * 2 + 1);
        for (Db.Charge ch : allCharges) {
            byId.put(ch.id, ch);
        }
        int cellScale = Math.max(1, s.cellScale);

        entry(zip, w, "charges.csv");
        try (Cursor c = db.exportQuery(sql)) {
            int cols = c.getColumnCount();
            for (int i = 0; i < cols; i++) {
                if (i > 0) {
                    w.write(',');
                }
                w.write(c.getColumnName(i));
            }
            w.write(",capacity_mah,after_100_known,plug_name,capacity_scaled_mah,health_pct,wear_cycles,"
                    + "charge_efficiency,used_for_health,is_outlier\n");
            while (c.moveToNext()) {
                for (int i = 0; i < cols; i++) {
                    if (i > 0) {
                        w.write(',');
                    }
                    writeCursorCell(w, c, i);
                }
                Db.Charge ch = byId.get(c.getLong(0));
                if (ch == null) {
                    w.write(",,,,,,,,,\n"); // recorded between the two reads
                    continue;
                }
                int gained = Math.max(0, ch.endLevel - ch.startLevel);
                double scaled = ch.capacity > 0 ? ch.capacity * cellScale : Double.NaN;
                double wear = Calc.wearCycles(ch.startLevel, ch.endLevel, s.siliconCarbon, ch.tempC);
                w.write(',');
                w.write(numberOrEmpty(ch.capacity > 0 ? ch.capacity : Double.NaN));
                w.write(ch.reserveKnown ? ",1," : ",0,");
                w.write(plugName(ch.plug));
                w.write(',');
                w.write(numberOrEmpty(scaled));
                w.write(',');
                w.write(numberOrEmpty(s.designMah > 0 ? scaled / s.designMah * 100.0 : Double.NaN));
                w.write(',');
                w.write(number(wear));
                w.write(',');
                w.write(numberOrEmpty(wear > 0 && gained > 0 ? gained / 100.0 / wear : Double.NaN));
                w.write(s.healthUsedIds.contains(ch.id) ? ",1," : ",0,");
                w.write(s.healthOutlierIds.contains(ch.id) ? "1\n" : "0\n");
            }
        }
    }

    private static final class DailyRow {
        double onMs;
        double onMeasMs;
        double onMah;
        double onPct;
        double onAt100Ms;
        double onAt100Pct;
        double offMs;
        double offSleepMs;
        double offSleepDurMs;
        double offPct;
        double offAt100Ms;
        double offAt100Pct;
        int chargesCount;
        int chargedPct;
        double chargedMah;
        double wearCycles;
        double tempMinC = Double.NaN;
        double tempMaxC = Double.NaN;
        double tempSum;
        double tempMs;
        long tempSamples;

        /** Weighted by how long each reading held; a day with a single reading has just that one. */
        double tempAvgC() {
            return tempMs > 0 ? tempSum / tempMs : tempMinC;
        }
    }

    private static DailyRow dailyRow(Map<Long, DailyRow> map, long day) {
        DailyRow r = map.get(day);
        if (r == null) {
            r = new DailyRow();
            map.put(day, r);
        }
        return r;
    }

    /** One local calendar day's share of a time span. */
    static final class DayPart {
        /** Local midnight the day began at. */
        long day;
        long ms;
        /** Share of the whole span, 0..1. */
        double share;
    }

    /** Splits a span at every local midnight in it. A span without a length belongs to the day it ended in. */
    static List<DayPart> splitByDay(long start, long end) {
        List<DayPart> out = new ArrayList<>(1);
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(Math.min(start, end));
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long at = start;
        do {
            DayPart p = new DayPart();
            p.day = cal.getTimeInMillis();
            cal.add(Calendar.DAY_OF_YEAR, 1);
            p.ms = Math.max(0, Math.min(end, cal.getTimeInMillis()) - at);
            p.share = end > start ? p.ms / (double) (end - start) : 1.0;
            out.add(p);
            at = cal.getTimeInMillis();
        } while (at < end);
        return out;
    }

    private static void writeDailySummaryCsv(ZipOutputStream zip, Writer w, Db db, Snapshot s,
                                             List<Db.Charge> allCharges) throws IOException {
        Map<Long, DailyRow> days = new TreeMap<>();
        try (Cursor c = db.exportQuery("SELECT start, end, screen_on, dur_ms, ms, mas / 3600.0, pct, sleep_ms,"
                + " at100_dur_ms, at100_pct FROM segments ORDER BY start, id")) {
            while (c.moveToNext()) {
                for (DayPart p : splitByDay(Math.min(c.getLong(0), c.getLong(1)), c.getLong(1))) {
                    DailyRow r = dailyRow(days, p.day);
                    double dropped = Math.max(0, -c.getDouble(6)) * p.share;
                    double at100Ms = Math.max(0, c.getLong(8)) * p.share;
                    double at100Pct = Math.max(0, c.getDouble(9)) * p.share;
                    if (c.getInt(2) != 0) {
                        r.onMs += c.getLong(3) * p.share;
                        r.onMeasMs += c.getLong(4) * p.share;
                        r.onMah += c.getDouble(5) * p.share;
                        r.onPct += dropped;
                        r.onAt100Ms += at100Ms;
                        r.onAt100Pct += at100Pct;
                    } else {
                        r.offMs += c.getLong(3) * p.share;
                        r.offPct += dropped;
                        r.offAt100Ms += at100Ms;
                        r.offAt100Pct += at100Pct;
                        if (c.getLong(7) >= 0) {
                            r.offSleepMs += c.getLong(7) * p.share;
                            r.offSleepDurMs += c.getLong(3) * p.share;
                        }
                    }
                }
            }
        }
        for (Db.Charge ch : allCharges) {
            DailyRow r = dailyRow(days, splitByDay(ch.end, ch.end).get(0).day);
            r.chargesCount++;
            r.chargedPct += Math.max(0, ch.endLevel - ch.startLevel);
            r.chargedMah += Math.max(0, ch.mah);
            r.wearCycles += Calc.wearCycles(ch.startLevel, ch.endLevel, s.siliconCarbon, ch.tempC);
        }
        try (Cursor c = db.exportQuery("SELECT ts, deci FROM temps ORDER BY ts")) {
            long ts = -1;
            double temp = 0;
            while (c.moveToNext()) {
                long next = c.getLong(0);
                if (ts >= 0) {
                    addTemp(days, ts, Math.min(next, ts + Db.TEMP_GAP_MS), temp);
                }
                ts = next;
                temp = c.getInt(1) / 10.0;
            }
            if (ts >= 0) {
                addTemp(days, ts, ts, temp);
            }
        }

        entry(zip, w, "daily_summary.csv");
        w.write("date_local,screen_on_ms,screen_on_measured_ms,screen_on_mah,screen_on_pct,screen_on_avg_ma,"
                + "screen_on_at_100_ms,screen_on_at_100_pct,"
                + "screen_off_ms,screen_off_sleep_ms,screen_off_pct,screen_off_at_100_ms,screen_off_at_100_pct,"
                + "deep_sleep_fraction,charges_count,charged_pct,charged_mah,wear_cycles,"
                + "temp_min_c,temp_avg_c,temp_max_c,temp_samples\n");
        SimpleDateFormat date = new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT);
        for (Map.Entry<Long, DailyRow> e : days.entrySet()) {
            DailyRow r = e.getValue();
            w.write(date.format(new Date(e.getKey())));
            w.write(',');
            w.write(Long.toString(Math.round(r.onMs)));
            w.write(',');
            w.write(Long.toString(Math.round(r.onMeasMs)));
            w.write(',');
            w.write(number(r.onMah));
            w.write(',');
            w.write(number(r.onPct));
            w.write(',');
            w.write(numberOrEmpty(r.onMeasMs > 0 ? r.onMah / (r.onMeasMs / HOUR_MS) : Double.NaN));
            w.write(',');
            w.write(Long.toString(Math.round(r.onAt100Ms)));
            w.write(',');
            w.write(number(r.onAt100Pct));
            w.write(',');
            w.write(Long.toString(Math.round(r.offMs)));
            w.write(',');
            if (r.offSleepDurMs > 0) {
                w.write(Long.toString(Math.round(r.offSleepMs)));
            }
            w.write(',');
            w.write(number(r.offPct));
            w.write(',');
            w.write(Long.toString(Math.round(r.offAt100Ms)));
            w.write(',');
            w.write(number(r.offAt100Pct));
            w.write(',');
            w.write(numberOrEmpty(r.offSleepDurMs > 0 ? Math.min(1.0, r.offSleepMs / r.offSleepDurMs) : Double.NaN));
            w.write(',');
            w.write(Integer.toString(r.chargesCount));
            w.write(',');
            w.write(Integer.toString(r.chargedPct));
            w.write(',');
            w.write(number(r.chargedMah));
            w.write(',');
            w.write(number(r.wearCycles));
            w.write(',');
            w.write(numberOrEmpty(r.tempMinC));
            w.write(',');
            w.write(numberOrEmpty(r.tempAvgC()));
            w.write(',');
            w.write(numberOrEmpty(r.tempMaxC));
            w.write(',');
            w.write(Long.toString(r.tempSamples));
            w.write('\n');
        }
    }

    /** One reading, in force from one moment until the next, booked to every day it held in. */
    private static void addTemp(Map<Long, DailyRow> days, long from, long until, double tempC) {
        boolean first = true;
        for (DayPart p : splitByDay(from, until)) {
            DailyRow r = dailyRow(days, p.day);
            r.tempMinC = Double.isNaN(r.tempMinC) ? tempC : Math.min(r.tempMinC, tempC);
            r.tempMaxC = Double.isNaN(r.tempMaxC) ? tempC : Math.max(r.tempMaxC, tempC);
            r.tempSum += tempC * p.ms;
            r.tempMs += p.ms;
            if (first) {
                r.tempSamples++;
                first = false;
            }
        }
    }

    private static String numberOrEmpty(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? "" : number(v);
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
            } else if (grade == Calc.HEALTH_GRADE_DEGRADED && Calc.healthTrusted(s.healthConfidenceTier)) {
                flags.add("health_degraded_below_80pct");
            }
            if (!Double.isNaN(s.healthCrossExcess) && s.healthCrossExcess > 0.05) {
                flags.add("health_cross_check_mismatch");
            }
            if (!Double.isNaN(s.gaugeDiffPoints) && Math.abs(s.gaugeDiffPoints) > Calc.GAUGE_DISAGREE_POINTS) {
                flags.add("fuel_gauge_disagrees_with_charges");
            }
            if (!Double.isNaN(s.healthPct) && !s.healthReserveKnown) {
                flags.add("health_low_until_one_complete_charge");
            }
            if (s.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL) {
                flags.add("health_early_partial_fallback");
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

    private static JSONObject summary(Context context, Engine e, Snapshot s, DetailedData d,
                                      List<Db.Charge> allCharges, long now)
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
        boolean gaugeLive;
        boolean counterReal;
        synchronized (e) {
            pairedCellScale = e.pairedCellScale;
            batteryHealthCode = e.healthStatus;
            gaugeLive = e.gaugeTracker.isLive();
            counterReal = e.counterIsReal();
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
        diag.put("health_degraded_warning", healthGrade == Calc.HEALTH_GRADE_DEGRADED
                && Calc.healthTrusted(s.healthConfidenceTier));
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
        int sm = st.sotMethod();
        set.put("sot_method", sm == Settings.METHOD_PCT ? "pct_drop"
                : sm == Settings.METHOD_MAH ? "measured_current" : "average");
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
        sensor.put("gauge_live", gaugeLive);
        sensor.put("counter_is_real", counterReal);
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
        double ccNow = e.chargeCounterMah();
        sensor.put("charge_counter_now_mah", ccNow >= 0 ? nan(ccNow) : JSONObject.NULL);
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
        now0.put("phone_cycles_valid", s.phoneCyclesValid);
        root.put("battery_now", now0);

        JSONObject sot = new JSONObject();
        sot.put("screen_on_time_left_ms", s.sotEtaMs);
        sot.put("full_charge_screen_on_time_ms", s.fullSotMs);
        sot.put("charge_left_beyond_100_pct", s.extraPctAt100);
        sot.put("screen_on_drain_ma", nan(s.drainMa));
        sot.put("screen_on_drain_pct_per_hour", nan(s.pctPerHour));
        sot.put("rate_from", s.sotFromAvg ? "average" : s.sotFromPct ? "pct_drop" : "measured_current");
        sot.put("sot_ma_to_pct_ratio", nan(s.sotMaPctRatio));
        sot.put("window_measured_ms", s.onMsWindow);
        sot.put("window_wall_ms", s.onDurWindow);
        sot.put("window_mah", s.onMahWindow);
        sot.put("window_pct_dropped", s.onPctWindow);
        sot.put("mah_per_pct", s.perPctMah);
        sot.put("mah_per_pct_source", new String[]{"discharge", "health", "fuel_gauge", "design", "default"}[s.perPctSource]);
        sot.put("live_current_ma", nan(s.liveMa));
        JSONObject stAcc = new JSONObject();
        stAcc.put("ready", !Double.isNaN(s.stAccuracyPct));
        stAcc.put("window_days", s.stWindowDays);
        stAcc.put("scored_days", s.stScoredDays);
        stAcc.put("today_screen_on_ms", s.stTodayOnMs);
        stAcc.put("today_screen_off_ms", s.stTodayOffMs);
        stAcc.put("today_active_pct", s.stTodayActivePct);
        stAcc.put("window_actual_screen_on_ms", s.stActualOnMs);
        stAcc.put("window_active_pct_used", s.stActivePctUsed);
        stAcc.put("window_est_for_used_ms", s.stEstForUsedMs > 0 ? s.stEstForUsedMs : JSONObject.NULL);
        stAcc.put("window_diff_ms", !Double.isNaN(s.stAccuracyPct) ? s.stDiffMs : JSONObject.NULL);
        stAcc.put("signed_relative_diff", nan(s.stSignedRelDiff));
        stAcc.put("accuracy_pct", nan(s.stAccuracyPct));
        stAcc.put("accuracy_grade", accuracyGradeName(s.stAccuracyGrade));
        sot.put("screen_time_accuracy", stAcc);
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
        health.put("sessions_used_ids", sortedLongArray(s.healthUsedIds));
        health.put("sessions_outlier_ids", sortedLongArray(s.healthOutlierIds));
        health.put("measured_mah_per_100pct", nan(s.displayCapacityMah > 0 ? s.displayCapacityMah : Double.NaN));
        health.put("charge_after_100_known", s.healthReserveKnown);
        health.put("charge_after_100_pct", nan(s.reservePct));
        health.put("charge_after_100_from_charges", s.reserveCharges);
        health.put("fuel_gauge_minus_measured_points", nan(s.gaugeDiffPoints));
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
        health.put("confidence_tolerance_points", Calc.HEALTH_TOLERANCE_POINTS);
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
        wear.put("wear_from_trend", s.wearFromTrend);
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
                BatteryManager.BATTERY_PLUGGED_WIRELESS, 8};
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

        List<Db.Charge> recent = new ArrayList<>();
        for (int i = allCharges.size() - 1; i >= 0 && recent.size() < 10; i--) {
            recent.add(allCharges.get(i));
        }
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
            co.put("mah_per_100pct", ch.displayMah > 0 ? nan(ch.displayMah) : JSONObject.NULL);
            co.put("measured_pct", ch.measuredPct);
            co.put("after_100_mah", ch.tailMah >= 0 ? nan(ch.tailMah) : JSONObject.NULL);
            co.put("after_100_known", ch.reserveKnown);
            co.put("complete", ch.complete);
            co.put("source", Engine.sourceName(ch.source));
            co.put("end_reason", ch.endReason != null ? ch.endReason : JSONObject.NULL);
            co.put("used_for_health", s.healthUsedIds.contains(ch.id));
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
            temp.put("by_state_7d_time_weighted", states);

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

    private static JSONArray sortedLongArray(Set<Long> ids) {
        List<Long> sorted = new ArrayList<>(ids);
        Collections.sort(sorted);
        JSONArray arr = new JSONArray();
        for (Long id : sorted) {
            arr.put(id.longValue());
        }
        return arr;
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
                + "- `cc_mah` is the fuel gauge's remaining-charge counter. On some phones it is only"
                + " level × a fixed number, not a hardware coulomb counter; summary.json `sensors.gauge_live`,"
                + " `sensors.counter_is_real`, and `sensors.gauge_trusted` report whether the counter actually moves"
                + " between whole-% steps and tracks real capacity.\n\n"
                + "## How BatteryX measures\n\n"
                + "- A foreground service reads battery current every 1 s while actively measuring a charge (CPU kept"
                + " awake), every 2 s while unplugged with the screen on, and every 10 s otherwise without a wake"
                + " lock, so deep sleep shows up as unmeasured time. Both charging and unplugged current are integrated"
                + " with the trapezoid rule; charging current keeps its sign so load while plugged in offsets charge."
                + " Unplugged readings wait until unit calibration completes; charging readings wait until both unit"
                + " and polarity are calibrated.\n"
                + "- Unplugged time is split into segments, one per screen state, using a DisplayListener and syncing"
                + " live capacity before closing each segment so delayed overnight % drops land on screen-off."
                + " `coverage` = measured_ms / dur_ms; `awake_ms` and `deep_sleep_fraction` reflect kernel deep sleep.\n"
                + "- After a full charge the display stays at 100% while the charge taken after 100% drains. That part of a"
                + " segment, up to and including the step down, is in its `at_100_*` columns. It is left out of mAh per %"
                + " and every %/h, because it isn't part of any displayed %. For segments from before v5.2 it was worked"
                + " out from the event log.\n"
                + "- Pure continuous screen-on time left = level ÷ screen-on %/h (at 100% plus"
                + " `charge_left_beyond_100_pct`; the full-charge figure plus `health.charge_after_100_pct`), pooled over every screen-on segment"
                + " in the SoT window. By default (`average`), BatteryX averages the measured-current rate and the"
                + " battery-%-drop rate 50/50 once both are available (falling back seamlessly when only one is ready);"
                + " `sot_ma_to_pct_ratio` reports Full SoT (measured current) ÷ Full SoT (% drop). With the"
                + " measured-current method %/h = mA ÷ (mAh per displayed %), where mAh per % comes from fully measured"
                + " discharge in the health window by the same current sensor, so a sensor that reads a few % off cancels"
                + " out (fallbacks: charging, fuel gauge, design). The % method divides the % dropped by wall-clock"
                + " screen-on time and is only used once 5% has dropped (3% without a working current sensor). Either"
                + " rate needs 3 minutes of screen-on time first.\n"
                + "- Rolling screen-time accuracy (`screen_on.screen_time_accuracy`) scores each qualifying local"
                + " calendar day (≥15 min screen-on and ≥5% active drop, time at 100% left out) inside the active SoT window strictly"
                + " against the Full SoT estimate computed over the preceding `window_days` days, preventing"
                + " circularity (mAh per % also comes only from discharge before that day, once 10% was measured)"
                + " and ensuring short plug-ins never reset accuracy. Individual day accuracies"
                + " (`max(0, 100 × (1 − |actual − est| / est))`) are combined by active-% weighted mean so"
                + " overestimates and underestimates on different days never cancel into a fake 100%.\n"
                + "- Screen-off drain (`screen_off` in summary.json) uses the trusted fuel gauge's counter drop over"
                + " ≥10 min screen-off segments, otherwise the % dropped once at least 2% (or 6 h) has accumulated, and"
                + " splits screen-off awake mA from residual deep-sleep mA (capped at the awake drain rate).\n"
                + "- Capacity is measured in two parts. `mah_per_100pct`: signed charge between moments the displayed"
                + " level steps up, divided by those %, so whole-% rounding at plug-in and unplug doesn't matter."
                + " Anything unmeasured (a gap over 10 s, a restart, a hold slept through) is left out with its %."
                + " `after_100_mah`: what the battery still takes from the moment 100% shows until the current stops"
                + " (under 50 mA for 5 minutes, or under 2% of design once Android also reports FULL; or a"
                + " flat post-taper sensor offset under 5% of design when the screen is off). FULL alone is not trusted."
                + " `complete` = 1 when that end was seen.\n"
                + "- `capacity_mah` = `mah_per_100pct` + the charge after 100%: its own when complete, otherwise the"
                + " median share of nearby complete charges (within ±90 days for multi-year history, otherwise latest 5;"
                + " current share in summary.json `health.charge_after_100_pct`)."
                + " `after_100_known` = 0 means no complete charge was ever recorded, and the figure may be too low.\n"
                + "- `source`: `current`; `charge_counter` when the current sensor failed and the counter is a proven"
                + " measurement; `extrapolated` when the sensor died with the screen and nothing better exists."
                + " A counter is only believed after it was seen moving between level steps (level × a fixed number"
                + " stands still there).\n"
                + "- Charges from before v5.2 (`remeasured` = 1) were measured again from their 30 s curve by these"
                + " rules; `capacity_before_v52_mah` is what they showed then.\n"
                + "- Battery health uses Android 14+ OEM State of Health (`1–99%`, ignoring `100%` stubs) when present,"
                + " a proven `CHARGE_COUNTER` only until a first charge is measured, and otherwise the median of the"
                + " latest 5 qualifying charges weighted by measured % (from up to 25 recent in-window charges, inside"
                + " `[0.50, 1.18]× design` and ±30% of their median, preferring clean ones: 30%+ measured, charge after"
                + " 100% known, nothing extrapolated). Measured charges are never overridden; a gauge that disagrees is"
                + " only flagged. Displayed health is capped at 105%. Grades: `good` (≥85%), `fair` (>80% to <85%),"
                + " `degraded` (≤80%), `unscaled_dual_cell` (2S pack reading <65% before scaling).\n"
                + "- `confidence_pct` is the chance that health is within `confidence_tolerance_points` of the truth,"
                + " from the Kish-adjusted scatter between charges (Student's t), 1.5% for the sensor's own scale, and"
                + " incomplete-charge reserve uncertainty. It can't see a wrong design capacity. Tier `verified` needs"
                + " 5 clean charges within 5% of their median, at least 2 complete charges, and raw health ≤100%.\n"
                + "- 80% health in: robust outlier-screened least-squares trend on time (and time-weighted charging"
                + " temperature when 10+ warm charges span ≥30 days), requiring ≥30 days, ≥4 SE below zero, ≥2 df and"
                + " 99% Student's t significance; otherwise the rated pace plus 2.5%/yr calendar fade. Not given while the"
                + " charge after 100% is unknown. The phone's own cycle counter sets the pace once it gained 10.\n\n"
                + "## Files\n\n"
                + "- `summary.json`: schema v" + SCHEMA_VERSION + " snapshot with device, app, database coverage"
                + " (`data_coverage`), machine-readable health/sensor/thermal flags (`diagnostics`), settings, sensor"
                + " calibration, 14-day SoT series, 30-day charging summary, learned 5%-bucket ETA profiles, last 10"
                + " charge summaries, 7-day thermal zones, 30-day thermal stress, and every computed figure.\n"
                + "- `daily_summary.csv`: one row per local calendar day combining screen-on/off duration, mAh, % drop,"
                + " time and % spent at 100%, deep sleep fraction, charge count/energy/wear cycles, and"
                + " min/time-weighted avg/max temperature. Spans crossing midnight are split between the days; a charge"
                + " counts on the day it ended.\n"
                + "- `events.csv`: every state change, in order.\n"
                + "- `segments.csv`: every unplugged stretch of one screen state, including `awake_ms` and"
                + " `deep_sleep_fraction`.\n"
                + "- `charges.csv`: every charge session, including `plug_name`, `capacity_scaled_mah`, `health_pct`,"
                + " `wear_cycles`, `charge_efficiency`, how it ended (`end_reason`), `used_for_health` (exactly the charges"
                + " behind the health figure now), and `is_outlier`.\n"
                + "- `charge_samples.csv`: each charge's curve (every 30 s, at every level step, 5 min after"
                + " termination), joined to charges by `charge_start_ms` = charges.start_ms.\n"
                + "- `discharges.csv`: every unplugged stretch from unplug to plug-in.\n"
                + "- `temperatures.csv`: battery temperature every minute, and at once on a 1 °C jump.\n";
    }
}
