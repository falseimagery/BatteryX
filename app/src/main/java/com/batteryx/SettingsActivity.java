package com.batteryx;

import android.animation.ObjectAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.LinearInterpolator;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** Settings, opened from the gear icon. Single-page OLED card layout with zero scrolling. */
public final class SettingsActivity extends Activity {
    private static final int[] SOT_DAYS = {1, 2, 3, 5, 7, 10, 14, 21, 30, 60, 90};
    private static final int[] HEALTH_DAYS = {7, 14, 30, 60, 90, 180, 365};
    private static final int[] MIN_CHARGE = {20, 30, 40, 50, 60, 70, 80};
    private static final int REQ_EXPORT = 1;
    private static final int REQ_UNKNOWN_SOURCES = 2;
    private static final long SENSOR_REFRESH_MS = 2000L;
    private static final long UPDATE_CACHE_TTL_MS = 15 * 60_000L;
    private static final String KEY_PENDING_INSTALL = "pending_install";
    private static final String KEY_LATEST_AVAILABLE = "latest_available";

    private interface IntChange {
        void onChange(int value);
    }

    private interface Label {
        String of(int value);
    }

    private static final int OP_IDLE = 0;
    private static final int OP_CHECKING = 1;
    private static final int OP_DOWNLOADING = 2;

    private static final AtomicBoolean EXPORTING = new AtomicBoolean(false);
    private static final AtomicBoolean UPDATING = new AtomicBoolean(false);
    private static volatile int updateOp = OP_IDLE;
    private static volatile Updater.Release pendingInstall;
    private static volatile Updater.Release latestAvailable;
    private static volatile long latestAvailableAtElapsed;
    private static WeakReference<SettingsActivity> activeInstance = new WeakReference<>(null);

