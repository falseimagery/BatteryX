package com.batteryx;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Stops the charge-limit alarm and dismisses its notification without starting a background service
 * (safe on Android 12+ even if {@link MonitorService} was killed after posting the notification).
 */
public final class AlarmStopReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent != null && MonitorService.ACTION_STOP_ALARM.equals(intent.getAction())) {
            MonitorService.stopAlarm(context.getApplicationContext());
        }
    }
}
