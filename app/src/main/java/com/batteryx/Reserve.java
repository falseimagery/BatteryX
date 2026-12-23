package com.batteryx;

import java.util.List;

/**
 * Many phones show 100% before the battery is full and keep charging. That last part belongs to the battery's
 * capacity, but only a charge left plugged in until the current stops contains it. This learns its size from those
 * charges, as a share of what 100 displayed % hold, and adds it to the others, so the same battery reads the same
 * health whenever it is unplugged.
 */
final class Reserve {
    /** Complete charges the size is learned from (the latest ones). */
    static final int LEARN_FROM = 5;
    /** A complete charge must also have measured this much % to say what share its last part was. */
    static final int MIN_LEARN_PCT = 20;
    /** More than this share after 100% isn't a battery filling up. */
    static final double MAX_SHARE = 0.30;
    /** Half-window (±90 days) for time-local reserve assignment across multi-year charge history. */
    static final long LOCAL_WINDOW_MS = 90L * 86_400_000L;

    /** Charge taken after 100% shows, as a share of 100 displayed %; NaN until a complete charge was recorded. */
    double share = Double.NaN;
    /** Complete charges behind {@link #share}. */
    int charges;
    /** Observed spread (SD proxy) of {@link #share} across the learned complete charges, or NaN if < 2. */
    double spreadSd = Double.NaN;

    boolean known() {
        return !Double.isNaN(share);
    }

    /** A charge measured to its real end, whose last part is usable. */
    static boolean teaches(Db.Charge ch) {
        return !ch.excluded && ch.complete && ch.tailMah >= 0 && ch.displayMah > 0
                && ch.measuredPct >= MIN_LEARN_PCT && ch.source != ChargeMeter.SOURCE_EXTRAPOLATED
                && ch.tailMah <= ch.displayMah * MAX_SHARE;
    }

    /** Learns from the latest complete charges, in any order. */
    static Reserve learn(List<Db.Charge> charges) {
        Reserve r = new Reserve();
        double[] shares = new double[LEARN_FROM];
        long[] ends = new long[LEARN_FROM];
        int n = 0;
        for (Db.Charge ch : charges) {
            if (!teaches(ch)) {
                continue;
            }
            int slot;
            if (n < LEARN_FROM) {
                slot = n++;
            } else {
                slot = 0;
                for (int i = 1; i < LEARN_FROM; i++) {
                    if (ends[i] < ends[slot]) {
                        slot = i;
                    }
                }
                if (ends[slot] >= ch.end) {
                    continue;
                }
            }
            ends[slot] = ch.end;
            shares[slot] = ch.tailMah / ch.displayMah;
        }
        if (n > 0) {
            double[] used = new double[n];
            System.arraycopy(shares, 0, used, 0, n);
            r.share = Calc.median(used);
            r.charges = n;
            if (n >= 2) {
                double sumSq = 0;
                for (int i = 0; i < n; i++) {
                    double d = used[i] - r.share;
                    sumSq += d * d;
                }
                r.spreadSd = Math.sqrt(sumSq / (n - 1));
            }
        }
        return r;
    }

    /**
     * Learns the local reserve share from up to {@link #LEARN_FROM} complete charges nearest in time to
     * {@code targetEnd} within ±{@link #LOCAL_WINDOW_MS}, falling back to {@code fallback} if none exist.
     */
    static Reserve learnNear(List<Db.Charge> charges, long targetEnd, Reserve fallback) {
        double[] shares = new double[LEARN_FROM];
        long[] dists = new long[LEARN_FROM];
        int n = 0;
        for (Db.Charge ch : charges) {
            if (!teaches(ch)) {
                continue;
            }
            long dist = Math.abs(ch.end - targetEnd);
            if (dist > LOCAL_WINDOW_MS) {
                continue;
            }
            int slot;
            if (n < LEARN_FROM) {
                slot = n++;
            } else {
                slot = 0;
                for (int i = 1; i < LEARN_FROM; i++) {
                    if (dists[i] > dists[slot]) {
                        slot = i;
                    }
                }
                if (dists[slot] <= dist) {
                    continue;
                }
            }
            dists[slot] = dist;
            shares[slot] = ch.tailMah / ch.displayMah;
        }
        if (n == 0) {
            return fallback;
        }
        Reserve r = new Reserve();
        double[] used = new double[n];
        System.arraycopy(shares, 0, used, 0, n);
        r.share = Calc.median(used);
        r.charges = n;
        return r;
    }

    /** Fills in the full capacity of one charge from its measured parts. */
    void apply(Db.Charge ch) {
        if (!(ch.displayMah > 0)) {
            ch.capacity = -1;
            ch.reserveKnown = false;
            return;
        }
        boolean tailOk = ch.tailMah >= 0 && ch.tailMah <= ch.displayMah * MAX_SHARE;
        if (ch.complete) {
            if (tailOk) {
                ch.capacity = ch.displayMah + ch.tailMah;
                ch.reserveKnown = true;
            } else {
                // Corrupt complete charge (tail > 30% of displayMah): never launder it with learned share.
                ch.capacity = -1;
                ch.reserveKnown = false;
            }
            return;
        }
        double seen = tailOk ? ch.tailMah : 0;
        if (known()) {
            // Unplugged part-way through the last part: it is at least what was already taken.
            ch.capacity = ch.displayMah + Math.max(seen, share * ch.displayMah);
            ch.reserveKnown = true;
        } else {
            ch.capacity = ch.displayMah + seen;
            ch.reserveKnown = false;
        }
    }

    void applyAll(List<Db.Charge> charges) {
        for (Db.Charge ch : charges) {
            apply(ch);
        }
    }

    /**
     * Applies full capacities across a full charge history: when complete charges span more than
     * {@link #LOCAL_WINDOW_MS}, each incomplete charge uses the reserve learned near its own date so rising
     * internal resistance over months/years doesn't retroactively inflate old partial charges.
     */
    static Reserve applyHistory(List<Db.Charge> charges) {
        Reserve latest = learn(charges);
        long minComplete = Long.MAX_VALUE;
        long maxComplete = Long.MIN_VALUE;
        for (Db.Charge ch : charges) {
            if (teaches(ch)) {
                minComplete = Math.min(minComplete, ch.end);
                maxComplete = Math.max(maxComplete, ch.end);
            }
        }
        if (maxComplete - minComplete <= LOCAL_WINDOW_MS) {
            latest.applyAll(charges);
            return latest;
        }
        for (Db.Charge ch : charges) {
            if (ch.complete) {
                latest.apply(ch);
            } else {
                learnNear(charges, ch.end, latest).apply(ch);
            }
        }
        return latest;
    }
}
