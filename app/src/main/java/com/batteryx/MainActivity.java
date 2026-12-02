package com.batteryx;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

/** The one page: pure continuous screen-on time, drain, battery health and temperature on a single OLED screen. */
public final class MainActivity extends Activity {
    private static final long REFRESH_MS = 2000L;
    /** Past ten years a projection from charge cycles alone means little, so it reads ">10 yrs". */
    private static final long MAX_PROJECTION_DAYS = 3650;
    private static final double SOT_SURE_PCT = 70;
    private static final double SOT_FAIR_PCT = 50;
    private static final double HEALTH_SURE_PCT = 80;
    private static final double HEALTH_FAIR_PCT = 60;
    private static final float TEMP_WARM_C = 40f;
    private static final float TEMP_HOT_C = 43f;

    private static final int DETAIL_SOT_CONF = 0;
    private static final int DETAIL_FULL_SOT = 1;
    private static final int DETAIL_ON_DRAIN = 2;
    private static final int DETAIL_OFF_DRAIN = 3;
    private static final int DETAIL_HEALTH = 4;
    private static final int DETAIL_HEALTH_CONF = 5;
    private static final int DETAIL_CYCLES = 6;
    private static final int DETAIL_TO80 = 7;
    private static final int DETAIL_TEMP = 8;

    private final Handler ui = new Handler(Looper.getMainLooper());
    /** Stats are computed off the main thread: rebuilding aggregates reads the database. */
    private HandlerThread worker;
    private Handler background;
    private Engine engine;
    private String createdLanguage;
    private boolean createdDetailed;
    private Snapshot lastSnapshot;
    private DetailedView detailedView;
    private long selectedChargeStart = -1;
    /** Bumped on every resume and pause, so a result computed for an earlier one is dropped. */
    private int generation;

    private View liveDot;
    private TextView sotLeft;
    private TextView levelBadge;
    private View barFill;
    private View barRest;
    private TextView sotSub;
    private LinearLayout sotSureWrap;
    private View sotSureDot;
    private TextView sotSure;
    private TextView fullSot;
    private TextView sotDrain;
    private TextView standby;
    private TextView health;
    private TextView confidence;
    private TextView cycles;
    private TextView to80;
    private TextView tempMin;
    private TextView tempMax;
    private TextView tempAvg;
    private TextView tempNow;
    private AlertDialog activeDialog;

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
        createdDetailed = engine.settings.detailedMode();
        worker = new HandlerThread("batteryx-stats");
        worker.start();
        background = new Handler(worker.getLooper());
        build();
        MonitorService.start(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!Lang.code().equals(createdLanguage) || engine.settings.detailedMode() != createdDetailed) {
            recreate(); // language or Detailed mode was changed in Settings
            return;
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
        generation++;
        ui.removeCallbacks(refresh);
        background.removeCallbacksAndMessages(null);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (activeDialog != null) {
            activeDialog.dismiss();
            activeDialog = null;
        }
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
                final DetailedData d = createdDetailed ? DetailedData.compute(engine, s, wantedCharge) : null;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        if (gen != generation || isFinishing() || isDestroyed()) {
                            return;
                        }
                        lastSnapshot = s;
                        if (createdDetailed && detailedView != null) {
                            if (d != null && selectedChargeStart > 0 && d.selectedChargeStart != selectedChargeStart) {
                                selectedChargeStart = d.selectedChargeStart;
                            }
                            Ui.setDotColor(liveDot, MonitorService.isRunning() ? Ui.ACCENT : Ui.AMBER);
                            detailedView.bind(s, d);
                        } else {
                            bind(s);
                        }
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
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
        int btnSize = Ui.dp(this, 44);
        bar.addView(gear, new LinearLayout.LayoutParams(btnSize, btnSize));
        root.addView(bar, Ui.matchWrap());

        if (createdDetailed) {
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
            return;
        }

        // Single-screen page wrapped in FitLayout (never scrolls, spreads spare space evenly)
        LinearLayout page = Ui.vertical(this);
        page.setPadding(side, 0, side, Ui.dp(this, 10));
        root.addView(new FitLayout(this, page), new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0,
                1f));

