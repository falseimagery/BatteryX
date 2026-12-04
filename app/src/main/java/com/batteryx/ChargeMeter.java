package com.batteryx;

/**
 * The measurement behind a charge's capacity estimate, free of Android so a simulation can drive exactly the
 * code the phone runs: current integrated into mA·s, the time the charge was being measured and the part of it
 * the integrator covered, and the level edges (the moments a level was first reached) with the charge and the
 * time accounts at each.
 *
 * <p>Call {@link #integrate} on every tick and {@link #credit} when the level or plug state changes, each
 * followed by {@link #account} with whether the charge is being measured from that moment on; call
 * {@link #level} after a level change has been credited.
 *
 * <p>If charging pauses or net-drains (for example Adaptive Charging holding at 80% overnight or a thermal
 * pause) for longer than {@link PowerAccumulator#MAX_GAP_MS}, unmeasured standby drain during that pause would
 * inflate any edge span crossing it. {@link #account} ends the current clean run when a pause exceeds that
 * threshold and begins a fresh run once charging resumes; {@link #edgeFrom}–{@link #edgeTo} always preserves
 * the widest clean pause-free edge span observed during the session.
 */
final class ChargeMeter {
    private final PowerAccumulator acc = new PowerAccumulator();

    /** Charge counted (mA·s) and the integrator's time behind it. */
    double mas;
    long countedMs;
    /** Time while the charge was being measured, and the part of it the integrator covered. */
    long activeMs;
    long coveredMs;
    /** Cumulative time spent paused/stalled during the current clean run. */
    long runPauseMs;
    private long lastMark = -1;
    private boolean lastActive;
    private long lastAddedMs;

    /** Level the current clean run started at; edges in the run lie at least 2% above it. */
    int stepFrom;
    /**
     * Best clean pause-free edge pair seen so far in this charge session, with the charge, measured time and
     * covered time at each: from the second edge after a run's start to the one before its last. A gauge places
     * each % boundary a little off its nominal charge; skipping the first and last removes the 0.3% low bias
     * seen in simulation.
     */
    int edgeFrom = -1;
    double edgeFromMas;
    long edgeFromActiveMs;
    long edgeFromCoveredMs;
    int edgeTo = -1;
    double edgeToMas;
    long edgeToActiveMs;
    long edgeToCoveredMs;
    /** Current clean run's edges; promoted into edgeFrom/edgeTo whenever its span beats the best seen. */
    int curFrom = -1;
    double curFromMas;
    long curFromActiveMs;
    long curFromCoveredMs;
    int lastEdge = -1;
    double lastEdgeMas;
    long lastEdgeActiveMs;
    long lastEdgeCoveredMs;
    /** True after a pause longer than MAX_GAP_MS ended the current run; cleared when the next level seeds a new run. */
    boolean pauseSplitPending;
    /** Most recent displayed level seen, used to seed a fresh run after a pause. */
    private int currentLevel;
    /** Timestamp of the latest usable integrate() call so account() preserves fresh post-stall anchors. */
    private long lastIntegrateMark = -1;

    /** Increment of the most recent integrate or credit. */
    long addedMs;
    double addedMas;

    void start(int level) {
        acc.reset();
        mas = 0;
        countedMs = 0;
        activeMs = 0;
        coveredMs = 0;
        runPauseMs = 0;
        lastMark = -1;
        lastActive = false;
        lastAddedMs = 0;
        lastIntegrateMark = -1;
        stepFrom = level;
        currentLevel = level;
        edgeFrom = -1;
        edgeTo = -1;
        edgeFromMas = 0;
        edgeToMas = 0;
        edgeFromActiveMs = 0;
        edgeFromCoveredMs = 0;
        edgeToActiveMs = 0;
        edgeToCoveredMs = 0;
        curFrom = -1;
        curFromMas = 0;
        curFromActiveMs = 0;
        curFromCoveredMs = 0;
        lastEdge = -1;
        lastEdgeMas = 0;
        lastEdgeActiveMs = 0;
        lastEdgeCoveredMs = 0;
        pauseSplitPending = false;
        addedMs = 0;
        addedMas = 0;
    }

    /** After a restart the integrator has no anchor and the time since the last mark is unknown. */
    void resume() {
        acc.reset();
        lastMark = -1;
        lastActive = false;
        lastAddedMs = 0;
        lastIntegrateMark = -1;
    }

    /**
     * One reading. usable: its unit and sign are known; otherwise the interval since the last anchor stays
     * unmeasured. @return whether charge was added
     */
    boolean integrate(long now, long ua, boolean usable) {
        boolean added = false;
        if (usable) {
            if (lastMark >= 0 && !lastActive) {
                // Recovering from a non-measuring interval (pause or net-drain stall): anchor cleanly at `now`
                // without integrating across the stalled/sleep period.
                acc.reset();
            }
            added = acc.onTick(now, ua);
            lastIntegrateMark = now;
        } else {
            if (lastMark >= 0 && !lastActive) {
                acc.reset();
            } else {
                acc.skip(now);
            }
            lastIntegrateMark = -1;
        }
        take(added);
        return added;
    }

    /** Credits the charge since the last tick, so a level edge or the unplug moment is counted exactly. */
    boolean credit(long now) {
        if (!lastActive) {
            addedMs = 0;
            addedMas = 0;
            return false;
        }
        boolean added = acc.onStateChanged(now);
        take(added);
        return added;
    }

    private void take(boolean added) {
        addedMs = added ? acc.addedMs : 0;
        addedMas = added ? acc.addedMas : 0;
        mas += addedMas;
        countedMs += addedMs;
        lastAddedMs = addedMs;
    }

