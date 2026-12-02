package com.batteryx;

import android.content.Context;
import android.content.res.Configuration;
import android.content.res.Resources;

import java.util.Locale;

/**
 * The app's own language (English or Turkish), independent of the phone's. Every screen, the
 * notifications and number and date formatting read it from here.
 */
final class Lang {
    static final String EN = "en";
    static final String TR = "tr";
    static final String PREF = "language";
    static final Locale TURKISH = new Locale("tr", "TR");

    private static volatile String code = EN;
    private static volatile Locale locale = Locale.US;
    private static volatile Resources res;

    private Lang() {
    }

    /** Loads the saved language once; cheap to call again. */
    static void init(Context c) {
        if (res == null) {
            synchronized (Lang.class) {
                if (res == null) {
                    apply(c, read(c));
                }
            }
        }
    }

    static String read(Context c) {
        String v = c.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE).getString(PREF, EN);
        return TR.equals(v) ? TR : EN;
    }

    static synchronized void set(Context c, String value) {
        String v = TR.equals(value) ? TR : EN;
        c.getSharedPreferences(Settings.PREFS, Context.MODE_PRIVATE).edit().putString(PREF, v).commit();
        apply(c, v);
    }

    private static void apply(Context c, String v) {
        Locale l = TR.equals(v) ? TURKISH : Locale.US;
        Context app = c.getApplicationContext() != null ? c.getApplicationContext() : c;
        Configuration conf = new Configuration(app.getResources().getConfiguration());
        conf.setLocale(l);
        Resources r = app.createConfigurationContext(conf).getResources();
        locale = l;
        code = v;
        res = r;
    }

    /** Unit tests only: switches number and unit formatting without Android resources. */
    static void useForTests(String value) {
        code = TR.equals(value) ? TR : EN;
        locale = TR.equals(value) ? TURKISH : Locale.US;
    }

    static String code() {
        return code;
    }

    static Locale locale() {
        return locale;
    }

    static boolean turkish() {
        return TR.equals(code);
    }

    static String s(int id) {
        return res.getString(id);
    }

    static String s(int id, Object... args) {
        return res.getString(id, args);
    }

    static String q(int id, int count, Object... args) {
        return res.getQuantityString(id, count, args);
    }
}
