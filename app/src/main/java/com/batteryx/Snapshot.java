package com.batteryx;

/** Everything the page shows (and the export's summary records), computed in one place by {@link Stats}. */
final class Snapshot {
    // Battery now
    boolean haveBattery;
    int level;
    int status;
    int voltageMv;
    boolean dualCell;
    boolean charging;
    boolean chargeStalled;
    boolean chargeFull;
    float tempC;
    boolean tempReported;
    boolean currentSupported;
    int designMah;
    int detectedDesignMah;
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
    /** The record behind it: checks made, those whose outcomes don't overlap, share right and its 95% interval. */
    int sotChecks;
    int sotIndependentChecks;
    double sotHitPct = Double.NaN;
    double sotHitLowPct = Double.NaN;
    double sotHitHighPct = Double.NaN;
    /** Relative uncertainty of mAh per % folded into each check (0 for the % method). */
    double sotConversionRelSd = Double.NaN;

    // Standby
    double offPctPerHour = Double.NaN;
    double offMa = Double.NaN;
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
    double dischargeCapacityMah = -1;
    double dischargeMeasuredMah;
    double dischargeMeasuredPct;
    /** Unbroken runs of segments the discharge capacity pools, and its relative uncertainty from whole-% steps. */
    int dischargeRuns;
    double dischargeStepRelSd = Double.NaN;

    // Health
    double healthPct = Double.NaN;
    double healthCapacityMah = -1;
    int healthSamples;
    int healthOutliers;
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
