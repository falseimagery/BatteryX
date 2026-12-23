package com.batteryx;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** Settings, opened from the gear icon. Scrollable OLED card list with opt-in notification & alarm controls. */
public final class SettingsActivity extends Activity {
    private static final int[] SOT_DAYS = {1, 2, 3, 5, 7, 10, 14, 21, 30, 60, 90};
    private static final int[] HEALTH_DAYS = {7, 14, 30, 60, 90, 180, 365};
    private static final int[] MIN_CHARGE = {20, 30, 40, 50, 60, 70, 80};
    private static final int[] CHARGE_LIMIT_OPTS = {0, 75, 80, 85, 90, 95};
    private static final int[] OVERHEAT_OPTS = {0, 38, 40, 42, 44, 45};
    private static final int REQ_EXPORT = 1;
    private static final int REQ_NOTIF_PERM = 3;
    private static final long SENSOR_REFRESH_MS = 2000L;

    private interface IntChange {
        void onChange(int value);
    }

    private interface Label {
        String of(int value);
    }

    private static final AtomicBoolean EXPORTING = new AtomicBoolean(false);
    private static final AtomicBoolean ERASING = new AtomicBoolean(false);

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Engine engine;
    private Settings st;
    private LinearLayout content;
    private TextView sensorView;
    private TextView liveNotifPill;
    private TextView chargeLimitSub;
    private TextView chargeLimitVal;
    private int chargeLimitIdx;
    private TextView overheatSub;
    private TextView overheatVal;
    private int overheatIdx;
    private Runnable pendingNotifAction;
    private AlertDialog activeDialog;
    private boolean shownUnrestricted;

