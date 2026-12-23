package com.batteryx;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Persistent history, kept in full from install so it can be exported.
 * <ul>
 *   <li>segments: contiguous unplugged stretches with one screen state. Screen-on segments feed the SoT
 *       rate and screen-off ones the standby rate, filtered by age; every measured segment in the health
 *       window feeds the discharge capacity that turns mA into %.</li>
 *   <li>charges: finished charge sessions.</li>
 *   <li>discharges: finished unplugged stretches, from unplugging to plugging back in.</li>
 *   <li>temps: battery temperature samples.</li>
 *   <li>charge_samples: each charge session's curve, keyed by the session's start time.</li>
 *   <li>events: every state change (level, plug, status, screen, calibration, service start) and a drain
 *       sample every minute while unplugged.</li>
 * </ul>
 */
final class Db extends SQLiteOpenHelper {
    private static final String NAME = "batteryx.db";
    private static final int VERSION = 17;
    /** Temperature readings further apart than this are a gap in the log, not a constant temperature. */
    static final long TEMP_GAP_MS = 90 * 60_000L;
    /** Charge sample gaps longer than this aren't held constant when time-weighting charging temperature. */
    private static final long CHARGE_TEMP_HOLD_MS = 10 * 60_000L;
    private static final String SEGMENT_COLUMNS = "id INTEGER PRIMARY KEY AUTOINCREMENT, screen_on INTEGER NOT NULL,"
            + " start INTEGER NOT NULL, end INTEGER NOT NULL, dur_ms INTEGER NOT NULL, ms INTEGER NOT NULL,"
            + " mas REAL NOT NULL, pct REAL NOT NULL, cc_mah REAL NOT NULL, cc_valid INTEGER NOT NULL DEFAULT -1,"
            + " sleep_ms INTEGER NOT NULL DEFAULT -1";

    /** Bumped on every write the aggregates depend on, so readers can cache them. */
    static final AtomicInteger REVISION = new AtomicInteger();

    static final class Segment {
        boolean screenOn;
        long start;
        long end;
        long durMs;
        long ms;
        double mas;
        double pct;
        /** Charge-counter drop in mAh (may be slightly negative on OCV recovery when ccValid is true). */
        double ccMah = -1;
        /** True when ccMah holds a valid fuel-gauge reading; false when unavailable. */
        boolean ccValid;
        /** Kernel deep-sleep time (elapsedRealtime - uptimeMillis) during this segment, or -1 on pre-v11 rows. */
        long sleepMs = -1;
        /**
         * The part from the start of the segment during which the display showed 100%, up to and including the step
         * down: wall and measured time, mA·s, the % that step took off, and the counter's mAh. It drains what the
         * battery took after 100% showed, so it says nothing about how much one displayed % holds.
         */
        long at100DurMs;
        long at100Ms;
        double at100Mas;
        double at100Pct;
        double at100CcMah;
    }

    static final class Agg {
        long ms;
        double mas;
        double pct;
        long durMs;
        /** Charge-counter drop of the segments that have one, and their duration. */
        double ccMah;
        long ccDurMs;
        /** Awake current & kernel deep-sleep sums over the exact same >=10m CC segment population. */
        long ccAwakeMs;
        double ccAwakeMas;
        long ccSleepMs;
        long ccSleepDurMs;
        /** Exact kernel deep-sleep time of v11+ segments and their wall duration. */
        long sleepMs;
        long sleepDurMs;
        /** Time spent showing 100%, and the % its last step took off (see {@link Segment#at100DurMs}). */
        long at100DurMs;
        double at100Pct;
    }

    /** Learned per-5%-SoC charge duration and current profile for a plug type (20 buckets: 0-5% .. 95-100%). */
    static final class ChargeEtaProfile {
        final long[] bucketMs = new long[Calc.CHARGE_ETA_BUCKETS];
        final double[] bucketMa = new double[Calc.CHARGE_ETA_BUCKETS];
    }

    /** Daily screen-on/off segment buckets across a rolling calendar window (oldest first, last = today). */
    static final class DailyScreenBuckets {
        final long[] onDurMs;
        final long[] offDurMs;
        final long[] onMs;
        final double[] onMah;
        final double[] onPct;
        /** The part of onDurMs and onPct that passed while the display showed 100%. */
        final double[] onAt100Ms;
        final double[] onAt100Pct;
        /** Fully measured discharge per day (any screen state), for the mAh per % known before a given day. */
        final double[] disMah;
        final double[] disPct;

        DailyScreenBuckets(int days) {
            onDurMs = new long[days];
            offDurMs = new long[days];
            onMs = new long[days];
            onMah = new double[days];
            onPct = new double[days];
            onAt100Ms = new double[days];
            onAt100Pct = new double[days];
            disMah = new double[days];
            disPct = new double[days];
        }
    }

    /** Discharge data inside a window. */
    static final class DischargeAgg {
        /** mAh from segments whose drain was fully measured, and the % those same segments dropped. */
        double measuredMah;
        double measuredPct;
        /**
         * Unbroken runs of such segments. Inside a run every level step lands in exactly one segment, so its
         * whole-% error is that of the run's two ends alone: runs, not segments, set the step uncertainty.
         */
        int runs;
        /** Wall-clock hours of those segments, for their average current. */
        double hours;
    }

    static final class Charge {
        long id;
        long start;
        long end;
        int startLevel;
        int endLevel;
        double mah;
        long durMs;
        /** Time from plug-in until 100%, or -1 when 100% was not reached. */
        long fullMs = -1;
        /** Time from 80% to 100%, or -1 when not observed in this session. */
        long t80to100Ms = -1;
        double avgMa;
        double peakMa;
        double avgW;
        double peakW;
        int plug;
        /** Full capacity in current-sensor mAh (see {@link Reserve}), or -1 when this session can't say. */
        double capacity = -1;
        /** The size of the charge after 100% was known for {@link #capacity}; without it the figure can be too low. */
        boolean reserveKnown;
        /** mAh per 100 displayed %, measured between level steps, or -1. */
        double displayMah = -1;
        /** Displayed % that figure rests on. */
        int measuredPct;
        /** mAh taken after 100% first showed, or -1 when 100% wasn't reached or that part wasn't measured. */
        double tailMah = -1;
        /** Stayed plugged in until the current stopped. */
        boolean complete;
        /** Where displayMah came from (ChargeMeter.SOURCE_*). */
        int source;
        /** The same figure from the hardware CHARGE_COUNTER, or -1. */
        double counterMah = -1;
        /** How the charge ended (ChargeMeter.END_*), or null on charges from before v5.2. */
        String endReason;
        /** Unmeasured interruptions, and whether Android reported FULL at 100%. */
        int gapCount;
        boolean fullStatus;
        /** Recorded before v5.2 and measured again from its curve; the capacity it showed then, or -1. */
        boolean remeasured;
        double capacityBefore = -1;
        /** The charge reached 100%. */
        boolean fullDetected;
        /** Lowest and highest displayed level, and the mAh measured between level steps. */
        int edgeFrom = -1;
        int edgeTo = -1;
        double edgeMah = -1;
        long activeMs;
        long coveredMs;
        /** Time measured between level steps (both columns since v5.2); -1 on charges from before database v9. */
        long edgeActiveMs = -1;
        long edgeCoveredMs = -1;
        boolean terminated;
        boolean gap;
        /** Time-weighted mean battery temperature while charging below the end level (°C), NaN without a curve. */
        double tempC = Double.NaN;
        /** Charge absorbed after first reaching 100% during CV top-off (mAh), or -1 if 100% was not reached/pre-v12. */
        double overchargeMah = -1;
        /** User manually excluded this session from battery health averages & trends. */
        boolean excluded;
        /** mAh per 100 displayed % from the current sensor alone, or -1 (before v5.2: capacity before any repair). */
        double intCapacity = -1;
        /** Hardware CHARGE_COUNTER reading at session start (mAh), or -1 when unavailable / pre-v14. */
        double ccStartMah = -1;
        /** Hardware CHARGE_COUNTER reading when charging ended or at unplug (mAh), or -1 when unavailable / pre-v14. */
        double ccEndMah = -1;
        /** Cumulative bypass / hold time below 95% (ms); 0 on pre-v14 rows. */
        long bypassMs;
    }

