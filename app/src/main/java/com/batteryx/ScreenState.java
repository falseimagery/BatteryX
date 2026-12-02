package com.batteryx;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.os.PowerManager;
import android.view.Display;

/**
 * Screen classification: the default display counts as on only in STATE_ON or STATE_VR; doze and
 * always-on-display states count as off. The display is looked up once, so the per-second check is a
 * single state read.
 */
final class ScreenState {
    private final Display display;
    private final PowerManager pm;

    ScreenState(Context context) {
        DisplayManager dm = (DisplayManager) context.getSystemService(Context.DISPLAY_SERVICE);
        display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
        pm = (PowerManager) context.getSystemService(Context.POWER_SERVICE);
    }

    boolean isOn() {
        if (display == null) {
            return pm != null && pm.isInteractive();
        }
        int state = display.getState();
        return state == Display.STATE_ON || state == Display.STATE_VR;
    }
}
