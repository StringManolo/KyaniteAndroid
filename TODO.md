# TODO

- [ ] First green Actions build (fix compile errors; Termux terminal API signatures were written from memory)
- [ ] Verify proot starts Kyanite on a real device (seccomp / `PROOT_NO_SECCOMP` fallback)
- [ ] Verify VM mode on a real device (kernel image format, virtio modules, TCG JIT permissions)
- [x] Floating window: drag, free resize, rotate, pin, opacity, minimize to notification (needs on-device testing)
- [x] Theme settings (colour scheme, font size, bold)
- [x] Multiple systems: import / download / export / snapshots (needs on-device testing)
- [x] Encryption + compression at rest, PIN, scheduled wipe, privacy and network options, updates (needs on-device testing)
- [x] VM engine (QEMU + libs + kernel + initramfs) packed as one xz asset, unpacked on first VM use (check the sizes printed by bash/pack_vm_engine.sh in the Actions log)
- [x] First run installs Kyanite (System + Normal) automatically, only once
- [ ] Optional build without the INTERNET permission
- [ ] Simulated size quotas per system
- [ ] VM: propagate terminal size to the guest
- [ ] Optionally build proot from source in the workflow instead of using the Termux package
- [ ] Add a "workflow" panel in settings to run from a file, save, manage, etc. This workflows are run over the base system selected, (it's an external install script to install tools, repos, etc)
- [ ] Fork this app, to ship new apps that run the terminal in the background, hidden service, etc. (This allows to easily ship full CLI terminal apps in very small APKs, probably smaller than native. Similar to what Electron does, but for CLI apps -Can also ship with webview-, need to expose a way to create Native UI or webview UI to the hidden terminal to automate / show)
- [x] Add permissions to install apks, so updates can be installed auto, if not, permissions are asked after download, which forces the user to download the apk 2 times (asked when choosing Automatic + button in Settings > Updates; the downloaded APK is installed right after granting; needs on-device testing)
- Swap language live in notificacions?

### Distribution
- Add fastlanes

### Web
- Add alt to images in en,ru,zh

### Security/Privacy
- Check between stubby vs local VPN to send all traffic trought Tor.
- Add MITM to use as firewall

### QOL
- [x] Add copy paste in windowed (selection bar inside the overlay; "More" > Copy full terminal in both modes; needs on-device testing)
- [x] Add fix big pastes into vim (paste is written from a worker thread; see TerminalService.onPasteTextFromClipboard; needs on-device testing with 2000+ lines)
- [ ] Big pastes sent by the IME itself (keyboard clipboard) still go through TerminalView on the main thread: needs the upstream fix in terminal-emulator
- Add programable incremental securiry copies (in the future, cloud too)
- Avoid Android closing the app when low memory (wake lock dosn't seem to do it)

### Extra
- Check for new features that Termux is missing.
- Focus nee features also on usefull stuff for devs