    private final int upgradeDesignMah;
    private final boolean upgradeHalfScale;

    Db(Context context) {
        this(context, 0, false);
    }

    Db(Context context, int designMah, boolean halfScale) {
        super(context.getApplicationContext(), NAME, null, VERSION);
        this.upgradeDesignMah = designMah;
        this.upgradeHalfScale = halfScale;
        // WAL mode reduces flash fsync overhead on frequent background inserts and lets Exporter stream without
        // blocking MonitorService writes.
        setWriteAheadLoggingEnabled(true);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE segments (" + SEGMENT_COLUMNS + ")");
        db.execSQL("CREATE INDEX segments_end ON segments(end)");
        db.execSQL("CREATE INDEX segments_start ON segments(start)");
        db.execSQL("CREATE TABLE charges (id INTEGER PRIMARY KEY AUTOINCREMENT, start INTEGER NOT NULL,"
                + " end INTEGER NOT NULL, start_level INTEGER NOT NULL, end_level INTEGER NOT NULL, mah REAL NOT NULL,"
                + " dur_ms INTEGER NOT NULL, full_ms INTEGER NOT NULL, t80_ms INTEGER NOT NULL, avg_ma REAL NOT NULL,"
                + " peak_ma REAL NOT NULL, avg_w REAL NOT NULL, peak_w REAL NOT NULL, plug INTEGER NOT NULL,"
                + " capacity REAL NOT NULL, full_detected INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("CREATE INDEX charges_end ON charges(end)");
        db.execSQL("CREATE INDEX charges_start ON charges(start)");
        addChargeDetail(db);
        addEdgeCoverage(db);
        addChargeTemp(db);
        addOverchargeMah(db);
        addChargeExcluded(db);
        addHealthV2(db);
        addTwoPartCapacity(db);
        addTimeAt100(db);
        createTemps(db);
        createChargeSamples(db);
        createDischarges(db);
        createEvents(db);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE charges ADD COLUMN full_detected INTEGER NOT NULL DEFAULT 0");
            db.execSQL("UPDATE charges SET full_detected = 1 WHERE end_level >= 100");
        }
        if (oldVersion < 3) {
            createTemps(db);
        }
        if (oldVersion < 4) {
            createChargeSamples(db);
        }
        if (oldVersion < 5) {
            createDischarges(db);
        }
        if (oldVersion < 6) {
            db.execSQL("DROP TABLE IF EXISTS power");
        }
        if (oldVersion < 7) {
            addChargeDetail(db);
            createEvents(db);
        }
        if (oldVersion < 8) {
            // Sessions were never closed, so every segment carried the same session_id: both go. SQLite on
            // Android 8 can't drop a column, so the segments move to a table without it (ids kept).
            db.execSQL("CREATE TABLE segments_new (id INTEGER PRIMARY KEY AUTOINCREMENT, screen_on INTEGER NOT NULL,"
                    + " start INTEGER NOT NULL, end INTEGER NOT NULL, dur_ms INTEGER NOT NULL, ms INTEGER NOT NULL,"
                    + " mas REAL NOT NULL, pct REAL NOT NULL, cc_mah REAL NOT NULL)");
            db.execSQL("INSERT INTO segments_new (id, screen_on, start, end, dur_ms, ms, mas, pct, cc_mah)"
                    + " SELECT id, screen_on, start, end, dur_ms, ms, mas, pct, cc_mah FROM segments");
            db.execSQL("DROP TABLE segments");
            db.execSQL("ALTER TABLE segments_new RENAME TO segments");
            db.execSQL("CREATE INDEX segments_end ON segments(end)");
            db.execSQL("DROP TABLE IF EXISTS sessions");
        }
        if (oldVersion < 9) {
            addEdgeCoverage(db);
        }
        if (oldVersion < 10) {
            db.execSQL("CREATE INDEX IF NOT EXISTS segments_start ON segments(start)");
            db.execSQL("ALTER TABLE segments ADD COLUMN cc_valid INTEGER NOT NULL DEFAULT -1");
            addChargeTemp(db);
            backfillChargeTemps(db);
        }
        if (oldVersion < 11) {
            db.execSQL("ALTER TABLE segments ADD COLUMN sleep_ms INTEGER NOT NULL DEFAULT -1");
        }
        if (oldVersion < 12) {
            addOverchargeMah(db);
        }
        if (oldVersion < 13) {
            addChargeExcluded(db);
        }
        if (oldVersion < 14) {
            addHealthV2(db);
        }
        if (oldVersion < 15) {
            addTwoPartCapacity(db);
            remeasureCharges(db, upgradeDesignMah, upgradeHalfScale);
        }
        if (oldVersion < 16) {
            addTimeAt100(db);
            findTimeAt100(db, System.currentTimeMillis() - HISTORY_AT_100_MS);
        }
        if (oldVersion < 17) {
            upgradeV17(db);
        }
    }

    /** v17: nullable charge_samples.deci for devices without a temp sensor, plus missing query/export indexes. */
    private static void upgradeV17(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE charge_samples_new (charge_start INTEGER NOT NULL, ts INTEGER NOT NULL,"
                + " level INTEGER NOT NULL, ma REAL, mv INTEGER NOT NULL, deci INTEGER)");
        db.execSQL("INSERT INTO charge_samples_new (charge_start, ts, level, ma, mv, deci)"
                + " SELECT charge_start, ts, level, ma, mv, deci FROM charge_samples");
        db.execSQL("DROP TABLE charge_samples");
        db.execSQL("ALTER TABLE charge_samples_new RENAME TO charge_samples");
        db.execSQL("CREATE INDEX charge_samples_start ON charge_samples(charge_start, ts)");
        db.execSQL("CREATE INDEX charge_samples_ts ON charge_samples(ts)");
        db.execSQL("CREATE INDEX IF NOT EXISTS charges_start ON charges(start)");
        db.execSQL("CREATE INDEX IF NOT EXISTS discharges_end ON discharges(end)");
    }

    /** v16: the part of each unplugged segment that passed while the display showed 100%. */
    private static void addTimeAt100(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE segments ADD COLUMN at100_dur_ms INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE segments ADD COLUMN at100_ms INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE segments ADD COLUMN at100_mas REAL NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE segments ADD COLUMN at100_pct REAL NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE segments ADD COLUMN at100_cc_mah REAL NOT NULL DEFAULT 0");
    }

    /** Longest window any figure looks back over is a year of health; screen-on figures use at most 180 days. */
    private static final long HISTORY_AT_100_MS = 180L * 86_400_000L;

    /** Max silent gap before an unplugged 100% stretch end is treated as a process-death gap rather than 100→99%. */
    private static final long AT100_EVENT_GAP_MS = 10 * 60_000L;

