# BatteryX

**BatteryX** is a lightweight, local-first Android battery analytics app built around direct hardware measurements and transparent statistics. It tracks screen-on time, standby drain, real battery health, charging curves, cycle wear, and battery temperature in a pure AMOLED-black interface—with zero ads, zero telemetry, zero third-party runtime libraries, and an APK under 180 KB.

## Screenshots

<p align="center">
  <img src="screenshots/1.png" width="18%" alt="Overview tab" />
  <img src="screenshots/2.png" width="18%" alt="Health tab" />
  <img src="screenshots/3.png" width="18%" alt="Charges tab" />
  <img src="screenshots/4.png" width="18%" alt="Thermal tab" />
  <img src="screenshots/5.png" width="18%" alt="Settings" />
</p>

<p align="center">
  <em>Overview &amp; SoT · Battery Health · Charge Curve · Thermal Timeline · Settings</em>
</p>

---

## Highlights

- **Ultra-lightweight & self-contained:** Written in plain Android Java with zero external runtime dependencies. Everything runs locally on your device—internet access is only used when you manually tap **Check for updates** in Settings.
- **One-tap in-app updater:** Check for new GitHub Releases right inside Settings, preview the changelog, and update in-place with SHA-256 verification without manually downloading from a browser.
- **4-tab OLED dashboard:** Compact, single-screen-fitted **Overview**, **Health**, **Charges**, and **Thermal** tabs with interactive, touch-scrubbable charts and collapsible diagnostic cards.
- **Honest confidence scores:** Both screen-on time and battery health include calibrated confidence numbers that tell you how reliable each estimate actually is—and wait until enough real data exists rather than guessing.
- **Zero standby penalty:** Uses a CPU wake lock only while actively measuring a charge session; unplugged standby lets the phone enter deep sleep normally.
- **Complete local data export:** Export every recorded event, charge curve, discharge segment, and temperature reading as a clean ZIP archive of CSV files and `summary.json`.
- **Bilingual & configurable:** Full English and Turkish localization, `°C` / `°F` switching, and customizable measurement windows.

---

## Dashboard Tabs

Everything lives inside a compact, pure-AMOLED 4-tab dashboard with interactive touch-scrubbable charts (drag across any graph to inspect exact timestamps and values) and collapsible diagnostic cards:

1. **Overview**
   - Switchable **24H Battery Level & Screen-On Timeline** and **14D Daily Screen-On Time** bar chart.
   - KPI strip: `Full SoT`, `On Rate`, `Standby`, and `Sleep` share.
   - Collapsible cards: *Drain Breakdown*, *SoT Backtest & Confidence*, and *Live Cell & Sensor Telemetry*.
2. **Health**
   - **Health Capacity Trend** chart across `30D`, `90D`, or `ALL` valid charges, plotting individual sessions, rejected outliers, and the trend line.
   - KPI strip: `Health`, `Est. Cap`, `Conf ±2%`, and `To 80%`.
   - Collapsible cards: *Statistical Uncertainty Budget*, *Capacity Cross-Check Sources*, and *Cycle Count & Ageing Model*.
3. **Charges**
   - Interactive **Charge Curve** showing battery percentage, charging power (`W`), and battery temperature over time for the active or any selected past charge.
   - KPI strip: `Gain`, `Peak W`, `To 100%` (time it took to reach 100%, excluding idle time left plugged in afterward), and `Avg 0→100` (30-day average estimated full-charge time).
   - Collapsible cards: *Selected Charge Session*, *Recent Charge Log (Tap to Plot)*, and *30-Day Charging Summary* (including average estimated `0% → 100%` time, mean charging temperature, and full-termination count).
4. **Thermal**
   - Switchable **24H**, **7D**, and **30D** temperature timelines with thermal zone coloring.
   - KPI strip: `Min`, `Avg`, `Max`, and `Now`.
   - Collapsible cards: *Thermal Zone Distribution (7d)* (`Cool`, `Nominal`, `Warm`, `Hot`), *Temperature by State* (charging, screen-on, screen-off), and *Thermal Stress & Cadence*.

---

## How Measurements Work

### Screen-On Time & Empirical Confidence

- **Pure continuous screen-on time:** Calculates how long the screen would stay on continuously at your measured screen-on drain rate (excluding standby drain) over your chosen data window (default 7 days).
- **Two calculation methods:**
  - *Measured current (default):* Integrates live battery current (`mA`) over screen-on segments using the trapezoid rule and converts `mA` to `%/h` using your battery's measured `mAh per 1%`.
  - *Battery `%` drop:* Divides actual displayed percentage drop by wall-clock screen-on time (also used automatically on devices without a working current sensor).
- **Empirical confidence (replay backtest):** Instead of a theoretical guess, BatteryX replays its own prediction rule across your past history (60–400 days) using non-overlapping independent checks and measures how often past estimates landed within `±20%` of the real screen-on duration that followed. Confidence appears once at least 4 independent checks are available.

### Standby Drain & Deep Sleep

