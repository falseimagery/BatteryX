package com.batteryx;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.BatteryManager;
import android.os.Build;
import android.os.SystemClock;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/**
 * Live battery tracking: a gap-guarded current integrator feeding per-screen-state segments, level steps
 * credited to the screen state active when they land, and charges measured between level steps up to the moment
 * the current really stops.
 *
 * <p>While unplugged, time is split into segments (one per screen state) that are written to the database.
 * Each unplugged stretch, from unplugging to plugging back in, is also recorded as one discharge session.
 * Charges are measured by {@link ChargeMeter}. Every state change is written to the event log for the export.
 *
 * <p>Fields are package-private for {@link Stats}, which copies them while holding this lock.
 */
final class Engine {
    private static final String LIVE_PREFS = "batteryx_live";
    private static final String PREF_LIVE = "live_state";
    private static final String PREF_GAUGE_TRACKER = "gauge_tracker_v1";
    private static final String PREF_GAUGE_TRUST = "gauge_trusted";
    private static final String PREF_DUAL_CELL = "dual_cell";
    private static final String PREF_PAIRED_CELL_SCALE = "paired_cell_scale";
    private static final String PREF_FIRST_PHONE_CYCLES = "first_phone_cycles";
    private static final String PREF_FIRST_PHONE_CYCLES_WALL = "first_phone_cycles_wall";
    /** BatteryManager.BATTERY_PROPERTY_STATE_OF_HEALTH (API 34). */
    private static final int PROP_STATE_OF_HEALTH = 10;
    /** Smoothed current band below 95% treated as bypass / charge-limit hold after BYPASS_HOLD_MS. */
    private static final double BYPASS_IDLE_MA = 50.0;
    private static final long BYPASS_HOLD_MS = 2 * 60_000L;
    /** Consecutive readings >= 6 V required to latch dualCell, and consecutive 1S readings to self-heal it. */
    private static final int DUAL_CELL_CONFIRM_READS = 3;
    private static final int DUAL_CELL_HEAL_READS = 10;
    /** Deep sleep above this between unplugged ticks prevents integrating wake-spike current across sleep. */
    private static final long DEEP_SLEEP_SKIP_MS = 1500L;
    /** Time constant for smoothed charging current emaMa (ms), independent of tick interval. */
    private static final double EMA_TAU_MS = 7000.0;
    private static final long TEMP_INTERVAL_MS = 60_000L;
    /** A jump of 1 °C is logged at once so heat spikes keep their shape. */
    private static final int TEMP_JUMP_DECI = 10;
    private static final long CURVE_INTERVAL_MS = 30_000L;
    /** After charging terminated the curve is flat, so one point every 5 minutes is enough. */
    private static final long CURVE_FULL_INTERVAL_MS = 5 * 60_000L;
    /** A drain sample goes to the event log this often while unplugged. */
    private static final long SAMPLE_INTERVAL_MS = 60_000L;
    /** A restart gap longer than this always flags the charge as gapped (5 min). */
    private static final long CHARGE_GAP_MS = 5 * 60_000L;
    /** An unfilled restart gap longer than this also flags the charge as gapped (1 min). */
    private static final long CHARGE_UNFILLED_GAP_MS = 60_000L;
    /** Poll the sticky BATTERY_CHANGED intent if broadcasts stay silent this long in CPU uptime. */
    private static final long STICKY_POLL_IDLE_MS = 60_000L;
    private static final long STICKY_POLL_CHARGE_MS = 15_000L;
    /**
     * "Not reached yet" for a charge's 80% and 100% moments. Not -1: elapsed realtime restarts at boot, so a
     * moment restored from before a reboot is legitimately negative.
     */
    private static final long NOT_REACHED = Long.MIN_VALUE;

    private static Engine instance;

    static synchronized Engine get(Context context) {
        if (instance == null) {
            instance = new Engine(context.getApplicationContext());
        }
        return instance;
    }

    final Context app;
    final Settings settings;
    final Db db;
    private final SharedPreferences live;
    private final BatteryManager batteryManager;
    private final CurrentReader currentReader;
    private final SensorNormalizer.TempScale tempScale;
    final GaugeTracker gaugeTracker = new GaugeTracker();
    final int detectedDesignMah;

    // Battery now
    boolean haveBattery;
    private boolean restored;
    int level = -1;
    int status;
    int plugged;
    int healthStatus;
    int voltageMv;
    int tempDeciC;
    boolean tempReported;
    /** Lifetime charge cycles the phone itself reports (Android 14+), or -1. */
    int phoneCycles = -1;
    int firstPhoneCycles = -1;
    long firstPhoneCyclesWall = -1;
    /** Android 14+ BATTERY_PROPERTY_STATE_OF_HEALTH (1..99), or -1 when absent or stubbed at 100. */
    int nativeSohPct = -1;
    /** True when EXTRA_TECHNOLOGY identifies a Silicon-Carbon anode battery. */
    volatile boolean siliconCarbon;
    /** True if the battery pack has consistently reported ≥ 6,000 mV (2S dual-cell architecture). */
    volatile boolean dualCell;
    private int highVoltReads;
    private int lowVoltReads;
    /** 0 = undecided, 1 = CHARGE_COUNTER matches CURRENT_NOW, 2 = CHARGE_COUNTER is ~2× CURRENT_NOW. */
    int pairedCellScale;
    private int pairedScale2Confirmations;
    /** Latest current-vs-design cell scale (1 or 2) inferred by Stats.health(), used for ChargeMeter designEff. */
    volatile int inferredCellScale = 1;
    long currentUa;
    /** The last current reading came from a working sensor with a known unit. */
    boolean currentValid;
    volatile boolean screenOn;

    // Open discharge segment (only while unplugged)
    boolean segOpen;
    boolean segScreenOn;
    long segStartWall;
    long segStartElapsed;
    long segStartUptime;
    private long lastDisTickElapsed = -1;
    private long lastDisTickUptime = -1;
    long segMs;
    double segMas;
    /** Current-integrated mA·s accumulated while screen-on since the last displayed battery % step. */
    double segMasSinceLevel;
    double segPct;
    double segCcStartMah = -1;
    /**
     * The display has shown 100% since this segment opened. After a full charge it stays there while the charge taken
     * after 100% drains, so nothing up to and including the step down to 99% belongs to any displayed %.
     */
    boolean segAt100;
    /** That part of the segment, fixed at the step down: wall and measured time, mA·s, % of the step, counter mAh. */
    long segAt100DurMs;
    long segAt100Ms;
    double segAt100Mas;
    double segAt100Pct;
    double segAt100CcMah;
    private int segLastLevel;
    private long lastClosedSegEndWall = -1;
    private final PowerAccumulator dischargeAcc = new PowerAccumulator();

    // Drain sample for the event log
    private long sampleStartElapsed = -1;
    private long sampleMs;
    private double sampleMas;

    // Open discharge session: one unplugged stretch, unplug to plug-in
    boolean disOpen;
    long disStartWall;
    long disStartElapsed;
    int disStartLevel;
    /** Measured in this stretch while the display showed 100%, plus closed wall screen-on/off ms at 100%. */
    long disAt100Ms;
    double disAt100Mas;
    long disAt100OnDurMs;
    long disAt100OffDurMs;

    // Live charge session (only while plugged)
    boolean chargeActive;
    long chStartWall;
    long chStartElapsed;
    int chStartLevel;
    int chLastLevel;
    int chPeakLevel;
    boolean chLevelDropped;
    /** Current, time accounts and level edges behind the capacity estimate. */
    final ChargeMeter meter = new ChargeMeter();
    double chMws;
    double chPeakMa;
    double chPeakMw;
    /** Battery temperature (°C) when this charge session began, or NaN if unreported. */
    double chStartTempC = Double.NaN;
    /** Elapsed realtime when this charge reached 80% and 100%, or NOT_REACHED. */
    long ch80Elapsed = NOT_REACHED;
    long ch100Elapsed = NOT_REACHED;
    /** Integrated mA·s at the moment 100% was first reached (-1 until 100% is seen). */
    double ch100Mas = -1;
    /** CPU uptime of the most recent ACTION_BATTERY_CHANGED delivery, for stalled-broadcast recovery. */
    private long lastBatteryUptimeMs = -1;
    boolean chGap;
    private int chPlug;
    double emaMa = Double.NaN;
    private long emaLastElapsed = NOT_REACHED;
    /** Charging ended at 100% (see {@link ChargeMeter#trackEnd}): nothing after this belongs to the charge. */
    boolean chFullSeen;
    /** Implicit bypass / charge-limit hold detected below 95% (|emaMa| < 50 mA for 2 min with flat level). */
    boolean chBypassHeld;
    private long chIdleSinceElapsed = NOT_REACHED;
    /** Anchors for comparing CHARGE_COUNTER rise against integrated CURRENT_NOW to detect 2× cell-space offset. */
    private int chPairLevelAnchor = -1;
    private double chPairCcAnchor = -1;
    private double chPairMasAnchor = -1;
    private int chPairGapAnchor;

