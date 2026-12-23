package com.batteryx;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class FmtTest {
    private static final long MIN = 60_000L;

    @Test
    public void englishUnits() {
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
        assertEquals("2d 5h", Fmt.duration((52 * 60 + 59) * MIN));
        assertEquals("1d 0h", Fmt.duration(24 * 60 * MIN - 20_000)); // 23 h 59 m 40 s
        assertEquals("23h 59m", Fmt.duration(24 * 60 * MIN - 40_000));
        assertEquals("11 mo 29 d", Fmt.days(359));
        assertEquals("1 yr", Fmt.days(360)); // never "12 mo"
        assertEquals("1 yr", Fmt.days(364));
    }

    @Test
    public void temperatureAndLivePowerFormatting() {
        assertEquals("31.2°C", Fmt.temp(31.2, false));
        assertEquals("88.2°F", Fmt.temp(31.2, true));
        assertEquals("31.4°C", Fmt.temp(31.4f, false));
        assertEquals("40°C", Fmt.tempLimit(40, false));
        assertEquals("104°F", Fmt.tempLimit(40, true));
        assertEquals("—", Fmt.temp(Double.NaN, false));
        assertEquals("+4.2°C", Fmt.tempDelta(4.2, false));
        assertEquals("+7.6°F", Fmt.tempDelta(4.2, true));
        assertEquals("−1.5°C", Fmt.tempDelta(-1.5, false));
        assertEquals("0.0°C", Fmt.tempDelta(-0.02, false));
        assertEquals("—", Fmt.tempDelta(Double.NaN, false));
        assertEquals("−385 mA", Fmt.signedMa(-385));
        assertEquals("+1,850 mA", Fmt.signedMa(1850));
        assertEquals("+24.8 W", Fmt.signedWatts(24.8));
    }

    @Test
    public void nonFiniteValuesFormatCleanly() {
        assertEquals("—", Fmt.pct(Double.NaN, 0));
        assertEquals("—", Fmt.pct(Double.POSITIVE_INFINITY, 1));
        assertEquals("—", Fmt.pctPerHour(Double.POSITIVE_INFINITY, 1));
        assertEquals("—", Fmt.mah(Double.NaN));
        assertEquals("—", Fmt.ma(Double.NEGATIVE_INFINITY));
        assertEquals("0.0 %/h", Fmt.pctPerHour(-0.01, 1));
    }

    @Test
    public void negativeTemperaturesFormatCleanly() {
        assertEquals("-5.2°C", Fmt.temp(-5.2, false));
        assertEquals("22.6°F", Fmt.temp(-5.2, true));
        assertEquals("-10°C", Fmt.tempLimit(-10.0, false));
        assertEquals("14°F", Fmt.tempLimit(-10.0, true));
    }
}