- BatteryX does **not** hold a wake lock when unplugged and screen-off, so the phone sleeps naturally.
- Standby drain uses the hardware fuel gauge's charge counter when verified as a real sensor measurement; otherwise it falls back to whole-percentage drop once enough standby time or drop accumulates.
- **Deep sleep share & drain split:** Measures exact kernel CPU sleep (`elapsedRealtime − uptimeMillis`) so even brief sub-minute sleep naps are counted cleanly without letting wake-up spikes contaminate standby drain or discharge cross-checks, and splits screen-off awake `mA` from residual deep-sleep `mA` (capped at the awake drain rate).

### Battery Health & Cross-Check Confidence

- **Edge-to-edge charge capacity:** During charging, BatteryX integrates measured current between the widest clean, pause-free interior battery-percentage transitions (`mAh ÷ % gained × 100`). Extra energy absorbed after reaching 100% during CV top-off (`overcharge_mah`) is logged separately so it never biases partial-vs-full capacity estimates.
- **Pause, bypass & coverage guard:** Pauses longer than 60 seconds and implicit bypass/charge-limit holds (`< 50 mA` below 95%) automatically release the wake lock and split the measurement run so overnight holds never inflate capacity. Sessions must also achieve at least 98% measurement coverage between edges.
- **Outlier rejection & early readings:** Valid sessions within your health window (default 30 days, minimum 50% gain with a 20% early fallback) are weighted by their measured span, with a 3-session early outlier guard and MAD filtering once 4 or more sessions exist.
- **Multi-source cross-check & uncertainty budget:** Charge-measured capacity is cross-checked against independent discharge-measured capacity, a multi-level hardware fuel gauge tracker (8+ distinct levels with half-percent quantization alignment), and Android 14+'s native State of Health (`1–99%`, ignoring `100%` stubs). Confidence (`±2%`) combines random session-to-session scatter (Student's *t* distribution) with systematic sensor gain and cross-check offset uncertainty.
- **Automatic dual-cell (2S/2P) scaling:** Automatically detects dual-cell packs from pack voltage (`≥ 6 V`) or paired `CHARGE_COUNTER / CURRENT_NOW` ratios and reconciles pack current with 1S-equivalent design capacity without ever mis-scaling worn single-cell batteries.
- **Learned charging ETA:** Learns your device's actual 5%-SoC median charging curve per plug type and rescales dynamically to live charging current when you switch chargers.

### Cycle Count & Time to 80% Health

- Reads Android 14+'s hardware cycle count when genuinely supported (filtering out stuck-at-zero HAL stubs) alongside BatteryX's own tracked full-charge cycles, normalized voltage- and temperature-weighted wear cycles (`0% → 100%` at room temperature = `1.00` cycle, `0% → 80% ≈ 0.19` cycles for modern Li-ion and Silicon-Carbon packs), and charge wear efficiency.
- Estimates remaining time until 80% health using your rated cycle pace plus calendar ageing (`2.5%/yr`), and automatically switches to a temperature-adjusted robust least-squares wear trend once at least 30 days of statistically significant measured decline exist.

### Self-Calibrating Sensors & Hardware Quirk Recovery

Android devices vary widely in how they report battery telemetry. BatteryX automatically calibrates current unit (`µA` vs. `mA`) and polarity, rejects broken sentinel/spike readings (`> 25 A`), safely falls back to `CURRENT_AVERAGE` when `CURRENT_NOW` is missing or stuck at zero, prioritizes vendor-overlaid `PowerProfile` capacity over AOSP `1,000 mAh` stubs, auto-detects `CHARGE_COUNTER` (`µAh` vs. `mAh`), whole-`°C` temperature kernels, and Float/Double/microvolt/stub voltage extras, recovers automatically via sticky broadcast polling if an OEM ROM stalls battery broadcasts, and lets you manually recalibrate from Settings at any time.

---

## Full Data Export

Open **Settings → Export all logs** to save a timestamped ZIP archive (`BatteryX-export-YYYYMMDD-HHmm.zip`) containing:

| File | Contents |
|---|---|
| `README.md` | Schema documentation, unit conventions, and measurement notes |
| `summary.json` | Device info, settings, sensor calibration state, and all current computed metrics |
| `events.csv` | Chronological log of battery, screen, and charging state changes |
| `segments.csv` | Every unplugged screen-on and screen-off segment with duration, coverage, and energy |
| `charges.csv` | Every charge session with start/end levels, `to 100%` time, capacity estimate, and temperature |
| `charge_samples.csv` | High-resolution charge curves (every 30 s and on every 1% step) |
| `discharges.csv` | Full unplug-to-plug-in discharge cycles |
| `temperatures.csv` | Battery temperature samples (every minute and on `≥ 1 °C` jumps) |

---

## Settings

- **General:** Language (`English` / `Türkçe`), Temperature unit (`°C` / `°F`).
- **Screen-on time:** Calculation method (`Measured current` or `Battery % drop`), Data window.
- **Battery:** Health window, Minimum charge gain, Rated cycles to 80%, Custom design capacity (with auto-detection).
- **Device:** Current sensor status & recalibration, Battery optimization shortcut (for reliable background measurement), and **Check for updates** (manual one-tap GitHub Releases updater).
- **Data:** Export all logs (ZIP), Erase all data.

