🇺🇸 English | [🇪🇸 Español](README.es.md) | [🇷🇺 Русский](README.ru.md) | [🇨🇳 简体中文](README.zh-CN.md)

# KyaniteAndroid

A Termux alternative for advanced users: [**Kyanite**](https://github.com/StringManolo/Kyanite) (a small, memory-safe
Rust rootfs with `kpkg` and Brush) on Android, built from the
[KotlinApkTemplate](https://github.com/StringManolo/KotlinApkTemplate) and compiled entirely by GitHub Actions.

<p align="center">
  <img src="KyaniteDemoGIF.gif" width="320" alt="Kyanite demo">
</p>

🌐 **[Official website](https://stringmanolo.github.io/KyaniteAndroid/)** · User-friendly introduction, screenshots, features and download guide.

📱 **[Download Kyanite for Android](https://github.com/StringManolo/KyaniteAndroid/releases/latest/download/Kyanite.apk)**

- Kyanite runs under **proot** (our fork, [proot-firewall](https://github.com/StringManolo/proot-firewall)), not inside a Termux-style prefix.
- The Kyanite rootfs is the signed `kyanite-rootfs-aarch64.tar.xz` from the Kyanite releases, shipped inside the APK
  (about 8 MB). The CI verifies its SHA-256 and its Ed25519 signature before packaging it (see Build).
- Software installed afterwards comes from `kpkg` / `apt` inside Kyanite; the app itself does not care what is in the rootfs.
- Terminal emulation reuses Termux's `terminal-emulator` / `terminal-view`, built from [our fork](https://github.com/StringManolo/termux-app) (which fixes freezes when pasting large texts), with an extra-keys bar (ESC, TAB, CTRL, ALT, HOME, END, PGUP, PGDN, arrows; tap a modifier = one-shot, long-press = lock).
- `targetSdk 28` on purpose: newer targets cannot exec binaries from the app's data directory (W^X).
- A built-in **firewall** (2.0): per-connection questions, DNS names, HTTP/HTTPS inspection and ports for your servers. See [Firewall](#firewall-20).
- An integrated **desktop** (GUI): Openbox, panels, an app store, a file manager and sound, with no Termux:X11 needed. See [Desktop](#desktop-gui).
- Multi-user Kyanite: Linux users and groups, `sudo` and a first-run assistant that creates the initial user (see [First run](#first-run-environments-and-modes--button-always-available)).
- Builds for 64-bit (`Kyanite.apk`) and 32-bit ARM phones (`kyanite_v7.apk`). Available in English, Spanish, Russian and Simplified Chinese.

## First run, environments and modes (⚙ button, always available)

On the first launch of a new installation, the bundled Kyanite is installed as a system and started in **System + Normal** mode. This happens only once: if you delete that system later, nothing is installed again. If you had already configured the app, your choice is kept.

|            | **Normal**                            | **Ephemeral**                                  | **VM**                                           |
|------------|---------------------------------------|------------------------------------------------|--------------------------------------------------|
| **System** | proot on your installed Kyanite       | proot on a temp copy of it, wiped on exit      | QEMU, installed tree streamed into guest RAM     |
| **LiveCD** | proot on a persistent extraction      | fresh extraction every start, wiped on exit    | QEMU, shipped image streamed into guest RAM      |

**Users:** Kyanite has Linux users and groups (`useradd`, `usermod`, `userdel`, `groupadd`, `groupdel`, `passwd`, `chpasswd`), `sudo` and `visudo`, and a first-run assistant (`kyanite-firstrun`) that creates the initial user. PRoot does not provide kernel-enforced isolation, so users and file permissions give multi-user compatibility but are **not** a security boundary between processes in the same environment.

**Modes never interfere with each other's storage**

- Each **system** lives in `files/systems/<id>/` and is written only by System + Normal while it is the selected one.
  Apart from the one on first launch, systems are created, imported or downloaded explicitly in Settings > Systems.
- `LiveCD persistence` (`files/systems/livecd/`) is written only by LiveCD + Normal.
- Ephemeral uses `files/eph/*` and wipes it on exit (and on the next launch if the app was killed).
- VM writes nothing to disk. System + Ephemeral/VM only *read* the installed System and refuse to run if it is
  not installed (they never install it).
- The one explicit cross-access: a LiveCD session in a proot mode may bind the installed System at `/mnt/system`
  (read-write, opt-in in the settings), like a live CD mounting the hard disk to repair or back it up.
  Not available in VM mode.

**Ephemeral is disk, not RAM**: flash storage (F2FS, wear levelling) may keep remnants. **VM** is the only mode
with no disk traces: `qemu-system-aarch64` in TCG mode (no KVM for apps) boots a tiny initramfs that receives the
rootfs over a virtio-console port into a tmpfs. Much slower than proot; pick RAM and cores in the settings.
VM mode is optional at build time (`with-vm` in the workflow); the settings screen says what is missing if it is
unavailable and shows a diagnostics block.

## Firewall (2.0)

The firewall works in **System** and **LiveCD** sessions under proot, not in VM mode. It is off by default. Settings are in Settings > Firewall, and most apply from the next session start.

### Connections and rules

- **Ask before every network connection:** programs wait while you answer. You can allow or deny once, or save a rule. With no matching rule the app asks, allows or denies, as you choose.
- **Rules per environment**, by program, IP address or range, domain and port, organized in groups. The first matching rule wins. They can be imported and exported as JSON.
- **Names (local DNS):** shows the domain next to each address and lets rules use domains. Lookups made over HTTPS (DoH) or another port are not seen.
- **Connection log:** optional, encrypted by default.
- Local connections (`127.0.0.1`, `::1`) are allowed without asking by default.

To show the question over other apps, allow **Display over other apps**.

### HTTP and HTTPS inspection

Optional. A proxy inside the app reads HTTPS with a certificate authority that Kyanite creates. It is added to the certificate bundle of the session, which covers tools such as `curl`, `wget`, `git`, `apt`, `pip` and Node. It does not cover programs with their own certificate list (Go, Java, Firefox) or that pin certificates: their connections are refused.

Content rules use regular expressions on the URL, path, headers or body, and can note, block, replace or set a header. You can also hold messages and edit them live. Only HTTP/1.x is understood.

**Bodies kept in the log can contain passwords and personal data.** That option is off by default.

### Ports for your servers

Kyanite can listen on a public port and forward to a server running inside an environment, applying content rules, access lists and optional TLS. See [Incoming traffic and live editing](docs/INCOMING.md).

### `kyanite-firewall` command

When enabled, the command is available inside the environment to read the log and manage rules from scripts. It is read-only unless you allow changes, and each change asks for confirmation by default. **Any program in the environment can use it**, so keep confirmation on. Run `kyanite-firewall help`.

## Desktop (GUI)

A graphical desktop integrated in the app: **no Termux and no separate Termux:X11**. Switch it on in **Settings > Desktop**. It runs next to your terminal session (System or LiveCD under proot, not VM mode). The first time the GUI is switched on, its files are unpacked and Openbox, curl and urxvt are installed in the system (this can take a few minutes). How it works and the code map: [Kyanite Desktop in the app](docs/DESKTOP.md). The desktop itself is the [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop) project.

![The nine desktop themes](assets/desktop-themes.jpg)

<p align="center">
  <img src="assets/desktop-phone.jpg" width="80%" alt="On an upright phone, with KyaniteKeyboard">
</p>

- **Three ways to show it:** *Normal* (uses Kyanite's current window until the GUI is switched off), *Windowed* (its own floating window) or *Fullscreen* (its own full-screen window).
- **Themes and panels:** nine themes (`dojo`, `kyanite`, `panel`, `samurai`, `washi`, `sargadelos`, `cies`, `bandeira` and `meigas`). Each one has its own panel layout (menus, launchers, window list, virtual desktops and clock), Store look and wallpaper, and adapts to upright screens. Scaling goes from 100 % to 250 %, with an optional terminal at startup.
- **Wallpapers:** automatic rotation (every 1 to 60 minutes) in blurred, fill or fit mode.
- **Kyanite Store:** install apps with one click, without a visible terminal. It has search, an uninstall button and an install queue (one package operation at a time). Apps: SciTE, Visual Studio Code, Firefox ESR, Chromium, Google Chrome, Thunderbird, Geany, LibreOffice, GIMP, Burp Suite Community, Spotify, GitKraken, Evince, Xarchiver, Ristretto, MPV, SQLiteBrowser, FileZilla, Wireshark and OWASP ZAP.
- **Icons and launchers:** icons for the launchers, folders and files of your desktop folder, "Add to desktop" for any application, and launchers pinned to the panel.
- **File manager:** built in, with cut, copy, paste, rename, new folder and file, trash with restore, hidden files and keyboard shortcuts.
- **Right click on the touchscreen:** tap with two fingers at the same time on the element.
- **Keyboard in fullscreen:** in Fullscreen mode, press Back to open the on-screen keyboard.
- **Changing the window mode:** to leave fullscreen or switch to another mode, use the app's notification to open Settings, then go to Settings > Desktop > How it opens.
- **Touch input:** touchpad, touchscreen (a tap clicks where you tap) or raw touch for X programs.
- **Sound:** PulseAudio runs next to the desktop, so programs such as Chromium, Firefox and Spotify can play sound. It can be switched on or off in Settings > Desktop > Sound.
- **Terminal:** urxvt, with configurable color and opacity. Real transparency is optional and uses more battery.
- **Clipboard:** copy, paste, copy all and select text with multi-finger gestures, hardware keyboard shortcuts or an optional notification. By default, a four-finger tap opens the menu.
- **KyaniteKeyboard:** an optional separate keyboard that asks for no permissions. Install it from **Settings > Keyboard**; its theme can follow the desktop theme.
- **Tools:** restart the desktop. To see diagnostics, tap the Environment tab of Settings eight times. Edit `~/.config/kyanite/desktop.conf` inside Kyanite for more options.

Limits: there is no GPU acceleration (applications use software rendering, so heavy graphics and WebGL can be slow). The GUI option may become unchecked after completely closing and reopening the app; this is intentional for now, to keep the app reachable if the GUI crashes. Enable it again in Settings > Desktop.

## Window and appearance

- **Fullscreen** or **Floating window** (needs "Display over other apps"). The floating window can be dragged
  anywhere (even partly off-screen), resized freely (◢ corner), rotated (↻: 90°, long-press 15°), pinned (PIN locks
  position/size/rotation and is remembered), made transparent (◐ slider) and minimized (—): while minimized the
  window is gone and the notification offers *Restore*, *Settings* and *Exit*. Tap the terminal to give the window
  the keyboard; tap outside to release it. Non-right-angle rotations leave transparent corners that still capture
  touches (Android limitation).
- **Appearance** (applies instantly, no restart): colour scheme (Dark, Solarized, Dracula, Nord, Gruvbox, Matrix,
  Light), font size and bold. Pinch-to-zoom also changes the font size.

## Settings (tabs)

- **Firewall**: see [Firewall](#firewall-20).
- **Desktop**: see [Desktop](#desktop-gui).
- **Environment**: system / LiveCD, mode VM RAM and cores, window mode, wake lock (off by default), opt-in access to
  shared storage (`/sdcard`, `~/storage/shared`; needs the Android permission, like `termux-setup-storage`, but on demand).
- **Systems**: several systems at once; create from the shipped Kyanite, import (tar, tar.gz, tar.xz, `.kya`),
  download (Kyanite latest release, Alpine, Ubuntu Base and Arch Linux ARM catalog with checksum verification where upstream publishes one, or any
  URL + optional SHA-256), rename, duplicate, delete (optionally with random overwrite), export (tar.gz / tar.xz / `.kya`),
  snapshots and restore.
- **Appearance**: language (English, Spanish, Russian, Simplified Chinese), 28 colour schemes (including Vim-inspired ones) plus a fully custom palette, font size and bold.
- **Security**
  - PIN lock (+ re-lock timeout, + duress PIN, + wrong-PIN lockout).
  - Compression and AES-256-GCM encryption *at rest*: a system that is not in use is stored as an archive and unpacked
    only while a session runs. The key is generated by the app (Android Keystore) or derived from your passphrase; it can
    be re-wrapped, rotated (re-encrypts everything) or removed at any time.
  - Privacy: block screenshots / hide from Recents, hide notification content, block clipboard, clear it on exit, end the
    session when the screen turns off.
  - Scheduled wipe: after N hours without opening the app, on a date, after N wrong PINs, on the duress PIN, or when USB
    debugging is enabled. It destroys the key first (crypto-shredding), overwrites files with CSPRNG data, deletes them and
    can fill the free space with random files (anti-forensics). Conditions are polled about every 30 min.
- **Network**: master switch. Off = a local VPN with no exit drops all traffic of the app (and of every process inside
  it), the VM gets no NIC, and the app does not download or open the browser.
- **Updates**: none / manual (opens the releases page) / automatic (default every 8 h: check, download, offer install).

VM notes: the guest boots an Alpine `linux-virt` arm64 kernel (Kyanite has no kernel of its own yet) under QEMU TCG
(software emulation, no KVM), so expect roughly 10-40 s to the prompt on a phone even for a tiny rootfs like Kyanite; the rootfs transfer itself takes seconds. If the console stops
at a `[kya]` message for minutes, something is wrong and the rescue shell / last message tells which step. Typing `exit`
in the guest shell (PID 1) powers the VM off, which ends the session.

Robustness: the app never closes by itself. If a session ends (you type `exit`, a VM powers off, a start fails) it stays
open with Restart / Settings buttons, and after a failed or very short session it does not relaunch automatically (no
crash loops). Systems are re-packed (compressed / encrypted) before the service stops, and the plain tree is invalidated
before it is deleted, so an interrupted exit can never leave a half-deleted "valid" system; a leftover tree is re-packed
on the next start.

Limits worth knowing: proot is not a security boundary (use VM mode for isolation); overwriting on flash storage is best
effort (crypto-shredding is the strong guarantee); Android never allows silent installs, so an update always needs your
confirmation and must be signed with the same key.

## Build

Push to GitHub. `.github/actions/prepare-assets`:

1. downloads proot and the `kyanite-firewall` client from the [proot-firewall](https://github.com/StringManolo/proot-firewall) releases (checked against its `SHA256SUMS`);
2. for aarch64 with VM enabled, downloads QEMU from the Termux apt repo, builds the VM kernel/initramfs (`bash/build_vm_assets.py`) from Alpine's `linux-virt` and `busybox-static`
   (`VM_KERNEL=debian` switches to Debian's kernel, `ALPINE_BRANCH` pins an Alpine branch) and packs them with QEMU
   into one `assets/vm/engine.tar.xz` (`bash/pack_vm_engine.sh`) that the app unpacks on first VM use;
3. fetches the Kyanite rootfs (`bash/fetch-rootfs.sh`): downloads the release, checks its SHA-256, verifies the
   Ed25519 signature against the key pinned in `bash/kyanite-release.pub`, and re-compresses it with `xz -6` so the
   app can unpack it with a small heap. Use the `kyanite-tag` input of the action (or `KYANITE_TAG`) to pin a release
   such as `v0.1.1`; the default is the latest one. A release without a valid signature fails the build
   (`KYANITE_ALLOW_UNSIGNED=1` overrides that).
4. unless `with-gui` is `false`, ships the desktop (`bash/fetch-gui.sh`): the X server (prebuilt, in `third_party/termux-x11`, checked against its `SHA256SUMS`), the native `libkyanite-desktop.so` and the GUI pack from a [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop) release (the `desktop-tag` input pins one; the default is the latest), and, for the sound, Termux's PulseAudio packed by `bash/pack_audio_engine.sh`.

Before that, the workflow downloads the terminal libraries from [our Termux fork](https://github.com/StringManolo/termux-app) and checks their `SHA256SUMS`.

It builds two APKs: `Kyanite.apk` (arm64-v8a) and `kyanite_v7.apk` (armeabi-v7a, without VM mode); both include the desktop. The `proot-tag` input pins a proot-firewall release. The network code has tests that run on a desktop JDK: `sh tests/net/run.sh`.

Then Gradle builds the APK. Hashes and URLs are uploaded as the `provenance` artifact.

Android 12+ may kill child processes ("phantom process killer"); disable it if sessions die in the background.
