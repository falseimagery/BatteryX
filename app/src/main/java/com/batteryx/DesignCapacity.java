package com.batteryx;

import android.content.Context;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;

import org.xmlpull.v1.XmlPullParser;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Reads the battery design capacity from {@code com.android.internal.os.PowerProfile.getBatteryCapacity()} (which
 * honours vendor Runtime Resource Overlays and multi-cell foldable sums), falling back to the context and system
 * {@code android.R.xml.power_profile} resources ({@code battery.capacity}). Avoids AOSP's generic 1,000 mAh stub
 * whenever another source reports a real capacity; normalises µAh values to mAh and returns 0 when unavailable.
 */
final class DesignCapacity {
    /** AOSP's generic base power_profile.xml placeholder when a vendor overlay wasn't applied. */
    static final int AOSP_STUB_MAH = 1000;

    private DesignCapacity() {
    }

    static int detect() {
        return detect(null);
    }

    static int detect(Context context) {
        int profileCap = context != null ? detectFromPowerProfile(context) : 0;
        if (profileCap > 0 && profileCap != AOSP_STUB_MAH) {
            return profileCap;
        }
        int ctxXmlCap = context != null ? detectFromXml(context.getResources()) : 0;
        if (ctxXmlCap > 0 && ctxXmlCap != AOSP_STUB_MAH) {
            return ctxXmlCap;
        }
        int sysXmlCap = detectFromXml(Resources.getSystem());
        return pickBestDesignMah(profileCap, ctxXmlCap, sysXmlCap);
    }

    /**
     * Picks the most trustworthy design capacity across PowerProfile, context XML and system XML: prefers the
     * first valid reading that isn't AOSP's 1,000 mAh placeholder, keeping 1,000 only if no source disagrees.
     */
    static int pickBestDesignMah(int profileCap, int contextXmlCap, int systemXmlCap) {
        int[] candidates = {profileCap, contextXmlCap, systemXmlCap};
        int stubFallback = 0;
        for (int cap : candidates) {
            if (cap > 0) {
                if (cap != AOSP_STUB_MAH) {
                    return cap;
                }
                if (stubFallback == 0) {
                    stubFallback = cap;
                }
            }
        }
        return stubFallback;
    }

    private static int detectFromXml(Resources res) {
        if (res == null) {
            return 0;
        }
        try {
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
            // Fall through to the next capacity source.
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
