package com.batteryx;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.hardware.display.DisplayManager;
import android.media.AudioAttributes;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.view.Display;

/**
 * Foreground service feeding the engine. Ticks every 1 s while a charge is being measured under a partial wake
 * lock, every 2 s while unplugged with the screen on, and every 10 s otherwise without a wake lock so deep sleep
 * shows up as gaps. Also powers the strictly opt-in live status bar notification, charge limit alarm, and
 * overheat alert.
 */
public final class MonitorService extends Service {
    private static final String CH_SERVICE = "service";
    private static final String CH_LIVE = "live_status";
    private static final String CH_CHARGE_ALARM_LEGACY = "charge_alarm";
    private static final String CH_CHARGE_ALARM = "charge_alarm_v2";
    private static final String CH_OVERHEAT = "overheat_alert";
    private static final String ALARM_PREFS = "batteryx_live";
    private static final String PREF_ALARM_START = "alarm_fired_start";
    private static final String PREF_ALARM_LIMIT = "alarm_fired_limit";

    private static final int ID_ONGOING = 1;
    private static final int ID_CHARGE_ALARM = 2;
    private static final int ID_OVERHEAT = 3;

    static final String ACTION_STOP_ALARM = "com.batteryx.STOP_ALARM";
    static final String ACTION_REFRESH_NOTIF = "com.batteryx.REFRESH_NOTIF";

