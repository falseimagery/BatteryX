package com.batteryx;

/**
 * Full-session charge capacity integrator, free of Android so unit tests and simulations drive the exact code
 * the service runs.
 *
 * <p>Integrates battery current across the full charging span ({@code startLevel → maxLevel}) with a 1D Kalman
 * smoother ({@code Q = 0.01, R = 0.05}, separated by screen state and reset on state change or gaps &gt; 10 s),
 * caps raw integrated capacity at 1.10× effective design capacity, tracks charge absorbed strictly after
 * {@code BATTERY_STATUS_FULL} ({@link #topOffMah}) so overnight trickle never inflates health, tracks low-current
 * bypass holds ({@link #bypassMs}), fills short background gaps (10 s – 1 h) with hardware {@code CHARGE_COUNTER}
 * deltas when trustworthy, and reconciles the final session capacity against {@code CHARGE_COUNTER} (or screen-on
 * rate extrapolation) whenever screen-off current stalls, gaps occur, or integrated capacity falls out of band.
 */
final class ChargeMeter {
    static final double KALMAN_Q = 0.01;
    static final double KALMAN_R = 0.05;
    /** Interval gaps longer than this reset the Kalman filters and trigger hardware counter gap-fill. */
    static final long MAX_TICK_GAP_MS = 10_000L;
    /** Longest gap eligible for hardware CHARGE_COUNTER gap-fill (1 hour). */
    static final long MAX_CC_GAP_FILL_MS = 3_600_000L;
    /** Per-tick charging current clamp (20 A) guarding against single-tick HAL glitches. */
    static final long MAX_CHARGE_CURRENT_UA = 20_000_000L;
    /** Upper physical ceiling on integrated charge capacity relative to effective design capacity. */
    static final double DESIGN_CAP_FACTOR = 1.10;
    /** Mid-session CHARGE_COUNTER drop (mAh) that marks the counter unreliable for this session. */
    static final double CC_DROP_THRESHOLD_MAH = 200.0;
    /** Bypass / hold detection thresholds: below 95%, |I| < 50 mA, |dLevel/dt| < 0.05 %/min for >= 30 ticks. */
    static final double BYPASS_CURRENT_MA = 50.0;
    static final double BYPASS_RATE_PCT_PER_MIN = 0.05;
    static final int BYPASS_MIN_TICKS = 30;
    static final int BYPASS_MAX_LEVEL = 95;
    /** Minimum % gained in a session for capacity estimation. */
    static final int MIN_DELTA_PCT = 5;

    /** Reconciliation outcome codes for diagnostics and testing. */
    static final int BLEND_NONE = 0;
    static final int BLEND_SCREEN_OFF_BROKEN = 1;
    static final int BLEND_CC_OVERWRITE = 2;
    static final int BLEND_75_25 = 3;
    static final int BLEND_50_50 = 4;
    static final int BLEND_EXTRAPOLATED = 5;

    /** Scalar 1D Kalman smoother (Q = 0.01, R = 0.05) for interval current (mA). */
    private static final class Kalman1D {
        private double x;
        private double p = 1.0;
        private boolean initialized;

        double update(double z) {
            if (!initialized) {
                x = z;
                p = 1.0;
                initialized = true;
                return z;
            }
            double pPred = p + KALMAN_Q;
            double k = pPred / (pPred + KALMAN_R);
            x = x + k * (z - x);
            p = (1.0 - k) * pPred;
            return x;
        }

        void reset() {
            x = 0;
            p = 1.0;
            initialized = false;
        }
    }

    /** End-of-session capacity reconciliation result. */
    static final class ReconcileResult {
        /** Pure integrated capacity (mAh) before any CHARGE_COUNTER rescue or blending, or -1 if invalid. */
        double integrationCapacityMah = -1;
        /** Final reconciled session capacity (mAh), or -1 if invalid / bound-pinned. */
        double finalCapacityMah = -1;
        /** One of {@link #BLEND_NONE} .. {@link #BLEND_EXTRAPOLATED}. */
        int blendMode = BLEND_NONE;
        /** Hardware CHARGE_COUNTER end reading (mAh) used during reconciliation, or -1 if none. */
        double ccUsedEndMah = -1;
    }

    private final Kalman1D screenOnKalman = new Kalman1D();
    private final Kalman1D screenOffKalman = new Kalman1D();

