package com.batteryx;

/** Everything the page shows (and the export's summary records), computed in one place by {@link Stats}. */
final class Snapshot {
    // Battery now
    boolean haveBattery;
    int level;
    int voltageMv;
    boolean dualCell;
    /** Cell-space multiplier (1 or 2) automatically applied to reconcile 2S/2P current readings with designMah. */
    int cellScale = 1;
    boolean charging;
    boolean chargeStalled;
    boolean chargeFull;
    /** Active charging stage (one of {@link Calc#CHARGE_PHASE_NONE} .. {@link Calc#CHARGE_PHASE_FULL}). */
    int chargePhase = Calc.CHARGE_PHASE_NONE;
    /** Live temperature change (°C) since the active charge started, or NaN when unplugged/unknown. */
    double chargeTempRiseC = Double.NaN;
    float tempC;
    boolean tempReported;
    boolean currentSupported;
    boolean siliconCarbon;
    int designMah;
    int detectedDesignMah;
    /** Android 14+ BATTERY_PROPERTY_STATE_OF_HEALTH (1..99), or -1 when unavailable or stubbed at 100. */
    int nativeSohPct = -1;
    /** Battery current now in mA, positive into the battery; NaN when not measurable (see Engine.liveMa). */
    double liveMa = Double.NaN;
    /** Live battery power in W (positive while charging, negative while draining); NaN when unknown. */
    double liveWatts = Double.NaN;
    /** Estimated ms remaining until 100% while actively charging, or -1. */
    long chargeEtaMs = -1;

    // Screen-on
    /** At 100% this includes {@link #extraPctAt100}; from a full charge it includes the whole charge after 100%. */
    long sotEtaMs = -1;
    long fullSotMs = -1;
    /** What the battery holds beyond the displayed 100% right now, in displayed %. */
    double extraPctAt100;
    double drainMa = Double.NaN;
    double pctPerHour = Double.NaN;
    /** The rate came from the % drop alone (the user's choice, or no usable current). */
    boolean sotFromPct;
    /** The rate blended measured current and % drop equally (Average mode). */
    boolean sotFromAvg;
    /** Ratio of Full SoT (Measured current) ÷ Full SoT (Battery % drop), or NaN until both are ready. */
    double sotMaPctRatio = Double.NaN;
    long onMsWindow;
    long onDurWindow;
    double onMahWindow;
    double onPctWindow;

    // Rolling data-window screen-on time accuracy (scored day-by-day against prior days)
    /** Rolling window length in days (matches Settings.sotWindowDays). */
    int stWindowDays;
    /** Number of qualifying days inside the rolling window scored against prior days. */
    int stScoredDays;
    /** Today's wall-clock screen-on time (ms). */
    long stTodayOnMs;
    /** Today's wall-clock screen-off unplugged time (ms). */
    long stTodayOffMs;
    /** Today's displayed active screen-on battery % dropped. */
    double stTodayActivePct;
    /** Total actual screen-on time (ms) across the scored days in the rolling window. */
    long stActualOnMs;
    /** Total estimated screen-on time (ms) for the active % used across the scored days, or -1. */
    long stEstForUsedMs = -1;
    /** Total active screen-on battery % used across the scored days in the rolling window. */
    double stActivePctUsed;
    /** Signed difference actual - estimated (ms) across the scored days. */
    long stDiffMs;
    /** Signed relative difference (actual - est) / est across the scored days, or NaN while collecting. */
    double stSignedRelDiff = Double.NaN;
    /** Active-% weighted day-by-day estimation accuracy 0..100 (%), or NaN while collecting. */
    double stAccuracyPct = Double.NaN;
    /** Accuracy grade ({@link Calc#ACCURACY_GRADE_NONE} .. {@link Calc#ACCURACY_GRADE_OFF}). */
    int stAccuracyGrade = Calc.ACCURACY_GRADE_NONE;

    // Standby
    double offPctPerHour = Double.NaN;
    double offMa = Double.NaN;
    /** Directly measured screen-off awake drain (mA), and residual deep-sleep drain (mA, capped at awake). */
    double offAwakeMa = Double.NaN;
    double deepSleepMa = Double.NaN;
    /** The standby rate came from the trusted fuel gauge rather than whole-% steps. */
    boolean offFromGauge;
    double deepSleepFraction = Double.NaN;
    long offDurWindow;

