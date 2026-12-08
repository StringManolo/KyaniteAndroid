#!/usr/bin/env bash
# Packs everything VM mode needs into ONE xz archive that the app unpacks the first time the VM is used:
#
#   assets/vm/engine.tar.xz   qemu-system-aarch64 + its shared libs (from build-vm/engine), Image (kernel),
#                             initramfs.cpio.gz
#   assets/vm/engine.id       sha256 of the archive: the app re-unpacks only when this changes
#
# Why: jniLibs are unpacked at install time for EVERY user (≈ the whole QEMU, 30+ MB with its libraries) even if the VM
# is never used, and the APK stores them with deflate only. As a single xz stream the APK gets smaller, and users that
# never touch VM mode never get the files on disk at all.
#
#   VM_ENGINE_DIR   directory made by `termux_fetch.py --out build-vm/engine ...`   (default build-vm/engine)
#
# The raw assets/vm/Image and assets/vm/initramfs.bin written by build_vm_assets.py are consumed (deleted) here, so the
# APK never carries both. dict=16MiB keeps the unpacking inside the JVM heap; xz must be single-threaded (-T1) for the
# dictionary to span the whole stream (best ratio).
set -euo pipefail
cd "$(dirname "$0")/.."
ROOT="$PWD"
ENGINE="${VM_ENGINE_DIR:-$ROOT/build-vm/engine}"
VM="$ROOT/app/src/main/assets/vm"

[ -f "$ENGINE/qemu-system-aarch64" ] || { echo "no $ENGINE/qemu-system-aarch64 (run termux_fetch.py --out build-vm/engine first)" >&2; exit 1; }
[ -f "$VM/Image" ] && [ -f "$VM/initramfs.bin" ] || { echo "no $VM/Image or initramfs.bin (run build_vm_assets.py first)" >&2; exit 1; }

stage="$(mktemp -d)"
trap 'rm -rf "$stage"' EXIT
cp -a "$ENGINE"/. "$stage"/
cp "$VM/Image" "$stage/Image"
cp "$VM/initramfs.bin" "$stage/initramfs.cpio.gz"
chmod 0755 "$stage"/qemu-system-aarch64
chmod 0644 "$stage"/lib*.so "$stage/Image" "$stage/initramfs.cpio.gz" 2>/dev/null || true

echo "== what is being packed (raw size | gzip -9 ≈ what the APK's deflate gives today)"
raw_total=0; gz_total=0
for f in "$stage"/*; do
  r=$(stat -c %s "$f"); g=$(gzip -9 -c "$f" | wc -c)
  raw_total=$((raw_total + r)); gz_total=$((gz_total + g))
  printf '%10d  %10d  %s\n' "$r" "$g" "$(basename "$f")"
done
printf '%10d  %10d  TOTAL\n' "$raw_total" "$gz_total"

OUT="$VM/engine.tar.xz"
rm -f "$OUT"
tar -C "$stage" --sort=name --owner=0 --group=0 --numeric-owner --mtime='2020-01-01 00:00:00' -cf - . \
  | xz -T1 --lzma2=preset=9e,dict=16MiB -c > "$OUT"
sha256sum "$OUT" | cut -d' ' -f1 | tr -d '\n' > "$VM/engine.id"

# the raw copies must not ship in the APK
rm -f "$VM/Image" "$VM/initramfs.bin"

xz_size=$(stat -c %s "$OUT")
echo "== engine.tar.xz: $xz_size bytes (vs $gz_total with per-file deflate: saves $((gz_total - xz_size)) bytes in the APK)"
echo "== unpacked on the device (first VM use only): $raw_total bytes"
{
  echo "vm engine: engine.tar.xz sha256=$(cat "$VM/engine.id") size=$xz_size unpacked=$raw_total (gzip-9 estimate of the old layout: $gz_total)"
} >> "$ROOT/build-info/vm-provenance.txt"
ls -lh "$VM"