    /** Total charge counted across the session (mA·s) and covered integration duration (ms). */
    double mas;
    long countedMs;
    /** Wall time while actively measuring the charge and the portion covered by integration. */
    long activeMs;
    long coveredMs;

    /** Full-span level bounds observed during this charge session. */
    int startLevel;
    int maxLevel;
    int currentLevel;

    /** Screen-state split of accumulated charge (mAh) and duration (ms). */
    double screenOnMah;
    double screenOffMah;
    long screenOnMs;
    long screenOffMs;

    /** True once Android reports BATTERY_STATUS_FULL (or full termination when STATUS_FULL never arrives). */
    boolean fullStatusSeen;
    /** Charge accumulated strictly after fullStatusSeen (mAh), subtracted from health capacity. */
    double topOffMah;

    /** Cumulative bypass / charge-hold duration (ms) detected below 95%. */
    long bypassMs;
    /** True if any active charging tick gap > MAX_TICK_GAP_MS or restart gap occurred. */
    boolean hadGap;

    /** Hardware CHARGE_COUNTER tracking (mAh, -1 when unavailable). */
    double ccStartMah = -1;
    double ccLastMah = -1;
    double ccMaxMah = -1;
    double ccAtFullMah = -1;
    boolean ccDropped;
    double ccGapFilledMah;

    /** Increment produced by the most recent integrate() or credit() call. */
    long addedMs;
    double addedMas;

    // Integrator & accounting anchors (transient; reset on service restart)
    private boolean hasAnchor;
    private long anchorMs;
    private long lastTickMs;
    private long lastCurrentUa;
    private boolean lastCurrentValid;
    private boolean lastTickScreenOn;
    private boolean hasLastTickScreen;
    private double lastTickCcMah = -1;
    private int lastTickLevel = -1;

