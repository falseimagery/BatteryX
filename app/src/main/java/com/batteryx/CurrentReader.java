package com.batteryx;

import android.content.SharedPreferences;
import android.os.BatteryManager;

/**
 * Reads BATTERY_PROPERTY_CURRENT_NOW and normalises it to microamps with Android's sign convention
 * (positive = flowing into the battery).
 *
 * <p>Unit: unplugged with the screen on, a µA source reads above 10,000 while an mA source reads below it.
 * While actively charging below 90% (when {@code chargeSafe}), fast chargers can exceed 10 A in mA (e.g.
 * 12,000 mA), so only readings above 50,000 vote µA and readings in 100–25,000 vote mA (25,000–50,000 is
 * skipped as ambiguous). Both wrong latches self-heal: mA→µA immediately on any unplugged reading above
 * 10,000 or plugged reading above 50,000, and µA→mA after 30 consecutive unplugged screen-on readings below
 * 5,000 (5 mA is impossibly small for a lit screen).
 *
 * <p>Sign: unplugged the battery must be losing charge, and actively charging below 90% (when not net-draining)
 * it must be gaining. If a latched sign ever reports positive current above 50 mA for 20 consecutive unplugged
 * readings, it self-heals by flipping.
 *
 * <p>Some devices answer the property but always return zero. That is treated as no sensor at all; a
 * single real reading later clears that verdict again.
 */
final class CurrentReader {
    /** Where raw readings come from; a seam so the calibration logic can be tested without a phone. */
    interface Source {
        /** CURRENT_NOW as the device reports it, or Integer.MIN_VALUE when the property is unavailable. */
        int currentNow();

        /**
         * Optional CURRENT_AVERAGE fallback for devices where CURRENT_NOW is missing, sentinel, or stuck at zero
         * while current must be flowing. Returns Integer.MIN_VALUE when unavailable.
         */
        default int currentAverage() {
            return Integer.MIN_VALUE;
        }
    }

    private static final String PREF_UNIT = "cal_unit_mul";
    private static final String PREF_INVERTED = "cal_inverted";
    private static final String PREF_ZERO = "cal_reads_zero";
    private static final int UNIT_SAMPLES = 30;
    private static final int SIGN_SAMPLES = 20;
    /** Consecutive zero readings, taken only when current cannot legitimately be zero. */
    private static final int ZERO_SAMPLES = 60;
    /** Above this level a charger may genuinely have stopped pushing current (skips dead-sensor latching). */
    private static final int TAPER_LEVEL = 95;
    /** Below this level an actively charging battery takes hundreds of mA, so it may vote on unit and sign. */
    private static final int VOTE_LEVEL = 90;
    /** More than 10 A out of a phone battery is impossible, so an unplugged reading this large is in µA. */
    private static final int MA_LIMIT = 10_000;
    /** While plugged in, fast chargers can reach 10–25 A in mA; only above 50,000 is unambiguously µA. */
    private static final int PLUGGED_UA_MIN = 50_000;
    private static final int PLUGGED_MA_MAX = 25_000;
    /** Screen-on unplugged draw below 5 mA (5,000 raw in µA) is impossible: persistent readings mean mA. */
    private static final int SCREEN_ON_UA_FLOOR = 5_000;
    /** Smallest raw reading a charging vote counts: below it net current may truly be near zero. */
    private static final int MIN_CHARGE_VOTE_RAW = 100;
    /** Unplugged normalized current above +50 mA for SIGN_SAMPLES ticks proves the sign is inverted. */
    private static final long SIGN_HEAL_UA = 50_000L;
    /** Plugged normalized current below -200 mA while level climbs >= 3% proves the sign is inverted. */
    private static final long PLUG_SIGN_HEAL_UA = 200_000L;
    private static final int PLUG_SIGN_HEAL_LEVEL_GAIN = 3;
    /** Consecutive CURRENT_NOW == 0 ticks required before a working sensor falls back to CURRENT_AVERAGE. */
    private static final int WORKING_ZERO_FALLBACK_TICKS = 5;
    /** Fake > 5 A current in mA-latched mode without +1% level gain (mA·ticks, ~600 mAh at 1 Hz) heals mA→µA. */
    private static final long PLUG_MA_HEAL_MIN_UA = 5_000_000L;
    private static final double PLUG_MA_HEAL_MA_TICKS = 2_160_000.0;

