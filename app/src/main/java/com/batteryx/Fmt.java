package com.batteryx;

/** Numbers, units and durations in the app's language (see {@link Lang}). */
final class Fmt {
    private Fmt() {
    }

    /**
     * "2d 4h", "4h 12m", "12m" (Turkish "2g 4sa", "4sa 12dk"); "—" for negative. The last unit shown is rounded
     * to the nearest, so a day or more is rounded to whole hours.
     */
    static String duration(long ms) {
        if (ms < 0) {
            return "—";
        }
        boolean tr = Lang.turkish();
        String hu = tr ? "sa" : "h";
        long totalMin = Math.round(ms / 60_000.0);
        if (totalMin >= 1440) {
            long totalH = Math.round(ms / 3_600_000.0);
            return totalH / 24 + (tr ? "g" : "d") + " " + totalH % 24 + hu;
        }
        String mu = tr ? "dk" : "m";
        long h = totalMin / 60;
        long m = totalMin % 60;
        return h == 0 ? m + mu : h + hu + " " + m + mu;
    }

    /** "1 yr 7 mo", "5 mo 12 d", "23 days" (Turkish "1 yıl 7 ay", "5 ay 12 gün", "23 gün"). */
    static String days(long days) {
        if (days < 0) {
            return "—";
        }
        boolean tr = Lang.turkish();
        // From 360 days on, the 30-day months below would read "12 mo"; it is a year, rounded like the rest.
        if (days >= 360) {
            long y = days / 365;
            long mo = Math.round((days % 365) / 30.44);
            if (mo >= 12) { // 360-364 extra days round to a whole year, never "12 mo"
                y++;
                mo = 0;
            }
            String years = tr ? y + " yıl" : y + (y == 1 ? " yr" : " yrs");
            return years + (mo > 0 ? " " + mo + (tr ? " ay" : " mo") : "");
        }
        if (days >= 30) {
            long mo = days / 30;
            long d = days % 30;
            return mo + (tr ? " ay" : " mo") + (d > 0 ? " " + d + (tr ? " gün" : " d") : "");
        }
        return days + (tr ? " gün" : days == 1 ? " day" : " days");
    }

    static String num(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "—";
        }
        if (Math.abs(v) < 0.5 * Math.pow(10, -decimals)) {
            v = 0; // avoid "-0"
        }
        return String.format(Lang.locale(), "%,." + decimals + "f", v);
    }

    /** "80%" in English, "%80" in Turkish; "—" when unknown. */
    static String pct(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "—";
        }
        if (Math.abs(v) < 0.5 * Math.pow(10, -decimals)) {
            v = 0; // avoid "-0"
        }
        if (Lang.turkish()) {
            return (v < 0 ? "-" : "") + "%" + num(Math.abs(v), decimals);
        }
        return num(v, decimals) + "%";
    }

    static String pct(int v) {
        return pct(v, 0);
    }

    /** "1.5 %/h" in English, "%1,5/sa" in Turkish; "—" when unknown. */
    static String pctPerHour(double v, int decimals) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "—";
        }
        if (Math.abs(v) < 0.5 * Math.pow(10, -decimals)) {
            v = 0; // avoid "-0"
        }
        if (Lang.turkish()) {
            return (v < 0 ? "-" : "") + "%" + num(Math.abs(v), decimals) + "/sa";
        }
        return num(v, decimals) + " %/h";
    }

    static String mah(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? "—" : num(v, 0) + " mAh";
    }

    static String ma(double v) {
        return Double.isNaN(v) || Double.isInfinite(v) ? "—" : num(v, 0) + " mA";
    }

    /** Signed live current with typographic minus: "−385 mA" or "+1,850 mA". */
    static String signedMa(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) {
            return "—";
        }
        double rounded = Math.round(v);
        if (rounded == 0) {
            return "0 mA";
        }
        return (rounded > 0 ? "+" : "−") + num(Math.abs(rounded), 0) + " mA";
    }

    /** Signed live wattage: "+24.8 W" or "−1.5 W". */
    static String signedWatts(double w) {
        if (Double.isNaN(w) || Double.isInfinite(w)) {
            return "—";
        }
        if (Math.abs(w) < 0.05) {
            return num(0, 1) + " W";
        }
        return (w > 0 ? "+" : "−") + num(Math.abs(w), 1) + " W";
    }

    /** Temperature in °C or °F ("31°C" / "88°F"), "—" when unknown. */
    static String temp(double c, boolean fahrenheit) {
        if (Double.isNaN(c) || Double.isInfinite(c)) {
            return "—";
        }
        double val = fahrenheit ? c * 9.0 / 5.0 + 32.0 : c;
        return num(val, 0) + (fahrenheit ? "°F" : "°C");
    }

    /** "92%" confidence; at 99.5 and above it reads ">99%", because rounding to 100% would claim certainty. */
    static String confidence(double pct) {
        if (Double.isNaN(pct) || Double.isInfinite(pct)) {
            return "—";
        }
        if (pct >= 99.5) {
            return ">" + pct(99);
        }
        return pct(Math.floor(pct), 0);
    }
}
