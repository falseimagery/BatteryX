package com.batteryx;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.view.MotionEvent;
import android.view.View;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Custom high-DPI OLED chart view for the dashboard with monotone-safe smooth curves, cached gradient fills,
 * scatter/trend fits, min-max thermal range capsules, and zero-allocation 60fps touch scrubbing.
 */
final class GraphView extends View {
    static final int MODE_LEVEL_24H = 0;
    static final int MODE_DAILY_SOT = 1;
    static final int MODE_HEALTH_TREND = 2;
    static final int MODE_CHARGE_CURVE = 3;
    static final int MODE_THERMAL_24H = 4;
    static final int MODE_THERMAL_RANGE = 5;

    static final int SERIES_W = 0;
    static final int SERIES_MA = 1;
    static final int SERIES_TEMP = 2;

    private static final int[] LEVEL_GRID = {100, 50, 0};

    interface ScrubListener {
        /** Called with a formatted live readout while dragging, or null when touch ends. */
        void onScrub(String readout);
    }

    private final float density;
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint axisPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint linePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint subLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint areaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scrubLinePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint emptyPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path linePath = new Path();
    private final Path areaPath = new Path();
    private final Path subPath = new Path();
    private final RectF rect = new RectF();

    // Reusable per-frame scratch buffers & formatters (zero GC churn during 60fps touch scrubbing)
    private float[] bufX = new float[128];
    private float[] bufY = new float[128];
    private float[] bufY2 = new float[128];
    private float[] bufInX = new float[128];
    private float[] bufInY = new float[128];
    private float[] bufSlope = new float[128];
    private float[] bufTan = new float[128];
    private double[] bufV = new double[128];
    private boolean[] bufB = new boolean[32];
    private final ArrayList<DetailedData.HealthPoint> healthPtsBuf = new ArrayList<>(64);
    private final Date reusableDate = new Date();
    private final StringBuilder scrubSb = new StringBuilder(96);
    private SimpleDateFormat hmFmt;
    private SimpleDateFormat dayFmt;

    // Cached shaders rebuilt only when plot bounds or colors change
    private Shader areaShader;
    private int areaShaderTopCol;
    private int areaShaderBotCol;
    private float areaShaderTop = Float.NaN;
    private float areaShaderBot = Float.NaN;

    private Shader thermalLineShader;
    private float thermalShaderTop = Float.NaN;
    private float thermalShaderBot = Float.NaN;
    private double thermalShaderMinC = Double.NaN;
    private double thermalShaderMaxC = Double.NaN;

    private Shader healthLineShader;
    private Shader healthAreaShader;
    private float healthShaderTop = Float.NaN;
    private float healthShaderBot = Float.NaN;
    private double healthShaderMinY = Double.NaN;
    private double healthShaderMaxY = Double.NaN;
    private boolean healthShaderUnscaled2S;

    private int mode = MODE_LEVEL_24H;
    private int chargeSeries = SERIES_W;
    private int healthRangeDays = 90;
    private boolean fahrenheit;
    private Snapshot snapshot;
    private DetailedData data;
    private int dailyCount = 7;
    private boolean thermal30d;

    // Smart invalidation tracking so unchanged 2-second refreshes skip redundant redraws
    private Object lastSeriesRef;
    private double lastHealthPct = Double.NaN;
    private boolean lastHealthDualCell;
    private int lastHealthCellScale = 1;
    private long lastHealthNowBucket = -1;

    private boolean scrubbing;
    private float scrubX;
    private ScrubListener scrubListener;
    private String lastScrubText;
    private String pendingScrubText;
    private boolean scrubPostPending;
    private final Runnable dispatchScrub = new Runnable() {
        @Override
        public void run() {
            scrubPostPending = false;
            if (scrubListener != null) {
                scrubListener.onScrub(pendingScrubText);
            }
        }
    };

