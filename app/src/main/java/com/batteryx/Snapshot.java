package com.batteryx;

/** Everything the page shows (and the export's summary records), computed in one place by {@link Stats}. */
final class Snapshot {
    // Battery now
    boolean haveBattery;
    int level;
    int status;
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
    long sotEtaMs = -1;
    long fullSotMs = -1;
    double drainMa = Double.NaN;
    double pctPerHour = Double.NaN;
    /** The rate came from the % drop (the user's choice, or no usable current). */
    boolean sotFromPct;
    long onMsWindow;
    long onDurWindow;
    double onMahWindow;
    double onPctWindow;
    /**
     * Confidence 0-100: how often the time shown was within ±{@link Stats#SOT_TOLERANCE} of how long that much
     * battery really lasted, over the app's replayed past predictions (see SotBacktest); NaN while too few.
     */
    double sotConfidencePct = Double.NaN;
    /** The record behind it: checks made, window- & outcome-independent checks, early mode, share right and 95% CI. */
    int sotChecks;
    int sotIndependentChecks;
    int sotOutcomeIndependentChecks;
    boolean sotEarlyConfidence;
    double sotHorizonUsed = Double.NaN;
    double sotHitPct = Double.NaN;
    double sotHitLowPct = Double.NaN;
    double sotHitHighPct = Double.NaN;
    /** Relative uncertainty of mAh per % folded into each check (0 for the % method). */
    double sotConversionRelSd = Double.NaN;

    // Screen time since last charge vs estimation
    /** True when there is an active unplugged cycle or a previous completed cycle to compare. */
    boolean cycleAvailable;
    /** True while charging, displaying the last completed unplugged cycle until next unplug. */
    boolean cycleIsLast;
    /** True when cycleEstFullSotMs was locked before/at unplug rather than falling back to live fullSotMs. */
    boolean cycleEstLocked;
    long cycleStartWall = -1;
    long cycleEndWall = -1;
    int cycleStartLevel = -1;
    long cycleOnMs;
    long cycleOffMs;
    /** Active screen-on battery % consumed (displayed % + bounded live sub-1% progress). */
    double cycleActivePctUsed;
    /** Displayed whole-% battery dropped while screen was on. */
    double cycleActiveDisplayedPct;
    /** Displayed whole-% battery dropped while screen was off. */
    double cycleStandbyPctUsed;
    /** Baseline Full SoT estimate (ms for 100% screen-on) used for this comparison, or -1. */
    long cycleEstFullSotMs = -1;
    /** Estimated screen-on duration (ms) for cycleActivePctUsed, or -1. */
    long cycleEstForUsedMs = -1;
    /** Signed difference actual - estimated (ms). */
    long cycleDiffMs;
    /** Signed relative difference (actual - est) / est, or NaN while collecting. */
    double cycleSignedRelDiff = Double.NaN;
    /** Estimation accuracy 0..100 (%), or NaN while collecting (<15m or <5% active drop). */
    double cycleAccuracyPct = Double.NaN;
    /** Accuracy grade ({@link Calc#ACCURACY_GRADE_NONE} .. {@link Calc#ACCURACY_GRADE_OFF}). */
    int cycleAccuracyGrade = Calc.ACCURACY_GRADE_NONE;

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
    int healthSamples;
    int healthInlierSessions;
    int healthOutliers;
    int healthExcluded;
    boolean healthUsedCleanOnly;
    /** True when CHARGE_COUNTER behaves like level × constant rather than a real coulomb accumulator. */
    boolean ccSocDerived;
    /** Uncertainty budget (see Calc.health): scatter between charges in % of capacity, the random part's standard
     * error (fraction of capacity and health points) and degrees of freedom, the calibration's, and both together. */
    double healthScatterPct = Double.NaN;
    double healthRandomRelSe = Double.NaN;
    double healthRandomDf = Double.NaN;
    /** Leave-one-out variance ratio, charge vs discharge capacity difference, and the method bias it implies. */
    double healthLooRatio = Double.NaN;
    double healthCrossDiff = Double.NaN;
    double healthCrossExcess = Double.NaN;
    double healthMethodBias = Double.NaN;
    /**
     * Current-reading offset the cross-check implies (mA, signed), the relative midpoint correction made to the
     * health capacity for it, the shift of unknown sign left (relative and in health points), and the average
     * currents it was weighed by.
     */
    double healthOffsetMa = Double.NaN;
    double healthOffsetCorrection = Double.NaN;
    double healthMethodShift = Double.NaN;
    double healthMethodShiftPct = Double.NaN;
    double chargeMa = Double.NaN;
    double dischargeMa = Double.NaN;
    double healthRandomSePct = Double.NaN;
    double healthSystematicSePct = Double.NaN;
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