    private final Runnable refreshSensor = new Runnable() {
        @Override
        public void run() {
            if (sensorView != null && !isFinishing()) {
                String cal = engine.currentCalibration();
                if (!cal.equals(sensorView.getText().toString())) {
                    sensorView.setText(cal);
                }
                ui.postDelayed(this, SENSOR_REFRESH_MS);
            }
        }
    };

    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        applyOverrideConfiguration(Ui.appConfiguration(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        engine = Engine.get(this);
        st = engine.settings;
        build();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (ignoringBatteryOptimizations() != shownUnrestricted) {
            recreate();
            return;
        }
        ui.removeCallbacks(refreshSensor);
        ui.post(refreshSensor);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refreshSensor);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void build() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);
        int side = Ui.dp(this, 20);

        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), side, Ui.dp(this, 4));
        TextView back = Ui.text(this, "‹", 30, Ui.TEXT, Ui.LIGHT);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription(getString(R.string.back));
        Ui.pressable(back, 22);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        bar.addView(Ui.text(this, getString(R.string.settings), 20, Ui.TEXT, Ui.MEDIUM));
        root.addView(bar, Ui.matchWrap());

        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        content = Ui.vertical(this);
        content.setPadding(side, Ui.dp(this, 4), side, Ui.dp(this, 18));
        scroll.addView(content, Ui.matchWrap());
        root.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        Ui.edgeToEdge(this, root);

        Label days = new Label() {
            @Override
            public String of(int value) {
                return getResources().getQuantityString(R.plurals.days_short, value, value);
            }
        };
        Label pct = new Label() {
            @Override
            public String of(int value) {
                return Fmt.pct(value);
            }
        };
        Label plain = new Label() {
            @Override
            public String of(int value) {
                return String.valueOf(value);
            }
        };

        // General
        LinearLayout gen = sectionCard(R.string.general, true);
        final TextView unitView = action(gen, getString(R.string.temp_unit), st.fahrenheit() ? "°F" : "°C", Ui.TEXT2,
                true, null);
        ((View) unitView.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                st.setTempUnit(st.fahrenheit() ? Settings.TEMP_C : Settings.TEMP_F);
                unitView.setText(st.fahrenheit() ? "°F" : "°C");
                updateOverheatRowUi();
                MonitorService.refreshNotification(SettingsActivity.this);
            }
        });

        // Notifications & Alerts (all opt-in, OFF by default)
        LinearLayout notifCard = sectionCard(R.string.notifications_alerts, false);
        buildLiveNotifRow(notifCard);
        Ui.cardDivider(this, notifCard);
        buildChargeLimitRow(notifCard);
        Ui.cardDivider(this, notifCard);
        buildOverheatRow(notifCard);

        // Screen-on time
        LinearLayout sotCard = sectionCard(R.string.screen_on_time, false);
        final TextView method = action(sotCard, getString(R.string.calculate_from), methodName(), Ui.TEXT2, false,
                null);
        ((View) method.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                int cur = st.sotMethod();
                int next = cur == Settings.METHOD_AVG ? Settings.METHOD_MAH
                        : cur == Settings.METHOD_MAH ? Settings.METHOD_PCT : Settings.METHOD_AVG;
                st.setSotMethod(next);
                method.setText(methodName());
            }
        });
        stepper(sotCard, getString(R.string.data_window), SOT_DAYS, st.sotWindowDays(), days, true, new IntChange() {
            @Override
            public void onChange(int value) {
                st.setSotWindowDays(value);
            }
        });

        // Battery health
        LinearLayout healthCard = sectionCard(R.string.battery_health, false);
        stepper(healthCard, getString(R.string.health_window), HEALTH_DAYS, st.healthWindowDays(), days, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setHealthWindowDays(value);
                    }
                });
        stepper(healthCard, getString(R.string.minimum_charge), MIN_CHARGE, st.minChargePct(), pct, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setMinChargePct(value);
                    }
                });
        stepper(healthCard, getString(R.string.rated_cycles), ratedOptions(), st.ratedCycles(), plain, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setRatedCycles(value);
                    }
                });
        final TextView design = action(healthCard, getString(R.string.design_capacity), designText(), Ui.TEXT2, true,
                null);
        ((View) design.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                editDesign(design);
            }
        });

        // Device
        LinearLayout devCard = sectionCard(R.string.device, false);
        sensorView = action(devCard, getString(R.string.current_sensor), engine.currentCalibration(), Ui.TEXT2, false,
                null);
        ((View) sensorView.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmRecalibrate(sensorView);
            }
        });
        boolean unrestricted = ignoringBatteryOptimizations();
        shownUnrestricted = unrestricted;
        action(devCard, getString(R.string.battery_optimisation),
                getString(unrestricted ? R.string.unrestricted : R.string.restricted),
                unrestricted ? Ui.ACCENT : Ui.RED, true, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openBatteryOptimisation();
                    }
                });

        // Data
        LinearLayout dataCard = sectionCard(R.string.data, false);
        command(dataCard, getString(R.string.export_logs), Ui.ACCENT, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startExport();
            }
        });
        command(dataCard, getString(R.string.erase_all), Ui.RED, true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmErase();
            }
        });

        String ver = version();
        String footer = TextUtils.isEmpty(ver)
                ? "BatteryX • by falseimagery"
                : "BatteryX v" + ver + " • by falseimagery";
        TextView about = Ui.text(this, footer, 11.5f, Ui.TEXT3, Ui.REGULAR);
        about.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams alp = Ui.matchWrap();
        alp.topMargin = Ui.dp(this, 18);
        content.addView(about, alp);
    }

    // ---------------------------------------------------------------- notifications & alerts controls

    private void buildLiveNotifRow(LinearLayout card) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 52));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, Ui.dp(this, 8), hPad, Ui.dp(this, 8));
        Ui.pressable(row, 0);

        LinearLayout left = Ui.vertical(this);
        left.addView(Ui.text(this, getString(R.string.live_status_notif), 14, Ui.TEXT, Ui.REGULAR), Ui.matchWrap());
        TextView sub = Ui.text(this, getString(R.string.live_status_notif_sub), 11.5f, Ui.TEXT3, Ui.REGULAR);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.topMargin = Ui.dp(this, 2);
        left.addView(sub, slp);
        row.addView(left, Ui.weight(1f));

        liveNotifPill = Ui.text(this, "", 12, Ui.TEXT2, Ui.MEDIUM);
        liveNotifPill.setGravity(Gravity.CENTER);
        liveNotifPill.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMarginStart(Ui.dp(this, 10));
        row.addView(liveNotifPill, plp);

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (st.liveNotif()) {
                    st.setLiveNotif(false);
                    updateLiveNotifPill();
                    MonitorService.refreshNotification(SettingsActivity.this);
                } else {
                    withNotificationPermission(new Runnable() {
                        @Override
                        public void run() {
                            st.setLiveNotif(true);
                            updateLiveNotifPill();
                            MonitorService.refreshNotification(SettingsActivity.this);
                        }
                    });
                }
            }
        });
        card.addView(row, Ui.matchWrap());
        updateLiveNotifPill();
    }

    private void updateLiveNotifPill() {
        if (liveNotifPill == null) {
            return;
        }
        boolean on = st.liveNotif();
        liveNotifPill.setText(getString(on ? R.string.on : R.string.off));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, 14));
        int strokeW = Math.max(1, Ui.dp(this, 1));
        if (on) {
            bg.setColor(0xFF10261D);
            bg.setStroke(strokeW, 0xFF266B4F);
            liveNotifPill.setTextColor(Ui.ACCENT);
        } else {
            bg.setColor(0xFF16161C);
            bg.setStroke(strokeW, 0xFF26262F);
            liveNotifPill.setTextColor(Ui.TEXT3);
        }
        liveNotifPill.setBackground(bg);
    }

    private void buildChargeLimitRow(LinearLayout card) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 52));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 6), Ui.dp(this, 7));

        LinearLayout left = Ui.vertical(this);
        left.addView(Ui.text(this, getString(R.string.charge_limit_alert), 14, Ui.TEXT, Ui.REGULAR), Ui.matchWrap());
        chargeLimitSub = Ui.text(this, "", 11.5f, Ui.TEXT3, Ui.REGULAR);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.topMargin = Ui.dp(this, 2);
        left.addView(chargeLimitSub, slp);
        row.addView(left, Ui.weight(1f));

        chargeLimitIdx = optionIndex(CHARGE_LIMIT_OPTS, st.chargeLimitPct());
        chargeLimitVal = Ui.tabular(Ui.text(this, "", 14, Ui.TEXT, Ui.MEDIUM));
        chargeLimitVal.setGravity(Gravity.CENTER);
        String limitTitle = getString(R.string.charge_limit_alert);
        row.addView(stepButton("−", getString(R.string.decrease_fmt, limitTitle), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (chargeLimitIdx > 0) {
                    applyChargeLimit(chargeLimitIdx - 1);
                }
            }
        }));
        row.addView(chargeLimitVal, new LinearLayout.LayoutParams(Ui.dp(this, 54), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(stepButton("+", getString(R.string.increase_fmt, limitTitle), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (chargeLimitIdx < CHARGE_LIMIT_OPTS.length - 1) {
                    final int nextIdx = chargeLimitIdx + 1;
                    if (CHARGE_LIMIT_OPTS[nextIdx] > 0 && st.chargeLimitPct() == 0) {
                        withNotificationPermission(new Runnable() {
                            @Override
                            public void run() {
                                applyChargeLimit(nextIdx);
                            }
                        });
                    } else {
                        applyChargeLimit(nextIdx);
                    }
                }
            }
        }));
        card.addView(row, Ui.matchWrap());
        updateChargeLimitRowUi();
    }

    private void applyChargeLimit(int idx) {
        chargeLimitIdx = idx;
        st.setChargeLimitPct(CHARGE_LIMIT_OPTS[idx]);
        updateChargeLimitRowUi();
        MonitorService.refreshNotification(this);
    }

    private void updateChargeLimitRowUi() {
        int val = CHARGE_LIMIT_OPTS[chargeLimitIdx];
        chargeLimitVal.setText(val == 0 ? getString(R.string.off) : Fmt.pct(val));
        chargeLimitVal.setTextColor(val == 0 ? Ui.TEXT3 : Ui.ACCENT);
        if (val == 0) {
            chargeLimitSub.setText(getString(R.string.charge_limit_off));
        } else {
            int savePct = Calc.chargeLimitWearSavingsPct(val, engine.siliconCarbon);
            chargeLimitSub.setText(getString(R.string.charge_limit_savings, savePct));
        }
    }

    private void buildOverheatRow(LinearLayout card) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 52));
        row.setPadding(Ui.dp(this, 14), Ui.dp(this, 7), Ui.dp(this, 6), Ui.dp(this, 7));

        LinearLayout left = Ui.vertical(this);
        left.addView(Ui.text(this, getString(R.string.overheat_alert), 14, Ui.TEXT, Ui.REGULAR), Ui.matchWrap());
        overheatSub = Ui.text(this, "", 11.5f, Ui.TEXT3, Ui.REGULAR);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.topMargin = Ui.dp(this, 2);
        left.addView(overheatSub, slp);
        row.addView(left, Ui.weight(1f));

        overheatIdx = optionIndex(OVERHEAT_OPTS, st.overheatAlertC());
        overheatVal = Ui.tabular(Ui.text(this, "", 14, Ui.TEXT, Ui.MEDIUM));
        overheatVal.setGravity(Gravity.CENTER);
        String heatTitle = getString(R.string.overheat_alert);
        row.addView(stepButton("−", getString(R.string.decrease_fmt, heatTitle), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overheatIdx > 0) {
                    applyOverheat(overheatIdx - 1);
                }
            }
        }));
        row.addView(overheatVal, new LinearLayout.LayoutParams(Ui.dp(this, 54), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(stepButton("+", getString(R.string.increase_fmt, heatTitle), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (overheatIdx < OVERHEAT_OPTS.length - 1) {
                    final int nextIdx = overheatIdx + 1;
                    if (OVERHEAT_OPTS[nextIdx] > 0 && st.overheatAlertC() == 0) {
                        withNotificationPermission(new Runnable() {
                            @Override
                            public void run() {
                                applyOverheat(nextIdx);
                            }
                        });
                    } else {
                        applyOverheat(nextIdx);
                    }
                }
            }
        }));
        card.addView(row, Ui.matchWrap());
        updateOverheatRowUi();
    }

    private void applyOverheat(int idx) {
        overheatIdx = idx;
        st.setOverheatAlertC(OVERHEAT_OPTS[idx]);
        updateOverheatRowUi();
        MonitorService.refreshNotification(this);
    }

    private void updateOverheatRowUi() {
        if (overheatVal == null || overheatSub == null) {
            return;
        }
        int val = OVERHEAT_OPTS[overheatIdx];
        if (val == 0) {
            overheatVal.setText(getString(R.string.off));
            overheatVal.setTextColor(Ui.TEXT3);
            overheatSub.setText(getString(R.string.overheat_off));
        } else {
            String t = Fmt.tempLimit(val, st.fahrenheit());
            overheatVal.setText(t);
            overheatVal.setTextColor(Ui.AMBER);
            overheatSub.setText(getString(R.string.overheat_sub, t));
        }
    }

    private boolean hasNotificationPermission() {
        return Build.VERSION.SDK_INT < 33
                || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
    }

    private void withNotificationPermission(Runnable action) {
        if (hasNotificationPermission()) {
            action.run();
            return;
        }
        pendingNotifAction = action;
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIF_PERM);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_NOTIF_PERM) {
            Runnable action = pendingNotifAction;
            pendingNotifAction = null;
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                if (action != null) {
                    action.run();
                }
            } else {
                Toast.makeText(this, getString(R.string.notif_perm_needed), Toast.LENGTH_LONG).show();
            }
        }
    }

    private static int optionIndex(int[] options, int current) {
        int best = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] <= current) {
                best = i;
            }
        }
        return best;
    }

    // ---------------------------------------------------------------- controls

    /** A section caption + bordered OLED card. */
    private LinearLayout sectionCard(int title, boolean first) {
        TextView t = Ui.caption(this, getString(title));
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.topMargin = Ui.dp(this, first ? 6 : 16);
        lp.setMarginStart(Ui.dp(this, 4));
        lp.bottomMargin = Ui.dp(this, 5);
        content.addView(t, lp);
        LinearLayout card = Ui.card(this);
        content.addView(card, Ui.matchWrap());
        return card;
    }

    /** A titled row inside a card with a value on the right; tappable when given a listener. */
    private TextView action(LinearLayout card, String title, String value, int valueColor, boolean last,
                            View.OnClickListener l) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 44));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, 0, hPad, 0);
        row.addView(Ui.text(this, title, 14, Ui.TEXT, Ui.REGULAR), Ui.weight(1f));
        TextView v = Ui.tabular(Ui.text(this, value, 14, valueColor, Ui.REGULAR));
        v.setGravity(Gravity.END);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginStart(Ui.dp(this, 12));
        row.addView(v, lp);
        Ui.pressable(row, 0);
        if (l != null) {
            row.setOnClickListener(l);
        }
        card.addView(row, Ui.matchWrap());
        if (!last) {
            Ui.cardDivider(this, card);
        }
        return v;
    }

    /** A row inside a card that is only an action, its title in the action's colour. */
    private void command(LinearLayout card, String title, int color, boolean last, View.OnClickListener l) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 44));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, 0, hPad, 0);
        row.addView(Ui.text(this, title, 14, color, Ui.MEDIUM), Ui.weight(1f));
        Ui.pressable(row, 0);
        row.setOnClickListener(l);
        card.addView(row, Ui.matchWrap());
        if (!last) {
            Ui.cardDivider(this, card);
        }
    }

    private void stepper(LinearLayout card, String title, final int[] options, int current, final Label label,
                         boolean last, final IntChange change) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 44));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, 0, Ui.dp(this, 6), 0);
        row.addView(Ui.text(this, title, 14, Ui.TEXT, Ui.REGULAR), Ui.weight(1f));
        int start = optionIndex(options, current);
        final int[] index = {start};
        final TextView value = Ui.tabular(Ui.text(this, label.of(options[start]), 14, Ui.TEXT, Ui.MEDIUM));
        value.setGravity(Gravity.CENTER);
        row.addView(stepButton("−", getString(R.string.decrease_fmt, title), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (index[0] > 0) {
                    index[0]--;
                    value.setText(label.of(options[index[0]]));
                    change.onChange(options[index[0]]);
                }
            }
        }));
        row.addView(value, new LinearLayout.LayoutParams(Ui.dp(this, 68), ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(stepButton("+", getString(R.string.increase_fmt, title), new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (index[0] < options.length - 1) {
                    index[0]++;
                    value.setText(label.of(options[index[0]]));
                    change.onChange(options[index[0]]);
                }
            }
        }));
        card.addView(row, Ui.matchWrap());
        if (!last) {
            Ui.cardDivider(this, card);
        }
    }

    private View stepButton(String label, String contentDesc, View.OnClickListener l) {
        TextView b = Ui.text(this, label, 18, Ui.TEXT2, Ui.LIGHT);
        b.setGravity(Gravity.CENTER);
        b.setContentDescription(contentDesc);
        Ui.pressable(b, 18);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        return b;
    }

    // ---------------------------------------------------------------- actions

    private String methodName() {
        int m = st.sotMethod();
        return getString(m == Settings.METHOD_PCT ? R.string.method_pct
                : m == Settings.METHOD_MAH ? R.string.method_current : R.string.method_avg);
    }

    private static int[] ratedOptions() {
        int[] out = new int[28];
        for (int i = 0; i < out.length; i++) {
            out[i] = 300 + i * 100;
        }
        return out;
    }

    private String designText() {
        int design = engine.designMah();
        if (design <= 0) {
            return getString(R.string.unknown);
        }
        return Fmt.mah(design) + (st.designOverride() > 0 ? " " + getString(R.string.custom) : "");
    }

    private void editDesign(final TextView value) {
        FrameLayout wrap = new FrameLayout(this);
        int padH = Ui.dp(this, 24);
        int padV = Ui.dp(this, 8);
        wrap.setPadding(padH, padV, padH, padV);
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(engine.detectedDesignMah > 0
                ? getString(R.string.detected_hint, Fmt.mah(engine.detectedDesignMah)) : "mAh");
        if (st.designOverride() > 0) {
            input.setText(String.valueOf(st.designOverride()));
            input.setSelection(input.getText().length());
        }
        wrap.addView(input, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder builder = Ui.dialog(this)
                .setTitle(getString(R.string.design_dialog_title))
                .setView(wrap)
                .setPositiveButton(getString(R.string.save), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) {
                            st.setDesignOverride(0);
                            engine.resetGaugeTrust();
                            value.setText(designText());
                            MonitorService.refreshNotification(SettingsActivity.this);
                            return;
                        }
                        int mah = -1;
                        try {
                            mah = Integer.parseInt(raw);
                        } catch (NumberFormatException ignored) {
                            mah = -1;
                        }
                        if (mah >= 500 && mah <= 30_000) {
                            st.setDesignOverride(mah);
                            engine.resetGaugeTrust();
                            value.setText(designText());
                            MonitorService.refreshNotification(SettingsActivity.this);
                        } else {
                            Toast.makeText(SettingsActivity.this, getString(R.string.design_invalid),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton(getString(R.string.cancel), null);
        if (engine.dualCell && engine.inferredCellScale <= 1) {
            builder.setMessage(getString(R.string.dm_dual_cell_hint));
        }
        showDialog(builder);
    }

    private void confirmRecalibrate(final TextView value) {
        showDialog(Ui.dialog(this)
                .setTitle(getString(R.string.recalibrate_title))
                .setPositiveButton(getString(R.string.recalibrate), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        engine.recalibrateCurrent();
                        value.setText(engine.currentCalibration());
                    }
                })
                .setNegativeButton(getString(R.string.cancel), null));
    }

    static boolean ignoringBatteryOptimizations(Context ctx) {
        PowerManager pm = ctx.getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(ctx.getPackageName());
    }

    static boolean openBatteryOptimisation(Context ctx) {
        try {
            ctx.startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            return true;
        } catch (ActivityNotFoundException e) {
            try {
                ctx.startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", ctx.getPackageName(), null)));
                return true;
            } catch (ActivityNotFoundException e2) {
                Toast.makeText(ctx, ctx.getString(R.string.not_available_device), Toast.LENGTH_SHORT).show();
                return false;
            }
        }
    }

    private boolean ignoringBatteryOptimizations() {
        return ignoringBatteryOptimizations(this);
    }

    private void openBatteryOptimisation() {
        openBatteryOptimisation(this);
    }

    private void startExport() {
        if (EXPORTING.get()) {
            return;
        }
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/zip")
                .putExtra(Intent.EXTRA_TITLE, Exporter.fileName());
        try {
            startActivityForResult(i, REQ_EXPORT);
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, getString(R.string.not_available_device), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_EXPORT || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (!EXPORTING.compareAndSet(false, true)) {
            return;
        }
        Toast.makeText(this, getString(R.string.exporting), Toast.LENGTH_SHORT).show();
        runExport(getApplicationContext(), engine, data.getData());
    }

    private static void runExport(final Context app, final Engine engine, final Uri uri) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok;
                try (OutputStream out = openExportStream(app, uri)) {
                    if (out == null) {
                        throw new java.io.IOException("no stream");
                    }
                    Exporter.write(app, engine, out);
                    ok = true;
                } catch (Exception e) {
                    ok = false;
                } finally {
                    EXPORTING.set(false);
                }
                final boolean done = ok;
                main.post(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(app, app.getString(done ? R.string.exported : R.string.export_failed),
                                Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "batteryx-export").start();
    }

    private static OutputStream openExportStream(Context app, Uri uri) throws java.io.IOException {
        try {
            return app.getContentResolver().openOutputStream(uri, "wt");
        } catch (IllegalArgumentException e) {
            return app.getContentResolver().openOutputStream(uri, "w");
        }
    }

    private void confirmErase() {
        showDialog(Ui.dialog(this)
                .setTitle(getString(R.string.erase_title))
                .setMessage(getString(R.string.erase_message))
                .setPositiveButton(getString(R.string.erase), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (!ERASING.compareAndSet(false, true)) {
                            return;
                        }
                        final Context app = getApplicationContext();
                        new Thread(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    engine.eraseAll();
                                    DetailedData.reset();
                                } finally {
                                    ERASING.set(false);
                                }
                                ui.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        MonitorService.stopAlarm(app);
                                        MonitorService.refreshNotification(app);
                                        Toast.makeText(app, app.getString(R.string.erased), Toast.LENGTH_SHORT).show();
                                        if (!isFinishing() && !isDestroyed()) {
                                            recreate();
                                        }
                                    }
                                });
                            }
                        }, "batteryx-erase").start();
                    }
                })
                .setNegativeButton(getString(R.string.cancel), null));
    }

    private void showDialog(AlertDialog.Builder builder) {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (activeDialog != null) {
            activeDialog.dismiss();
        }
        activeDialog = builder.show();
    }

    private String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }
}