    GraphView(Context context) {
        super(context);
        density = context.getResources().getDisplayMetrics().density;

        gridPaint.setColor(0xFF19191E);
        gridPaint.setStyle(Paint.Style.STROKE);
        gridPaint.setStrokeWidth(dp(1));
        gridPaint.setPathEffect(new DashPathEffect(new float[]{dp(2), dp(3)}, 0));

        axisPaint.setColor(0xFF5C5C64);
        axisPaint.setTextSize(dp(9));
        axisPaint.setTypeface(Ui.REGULAR);
        axisPaint.setFontFeatureSettings("tnum");

        linePaint.setStyle(Paint.Style.STROKE);
        linePaint.setStrokeWidth(dp(2));
        linePaint.setStrokeCap(Paint.Cap.ROUND);
        linePaint.setStrokeJoin(Paint.Join.ROUND);

        subLinePaint.setStyle(Paint.Style.STROKE);
        subLinePaint.setStrokeWidth(dp(1.4f));
        subLinePaint.setStrokeCap(Paint.Cap.ROUND);
        subLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(3), dp(2.5f)}, 0));

        areaPaint.setStyle(Paint.Style.FILL);
        fillPaint.setStyle(Paint.Style.FILL);
        strokePaint.setStyle(Paint.Style.STROKE);

        scrubLinePaint.setColor(0xFF64646C);
        scrubLinePaint.setStyle(Paint.Style.STROKE);
        scrubLinePaint.setStrokeWidth(dp(1));
        scrubLinePaint.setPathEffect(new DashPathEffect(new float[]{dp(2.5f), dp(2.5f)}, 0));

        emptyPaint.setColor(Ui.TEXT3);
        emptyPaint.setTextSize(dp(11.5f));
        emptyPaint.setTextAlign(Paint.Align.CENTER);
        emptyPaint.setTypeface(Ui.REGULAR);
    }

    void setScrubListener(ScrubListener listener) {
        this.scrubListener = listener;
    }

    void configure(int mode, Snapshot snap, DetailedData data, boolean fahrenheit,
                   int dailyCount, int healthRangeDays, int chargeSeries, boolean thermal30d) {
        boolean modeChanged = this.mode != mode;
        boolean cfgChanged = modeChanged
                || this.fahrenheit != fahrenheit
                || this.dailyCount != dailyCount
                || this.healthRangeDays != healthRangeDays
                || this.chargeSeries != chargeSeries
                || this.thermal30d != thermal30d;

        Object newSeriesRef = activeSeriesRef(mode, data, thermal30d);
        boolean dataChanged = newSeriesRef != lastSeriesRef;
        if (!dataChanged && mode == MODE_HEALTH_TREND) {
            double hp = snap != null ? snap.healthPct : Double.NaN;
            boolean dc = snap != null && snap.dualCell;
            int cs = snap != null ? snap.cellScale : 1;
            long nowBucket = data != null ? data.nowWall / 3_600_000L : -1;
            dataChanged = !sameDouble(hp, lastHealthPct)
                    || dc != lastHealthDualCell
                    || cs != lastHealthCellScale
                    || nowBucket != lastHealthNowBucket;
        }

        this.mode = mode;
        this.snapshot = snap;
        this.data = data;
        this.fahrenheit = fahrenheit;
        this.dailyCount = dailyCount;
        this.healthRangeDays = healthRangeDays;
        this.chargeSeries = chargeSeries;
        this.thermal30d = thermal30d;
        if ((modeChanged || cfgChanged || (dataChanged && mode == MODE_CHARGE_CURVE)) && scrubbing) {
            scrubbing = false;
            notifyScrub(null);
        }

        if (cfgChanged || dataChanged) {
            lastSeriesRef = newSeriesRef;
            if (mode == MODE_HEALTH_TREND) {
                lastHealthPct = snap != null ? snap.healthPct : Double.NaN;
                lastHealthDualCell = snap != null && snap.dualCell;
                lastHealthCellScale = snap != null ? snap.cellScale : 1;
                lastHealthNowBucket = data != null ? data.nowWall / 3_600_000L : -1;
            }
            invalidate();
        }
    }

    private static Object activeSeriesRef(int mode, DetailedData d, boolean thermal30d) {
        if (d == null) {
            return null;
        }
        switch (mode) {
            case MODE_LEVEL_24H:
                return d.level24H;
            case MODE_DAILY_SOT:
                return d.daily14D;
            case MODE_HEALTH_TREND:
                return d.healthPoints;
            case MODE_CHARGE_CURVE:
                return d.selectedCurve;
            case MODE_THERMAL_24H:
                return d.temp24H;
            case MODE_THERMAL_RANGE:
                return thermal30d ? d.temp30D : d.temp7D;
            default:
                return null;
        }
    }

    @Override
    public boolean performClick() {
        super.performClick();
        return true;
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        int action = event.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE) {
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(true);
            }
            scrubbing = true;
            scrubX = event.getX();
            invalidate();
            return true;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
            scrubbing = false;
            notifyScrub(null);
            if (action == MotionEvent.ACTION_UP) {
                performClick();
            }
            invalidate();
            return true;
        }
        return super.onTouchEvent(event);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0 || data == null) {
            return;
        }
        switch (mode) {
            case MODE_LEVEL_24H:
                drawLevel24H(canvas, w, h);
                break;
            case MODE_DAILY_SOT:
                drawDailySot(canvas, w, h);
                break;
            case MODE_HEALTH_TREND:
                drawHealthTrend(canvas, w, h);
                break;
            case MODE_CHARGE_CURVE:
                drawChargeCurve(canvas, w, h);
                break;
            case MODE_THERMAL_24H:
                drawThermal24H(canvas, w, h);
                break;
            case MODE_THERMAL_RANGE:
                drawThermalRange(canvas, w, h);
                break;
            default:
                break;
        }
    }

    // ---------------------------------------------------------------- 1. Level 24H

    private void drawLevel24H(Canvas c, int w, int h) {
        List<Db.EventPoint> pts = data.level24H;
        if (pts == null || pts.size() < 2) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_overview_title),
                    getContext().getString(R.string.dm_hint_overview_sub));
            return;
        }
        float padL = dp(28), padR = dp(8), padT = dp(8), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }
        int n = pts.size();
        long t0 = pts.get(0).ts;
        long t1 = pts.get(n - 1).ts;
        long span = Math.max(60_000L, t1 - t0);

        // Background bands for charging and screen-off sleep
        for (int i = 0; i < n - 1; i++) {
            Db.EventPoint a = pts.get(i);
            Db.EventPoint b = pts.get(i + 1);
            float x1 = padL + (float) clamp((double) (a.ts - t0) / span, 0.0, 1.0) * plotW;
            float x2 = padL + (float) clamp((double) (b.ts - t0) / span, 0.0, 1.0) * plotW;
            if (x2 <= x1) {
                continue;
            }
            if (a.plugged != 0) {
                fillPaint.setColor(0x1C2FD98A);
                c.drawRect(x1, padT, x2, padT + plotH, fillPaint);
            } else if (!a.screenOn) {
                fillPaint.setColor(0x1058A6FF);
                c.drawRect(x1, padT, x2, padT + plotH, fillPaint);
            }
        }

        // Gridlines: 100%, 50%, 0%
        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int pct : LEVEL_GRID) {
            float y = padT + (1f - pct / 100f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            c.drawText(Fmt.pct(pct), padL - dp(4), y + dp(3), axisPaint);
        }

        ensureFloatBufs(n);
        float[] xs = bufX;
        float[] ys = bufY;
        for (int i = 0; i < n; i++) {
            Db.EventPoint p = pts.get(i);
            xs[i] = padL + (float) clamp((double) (p.ts - t0) / span, 0.0, 1.0) * plotW;
            ys[i] = padT + (1f - (float) clamp(p.level, 0, 100) / 100f) * plotH;
        }
        buildSmoothPath(linePath, xs, ys, n, padT, padT + plotH);
        areaPath.set(linePath);
        areaPath.lineTo(xs[n - 1], padT + plotH);
        areaPath.lineTo(xs[0], padT + plotH);
        areaPath.close();

        areaPaint.setShader(getAreaShader(padT, padT + plotH, 0x442FD98A, 0x002FD98A));
        c.drawPath(areaPath, areaPaint);
        linePaint.setShader(null);
        linePaint.setColor(Ui.ACCENT);
        c.drawPath(linePath, linePaint);

        // X-axis time ticks
        SimpleDateFormat hm = getHmFormat();
        drawTimeTicks(c, padL, plotW, h - dp(3), t0, t0 + span, hm);

        if (scrubbing) {
            int idx = nearestX(xs, n, scrubX);
            Db.EventPoint p = pts.get(idx);
            drawScrubMarker(c, xs[idx], ys[idx], padT, padT + plotH, Ui.ACCENT);
            String st = p.plugged != 0 ? getContext().getString(R.string.status_charging)
                    : p.screenOn ? getContext().getString(R.string.dm_screen_on)
                    : getContext().getString(R.string.dm_kpi_standby);
            scrubSb.setLength(0);
            reusableDate.setTime(p.ts);
            scrubSb.append(hm.format(reusableDate)).append(" · ").append(Fmt.pct(p.level));
            if (!Double.isNaN(p.ma)) {
                scrubSb.append(" · ").append(Fmt.signedMa(p.ma));
            }
            scrubSb.append(" · ").append(st);
            notifyScrub(scrubSb.toString());
        }
    }

    // ---------------------------------------------------------------- 2. Daily SoT Bars (7D / 14D)

    private void drawDailySot(Canvas c, int w, int h) {
        List<DetailedData.DailyBar> all = data.daily14D;
        if (all == null || all.isEmpty()) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_overview_title),
                    getContext().getString(R.string.dm_hint_overview_sub));
            return;
        }
        int start = Math.max(0, all.size() - dailyCount);
        int n = all.size() - start;
        if (n <= 0) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_overview_title),
                    getContext().getString(R.string.dm_hint_overview_sub));
            return;
        }
        boolean anyData = false;
        double maxHours = 6.0;
        double minRate = Double.MAX_VALUE, maxRate = 0;
        for (int i = 0; i < n; i++) {
            DetailedData.DailyBar b = all.get(start + i);
            if (b.sotHours > 0.01) {
                anyData = true;
            }
            if (b.sotHours > maxHours) {
                maxHours = b.sotHours;
            }
            if (!Double.isNaN(b.drainPctPerHour) && !Double.isInfinite(b.drainPctPerHour)) {
                minRate = Math.min(minRate, b.drainPctPerHour);
                maxRate = Math.max(maxRate, b.drainPctPerHour);
            }
        }
        if (!anyData) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_overview_title),
                    getContext().getString(R.string.dm_hint_overview_sub));
            return;
        }
        maxHours = Math.ceil(maxHours / 2.0) * 2.0;

        float padL = dp(24), padR = dp(8), padT = dp(10), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }

        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i <= 2; i++) {
            double v = maxHours * (2 - i) / 2.0;
            float y = padT + (i / 2f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            c.drawText(Math.round(v) + "h", padL - dp(4), y + dp(3), axisPaint);
        }

        ensureFloatBufs(n);
        ensureBoolBuf(n);
        float[] cx = bufX;
        float[] rateY = bufY;
        boolean[] hasRate = bufB;

        float slot = plotW / n;
        float barW = Math.min(dp(20), slot * 0.56f);
        float r = dp(3.5f);
        double rSpan = Math.max(4.0, (maxRate - minRate) * 1.4);
        double rBase = minRate < Double.MAX_VALUE ? Math.max(0, minRate - rSpan * 0.2) : 0;

        int rateCount = 0;
        axisPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < n; i++) {
            DetailedData.DailyBar b = all.get(start + i);
            cx[i] = padL + i * slot + slot / 2f;
            float bh = (float) clamp(b.sotHours / maxHours, 0.0, 1.0) * plotH;
            float left = cx[i] - barW / 2f;
            float top = padT + plotH - bh;
            boolean isToday = i == n - 1;
            if (bh > 1f) {
                rect.set(left, top, left + barW, padT + plotH);
                fillPaint.setColor(isToday ? Ui.ACCENT : 0xFF1E3F31);
                c.drawRoundRect(rect, r, r, fillPaint);
                strokePaint.setColor(isToday ? Ui.ACCENT : 0xFF2A634A);
                strokePaint.setStrokeWidth(dp(0.8f));
                c.drawRoundRect(rect, r, r, strokePaint);
            }
            if (!Double.isNaN(b.drainPctPerHour) && !Double.isInfinite(b.drainPctPerHour)) {
                hasRate[i] = true;
                rateCount++;
                float norm = (float) clamp((b.drainPctPerHour - rBase) / rSpan, 0.05, 0.95);
                rateY[i] = padT + (1f - norm) * plotH;
            } else {
                hasRate[i] = false;
            }
            if (n <= 7 || (n - 1 - i) % 2 == 0) {
                c.drawText(b.label, cx[i], h - dp(3), axisPaint);
            }
        }

        // Overlay dashed drain %/h line (or dot if only 1 day has a rate)
        if (rateCount >= 2) {
            subPath.reset();
            boolean started = false;
            for (int i = 0; i < n; i++) {
                if (!hasRate[i]) {
                    continue;
                }
                if (!started) {
                    subPath.moveTo(cx[i], rateY[i]);
                    started = true;
                } else {
                    subPath.lineTo(cx[i], rateY[i]);
                }
            }
            subLinePaint.setColor(Ui.AMBER);
            c.drawPath(subPath, subLinePaint);
        } else if (rateCount == 1) {
            fillPaint.setColor(Ui.AMBER);
            for (int i = 0; i < n; i++) {
                if (hasRate[i]) {
                    c.drawCircle(cx[i], rateY[i], dp(2.8f), fillPaint);
                    break;
                }
            }
        }

        if (scrubbing) {
            int idx = nearestX(cx, n, scrubX);
            DetailedData.DailyBar b = all.get(start + idx);
            float dotY = hasRate[idx] ? rateY[idx]
                    : (padT + plotH - (float) clamp(b.sotHours / maxHours, 0.0, 1.0) * plotH);
            drawScrubMarker(c, cx[idx], dotY, padT, padT + plotH, hasRate[idx] ? Ui.AMBER : Ui.ACCENT);
            long ms = Math.round(b.sotHours * 3_600_000.0);
            scrubSb.setLength(0);
            scrubSb.append(b.label).append(" · ").append(Fmt.duration(ms));
            if (!Double.isNaN(b.drainPctPerHour)) {
                scrubSb.append(" · ").append(Fmt.pctPerHour(b.drainPctPerHour, 1));
            }
            notifyScrub(scrubSb.toString());
        }
    }

    // ---------------------------------------------------------------- 3. Health Capacity Trend

    private void drawHealthTrend(Canvas c, int w, int h) {
        List<DetailedData.HealthPoint> all = data.healthPoints;
        healthPtsBuf.clear();
        if (all != null) {
            long cutoff = healthRangeDays > 0 ? data.nowWall - healthRangeDays * 86_400_000L : 0;
            for (int i = 0, sz = all.size(); i < sz; i++) {
                DetailedData.HealthPoint p = all.get(i);
                if (p.ts >= cutoff && !Double.isNaN(p.healthPct) && !Double.isInfinite(p.healthPct)) {
                    healthPtsBuf.add(p);
                }
            }
        }
        int n = healthPtsBuf.size();
        if (n == 0) {
            boolean hasAny = all != null && !all.isEmpty();
            if (hasAny) {
                drawEmpty(c, w, h, getContext().getString(R.string.dm_no_charges_range), null);
            } else {
                drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_health_title),
                        getContext().getString(R.string.dm_hint_health_sub));
            }
            return;
        }

        float padL = dp(28), padR = dp(10), padT = dp(10), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }

        double minY = Double.MAX_VALUE, maxY = -Double.MAX_VALUE;
        for (int i = 0; i < n; i++) {
            double v = healthPtsBuf.get(i).healthPct;
            minY = Math.min(minY, v);
            maxY = Math.max(maxY, v);
        }
        if (snapshot != null && !Double.isNaN(snapshot.healthPct) && !Double.isInfinite(snapshot.healthPct)) {
            minY = Math.min(minY, snapshot.healthPct - 2.5);
            maxY = Math.max(maxY, snapshot.healthPct + 2.5);
        }
        minY = Math.max(0.0, Math.floor((minY - 2) / 5.0) * 5.0);
        maxY = Math.ceil((maxY + 2) / 5.0) * 5.0;
        if (maxY - minY < 10) {
            minY = Math.max(0, minY - 5);
            maxY = minY + 10;
        }

        long tMin = healthPtsBuf.get(0).ts;
        long tMax = Math.max(data.nowWall, healthPtsBuf.get(n - 1).ts);
        long span = Math.max(86_400_000L, tMax - tMin);
        long tStart = tMax - span;

        boolean dualCell = snapshot != null && snapshot.dualCell;
        int cellScale = snapshot != null ? snapshot.cellScale : 1;
        boolean unscaled2S = snapshot != null && !Double.isNaN(snapshot.healthPct)
                ? Calc.healthGrade(snapshot.healthPct, dualCell, cellScale) == Calc.HEALTH_GRADE_UNSCALED_2S
                : (dualCell && cellScale <= 1 && maxY < Calc.DUAL_CELL_UNSCALED_FLOOR_PCT);

        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i <= 2; i++) {
            double v = maxY - (maxY - minY) * i / 2.0;
            float y = padT + (i / 2f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            c.drawText(Fmt.pct((int) Math.round(v)), padL - dp(4), y + dp(3), axisPaint);
        }

        // Subtle 80% degradation threshold line (mirrors Thermal 24H's 40°C reference line)
        if (!unscaled2S && Calc.HEALTH_DEGRADED_PCT >= minY && Calc.HEALTH_DEGRADED_PCT <= maxY) {
            float y80 = yOf(Calc.HEALTH_DEGRADED_PCT, minY, maxY, padT, plotH);
            subLinePaint.setColor(0x73FF5A5F);
            c.drawLine(padL, y80, w - padR, y80, subLinePaint);
            axisPaint.setColor(Ui.RED);
            axisPaint.setTextAlign(Paint.Align.RIGHT);
            float lblY = Math.max(padT + dp(8), y80 - dp(3));
            c.drawText(Fmt.pct((int) Calc.HEALTH_DEGRADED_PCT), w - padR - dp(2), lblY, axisPaint);
            axisPaint.setColor(0xFF5C5C64);
        }

        ensureFloatBufs(n);
        float[] xs = bufX;
        float[] ys = bufY;
        float[] inXs = bufInX;
        float[] inYs = bufInY;
        int inCount = 0;
        for (int i = 0; i < n; i++) {
            DetailedData.HealthPoint p = healthPtsBuf.get(i);
            xs[i] = padL + (float) clamp((double) (p.ts - tStart) / span, 0.0, 1.0) * plotW;
            ys[i] = yOf(p.healthPct, minY, maxY, padT, plotH);
            if (!p.outlier) {
                inXs[inCount] = xs[i];
                inYs[inCount] = ys[i];
                inCount++;
            }
        }

        // Smooth curve + thermal-style vertical gradient fill connecting valid (inlier) dots
        if (inCount >= 2) {
            buildSmoothPath(linePath, inXs, inYs, inCount, padT, padT + plotH);
            areaPath.set(linePath);
            areaPath.lineTo(inXs[inCount - 1], padT + plotH);
            areaPath.lineTo(inXs[0], padT + plotH);
            areaPath.close();

            ensureHealthShaders(padT, padT + plotH, minY, maxY, unscaled2S);
            areaPaint.setShader(healthAreaShader);
            c.drawPath(areaPath, areaPaint);
            areaPaint.setShader(null);

            linePaint.setShader(healthLineShader);
            c.drawPath(linePath, linePaint);
            linePaint.setShader(null);
        }

        // Draw every session dot clearly on top of the curve
        for (int i = 0; i < n; i++) {
            DetailedData.HealthPoint p = healthPtsBuf.get(i);
            if (p.outlier) {
                fillPaint.setColor(Ui.BG);
                c.drawCircle(xs[i], ys[i], dp(3.6f), fillPaint);
                strokePaint.setColor(Ui.RED);
                strokePaint.setStrokeWidth(dp(1.6f));
                c.drawCircle(xs[i], ys[i], dp(3.6f), strokePaint);
            } else {
                fillPaint.setColor(healthPointColor(p.healthPct, dualCell, cellScale));
                c.drawCircle(xs[i], ys[i], dp(3.5f), fillPaint);
                strokePaint.setColor(Ui.BG);
                strokePaint.setStrokeWidth(dp(1.3f));
                c.drawCircle(xs[i], ys[i], dp(3.5f), strokePaint);
            }
        }

        if (n == 1) {
            axisPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText(healthPtsBuf.get(0).dateLabel, clampF(xs[0], padL + dp(18), w - padR - dp(18)), h - dp(3), axisPaint);
        } else {
            SimpleDateFormat df = getDayFormat();
            reusableDate.setTime(tStart);
            String startLbl = df.format(reusableDate);
            reusableDate.setTime(tMax);
            String endLbl = df.format(reusableDate);
            axisPaint.setTextAlign(Paint.Align.LEFT);
            c.drawText(startLbl, padL, h - dp(3), axisPaint);
            if (!startLbl.equals(endLbl)) {
                axisPaint.setTextAlign(Paint.Align.RIGHT);
                c.drawText(endLbl, w - padR, h - dp(3), axisPaint);
            }
        }

        if (scrubbing) {
            int idx = nearestX(xs, n, scrubX);
            DetailedData.HealthPoint p = healthPtsBuf.get(idx);
            int markerCol = p.outlier ? Ui.RED : healthPointColor(p.healthPct, dualCell, cellScale);
            drawScrubMarker(c, xs[idx], ys[idx], padT, padT + plotH, markerCol);
            scrubSb.setLength(0);
            scrubSb.append(p.dateLabel)
                    .append(" · ").append(Fmt.pct(p.healthPct, 1))
                    .append(" (").append(Fmt.mah(p.capacityMah)).append(") · ")
                    .append(p.startLevel).append("→").append(p.endLevel).append("%");
            if (p.outlier) {
                scrubSb.append(" · ").append(getContext().getString(R.string.dm_outlier));
            }
            notifyScrub(scrubSb.toString());
        }
    }

    // ---------------------------------------------------------------- 4. Charge Session Curve

    private void drawChargeCurve(Canvas c, int w, int h) {
        List<Db.ChargeSample> pts = data.selectedCurve;
        if (pts == null || pts.size() < 2) {
            if (data.allCharges.isEmpty()) {
                drawEmpty(c, w, h, getContext().getString(R.string.dm_hint_charges_title),
                        getContext().getString(R.string.dm_hint_charges_sub));
            } else {
                drawEmpty(c, w, h, getContext().getString(R.string.dm_no_curve), null);
            }
            return;
        }
        float padL = (chargeSeries == SERIES_TEMP && fahrenheit) ? dp(34) : dp(30);
        float padR = dp(28), padT = dp(8), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }
        int n = pts.size();
        long t0 = pts.get(0).ts;
        long t1 = pts.get(n - 1).ts;
        long span = Math.max(60_000L, t1 - t0);

        ensureFloatBufs(n);
        ensureDoubleBuf(n);
        double[] vals = bufV;
        double minV = Double.MAX_VALUE, maxV = -Double.MAX_VALUE;
        int validCount = 0;
        for (int i = 0; i < n; i++) {
            Db.ChargeSample p = pts.get(i);
            double v;
            if (chargeSeries == SERIES_W) {
                v = Double.isNaN(p.ma) || p.mv <= 0 ? Double.NaN : Math.max(0, p.ma * p.mv / 1_000_000.0);
            } else if (chargeSeries == SERIES_MA) {
                v = Double.isNaN(p.ma) ? Double.NaN : Math.max(0, p.ma);
            } else {
                v = p.tempC;
            }
            vals[i] = v;
            if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                validCount++;
                minV = Math.min(minV, v);
                maxV = Math.max(maxV, v);
            }
        }
        if (validCount < 2) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_no_curve), null);
            return;
        }

        int color;
        if (chargeSeries == SERIES_W) {
            minV = 0;
            maxV = Math.max(10.0, Math.ceil(maxV / 5.0) * 5.0);
            color = Ui.ACCENT;
        } else if (chargeSeries == SERIES_MA) {
            minV = 0;
            maxV = Math.max(1000.0, Math.ceil(maxV / 1000.0) * 1000.0);
            color = Ui.BLUE;
        } else {
            minV = Math.floor((minV - 2) / 2.0) * 2.0;
            maxV = Math.ceil((maxV + 2) / 2.0) * 2.0;
            if (maxV - minV < 8) {
                maxV = minV + 8;
            }
            color = Ui.AMBER;
        }

        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i <= 2; i++) {
            double v = maxV - (maxV - minV) * i / 2.0;
            float y = padT + (i / 2f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            String lbl;
            if (chargeSeries == SERIES_W) {
                lbl = Math.round(v) + "W";
            } else if (chargeSeries == SERIES_MA) {
                lbl = Fmt.num(v / 1000.0, 1) + "A";
            } else {
                lbl = Fmt.tempLimit(v, fahrenheit);
            }
            c.drawText(lbl, padL - dp(4), y + dp(3), axisPaint);
        }
        // Right axis: 100% / 0%
        axisPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText(Fmt.pct(100), w - padR + dp(3), padT + dp(4), axisPaint);
        c.drawText(Fmt.pct(0), w - padR + dp(3), padT + plotH, axisPaint);

        float[] xs = bufX;
        float[] ys = bufY;
        float[] lys = bufY2;
        for (int i = 0; i < n; i++) {
            Db.ChargeSample p = pts.get(i);
            xs[i] = padL + (float) clamp((double) (p.ts - t0) / span, 0.0, 1.0) * plotW;
            ys[i] = Double.isNaN(vals[i]) || Double.isInfinite(vals[i])
                    ? Float.NaN : yOf(vals[i], minV, maxV, padT, plotH);
            lys[i] = padT + (1f - (float) clamp(p.level, 0, 100) / 100f) * plotH;
        }

        // Dashed Level % overlay
        buildSmoothPath(subPath, xs, lys, n, padT, padT + plotH);
        subLinePaint.setColor(0xA69A9AA2);
        c.drawPath(subPath, subLinePaint);

        // Main series (split across NaN gaps so missing samples never drop to 0)
        areaPaint.setShader(getAreaShader(padT, padT + plotH,
                (color & 0x00FFFFFF) | 0x3D000000, color & 0x00FFFFFF));
        linePaint.setShader(null);
        linePaint.setColor(color);
        int runStart = 0;
        while (runStart < n) {
            while (runStart < n && Float.isNaN(ys[runStart])) {
                runStart++;
            }
            int runEnd = runStart;
            while (runEnd < n && !Float.isNaN(ys[runEnd])) {
                runEnd++;
            }
            int runLen = runEnd - runStart;
            if (runLen >= 2) {
                System.arraycopy(xs, runStart, bufInX, 0, runLen);
                System.arraycopy(ys, runStart, bufInY, 0, runLen);
                buildSmoothPath(linePath, bufInX, bufInY, runLen, padT, padT + plotH);
                areaPath.set(linePath);
                areaPath.lineTo(bufInX[runLen - 1], padT + plotH);
                areaPath.lineTo(bufInX[0], padT + plotH);
                areaPath.close();
                c.drawPath(areaPath, areaPaint);
                c.drawPath(linePath, linePaint);
            } else if (runLen == 1) {
                fillPaint.setColor(color);
                c.drawCircle(xs[runStart], ys[runStart], dp(2.2f), fillPaint);
            }
            runStart = runEnd;
        }

        // X-axis elapsed minutes
        long totMin = Math.max(1, Math.round(span / 60_000.0));
        axisPaint.setTextAlign(Paint.Align.LEFT);
        c.drawText("0m", padL, h - dp(3), axisPaint);
        if (totMin >= 2) {
            axisPaint.setTextAlign(Paint.Align.CENTER);
            c.drawText((totMin / 2) + "m", padL + plotW / 2f, h - dp(3), axisPaint);
        }
        axisPaint.setTextAlign(Paint.Align.RIGHT);
        c.drawText(totMin + "m", w - padR, h - dp(3), axisPaint);

        if (scrubbing) {
            int idx = nearestX(xs, n, scrubX);
            Db.ChargeSample p = pts.get(idx);
            float markerY = Float.isNaN(ys[idx]) ? lys[idx] : ys[idx];
            drawScrubMarker(c, xs[idx], markerY, padT, padT + plotH, color);
            long elapsedMin = Math.max(0, Math.round((p.ts - t0) / 60_000.0));
            double watts = Double.isNaN(p.ma) || p.mv <= 0 ? Double.NaN : p.ma * p.mv / 1_000_000.0;
            scrubSb.setLength(0);
            scrubSb.append(elapsedMin).append("m · ").append(Fmt.pct(p.level));
            if (chargeSeries == SERIES_MA) {
                if (!Double.isNaN(p.ma)) {
                    scrubSb.append(" · ").append(Fmt.signedMa(p.ma));
                }
                if (!Double.isNaN(p.tempC)) {
                    scrubSb.append(" · ").append(Fmt.temp(p.tempC, fahrenheit));
                }
            } else if (chargeSeries == SERIES_TEMP) {
                if (!Double.isNaN(p.tempC)) {
                    scrubSb.append(" · ").append(Fmt.temp(p.tempC, fahrenheit));
                }
                if (!Double.isNaN(watts)) {
                    scrubSb.append(" · ").append(Fmt.signedWatts(watts));
                }
            } else {
                if (!Double.isNaN(watts)) {
                    scrubSb.append(" · ").append(Fmt.signedWatts(watts));
                }
                if (!Double.isNaN(p.tempC)) {
                    scrubSb.append(" · ").append(Fmt.temp(p.tempC, fahrenheit));
                }
            }
            notifyScrub(scrubSb.toString());
        }
    }

    // ---------------------------------------------------------------- 5. Thermal 24H

    private void drawThermal24H(Canvas c, int w, int h) {
        List<Db.TempSample> pts = data.temp24H;
        if (pts == null || pts.size() < 2) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_collecting), null);
            return;
        }
        float padL = fahrenheit ? dp(34) : dp(30);
        float padR = dp(8), padT = dp(8), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }
        int n = pts.size();
        long t0 = pts.get(0).ts;
        long t1 = pts.get(n - 1).ts;
        long span = Math.max(60_000L, t1 - t0);

        double minC = 22.0, maxC = 44.0;
        double peakTemp = Double.NaN;
        for (int i = 0; i < n; i++) {
            double tc = pts.get(i).tempC;
            if (!Double.isNaN(tc) && !Double.isInfinite(tc)) {
                minC = Math.min(minC, Math.floor(tc - 2));
                maxC = Math.max(maxC, Math.ceil(tc + 2));
                peakTemp = Double.isNaN(peakTemp) ? tc : Math.max(peakTemp, tc);
            }
        }

        // Warm 40C threshold line
        if (40.0 >= minC && 40.0 <= maxC) {
            float y40 = yOf(40.0, minC, maxC, padT, plotH);
            subLinePaint.setColor(0x78FFB340);
            c.drawLine(padL, y40, w - padR, y40, subLinePaint);
            axisPaint.setColor(Ui.AMBER);
            axisPaint.setTextAlign(Paint.Align.RIGHT);
            float lblY = Math.max(padT + dp(8), y40 - dp(3));
            c.drawText(Fmt.tempLimit(40.0, fahrenheit), w - padR - dp(2), lblY, axisPaint);
            axisPaint.setColor(0xFF5C5C64);
        }

        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i <= 2; i++) {
            double v = maxC - (maxC - minC) * i / 2.0;
            float y = padT + (i / 2f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            c.drawText(Fmt.tempLimit(v, fahrenheit), padL - dp(4), y + dp(3), axisPaint);
        }

        ensureFloatBufs(n);
        float[] xs = bufX;
        float[] ys = bufY;
        for (int i = 0; i < n; i++) {
            Db.TempSample p = pts.get(i);
            xs[i] = padL + (float) clamp((double) (p.ts - t0) / span, 0.0, 1.0) * plotW;
            double tc = Double.isNaN(p.tempC) || Double.isInfinite(p.tempC) ? minC : p.tempC;
            ys[i] = yOf(tc, minC, maxC, padT, plotH);
        }
        buildSmoothPath(linePath, xs, ys, n, padT, padT + plotH);
        areaPath.set(linePath);
        areaPath.lineTo(xs[n - 1], padT + plotH);
        areaPath.lineTo(xs[0], padT + plotH);
        areaPath.close();

        int topAreaCol = !Double.isNaN(peakTemp) && peakTemp >= 40.0 ? 0x38FF5A5F
                : !Double.isNaN(peakTemp) && peakTemp >= 35.0 ? 0x38FFB340 : 0x332FD98A;
        areaPaint.setShader(getAreaShader(padT, padT + plotH, topAreaCol, 0x002FD98A));
        c.drawPath(areaPath, areaPaint);

        linePaint.setShader(getThermalLineShader(padT, padT + plotH, minC, maxC));
        c.drawPath(linePath, linePaint);
        linePaint.setShader(null);

        SimpleDateFormat hm = getHmFormat();
        drawTimeTicks(c, padL, plotW, h - dp(3), t0, t0 + span, hm);

        if (scrubbing) {
            int idx = nearestX(xs, n, scrubX);
            Db.TempSample p = pts.get(idx);
            int dotCol = p.tempC >= 40 ? Ui.RED : p.tempC >= 35 ? Ui.AMBER : Ui.ACCENT;
            drawScrubMarker(c, xs[idx], ys[idx], padT, padT + plotH, dotCol);
            scrubSb.setLength(0);
            reusableDate.setTime(p.ts);
            scrubSb.append(hm.format(reusableDate)).append(" · ").append(Fmt.temp(p.tempC, fahrenheit));
            notifyScrub(scrubSb.toString());
        }
    }

    // ---------------------------------------------------------------- 6. Thermal Range (7D / 30D)

    private void drawThermalRange(Canvas c, int w, int h) {
        List<DetailedData.TempBucket> list = thermal30d ? data.temp30D : data.temp7D;
        if (list == null || list.isEmpty()) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_collecting), null);
            return;
        }
        boolean any = false;
        double minC = 22.0, maxC = 44.0;
        int n = list.size();
        for (int i = 0; i < n; i++) {
            DetailedData.TempBucket b = list.get(i);
            if (!Double.isNaN(b.avgC) && !Double.isNaN(b.minC) && !Double.isNaN(b.maxC)) {
                any = true;
                minC = Math.min(minC, Math.floor(b.minC - 2));
                maxC = Math.max(maxC, Math.ceil(b.maxC + 2));
            }
        }
        if (!any) {
            drawEmpty(c, w, h, getContext().getString(R.string.dm_collecting), null);
            return;
        }
        float padL = fahrenheit ? dp(34) : dp(30);
        float padR = dp(8), padT = dp(10), padB = dp(16);
        float plotW = w - padL - padR;
        float plotH = h - padT - padB;
        if (plotW <= 0 || plotH <= 0) {
            return;
        }

        if (40.0 >= minC && 40.0 <= maxC) {
            float y40 = yOf(40.0, minC, maxC, padT, plotH);
            subLinePaint.setColor(0x78FFB340);
            c.drawLine(padL, y40, w - padR, y40, subLinePaint);
        }

        axisPaint.setTextAlign(Paint.Align.RIGHT);
        for (int i = 0; i <= 2; i++) {
            double v = maxC - (maxC - minC) * i / 2.0;
            float y = padT + (i / 2f) * plotH;
            c.drawLine(padL, y, w - padR, y, gridPaint);
            c.drawText(Fmt.tempLimit(v, fahrenheit), padL - dp(4), y + dp(3), axisPaint);
        }

        ensureFloatBufs(n);
        ensureBoolBuf(n);
        float[] cx = bufX;
        float[] avgY = bufY;
        boolean[] valid = bufB;

        float slot = plotW / n;
        float capW = Math.min(dp(18), slot * 0.36f);
        float minCapH = dp(4);
        float plotBot = padT + plotH;

        linePath.reset();
        boolean started = false;
        axisPaint.setTextAlign(Paint.Align.CENTER);
        for (int i = 0; i < n; i++) {
            DetailedData.TempBucket b = list.get(i);
            cx[i] = padL + i * slot + slot / 2f;
            c.drawText(b.label, cx[i], h - dp(3), axisPaint);
            if (Double.isNaN(b.avgC) || Double.isNaN(b.minC) || Double.isNaN(b.maxC)) {
                valid[i] = false;
                continue;
            }
            valid[i] = true;
            float yTop = yOf(b.maxC, minC, maxC, padT, plotH);
            float yBot = yOf(b.minC, minC, maxC, padT, plotH);
            if (yBot - yTop < minCapH) {
                float mid = (yTop + yBot) * 0.5f;
                yTop = Math.max(padT, mid - minCapH * 0.5f);
                yBot = Math.min(plotBot, yTop + minCapH);
                yTop = Math.max(padT, yBot - minCapH);
            }
            avgY[i] = yOf(b.avgC, minC, maxC, padT, plotH);
            int col = b.maxC >= 43 ? Ui.RED : b.maxC >= 40 ? Ui.AMBER : Ui.ACCENT;
            rect.set(cx[i] - capW / 2f, yTop, cx[i] + capW / 2f, yBot);
            fillPaint.setColor((col & 0x00FFFFFF) | 0x38000000);
            c.drawRoundRect(rect, dp(5), dp(5), fillPaint);
            strokePaint.setColor(col);
            strokePaint.setStrokeWidth(dp(1));
            c.drawRoundRect(rect, dp(5), dp(5), strokePaint);
            if (!started) {
                linePath.moveTo(cx[i], avgY[i]);
                started = true;
            } else {
                linePath.lineTo(cx[i], avgY[i]);
            }
        }
        if (started) {
            linePaint.setShader(null);
            linePaint.setColor(0x99F5F5F7);
            linePaint.setStrokeWidth(dp(1.4f));
            c.drawPath(linePath, linePaint);
            linePaint.setStrokeWidth(dp(2));
        }
        fillPaint.setColor(Ui.TEXT);
        for (int i = 0; i < n; i++) {
            if (valid[i]) {
                c.drawCircle(cx[i], avgY[i], dp(3), fillPaint);
            }
        }

        if (scrubbing) {
            int idx = nearestX(cx, n, scrubX);
            DetailedData.TempBucket b = list.get(idx);
            if (valid[idx]) {
                drawScrubMarker(c, cx[idx], avgY[idx], padT, plotBot, Ui.TEXT);
                scrubSb.setLength(0);
                scrubSb.append(b.label).append(" · ").append(getContext().getString(R.string.temp_avg))
                        .append(' ').append(Fmt.temp(b.avgC, fahrenheit))
                        .append(" · ").append(Fmt.temp(b.minC, fahrenheit))
                        .append('–').append(Fmt.temp(b.maxC, fahrenheit));
                notifyScrub(scrubSb.toString());
            } else {
                c.drawLine(cx[idx], padT, cx[idx], plotBot, scrubLinePaint);
                scrubSb.setLength(0);
                scrubSb.append(b.label).append(" · —");
                notifyScrub(scrubSb.toString());
            }
        }
    }

    // ---------------------------------------------------------------- shader & buffer caches

    private SimpleDateFormat getHmFormat() {
        if (hmFmt == null) {
            hmFmt = new SimpleDateFormat("HH:mm", Locale.US);
        }
        return hmFmt;
    }

    private SimpleDateFormat getDayFormat() {
        if (dayFmt == null) {
            dayFmt = new SimpleDateFormat("MMM d", Locale.US);
        }
        return dayFmt;
    }

    private Shader getAreaShader(float top, float bot, int topColor, int botColor) {
        if (areaShader == null || areaShaderTop != top || areaShaderBot != bot
                || areaShaderTopCol != topColor || areaShaderBotCol != botColor) {
            areaShaderTop = top;
            areaShaderBot = bot;
            areaShaderTopCol = topColor;
            areaShaderBotCol = botColor;
            areaShader = new LinearGradient(0, top, 0, bot, topColor, botColor, Shader.TileMode.CLAMP);
        }
        return areaShader;
    }

    /**
     * Exact-RGB vertical thermal gradient aligned with the 24H legend and scrub dot:
     * green (<35°C), amber (35–40°C), red (>=40°C).
     */
    private Shader getThermalLineShader(float top, float bot, double minC, double maxC) {
        if (thermalLineShader == null || thermalShaderTop != top || thermalShaderBot != bot
                || thermalShaderMinC != minC || thermalShaderMaxC != maxC) {
            thermalShaderTop = top;
            thermalShaderBot = bot;
            thermalShaderMinC = minC;
            thermalShaderMaxC = maxC;
            double[] stopTemps = new double[5];
            int count = 0;
            stopTemps[count++] = maxC;
            double[] thresholds = {40.0, 37.5, 35.0};
            for (int i = 0; i < thresholds.length; i++) {
                double th = thresholds[i];
                if (th < maxC - 0.05 && th > minC + 0.05) {
                    stopTemps[count++] = th;
                }
            }
            stopTemps[count++] = minC;
            int[] cols = new int[count];
            float[] stops = new float[count];
            double span = Math.max(1e-6, maxC - minC);
            for (int i = 0; i < count; i++) {
                double tc = stopTemps[i];
                stops[i] = (float) clamp((maxC - tc) / span, 0.0, 1.0);
                cols[i] = thermalRampColor(tc);
            }
            thermalLineShader = new LinearGradient(0, top, 0, bot, cols, stops, Shader.TileMode.CLAMP);
        }
        return thermalLineShader;
    }

    private static int thermalRampColor(double c) {
        if (c >= 40.0) {
            return Ui.RED;
        }
        if (c >= 37.5) {
            return mixColor(Ui.AMBER, Ui.RED, (c - 37.5) / 2.5);
        }
        if (c > 35.0) {
            return mixColor(Ui.ACCENT, Ui.AMBER, (c - 35.0) / 2.5);
        }
        return Ui.ACCENT;
    }

    /**
     * Rebuilds cached vertical health line & area shaders (green >=86%, amber ~82.5%, red <=79%) only when plot
     * bounds or Y-axis range change. Uses exact RGB interpolation at [maxY, minY] so healthy-only charts stay pure
     * green with zero false amber/red tint at the bottom.
     */
    private void ensureHealthShaders(float top, float bot, double minY, double maxY, boolean unscaled2S) {
        if (healthLineShader != null && healthAreaShader != null
                && healthShaderTop == top && healthShaderBot == bot
                && healthShaderMinY == minY && healthShaderMaxY == maxY
                && healthShaderUnscaled2S == unscaled2S) {
            return;
        }
        healthShaderTop = top;
        healthShaderBot = bot;
        healthShaderMinY = minY;
        healthShaderMaxY = maxY;
        healthShaderUnscaled2S = unscaled2S;

        if (unscaled2S) {
            healthLineShader = new LinearGradient(0, top, 0, bot, Ui.AMBER, Ui.AMBER, Shader.TileMode.CLAMP);
            healthAreaShader = new LinearGradient(0, top, 0, bot,
                    (Ui.AMBER & 0x00FFFFFF) | 0x4D000000, Ui.AMBER & 0x00FFFFFF, Shader.TileMode.CLAMP);
            return;
        }

        double[] stopPcts = new double[5];
        int count = 0;
        stopPcts[count++] = maxY;
        double[] thresholds = {86.0, 82.5, 79.0};
        for (int i = 0; i < thresholds.length; i++) {
            double th = thresholds[i];
            if (th < maxY - 0.05 && th > minY + 0.05) {
                stopPcts[count++] = th;
            }
        }
        stopPcts[count++] = minY;

        int[] lineCols = new int[count];
        int[] areaCols = new int[count];
        float[] stops = new float[count];
        double ySpan = Math.max(1e-6, maxY - minY);
        for (int i = 0; i < count; i++) {
            double pct = stopPcts[i];
            float t = (float) clamp((maxY - pct) / ySpan, 0.0, 1.0);
            stops[i] = t;
            int rgb = healthRampColor(pct);
            lineCols[i] = rgb;
            int alpha = t >= 1f ? 0 : Math.min(255, Math.max(0,
                    (int) Math.round(255.0 * 0.34 * Math.pow(1.0 - t, 0.85))));
            areaCols[i] = (rgb & 0x00FFFFFF) | (alpha << 24);
        }
        healthLineShader = new LinearGradient(0, top, 0, bot, lineCols, stops, Shader.TileMode.CLAMP);
        healthAreaShader = new LinearGradient(0, top, 0, bot, areaCols, stops, Shader.TileMode.CLAMP);
    }

    private static int healthRampColor(double pct) {
        if (pct >= 86.0) {
            return Ui.ACCENT;
        }
        if (pct >= 82.5) {
            return mixColor(Ui.AMBER, Ui.ACCENT, (pct - 82.5) / 3.5);
        }
        if (pct > 79.0) {
            return mixColor(Ui.RED, Ui.AMBER, (pct - 79.0) / 3.5);
        }
        return Ui.RED;
    }

    private static int mixColor(int a, int b, double f) {
        double t = clamp(f, 0.0, 1.0);
        int ar = (a >> 16) & 0xFF, ag = (a >> 8) & 0xFF, ab = a & 0xFF;
        int br = (b >> 16) & 0xFF, bg = (b >> 8) & 0xFF, bb = b & 0xFF;
        int r = (int) Math.round(ar + (br - ar) * t);
        int g = (int) Math.round(ag + (bg - ag) * t);
        int bl = (int) Math.round(ab + (bb - ab) * t);
        return 0xFF000000 | (r << 16) | (g << 8) | bl;
    }

    private static int healthPointColor(double healthPct, boolean dualCell, int cellScale) {
        switch (Calc.healthGrade(healthPct, dualCell, cellScale)) {
            case Calc.HEALTH_GRADE_GOOD:
                return Ui.ACCENT;
            case Calc.HEALTH_GRADE_FAIR:
            case Calc.HEALTH_GRADE_UNSCALED_2S:
                return Ui.AMBER;
            case Calc.HEALTH_GRADE_DEGRADED:
                return Ui.RED;
            default:
                return Ui.ACCENT;
        }
    }

    private void ensureFloatBufs(int n) {
        if (bufX.length < n) {
            int cap = Math.max(n, bufX.length * 2);
            bufX = new float[cap];
            bufY = new float[cap];
            bufY2 = new float[cap];
            bufInX = new float[cap];
            bufInY = new float[cap];
            bufSlope = new float[cap];
            bufTan = new float[cap];
        }
    }

    private void ensureDoubleBuf(int n) {
        if (bufV.length < n) {
            bufV = new double[Math.max(n, bufV.length * 2)];
        }
    }

    private void ensureBoolBuf(int n) {
        if (bufB.length < n) {
            bufB = new boolean[Math.max(n, bufB.length * 2)];
        }
    }

    // ---------------------------------------------------------------- drawing utilities

    private void drawEmpty(Canvas c, int w, int h, String title, String subtitle) {
        if (subtitle == null || subtitle.isEmpty()) {
            emptyPaint.setColor(Ui.TEXT3);
            emptyPaint.setTextSize(dp(11.5f));
            c.drawText(title, w / 2f, h / 2f + dp(4), emptyPaint);
            return;
        }
        emptyPaint.setColor(Ui.TEXT);
        emptyPaint.setTextSize(dp(11.5f));
        c.drawText(title, w / 2f, h / 2f - dp(6), emptyPaint);
        emptyPaint.setColor(Ui.TEXT3);
        emptyPaint.setTextSize(dp(10f));
        c.drawText(subtitle, w / 2f, h / 2f + dp(11), emptyPaint);
    }

    private void drawTimeTicks(Canvas c, float padL, float plotW, float y, long t0, long t1, SimpleDateFormat fmt) {
        axisPaint.setTextAlign(Paint.Align.LEFT);
        reusableDate.setTime(t0);
        c.drawText(fmt.format(reusableDate), padL, y, axisPaint);
        axisPaint.setTextAlign(Paint.Align.CENTER);
        reusableDate.setTime(t0 + (t1 - t0) / 2L);
        c.drawText(fmt.format(reusableDate), padL + plotW / 2f, y, axisPaint);
        axisPaint.setTextAlign(Paint.Align.RIGHT);
        reusableDate.setTime(t1);
        c.drawText(fmt.format(reusableDate), padL + plotW, y, axisPaint);
    }

    private void drawScrubMarker(Canvas c, float x, float y, float top, float bottom, int color) {
        c.drawLine(x, top, x, bottom, scrubLinePaint);
        fillPaint.setColor(Ui.BG);
        c.drawCircle(x, y, dp(4.2f), fillPaint);
        strokePaint.setColor(color);
        strokePaint.setStrokeWidth(dp(2));
        c.drawCircle(x, y, dp(4.2f), strokePaint);
    }

    @Override
    protected void onDetachedFromWindow() {
        boolean wasScrubbing = scrubbing;
        removeCallbacks(dispatchScrub);
        scrubPostPending = false;
        scrubbing = false;
        lastScrubText = null;
        pendingScrubText = null;
        if (wasScrubbing && scrubListener != null) {
            scrubListener.onScrub(null);
        }
        super.onDetachedFromWindow();
    }

    private void notifyScrub(String text) {
        if (scrubListener == null) {
            return;
        }
        if (text == null ? lastScrubText == null : text.equals(lastScrubText)) {
            return;
        }
        lastScrubText = text;
        pendingScrubText = text;
        if (!scrubPostPending) {
            scrubPostPending = true;
            post(dispatchScrub);
        }
    }

    /**
     * Builds a monotone-safe cubic Hermite path (Fritsch-Carlson clamping) so non-uniform timestamps never
     * produce backward loops and sharp transitions never overshoot outside [minY, maxY]. Zero allocations.
     */
    private void buildSmoothPath(Path p, float[] xs, float[] ys, int n, float minY, float maxY) {
        p.reset();
        if (n <= 0) {
            return;
        }
        p.moveTo(xs[0], ys[0]);
        if (n == 1) {
            return;
        }
        if (n == 2) {
            p.lineTo(xs[1], ys[1]);
            return;
        }
        float[] m = bufSlope;
        float[] t = bufTan;
        for (int i = 0; i < n - 1; i++) {
            float dx = xs[i + 1] - xs[i];
            m[i] = dx > 1e-3f ? (ys[i + 1] - ys[i]) / dx : 0f;
        }
        t[0] = m[0];
        t[n - 1] = m[n - 2];
        for (int i = 1; i < n - 1; i++) {
            float m0 = m[i - 1];
            float m1 = m[i];
            if (m0 * m1 <= 0f) {
                t[i] = 0f;
            } else {
                float avg = 0.5f * (m0 + m1);
                float maxAbs = 3f * Math.min(Math.abs(m0), Math.abs(m1));
                t[i] = Math.max(-maxAbs, Math.min(maxAbs, avg));
            }
        }
        for (int i = 0; i < n - 1; i++) {
            float x1 = xs[i], y1 = ys[i];
            float x2 = xs[i + 1], y2 = ys[i + 1];
            float dx = x2 - x1;
            if (dx <= 1e-3f) {
                p.lineTo(x2, y2);
                continue;
            }
            float step = dx / 3f;
            float cp1x = x1 + step;
            float cp1y = clampF(y1 + t[i] * step, minY, maxY);
            float cp2x = x2 - step;
            float cp2y = clampF(y2 - t[i + 1] * step, minY, maxY);
            p.cubicTo(cp1x, cp1y, cp2x, cp2y, x2, y2);
        }
    }

    private static int nearestX(float[] xs, int n, float targetX) {
        if (n <= 1) {
            return 0;
        }
        int best = 0;
        float bestDist = Math.abs(xs[0] - targetX);
        for (int i = 1; i < n; i++) {
            float d = Math.abs(xs[i] - targetX);
            if (d < bestDist) {
                bestDist = d;
                best = i;
            }
        }
        return best;
    }

    private static float yOf(double val, double min, double max, float padT, float plotH) {
        if (Double.isNaN(val) || Double.isInfinite(val)) {
            return padT + plotH;
        }
        double norm = clamp((val - min) / Math.max(1e-6, max - min), 0.0, 1.0);
        return padT + (float) (1.0 - norm) * plotH;
    }

    private static double clamp(double v, double lo, double hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static float clampF(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private static boolean sameDouble(double a, double b) {
        return (Double.isNaN(a) && Double.isNaN(b)) || Double.doubleToLongBits(a) == Double.doubleToLongBits(b);
    }

    private float dp(float v) {
        return v * density;
    }
}
