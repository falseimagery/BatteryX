package com.batteryx;

import android.content.Context;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;

import org.xmlpull.v1.XmlPullParser;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Reads the battery design capacity from the framework's power profile ({@code android.R.xml.power_profile},
 * item {@code battery.capacity}), falling back to {@code com.android.internal.os.PowerProfile.getBatteryCapacity()}
 * when the raw XML resource is stripped or overlaid. Normalises µAh values to mAh; returns 0 when unavailable.
 */
final class DesignCapacity {
    private DesignCapacity() {
    }

    static int detect() {
        return detect(null);
    }

    static int detect(Context context) {
        int cap = detectFromXml();
        if (cap > 0) {
            return cap;
        }
        return context != null ? detectFromPowerProfile(context) : 0;
    }

    private static int detectFromXml() {
        try {
            Resources res = Resources.getSystem();
            int id = res.getIdentifier("power_profile", "xml", "android");
            if (id == 0) {
                return 0;
            }
            XmlResourceParser parser = res.getXml(id);
            try {
                int event;
                while ((event = parser.next()) != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG
                            && "item".equals(parser.getName())
                            && "battery.capacity".equals(parser.getAttributeValue(null, "name"))
                            && parser.next() == XmlPullParser.TEXT) {
                        return SensorNormalizer.normalizeDesignMah(Double.parseDouble(parser.getText().trim()));
                    }
                }
            } finally {
                parser.close();
            }
        } catch (Exception ignored) {
            // Fall through to PowerProfile reflection.
        }
        return 0;
    }

    private static int detectFromPowerProfile(Context context) {
        try {
            Class<?> cls = Class.forName("com.android.internal.os.PowerProfile");
            Constructor<?> ctor = cls.getConstructor(Context.class);
            Object profile = ctor.newInstance(context.getApplicationContext());
            Method getCap = cls.getMethod("getBatteryCapacity");
            Object result = getCap.invoke(profile);
            if (result instanceof Number) {
                return SensorNormalizer.normalizeDesignMah(((Number) result).doubleValue());
            }
        } catch (Exception ignored) {
            // Hidden API blocked or absent on this ROM; user can enter capacity in Settings.
        }
        return 0;
    }
}
