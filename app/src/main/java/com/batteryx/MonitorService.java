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
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.view.Display;

/**
 * Foreground service feeding the engine. Ticks every 2 s while the screen is on (halving Binder/I2C wakeups
 * with virtually identical trapezoidal accuracy), every 5 s while a charge is being measured under a partial
 * wake lock (so its capacity estimate is complete), and every 10 s otherwise without a wake lock so deep sleep
 * shows up as gaps. The wake lock is let go as soon as charging terminates or pauses.
 *
 * <p>Android requires a notification to keep a foreground service alive, so a fixed, silent, minimised one is
 * attached; BatteryX doesn't ask for the notification permission, so on Android 13 and later it never
 * reaches the notification shade.
 */
public final class MonitorService extends Service {
    private static final String CH_SERVICE = "service";
    private static final int ID_ONGOING = 1;
    /** A measured charge is saved often (a longer restart gap voids it); everything else less often. */
    private static final long PERSIST_CHARGE_MS = 15_000L;
    private static final long PERSIST_MS = 120_000L;
    private static final long WAKE_LOCK_MS = 6 * 60 * 60 * 1000L;
    private static final long TICK_SCREEN_ON_MS = 2000L;
    private static final long TICK_CHARGING_MS = 5000L;
    private static final long TICK_IDLE_MS = 10_000L;
    private static final IntentFilter BATTERY_FILTER = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);

    private static volatile boolean running;

    private final Object wakeLockGuard = new Object();
    private Engine engine;
    private ScreenState screen;
    private DisplayManager displayManager;
    private HandlerThread thread;
    private Handler handler;
    private PowerManager.WakeLock chargeWakeLock;
    private long lastPersist;

    static void start(Context context) {
        try {
            context.startForegroundService(new Intent(context, MonitorService.class));
        } catch (RuntimeException ignored) {
            // Background start restrictions; the boot receiver or next launch starts it.
        }
    }

    /** Refreshes the silent foreground notification after a language switch, if the service is running. */
    static void refreshNotification(Context context) {
        if (!running) {
            return;
        }
        try {
            NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(ID_ONGOING, buildPlaceholder(context, nm));
            }
        } catch (RuntimeException ignored) {
            // Ignore when notifications are suppressed.
        }
    }

    /** True while the measuring service is alive. */
    static boolean isRunning() {
        return running;
    }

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
            if (now - lastPersist >= (measuring ? PERSIST_CHARGE_MS : PERSIST_MS)) {
                engine.persist();
                lastPersist = now;
            }
            if (running) {
                handler.postDelayed(this, on ? TICK_SCREEN_ON_MS : measuring ? TICK_CHARGING_MS : TICK_IDLE_MS);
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
        Notification placeholder = buildPlaceholder(this, nm);
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(ID_ONGOING, placeholder, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(ID_ONGOING, placeholder);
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
        if (!promoteToForeground()) {
            return;
        }
        engine = Engine.get(this);
        screen = new ScreenState(this);
        engine.logServiceStart();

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
        if (!promoteToForeground()) {
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        synchronized (wakeLockGuard) {
            running = false;
            if (chargeWakeLock != null && chargeWakeLock.isHeld()) {
                chargeWakeLock.release();
            }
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

    /** The fixed notification a foreground service must carry: silent, minimised, never on the lock screen. */
    private static Notification buildPlaceholder(Context context, NotificationManager nm) {
        Lang.init(context);
        if (nm != null) {
            NotificationChannel service = new NotificationChannel(CH_SERVICE, Lang.s(R.string.ch_service),
                    NotificationManager.IMPORTANCE_MIN);
            service.setShowBadge(false);
            service.setSound(null, null);
            service.enableVibration(false);
            service.setLockscreenVisibility(Notification.VISIBILITY_SECRET);
            nm.createNotificationChannel(service);
        }
        return new Notification.Builder(context, CH_SERVICE).setContentTitle(Lang.s(R.string.n_measuring))
                .setSmallIcon(R.drawable.ic_stat)
                .setContentIntent(PendingIntent.getActivity(context, 0, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .setVisibility(Notification.VISIBILITY_SECRET)
                .setOngoing(true)
                .setShowWhen(false)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }
}
