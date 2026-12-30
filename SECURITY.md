# Security Policy

## Supported Versions

Only the latest release of BatteryX receives security fixes and updates.

| Version | Supported |
| ------- | --------- |
| Latest (`5.3.1`+) | Yes |
| Older releases | No |

## Reporting a Vulnerability

Please **do not** open a public issue or pull request for security vulnerabilities.

Report security issues privately through GitHub's Private Vulnerability Reporting:

- https://github.com/falseimagery/BatteryX/security/advisories/new

### What to Include

- BatteryX version (`Settings` footer) and where you installed it from
- Android version and device model
- Clear steps to reproduce the issue
- Impact assessment and any suggested fix, if you have one

### Response Expectations

BatteryX is maintained by a single developer in spare time. You can expect an acknowledgement within a few days, a confirmed fix plan once reproduced, and a coordinated release once a patch is verified.

## Security Model & Scope

BatteryX is designed with a minimal attack surface:

- **Local-only & 100% offline:** All logs and battery history stay inside private app storage (`android:allowBackup="false"`), with zero ads, analytics, third-party runtime dependencies, or network permissions.
- **Verifying official APKs:** Official GitHub release APKs are signed with certificate SHA-256:
  ```text
  A2:B5:F5:14:6B:3C:F2:24:71:8D:55:A6:60:92:16:B6:EB:1C:26:A3:2E:A0:3E:37:35:75:4C:1C:82:BE:61:43
  ```

### In Scope

- Exported components (`Activity`, `BroadcastReceiver`, `Service`) and intent handling
- Unintended local data exposure or path/export handling bugs
- Privilege or permission misuse

### Out of Scope

- Device-specific OEM battery sensor inaccuracies or kernel/HAL quirks
- Attacks requiring physical unlocked access or root privileges on the device
