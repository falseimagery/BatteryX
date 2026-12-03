package com.batteryx;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;

/** Main screen hosting the 4-tab OLED battery analytics dashboard (Overview, Health, Charges, Thermal). */
public final class MainActivity extends Activity {
    private static final long REFRESH_MS = 2000L;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Stats are computed off the main thread: rebuilding aggregates reads the database. */
    private HandlerThread worker;
    private Handler background;
    private Engine engine;
    private String createdLanguage;
    private DetailedView detailedView;
    private long selectedChargeStart = -1;
    /** Bumped on every resume and pause, so a result computed for an earlier one is dropped. */
    private int generation;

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
        createdLanguage = Lang.code();
        engine = Engine.get(this);
        worker = new HandlerThread("batteryx-stats");
        worker.start();
        background = new Handler(worker.getLooper());
        build();
        MonitorService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!Lang.code().equals(createdLanguage)) {
            recreate(); // language was changed in Settings
            return;
        }
        Updater.setForegroundActivity(this);
        Intent confirm = Updater.takePendingConfirm();
        if (confirm != null) {
            try {
                startActivity(confirm);
            } catch (Exception e) {
                Updater.cleanupCache(this);
                Toast.makeText(this, Lang.s(R.string.update_failed), Toast.LENGTH_LONG).show();
            }
        }
        if (!MonitorService.isRunning()) {
            MonitorService.start(this);
        }
        generation++;
        ui.removeCallbacks(refresh);
        computeAndBind(generation);
    }

    @Override
    protected void onPause() {
        Updater.clearForegroundActivity(this);
        generation++;
        ui.removeCallbacks(refresh);
        background.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        background.removeCallbacksAndMessages(null);
        worker.quitSafely();
        super.onDestroy();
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
        gear.setContentDescription(Lang.s(R.string.settings));
        Ui.pressable(gear, 22);
        gear.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP));
            }
        });
        int btnSize = Ui.dp(this, 44);
        bar.addView(gear, new LinearLayout.LayoutParams(btnSize, btnSize));
        root.addView(bar, Ui.matchWrap());

        detailedView = new DetailedView(this, engine, new DetailedView.ChargeSelectListener() {
            @Override
            public void onSelectCharge(long chargeStart) {
                selectedChargeStart = chargeStart;
                generation++;
                ui.removeCallbacks(refresh);
                computeAndBind(generation);
            }
        });
        root.addView(new FitLayout(this, detailedView.page),
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(root);
        Ui.edgeToEdge(this, root);
    }
}