---

## Privacy & Permissions

All battery measurements, statistics, and history stay **100% local on your device** in a private SQLite database (`android:allowBackup="false"`). BatteryX has zero ads, zero analytics, and zero background network activity.

You do **not** need an internet connection to use BatteryX—the GitHub release APK only uses `INTERNET`, `REQUEST_INSTALL_PACKAGES`, and `UPDATE_PACKAGES_WITHOUT_USER_ACTION` when you manually tap **Settings → Check for updates** to check GitHub Releases, verify the APK's SHA-256 digest, and install an update directly in-app. *(F-Droid builds compiled with [build.sh](build.sh) automatically strip all updater permissions and the update receiver for a purely offline build.)*

Permissions declared in [AndroidManifest.xml](app/src/main/AndroidManifest.xml):

| Permission | Purpose |
|---|---|
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keeps background battery measurement running reliably |
| `RECEIVE_BOOT_COMPLETED` | Automatically resumes measurement after a device reboot or app update |
| `WAKE_LOCK` | Held only while actively measuring a charging session; never held during unplugged standby |
| `INTERNET` *(GitHub build only)* | Used **only** when you manually tap *Check for updates* to fetch the latest GitHub Release (never in the background) |
| `REQUEST_INSTALL_PACKAGES` / `UPDATE_PACKAGES_WITHOUT_USER_ACTION` *(GitHub build only)* | Hands the SHA-256-verified update APK to Android's native installer when you tap *Update* |

---

## Installation

1. Download the latest **`BatteryX.apk`** from the [Releases](../../releases) page.
2. Open the APK on your Android device (Android 8.0 / API 26 or newer) and allow installation from your browser or file manager.
3. Open **Settings → Battery optimisation** inside BatteryX and set it to **Unrestricted** so Android does not stop background measurement.
4. For future releases, simply tap **Settings → Check for updates** inside BatteryX to check and update directly in-app.

Official release APKs are signed with certificate SHA-256:
```
A2:B5:F5:14:6B:3C:F2:24:71:8D:55:A6:60:92:16:B6:EB:1C:26:A3:2E:A0:3E:37:35:75:4C:1C:82:BE:61:43
```

---

## Building from Source

BatteryX builds directly with the Android SDK command-line tools via [build.ps1](build.ps1)—no Gradle wrapper or build-time downloads required.

### Prerequisites

- **JDK 21** (or any JDK 8+ with `javac` and `jar`)
- **Android SDK** with `platforms/android-35` and `build-tools/36.0.0` (set `ANDROID_HOME` or install to `%LOCALAPPDATA%\Android\Sdk`)
- *(Optional, for running tests)* `junit-4.13.2.jar` and `hamcrest-core-1.3.jar` placed under `tools/` (or auto-discovered from Android Studio / Gradle / Maven caches)
- A PKCS12/JKS signing keystore at `signing/batteryx-release.jks` (alias `batteryx`) and its password in `signing/keystore-password.txt`

### Build & Run Tests

**Windows (signed release + tests):**
```powershell
# Compile resources & Java, run all JUnit + simulation tests, dex, align, and sign BatteryX.apk
powershell -ExecutionPolicy Bypass -File .\build.ps1

# Optional flags:
#   -Debuggable   Build a debuggable BatteryX-debug.apk
#   -SkipTests    Skip running the desktop JUnit suite
```

**Linux / F-Droid (unsigned release APK):**
```bash
ANDROID_HOME=/path/to/android-sdk bash ./build.sh
# Outputs zipaligned unsigned BatteryX-unsigned.apk
```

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
    Calc.java               Core math (SoT, health, confidence, wear trends, ETA)
    ChargeMeter.java        Edge-to-edge charge integrator with pause splitting
    CurrentReader.java      Self-calibrating current sensor reader with spike/average guards
    SensorNormalizer.java   Hardware quirk normalisers (design, gauge, voltage, temp, dual-cell)
    GaugeTracker.java       Multi-level CHARGE_COUNTER full-capacity tracker
    PowerAccumulator.java   Trapezoidal current/power integrator
    SotBacktest.java        Empirical replay backtest for SoT confidence
    TDist.java              Student's t distribution utilities
    Db.java                 SQLite schema and queries
    Exporter.java           Full ZIP log exporter
    Updater.java            Manual-only HTTPS GitHub Releases updater with SHA-256 verification
    UpdateReceiver.java     PackageInstaller session callback receiver
    ...
  res/                      Vector icons, AMOLED theme, EN & TR string tables
app/src/test/java/com/batteryx/
  *Test.java                Unit tests and multi-session Monte Carlo accuracy simulations
build.ps1                   Zero-Gradle Windows PowerShell build & test pipeline
build.sh                    Zero-Gradle Linux / F-Droid unsigned APK build script
```

---

## License

BatteryX is released under the [MIT License](LICENSE).
