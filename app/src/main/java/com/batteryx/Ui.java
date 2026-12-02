package com.batteryx;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Build;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Palette, the locked display configuration, and lightweight OLED card/text builders. */
final class Ui {
    static final int BG = 0xFF000000;
    static final int CARD = 0xFF0B0B0D;
    static final int CARD_BORDER = 0xFF1A1A1E;
    static final int LINE = 0xFF17171B;
    static final int TRACK = 0xFF19191E;
    static final int TEXT = 0xFFF5F5F7;
    static final int TEXT2 = 0xFF9A9AA2;
    static final int TEXT3 = 0xFF64646C;
    static final int TEXT_MUTED = 0xFF5C5C64;
    static final int ACCENT = 0xFF2FD98A;
    static final int RED = 0xFFFF5A5F;
    static final int AMBER = 0xFFFFB340;
    static final int BLUE = 0xFF58A6FF;
    static final int SURFACE_ALT = 0xFF17171D;
    static final int BORDER_ACTIVE = 0xFF25252D;

    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface LIGHT = Typeface.create("sans-serif-light", Typeface.NORMAL);
    static final Typeface THIN = Typeface.create("sans-serif-thin", Typeface.NORMAL);

    private Ui() {
    }

    /**
     * How BatteryX always renders, whatever the phone is set to: the language chosen in Settings, text at
     * exactly 1.0x and the device's stock density, so neither the font size nor the display size (zoom)
     * setting can change a single pixel of the layout. The system settings stay untouched for other apps.
     */
    static Configuration appConfiguration(Context base) {
        Lang.init(base);
        Configuration override = new Configuration(); // undefined fields keep the system's values
        override.setLocale(Lang.locale());
        override.fontScale = 1.0f;
        int stable = DisplayMetrics.DENSITY_DEVICE_STABLE;
        if (stable > 0) {
            override.densityDpi = stable;
        }
        return override;
    }

    static int dp(Context c, float v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }

    /**
     * Edge to edge on every Android version: root is padded, on top of its own padding, by the real size of the
     * system bars and any cutout. The padding sits outside any {@link FitLayout}, so a page scaled to fit never
     * shrinks it and slides under a bar.
     */
    static void edgeToEdge(Activity a, final View root) {
        Window w = a.getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        }
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        final int baseLeft = root.getPaddingLeft();
        final int baseTop = root.getPaddingTop();
        final int baseRight = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();
        root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
            @Override
            public WindowInsets onApplyWindowInsets(View v, WindowInsets insets) {
                int l;
                int t;
                int r;
                int b;
                if (Build.VERSION.SDK_INT >= 30) {
                    Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                    l = i.left;
                    t = i.top;
                    r = i.right;
                    b = i.bottom;
                } else {
                    l = insets.getSystemWindowInsetLeft();
                    t = insets.getSystemWindowInsetTop();
                    r = insets.getSystemWindowInsetRight();
                    b = insets.getSystemWindowInsetBottom();
                }
                root.setPadding(baseLeft + l, baseTop + t, baseRight + r, baseBottom + b);
                return insets;
            }
        });
        root.requestApplyInsets();
    }

    /** Text sized in dp, never sp: the system font size can't reach it even if the override were ignored. */
    static TextView text(Context c, String s, float sizeDp, int color, Typeface face) {
        TextView t = new TextView(c);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp);
        t.setTextColor(color);
        t.setTypeface(face);
        t.setIncludeFontPadding(false);
        return t;
    }

    /** Tabular-numeral text so live numeric readouts never jitter horizontally. */
    static TextView tabular(TextView t) {
        t.setFontFeatureSettings("tnum");
        return t;
    }

    /** A small uppercase section caption, in the app's language ("SÜRE", never "TİME"). */
    static TextView caption(Context c, String s) {
        TextView t = text(c, s.toUpperCase(Lang.locale()), 11.5f, TEXT3, MEDIUM);
        t.setLetterSpacing(0.14f);
        return t;
    }

    static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }

    /** An empty view taking a share of the spare height, so a tall screen spreads the page evenly. */
    static void spring(Context c, LinearLayout parent, float minDp, float weight) {
        parent.addView(new View(c), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, minDp),
                weight));
    }

    static LinearLayout vertical(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout horizontal(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    /** Subtle OLED surface card (#0B0B0D) with 1dp #1A1A1E hairline border and 16dp corners. */
    static LinearLayout card(Context c) {
        LinearLayout box = vertical(c);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(c, 16));
        bg.setStroke(Math.max(1, dp(c, 1)), CARD_BORDER);
        box.setBackground(bg);
        box.setClipToOutline(true);
        return box;
    }

    /** Hairline divider inside a card, inset 16dp on each side. */
    static void cardDivider(Context c, LinearLayout card) {
        View d = new View(c);
        d.setBackgroundColor(LINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        int inset = dp(c, 16);
        lp.setMarginStart(inset);
        lp.setMarginEnd(inset);
        card.addView(d, lp);
    }

    /** Crisp circular status dot. */
    static View dot(Context c, float sizeDp, int color) {
        View v = new View(c);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(color);
        v.setBackground(d);
        int px = dp(c, sizeDp);
        v.setLayoutParams(new LinearLayout.LayoutParams(px, px));
        return v;
    }

    /** Updates a circular dot's colour in place. */
    static void setDotColor(View v, int color) {
        if (v.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) v.getBackground()).setColor(color);
        }
    }

    /** Rounded pill/bar drawable for the slim hero battery level bar. */
    static GradientDrawable pill(Context c, float radiusDp, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(c, radiusDp));
        return d;
    }

    /** Touch feedback for a tappable row or button: soft ripple, no visible shape at rest. */
    static void pressable(View v) {
        pressable(v, 10);
    }

    static void pressable(View v, float cornerDp) {
        GradientDrawable mask = new GradientDrawable();
        mask.setColor(0xFFFFFFFF);
        mask.setCornerRadius(dp(v.getContext(), cornerDp));
        v.setBackground(new RippleDrawable(ColorStateList.valueOf(0x18FFFFFF), new ColorDrawable(0), mask));
        v.setClickable(true);
    }

    /** Label on the left, tabular value on the right inside a card; tappable when given a listener. */
    static TextView cardRow(Context c, LinearLayout card, String label, boolean last, View.OnClickListener onClick) {
        LinearLayout r = horizontal(c);
        r.setMinimumHeight(dp(c, 45));
        int hPad = dp(c, 16);
        r.setPadding(hPad, 0, hPad, 0);
        r.addView(text(c, label, 14.5f, TEXT2, REGULAR), weight(1f));
        TextView value = tabular(text(c, "—", 14.5f, TEXT, MEDIUM));
        value.setGravity(Gravity.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(dp(c, 12));
        r.addView(value, lp);
        if (onClick != null) {
            pressable(r, 0);
            r.setOnClickListener(onClick);
        }
        card.addView(r, matchWrap());
        if (!last) {
            cardDivider(c, card);
        }
        return value;
    }

    static AlertDialog.Builder dialog(Context c) {
        return new AlertDialog.Builder(c, android.R.style.Theme_DeviceDefault_Dialog_Alert);
    }
}
