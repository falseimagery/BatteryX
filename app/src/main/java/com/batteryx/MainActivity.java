package com.batteryx;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

/** Main screen hosting the 4-tab OLED battery analytics dashboard (Overview, Health, Charges, Thermal). */
public final class MainActivity extends Activity {
    private static final long REFRESH_MS = 2000L;
    private static final String KEY_OPT_PROMPT_SHOWN = "opt_prompt_shown";
    private static final String KEY_DESIGN_PROMPT_SHOWN = "design_prompt_shown";
    private static final String KEY_SELECTED_CHARGE = "selected_charge_start";
    private static final String KEY_ACTIVE_TAB = "active_tab";
    private static final int DIALOG_NONE = 0;
    private static final int DIALOG_OPT = 1;
    private static final int DIALOG_DESIGN = 2;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Stats are computed off the main thread: rebuilding aggregates reads the database. */
    private HandlerThread worker;
    private Handler background;
    private Engine engine;
    private DetailedView detailedView;
    private long selectedChargeStart = -1;
    /** Bumped on every resume and pause, so a result computed for an earlier one is dropped. */
    private int generation;
    private AlertDialog activeDialog;
    private int activeDialogKind = DIALOG_NONE;
    private boolean optPromptShown;
    private boolean designPromptShown;
    private boolean leftForSettings;
    private boolean resumingFromSettings;

    private View liveDot;

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            computeAndBind(generation);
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
        int savedTab = DetailedView.TAB_OVERVIEW;
        if (savedInstanceState != null) {
            optPromptShown = savedInstanceState.getBoolean(KEY_OPT_PROMPT_SHOWN, false);
            designPromptShown = savedInstanceState.getBoolean(KEY_DESIGN_PROMPT_SHOWN, false);
            selectedChargeStart = savedInstanceState.getLong(KEY_SELECTED_CHARGE, -1L);
            savedTab = savedInstanceState.getInt(KEY_ACTIVE_TAB, DetailedView.TAB_OVERVIEW);
        }
        engine = Engine.get(this);
        worker = new HandlerThread("batteryx-stats");
        worker.start();
        background = new Handler(worker.getLooper());
        build();
        if (savedTab != DetailedView.TAB_OVERVIEW) {
            detailedView.setActiveTab(savedTab);
        }
        MonitorService.start(this);
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(KEY_OPT_PROMPT_SHOWN, optPromptShown);
        outState.putBoolean(KEY_DESIGN_PROMPT_SHOWN, designPromptShown);
        outState.putLong(KEY_SELECTED_CHARGE, selectedChargeStart);
        if (detailedView != null) {
            outState.putInt(KEY_ACTIVE_TAB, detailedView.activeTab());
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        MonitorService.stopAlarm(this);
        if (!MonitorService.isRunning()) {
            MonitorService.start(this);
        }
        resumingFromSettings = leftForSettings;
        leftForSettings = false;
        if (activeDialog != null && activeDialog.isShowing()) {
            if ((activeDialogKind == DIALOG_OPT && SettingsActivity.ignoringBatteryOptimizations(this))
                    || (activeDialogKind == DIALOG_DESIGN && engine.designMah() > 0)) {
                AlertDialog old = activeDialog;
                activeDialog = null;
                activeDialogKind = DIALOG_NONE;
                old.dismiss();
            }
        }
        showNextStartupDialog();
        generation++;
        ui.removeCallbacks(refresh);
        computeAndBind(generation);
    }

    @Override
    protected void onPause() {
        generation++;
        ui.removeCallbacks(refresh);
        background.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onStop() {
        // Reset startup prompt gates when leaving the app (not when opening Settings) so reopening reminds cleanly.
        if (!leftForSettings && !isChangingConfigurations()) {
            optPromptShown = false;
            designPromptShown = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) {
            activeDialog.setOnDismissListener(null);
            activeDialog.dismiss();
            activeDialog = null;
            activeDialogKind = DIALOG_NONE;
        }
        if (detailedView != null) {
            detailedView.destroy();
        }
        ui.removeCallbacksAndMessages(null);
        background.removeCallbacksAndMessages(null);
        worker.quitSafely();
        super.onDestroy();
    }

    private void updateDialogSuppression() {
        if (detailedView != null) {
            detailedView.setDialogsSuppressed(activeDialog != null && activeDialog.isShowing());
        }
    }

    /**
     * Runs startup alerts strictly one at a time so Battery Optimisation and Missing Design Capacity never
     * overlap or race across Settings hops or configuration changes.
     */
    private void showNextStartupDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (activeDialog != null && activeDialog.isShowing()) {
            updateDialogSuppression();
            return;
        }
        if (!SettingsActivity.ignoringBatteryOptimizations(this) && !optPromptShown && !resumingFromSettings) {
            optPromptShown = true;
            showBatteryOptDialog();
            return;
        }
        if (engine.designMah() <= 0 && !designPromptShown) {
            designPromptShown = true;
            showMissingDesignDialog();
            return;
        }
        updateDialogSuppression();
    }

