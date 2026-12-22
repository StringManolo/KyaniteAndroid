# Security policy

## Reporting a vulnerability

Please do **not** open a public issue. Use GitHub's private reporting: the **Security** tab of this repository, then **Report a vulnerability**. Include the app version, device, Android version and steps to reproduce.

## What protects what

| Feature | What it does | Limits |
| --- | --- | --- |
| Bundled rootfs | CI checks its SHA-256 and Ed25519 signature before packaging it | The APK signature is what protects the installed app |
| Encryption at rest | AES-256-GCM; the key is kept by Android Keystore or derived from your passphrase (PBKDF2) | A system is unpacked, unencrypted, while a session is running |
| PIN lock | Auto-lock, duress PIN and wipe after wrong PINs | It protects access through the app |
| Scheduled wipe | Destroys the key first, then overwrites and deletes the files | Overwriting flash storage is best effort; conditions are checked about every 30 minutes |
| Firewall | Asks and filters per connection; optional HTTP/1.x and HTTPS inspection | Off by default; not available in VM mode; PRoot is not a security boundary |
| Network switch | A local VPN with no way out blocks the app's traffic | Applies to this app only |

## Isolation

PRoot is **not** a security boundary. Users and file permissions inside it are for compatibility. Use VM mode if you need isolation.

## Logs

Inspection logs can contain passwords and personal data. Saving bodies is off by default.

See the [README](README.md) for how each feature works.