        // Hero: Pure continuous screen-on time left
        Ui.spring(this, page, 8, 0.8f);
        page.addView(Ui.caption(this, Lang.s(R.string.sot_left)), Ui.matchWrap());

        LinearLayout heroRow = Ui.horizontal(this);
        heroRow.setGravity(Gravity.BOTTOM);
        LinearLayout.LayoutParams hrLp = Ui.matchWrap();
        hrLp.topMargin = Ui.dp(this, 6);
        sotLeft = Ui.tabular(Ui.text(this, "—", 56, Ui.TEXT, Ui.THIN));
        sotLeft.setLetterSpacing(-0.025f);
        heroRow.addView(sotLeft, Ui.weight(1f));
        levelBadge = Ui.tabular(Ui.text(this, "", 15, Ui.ACCENT, Ui.MEDIUM));
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        blp.bottomMargin = Ui.dp(this, 7);
        heroRow.addView(levelBadge, blp);
        page.addView(heroRow, hrLp);

        // Slim 3dp battery level bar
        LinearLayout barTrack = Ui.horizontal(this);
        barTrack.setWeightSum(100f);
        barTrack.setBackground(Ui.pill(this, 2, Ui.TRACK));
        barTrack.setClipToOutline(true);
        barFill = new View(this);
        barFill.setBackground(Ui.pill(this, 2, Ui.ACCENT));
        barRest = new View(this);
        barTrack.addView(barFill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f));
        barTrack.addView(barRest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100f));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(this, 3));
        tlp.topMargin = Ui.dp(this, 12);
        page.addView(barTrack, tlp);

        // Live status + confidence row (fixed height so layout never shifts)
        LinearLayout subRow = Ui.horizontal(this);
        LinearLayout.LayoutParams srLp = Ui.matchWrap();
        srLp.topMargin = Ui.dp(this, 10);
        sotSub = Ui.tabular(Ui.text(this, Lang.s(R.string.measuring), 13.5f, Ui.TEXT2, Ui.REGULAR));
        sotSub.setSingleLine(true);
        sotSub.setEllipsize(TextUtils.TruncateAt.END);
        subRow.addView(sotSub, Ui.weight(1f));

        sotSureWrap = Ui.horizontal(this);
        sotSureWrap.setPadding(Ui.dp(this, 6), Ui.dp(this, 4), 0, Ui.dp(this, 4));
        sotSureDot = Ui.dot(this, 6, Ui.ACCENT);
        LinearLayout.LayoutParams sdlp = (LinearLayout.LayoutParams) sotSureDot.getLayoutParams();
        sdlp.setMarginEnd(Ui.dp(this, 6));
        sotSureWrap.addView(sotSureDot, sdlp);
        sotSure = Ui.tabular(Ui.text(this, "", 13, Ui.ACCENT, Ui.MEDIUM));
        sotSureWrap.addView(sotSure);
        sotSureWrap.setVisibility(View.INVISIBLE);
        Ui.pressable(sotSureWrap, 8);
        sotSureWrap.setOnClickListener(detailClick(DETAIL_SOT_CONF));
        subRow.addView(sotSureWrap);
        page.addView(subRow, srLp);

        // Section 1: Drain
        section(page, R.string.sec_drain, 16);
        LinearLayout drainCard = Ui.card(this);
        fullSot = Ui.cardRow(this, drainCard, Lang.s(R.string.full_charge_sot), false, detailClick(DETAIL_FULL_SOT));
        sotDrain = Ui.cardRow(this, drainCard, Lang.s(R.string.screen_on_drain), false, detailClick(DETAIL_ON_DRAIN));
        standby = Ui.cardRow(this, drainCard, Lang.s(R.string.standby_drain), true, detailClick(DETAIL_OFF_DRAIN));
        page.addView(drainCard, Ui.matchWrap());

        // Section 2: Battery
        section(page, R.string.sec_battery, 14);
        LinearLayout batteryCard = Ui.card(this);
        health = Ui.cardRow(this, batteryCard, Lang.s(R.string.battery_health), false, detailClick(DETAIL_HEALTH));
        confidence = Ui.cardRow(this, batteryCard, Lang.s(R.string.confidence,
                Fmt.pct(Stats.CONFIDENCE_TOLERANCE_PCT, 0)), false, detailClick(DETAIL_HEALTH_CONF));
        cycles = Ui.cardRow(this, batteryCard, Lang.s(R.string.cycle_count), false, detailClick(DETAIL_CYCLES));
        to80 = Ui.cardRow(this, batteryCard, Lang.s(R.string.health80_in, Fmt.pct(80)), true, detailClick(DETAIL_TO80));
        page.addView(batteryCard, Ui.matchWrap());

        // Section 3: Temperature (4-column card: Min | Max | Avg | Now)
        section(page, R.string.sec_temperature, 14);
        LinearLayout tempCard = Ui.card(this);
        LinearLayout tempStrip = Ui.horizontal(this);
        tempStrip.setPadding(0, Ui.dp(this, 10), 0, Ui.dp(this, 10));
        Ui.pressable(tempStrip, 0);
        tempStrip.setOnClickListener(detailClick(DETAIL_TEMP));
        tempMin = tempCell(tempStrip, R.string.temp_min, Ui.TEXT, false);
        tempMax = tempCell(tempStrip, R.string.temp_max, Ui.TEXT, false);
        tempAvg = tempCell(tempStrip, R.string.temp_avg, Ui.TEXT, false);
        tempNow = tempCell(tempStrip, R.string.temp_now, Ui.TEXT, true);
        tempCard.addView(tempStrip, Ui.matchWrap());
        page.addView(tempCard, Ui.matchWrap());

        Ui.spring(this, page, 6, 0.6f);

        setContentView(root);
        Ui.edgeToEdge(this, root);
    }

    private void section(LinearLayout page, int title, float gapDp) {
        Ui.spring(this, page, gapDp, 1f);
        TextView t = Ui.caption(this, Lang.s(title));
        t.setGravity(Gravity.START);
        LinearLayout.LayoutParams lp = Ui.matchWrap();
        lp.setMarginStart(Ui.dp(this, 4));
        lp.bottomMargin = Ui.dp(this, 6);
        page.addView(t, lp);
    }

    private TextView tempCell(LinearLayout strip, int labelRes, int valueColor, boolean last) {
        LinearLayout col = Ui.vertical(this);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView lbl = Ui.text(this, Lang.s(labelRes), 11, Ui.TEXT3, Ui.REGULAR);
        lbl.setGravity(Gravity.CENTER);
        col.addView(lbl, Ui.matchWrap());
        TextView val = Ui.tabular(Ui.text(this, "—", 14.5f, valueColor, Ui.MEDIUM));
        val.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams vlp = Ui.matchWrap();
        vlp.topMargin = Ui.dp(this, 4);
        col.addView(val, vlp);
        strip.addView(col, Ui.weight(1f));
        if (!last) {
            View div = new View(this);
            div.setBackgroundColor(Ui.LINE);
            strip.addView(div, new LinearLayout.LayoutParams(1, Ui.dp(this, 26)));
        }
        return val;
    }

    private void bind(Snapshot s) {
        if (!s.haveBattery) {
            return;
        }
        Ui.setDotColor(liveDot, MonitorService.isRunning() ? Ui.ACCENT : Ui.AMBER);

        // Battery level badge & slim bar
        int levelColor = s.charging ? Ui.ACCENT : s.level <= 15 ? Ui.RED : s.level <= 25 ? Ui.AMBER : Ui.ACCENT;
        show(levelBadge, Fmt.pct(s.level));
        levelBadge.setTextColor(levelColor);
        updateBar(Math.max(0, Math.min(100, s.level)), levelColor);

        // Hero SoT + live status line
        if (s.sotEtaMs >= 0) {
            show(sotLeft, Fmt.duration(s.sotEtaMs));
        } else {
            show(sotLeft, "—");
        }
        show(sotSub, formatStatusLine(s));

        if (s.sotEtaMs >= 0 && !Double.isNaN(s.sotConfidencePct)) {
            double c = s.sotConfidencePct;
            int color = c >= SOT_SURE_PCT ? Ui.ACCENT : c >= SOT_FAIR_PCT ? Ui.AMBER : Ui.RED;
            sotSure.setTextColor(color);
            Ui.setDotColor(sotSureDot, color);
            show(sotSure, Lang.s(R.string.sot_confidence, Fmt.confidence(c), Fmt.pct(Stats.SOT_TOLERANCE * 100, 0)));
            sotSureWrap.setVisibility(View.VISIBLE);
        } else {
            sotSureWrap.setVisibility(View.INVISIBLE);
        }

        // Drain card
        show(fullSot, Fmt.duration(s.fullSotMs));
        show(sotDrain, pair(Fmt.pctPerHour(s.pctPerHour, 1), s.drainMa));
        show(standby, pair(Fmt.pctPerHour(s.offPctPerHour, 2), s.offMa));

        // Battery card
        if (!Double.isNaN(s.healthPct)) {
            show(health, pair(Fmt.pct(s.healthPct, 0), Fmt.mah(s.healthCapacityMah)));
        } else {
            show(health, dim(Lang.s(R.string.learning)));
        }
        if (Double.isNaN(s.healthConfidencePct)) {
            confidence.setTextColor(Ui.TEXT);
            show(confidence, "—");
        } else {
            double hc = s.healthConfidencePct;
            confidence.setTextColor(hc >= HEALTH_SURE_PCT ? Ui.ACCENT : hc >= HEALTH_FAIR_PCT ? Ui.AMBER : Ui.RED);
            show(confidence, Fmt.confidence(hc));
        }
        show(cycles, s.phoneCyclesValid ? String.valueOf(s.phoneCycles) : Fmt.num(s.cyclesTotal, 1));
        show(to80, s.daysTo80 == 0 ? Lang.s(R.string.reached)
                : s.daysTo80 > MAX_PROJECTION_DAYS ? ">" + Fmt.days(MAX_PROJECTION_DAYS)
                : s.daysTo80 > 0 ? "~" + Fmt.days(s.daysTo80) : "—");

        // Temperature 4-column card
        boolean f = engine.settings.fahrenheit();
        show(tempMin, Fmt.temp(s.todayMinC, f));
        show(tempMax, Fmt.temp(s.todayMaxC, f));
        show(tempAvg, Fmt.temp(s.todayAvgC, f));
        if (s.tempReported) {
            tempNow.setTextColor(s.tempC >= TEMP_HOT_C ? Ui.RED : s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT);
            show(tempNow, Fmt.temp(s.tempC, f));
        } else {
            tempNow.setTextColor(Ui.TEXT);
            show(tempNow, "—");
        }
    }

    private String formatStatusLine(Snapshot s) {
        if (s.charging) {
            if (s.chargeFull) {
                return Lang.s(R.string.status_full);
            }
            if (s.chargeStalled) {
                if (!Double.isNaN(s.liveMa) && s.liveMa < -10) {
                    return Lang.s(R.string.status_plugged) + " · " + Fmt.signedMa(s.liveMa);
                }
                return Lang.s(R.string.status_paused);
            }
            StringBuilder sb = new StringBuilder(Lang.s(R.string.status_charging));
            if (!Double.isNaN(s.liveWatts) && s.liveWatts > 0.1) {
                sb.append(" · ").append(Fmt.signedWatts(s.liveWatts));
            } else if (!Double.isNaN(s.liveMa)) {
                sb.append(" · ").append(Fmt.signedMa(s.liveMa));
            }
            if (s.chargeEtaMs > 0) {
                sb.append(" · ").append(Lang.s(R.string.to_full, Fmt.duration(s.chargeEtaMs)));
            }
            return sb.toString();
        }
        if (s.sotEtaMs < 0) {
            return Lang.s(R.string.measuring);
        }
        if (!Double.isNaN(s.liveMa)) {
            return Fmt.signedMa(s.liveMa);
        }
        return Fmt.pct(s.level);
    }

    private void updateBar(int pct, int color) {
        LinearLayout.LayoutParams flp = (LinearLayout.LayoutParams) barFill.getLayoutParams();
        LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) barRest.getLayoutParams();
        if (flp.weight != pct) {
            flp.weight = pct;
            rlp.weight = 100 - pct;
            barFill.setLayoutParams(flp);
            barRest.setLayoutParams(rlp);
        }
        if (barFill.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) barFill.getBackground()).setColor(color);
        }
    }

    private View.OnClickListener detailClick(final int which) {
        return new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showDetail(which);
            }
        };
    }

    private void showDetail(int which) {
        Snapshot s = lastSnapshot;
        if (s == null || !s.haveBattery) {
            return;
        }
        Settings st = engine.settings;
        String title;
        String body;
        switch (which) {
            case DETAIL_SOT_CONF:
                if (Double.isNaN(s.sotConfidencePct)) {
                    return;
                }
                title = Lang.s(R.string.detail_sot_conf_title);
                body = Lang.s(R.string.detail_sot_conf_body, s.sotChecks, s.sotIndependentChecks,
                        Fmt.pct(s.sotHitPct, 0), Fmt.pct(Stats.SOT_TOLERANCE * 100, 0),
                        Fmt.confidence(s.sotConfidencePct));
                break;
            case DETAIL_FULL_SOT:
                title = Lang.s(R.string.full_charge_sot);
                body = Lang.s(R.string.detail_full_sot_body,
                        Lang.q(R.plurals.days_short, st.sotWindowDays(), st.sotWindowDays()));
                break;
            case DETAIL_ON_DRAIN:
                title = Lang.s(R.string.screen_on_drain);
                int[] srcRes = {R.string.src_discharge, R.string.src_health, R.string.src_gauge,
                        R.string.src_design, R.string.src_default};
                body = Lang.s(R.string.detail_on_drain_body,
                        Lang.s(s.sotFromPct ? R.string.method_pct : R.string.method_current),
                        Lang.q(R.plurals.days_short, st.sotWindowDays(), st.sotWindowDays()),
                        Fmt.duration(s.onDurWindow),
                        Fmt.num(s.perPctMah, 1) + " mAh",
                        Lang.s(srcRes[s.perPctSource]));
                break;
            case DETAIL_OFF_DRAIN:
                title = Lang.s(R.string.standby_drain);
                body = Lang.s(R.string.detail_off_drain_body,
                        Lang.s(s.offFromGauge ? R.string.src_gauge : R.string.method_pct),
                        Fmt.duration(s.offDurWindow),
                        Double.isNaN(s.deepSleepFraction) ? "—" : Fmt.pct(s.deepSleepFraction * 100.0, 0));
                break;
            case DETAIL_HEALTH:
                title = Lang.s(R.string.battery_health);
                if (!Double.isNaN(s.healthPct)) {
                    body = Lang.s(R.string.detail_health_body,
                            Fmt.mah(s.healthCapacityMah),
                            s.designMah > 0 ? Fmt.mah(s.designMah) : Lang.s(R.string.unknown),
                            s.healthSamples,
                            Fmt.pct(st.minChargePct()),
                            Lang.q(R.plurals.days_short, st.healthWindowDays(), st.healthWindowDays()),
                            s.healthOutliers);
                } else {
                    body = Lang.s(R.string.detail_health_learning, Fmt.pct(st.minChargePct()));
                }
                if (s.dualCell) {
                    body += Lang.s(R.string.detail_health_dual_cell, Fmt.num(s.voltageMv / 1000.0, 2));
                }
                break;
            case DETAIL_HEALTH_CONF:
                title = Lang.s(R.string.confidence, Fmt.pct(Stats.CONFIDENCE_TOLERANCE_PCT, 0));
                if (!Double.isNaN(s.healthConfidencePct)) {
                    String diff = Double.isNaN(s.healthCrossDiff) ? "—"
                            : (s.healthCrossDiff >= 0 ? "+" : "−") + Fmt.pct(Math.abs(s.healthCrossDiff) * 100.0, 1);
                    body = Lang.s(R.string.detail_health_conf_body,
                            Fmt.num(s.healthRandomSePct, 1), s.healthSamples,
                            Fmt.num(s.healthSystematicSePct, 1), diff);
                } else {
                    body = Lang.s(R.string.detail_health_conf_waiting);
                }
                break;
            case DETAIL_CYCLES:
                title = Lang.s(R.string.cycle_count);
                String pace = Double.isNaN(s.cyclesPerDay) ? "—" : Fmt.num(s.cyclesPerDay, 2);
                if (s.phoneCyclesValid) {
                    body = Lang.s(R.string.detail_cycles_hw, s.phoneCycles, Fmt.num(s.cyclesTotal, 1), pace);
                } else {
                    body = Lang.s(R.string.detail_cycles_app, Fmt.num(s.cyclesTotal, 1), pace);
                }
                break;
            case DETAIL_TO80:
                title = Lang.s(R.string.health80_in, Fmt.pct(80));
                if (s.wearFromTrend && !Double.isNaN(s.trendSlopePerDay)) {
                    body = Lang.s(R.string.detail_to80_trend, s.trendPoints,
                            Fmt.days(Math.round(s.trendSpanDays)),
                            Fmt.num(s.trendSlopePerDay * 365.0, 1));
                } else if (s.daysTo80 >= 0 && !Double.isNaN(s.cyclesPerDay)) {
                    body = Lang.s(R.string.detail_to80_rated, st.ratedCycles(), Fmt.num(s.cyclesPerDay, 2));
                } else {
                    body = Lang.s(R.string.detail_to80_waiting);
                }
                break;
            case DETAIL_TEMP:
                title = Lang.s(R.string.sec_temperature);
                body = Lang.s(R.string.detail_temp_body,
                        st.fahrenheit() ? Fmt.num(1.8, 1) + "°F" : "1°C");
                break;
            default:
                return;
        }
        if (activeDialog != null) {
            activeDialog.dismiss();
        }
        activeDialog = Ui.dialog(this)
                .setTitle(title)
                .setMessage(body)
                .setPositiveButton(Lang.s(R.string.ok), null)
                .show();
    }

    /**
     * Sets the text only when it changed: every setText lays the page out again, and most values hold for minutes.
     */
    private static void show(TextView v, CharSequence text) {
        if (!TextUtils.equals(v.getText(), text)) {
            v.setText(text);
        }
    }

    private static CharSequence pair(String primary, double ma) {
        if ("—".equals(primary)) {
            return primary;
        }
        return Double.isNaN(ma) ? primary : pair(primary, Fmt.ma(ma));
    }

    /** The main value, then a quieter second unit. */
    private static CharSequence pair(String primary, String secondary) {
        SpannableString t = new SpannableString(primary + "  " + secondary);
        t.setSpan(new ForegroundColorSpan(Ui.TEXT_MUTED), primary.length(), t.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return t;
    }

    private static CharSequence dim(String s) {
        SpannableString t = new SpannableString(s);
        t.setSpan(new ForegroundColorSpan(Ui.TEXT2), 0, s.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return t;
    }
}
