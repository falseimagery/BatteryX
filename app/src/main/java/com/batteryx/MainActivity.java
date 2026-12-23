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
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;

/** Main screen hosting the 4-tab OLED battery analytics dashboard (Overview, Health, Charges, Thermal). */
public final class MainActivity extends Activity {
    private static final long REFRESH_MS = 2000L;
    private static final String KEY_OPT_PROMPT_SHOWN = "opt_prompt_shown";
    private static final String KEY_SELECTED_CHARGE = "selected_charge_start";
    private static final String KEY_ACTIVE_TAB = "active_tab";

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
    private boolean optPromptShown;
    private boolean leftForSettings;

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
        boolean returningFromSettings = leftForSettings;
        leftForSettings = false;
        if (SettingsActivity.ignoringBatteryOptimizations(this)) {
            if (activeDialog != null) {
                activeDialog.dismiss();
                activeDialog = null;
            }
        } else if (!optPromptShown && !returningFromSettings) {
            optPromptShown = true;
            showBatteryOptDialog();
        }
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
        // Reset prompt gate when leaving the app (not when opening Settings) so reopening reminds again.
        if (!leftForSettings && !isChangingConfigurations()) {
            optPromptShown = false;
        }
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
        if (detailedView != null) {
            detailedView.destroy();
        }
        ui.removeCallbacksAndMessages(null);
        background.removeCallbacksAndMessages(null);
        worker.quitSafely();
        super.onDestroy();
    }

    private void showBatteryOptDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (activeDialog != null) {
            activeDialog.dismiss();
        }
        activeDialog = Ui.dialog(this)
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
                .show();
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
