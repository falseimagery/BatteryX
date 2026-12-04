package com.batteryx;

import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.os.BatteryManager;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.ForegroundColorSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Fit-to-screen 4-tab OLED battery dashboard: compact live hero, 4 tabs (Overview, Health, Charges, Thermal),
 * interactive scrubbable {@link GraphView}, 4-column KPI strip, and 3 exclusive collapsible accordion cards.
 */
final class DetailedView {
    static final int TAB_OVERVIEW = 0;
    static final int TAB_HEALTH = 1;
    static final int TAB_CHARGES = 2;
    static final int TAB_THERMAL = 3;

    private static final long MAX_PROJECTION_DAYS = 3650;
    private static final double SOT_SURE_PCT = 70;
    private static final double SOT_FAIR_PCT = 50;
    private static final double HEALTH_SURE_PCT = 80;
    private static final double HEALTH_FAIR_PCT = 60;
    private static final float TEMP_WARM_C = 40f;
    private static final float TEMP_HOT_C = 43f;
    private static final String KEY_OV_LIVE = "ov2_live";

    interface ChargeSelectListener {
        void onSelectCharge(long chargeStart);
    }

    private final Context ctx;
    private final Engine engine;
    private final ChargeSelectListener chargeListener;
    final LinearLayout page;

    // Interactive state
    private int activeTab = TAB_OVERVIEW;
    private int overviewRange = 0; // 0=24H, 1=7D, 2=14D
    private int healthRange = 1;   // 0=30D, 1=90D, 2=ALL
    private int chargeSeries = GraphView.SERIES_W;
    private int thermalRange = 0;  // 0=24H, 1=7D, 2=30D
    /** Exclusive open accordion index per tab (-1 = all collapsed). Strictly at most 1 open at a time. */
    private final int[] openAcc = {0, 0, 0, 0};

    private Snapshot lastSnap;
    private DetailedData lastData;
    private boolean userScrubbing;
    private String defaultReadout = "—";
    private int defaultReadoutColor = Ui.ACCENT;

    // UI diffing / anti-thrash state
    private int styledTab = -1;
    private int styledPillTab = -1;
    private int styledPillIdx = -1;
    private boolean styledPillF;
    private int accVisTab = -1;
    private int accVisOpen = -2;
    private int lastBarColor;
    private int lastConfColor;
    private final String[] accBodyKey = new String[3];
    private final int[] accSummaryColor = new int[3];
    private final int[] kpiColor = new int[4];

    // In-place live telemetry TextViews for Overview Accordion 2 (zero view churn on 2s live ticks)
    private TextView livePwrVal;
    private TextView liveVoltVal;
    private TextView liveGaugeVal;
    private TextView liveSensorVal;

    // Reusable date formatters
    private final Date reusableDate = new Date();
    private SimpleDateFormat shortChargeFmt;
    private SimpleDateFormat rowDateFmt;
    private Locale fmtLocale;

    // Reusable active backgrounds (only 1 tab and 1 pill are active at a time)
    private GradientDrawable tabActiveBg;
    private GradientDrawable pillActiveBg;

    // Hero views
    private TextView sotLeft;
    private TextView tempChip;
    private TextView levelBadge;
    private View barFill;
    private View barRest;
    private TextView liveLine;
    private LinearLayout confWrap;
    private View confDot;
    private TextView confText;

    // Tab views
    private final TextView[] tabBtns = new TextView[4];

    // Graph card views
    private TextView chartTitle;
    private TextView chartReadout;
    private final TextView[] miniPills = new TextView[3];
    private GraphView graphView;
    private TextView legendLeft;
    private TextView legendRight;

    // 4-column KPI strip views
    private final TextView[] kpiLbl = new TextView[4];
    private final TextView[] kpiVal = new TextView[4];

    // 3 exclusive collapsible accordion cards
    private final LinearLayout[] accCard = new LinearLayout[3];
    private final TextView[] accTitle = new TextView[3];
    private final TextView[] accSummary = new TextView[3];
    private final TextView[] accChevron = new TextView[3];
    private final LinearLayout[] accBody = new LinearLayout[3];

    DetailedView(Context ctx, Engine engine, ChargeSelectListener chargeListener) {
        this.ctx = ctx;
        this.engine = engine;
        this.chargeListener = chargeListener;
        this.page = Ui.vertical(ctx);
        int side = Ui.dp(ctx, 16);
        page.setPadding(side, Ui.dp(ctx, 2), side, Ui.dp(ctx, 8));
        build();
    }

