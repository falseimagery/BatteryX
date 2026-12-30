package com.batteryx;

/**
 * Integrates battery current over time into mA·s. Each tick adds the trapezoid between the previous and the
 * fresh reading ({@code (prev + now) / 2 * 1e-6 * dt_ms}); without a fresh previous reading the new one alone
 * is used. A gap longer than {@link #MAX_GAP_MS} is a time skip (deep sleep, missed ticks) that is discarded
 * rather than guessed, and {@link #skip} marks an interval whose reading can't be trusted as unmeasured. A
 * state change credits the partial interval since the last tick with the previous current, provided that
 * current is still fresh.
 */
final class PowerAccumulator {
    static final long MAX_GAP_MS = 60_000L;

    private boolean hasAnchor;
    private long anchorMs;
    private long lastTickMs;
    private long lastCurrentUa;
    private boolean lastCurrentValid;

    /** Increment produced by the most recent call. */
    long addedMs;
    double addedMas;

    boolean onTick(long nowMs, long currentUa) {
        addedMs = 0;
        addedMas = 0;
        boolean added = false;
        if (hasAnchor) {
            long dt = nowMs - anchorMs;
            if (dt > 0 && dt <= MAX_GAP_MS) {
                boolean prevFresh = lastCurrentValid && nowMs - lastTickMs <= MAX_GAP_MS;
                double ua = prevFresh ? (lastCurrentUa + (double) currentUa) / 2.0 : currentUa;
                addedMs = dt;
                addedMas = ua * 1e-6 * dt;
                added = true;
            }
        }
        anchorMs = nowMs;
        lastTickMs = nowMs;
        lastCurrentUa = currentUa;
        lastCurrentValid = true;
        hasAnchor = true;
        return added;
    }

    /** The reading at nowMs can't be used: the time since the last anchor stays unmeasured. */
    void skip(long nowMs) {
        addedMs = 0;
        addedMas = 0;
        anchorMs = nowMs;
        hasAnchor = true;
        lastCurrentValid = false;
    }

    boolean onStateChanged(long nowMs) {
        addedMs = 0;
        addedMas = 0;
        boolean added = false;
        if (lastCurrentValid && nowMs - lastTickMs > MAX_GAP_MS) {
            lastCurrentValid = false;
        }
        if (hasAnchor && lastCurrentValid) {
            long dt = nowMs - anchorMs;
            if (dt > 0) {
                addedMs = dt;
                addedMas = lastCurrentUa * 1e-6 * dt;
                added = true;
            }
        }
        anchorMs = nowMs;
        hasAnchor = true;
        return added;
    }

    void reset() {
        hasAnchor = false;
        lastCurrentValid = false;
        addedMs = 0;
        addedMas = 0;
    }
}
