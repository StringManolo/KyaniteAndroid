#!/usr/bin/env bash
# Fetches Termux's PulseAudio for the current TERMUX_ARCH and packs it into assets/audio/engine.tar.xz (+ engine.id).
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=build-audio/engine
ASSETS=app/src/main/assets/audio
M=usr/lib/pulseaudio/modules
bins=(--bin usr/bin/pulseaudio=pulseaudio)
for m in native-protocol-unix aaudio-sink sles-sink suspend-on-idle; do
  bins+=(--bin "$M/module-$m.so=module-$m.so")
done
python3 bash/termux_fetch.py --clean --out "$OUT" --pkg pulseaudio --skip libandroid-stub "${bins[@]}"

rm -rf "$ASSETS"; mkdir -p "$ASSETS"
tar -C "$OUT" --sort=name --owner=0 --group=0 --numeric-owner --mtime='2020-01-01 00:00:00' -cf - . \
  | xz -T1 --lzma2=preset=9e,dict=8MiB -c > "$ASSETS/engine.tar.xz"
sha256sum "$ASSETS/engine.tar.xz" | cut -d' ' -f1 | tr -d '\n' > "$ASSETS/engine.id"
ls -l "$ASSETS"
