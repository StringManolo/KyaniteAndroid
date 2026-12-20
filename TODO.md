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

### QOL
- Add docu for all the firewall tab
- Fix the transparency, rotate, etc on the GUI normal mode.
- Add minimize to GUI window
- Integrate server security stuff (ship modded cloudflared and stuff like that)
- Allow native performance for some tasks like llama.cpp, stable diffusion, etc. (make highly optimiced bins running outside of proot?)
- Add a pesistence mode for QEMU RAM images. 

### Distribution
- Add fastlanes

### Web
- Add alt to images in en,ru,zh

### Security/Privacy
- Check between stubby vs local VPN to send all traffic trought Tor.
- Add MITM to the proot firewall
- Capture incoming traffic too
- Allow love edit (hook with CLIPi?) Maybe a rust port of CLIPI for Kyanite
- FUTURE: Since we already have firewall on proot-level, que need to modify the VPN to an actual VPN client that enroutes all traffic to specified VPN. (Need to make paid Kyanite VPN server and add it as one of the endpoints. Since there is no inapp purchases, this server will be blocked to everyone but me, showing a message that this private server is not available yet). Allow to conenct to any other VPN server the client wants by url or OpenVPN/Wireguard files. The paid plan should also include backups and access to KyaniteBlack pro, 24/7 support -automated email or AI in app responses while I'm not available- Also with the plan backend hacking for non root priviledged processes like nmap, AI access and access to custom scripts to setup hosting, secure servers and access to othe advanced features).

### QOL
- [x] Add copy paste in windowed (selection bar inside the overlay; "More" > Copy full terminal in both modes; needs on-device testing)
- [x] Add fix big pastes into vim (paste is written from a worker thread; see TerminalService.onPasteTextFromClipboard; needs on-device testing with 2000+ lines)
- [ ] Big pastes sent by the IME itself (keyboard clipboard) still go through TerminalView on the main thread: needs the upstream fix in terminal-emulator
- Add programable incremental securiry copies (in the future, cloud too)
- Avoid Android closing the app when low memory (wake lock dosn't seem to do it)

### Extra
- Check for new features that Termux is missing.
- Focus new features also on usefull stuff for devs
- Add AI to control the app. A panel to prompt it what to do. 