    // Capacity
    /** mAh one displayed % is worth, used to turn mA into %/h, and where it came from (one of SOURCE_*). */
    double perPctMah;
    int perPctSource;
    double fuelGaugeMah = -1;
    boolean fuelGaugeIsDesign;
    boolean fuelGaugeUsable;
    boolean gaugeTrusted;
    int gaugeDistinctLevels;
    double gaugeSpreadPct = Double.NaN;
    double dischargeCapacityMah = -1;
    double dischargeMeasuredMah;
    double dischargeMeasuredPct;
    /** Unbroken runs of segments the discharge capacity pools, and its relative uncertainty from whole-% steps. */
    int dischargeRuns;
    double dischargeStepRelSd = Double.NaN;

    // Health
    static final int HEALTH_SRC_NONE = 0;
    static final int HEALTH_SRC_CHARGES = 1;
    static final int HEALTH_SRC_CHARGES_PARTIAL = 2;
    static final int HEALTH_SRC_OS = 3;
    static final int HEALTH_SRC_GAUGE = 4;

    double healthPct = Double.NaN;
    double healthCapacityMah = -1;
    int healthSource = HEALTH_SRC_NONE;
    /** Confidence tier ({@link Calc#HEALTH_CONF_NONE} .. {@link Calc#HEALTH_CONF_VERIFIED}). */
    int healthConfidenceTier = Calc.HEALTH_CONF_NONE;
    /** Charge-session measured capacity and health % (kept even when OS SOH or fuel gauge is the headline). */
    double measuredCapacityMah = -1;
    double measuredHealthPct = Double.NaN;
    /** The same charges' mAh per 100 displayed %, without the charge after 100%, or -1. */
    double displayCapacityMah = -1;
    /** The charge after 100% is part of the health figure. Without it health can read several points too low. */
    boolean healthReserveKnown;
    /** Size of the charge after 100% (% of what 100 displayed % hold), NaN until learned, and from how many charges. */
    double reservePct = Double.NaN;
    int reserveCharges;
    /** Database ids of the charges behind the health figure, and of those rejected as outliers. */
    java.util.Set<Long> healthUsedIds = new java.util.HashSet<>();
    java.util.Set<Long> healthOutlierIds = new java.util.HashSet<>();
    /** Fuel gauge minus measured, in health points; NaN when the gauge isn't usable. */
    double gaugeDiffPoints = Double.NaN;
    int healthSamples;
    int healthInlierSessions;
    int healthOutliers;
    int healthExcluded;
    boolean healthUsedCleanOnly;
    /** True when health evaluation fell back to partial charges (>= 20%) because no strict charges existed. */
    boolean healthUsedPartial;
    /** True when CHARGE_COUNTER is proven to be level × a constant rather than a measurement. */
    boolean ccSocDerived;
    /**
     * Session spread (max deviation from weighted median, %), charge-vs-discharge difference, average currents,
     * standard errors (health points) and the chance (%) of being within 3 points.
     */
    double healthScatterPct = Double.NaN;
    double healthCrossDiff = Double.NaN;
    double healthCrossExcess = Double.NaN;
    double chargeMa = Double.NaN;
    double dischargeMa = Double.NaN;
    double healthRandomSePct = Double.NaN;
    double healthSePct = Double.NaN;
    double healthConfidencePct = Double.NaN;

    // Wear
    /** Lifetime cycles the phone reports (Android 14+), or -1. */
    int phoneCycles = -1;
    /** True when phoneCycles looks genuine (not a stuck-at-zero HAL stub after BatteryX counted cycles). */
    boolean phoneCyclesValid;
    double cyclesTotal;
    /** Normalised voltage- and temperature-weighted wear cycles (0%→100% nominal = 1.00 wear cycle). */
    double wearCyclesTotal;
    double wearCyclesPerDay = Double.NaN;
    /** Charge wear efficiency: cyclesTotal ÷ wearCyclesTotal (e.g. ~3–4× when stopping near 80%). */
    double chargeEfficiency = Double.NaN;
    double cyclesPerDay = Double.NaN;
    long firstDataWall = -1;
    long daysTo80 = -1;
    long ratedDaysTo80 = -1;
    long trendDaysTo80 = -1;
    /** True when daysTo80 comes from the measured wear trend rather than the rated pace. */
    boolean wearFromTrend;
    /** The health trend's least-squares fit over every valid charge, in health points per day. */
    int trendPoints;
    double trendSpanDays = Double.NaN;
    double trendSlopePerDay = Double.NaN;
    double trendSlopeSePerDay = Double.NaN;
    /** The fit falls significantly and precisely below zero, so it counts as measured wear. */
    boolean trendPrecise;
    /** Temperature was taken out of the fit, and the health change per °C it found (NaN without). */
    boolean trendWithTemperature;
    double trendPerDegree = Double.NaN;

    // Temperature today
    double todayMinC = Double.NaN;
    double todayAvgC = Double.NaN;
    double todayMaxC = Double.NaN;
}