    private static final int UPDATE_STATE_IDLE = 0;
    private static final int UPDATE_STATE_BUSY = 1;
    private static final int UPDATE_STATE_UP_TO_DATE = 2;
    private static final int UPDATE_STATE_AVAILABLE = 3;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Engine engine;
    private Settings st;
    private LinearLayout content;
    private TextView sensorView;
    private TextView updatePill;
    private ImageView updateIcon;
    private ObjectAnimator updateSpinner;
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
        activeInstance = new WeakReference<>(this);
        engine = Engine.get(this);
        st = engine.settings;
        if (savedInstanceState != null) {
            if (pendingInstall == null) {
                pendingInstall = Updater.Release.fromBundle(savedInstanceState.getBundle(KEY_PENDING_INSTALL));
            }
            if (latestAvailable == null) {
                Updater.Release restored = Updater.Release.fromBundle(
                        savedInstanceState.getBundle(KEY_LATEST_AVAILABLE));
                if (restored != null) {
                    latestAvailable = restored;
                    latestAvailableAtElapsed = SystemClock.elapsedRealtime();
                }
            }
        }
        if (!UPDATING.get()) {
            Updater.cleanupCache(getApplicationContext());
        }
        build();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        Updater.Release pending = pendingInstall;
        if (pending != null) {
            outState.putBundle(KEY_PENDING_INSTALL, pending.toBundle());
        }
        Updater.Release avail = latestAvailable;
        if (avail != null) {
            outState.putBundle(KEY_LATEST_AVAILABLE, avail.toBundle());
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (updateOp != OP_IDLE) {
            startUpdateSpinner();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Coming back from the system's battery optimisation screen: the state may have changed.
        if (ignoringBatteryOptimizations() != shownUnrestricted) {
            recreate();
            return;
        }
        Updater.setForegroundActivity(this);
        ui.removeCallbacks(refreshSensor);
        ui.post(refreshSensor);
        Intent confirm = Updater.takePendingConfirm();
        if (confirm != null) {
            try {
                startActivity(confirm);
            } catch (Exception e) {
                Updater.cleanupCache(this);
                Toast.makeText(this, Lang.s(R.string.update_failed), Toast.LENGTH_LONG).show();
            }
        }
        // Auto-resume a pending update after the user returns from "Install unknown apps" (including after killUid).
        Updater.Release pending = pendingInstall;
        if (pending != null) {
            pendingInstall = null;
            if (getPackageManager().canRequestPackageInstalls()) {
                startDownloadAndInstall(pending);
            }
        }
    }

    @Override
    protected void onPause() {
        Updater.clearForegroundActivity(this);
        ui.removeCallbacks(refreshSensor);
        super.onPause();
    }

    @Override
    protected void onStop() {
        stopUpdateSpinner();
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (activeInstance.get() == this) {
            activeInstance = new WeakReference<>(null);
        }
        stopUpdateSpinner();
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
        bar.setPadding(Ui.dp(this, 8), Ui.dp(this, 8), side, Ui.dp(this, 2));
        TextView back = Ui.text(this, "‹", 30, Ui.TEXT, Ui.LIGHT);
        back.setGravity(Gravity.CENTER);
        back.setContentDescription(Lang.s(R.string.back));
        Ui.pressable(back, 22);
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                finish();
            }
        });
        bar.addView(back, new LinearLayout.LayoutParams(Ui.dp(this, 44), Ui.dp(this, 44)));
        bar.addView(Ui.text(this, Lang.s(R.string.settings), 20, Ui.TEXT, Ui.MEDIUM));
        root.addView(bar, Ui.matchWrap());

        content = Ui.vertical(this);
        content.setPadding(side, 0, side, Ui.dp(this, 8));
        root.addView(new FitLayout(this, content), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                0, 1f));
        setContentView(root);
        Ui.edgeToEdge(this, root);

        Label days = new Label() {
            @Override
            public String of(int value) {
                return Lang.q(R.plurals.days_short, value, value);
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
        LinearLayout gen = sectionCard(R.string.general);
        action(gen, Lang.s(R.string.language), Lang.turkish() ? "Türkçe" : "English", Ui.TEXT2, false,
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        Lang.set(SettingsActivity.this, Lang.turkish() ? Lang.EN : Lang.TR);
                        MonitorService.refreshNotification(SettingsActivity.this);
                        recreate();
                    }
                });
        final TextView unitView = action(gen, Lang.s(R.string.temp_unit), st.fahrenheit() ? "°F" : "°C", Ui.TEXT2, true,
                null);
        ((View) unitView.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                st.setTempUnit(st.fahrenheit() ? Settings.TEMP_C : Settings.TEMP_F);
                unitView.setText(st.fahrenheit() ? "°F" : "°C");
            }
        });

        // Screen-on time
        LinearLayout sotCard = sectionCard(R.string.screen_on_time);
        final TextView method = action(sotCard, Lang.s(R.string.calculate_from), methodName(), Ui.TEXT2, false, null);
        ((View) method.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                st.setSotMethod(st.sotMethod() == Settings.METHOD_PCT ? Settings.METHOD_MAH : Settings.METHOD_PCT);
                method.setText(methodName());
            }
        });
        stepper(sotCard, Lang.s(R.string.data_window), SOT_DAYS, st.sotWindowDays(), days, true, new IntChange() {
            @Override
            public void onChange(int value) {
                st.setSotWindowDays(value);
            }
        });

        // Battery health
        LinearLayout healthCard = sectionCard(R.string.battery_health);
        stepper(healthCard, Lang.s(R.string.health_window), HEALTH_DAYS, st.healthWindowDays(), days, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setHealthWindowDays(value);
                    }
                });
        stepper(healthCard, Lang.s(R.string.minimum_charge), MIN_CHARGE, st.minChargePct(), pct, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setMinChargePct(value);
                    }
                });
        stepper(healthCard, Lang.s(R.string.rated_cycles), ratedOptions(), st.ratedCycles(), plain, false,
                new IntChange() {
                    @Override
                    public void onChange(int value) {
                        st.setRatedCycles(value);
                    }
                });
        final TextView design = action(healthCard, Lang.s(R.string.design_capacity), designText(), Ui.TEXT2, true, null);
        ((View) design.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                editDesign(design);
            }
        });

        // Device
        LinearLayout devCard = sectionCard(R.string.device);
        sensorView = action(devCard, Lang.s(R.string.current_sensor), engine.currentCalibration(), Ui.TEXT2, false,
                null);
        ((View) sensorView.getParent()).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmRecalibrate(sensorView);
            }
        });
        boolean unrestricted = ignoringBatteryOptimizations();
        shownUnrestricted = unrestricted;
        boolean updaterEnabled = Updater.isEnabled(this);
        action(devCard, Lang.s(R.string.battery_optimisation),
                Lang.s(unrestricted ? R.string.unrestricted : R.string.restricted),
                unrestricted ? Ui.ACCENT : Ui.RED, !updaterEnabled, new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openBatteryOptimisation();
                    }
                });
        if (updaterEnabled) {
            buildUpdateRow(devCard);
        }

        // Data
        LinearLayout dataCard = sectionCard(R.string.data);
        command(dataCard, Lang.s(R.string.export_logs), Ui.ACCENT, false, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startExport();
            }
        });
        command(dataCard, Lang.s(R.string.erase_all), Ui.RED, true, new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                confirmErase();
            }
        });

        TextView about = Ui.text(this, "BatteryX " + version(), 11.5f, Ui.TEXT3, Ui.REGULAR);
        about.setGravity(Gravity.CENTER);
        Ui.spring(this, content, 8, 1f);
        content.addView(about, Ui.matchWrap());
    }

    // ---------------------------------------------------------------- controls

    /** A section caption + bordered OLED card, preceded by a flexible spring. */
    private LinearLayout sectionCard(int title) {
        Ui.spring(this, content, 10, 1f);
        TextView t = Ui.caption(this, Lang.s(title));
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMarginStart(Ui.dp(this, 4));
        lp.bottomMargin = Ui.dp(this, 4);
        content.addView(t, lp);
        LinearLayout card = Ui.card(this);
        content.addView(card, Ui.matchWrap());
        return card;
    }

    /** A titled row inside a card with a value on the right; tappable when given a listener. */
    private TextView action(LinearLayout card, String title, String value, int valueColor, boolean last,
                            View.OnClickListener l) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 41));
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
        row.setMinimumHeight(Ui.dp(this, 41));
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
        row.setMinimumHeight(Ui.dp(this, 41));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, 0, Ui.dp(this, 6), 0);
        row.addView(Ui.text(this, title, 14, Ui.TEXT, Ui.REGULAR), Ui.weight(1f));
        int start = 0;
        for (int i = 0; i < options.length; i++) {
            if (options[i] <= current) {
                start = i;
            }
        }
        final int[] index = {start};
        final TextView value = Ui.tabular(Ui.text(this, label.of(options[start]), 14, Ui.TEXT, Ui.MEDIUM));
        value.setGravity(Gravity.CENTER);
        row.addView(stepButton("−", new View.OnClickListener() {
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
        row.addView(stepButton("+", new View.OnClickListener() {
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

    private View stepButton(String label, View.OnClickListener l) {
        TextView b = Ui.text(this, label, 18, Ui.TEXT2, Ui.LIGHT);
        b.setGravity(Gravity.CENTER);
        Ui.pressable(b, 18);
        b.setOnClickListener(l);
        b.setLayoutParams(new LinearLayout.LayoutParams(Ui.dp(this, 36), Ui.dp(this, 36)));
        return b;
    }

    // ---------------------------------------------------------------- actions

    private String methodName() {
        return Lang.s(st.sotMethod() == Settings.METHOD_PCT ? R.string.method_pct : R.string.method_current);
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
            return Lang.s(R.string.unknown);
        }
        return Fmt.mah(design) + (st.designOverride() > 0 ? " " + Lang.s(R.string.custom) : "");
    }

    private void editDesign(final TextView value) {
        FrameLayout wrap = new FrameLayout(this);
        int padH = Ui.dp(this, 24);
        int padV = Ui.dp(this, 8);
        wrap.setPadding(padH, padV, padH, padV);
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint(engine.detectedDesignMah > 0
                ? Lang.s(R.string.detected_hint, String.valueOf(engine.detectedDesignMah)) : "mAh");
        if (st.designOverride() > 0) {
            input.setText(String.valueOf(st.designOverride()));
            input.setSelection(input.getText().length());
        }
        wrap.addView(input, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        AlertDialog.Builder builder = Ui.dialog(this)
                .setTitle(Lang.s(R.string.design_dialog_title))
                .setView(wrap)
                .setPositiveButton(Lang.s(R.string.save), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        String raw = input.getText().toString().trim();
                        if (raw.isEmpty()) {
                            st.setDesignOverride(0);
                            engine.resetGaugeTrust();
                            value.setText(designText());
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
                        } else {
                            Toast.makeText(SettingsActivity.this, Lang.s(R.string.design_invalid),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                })
                .setNegativeButton(Lang.s(R.string.cancel), null);
        if (engine.dualCell) {
            builder.setMessage(Lang.s(R.string.dm_dual_cell_hint));
        }
        showDialog(builder);
    }

    private void confirmRecalibrate(final TextView value) {
        showDialog(Ui.dialog(this)
                .setTitle(Lang.s(R.string.recalibrate_title))
                .setPositiveButton(Lang.s(R.string.recalibrate), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        engine.recalibrateCurrent();
                        value.setText(engine.currentCalibration());
                    }
                })
                .setNegativeButton(Lang.s(R.string.cancel), null));
    }

    private boolean ignoringBatteryOptimizations() {
        PowerManager pm = getSystemService(PowerManager.class);
        return pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
    }

    private void openBatteryOptimisation() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
        } catch (ActivityNotFoundException e) {
            Toast.makeText(this, Lang.s(R.string.not_available_device), Toast.LENGTH_SHORT).show();
        }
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
            Toast.makeText(this, Lang.s(R.string.not_available_device), Toast.LENGTH_SHORT).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_UNKNOWN_SOURCES) {
            Updater.Release pending = pendingInstall;
            pendingInstall = null;
            if (pending != null && getPackageManager().canRequestPackageInstalls()) {
                startDownloadAndInstall(pending);
            }
            return;
        }
        if (requestCode != REQ_EXPORT || resultCode != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        if (!EXPORTING.compareAndSet(false, true)) {
            return;
        }
        Toast.makeText(this, Lang.s(R.string.exporting), Toast.LENGTH_SHORT).show();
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
                        Toast.makeText(app, Lang.s(done ? R.string.exported : R.string.export_failed),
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
                .setTitle(Lang.s(R.string.erase_title))
                .setMessage(Lang.s(R.string.erase_message))
                .setPositiveButton(Lang.s(R.string.erase), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        engine.eraseAll();
                        DetailedData.reset();
                        latestAvailable = null;
                        latestAvailableAtElapsed = 0;
                        pendingInstall = null;
                        Updater.clearPendingConfirm();
                        Toast.makeText(SettingsActivity.this, Lang.s(R.string.erased), Toast.LENGTH_SHORT).show();
                        recreate();
                    }
                })
                .setNegativeButton(Lang.s(R.string.cancel), null));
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

    private void buildUpdateRow(LinearLayout card) {
        LinearLayout row = Ui.horizontal(this);
        row.setMinimumHeight(Ui.dp(this, 44));
        int hPad = Ui.dp(this, 14);
        row.setPadding(hPad, Ui.dp(this, 4), hPad, Ui.dp(this, 4));
        Ui.pressable(row, 14);

        // Circular emerald icon badge
        int badgeSz = Ui.dp(this, 26);
        FrameLayout badge = new FrameLayout(this);
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setShape(GradientDrawable.OVAL);
        badgeBg.setColor(0xFF10261D);
        badgeBg.setStroke(Math.max(1, Ui.dp(this, 1)), 0xFF1F4F3B);
        badge.setBackground(badgeBg);

        updateIcon = new ImageView(this);
        updateIcon.setImageResource(R.drawable.ic_update);
        int icoSz = Ui.dp(this, 14);
        badge.addView(updateIcon, new FrameLayout.LayoutParams(icoSz, icoSz, Gravity.CENTER));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(badgeSz, badgeSz);
        blp.setMarginEnd(Ui.dp(this, 10));
        row.addView(badge, blp);

        TextView title = Ui.text(this, Lang.s(R.string.check_updates), 14, Ui.TEXT, Ui.MEDIUM);
        title.setSingleLine(true);
        title.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(title, Ui.weight(1f));

        updatePill = Ui.text(this, "", 12, Ui.ACCENT, Ui.MEDIUM);
        updatePill.setSingleLine(true);
        updatePill.setGravity(Gravity.CENTER);
        updatePill.setPadding(Ui.dp(this, 12), Ui.dp(this, 5), Ui.dp(this, 12), Ui.dp(this, 5));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.setMarginStart(Ui.dp(this, 10));
        row.addView(updatePill, plp);

        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                checkForUpdates();
            }
        });
        card.addView(row, Ui.matchWrap());

        int op = updateOp;
        if (op == OP_CHECKING) {
            setUpdateState(UPDATE_STATE_BUSY, Lang.s(R.string.checking_updates));
        } else if (op == OP_DOWNLOADING) {
            setUpdateState(UPDATE_STATE_BUSY, Lang.s(R.string.updating));
        } else {
            Updater.Release avail = latestAvailable;
            if (avail != null
                    && SystemClock.elapsedRealtime() - latestAvailableAtElapsed < UPDATE_CACHE_TTL_MS
                    && Updater.compareVersions(avail.version, version()) > 0) {
                setUpdateState(UPDATE_STATE_AVAILABLE, "↓ v" + avail.version);
            } else {
                setUpdateState(UPDATE_STATE_IDLE, Lang.s(R.string.check_btn));
            }
        }
    }

    private void setUpdateState(int state, String label) {
        if (updatePill == null || isFinishing() || isDestroyed()) {
            return;
        }
        updatePill.setText(label);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(Ui.dp(this, 14));
        int strokeW = Math.max(1, Ui.dp(this, 1));
        switch (state) {
            case UPDATE_STATE_AVAILABLE:
                bg.setColor(Ui.ACCENT);
                updatePill.setTextColor(0xFF050B08);
                updatePill.setTypeface(Ui.MEDIUM);
                stopUpdateSpinner();
                break;
            case UPDATE_STATE_BUSY:
                bg.setColor(0xFF161A20);
                bg.setStroke(strokeW, 0xFF2A313D);
                updatePill.setTextColor(Ui.TEXT2);
                updatePill.setTypeface(Ui.REGULAR);
                startUpdateSpinner();
                break;
            case UPDATE_STATE_UP_TO_DATE:
                bg.setColor(0xFF0D2119);
                bg.setStroke(strokeW, 0xFF266B4F);
                updatePill.setTextColor(Ui.ACCENT);
                updatePill.setTypeface(Ui.MEDIUM);
                stopUpdateSpinner();
                break;
            default:
                bg.setColor(0xFF10261D);
                bg.setStroke(strokeW, 0xFF266B4F);
                updatePill.setTextColor(Ui.ACCENT);
                updatePill.setTypeface(Ui.MEDIUM);
                stopUpdateSpinner();
                break;
        }
        updatePill.setBackground(bg);
    }

    private void startUpdateSpinner() {
        if (updateIcon == null) {
            return;
        }
        if (updateSpinner == null) {
            updateSpinner = ObjectAnimator.ofFloat(updateIcon, "rotation", 0f, 360f);
            updateSpinner.setDuration(900);
            updateSpinner.setRepeatCount(ObjectAnimator.INFINITE);
            updateSpinner.setInterpolator(new LinearInterpolator());
        }
        if (!updateSpinner.isRunning()) {
            updateSpinner.start();
        }
    }

    private void stopUpdateSpinner() {
        if (updateSpinner != null) {
            updateSpinner.cancel();
            updateSpinner = null;
        }
        if (updateIcon != null) {
            updateIcon.setRotation(0f);
        }
    }

    private void checkForUpdates() {
        if (UPDATING.get()) {
            return;
        }
        final String current = version();
        Updater.Release cached = latestAvailable;
        if (cached != null
                && SystemClock.elapsedRealtime() - latestAvailableAtElapsed < UPDATE_CACHE_TTL_MS
                && Updater.compareVersions(cached.version, current) > 0) {
            showUpdateDialog(cached);
            return;
        }
        if (!UPDATING.compareAndSet(false, true)) {
            return;
        }
        updateOp = OP_CHECKING;
        setUpdateState(UPDATE_STATE_BUSY, Lang.s(R.string.checking_updates));
        runUpdateCheck(getApplicationContext(), current);
    }

    private static void runUpdateCheck(final Context app, final String currentVersion) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                Updater.Release found = null;
                boolean failed = false;
                try {
                    found = Updater.fetchLatest(currentVersion);
                } catch (Exception e) {
                    failed = true;
                } finally {
                    final Updater.Release rel = found;
                    final boolean err = failed;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            updateOp = OP_IDLE;
                            UPDATING.set(false);
                            SettingsActivity act = activeInstance.get();
                            if (err || rel == null) {
                                if (act != null) {
                                    act.setUpdateState(UPDATE_STATE_IDLE, Lang.s(R.string.check_btn));
                                }
                                Toast.makeText(app, Lang.s(R.string.update_check_failed), Toast.LENGTH_SHORT).show();
                                return;
                            }
                            if (Updater.compareVersions(rel.version, currentVersion) > 0) {
                                latestAvailable = rel;
                                latestAvailableAtElapsed = SystemClock.elapsedRealtime();
                                if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                                    act.setUpdateState(UPDATE_STATE_AVAILABLE, "↓ v" + rel.version);
                                    act.showUpdateDialog(rel);
                                }
                            } else {
                                latestAvailable = null;
                                latestAvailableAtElapsed = 0;
                                if (act != null) {
                                    act.setUpdateState(UPDATE_STATE_UP_TO_DATE, "✓ " + Lang.s(R.string.up_to_date));
                                }
                                Toast.makeText(app, Lang.s(R.string.up_to_date), Toast.LENGTH_SHORT).show();
                            }
                        }
                    });
                }
            }
        }, "batteryx-update-check").start();
    }

    private void showUpdateDialog(final Updater.Release rel) {
        String size = rel.sizeBytes > 0 ? Math.max(1, Math.round(rel.sizeBytes / 1024.0)) + " KB" : "APK";
        String msg = Lang.s(R.string.update_available_body, rel.version, size);
        if (rel.notes != null && !rel.notes.isEmpty()) {
            msg = msg + "\n\n" + rel.notes;
        }
        showDialog(Ui.dialog(this)
                .setTitle(Lang.s(R.string.update_available_title, rel.version))
                .setMessage(msg)
                .setPositiveButton(Lang.s(R.string.update_now), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        beginUpdate(rel);
                    }
                })
                .setNegativeButton(Lang.s(R.string.cancel), null));
    }

    private void beginUpdate(Updater.Release rel) {
        if (!getPackageManager().canRequestPackageInstalls()) {
            pendingInstall = rel;
            Toast.makeText(this, Lang.s(R.string.update_allow_install), Toast.LENGTH_LONG).show();
            try {
                Intent i = new Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivityForResult(i, REQ_UNKNOWN_SOURCES);
            } catch (ActivityNotFoundException e) {
                pendingInstall = null;
                Toast.makeText(this, Lang.s(R.string.not_available_device), Toast.LENGTH_SHORT).show();
            }
            return;
        }
        startDownloadAndInstall(rel);
    }

    private void startDownloadAndInstall(final Updater.Release rel) {
        if (!UPDATING.compareAndSet(false, true)) {
            return;
        }
        updateOp = OP_DOWNLOADING;
        setUpdateState(UPDATE_STATE_BUSY, Lang.s(R.string.updating));
        runUpdateDownload(getApplicationContext(), rel, version());
    }

    private static void runUpdateDownload(final Context app, final Updater.Release rel, final String currentVersion) {
        final Handler main = new Handler(Looper.getMainLooper());
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean ok = false;
                try {
                    Updater.downloadAndInstall(app, rel, currentVersion);
                    ok = true;
                } catch (Exception e) {
                    ok = false;
                } finally {
                    final boolean done = ok;
                    main.post(new Runnable() {
                        @Override
                        public void run() {
                            updateOp = OP_IDLE;
                            UPDATING.set(false);
                            SettingsActivity act = activeInstance.get();
                            if (!done) {
                                latestAvailable = null;
                                latestAvailableAtElapsed = 0;
                                if (act != null) {
                                    act.setUpdateState(UPDATE_STATE_IDLE, Lang.s(R.string.check_btn));
                                }
                                Toast.makeText(app, Lang.s(R.string.update_failed), Toast.LENGTH_LONG).show();
                            } else if (act != null) {
                                act.setUpdateState(UPDATE_STATE_AVAILABLE, "↓ v" + rel.version);
                            }
                        }
                    });
                }
            }
        }, "batteryx-update-dl").start();
    }

    private String version() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "";
        }
    }
}
