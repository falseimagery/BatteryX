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
import android.os.VibrationEffect;
import android.os.Vibrator;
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
    private static final String CH_CHARGE_ALARM = "charge_alarm";
    private static final String CH_OVERHEAT = "overheat_alert";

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
    private Engine engine;
    private ScreenState screen;
    private DisplayManager displayManager;
    private HandlerThread thread;
    private Handler handler;
    private PowerManager.WakeLock chargeWakeLock;
    private Ringtone activeRingtone;
    private long lastPersist;
    private long lastLiveNotifElapsed = -1;
    private boolean lastLiveNotifEnabled;
    private int lastNotifLevel = -1;
    private int lastNotifPlugged = -1;
    private int lastNotifPhase = -1;
    private boolean chargeLimitFired;
    private int lastChargeLimitPct = -1;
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
            if (!running) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long nowUptime = SystemClock.uptimeMillis();
            if (engine.needsStickyPoll(nowUptime)) {
                try {
                    engine.onStickyPoll(registerReceiver(null, BATTERY_FILTER), now, nowUptime);
                } catch (RuntimeException ignored) {
                    // Sticky lookup failed on restricted ROM; rely on live receiver.
                }
            }
            boolean on = screen.isOn();
            engine.onScreenState(on, now);
            engine.tick(now);
            boolean measuring = engine.measuringCharge();
            updateWakeLock(false, measuring);
            checkAlerts(now);
            updateLiveNotification(now, false);
            if (now - lastPersist >= (measuring ? PERSIST_CHARGE_MS : PERSIST_MS)) {
                engine.persist();
                lastPersist = now;
            }
            if (running) {
                handler.postDelayed(this, measuring ? TICK_CHARGING_MS : on ? TICK_SCREEN_ON_MS : TICK_IDLE_MS);
            }
        }
    };

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!running) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            String action = intent.getAction();
            if (Intent.ACTION_BATTERY_CHANGED.equals(action)) {
                engine.onBatteryChanged(intent, now);
                updateWakeLock(true, engine.measuringCharge());
                checkAlerts(now);
                updateLiveNotification(now, false);
            } else if (Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) {
                onDisplayTransition(now);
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
        boolean on = screen.isOn();
        if (on != engine.screenOn) {
            engine.onScreenState(on, now);
            handler.removeCallbacks(tick);
            handler.post(tick);
        }
    }

    private boolean receiverRegistered;

    private boolean promoteToForeground() {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        Settings st = engine != null ? engine.settings : new Settings(this);
        Notification n = st.liveNotif() && engine != null
                ? buildLiveNotification(this, nm, Stats.compute(engine), st.fahrenheit())
                : buildPlaceholder(this, nm);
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
        engine = Engine.get(this);
        if (!promoteToForeground()) {
            return;
        }
        activeService = this;
        screen = new ScreenState(this);
        engine.logServiceStart();
        lastLiveNotifEnabled = engine.settings.liveNotif();
        lastChargeLimitPct = engine.settings.chargeLimitPct();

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
        IntentFilter filter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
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
        updateWakeLock(true, engine.measuringCharge());
        handler.post(tick);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP_ALARM.equals(action)) {
            stopAlarm(this);
            if (!running) {
                stopSelf();
                return START_NOT_STICKY;
            }
            return START_STICKY;
        }
        if (!promoteToForeground()) {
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
        if (handler != null) {
            handler.removeCallbacksAndMessages(null);
        }
        if (thread != null) {
            thread.quitSafely();
        }
        if (engine != null) {
            engine.persist();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    // ---------------------------------------------------------------- opt-in notifications & alarms

    private void updateLiveNotification(long now, boolean force) {
        boolean enabled = engine.settings.liveNotif();
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        if (!enabled) {
            if (lastLiveNotifEnabled || force) {
                lastLiveNotifEnabled = false;
                try {
                    nm.notify(ID_ONGOING, buildPlaceholder(this, nm));
                } catch (RuntimeException ignored) {
                    // Notifications suppressed.
                }
            }
            return;
        }
        int curLvl;
        int curPlug;
        synchronized (engine) {
            curLvl = engine.level;
            curPlug = engine.plugged;
        }
        boolean toggledOn = !lastLiveNotifEnabled;
        boolean stateChanged = curLvl != lastNotifLevel || curPlug != lastNotifPlugged;
        boolean elapsedDue = lastLiveNotifElapsed < 0 || now - lastLiveNotifElapsed >= LIVE_NOTIF_REFRESH_MS;
        if (!force && !toggledOn && !stateChanged && !elapsedDue) {
            return;
        }
        Snapshot s = Stats.compute(engine);
        if (!force && !toggledOn && !stateChanged && s.chargePhase == lastNotifPhase && !elapsedDue) {
            return;
        }
        lastLiveNotifEnabled = true;
        lastLiveNotifElapsed = now;
        lastNotifLevel = curLvl;
        lastNotifPlugged = curPlug;
        lastNotifPhase = s.chargePhase;
        try {
            nm.notify(ID_ONGOING, buildLiveNotification(this, nm, s, engine.settings.fahrenheit()));
        } catch (RuntimeException ignored) {
            // Notifications suppressed or permission revoked.
        }
    }

    private void checkAlerts(long now) {
        int limit = engine.settings.chargeLimitPct();
        int maxC = engine.settings.overheatAlertC();
        boolean charging;
        int level;
        int startLevel;
        boolean tempReported;
        double tempC;
        synchronized (engine) {
            charging = engine.plugged != 0;
            level = engine.level;
            startLevel = engine.chStartLevel;
            tempReported = engine.tempReported;
            tempC = engine.tempDeciC / 10.0;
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
                chargeLimitFired = false;
                lastChargeLimitPct = limit;
            }
            if (!chargeLimitFired && level >= limit && (startLevel < limit || level > startLevel)) {
                chargeLimitFired = true;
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
        if (nm != null) {
            ensureAlarmChannel(this, nm);
            Intent openIntent = new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent openPi = PendingIntent.getActivity(this, 10, openIntent,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Intent stopIntent = new Intent(this, MonitorService.class).setAction(ACTION_STOP_ALARM);
            PendingIntent stopPi = PendingIntent.getService(this, 11, stopIntent,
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
                // Continue playing alarm audio even if notification posting is restricted.
            }
        }
        startAlarmAudio();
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
            Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vib != null && vib.hasVibrator()) {
                vib.vibrate(VibrationEffect.createWaveform(new long[]{0, 450, 300, 450, 300, 450}, -1));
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
            Vibrator vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            if (vib != null) {
                vib.cancel();
            }
        } catch (Exception ignored) {
            // Ignore.
        }
    }

    private void fireOverheatAlert(double tempC, int limitC) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) {
            return;
        }
        ensureOverheatChannel(this, nm);
        boolean f = engine.settings.fahrenheit();
        Intent openIntent = new Intent(this, MainActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent openPi = PendingIntent.getActivity(this, 12, openIntent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CH_OVERHEAT)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle(getString(R.string.notif_overheat_title, Fmt.temp(tempC, f)))
                .setContentText(getString(R.string.notif_overheat_body, Fmt.temp(limitC, f)))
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

    /** The fixed notification a foreground service must carry when live status is off: silent, minimised, hidden. */
    private static Notification buildPlaceholder(Context context, NotificationManager nm) {
        if (nm != null) {
            NotificationChannel service = new NotificationChannel(CH_SERVICE, context.getString(R.string.ch_service),
                    NotificationManager.IMPORTANCE_MIN);
            service.setShowBadge(false);
            service.setSound(null, null);
            service.enableVibration(false);
            service.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(service);
        }
        return new Notification.Builder(context, CH_SERVICE)
                .setContentTitle(context.getString(R.string.n_measuring))
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    /** Opt-in compact ongoing live status bar notification showing live power, temp, phase, and SoT/ETA. */
    private static Notification buildLiveNotification(Context context, NotificationManager nm, Snapshot s, boolean f) {
        if (nm != null) {
            NotificationChannel live = new NotificationChannel(CH_LIVE, context.getString(R.string.ch_live),
                    NotificationManager.IMPORTANCE_LOW);
            live.setShowBadge(false);
            live.setSound(null, null);
            live.enableVibration(false);
            live.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
            nm.createNotificationChannel(live);
        }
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
                .setContentIntent(PendingIntent.getActivity(context, 1, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    private static void ensureAlarmChannel(Context context, NotificationManager nm) {
        NotificationChannel ch = new NotificationChannel(CH_CHARGE_ALARM, context.getString(R.string.ch_charge_alarm),
                NotificationManager.IMPORTANCE_HIGH);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        ch.enableVibration(true);
        ch.setVibrationPattern(new long[]{0, 450, 300, 450});
        Uri sound = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
        if (sound != null) {
            ch.setSound(sound, new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build());
        }
        nm.createNotificationChannel(ch);
    }

    private static void ensureOverheatChannel(Context context, NotificationManager nm) {
        NotificationChannel ch = new NotificationChannel(CH_OVERHEAT, context.getString(R.string.ch_overheat),
                NotificationManager.IMPORTANCE_HIGH);
        ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        ch.enableVibration(true);
        nm.createNotificationChannel(ch);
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