    private void build() {
        tabActiveBg = borderedBox(9, Ui.SURFACE_ALT, Ui.BORDER_ACTIVE);
        pillActiveBg = Ui.pill(ctx, 6, 0xFF1B1B22);

        // 1. Compact Live Telemetry Hero
        LinearLayout heroRow = Ui.horizontal(ctx);
        heroRow.setGravity(Gravity.BOTTOM);
        LinearLayout heroLeft = Ui.horizontal(ctx);
        heroLeft.setGravity(Gravity.BOTTOM);
        sotLeft = Ui.tabular(Ui.text(ctx, "—", 32, Ui.TEXT, Ui.THIN));
        sotLeft.setLetterSpacing(-0.025f);
        heroLeft.addView(sotLeft);
        TextView sotLbl = Ui.text(ctx, Lang.s(R.string.dm_sot_short), 11, Ui.TEXT3, Ui.REGULAR);
        LinearLayout.LayoutParams slLp = wrap();
        slLp.setMarginStart(Ui.dp(ctx, 7));
        slLp.bottomMargin = Ui.dp(ctx, 4);
        heroLeft.addView(sotLbl, slLp);
        heroRow.addView(heroLeft, Ui.weight(1f));

        LinearLayout heroRight = Ui.horizontal(ctx);
        tempChip = Ui.tabular(Ui.text(ctx, "—", 11.5f, Ui.TEXT2, Ui.MEDIUM));
        tempChip.setPadding(Ui.dp(ctx, 7), Ui.dp(ctx, 2.5f), Ui.dp(ctx, 7), Ui.dp(ctx, 2.5f));
        tempChip.setBackground(borderedBox(7, 0xFF0E0E12, 0xFF1C1C22));
        LinearLayout.LayoutParams tcLp = wrap();
        tcLp.setMarginEnd(Ui.dp(ctx, 8));
        heroRight.addView(tempChip, tcLp);

        levelBadge = Ui.tabular(Ui.text(ctx, "", 16, Ui.ACCENT, Ui.MEDIUM));
        heroRight.addView(levelBadge);
        LinearLayout.LayoutParams hrLp = wrap();
        hrLp.bottomMargin = Ui.dp(ctx, 3);
        heroRow.addView(heroRight, hrLp);
        page.addView(heroRow, Ui.matchWrap());

        // Slim 3dp battery level bar
        LinearLayout barTrack = Ui.horizontal(ctx);
        barTrack.setWeightSum(100f);
        barTrack.setBackground(Ui.pill(ctx, 2, Ui.TRACK));
        barTrack.setClipToOutline(true);
        barFill = new View(ctx);
        barFill.setBackground(Ui.pill(ctx, 2, Ui.ACCENT));
        lastBarColor = Ui.ACCENT;
        barRest = new View(ctx);
        barTrack.addView(barFill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f));
        barTrack.addView(barRest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 100f));
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(ctx, 3));
        barLp.topMargin = Ui.dp(ctx, 7);
        page.addView(barTrack, barLp);

        // Live electrical sub-line + confidence badge
        LinearLayout subRow = Ui.horizontal(ctx);
        LinearLayout.LayoutParams srLp = Ui.matchWrap();
        srLp.topMargin = Ui.dp(ctx, 6);
        liveLine = Ui.tabular(Ui.text(ctx, Lang.s(R.string.measuring), 11.5f, Ui.TEXT2, Ui.REGULAR));
        liveLine.setSingleLine(true);
        liveLine.setEllipsize(TextUtils.TruncateAt.END);
        subRow.addView(liveLine, Ui.weight(1f));

        confWrap = Ui.horizontal(ctx);
        confDot = Ui.dot(ctx, 5.5f, Ui.ACCENT);
        lastConfColor = Ui.ACCENT;
        LinearLayout.LayoutParams cdLp = (LinearLayout.LayoutParams) confDot.getLayoutParams();
        cdLp.setMarginEnd(Ui.dp(ctx, 5));
        confWrap.addView(confDot, cdLp);
        confText = Ui.tabular(Ui.text(ctx, "", 11.5f, Ui.ACCENT, Ui.MEDIUM));
        confWrap.addView(confText);
        confWrap.setVisibility(View.INVISIBLE);
        LinearLayout.LayoutParams cwLp = wrap();
        cwLp.setMarginStart(Ui.dp(ctx, 8));
        subRow.addView(confWrap, cwLp);
        page.addView(subRow, srLp);

        // 2. 4-Tab Segmented Bar
        LinearLayout tabTrack = Ui.horizontal(ctx);
        tabTrack.setBackground(borderedBox(12, Ui.CARD, Ui.CARD_BORDER));
        int tp = Ui.dp(ctx, 3);
        tabTrack.setPadding(tp, tp, tp, tp);
        int[] tabLabels = {R.string.dm_tab_overview, R.string.dm_tab_health, R.string.dm_tab_charges,
                R.string.dm_tab_thermal};
        for (int i = 0; i < 4; i++) {
            final int idx = i;
            TextView tb = Ui.text(ctx, Lang.s(tabLabels[i]), 12, Ui.TEXT3, Ui.MEDIUM);
            tb.setGravity(Gravity.CENTER);
            tb.setPadding(0, Ui.dp(ctx, 6.5f), 0, Ui.dp(ctx, 6.5f));
            tb.setSingleLine(true);
            tb.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (activeTab != idx) {
                        activeTab = idx;
                        refreshTabContent();
                    }
                }
            });
            tabBtns[i] = tb;
            tabTrack.addView(tb, Ui.weight(1f));
        }
        LinearLayout.LayoutParams ttLp = Ui.matchWrap();
        ttLp.topMargin = Ui.dp(ctx, 9);
        page.addView(tabTrack, ttLp);

        // 3. Interactive History Graph Card
        LinearLayout graphCard = Ui.card(ctx);
        graphCard.setPadding(Ui.dp(ctx, 12), Ui.dp(ctx, 9), Ui.dp(ctx, 12), Ui.dp(ctx, 8));
        LinearLayout ghRow = Ui.horizontal(ctx);
        LinearLayout ghLeft = Ui.vertical(ctx);
        chartTitle = Ui.text(ctx, "", 12, Ui.TEXT, Ui.MEDIUM);
        chartTitle.setSingleLine(true);
        chartTitle.setEllipsize(TextUtils.TruncateAt.END);
        ghLeft.addView(chartTitle, Ui.matchWrap());
        chartReadout = Ui.tabular(Ui.text(ctx, "—", 10.5f, Ui.ACCENT, Ui.REGULAR));
        chartReadout.setSingleLine(true);
        chartReadout.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams crLp = Ui.matchWrap();
        crLp.topMargin = Ui.dp(ctx, 1.5f);
        ghLeft.addView(chartReadout, crLp);
        ghRow.addView(ghLeft, Ui.weight(1f));

        LinearLayout pillBox = Ui.horizontal(ctx);
        pillBox.setBackground(borderedBox(8, 0xFF050506, Ui.CARD_BORDER));
        int pp = Ui.dp(ctx, 2);
        pillBox.setPadding(pp, pp, pp, pp);
        for (int i = 0; i < 3; i++) {
            final int pIdx = i;
            TextView mp = Ui.text(ctx, "", 10, Ui.TEXT3, Ui.MEDIUM);
            mp.setPadding(Ui.dp(ctx, 7), Ui.dp(ctx, 3), Ui.dp(ctx, 7), Ui.dp(ctx, 3));
            mp.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onMiniPillClick(pIdx);
                }
            });
            miniPills[i] = mp;
            pillBox.addView(mp, wrap());
        }
        LinearLayout.LayoutParams pbLp = wrap();
        pbLp.setMarginStart(Ui.dp(ctx, 8));
        ghRow.addView(pillBox, pbLp);
        graphCard.addView(ghRow, Ui.matchWrap());

        graphView = new GraphView(ctx);
        graphView.setScrubListener(new GraphView.ScrubListener() {
            @Override
            public void onScrub(String readout) {
                userScrubbing = readout != null;
                if (readout != null) {
                    show(chartReadout, readout);
                    chartReadout.setTextColor(Ui.TEXT);
                } else {
                    show(chartReadout, defaultReadout);
                    chartReadout.setTextColor(defaultReadoutColor);
                }
            }
        });
        LinearLayout.LayoutParams gvLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(ctx, 134));
        gvLp.topMargin = Ui.dp(ctx, 6);
        graphCard.addView(graphView, gvLp);

        View gDiv = new View(ctx);
        gDiv.setBackgroundColor(0xFF141418);
        LinearLayout.LayoutParams gdLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1);
        gdLp.topMargin = Ui.dp(ctx, 4);
        gdLp.bottomMargin = Ui.dp(ctx, 4);
        graphCard.addView(gDiv, gdLp);

        LinearLayout legRow = Ui.horizontal(ctx);
        legendLeft = Ui.text(ctx, "", 10, Ui.TEXT3, Ui.REGULAR);
        legendLeft.setSingleLine(true);
        legendLeft.setEllipsize(TextUtils.TruncateAt.END);
        legRow.addView(legendLeft, Ui.weight(1f));
        legendRight = Ui.text(ctx, Lang.s(R.string.dm_scrub_hint), 10, Ui.TEXT_MUTED, Ui.REGULAR);
        LinearLayout.LayoutParams lrLp = wrap();
        lrLp.setMarginStart(Ui.dp(ctx, 8));
        legRow.addView(legendRight, lrLp);
        graphCard.addView(legRow, Ui.matchWrap());

        LinearLayout.LayoutParams gcLp = Ui.matchWrap();
        gcLp.topMargin = Ui.dp(ctx, 9);
        page.addView(graphCard, gcLp);

        // 4. 4-Column KPI Strip Card
        LinearLayout kpiCard = Ui.card(ctx);
        LinearLayout kpiRow = Ui.horizontal(ctx);
        kpiRow.setPadding(0, Ui.dp(ctx, 8), 0, Ui.dp(ctx, 8));
        int kPad = Ui.dp(ctx, 2);
        for (int i = 0; i < 4; i++) {
            LinearLayout col = Ui.vertical(ctx);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            col.setPadding(kPad, 0, kPad, 0);
            kpiLbl[i] = Ui.text(ctx, "", 9.5f, Ui.TEXT3, Ui.MEDIUM);
            kpiLbl[i].setLetterSpacing(0.06f);
            kpiLbl[i].setGravity(Gravity.CENTER);
            kpiLbl[i].setSingleLine(true);
            kpiLbl[i].setEllipsize(TextUtils.TruncateAt.END);
            col.addView(kpiLbl[i], Ui.matchWrap());
            kpiVal[i] = Ui.tabular(Ui.text(ctx, "—", 13.5f, Ui.TEXT, Ui.MEDIUM));
            kpiVal[i].setGravity(Gravity.CENTER);
            kpiVal[i].setMaxLines(1);
            kpiVal[i].setEllipsize(TextUtils.TruncateAt.END);
            kpiVal[i].setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_DIP);
            kpiColor[i] = Ui.TEXT;
            LinearLayout.LayoutParams vlp = Ui.matchWrap();
            vlp.topMargin = Ui.dp(ctx, 3);
            col.addView(kpiVal[i], vlp);
            kpiRow.addView(col, Ui.weight(1f));
            if (i < 3) {
                View div = new View(ctx);
                div.setBackgroundColor(Ui.LINE);
                kpiRow.addView(div, new LinearLayout.LayoutParams(1, Ui.dp(ctx, 24)));
            }
        }
        kpiCard.addView(kpiRow, Ui.matchWrap());
        LinearLayout.LayoutParams kcLp = Ui.matchWrap();
        kcLp.topMargin = Ui.dp(ctx, 8);
        page.addView(kpiCard, kcLp);

        // 5. 3 Exclusive Collapsible Accordion Cards
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            LinearLayout card = Ui.card(ctx);
            LinearLayout hdr = Ui.horizontal(ctx);
            hdr.setMinimumHeight(Ui.dp(ctx, 37));
            hdr.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 5.5f), Ui.dp(ctx, 12), Ui.dp(ctx, 5.5f));
            Ui.pressable(hdr, 0);
            hdr.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    openAcc[activeTab] = openAcc[activeTab] == idx ? -1 : idx;
                    refreshTabContent();
                }
            });

            accTitle[i] = Ui.text(ctx, "", 12.5f, Ui.TEXT, Ui.MEDIUM);
            accTitle[i].setSingleLine(true);
            accTitle[i].setEllipsize(TextUtils.TruncateAt.END);
            hdr.addView(accTitle[i], Ui.weight(1f));

            accSummary[i] = Ui.tabular(Ui.text(ctx, "", 11, Ui.TEXT2, Ui.REGULAR));
            accSummary[i].setSingleLine(true);
            accSummaryColor[i] = Ui.TEXT2;
            LinearLayout.LayoutParams asLp = wrap();
            asLp.setMarginStart(Ui.dp(ctx, 8));
            hdr.addView(accSummary[i], asLp);

            accChevron[i] = Ui.text(ctx, "▾", 13, Ui.TEXT3, Ui.REGULAR);
            LinearLayout.LayoutParams chLp = wrap();
            chLp.setMarginStart(Ui.dp(ctx, 7));
            hdr.addView(accChevron[i], chLp);

            card.addView(hdr, Ui.matchWrap());

            accBody[i] = Ui.vertical(ctx);
            card.addView(accBody[i], Ui.matchWrap());

            accCard[i] = card;
            LinearLayout.LayoutParams acLp = Ui.matchWrap();
            acLp.topMargin = Ui.dp(ctx, 7);
            page.addView(card, acLp);
        }

        // Bottom spring spreads spare space cleanly on tall screens
        Ui.spring(ctx, page, 4, 1f);
        styleTabs();
    }

    void bind(Snapshot s, DetailedData d) {
        if (s == null || !s.haveBattery) {
            return;
        }
        this.lastSnap = s;
        this.lastData = d;
        bindHero(s);
        if (!userScrubbing) {
            refreshTabContent();
        }
    }

    private void bindHero(Snapshot s) {
        boolean f = engine.settings.fahrenheit();
        int levelColor = s.charging ? Ui.ACCENT : s.level <= 15 ? Ui.RED : s.level <= 25 ? Ui.AMBER : Ui.ACCENT;
        show(levelBadge, Fmt.pct(s.level));
        levelBadge.setTextColor(levelColor);
        updateBar(Math.max(0, Math.min(100, s.level)), levelColor);

        if (s.tempReported) {
            show(tempChip, Fmt.temp(s.tempC, f));
            tempChip.setTextColor(s.tempC >= TEMP_HOT_C ? Ui.RED : s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT2);
        } else {
            show(tempChip, "—");
            tempChip.setTextColor(Ui.TEXT3);
        }

        show(sotLeft, s.sotEtaMs >= 0 ? Fmt.duration(s.sotEtaMs) : "—");
        show(liveLine, formatLiveLine(s));

        if (s.sotEtaMs >= 0 && !Double.isNaN(s.sotConfidencePct)) {
            double c = s.sotConfidencePct;
            int col = c >= SOT_SURE_PCT ? Ui.ACCENT : c >= SOT_FAIR_PCT ? Ui.AMBER : Ui.RED;
            if (col != lastConfColor) {
                lastConfColor = col;
                confText.setTextColor(col);
                Ui.setDotColor(confDot, col);
            }
            show(confText, Lang.s(R.string.dm_sure_short, Fmt.confidence(c)));
            if (confWrap.getVisibility() != View.VISIBLE) {
                confWrap.setVisibility(View.VISIBLE);
            }
        } else if (confWrap.getVisibility() != View.INVISIBLE) {
            confWrap.setVisibility(View.INVISIBLE);
        }
    }

    private String formatLiveLine(Snapshot s) {
        if (s.charging) {
            if (s.chargeFull) {
                return Lang.s(R.string.status_full);
            }
            if (s.chargeStalled) {
                return !Double.isNaN(s.liveMa) && s.liveMa < -10
                        ? Lang.s(R.string.status_plugged) + " · " + Fmt.signedMa(s.liveMa)
                        : Lang.s(R.string.status_paused);
            }
            StringBuilder sb = new StringBuilder(Lang.s(R.string.status_charging));
            if (!Double.isNaN(s.liveWatts) && s.liveWatts > 0.1) {
                sb.append(" · ").append(Fmt.signedWatts(s.liveWatts));
            }
            if (!Double.isNaN(s.liveMa)) {
                sb.append(" · ").append(Fmt.signedMa(s.liveMa));
            }
            if (s.chargeEtaMs > 0) {
                sb.append(" · ").append(Lang.s(R.string.to_full, Fmt.duration(s.chargeEtaMs)));
            }
            return sb.toString();
        }
        StringBuilder sb = new StringBuilder();
        if (!Double.isNaN(s.liveMa)) {
            sb.append(Fmt.signedMa(s.liveMa));
        }
        if (!Double.isNaN(s.liveWatts)) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(Fmt.signedWatts(s.liveWatts));
        }
        if (s.voltageMv > 0) {
            if (sb.length() > 0) {
                sb.append(" · ");
            }
            sb.append(Fmt.num(s.voltageMv / 1000.0, 2)).append(" V");
        }
        return sb.length() > 0 ? sb.toString() : Lang.s(R.string.measuring);
    }

    private void onMiniPillClick(int idx) {
        boolean changed;
        if (activeTab == TAB_OVERVIEW) {
            changed = overviewRange != idx;
            overviewRange = idx;
        } else if (activeTab == TAB_HEALTH) {
            changed = healthRange != idx;
            healthRange = idx;
        } else if (activeTab == TAB_CHARGES) {
            changed = chargeSeries != idx;
            chargeSeries = idx;
        } else {
            changed = thermalRange != idx;
            thermalRange = idx;
        }
        if (changed) {
            refreshTabContent();
        }
    }

    private void refreshTabContent() {
        styleTabs();
        if (lastSnap == null || lastData == null) {
            return;
        }
        switch (activeTab) {
            case TAB_OVERVIEW:
                bindOverviewTab(lastSnap, lastData);
                break;
            case TAB_HEALTH:
                bindHealthTab(lastSnap, lastData);
                break;
            case TAB_CHARGES:
                bindChargesTab(lastSnap, lastData);
                break;
            case TAB_THERMAL:
                bindThermalTab(lastSnap, lastData);
                break;
            default:
                break;
        }
        applyAccordionVisibility();
    }

    // ---------------------------------------------------------------- TAB 1: OVERVIEW

    private void bindOverviewTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        show(chartTitle, Lang.s(R.string.dm_chart_overview));
        styleMiniPills(TAB_OVERVIEW, overviewRange, f,
                Lang.s(R.string.dm_pill_24h), Lang.s(R.string.dm_pill_7d), Lang.s(R.string.dm_pill_14d));

        int mode = overviewRange == 0 ? GraphView.MODE_LEVEL_24H : GraphView.MODE_DAILY_SOT;
        int days = overviewRange == 2 ? 14 : 7;
        graphView.configure(mode, s, d, f, days, 90, chargeSeries, false);

        defaultReadoutColor = Ui.ACCENT;
        if (overviewRange == 0) {
            defaultReadout = Fmt.pct(s.level) + (!Double.isNaN(s.liveMa) ? " · " + Fmt.signedMa(s.liveMa) : "");
            show(legendLeft, "• %   ▪ " + Lang.s(R.string.status_charging) + "   ▪ " + Lang.s(R.string.dm_kpi_sleep));
        } else {
            defaultReadout = Lang.s(R.string.full_charge_sot) + " · " + Fmt.duration(s.fullSotMs);
            show(legendLeft, "▪ " + Lang.s(R.string.dm_legend_sot) + "   --- " + Lang.s(R.string.dm_kpi_on_rate));
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }

        setKpi(0, R.string.dm_kpi_full_sot, Fmt.duration(s.fullSotMs), Ui.TEXT);
        setKpi(1, R.string.dm_kpi_on_rate, Fmt.pctPerHour(s.pctPerHour, 1), Ui.TEXT);
        setKpi(2, R.string.dm_kpi_standby, Fmt.pctPerHour(s.offPctPerHour, 2), Ui.TEXT);
        setKpi(3, R.string.dm_kpi_sleep, Double.isNaN(s.deepSleepFraction)
                ? "—" : Fmt.pct(s.deepSleepFraction * 100.0, 0), Ui.ACCENT);

        int open = openAcc[TAB_OVERVIEW];

        // Accordion 0: Drain Breakdown
        String onRateStr = Fmt.pctPerHour(s.pctPerHour, 1);
        setAccHeader(0, Lang.s(R.string.dm_acc_drain),
                onRateStr + (Double.isNaN(s.drainMa) ? "" : " · " + Fmt.ma(s.drainMa)), Ui.TEXT);
        if (open == 0) {
            int[] srcRes = {R.string.src_discharge, R.string.src_health, R.string.src_gauge,
                    R.string.src_design, R.string.src_default};
            String srcName = Lang.s(srcRes[Math.max(0, Math.min(srcRes.length - 1, s.perPctSource))]);
            CharSequence r0 = pairMa(onRateStr, s.drainMa);
            CharSequence r1 = pairMa(Fmt.pctPerHour(s.offPctPerHour, 2), s.offMa);
            boolean hasSplit = !Double.isNaN(s.offAwakeMa) || !Double.isNaN(s.deepSleepMa);
            CharSequence rSplit = hasSplit
                    ? pair(Double.isNaN(s.offAwakeMa) ? "—" : Fmt.ma(s.offAwakeMa),
                    Double.isNaN(s.deepSleepMa) ? "—" : Fmt.ma(s.deepSleepMa))
                    : "";
            CharSequence r2 = pair(Fmt.duration(s.onDurWindow), Fmt.duration(s.offDurWindow));
            CharSequence r3 = pair(Fmt.mah(s.onMahWindow), Fmt.pct(s.onPctWindow, 0));
            CharSequence r4 = pair(Fmt.num(s.perPctMah, 1) + " mAh", srcName);
            String key = "ov0|" + hasSplit + "|" + r0 + "|" + r1 + "|" + rSplit + "|" + r2 + "|" + r3 + "|" + r4;
            if (!key.equals(accBodyKey[0])) {
                accBodyKey[0] = key;
                accBody[0].removeAllViews();
                addStatRow(accBody[0], Lang.s(R.string.screen_on_drain), r0, hasSplit);
                addStatRow(accBody[0], Lang.s(R.string.standby_drain), r1, hasSplit);
                if (hasSplit) {
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_standby_split), rSplit, true);
                }
                addStatRow(accBody[0], Lang.s(R.string.dm_row_active_win), r2, hasSplit);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_energy_win), r3, hasSplit);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_per_pct), r4, hasSplit);
            }
        }

        // Accordion 1: SoT Backtest & Confidence
        String sotConfStr = Double.isNaN(s.sotConfidencePct) ? "—" : Fmt.confidence(s.sotConfidencePct);
        int sotConfCol = Double.isNaN(s.sotConfidencePct) ? Ui.TEXT2
                : s.sotConfidencePct >= SOT_SURE_PCT ? Ui.ACCENT
                : s.sotConfidencePct >= SOT_FAIR_PCT ? Ui.AMBER : Ui.RED;
        setAccHeader(1, Lang.s(R.string.dm_acc_backtest), sotConfStr, sotConfCol);
        if (open == 1) {
            CharSequence r0 = s.sotChecks > 0
                    ? pair(String.valueOf(s.sotChecks), Lang.s(R.string.dm_indep, s.sotIndependentChecks)) : "—";
            String hitCi = Double.isNaN(s.sotHitLowPct) ? ""
                    : Fmt.pct(s.sotHitLowPct, 0) + "–" + Fmt.pct(s.sotHitHighPct, 0);
            CharSequence r1 = Double.isNaN(s.sotHitPct) ? "—" : pair(Fmt.pct(s.sotHitPct, 0), hitCi);
            String r2 = Double.isNaN(s.sotConversionRelSd) ? "—" : "±" + Fmt.pct(s.sotConversionRelSd * 100.0, 1);
            int winD = engine.settings.sotWindowDays();
            CharSequence r3 = pair(Lang.s(s.sotFromPct ? R.string.method_pct : R.string.method_current),
                    Lang.q(R.plurals.days_short, winD, winD));
            String key = "ov1|" + r0 + "|" + r1 + "|" + r2 + "|" + r3;
            if (!key.equals(accBodyKey[1])) {
                accBodyKey[1] = key;
                accBody[1].removeAllViews();
                addStatRow(accBody[1], Lang.s(R.string.dm_row_replayed), r0);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_hit_rate), r1);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_conv_sd), r2);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_method), r3);
            }
        }

        // Accordion 2: Live Cell & Sensor Telemetry (in-place updates, zero view allocations every 2s)
        String voltSum = (Double.isNaN(s.liveWatts) ? "" : Fmt.signedWatts(s.liveWatts) + " · ")
                + (s.voltageMv > 0 ? Fmt.num(s.voltageMv / 1000.0, 2) + " V" : "—");
        setAccHeader(2, Lang.s(R.string.dm_acc_telemetry), voltSum, s.charging ? Ui.ACCENT : Ui.TEXT2);
        if (open == 2) {
            CharSequence pwrVal = Double.isNaN(s.liveMa) ? "—" : pair(Fmt.signedMa(s.liveMa),
                    Double.isNaN(s.liveWatts) ? "" : Fmt.signedWatts(s.liveWatts));
            CharSequence voltVal = s.voltageMv > 0 ? pair(Fmt.num(s.voltageMv, 0) + " mV",
                    Lang.s(s.dualCell ? R.string.dm_dual_cell : R.string.dm_single_cell)) : "—";
            String gaugeStr = d.liveChargeCounterMah > 0
                    ? Fmt.num(d.liveChargeCounterMah, 0) + " mAh"
                    : s.fuelGaugeMah > 0 ? Fmt.mah(s.fuelGaugeMah) : "—";
            CharSequence gaugeVal = "—".equals(gaugeStr) ? "—"
                    : pair(gaugeStr, Lang.s(s.gaugeTrusted ? R.string.dm_trusted : R.string.dm_untrusted));
            String sensorVal = TextUtils.isEmpty(d.sensorCalibration) ? "—" : d.sensorCalibration;

            if (!KEY_OV_LIVE.equals(accBodyKey[2])) {
                accBodyKey[2] = KEY_OV_LIVE;
                accBody[2].removeAllViews();
                livePwrVal = addStatRow(accBody[2], Lang.s(R.string.dm_row_live_pwr), pwrVal);
                liveVoltVal = addStatRow(accBody[2], Lang.s(R.string.dm_row_voltage), voltVal);
                liveGaugeVal = addStatRow(accBody[2], Lang.s(R.string.dm_row_gauge), gaugeVal);
                liveSensorVal = addStatRow(accBody[2], Lang.s(R.string.current_sensor), sensorVal);
            } else {
                show(livePwrVal, pwrVal);
                show(liveVoltVal, voltVal);
                show(liveGaugeVal, gaugeVal);
                show(liveSensorVal, sensorVal);
            }
        }
    }

    // ---------------------------------------------------------------- TAB 2: HEALTH

    private void bindHealthTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        show(chartTitle, Lang.s(R.string.dm_chart_health));
        styleMiniPills(TAB_HEALTH, healthRange, f,
                Lang.s(R.string.dm_pill_30d), Lang.s(R.string.dm_pill_90d), Lang.s(R.string.dm_pill_all));
        int days = healthRange == 0 ? 30 : healthRange == 1 ? 90 : 0;
        graphView.configure(GraphView.MODE_HEALTH_TREND, s, d, f, 7, days, chargeSeries, false);

        boolean reliableSlope = s.trendPoints >= 3 && !Double.isNaN(s.trendSpanDays)
                && s.trendSpanDays >= 14.0 && !Double.isNaN(s.trendSlopePerDay);
        defaultReadoutColor = s.dualCell && s.cellScale == 1 && !Double.isNaN(s.healthPct) && s.healthPct < 65.0
                ? Ui.AMBER : Ui.ACCENT;
        if (!Double.isNaN(s.healthPct)) {
            StringBuilder rb = new StringBuilder(Fmt.pct(s.healthPct, 1))
                    .append(" · ").append(Fmt.mah(s.healthCapacityMah));
            if (reliableSlope) {
                rb.append(" · ").append(formatSlopeYr(s.trendSlopePerDay));
            }
            if (s.dualCell && (s.cellScale > 1 || s.healthPct < 65.0)) {
                rb.append(" · 2S");
            }
            defaultReadout = rb.toString();
        } else {
            defaultReadout = Lang.s(R.string.learning) + (s.dualCell ? " · 2S" : "");
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        show(legendLeft, "• " + Lang.s(R.string.dm_valid) + "   ○ " + Lang.s(R.string.dm_outlier) + "   — ±SE");

        setKpi(0, R.string.dm_kpi_health, Double.isNaN(s.healthPct) ? "—" : Fmt.pct(s.healthPct, 1), Ui.TEXT);
        setKpi(1, R.string.dm_kpi_est_cap, s.healthCapacityMah > 0 ? Fmt.num(s.healthCapacityMah, 0) : "—", Ui.TEXT);
        int hcCol = Double.isNaN(s.healthConfidencePct) ? Ui.TEXT
                : s.healthConfidencePct >= HEALTH_SURE_PCT ? Ui.ACCENT
                : s.healthConfidencePct >= HEALTH_FAIR_PCT ? Ui.AMBER : Ui.RED;
        setKpi(2, R.string.dm_kpi_conf, Double.isNaN(s.healthConfidencePct)
                ? "—" : Fmt.confidence(s.healthConfidencePct), hcCol);
        setKpi(3, R.string.dm_kpi_to80, formatTo80(s.daysTo80), Ui.TEXT);

        int open = openAcc[TAB_HEALTH];

        // Accordion 0: Statistical Uncertainty Budget
        String seSum = Double.isNaN(s.healthSePct) ? "—" : Lang.s(R.string.dm_pts, Fmt.num(s.healthSePct, 1));
        setAccHeader(0, Lang.s(R.string.dm_acc_uncertainty), seSum, hcCol);
        if (open == 0) {
            CharSequence r0 = s.healthSamples > 0
                    ? pair(String.valueOf(s.healthSamples), Lang.s(R.string.dm_out, s.healthOutliers)) : "—";
            CharSequence r1 = Double.isNaN(s.healthScatterPct) ? "—"
                    : pair("±" + Fmt.pct(s.healthScatterPct, 1),
                    Double.isNaN(s.healthLooRatio) ? "" : "LOO " + Fmt.num(s.healthLooRatio, 2));
            String r2 = Double.isNaN(s.healthRandomSePct) ? "—"
                    : Lang.s(R.string.dm_pts, Fmt.num(s.healthRandomSePct, 1));
            String r3 = Double.isNaN(s.healthSystematicSePct) ? "—"
                    : Lang.s(R.string.dm_pts, Fmt.num(s.healthSystematicSePct, 1));
            String xDiff = formatSignedPct(s.healthCrossDiff);
            String offStr = Double.isNaN(s.healthOffsetMa) ? "" : Fmt.signedMa(s.healthOffsetMa);
            CharSequence r4 = "—".equals(xDiff) ? "—" : pair(xDiff, offStr);
            String key = "hl0|" + r0 + "|" + r1 + "|" + r2 + "|" + r3 + "|" + r4;
            if (!key.equals(accBodyKey[0])) {
                accBodyKey[0] = key;
                accBody[0].removeAllViews();
                addStatRow(accBody[0], Lang.s(R.string.dm_row_samples), r0);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_scatter), r1);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_rand_se), r2);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_sys_se), r3);
                addStatRow(accBody[0], Lang.s(R.string.dm_row_cross_diff), r4);
            }
        }

        // Accordion 1: Capacity Cross-Check Sources
        String capSum = s.healthCapacityMah > 0 && s.designMah > 0
                ? Fmt.num(s.healthCapacityMah, 0) + " / " + Fmt.num(s.designMah, 0) : "—";
        setAccHeader(1, Lang.s(R.string.dm_acc_crosscheck), capSum, Ui.TEXT);
        if (open == 1) {
            String r0 = s.designMah > 0 ? Fmt.mah(s.designMah) : "—";
            CharSequence r1 = s.healthCapacityMah > 0 ? pair(Fmt.mah(s.healthCapacityMah),
                    Double.isNaN(s.chargeMa) ? "" : Fmt.ma(s.chargeMa)) : "—";
            CharSequence r2 = s.dischargeCapacityMah > 0
                    ? pair(Fmt.mah(s.dischargeCapacityMah), Lang.s(R.string.dm_runs, s.dischargeRuns)) : "—";
            CharSequence r3 = s.fuelGaugeMah > 0 ? pair(Fmt.mah(s.fuelGaugeMah),
                    Lang.s(s.gaugeTrusted ? R.string.dm_trusted : R.string.dm_untrusted)) : "—";
            String r4 = formatSignedPct(s.healthOffsetCorrection);
            CharSequence r5 = s.nativeSohPct > 0
                    ? (s.designMah > 0
                    ? pair(Fmt.pct(s.nativeSohPct), Fmt.mah(s.designMah * (s.nativeSohPct / 100.0)))
                    : Fmt.pct(s.nativeSohPct))
                    : "";
            String key = "hl1|" + s.dualCell + "|" + s.cellScale + "|" + r0 + "|" + r1 + "|" + r2
                    + "|" + r3 + "|" + r4 + "|" + r5;
            if (!key.equals(accBodyKey[1])) {
                accBodyKey[1] = key;
                accBody[1].removeAllViews();
                boolean compact = s.nativeSohPct > 0 || s.dualCell || s.cellScale > 1;
                addStatRow(accBody[1], Lang.s(R.string.design_capacity), r0, compact);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_chg_cap), r1, compact);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_dis_cap), r2, compact);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_gauge_cap), r3, compact);
                if (s.nativeSohPct > 0) {
                    addStatRow(accBody[1], Lang.s(R.string.dm_row_os_soh), r5, compact);
                }
                addStatRow(accBody[1], Lang.s(R.string.dm_row_offset_corr), r4, compact);
                if (s.cellScale > 1) {
                    addNoteRow(accBody[1], Lang.s(R.string.dm_dual_cell_scaled), Ui.ACCENT);
                } else if (s.dualCell) {
                    addNoteRow(accBody[1], Lang.s(R.string.dm_dual_cell_hint), Ui.AMBER);
                }
            }
        }

        // Accordion 2: Cycle Count & Ageing Model
        String perDay = Double.isNaN(s.cyclesPerDay) ? ""
                : Lang.s(R.string.dm_per_day, Fmt.num(s.cyclesPerDay, 2));
        String cycSum = (s.phoneCyclesValid ? String.valueOf(s.phoneCycles) : Fmt.num(s.cyclesTotal, 1))
                + (perDay.isEmpty() ? "" : " · " + perDay);
        setAccHeader(2, Lang.s(R.string.dm_acc_ageing), cycSum, Ui.TEXT2);
        if (open == 2) {
            String r0 = s.phoneCyclesValid ? String.valueOf(s.phoneCycles) : "—";
            CharSequence r1 = pair(Fmt.num(s.cyclesTotal, 1), perDay);
            CharSequence rWear = s.wearCyclesTotal > 0.01
                    ? pair(Lang.s(R.string.dm_wear_eq_val, Fmt.num(s.wearCyclesTotal, 1)),
                    Double.isNaN(s.chargeEfficiency) ? "" : Fmt.num(s.chargeEfficiency, 1) + "×")
                    : "—";
            String r2 = reliableSlope ? formatSlopeYr(s.trendSlopePerDay) : "—";
            String r3 = formatTempCoeff(s, f);
            String r4 = s.daysTo80 >= 0
                    ? Lang.s(s.wearFromTrend ? R.string.dm_trend_basis : R.string.dm_rated_basis) : "—";
            String key = "hl2|" + f + "|" + r0 + "|" + r1 + "|" + rWear + "|" + r2 + "|" + r3 + "|" + r4;
            if (!key.equals(accBodyKey[2])) {
                accBodyKey[2] = key;
                accBody[2].removeAllViews();
                addStatRow(accBody[2], Lang.s(R.string.dm_row_hw_cycles), r0, true);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_app_cycles), r1, true);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_wear_eq), rWear, true);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_slope), r2, true);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_temp_coeff), r3, true);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_proj_src), r4, true);
            }
        }
    }

    // ---------------------------------------------------------------- TAB 3: CHARGES

    private void bindChargesTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        styleMiniPills(TAB_CHARGES, chargeSeries, f, "W", "mA", f ? "°F" : "°C");
        graphView.configure(GraphView.MODE_CHARGE_CURVE, s, d, f, 7, 90, chargeSeries, false);

        Db.Charge sel = null;
        for (int i = 0, sz = d.recentCharges.size(); i < sz; i++) {
            Db.Charge ch = d.recentCharges.get(i);
            if (ch.start == d.selectedChargeStart) {
                sel = ch;
                break;
            }
        }
        if (sel == null && !d.recentCharges.isEmpty()) {
            sel = d.recentCharges.get(0);
        }

        ensureDateFormats();
        if (sel != null) {
            boolean isLive = d.selectedChargeLive && sel.start == d.liveChargeStart;
            String tag;
            if (isLive) {
                tag = Lang.s(R.string.dm_live);
            } else {
                reusableDate.setTime(sel.start);
                tag = shortChargeFmt.format(reusableDate);
            }
            show(chartTitle, Lang.s(R.string.dm_chart_charges) + " · " + tag);
        } else {
            show(chartTitle, Lang.s(R.string.dm_chart_charges));
        }

        defaultReadoutColor = chargeSeries == GraphView.SERIES_W ? Ui.ACCENT
                : chargeSeries == GraphView.SERIES_MA ? Ui.BLUE : Ui.AMBER;
        if (sel != null) {
            String durPart = sel.fullMs > 0
                    ? Lang.s(R.string.dm_to_100_readout, Fmt.duration(sel.fullMs))
                    : Fmt.duration(sel.durMs);
            defaultReadout = sel.startLevel + "→" + sel.endLevel + "% · "
                    + (sel.peakW > 0 ? Fmt.num(sel.peakW, 1) + " W · " : "") + durPart;
        } else {
            defaultReadout = Lang.s(R.string.dm_no_charges);
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        String serLbl = chargeSeries == GraphView.SERIES_W ? "W"
                : chargeSeries == GraphView.SERIES_MA ? "mA" : (f ? "°F" : "°C");
        show(legendLeft, "• " + serLbl + "   --- " + Lang.s(R.string.dm_level_pct));

        String avg0To100Str = d.charges30dAvg0To100Ms > 0 ? "~" + Fmt.duration(d.charges30dAvg0To100Ms) : "—";
        if (sel != null) {
            int gain = Math.max(0, sel.endLevel - sel.startLevel);
            setKpi(0, R.string.dm_kpi_gain, "+" + Fmt.pct(gain), Ui.ACCENT);
            setKpi(1, R.string.dm_kpi_peak_w, sel.peakW > 0 ? Fmt.num(sel.peakW, 1) + " W" : "—", Ui.TEXT);
            setKpi(2, R.string.dm_kpi_to100, sel.fullMs > 0 ? Fmt.duration(sel.fullMs) : "—", Ui.TEXT);
            setKpi(3, R.string.dm_kpi_avg_0_100, avg0To100Str, Ui.TEXT);
        } else {
            setKpi(0, R.string.dm_kpi_gain, "—", Ui.TEXT);
            setKpi(1, R.string.dm_kpi_peak_w, "—", Ui.TEXT);
            setKpi(2, R.string.dm_kpi_to100, "—", Ui.TEXT);
            setKpi(3, R.string.dm_kpi_avg_0_100, avg0To100Str, Ui.TEXT);
        }

        int open = openAcc[TAB_CHARGES];

        // Accordion 0: Selected Charge Session (compact 6 rows fit comfortably on Nothing Phone 1)
        String sesSum = sel != null
                ? Fmt.mah(sel.mah) + (Double.isNaN(sel.tempC) ? "" : " · " + Fmt.temp(sel.tempC, f)) : "—";
        setAccHeader(0, Lang.s(R.string.dm_acc_session), sesSum, Ui.TEXT);
        if (open == 0) {
            if (sel != null) {
                CharSequence r0 = pair(sel.startLevel + "→" + sel.endLevel + "%", plugName(sel.plug));
                String r1Sub = sel.fullMs > 0 && sel.overchargeMah >= 10.0
                        ? Lang.s(R.string.dm_overcharge_mah, Fmt.mah(sel.overchargeMah))
                        : Lang.s(R.string.dm_plugged_dur, Fmt.duration(sel.durMs));
                CharSequence r1 = pair(sel.fullMs > 0 ? Fmt.duration(sel.fullMs) : "—", r1Sub);
                double dispCap = sel.capacity > 0 ? sel.capacity * Math.max(1, s.cellScale) : -1;
                CharSequence r2 = pair(Fmt.mah(sel.mah), dispCap > 0 ? Fmt.mah(dispCap) : "—");
                CharSequence r3 = sel.avgMa > 0 ? pair(Fmt.ma(sel.avgMa), "/ " + Fmt.ma(sel.peakMa)) : "—";
                CharSequence r4 = sel.avgW > 0
                        ? pair(Fmt.num(sel.avgW, 1) + " W", "/ " + Fmt.num(sel.peakW, 1) + " W") : "—";
                String covStr = sel.edgeActiveMs > 0
                        ? Fmt.pct(Math.min(100.0, sel.edgeCoveredMs * 100.0 / sel.edgeActiveMs), 1)
                        : sel.activeMs > 0 ? Fmt.pct(Math.min(100.0, sel.coveredMs * 100.0 / sel.activeMs), 1) : "—";
                String edgeSpan = sel.edgeFrom >= 0 && sel.edgeTo > sel.edgeFrom
                        ? sel.edgeFrom + "→" + sel.edgeTo + "%" : "—";
                CharSequence r5 = pair(edgeSpan, covStr);
                String key = "ch0|" + r0 + "|" + r1 + "|" + r2 + "|" + r3 + "|" + r4 + "|" + r5;
                if (!key.equals(accBodyKey[0])) {
                    accBodyKey[0] = key;
                    accBody[0].removeAllViews();
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_span_plug), r0, true);
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_time_to_100), r1, true);
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_energy_cap), r2, true);
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_cur_peak), r3, true);
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_pwr_peak), r4, true);
                    addStatRow(accBody[0], Lang.s(R.string.dm_row_edge_cov), r5, true);
                }
            } else {
                String key = "ch0|empty";
                if (!key.equals(accBodyKey[0])) {
                    accBodyKey[0] = key;
                    accBody[0].removeAllViews();
                    addStatRow(accBody[0], Lang.s(R.string.dm_no_charges), "—");
                }
            }
        }

        // Accordion 1: Recent Charge Log (tappable rows to plot their curve)
        int minPct = engine.settings.minChargePct();
        boolean partialMode = s.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL;
        int validCount = 0;
        for (int i = 0, sz = d.recentCharges.size(); i < sz; i++) {
            Db.Charge ch = d.recentCharges.get(i);
            boolean ok = partialMode ? Stats.countsForHealthPartial(ch, minPct) : Stats.countsForHealth(ch, minPct);
            if (ok) {
                validCount++;
            }
        }
        setAccHeader(1, Lang.s(R.string.dm_acc_recent_charges),
                d.recentCharges.size() + " · " + validCount + " "
                        + Lang.s(R.string.dm_valid).toLowerCase(Lang.locale()),
                Ui.ACCENT);
        if (open == 1) {
            if (d.recentCharges.isEmpty()) {
                String key = "ch1|empty";
                if (!key.equals(accBodyKey[1])) {
                    accBodyKey[1] = key;
                    accBody[1].removeAllViews();
                    addStatRow(accBody[1], Lang.s(R.string.dm_no_charges), "—");
                }
            } else {
                StringBuilder kb = new StringBuilder("ch1|").append(sel != null ? sel.start : -1)
                        .append('|').append(minPct).append('|').append(partialMode).append('|').append(d.liveChargeStart);
                for (int i = 0, sz = d.recentCharges.size(); i < sz; i++) {
                    Db.Charge ch = d.recentCharges.get(i);
                    long shownDur = ch.fullMs > 0 ? ch.fullMs : ch.durMs;
                    kb.append('|').append(ch.start).append(',').append(ch.startLevel).append(',')
                            .append(ch.endLevel).append(',').append(Math.round(shownDur / 60_000.0))
                            .append(',').append(Math.round(ch.capacity));
                }
                String key = kb.toString();
                if (!key.equals(accBodyKey[1])) {
                    accBodyKey[1] = key;
                    accBody[1].removeAllViews();
                    for (int i = 0, sz = d.recentCharges.size(); i < sz; i++) {
                        Db.Charge ch = d.recentCharges.get(i);
                        boolean isSel = sel != null && ch.start == sel.start;
                        boolean isValid = partialMode
                                ? Stats.countsForHealthPartial(ch, minPct)
                                : Stats.countsForHealth(ch, minPct);
                        String dateStr;
                        if (ch.start == d.liveChargeStart) {
                            dateStr = Lang.s(R.string.dm_live);
                        } else {
                            reusableDate.setTime(ch.start);
                            dateStr = rowDateFmt.format(reusableDate);
                        }
                        addChargeLogRow(accBody[1], ch, dateStr, isSel, isValid);
                    }
                }
            }
        }

        // Accordion 2: 30-Day Charging Summary
        setAccHeader(2, Lang.s(R.string.dm_acc_chg_summary),
                d.charges30dCount + " · " + Fmt.num(d.charges30dCycles, 1), Ui.TEXT2);
        if (open == 2) {
            String maxPrefix = Lang.s(R.string.temp_max).toLowerCase(Lang.locale()) + " ";
            CharSequence r0 = pair(String.valueOf(d.charges30dCount),
                    Lang.s(R.string.dm_cyc, Fmt.num(d.charges30dCycles, 1)));
            String r1 = avg0To100Str;
            CharSequence r2 = Double.isNaN(d.charges30dAvgTempC) ? "—"
                    : pair(Fmt.temp(d.charges30dAvgTempC, f),
                    Double.isNaN(d.charges30dPeakTempC) ? "" : maxPrefix + Fmt.temp(d.charges30dPeakTempC, f));
            CharSequence r3 = d.charges30dCount > 0
                    ? pair(d.charges30dFullCount + " / " + d.charges30dCount,
                    Fmt.pct(d.charges30dFullCount * 100.0 / d.charges30dCount, 0)) : "—";
            String key = "ch2|" + f + "|" + r0 + "|" + r1 + "|" + r2 + "|" + r3;
            if (!key.equals(accBodyKey[2])) {
                accBodyKey[2] = key;
                accBody[2].removeAllViews();
                addStatRow(accBody[2], Lang.s(R.string.dm_row_chg_30d), r0);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_avg_0_100), r1);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_avg_chg_temp), r2);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_full_term), r3);
            }
        }
    }

    // ---------------------------------------------------------------- TAB 4: THERMAL

    private void bindThermalTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        show(chartTitle, Lang.s(R.string.dm_chart_thermal));
        styleMiniPills(TAB_THERMAL, thermalRange, f,
                Lang.s(R.string.dm_pill_24h), Lang.s(R.string.dm_pill_7d), Lang.s(R.string.dm_pill_30d));
        int mode = thermalRange == 0 ? GraphView.MODE_THERMAL_24H : GraphView.MODE_THERMAL_RANGE;
        graphView.configure(mode, s, d, f, 7, 90, chargeSeries, thermalRange == 2);

        defaultReadoutColor = s.tempReported && s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.ACCENT;
        String nowStr = s.tempReported ? Fmt.temp(s.tempC, f) : "—";
        defaultReadout = Lang.s(R.string.temp_now) + " " + nowStr + " · "
                + Lang.s(R.string.temp_max) + " " + Fmt.temp(s.todayMaxC, f);
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        String t35 = Fmt.temp(35.0, f);
        String t40 = Fmt.temp(40.0, f);
        show(legendLeft, thermalRange == 0
                ? "• <" + t35 + "   • " + t35 + "–" + t40 + "   • ≥" + t40
                : "▪ " + Lang.s(R.string.temp_min) + "–" + Lang.s(R.string.temp_max)
                + "   • " + Lang.s(R.string.temp_avg));

        setKpi(0, R.string.temp_min, Fmt.temp(s.todayMinC, f), Ui.TEXT);
        setKpi(1, R.string.temp_max, Fmt.temp(s.todayMaxC, f),
                !Double.isNaN(s.todayMaxC) && s.todayMaxC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT);
        setKpi(2, R.string.temp_avg, Fmt.temp(s.todayAvgC, f), Ui.TEXT);
        int nowCol = s.tempReported && s.tempC >= TEMP_HOT_C ? Ui.RED
                : s.tempReported && s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT;
        setKpi(3, R.string.temp_now, nowStr, nowCol);

        int open = openAcc[TAB_THERMAL];

        // Accordion 0: Thermal Zone Distribution (7d)
        long tot7 = d.zoneTotalMs7d;
        double optPct = tot7 > 0 ? (d.zoneMs7d[0] + d.zoneMs7d[1]) * 100.0 / tot7 : Double.NaN;
        setAccHeader(0, Lang.s(R.string.dm_acc_thermal_zones),
                Double.isNaN(optPct) ? "—" : Fmt.pct(optPct, 0) + " " + Lang.s(R.string.dm_optimal), Ui.ACCENT);
        if (open == 0) {
            String key = "th0|" + f + "|" + tot7 + "|" + d.zoneMs7d[0] + "|" + d.zoneMs7d[1]
                    + "|" + d.zoneMs7d[2] + "|" + d.zoneMs7d[3];
            if (!key.equals(accBodyKey[0])) {
                accBodyKey[0] = key;
                accBody[0].removeAllViews();
                addZoneBar(accBody[0], d.zoneMs7d, tot7);
                String t30 = Fmt.temp(30.0, f);
                String[] zLbls = {
                        Lang.s(R.string.dm_row_zone_cool, t30),
                        Lang.s(R.string.dm_row_zone_nom, t30, t35),
                        Lang.s(R.string.dm_row_zone_warm, t35, t40),
                        Lang.s(R.string.dm_row_zone_hot, t40)
                };
                int[] zCol = {Ui.BLUE, Ui.ACCENT, Ui.AMBER, Ui.RED};
                for (int i = 0; i < 4; i++) {
                    String val = tot7 > 0
                            ? Fmt.pct(d.zoneMs7d[i] * 100.0 / tot7, i >= 2 ? 1 : 0) : "—";
                    String dur = tot7 > 0 ? Fmt.duration(d.zoneMs7d[i]) : "";
                    addZoneStatRow(accBody[0], zCol[i], zLbls[i], tot7 > 0 ? pair(val, dur) : "—",
                            i == 2 ? Ui.AMBER : i == 3 ? Ui.RED : Ui.TEXT);
                }
            }
        }

        // Accordion 1: Temperature by State
        String stSum = (!Double.isNaN(d.avgChargeTempC) ? Fmt.temp(d.avgChargeTempC, f) : "—")
                + " · " + (!Double.isNaN(d.avgOffTempC) ? Fmt.temp(d.avgOffTempC, f) : "—");
        setAccHeader(1, Lang.s(R.string.dm_acc_thermal_states), stSum, Ui.TEXT);
        if (open == 1) {
            String maxPre = Lang.s(R.string.temp_max).toLowerCase(Lang.locale()) + " ";
            String minPre = Lang.s(R.string.temp_min).toLowerCase(Lang.locale()) + " ";
            CharSequence r0 = Double.isNaN(d.avgChargeTempC) ? "—"
                    : pair(Fmt.temp(d.avgChargeTempC, f),
                    Double.isNaN(d.maxChargeTempC) ? "" : maxPre + Fmt.temp(d.maxChargeTempC, f));
            CharSequence r1 = Double.isNaN(d.avgOnTempC) ? "—"
                    : pair(Fmt.temp(d.avgOnTempC, f),
                    Double.isNaN(d.maxOnTempC) ? "" : maxPre + Fmt.temp(d.maxOnTempC, f));
            CharSequence r2 = Double.isNaN(d.avgOffTempC) ? "—"
                    : pair(Fmt.temp(d.avgOffTempC, f),
                    Double.isNaN(d.minOffTempC) ? "" : minPre + Fmt.temp(d.minOffTempC, f));
            String r3 = formatTempCoeff(s, f);
            String key = "th1|" + f + "|" + r0 + "|" + r1 + "|" + r2 + "|" + r3;
            if (!key.equals(accBodyKey[1])) {
                accBodyKey[1] = key;
                accBody[1].removeAllViews();
                addStatRow(accBody[1], Lang.s(R.string.dm_row_state_chg), r0);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_state_on), r1);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_state_off), r2);
                addStatRow(accBody[1], Lang.s(R.string.dm_row_temp_coeff), r3);
            }
        }

        // Accordion 2: Thermal Stress & Cadence
        String strSum = d.totalTempMs30d > 0 ? Fmt.duration(d.over40Ms30d) + " ≥" + t40 : "—";
        setAccHeader(2, Lang.s(R.string.dm_acc_thermal_stress), strSum, Ui.TEXT2);
        if (open == 2) {
            String t43 = Fmt.temp(43.0, f);
            CharSequence r0 = d.totalTempMs30d > 0 ? pair(Fmt.duration(d.over40Ms30d),
                    Fmt.pct(d.over40Ms30d * 100.0 / d.totalTempMs30d, 1)) : "—";
            CharSequence r1 = d.totalTempMs30d > 0 ? pair(Fmt.duration(d.over43Ms30d),
                    Fmt.pct(d.over43Ms30d * 100.0 / d.totalTempMs30d, 1)) : "—";
            String r2 = Lang.s(R.string.dm_cadence_val, f ? Fmt.num(1.8, 1) + "°F" : "1°C");
            String r3 = d.todaySpanMs > 0 ? Fmt.duration(d.todaySpanMs) : "—";
            String key = "th2|" + f + "|" + r0 + "|" + r1 + "|" + r2 + "|" + r3;
            if (!key.equals(accBodyKey[2])) {
                accBodyKey[2] = key;
                accBody[2].removeAllViews();
                addStatRow(accBody[2], Lang.s(R.string.dm_row_over_temp, t40), r0);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_over_temp, t43), r1);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_cadence), r2);
                addStatRow(accBody[2], Lang.s(R.string.dm_row_today_span), r3);
            }
        }
    }

    // ---------------------------------------------------------------- UI helpers

    private void ensureDateFormats() {
        Locale loc = Lang.locale();
        if (shortChargeFmt == null || !loc.equals(fmtLocale)) {
            fmtLocale = loc;
            shortChargeFmt = new SimpleDateFormat("MMM d HH:mm", loc);
            rowDateFmt = new SimpleDateFormat("MMM d", loc);
        }
    }

    private void styleTabs() {
        if (styledTab == activeTab) {
            return;
        }
        styledTab = activeTab;
        for (int i = 0; i < 4; i++) {
            boolean active = i == activeTab;
            tabBtns[i].setTextColor(active ? Ui.TEXT : Ui.TEXT3);
            tabBtns[i].setBackground(null);
        }
        tabBtns[activeTab].setBackground(tabActiveBg);
    }

    private void styleMiniPills(int tab, int activeIdx, boolean f, String l0, String l1, String l2) {
        if (styledPillTab == tab && styledPillIdx == activeIdx && styledPillF == f) {
            return;
        }
        styledPillTab = tab;
        styledPillIdx = activeIdx;
        styledPillF = f;
        show(miniPills[0], l0);
        show(miniPills[1], l1);
        show(miniPills[2], l2);
        for (int i = 0; i < 3; i++) {
            boolean active = i == activeIdx;
            miniPills[i].setTextColor(active ? Ui.TEXT : Ui.TEXT3);
            miniPills[i].setBackground(null);
        }
        miniPills[activeIdx].setBackground(pillActiveBg);
    }

    private void setKpi(int i, int labelRes, String value, int color) {
        show(kpiLbl[i], Lang.s(labelRes).toUpperCase(Lang.locale()));
        show(kpiVal[i], value);
        if (kpiColor[i] != color) {
            kpiColor[i] = color;
            kpiVal[i].setTextColor(color);
        }
    }

    private void setAccHeader(int i, String title, String summary, int summaryColor) {
        show(accTitle[i], title);
        show(accSummary[i], summary);
        if (accSummaryColor[i] != summaryColor) {
            accSummaryColor[i] = summaryColor;
            accSummary[i].setTextColor(summaryColor);
        }
    }

    private void applyAccordionVisibility() {
        int open = openAcc[activeTab];
        if (accVisTab == activeTab && accVisOpen == open) {
            return;
        }
        accVisTab = activeTab;
        accVisOpen = open;
        int strokeW = Math.max(1, Ui.dp(ctx, 1));
        for (int i = 0; i < 3; i++) {
            boolean isOpen = i == open;
            accBody[i].setVisibility(isOpen ? View.VISIBLE : View.GONE);
            show(accChevron[i], isOpen ? "▴" : "▾");
            accChevron[i].setTextColor(isOpen ? Ui.ACCENT : Ui.TEXT3);
            if (accCard[i].getBackground() instanceof GradientDrawable) {
                ((GradientDrawable) accCard[i].getBackground()).setStroke(
                        strokeW, isOpen ? Ui.BORDER_ACTIVE : Ui.CARD_BORDER);
            }
        }
    }

    private TextView addStatRow(LinearLayout parent, String label, CharSequence value) {
        return addStatRow(parent, label, value, false);
    }

    private TextView addStatRow(LinearLayout parent, String label, CharSequence value, boolean compact) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, compact ? 26.5f : 29f));
        int vPad = Ui.dp(ctx, compact ? 3f : 4f);
        r.setPadding(Ui.dp(ctx, 13), vPad, Ui.dp(ctx, 13), vPad);
        TextView lbl = Ui.text(ctx, label, 12, Ui.TEXT2, Ui.REGULAR);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(lbl, Ui.weight(1f));
        TextView val = Ui.tabular(Ui.text(ctx, "", 12, Ui.TEXT, Ui.MEDIUM));
        val.setText(value);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        LinearLayout.LayoutParams vlp = wrap();
        vlp.setMarginStart(Ui.dp(ctx, 10));
        r.addView(val, vlp);
        parent.addView(r, Ui.matchWrap());
        return val;
    }

    private void addNoteRow(LinearLayout parent, String text, int color) {
        addTopHairline(parent);
        TextView note = Ui.text(ctx, text, 11, color, Ui.REGULAR);
        note.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 5), Ui.dp(ctx, 13), Ui.dp(ctx, 5));
        parent.addView(note, Ui.matchWrap());
    }

    private void addZoneStatRow(LinearLayout parent, int dotColor, String label, CharSequence value, int valColor) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, 28));
        r.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 3.5f), Ui.dp(ctx, 13), Ui.dp(ctx, 3.5f));
        View dot = Ui.dot(ctx, 6.5f, dotColor);
        LinearLayout.LayoutParams dLp = (LinearLayout.LayoutParams) dot.getLayoutParams();
        dLp.setMarginEnd(Ui.dp(ctx, 7));
        r.addView(dot, dLp);
        TextView lbl = Ui.text(ctx, label, 12, Ui.TEXT2, Ui.REGULAR);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(lbl, Ui.weight(1f));
        TextView val = Ui.tabular(Ui.text(ctx, "", 12, valColor, Ui.MEDIUM));
        val.setText(value);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        LinearLayout.LayoutParams vlp = wrap();
        vlp.setMarginStart(Ui.dp(ctx, 10));
        r.addView(val, vlp);
        parent.addView(r, Ui.matchWrap());
    }

    private void addZoneBar(LinearLayout parent, long[] zMs, long total) {
        addTopHairline(parent);
        LinearLayout wrapBar = Ui.horizontal(ctx);
        wrapBar.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 7), Ui.dp(ctx, 13), Ui.dp(ctx, 7));
        LinearLayout track = Ui.horizontal(ctx);
        track.setBackground(Ui.pill(ctx, 4, Ui.TRACK));
        track.setClipToOutline(true);
        int[] cols = {Ui.BLUE, Ui.ACCENT, Ui.AMBER, Ui.RED};
        if (total > 0) {
            for (int i = 0; i < 4; i++) {
                float w = (float) zMs[i] / total;
                if (w <= 0f) {
                    continue;
                }
                View seg = new View(ctx);
                seg.setBackgroundColor(cols[i]);
                track.addView(seg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, w));
            }
        }
        wrapBar.addView(track, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ctx, 7)));
        parent.addView(wrapBar, Ui.matchWrap());
    }

    private void addChargeLogRow(LinearLayout parent, final Db.Charge ch, String dateStr, boolean selected,
                                 boolean valid) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, 29));
        r.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 4), Ui.dp(ctx, 13), Ui.dp(ctx, 4));
        if (selected) {
            r.setBackgroundColor(0x142FD98A);
        } else {
            Ui.pressable(r, 0);
        }
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (chargeListener != null && (lastData == null || ch.start != lastData.selectedChargeStart)) {
                    chargeListener.onSelectCharge(ch.start);
                }
            }
        });
        View dot = Ui.dot(ctx, 5.5f, valid ? Ui.ACCENT : Ui.TEXT3);
        LinearLayout.LayoutParams dlp = (LinearLayout.LayoutParams) dot.getLayoutParams();
        dlp.setMarginEnd(Ui.dp(ctx, 7));
        r.addView(dot, dlp);

        TextView left = Ui.tabular(Ui.text(ctx, "", 11.5f, Ui.TEXT, Ui.MEDIUM));
        left.setText(pair(dateStr, ch.startLevel + "→" + ch.endLevel + "%"));
        left.setSingleLine(true);
        left.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(left, Ui.weight(1f));

        String midDur = ch.fullMs > 0 ? Fmt.duration(ch.fullMs) : Fmt.duration(ch.durMs);
        TextView mid = Ui.tabular(Ui.text(ctx, midDur, 11.5f, Ui.TEXT2, Ui.REGULAR));
        mid.setSingleLine(true);
        LinearLayout.LayoutParams mlp = wrap();
        mlp.setMarginStart(Ui.dp(ctx, 8));
        mlp.setMarginEnd(Ui.dp(ctx, 10));
        r.addView(mid, mlp);

        String capTxt = valid && ch.capacity > 0 ? Fmt.mah(ch.capacity) : "—";
        TextView right = Ui.tabular(Ui.text(ctx, capTxt, 11.5f, valid ? Ui.ACCENT : Ui.TEXT3, Ui.MEDIUM));
        right.setSingleLine(true);
        r.addView(right, wrap());
        parent.addView(r, Ui.matchWrap());
    }

    private void addTopHairline(LinearLayout parent) {
        View line = new View(ctx);
        line.setBackgroundColor(0xFF141418);
        parent.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1));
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
        if (color != lastBarColor) {
            lastBarColor = color;
            if (barFill.getBackground() instanceof GradientDrawable) {
                ((GradientDrawable) barFill.getBackground()).setColor(color);
            }
        }
    }

    private GradientDrawable borderedBox(float radiusDp, int fillColor, int borderColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fillColor);
        d.setCornerRadius(Ui.dp(ctx, radiusDp));
        d.setStroke(Math.max(1, Ui.dp(ctx, 1)), borderColor);
        return d;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static void show(TextView v, CharSequence text) {
        if (!TextUtils.equals(v.getText(), text)) {
            v.setText(text);
        }
    }

    private static String formatTo80(long daysTo80) {
        if (daysTo80 == 0) {
            return Lang.s(R.string.reached);
        }
        if (daysTo80 > MAX_PROJECTION_DAYS) {
            return ">" + Fmt.days(MAX_PROJECTION_DAYS);
        }
        return daysTo80 > 0 ? "~" + Fmt.days(daysTo80) : "—";
    }

    private static String plugName(int plug) {
        switch (plug) {
            case BatteryManager.BATTERY_PLUGGED_AC:
                return Lang.s(R.string.dm_plug_ac);
            case BatteryManager.BATTERY_PLUGGED_USB:
                return "USB";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return Lang.s(R.string.dm_plug_wireless);
            case 8: // BatteryManager.BATTERY_PLUGGED_DOCK, API 33
                return Lang.s(R.string.dm_plug_dock);
            default:
                return Lang.s(R.string.dm_plug_other);
        }
    }

    private static CharSequence pairMa(String primary, double ma) {
        if ("—".equals(primary) || Double.isNaN(ma)) {
            return primary;
        }
        return pair(primary, Fmt.ma(ma));
    }

    private static String formatTempCoeff(Snapshot s, boolean f) {
        if (!s.trendWithTemperature || Double.isNaN(s.trendPerDegree)) {
            return "—";
        }
        return f ? Lang.s(R.string.dm_pts_per_f, Fmt.num(s.trendPerDegree / 1.8, 2))
                : Lang.s(R.string.dm_pts_per_c, Fmt.num(s.trendPerDegree, 2));
    }

    private static String formatSignedPct(double fraction) {
        if (Double.isNaN(fraction) || Double.isInfinite(fraction)) {
            return "—";
        }
        double pct = fraction * 100.0;
        if (Math.abs(pct) < 0.05) {
            return Fmt.pct(0, 1);
        }
        return (pct > 0 ? "+" : "−") + Fmt.pct(Math.abs(pct), 1);
    }

    private static String formatSlopeYr(double slopePerDay) {
        double yr = slopePerDay * 365.0;
        if (Math.abs(yr) < 0.05) {
            return Lang.s(R.string.dm_pts_yr, Fmt.num(0, 1));
        }
        return Lang.s(R.string.dm_pts_yr, (yr > 0 ? "+" : "−") + Fmt.num(Math.abs(yr), 1));
    }

    private static CharSequence pair(String primary, String secondary) {
        if (TextUtils.isEmpty(secondary)) {
            return primary;
        }
        SpannableString t = new SpannableString(primary + "  " + secondary);
        t.setSpan(new ForegroundColorSpan(Ui.TEXT_MUTED), primary.length(), t.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return t;
    }
}