    private void showBatteryOptDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        final AlertDialog dlg = Ui.dialog(this)
                .setTitle(getString(R.string.opt_prompt_title))
                .setMessage(getString(R.string.opt_prompt_message))
                .setPositiveButton(getString(R.string.opt_prompt_open), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (SettingsActivity.openBatteryOptimisation(MainActivity.this)) {
                            leftForSettings = true;
                        }
                    }
                })
                .setNegativeButton(getString(R.string.opt_prompt_later), null)
                .create();
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (activeDialog == dlg) {
                    activeDialog = null;
                    activeDialogKind = DIALOG_NONE;
                }
                updateDialogSuppression();
                if (!leftForSettings && !isFinishing() && !isDestroyed()) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            showNextStartupDialog();
                        }
                    });
                }
            }
        });
        activeDialog = dlg;
        activeDialogKind = DIALOG_OPT;
        updateDialogSuppression();
        dlg.show();
    }

    private void showMissingDesignDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        FrameLayout wrap = new FrameLayout(this);
        int padH = Ui.dp(this, 24);
        int padV = Ui.dp(this, 8);
        wrap.setPadding(padH, padV, padH, padV);
        final EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setHint("mAh");
        wrap.addView(input, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        final AlertDialog dlg = Ui.dialog(this)
                .setTitle(getString(R.string.design_prompt_title))
                .setMessage(getString(R.string.design_prompt_message))
                .setView(wrap)
                .setPositiveButton(getString(R.string.save), null)
                .setNegativeButton(getString(R.string.opt_prompt_later), null)
                .create();
        dlg.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface dialog) {
                dlg.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        String raw = input.getText().toString().trim();
                        int mah = -1;
                        try {
                            mah = Integer.parseInt(raw);
                        } catch (NumberFormatException ignored) {
                            mah = -1;
                        }
                        if (mah >= 500 && mah <= 30_000) {
                            engine.settings.setDesignOverride(mah);
                            engine.resetGaugeTrust();
                            MonitorService.refreshNotification(MainActivity.this);
                            dlg.dismiss();
                            triggerRefreshNow();
                        } else {
                            Toast.makeText(MainActivity.this, getString(R.string.design_invalid),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        });
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                if (activeDialog == dlg) {
                    activeDialog = null;
                    activeDialogKind = DIALOG_NONE;
                }
                updateDialogSuppression();
            }
        });
        activeDialog = dlg;
        activeDialogKind = DIALOG_DESIGN;
        updateDialogSuppression();
        dlg.show();
    }

    private void computeAndBind(final int gen) {
        final long wantedCharge = selectedChargeStart;
        background.post(new Runnable() {
            @Override
            public void run() {
                final Snapshot s = Stats.compute(engine);
                final DetailedData d = DetailedData.compute(engine, s, wantedCharge);
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != generation || isFinishing() || isDestroyed()) {
                            return;
                        }
                        if (d != null && selectedChargeStart > 0 && d.selectedChargeStart != selectedChargeStart) {
                            selectedChargeStart = d.selectedChargeStart;
                        }
                        Ui.setDotColor(liveDot, MonitorService.isRunning() ? Ui.ACCENT : Ui.AMBER);
                        detailedView.bind(s, d);
                        ui.postDelayed(refresh, REFRESH_MS);
                    }
                });
            }
        });
    }

    private void triggerRefreshNow() {
        generation++;
        ui.removeCallbacks(refresh);
        computeAndBind(generation);
    }

    private void build() {
        LinearLayout root = Ui.vertical(this);
        root.setBackgroundColor(Ui.BG);
        int side = Ui.dp(this, 20);

        // Top bar: app name + live dot on left, minimalist gear icon on right
        LinearLayout bar = Ui.horizontal(this);
        bar.setPadding(side, Ui.dp(this, 8), Ui.dp(this, 10), Ui.dp(this, 2));
        LinearLayout brand = Ui.horizontal(this);
        brand.addView(Ui.text(this, getString(R.string.app_name), 20, Ui.TEXT, Ui.MEDIUM));
        liveDot = Ui.dot(this, 6, Ui.ACCENT);
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) liveDot.getLayoutParams();
        dlp.setMarginStart(Ui.dp(this, 8));
        brand.addView(liveDot, dlp);
        bar.addView(brand, Ui.weight(1f));

        ImageView gear = new ImageView(this);
        gear.setImageResource(R.drawable.ic_settings);
        gear.setScaleType(ImageView.ScaleType.CENTER);
        gear.setContentDescription(getString(R.string.settings));
        Ui.pressable(gear, 22);
        gear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                leftForSettings = true;
                startActivity(new Intent(MainActivity.this, SettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
        });
        int btnSize = Ui.dp(this, 44);
        bar.addView(gear, new LinearLayout.LayoutParams(btnSize, btnSize));
        root.addView(bar, Ui.matchWrap());

        detailedView = new DetailedView(this, engine, new DetailedView.ChargeListener() {
            @Override
            public void onSelectCharge(long chargeStart) {
                selectedChargeStart = chargeStart;
                triggerRefreshNow();
            }

            @Override
            public void onChargesMutated() {
                triggerRefreshNow();
            }
        });
        root.addView(new FitLayout(this, detailedView.page),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        Ui.edgeToEdge(this, root);
    }
}