    /** A measured charge is saved often (a longer restart gap voids it); everything else less often. */
    private static final long PERSIST_CHARGE_MS = 15_000L;
    private static final long PERSIST_MS = 120_000L;
    private static final long WAKE_LOCK_MS = 6 * 60 * 60 * 1000L;
    private static final long TICK_SCREEN_ON_MS = 2000L;
    private static final long TICK_CHARGING_MS = 1000L;
    private static final long TICK_IDLE_MS = 10_000L;
    private static final long LIVE_NOTIF_REFRESH_MS = 15_000L;
    private static final long ALARM_AUTO_STOP_MS = 30_000L;
    private static final long OVERHEAT_COOLDOWN_MS = 15 * 60_000L;
    private static final double OVERHEAT_HYSTERESIS_C = 2.0;
    private static final IntentFilter BATTERY_FILTER = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);

    private static volatile boolean running;
    private static volatile MonitorService activeService;

    private final Object wakeLockGuard = new Object();
    private final Object alarmLock = new Object();
    private volatile Engine engine;
    private ScreenState screen;
    private DisplayManager displayManager;
    private HandlerThread thread;
    private volatile Handler handler;
    private volatile boolean initialized;
    private PowerManager.WakeLock chargeWakeLock;
    private Ringtone activeRingtone;
    private long lastPersist;
    private long lastLiveNotifElapsed = -1;
    private boolean lastLiveNotifEnabled;
    private int lastNotifLevel = -1;
    private int lastNotifPlugged = -1;
    private boolean chargeLimitFired;
    private int lastChargeLimitPct = -1;
    private long firedChargeStartWall = -1;
    private int firedChargeLimitPct = -1;
    private boolean overheatFired;
    private long lastOverheatElapsed = -1;

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, MonitorService.class));
        } catch (RuntimeException ignored) {
            // Background start restrictions; the boot receiver or next launch starts it.
        }
    }

    /** Refreshes the ongoing notification immediately (e.g. after toggling Live status notification in Settings). */
    static void refreshNotification(Context context) {
        MonitorService svc = activeService;
        if (!running || svc == null) {
            return;
        }
        Handler h = svc.handler;
        if (h != null) {
            h.post(new Runnable() {
                @Override
                public void run() {
                    if (running) {
                        svc.updateLiveNotification(SystemClock.elapsedRealtime(), true);
                        svc.checkAlerts(SystemClock.elapsedRealtime());
                    }
                }
            });
        }
    }

    /** Silences any active charge-limit alarm ringtone and clears the alarm notification. */
    static void stopAlarm(Context context) {
        MonitorService svc = activeService;
        if (svc != null) {
            svc.stopAlarmAudio();
        }
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(ID_CHARGE_ALARM);
            }
        } catch (RuntimeException ignored) {
            // Ignore if notifications are unavailable.
        }
    }

    /** True while the measuring service is alive. */
    static boolean isRunning() {
        return running;
    }

    private final Runnable stopAlarmTimeout = new Runnable() {
        @Override
        public void run() {
            stopAlarmAudio();
        }
    };

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            Engine eng = engine;
            if (!running || eng == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long nowUptime = SystemClock.uptimeMillis();
            if (eng.needsStickyPoll(nowUptime)) {
                try {
                    eng.onStickyPoll(registerReceiver(null, BATTERY_FILTER), now, nowUptime);
                } catch (RuntimeException ignored) {
                    // Sticky lookup failed on restricted ROM; rely on live receiver.
                }
            }
            boolean on = screen.isOn();
            eng.onScreenState(on, now);
            eng.tick(now);
            boolean measuring = eng.measuringCharge();
            updateWakeLock(false, measuring);
            checkAlerts(now);
            updateLiveNotification(now, false);
            if (now - lastPersist >= (measuring ? PERSIST_CHARGE_MS : PERSIST_MS)) {
                eng.persist();
                lastPersist = now;
            }
            if (running) {
                Handler h = handler;
                if (h != null) {
                    h.postDelayed(this, measuring ? TICK_CHARGING_MS : on ? TICK_SCREEN_ON_MS : TICK_IDLE_MS);
                }
            }
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            Engine eng = engine;
            if (!running || eng == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            String action = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                boolean wasMeasuring = eng.measuringCharge();
                eng.onBatteryChanged(intent, now);
                boolean nowMeasuring = eng.measuringCharge();
                updateWakeLock(true, nowMeasuring);
                // Immediately reschedule tick on plug-in or charge resume so initial fast-charge current isn't delayed 10s.
                if (!wasMeasuring && nowMeasuring) {
                    Handler h = handler;
                    if (h != null) {
                        h.removeCallbacks(tick);
                        h.post(tick);
                    }
                }
                checkAlerts(now);
                updateLiveNotification(now, false);
            } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) {
                onDisplayTransition(now);
            } else if (Intent.ACTION_SHUTDOWN.equals(action)) {
                eng.persistSync();
            }
        }
    };

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (running && displayId == Display.DEFAULT_DISPLAY) {
                onDisplayTransition(SystemClock.elapsedRealtime());
            }
        }
    };

    private void onDisplayTransition(long now) {
        Engine eng = engine;
        if (eng == null) {
            return;
        }
        boolean on = screen.isOn();
        if (on != eng.screenOn) {
            eng.onScreenState(on, now);
            Handler h = handler;
            if (h != null) {
                h.removeCallbacks(tick);
                h.post(tick);
            }
        }
    }

    private boolean receiverRegistered;

    /** Promotes immediately using a lightweight placeholder with zero DB/Engine work on the main thread. */
    private boolean promotePlaceholder() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannels(this, nm);
        Notification n = buildPlaceholder(this);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID_ONGOING, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(ID_ONGOING, n);
            }
            return true;
        } catch (RuntimeException e) {
            stopSelf();
            return false;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        // Enter foreground immediately before touching SQLite/Engine so DB upgrades can never trigger FGS timeouts.
        if (!promotePlaceholder()) {
            return;
        }
        screen = new ScreenState(this);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            chargeWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "batteryx:charging");
            chargeWakeLock.setReferenceCounted(false);
        }

        thread = new HandlerThread("batteryx-monitor");
        thread.start();
        handler = new Handler(thread.getLooper());
        synchronized (wakeLockGuard) {
            running = true;
        }
        initialized = true;
        activeService = this;

        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SHUTDOWN);
        if (Build.VERSION.SDK_INT >= 33) {
            // Must be EXPORTED: Android 13 denies the protected sticky BATTERY_CHANGED broadcast to
            // NOT_EXPORTED receivers because it is sent without a caller uid.
            registerReceiver(receiver, filter, null, handler, Context.RECEIVER_EXPORTED);
        } else {
            registerReceiver(receiver, filter, null, handler);
        }
        receiverRegistered = true;
        displayManager = (DisplayManager) getSystemService(Context.DISPLAY_SERVICE);
        if (displayManager != null) {
            displayManager.registerDisplayListener(displayListener, handler);
        }

        // Initialize Engine (including any DB schema upgrade) off the main thread on the monitor HandlerThread.
        handler.post(new Runnable() {
            @Override
            public void run() {
                if (!running) {
                    return;
                }
                Engine eng = Engine.get(MonitorService.this);
                engine = eng;
                eng.logServiceStart();
                lastLiveNotifEnabled = eng.settings.liveNotif();
                lastChargeLimitPct = eng.settings.chargeLimitPct();
                SharedPreferences ap = getSharedPreferences(ALARM_PREFS, Context.MODE_PRIVATE);
                firedChargeStartWall = ap.getLong(PREF_ALARM_START, -1L);
                firedChargeLimitPct = ap.getInt(PREF_ALARM_LIMIT, -1);
                updateWakeLock(true, eng.measuringCharge());
                if (lastLiveNotifEnabled) {
                    updateLiveNotification(SystemClock.elapsedRealtime(), true);
                }
                handler.post(tick);
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_ALARM.equals(action)) {
            stopAlarm(this);
            if (!initialized || !running) {
                stopSelf();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }
        if (!initialized) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_REFRESH_NOTIF.equals(action)) {
            refreshNotification(this);
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopAlarmAudio();
        synchronized (wakeLockGuard) {
            running = false;
            if (chargeWakeLock != null && chargeWakeLock.isHeld()) {
                chargeWakeLock.release();
            }
        }
        if (activeService == this) {
            activeService = null;
        }
        if (displayManager != null) {
            displayManager.unregisterDisplayListener(displayListener);
        }
        if (receiverRegistered) {
            receiverRegistered = false;
            try {
                unregisterReceiver(receiver);
            } catch (IllegalArgumentException ignored) {
                // Already unregistered.
            }
        }
        Handler h = handler;
        if (h != null) {
            h.removeCallbacksAndMessages(null);
        }
        if (thread != null) {
            thread.quitSafely();
        }
        Engine eng = engine;
        if (eng != null) {
            eng.persistSync();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- opt-in notifications & alarms

    private void updateLiveNotification(long now, boolean force) {
        Engine eng = engine;
        if (eng == null) {
            return;
        }
        boolean enabled = eng.settings.liveNotif();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        if (!enabled) {
            if (lastLiveNotifEnabled || force) {
                lastLiveNotifEnabled = false;
                try {
                    nm.notify(ID_ONGOING, buildPlaceholder(this));
                } catch (RuntimeException ignored) {
                    // Notifications suppressed.
                }
            }
            return;
        }
        int curLvl;
        int curPlug;
        synchronized (eng) {
            curLvl = eng.level;
            curPlug = eng.plugged;
        }
        boolean toggledOn = !lastLiveNotifEnabled;
        boolean stateChanged = curLvl != lastNotifLevel || curPlug != lastNotifPlugged;
        boolean elapsedDue = lastLiveNotifElapsed < 0 || now - lastLiveNotifElapsed >= LIVE_NOTIF_REFRESH_MS;
        if (!force && !toggledOn && !stateChanged && !elapsedDue) {
            return;
        }
        Snapshot s = Stats.compute(eng);
        lastLiveNotifEnabled = true;
        lastLiveNotifElapsed = now;
        lastNotifLevel = curLvl;
        lastNotifPlugged = curPlug;
        try {
            nm.notify(ID_ONGOING, buildLiveNotification(this, s, eng.settings.fahrenheit()));
        } catch (RuntimeException ignored) {
            // Notifications suppressed or permission revoked.
        }
    }

    private void checkAlerts(long now) {
        Engine eng = engine;
        if (eng == null) {
            return;
        }
        int limit = eng.settings.chargeLimitPct();
        int maxC = eng.settings.overheatAlertC();
        boolean charging;
        int level;
        int startLevel;
        long chStartWall;
        boolean tempReported;
        double tempC;
        synchronized (eng) {
            charging = eng.plugged != 0;
            level = eng.level;
            startLevel = eng.chStartLevel;
            chStartWall = eng.chStartWall;
            tempReported = eng.tempReported;
            tempC = eng.tempDeciC / 10.0;
        }

        // 1. Charge limit ringing alarm
        if (!charging || limit <= 0) {
            if (chargeLimitFired) {
                chargeLimitFired = false;
                stopAlarm(this);
            }
            lastChargeLimitPct = limit;
        } else {
            if (limit != lastChargeLimitPct) {
                lastChargeLimitPct = limit;
                if (level < limit) {
                    // User raised limit above current level: stop any active alarm and arm for upward crossing.
                    chargeLimitFired = false;
                    stopAlarm(this);
                } else {
                    // User stepped limit while already at or above it: don't blast alarm mid-adjustment.
                    chargeLimitFired = true;
                }
            }
            boolean alreadyFiredThisSession = chStartWall > 0
                    && chStartWall == firedChargeStartWall && limit == firedChargeLimitPct;
            if (!chargeLimitFired && !alreadyFiredThisSession && level >= limit
                    && (startLevel < limit || level > startLevel)) {
                chargeLimitFired = true;
                firedChargeStartWall = chStartWall;
                firedChargeLimitPct = limit;
                getSharedPreferences(ALARM_PREFS, Context.MODE_PRIVATE).edit()
                        .putLong(PREF_ALARM_START, chStartWall)
                        .putInt(PREF_ALARM_LIMIT, limit)
                        .apply();
                fireChargeLimitAlarm(level, limit);
            }
        }

        // 2. Overheat alert (with 2°C hysteresis + 15-min cooldown)
        if (maxC <= 0) {
            if (overheatFired) {
                overheatFired = false;
                cancelNotification(ID_OVERHEAT);
            }
        } else if (tempReported) {
            if (overheatFired && tempC <= maxC - OVERHEAT_HYSTERESIS_C) {
                overheatFired = false;
            }
            if (!overheatFired && tempC >= maxC
                    && (lastOverheatElapsed < 0 || now - lastOverheatElapsed >= OVERHEAT_COOLDOWN_MS)) {
                overheatFired = true;
                lastOverheatElapsed = now;
                fireOverheatAlert(tempC, maxC);
            }
        }
    }

    private void fireChargeLimitAlarm(int level, int limit) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        boolean allowAudio = true;
        if (nm != null) {
            if (!nm.areNotificationsEnabled()) {
                allowAudio = false;
            } else {
                NotificationChannel ch = nm.getNotificationChannel(CH_CHARGE_ALARM);
                if (ch != null && ch.getImportance() == NotificationManager.IMPORTANCE_NONE) {
                    allowAudio = false;
                }
            }
            Intent openIntent = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(this, 10, openIntent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            // Use a BroadcastReceiver PendingIntent so tapping/swiping never throws BackgroundServiceStartNotAllowedException.
            Intent stopIntent = new Intent(this, AlarmStopReceiver.class).setAction(ACTION_STOP_ALARM);
            PendingIntent stopPi = PendingIntent.getBroadcast(this, 11, stopIntent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

            Notification.Action stopAction = new Notification.Action.Builder(
                    null, getString(R.string.notif_stop_alarm), stopPi).build();
            Notification n = new Notification.Builder(this, CH_CHARGE_ALARM)
                    .setSmallIcon(R.drawable.ic_stat)
                    .setContentTitle(getString(R.string.notif_charge_limit_title, Fmt.pct(limit)))
                    .setContentText(getString(R.string.notif_charge_limit_body, Fmt.pct(level)))
                    .setContentIntent(openPi)
                    .setDeleteIntent(stopPi)
                    .addAction(stopAction)
                    .setCategory(Notification.CATEGORY_ALARM)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setAutoCancel(true)
                    .build();
            try {
                nm.notify(ID_CHARGE_ALARM, n);
            } catch (RuntimeException ignored) {
                // Notification posting restricted.
            }
        }
        if (allowAudio) {
            startAlarmAudio();
        }
    }

    @SuppressWarnings("deprecation")
    private Vibrator getVibrator() {
        if (Build.VERSION.SDK_INT >= 31) {
            VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
            return vm != null ? vm.getDefaultVibrator() : null;
        }
        return (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
    }

    private void startAlarmAudio() {
        stopAlarmAudio();
        try {
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (uri == null) {
                uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            }
            if (uri == null) {
                uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            }
            if (uri != null) {
                Ringtone r = RingtoneManager.getRingtone(this, uri);
                if (r != null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_ALARM)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build();
                    r.setAudioAttributes(attrs);
                    if (Build.VERSION.SDK_INT >= 28) {
                        r.setLooping(true);
                    }
                    synchronized (alarmLock) {
                        activeRingtone = r;
                    }
                    r.play();
                }
            }
        } catch (Exception ignored) {
            // Audio device unavailable.
        }
        try {
            Vibrator vib = getVibrator();
            if (vib != null && vib.hasVibrator()) {
                VibrationEffect effect = VibrationEffect.createWaveform(
                        new long[]{0, 450, 300, 450, 300, 450}, -1);
                if (Build.VERSION.SDK_INT >= 33) {
                    VibrationAttributes vAttrs = new VibrationAttributes.Builder()
                            .setUsage(VibrationAttributes.USAGE_ALARM)
                            .build();
                    vib.vibrate(effect, vAttrs);
                } else {
                    vib.vibrate(effect);
                }
            }
        } catch (Exception ignored) {
            // Ignore vibrator restriction.
        }
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(stopAlarmTimeout);
            h.postDelayed(stopAlarmTimeout, ALARM_AUTO_STOP_MS);
        }
    }

    private void stopAlarmAudio() {
        Handler h = handler;
        if (h != null) {
            h.removeCallbacks(stopAlarmTimeout);
        }
        Ringtone r;
        synchronized (alarmLock) {
            r = activeRingtone;
            activeRingtone = null;
        }
        if (r != null) {
            try {
                if (r.isPlaying()) {
                    r.stop();
                }
            } catch (Exception ignored) {
                // Already stopped.
            }
        }
        try {
            Vibrator vib = getVibrator();
            if (vib != null) {
                vib.cancel();
            }
        } catch (Exception ignored) {
            // Ignore.
        }
    }

    private void fireOverheatAlert(double tempC, int limitC) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Engine eng = engine;
        if (nm == null || eng == null) {
            return;
        }
        boolean f = eng.settings.fahrenheit();
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 12, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_OVERHEAT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_overheat_title, Fmt.temp(tempC, f)))
                .setContentText(getString(R.string.notif_overheat_body, Fmt.tempLimit(limitC, f)))
                .setContentIntent(openPi)
                .setCategory(Notification.CATEGORY_STATUS)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .build();
        try {
            nm.notify(ID_OVERHEAT, n);
        } catch (RuntimeException ignored) {
            // Notifications suppressed.
        }
    }

    private void cancelNotification(int id) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.cancel(id);
            }
        } catch (RuntimeException ignored) {
            // Ignore.
        }
    }

    /**
     * Holds the CPU awake only while a charge is being measured. Synchronised with shutdown so an in-flight
     * tick can never re-acquire the lock after {@link #onDestroy()} releases it.
     */
    private void updateWakeLock(boolean rearm, boolean measuring) {
        synchronized (wakeLockGuard) {
            if (chargeWakeLock == null) {
                return;
            }
            if (!running) {
                if (chargeWakeLock.isHeld()) {
                    chargeWakeLock.release();
                }
                return;
            }
            if (measuring) {
                if (rearm || !chargeWakeLock.isHeld()) {
                    chargeWakeLock.acquire(WAKE_LOCK_MS);
                }
            } else if (chargeWakeLock.isHeld()) {
                chargeWakeLock.release();
            }
        }
    }

    /** Creates all notification channels once on service startup (avoiding 15 s Binder IPC churn). */
    private static void ensureChannels(Context context, NotificationManager nm) {
        if (nm == null) {
            return;
        }
        NotificationChannel service = new NotificationChannel(CH_SERVICE, context.getString(R.string.ch_service),
                NotificationManager.IMPORTANCE_MIN);
        service.setShowBadge(false);
        service.setSound(null, null);
        service.enableVibration(false);
        service.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
        nm.createNotificationChannel(service);

        NotificationChannel live = new NotificationChannel(CH_LIVE, context.getString(R.string.ch_live),
                NotificationManager.IMPORTANCE_LOW);
        live.setShowBadge(false);
        live.setSound(null, null);
        live.enableVibration(false);
        live.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        nm.createNotificationChannel(live);

        // Silent high-priority channel so looping Ringtone + Vibrator(USAGE_ALARM) don't double-ring.
        nm.deleteNotificationChannel(CH_CHARGE_ALARM_LEGACY);
        NotificationChannel alarm = new NotificationChannel(CH_CHARGE_ALARM, context.getString(R.string.ch_charge_alarm),
                NotificationManager.IMPORTANCE_HIGH);
        alarm.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        alarm.setSound(null, null);
        alarm.enableVibration(false);
        nm.createNotificationChannel(alarm);

        NotificationChannel overheat = new NotificationChannel(CH_OVERHEAT, context.getString(R.string.ch_overheat),
                NotificationManager.IMPORTANCE_HIGH);
        overheat.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        overheat.enableVibration(true);
        nm.createNotificationChannel(overheat);
    }

    private static PendingIntent openMainPendingIntent(Context context, int requestCode) {
        Intent i = new Intent(context, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(context, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** The fixed notification a foreground service must carry when live status is off: silent, minimised, hidden. */
    private static Notification buildPlaceholder(Context context) {
        return new Notification.Builder(context, CH_SERVICE)
                .setContentTitle(context.getString(R.string.n_measuring))
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(openMainPendingIntent(context, 0))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    /** Opt-in compact ongoing live status bar notification showing live power, temp, phase, and SoT/ETA. */
    private static Notification buildLiveNotification(Context context, Snapshot s, boolean f) {
        String title;
        String body;
        if (s == null || !s.haveBattery) {
            title = context.getString(R.string.n_measuring);
            body = context.getString(R.string.measuring);
        } else if (s.charging) {
            StringBuilder t = new StringBuilder(Fmt.pct(s.level));
            t.append(" · ").append(chargePhaseShort(context, s.chargePhase));
            if (!Double.isNaN(s.liveWatts) && s.liveWatts > 0.1) {
                t.append(" · ").append(Fmt.signedWatts(s.liveWatts));
            }
            title = t.toString();

            StringBuilder b = new StringBuilder();
            if (!Double.isNaN(s.liveMa)) {
                b.append(Fmt.signedMa(s.liveMa));
            }
            if (s.tempReported) {
                if (b.length() > 0) {
                    b.append(" · ");
                }
                b.append(Fmt.temp(s.tempC, f));
                if (!Double.isNaN(s.chargeTempRiseC) && Math.abs(s.chargeTempRiseC) >= 0.1) {
                    b.append(" (").append(Fmt.tempDelta(s.chargeTempRiseC, f)).append(')');
                }
            }
            if (s.chargeEtaMs > 0 && !s.chargeFull && !s.chargeStalled) {
                if (b.length() > 0) {
                    b.append(" · ");
                }
                b.append(context.getString(R.string.to_full, Fmt.duration(s.chargeEtaMs)));
            }
            body = b.length() > 0 ? b.toString() : context.getString(R.string.status_charging);
        } else {
            StringBuilder t = new StringBuilder(Fmt.pct(s.level));
            if (s.sotEtaMs >= 0) {
                t.append(" · ").append(Fmt.duration(s.sotEtaMs)).append(' ').append(context.getString(R.string.dm_sot_short));
            } else {
                t.append(" · ").append(context.getString(R.string.learning));
            }
            if (s.tempReported) {
                t.append(" · ").append(Fmt.temp(s.tempC, f));
            }
            title = t.toString();

            StringBuilder b = new StringBuilder();
            if (!Double.isNaN(s.liveMa)) {
                b.append(Fmt.signedMa(s.liveMa));
            }
            if (!Double.isNaN(s.pctPerHour)) {
                if (b.length() > 0) {
                    b.append(" · ");
                }
                b.append("On ").append(Fmt.pctPerHour(s.pctPerHour, 1));
            }
            if (!Double.isNaN(s.offPctPerHour)) {
                if (b.length() > 0) {
                    b.append(" · ");
                }
                b.append("Off ").append(Fmt.pctPerHour(s.offPctPerHour, 2));
            }
            body = b.length() > 0 ? b.toString() : context.getString(R.string.measuring);
        }
        return new Notification.Builder(context, CH_LIVE)
                .setContentTitle(title)
                .setContentText(body)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(openMainPendingIntent(context, 1))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private static String chargePhaseShort(Context context, int phase) {
        switch (phase) {
            case Calc.CHARGE_PHASE_FAST_CC:
                return context.getString(R.string.phase_fast_cc);
            case Calc.CHARGE_PHASE_CV_TAPER:
                return context.getString(R.string.phase_cv_taper);
            case Calc.CHARGE_PHASE_THERMAL:
                return context.getString(R.string.phase_thermal);
            case Calc.CHARGE_PHASE_BYPASS:
                return context.getString(R.string.phase_bypass);
            case Calc.CHARGE_PHASE_FULL:
                return context.getString(R.string.phase_full);
            default:
                return context.getString(R.string.status_charging);
        }
    }
}
