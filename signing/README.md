# BatteryX release signing key

- `batteryx-release.jks`: the PKCS12 keystore (alias `batteryx`, RSA 4096, valid 30 years).
- `keystore-password.txt`: its store and key password, on one line.

`build.ps1` signs with these by default. **Back both files up somewhere safe (not only on this PC).** Every
future update must be signed with this same key, or Android refuses to install it over the existing app, and the
only way out is uninstalling, which deletes all BatteryX data. Never share or commit these two files.

Certificate SHA-256: `A2:B5:F5:14:6B:3C:F2:24:71:8D:55:A6:60:92:16:B6:EB:1C:26:A3:2E:A0:3E:37:35:75:4C:1C:82:BE:61:43`