    /**
     * Works the v16 columns out for older segments from the event log in O(N + S) time. Guards against
     * level == -1 events, multi-percent process-death jumps, partial overlaps, and pre-v10 cc_valid == -1 rows.
     */
    static void findTimeAt100(SQLiteDatabase db, long sinceWall) {
        List<long[]> stretches = new ArrayList<>(); // {from, until, stepPct (0 or 1)}
        try (Cursor c = db.rawQuery(
                "SELECT ts, level, plugged FROM events WHERE ts >= ? AND level >= 0 ORDER BY ts, id",
                new String[]{String.valueOf(sinceWall)})) {
            long from = -1;
            long last = -1;
            while (c.moveToNext()) {
                long ts = c.getLong(0);
                int level = c.getInt(1);
                boolean unplugged = c.getInt(2) == 0;
                if (unplugged && level >= 100) {
                    from = from < 0 ? ts : from;
                    last = ts;
                } else if (from >= 0) {
                    boolean cleanStep = unplugged && level == 99 && (ts - last) <= AT100_EVENT_GAP_MS;
                    long until = cleanStep ? ts : last;
                    if (until >= from) {
                        stretches.add(new long[]{from, until, cleanStep ? 1 : 0});
                    }
                    from = -1;
                }
            }
            if (from >= 0 && last >= from) {
                stretches.add(new long[]{from, last, 0});
            }
        }
        if (stretches.isEmpty()) {
            return;
        }
        long minFrom = stretches.get(0)[0];
        long maxUntil = stretches.get(stretches.size() - 1)[1];
        Map<Long, double[]> accum = new HashMap<>(); // id -> {dur, ms, mas, pct, cc, maxDur, maxMs, maxMas, maxPct}
        int sIdx = 0;
        try (Cursor c = db.rawQuery(
                "SELECT id, start, end, dur_ms, ms, mas, pct, cc_mah, cc_valid FROM segments"
                        + " WHERE end > ? AND start < ? ORDER BY start, id",
                new String[]{String.valueOf(minFrom), String.valueOf(maxUntil)})) {
            while (c.moveToNext()) {
                long id = c.getLong(0);
                long start = c.getLong(1);
                long end = c.getLong(2);
                long durMs = c.getLong(3);
                long ms = c.getLong(4);
                double mas = c.getDouble(5);
                double dropped = Math.max(0.0, -c.getDouble(6));
                double ccMah = c.getDouble(7);
                int ccValid = c.getInt(8);
                boolean hasCc = ccValid == 1 || (ccValid == -1 && ccMah >= 0);
                while (sIdx < stretches.size() && stretches.get(sIdx)[1] <= start) {
                    sIdx++;
                }
                for (int j = sIdx; j < stretches.size(); j++) {
                    long[] s = stretches.get(j);
                    if (s[0] >= end) {
                        break;
                    }
                    long ovStart = Math.max(start, s[0]);
                    long ovEnd = Math.min(end, s[1]);
                    double share = end > start
                            ? Math.min(1.0, Math.max(0L, ovEnd - ovStart) / (double) (end - start))
                            : 1.0;
                    if (share <= 0) {
                        continue;
                    }
                    double[] u = accum.get(id);
                    if (u == null) {
                        u = new double[]{0, 0, 0, 0, 0, durMs, ms, mas, dropped};
                        accum.put(id, u);
                    }
                    boolean whole = share > 0.999;
                    u[0] = Math.min(u[5], u[0] + share * durMs);
                    u[1] = Math.min(u[6], u[1] + share * ms);
                    u[2] = Math.min(u[7], u[2] + share * mas);
                    u[3] = Math.min(u[8], u[3] + (whole ? dropped : Math.min(dropped, s[2])));
                    if (hasCc) {
                        u[4] += share * ccMah;
                    }
                }
            }
        }
        for (Map.Entry<Long, double[]> e : accum.entrySet()) {
            double[] u = e.getValue();
            ContentValues v = new ContentValues();
            v.put("at100_dur_ms", Math.round(u[0]));
            v.put("at100_ms", Math.round(u[1]));
            v.put("at100_mas", u[2]);
            v.put("at100_pct", u[3]);
            v.put("at100_cc_mah", u[4]);
            db.update("segments", v, "id = ?", new String[]{String.valueOf(e.getKey())});
        }
    }

    /** v15: capacity in two measured parts (per displayed %, and after 100%), and how each charge ended. */
    private static void addTwoPartCapacity(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN display_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN measured_pct INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN tail_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN complete INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN source INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN counter_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN end_reason TEXT");
        db.execSQL("ALTER TABLE charges ADD COLUMN gap_count INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN full_status INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN remeasured INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN capacity_before REAL NOT NULL DEFAULT -1");
    }

