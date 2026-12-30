# BatteryX

**BatteryX** is a lightweight, local-first Android battery analytics app built around direct hardware measurements and transparent statistics. It tracks screen-on time, standby drain, real battery health, live charging phases and curves, cycle wear, and battery temperature in a pure AMOLED-black interface—with zero ads, zero telemetry, zero third-party runtime libraries, and an APK of about 200 KB.

[Now available on Google Play Store](https://play.google.com/store/apps/details?id=com.batteryx)

## Screenshots

<p align="center">
  <img src="docs/screenshots/01-showcase.png" width="23%" alt="BatteryX Showcase" />
  <img src="docs/screenshots/02-overview.png" width="23%" alt="Overview tab" />
  <img src="docs/screenshots/03-screen-time.png" width="23%" alt="Screen Time Accuracy & 14D SoT" />
  <img src="docs/screenshots/04-health.png" width="23%" alt="Battery Health tab" />
</p>
<p align="center">
  <img src="docs/screenshots/05-charges.png" width="23%" alt="Charge Curve tab" />
  <img src="docs/screenshots/06-thermal.png" width="23%" alt="Thermal Timeline tab" />
  <img src="docs/screenshots/07-settings.png" width="23%" alt="Settings screen" />
</p>

<p align="center">
  <em>BatteryX · Overview · Screen Time Accuracy · Battery Health · Charge Curve · Thermal Timeline · Settings</em>
</p>

---

## Highlights

- **100% offline & ultra-lightweight:** Written in plain Android Java with zero external runtime dependencies and **zero internet or package-install permissions**. Everything stays strictly local on your device.
- **4-tab OLED dashboard with Tap-to-Explain guide:** Compact, single-screen-fitted **Overview**, **Health**, **Charges**, and **Thermal** tabs with interactive, touch-scrubbable charts, collapsible diagnostic cards, clear first-launch learning hints, and plain-English tap-to-explain dialogs on technical rows.
- **Opt-in live status notification & alarms:** Silent by default with zero notification clutter; optionally enable a compact live status bar notification, a ringing **Charge Limit Alarm** (with estimated wear savings), or an **Overheat Alert** right inside Settings.
- **Rolling SoT accuracy & health confidence:** Scores screen-on time predictions day-by-day across your rolling data window against prior days right in the Overview KPI strip (never resetting on short top-ups), and only calls battery health verified when several charges agree and the charge after 100% has been measured.
- **Zero standby penalty:** Uses a CPU wake lock only while actively measuring a charge session; unplugged standby lets the phone enter deep sleep normally.
- **Complete local data export:** Export every recorded event, charge curve, discharge segment, and temperature reading as a clean ZIP archive of CSV files and `summary.json`.
- **Clean & configurable:** `°C` / `°F` switching, customizable measurement windows, and full Charge History browsing with manual exclude/delete controls.

---

## Dashboard Tabs

Everything lives inside a compact, pure-AMOLED 4-tab dashboard with interactive touch-scrubbable charts (drag across any graph to inspect exact timestamps and values) and collapsible detail cards (the primary card in each tab opens by default):

1. **Overview**
   - Switchable **24H Battery Level & Screen-On Timeline** and **7D / 14D Daily Screen-On Time** bar chart.
   - KPI strip: `Full SoT`, `On Rate`, `Off Rate`, and color-coded `Accuracy` (rolling day-by-day screen-on time prediction accuracy across your data window).
   - Collapsible cards: *Drain Breakdown* (including `mA/%`, the ratio between measured-current Full SoT and battery-`%`-drop Full SoT), *Screen Time* (rolling window actual vs. estimated screen-on time, weighted day-by-day accuracy score, and today's screen-on/off time), and *Live Cell & Sensor Telemetry*.
2. **Health**
   - **Health Capacity Trend** chart across `30D`, `90D`, or `ALL` valid charges, connecting recorded sessions with a smooth green → amber → red gradient curve and fill, visible color-coded session dots, unlinked rejected outliers, and an `80%` threshold reference line.
   - KPI strip: color-coded `Health` (`≥ 85%` green, `> 80%` to `< 85%` amber, `≤ 80%` red, plus a replacement warning when health hits `80%` or lower), `Est. Cap`, `Confidence` (`Verified`, `Estimated`, `Calibrating`, or `Approx.`), and `To 80%`.
   - Collapsible cards: *Health Estimation & Quality*, *Capacity Sources*, and *Cycle Count & Ageing Model*.
3. **Charges**
   - Interactive **Charge Curve** showing battery percentage, charging power (`W`), current (`mA`), and battery temperature over time for the active or any selected past charge.
   - Live **Charging Status Breakdown** showing active phase (`FAST CC`, `CV TAPER`, `THERMAL`, `BYPASS`, or `FULL`) and session temperature rise (`Δ°C` / `Δ°F`).
   - KPI strip: `Gain`, `Avg W`, `To 100%` (time it took to reach 100%, excluding idle time left plugged in afterward), and `Avg 0→100` (30-day average estimated full-charge time).
   - Collapsible cards: *Live Charging Status / Selected Charge Session*, *Recent Charge Log* with a full **Charge History Browser** (filter by All / Health / Excluded, tap to plot any historical charge, manually exclude/include sessions from Health, or delete sessions), and *30-Day Charging Summary*.
4. **Thermal**
   - Switchable **24H**, **7D**, and **30D** temperature timelines with thermal zone coloring.
   - KPI strip: `Min`, `Max`, `Avg`, and `Now`.
   - Collapsible cards: *Thermal Zone Distribution (7d)* (`Cool`, `Nominal`, `Warm`, `Hot`), *Temperature by State* (charging, screen-on, screen-off), and *Thermal Stress & Cadence*.

---

## How Measurements Work

### Screen-On Time & Estimation Accuracy

- **Pure continuous screen-on time:** Calculates how long the screen would stay on continuously at your measured screen-on drain rate (excluding standby drain) over your chosen data window (default 7 days).
- **After a full charge:** The display stays at `100%` while the charge taken after `100%` drains. That time is left out of every `%/h` and `mAh per 1%`, so the estimate stays right below `100%`. At `100%`, screen-on time left includes what is still left of it, and `Full SoT` is the time from a completely full battery.
- **Three calculation methods:**
  - *Measured current (default):* Integrates live battery current (`mA`) over screen-on segments using the trapezoid rule and divides your stable battery capacity (measured charge health, OS State of Health, verified fuel gauge, or design capacity) by your average screen-on `mA`. Because charge health uses the same current sensor, hardware gain error cancels out without any whole-`%` lag from short phone unlocks.
  - *Average:* Blends the measured-current drain rate and the battery-`%`-drop drain rate 50/50 once both are available, falling back automatically to whichever method is ready first.
  - *Battery `%` drop:* Divides actual displayed percentage drop by wall-clock screen-on time (also used automatically on devices without a working current sensor).
- **Rolling data-window estimation accuracy:** Scores each qualifying day inside your data window (`≥ 15 min` screen-on and `≥ 5%` active drop) strictly against the Full SoT estimate computed only from the preceding days, so the estimate cannot look ahead at the day being graded and short top-up charges never reset tracking. Individual day accuracies are combined with an active-`%` weighted average so overestimates and underestimates on different days never cancel into a fake `100%`. Shows the color-coded accuracy score directly in the Overview KPI strip alongside today's screen-on/off time inside *Screen Time*.

### Standby Drain & Deep Sleep

- BatteryX does **not** hold a wake lock when unplugged and screen-off, so the phone sleeps naturally.
- Standby drain uses the hardware fuel gauge's charge counter when verified as a real sensor measurement; otherwise it falls back to whole-percentage drop once enough standby time or drop accumulates.
- **Deep sleep share & drain split:** Measures exact kernel CPU sleep (`elapsedRealtime − uptimeMillis`) so even brief sub-minute sleep naps are counted cleanly without letting wake-up spikes contaminate standby drain or discharge cross-checks, and splits screen-off awake `mA` from residual deep-sleep `mA` (capped at the awake drain rate).

### Battery Health & Multi-Source Calibration

- **Measured between whole-% steps:** While charging, BatteryX samples current every second and counts it with its sign, so drain while plugged in counts against the charge. Capacity uses only the charge between the moments the displayed level steps up, which removes the rounding error at plug-in and unplug. Gaps, restarts, and charge-limit holds are left out together with their `%`, so nothing is guessed.
- **The charge after 100%:** Many phones show `100%` before the battery is full and keep charging, and some report `FULL` right away. BatteryX measures from the moment `100%` shows until the current really stops, learns the size of that part from your complete charges, and adds it to charges you end earlier. The same battery therefore reads the same health whenever you unplug. Until one complete charge has been recorded, health is marked as calibrating because it can read too low.
- **Median of your latest charges:** Up to 25 recent qualifying charges in your health window (default 30 days, `≥ 50%` gain with a `≥ 20%` early fallback) are bounded to `[50%, 118%]` of design capacity and screened with a `±30%` median outlier filter. The latest 5 give the health figure as a median weighted by measured `%`.
- **Honest confidence:** `Verified` needs 5 clean charges within `5%` of their median, at least 2 complete charges, and health `≤ 100%`. The replacement warning only appears once health is at least `Estimated`.
- **Real counters only:** The hardware `CHARGE_COUNTER` is believed only after it was seen moving between whole-`%` steps, because some phones just report level × a fixed number. A proven counter stands in for health before the first charge and takes over when the current sensor fails, but never overrides measured charges.
- **OS State of Health:** Honors Android 14+'s native State of Health (`1–99%`, ignoring `100%` stubs) when supported, with your measured capacity alongside it.
- **Automatic dual-cell (2S/2P) scaling:** Automatically detects dual-cell packs from pack voltage (`≥ 6 V`), paired `CHARGE_COUNTER / CURRENT_NOW` ratios, or consistent half-scale session clusters and reconciles pack current with 1S-equivalent design capacity without ever mis-scaling worn single-cell batteries.
- **Learned charging ETA:** Learns your device's actual 5%-SoC median charging curve per plug type and adjusts to a slower or faster charger only where the charger, not the battery, sets the speed.

### Cycle Count & Time to 80% Health

- Reads Android 14+'s hardware cycle count when genuinely supported (filtering out stuck-at-zero HAL stubs) alongside BatteryX's own tracked full-charge cycles, normalized voltage- and temperature-weighted wear cycles (`0% → 100%` at room temperature = `1.00` cycle, `0% → 80% ≈ 0.19` cycles for modern Li-ion and Silicon-Carbon packs), and charge wear efficiency.
- Estimates remaining time until 80% health using your rated cycle pace plus calendar ageing (`2.5%/yr`), and waits until the charge after 100% is known. The phone's own cycle counter sets the pace once it has gained 10 cycles. It automatically switches to a temperature-adjusted robust least-squares wear trend once at least 30 days of statistically significant measured decline exist.

### Self-Calibrating Sensors & Hardware Quirk Recovery

Android devices vary widely in how they report battery telemetry. BatteryX automatically calibrates current unit (`µA` vs. `mA`) and polarity, rejects broken sentinel/spike readings (`> 40 A`), safely falls back to `CURRENT_AVERAGE` when `CURRENT_NOW` is missing or stuck at zero, prioritizes vendor-overlaid `PowerProfile` capacity over AOSP `1,000 mAh` stubs, auto-detects `CHARGE_COUNTER` (`µAh` vs. `mAh`), whole-`°C` temperature kernels, and Float/Double/microvolt/stub voltage extras, recovers automatically via sticky broadcast polling if an OEM ROM stalls battery broadcasts, and lets you manually recalibrate from Settings at any time.

---

## Full Data Export

Open **Settings → Export all logs** to save a timestamped ZIP archive (`BatteryX-export-YYYYMMDD-HHmm.zip`) containing:

| File | Contents |
|---|---|
| `README.md` | Schema v5 documentation, unit conventions, and measurement notes |
| `summary.json` | Device info, database coverage, diagnostic flags, settings, sensor calibration, 14-day SoT series, 30-day charging/thermal summaries, learned ETA profiles, and all current computed metrics |
| `daily_summary.csv` | Per-day local rollup of screen-on/off duration, energy, deep sleep share, charges, wear cycles, and min/avg/max temperature |
| `events.csv` | Chronological log of battery, screen, and charging state changes |
| `segments.csv` | Every unplugged screen-on and screen-off segment with duration, awake/sleep breakdown, coverage, and energy |
| `charges.csv` | Every charge session with start/end levels, how it ended, both measured capacity parts, health %, wear cycles, whether it is behind the current health figure, and temperature |
| `charge_samples.csv` | High-resolution charge curves (every 30 s and on every 1% step) |
| `discharges.csv` | Full unplug-to-plug-in discharge cycles |
| `temperatures.csv` | Battery temperature samples (every minute and on `≥ 1 °C` jumps) |

---

## Settings

- **General:** Temperature unit (`°C` / `°F`).
- **Notifications & alerts (all opt-in, off by default):** Live status bar notification, Charge limit ringing alarm (`75%–95%` with estimated wear savings for the same use), and Overheat alert (`38°C–45°C`).
- **Screen-on time:** Calculation method (`Measured current`, `Average`, or `Battery % drop`), Data window.
- **Battery health:** Health window, Minimum charge, Rated cycles to 80%, Design capacity (with auto-detection and a startup prompt if a device does not report it).
- **Device:** Current sensor status & recalibration, and Battery optimization shortcut (plus an automatic startup reminder whenever optimization is still restricted).
- **Data:** Export all logs (ZIP), Erase all data.

---

## Privacy & Permissions

All battery measurements, statistics, and history stay **100% local on your device** in a private SQLite database (`android:allowBackup="false"`). BatteryX has zero ads, zero analytics, and **no `INTERNET` permission**—it operates completely offline.

Permissions declared in [AndroidManifest.xml](app/src/main/AndroidManifest.xml):

| Permission | Purpose |
|---|---|
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keeps background battery measurement running reliably |
| `RECEIVE_BOOT_COMPLETED` | Automatically resumes measurement after a device reboot or app update |
| `WAKE_LOCK` | Held only while actively measuring a charging session; never held during unplugged standby |
| `POST_NOTIFICATIONS` / `VIBRATE` | Strictly opt-in: requested only if you enable Live status notification, Charge limit alarm, or Overheat alert in Settings |

---

## Installation

1. Download the latest **`BatteryX.apk`** from the [Releases](../../releases) page.
2. Open the APK on your Android device (Android 8.0 / API 26 or newer) and allow installation from your browser or file manager.
3. Open **Settings → Battery optimisation** inside BatteryX and set it to **Unrestricted** so Android does not stop background measurement.

Official release APKs are signed with certificate SHA-256:
```
A2:B5:F5:14:6B:3C:F2:24:71:8D:55:A6:60:92:16:B6:EB:1C:26:A3:2E:A0:3E:37:35:75:4C:1C:82:BE:61:43
```

---

## Building from Source

BatteryX is written in plain Java 8 with zero Gradle or third-party runtime dependencies. Compile directly with JDK 8+ and Android SDK command-line tools (`platforms/android-35`, `build-tools/36.0.0`):

1. Compile and link resources with `aapt2` (`--min-sdk-version 26 --target-sdk-version 35`).
2. Compile `app/src/main/java` and generated `R.java` with `javac -source 8 -target 8` against `android.jar`.
3. Convert compiled classes to `classes.dex` with `d8 --release --min-api 26`, package into the APK, align with `zipalign`, and sign with `apksigner`.
4. *(Optional)* Run the desktop unit tests in `app/src/test/java` with JUnit 4 (`junit-4.13.2.jar` + `hamcrest-core-1.3.jar`).

### Project Layout

```text
app/src/main/
  AndroidManifest.xml
  java/com/batteryx/
    MainActivity.java       Main activity hosting the 4-tab dashboard
    DetailedView.java       4-tab OLED dashboard UI and collapsible cards
    GraphView.java          Custom Canvas charts with touch scrubbing
    DetailedData.java       Cached time-series and analytics aggregation
    SettingsActivity.java   Settings screen, export trigger, and sensor calibration
    MonitorService.java     Foreground measurement service
    Engine.java             Live sampling, segment tracking, and session coordination
    Stats.java              Snapshot computation for UI and export
    Calc.java               Core math (SoT, screen-time accuracy, health, wear trends, ETA)
    ChargeMeter.java        Charge measurement between % steps and after 100%
    Reserve.java            Learns the charge after 100% and adds it to shorter charges
    CurveReplay.java        Re-measures charges recorded before v5.2
    CurrentReader.java      Self-calibrating current sensor reader with spike/average guards
    SensorNormalizer.java   Hardware quirk normalisers (design, gauge, voltage, temp, dual-cell)
    GaugeTracker.java       Multi-level CHARGE_COUNTER full-capacity tracker
    PowerAccumulator.java   Trapezoidal current/power integrator
    TDist.java              Student's t distribution utilities
    Db.java                 SQLite schema and queries
    Exporter.java           Full ZIP log exporter
    ...
  res/                      Vector icons, AMOLED theme, and string resources
app/src/test/java/com/batteryx/
  *Test.java                Unit tests and simulated phones charged the way people do
```

---

## License

BatteryX is released under the [MIT License](LICENSE).
