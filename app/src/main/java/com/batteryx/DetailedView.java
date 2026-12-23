package com.batteryx;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.graphics.Paint;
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
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Fit-to-screen 4-tab OLED battery dashboard: compact live hero with charging phase badge, 4 tabs (Overview,
 * Health, Charges, Thermal), interactive scrubbable {@link GraphView}, 4-column KPI strip, exclusive
 * collapsible accordion cards, Tap-to-Explain metric dialogs, Learning progress hints, and Charge History Browser.
 */
final class DetailedView {
    static final int TAB_OVERVIEW = 0;
    static final int TAB_HEALTH = 1;
    static final int TAB_CHARGES = 2;
    static final int TAB_THERMAL = 3;

    private static final long MAX_PROJECTION_DAYS = 3650;
    private static final float TEMP_WARM_C = 40f;
    private static final float TEMP_HOT_C = 43f;
    private static final int RECENT_INLINE_MAX = 4;
    private static final int MAX_ACC = 3;
    private static final String KEY_OV_LIVE = "ov2_live";

    interface ChargeListener {
        void onSelectCharge(long chargeStart);

        void onChargesMutated();
    }

    private final Context ctx;
    private final Engine engine;
    private final ChargeListener chargeListener;
    final LinearLayout page;

    // Interactive state
    private int activeTab = TAB_OVERVIEW;
    private int overviewRange = 0; // 0=24H, 1=7D, 2=14D
    private int healthRange = 1;   // 0=30D, 1=90D, 2=ALL
    private int chargeSeries = GraphView.SERIES_W;
    private int thermalRange = 0;  // 0=24H, 1=7D, 2=30D
    /** Exclusive open accordion index per tab (-1 = all collapsed by default). Strictly at most 1 open at a time. */
    private final int[] openAcc = {-1, -1, -1, -1};

    private Snapshot lastSnap;
    private DetailedData lastData;
    private boolean userScrubbing;
    private String defaultReadout = "—";
    private int defaultReadoutColor = Ui.ACCENT;
    private AlertDialog degradedDialog;
    private AlertDialog explainDialog;
    private AlertDialog historyDialog;
    private AlertDialog chargeActionDialog;
    private Runnable refreshHistoryDialog;
    private boolean degradedPromptShown;

    // UI diffing / anti-thrash state
    private int styledTab = -1;
    private int styledPillTab = -1;
    private int styledPillIdx = -1;
    private boolean styledPillF;
    private int accVisTab = -1;
    private int accVisOpen = -2;
    private int lastBarColor;
    private int lastPhaseShown = -1;
    private final String[] accBodyKey = new String[MAX_ACC];
    private final int[] accSummaryColor = new int[MAX_ACC];
    private final int[] kpiColor = new int[4];

    // In-place live TextViews so 2-second ticks never call removeAllViews() on open accordions
    private TextView ov0HintTv;
    private TextView ov0R0Val;
    private TextView ov0R1Val;
    private TextView ov0SplitVal;
    private TextView ov0R2Val;
    private TextView ov0R3Val;
    private TextView ov0R4Val;

    private TextView ov1ColBanner;
    private TextView ov1ColOnOff;
    private TextView ov1ColPct;
    private TextView ov1ActualTv;
    private TextView ov1EstTv;
    private View ov1BarFill;
    private View ov1BarRest;
    private int ov1BarColor;
    private TextView ov1NoteTv;
    private TextView ov1AccValTv;
    private TextView ov1OnOffTv;
    private String screenTimeExplainBody = "";

    private TextView livePwrVal;
    private TextView liveVoltVal;
    private TextView liveGaugeVal;
    private TextView liveSensorVal;

    private TextView ch0PhaseVal;
    private TextView ch0StageVal;
    private TextView ch0SpanVal;
    private TextView ch0EnergyVal;
    private TextView ch0CurVal;
    private TextView ch0PwrVal;

    // Reusable date formatters (English Locale.US)
    private final Date reusableDate = new Date();
    private final SimpleDateFormat shortChargeFmt = new SimpleDateFormat("MMM d HH:mm", Locale.US);
    private final SimpleDateFormat rowDateFmt = new SimpleDateFormat("MMM d", Locale.US);

    // Reusable active backgrounds (only 1 tab and 1 pill are active at a time)
    private GradientDrawable tabActiveBg;
    private GradientDrawable pillActiveBg;

    // Hero views
    private TextView sotLeft;
    private TextView tempChip;
    private TextView levelBadge;
    private View barFill;
    private View barRest;
    private TextView phaseBadge;
    private TextView liveLine;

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

    // 3 exclusive collapsible accordion cards per tab
    private final LinearLayout[] accCard = new LinearLayout[MAX_ACC];
    private final TextView[] accTitle = new TextView[MAX_ACC];
    private final TextView[] accSummary = new TextView[MAX_ACC];
    private final TextView[] accChevron = new TextView[MAX_ACC];
    private final LinearLayout[] accBody = new LinearLayout[MAX_ACC];

    DetailedView(Context ctx, Engine engine, ChargeListener chargeListener) {
        this.ctx = ctx;
        this.engine = engine;
        this.chargeListener = chargeListener;
        this.page = Ui.vertical(ctx);
        int side = Ui.dp(ctx, 16);
        page.setPadding(side, Ui.dp(ctx, 2), side, Ui.dp(ctx, 8));
        build();
    }

    private String s(int id) {
        return ctx.getString(id);
    }