    // Temperature log
    private long lastTempWall;
    private int lastTempDeci = Integer.MIN_VALUE;

    // Charge curve log
    private long lastCurveElapsed = -1;
    private int lastCurveLevel = -1;

    /** The sensor calibration last written to the event log, as {@link #calibrationKey}; -1 before the first. */
    private int lastCalibrationKey = -1;
    private String restoreNote = "";

    /** -1 not judged yet, 0 the charge counter isn't a real measurement, 1 it is. */
    private int gaugeTrust;
    /** Cached cross-session verdict on whether CHARGE_COUNTER is level-computed (refreshed on DB revision). */
    private int socDerivedRev = -1;
    private boolean cachedCcSocDerived;

    private Engine(Context context) {
        app = context.getApplicationContext();
        settings = new Settings(app);
        live = app.getSharedPreferences(LIVE_PREFS, Context.MODE_PRIVATE);
        gaugeTrust = settings.prefs().getInt(PREF_GAUGE_TRUST, -1);
        dualCell = settings.prefs().getBoolean(PREF_DUAL_CELL, false);
        pairedCellScale = settings.prefs().getInt(PREF_PAIRED_CELL_SCALE, 0);
        firstPhoneCycles = settings.prefs().getInt(PREF_FIRST_PHONE_CYCLES, -1);
        firstPhoneCyclesWall = settings.prefs().getLong(PREF_FIRST_PHONE_CYCLES_WALL, -1);
        gaugeTracker.fromJson(live.getString(PREF_GAUGE_TRACKER, null));
        detectedDesignMah = DesignCapacity.detect(context);
        int initDesign = designMah();
        boolean initHalf = pairedCellScale == 2 || (dualCell && settings.designOverride() <= 0 && initDesign >= 3500);
        inferredCellScale = initHalf ? 2 : 1;
        db = new Db(app, initDesign, initHalf);
        batteryManager = (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
        currentReader = new CurrentReader(new CurrentReader.Source() {
            @Override
            public int currentNow() {
                return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            }

            @Override
            public int currentAverage() {
                return batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
            }
        }, settings.prefs());
        tempScale = new SensorNormalizer.TempScale(settings.prefs());
        nativeSohPct = readNativeSoh();
        screenOn = new ScreenState(context).isOn();
        Intent sticky = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if (sticky != null) {
            onBatteryChanged(sticky, SystemClock.elapsedRealtime());
        }
    }

    // ---------------------------------------------------------------- events

    synchronized void onBatteryChanged(Intent intent, long now) {
        lastBatteryUptimeMs = SystemClock.uptimeMillis();
        int rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (rawLevel < 0 || scale <= 0) {
            return;
        }
        int newLevel = Math.min(100, Math.max(0, Math.round(rawLevel * 100f / scale)));
        int newPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int newStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        int newHealth = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN);
        voltageMv = SensorNormalizer.extractVoltageMv(intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
                intent.getExtras());
        if (voltageMv >= Calc.DUAL_CELL_MV) {
            lowVoltReads = 0;
            if (!dualCell && ++highVoltReads >= DUAL_CELL_CONFIRM_READS) {
                dualCell = true;
                settings.prefs().edit().putBoolean(PREF_DUAL_CELL, true).apply();
            }
        } else if (voltageMv >= 3000 && voltageMv <= 4600) {
            highVoltReads = 0;
            if (dualCell && ++lowVoltReads >= DUAL_CELL_HEAL_READS) {
                dualCell = false;
                settings.prefs().edit().putBoolean(PREF_DUAL_CELL, false).apply();
            }
        }
        String tech = intent.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
        if (tech != null && !tech.isEmpty()) {
            siliconCarbon = SensorNormalizer.isSiliconCarbon(tech);
        }
        tempReported = intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE);
        phoneCycles = intent.getIntExtra("android.os.extra.CYCLE_COUNT", -1); // BatteryManager.EXTRA_CYCLE_COUNT, API 34
        if (phoneCycles > 0 && firstPhoneCycles < 0) {
            firstPhoneCycles = phoneCycles;
            firstPhoneCyclesWall = System.currentTimeMillis();
            settings.prefs().edit()
                    .putInt(PREF_FIRST_PHONE_CYCLES, firstPhoneCycles)
                    .putLong(PREF_FIRST_PHONE_CYCLES_WALL, firstPhoneCyclesWall)
                    .apply();
        }
        int rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        tempDeciC = tempReported ? tempScale.normalize(rawTemp, System.currentTimeMillis()) : 0;
        nativeSohPct = readNativeSoh();
        // Battery broadcasts also arrive while the timer sleeps, so the temperature log keeps its shape overnight.
        logTemp();

        int oldLevel = level;
        int oldStatus = status;
        int oldHealth = healthStatus;
        boolean wasPlugged = plugged != 0;
        boolean nowPlugged = newPlugged != 0;
        level = newLevel;
        plugged = newPlugged;
        status = newStatus;
        healthStatus = newHealth;
        haveBattery = true;

        double ccNow = chargeCounterMah();
        gaugeTracker.record(level, ccNow, now);
        evaluateGaugeTrust(ccNow);

        if (!restored) {
            restored = true;
            restore(now);
            logEvent("state", restoreNote);
            persist(); // the snapshot restore just flushed must not be flushed again after another restart
            return;
        }

        if (wasPlugged != nowPlugged) {
            logEvent(nowPlugged ? "plug" : "unplug", "source=" + plugName(nowPlugged ? newPlugged : chPlug));
        } else if (newLevel != oldLevel) {
            logEvent("level", "from=" + oldLevel);
        }
        if (newStatus != oldStatus) {
            logEvent("status", "from=" + statusName(oldStatus) + ";to=" + statusName(newStatus));
        }
        if (newHealth != oldHealth) {
            logEvent("health", "from=" + healthName(oldHealth) + ";to=" + healthName(newHealth));
        }

