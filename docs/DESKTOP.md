# Kyanite Desktop (GUI) in the app

One app, no Termux and no separate Termux:X11. Switch it on in **Settings > Desktop**.

```
KyaniteAndroid (one app; the terminal session's foreground service keeps everything alive)
├─ X server          app_process -> com.termux.x11.CmdEntryPoint (child process, libXlorie.so)
│                    socket  files/run/x/.X11-unix/X1   (private to the app: no TCP, no exposed "-ac")
├─ native shell      libkyanite-desktop.so   panels, menus, wallpapers  (outside proot: full speed)
│                    HOME = <rootfs>/root  ->  ~/.config/kyanite/desktop.conf is the same file Kyanite sees
├─ sound             pulseaudio (Termux's build, AudioServer.kt)   outside proot: only an Android process can open OpenSL ES / AAudio
│                    socket  files/run/pulse.sock   (programs inside see it as /run/kyanite/pulse.sock, PULSE_SERVER)
└─ inside proot      /usr/local/bin/kyanite-desktop agent   starts Openbox and the programs launched from the panel
                     /tmp/.X11-unix = the X socket (DISPLAY=:1),  /run/kyanite = files/run (control, agent and pulse sockets)
```

## What the desktop includes

Nine themes (`dojo`, `kyanite`, `panel`, `samurai`, `washi`, `sargadelos`, `cies`, `bandeira`, `meigas`), each with its own panel layout, menus, Store look and wallpaper. Also virtual desktops, desktop icons, "Add to desktop", pinned launchers, a built-in file manager (with trash), and the **Kyanite Store** (one-click installs without a visible terminal; `kyanite-desktop store` opens it). The terminal is urxvt. They are all part of [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop); this page covers how the app hosts it.

Pick the theme in **Settings > Desktop**. Picking one turns off the wallpaper slideshow so that the theme's wallpaper stays.

Right click on the touchscreen is a tap with two fingers at the same time on the element.

In **Fullscreen** mode, press Back to open the on-screen keyboard. To leave fullscreen or change the mode, use the app's notification to open Settings and pick another option in Settings > Desktop > How it opens.

## The three ways to show it (Settings > Desktop > How it opens)

| Mode | Where the desktop is | Terminal |
|------|----------------------|----------|
| **Normal** | in Kyanite's current window (the fullscreen activity, or the terminal's floating window) until the GUI box is unticked | hidden meanwhile |
| **Windowed** | its own floating window (overlay, drag / resize) | fullscreen or floating, independent |
| **Fullscreen** | its own full-screen activity (its own task) | fullscreen or floating, independent |

A floating window needs "Display over other apps". The floating desktop window's buttons switch mode (⛶ fullscreen,
▣ normal) or switch the GUI off (✕). Each window that can host the desktop is a `DesktopManager.Presenter`.

## First time the box is ticked

1. `assets/gui/gui.tar.xz` (xz -9e: keyboard data, wallpapers, the rootfs build of `kyanite-desktop`) is unpacked to
   `files/gui` - only then, and only when the shipped pack changed.
2. The binary and wallpapers are installed into the running system (`/usr/local/bin`, `/usr/share/kyanite-desktop`).
3. If Openbox or urxvt is missing, `assets/gui/deps.tar.xz` (Openbox, curl, urxvt, xcompmgr and their Debian dependencies for this ABI,
   built in CI by KyaniteDesktop's `gui-deps` workflow with kpkg) is unpacked into the system without replacing anything
   that exists: no network, seconds instead of minutes. Releases without that file fall back to
   `kyanite-desktop deps`, which runs **inside** the system and installs the missing packages with kpkg (network
   needed; the firewall applies as for the terminal).
4. Unless sound is switched off, the audio engine (`assets/audio/engine.tar.xz`: PulseAudio and its modules, packed in CI by `bash/pack_audio_engine.sh`) is unpacked to `files/audio` and `pulseaudio` starts, first with OpenSL ES and, if that cannot be loaded, with AAudio (Android 8+). Without sound the desktop still works. The switch in **Settings > Desktop > Sound** applies at once, without restarting the desktop.
5. X server, agent and native shell start; the chosen window shows the desktop.

While the desktop is starting, the app refuses to install the keyboard APK, and the desktop waits if an installer is already open: doing both at once could freeze the device. Files are extracted under a temporary name and then renamed, so an interrupted extraction leaves no truncated file in place.

Restart the terminal session once after switching the GUI on, to get `DISPLAY=:1` and the sockets in the terminal
itself (so `kyanite-desktop next` etc. work there).

## Updates without a new APK

When the desktop starts, the app checks for a newer [KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop) release, downloads its two binaries and checks them against `SHA256SUMS`. They are kept outside the rootfs, because one of them runs outside proot. The Store then shows **Update desktop**, which restarts the desktop and closes open apps. If the downloaded version does not start, the app goes back to the one in the APK.

## Clipboard

**Settings > Desktop > Clipboard** sets multi-finger gestures, hardware keyboard shortcuts and an optional notification for copy, paste, copy all and select text. By default, a four-finger tap opens the menu.

## KyaniteKeyboard

[KyaniteKeyboard](https://github.com/StringManolo/KyaniteKeyboard) is a separate, optional app, installed and configured from **Settings > Keyboard**. Its theme can follow the desktop theme. It cannot read the terminal or an X11 window by itself, so those views handle its space-bar clipboard commands (`KeyboardBridge.kt`).

## Diagnostics

Tap the **Environment** tab of Settings eight times. The report appears at the bottom of that tab, can be copied, and keeps the install and desktop start steps across restarts.

## Code map

| File | Role |
|------|------|
| `DesktopManager.kt` | lifecycle of the processes (X server, native shell, agent, sound), presenters, configuration block |
| `DesktopAssets.kt` | the GUI pack and the Openbox pack (unpack, install into the rootfs) |
| `DesktopUpdater.kt` | newer desktop releases: download, verify, fall back |
| `ClipControls.kt` | clipboard menu, gestures, shortcuts and notification |
| `KeyboardTab.kt`, `KeyboardBridge.kt` | KyaniteKeyboard: install, settings, theme, clipboard link |
| `InstallLog.kt` | the step log shown in the diagnostics |
| `AudioServer.kt` | PulseAudio outside proot (unpack once, start / stop, `PULSE_SERVER` for the programs in the rootfs) |
| `X11Host.kt`, `com/termux/x11/MainActivity.java` | one X screen outside of an Activity |
| `DesktopActivity.kt`, `FloatingDesktopWindow.kt`, `MainActivity.kt`, `FloatingWindow.kt` | the presenters |
| `ProotLauncher.startProcess` | background program in the rootfs (joins the session's firewall) |
| `bash/fetch-gui.sh`, `bash/fetch_xkb.py` | CI: native libraries + GUI pack |
| `bash/pack_audio_engine.sh`, `bash/termux_fetch.py` | CI: Termux's PulseAudio packed as `assets/audio/engine.tar.xz` |
| `third_party/termux-x11/` | the prebuilt X server (GPL-3.0) |