    private final Source source;
    private final SharedPreferences prefs;
    /** 0 = undecided, 1 = source reports µA, 1000 = source reports mA. */
    private int unitMul;
    private int bigSamples;
    private int smallSamples;
    /** Consecutive unplugged screen-on readings below SCREEN_ON_UA_FLOOR while unitMul == 1. */
    private int tinyUaRun;
    /** Tracks high-current mA-latched charging ticks without any level gain to heal trickle µA→mA mis-latches. */
    private int plugMaHealLevel = -1;
    private double plugMaHealSum;
    /** -1 = undecided, 0 = normal, 1 = inverted. */
    private int inverted;
    private int normalVotes;
    private int invertedVotes;
    /** Consecutive unplugged readings whose normalised sign says "charging" above SIGN_HEAL_UA. */
    private int wrongSignRun;
    /** Tracks plugged charging ticks reading negative current while level climbs to heal wrong sign while plugged. */
    private int wrongPlugSignLevel = -1;
    private int wrongPlugSignRun;
    /** True once CURRENT_NOW returned a real non-zero reading, avoiding stale CURRENT_AVERAGE on valid 0 ticks. */
    private boolean nowSeenNonZero;
    private int zeroNowRun;
    private boolean supported = true;
    /** The property works but only ever answers zero, so it measures nothing. */
    private boolean readsZero;
    private int zeroRun;
    /** The last reading's unit was known, so its magnitude is real. */
    private boolean lastValid;

    CurrentReader(Source source, SharedPreferences prefs) {
        this.source = source;
        this.prefs = prefs;
        unitMul = prefs.getInt(PREF_UNIT, 0);
        inverted = prefs.getInt(PREF_INVERTED, -1);
        readsZero = prefs.getBoolean(PREF_ZERO, false);
    }

    boolean isSupported() {
        return supported && !readsZero;
    }

    /** The device answers the current property at all (it may still only answer zero). */
    boolean reported() {
        return supported;
    }

    /** The property exists but always reads zero; useless for measuring mAh. */
    boolean readsZero() {
        return readsZero;
    }

    /** Both the unit and the sign convention have been decided from real readings. */
    boolean isCalibrated() {
        return isSupported() && unitMul != 0 && inverted >= 0;
    }

    /** The last reading came from a working sensor with a known unit: its magnitude may be integrated. */
    boolean lastValid() {
        return lastValid && isSupported();
    }

    /** The sign convention is decided: signed readings (charging) may be integrated. */
    boolean signKnown() {
        return inverted >= 0;
    }

    int unitMul() {
        return unitMul;
    }

    int inverted() {
        return inverted;
    }

    long read(boolean plugged, boolean screenOn, int level, int status) {
        return read(plugged, screenOn, level, status, true);
    }

