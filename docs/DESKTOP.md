# Kyanite Desktop (GUI) in the app

One app, no Termux and no separate Termux:X11. Switch it on in **Settings > Desktop**.

```
KyaniteAndroid (one app; the terminal session's foreground service keeps everything alive)
├─ X server          app_process -> com.termux.x11.CmdEntryPoint (child process, libXlorie.so)
│                    socket  files/run/x/.X11-unix/X1   (private to the app: no TCP, no exposed "-ac")
├─ native shell      libkyanite-desktop.so   panel, menus, wallpapers   (outside proot: full speed)
│                    HOME = <rootfs>/root  ->  ~/.config/kyanite/desktop.conf is the same file Kyanite sees
└─ inside proot      /usr/local/bin/kyanite-desktop agent   starts Openbox and the programs launched from the panel
                     /tmp/.X11-unix = the X socket (DISPLAY=:1),  /run/kyanite = files/run (control + agent sockets)
```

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
3. If Openbox is missing, `assets/gui/deps.tar.xz` (Openbox, curl, xterm and their Debian dependencies for this ABI,
   built in CI by KyaniteDesktop's `gui-deps` workflow with kpkg) is unpacked into the system without replacing anything
   that exists: no network, seconds instead of minutes. Releases without that file fall back to
   `kyanite-desktop deps`, which runs **inside** the system and installs `curl openbox xterm` with kpkg (network
   needed; the firewall applies as for the terminal).
4. X server, agent and native shell start; the chosen window shows the desktop.

Restart the terminal session once after switching the GUI on, to get `DISPLAY=:1` and the sockets in the terminal
itself (so `kyanite-desktop next` etc. work there).

## Code map

| File | Role |
|------|------|
| `DesktopManager.kt` | lifecycle of the three processes, presenters, configuration block |
| `DesktopAssets.kt` | the GUI pack (unpack once, install into the rootfs) |
| `X11Host.kt`, `com/termux/x11/MainActivity.java` | one X screen outside of an Activity |
| `DesktopActivity.kt`, `FloatingDesktopWindow.kt`, `MainActivity.kt`, `FloatingWindow.kt` | the presenters |
| `ProotLauncher.startProcess` | background program in the rootfs (joins the session's firewall) |
| `bash/fetch-gui.sh`, `bash/fetch_xkb.py` | CI: native libraries + GUI pack |
| `third_party/termux-x11/` | the prebuilt X server (GPL-3.0) |
