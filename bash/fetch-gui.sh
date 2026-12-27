#!/usr/bin/env bash
# Prepares everything the desktop (GUI) needs for ONE architecture:
#
#   jniLibs/<abi>/libXlorie.so          the X server (Termux:X11, third_party/termux-x11, sha256-checked)
#   jniLibs/<abi>/libkyanite-desktop.so the native shell (release of StringManolo/KyaniteDesktop, sha256-checked)
#   assets/gui/gui.tar.xz (+ gui.id)    xz -9e pack, unpacked by the app the first time the GUI is switched on:
#                                         bin/kyanite-desktop   rootfs (musl) build: launch agent + command line
#                                         wallpapers/           the Kyanite wallpapers
#                                         xkb/                  X keyboard data
#   assets/gui/deps.tar.xz              Openbox + curl + xterm and their Debian dependencies for this arch (kpkg output,
#                                         built by KyaniteDesktop's gui-deps workflow). Optional: releases without it
#                                         still work, the app then installs them with kpkg on the first run.
#
#   bash/fetch-gui.sh aarch64|armv7 [desktop-release-tag|latest]
set -euo pipefail
ARCH="${1:?usage: fetch-gui.sh aarch64|armv7 [tag]}"
TAG="${2:-latest}"
case "$ARCH" in
  aarch64) ABI=arm64-v8a ;;
  armv7)   ABI=armeabi-v7a ;;
  *) echo "unsupported arch '$ARCH'" >&2; exit 1 ;;
esac
cd "$(dirname "$0")/.."

REPO="${DESKTOP_REPO:-https://github.com/StringManolo/KyaniteDesktop}"
LIBS="app/src/main/jniLibs/$ABI"
WORK=build-gui
ASSETS=app/src/main/assets/gui
rm -rf "$WORK" "$ASSETS"
mkdir -p "$LIBS" "$WORK/bin" "$WORK/wallpapers" "$ASSETS" build-info /tmp/kd

# 1) X server
( cd third_party/termux-x11 && grep " $ABI/libXlorie.so\$" SHA256SUMS | sha256sum -c - )
install -m755 "third_party/termux-x11/$ABI/libXlorie.so" "$LIBS/libXlorie.so"

# 2) Kyanite Desktop release
if [ "$TAG" = "latest" ]; then
  BASE="$REPO/releases/latest/download"
  RESOLVED="$(curl -fsSL -o /dev/null -w '%{url_effective}' "$REPO/releases/latest" | sed 's#.*/tag/##')"
else
  BASE="$REPO/releases/download/$TAG"
  RESOLVED="$TAG"
fi
echo "KyaniteDesktop release: $RESOLVED"
curl -fL --retry 3 "$BASE/SHA256SUMS" -o /tmp/kd/SHA256SUMS
want="libkyanite-desktop-android-$ARCH.so kyanite-desktop-linux-musl-$ARCH kyanite-desktop-wallpapers.tar.gz"
DEPS="kyanite-gui-deps-$ARCH.tar.xz"
for f in $want; do curl -fL --retry 3 "$BASE/$f" -o "/tmp/kd/$f"; done
( cd /tmp/kd && for f in $want; do grep " $f\$" SHA256SUMS; done | sha256sum -c - )
install -m755 "/tmp/kd/libkyanite-desktop-android-$ARCH.so" "$LIBS/libkyanite-desktop.so"
install -m755 "/tmp/kd/kyanite-desktop-linux-musl-$ARCH" "$WORK/bin/kyanite-desktop"
mkdir -p /tmp/kd/art && tar -xzf /tmp/kd/kyanite-desktop-wallpapers.tar.gz -C /tmp/kd/art
find /tmp/kd/art \( -iname '*.png' -o -iname '*.jpg' -o -iname '*.jpeg' \) -exec cp {} "$WORK/wallpapers/" \;
test -n "$(ls "$WORK/wallpapers")" || { echo "no wallpapers in the release" >&2; exit 1; }

# the app compares this with the latest release to update the desktop without a new APK
echo "$RESOLVED $ARCH" > "$ASSETS/desktop.tag"

# 2b) Openbox & co. (optional asset of the same release, sha256-checked like the rest)
HAVE_DEPS=0
if grep -q " $DEPS\$" /tmp/kd/SHA256SUMS; then
  curl -fL --retry 3 "$BASE/$DEPS" -o "/tmp/kd/$DEPS"
  ( cd /tmp/kd && grep " $DEPS\$" SHA256SUMS | sha256sum -c - )
  install -m644 "/tmp/kd/$DEPS" "$ASSETS/deps.tar.xz"
  want="$want $DEPS"
  HAVE_DEPS=1
else
  echo "warning: release $RESOLVED has no $DEPS: the app will install Openbox with kpkg on first use" >&2
fi

# 3) keyboard data
python3 bash/fetch_xkb.py "$WORK/xkb"

# 4) pack (maximum compression; the app unpacks it only when the GUI is first switched on)
tar -C "$WORK" -cf - bin wallpapers xkb | xz -9e -T0 > "$ASSETS/gui.tar.xz"
# the id changes when either part changes (the app re-unpacks / re-installs on a new id)
if [ "$HAVE_DEPS" = 1 ]; then cat "$ASSETS/gui.tar.xz" "$ASSETS/deps.tar.xz"; else cat "$ASSETS/gui.tar.xz"; fi \
  | sha256sum | cut -d' ' -f1 > "$ASSETS/gui.id"
{
  echo "# Kyanite Desktop: GPL-3.0 sources of Termux:X11 are in this repo (third_party/termux-x11); desktop release $RESOLVED"
  for f in $want; do grep " $f\$" /tmp/kd/SHA256SUMS | sed 's/^/sha256 /'; done
} >> build-info/desktop-provenance.txt
ls -la "$ASSETS" "$LIBS"
