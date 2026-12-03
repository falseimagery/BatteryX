package com.batteryx;

import static org.junit.Assert.assertEquals;

import org.junit.After;
import org.junit.Test;

public class FmtTest {
    private static final long MIN = 60_000L;

    @After
    public void english() {
        Lang.useForTests(Lang.EN);
    }

    @Test
    public void englishUnits() {
        Lang.useForTests(Lang.EN);
        assertEquals("4h 12m", Fmt.duration(4 * 60 * MIN + 12 * MIN));
        assertEquals("2d 4h", Fmt.duration((2 * 24 + 4) * 60 * MIN));
        assertEquals("12m", Fmt.duration(12 * MIN));
        assertEquals("—", Fmt.duration(-1));
        assertEquals("1 yr 7 mo", Fmt.days(365 + 213));
        assertEquals("1 day", Fmt.days(1));
        assertEquals("4,565 mAh", Fmt.mah(4565));
        assertEquals("80%", Fmt.pct(80));
        assertEquals("1.5 %/h", Fmt.pctPerHour(1.5, 1));
        assertEquals("0", Fmt.num(-0.2, 0)); // never "-0"
    }

    @Test
    public void lastUnitIsRoundedNotCut() {
        Lang.useForTests(Lang.EN);
        assertEquals("2d 5h", Fmt.duration((52 * 60 + 59) * MIN));
        assertEquals("1d 0h", Fmt.duration(24 * 60 * MIN - 20_000)); // 23 h 59 m 40 s
        assertEquals("23h 59m", Fmt.duration(24 * 60 * MIN - 40_000));
        assertEquals("11 mo 29 d", Fmt.days(359));
        assertEquals("1 yr", Fmt.days(360)); // never "12 mo"
        assertEquals("1 yr", Fmt.days(364));
    }

    @Test
    public void turkishUnits() {
        Lang.useForTests(Lang.TR);
        assertEquals("4sa 12dk", Fmt.duration(4 * 60 * MIN + 12 * MIN));
        assertEquals("2g 4sa", Fmt.duration((2 * 24 + 4) * 60 * MIN));
        assertEquals("1 yıl 7 ay", Fmt.days(365 + 213));
        assertEquals("23 gün", Fmt.days(23));
        assertEquals("4.565 mAh", Fmt.mah(4565));
        assertEquals("%92", Fmt.pct(92));
        assertEquals("%1,5/sa", Fmt.pctPerHour(1.5, 1));
        assertEquals("-3", Fmt.num(-2.5, 0)); // whole degrees round half away from zero
    }

    @Test
    public void confidenceNeverRoundsUpToCertainty() {
        Lang.useForTests(Lang.EN);
        assertEquals("92%", Fmt.confidence(92.9));
        assertEquals(">99%", Fmt.confidence(99.7));
    }

    @Test
    public void temperatureAndLivePowerFormatting() {
        Lang.useForTests(Lang.EN);
        assertEquals("31°C", Fmt.temp(31.2, false));
        assertEquals("88°F", Fmt.temp(31.2, true));
        assertEquals("—", Fmt.temp(Double.NaN, false));
        assertEquals("−385 mA", Fmt.signedMa(-385));
        assertEquals("+1,850 mA", Fmt.signedMa(1850));
        assertEquals("+24.8 W", Fmt.signedWatts(24.8));
        Lang.useForTests(Lang.TR);
        assertEquals("+24,8 W", Fmt.signedWatts(24.8));
    }

    @Test
    public void nonFiniteValuesAndNegativeTurkishPctFormatCleanly() {
        Lang.useForTests(Lang.EN);
        assertEquals("—", Fmt.pct(Double.NaN, 0));
        assertEquals("—", Fmt.pct(Double.POSITIVE_INFINITY, 1));
        assertEquals("—", Fmt.pctPerHour(Double.POSITIVE_INFINITY, 1));
        assertEquals("—", Fmt.mah(Double.NaN));
        assertEquals("—", Fmt.ma(Double.NEGATIVE_INFINITY));
        assertEquals("—", Fmt.confidence(Double.NaN));
        assertEquals("—", Fmt.confidence(Double.POSITIVE_INFINITY));
        assertEquals("0.0 %/h", Fmt.pctPerHour(-0.01, 1));
        Lang.useForTests(Lang.TR);
        assertEquals("-%5", Fmt.pct(-5.0, 0));
        assertEquals("-%1,5/sa", Fmt.pctPerHour(-1.5, 1));
        assertEquals("%0,0/sa", Fmt.pctPerHour(-0.01, 1));
        assertEquals("—", Fmt.pct(Double.NaN, 0));
    }
}
