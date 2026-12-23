package com.batteryx;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * Measures one charge, free of Android services so unit tests and simulations drive the exact code the service runs.
 *
 * <p>Current is integrated with its sign, so a dip while plugged in counts against the charge. The battery's size is
 * read from two separate parts:
 * <ul>
 *   <li><b>mAh per displayed %</b>, only between moments the displayed level steps up. At a step the true charge is
 *       known, where a plug-in or unplug moment can be anywhere inside its whole percent. A stretch that wasn't
 *       measured (a gap, a restart, a hold the phone slept through) ends the run: neither its mAh nor its % count, so
 *       nothing has to be guessed.</li>
 *   <li><b>the charge after 100%</b> ({@link #tailMah}), from the moment 100% shows until the current really stops.
 *       Android's FULL status isn't used for that: some phones report it while the battery is still filling.</li>
 * </ul>
 * {@link Reserve} puts the two together.
 */
final class ChargeMeter {
    /** An interval without a reading longer than this is unmeasured. */
    static final long MAX_TICK_GAP_MS = 10_000L;
    /** Longest gap whose charge is taken from the hardware CHARGE_COUNTER (1 hour); for the charged total only. */
    static final long MAX_CC_GAP_FILL_MS = 3_600_000L;
    /** Per-tick current clamp (35 A) guarding against single-tick HAL glitches while allowing 120–150 W 1S charging. */
    static final long MAX_CHARGE_CURRENT_UA = 35_000_000L;
    /** Mid-session CHARGE_COUNTER drop (mAh) that marks the counter unreliable for this session. */
    static final double CC_DROP_THRESHOLD_MAH = 200.0;
    /** Bypass / hold detection thresholds: below 95%, |I| < 50 mA, |dLevel/dt| < 0.05 %/min for >= 30 ticks. */
    static final double BYPASS_CURRENT_MA = 50.0;
    static final double BYPASS_RATE_PCT_PER_MIN = 0.05;
    static final int BYPASS_MIN_TICKS = 30;
    static final int BYPASS_MAX_LEVEL = 95;
    /** Minimum % between level steps for a capacity estimate. */
    static final int MIN_DELTA_PCT = 5;

    /** Charging has ended once the current stays below this (mA) for {@link #END_HOLD_MS} at 100%. */
    static final double END_MA = 50.0;
    /** Once Android also says FULL, below this share of the design capacity per hour is enough (100 mA on 5,000 mAh). */
    static final double END_FULL_RATE = 0.02;
    static final long END_HOLD_MS = 5 * 60_000L;
    /** Unplugged this soon into the low-current stretch, the charge still counts as complete. */
    private static final long END_UNPLUG_HOLD_MS = 60_000L;
    /**
     * A small current that tapered down from a higher rate and then sits truly flat isn't a battery filling up
     * but the sensor's DC offset: under this share of design per hour (250 mA on 5,000 mAh), holding steady
     * across both 15-minute halves of a 30-minute window after having tapered from >= 1.8× that current.
     */
    private static final double FLAT_RATE = 0.05;
    private static final double FLAT_BAND_SHARE = 0.08;
    private static final double FLAT_MIN_TOL_MA = 10.0;
    private static final double FLAT_HALF_TOL_SHARE = 0.03;
    private static final double FLAT_HALF_MIN_TOL_MA = 4.0;
    private static final double FLAT_TAPER_RATIO = 1.8;
    private static final long FLAT_WINDOW_MS = 30 * 60_000L;
    /** Longest time measured at 100% when current is stuck high or sensorless (3 h). */
    static final long END_TIMEOUT_MS = 3 * 3_600_000L;
    /** Extended timeout at 100% for genuine slow-USB / Adaptive tapers that are actively low or falling (6 h). */
    static final long END_SLOW_TIMEOUT_MS = 6 * 3_600_000L;
    private static final double END_EMA_TAU_MS = 30_000.0;
    private static final double FLAT_EMA_TAU_MS = 60_000.0;
    /** Design capacity assumed for the end-of-charge limit when the phone doesn't report one (mAh). */
    private static final double FALLBACK_DESIGN_MAH = 5000.0;

    /** Plausible mAh per 100 displayed %, relative to design, before another source is tried. */
    private static final double MIN_BAND = 0.30;
    private static final double MAX_BAND = 1.25;

    /** Where a session's mAh per displayed % came from. */
    static final int SOURCE_NONE = 0;
    static final int SOURCE_CURRENT = 1;
    static final int SOURCE_COUNTER = 2;
    static final int SOURCE_EXTRAPOLATED = 3;

    /** How a session ended. */
    static final String END_BELOW_100 = "unplugged_below_100";
    static final String END_AT_100 = "unplugged_at_100";
    static final String END_TAPER = "current_stopped";
    static final String END_FLAT = "current_flat";
    static final String END_TIMEOUT = "timeout";

    /** What one session says about the battery, in current-sensor space. */
    static final class Result {
        /** mAh per 100 displayed % from the current sensor alone, or -1. */
        double currentMah = -1;
        /** The same from the hardware CHARGE_COUNTER, or -1 when it isn't trusted or didn't span 5%. */
        double counterMah = -1;
        /** The value used (from {@link #source}), or -1 when nothing plausible was measured. */
        double displayMah = -1;
        int source = SOURCE_NONE;
        /** Displayed % the value rests on. */
        int measuredPct;
        /** mAh taken after 100% first showed, or -1 when that part wasn't measured. */
        double tailMah = -1;
        /** The current was seen to stop, so tailMah is the whole charge after 100%. */
        boolean complete;
        /** How the session ended (one of {@code END_*}), or null before finish. */
        String endReason;
    }

    /** Net charge across the session (mA·s), gap fills included, and the time that was measured (ms). */
    double mas;
    long countedMs;
    /** Wall time while actively charging and the portion covered by measurement. */
    long activeMs;
    long coveredMs;

    int startLevel;
    int maxLevel;
    int currentLevel;

    /** Measured charge (mAh), time (ms), and level gain below 95% per screen state, to spot a sensor that dies with the screen. */
    double screenOnMah;
    double screenOffMah;
    long screenOnMs;
    long screenOffMs;
    int screenOffLevelGain;

    /** Android reported BATTERY_STATUS_FULL at 100%. For the log, and to recognise the end of the taper. */
    boolean fullStatusSeen;
    /** Cumulative bypass / charge-hold duration (ms) detected below 95%. */
    long bypassMs;
    /** Unmeasured interruptions so far. */
    int gapCount;

    /** Hardware CHARGE_COUNTER tracking (mAh, -1 when unavailable). */
    double ccStartMah = -1;
    double ccLastMah = -1;
    /** The counter when the charge ended, or -1 while it is still running. */
    double ccEndMah = -1;
    boolean ccDropped;
    double ccGapFilledMah;

    /** Charging has ended: the current stopped or went flat, or the time limit at 100% ran out. */
    boolean endReached;
    String endReason;
    /** mAh taken after 100% first showed, once {@link #endReached}; -1 when it wasn't measured throughout. */
    double tailMah = -1;
    boolean complete;

    /** Increment produced by the most recent integrate() or credit() call. */
    long addedMs;
    double addedMas;

    // Set by the caller
    private double designEff;
    private int ccDiv = 1;
    private boolean counterTrusted;

    // Closed runs between level steps (high-water-mark prevents multi-% charge-limit hysteresis from double-counting)
    private double spanMah;
    private int spanPct;
    private long spanMs;
    private int maxSpanLevel = -1;
    // The open run: its first and latest new-high level step
    private int runFrom = -1;
    private int runTo = -1;
    private double runFromMas;
    private double runToMas;
    private long runFromMs;
    private long runToMs;
    /** The current has been measured without interruption up to now, so the next level step is exact. */
    private boolean live;
    private long countedAtGap;

    // The counter needs no continuity; closed spans preserve prior gains across mid-charge gaming dips.
    private double ccSpanMah;
    private int ccSpanPct;
    private int ccMaxSpanLevel = -1;
    private int ccFromLevel = -1;
    private int ccToLevel = -1;
    private double ccFromMah;
    private double ccToMah;
    private double ccAt100Mah = -1;

    // The charge after 100%
    private boolean at100;
    private double masAt100;
    private long countedAt100;
    private double peakAt100Ma;
    private double pre100Ema = Double.NaN;
    private boolean tailLost;
    private long first100Ms = -1;
    private long lowSinceMs = -1;
    private double lowCcBase = -1;
    private boolean lowFromNoSensor;
    private double endEma = Double.NaN;
    private double flatEma = Double.NaN;
    private long endEmaMs = -1;
    private long flatSinceMs = -1;
    private double flatFirstSum;
    private int flatFirstCount;
    private double flatSecondSum;
    private int flatSecondCount;
    private double flatCcMah = -1;
    private double flatMidCcMah = -1;

    // Integrator & accounting anchors (transient; reset on service restart)
    private long anchorMs;
    private long lastTickMs;
    private long lastCurrentUa;
    private boolean lastTickScreenOn;
    private double lastTickCcMah = -1;
    private int lastTickLevel = -1;
    private long lastMark = -1;
    private boolean lastActive;
    private long addedSinceMark;

    // Bypass detector state (transient)
    private int bypassLevelRef = -1;
    private long bypassLevelRefMs = -1;
    private double lastLevelRatePctPerMin;
    private int bypassConsecutiveTicks;
    private long bypassStretchStartMs = -1;

    void start(int level) {
        start(level, -1);
    }

    void start(int level, double ccStart) {
        mas = 0;
        countedMs = 0;
        activeMs = 0;
        coveredMs = 0;
        startLevel = level;
        maxLevel = level;
        currentLevel = level;
        screenOnMah = 0;
        screenOffMah = 0;
        screenOnMs = 0;
        screenOffMs = 0;
        screenOffLevelGain = 0;
        fullStatusSeen = false;
        bypassMs = 0;
        gapCount = 0;
        ccStartMah = ccStart > 0 ? ccStart : -1;
        ccLastMah = ccStartMah;
        ccEndMah = -1;
        ccDropped = false;
        ccGapFilledMah = 0;
        endReached = false;
        endReason = null;
        tailMah = -1;
        complete = false;
        addedMs = 0;
        addedMas = 0;
        spanMah = 0;
        spanPct = 0;
        spanMs = 0;
        maxSpanLevel = -1;
        runFrom = -1;
        runTo = -1;
        countedAtGap = 0;
        ccSpanMah = 0;
        ccSpanPct = 0;
        ccMaxSpanLevel = -1;
        ccFromLevel = -1;
        ccToLevel = -1;
        ccAt100Mah = -1;
        at100 = false;
        masAt100 = 0;
        countedAt100 = 0;
        peakAt100Ma = 0;
        pre100Ema = Double.NaN;
        tailLost = false;
        resetTransient();
    }

    private void resetTransient() {
        live = false;
        anchorMs = 0;
        lastTickMs = 0;
        lastCurrentUa = 0;
        lastTickCcMah = ccLastMah;
        lastTickLevel = currentLevel;
        lastMark = -1;
        lastActive = false;
        addedSinceMark = 0;
        first100Ms = -1;
        lowSinceMs = -1;
        lowCcBase = -1;
        lowFromNoSensor = false;
        endEma = Double.NaN;
        flatEma = Double.NaN;
        endEmaMs = -1;
        flatSinceMs = -1;
        bypassLevelRef = -1;
        bypassLevelRefMs = -1;
        lastLevelRatePctPerMin = 0;
        bypassConsecutiveTicks = 0;
        bypassStretchStartMs = -1;
    }

    /**
     * @param designMah      design capacity, 0 when unknown
     * @param halfScale      the current sensor reads half the design's mAh (2S pack current)
     * @param counterTrusted CHARGE_COUNTER is proven to be a measurement of its own
     */
    void configure(int designMah, boolean halfScale, boolean counterTrusted) {
        configure(designMah > 0 ? designMah / (halfScale ? 2.0 : 1.0) : 0, halfScale ? 2 : 1, counterTrusted);
    }

    /**
     * Independent configuration separating expected current-sensor-space design capacity ({@code designEffMah})
     * from the counter-to-current ratio ({@code ccDivisor}, 2 only when CHARGE_COUNTER is 2× CURRENT_NOW).
     */
    void configure(double designEffMah, int ccDivisor, boolean counterTrusted) {
        this.designEff = designEffMah > 0 ? designEffMah : 0;
        this.ccDiv = ccDivisor == 2 ? 2 : 1;
        this.counterTrusted = counterTrusted;
    }

    /** Records a positive CHARGE_COUNTER reading (mAh), updating session anchors and detecting > 200 mAh drops. */
    void recordCc(double ccMah) {
        if (!(ccMah > 0) || Double.isInfinite(ccMah)) {
            return;
        }
        if (ccStartMah <= 0) {
            ccStartMah = ccMah;
        }
        if (ccLastMah > 0 && ccMah < ccLastMah - CC_DROP_THRESHOLD_MAH) {
            ccDropped = true;
        }
        ccLastMah = ccMah;
    }

    // ---------------------------------------------------------------- level steps

    /** The displayed level now. Call it after {@link #credit}, so a step sits at its exact place in the charge. */
    void level(int level) {
        if (level < 0 || level > 100) {
            return;
        }
        int previous = currentLevel;
        currentLevel = level;
        maxLevel = Math.max(maxLevel, level);
        if (at100 && !endReached && level <= 98) {
            // Genuine dip away from 100% mid-charge: restart the post-100% tail when 100% is reached again.
            at100 = false;
            tailLost = false;
            peakAt100Ma = 0;
            first100Ms = -1;
            lowSinceMs = -1;
            flatSinceMs = -1;
        }
        if (level > previous) {
            if (!lastTickScreenOn && level < BYPASS_MAX_LEVEL) {
                screenOffLevelGain += level - previous;
            }
            stepUp(level);
        } else if (level < runFrom) {
            // Fell below where the run began: close it, and start again from the next step up.
            closeRun();
        }
    }

    private void stepUp(int level) {
        if (live && level > maxSpanLevel) {
            if (runFrom < 0) {
                runFrom = level;
                runFromMas = mas;
                runFromMs = countedMs;
                runTo = level;
                runToMas = mas;
                runToMs = countedMs;
            } else if (level > runTo) {
                runTo = level;
                runToMas = mas;
                runToMs = countedMs;
            }
        }
        if (ccLastMah > 0 && level > ccMaxSpanLevel) {
            if (ccFromLevel < 0) {
                ccFromLevel = level;
                ccFromMah = ccLastMah;
                ccToLevel = level;
                ccToMah = ccLastMah;
            } else if (level < ccFromLevel) {
                closeCcRun();
                if (level > ccMaxSpanLevel) {
                    ccFromLevel = level;
                    ccFromMah = ccLastMah;
                    ccToLevel = level;
                    ccToMah = ccLastMah;
                }
            } else if (level > ccToLevel) {
                ccToLevel = level;
                ccToMah = ccLastMah;
            }
        }
        if (level >= 100 && !at100 && !endReached) {
            at100 = true;
            masAt100 = mas;
            countedAt100 = countedMs;
            peakAt100Ma = 0;
            tailLost = !live;
            ccAt100Mah = ccLastMah;
        }
    }

    private void closeRun() {
        if (runTo > runFrom && runFrom >= 0) {
            spanMah += (runToMas - runFromMas) / 3600.0;
            spanPct += runTo - runFrom;
            spanMs += runToMs - runFromMs;
            maxSpanLevel = Math.max(maxSpanLevel, runTo);
        }
        runFrom = -1;
        runTo = -1;
    }

    private void closeCcRun() {
        if (ccToLevel > ccFromLevel && ccFromLevel >= 0 && ccToMah > ccFromMah) {
            ccSpanMah += ccToMah - ccFromMah;
            ccSpanPct += ccToLevel - ccFromLevel;
            ccMaxSpanLevel = Math.max(ccMaxSpanLevel, ccToLevel);
        }
        ccFromLevel = -1;
        ccToLevel = -1;
    }

    /** The measurement was interrupted: what came before stands, and nothing is assumed about the interruption. */
    void interrupt() {
        closeRun();
        if (live && countedMs > countedAtGap) {
            gapCount++; // slow ticks during a hold interrupt nothing that was being measured
            countedAtGap = countedMs;
        }
        live = false;
        if (at100 && !endReached) {
            tailLost = true;
        }
    }

    /** Displayed % covered by measured runs between level steps. */
    int measuredPct() {
        return spanPct + (runFrom >= 0 ? runTo - runFrom : 0);
    }

    /** mAh measured over {@link #measuredPct}. */
    double measuredSpanMah() {
        return spanMah + (runFrom >= 0 ? (runToMas - runFromMas) / 3600.0 : 0);
    }

    /** Time those runs took (ms). */
    long measuredSpanMs() {
        return spanMs + (runFrom >= 0 ? runToMs - runFromMs : 0);
    }

    // ---------------------------------------------------------------- current

    /**
     * Integrates one current reading (µA, positive into the battery).
     *
     * @param usable the sensor's unit and sign are known
     * @return true when this tick added measured time
     */
    boolean integrate(long nowMs, long ua, boolean usable, boolean screenOn, double ccMah) {
        addedMs = 0;
        addedMas = 0;
        recordCc(ccMah);
        if (!usable) {
            interrupt();
            return false;
        }
        long clampedUa = Math.max(-MAX_CHARGE_CURRENT_UA, Math.min(MAX_CHARGE_CURRENT_UA, ua));
        boolean added = false;
        long integratedDt = 0;
        if (live) {
            long dt = nowMs - anchorMs;
            if (dt > MAX_TICK_GAP_MS) {
                gap(dt, currentLevel, ccMah);
            } else if (dt > 0) {
                // Exact trapezoidal integration is strictly charge-conserving and dt-invariant (no Kalman ramp lag).
                double ma = (lastCurrentUa + (double) clampedUa) / 2000.0;
                add(ma * (dt / 1000.0), dt, screenOn);
                added = true;
                integratedDt = dt;
            }
        }
        if (currentLevel < 100) {
            double instMa = clampedUa / 1000.0;
            pre100Ema = Double.isNaN(pre100Ema) || !added ? instMa
                    : pre100Ema + (1.0 - Math.exp(-integratedDt / END_EMA_TAU_MS)) * (instMa - pre100Ema);
        }
        live = true;
        anchorMs = nowMs;
        lastTickMs = nowMs;
        lastCurrentUa = clampedUa;
        lastTickScreenOn = screenOn;
        if (ccMah > 0) {
            lastTickCcMah = ccMah;
        }
        lastTickLevel = currentLevel;
        return added;
    }

    /**
     * Credits the time since the last tick at the last current, so a level step or the unplug moment is placed
     * exactly.
     *
     * @param newLevel the level arriving with this moment, before {@link #level} is told
     */
    boolean credit(long nowMs, int newLevel, double ccMah) {
        addedMs = 0;
        addedMas = 0;
        recordCc(ccMah);
        if (!live) {
            return false;
        }
        long dt = nowMs - anchorMs;
        if (nowMs - lastTickMs > MAX_TICK_GAP_MS) {
            gap(dt, newLevel, ccMah);
            return false;
        }
        if (dt <= 0) {
            return false;
        }
        add(lastCurrentUa / 1000.0 * (dt / 1000.0), dt, lastTickScreenOn);
        anchorMs = nowMs;
        return true;
    }

    private void add(double incMas, long dt, boolean screenOn) {
        addedMs = dt;
        addedMas = incMas;
        addedSinceMark += dt;
        mas += incMas;
        countedMs += dt;
        if (currentLevel < BYPASS_MAX_LEVEL) {
            if (screenOn) {
                screenOnMah += incMas / 3600.0;
                screenOnMs += dt;
            } else {
                screenOffMah += incMas / 3600.0;
                screenOffMs += dt;
            }
        }
    }

    private void gap(long gapMs, int curLevel, double curCcMah) {
        interrupt();
        fillGap(gapMs, lastTickLevel, curLevel, lastTickCcMah, curCcMah);
    }

    /** A service restart left the charge unmeasured for gapMs. */
    void onRestartGap(long gapMs, int prevLevel, int curLevel, double prevCcMah, double curCcMah) {
        if (gapMs > MAX_TICK_GAP_MS) {
            gapCount++;
        }
        fillGap(gapMs, prevLevel, curLevel, prevCcMah, curCcMah);
    }

    /**
     * Adds an unmeasured gap's charge from a trusted CHARGE_COUNTER to the session total. The capacity never uses
     * it: gaps are left out of that altogether.
     */
    double fillGap(long gapMs, int prevLevel, int curLevel, double prevCcMah, double curCcMah) {
        if (gapMs <= MAX_TICK_GAP_MS || gapMs > MAX_CC_GAP_FILL_MS || !counterTrusted || ccDropped
                || !(prevCcMah > 0) || !(curCcMah > prevCcMah)) {
            return 0;
        }
        double deltaMah = (curCcMah - prevCcMah) / ccDiv;
        if (designEff > 0 && deltaMah > (Math.max(0, curLevel - prevLevel) + 1) / 100.0 * designEff * 1.10) {
            return 0;
        }
        mas += deltaMah * 3600.0;
        ccGapFilledMah += deltaMah;
        return deltaMah;
    }

    /** Average current over the measured time (mA), leaving out charge filled in from the counter. */
    double averageMa() {
        return countedMs > 0 ? (mas / 3600.0 - ccGapFilledMah) / (countedMs / 3_600_000.0) : 0;
    }

    /** Books wall time since the previous mark into active and covered time. */
    void account(long nowMs, boolean measuring) {
        if (lastMark >= 0 && lastActive) {
            long dt = Math.max(0, nowMs - lastMark);
            activeMs += dt;
            coveredMs += Math.min(dt, addedSinceMark);
        }
        addedSinceMark = 0;
        lastMark = nowMs;
        lastActive = measuring;
    }

    // ---------------------------------------------------------------- the end of the charge

    private double endLimitMa(boolean statusFull) {
        return statusFull
                ? Math.max(END_MA, END_FULL_RATE * designOrDefault()) : END_MA;
    }

    boolean trackEnd(long nowMs, double ma, boolean statusFull) {
        return trackEnd(nowMs, ma, statusFull, false);
    }

    /**
     * Watches for the real end of charging at 100%. Call it every tick after {@link #integrate}.
     *
     * @param ma       current now, NaN without a usable sensor (the end then needs FULL and a trusted counter standing still)
     * @param screenOn true when the display is on (guards against screen/CPU load mimicking low battery current)
     * @return true at the moment the end is recognised
     */
    boolean trackEnd(long nowMs, double ma, boolean statusFull, boolean screenOn) {
        if (endReached || currentLevel < 100) {
            first100Ms = -1;
            lowSinceMs = -1;
            flatSinceMs = -1;
            return false;
        }
        fullStatusSeen |= statusFull;
        if (first100Ms < 0) {
            first100Ms = nowMs;
        }
        boolean noSensor = Double.isNaN(ma);
        if (!noSensor) {
            long dt = nowMs - endEmaMs;
            boolean fresh = endEmaMs < 0 || dt > PowerAccumulator.MAX_GAP_MS;
            endEma = Double.isNaN(endEma) || fresh ? ma
                    : endEma + (1.0 - Math.exp(-Math.max(0, dt) / END_EMA_TAU_MS)) * (ma - endEma);
            flatEma = Double.isNaN(flatEma) || fresh ? ma
                    : flatEma + (1.0 - Math.exp(-Math.max(0, dt) / FLAT_EMA_TAU_MS)) * (ma - flatEma);
            endEmaMs = nowMs;
            if (endEma > peakAt100Ma) {
                peakAt100Ma = endEma;
            }
        }
        double limit = endLimitMa(fullStatusSeen);
        boolean counterOk = counterTrusted && !ccDropped && ccLastMah > 0;
        // With the screen on and no FULL signal, heavy system load can starve net battery current below END_MA
        // while the cell still needs CV top-off; require screen-off or FULL unless the taper was already near end.
        boolean screenLoadGuard = !noSensor && screenOn && !fullStatusSeen && peakAt100Ma > 3.0 * END_MA;
        boolean low = noSensor
                ? fullStatusSeen && counterOk
                : !screenLoadGuard && endEma < limit && endEma > -END_MA;
        if (!low) {
            lowSinceMs = -1;
            lowFromNoSensor = false;
        } else if (lowSinceMs < 0) {
            lowSinceMs = nowMs;
            lowCcBase = ccLastMah;
            lowFromNoSensor = noSensor;
        } else if (nowMs - lowSinceMs >= END_HOLD_MS) {
            double hours = (nowMs - lowSinceMs) / 3_600_000.0;
            double ccRiseLimit = noSensor ? END_MA : 1.5 * limit;
            boolean counterStillRising = counterOk && lowCcBase > 0
                    && (ccLastMah - lowCcBase) / ccDiv / hours > ccRiseLimit;
            if (counterStillRising) {
                lowSinceMs = nowMs; // the current reads low but the battery is still filling
                lowCcBase = ccLastMah;
            } else {
                end(END_TAPER, true, 0);
                return true;
            }
        }
        double measuredHoursAt100 = Math.max(0L, countedMs - countedAt100) / 3_600_000.0;
        double priorPeak = Math.max(peakAt100Ma, Double.isNaN(pre100Ema) ? 0.0 : pre100Ema);
        boolean taperedBeforeFlat = priorPeak >= FLAT_TAPER_RATIO * flatEma;
        if (noSensor || screenOn || !(flatEma > 0) || flatEma > FLAT_RATE * designOrDefault() || !taperedBeforeFlat) {
            flatSinceMs = -1;
        } else if (flatSinceMs < 0) {
            startFlatWindow(nowMs);
        } else {
            long elapsed = nowMs - flatSinceMs;
            int totalCount = flatFirstCount + flatSecondCount;
            double mean = totalCount > 0 ? (flatFirstSum + flatSecondSum) / totalCount : flatEma;
            double flatTol = Math.max(FLAT_BAND_SHARE * mean, FLAT_MIN_TOL_MA);
            if (Math.abs(flatEma - mean) > flatTol) {
                startFlatWindow(nowMs);
            } else {
                if (elapsed < FLAT_WINDOW_MS / 2) {
                    flatFirstSum += flatEma;
                    flatFirstCount++;
                } else {
                    if (flatSecondCount == 0) {
                        flatMidCcMah = ccLastMah;
                    }
                    flatSecondSum += flatEma;
                    flatSecondCount++;
                }
                if (elapsed >= FLAT_WINDOW_MS) {
                    double m1 = flatFirstCount > 0 ? flatFirstSum / flatFirstCount : flatEma;
                    double m2 = flatSecondCount > 0 ? flatSecondSum / flatSecondCount : flatEma;
                    double halfTol = Math.max(FLAT_HALF_TOL_SHARE * m1, FLAT_HALF_MIN_TOL_MA);
                    double hours = elapsed / 3_600_000.0;
                    boolean reallyCharging = counterOk && flatCcMah > 0
                            && (ccLastMah - flatCcMah) / ccDiv / hours > 0.5 * m2;
                    if (!reallyCharging && Math.abs(m2 - m1) <= halfTol) {
                        end(END_FLAT, true, m2 * measuredHoursAt100);
                        return true;
                    }
                    if (!reallyCharging && flatSecondCount > 0) {
                        flatSinceMs = nowMs - FLAT_WINDOW_MS / 2;
                        flatFirstSum = flatSecondSum;
                        flatFirstCount = flatSecondCount;
                        flatSecondSum = 0;
                        flatSecondCount = 0;
                        flatCcMah = flatMidCcMah;
                        flatMidCcMah = -1;
                    } else {
                        startFlatWindow(nowMs);
                    }
                }
            }
        }
        boolean slowTapering = !noSensor && !Double.isNaN(endEma)
                && (endEma <= 0.10 * designOrDefault() || (peakAt100Ma > 0 && endEma <= 0.75 * peakAt100Ma));
        long timeoutMs = slowTapering ? END_SLOW_TIMEOUT_MS : END_TIMEOUT_MS;
        if (nowMs - first100Ms >= timeoutMs) {
            end(END_TIMEOUT, false, 0);
            return true;
        }
        return false;
    }

    private void startFlatWindow(long nowMs) {
        flatSinceMs = nowMs;
        flatFirstSum = flatEma;
        flatFirstCount = 1;
        flatSecondSum = 0;
        flatSecondCount = 0;
        flatCcMah = ccLastMah;
        flatMidCcMah = -1;
    }

    private double designOrDefault() {
        return designEff > 0 ? designEff : FALLBACK_DESIGN_MAH;
    }

    private void end(String reason, boolean stopped, double offsetMah) {
        endReached = true;
        ccEndMah = ccLastMah;
        endReason = reason;
        double tail = tailNow();
        // Never subtract a current-sensor DC offset from a CHARGE_COUNTER-derived tail.
        double adj = tailLost ? 0.0 : offsetMah;
        tailMah = tail >= 0 ? Math.max(0, tail - adj) : -1;
        complete = stopped && tailMah >= 0;
    }

    /** mAh taken since 100% showed, or -1 when part of it went unmeasured. */
    private double tailNow() {
        if (!at100) {
            return -1;
        }
        if (!tailLost) {
            return Math.max(0, (mas - masAt100) / 3600.0);
        }
        return counterTrusted && !ccDropped && ccAt100Mah > 0 && ccLastMah >= ccAt100Mah
                ? (ccLastMah - ccAt100Mah) / ccDiv : -1;
    }

    /** The charger was unplugged (or the session is closed): settles how the charge ended. */
    void finish(long nowMs) {
        if (endReached) {
            return;
        }
        if (currentLevel < 100) {
            endReached = true;
            ccEndMah = ccLastMah;
            endReason = END_BELOW_100;
            tailMah = tailNow();
            return;
        }
        boolean stopped;
        if (lowFromNoSensor) {
            // Without a current sensor, unplugging early must verify the counter actually stopped rising over END_HOLD_MS.
            boolean held = lowSinceMs >= 0 && nowMs - lowSinceMs >= END_HOLD_MS;
            double hours = held ? (nowMs - lowSinceMs) / 3_600_000.0 : 0;
            boolean stillRising = held && counterTrusted && !ccDropped && lowCcBase > 0 && ccLastMah > 0
                    && (ccLastMah - lowCcBase) / ccDiv / hours > END_MA;
            stopped = held && !stillRising;
        } else {
            stopped = lowSinceMs >= 0 && nowMs - lowSinceMs >= END_UNPLUG_HOLD_MS;
        }
        end(stopped ? END_TAPER : END_AT_100, stopped, 0);
    }

    // ---------------------------------------------------------------- result

    /** What the session says so far. Changes nothing, so live screens can call it freely. */
    Result result() {
        Result r = new Result();
        r.tailMah = endReached ? tailMah : tailNow();
        r.complete = complete;
        r.endReason = endReason;
        int pct = measuredPct();
        if (pct >= MIN_DELTA_PCT && measuredSpanMah() > 0) {
            r.currentMah = measuredSpanMah() / pct * 100.0;
        }
        int ccOpenPct = ccFromLevel >= 0 && ccToLevel > ccFromLevel && ccToMah > ccFromMah ? ccToLevel - ccFromLevel : 0;
        double ccOpenMah = ccOpenPct > 0 ? ccToMah - ccFromMah : 0;
        int ccPct = ccSpanPct + ccOpenPct;
        double ccTotalMah = ccSpanMah + ccOpenMah;
        if (counterTrusted && !ccDropped && ccPct >= MIN_DELTA_PCT && ccTotalMah > 0) {
            r.counterMah = ccTotalMah / ccDiv / ccPct * 100.0;
        }
        boolean sensorDead = screenOffSensorDead();
        if (!sensorDead && inBand(r.currentMah)) {
            r.displayMah = r.currentMah;
            r.source = SOURCE_CURRENT;
            r.measuredPct = pct;
        } else if (inBand(r.counterMah)) {
            r.displayMah = r.counterMah;
            r.source = SOURCE_COUNTER;
            r.measuredPct = ccPct;
        } else if (sensorDead && screenOnMs >= 120_000L) {
            // Last resort: assume the screen-on charging rate also held while the sensor was dead.
            int gained = Math.min(maxLevel, BYPASS_MAX_LEVEL) - startLevel;
            double est = gained >= MIN_DELTA_PCT
                    ? screenOnMah / screenOnMs * (screenOnMs + screenOffMs) / gained * 100.0 : -1;
            if (inBand(est)) {
                r.displayMah = est;
                r.source = SOURCE_EXTRAPOLATED;
                r.measuredPct = gained;
            }
        }
        if (r.source != SOURCE_CURRENT && !(counterTrusted && r.source == SOURCE_COUNTER)) {
            r.tailMah = -1; // the same dead sensor measured the tail
            r.complete = false;
        } else if (r.source == SOURCE_COUNTER) {
            double ccEnd = endReached ? ccEndMah : ccLastMah;
            boolean known = ccAt100Mah > 0 && ccEnd >= ccAt100Mah;
            r.tailMah = known ? (ccEnd - ccAt100Mah) / ccDiv : -1;
            r.complete = known && endReached && END_TAPER.equals(endReason);
        }
        return r;
    }

    private boolean inBand(double mah) {
        if (!(mah > 0)) {
            return false;
        }
        return designEff > 0 ? mah >= designEff * MIN_BAND && mah <= designEff * MAX_BAND : mah >= 300.0;
    }

    /** Some phones stop updating the current while the screen is off: the level climbs but almost nothing is read. */
    boolean screenOffSensorDead() {
        if (screenOffMs < 120_000L || screenOnMs < 60_000L || !(screenOnMah > 0)) {
            return false;
        }
        if (screenOffLevelGain < MIN_DELTA_PCT) {
            return false;
        }
        if (screenOffMah / screenOffMs >= 0.10 * screenOnMah / screenOnMs) {
            return false;
        }
        double impliedOffMah = screenOffMah / screenOffLevelGain * 100.0;
        return !(designEff > 0) || impliedOffMah < designEff * 0.25;
    }

    // ---------------------------------------------------------------- charge-limit holds

    /**
     * Tracks low-current bypass / charge-limit holds below {@link #BYPASS_MAX_LEVEL}%.
     * Counts time once |I| < 50 mA and |dLevel/dt| < 0.05 %/min persist for >= 30 consecutive ticks.
     */
    void trackBypass(long nowMs, double currentMa, int level, boolean plugged) {
        if (bypassLevelRef < 0 || bypassLevelRefMs < 0) {
            bypassLevelRef = level;
            bypassLevelRefMs = nowMs;
            lastLevelRatePctPerMin = 0;
        } else if (level != bypassLevelRef) {
            double dtMin = (nowMs - bypassLevelRefMs) / 60_000.0;
            lastLevelRatePctPerMin = dtMin > 0 ? (level - bypassLevelRef) / dtMin : 0;
            bypassLevelRef = level;
            bypassLevelRefMs = nowMs;
        } else if (nowMs - bypassLevelRefMs >= 60_000L) {
            lastLevelRatePctPerMin = 0;
        }

        boolean inBypassBand = plugged
                && !Double.isNaN(currentMa)
                && Math.abs(currentMa) < BYPASS_CURRENT_MA
                && Math.abs(lastLevelRatePctPerMin) < BYPASS_RATE_PCT_PER_MIN
                && level < BYPASS_MAX_LEVEL;
        if (inBypassBand) {
            bypassConsecutiveTicks++;
            if (bypassConsecutiveTicks >= BYPASS_MIN_TICKS) {
                if (bypassStretchStartMs < 0) {
                    bypassStretchStartMs = nowMs;
                } else if (nowMs > bypassStretchStartMs) {
                    bypassMs += (nowMs - bypassStretchStartMs);
                    bypassStretchStartMs = nowMs;
                }
            }
        } else {
            if (bypassStretchStartMs >= 0 && nowMs > bypassStretchStartMs) {
                bypassMs += (nowMs - bypassStretchStartMs);
            }
            bypassStretchStartMs = -1;
            bypassConsecutiveTicks = 0;
        }
    }

    // ---------------------------------------------------------------- persistence

    void save(JSONObject c) throws JSONException {
        save(c, -1L);
    }

    void save(JSONObject c, long nowMs) throws JSONException {
        c.put("mas", mas);
        c.put("counted", countedMs);
        c.put("active", activeMs);
        c.put("covered", coveredMs);
        c.put("mStartLevel", startLevel);
        c.put("mMaxLevel", maxLevel);
        c.put("mLevel", currentLevel);
        c.put("mScreenOnMah", screenOnMah);
        c.put("mScreenOffMah", screenOffMah);
        c.put("mScreenOnMs", screenOnMs);
        c.put("mScreenOffMs", screenOffMs);
        c.put("mScreenOffGain", screenOffLevelGain);
        c.put("mFullStatus", fullStatusSeen);
        c.put("mBypassMs", bypassMs);
        c.put("mGaps", gapCount);
        c.put("mCcStart", ccStartMah);
        c.put("mCcLast", ccLastMah);
        c.put("mCcEnd", ccEndMah);
        c.put("mCcDropped", ccDropped);
        c.put("mCcGapFilled", ccGapFilledMah);
        // A restart interrupts the measurement, so the open run is saved as closed at its latest step.
        c.put("mSpanMah", measuredSpanMah());
        c.put("mSpanPct", measuredPct());
        c.put("mSpanMs", measuredSpanMs());
        c.put("mMaxSpanLevel", Math.max(maxSpanLevel, runTo));
        int ccOpenPct = ccFromLevel >= 0 && ccToLevel > ccFromLevel && ccToMah > ccFromMah ? ccToLevel - ccFromLevel : 0;
        double ccOpenMah = ccOpenPct > 0 ? ccToMah - ccFromMah : 0;
        c.put("mCcSpanMah", ccSpanMah + ccOpenMah);
        c.put("mCcSpanPct", ccSpanPct + ccOpenPct);
        c.put("mCcMaxSpanLevel", Math.max(ccMaxSpanLevel, ccOpenPct > 0 ? ccToLevel : -1));
        c.put("mCcFromLevel", ccFromLevel);
        c.put("mCcToLevel", ccToLevel);
        c.put("mCcFromMah", ccFromMah);
        c.put("mCcToMah", ccToMah);
        c.put("mCcAt100", ccAt100Mah);
        c.put("mAt100", at100);
        c.put("mMasAt100", masAt100);
        c.put("mCountedAt100", countedAt100);
        c.put("mPeakAt100", peakAt100Ma);
        if (!Double.isNaN(pre100Ema)) {
            c.put("mPre100Ema", pre100Ema);
        }
        c.put("mTailLost", tailLost);
        if (first100Ms >= 0 && nowMs >= first100Ms) {
            c.put("mElapsedAt100", nowMs - first100Ms);
        }
        c.put("mEnd", endReached);
        c.put("mEndReason", endReason);
        c.put("mTailMah", tailMah);
        c.put("mComplete", complete);
    }

    /** Restores a saved session. Short restarts (<= MAX_TICK_GAP_MS) preserve the post-100% tail. */
    void load(JSONObject c, int fallbackStartLevel, int fallbackLevel) {
        load(c, fallbackStartLevel, fallbackLevel, -1L, Long.MAX_VALUE);
    }

    void load(JSONObject c, int fallbackStartLevel, int fallbackLevel, long nowMs, long gapMs) {
        start(c.optInt("mStartLevel", fallbackStartLevel), c.optDouble("mCcStart", -1));
        mas = c.optDouble("mas", 0);
        countedMs = c.optLong("counted", 0);
        activeMs = c.optLong("active", 0);
        coveredMs = c.optLong("covered", 0);
        currentLevel = c.optInt("mLevel", fallbackLevel);
        maxLevel = Math.max(Math.max(startLevel, currentLevel), c.optInt("mMaxLevel", currentLevel));
        screenOnMah = c.optDouble("mScreenOnMah", 0);
        screenOffMah = c.optDouble("mScreenOffMah", 0);
        screenOnMs = c.optLong("mScreenOnMs", 0);
        screenOffMs = c.optLong("mScreenOffMs", 0);
        screenOffLevelGain = c.optInt("mScreenOffGain", 0);
        fullStatusSeen = c.optBoolean("mFullStatus", false);
        bypassMs = c.optLong("mBypassMs", 0);
        gapCount = c.optInt("mGaps", 0);
        countedAtGap = countedMs;
        ccLastMah = c.optDouble("mCcLast", ccStartMah);
        ccEndMah = c.optDouble("mCcEnd", -1);
        ccDropped = c.optBoolean("mCcDropped", false);
        ccGapFilledMah = c.optDouble("mCcGapFilled", 0);
        spanMah = c.optDouble("mSpanMah", 0);
        spanPct = c.optInt("mSpanPct", 0);
        spanMs = c.optLong("mSpanMs", 0);
        maxSpanLevel = c.optInt("mMaxSpanLevel", -1);
        ccSpanMah = c.optDouble("mCcSpanMah", 0);
        ccSpanPct = c.optInt("mCcSpanPct", 0);
        ccMaxSpanLevel = c.optInt("mCcMaxSpanLevel", -1);
        ccFromLevel = c.optInt("mCcFromLevel", -1);
        ccToLevel = c.optInt("mCcToLevel", -1);
        ccFromMah = c.optDouble("mCcFromMah", 0);
        ccToMah = c.optDouble("mCcToMah", 0);
        ccAt100Mah = c.optDouble("mCcAt100", -1);
        at100 = c.optBoolean("mAt100", currentLevel >= 100);
        boolean hasMas100 = c.has("mMasAt100");
        masAt100 = c.optDouble("mMasAt100", 0);
        countedAt100 = c.optLong("mCountedAt100", 0);
        peakAt100Ma = c.optDouble("mPeakAt100", 0);
        pre100Ema = c.has("mPre100Ema") ? c.optDouble("mPre100Ema", Double.NaN) : Double.NaN;
        tailLost = c.optBoolean("mTailLost", false)
                || (at100 && (!hasMas100 || gapMs > MAX_TICK_GAP_MS));
        endReached = c.optBoolean("mEnd", false);
        endReason = c.has("mEndReason") ? c.optString("mEndReason", null) : null;
        tailMah = c.optDouble("mTailMah", -1);
        complete = c.optBoolean("mComplete", false);
        long savedElapsed100 = c.optLong("mElapsedAt100", -1L);
        resetTransient();
        if (at100 && !endReached && savedElapsed100 >= 0 && nowMs >= 0 && gapMs >= 0 && gapMs < Long.MAX_VALUE) {
            first100Ms = nowMs - savedElapsed100 - gapMs;
        }
    }
}
