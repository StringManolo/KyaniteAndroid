# Bash

Scripts to help you manage your app.

### utils-compile-apk
Push the repo to github to trigger the Github Actions workflow to compile the apk

### utils-generate-keystore
Generate the keys and files needed for github secrets.

### termux_fetch.py (CI)
Downloads binaries from the Termux apt repo and repackages them. It is used for QEMU (see `pack_vm_engine.sh`) and for
PulseAudio (see `pack_audio_engine.sh`), with `--out DIR` and `--skip PACKAGE` to leave out dependencies that Android
provides. proot comes from the proot-firewall releases instead.

### fetch-gui.sh + fetch_xkb.py (CI)
Prepare the desktop for one architecture (`aarch64` or `armv7`): the X server (`third_party/termux-x11`, checked against
its `SHA256SUMS`), the native `libkyanite-desktop.so` and the GUI pack (`assets/gui/gui.tar.xz`) from a
[KyaniteDesktop](https://github.com/StringManolo/KyaniteDesktop) release (`DESKTOP_TAG`, default `latest`), and the
keyboard data. See [docs/DESKTOP.md](../docs/DESKTOP.md).

### pack_audio_engine.sh (CI)
Fetches Termux's PulseAudio (with the OpenSL ES, AAudio and native-protocol modules) and packs it into
`assets/audio/engine.tar.xz` (+ `engine.id`). The app unpacks it the first time the desktop starts with sound enabled.

### build_vm_assets.py + vm/init (CI)
Builds the VM kernel (`assets/vm/Image`, from Alpine's `linux-virt`; `VM_KERNEL=debian` for Debian's) and the tiny
initramfs (`assets/vm/initramfs.bin`: busybox, the virtio modules in dependency order, `vm/init`). `vm/init` writes the
public resolvers `1.1.1.1` and `9.9.9.9` to the guest's `resolv.conf`, because QEMU's own DNS proxy (`10.0.2.3`) does not
answer with the Termux build of QEMU on Android.

### pack_vm_engine.sh (CI)
Packs QEMU + its libraries + the kernel + the initramfs into one solid xz (`assets/vm/engine.tar.xz` + `engine.id`).
The app unpacks it into `files/vm` the first time VM mode starts, so users who never use the VM never get those files on
disk, and the APK is smaller than with per-file deflate. The build log prints both sizes.

### fetch-rootfs.sh + kyanite-release.pub (CI)
Downloads the Kyanite rootfs release for `KYANITE_ARCH` (`aarch64` by default, or `armv7`) into `assets/rootfs/`, verifying its SHA-256 and its Ed25519 signature
(public key pinned in `kyanite-release.pub`). `KYANITE_TAG` selects the release (default `latest`).