    /**
     * Measures every older charge again from its saved curve, so old and new charges follow the same rules. The
     * capacity it showed before is kept in capacity_before. A charge whose current sensor had been replaced by the
     * charge counter can't be redone from its current, and keeps no capacity.
     */
    private static void remeasureCharges(SQLiteDatabase db, int designMah, boolean halfScale) {
        db.execSQL("UPDATE charges SET capacity_before = capacity");
        List<double[]> rows = new ArrayList<>();
        List<long[]> keys = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT id, start, terminated, start_level, end_level, mah, capacity,"
                + " int_capacity, cc_start_mah, cc_end_mah FROM charges", null)) {
            while (c.moveToNext()) {
                keys.add(new long[]{c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4)});
                rows.add(new double[]{c.getDouble(5), c.getDouble(6), c.getDouble(7), c.getDouble(8), c.getDouble(9)});
            }
        }
        double ccDiv = halfScale ? 2.0 : 1.0;
        for (int i = 0; i < keys.size(); i++) {
            long[] key = keys.get(i);
            double[] row = rows.get(i);
            ChargeMeter.Result r = null;
            boolean repaired = row[1] > 0 && (row[2] > 0 ? Math.abs(row[1] - row[2]) > 0.05 * row[1] : row[3] > 0);
            if (!repaired) {
                try {
                    r = replayCurve(db, key[1], key[2] != 0, row[0], designMah, halfScale);
                } catch (RuntimeException ignored) {
                    // An unreadable curve must not stop the upgrade; the charge just has no capacity.
                }
            }
            double counterMah = -1;
            int delta = (int) (key[4] - key[3]);
            if (row[3] > 0 && row[4] > row[3] && delta >= ChargeMeter.MIN_DELTA_PCT) {
                counterMah = (row[4] - row[3]) / ccDiv / delta * 100.0;
            }
            ContentValues v = new ContentValues();
            v.put("remeasured", 1);
            v.put("display_mah", r != null ? r.displayMah : -1);
            v.put("int_capacity", r != null ? r.currentMah : -1);
            v.put("measured_pct", r != null ? r.measuredPct : 0);
            v.put("tail_mah", r != null ? r.tailMah : -1);
            v.put("complete", r != null && r.complete ? 1 : 0);
            v.put("source", r != null ? r.source : ChargeMeter.SOURCE_NONE);
            v.put("counter_mah", counterMah);
            v.put("end_reason", r != null ? r.endReason : null);
            db.update("charges", v, "id = ?", new String[]{String.valueOf(key[0])});
        }
    }

    private static ChargeMeter.Result replayCurve(SQLiteDatabase db, long chargeStart, boolean terminated,
                                                  double storedMah, int designMah, boolean halfScale) {
        try (Cursor c = db.rawQuery("SELECT ts, level, ma FROM charge_samples WHERE charge_start = ? ORDER BY ts",
                new String[]{String.valueOf(chargeStart)})) {
            int n = c.getCount();
            long[] ts = new long[n];
            int[] level = new int[n];
            double[] ma = new double[n];
            for (int i = 0; i < n && c.moveToNext(); i++) {
                ts[i] = c.getLong(0);
                level[i] = c.getInt(1);
                ma[i] = c.isNull(2) ? Double.NaN : c.getDouble(2);
            }
            return CurveReplay.replay(ts, level, ma, n, terminated, storedMah, designMah, halfScale);
        }
    }

    /** v14: pure integrated capacity, CHARGE_COUNTER endpoints, and bypass hold duration per charge session. */
    private static void addHealthV2(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN int_capacity REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN cc_start_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN cc_end_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN bypass_ms INTEGER NOT NULL DEFAULT 0");
    }

    /** v13: manual user exclusion flag so a glitchy session can be omitted from health without deleting it. */
    private static void addChargeExcluded(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN excluded INTEGER NOT NULL DEFAULT 0");
    }

    /** v12: charge absorbed after reaching 100% during CV top-off (mAh); -1 on older or partial charges. */
    private static void addOverchargeMah(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN overcharge_mah REAL NOT NULL DEFAULT -1");
    }

    /** v9: the time accounts between a charge's edges; -1 on older charges, whose split isn't known. */
    private static void addEdgeCoverage(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN edge_active_ms INTEGER NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN edge_covered_ms INTEGER NOT NULL DEFAULT -1");
    }

    /** v10: precomputed time-weighted charging temperature (°C), avoiding per-charge subqueries on cache rebuild. */
    private static void addChargeTemp(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN temp_c REAL");
    }

    private static void backfillChargeTemps(SQLiteDatabase db) {
        List<long[]> pending = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT id, start, end_level FROM charges WHERE temp_c IS NULL", null)) {
            while (c.moveToNext()) {
                pending.add(new long[]{c.getLong(0), c.getLong(1), c.getInt(2)});
            }
        }
        for (long[] row : pending) {
            double avg = computeChargeTemp(db, row[1], (int) row[2]);
            if (!Double.isNaN(avg)) {
                ContentValues v = new ContentValues();
                v.put("temp_c", avg);
                db.update("charges", v, "id = ?", new String[]{String.valueOf(row[0])});
            }
        }
    }

    private static double computeChargeTemp(SQLiteDatabase db, long chargeStart, int endLevel) {
        List<long[]> rows = new ArrayList<>();
        try (Cursor c = db.rawQuery(
                "SELECT ts, deci FROM charge_samples WHERE charge_start = ? AND level < ? AND deci IS NOT NULL ORDER BY ts",
                new String[]{String.valueOf(chargeStart), String.valueOf(endLevel)})) {
            while (c.moveToNext()) {
                rows.add(new long[]{c.getLong(0), c.getInt(1)});
            }
        }
        int n = rows.size();
        if (n == 0) {
            return Double.NaN;
        }
        long[] ts = new long[n];
        int[] deci = new int[n];
        for (int i = 0; i < n; i++) {
            ts[i] = rows.get(i)[0];
            deci[i] = (int) rows.get(i)[1];
        }
        return Calc.chargingTempAvg(ts, deci, n, CHARGE_TEMP_HOLD_MS);
    }

    private static void addChargeDetail(SQLiteDatabase db) {
        db.execSQL("ALTER TABLE charges ADD COLUMN edge_from INTEGER NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN edge_to INTEGER NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN edge_mah REAL NOT NULL DEFAULT -1");
        db.execSQL("ALTER TABLE charges ADD COLUMN active_ms INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN covered_ms INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN terminated INTEGER NOT NULL DEFAULT 0");
        db.execSQL("ALTER TABLE charges ADD COLUMN gap INTEGER NOT NULL DEFAULT 0");
    }

    private static void createTemps(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE temps (ts INTEGER NOT NULL, deci INTEGER NOT NULL)");
        db.execSQL("CREATE INDEX temps_ts ON temps(ts)");
    }

    private static void createChargeSamples(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE charge_samples (charge_start INTEGER NOT NULL, ts INTEGER NOT NULL,"
                + " level INTEGER NOT NULL, ma REAL, mv INTEGER NOT NULL, deci INTEGER)");
        db.execSQL("CREATE INDEX charge_samples_start ON charge_samples(charge_start, ts)");
        db.execSQL("CREATE INDEX charge_samples_ts ON charge_samples(ts)");
    }

    private static void createDischarges(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE discharges (id INTEGER PRIMARY KEY AUTOINCREMENT, start INTEGER NOT NULL,"
                + " end INTEGER NOT NULL, dur_ms INTEGER NOT NULL, drop_pct REAL NOT NULL)");
        db.execSQL("CREATE INDEX discharges_end ON discharges(end)");
    }

    private static void createEvents(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE events (id INTEGER PRIMARY KEY AUTOINCREMENT, ts INTEGER NOT NULL,"
                + " uptime_ms INTEGER NOT NULL, type TEXT NOT NULL, level INTEGER NOT NULL, status INTEGER NOT NULL,"
                + " plugged INTEGER NOT NULL, health INTEGER NOT NULL, mv INTEGER NOT NULL, deci INTEGER,"
                + " screen_on INTEGER NOT NULL, ma REAL, cc_mah REAL, detail TEXT)");
        db.execSQL("CREATE INDEX events_ts ON events(ts)");
    }

    // ---------------------------------------------------------------- segments

    synchronized void insertSegment(Segment s) {
        ContentValues v = new ContentValues();
        v.put("screen_on", s.screenOn ? 1 : 0);
        v.put("start", s.start);
        v.put("end", s.end);
        v.put("dur_ms", s.durMs);
        v.put("ms", s.ms);
        v.put("mas", s.mas);
        v.put("pct", s.pct);
        v.put("cc_mah", s.ccValid ? s.ccMah : -1);
        v.put("cc_valid", s.ccValid ? 1 : 0);
        v.put("sleep_ms", s.sleepMs);
        v.put("at100_dur_ms", s.at100DurMs);
        v.put("at100_ms", s.at100Ms);
        v.put("at100_mas", s.at100Mas);
        v.put("at100_pct", s.at100Pct);
        v.put("at100_cc_mah", s.at100CcMah);
        getWritableDatabase().insert("segments", null, v);
        REVISION.incrementAndGet();
    }

    /** Minimum screen-off segment duration for charge-counter standby mA, avoiding short post-load OCV rebound. */
    static final long MIN_OFF_CC_MS = 10 * 60_000L;

    /** Totals of segments with the given screen state that ended at or after sinceWall. */
    synchronized Agg sumSegments(boolean screenOn, long sinceWall) {
        Agg a = new Agg();
        String ccCond = "(cc_valid = 1 OR (cc_valid = -1 AND cc_mah >= 0))";
        if (!screenOn) {
            ccCond = "(" + ccCond + " AND dur_ms >= " + MIN_OFF_CC_MS + ")";
        }
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT COALESCE(SUM(ms), 0), COALESCE(SUM(mas), 0), COALESCE(SUM(pct), 0),"
                        + " COALESCE(SUM(dur_ms), 0), COALESCE(SUM(CASE WHEN " + ccCond + " THEN cc_mah END), 0),"
                        + " COALESCE(SUM(CASE WHEN " + ccCond + " THEN dur_ms END), 0),"
                        + " COALESCE(SUM(CASE WHEN sleep_ms >= 0 THEN sleep_ms END), 0),"
                        + " COALESCE(SUM(CASE WHEN sleep_ms >= 0 THEN dur_ms END), 0),"
                        + " COALESCE(SUM(at100_dur_ms), 0), COALESCE(SUM(at100_pct), 0),"
                        + " COALESCE(SUM(CASE WHEN " + ccCond + " THEN ms END), 0),"
                        + " COALESCE(SUM(CASE WHEN " + ccCond + " THEN mas END), 0),"
                        + " COALESCE(SUM(CASE WHEN " + ccCond + " AND sleep_ms >= 0 THEN sleep_ms END), 0),"
                        + " COALESCE(SUM(CASE WHEN " + ccCond + " AND sleep_ms >= 0 THEN dur_ms END), 0)"
                        + " FROM segments WHERE screen_on = ? AND end >= ?",
                new String[]{screenOn ? "1" : "0", String.valueOf(sinceWall)})) {
            if (c.moveToFirst()) {
                a.ms = c.getLong(0);
                a.mas = c.getDouble(1);
                a.pct = c.getDouble(2);
                a.durMs = c.getLong(3);
                a.ccMah = c.getDouble(4);
                a.ccDurMs = c.getLong(5);
                a.sleepMs = c.getLong(6);
                a.sleepDurMs = c.getLong(7);
                a.at100DurMs = c.getLong(8);
                a.at100Pct = c.getDouble(9);
                a.ccAwakeMs = c.getLong(10);
                a.ccAwakeMas = c.getDouble(11);
                a.ccSleepMs = c.getLong(12);
                a.ccSleepDurMs = c.getLong(13);
            }
        }
        return a;
    }

    /**
     * Pools closed screen-on and screen-off segments into local calendar-day buckets defined by {@code dayStarts}
     * (sorted ascending, length ≥ 1; last bucket spans through {@code nowWall}). Midnight-crossing segments are
     * split proportionally by overlap so no day is double-counted or dropped.
     */
    synchronized DailyScreenBuckets dailyScreenBuckets(long[] dayStarts, long nowWall) {
        int n = dayStarts.length;
        DailyScreenBuckets b = new DailyScreenBuckets(n);
        if (n == 0) {
            return b;
        }
        long firstStart = dayStarts[0];
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT screen_on, start, end, dur_ms, ms, mas, pct, at100_dur_ms, at100_ms, at100_mas, at100_pct"
                        + " FROM segments WHERE end >= ? ORDER BY start",
                new String[]{String.valueOf(firstStart)})) {
            while (c.moveToNext()) {
                boolean screenOn = c.getInt(0) != 0;
                long segStart = c.getLong(1);
                long segEnd = c.getLong(2);
                long durMs = c.getLong(3);
                long ms = c.getLong(4);
                double mah = c.getDouble(5) / 3600.0;
                double dropPct = Math.max(0.0, -c.getDouble(6));
                if (segEnd < firstStart) {
                    continue;
                }
                double at100Ms = Math.min(durMs, c.getLong(7));
                double at100Pct = c.getDouble(10);
                double disMah = c.getDouble(6) <= 0 ? Calc.coveredMah(c.getDouble(5) - c.getDouble(9),
                        ms - c.getLong(8), durMs - c.getLong(7)) : Double.NaN;
                double disPct = Double.isNaN(disMah) ? 0 : Math.max(0, dropPct - at100Pct);
                disMah = Double.isNaN(disMah) ? 0 : disMah;
                long wallSpan = segEnd - segStart;
                if (wallSpan <= 0) {
                    int idx = findDayIndex(dayStarts, segEnd);
                    if (idx >= 0) {
                        b.disMah[idx] += disMah;
                        b.disPct[idx] += disPct;
                        if (screenOn) {
                            b.onDurMs[idx] += Math.max(0L, durMs);
                            b.onMs[idx] += Math.max(0L, ms);
                            b.onMah[idx] += Math.max(0.0, mah);
                            b.onPct[idx] += dropPct;
                            b.onAt100Ms[idx] += at100Ms;
                            b.onAt100Pct[idx] += at100Pct;
                        } else {
                            b.offDurMs[idx] += Math.max(0L, durMs);
                        }
                    }
                    continue;
                }
                int idx = Math.max(0, findDayIndex(dayStarts, Math.max(segStart, firstStart)));
                while (idx < n && dayStarts[idx] <= segEnd) {
                    long dStart = dayStarts[idx];
                    long dEnd = idx + 1 < n ? dayStarts[idx + 1] : Math.max(nowWall, segEnd);
                    long ovStart = Math.max(segStart, dStart);
                    long ovEnd = Math.min(segEnd, dEnd);
                    if (ovEnd > ovStart) {
                        double frac = Math.min(1.0, (ovEnd - ovStart) / (double) wallSpan);
                        b.disMah[idx] += disMah * frac;
                        b.disPct[idx] += disPct * frac;
                        if (screenOn) {
                            b.onDurMs[idx] += Math.round(Math.max(0L, durMs) * frac);
                            b.onMs[idx] += Math.round(Math.max(0L, ms) * frac);
                            b.onMah[idx] += Math.max(0.0, mah) * frac;
                            b.onPct[idx] += dropPct * frac;
                            b.onAt100Ms[idx] += at100Ms * frac;
                            b.onAt100Pct[idx] += at100Pct * frac;
                        } else {
                            b.offDurMs[idx] += Math.round(Math.max(0L, durMs) * frac);
                        }
                    }
                    idx++;
                }
            }
        }
        return b;
    }

    private static int findDayIndex(long[] dayStarts, long ts) {
        if (dayStarts.length == 0 || ts < dayStarts[0]) {
            return -1;
        }
        int lo = 0;
        int hi = dayStarts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (dayStarts[mid] <= ts) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    /**
     * Discharge segments that ended at or after sinceWall whose mAh is fully measured: either by the fuel gauge
     * charge counter (useGauge = true) or strictly by the current integrator over at least {@link Calc#MIN_COVERAGE}
     * of the segment's duration (useGauge = false). Time spent showing 100% is left out: what drains then isn't part
     * of any displayed %.
     */
    synchronized DischargeAgg discharges(boolean useGauge, long sinceWall) {
        DischargeAgg a = new DischargeAgg();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT start, end, cc_mah - at100_cc_mah, cc_valid, mas - at100_mas, ms - at100_ms,"
                        + " dur_ms - at100_dur_ms, pct + at100_pct, cc_mah FROM segments"
                        + " WHERE end >= ? ORDER BY start, id",
                new String[]{String.valueOf(sinceWall)})) {
            boolean inRun = false;
            long lastEnd = Long.MIN_VALUE;
            while (c.moveToNext()) {
                long start = c.getLong(0);
                double cc = c.getDouble(2);
                int ccValid = c.getInt(3);
                boolean hasCc = ccValid == 1 || (ccValid == -1 && c.getDouble(8) >= 0);
                double mas = c.getDouble(4);
                long ms = c.getLong(5);
                long dur = c.getLong(6);
                double pct = c.getDouble(7);
                double mah = Double.NaN;
                if (pct <= 0 && dur > 0) {
                    mah = !useGauge ? Calc.coveredMah(mas, ms, dur) : hasCc ? cc : Double.NaN;
                }
                if (Double.isNaN(mah)) {
                    inRun = false;
                } else {
                    // A charge or a restart between two segments leaves a gap: the next one starts a new run.
                    if (!inRun || Math.abs(start - lastEnd) > 60_000) {
                        a.runs++;
                    }
                    inRun = true;
                    a.measuredMah += mah;
                    a.measuredPct += -pct;
                    a.hours += dur / 3_600_000.0;
                }
                lastEnd = c.getLong(1);
            }
        }
        return a;
    }

    // ---------------------------------------------------------------- discharges

    synchronized void insertDischarge(long start, long end, long durMs, double dropPct) {
        if (durMs < 60_000 && dropPct <= 0) {
            return;
        }
        ContentValues v = new ContentValues();
        v.put("start", start);
        v.put("end", end);
        v.put("dur_ms", Math.max(0, durMs));
        v.put("drop_pct", Math.max(0, dropPct));
        getWritableDatabase().insert("discharges", null, v);
        REVISION.incrementAndGet();
    }

    /**
     * Segments recorded since the last charge or discharge session ended: an unplugged stretch that has no
     * discharge row yet. Returns {start, end, % dropped} or null when there are none.
     */
    synchronized long[] trailingStretch() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT MIN(start), MAX(end), COALESCE(SUM(pct), 0) FROM segments WHERE start >= MAX("
                        + "COALESCE((SELECT MAX(end) FROM charges), 0), COALESCE((SELECT MAX(end) FROM discharges), 0))",
                null)) {
            if (!c.moveToFirst() || c.isNull(0)) {
                return null;
            }
            return new long[]{c.getLong(0), c.getLong(1), Math.max(0, Math.round(-c.getDouble(2)))};
        }
    }

    // ---------------------------------------------------------------- charges

    synchronized double chargingTempAvg(long chargeStart, int endLevel) {
        return computeChargeTemp(getReadableDatabase(), chargeStart, endLevel);
    }

    synchronized void insertCharge(Charge ch) {
        ContentValues v = new ContentValues();
        v.put("start", ch.start);
        v.put("end", ch.end);
        v.put("start_level", ch.startLevel);
        v.put("end_level", ch.endLevel);
        v.put("mah", ch.mah);
        v.put("dur_ms", ch.durMs);
        v.put("full_ms", ch.fullMs);
        v.put("t80_ms", ch.t80to100Ms);
        v.put("avg_ma", ch.avgMa);
        v.put("peak_ma", ch.peakMa);
        v.put("avg_w", ch.avgW);
        v.put("peak_w", ch.peakW);
        v.put("plug", ch.plug);
        v.put("capacity", ch.capacity);
        v.put("full_detected", ch.fullDetected ? 1 : 0);
        v.put("edge_from", ch.edgeFrom);
        v.put("edge_to", ch.edgeTo);
        v.put("edge_mah", ch.edgeMah);
        v.put("active_ms", ch.activeMs);
        v.put("covered_ms", ch.coveredMs);
        v.put("edge_active_ms", ch.edgeActiveMs);
        v.put("edge_covered_ms", ch.edgeCoveredMs);
        v.put("terminated", ch.terminated ? 1 : 0);
        v.put("gap", ch.gap ? 1 : 0);
        if (Double.isNaN(ch.tempC)) {
            v.putNull("temp_c");
        } else {
            v.put("temp_c", ch.tempC);
        }
        v.put("overcharge_mah", ch.overchargeMah);
        v.put("excluded", ch.excluded ? 1 : 0);
        v.put("int_capacity", ch.intCapacity);
        v.put("cc_start_mah", ch.ccStartMah);
        v.put("cc_end_mah", ch.ccEndMah);
        v.put("bypass_ms", ch.bypassMs);
        v.put("display_mah", ch.displayMah);
        v.put("measured_pct", ch.measuredPct);
        v.put("tail_mah", ch.tailMah);
        v.put("complete", ch.complete ? 1 : 0);
        v.put("source", ch.source);
        v.put("counter_mah", ch.counterMah);
        v.put("end_reason", ch.endReason);
        v.put("gap_count", ch.gapCount);
        v.put("full_status", ch.fullStatus ? 1 : 0);
        getWritableDatabase().insert("charges", null, v);
        REVISION.incrementAndGet();
    }

    /** Marks or unmarks a recorded charge as excluded from battery health averages and wear trends. */
    synchronized void setChargeExcluded(long chargeStart, boolean excluded) {
        ContentValues v = new ContentValues();
        v.put("excluded", excluded ? 1 : 0);
        int rows = getWritableDatabase().update("charges", v, "start = ?", new String[]{String.valueOf(chargeStart)});
        if (rows > 0) {
            REVISION.incrementAndGet();
        }
    }

    /** Permanently deletes one charge session and its recorded curve samples. */
    synchronized void deleteCharge(long chargeStart) {
        SQLiteDatabase db = getWritableDatabase();
        String[] arg = {String.valueOf(chargeStart)};
        db.beginTransaction();
        try {
            db.delete("charges", "start = ?", arg);
            db.delete("charge_samples", "charge_start = ?", arg);
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        REVISION.incrementAndGet();
    }

    private static final String CHARGE_COLS = "id, start, end, start_level, end_level, mah, dur_ms, full_ms, t80_ms,"
            + " avg_ma, peak_ma, avg_w, peak_w, plug, full_detected, edge_from, edge_to, edge_mah, active_ms,"
            + " covered_ms, edge_active_ms, edge_covered_ms, temp_c, terminated, gap, overcharge_mah, excluded,"
            + " int_capacity, cc_start_mah, cc_end_mah, bypass_ms, display_mah, measured_pct, tail_mah, complete,"
            + " source, counter_mah, end_reason, gap_count, full_status, remeasured, capacity_before";

    /** Every recorded charge, oldest first, each with its full capacity worked out by {@link Reserve}. */
    synchronized List<Charge> charges() {
        List<Charge> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT " + CHARGE_COLS + " FROM charges ORDER BY end, id", null)) {
            while (c.moveToNext()) {
                out.add(readCharge(c));
            }
        }
        Reserve.applyHistory(out);
        return out;
    }

    private static Charge readCharge(Cursor c) {
        Charge ch = new Charge();
        int i = 0;
        ch.id = c.getLong(i++);
        ch.start = c.getLong(i++);
        ch.end = c.getLong(i++);
        ch.startLevel = c.getInt(i++);
        ch.endLevel = c.getInt(i++);
        ch.mah = c.getDouble(i++);
        ch.durMs = c.getLong(i++);
        ch.fullMs = c.getLong(i++);
        ch.t80to100Ms = c.getLong(i++);
        ch.avgMa = c.getDouble(i++);
        ch.peakMa = c.getDouble(i++);
        ch.avgW = c.getDouble(i++);
        ch.peakW = c.getDouble(i++);
        ch.plug = c.getInt(i++);
        ch.fullDetected = c.getInt(i++) != 0;
        ch.edgeFrom = c.getInt(i++);
        ch.edgeTo = c.getInt(i++);
        ch.edgeMah = c.getDouble(i++);
        ch.activeMs = c.getLong(i++);
        ch.coveredMs = c.getLong(i++);
        ch.edgeActiveMs = c.getLong(i++);
        ch.edgeCoveredMs = c.getLong(i++);
        ch.tempC = c.isNull(i) ? Double.NaN : c.getDouble(i);
        i++;
        ch.terminated = c.getInt(i++) != 0;
        ch.gap = c.getInt(i++) != 0;
        ch.overchargeMah = c.getDouble(i++);
        ch.excluded = c.getInt(i++) != 0;
        ch.intCapacity = c.getDouble(i++);
        ch.ccStartMah = c.getDouble(i++);
        ch.ccEndMah = c.getDouble(i++);
        ch.bypassMs = c.getLong(i++);
        ch.displayMah = c.getDouble(i++);
        ch.measuredPct = c.getInt(i++);
        ch.tailMah = c.getDouble(i++);
        ch.complete = c.getInt(i++) != 0;
        ch.source = c.getInt(i++);
        ch.counterMah = c.getDouble(i++);
        ch.endReason = c.getString(i++);
        ch.gapCount = c.getInt(i++);
        ch.fullStatus = c.getInt(i++) != 0;
        ch.remeasured = c.getInt(i++) != 0;
        ch.capacityBefore = c.getDouble(i);
        return ch;
    }

    /** Hottest single reading while charging since sinceWall (°C), or NaN without one. */
    synchronized double peakChargeTempC(long sinceWall) {
        try (Cursor c = getReadableDatabase().rawQuery("SELECT MAX(s.deci) FROM charges c JOIN charge_samples s"
                        + " ON s.charge_start = c.start WHERE c.end >= ? AND c.temp_c IS NOT NULL"
                        + " AND s.deci IS NOT NULL",
                new String[]{String.valueOf(sinceWall)})) {
            return c.moveToFirst() && !c.isNull(0) ? c.getInt(0) / 10.0 : Double.NaN;
        }
    }

    // ---------------------------------------------------------------- logs

    /**
     * Appends one temperature sample. REVISION is deliberately not bumped: a bump every minute would rebuild
     * cached aggregates for nothing. Kept forever, for the export.
     */
    synchronized void insertTemp(long wall, int deciC) {
        ContentValues v = new ContentValues();
        v.put("ts", wall);
        v.put("deci", deciC);
        getWritableDatabase().insert("temps", null, v);
    }

    /**
     * Today's temperature: {min, time-weighted avg, max} in °C over [fromWall, toWall], counting the reading in
     * force at fromWall; null with no readings.
     */
    synchronized double[] tempStats(long fromWall, long toWall) {
        SQLiteDatabase db = getReadableDatabase();
        List<long[]> rows = new ArrayList<>();
        try (Cursor c = db.rawQuery("SELECT ts, deci FROM temps WHERE ts < ? ORDER BY ts DESC LIMIT 1",
                new String[]{String.valueOf(fromWall)})) {
            if (c.moveToFirst() && fromWall - c.getLong(0) <= TEMP_GAP_MS) {
                rows.add(new long[]{fromWall, c.getInt(1)});
            }
        }
        try (Cursor c = db.rawQuery("SELECT ts, deci FROM temps WHERE ts >= ? AND ts <= ? ORDER BY ts",
                new String[]{String.valueOf(fromWall), String.valueOf(toWall)})) {
            while (c.moveToNext()) {
                rows.add(new long[]{c.getLong(0), c.getInt(1)});
            }
        }
        int n = rows.size();
        long[] ts = new long[n];
        int[] deci = new int[n];
        for (int i = 0; i < n; i++) {
            ts[i] = rows.get(i)[0];
            deci[i] = (int) rows.get(i)[1];
        }
        return Calc.tempStats(ts, deci, n, fromWall, toWall, TEMP_GAP_MS);
    }

    /** One point of a live charge's curve. Like temperatures, it doesn't bump REVISION. */
    synchronized void insertChargeSample(long chargeStart, long wall, int level, double ma, int mv, Integer deciC) {
        ContentValues v = new ContentValues();
        v.put("charge_start", chargeStart);
        v.put("ts", wall);
        v.put("level", level);
        if (Double.isNaN(ma)) {
            v.putNull("ma");
        } else {
            v.put("ma", ma);
        }
        v.put("mv", mv);
        if (deciC == null) {
            v.putNull("deci");
        } else {
            v.put("deci", deciC);
        }
        getWritableDatabase().insert("charge_samples", null, v);
    }

    synchronized void deleteChargeSamples(long chargeStart) {
        getWritableDatabase().delete("charge_samples", "charge_start = ?", new String[]{String.valueOf(chargeStart)});
    }

    /** One event; doesn't bump REVISION. NaN ma/ccMah and a null temperature are stored as NULL. */
    synchronized void insertEvent(long wall, long uptime, String type, int level, int status, int plugged, int health,
                                  int mv, Integer deci, boolean screenOn, double ma, double ccMah, String detail) {
        ContentValues v = new ContentValues();
        v.put("ts", wall);
        v.put("uptime_ms", uptime);
        v.put("type", type);
        v.put("level", level);
        v.put("status", status);
        v.put("plugged", plugged);
        v.put("health", health);
        v.put("mv", mv);
        if (deci != null) {
            v.put("deci", deci);
        } else {
            v.putNull("deci");
        }
        v.put("screen_on", screenOn ? 1 : 0);
        if (Double.isNaN(ma)) {
            v.putNull("ma");
        } else {
            v.put("ma", ma);
        }
        if (ccMah < 0 || Double.isNaN(ccMah)) {
            v.putNull("cc_mah");
        } else {
            v.put("cc_mah", ccMah);
        }
        if (detail != null) {
            v.put("detail", detail);
        }
        getWritableDatabase().insert("events", null, v);
    }

    /**
     * Earliest timestamp of any recorded data, or -1 when there is none. Rows are inserted in the order their
     * stretches began, so each table's first row by id holds its earliest start: a key lookup, where MIN(start)
     * would read every row.
     */
    synchronized long firstDataWall() {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT MIN(t) FROM (SELECT (SELECT start FROM segments ORDER BY id LIMIT 1) AS t"
                        + " UNION ALL SELECT (SELECT start FROM charges ORDER BY id LIMIT 1)"
                        + " UNION ALL SELECT (SELECT start FROM discharges ORDER BY id LIMIT 1))",
                null)) {
            return c.moveToFirst() && !c.isNull(0) ? c.getLong(0) : -1;
        }
    }

    /** A read-only query for the export, streamed by the caller (who closes the cursor). Safe under WAL. */
    Cursor exportQuery(String sql) {
        return getReadableDatabase().rawQuery(sql, null);
    }

    // ---------------------------------------------------------------- detailed history queries

    static final class EventPoint {
        long ts;
        int level;
        int plugged;
        boolean screenOn;
        double ma = Double.NaN;
    }

    static final class ChargeSample {
        long ts;
        int level;
        double ma = Double.NaN;
        int mv;
        double tempC = Double.NaN;
    }

    static final class TempSample {
        long ts;
        double tempC;
    }

    synchronized List<EventPoint> recentEvents(long sinceWall) {
        List<EventPoint> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, level, plugged, screen_on, ma FROM events WHERE ts >= ? ORDER BY ts, id",
                new String[]{String.valueOf(sinceWall)})) {
            while (c.moveToNext()) {
                EventPoint p = new EventPoint();
                p.ts = c.getLong(0);
                p.level = c.getInt(1);
                p.plugged = c.getInt(2);
                p.screenOn = c.getInt(3) != 0;
                p.ma = c.isNull(4) ? Double.NaN : c.getDouble(4);
                out.add(p);
            }
        }
        return out;
    }

    /** Most recent event strictly before {@code beforeWall}, so 7-day state attribution knows the state at boundary. */
    synchronized EventPoint lastEventBefore(long beforeWall) {
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, level, plugged, screen_on, ma FROM events WHERE ts < ? ORDER BY ts DESC, id DESC LIMIT 1",
                new String[]{String.valueOf(beforeWall)})) {
            if (c.moveToFirst()) {
                EventPoint p = new EventPoint();
                p.ts = c.getLong(0);
                p.level = c.getInt(1);
                p.plugged = c.getInt(2);
                p.screenOn = c.getInt(3) != 0;
                p.ma = c.isNull(4) ? Double.NaN : c.getDouble(4);
                return p;
            }
        }
        return null;
    }

    synchronized List<Segment> segmentsSince(long sinceWall) {
        List<Segment> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT screen_on, start, end, dur_ms, ms, mas, pct, at100_dur_ms, at100_pct FROM segments"
                        + " WHERE end >= ? ORDER BY end, id",
                new String[]{String.valueOf(sinceWall)})) {
            while (c.moveToNext()) {
                Segment s = new Segment();
                s.screenOn = c.getInt(0) != 0;
                s.start = c.getLong(1);
                s.end = c.getLong(2);
                s.durMs = c.getLong(3);
                s.ms = c.getLong(4);
                s.mas = c.getDouble(5);
                s.pct = c.getDouble(6);
                s.at100DurMs = c.getLong(7);
                s.at100Pct = c.getDouble(8);
                out.add(s);
            }
        }
        return out;
    }

    synchronized List<ChargeSample> chargeSamples(long chargeStart) {
        List<ChargeSample> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, level, ma, mv, deci FROM charge_samples WHERE charge_start = ? ORDER BY ts",
                new String[]{String.valueOf(chargeStart)})) {
            while (c.moveToNext()) {
                ChargeSample s = new ChargeSample();
                s.ts = c.getLong(0);
                s.level = c.getInt(1);
                s.ma = c.isNull(2) ? Double.NaN : c.getDouble(2);
                s.mv = c.getInt(3);
                s.tempC = c.isNull(4) ? Double.NaN : c.getInt(4) / 10.0;
                out.add(s);
            }
        }
        return out;
    }

    /**
     * Builds a learned 20 × 5%-SoC charge duration & average-current profile from the last 8 clean (non-gapped)
     * sessions on the given plug type. Each bucket requires at least 3 clean observations and uses their median.
     */
    synchronized ChargeEtaProfile chargeEtaProfile(int plug) {
        ChargeEtaProfile profile = new ChargeEtaProfile();
        if (plug == 0) {
            return profile;
        }
        List<Long> starts = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT start FROM charges WHERE plug = ? AND gap = 0 AND excluded = 0 AND bypass_ms = 0"
                        + " AND (end_level - start_level) >= 15 ORDER BY end DESC LIMIT 8",
                new String[]{String.valueOf(plug)})) {
            while (c.moveToNext()) {
                starts.add(c.getLong(0));
            }
        }
        if (starts.size() < 3) {
            return profile;
        }
        List<List<Double>> durObs = new ArrayList<>(Calc.CHARGE_ETA_BUCKETS);
        List<List<Double>> maObs = new ArrayList<>(Calc.CHARGE_ETA_BUCKETS);
        for (int b = 0; b < Calc.CHARGE_ETA_BUCKETS; b++) {
            durObs.add(new ArrayList<Double>());
            maObs.add(new ArrayList<Double>());
        }
        SQLiteDatabase rdb = getReadableDatabase();
        for (long chargeStart : starts) {
            long[] boundaryTs = new long[Calc.CHARGE_ETA_BUCKETS + 1];
            double[] maWeighted = new double[Calc.CHARGE_ETA_BUCKETS];
            long[] maDurMs = new long[Calc.CHARGE_ETA_BUCKETS];
            boolean[] bucketPaused = new boolean[Calc.CHARGE_ETA_BUCKETS];
            long prevTs = -1;
            int prevLvl = -1;
            double prevMa = Double.NaN;
            try (Cursor c = rdb.rawQuery(
                    "SELECT ts, level, ma FROM charge_samples WHERE charge_start = ? ORDER BY ts",
                    new String[]{String.valueOf(chargeStart)})) {
                while (c.moveToNext()) {
                    long ts = c.getLong(0);
                    int lvl = c.getInt(1);
                    double ma = c.isNull(2) ? Double.NaN : c.getDouble(2);
                    if (lvl < 0 || lvl > 100) {
                        continue;
                    }
                    if (prevTs > 0 && prevLvl >= 0 && prevLvl < 100) {
                        long dt = ts - prevTs;
                        int prevB = Math.min(Calc.CHARGE_ETA_BUCKETS - 1, prevLvl / 5);
                        if (dt > CHARGE_TEMP_HOLD_MS) {
                            bucketPaused[prevB] = true;
                        } else if (dt > 0 && !Double.isNaN(prevMa) && prevMa > 50) {
                            double avgIntervalMa = !Double.isNaN(ma) && ma > 50 ? (prevMa + ma) / 2.0 : prevMa;
                            maWeighted[prevB] += avgIntervalMa * dt;
                            maDurMs[prevB] += dt;
                        }
                    }
                    if (lvl % 5 == 0) {
                        int idx = lvl / 5;
                        if (boundaryTs[idx] == 0) {
                            boundaryTs[idx] = ts;
                        }
                    }
                    prevTs = ts;
                    prevLvl = lvl;
                    prevMa = ma;
                }
            }
            for (int b = 0; b < Calc.CHARGE_ETA_BUCKETS; b++) {
                if (bucketPaused[b] || boundaryTs[b] <= 0 || boundaryTs[b + 1] <= boundaryTs[b]) {
                    continue;
                }
                long dt = boundaryTs[b + 1] - boundaryTs[b];
                if (dt >= 15_000L && dt <= 2 * 3_600_000L) {
                    durObs.get(b).add((double) dt);
                    if (maDurMs[b] > 0) {
                        maObs.get(b).add(maWeighted[b] / maDurMs[b]);
                    }
                }
            }
        }
        for (int b = 0; b < Calc.CHARGE_ETA_BUCKETS; b++) {
            List<Double> dList = durObs.get(b);
            if (dList.size() >= 3) {
                profile.bucketMs[b] = Math.round(Calc.median(toArray(dList)));
                List<Double> mList = maObs.get(b);
                if (mList.size() >= 2) {
                    profile.bucketMa[b] = Calc.median(toArray(mList));
                }
            }
        }
        return profile;
    }

    private static double[] toArray(List<Double> list) {
        double[] a = new double[list.size()];
        for (int i = 0; i < a.length; i++) {
            a[i] = list.get(i);
        }
        return a;
    }

    synchronized List<TempSample> tempSamples(long sinceWall) {
        List<TempSample> out = new ArrayList<>();
        try (Cursor c = getReadableDatabase().rawQuery(
                "SELECT ts, deci FROM temps WHERE ts >= ? ORDER BY ts",
                new String[]{String.valueOf(sinceWall)})) {
            while (c.moveToNext()) {
                TempSample s = new TempSample();
                s.ts = c.getLong(0);
                s.tempC = c.getInt(1) / 10.0;
                out.add(s);
            }
        }
        return out;
    }

    /** Row count and time span of one SQLite table, for export coverage metadata. */
    static final class TableCoverage {
        final String name;
        final long rows;
        final long firstTs;
        final long lastTs;

        TableCoverage(String name, long rows, long firstTs, long lastTs) {
            this.name = name;
            this.rows = rows;
            this.firstTs = firstTs;
            this.lastTs = lastTs;
        }
    }

    synchronized List<TableCoverage> tableCoverage() {
        String[][] specs = {
                {"events", "ts", "ts"},
                {"segments", "start", "end"},
                {"charges", "start", "end"},
                {"charge_samples", "ts", "ts"},
                {"discharges", "start", "end"},
                {"temps", "ts", "ts"}
        };
        SQLiteDatabase rdb = getReadableDatabase();
        List<TableCoverage> out = new ArrayList<>(specs.length);
        for (String[] sp : specs) {
            long rows = 0;
            long first = -1;
            long last = -1;
            try (Cursor c = rdb.rawQuery(
                    "SELECT COUNT(*), MIN(" + sp[1] + "), MAX(" + sp[2] + ") FROM " + sp[0], null)) {
                if (c.moveToFirst()) {
                    rows = c.getLong(0);
                    first = c.isNull(1) ? -1 : c.getLong(1);
                    last = c.isNull(2) ? -1 : c.getLong(2);
                }
            }
            out.add(new TableCoverage(sp[0], rows, first, last));
        }
        return out;
    }

    synchronized void eraseAll() {
        SQLiteDatabase db = getWritableDatabase();
        db.beginTransaction();
        try {
            for (String t : new String[]{"segments", "charges", "discharges", "temps", "charge_samples", "events"}) {
                db.delete(t, null, null);
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        REVISION.incrementAndGet();
    }
}