    /**
     * @param status      BatteryManager.EXTRA_STATUS; a paused charge ("Not charging", charge limit, heat)
     *                    legitimately reads zero and must not count toward the dead-sensor verdict
     * @param chargeSafe  true when a plugged-in charging vote is trusted not to be net-draining (for example the
     *                    screen is off or the battery level is not falling)
     */
    long read(boolean plugged, boolean screenOn, int level, int status, boolean chargeSafe) {
        lastValid = false;
        int rawNow;
        try {
            rawNow = source.currentNow();
        } catch (RuntimeException e) {
            rawNow = Integer.MIN_VALUE;
        }
        boolean charging = plugged && status == BatteryManager.BATTERY_STATUS_CHARGING && level >= 0;
        // Screen on while unplugged, or actively charging well below full, must draw current. A long run of
        // zeros in those conditions means the device answers the property without measuring.
        boolean mustFlow = (screenOn && !plugged) || (charging && level < TAPER_LEVEL);

        int raw = rawNow;
        boolean nowSentinel = rawNow == Integer.MIN_VALUE || rawNow == Integer.MAX_VALUE;
        // Rescue missing/sentinel CURRENT_NOW with CURRENT_AVERAGE immediately. On rawNow == 0, fall back immediately
        // if CURRENT_NOW has never produced a non-zero value; once CURRENT_NOW is proven live, tolerate brief/taper
        // zeros and only fall back after consecutive zeros while current must be flowing below taper.
        boolean allowAvgFallback = charging || (screenOn && !plugged);
        if (nowSentinel) {
            int avg = readAverageSafe();
            if (avg == Integer.MIN_VALUE || avg == Integer.MAX_VALUE) {
                supported = false;
                return 0;
            }
            raw = avg;
        } else if (rawNow == 0) {
            if (mustFlow) {
                zeroNowRun++;
            } else {
                zeroNowRun = 0;
            }
            boolean useAvg = allowAvgFallback && (!nowSeenNonZero || (mustFlow && zeroNowRun >= WORKING_ZERO_FALLBACK_TICKS));
            if (useAvg) {
                int avg = readAverageSafe();
                if (avg != 0 && avg != Integer.MIN_VALUE && avg != Integer.MAX_VALUE) {
                    raw = avg;
                }
            }
        } else {
            zeroNowRun = 0;
            if (Math.abs((long) rawNow) <= SensorNormalizer.MAX_PLAUSIBLE_UA) {
                nowSeenNonZero = true;
            }
        }
        supported = true;

        // Reject physically impossible raw glitches (> 40 A even in µA) before they touch calibration or integration.
        if (Math.abs((long) raw) > SensorNormalizer.MAX_PLAUSIBLE_UA) {
            return 0;
        }

        if (raw != 0 && readsZero) {
            // A real reading: the earlier run of zeros was a pause, not a dead sensor.
            readsZero = false;
            zeroRun = 0;
            prefs.edit().remove(PREF_ZERO).apply();
        }

        if (!readsZero && mustFlow) {
            if (raw == 0) {
                if (++zeroRun >= ZERO_SAMPLES) {
                    readsZero = true;
                    prefs.edit().putBoolean(PREF_ZERO, true).apply();
                }
            } else {
                zeroRun = 0;
            }
        }
        if (readsZero) {
            return 0;
        }

        int mag = Math.abs(raw);
        boolean activeCharge = charging && level < VOTE_LEVEL;
        if (unitMul == 0 && raw != 0) {
            if (screenOn && !plugged) {
                if (mag > MA_LIMIT) {
                    bigSamples++;
                } else {
                    smallSamples++;
                }
            } else if (activeCharge && chargeSafe && mag >= MIN_CHARGE_VOTE_RAW) {
                // Fast chargers can deliver >10 A in mA, so only >50,000 votes µA and <=25,000 votes mA.
                if (mag > PLUGGED_UA_MIN) {
                    bigSamples++;
                } else if (mag <= PLUGGED_MA_MAX) {
                    smallSamples++;
                }
            }
            if (bigSamples + smallSamples >= UNIT_SAMPLES) {
                unitMul = bigSamples > smallSamples ? 1 : 1000;
                prefs.edit().putInt(PREF_UNIT, unitMul).apply();
            }
        }
        if (unitMul == 1000 && ((!plugged && mag > MA_LIMIT) || (plugged && mag > PLUGGED_UA_MIN))) {
            // Over 10 A out of the battery, or over 50 A into it, can't be mA: an earlier calibration got the unit wrong.
            unitMul = 1;
            bigSamples = 0;
            smallSamples = 0;
            tinyUaRun = 0;
            plugMaHealLevel = -1;
            plugMaHealSum = 0;
            prefs.edit().putInt(PREF_UNIT, unitMul).apply();
        } else if (unitMul == 1000 && charging && level >= 0 && level < TAPER_LEVEL
                && (long) mag * 1000L >= PLUG_MA_HEAL_MIN_UA) {
            // Impossible to push > 5 A (600+ mAh) into a battery below taper with zero level rise: a µA trickle was mis-latched as mA.
            if (plugMaHealLevel < 0 || level > plugMaHealLevel) {
                plugMaHealLevel = level;
                plugMaHealSum = 0;
            } else {
                plugMaHealSum += mag;
                if (plugMaHealSum >= PLUG_MA_HEAL_MA_TICKS) {
                    unitMul = 1;
                    bigSamples = 0;
                    smallSamples = 0;
                    tinyUaRun = 0;
                    plugMaHealLevel = -1;
                    plugMaHealSum = 0;
                    prefs.edit().putInt(PREF_UNIT, unitMul).apply();
                }
            }
        } else if (unitMul == 1 && !plugged && screenOn && raw != 0) {
            plugMaHealLevel = -1;
            plugMaHealSum = 0;
            // Under 5 mA with the screen on is impossible: persistent small raw values mean the sensor reports mA.
            if (mag < SCREEN_ON_UA_FLOOR) {
                if (++tinyUaRun >= UNIT_SAMPLES) {
                    unitMul = 1000;
                    bigSamples = 0;
                    smallSamples = 0;
                    tinyUaRun = 0;
                    prefs.edit().putInt(PREF_UNIT, unitMul).apply();
                }
            } else {
                tinyUaRun = 0;
            }
        } else if (!charging) {
            plugMaHealLevel = -1;
            plugMaHealSum = 0;
        }
        // Undecided, only a large reading out of the battery is unambiguous (µA). On the charger 12,000 can be a
        // real 12 A in mA, and a small reading can be either unit.
        boolean unitKnown = unitMul != 0 || (!plugged && mag > MA_LIMIT);
        int mul = unitMul != 0 ? unitMul : (mag > MA_LIMIT ? 1 : 1000);
        long ua = (long) raw * mul;
        if (Math.abs(ua) > SensorNormalizer.MAX_PLAUSIBLE_UA) {
            return 0;
        }

        if (unitKnown && inverted < 0) {
            long m = Math.abs(ua);
            if (!plugged && m > 20_000) {
                if (ua > 0) {
                    invertedVotes++; // unplugged, a positive (charging) reading means the sign is flipped
                } else {
                    normalVotes++;
                }
            } else if (activeCharge && chargeSafe && m > 50_000) {
                if (ua > 0) {
                    normalVotes++;
                } else {
                    invertedVotes++;
                }
            }
            if (normalVotes + invertedVotes >= SIGN_SAMPLES) {
                inverted = invertedVotes > normalVotes ? 1 : 0;
                wrongSignRun = 0;
                prefs.edit().putInt(PREF_INVERTED, inverted).apply();
            }
        } else if (unitKnown && inverted >= 0 && !plugged) {
            wrongPlugSignLevel = -1;
            wrongPlugSignRun = 0;
            // Self-heal a wrong sign latch: unplugged the battery cannot gain >50 mA persistently.
            long signedUa = inverted == 1 ? -ua : ua;
            if (signedUa > SIGN_HEAL_UA) {
                if (++wrongSignRun >= SIGN_SAMPLES) {
                    inverted = 1 - inverted;
                    wrongSignRun = 0;
                    prefs.edit().putInt(PREF_INVERTED, inverted).apply();
                }
            } else if (signedUa < -SIGN_HEAL_UA) {
                wrongSignRun = 0;
            }
        } else if (unitKnown && inverted >= 0 && charging && level >= 0 && level < TAPER_LEVEL) {
            // Self-heal a wrong sign latch while plugged in: if level climbs >= 3% while reporting persistent drain.
            long signedUa = inverted == 1 ? -ua : ua;
            if (signedUa < -PLUG_SIGN_HEAL_UA) {
                if (wrongPlugSignLevel < 0 || level < wrongPlugSignLevel) {
                    wrongPlugSignLevel = level;
                    wrongPlugSignRun = 1;
                } else {
                    wrongPlugSignRun++;
                    if (wrongPlugSignRun >= SIGN_SAMPLES && level - wrongPlugSignLevel >= PLUG_SIGN_HEAL_LEVEL_GAIN) {
                        inverted = 1 - inverted;
                        wrongPlugSignLevel = -1;
                        wrongPlugSignRun = 0;
                        prefs.edit().putInt(PREF_INVERTED, inverted).apply();
                    }
                }
            } else if (signedUa > PLUG_SIGN_HEAL_UA) {
                wrongPlugSignLevel = -1;
                wrongPlugSignRun = 0;
            }
        } else {
            wrongPlugSignLevel = -1;
            wrongPlugSignRun = 0;
        }
        lastValid = unitKnown;
        return inverted == 1 ? -ua : ua;
    }

    private int readAverageSafe() {
        try {
            return source.currentAverage();
        } catch (RuntimeException e) {
            return Integer.MIN_VALUE;
        }
    }

    void recalibrate() {
        unitMul = 0;
        inverted = -1;
        bigSamples = 0;
        smallSamples = 0;
        tinyUaRun = 0;
        plugMaHealLevel = -1;
        plugMaHealSum = 0;
        normalVotes = 0;
        invertedVotes = 0;
        wrongSignRun = 0;
        wrongPlugSignLevel = -1;
        wrongPlugSignRun = 0;
        nowSeenNonZero = false;
        zeroNowRun = 0;
        readsZero = false;
        zeroRun = 0;
        lastValid = false;
        prefs.edit().remove(PREF_UNIT).remove(PREF_INVERTED).remove(PREF_ZERO).apply();
    }
}