    private long lastMark = -1;
    private boolean lastActive;
    private boolean lastAccountScreenOn;
    private long lastAddedMs;
    private long lastIntegrateMark = -1;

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
        screenOnKalman.reset();
        screenOffKalman.reset();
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
        fullStatusSeen = false;
        topOffMah = 0;
        bypassMs = 0;
        hadGap = false;
        ccStartMah = ccStart > 0 ? ccStart : -1;
        ccLastMah = ccStartMah;
        ccMaxMah = ccStartMah;
        ccAtFullMah = -1;
        ccDropped = false;
        ccGapFilledMah = 0;
        addedMs = 0;
        addedMas = 0;
        resetTransientAnchors();
        lastTickCcMah = ccStartMah;
        lastTickLevel = level;
    }

    /** Clears transient tick anchors and Kalman filters after a process restart while keeping accumulated totals. */
    void resume() {
        resetTransientAnchors();
        lastTickCcMah = ccLastMah;
        lastTickLevel = currentLevel;
    }

    private void resetTransientAnchors() {
        screenOnKalman.reset();
        screenOffKalman.reset();
        hasAnchor = false;
        anchorMs = 0;
        lastTickMs = 0;
        lastCurrentUa = 0;
        lastCurrentValid = false;
        hasLastTickScreen = false;
        lastMark = -1;
        lastActive = false;
        lastAddedMs = 0;
        lastIntegrateMark = -1;
        bypassLevelRef = -1;
        bypassLevelRefMs = -1;
        lastLevelRatePctPerMin = 0;
        bypassConsecutiveTicks = 0;
        bypassStretchStartMs = -1;
    }

    /** Records a positive CHARGE_COUNTER reading (mAh), updating session anchors and detecting > 200 mAh drops. */
    void recordCc(double ccMah) {
        if (!(ccMah > 0) || Double.isNaN(ccMah) || Double.isInfinite(ccMah)) {
            return;
        }
        if (ccStartMah <= 0) {
            ccStartMah = ccMah;
        }
        if (ccLastMah > 0 && ccMah < ccLastMah - CC_DROP_THRESHOLD_MAH) {
            ccDropped = true;
        }
        ccLastMah = ccMah;
        if (ccMah > ccMaxMah) {
            ccMaxMah = ccMah;
        }
    }

    /** Marks BATTERY_STATUS_FULL reached and snapshots CHARGE_COUNTER at full once. */
    void onFullStatus(double ccMah) {
        recordCc(ccMah);
        if (!fullStatusSeen) {
            fullStatusSeen = true;
            double snap = ccMah > 0 ? ccMah : Math.max(ccLastMah, ccMaxMah);
            if (snap > 0) {
                ccAtFullMah = snap;
            }
        }
    }

    /** Updates displayed level bounds for this session. */
    void level(int level) {
        if (level < 0 || level > 100) {
            return;
        }
        currentLevel = level;
        if (level > maxLevel) {
            maxLevel = level;
        }
    }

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

    /**
     * Attempts to bridge a tick or restart gap (up to 1 hour) using hardware CHARGE_COUNTER delta.
     *
     * @return mAh added to {@link #screenOffMah}, or 0 when ineligible or implausible
     */
    double tryFillGapWithCc(long gapMs, int prevLevel, int curLevel, double prevCcMah, double curCcMah,
                            int designMah, boolean dualCell, boolean ccSocDerived, int ccCellDivisor) {
        if (gapMs <= MAX_TICK_GAP_MS || gapMs > MAX_CC_GAP_FILL_MS || ccSocDerived || ccDropped) {
            return 0;
        }
        if (!(prevCcMah > 0) || !(curCcMah > prevCcMah)) {
            return 0;
        }
        int div = ccCellDivisor == 2 ? 2 : 1;
        double deltaMah = (curCcMah - prevCcMah) / div;
        if (!(deltaMah > 0)) {
            return 0;
        }
        if (designMah > 0) {
            double designEff = designMah / (dualCell ? 2.0 : 1.0);
            int deltaLvl = Math.max(0, curLevel - Math.max(0, prevLevel));
            double maxAllowed = ((deltaLvl + 1) / 100.0) * designEff * DESIGN_CAP_FACTOR;
            if (deltaMah > maxAllowed) {
                return 0;
            }
        }
        screenOffMah += deltaMah;
        if (fullStatusSeen) {
            topOffMah += deltaMah;
        }
        mas += deltaMah * 3600.0;
        ccGapFilledMah += deltaMah;
        return deltaMah;
    }

    /** Handles a service restart gap during active charging: marks {@link #hadGap} and tries CC gap-fill. */
    double onRestartGap(long gapMs, int prevLevel, int curLevel, double prevCcMah, double curCcMah,
                        int designMah, boolean dualCell, boolean ccSocDerived, int ccCellDivisor) {
        if (gapMs > MAX_TICK_GAP_MS) {
            hadGap = true;
            screenOnKalman.reset();
            screenOffKalman.reset();
            return tryFillGapWithCc(gapMs, prevLevel, curLevel, prevCcMah, curCcMah,
                    designMah, dualCell, ccSocDerived, ccCellDivisor);
        }
        return 0;
    }

    /** Convenience overload for unit tests without hardware CC gap-fill. */
    boolean integrate(long nowMs, long ua, boolean usable) {
        return integrate(nowMs, ua, usable, false, currentLevel, -1, 0, false, false, 1);
    }

    /**
     * Integrates one current reading (in µA, positive into battery).
     *
     * @return true when charge was added from this tick
     */
    boolean integrate(long nowMs, long ua, boolean usable, boolean screenOn, int level, double ccMah,
                      int designMah, boolean dualCell, boolean ccSocDerived, int ccCellDivisor) {
        addedMs = 0;
        addedMas = 0;
        recordCc(ccMah);
        long clampedUa = Math.max(-MAX_CHARGE_CURRENT_UA, Math.min(MAX_CHARGE_CURRENT_UA, ua));

        if (!usable) {
            if (lastMark >= 0 && !lastActive) {
                clearAnchor();
            } else {
                anchorMs = nowMs;
                hasAnchor = true;
                lastCurrentValid = false;
            }
            lastIntegrateMark = -1;
            lastAddedMs = 0;
            return false;
        }

        if (lastMark >= 0 && !lastActive) {
            // Recovering from a paused or net-draining interval: anchor cleanly at nowMs without phantom charge.
            clearAnchor();
        }

        if (hasLastTickScreen && lastTickScreenOn != screenOn) {
            // Screen state flipped: reset the incoming state's Kalman filter so load changes don't lag.
            if (screenOn) {
                screenOnKalman.reset();
            } else {
                screenOffKalman.reset();
            }
        }

        boolean added = false;
        if (hasAnchor) {
            long dt = nowMs - anchorMs;
            if (dt > MAX_TICK_GAP_MS) {
                hadGap = true;
                screenOnKalman.reset();
                screenOffKalman.reset();
                tryFillGapWithCc(dt, lastTickLevel >= 0 ? lastTickLevel : currentLevel, level,
                        lastTickCcMah, ccMah, designMah, dualCell, ccSocDerived, ccCellDivisor);
            } else if (dt > 0) {
                boolean prevFresh = lastCurrentValid && (nowMs - lastTickMs) <= MAX_TICK_GAP_MS;
                double rawMa = (prevFresh ? (lastCurrentUa + (double) clampedUa) / 2.0 : (double) clampedUa) / 1000.0;
                if (rawMa > 0) {
                    double smoothedMa = screenOn ? screenOnKalman.update(rawMa) : screenOffKalman.update(rawMa);
                    if (smoothedMa > 0) {
                        double incMas = smoothedMa * (dt / 1000.0);
                        double incMah = incMas / 3600.0;
                        addedMs = dt;
                        addedMas = incMas;
                        mas += incMas;
                        countedMs += dt;
                        if (screenOn) {
                            screenOnMah += incMah;
                        } else {
                            screenOffMah += incMah;
                        }
                        if (fullStatusSeen) {
                            topOffMah += incMah;
                        }
                        added = true;
                    }
                }
            }
        }

        anchorMs = nowMs;
        lastTickMs = nowMs;
        lastCurrentUa = clampedUa;
        lastCurrentValid = true;
        hasAnchor = true;
        lastTickScreenOn = screenOn;
        hasLastTickScreen = true;
        if (ccMah > 0) {
            lastTickCcMah = ccMah;
        }
        lastTickLevel = level;
        lastIntegrateMark = nowMs;
        lastAddedMs = addedMs;
        return added;
    }

    /** Convenience overload crediting the partial interval using the last tick's screen state. */
    boolean credit(long nowMs) {
        return credit(nowMs, lastTickScreenOn);
    }

    /** Credits the partial interval since the last tick at a level edge, status change, or unplug moment. */
    boolean credit(long nowMs, boolean screenOn) {
        addedMs = 0;
        addedMas = 0;
        if (!lastActive) {
            lastAddedMs = 0;
            return false;
        }
        if (lastCurrentValid && (nowMs - lastTickMs) > MAX_TICK_GAP_MS) {
            lastCurrentValid = false;
        }
        boolean added = false;
        if (hasAnchor && lastCurrentValid) {
            long dt = nowMs - anchorMs;
            if (dt > 0 && dt <= MAX_TICK_GAP_MS) {
                double ma = lastCurrentUa / 1000.0;
                if (ma > 0) {
                    double incMas = ma * (dt / 1000.0);
                    double incMah = incMas / 3600.0;
                    addedMs = dt;
                    addedMas = incMas;
                    mas += incMas;
                    countedMs += dt;
                    if (screenOn) {
                        screenOnMah += incMah;
                    } else {
                        screenOffMah += incMah;
                    }
                    if (fullStatusSeen) {
                        topOffMah += incMah;
                    }
                    added = true;
                }
            }
        }
        anchorMs = nowMs;
        hasAnchor = true;
        lastAddedMs = addedMs;
        return added;
    }

    void account(long nowMs, boolean measuring) {
        account(nowMs, measuring, lastTickScreenOn);
    }

    /**
     * Books wall time since the previous mark into active/covered time and screen-on/off charging duration.
     * Clears the tick anchor when leaving active measurement so paused intervals never inject phantom charge.
     */
    void account(long nowMs, boolean measuring, boolean screenOn) {
        boolean wasActive = lastActive;
        boolean hadMark = lastMark >= 0;
        if (hadMark) {
            long dt = Math.max(0, nowMs - lastMark);
            if (wasActive) {
                activeMs += dt;
                coveredMs += lastAddedMs;
                if (lastAccountScreenOn) {
                    screenOnMs += dt;
                } else {
                    screenOffMs += dt;
                }
            }
        }
        if (!measuring) {
            clearAnchor();
            lastIntegrateMark = -1;
        } else if (hadMark && !wasActive && lastIntegrateMark != nowMs) {
            anchorMs = nowMs;
            hasAnchor = true;
            lastCurrentValid = false;
        }
        lastAddedMs = 0;
        lastMark = nowMs;
        lastActive = measuring;
        lastAccountScreenOn = screenOn;
    }

    private void clearAnchor() {
        hasAnchor = false;
        lastCurrentValid = false;
    }

    /** Level % gained from plug-in to peak level reached. */
    int deltaPct() {
        return Math.max(0, maxLevel - startLevel);
    }

    /** Net accumulated charge (mAh) excluding post-BATTERY_STATUS_FULL trickle. */
    double netMah() {
        return Math.max(0.0, screenOnMah + screenOffMah - topOffMah);
    }

    /** Share of active charging time covered by integration, or NaN without active time. */
    double coverage() {
        return activeMs > 0 ? Math.min(1.0, coveredMs / (double) activeMs) : Double.NaN;
    }

    /**
     * Pure integrated full-capacity estimate (mAh) over {@code startLevel → maxLevel}, applying the 1.10×
     * design cap and subtracting post-FULL top-off. Non-mutating so live UI refreshes can call it freely.
     * Returns -1 when delta < 5%, non-positive, or bound-pinned (>= 1.10× effective design).
     */
    double liveIntegratedCapacity(int designMah, boolean dualCell) {
        int delta = deltaPct();
        if (delta < MIN_DELTA_PCT) {
            return -1;
        }
        double designEff = designMah > 0 ? designMah / (dualCell ? 2.0 : 1.0) : 0;
        double on = screenOnMah;
        double off = screenOffMah;
        double total = on + off;
        if (!(total > 0)) {
            return -1;
        }
        if (designEff > 0) {
            double maxTotal = (delta / 100.0) * designEff * DESIGN_CAP_FACTOR;
            if (total > maxTotal) {
                double scale = maxTotal / total;
                on *= scale;
                off *= scale;
                total = maxTotal;
            }
        }
        double net = Math.max(0.0, total - topOffMah);
        if (!(net > 0)) {
            return -1;
        }
        double est = (net / delta) * 100.0;
        if (designEff > 0 && est >= designEff * DESIGN_CAP_FACTOR * 0.9995) {
            return -1;
        }
        return est;
    }

    /**
     * End-of-session capacity reconciliation: keeps clean integrated capacity directly when in-band and gap-free,
     * and rescues or blends against hardware {@code CHARGE_COUNTER} (or screen-on rate extrapolation) whenever
     * screen-off current stalls, gaps occurred, or integrated capacity falls out of the [0.50, 1.25]× design band.
     */
    ReconcileResult reconcile(int designMah, boolean dualCell, boolean ccSocDerived, int ccCellDivisor,
                              double ccEndNowMah) {
        ReconcileResult res = new ReconcileResult();
        int delta = deltaPct();
        if (delta < MIN_DELTA_PCT) {
            return res;
        }
        double designEff = designMah > 0 ? designMah / (dualCell ? 2.0 : 1.0) : 0;
        double intEst = liveIntegratedCapacity(designMah, dualCell);
        res.integrationCapacityMah = intEst;

        double minPlaus = designEff > 0 ? Math.max(300.0, designEff * 0.50) : 300.0;
        double maxPlaus = designEff > 0 ? Math.max(minPlaus + 1.0, designEff * 1.25) : Double.MAX_VALUE;
        double totalMah = screenOnMah + screenOffMah;
        boolean screenOffBroken = screenOffMs >= 120_000L && totalMah > 0 && (screenOffMah / totalMah) < 0.05;

        double ccBestEnd = Math.max(ccEndNowMah > 0 ? ccEndNowMah : -1, Math.max(ccLastMah, ccMaxMah));
        double ccEnd = (fullStatusSeen && ccAtFullMah > ccStartMah) ? ccAtFullMah : ccBestEnd;
        res.ccUsedEndMah = ccEnd;

        double cov = coverage();
        boolean unbridgedGap = hadGap && ccGapFilledMah <= 0 && !Double.isNaN(cov) && cov < 0.90;

        // Clean in-band integrated session with working screen-off current and no unbridged gap: trust integration directly.
        if (intEst >= minPlaus && intEst <= maxPlaus && !screenOffBroken && !unbridgedGap) {
            res.finalCapacityMah = intEst;
            res.blendMode = BLEND_NONE;
            return res;
        }

        // Attempt hardware CHARGE_COUNTER rescue / blending when CC is valid and not proven SOC-derived.
        boolean ccUsable = !ccDropped && !ccSocDerived && ccStartMah > 0 && ccEnd > ccStartMah && designEff > 0;
        if (ccUsable) {
            int ccDiv = inferCcCellDivisor(ccCellDivisor, dualCell, ccStartMah, ccEnd, delta, intEst,
                    designMah, screenOffBroken);
            double ccDelta = (ccEnd - ccStartMah) / ccDiv;
            double ccEst = (ccDelta / delta) * 100.0;
            boolean inBand = ccEst >= minPlaus && ccEst <= maxPlaus;
            boolean agreementOk = true;
            if (inBand && !screenOffBroken && intEst > Math.max(100.0, designEff * 0.60)) {
                if (ccEst > intEst * 1.50 || ccEst < intEst * 0.80) {
                    agreementOk = false;
                }
            }
            if (inBand && agreementOk) {
                double ratio = intEst > 0 ? intEst / ccEst : 0;
                double blended;
                int mode;
                if (screenOffBroken) {
                    blended = ccEst;
                    mode = BLEND_SCREEN_OFF_BROKEN;
                } else if (intEst <= 0 || ratio < 0.60) {
                    blended = ccEst;
                    mode = BLEND_CC_OVERWRITE;
                } else if (ratio < 0.85) {
                    blended = 0.25 * intEst + 0.75 * ccEst;
                    mode = BLEND_75_25;
                } else {
                    blended = 0.50 * intEst + 0.50 * ccEst;
                    mode = BLEND_50_50;
                }
                if (blended < designEff * DESIGN_CAP_FACTOR * 0.9995) {
                    res.finalCapacityMah = blended;
                    res.blendMode = mode;
                    return res;
                }
                // Bound-pinned even after CC reconciliation
                res.finalCapacityMah = -1;
                res.blendMode = mode;
                return res;
            }
        }

        // Fallback when CC is unavailable or rejected: extrapolate screen-off charge from screen-on charge rate.
        double onSec = screenOnMs / 1000.0;
        double offSec = screenOffMs / 1000.0;
        if (onSec >= 120.0 && offSec >= 60.0 && screenOnMah > 0) {
            double extrapMah = screenOnMah + (screenOnMah / onSec) * offSec;
            double extrapEst = (extrapMah / delta) * 100.0;
            boolean extrapInBand = extrapEst >= minPlaus && extrapEst <= maxPlaus;
            boolean improves = intEst <= 0 || extrapEst > intEst * 1.10;
            boolean notPinned = designEff <= 0 || extrapEst < designEff * DESIGN_CAP_FACTOR * 0.9995;
            if (extrapInBand && improves && notPinned) {
                res.finalCapacityMah = extrapEst;
                res.blendMode = BLEND_EXTRAPOLATED;
                return res;
            }
        }

        // If CC couldn't rescue an unbridged-gap session, keep intEst only when not screen-off-broken and no large gap.
        if (!screenOffBroken && !unbridgedGap && intEst >= minPlaus && intEst <= maxPlaus) {
            res.finalCapacityMah = intEst;
            res.blendMode = BLEND_NONE;
        }
        return res;
    }

    /**
     * Infers whether CHARGE_COUNTER delta sits in 1S-equivalent pack space (2× cell space) on a dual-cell phone
     * whose CURRENT_NOW measures 2S pack current (half the 1S-equivalent mAh).
     */
    private static int inferCcCellDivisor(int hintDivisor, boolean dualCell, double ccStart, double ccEnd,
                                          int deltaPct, double intEst, int designMah, boolean screenOffBroken) {
        if (hintDivisor == 2) {
            return 2;
        }
        if (!dualCell) {
            return 1;
        }
        if (!screenOffBroken && intEst > 0 && designMah > 0 && intEst >= designMah * 0.30) {
            double ccRawEst = ((ccEnd - ccStart) / deltaPct) * 100.0;
            double ratio = ccRawEst / intEst;
            if (ratio >= 1.60 && ratio <= 2.40) {
                return 2;
            }
            if (ratio >= 0.80 && ratio <= 1.20) {
                return 1;
            }
        }
        return 2;
    }

    /** Convenience capacity accessor for tests and live previews (pure integrated capacity). */
    double capacity(int designMah) {
        return liveIntegratedCapacity(designMah, false);
    }

    double capacity(int designMah, boolean dualCell) {
        return liveIntegratedCapacity(designMah, dualCell);
    }
}