        if (wasPlugged && !nowPlugged) {
            creditCharge(now, ccNow);
            if (newLevel > chLastLevel) {
                trackChargeLevel(now); // the last step up arrived together with the unplugging
            }
            finishCharge(now);
            startDischarge(now);
            openSegment(now, true);
            persist();
        } else if (!wasPlugged && nowPlugged) {
            if (segOpen && newLevel != segLastLevel) {
                stepSegment(newLevel, now, ccNow);
            }
            creditSegment(now);
            closeSegment(now);
            finishDischarge(now);
            startCharge(now);
            persist();
        } else if (nowPlugged) {
            if (!chargeActive) {
                startCharge(now);
            }
            boolean resumedCharging = newStatus == BatteryManager.BATTERY_STATUS_CHARGING
                    && (oldStatus == BatteryManager.BATTERY_STATUS_NOT_CHARGING
                    || oldStatus == BatteryManager.BATTERY_STATUS_DISCHARGING);
            // A step up proves the battery is gaining again. After a net drain or bypass dip the phone may be asleep
            // without a tick to notice it, so clear both emaMa and chBypassHeld immediately.
            if (newLevel > oldLevel) {
                chBypassHeld = false;
                chIdleSinceElapsed = NOT_REACHED;
            }
            if (resumedCharging || (newLevel > oldLevel && emaMa < 0)) {
                emaMa = Double.NaN;
                emaLastElapsed = NOT_REACHED;
            }
            if (newLevel != oldLevel || newStatus != oldStatus) {
                creditCharge(now, ccNow); // so a level step sits at its exact place in the charge
            }
            trackChargeLevel(now);
        } else {
            if (!disOpen) {
                startDischarge(now);
            }
            if (!segOpen) {
                openSegment(now, true);
            } else if (newLevel != segLastLevel) {
                // Each level step is credited to the screen state active when it lands.
                stepSegment(newLevel, now, ccNow);
            }
        }
    }

    /**
     * True when ACTION_BATTERY_CHANGED broadcasts have gone silent long enough in CPU uptime that the service
     * should check the sticky broadcast (guards against aggressive OEM ROMs stalling live broadcast delivery).
     */
    synchronized boolean needsStickyPoll(long nowUptime) {
        if (!haveBattery || lastBatteryUptimeMs < 0) {
            return false;
        }
        long limit = measuringCharge() ? STICKY_POLL_CHARGE_MS : STICKY_POLL_IDLE_MS;
        return nowUptime - lastBatteryUptimeMs >= limit;
    }

    /** Feeds a polled sticky ACTION_BATTERY_CHANGED intent into the engine only if any battery field changed. */
    synchronized void onStickyPoll(Intent intent, long nowElapsed, long nowUptime) {
        lastBatteryUptimeMs = nowUptime;
        if (intent == null) {
            return;
        }
        int rawLevel = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (rawLevel < 0 || scale <= 0) {
            return;
        }
        int newLevel = Math.min(100, Math.max(0, Math.round(rawLevel * 100f / scale)));
        int newPlugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        int newStatus = intent.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
        int newHealth = intent.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN);
        int newVolt = SensorNormalizer.extractVoltageMv(intent.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
                intent.getExtras());
        boolean newTempReported = intent.hasExtra(BatteryManager.EXTRA_TEMPERATURE);
        int newRawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0);
        int newTempDeci = newTempReported ? (tempScale.isWhole() ? newRawTemp * 10 : newRawTemp) : 0;
        if (newLevel != level || newPlugged != plugged || newStatus != status || newHealth != healthStatus
                || newVolt != voltageMv || newTempReported != tempReported
                || (newTempReported && newTempDeci != tempDeciC)) {
            onBatteryChanged(intent, nowElapsed);
        }
    }

    synchronized void onScreenState(boolean nowOn, long now) {
        if (nowOn == screenOn) {
            return;
        }
        if (segOpen) {
            // Query the live fuel-gauge capacity synchronously before closing the outgoing segment so any
            // level drop delayed during deep sleep is credited to screen-off rather than the new screen-on segment.
            syncLiveLevelForSegment(now);
            creditSegment(now);
            closeSegment(now);
            screenOn = nowOn;
            openSegment(now, true);
            persist(); // the closed segment is in the database now; the snapshot must not hold it any more
        } else {
            screenOn = nowOn;
        }
        logEvent(nowOn ? "screen_on" : "screen_off", null);
    }

    /**
     * Syncs the open discharge segment's level before a screen-state split. Prefers the sticky broadcast level
     * (falling back to BATTERY_PROPERTY_CAPACITY), only accepts downward drops to prevent OEM 1%-skew from
     * generating bogus +1% segments, and logs a "level" event when advancing.
     */
    private void syncLiveLevelForSegment(long now) {
        if (!segOpen || plugged != 0) {
            return;
        }
        int cap = -1;
        try {
            Intent sticky = app.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                int raw = sticky.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                int scale = sticky.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
                if (raw >= 0 && scale > 0) {
                    cap = Math.min(100, Math.max(0, Math.round(raw * 100f / scale)));
                }
            }
        } catch (RuntimeException ignored) {
            // Fall back to BatteryManager property.
        }
        if (cap < 0 && batteryManager != null) {
            try {
                int prop = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if ((prop > 0 || (prop == 0 && segLastLevel <= 2)) && prop <= 100) {
                    cap = prop;
                }
            } catch (RuntimeException ignored) {
                // Fall back to the last broadcast level.
            }
        }
        if (cap >= 0 && cap < segLastLevel) {
            int oldLevel = level;
            stepSegment(cap, now, chargeCounterMah());
            level = cap;
            if (oldLevel != cap) {
                logEvent("level", "from=" + oldLevel);
            }
        }
    }

    /** The displayed level moved while a segment is open. */
    private void stepSegment(int newLevel, long now, double ccNow) {
        if (segAt100 && newLevel < 100) {
            creditSegment(now); // everything up to this moment drained while 100% was shown
            int drop = 100 - newLevel;
            if (drop == 1) {
                markAt100(now, ccNow, 1.0);
                segAt100Pct = 1.0;
            } else {
                // Multi-percent jump across deep sleep (e.g. 100->95 overnight): only attribute the 100->99 share
                // so real overnight standby below 99% is not erased as "at 100%".
                markAt100(now, ccNow, 1.0 / drop);
                segAt100Pct = 1.0;
            }
            segAt100 = false;
        }
        segPct += newLevel - segLastLevel;
        segLastLevel = newLevel;
        segMasSinceLevel = 0;
    }

    /** Books the share (0..1) of the open segment so far that passed while the display showed 100%. */
    private void markAt100(long now, double ccNow, double share) {
        double s = Math.max(0.0, Math.min(1.0, share));
        segAt100DurMs = Math.round(Math.max(0L, now - segStartElapsed) * s);
        segAt100Ms = Math.round(segMs * s);
        segAt100Mas = segMas * s;
        segAt100CcMah = segCcStartMah >= 0 && ccNow >= 0 ? (segCcStartMah - ccNow) * s : 0;
    }

    synchronized void tick(long now) {
        if (!haveBattery) {
            return;
        }
        logTemp();
        boolean isPlugged = plugged != 0;
        // Guard charging unit and sign votes against gaming on a weak USB charger or sitting in a charge-limit hold:
        // only trust plugged votes when not net-draining, not in bypass, and either screen is off (with level gain
        // or within the first 2 min of plugging in) or screen is on with confirmed positive level gain and current.
        boolean chargeSafe = !chLevelDropped && !chBypassHeld
                && (!screenOn
                ? (level > chStartLevel || (chargeActive && now - chStartElapsed < 120_000L))
                : (level > chStartLevel && !Double.isNaN(emaMa) && emaMa > 200.0));
        long ua = currentReader.read(isPlugged, screenOn, level, status, chargeSafe);
        currentUa = ua;
        currentValid = currentReader.lastValid();
        noteCalibration();
        if (isPlugged) {
            if (chargeActive) {
                boolean usable = currentValid && currentReader.signKnown();
                double ma = usable ? ua / 1000.0 : Double.NaN;
                if (usable) {
                    // Refresh emaMa before measuringCharge() so recovery from a net-drain stall or >60 s sleep
                    // gap clears chargeStalled() and re-acquires the charging wake lock immediately.
                    long dtEma = emaLastElapsed != NOT_REACHED ? now - emaLastElapsed : -1;
                    if (Double.isNaN(emaMa) || dtEma <= 0 || dtEma > PowerAccumulator.MAX_GAP_MS) {
                        emaMa = ma;
                    } else {
                        double alpha = 1.0 - Math.exp(-dtEma / EMA_TAU_MS);
                        emaMa = emaMa + alpha * (ma - emaMa);
                    }
                    emaLastElapsed = now;
                }
                // Detect implicit bypass / charge-limit hold when the OS reports CHARGING or FULL below 95%
                // while holding battery current near zero.
                boolean bypassStatus = status == BatteryManager.BATTERY_STATUS_CHARGING
                        || status == BatteryManager.BATTERY_STATUS_FULL;
                if (usable && level < 95 && bypassStatus) {
                    if (Math.abs(emaMa) < BYPASS_IDLE_MA && Math.abs(ma) < 80.0) {
                        if (chIdleSinceElapsed == NOT_REACHED) {
                            chIdleSinceElapsed = now;
                        } else if (now - chIdleSinceElapsed >= BYPASS_HOLD_MS) {
                            chBypassHeld = true;
                        }
                    } else if (emaMa >= 100.0 || ma >= 120.0) {
                        chIdleSinceElapsed = NOT_REACHED;
                        chBypassHeld = false;
                    }
                } else {
                    chIdleSinceElapsed = NOT_REACHED;
                    chBypassHeld = false;
                }
                double ccNow = chargeCounterMah();
                gaugeTracker.record(level, ccNow, now);
                meter.trackBypass(now, usable ? ma : Double.NaN, level, true);
                if (!chFullSeen) {
                    configureMeter();
                    boolean stalledPaused = chargeStalled() && !(usable && ma < -50.0);
                    if (stalledPaused) {
                        // Avoid repeated 10s-jitter gap() triggers while parked in a charge hold or pause.
                        meter.recordCc(ccNow);
                        meter.interrupt();
                    } else {
                        // Measured whether or not the battery is gaining, so a net drain counts against the charge.
                        if (meter.integrate(now, ua, usable, screenOn, ccNow)) {
                            addEnergy();
                            chPeakMa = Math.max(chPeakMa, ma);
                            chPeakMw = Math.max(chPeakMw, ma * voltageMv / 1000.0);
                        }
                        if (meter.trackEnd(now, usable ? ma : Double.NaN,
                                status == BatteryManager.BATTERY_STATUS_FULL, screenOn)) {
                            markFull();
                        }
                    }
                }
                meter.account(now, measuringCharge());
            }
            logCurve(now);
        } else if (segOpen) {
            long nowUptime = SystemClock.uptimeMillis();
            long dtSleep = (lastDisTickElapsed >= 0 && lastDisTickUptime >= 0)
                    ? Math.max(0, (now - lastDisTickElapsed) - (nowUptime - lastDisTickUptime)) : 0;
            lastDisTickElapsed = now;
            lastDisTickUptime = nowUptime;
            // Never integrate wake-up spike current across any deep-sleep interval (even short <60 s naps).
            if (dtSleep > DEEP_SLEEP_SKIP_MS) {
                dischargeAcc.skip(now);
            } else if (currentValid) {
                // Unplugged the battery can only be losing charge; integrate the magnitude so the sign is irrelevant.
                if (dischargeAcc.onTick(now, Math.abs(ua))) {
                    addDischarge(dischargeAcc.addedMs, dischargeAcc.addedMas);
                }
            } else {
                dischargeAcc.skip(now);
            }
            maybeSample(now);
        }
    }

    synchronized void logServiceStart() {
        logEvent("service_start", "uptime_ms=" + SystemClock.elapsedRealtime());
    }

    /** Energy of the meter's latest increment, at the voltage now. */
    private void addEnergy() {
        chMws += meter.addedMas * voltageMv / 1000.0;
    }

    private void addDischarge(long ms, double mas) {
        segMs += ms;
        segMas += mas;
        if (segAt100) {
            disAt100Ms += ms;
            disAt100Mas += mas;
        }
        if (segScreenOn && !segAt100) {
            segMasSinceLevel += mas;
        }
        sampleMs += ms;
        sampleMas += mas;
    }

    /** Credits the charge since the last tick, so a level step or the unplug moment is placed exactly. */
    private void creditCharge(long now, double ccNow) {
        if (!chargeActive || chFullSeen) {
            return;
        }
        configureMeter();
        if (meter.credit(now, level, ccNow)) {
            addEnergy();
        }
        meter.account(now, measuringCharge());
    }

    /** Tells the meter which space the current is in (designEff) and the counter-to-current ratio (ccDiv) independently. */
    void configureMeter() {
        int design = designMah();
        int cellScale = inferredCellScale == 2 ? 2 : 1;
        double designEff = design > 0 ? design / (double) cellScale : 0;
        int ccDiv = pairedCellScale == 2 ? 2 : 1;
        meter.configure(designEff, ccDiv, counterIsReal());
    }

    /** Updates the cached cross-session CC verdict without running SQLite queries inside Stats.Live.of(). */
    synchronized void updateCcSocDerived(int rev, boolean derived) {
        socDerivedRev = rev;
        cachedCcSocDerived = derived;
    }

    /** Returns the cached cross-session CC verdict without querying SQLite (for lock-light callers). */
    synchronized boolean cachedCcSocDerivedFast(GaugeTracker.Summary gt) {
        if (gt != null && gt.levels >= GaugeTracker.MIN_DISTINCT_LEVELS && gt.reportsDesign) {
            return true;
        }
        return cachedCcSocDerived;
    }

    /** Credits the drain since the last tick to the open segment before it closes (skipped if CPU slept). */
    private void creditSegment(long now) {
        if (!segOpen) {
            return;
        }
        long nowUptime = SystemClock.uptimeMillis();
        long dtSleep = (lastDisTickElapsed >= 0 && lastDisTickUptime >= 0)
                ? Math.max(0, (now - lastDisTickElapsed) - (nowUptime - lastDisTickUptime)) : 0;
        if (dtSleep > DEEP_SLEEP_SKIP_MS) {
            dischargeAcc.skip(now);
            return;
        }
        if (dischargeAcc.onStateChanged(now)) {
            addDischarge(dischargeAcc.addedMs, dischargeAcc.addedMas);
        }
    }

    /** One temperature sample a minute, or straight away when it moves by a degree. */
    private void logTemp() {
        if (!tempReported) {
            return; // 0 °C and below are real readings; only a missing value is skipped
        }
        long wall = System.currentTimeMillis();
        boolean jumped = lastTempDeci == Integer.MIN_VALUE || Math.abs(tempDeciC - lastTempDeci) >= TEMP_JUMP_DECI;
        if (jumped || wall < lastTempWall || wall - lastTempWall >= TEMP_INTERVAL_MS) {
            db.insertTemp(wall, tempDeciC);
            lastTempWall = wall;
            lastTempDeci = tempDeciC;
        }
    }

    /** A charge-curve point every 30 s (5 min once charging terminated), and at once whenever the level steps. */
    private void logCurve(long now) {
        if (!chargeActive) {
            return;
        }
        long interval = chFullSeen ? CURVE_FULL_INTERVAL_MS : CURVE_INTERVAL_MS;
        if (lastCurveElapsed >= 0 && now - lastCurveElapsed < interval && level == lastCurveLevel) {
            return;
        }
        double ma = currentValid && currentReader.signKnown() ? currentUa / 1000.0 : Double.NaN;
        db.insertChargeSample(chStartWall, System.currentTimeMillis(), level, ma, voltageMv,
                tempReported ? Integer.valueOf(tempDeciC) : null);
        lastCurveElapsed = now;
        lastCurveLevel = level;
    }

    /** A drain sample every minute while unplugged: average mA the integrator measured over it. */
    private void maybeSample(long now) {
        if (sampleStartElapsed < 0) {
            sampleStartElapsed = now;
            sampleMs = 0;
            sampleMas = 0;
            return;
        }
        long span = now - sampleStartElapsed;
        if (span < SAMPLE_INTERVAL_MS) {
            return;
        }
        String avg = sampleMs > 0 ? num(sampleMas / sampleMs * 1000.0, 1) : "";
        gaugeTracker.record(level, chargeCounterMah(), now);
        logEvent("sample", "avg_drain_ma=" + avg + ";measured_ms=" + sampleMs + ";span_ms=" + span);
        sampleStartElapsed = now;
        sampleMs = 0;
        sampleMas = 0;
    }

    /**
     * Logs the current sensor's calibration whenever it changes (and once at start). Runs every tick, so it
     * compares the packed state rather than building the text each second.
     */
    private void noteCalibration() {
        int key = calibrationKey();
        if (key != lastCalibrationKey) {
            lastCalibrationKey = key;
            logEvent("calibration", calibrationDetail());
        }
    }

    /** Everything {@link #calibrationDetail} reports, packed into one non-negative int. */
    private int calibrationKey() {
        return currentReader.unitMul() << 8 | (currentReader.inverted() + 1) << 2
                | (currentReader.readsZero() ? 2 : 0) | (currentReader.reported() ? 1 : 0);
    }

    /** The current sensor's calibration in machine-readable form, for the event log and the export. */
    synchronized String calibrationDetail() {
        int unit = currentReader.unitMul();
        int inv = currentReader.inverted();
        return "supported=" + currentReader.reported() + ";reads_zero=" + currentReader.readsZero()
                + ";unit=" + (unit == 0 ? "undecided" : unit == 1 ? "uA" : "mA")
                + ";sign=" + (inv < 0 ? "undecided" : inv == 1 ? "inverted" : "normal");
    }

    /** Writes one event with the battery state as it is now. */
    private void logEvent(String type, String detail) {
        long wall = System.currentTimeMillis();
        double ma = liveMa();
        db.insertEvent(wall, SystemClock.elapsedRealtime(), type, level, status, plugged, healthStatus, voltageMv,
                tempReported ? Integer.valueOf(tempDeciC) : null, screenOn, ma, chargeCounterMah(), detail);
    }

    synchronized boolean currentSupported() {
        return currentReader.isSupported();
    }

    /** Human-readable state of the current sensor's calibration. */
    synchronized String currentCalibration() {
        if (!currentReader.reported()) {
            return app.getString(R.string.sensor_not_reported);
        }
        if (currentReader.readsZero()) {
            return app.getString(R.string.sensor_reads_zero);
        }
        int unit = currentReader.unitMul();
        int inv = currentReader.inverted();
        String u = unit == 0 ? app.getString(R.string.sensor_detecting) : unit == 1 ? "µA" : "mA";
        String sign = inv < 0 ? app.getString(R.string.sensor_detecting)
                : inv == 1 ? app.getString(R.string.sensor_inverted) : app.getString(R.string.sensor_normal);
        return u + " · " + sign;
    }

    /** Toggles manual exclusion of a recorded charge session from battery health averages & trends. */
    void setChargeExcluded(long chargeStart, boolean excluded) {
        db.setChargeExcluded(chargeStart, excluded);
        DetailedData.reset();
    }

    /** Permanently deletes a recorded charge session and its curve samples. */
    void deleteCharge(long chargeStart) {
        db.deleteCharge(chargeStart);
        DetailedData.reset();
    }

    synchronized boolean currentCalibrated() {
        return currentReader.isCalibrated();
    }

    /**
     * Battery current now in mA, positive into the battery; NaN when the reading's unit isn't known, or on the
     * charger while its sign isn't. Unplugged the battery can only be losing charge, so the sign is known there.
     */
    synchronized double liveMa() {
        if (!currentValid) {
            return Double.NaN;
        }
        if (plugged == 0) {
            return -Math.abs(currentUa) / 1000.0;
        }
        return currentReader.signKnown() ? currentUa / 1000.0 : Double.NaN;
    }

    /** Evaluates fuel-gauge trust using multi-level GaugeTracker once mature, else single-point ≥ 80% rule. */
    private void evaluateGaugeTrust(double ccNow) {
        int design = designMah();
        GaugeTracker.Summary gt = gaugeTracker.evaluate(design, dualCell);
        if (gt.levels >= GaugeTracker.MIN_DISTINCT_LEVELS && gt.fullMah > 0) {
            rememberGaugeTrust(gt.usable && !isChargeCounterSocDerived());
            return;
        }
        if (!gt.live) {
            rememberGaugeTrust(false); // not seen moving between level steps yet
            return;
        }
        if (!Calc.judgesGauge(level, gaugeJudged())) {
            return;
        }
        Calc.Gauge g = Calc.gauge(ccNow, level, design);
        if (g != null) {
            rememberGaugeTrust(g.usable);
        }
    }

    /** Clears the stored fuel-gauge verdict (called when Design Capacity is changed) and re-evaluates at once. */
    synchronized void resetGaugeTrust() {
        gaugeTrust = -1;
        settings.prefs().edit().remove(PREF_GAUGE_TRUST).apply();
        if (haveBattery) {
            evaluateGaugeTrust(chargeCounterMah());
        }
    }

    /** Stores whether the charge counter behaves like a real measurement; written only when it changes. */
    synchronized void rememberGaugeTrust(boolean trusted) {
        int value = trusted ? 1 : 0;
        if (value != gaugeTrust) {
            gaugeTrust = value;
            settings.prefs().edit().putInt(PREF_GAUGE_TRUST, value).apply();
            logEvent("gauge_trust", "trusted=" + trusted);
        }
    }

    synchronized boolean gaugeTrusted() {
        return gaugeTrust == 1;
    }

    /** A verdict on the charge counter has been taken (see {@link Calc#judgesGauge}). */
    synchronized boolean gaugeJudged() {
        return gaugeTrust >= 0;
    }

    /** The counter was seen moving between level steps, and nothing says it is only level × a fixed number. */
    synchronized boolean counterIsReal() {
        return gaugeTracker.isLive() && !isChargeCounterSocDerived();
    }

    /**
     * True when {@code CHARGE_COUNTER} is proven to be synthetic (computed directly as {@code level × constant}
     * rather than a hardware coulomb counter), either by matching design capacity across 8+ distinct levels or
     * by producing identical implied capacity across ≥ 60% of 6+ recorded charge sessions.
     */
    synchronized boolean isChargeCounterSocDerived() {
        GaugeTracker.Summary gt = gaugeTracker.evaluate(designMah(), dualCell);
        if (gt.levels >= GaugeTracker.MIN_DISTINCT_LEVELS && gt.reportsDesign) {
            return true;
        }
        int rev = Db.REVISION.get();
        if (rev != socDerivedRev) {
            java.util.List<Db.Charge> list = db.charges();
            int n = list.size();
            double[] starts = new double[n];
            double[] ends = new double[n];
            int[] deltas = new int[n];
            for (int i = 0; i < n; i++) {
                Db.Charge ch = list.get(i);
                starts[i] = ch.ccStartMah;
                ends[i] = ch.ccEndMah;
                deltas[i] = Math.max(0, ch.endLevel - ch.startLevel);
            }
            cachedCcSocDerived = Calc.isCounterLevelDerived(starts, ends, deltas);
            socDerivedRev = rev;
        }
        return cachedCcSocDerived;
    }

    /** Plugged in but not gaining: paused charging, OEM FULL-below-100 charge limit, bypass hold, or net drain. */
    synchronized boolean chargeStalled() {
        boolean paused = status == BatteryManager.BATTERY_STATUS_NOT_CHARGING
                || status == BatteryManager.BATTERY_STATUS_DISCHARGING
                || status == BatteryManager.BATTERY_STATUS_FULL;
        boolean netDrain = currentReader.isSupported() && !Double.isNaN(emaMa) && emaMa < 0;
        return plugged != 0 && level < 100 && (paused || netDrain || chBypassHeld);
    }

    /**
     * The battery is taking current that counts toward this charge's capacity estimate, so every tick
     * matters and the CPU must stay awake. False once charging terminated, while it is paused, or without a
     * current sensor: the wake lock is released then and the phone may sleep.
     */
    synchronized boolean measuringCharge() {
        return chargeActive && plugged != 0 && currentReader.isSupported() && !chFullSeen && !chargeStalled();
    }

    // ---------------------------------------------------------------- user actions

    /** Wipes every record and preference, then starts over from the current battery state. */
    synchronized void eraseAll() {
        long now = SystemClock.elapsedRealtime();
        db.eraseAll();
        settings.eraseAll();
        live.edit().clear().commit();
        currentReader.recalibrate();
        tempScale.reset();
        gaugeTracker.reset();
        currentValid = false;
        currentUa = 0;
        Stats.reset();
        segOpen = false;
        disOpen = false;
        chargeActive = false;
        segMasSinceLevel = 0;
        lastClosedSegEndWall = -1;
        gaugeTrust = -1;
        socDerivedRev = -1;
        cachedCcSocDerived = false;
        pairedCellScale = 0;
        pairedScale2Confirmations = 0;
        highVoltReads = 0;
        lowVoltReads = 0;
        dualCell = voltageMv >= Calc.DUAL_CELL_MV;
        inferredCellScale = dualCell && settings.designOverride() <= 0 && designMah() >= 3500 ? 2 : 1;
        if (dualCell) {
            settings.prefs().edit().putBoolean(PREF_DUAL_CELL, true).apply();
        }
        firstPhoneCycles = phoneCycles > 0 ? phoneCycles : -1;
        firstPhoneCyclesWall = phoneCycles > 0 ? System.currentTimeMillis() : -1;
        if (firstPhoneCycles > 0) {
            settings.prefs().edit()
                    .putInt(PREF_FIRST_PHONE_CYCLES, firstPhoneCycles)
                    .putLong(PREF_FIRST_PHONE_CYCLES_WALL, firstPhoneCyclesWall)
                    .apply();
        }
        dischargeAcc.reset();
        lastTempWall = 0;
        lastTempDeci = Integer.MIN_VALUE;
        lastCalibrationKey = -1;
        if (haveBattery) {
            double cc = chargeCounterMah();
            gaugeTracker.record(level, cc);
            evaluateGaugeTrust(cc);
        }
        if (plugged != 0) {
            startCharge(now);
        } else {
            startDischarge(now);
            openSegment(now, true);
        }
        logEvent("erase", null);
        persist();
    }

    synchronized void recalibrateCurrent() {
        currentReader.recalibrate();
        pairedCellScale = 0;
        pairedScale2Confirmations = 0;
        highVoltReads = 0;
        lowVoltReads = 0;
        SharedPreferences.Editor ed = settings.prefs().edit().remove(PREF_PAIRED_CELL_SCALE);
        if (voltageMv >= 3000 && voltageMv <= 4600 && dualCell) {
            dualCell = false;
            ed.putBoolean(PREF_DUAL_CELL, false);
        }
        ed.apply();
        inferredCellScale = dualCell && settings.designOverride() <= 0 && designMah() >= 3500 ? 2 : 1;
        currentValid = false;
        currentUa = 0;
        emaMa = Double.NaN;
        emaLastElapsed = NOT_REACHED;
        dischargeAcc.reset();
        logEvent("recalibrate", null);
    }

    // ---------------------------------------------------------------- fuel gauge

    /** Remaining charge reported by the fuel gauge in mAh (auto-normalised from µAh or mAh), or -1. */
    double chargeCounterMah() {
        try {
            int cc = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER);
            return SensorNormalizer.normalizeChargeCounterMah(cc, level, designMah());
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Android 14+ native State of Health (1..99), or -1 when unsupported or stubbed at 100. */
    private int readNativeSoh() {
        if (Build.VERSION.SDK_INT < 34 || batteryManager == null) {
            return -1;
        }
        try {
            return SensorNormalizer.normalizeNativeSoh(batteryManager.getIntProperty(PROP_STATE_OF_HEALTH));
        } catch (RuntimeException e) {
            return -1;
        }
    }

    /** Exact kernel deep sleep (elapsedRealtime - uptimeMillis) accumulated in the open discharge segment. */
    long liveSegSleepMs(long nowElapsed) {
        if (!segOpen) {
            return 0;
        }
        long durElapsed = Math.max(0, nowElapsed - segStartElapsed);
        long durUptime = Math.max(0, SystemClock.uptimeMillis() - segStartUptime);
        return Math.max(0, durElapsed - durUptime);
    }

    int designMah() {
        int override = settings.designOverride();
        return override > 0 ? override : detectedDesignMah;
    }

    // ---------------------------------------------------------------- segments

    private void openSegment(long now, boolean resetIntegrator) {
        segOpen = true;
        segScreenOn = screenOn;
        segStartWall = System.currentTimeMillis();
        segStartElapsed = now;
        segStartUptime = SystemClock.uptimeMillis();
        lastDisTickElapsed = now;
        lastDisTickUptime = segStartUptime;
        segMs = 0;
        segMas = 0;
        segMasSinceLevel = 0;
        segPct = 0;
        segLastLevel = level;
        segCcStartMah = chargeCounterMah();
        segAt100 = level >= 100;
        segAt100DurMs = 0;
        segAt100Ms = 0;
        segAt100Mas = 0;
        segAt100Pct = 0;
        segAt100CcMah = 0;
        if (resetIntegrator) {
            dischargeAcc.reset();
            sampleStartElapsed = -1;
        }
    }

    private void closeSegment(long now) {
        if (!segOpen) {
            return;
        }
        segOpen = false;
        Db.Segment s = new Db.Segment();
        s.screenOn = segScreenOn;
        s.start = segStartWall;
        s.end = System.currentTimeMillis();
        s.durMs = Math.max(0, now - segStartElapsed);
        long durUptime = Math.max(0, SystemClock.uptimeMillis() - segStartUptime);
        s.sleepMs = Math.max(0, s.durMs - durUptime);
        s.ms = segMs;
        s.mas = segMas;
        s.pct = segPct;
        double cc = chargeCounterMah();
        s.ccValid = segCcStartMah >= 0 && cc >= 0;
        s.ccMah = s.ccValid ? (segCcStartMah - cc) : -1;
        if (segAt100) {
            markAt100(now, cc, 1.0);
        }
        if (segAt100DurMs > 0) {
            if (segScreenOn) {
                disAt100OnDurMs += segAt100DurMs;
            } else {
                disAt100OffDurMs += segAt100DurMs;
            }
        }
        s.at100DurMs = segAt100DurMs;
        s.at100Ms = segAt100Ms;
        s.at100Mas = segAt100Mas;
        s.at100Pct = segAt100Pct;
        s.at100CcMah = segAt100CcMah;
        if (s.durMs >= 1000 || s.pct != 0) {
            db.insertSegment(s);
            if (s.end > lastClosedSegEndWall) {
                lastClosedSegEndWall = s.end;
            }
        }
    }

    // ---------------------------------------------------------------- discharge sessions

    private void startDischarge(long now) {
        disOpen = true;
        disStartWall = System.currentTimeMillis();
        disStartElapsed = now;
        disStartLevel = level;
        disAt100Ms = 0;
        disAt100Mas = 0;
        disAt100OnDurMs = 0;
        disAt100OffDurMs = 0;
    }

    private void finishDischarge(long now) {
        if (!disOpen) {
            return;
        }
        disOpen = false;
        long endWall = Math.max(System.currentTimeMillis(), lastClosedSegEndWall);
        db.insertDischarge(disStartWall, endWall, Math.max(0, now - disStartElapsed),
                Math.max(0, disStartLevel - level));
    }

    // ---------------------------------------------------------------- charge sessions

    private void startCharge(long now) {
        chargeActive = true;
        chStartWall = System.currentTimeMillis();
        chStartElapsed = now;
        chStartLevel = level;
        chLastLevel = level;
        chPeakLevel = level;
        chLevelDropped = false;
        double ccStart = chargeCounterMah();
        meter.start(level, ccStart);
        configureMeter();
        chMws = 0;
        chPeakMa = 0;
        chPeakMw = 0;
        chStartTempC = tempReported ? tempDeciC / 10.0 : Double.NaN;
        ch80Elapsed = NOT_REACHED;
        ch100Elapsed = level >= 100 ? now : NOT_REACHED;
        ch100Mas = level >= 100 ? 0.0 : -1.0;
        chGap = false;
        chPlug = plugged;
        emaMa = Double.NaN;
        emaLastElapsed = NOT_REACHED;
        chFullSeen = false;
        chBypassHeld = false;
        chIdleSinceElapsed = NOT_REACHED;
        chPairLevelAnchor = -1;
        chPairCcAnchor = -1;
        chPairMasAnchor = -1;
        lastCurveElapsed = -1;
        lastCurveLevel = -1;
    }

    private void markFull() {
        chFullSeen = true;
        logEvent("charge_terminated", "reason=" + meter.endReason + ";charged_mah=" + num(meter.mas / 3600.0, 1)
                + ";after_100_mah=" + num(meter.tailMah, 1) + ";complete=" + meter.complete);
    }

    private void trackChargeLevel(long now) {
        if (!chargeActive) {
            return;
        }
        if (level < chLastLevel) {
            chLevelDropped = true;
        } else if (level > chPeakLevel) {
            chPeakLevel = level;
            chLevelDropped = false;
            chBypassHeld = false;
            chIdleSinceElapsed = NOT_REACHED;
        }
        chLastLevel = level;
        meter.level(level);
        checkCellSpacePairing();
        if (ch80Elapsed == NOT_REACHED && chStartLevel < 80 && level >= 80) {
            ch80Elapsed = now;
        }
        if (ch100Elapsed == NOT_REACHED && level >= 100) {
            ch100Elapsed = now;
            ch100Mas = meter.mas;
        }
    }

    /**
     * Compares a verified live CHARGE_COUNTER rise against continuous integrated CURRENT_NOW across at least 10%
     * of active charging to detect dual-cell hardware where CURRENT_NOW is half of CHARGE_COUNTER. Never runs on
     * unverified/synthetic counters or a dead screen-off current sensor (preventing false ×2 on worn 1S cells).
     */
    private void checkCellSpacePairing() {
        if (!currentValid || !currentReader.signKnown() || level - chStartLevel < 2
                || !counterIsReal() || meter.screenOffSensorDead()) {
            return;
        }
        double cc = chargeCounterMah();
        if (cc <= 0) {
            return;
        }
        // An interruption is missing from the current but not from the counter, so the comparison starts over.
        if (chPairLevelAnchor < 0 || level < chPairLevelAnchor || meter.gapCount != chPairGapAnchor) {
            chPairLevelAnchor = level;
            chPairCcAnchor = cc;
            chPairMasAnchor = meter.mas;
            chPairGapAnchor = meter.gapCount;
            return;
        }
        int span = level - chPairLevelAnchor;
        double intMah = (meter.mas - chPairMasAnchor) / 3600.0;
        double ccDelta = cc - chPairCcAnchor;
        if (span >= 10 && meter.measuredPct() >= span && intMah >= 150.0 && ccDelta > 100.0) {
            double ratio = ccDelta / intMah;
            int verdict = 0;
            if (ratio >= 1.75 && ratio <= 2.25) {
                // On a <6V pack without proven 2S voltage, require a second independent span confirmation
                // plus a mature usable GaugeTracker before persisting pairedCellScale = 2.
                if (dualCell) {
                    verdict = 2;
                } else {
                    GaugeTracker.Summary gt = gaugeTracker.evaluate(designMah(), false);
                    if (gt.usable && ++pairedScale2Confirmations >= 2) {
                        verdict = 2;
                    } else if (gt.usable) {
                        chPairLevelAnchor = level;
                        chPairCcAnchor = cc;
                        chPairMasAnchor = meter.mas;
                        chPairGapAnchor = meter.gapCount;
                    }
                }
            } else if (ratio >= 0.80 && ratio <= 1.25) {
                pairedScale2Confirmations = 0;
                verdict = 1;
            }
            if (verdict != 0 && verdict != pairedCellScale) {
                pairedCellScale = verdict;
                settings.prefs().edit().putInt(PREF_PAIRED_CELL_SCALE, verdict).apply();
                logEvent("cell_scale", "scale=" + verdict + ";ratio=" + num(ratio, 2));
            }
        }
    }

    private void finishCharge(long now) {
        if (!chargeActive) {
            return;
        }
        chargeActive = false;
        configureMeter();
        meter.finish(now);
        storeCharge(buildCharge(now, System.currentTimeMillis()));
    }

    private void storeCharge(Db.Charge ch) {
        if (ch.durMs >= 60_000 || ch.endLevel > ch.startLevel) {
            ch.tempC = tempReported ? db.chargingTempAvg(ch.start, ch.endLevel) : Double.NaN;
            java.util.List<Db.Charge> known = db.charges();
            known.add(ch);
            Reserve.learn(known).apply(ch); // as known at this moment; worked out again whenever it is read
            db.insertCharge(ch);
        } else {
            db.deleteChargeSamples(ch.start); // too short to keep, and so is its curve
        }
        logEvent("charge_end", "from=" + ch.startLevel + ";to=" + ch.endLevel + ";mah=" + num(ch.mah, 1)
                + ";overcharge_mah=" + (ch.overchargeMah >= 0 ? num(ch.overchargeMah, 1) : "")
                + ";mah_per_100pct=" + num(ch.displayMah, 1) + ";measured_pct=" + ch.measuredPct
                + ";after_100_mah=" + num(ch.tailMah, 1) + ";complete=" + ch.complete + ";end=" + ch.endReason
                + ";capacity_mah=" + num(ch.capacity, 1) + ";source=" + sourceName(ch.source)
                + ";counter_mah_per_100pct=" + num(ch.counterMah, 1)
                + ";cc_start=" + num(ch.ccStartMah, 1) + ";cc_end=" + num(ch.ccEndMah, 1)
                + ";bypass_ms=" + ch.bypassMs + ";active_ms=" + ch.activeMs + ";covered_ms=" + ch.coveredMs
                + ";gaps=" + ch.gapCount + ";cc_gap_mah=" + num(meter.ccGapFilledMah, 1)
                + ";gap=" + ch.gap + ";terminated=" + ch.terminated);
    }

    private Db.Charge buildCharge(long now, long endWall) {
        Db.Charge ch = new Db.Charge();
        ch.start = chStartWall;
        ch.end = endWall;
        ch.startLevel = chStartLevel;
        ch.endLevel = Math.max(chLastLevel, meter.maxLevel);
        ch.mah = meter.mas / 3600.0;
        ch.durMs = Math.max(0, now - chStartElapsed);
        ch.fullMs = ch100Elapsed != NOT_REACHED ? ch100Elapsed - chStartElapsed : -1;
        ch.t80to100Ms = ch80Elapsed != NOT_REACHED && ch100Elapsed != NOT_REACHED ? ch100Elapsed - ch80Elapsed : -1;
        ch.avgMa = meter.averageMa();
        ch.avgW = meter.countedMs > 0 ? chMws / meter.countedMs : 0;
        ch.peakMa = chPeakMa;
        ch.peakW = chPeakMw / 1000.0;
        ch.plug = chPlug;
        ch.edgeFrom = meter.startLevel;
        ch.edgeTo = meter.maxLevel;
        ch.edgeMah = meter.measuredSpanMah();
        ch.activeMs = meter.activeMs;
        ch.coveredMs = meter.coveredMs;
        ch.edgeActiveMs = meter.measuredSpanMs();
        ch.edgeCoveredMs = meter.measuredSpanMs();
        ch.terminated = chFullSeen;
        ch.gap = chGap;
        ch.bypassMs = meter.bypassMs;
        measuredCapacity(ch);
        ch.ccStartMah = meter.ccStartMah;
        ch.ccEndMah = meter.ccEndMah > 0 ? meter.ccEndMah : meter.ccLastMah;
        ch.fullDetected = ch.endLevel >= 100;
        ch.overchargeMah = ch100Mas >= 0 ? Math.max(0.0, (meter.mas - ch100Mas) / 3600.0) : -1.0;
        return ch;
    }

    /** Copies what the meter measured about the battery's size; {@link Reserve} turns it into a capacity. */
    void measuredCapacity(Db.Charge ch) {
        ChargeMeter.Result r = meter.result();
        ch.displayMah = r.displayMah;
        ch.measuredPct = r.measuredPct;
        ch.tailMah = r.tailMah;
        ch.complete = r.complete;
        ch.source = r.source;
        ch.intCapacity = r.currentMah;
        ch.counterMah = r.counterMah;
        ch.endReason = meter.endReason;
        ch.gapCount = meter.gapCount;
        ch.fullStatus = meter.fullStatusSeen;
    }

    static String sourceName(int source) {
        switch (source) {
            case ChargeMeter.SOURCE_CURRENT:
                return "current";
            case ChargeMeter.SOURCE_COUNTER:
                return "charge_counter";
            case ChargeMeter.SOURCE_EXTRAPOLATED:
                return "extrapolated";
            default:
                return "none";
        }
    }

    // ---------------------------------------------------------------- persistence

    private static double finite(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? 0.0 : v;
    }

    private int bootCount() {
        try {
            return android.provider.Settings.Global.getInt(app.getContentResolver(),
                    android.provider.Settings.Global.BOOT_COUNT, -1);
        } catch (RuntimeException ignored) {
            return -1;
        }
    }

    /** Saves the open segment, discharge and live charge asynchronously. */
    synchronized void persist() {
        persist(false);
    }

    /** Synchronous commit variant for onDestroy() and ACTION_SHUTDOWN so in-flight state survives reboot. */
    synchronized void persistSync() {
        persist(true);
    }

    private void persist(boolean sync) {
        String liveJson = null;
        try {
            long now = SystemClock.elapsedRealtime();
            JSONObject o = new JSONObject();
            o.put("wall", System.currentTimeMillis());
            o.put("elapsed", now);
            o.put("bootCount", bootCount());
            o.put("level", level);
            if (segOpen) {
                JSONObject s = new JSONObject();
                s.put("screenOn", segScreenOn);
                s.put("start", segStartWall);
                s.put("durMs", Math.max(0L, now - segStartElapsed));
                s.put("sleepMs", liveSegSleepMs(now));
                s.put("ms", segMs);
                s.put("mas", finite(segMas));
                s.put("pct", finite(segPct));
                s.put("at100", segAt100);
                s.put("at100DurMs", segAt100DurMs);
                s.put("at100Ms", segAt100Ms);
                s.put("at100Mas", finite(segAt100Mas));
                s.put("at100Pct", finite(segAt100Pct));
                o.put("seg", s);
            }
            if (disOpen) {
                JSONObject d = new JSONObject();
                d.put("start", disStartWall);
                d.put("elapsed", Math.max(0L, now - disStartElapsed));
                d.put("startLevel", disStartLevel);
                d.put("at100Ms", disAt100Ms);
                d.put("at100Mas", finite(disAt100Mas));
                d.put("at100OnDurMs", disAt100OnDurMs);
                d.put("at100OffDurMs", disAt100OffDurMs);
                o.put("dis", d);
            }
            if (chargeActive) {
                JSONObject c = new JSONObject();
                c.put("start", chStartWall);
                c.put("elapsed", Math.max(0L, now - chStartElapsed));
                c.put("startLevel", chStartLevel);
                c.put("lastLevel", chLastLevel);
                c.put("peakLevel", chPeakLevel);
                c.put("levelDropped", chLevelDropped);
                c.put("mws", finite(chMws));
                c.put("peakMa", finite(chPeakMa));
                c.put("peakMw", finite(chPeakMw));
                if (!Double.isNaN(chStartTempC) && !Double.isInfinite(chStartTempC)) {
                    c.put("startTempC", chStartTempC);
                }
                // Saved as time since reached, which is never negative, so -1 can mean not reached here.
                c.put("t80", ch80Elapsed != NOT_REACHED ? now - ch80Elapsed : -1);
                c.put("t100", ch100Elapsed != NOT_REACHED ? now - ch100Elapsed : -1);
                c.put("mas100", finite(ch100Mas));
                c.put("gap", chGap);
                c.put("plug", chPlug);
                c.put("full", chFullSeen);
                meter.save(c, now);
                o.put("charge", c);
            }
            liveJson = o.toString();
        } catch (JSONException ignored) {
            // Still persist gaugeTracker below even if live serialization hit an unexpected field.
        }
        SharedPreferences.Editor ed = live.edit().putString(PREF_GAUGE_TRACKER, gaugeTracker.toJson());
        if (liveJson != null) {
            ed.putString(PREF_LIVE, liveJson);
        }
        if (sync) {
            ed.commit();
        } else {
            ed.apply();
        }
    }

    private void restore(long now) {
        long nowWall = System.currentTimeMillis();
        JSONObject o;
        try {
            String saved = live.getString(PREF_LIVE, null);
            o = saved != null ? new JSONObject(saved) : null;
        } catch (JSONException ignored) {
            o = null;
        }
        boolean nowPlugged = plugged != 0;
        boolean dischargeKnown = false;
        StringBuilder note = new StringBuilder(o == null ? "fresh" : "restored");
        if (o != null) {
            long savedWall = o.optLong("wall", nowWall);
            long savedElapsed = o.optLong("elapsed", -1L);
            int savedBoot = o.optInt("bootCount", -1);
            int curBoot = bootCount();
            long gapMs = (savedBoot >= 0 && savedBoot == curBoot && savedElapsed >= 0 && now >= savedElapsed)
                    ? (now - savedElapsed)
                    : Math.max(0L, nowWall - savedWall);
            int savedLevel = o.optInt("level", level);
            note.append(";gap_ms=").append(gapMs);
            JSONObject s = o.optJSONObject("seg");
            if (s != null) {
                // Flush what was measured before the restart as a closed segment.
                Db.Segment seg = new Db.Segment();
                seg.screenOn = s.optBoolean("screenOn");
                seg.start = s.optLong("start", savedWall);
                seg.end = savedWall;
                seg.durMs = s.optLong("durMs", 0);
                seg.sleepMs = s.optLong("sleepMs", -1);
                seg.ms = s.optLong("ms", 0);
                seg.mas = s.optDouble("mas", 0);
                seg.pct = s.optDouble("pct", 0);
                seg.ccValid = false;
                seg.ccMah = -1;
                boolean allAt100 = s.optBoolean("at100");
                seg.at100DurMs = allAt100 ? seg.durMs : s.optLong("at100DurMs", 0);
                seg.at100Ms = allAt100 ? seg.ms : s.optLong("at100Ms", 0);
                seg.at100Mas = allAt100 ? seg.mas : s.optDouble("at100Mas", 0);
                seg.at100Pct = s.optDouble("at100Pct", 0);
                if (seg.durMs >= 1000 || seg.pct != 0) {
                    db.insertSegment(seg);
                }
            }
            JSONObject d = o.optJSONObject("dis");
            if (d != null) {
                dischargeKnown = true;
                long start = d.optLong("start", savedWall);
                long elapsed = Math.max(0, d.optLong("elapsed", 0));
                int startLevel = d.optInt("startLevel", level);
                if (nowPlugged || level > savedLevel + 2) {
                    // Plugged in (or completed an entire charge cycle) while BatteryX wasn't running:
                    // close the old stretch at the last save instead of merging across a missed charge.
                    db.insertDischarge(start, savedWall, elapsed, Math.max(0, startLevel - savedLevel));
                } else {
                    disOpen = true;
                    disStartWall = start;
                    disStartLevel = startLevel;
                    disStartElapsed = now - elapsed - gapMs;
                    disAt100Ms = d.optLong("at100Ms", 0);
                    disAt100Mas = d.optDouble("at100Mas", 0);
                    disAt100OnDurMs = d.optLong("at100OnDurMs", 0);
                    disAt100OffDurMs = d.optLong("at100OffDurMs", 0);
                }
            }
            JSONObject c = o.optJSONObject("charge");
            if (c != null) {
                dischargeKnown = true; // it was charging; no stretch was open
                chargeActive = true;
                long elapsedSaved = c.optLong("elapsed", 0);
                chStartWall = c.optLong("start", savedWall);
                chStartElapsed = now - elapsedSaved - gapMs;
                chStartLevel = c.optInt("startLevel", level);
                chLastLevel = c.optInt("lastLevel", level);
                chPeakLevel = c.optInt("peakLevel", Math.max(chStartLevel, chLastLevel));
                chLevelDropped = c.optBoolean("levelDropped", false);
                meter.load(c, chStartLevel, chLastLevel, now, gapMs);
                chMws = c.optDouble("mws", 0);
                chPeakMa = c.optDouble("peakMa", 0);
                chPeakMw = c.optDouble("peakMw", 0);
                chStartTempC = c.has("startTempC") ? c.optDouble("startTempC", Double.NaN) : Double.NaN;
                long t80 = c.optLong("t80", -1);
                long t100 = c.optLong("t100", -1);
                ch80Elapsed = t80 >= 0 ? now - t80 - gapMs : NOT_REACHED;
                ch100Elapsed = t100 >= 0 ? now - t100 - gapMs : NOT_REACHED;
                ch100Mas = c.optDouble("mas100", -1.0);
                chGap = c.optBoolean("gap", false);
                chPlug = c.optInt("plug", plugged);
                chFullSeen = c.optBoolean("full", false);
                emaMa = Double.NaN;
                emaLastElapsed = NOT_REACHED;
                boolean plugChanged = chPlug != 0 && plugged != 0 && chPlug != plugged;
                boolean longDrop = gapMs > 12L * 3_600_000L && level < chLastLevel - 5;
                if (!nowPlugged || plugChanged || longDrop) {
                    chargeActive = false;
                    configureMeter();
                    meter.finish(now - gapMs);
                    storeCharge(buildCharge(now - gapMs, savedWall));
                } else if (!chFullSeen) {
                    double ccNowRestore = chargeCounterMah();
                    double filled = 0;
                    if (gapMs > ChargeMeter.MAX_TICK_GAP_MS && measuringCharge()) {
                        configureMeter();
                        double beforeFill = meter.ccGapFilledMah;
                        meter.onRestartGap(gapMs, chLastLevel, level, meter.ccLastMah, ccNowRestore);
                        filled = meter.ccGapFilledMah - beforeFill;
                        if (gapMs <= ChargeMeter.MAX_CC_GAP_FILL_MS) {
                            meter.activeMs += gapMs;
                        }
                    }
                    if (gapMs > CHARGE_GAP_MS || (gapMs > CHARGE_UNFILLED_GAP_MS && filled <= 0)) {
                        if (!chargeStalled() || level != chLastLevel) {
                            chGap = true;
                        }
                    }
                    meter.recordCc(ccNowRestore);
                }
                note.append(";charge_gap=").append(chGap);
            }
        }
        if (!dischargeKnown) {
            // Nothing saved: segments recorded since the last charge are the stretch in progress, so it keeps its
            // real start instead of beginning now.
            long[] trailing = db.trailingStretch();
            if (trailing != null) {
                if (nowPlugged) {
                    db.insertDischarge(trailing[0], trailing[1], Math.max(0, trailing[1] - trailing[0]), trailing[2]);
                } else {
                    disOpen = true;
                    disStartWall = trailing[0];
                    disStartLevel = Math.min(100, level + (int) trailing[2]);
                    disStartElapsed = now - Math.max(0, nowWall - trailing[0]);
                }
            }
        }
        if (nowPlugged) {
            if (!chargeActive) {
                startCharge(now);
            }
            trackChargeLevel(now);
        } else {
            if (!disOpen) {
                startDischarge(now);
            }
            openSegment(now, true);
        }
        restoreNote = note.toString();
    }

    // ---------------------------------------------------------------- names for the event log

    private static String num(double v, int decimals) {
        return Double.isNaN(v) ? "" : String.format(Locale.ROOT, "%." + decimals + "f", v);
    }

    static String plugName(int p) {
        switch (p) {
            case BatteryManager.BATTERY_PLUGGED_AC:
                return "ac";
            case BatteryManager.BATTERY_PLUGGED_USB:
                return "usb";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return "wireless";
            case 8: // BatteryManager.BATTERY_PLUGGED_DOCK, API 33
                return "dock";
            case 0:
                return "none";
            default:
                return "other_" + p;
        }
    }

    static String statusName(int s) {
        switch (s) {
            case BatteryManager.BATTERY_STATUS_CHARGING:
                return "charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING:
                return "discharging";
            case BatteryManager.BATTERY_STATUS_FULL:
                return "full";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING:
                return "not_charging";
            default:
                return "unknown";
        }
    }

    static String healthName(int h) {
        switch (h) {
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
}
