# Privacy Policy for BatteryX

**Effective date:** December 6, 2026  
**Package:** `com.batteryx`

## 1. Summary
**BatteryX does not collect, transmit, sell, or share any personal or device data.** Everything stays 100% local on your device.

## 2. Data Stored Locally on Your Device
To calculate battery health, screen-on time, charging curves, and temperature statistics, BatteryX reads standard Android battery telemetry (battery level, charging state, current, voltage, temperature, and screen on/off state) and stores measurement history solely in a local SQLite database inside the app's private storage on your phone.

- No account, login, or personal information is required.
- No analytics SDKs, crash reporters, ad networks, or third-party runtime libraries are included.
- Android cloud backup is disabled (`allowBackup="false"`).

## 3. User-Initiated Export & Deletion
- **Export:** You can optionally export local measurement logs to a ZIP archive via *Settings → Export all logs*. The file is written only to the location you select in Android's system file picker.
- **Deletion:** You can permanently delete all locally stored logs and settings at any time via *Settings → Erase all data* or by uninstalling the app.

## 4. Permissions Used
- `FOREGROUND_SERVICE` & `FOREGROUND_SERVICE_SPECIAL_USE`: Keeps continuous battery measurement active reliably.
- `WAKE_LOCK`: Used only while actively measuring a charge session; never held during unplugged standby.
- `RECEIVE_BOOT_COMPLETED`: Resumes measurement automatically after device reboot.
- `POST_NOTIFICATIONS` & `VIBRATE`: Strictly opt-in; used only if you enable Live status notification, Charge limit alarm, or Overheat alert in Settings.

## 5. Contact & Source Code
BatteryX is open-source under the MIT License: https://github.com/falseimagery/BatteryX