    /**
     * Books the time since the last mark as measured-charge time when the charge was being measured then, with
     * the integrator's share of it as covered; measuring says whether it is being measured from now on.
     *
     * <p>Non-measuring time (charging paused or net drain) accumulates in {@link #runPauseMs} once the current
     * run has anchored an edge; if it exceeds {@link PowerAccumulator#MAX_GAP_MS}, the current run is split so
     * unmeasured standby drain during a pause can never inflate the edge span. Any transition into, through, or
     * out of a non-measuring interval invalidates the integrator anchor so stale pre-pause current can never be
     * credited across a pause.
     */
    void account(long now, boolean measuring) {
        boolean wasActive = lastActive;
        boolean hadMark = lastMark >= 0;
        if (hadMark) {
            long dt = Math.max(0, now - lastMark);
            if (wasActive) {
                activeMs += dt;
                coveredMs += lastAddedMs;
            } else if (curFrom >= 0) {
                runPauseMs += dt;
                if (runPauseMs > PowerAccumulator.MAX_GAP_MS) {
                    splitRun();
                }
            }
        }
        if (!measuring) {
            acc.reset();
            lastIntegrateMark = -1;
        } else if (hadMark && !wasActive && lastIntegrateMark != now) {
            acc.skip(now);
        }
        lastAddedMs = 0;
        lastMark = now;
        lastActive = measuring;
        if (measuring && pauseSplitPending) {
            stepFrom = currentLevel;
            pauseSplitPending = false;
        }
    }

    void splitRun() {
        curFrom = -1;
        curFromMas = 0;
        curFromActiveMs = 0;
        curFromCoveredMs = 0;
        lastEdge = -1;
        lastEdgeMas = 0;
        lastEdgeActiveMs = 0;
        lastEdgeCoveredMs = 0;
        runPauseMs = 0;
        stepFrom = currentLevel;
        pauseSplitPending = true;
    }

    /** The displayed level now, after the change was credited and accounted. */
    void level(int level) {
        if (level < 0 || level > 100) {
            return;
        }
        currentLevel = level;
        if (pauseSplitPending) {
            // Still paused or just restarting: keep stepFrom tracking the lowest/current level until active again.
            stepFrom = level;
            return;
        }
        if (level < stepFrom + 2) {
            return;
        }
        if (curFrom < 0) {
            curFrom = level;
            curFromMas = mas;
            curFromActiveMs = activeMs;
            curFromCoveredMs = coveredMs;
            runPauseMs = 0;
        }
        if (level > lastEdge) {
            if (lastEdge > curFrom) {
                int span = lastEdge - curFrom;
                int bestSpan = edgeFrom >= 0 && edgeTo > edgeFrom ? edgeTo - edgeFrom : -1;
                boolean sameRun = edgeFrom == curFrom
                        && edgeFromActiveMs == curFromActiveMs
                        && edgeFromMas == curFromMas;
                boolean promote;
                if (bestSpan < 0 || sameRun) {
                    promote = span > bestSpan;
                } else {
                    long candActive = lastEdgeActiveMs - curFromActiveMs;
                    long candCovered = lastEdgeCoveredMs - curFromCoveredMs;
                    boolean candValid = candActive > 0
                            && (candCovered / (double) candActive) >= Calc.MIN_COVERAGE;
                    boolean bestValid = edgeCoverage() >= Calc.MIN_COVERAGE;
                    promote = (candValid && !bestValid) || (candValid == bestValid && span > bestSpan);
                }
                if (promote) {
                    edgeFrom = curFrom;
                    edgeFromMas = curFromMas;
                    edgeFromActiveMs = curFromActiveMs;
                    edgeFromCoveredMs = curFromCoveredMs;
                    edgeTo = lastEdge;
                    edgeToMas = lastEdgeMas;
                    edgeToActiveMs = lastEdgeActiveMs;
                    edgeToCoveredMs = lastEdgeCoveredMs;
                }
            }
            lastEdge = level;
            lastEdgeMas = mas;
            lastEdgeActiveMs = activeMs;
            lastEdgeCoveredMs = coveredMs;
        }
    }

    /** mAh counted between the edges, or -1 without two. */
    double edgeMah() {
        return edgeFrom >= 0 && edgeTo > edgeFrom ? (edgeToMas - edgeFromMas) / 3600.0 : -1;
    }

    /** Active time between the edges, or -1 without two valid edges. */
    long edgeActiveMs() {
        return edgeFrom >= 0 && edgeTo > edgeFrom ? edgeToActiveMs - edgeFromActiveMs : -1;
    }

    /** Covered time between the edges, or -1 without two valid edges. */
    long edgeCoveredMs() {
        return edgeFrom >= 0 && edgeTo > edgeFrom ? edgeToCoveredMs - edgeFromCoveredMs : -1;
    }

    /** Share of the measured time between the edges the integrator covered, or NaN without any. */
    double edgeCoverage() {
        long active = edgeActiveMs();
        return active > 0 ? edgeCoveredMs() / (double) active : Double.NaN;
    }

    /**
     * Capacity from the edges (see {@link Calc#edgeCapacity}), the edge mAh divided by the coverage between them:
     * an interval the integrator missed held charge too, and it is restored at the average current. Only with
     * at least {@link Calc#MIN_COVERAGE} covered, so the restored part stays too small to matter; -1 otherwise.
     */
    double capacity(int designMah) {
        return capacity(designMah, false);
    }

    double capacity(int designMah, boolean dualCell) {
        double coverage = edgeCoverage();
        if (!(coverage >= Calc.MIN_COVERAGE)) {
            return -1;
        }
        double edgeMas = (edgeToMas - edgeFromMas) / Math.min(1, coverage);
        return Calc.edgeCapacity(edgeFrom, 0, edgeTo, edgeMas, designMah, dualCell);
    }
}
