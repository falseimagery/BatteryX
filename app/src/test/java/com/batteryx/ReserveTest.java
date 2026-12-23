package com.batteryx;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class ReserveTest {
    private static Db.Charge charge(long end, double display, double tail, boolean complete) {
        Db.Charge ch = new Db.Charge();
        ch.end = end;
        ch.displayMah = display;
        ch.tailMah = tail;
        ch.complete = complete;
        ch.measuredPct = 70;
        ch.source = ChargeMeter.SOURCE_CURRENT;
        return ch;
    }

    @Test
    public void learnsFromTheLatestCompleteCharges() {
        List<Db.Charge> list = new ArrayList<>();
        list.add(charge(1, 4000, 1000, true)); // the oldest of six: no longer used
        for (int i = 2; i <= 6; i++) {
            list.add(charge(i, 4000, 400, true));
        }
        list.add(charge(9, 4000, 40, false)); // unplugged early
        Collections.shuffle(list, new java.util.Random(3));
        Reserve r = Reserve.learn(list);
        assertEquals(5, r.charges);
        assertEquals(0.10, r.share, 1e-9);
    }

    @Test
    public void addsTheLearnedPartOnlyWhereItIsMissing() {
        Reserve r = Reserve.learn(Collections.singletonList(charge(1, 4000, 400, true)));
        Db.Charge early = charge(2, 4100, -1, false);
        r.apply(early);
        assertEquals(4510, early.capacity, 1e-6);
        assertTrue(early.reserveKnown);

        Db.Charge own = charge(3, 4000, 380, true);
        r.apply(own);
        assertEquals(4380, own.capacity, 1e-6);

        Db.Charge partWay = charge(4, 4000, 450, false); // already took more than the learned part
        r.apply(partWay);
        assertEquals(4450, partWay.capacity, 1e-6);
    }

    @Test
    public void unknownUntilACompleteChargeAndNeverFromBadOnes() {
        Db.Charge excluded = charge(1, 4000, 400, true);
        excluded.excluded = true;
        Db.Charge absurd = charge(2, 4000, 2000, true);
        Db.Charge tiny = charge(3, 4000, 400, true);
        tiny.measuredPct = 10;
        List<Db.Charge> list = new ArrayList<>();
        Collections.addAll(list, excluded, absurd, tiny);
        Reserve r = Reserve.learn(list);
        assertFalse(r.known());
        Db.Charge early = charge(4, 4000, 100, false);
        r.apply(early);
        assertEquals(4100, early.capacity, 1e-6);
        assertFalse(early.reserveKnown);
        Db.Charge nothing = charge(5, -1, -1, false);
        r.apply(nothing);
        assertEquals(-1, nothing.capacity, 0);
    }

    @Test
    public void absurdCompleteTailIsRejectedRatherThanLaundered() {
        Reserve r = Reserve.learn(Collections.singletonList(charge(1, 4000, 400, true)));
        Db.Charge corrupted = charge(2, 4000, 2000, true); // 50% tail exceeds 35% MAX_SHARE
        r.apply(corrupted);
        assertEquals(-1, corrupted.capacity, 0);
        assertFalse(corrupted.reserveKnown);
    }

    @Test
    public void applyHistoryUsesTimeLocalReserveAcrossMultiYearAging() {
        long day = 86_400_000L;
        List<Db.Charge> list = new ArrayList<>();
        // Year 0: complete charges have 12% reserve (480 / 4000)
        list.add(charge(1 * day, 4000, 480, true));
        Db.Charge earlyPartial = charge(10 * day, 4000, -1, false);
        list.add(earlyPartial);
        // Year 2 (700 days later): complete charges have 5% reserve (180 / 3600)
        list.add(charge(700 * day, 3600, 180, true));
        Db.Charge latePartial = charge(710 * day, 3600, -1, false);
        list.add(latePartial);

        Reserve.applyHistory(list);
        assertEquals(4480.0, earlyPartial.capacity, 1.0); // used Year 0 local 12% reserve
        assertEquals(3780.0, latePartial.capacity, 1.0);  // used Year 2 local 5% reserve
    }
}