    private String s(int id, Object... args) {
        return ctx.getString(id, args);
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
        TextView sotLbl = Ui.text(ctx, s(R.string.dm_sot_short), 11, Ui.TEXT3, Ui.REGULAR);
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

        // Live electrical sub-line + charging phase chip
        LinearLayout subRow = Ui.horizontal(ctx);
        LinearLayout.LayoutParams srLp = Ui.matchWrap();
        srLp.topMargin = Ui.dp(ctx, 6);

        phaseBadge = Ui.text(ctx, "", 9.5f, Ui.ACCENT, Ui.MEDIUM);
        phaseBadge.setLetterSpacing(0.05f);
        phaseBadge.setPadding(Ui.dp(ctx, 5.5f), Ui.dp(ctx, 1.5f), Ui.dp(ctx, 5.5f), Ui.dp(ctx, 1.5f));
        phaseBadge.setVisibility(View.GONE);
        LinearLayout.LayoutParams pbHeroLp = wrap();
        pbHeroLp.setMarginEnd(Ui.dp(ctx, 6));
        subRow.addView(phaseBadge, pbHeroLp);

        liveLine = Ui.tabular(Ui.text(ctx, s(R.string.measuring), 11.5f, Ui.TEXT2, Ui.REGULAR));
        liveLine.setSingleLine(true);
        liveLine.setEllipsize(TextUtils.TruncateAt.END);
        subRow.addView(liveLine, Ui.weight(1f));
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
            TextView tb = Ui.text(ctx, s(tabLabels[i]), 12, Ui.TEXT3, Ui.MEDIUM);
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
        legendRight = Ui.text(ctx, s(R.string.dm_scrub_hint), 10, Ui.TEXT_MUTED, Ui.REGULAR);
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

        // 5. Exclusive Collapsible Accordion Cards (3 per tab, collapsed by default)
        for (int i = 0; i < MAX_ACC; i++) {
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

        Ui.spring(ctx, page, 4, 1f);
        styleTabs();
    }

    int activeTab() {
        return activeTab;
    }

    void setActiveTab(int tab) {
        if (tab >= TAB_OVERVIEW && tab <= TAB_THERMAL && activeTab != tab) {
            activeTab = tab;
            refreshTabContent();
        }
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
        if (refreshHistoryDialog != null && historyDialog != null && historyDialog.isShowing()) {
            refreshHistoryDialog.run();
        }
    }

    void destroy() {
        dismissDialog(degradedDialog);
        degradedDialog = null;
        dismissDialog(explainDialog);
        explainDialog = null;
        refreshHistoryDialog = null;
        dismissDialog(historyDialog);
        historyDialog = null;
        dismissDialog(chargeActionDialog);
        chargeActionDialog = null;
    }

    private static void dismissDialog(AlertDialog d) {
        if (d != null && d.isShowing()) {
            d.dismiss();
        }
    }

    private static int healthValueColor(Snapshot s) {
        if (s == null) {
            return Ui.TEXT;
        }
        switch (Calc.healthGrade(s.healthPct, s.dualCell, s.cellScale)) {
            case Calc.HEALTH_GRADE_GOOD:
                return Ui.ACCENT;
            case Calc.HEALTH_GRADE_FAIR:
            case Calc.HEALTH_GRADE_UNSCALED_2S:
                return Ui.AMBER;
            case Calc.HEALTH_GRADE_DEGRADED:
                return Ui.RED;
            default:
                return Ui.TEXT;
        }
    }

    private static int screenTimeAccuracyColor(int grade) {
        switch (grade) {
            case Calc.ACCURACY_GRADE_GOOD:
                return Ui.ACCENT;
            case Calc.ACCURACY_GRADE_FAIR:
                return Ui.AMBER;
            case Calc.ACCURACY_GRADE_OFF:
                return Ui.RED;
            default:
                return Ui.TEXT2;
        }
    }

    private String screenTimeVerdict(int grade) {
        switch (grade) {
            case Calc.ACCURACY_GRADE_GOOD:
                return s(R.string.dm_acc_spot_on);
            case Calc.ACCURACY_GRADE_FAIR:
                return s(R.string.dm_acc_fair);
            case Calc.ACCURACY_GRADE_OFF:
                return s(R.string.dm_acc_off_pace);
            default:
                return s(R.string.dm_collecting_short);
        }
    }

    private int phaseColor(int phase) {
        switch (phase) {
            case Calc.CHARGE_PHASE_FAST_CC:
            case Calc.CHARGE_PHASE_FULL:
                return Ui.ACCENT;
            case Calc.CHARGE_PHASE_CV_TAPER:
                return Ui.BLUE;
            case Calc.CHARGE_PHASE_THERMAL:
                return Ui.AMBER;
            default:
                return Ui.TEXT2;
        }
    }

    private String phaseLabel(int phase) {
        switch (phase) {
            case Calc.CHARGE_PHASE_FAST_CC:
                return s(R.string.phase_fast_cc);
            case Calc.CHARGE_PHASE_CV_TAPER:
                return s(R.string.phase_cv_taper);
            case Calc.CHARGE_PHASE_THERMAL:
                return s(R.string.phase_thermal);
            case Calc.CHARGE_PHASE_BYPASS:
                return s(R.string.phase_bypass);
            case Calc.CHARGE_PHASE_FULL:
                return s(R.string.phase_full);
            default:
                return s(R.string.status_charging);
        }
    }

    private String phaseDetail(int phase) {
        switch (phase) {
            case Calc.CHARGE_PHASE_FAST_CC:
                return s(R.string.phase_detail_fast_cc);
            case Calc.CHARGE_PHASE_CV_TAPER:
                return s(R.string.phase_detail_cv_taper);
            case Calc.CHARGE_PHASE_THERMAL:
                return s(R.string.phase_detail_thermal);
            case Calc.CHARGE_PHASE_BYPASS:
                return s(R.string.phase_detail_bypass);
            case Calc.CHARGE_PHASE_FULL:
                return s(R.string.phase_detail_full);
            default:
                return "—";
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

        if (s.charging && s.chargePhase != Calc.CHARGE_PHASE_NONE) {
            if (lastPhaseShown != s.chargePhase) {
                lastPhaseShown = s.chargePhase;
                int pCol = phaseColor(s.chargePhase);
                phaseBadge.setText(phaseLabel(s.chargePhase));
                phaseBadge.setTextColor(pCol);
                phaseBadge.setBackground(Ui.pill(ctx, 5, (pCol & 0x00FFFFFF) | 0x26000000));
            }
            if (phaseBadge.getVisibility() != View.VISIBLE) {
                phaseBadge.setVisibility(View.VISIBLE);
            }
        } else {
            lastPhaseShown = Calc.CHARGE_PHASE_NONE;
            if (phaseBadge.getVisibility() != View.GONE) {
                phaseBadge.setVisibility(View.GONE);
            }
        }

        show(liveLine, formatLiveLine(s));
    }

    private String formatLiveLine(Snapshot s) {
        if (s.charging) {
            if (s.chargeFull) {
                return s(R.string.status_full);
            }
            if (s.chargeStalled) {
                return !Double.isNaN(s.liveMa) && s.liveMa < -10
                        ? s(R.string.status_plugged) + " · " + Fmt.signedMa(s.liveMa)
                        : s(R.string.status_paused);
            }
            StringBuilder sb = new StringBuilder();
            if (!Double.isNaN(s.liveWatts) && s.liveWatts > 0.1) {
                sb.append(Fmt.signedWatts(s.liveWatts));
            }
            if (!Double.isNaN(s.liveMa)) {
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                sb.append(Fmt.signedMa(s.liveMa));
            }
            if (s.chargeEtaMs > 0) {
                if (sb.length() > 0) {
                    sb.append(" · ");
                }
                sb.append(s(R.string.to_full, Fmt.duration(s.chargeEtaMs)));
            }
            return sb.length() > 0 ? sb.toString() : s(R.string.status_charging);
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
        return sb.length() > 0 ? sb.toString() : s(R.string.measuring);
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
        show(chartTitle, s(R.string.dm_chart_overview));
        styleMiniPills(TAB_OVERVIEW, overviewRange, f,
                s(R.string.dm_pill_24h), s(R.string.dm_pill_7d), s(R.string.dm_pill_14d));

        int mode = overviewRange == 0 ? GraphView.MODE_LEVEL_24H : GraphView.MODE_DAILY_SOT;
        int days = overviewRange == 2 ? 14 : 7;
        graphView.configure(mode, s, d, f, days, 90, chargeSeries, false);

        defaultReadoutColor = Ui.ACCENT;
        if (overviewRange == 0) {
            defaultReadout = Fmt.pct(s.level) + (!Double.isNaN(s.liveMa) ? " · " + Fmt.signedMa(s.liveMa) : "");
            show(legendLeft, colorLegend(
                    "•", Ui.ACCENT, " %   ",
                    "▪", Ui.ACCENT, " " + s(R.string.status_charging) + "   ",
                    "▪", Ui.BLUE, " " + s(R.string.dm_kpi_sleep)));
        } else {
            defaultReadout = s(R.string.full_charge_sot) + " · " + Fmt.duration(s.fullSotMs);
            show(legendLeft, colorLegend(
                    "▪", Ui.ACCENT, " " + s(R.string.dm_legend_sot) + "   ",
                    "---", Ui.AMBER, " " + s(R.string.dm_kpi_on_rate)));
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }

        setKpi(0, R.string.dm_kpi_full_sot, Fmt.duration(s.fullSotMs), Ui.TEXT);
        setKpi(1, R.string.dm_kpi_on_rate, Fmt.pctPerHour(s.pctPerHour, 1), Ui.TEXT);
        setKpi(2, R.string.dm_kpi_standby, Fmt.pctPerHour(s.offPctPerHour, 2), Ui.TEXT);
        boolean stReady = !Double.isNaN(s.stAccuracyPct);
        int stCol = stReady ? screenTimeAccuracyColor(s.stAccuracyGrade) : Ui.TEXT2;
        setKpi(3, R.string.dm_kpi_accuracy, stReady ? Fmt.pct(s.stAccuracyPct, 0) : "—", stCol);

        int open = openAcc[TAB_OVERVIEW];

        // Accordion 0: Drain Breakdown (in-place updates, zero view churn on 2s live ticks)
        boolean learningDrain = Double.isNaN(s.pctPerHour);
        String onRateStr = Fmt.pctPerHour(s.pctPerHour, 1);
        setAccHeader(0, s(R.string.dm_acc_drain),
                learningDrain ? s(R.string.learning)
                        : onRateStr + (Double.isNaN(s.drainMa) ? "" : " · " + Fmt.ma(s.drainMa)),
                learningDrain ? Ui.TEXT2 : Ui.TEXT);
        if (open == 0) {
            int[] srcRes = {R.string.src_discharge, R.string.src_health, R.string.src_gauge,
                    R.string.src_design, R.string.src_default};
            String srcName = s(srcRes[Math.max(0, Math.min(srcRes.length - 1, s.perPctSource))]);
            CharSequence r0 = pairMa(onRateStr, s.drainMa);
            CharSequence r1 = pairMa(Fmt.pctPerHour(s.offPctPerHour, 2), s.offMa);
            boolean hasMaSplit = !Double.isNaN(s.offAwakeMa) || !Double.isNaN(s.deepSleepMa);
            boolean hasSleepPct = !Double.isNaN(s.deepSleepFraction);
            boolean hasSplit = hasMaSplit || hasSleepPct;
            CharSequence rSplit;
            if (hasMaSplit) {
                String maPart = (Double.isNaN(s.offAwakeMa) ? "—" : Fmt.ma(s.offAwakeMa))
                        + " / " + (Double.isNaN(s.deepSleepMa) ? "—" : Fmt.ma(s.deepSleepMa));
                rSplit = hasSleepPct ? pair(maPart, Fmt.pct(s.deepSleepFraction * 100.0, 0)) : maPart;
            } else if (hasSleepPct) {
                rSplit = Fmt.pct(s.deepSleepFraction * 100.0, 0);
            } else {
                rSplit = "";
            }
            CharSequence r2 = pair(Fmt.duration(s.onDurWindow), Fmt.duration(s.offDurWindow));
            CharSequence r3 = pair(Fmt.mah(s.onMahWindow), Fmt.pct(s.onPctWindow, 0));
            CharSequence r4 = pair(Fmt.num(s.perPctMah, 1) + " mAh", srcName);
            boolean preferPct = engine.settings.sotMethod() == Settings.METHOD_PCT;
            String hintTxt = "";
            if (learningDrain) {
                if (!preferPct && s.currentSupported) {
                    hintTxt = s(R.string.dm_hint_drain_banner, Fmt.duration(Math.min(s.onMsWindow, 3 * 60_000L)));
                } else if (s.onDurWindow < 3 * 60_000L) {
                    hintTxt = s(R.string.dm_hint_drain_banner, Fmt.duration(s.onDurWindow));
                } else {
                    int pctGoal = s.currentSupported ? 5 : 3;
                    hintTxt = s(R.string.dm_hint_drain_banner_pct, Fmt.pct(s.onPctWindow, 0), Fmt.pct(pctGoal));
                }
            }
            String structKey = "ov0|" + learningDrain + "|" + hasSplit;
            if (!structKey.equals(accBodyKey[0])) {
                accBodyKey[0] = structKey;
                accBody[0].removeAllViews();
                boolean compact = hasSplit || learningDrain;
                ov0HintTv = learningDrain ? addHintBanner(accBody[0], hintTxt, Ui.ACCENT) : null;
                ov0R0Val = addStatRow(accBody[0], s(R.string.screen_on_drain), r0, compact, R.string.exp_screen_on_drain);
                ov0R1Val = addStatRow(accBody[0], s(R.string.standby_drain), r1, compact, R.string.exp_standby_drain);
                ov0SplitVal = hasSplit
                        ? addStatRow(accBody[0], s(R.string.dm_row_standby_split), rSplit, true, R.string.exp_standby_split)
                        : null;
                ov0R2Val = addStatRow(accBody[0], s(R.string.dm_row_active_win), r2, compact, 0);
                ov0R3Val = !learningDrain ? addStatRow(accBody[0], s(R.string.dm_row_energy_win), r3, compact, 0) : null;
                ov0R4Val = addStatRow(accBody[0], s(R.string.dm_row_per_pct), r4, compact, R.string.exp_per_pct);
            } else {
                if (ov0HintTv != null) {
                    show(ov0HintTv, hintTxt);
                }
                show(ov0R0Val, r0);
                show(ov0R1Val, r1);
                if (ov0SplitVal != null) {
                    show(ov0SplitVal, rSplit);
                }
                show(ov0R2Val, r2);
                if (ov0R3Val != null) {
                    show(ov0R3Val, r3);
                }
                show(ov0R4Val, r4);
            }
        }

        // Accordion 1: Screen Time (rolling data-window out-of-sample accuracy + today's on/off time, in-place)
        String stSum;
        if (stReady) {
            stSum = Fmt.duration(s.stTodayOnMs) + " · " + Fmt.pct(s.stAccuracyPct, 0);
        } else if (s.stTodayOnMs > 0) {
            stSum = Fmt.duration(s.stTodayOnMs) + " · " + s(R.string.dm_collecting_short);
        } else {
            stSum = s(R.string.dm_collecting_short);
        }
        setAccHeader(1, s(R.string.dm_acc_screen_time), stSum, stCol);
        if (open == 1) {
            String todayOnStr = Fmt.duration(s.stTodayOnMs);
            String todayOffStr = Fmt.duration(s.stTodayOffMs);
            if (!stReady) {
                String todayPctStr = Fmt.pct(s.stTodayActivePct, 0);
                String banner = s(R.string.dm_hint_screen_time_window, s.stWindowDays);
                CharSequence onOffPair = pair(todayOnStr, todayOffStr);
                String structKey = "ov1|col";
                if (!structKey.equals(accBodyKey[1])) {
                    accBodyKey[1] = structKey;
                    accBody[1].removeAllViews();
                    ov1ColBanner = addHintBanner(accBody[1], banner, Ui.ACCENT);
                    ov1ColOnOff = addStatRow(accBody[1], s(R.string.dm_row_today_on_off), onOffPair, true, 0);
                    ov1ColPct = addStatRow(accBody[1], s(R.string.dm_row_today_active_pct), todayPctStr, true, 0);
                } else {
                    show(ov1ColBanner, banner);
                    show(ov1ColOnOff, onOffPair);
                    show(ov1ColPct, todayPctStr);
                }
            } else {
                String actualWinStr = Fmt.duration(s.stActualOnMs);
                String estWinStr = Fmt.duration(s.stEstForUsedMs);
                String activePctStr = Fmt.pct(s.stActivePctUsed, 0);
                String accStr = Fmt.pct(s.stAccuracyPct, 0);
                String verdict = screenTimeVerdict(s.stAccuracyGrade);
                int barPct = Math.max(4, Math.min(100, (int) Math.round(s.stAccuracyPct)));
                String scoredDaysStr = ctx.getResources().getQuantityString(
                        R.plurals.days_short, s.stScoredDays, s.stScoredDays);
                String windowNote = s(R.string.dm_st_window_note, s.stWindowDays, scoredDaysStr);
                screenTimeExplainBody = s(R.string.exp_screen_time_accuracy,
                        s.stWindowDays, scoredDaysStr, actualWinStr, estWinStr, activePctStr,
                        formatSignedDuration(s.stDiffMs), formatSignedPct(s.stSignedRelDiff),
                        accStr, verdict);
                CharSequence actualText = labelValue(s(R.string.dm_st_actual_lbl), actualWinStr);
                CharSequence estText = labelValue(s(R.string.dm_st_est_lbl, activePctStr), estWinStr);
                CharSequence accPair = pair(accStr, verdict);
                CharSequence onOffPair = pair(todayOnStr, todayOffStr);
                String structKey = "ov1|rdy";
                if (!structKey.equals(accBodyKey[1])) {
                    accBodyKey[1] = structKey;
                    accBody[1].removeAllViews();
                    addScreenTimeComparisonBlock(accBody[1], actualText, estText, barPct, stCol, windowNote);
                    ov1AccValTv = addColoredExplainRow(accBody[1], s(R.string.dm_row_est_accuracy), accPair, stCol);
                    ov1OnOffTv = addStatRow(accBody[1], s(R.string.dm_row_today_on_off), onOffPair, false, 0);
                } else {
                    show(ov1ActualTv, actualText);
                    show(ov1EstTv, estText);
                    updateStBar(barPct, stCol);
                    show(ov1NoteTv, windowNote);
                    show(ov1AccValTv, accPair);
                    ov1AccValTv.setTextColor(stCol);
                    show(ov1OnOffTv, onOffPair);
                }
            }
        }

        // Accordion 2: Live Cell & Sensor Telemetry (in-place updates, zero view allocations every 2s)
        String voltSum = (Double.isNaN(s.liveWatts) ? "" : Fmt.signedWatts(s.liveWatts) + " · ")
                + (s.voltageMv > 0 ? Fmt.num(s.voltageMv / 1000.0, 2) + " V" : "—");
        setAccHeader(2, s(R.string.dm_acc_telemetry), voltSum, s.charging ? Ui.ACCENT : Ui.TEXT2);
        if (open == 2) {
            CharSequence pwrVal = Double.isNaN(s.liveMa) ? "—" : pair(Fmt.signedMa(s.liveMa),
                    Double.isNaN(s.liveWatts) ? "" : Fmt.signedWatts(s.liveWatts));
            int cellLblRes = s.dualCell ? R.string.dm_dual_cell
                    : s.cellScale > 1 ? R.string.dm_dual_cell_2p : R.string.dm_single_cell;
            CharSequence voltVal = s.voltageMv > 0 ? pair(Fmt.num(s.voltageMv, 0) + " mV", s(cellLblRes)) : "—";
            String gaugeStr = d.liveChargeCounterMah > 0 ? Fmt.num(d.liveChargeCounterMah, 0) + " mAh" : "—";
            CharSequence gaugeVal = "—".equals(gaugeStr) ? "—"
                    : pair(gaugeStr, s(s.gaugeTrusted ? R.string.dm_trusted : R.string.dm_untrusted));
            String sensorVal = TextUtils.isEmpty(d.sensorCalibration) ? "—" : d.sensorCalibration;

            if (!KEY_OV_LIVE.equals(accBodyKey[2])) {
                accBodyKey[2] = KEY_OV_LIVE;
                accBody[2].removeAllViews();
                livePwrVal = addStatRow(accBody[2], s(R.string.dm_row_live_pwr), pwrVal, false, 0);
                liveVoltVal = addStatRow(accBody[2], s(R.string.dm_row_voltage), voltVal, false, 0);
                liveGaugeVal = addStatRow(accBody[2], s(R.string.dm_row_gauge), gaugeVal, false, R.string.exp_gauge);
                liveSensorVal = addStatRow(accBody[2], s(R.string.current_sensor), sensorVal, false, 0);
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
        show(chartTitle, s(R.string.dm_chart_health));
        styleMiniPills(TAB_HEALTH, healthRange, f,
                s(R.string.dm_pill_30d), s(R.string.dm_pill_90d), s(R.string.dm_pill_all));
        int days = healthRange == 0 ? 30 : healthRange == 1 ? 90 : 0;
        graphView.configure(GraphView.MODE_HEALTH_TREND, s, d, f, 7, days, chargeSeries, false);

        boolean reliableSlope = s.trendPoints >= 3 && !Double.isNaN(s.trendSpanDays)
                && s.trendSpanDays >= 30.0 && !Double.isNaN(s.trendSlopePerDay)
                && (s.trendPrecise || (!Double.isNaN(s.trendSlopeSePerDay) && s.trendSlopeSePerDay * 365.0 <= 5.0));
        int healthCol = healthValueColor(s);
        // Only advise replacing the battery on a figure that is certain enough.
        boolean degraded = Calc.isHealthDegraded(s.healthPct, s.dualCell, s.cellScale)
                && Calc.healthTrusted(s.healthConfidenceTier);
        if (degraded) {
            maybeShowDegradedDialog(s);
        } else {
            degradedPromptShown = false;
            if (degradedDialog != null && degradedDialog.isShowing()) {
                degradedDialog.dismiss();
                degradedDialog = null;
            }
        }
        boolean learningHealth = Double.isNaN(s.healthPct);
        defaultReadoutColor = learningHealth ? Ui.ACCENT : healthCol;
        if (!learningHealth) {
            StringBuilder rb = new StringBuilder(Fmt.pct(s.healthPct, 1))
                    .append(" · ").append(Fmt.mah(s.healthCapacityMah));
            if (reliableSlope) {
                rb.append(" · ").append(formatSlopeYr(s.trendSlopePerDay));
            }
            if (s.dualCell && (s.cellScale > 1 || s.healthPct < 65.0)) {
                rb.append(" · 2S");
            } else if (!s.dualCell && s.cellScale > 1) {
                rb.append(" · 2P");
            }
            defaultReadout = rb.toString();
        } else {
            defaultReadout = s(R.string.learning) + (s.dualCell ? " · 2S" : s.cellScale > 1 ? " · 2P" : "");
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        show(legendLeft, colorLegend(
                "•", Ui.ACCENT, " " + s(R.string.dm_valid) + "   ",
                "○", Ui.RED, " " + s(R.string.dm_outlier) + "   ",
                "—", learningHealth ? Ui.ACCENT : healthCol, " " + s(R.string.dm_kpi_health)));

        setKpi(0, R.string.dm_kpi_health, learningHealth ? "—" : Fmt.pct(s.healthPct, 1), healthCol);
        setKpi(1, R.string.dm_kpi_est_cap, s.healthCapacityMah > 0 ? Fmt.num(s.healthCapacityMah, 0) : "—", Ui.TEXT);
        int hcCol = healthConfidenceColor(s.healthConfidenceTier);
        setKpi(2, R.string.dm_kpi_conf, healthConfidenceLabel(s.healthConfidenceTier), hcCol);
        setKpi(3, R.string.dm_kpi_to80, formatTo80(s.daysTo80), Ui.TEXT);

        int open = openAcc[TAB_HEALTH];

        // Accordion 0: Health Estimation & Quality
        String qualSum;
        if (learningHealth) {
            qualSum = s(R.string.learning);
        } else if (s.healthConfidenceTier == Calc.HEALTH_CONF_CALIBRATING && s.healthSamples > 0) {
            qualSum = healthConfidenceLabel(s.healthConfidenceTier) + " · " + s.healthSamples + "/"
                    + Calc.HEALTH_ESTIMATOR_WINDOW;
        } else if (!Double.isNaN(s.healthScatterPct)) {
            qualSum = healthConfidenceLabel(s.healthConfidenceTier) + " · ±" + Fmt.pct(s.healthScatterPct, 1);
        } else {
            qualSum = healthConfidenceLabel(s.healthConfidenceTier);
        }
        setAccHeader(0, s(R.string.dm_acc_uncertainty), qualSum, learningHealth ? Ui.TEXT2 : hcCol);
        if (open == 0) {
            String srcStr = healthSourceLabel(s.healthSource);
            String outStr = s(R.string.dm_out, s.healthOutliers)
                    + (s.healthExcluded > 0 ? " · " + s(R.string.dm_excl_short, s.healthExcluded) : "");
            CharSequence r1 = s.healthSamples > 0 || s.healthExcluded > 0
                    ? pair(s.healthSamples + " / " + Calc.HEALTH_ESTIMATOR_WINDOW, outStr) : "—";
            CharSequence r2 = Double.isNaN(s.healthScatterPct) ? "—"
                    : pair("±" + Fmt.pct(s.healthScatterPct, 1),
                    s.healthUsedCleanOnly ? s(R.string.dm_clean_only) : "");
            String r3 = formatSignedPct(s.healthCrossDiff);
            boolean needsComplete = !learningHealth && !s.healthReserveKnown;
            CharSequence rRes = s.reserveCharges > 0
                    ? pair("+" + Fmt.pct(s.reservePct, 1), ctx.getResources().getQuantityString(
                    R.plurals.dm_complete_charges, s.reserveCharges, s.reserveCharges))
                    : s(R.string.dm_not_measured);
            String key = "hl0|" + learningHealth + "|" + degraded + "|" + srcStr + "|" + r1 + "|" + r2 + "|" + r3
                    + "|" + needsComplete + "|" + rRes;
            if (!key.equals(accBodyKey[0])) {
                accBodyKey[0] = key;
                accBody[0].removeAllViews();
                boolean compact = true;
                if (learningHealth) {
                    addHintBanner(accBody[0], s(R.string.dm_hint_health_banner), Ui.ACCENT);
                } else if (needsComplete) {
                    addHintBanner(accBody[0], s(R.string.dm_hint_complete_banner), Ui.AMBER);
                } else if (degraded) {
                    addHintBanner(accBody[0], s(R.string.dm_health_degraded_note), Ui.RED);
                }
                addStatRow(accBody[0], s(R.string.dm_row_health_src), srcStr, compact, R.string.exp_health_source);
                addStatRow(accBody[0], s(R.string.dm_row_samples), r1, compact, R.string.exp_samples);
                addStatRow(accBody[0], s(R.string.dm_row_scatter), r2, compact, R.string.exp_scatter);
                addStatRow(accBody[0], s(R.string.dm_row_reserve), rRes, compact, R.string.exp_reserve);
                addStatRow(accBody[0], s(R.string.dm_row_cross_diff), r3, compact, R.string.exp_cross_diff);
            }
        }

        // Accordion 1: Capacity Cross-Check Sources
        String capSum = s.healthCapacityMah > 0 && s.designMah > 0
                ? Fmt.num(s.healthCapacityMah, 0) + " / " + Fmt.num(s.designMah, 0) : "—";
        setAccHeader(1, s(R.string.dm_acc_crosscheck), capSum, Ui.TEXT);
        if (open == 1) {
            String r0 = s.designMah > 0 ? Fmt.mah(s.designMah) : "—";
            String measSub = !Double.isNaN(s.measuredHealthPct) ? Fmt.pct(s.measuredHealthPct, 1)
                    : (!Double.isNaN(s.chargeMa) ? Fmt.ma(s.chargeMa) : "");
            CharSequence r1 = s.measuredCapacityMah > 0 ? pair(Fmt.mah(s.measuredCapacityMah), measSub) : "—";
            CharSequence r2 = s.dischargeCapacityMah > 0
                    ? pair(Fmt.mah(s.dischargeCapacityMah),
                    ctx.getResources().getQuantityString(R.plurals.dm_runs, s.dischargeRuns, s.dischargeRuns)) : "—";
            String gaugeSub = s(s.gaugeTrusted ? R.string.dm_trusted : R.string.dm_untrusted)
                    + (s.gaugeDistinctLevels > 0 ? " · " + s.gaugeDistinctLevels + " lvls" : "");
            CharSequence r3 = s.fuelGaugeMah > 0 ? pair(Fmt.mah(s.fuelGaugeMah), gaugeSub) : "—";
            CharSequence r4 = s.nativeSohPct > 0
                    ? (s.designMah > 0
                    ? pair(Fmt.pct(s.nativeSohPct), Fmt.mah(s.designMah * (s.nativeSohPct / 100.0)))
                    : Fmt.pct(s.nativeSohPct))
                    : "";
            boolean gaugeDiffers = !Double.isNaN(s.gaugeDiffPoints)
                    && Math.abs(s.gaugeDiffPoints) > Calc.GAUGE_DISAGREE_POINTS;
            boolean chargesArePrimary = s.healthSource == Snapshot.HEALTH_SRC_CHARGES
                    || s.healthSource == Snapshot.HEALTH_SRC_CHARGES_PARTIAL;
            String gaugeNote = gaugeDiffers ? s(
                    chargesArePrimary ? R.string.dm_gauge_differs : R.string.dm_gauge_differs_os,
                    Fmt.num(Math.abs(s.gaugeDiffPoints), 0),
                    s(s.gaugeDiffPoints > 0 ? R.string.dm_higher : R.string.dm_lower)) : "";
            String key = "hl1|" + gaugeNote + "|" + s.dualCell + "|" + s.cellScale + "|" + r0 + "|" + r1 + "|" + r2
                    + "|" + r3 + "|" + r4;
            if (!key.equals(accBodyKey[1])) {
                accBodyKey[1] = key;
                accBody[1].removeAllViews();
                boolean compact = s.nativeSohPct > 0 || s.dualCell || s.cellScale > 1 || gaugeDiffers;
                addStatRow(accBody[1], s(R.string.design_capacity), r0, compact, 0);
                addStatRow(accBody[1], s(R.string.dm_row_chg_cap), r1, compact, 0);
                addStatRow(accBody[1], s(R.string.dm_row_dis_cap), r2, compact, R.string.exp_cross_diff);
                addStatRow(accBody[1], s(R.string.dm_row_gauge_cap), r3, compact, R.string.exp_gauge_cap);
                if (s.nativeSohPct > 0) {
                    addStatRow(accBody[1], s(R.string.dm_row_os_soh), r4, compact, 0);
                }
                if (gaugeDiffers) {
                    addNoteRow(accBody[1], gaugeNote, Ui.TEXT2);
                }
                if (s.cellScale > 1) {
                    addNoteRow(accBody[1], s(s.dualCell ? R.string.dm_dual_cell_scaled : R.string.dm_dual_cell_scaled_2p),
                            Ui.ACCENT);
                } else if (s.dualCell) {
                    addNoteRow(accBody[1], s(R.string.dm_dual_cell_hint), Ui.AMBER);
                }
            }
        }

        // Accordion 2: Cycle Count & Ageing Model
        String perDay = Double.isNaN(s.cyclesPerDay) ? ""
                : s(R.string.dm_per_day, Fmt.num(s.cyclesPerDay, 2));
        String cycSum = (s.phoneCyclesValid ? String.valueOf(s.phoneCycles) : Fmt.num(s.cyclesTotal, 1))
                + (perDay.isEmpty() ? "" : " · " + perDay);
        setAccHeader(2, s(R.string.dm_acc_ageing), cycSum, Ui.TEXT2);
        if (open == 2) {
            String r0 = s.phoneCyclesValid ? String.valueOf(s.phoneCycles) : "—";
            CharSequence r1 = pair(Fmt.num(s.cyclesTotal, 1), perDay);
            CharSequence rWear = s.wearCyclesTotal > 0.01
                    ? pair(s(R.string.dm_wear_eq_val, Fmt.num(s.wearCyclesTotal, 1)),
                    Double.isNaN(s.chargeEfficiency) ? "" : Fmt.num(s.chargeEfficiency, 1) + "×")
                    : "—";
            String r2 = reliableSlope ? formatSlopeYr(s.trendSlopePerDay) : "—";
            String r3 = formatTempCoeff(s, f);
            String r4 = s.daysTo80 >= 0
                    ? s(s.wearFromTrend ? R.string.dm_trend_basis : R.string.dm_rated_basis) : "—";
            String key = "hl2|" + f + "|" + r0 + "|" + r1 + "|" + rWear + "|" + r2 + "|" + r3 + "|" + r4;
            if (!key.equals(accBodyKey[2])) {
                accBodyKey[2] = key;
                accBody[2].removeAllViews();
                addStatRow(accBody[2], s(R.string.dm_row_hw_cycles), r0, true, 0);
                addStatRow(accBody[2], s(R.string.dm_row_app_cycles), r1, true, 0);
                addStatRow(accBody[2], s(R.string.dm_row_wear_eq), rWear, true, R.string.exp_wear_eq);
                addStatRow(accBody[2], s(R.string.dm_row_slope), r2, true, R.string.exp_slope);
                addStatRow(accBody[2], s(R.string.dm_row_temp_coeff), r3, true, R.string.exp_temp_coeff);
                addStatRow(accBody[2], s(R.string.dm_row_proj_src), r4, true, 0);
            }
        }
    }

    // ---------------------------------------------------------------- TAB 3: CHARGES

    private void bindChargesTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        styleMiniPills(TAB_CHARGES, chargeSeries, f, "W", "mA", f ? "°F" : "°C");
        graphView.configure(GraphView.MODE_CHARGE_CURVE, s, d, f, 7, 90, chargeSeries, false);

        List<Db.Charge> allChg = d.allCharges != null ? d.allCharges : d.recentCharges;
        Db.Charge sel = null;
        for (int i = 0, sz = allChg.size(); i < sz; i++) {
            Db.Charge ch = allChg.get(i);
            if (ch.start == d.selectedChargeStart) {
                sel = ch;
                break;
            }
        }
        if (sel == null && !allChg.isEmpty()) {
            sel = allChg.get(0);
        }

        boolean isLive = sel != null && d.selectedChargeLive && sel.start == d.liveChargeStart;
        if (sel != null) {
            String tag;
            if (isLive) {
                tag = s.charging ? s(R.string.dm_live) + " · " + phaseLabel(s.chargePhase) : s(R.string.dm_live);
            } else {
                reusableDate.setTime(sel.start);
                tag = shortChargeFmt.format(reusableDate);
            }
            show(chartTitle, s(R.string.dm_chart_charges) + " · " + tag);
        } else {
            show(chartTitle, s(R.string.dm_chart_charges));
        }

        defaultReadoutColor = isLive && s.charging ? phaseColor(s.chargePhase)
                : chargeSeries == GraphView.SERIES_W ? Ui.ACCENT
                : chargeSeries == GraphView.SERIES_MA ? Ui.BLUE : Ui.AMBER;
        if (sel != null) {
            String durPart = sel.fullMs > 0
                    ? s(R.string.dm_to_100_readout, Fmt.duration(sel.fullMs))
                    : Fmt.duration(sel.durMs);
            defaultReadout = sel.startLevel + "→" + sel.endLevel + "% · "
                    + (sel.peakW > 0 ? Fmt.num(sel.peakW, 1) + " W · " : "") + durPart;
        } else {
            defaultReadout = s(R.string.dm_no_charges);
        }
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        String serLbl = chargeSeries == GraphView.SERIES_W ? "W"
                : chargeSeries == GraphView.SERIES_MA ? "mA" : (f ? "°F" : "°C");
        int serCol = chargeSeries == GraphView.SERIES_W ? Ui.ACCENT
                : chargeSeries == GraphView.SERIES_MA ? Ui.BLUE : Ui.AMBER;
        show(legendLeft, colorLegend(
                "•", serCol, " " + serLbl + "   ",
                "---", Ui.TEXT2, " " + s(R.string.dm_level_pct)));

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

        // Accordion 0: Live Charging Status / Selected Charge Session
        int cellScale = Math.max(1, s.cellScale);
        String riseDelta = !Double.isNaN(d.selectedTempRiseC) ? Fmt.tempDelta(d.selectedTempRiseC, f) : "";
        String riseStr = !riseDelta.isEmpty() ? s(R.string.dm_temp_rise, riseDelta) : "";
        if (isLive && s.charging) {
            String liveSum = phaseLabel(s.chargePhase) + (riseDelta.isEmpty() ? "" : " · " + riseDelta);
            setAccHeader(0, s(R.string.dm_acc_live_charging), liveSum, phaseColor(s.chargePhase));
        } else {
            String sesSum = sel != null
                    ? Fmt.mah(sel.mah * cellScale) + (Double.isNaN(sel.tempC) ? "" : " · " + Fmt.temp(sel.tempC, f))
                    : "—";
            setAccHeader(0, s(R.string.dm_acc_session), sesSum, Ui.TEXT);
        }
        if (open == 0) {
            if (sel != null) {
                CharSequence r0 = pair(sel.startLevel + "→" + sel.endLevel + "%", plugName(sel.plug));
                double dispOver = sel.overchargeMah >= 10.0 ? sel.overchargeMah * cellScale : -1;
                String r1Sub = sel.fullMs > 0 && dispOver >= 10.0
                        ? s(R.string.dm_overcharge_mah, Fmt.mah(dispOver))
                        : s(R.string.dm_plugged_dur, Fmt.duration(sel.durMs));
                CharSequence r1 = pair(sel.fullMs > 0 ? Fmt.duration(sel.fullMs) : "—", r1Sub);
                double dispCap = sel.capacity > 0 ? sel.capacity * cellScale : -1;
                CharSequence r2 = pair(Fmt.mah(sel.mah * cellScale), dispCap > 0 ? Fmt.mah(dispCap) : "—");
                CharSequence r3 = sel.avgMa > 0 ? pair(Fmt.ma(sel.avgMa), "/ " + Fmt.ma(sel.peakMa)) : "—";
                CharSequence r4 = sel.avgW > 0
                        ? pair(Fmt.num(sel.avgW, 1) + " W", "/ " + Fmt.num(sel.peakW, 1) + " W") : "—";
                String covStr = sel.activeMs > 0
                        ? Fmt.pct(Math.min(100.0, sel.coveredMs * 100.0 / sel.activeMs), 1) : "—";
                String spanStr = sel.measuredPct > 0
                        ? sel.startLevel + "→" + sel.endLevel + "% (" + sel.measuredPct + "%)"
                        : sel.startLevel + "→" + sel.endLevel + "%";
                String covNote = sel.bypassMs >= 60_000L
                        ? covStr + " · " + s(R.string.dm_bypass_dur, Fmt.duration(sel.bypassMs)) : covStr;
                CharSequence r5 = pair(spanStr, covNote);
                if (isLive && s.charging) {
                    CharSequence rPhase = pair(phaseLabel(s.chargePhase), riseStr);
                    String stageDet = phaseDetail(s.chargePhase);
                    String structKey = "ch0|live|" + f;
                    if (!structKey.equals(accBodyKey[0])) {
                        accBodyKey[0] = structKey;
                        accBody[0].removeAllViews();
                        ch0PhaseVal = addStatRow(accBody[0], s(R.string.dm_row_charge_phase, f ? "°F" : "°C"),
                                rPhase, true, R.string.exp_charge_phase);
                        ch0StageVal = addStatRow(accBody[0], s(R.string.dm_row_charge_stage), stageDet, true,
                                R.string.exp_charge_phase);
                        ch0SpanVal = addStatRow(accBody[0], s(R.string.dm_row_span_plug), r0, true, 0);
                        ch0EnergyVal = addStatRow(accBody[0], s(R.string.dm_row_energy_cap), r2, true, 0);
                        ch0CurVal = addStatRow(accBody[0], s(R.string.dm_row_cur_peak), r3, true, 0);
                        ch0PwrVal = addStatRow(accBody[0], s(R.string.dm_row_pwr_peak), r4, true, 0);
                    } else {
                        show(ch0PhaseVal, rPhase);
                        show(ch0StageVal, stageDet);
                        show(ch0SpanVal, r0);
                        show(ch0EnergyVal, r2);
                        show(ch0CurVal, r3);
                        show(ch0PwrVal, r4);
                    }
                } else {
                    String key = "ch0|hist|" + f + "|" + riseDelta + "|" + r0 + "|" + r1 + "|" + r2
                            + "|" + r3 + "|" + r4 + "|" + r5;
                    if (!key.equals(accBodyKey[0])) {
                        accBodyKey[0] = key;
                        accBody[0].removeAllViews();
                        addStatRow(accBody[0], s(R.string.dm_row_span_plug), r0, true, 0);
                        addStatRow(accBody[0], s(R.string.dm_row_time_to_100), r1, true, 0);
                        if (!riseDelta.isEmpty()) {
                            addStatRow(accBody[0], s(R.string.dm_row_temp_rise), riseDelta, true, 0);
                        }
                        addStatRow(accBody[0], s(R.string.dm_row_energy_cap), r2, true, 0);
                        addStatRow(accBody[0], s(R.string.dm_row_cur_peak), r3, true, 0);
                        addStatRow(accBody[0], s(R.string.dm_row_pwr_peak), r4, true, 0);
                        addStatRow(accBody[0], s(R.string.dm_row_edge_cov), r5, true, R.string.exp_edge_cov);
                    }
                }
            } else {
                String key = "ch0|empty";
                if (!key.equals(accBodyKey[0])) {
                    accBodyKey[0] = key;
                    accBody[0].removeAllViews();
                    addHintBanner(accBody[0], s(R.string.dm_hint_charges_banner), Ui.ACCENT);
                }
            }
        }

        // Accordion 1: Recent Charge Log + Charge History Browser button
        int minPct = engine.settings.minChargePct();
        boolean partialMode = s.healthUsedPartial;
        int usedLblRes = s.healthSource == Snapshot.HEALTH_SRC_OS ? R.string.dm_valid : R.string.dm_used;
        setAccHeader(1, s(R.string.dm_acc_recent_charges),
                allChg.size() + " · " + s.healthUsedIds.size() + " " + s(usedLblRes).toLowerCase(Locale.US),
                Ui.ACCENT);
        if (open == 1) {
            if (allChg.isEmpty()) {
                String key = "ch1|empty";
                if (!key.equals(accBodyKey[1])) {
                    accBodyKey[1] = key;
                    accBody[1].removeAllViews();
                    addHintBanner(accBody[1], s(R.string.dm_hint_charges_banner), Ui.ACCENT);
                }
            } else {
                int inlineCount = Math.min(RECENT_INLINE_MAX, allChg.size());
                StringBuilder kb = new StringBuilder("ch1|").append(sel != null ? sel.start : -1)
                        .append('|').append(allChg.size()).append('|').append(minPct).append('|')
                        .append(partialMode).append('|').append(cellScale).append('|')
                        .append(s.healthUsedIds).append('|').append(s.healthOutlierIds).append('|')
                        .append(d.liveChargeStart);
                for (int i = 0; i < inlineCount; i++) {
                    Db.Charge ch = allChg.get(i);
                    long shownDur = ch.fullMs > 0 ? ch.fullMs : ch.durMs;
                    kb.append('|').append(ch.start).append(',').append(ch.startLevel).append(',')
                            .append(ch.endLevel).append(',').append(Math.round(shownDur / 60_000.0))
                            .append(',').append(Math.round(ch.capacity)).append(',').append(ch.excluded ? 1 : 0);
                }
                String key = kb.toString();
                if (!key.equals(accBodyKey[1])) {
                    accBodyKey[1] = key;
                    accBody[1].removeAllViews();
                    for (int i = 0; i < inlineCount; i++) {
                        Db.Charge ch = allChg.get(i);
                        boolean isSel = sel != null && ch.start == sel.start;
                        boolean isLiveRow = ch.start == d.liveChargeStart;
                        boolean isValid = !isLiveRow && !ch.excluded && (partialMode
                                ? Stats.countsForHealthPartial(ch, minPct)
                                : Stats.countsForHealth(ch, minPct));
                        boolean isUsed = !isLiveRow && !ch.excluded && s.healthUsedIds.contains(ch.id);
                        boolean isOutlier = !isLiveRow && !ch.excluded && s.healthOutlierIds.contains(ch.id);
                        String dateStr;
                        if (isLiveRow) {
                            dateStr = s(R.string.dm_live);
                        } else {
                            reusableDate.setTime(ch.start);
                            dateStr = rowDateFmt.format(reusableDate);
                        }
                        addChargeLogRow(accBody[1], ch, dateStr, isSel, isValid, isUsed, isOutlier, isLiveRow);
                    }
                    addBrowseChargesRow(accBody[1], allChg.size());
                }
            }
        }

        // Accordion 2: 30-Day Charging Summary
        setAccHeader(2, s(R.string.dm_acc_chg_summary),
                d.charges30dCount + " · " + Fmt.num(d.charges30dCycles, 1), Ui.TEXT2);
        if (open == 2) {
            String maxPrefix = s(R.string.temp_max).toLowerCase(Locale.US) + " ";
            CharSequence r0 = pair(String.valueOf(d.charges30dCount),
                    s(R.string.dm_cyc, Fmt.num(d.charges30dCycles, 1)));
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
                addStatRow(accBody[2], s(R.string.dm_row_chg_30d), r0, false, 0);
                addStatRow(accBody[2], s(R.string.dm_row_avg_0_100), r1, false, 0);
                addStatRow(accBody[2], s(R.string.dm_row_avg_chg_temp), r2, false, 0);
                addStatRow(accBody[2], s(R.string.dm_row_full_term), r3, false, 0);
            }
        }
    }

    // ---------------------------------------------------------------- TAB 4: THERMAL

    private void bindThermalTab(Snapshot s, DetailedData d) {
        boolean f = engine.settings.fahrenheit();
        show(chartTitle, s(R.string.dm_chart_thermal));
        styleMiniPills(TAB_THERMAL, thermalRange, f,
                s(R.string.dm_pill_24h), s(R.string.dm_pill_7d), s(R.string.dm_pill_30d));
        int mode = thermalRange == 0 ? GraphView.MODE_THERMAL_24H : GraphView.MODE_THERMAL_RANGE;
        graphView.configure(mode, s, d, f, 7, 90, chargeSeries, thermalRange == 2);

        defaultReadoutColor = s.tempReported && s.tempC >= TEMP_HOT_C ? Ui.RED
                : s.tempReported && s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.ACCENT;
        String nowStr = s.tempReported ? Fmt.temp(s.tempC, f) : "—";
        defaultReadout = s(R.string.temp_now) + " " + nowStr + " · "
                + s(R.string.temp_max) + " " + Fmt.temp(s.todayMaxC, f);
        if (!userScrubbing) {
            show(chartReadout, defaultReadout);
            chartReadout.setTextColor(defaultReadoutColor);
        }
        String t35 = Fmt.tempLimit(35.0, f);
        String t40 = Fmt.tempLimit(40.0, f);
        show(legendLeft, thermalRange == 0
                ? colorLegend("•", Ui.ACCENT, " <" + t35 + "   ",
                "•", Ui.AMBER, " " + t35 + "–" + t40 + "   ",
                "•", Ui.RED, " ≥" + t40)
                : colorLegend("▪", Ui.ACCENT, " " + s(R.string.temp_min) + "–" + s(R.string.temp_max) + "   ",
                "•", Ui.TEXT, " " + s(R.string.temp_avg)));

        setKpi(0, R.string.temp_min, Fmt.temp(s.todayMinC, f), Ui.TEXT);
        int maxCol = !Double.isNaN(s.todayMaxC) && s.todayMaxC >= TEMP_HOT_C ? Ui.RED
                : !Double.isNaN(s.todayMaxC) && s.todayMaxC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT;
        setKpi(1, R.string.temp_max, Fmt.temp(s.todayMaxC, f), maxCol);
        setKpi(2, R.string.temp_avg, Fmt.temp(s.todayAvgC, f), Ui.TEXT);
        int nowCol = s.tempReported && s.tempC >= TEMP_HOT_C ? Ui.RED
                : s.tempReported && s.tempC >= TEMP_WARM_C ? Ui.AMBER : Ui.TEXT;
        setKpi(3, R.string.temp_now, nowStr, nowCol);

        int open = openAcc[TAB_THERMAL];

        // Accordion 0: Thermal Zone Distribution (7d)
        long tot7 = d.zoneTotalMs7d;
        double optPct = tot7 > 0 ? (d.zoneMs7d[0] + d.zoneMs7d[1]) * 100.0 / tot7 : Double.NaN;
        setAccHeader(0, s(R.string.dm_acc_thermal_zones),
                Double.isNaN(optPct) ? "—" : Fmt.pct(optPct, 0) + " " + s(R.string.dm_optimal), Ui.ACCENT);
        if (open == 0) {
            String key = "th0|" + f + "|" + tot7 + "|" + d.zoneMs7d[0] + "|" + d.zoneMs7d[1]
                    + "|" + d.zoneMs7d[2] + "|" + d.zoneMs7d[3];
            if (!key.equals(accBodyKey[0])) {
                accBodyKey[0] = key;
                accBody[0].removeAllViews();
                addZoneBar(accBody[0], d.zoneMs7d, tot7);
                String t30 = Fmt.tempLimit(30.0, f);
                String[] zLbls = {
                        s(R.string.dm_row_zone_cool, t30),
                        s(R.string.dm_row_zone_nom, t30, t35),
                        s(R.string.dm_row_zone_warm, t35, t40),
                        s(R.string.dm_row_zone_hot, t40)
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
        setAccHeader(1, s(R.string.dm_acc_thermal_states), stSum, Ui.TEXT);
        if (open == 1) {
            String maxPre = s(R.string.temp_max).toLowerCase(Locale.US) + " ";
            String minPre = s(R.string.temp_min).toLowerCase(Locale.US) + " ";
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
                addStatRow(accBody[1], s(R.string.dm_row_state_chg), r0, false, 0);
                addStatRow(accBody[1], s(R.string.dm_row_state_on), r1, false, 0);
                addStatRow(accBody[1], s(R.string.dm_row_state_off), r2, false, 0);
                addStatRow(accBody[1], s(R.string.dm_row_temp_coeff), r3, false, R.string.exp_temp_coeff);
            }
        }

        // Accordion 2: Thermal Stress & Cadence
        String strSum = d.totalTempMs30d > 0 ? Fmt.duration(d.over40Ms30d) + " ≥" + t40 : "—";
        setAccHeader(2, s(R.string.dm_acc_thermal_stress), strSum, Ui.TEXT2);
        if (open == 2) {
            String t43 = Fmt.tempLimit(43.0, f);
            CharSequence r0 = d.totalTempMs30d > 0 ? pair(Fmt.duration(d.over40Ms30d),
                    Fmt.pct(d.over40Ms30d * 100.0 / d.totalTempMs30d, 1)) : "—";
            CharSequence r1 = d.totalTempMs30d > 0 ? pair(Fmt.duration(d.over43Ms30d),
                    Fmt.pct(d.over43Ms30d * 100.0 / d.totalTempMs30d, 1)) : "—";
            String r2 = s(R.string.dm_cadence_val, f ? Fmt.num(1.8, 1) + "°F" : "1°C");
            String r3 = d.todaySpanMs > 0 ? Fmt.duration(d.todaySpanMs) : "—";
            String key = "th2|" + f + "|" + r0 + "|" + r1 + "|" + r2 + "|" + r3;
            if (!key.equals(accBodyKey[2])) {
                accBodyKey[2] = key;
                accBody[2].removeAllViews();
                addStatRow(accBody[2], s(R.string.dm_row_over_temp, t40), r0, false, R.string.exp_thermal_stress);
                addStatRow(accBody[2], s(R.string.dm_row_over_temp, t43), r1, false, R.string.exp_thermal_stress);
                addStatRow(accBody[2], s(R.string.dm_row_cadence), r2, false, 0);
                addStatRow(accBody[2], s(R.string.dm_row_today_span), r3, false, 0);
            }
        }
    }

    private String healthConfidenceLabel(int tier) {
        switch (tier) {
            case Calc.HEALTH_CONF_VERIFIED:
                return s(R.string.dm_conf_verified);
            case Calc.HEALTH_CONF_ESTIMATED:
                return s(R.string.dm_conf_estimated);
            case Calc.HEALTH_CONF_CALIBRATING:
                return s(R.string.dm_conf_calibrating);
            case Calc.HEALTH_CONF_APPROXIMATE:
                return s(R.string.dm_conf_approx);
            default:
                return "—";
        }
    }

    private static int healthConfidenceColor(int tier) {
        switch (tier) {
            case Calc.HEALTH_CONF_VERIFIED:
            case Calc.HEALTH_CONF_ESTIMATED:
                return Ui.ACCENT;
            case Calc.HEALTH_CONF_CALIBRATING:
            case Calc.HEALTH_CONF_APPROXIMATE:
                return Ui.AMBER;
            default:
                return Ui.TEXT;
        }
    }

    private String healthSourceLabel(int source) {
        switch (source) {
            case Snapshot.HEALTH_SRC_CHARGES:
                return s(R.string.dm_hsrc_charges);
            case Snapshot.HEALTH_SRC_CHARGES_PARTIAL:
                return s(R.string.dm_hsrc_partial);
            case Snapshot.HEALTH_SRC_OS:
                return s(R.string.dm_hsrc_os);
            case Snapshot.HEALTH_SRC_GAUGE:
                return s(R.string.dm_hsrc_gauge);
            default:
                return "—";
        }
    }

    // ---------------------------------------------------------------- Charge History Browser & Dialogs

    private boolean isActivityAlive() {
        if (ctx instanceof Activity) {
            Activity act = (Activity) ctx;
            return !act.isFinishing() && !act.isDestroyed();
        }
        return true;
    }

    private void showExplainDialog(String title, int msgResId) {
        if (!isActivityAlive()) {
            return;
        }
        boolean f = engine.settings.fahrenheit();
        String msg;
        if (msgResId == R.string.exp_charge_phase) {
            msg = s(R.string.exp_charge_phase, f ? "°F" : "°C");
        } else if (msgResId == R.string.exp_thermal_stress) {
            msg = s(R.string.exp_thermal_stress, Fmt.tempLimit(40.0, f), Fmt.tempLimit(43.0, f));
        } else {
            msg = s(msgResId);
        }
        showExplainMessage(title, msg);
    }

    private void showChargeHistoryBrowser() {
        if (!isActivityAlive() || lastData == null) {
            return;
        }
        dismissDialog(historyDialog);
        final List<Db.Charge> mutableList = new ArrayList<>(
                lastData.allCharges != null ? lastData.allCharges : lastData.recentCharges);
        final int[] filter = {0}; // 0=All, 1=Health, 2=Excluded

        LinearLayout root = Ui.vertical(ctx);
        root.setPadding(Ui.dp(ctx, 16), Ui.dp(ctx, 10), Ui.dp(ctx, 16), Ui.dp(ctx, 4));

        final TextView subtitle = Ui.text(ctx, "", 11.5f, Ui.TEXT2, Ui.REGULAR);
        root.addView(subtitle, Ui.matchWrap());

        LinearLayout filterRow = Ui.horizontal(ctx);
        LinearLayout.LayoutParams frLp = Ui.matchWrap();
        frLp.topMargin = Ui.dp(ctx, 10);
        frLp.bottomMargin = Ui.dp(ctx, 8);
        final TextView[] fBtns = new TextView[3];
        int[] fLabels = {R.string.dm_filter_all, R.string.dm_filter_health, R.string.dm_filter_excluded};
        final LinearLayout listBox = Ui.vertical(ctx);

        final Runnable[] rebuildHolder = new Runnable[1];
        for (int i = 0; i < 3; i++) {
            final int idx = i;
            TextView b = Ui.text(ctx, s(fLabels[i]), 11, Ui.TEXT2, Ui.MEDIUM);
            b.setPadding(Ui.dp(ctx, 10), Ui.dp(ctx, 5), Ui.dp(ctx, 10), Ui.dp(ctx, 5));
            LinearLayout.LayoutParams blp = wrap();
            if (i > 0) {
                blp.setMarginStart(Ui.dp(ctx, 6));
            }
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (filter[0] != idx) {
                        filter[0] = idx;
                        rebuildHolder[0].run();
                    }
                }
            });
            fBtns[i] = b;
            filterRow.addView(b, blp);
        }
        root.addView(filterRow, frLp);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(listBox, Ui.matchWrap());
        LinearLayout.LayoutParams scLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Ui.dp(ctx, 340));
        root.addView(scroll, scLp);

        rebuildHolder[0] = new Runnable() {
            @Override
            public void run() {
                if (lastData != null && lastData.allCharges != null) {
                    mutableList.clear();
                    mutableList.addAll(lastData.allCharges);
                }
                long liveStart = lastData != null ? lastData.liveChargeStart : -1L;
                java.util.Set<Long> usedIds = lastSnap != null
                        ? lastSnap.healthUsedIds : java.util.Collections.<Long>emptySet();
                java.util.Set<Long> outlierIds = lastSnap != null
                        ? lastSnap.healthOutlierIds : java.util.Collections.<Long>emptySet();
                int minPct = engine.settings.minChargePct();
                boolean partialMode = lastSnap != null && lastSnap.healthUsedPartial;
                boolean osHealth = lastSnap != null && lastSnap.healthSource == Snapshot.HEALTH_SRC_OS;
                boolean fUnit = engine.settings.fahrenheit();
                int usedCnt = 0;
                int exclCnt = 0;
                for (int i = 0; i < mutableList.size(); i++) {
                    Db.Charge ch = mutableList.get(i);
                    if (ch.start == liveStart) {
                        continue;
                    }
                    if (ch.excluded) {
                        exclCnt++;
                    } else if (usedIds.contains(ch.id)) {
                        usedCnt++;
                    }
                }
                if (osHealth) {
                    subtitle.setText(exclCnt > 0
                            ? s(R.string.dm_history_subtitle_os_excl, mutableList.size(), usedCnt, exclCnt)
                            : s(R.string.dm_history_subtitle_os, mutableList.size(), usedCnt));
                } else {
                    subtitle.setText(exclCnt > 0
                            ? s(R.string.dm_history_subtitle_excl, mutableList.size(), usedCnt, exclCnt)
                            : s(R.string.dm_history_subtitle, mutableList.size(), usedCnt));
                }

                for (int i = 0; i < 3; i++) {
                    boolean active = i == filter[0];
                    fBtns[i].setTextColor(active ? Ui.ACCENT : Ui.TEXT2);
                    fBtns[i].setBackground(borderedBox(14, active ? 0xFF10261D : 0xFF121216,
                            active ? 0xFF266B4F : 0xFF22222A));
                }

                listBox.removeAllViews();
                int shown = 0;
                for (int i = 0; i < mutableList.size(); i++) {
                    final Db.Charge ch = mutableList.get(i);
                    boolean isLiveRow = ch.start == liveStart;
                    boolean valid = !isLiveRow && !ch.excluded && (partialMode
                            ? Stats.countsForHealthPartial(ch, minPct)
                            : Stats.countsForHealth(ch, minPct));
                    boolean used = !isLiveRow && !ch.excluded && usedIds.contains(ch.id);
                    boolean outlier = !isLiveRow && !ch.excluded && outlierIds.contains(ch.id);
                    if (filter[0] == 1 && !used) {
                        continue;
                    }
                    if (filter[0] == 2 && !ch.excluded) {
                        continue;
                    }
                    shown++;
                    addBrowserRow(listBox, ch, valid, used, outlier, isLiveRow, fUnit, mutableList, rebuildHolder[0]);
                }
                if (shown == 0) {
                    TextView empty = Ui.text(ctx, s(R.string.dm_history_empty_filter), 12, Ui.TEXT3, Ui.REGULAR);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(0, Ui.dp(ctx, 28), 0, Ui.dp(ctx, 28));
                    listBox.addView(empty, Ui.matchWrap());
                }
            }
        };
        rebuildHolder[0].run();

        refreshHistoryDialog = rebuildHolder[0];
        historyDialog = Ui.dialog(ctx)
                .setTitle(s(R.string.dm_history_title))
                .setView(root)
                .setPositiveButton(s(R.string.done), null)
                .show();
        historyDialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface dialog) {
                refreshHistoryDialog = null;
                historyDialog = null;
            }
        });
    }

    private void addBrowserRow(LinearLayout parent, final Db.Charge ch, boolean valid, boolean used,
                               boolean outlier, final boolean isLiveRow, boolean fUnit,
                               final List<Db.Charge> mutableList, final Runnable onMutated) {
        addTopHairline(parent);
        LinearLayout row = Ui.horizontal(ctx);
        row.setPadding(Ui.dp(ctx, 4), Ui.dp(ctx, 8), Ui.dp(ctx, 2), Ui.dp(ctx, 8));
        Ui.pressable(row, 8);
        row.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (chargeListener != null) {
                    chargeListener.onSelectCharge(ch.start);
                }
                dismissDialog(historyDialog);
                historyDialog = null;
            }
        });
        if (!isLiveRow) {
            row.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showChargeActionDialog(ch, mutableList, onMutated);
                    return true;
                }
            });
        }

        LinearLayout left = Ui.vertical(ctx);
        LinearLayout top = Ui.horizontal(ctx);
        String dateTxt;
        if (isLiveRow) {
            dateTxt = s(R.string.dm_live);
        } else {
            reusableDate.setTime(ch.start);
            dateTxt = shortChargeFmt.format(reusableDate);
        }
        top.addView(Ui.tabular(Ui.text(ctx, dateTxt, 12.5f, Ui.TEXT, Ui.MEDIUM)), wrap());

        String tagTxt;
        int tagCol;
        if (isLiveRow) {
            tagTxt = s(R.string.dm_live);
            tagCol = Ui.BLUE;
        } else if (ch.excluded) {
            tagTxt = s(R.string.dm_excluded);
            tagCol = Ui.RED;
        } else if (outlier) {
            tagTxt = s(R.string.dm_outlier);
            tagCol = Ui.AMBER;
        } else if (used) {
            tagTxt = s(R.string.dm_used);
            tagCol = Ui.ACCENT;
        } else if (valid) {
            tagTxt = s(R.string.dm_valid);
            tagCol = Ui.TEXT2;
        } else {
            tagTxt = s(R.string.dm_short);
            tagCol = Ui.TEXT3;
        }
        TextView tag = Ui.text(ctx, tagTxt, 9.5f, tagCol, Ui.MEDIUM);
        tag.setPadding(Ui.dp(ctx, 5), Ui.dp(ctx, 1), Ui.dp(ctx, 5), Ui.dp(ctx, 1));
        tag.setBackground(Ui.pill(ctx, 4, (tagCol & 0x00FFFFFF) | 0x24000000));
        LinearLayout.LayoutParams tlp = wrap();
        tlp.setMarginStart(Ui.dp(ctx, 6));
        top.addView(tag, tlp);
        left.addView(top, Ui.matchWrap());

        StringBuilder sub = new StringBuilder();
        sub.append(ch.startLevel).append("→").append(ch.endLevel).append("% · ").append(plugName(ch.plug));
        if (ch.peakW > 0) {
            sub.append(" · ").append(Fmt.num(ch.peakW, 1)).append(" W");
        }
        if (!Double.isNaN(ch.tempC)) {
            sub.append(" · ").append(Fmt.temp(ch.tempC, fUnit));
        }
        TextView subTv = Ui.tabular(Ui.text(ctx, sub.toString(), 10.5f, Ui.TEXT2, Ui.REGULAR));
        subTv.setSingleLine(true);
        subTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams slp = Ui.matchWrap();
        slp.topMargin = Ui.dp(ctx, 2);
        left.addView(subTv, slp);
        row.addView(left, Ui.weight(1f));

        LinearLayout right = Ui.vertical(ctx);
        right.setGravity(Gravity.END);
        int cellScale = lastSnap != null ? Math.max(1, lastSnap.cellScale) : 1;
        String capTxt = ch.capacity > 0 ? Fmt.mah(ch.capacity * cellScale) : "—";
        TextView capTv = Ui.tabular(Ui.text(ctx, capTxt, 11.5f,
                ch.excluded || outlier ? Ui.TEXT3 : valid ? Ui.TEXT : Ui.TEXT3, Ui.MEDIUM));
        if (ch.excluded && ch.capacity > 0) {
            capTv.setPaintFlags(capTv.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        right.addView(capTv, wrap());
        long shownDur = ch.fullMs > 0 ? ch.fullMs : ch.durMs;
        right.addView(Ui.tabular(Ui.text(ctx, Fmt.duration(shownDur), 10, Ui.TEXT3, Ui.REGULAR)), wrap());
        LinearLayout.LayoutParams rlp = wrap();
        rlp.setMarginStart(Ui.dp(ctx, 8));
        row.addView(right, rlp);

        if (!isLiveRow) {
            TextView more = Ui.text(ctx, "⋯", 16, Ui.TEXT2, Ui.MEDIUM);
            more.setGravity(Gravity.CENTER);
            Ui.pressable(more, 14);
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showChargeActionDialog(ch, mutableList, onMutated);
                }
            });
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(Ui.dp(ctx, 32), Ui.dp(ctx, 32));
            mlp.setMarginStart(Ui.dp(ctx, 4));
            row.addView(more, mlp);
        }

        parent.addView(row, Ui.matchWrap());
    }

    private void showChargeActionDialog(final Db.Charge ch, final List<Db.Charge> mutableList,
                                        final Runnable onMutated) {
        if (!isActivityAlive()) {
            return;
        }
        dismissDialog(chargeActionDialog);
        reusableDate.setTime(ch.start);
        String title = shortChargeFmt.format(reusableDate) + " (" + ch.startLevel + "→" + ch.endLevel + "%)";
        int cellScale = lastSnap != null ? Math.max(1, lastSnap.cellScale) : 1;
        boolean fUnit = engine.settings.fahrenheit();
        StringBuilder msg = new StringBuilder();
        msg.append(plugName(ch.plug));
        if (ch.peakW > 0) {
            msg.append(" · ").append(Fmt.num(ch.peakW, 1)).append(" W peak");
        }
        if (ch.capacity > 0) {
            msg.append(" · ").append(Fmt.mah(ch.capacity * cellScale));
        }
        if (!Double.isNaN(ch.tempC)) {
            msg.append(" · ").append(Fmt.temp(ch.tempC, fUnit));
        }
        msg.append("\n\n").append(s(R.string.dm_charge_action_msg));

        AlertDialog.Builder b = Ui.dialog(ctx)
                .setTitle(title)
                .setMessage(msg.toString())
                .setNeutralButton(s(R.string.dm_delete_charge), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        confirmDeleteCharge(ch, mutableList, onMutated);
                    }
                })
                .setNegativeButton(s(R.string.cancel), null);

        if (ch.capacity > 0) {
            b.setPositiveButton(s(ch.excluded ? R.string.dm_include_in_health : R.string.dm_exclude_from_health),
                    new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            boolean nextExcluded = !ch.excluded;
                            engine.setChargeExcluded(ch.start, nextExcluded);
                            ch.excluded = nextExcluded;
                            if (chargeListener != null) {
                                chargeListener.onChargesMutated();
                            }
                            if (onMutated != null) {
                                onMutated.run();
                            }
                        }
                    });
        } else {
            b.setPositiveButton(s(R.string.dm_plot_charge), new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int which) {
                    if (chargeListener != null) {
                        chargeListener.onSelectCharge(ch.start);
                    }
                    dismissDialog(historyDialog);
                    historyDialog = null;
                }
            });
        }
        chargeActionDialog = b.show();
    }

    private void confirmDeleteCharge(final Db.Charge ch, final List<Db.Charge> mutableList, final Runnable onMutated) {
        if (!isActivityAlive()) {
            return;
        }
        dismissDialog(chargeActionDialog);
        chargeActionDialog = Ui.dialog(ctx)
                .setTitle(s(R.string.dm_delete_charge_title))
                .setMessage(s(R.string.dm_delete_charge_confirm))
                .setPositiveButton(s(R.string.dm_delete_charge), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        engine.deleteCharge(ch.start);
                        if (mutableList != null) {
                            mutableList.remove(ch);
                        }
                        if (chargeListener != null) {
                            chargeListener.onChargesMutated();
                        }
                        if (onMutated != null) {
                            onMutated.run();
                        }
                    }
                })
                .setNegativeButton(s(R.string.cancel), null)
                .show();
    }

    // ---------------------------------------------------------------- UI helpers

    private void maybeShowDegradedDialog(Snapshot s) {
        if (degradedPromptShown || !isActivityAlive()) {
            return;
        }
        degradedPromptShown = true;
        dismissDialog(degradedDialog);
        degradedDialog = Ui.dialog(ctx)
                .setTitle(s(R.string.health_degraded_title))
                .setMessage(s(R.string.health_degraded_message, Fmt.pct(s.healthPct, 1)))
                .setPositiveButton(s(R.string.ok), null)
                .show();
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
        show(kpiLbl[i], s(labelRes).toUpperCase(Locale.US));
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
        if (open >= MAX_ACC) {
            open = -1;
            openAcc[activeTab] = -1;
        }
        if (accVisTab == activeTab && accVisOpen == open) {
            return;
        }
        accVisTab = activeTab;
        accVisOpen = open;
        int strokeW = Math.max(1, Ui.dp(ctx, 1));
        for (int i = 0; i < MAX_ACC; i++) {
            accCard[i].setVisibility(View.VISIBLE);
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

    private void addScreenTimeComparisonBlock(LinearLayout parent, CharSequence actualText, CharSequence estText,
                                              int barPct, int barColor, String windowNote) {
        addTopHairline(parent);
        LinearLayout box = Ui.vertical(ctx);
        box.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 7), Ui.dp(ctx, 13), Ui.dp(ctx, 6));

        LinearLayout top = Ui.horizontal(ctx);
        ov1ActualTv = Ui.tabular(Ui.text(ctx, "", 11, Ui.TEXT2, Ui.REGULAR));
        ov1ActualTv.setText(actualText);
        ov1ActualTv.setSingleLine(true);
        ov1ActualTv.setEllipsize(TextUtils.TruncateAt.END);
        top.addView(ov1ActualTv, Ui.weight(1f));

        ov1EstTv = Ui.tabular(Ui.text(ctx, "", 11, Ui.TEXT2, Ui.REGULAR));
        ov1EstTv.setText(estText);
        ov1EstTv.setSingleLine(true);
        ov1EstTv.setEllipsize(TextUtils.TruncateAt.END);
        ov1EstTv.setGravity(Gravity.END);
        LinearLayout.LayoutParams rLp = wrap();
        rLp.setMarginStart(Ui.dp(ctx, 8));
        top.addView(ov1EstTv, rLp);
        box.addView(top, Ui.matchWrap());

        // Single clean accuracy bar colored green/amber/red (no secondary gray bar underneath)
        LinearLayout track = Ui.horizontal(ctx);
        track.setWeightSum(100f);
        track.setBackground(Ui.pill(ctx, 3, Ui.TRACK));
        track.setClipToOutline(true);
        ov1BarFill = new View(ctx);
        ov1BarFill.setBackground(Ui.pill(ctx, 3, barColor));
        ov1BarColor = barColor;
        ov1BarRest = new View(ctx);
        track.addView(ov1BarFill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (float) barPct));
        track.addView(ov1BarRest, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, (float) (100 - barPct)));
        LinearLayout.LayoutParams trLp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Ui.dp(ctx, 5));
        trLp.topMargin = Ui.dp(ctx, 6);
        box.addView(track, trLp);

        ov1NoteTv = Ui.tabular(Ui.text(ctx, windowNote, 10, Ui.TEXT3, Ui.REGULAR));
        ov1NoteTv.setSingleLine(true);
        ov1NoteTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nLp = Ui.matchWrap();
        nLp.topMargin = Ui.dp(ctx, 5);
        box.addView(ov1NoteTv, nLp);

        parent.addView(box, Ui.matchWrap());
    }

    private void updateStBar(int barPct, int barColor) {
        if (ov1BarFill == null || ov1BarRest == null) {
            return;
        }
        LinearLayout.LayoutParams flp = (LinearLayout.LayoutParams) ov1BarFill.getLayoutParams();
        LinearLayout.LayoutParams rlp = (LinearLayout.LayoutParams) ov1BarRest.getLayoutParams();
        if (flp.weight != barPct) {
            flp.weight = barPct;
            rlp.weight = 100 - barPct;
            ov1BarFill.setLayoutParams(flp);
            ov1BarRest.setLayoutParams(rlp);
        }
        if (barColor != ov1BarColor) {
            ov1BarColor = barColor;
            if (ov1BarFill.getBackground() instanceof GradientDrawable) {
                ((GradientDrawable) ov1BarFill.getBackground()).setColor(barColor);
            }
        }
    }

    private TextView addColoredExplainRow(LinearLayout parent, final String label, CharSequence value, int valColor) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, 29));
        int vPad = Ui.dp(ctx, 4);
        r.setPadding(Ui.dp(ctx, 13), vPad, Ui.dp(ctx, 13), vPad);
        TextView lbl = Ui.text(ctx, "", 12, Ui.TEXT2, Ui.REGULAR);
        SpannableString sp = new SpannableString(label + "  ?");
        sp.setSpan(new ForegroundColorSpan(0xFF4C4C56), label.length(), sp.length(),
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        lbl.setText(sp);
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        Ui.pressable(r, 0);
        r.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showExplainMessage(label, screenTimeExplainBody);
            }
        });
        r.addView(lbl, Ui.weight(1f));

        TextView val = Ui.tabular(Ui.text(ctx, "", 12, valColor, Ui.MEDIUM));
        val.setText(value);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        val.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams vlp = wrap();
        vlp.setMarginStart(Ui.dp(ctx, 10));
        r.addView(val, vlp);
        parent.addView(r, Ui.matchWrap());
        return val;
    }

    private void showExplainMessage(String title, String message) {
        if (!isActivityAlive()) {
            return;
        }
        dismissDialog(explainDialog);
        explainDialog = Ui.dialog(ctx)
                .setTitle(title)
                .setMessage(message)
                .setPositiveButton(s(R.string.got_it), null)
                .show();
    }

    private TextView addStatRow(LinearLayout parent, final String label, CharSequence value, boolean compact,
                                final int explainResId) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, compact ? 26.5f : 29f));
        int vPad = Ui.dp(ctx, compact ? 3f : 4f);
        r.setPadding(Ui.dp(ctx, 13), vPad, Ui.dp(ctx, 13), vPad);
        TextView lbl = Ui.text(ctx, "", 12, Ui.TEXT2, Ui.REGULAR);
        if (explainResId != 0) {
            SpannableString sp = new SpannableString(label + "  ?");
            sp.setSpan(new ForegroundColorSpan(0xFF4C4C56), label.length(), sp.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            lbl.setText(sp);
            Ui.pressable(r, 0);
            r.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showExplainDialog(label, explainResId);
                }
            });
        } else {
            lbl.setText(label);
        }
        lbl.setSingleLine(true);
        lbl.setEllipsize(TextUtils.TruncateAt.END);
        r.addView(lbl, Ui.weight(1f));
        TextView val = Ui.tabular(Ui.text(ctx, "", 12, Ui.TEXT, Ui.MEDIUM));
        val.setText(value);
        val.setGravity(Gravity.END);
        val.setSingleLine(true);
        val.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams vlp = wrap();
        vlp.setMarginStart(Ui.dp(ctx, 10));
        r.addView(val, vlp);
        parent.addView(r, Ui.matchWrap());
        return val;
    }

    private TextView addHintBanner(LinearLayout parent, String text, int accentColor) {
        addTopHairline(parent);
        LinearLayout wrapBox = Ui.vertical(ctx);
        wrapBox.setPadding(Ui.dp(ctx, 11), Ui.dp(ctx, 6), Ui.dp(ctx, 11), Ui.dp(ctx, 6));
        TextView tv = Ui.text(ctx, text, 11, accentColor, Ui.REGULAR);
        tv.setPadding(Ui.dp(ctx, 9), Ui.dp(ctx, 6), Ui.dp(ctx, 9), Ui.dp(ctx, 6));
        tv.setBackground(borderedBox(8, (accentColor & 0x00FFFFFF) | 0x15000000,
                (accentColor & 0x00FFFFFF) | 0x42000000));
        wrapBox.addView(tv, Ui.matchWrap());
        parent.addView(wrapBox, Ui.matchWrap());
        return tv;
    }

    private void addNoteRow(LinearLayout parent, String text, int color) {
        addTopHairline(parent);
        TextView note = Ui.text(ctx, text, 11, color, Ui.REGULAR);
        note.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 5), Ui.dp(ctx, 13), Ui.dp(ctx, 5));
        parent.addView(note, Ui.matchWrap());
    }

    private void addBrowseChargesRow(LinearLayout parent, int totalCount) {
        addTopHairline(parent);
        String browseTxt = ctx.getResources().getQuantityString(R.plurals.dm_browse_charges, totalCount, totalCount);
        TextView btn = Ui.text(ctx, browseTxt, 11.5f, Ui.ACCENT, Ui.MEDIUM);
        btn.setGravity(Gravity.CENTER);
        btn.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 7.5f), Ui.dp(ctx, 13), Ui.dp(ctx, 7.5f));
        Ui.pressable(btn, 0);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showChargeHistoryBrowser();
            }
        });
        parent.addView(btn, Ui.matchWrap());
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
        val.setEllipsize(TextUtils.TruncateAt.END);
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
                                 boolean valid, boolean used, boolean outlier, boolean isLiveRow) {
        addTopHairline(parent);
        LinearLayout r = Ui.horizontal(ctx);
        r.setMinimumHeight(Ui.dp(ctx, 29));
        r.setPadding(Ui.dp(ctx, 13), Ui.dp(ctx, 4), Ui.dp(ctx, 8), Ui.dp(ctx, 4));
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
        if (!isLiveRow) {
            r.setOnLongClickListener(new View.OnLongClickListener() {
                @Override
                public boolean onLongClick(View v) {
                    showChargeActionDialog(ch, null, null);
                    return true;
                }
            });
        }
        int dotCol = isLiveRow ? Ui.BLUE
                : ch.excluded ? Ui.RED
                : outlier ? Ui.AMBER
                : used ? Ui.ACCENT
                : valid ? Ui.TEXT2 : Ui.TEXT3;
        View dot = Ui.dot(ctx, 5.5f, dotCol);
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

        int cellScale = lastSnap != null ? Math.max(1, lastSnap.cellScale) : 1;
        String capTxt = ch.capacity > 0 ? Fmt.mah(ch.capacity * cellScale) : "—";
        int capCol = isLiveRow ? Ui.TEXT2
                : ch.excluded ? Ui.RED
                : outlier ? Ui.TEXT3
                : used ? Ui.ACCENT
                : valid ? Ui.TEXT : Ui.TEXT3;
        TextView right = Ui.tabular(Ui.text(ctx, capTxt, 11.5f, capCol, Ui.MEDIUM));
        if (ch.excluded && ch.capacity > 0) {
            right.setPaintFlags(right.getPaintFlags() | Paint.STRIKE_THRU_TEXT_FLAG);
        }
        right.setSingleLine(true);
        r.addView(right, wrap());

        if (!isLiveRow) {
            TextView more = Ui.text(ctx, "⋯", 14, Ui.TEXT3, Ui.MEDIUM);
            more.setGravity(Gravity.CENTER);
            Ui.pressable(more, 12);
            more.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    showChargeActionDialog(ch, null, null);
                }
            });
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(Ui.dp(ctx, 26), Ui.dp(ctx, 24));
            blp.setMarginStart(Ui.dp(ctx, 4));
            r.addView(more, blp);
        }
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

    private String formatTo80(long daysTo80) {
        if (daysTo80 == 0) {
            return s(R.string.reached);
        }
        if (daysTo80 > MAX_PROJECTION_DAYS) {
            return ">" + Fmt.days(MAX_PROJECTION_DAYS);
        }
        return daysTo80 > 0 ? "~" + Fmt.days(daysTo80) : "—";
    }

    private String plugName(int plug) {
        switch (plug) {
            case BatteryManager.BATTERY_PLUGGED_AC:
                return s(R.string.dm_plug_ac);
            case BatteryManager.BATTERY_PLUGGED_USB:
                return "USB";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS:
                return s(R.string.dm_plug_wireless);
            case 8: // BatteryManager.BATTERY_PLUGGED_DOCK, API 33
                return s(R.string.dm_plug_dock);
            default:
                return s(R.string.dm_plug_other);
        }
    }

    private static CharSequence pairMa(String primary, double ma) {
        if ("—".equals(primary) || Double.isNaN(ma)) {
            return primary;
        }
        return pair(primary, Fmt.ma(ma));
    }

    private String formatTempCoeff(Snapshot s, boolean f) {
        if (!s.trendWithTemperature || Double.isNaN(s.trendPerDegree)) {
            return "—";
        }
        return f ? s(R.string.dm_pts_per_f, Fmt.num(s.trendPerDegree / 1.8, 2))
                : s(R.string.dm_pts_per_c, Fmt.num(s.trendPerDegree, 2));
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

    private String formatSlopeYr(double slopePerDay) {
        double yr = slopePerDay * 365.0;
        if (Math.abs(yr) < 0.05) {
            return s(R.string.dm_pts_yr, Fmt.num(0, 1));
        }
        return s(R.string.dm_pts_yr, (yr > 0 ? "+" : "−") + Fmt.num(Math.abs(yr), 1));
    }

    private static String formatSignedDuration(long diffMs) {
        long absMs = Math.abs(diffMs);
        if (Math.round(absMs / 60_000.0) == 0) {
            return "0m";
        }
        return (diffMs > 0 ? "+" : "−") + Fmt.duration(absMs);
    }

    private static CharSequence labelValue(String label, String value) {
        SpannableString t = new SpannableString(label + "  " + value);
        t.setSpan(new ForegroundColorSpan(Ui.TEXT), label.length() + 2, t.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return t;
    }

    private static CharSequence colorLegend(String g0, int c0, String t0, String g1, int c1, String t1) {
        SpannableString sp = new SpannableString(g0 + t0 + g1 + t1);
        int p1 = g0.length() + t0.length();
        sp.setSpan(new ForegroundColorSpan(c0), 0, g0.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sp.setSpan(new ForegroundColorSpan(c1), p1, p1 + g1.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    private static CharSequence colorLegend(String g0, int c0, String t0, String g1, int c1, String t1,
                                            String g2, int c2, String t2) {
        SpannableString sp = new SpannableString(g0 + t0 + g1 + t1 + g2 + t2);
        int p1 = g0.length() + t0.length();
        int p2 = p1 + g1.length() + t1.length();
        sp.setSpan(new ForegroundColorSpan(c0), 0, g0.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sp.setSpan(new ForegroundColorSpan(c1), p1, p1 + g1.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        sp.setSpan(new ForegroundColorSpan(c2), p2, p2 + g2.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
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
