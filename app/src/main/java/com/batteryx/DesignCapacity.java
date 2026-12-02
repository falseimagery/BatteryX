package com.batteryx;

import android.content.res.Resources;
import android.content.res.XmlResourceParser;

import org.xmlpull.v1.XmlPullParser;

/**
 * Reads the battery design capacity from the framework's power profile (android.R.xml.power_profile, item
 * "battery.capacity"), rounded to whole mAh; 0 when the ROM doesn't carry it.
 */
final class DesignCapacity {
    private DesignCapacity() {
    }

    static int detect() {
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
                        int cap = (int) Math.round(Double.parseDouble(parser.getText().trim()));
                        return cap >= 500 && cap <= 30_000 ? cap : 0;
                    }
                }
            } finally {
                parser.close();
            }
        } catch (Exception ignored) {
            // Some ROMs strip power_profile; the user can enter the capacity in Settings.
        }
        return 0;
    }
}
