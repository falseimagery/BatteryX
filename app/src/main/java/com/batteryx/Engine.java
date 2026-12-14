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
 * credited to the screen state active when they land, and full-session Kalman-smoothed charge measurements
 * reconciled against the hardware fuel gauge.
 *
 * <p>While unplugged, time is split into segments (one per screen state) that are written to the database.
 * Each unplugged stretch, from unplugging to plugging back in, is also recorded as one discharge session.
 * Charges are integrated across the full plug-in span with post-FULL top-off exclusion and {@code CHARGE_COUNTER}
 * gap-fill / rescue (see {@link ChargeMeter}). Every state change is written to the event log for the export.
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
    /** Below this at 100% for TAPER_MS with flat CHARGE_COUNTER, charging has terminated. */
    private static final double FULL_TAPER_MA = 50;
    private static final long TAPER_MS = 5 * 60_000L;
    /** Smoothed current band below 95% treated as bypass / charge-limit hold after BYPASS_HOLD_MS. */
    private static final double BYPASS_IDLE_MA = 50.0;
    private static final long BYPASS_HOLD_MS = 2 * 60_000L;
    /** Deep sleep above this between unplugged ticks prevents integrating wake-spike current across sleep. */
    private static final long DEEP_SLEEP_SKIP_MS = 1500L;
    /**
     * A phone that never tapers below FULL_TAPER_MA is treated as full after this long at 100%.
     * Edge capacity is already locked at 99% the moment 100% is reached, so 45 min captures the full CV taper
     * curve for export without holding a partial wake lock for hours overnight.
     */
    private static final long FULL_CAP_MS = 45 * 60_000L;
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
    /** A restart that left a charge unmeasured longer than 1 hour exceeds CC gap-fill limits and voids it. */
    private static final long CHARGE_GAP_MS = ChargeMeter.MAX_CC_GAP_FILL_MS;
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
    boolean siliconCarbon;
    /** True if the battery pack has ever reported ≥ 6,000 mV (2S dual-cell architecture). */
    boolean dualCell;
    /** 0 = undecided, 1 = CHARGE_COUNTER matches CURRENT_NOW, 2 = CHARGE_COUNTER is ~2× CURRENT_NOW. */
    int pairedCellScale;
    long currentUa;
    /** The last current reading came from a working sensor with a known unit. */
    boolean currentValid;
    boolean screenOn;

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

    // Screen-time comparison cycle since last real charge (survives brief <60s 0%-gain plug-ins)
    long cycleStartWall = -1;
    int cycleStartLevel = -1;
    long cycleEstFullSotMs = -1;
    boolean cycleEstChecked;
    long lastCycleStartWall = -1;
    long lastCycleEndWall = -1;
    int lastCycleStartLevel = -1;
    int lastCycleEndLevel = -1;
    long lastCycleEstFullSotMs = -1;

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
    /**
     * Charging terminated: smoothed current stayed below FULL_TAPER_MA for 5 min at 100%. Status Full is not
     * trusted alone: Samsung reports it as soon as the displayed level reaches 100% while still drawing ~240 mA.
     */
    boolean chFullSeen;
    private long chTaperMs;
    /** Baseline CHARGE_COUNTER (mAh) when low-current taper at 100% started, to detect slow CV rise. */
    private double chTaperCcBase = -1;
    /** Implicit bypass / charge-limit hold detected below 95% (|emaMa| < 50 mA for 2 min with flat level). */
    boolean chBypassHeld;
    private long chIdleSinceElapsed = NOT_REACHED;
    private double chLastCcMah = -1;
    /** Anchors for comparing CHARGE_COUNTER rise against integrated CURRENT_NOW to detect 2× cell-space offset. */
    private int chPairLevelAnchor = -1;
    private double chPairCcAnchor = -1;
    private double chPairMasAnchor = -1;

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
        db = new Db(app);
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
        gaugeTrust = settings.prefs().getInt(PREF_GAUGE_TRUST, -1);
        dualCell = settings.prefs().getBoolean(PREF_DUAL_CELL, false);
        pairedCellScale = settings.prefs().getInt(PREF_PAIRED_CELL_SCALE, 0);
        firstPhoneCycles = settings.prefs().getInt(PREF_FIRST_PHONE_CYCLES, -1);
        firstPhoneCyclesWall = settings.prefs().getLong(PREF_FIRST_PHONE_CYCLES_WALL, -1);
        gaugeTracker.fromJson(live.getString(PREF_GAUGE_TRACKER, null));
        detectedDesignMah = DesignCapacity.detect(context);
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
        if (!dualCell && voltageMv >= Calc.DUAL_CELL_MV) {
            dualCell = true;
            settings.prefs().edit().putBoolean(PREF_DUAL_CELL, true).apply();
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
        if (ccNow > 0) {
            gaugeTracker.record(level, ccNow);
        }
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
            creditCharge(now);
            Db.Charge finished = finishCharge(now);
            boolean trivialNonCharge = finished != null && finished.durMs < 60_000
                    && finished.endLevel <= finished.startLevel;
            startDischarge(now);
            if (trivialNonCharge && lastCycleStartWall > 0 && lastCycleEndWall > 0
                    && Math.abs(finished.start - lastCycleEndWall) <= 120_000L) {
                // Brief plug/unplug with 0% gained: preserve the ongoing screen-time comparison cycle.
                cycleStartWall = lastCycleStartWall;
                cycleStartLevel = lastCycleStartLevel;
                cycleEstFullSotMs = lastCycleEstFullSotMs;
                cycleEstChecked = lastCycleEstFullSotMs > 0;
            }
            openSegment(now, true);
            persist();
        } else if (!wasPlugged && nowPlugged) {
            if (segOpen && newLevel != segLastLevel) {
                segPct += newLevel - segLastLevel;
                segLastLevel = newLevel;
                segMasSinceLevel = 0;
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
            if (resumedCharging) {
                emaMa = Double.NaN;
                emaLastElapsed = NOT_REACHED;
            }
            if (newLevel != oldLevel || newStatus != oldStatus) {
                creditCharge(now); // credit charge at exact level edge or pause/resume status transition
            }
            meter.recordCc(ccNow);
            if (newStatus == BatteryManager.BATTERY_STATUS_FULL) {
                meter.onFullStatus(ccNow);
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
                segPct += newLevel - segLastLevel;
                segLastLevel = newLevel;
                segMasSinceLevel = 0;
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
            syncLiveLevelForSegment();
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

    /** Syncs the open discharge segment's level directly from BatteryManager before a screen-state split. */
    private void syncLiveLevelForSegment() {
        if (!segOpen || plugged != 0 || batteryManager == null) {
            return;
        }
        try {
            int cap = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
            if ((cap > 0 || (cap == 0 && segLastLevel <= 2)) && cap <= 100 && cap != segLastLevel) {
                segPct += cap - segLastLevel;
                segLastLevel = cap;
                segMasSinceLevel = 0;
                level = cap;
            }
        } catch (RuntimeException ignored) {
            // Fall back to the last broadcast level.
        }
    }

    synchronized void tick(long now) {
        if (!haveBattery) {
            return;
        }
        logTemp();
        boolean isPlugged = plugged != 0;
        // Guard charging unit and sign votes against gaming on a weak USB charger where net battery current is
        // negative or near zero: unsafe whenever level has dropped or while screen is on before any level gain.
        boolean chargeSafe = !chLevelDropped && (!screenOn || level > chStartLevel);
        long ua = currentReader.read(isPlugged, screenOn, level, status, chargeSafe);
        currentUa = ua;
        currentValid = currentReader.lastValid();
        noteCalibration();
        if (isPlugged) {
            if (chargeActive) {
                boolean usable = currentValid && currentReader.signKnown();
                double ma = usable ? ua / 1000.0 : Double.NaN;
                boolean wasMeasuring = measuringCharge();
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
                // Detect implicit bypass / charge-limit hold when the OS still reports CHARGING below 95%
                // while holding battery current near zero.
                if (usable && level < 95 && status == BatteryManager.BATTERY_STATUS_CHARGING) {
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
                boolean measuring = measuringCharge();
                double ccNow = chargeCounterMah();
                meter.recordCc(ccNow);
                if (status == BatteryManager.BATTERY_STATUS_FULL) {
                    meter.onFullStatus(ccNow);
                }
                meter.trackBypass(now, usable ? ma : Double.NaN, level, true);
                // Integrate while measuring, or on the closing tick transitioning out of measuring so the
                // outgoing active interval leaves no uncovered hole. Recovering from stall anchors cleanly
                // without phantom charge (see ChargeMeter.integrate).
                boolean halfScale = pairedCellScale == 2;
                if (meter.integrate(now, ua, usable && (wasMeasuring || measuring), screenOn, level, ccNow,
                        designMah(), halfScale, isChargeCounterSocDerived(), halfScale ? 2 : 1)) {
                    addEnergy();
                    chPeakMa = Math.max(chPeakMa, ma);
                    chPeakMw = Math.max(chPeakMw, ma * voltageMv / 1000.0);
                    if (!chFullSeen && level >= 100) {
                        if (ccNow > 0) {
                            chLastCcMah = Math.max(chLastCcMah, ccNow);
                        }
                        if (emaMa < FULL_TAPER_MA) {
                            if (chTaperCcBase <= 0 && ccNow > 0) {
                                chTaperCcBase = ccNow;
                            }
                            boolean ccRising = ccNow > 0 && chTaperCcBase > 0 && (ccNow - chTaperCcBase) >= 2.0;
                            if (ccRising) {
                                chTaperMs = 0;
                                chTaperCcBase = ccNow;
                            } else {
                                chTaperMs += meter.addedMs;
                            }
                        } else {
                            chTaperMs = 0;
                            chTaperCcBase = -1;
                        }
                        if (chTaperMs >= TAPER_MS) {
                            markFull("taper");
                        }
                    }
                }
                if (!chFullSeen && level >= 100 && ch100Elapsed != NOT_REACHED && now - ch100Elapsed >= FULL_CAP_MS) {
                    markFull("timeout");
                }
                meter.account(now, measuringCharge(), screenOn);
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
        if (segScreenOn) {
            segMasSinceLevel += mas;
        }
        sampleMs += ms;
        sampleMas += mas;
    }

    /** Credits the charge since the last tick, so a level edge or the unplug moment is counted exactly. */
    private void creditCharge(long now) {
        if (!chargeActive) {
            return;
        }
        if (meter.credit(now, screenOn)) {
            addEnergy();
        }
        meter.account(now, measuringCharge(), screenOn);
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
        db.insertChargeSample(chStartWall, System.currentTimeMillis(), level, ma, voltageMv, tempDeciC);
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
            rememberGaugeTrust(gt.usable);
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

    /** Plugged in but not gaining: paused charging, bypass/charge-limit hold, or net drain on a weak charger. */
    synchronized boolean chargeStalled() {
        boolean paused = status == BatteryManager.BATTERY_STATUS_NOT_CHARGING
                || status == BatteryManager.BATTERY_STATUS_DISCHARGING;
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
        cycleStartWall = -1;
        cycleStartLevel = -1;
        cycleEstFullSotMs = -1;
        cycleEstChecked = false;
        lastCycleStartWall = -1;
        lastCycleEndWall = -1;
        lastCycleStartLevel = -1;
        lastCycleEndLevel = -1;
        lastCycleEstFullSotMs = -1;
        gaugeTrust = -1;
        socDerivedRev = -1;
        cachedCcSocDerived = false;
        pairedCellScale = 0;
        dualCell = voltageMv >= Calc.DUAL_CELL_MV;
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
        meter.start(level, chargeCounterMah());
        lastTempWall = 0;
        lastTempDeci = Integer.MIN_VALUE;
        lastCalibrationKey = -1;
        if (haveBattery) {
            double cc = chargeCounterMah();
            if (cc > 0) {
                gaugeTracker.record(level, cc);
            }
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
        settings.prefs().edit().remove(PREF_PAIRED_CELL_SCALE).apply();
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
        cycleStartWall = disStartWall;
        cycleStartLevel = disStartLevel;
        cycleEstFullSotMs = -1;
        cycleEstChecked = false;
    }

    private void finishDischarge(long now) {
        if (!disOpen) {
            return;
        }
        disOpen = false;
        long endWall = Math.max(System.currentTimeMillis(), lastClosedSegEndWall);
        if (cycleStartWall > 0) {
            lastCycleStartWall = cycleStartWall;
            lastCycleEndWall = Math.max(cycleStartWall, endWall);
            lastCycleStartLevel = cycleStartLevel;
            lastCycleEndLevel = level;
            lastCycleEstFullSotMs = cycleEstFullSotMs;
        }
        db.insertDischarge(disStartWall, endWall, Math.max(0, now - disStartElapsed),
                Math.max(0, disStartLevel - level));
    }

    /** Locks BatteryX's pre-unplug Full SoT estimate onto the matching cycle once computed off the main thread. */
    synchronized void lockCycleEstimate(long expectedStartWall, long estFullSotMs, boolean checked) {
        if (expectedStartWall <= 0) {
            return;
        }
        boolean changed = false;
        if (disOpen && cycleStartWall == expectedStartWall && !cycleEstChecked) {
            cycleEstChecked = checked;
            if (estFullSotMs > 0) {
                cycleEstFullSotMs = estFullSotMs;
            }
            changed = true;
        } else if (!disOpen && lastCycleStartWall == expectedStartWall
                && lastCycleEstFullSotMs <= 0 && estFullSotMs > 0) {
            lastCycleEstFullSotMs = estFullSotMs;
            changed = true;
        }
        if (changed) {
            persist();
        }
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
        if (status == BatteryManager.BATTERY_STATUS_FULL) {
            meter.onFullStatus(ccStart);
        }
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
        chTaperMs = 0;
        chTaperCcBase = -1;
        chBypassHeld = false;
        chIdleSinceElapsed = NOT_REACHED;
        chLastCcMah = ccStart;
        chPairLevelAnchor = -1;
        chPairCcAnchor = -1;
        chPairMasAnchor = -1;
        lastCurveElapsed = -1;
        lastCurveLevel = -1;
    }

    private void markFull(String reason) {
        if (!chFullSeen) {
            chFullSeen = true;
            if (status == BatteryManager.BATTERY_STATUS_FULL || "timeout".equals(reason)) {
                meter.onFullStatus(chargeCounterMah());
            }
            logEvent("charge_terminated", "reason=" + reason + ";charged_mah=" + num(meter.mas / 3600.0, 1));
        }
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
     * Compares CHARGE_COUNTER rise against integrated CURRENT_NOW across at least 10% of active charging to detect
     * dual-cell hardware where CURRENT_NOW reports one cell or 2S pack current (half the mAh of CHARGE_COUNTER).
     */
    private void checkCellSpacePairing() {
        if (!currentValid || !currentReader.signKnown() || meter.deltaPct() < 2) {
            return;
        }
        double cc = chargeCounterMah();
        if (cc <= 0) {
            return;
        }
        if (chPairLevelAnchor < 0 || level < chPairLevelAnchor) {
            chPairLevelAnchor = level;
            chPairCcAnchor = cc;
            chPairMasAnchor = meter.mas;
            return;
        }
        int span = level - chPairLevelAnchor;
        double intMah = (meter.mas - chPairMasAnchor) / 3600.0;
        double ccDelta = cc - chPairCcAnchor;
        if (span >= 10 && intMah >= 150.0 && ccDelta > 100.0) {
            double ratio = ccDelta / intMah;
            int verdict = 0;
            if (ratio >= 1.75 && ratio <= 2.25) {
                verdict = 2;
            } else if (ratio >= 0.80 && ratio <= 1.25) {
                verdict = 1;
            }
            if (verdict != 0 && verdict != pairedCellScale) {
                pairedCellScale = verdict;
                settings.prefs().edit().putInt(PREF_PAIRED_CELL_SCALE, verdict).apply();
                logEvent("cell_scale", "scale=" + verdict + ";ratio=" + num(ratio, 2));
            }
        }
    }

    private Db.Charge finishCharge(long now) {
        if (!chargeActive) {
            return null;
        }
        chargeActive = false;
        Db.Charge ch = buildCharge(now, System.currentTimeMillis());
        storeCharge(ch);
        return ch;
    }

    private void storeCharge(Db.Charge ch) {
        if (ch.durMs >= 60_000 || ch.endLevel > ch.startLevel) {
            ch.tempC = tempReported ? db.chargingTempAvg(ch.start, ch.endLevel) : Double.NaN;
            db.insertCharge(ch);
        } else {
            db.deleteChargeSamples(ch.start); // too short to keep, and so is its curve
        }
        logEvent("charge_end", "from=" + ch.startLevel + ";to=" + ch.endLevel + ";mah=" + num(ch.mah, 1)
                + ";overcharge_mah=" + (ch.overchargeMah >= 0 ? num(ch.overchargeMah, 1) : "")
                + ";topoff_mah=" + num(meter.topOffMah, 1)
                + ";int_capacity_mah=" + num(ch.intCapacity, 1)
                + ";capacity_mah=" + num(ch.capacity, 1)
                + ";cc_start=" + num(ch.ccStartMah, 1) + ";cc_end=" + num(ch.ccEndMah, 1)
                + ";bypass_ms=" + ch.bypassMs + ";active_ms=" + ch.activeMs + ";covered_ms=" + ch.coveredMs
                + ";had_gap=" + meter.hadGap + ";cc_gap_mah=" + num(meter.ccGapFilledMah, 1)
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
        double hours = meter.countedMs / 3_600_000.0;
        ch.avgMa = hours > 0 ? ch.mah / hours : 0;
        ch.avgW = meter.countedMs > 0 ? chMws / meter.countedMs : 0;
        ch.peakMa = chPeakMa;
        ch.peakW = chPeakMw / 1000.0;
        ch.plug = chPlug;
        ch.edgeFrom = meter.startLevel;
        ch.edgeTo = meter.maxLevel;
        ch.edgeMah = meter.netMah();
        ch.activeMs = meter.activeMs;
        ch.coveredMs = meter.coveredMs;
        ch.edgeActiveMs = meter.activeMs;
        ch.edgeCoveredMs = meter.coveredMs;
        ch.terminated = chFullSeen;
        ch.gap = chGap;
        ch.bypassMs = meter.bypassMs;
        boolean halfScale = pairedCellScale == 2;
        ChargeMeter.ReconcileResult res = meter.reconcile(designMah(), halfScale, isChargeCounterSocDerived(),
                halfScale ? 2 : 1, chargeCounterMah());
        ch.intCapacity = res.integrationCapacityMah;
        ch.ccStartMah = meter.ccStartMah;
        ch.ccEndMah = res.ccUsedEndMah > 0 ? res.ccUsedEndMah : meter.ccLastMah;
        ch.capacity = chGap ? -1 : res.finalCapacityMah;
        ch.fullDetected = ch.endLevel >= 100;
        ch.overchargeMah = ch100Mas >= 0 ? Math.max(0.0, (meter.mas - ch100Mas) / 3600.0) : -1.0;
        return ch;
    }

    // ---------------------------------------------------------------- persistence

    /** Saves the open segment, discharge and live charge so a process restart loses at most one interval. */
    synchronized void persist() {
        try {
            long now = SystemClock.elapsedRealtime();
            JSONObject o = new JSONObject();
            o.put("wall", System.currentTimeMillis());
            o.put("level", level);
            if (segOpen) {
                JSONObject s = new JSONObject();
                s.put("screenOn", segScreenOn);
                s.put("start", segStartWall);
                s.put("durMs", now - segStartElapsed);
                s.put("sleepMs", liveSegSleepMs(now));
                s.put("ms", segMs);
                s.put("mas", segMas);
                s.put("pct", segPct);
                s.put("cc", segCcStartMah);
                o.put("seg", s);
            }
            if (disOpen) {
                JSONObject d = new JSONObject();
                d.put("start", disStartWall);
                d.put("elapsed", now - disStartElapsed);
                d.put("startLevel", disStartLevel);
                if (cycleStartWall > 0) {
                    d.put("cycleStart", cycleStartWall);
                    d.put("cycleStartLevel", cycleStartLevel);
                    d.put("cycleEstFullSotMs", cycleEstFullSotMs);
                    d.put("cycleEstChecked", cycleEstChecked);
                }
                o.put("dis", d);
            }
            if (lastCycleStartWall > 0 && lastCycleEndWall >= lastCycleStartWall) {
                JSONObject lc = new JSONObject();
                lc.put("start", lastCycleStartWall);
                lc.put("end", lastCycleEndWall);
                lc.put("startLevel", lastCycleStartLevel);
                lc.put("endLevel", lastCycleEndLevel);
                lc.put("estFullSotMs", lastCycleEstFullSotMs);
                o.put("lastCycle", lc);
            }
            if (chargeActive) {
                JSONObject c = new JSONObject();
                c.put("start", chStartWall);
                c.put("elapsed", now - chStartElapsed);
                c.put("startLevel", chStartLevel);
                c.put("lastLevel", chLastLevel);
                c.put("peakLevel", chPeakLevel);
                c.put("levelDropped", chLevelDropped);
                c.put("mas", meter.mas);
                c.put("mws", chMws);
                c.put("counted", meter.countedMs);
                c.put("active", meter.activeMs);
                c.put("covered", meter.coveredMs);
                c.put("peakMa", chPeakMa);
                c.put("peakMw", chPeakMw);
                if (!Double.isNaN(chStartTempC)) {
                    c.put("startTempC", chStartTempC);
                }
                // Saved as time since reached, which is never negative, so -1 can mean not reached here.
                c.put("t80", ch80Elapsed != NOT_REACHED ? now - ch80Elapsed : -1);
                c.put("t100", ch100Elapsed != NOT_REACHED ? now - ch100Elapsed : -1);
                c.put("mas100", ch100Mas);
                c.put("gap", chGap);
                c.put("plug", chPlug);
                c.put("full", chFullSeen);
                c.put("mStartLevel", meter.startLevel);
                c.put("mMaxLevel", meter.maxLevel);
                c.put("mScreenOnMah", meter.screenOnMah);
                c.put("mScreenOffMah", meter.screenOffMah);
                c.put("mScreenOnMs", meter.screenOnMs);
                c.put("mScreenOffMs", meter.screenOffMs);
                c.put("mFullStatus", meter.fullStatusSeen);
                c.put("mTopOffMah", meter.topOffMah);
                c.put("mBypassMs", meter.bypassMs);
                c.put("mHadGap", meter.hadGap);
                c.put("mCcStart", meter.ccStartMah);
                c.put("mCcLast", meter.ccLastMah);
                c.put("mCcMax", meter.ccMaxMah);
                c.put("mCcAtFull", meter.ccAtFullMah);
                c.put("mCcDropped", meter.ccDropped);
                c.put("mCcGapFilled", meter.ccGapFilledMah);
                o.put("charge", c);
            }
            live.edit()
                    .putString(PREF_LIVE, o.toString())
                    .putString(PREF_GAUGE_TRACKER, gaugeTracker.toJson())
                    .apply();
        } catch (JSONException ignored) {
            // Retried on the next persist.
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
            long gapMs = Math.max(0, nowWall - savedWall);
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
                if (seg.durMs >= 1000 || seg.pct != 0) {
                    db.insertSegment(seg);
                }
            }
            JSONObject lc = o.optJSONObject("lastCycle");
            if (lc != null) {
                long lcStart = lc.optLong("start", -1);
                long lcEnd = lc.optLong("end", -1);
                if (lcStart > 0 && lcEnd >= lcStart) {
                    lastCycleStartWall = lcStart;
                    lastCycleEndWall = lcEnd;
                    lastCycleStartLevel = lc.optInt("startLevel", -1);
                    lastCycleEndLevel = lc.optInt("endLevel", -1);
                    lastCycleEstFullSotMs = lc.optLong("estFullSotMs", -1);
                }
            }
            JSONObject d = o.optJSONObject("dis");
            if (d != null) {
                dischargeKnown = true;
                long start = d.optLong("start", savedWall);
                long elapsed = Math.max(0, d.optLong("elapsed", 0));
                int startLevel = d.optInt("startLevel", level);
                long cStart = d.optLong("cycleStart", start);
                int cStartLevel = d.optInt("cycleStartLevel", startLevel);
                long cEstMs = d.optLong("cycleEstFullSotMs", -1);
                boolean cEstChecked = d.optBoolean("cycleEstChecked", cEstMs > 0);
                if (nowPlugged) {
                    // Plugged in while BatteryX wasn't running: the stretch ended around the last save.
                    int endLevel = o.optInt("level", level);
                    if (cStart > 0) {
                        lastCycleStartWall = cStart;
                        lastCycleEndWall = Math.max(cStart, savedWall);
                        lastCycleStartLevel = cStartLevel;
                        lastCycleEndLevel = endLevel;
                        lastCycleEstFullSotMs = cEstMs;
                    }
                    db.insertDischarge(start, savedWall, elapsed, Math.max(0, startLevel - endLevel));
                } else {
                    disOpen = true;
                    disStartWall = start;
                    disStartLevel = startLevel;
                    disStartElapsed = now - elapsed - gapMs;
                    cycleStartWall = cStart;
                    cycleStartLevel = cStartLevel;
                    cycleEstFullSotMs = cEstMs;
                    cycleEstChecked = cEstChecked;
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
                meter.start(c.optInt("mStartLevel", chStartLevel), c.optDouble("mCcStart", -1));
                meter.mas = c.optDouble("mas", 0);
                chMws = c.optDouble("mws", 0);
                meter.countedMs = c.optLong("counted", 0);
                meter.activeMs = c.optLong("active", 0);
                meter.coveredMs = c.optLong("covered", 0);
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
                meter.maxLevel = Math.max(chPeakLevel, c.optInt("mMaxLevel", chLastLevel));
                meter.currentLevel = chLastLevel;
                double savedOnMah = c.optDouble("mScreenOnMah", -1);
                double savedOffMah = c.optDouble("mScreenOffMah", -1);
                if (savedOnMah >= 0 || savedOffMah >= 0) {
                    meter.screenOnMah = Math.max(0, savedOnMah);
                    meter.screenOffMah = Math.max(0, savedOffMah);
                } else {
                    // Migrating an in-flight legacy live charge snapshot cleanly into full-span totals.
                    meter.screenOffMah = Math.max(0, meter.mas / 3600.0);
                }
                meter.screenOnMs = c.optLong("mScreenOnMs", 0);
                meter.screenOffMs = c.optLong("mScreenOffMs", meter.activeMs);
                meter.fullStatusSeen = c.optBoolean("mFullStatus", chFullSeen);
                meter.topOffMah = c.optDouble("mTopOffMah", 0);
                meter.bypassMs = c.optLong("mBypassMs", 0);
                meter.hadGap = c.optBoolean("mHadGap", false);
                meter.ccLastMah = c.optDouble("mCcLast", meter.ccStartMah);
                meter.ccMaxMah = Math.max(meter.ccLastMah, c.optDouble("mCcMax", meter.ccLastMah));
                meter.ccAtFullMah = c.optDouble("mCcAtFull", -1);
                meter.ccDropped = c.optBoolean("mCcDropped", false);
                meter.ccGapFilledMah = c.optDouble("mCcGapFilled", 0);
                meter.resume();
                chTaperMs = 0;
                emaMa = Double.NaN;
                emaLastElapsed = NOT_REACHED;
                if (!nowPlugged || level < chLastLevel) {
                    chargeActive = false;
                    storeCharge(buildCharge(now - gapMs, savedWall));
                } else if (!chFullSeen) {
                    double ccNowRestore = chargeCounterMah();
                    if (gapMs > CHARGE_GAP_MS) {
                        if (!chargeStalled() || level != chLastLevel) {
                            chGap = true;
                        }
                    } else if (gapMs > ChargeMeter.MAX_TICK_GAP_MS && measuringCharge()) {
                        boolean halfScale = pairedCellScale == 2;
                        meter.onRestartGap(gapMs, chLastLevel, level, meter.ccLastMah, ccNowRestore,
                                designMah(), halfScale, isChargeCounterSocDerived(), halfScale ? 2 : 1);
                        meter.activeMs += gapMs;
                    } else if (gapMs > 0 && measuringCharge()) {
                        meter.activeMs += gapMs;
                    }
                    meter.recordCc(ccNowRestore);
                    if (status == BatteryManager.BATTERY_STATUS_FULL) {
                        meter.onFullStatus(ccNowRestore);
                    }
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
                    if (lastCycleStartWall <= 0) {
                        lastCycleStartWall = trailing[0];
                        lastCycleEndWall = Math.max(trailing[0], trailing[1]);
                        lastCycleStartLevel = -1;
                        lastCycleEndLevel = -1;
                        lastCycleEstFullSotMs = -1;
                    }
                    db.insertDischarge(trailing[0], trailing[1], Math.max(0, trailing[1] - trailing[0]), trailing[2]);
                } else {
                    disOpen = true;
                    disStartWall = trailing[0];
                    disStartLevel = Math.min(100, level + (int) trailing[2]);
                    disStartElapsed = now - Math.max(0, nowWall - trailing[0]);
                    cycleStartWall = disStartWall;
                    cycleStartLevel = disStartLevel;
                    cycleEstFullSotMs = -1;
                    cycleEstChecked = false;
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
