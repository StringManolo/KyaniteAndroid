package io.github.stringmanolo.KyaniteAndroid

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.util.Calendar

/** Tabbed settings. Environment/Window changes use the Apply button; everything else takes effect immediately. */
class SettingsActivity : Activity() {

    override fun attachBaseContext(base: Context) { super.attachBaseContext(L.wrap(base)) }

    private lateinit var ui: Ui
    private lateinit var content: FrameLayout
    private lateinit var tabBar: LinearLayout
    private lateinit var applyBar: Button
    private lateinit var titleView: TextView
    private lateinit var old: AppConfig
    private lateinit var work: AppConfig
    private var currentTab = "env"
    private var missingVm: List<String> = emptyList()
    private var expectReturn = false
    private var envTaps = 0                 // 8 taps on the Environment tab show the diagnostics
    private var pinShowing = false
    private var pendingExport: Pair<SysInfo, String>? = null
    private var systemsList: LinearLayout? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Cfg.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        ui = Ui(this)
        old = AppConfig.load(this)
        work = old
        missingVm = QemuLauncher.missingParts(this)

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#0B0E11")) }
        titleView = TextView(this).apply {
            text = L.t(if (old.configured) "Settings" else "Choose how to start")
            textSize = 20f; setTextColor(Color.WHITE); setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(6))
        }
        tabBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(tabBar) }
        content = FrameLayout(this)
        applyBar = Button(this).apply { text = L.t("Apply environment & window"); isAllCaps = false; setOnClickListener { apply() } }
        root.addView(titleView)
        root.addView(tabScroll)
        root.addView(content, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(applyBar)
        setContentView(root)

        for ((id, label) in TABS) {
            val t = TextView(this).apply {
                text = L.t(label); textSize = 14f; gravity = Gravity.CENTER
                setPadding(ui.dp(14), ui.dp(10), ui.dp(14), ui.dp(10)); tag = id
                setOnClickListener {
                    if (id == "env" && ++envTaps == 8) ui.toast("Diagnostics are now shown at the bottom of this tab.")
                    show(id)
                }
            }
            tabBar.addView(t)
        }
        show(intent?.getStringExtra(EXTRA_TAB)?.takeIf { t -> TABS.any { it.first == t } } ?: "env")
    }

    override fun onResume() {
        super.onResume()
        InstallLog.add(this, "settings resumed, tab=$currentTab")
        expectReturn = false
        if (currentTab == "kbd") show("kbd")   // back from Android's keyboard screens
        if (AppLock.isLocked() && !pinShowing) {
            pinShowing = true
            content.visibility = View.INVISIBLE
            startActivityForResult(Intent(this, PinActivity::class.java), REQ_PIN)
        } else {
            AppLock.touch()
            if (currentTab == "fw") show("fw")   // the overlay permission is granted on another screen
        }
    }

    override fun onStop() {
        super.onStop()
        InstallLog.add(this, "settings stopped")
        if (!expectReturn && !pinShowing) AppLock.onLeftForeground()
    }

    /** Re-applies the translated texts of the fixed parts of the screen (title, tabs, Apply button). */
    private fun relabel() {
        titleView.text = L.t(if (old.configured) "Settings" else "Choose how to start")
        applyBar.text = L.t("Apply environment & window")
        for (i in 0 until tabBar.childCount) {
            val v = tabBar.getChildAt(i) as TextView
            TABS.firstOrNull { it.first == v.tag }?.let { v.text = L.t(it.second) }
        }
    }

    private fun picker(i: Intent, code: Int) { expectReturn = true; startActivityForResult(i, code) }

    // ------------------------------------------------------------------ tabs

    private fun show(tab: String) {
        currentTab = tab
        for (i in 0 until tabBar.childCount) {
            val v = tabBar.getChildAt(i) as TextView
            val sel = v.tag == tab
            v.setTextColor(if (sel) Color.parseColor("#58A6FF") else Color.parseColor("#8B949E"))
            v.setBackgroundColor(if (sel) Color.parseColor("#161B22") else Color.TRANSPARENT)
        }
        val page: View = when (tab) {
            "systems" -> systemsTab()
            "look" -> lookTab()
            "gui" -> guiTab()
            "sec" -> securityTab()
            "net" -> networkTab()
            "fw" -> firewallTab()
            "upd" -> updatesTab()
            "kbd" -> KeyboardTab.build(this, ui, ::picker)
            else -> envTab()
        }
        content.removeAllViews()
        content.addView(ScrollView(this).apply { addView(page) })
        applyBar.visibility = if (tab == "env") View.VISIBLE else View.GONE
    }

    // ---- Environment
    private fun envTab(): View {
        val p = ui.page()
        ui.header(p, "Environment", 0)
        ui.radios(p, listOf("System (one of your installed systems)", "LiveCD (image shipped in the APK)"),
            if (work.target == Target.SYSTEM) 0 else 1) {
            work = work.copy(target = if (it == 0) Target.SYSTEM else Target.LIVECD); show("env")
        }
        if (work.target == Target.SYSTEM) {
            val sys = SystemStore.systems().filter { it.installed }
            if (sys.isEmpty()) {
                ui.note(p, "No system installed yet. Create one in the Systems tab (nothing is installed automatically).")
            } else {
                ui.label(p, "Active system")
                ui.spinner(p, sys.map { it.name }, sys.indexOfFirst { it.id == Cfg.activeSystem }.coerceAtLeast(0)) {
                    Cfg.activeSystem = sys[it].id
                }
                if (Cfg.activeSystem.isEmpty() || sys.none { it.id == Cfg.activeSystem }) Cfg.activeSystem = sys[0].id
            }
        }

        ui.header(p, "Mode")
        val modes = listOf(
            "Normal (persistent)", "Ephemeral (temporary copy, wiped on exit)",
            if (missingVm.isEmpty()) "VM (QEMU, RAM only)" else L.f("VM (Experimental) — unavailable: %s", missingVm.joinToString { L.t(it) })
        )
        ui.radios(p, modes, work.mode.ordinal) {
            if (it == 2 && missingVm.isNotEmpty()) { ui.toast("VM is not available in this build"); show("env") }
            else { work = work.copy(mode = Mode.values()[it]); show("env") }
        }
        ui.note(p, describe(work.target, work.mode))

        if (work.target == Target.LIVECD && work.mode != Mode.VM) {
            val canMount = Cfg.activeSystem.isNotEmpty() && SystemStore.info(Cfg.activeSystem)?.installed == true
            val c = ui.check(p, "Mount the active system at /mnt/system (read-write)", work.mountSystem && canMount) {
                work = work.copy(mountSystem = it)
            }
            c.isEnabled = canMount
            ui.note(p, "Like a live CD mounting the hard disk to repair or back it up. Off by default.")
        }
        if (work.mode == Mode.EPHEMERAL) {
            ui.check(p, "Overwrite files with random data before deleting", work.secureWipe) { work = work.copy(secureWipe = it) }
        }
        if (work.mode == Mode.VM) {
            ui.label(p, "VM RAM (MB)")
            ui.spinner(p, AppConfig.RAM_CHOICES.map { it.toString() }, AppConfig.RAM_CHOICES.indexOf(work.vmRamMb).coerceAtLeast(0)) {
                work = work.copy(vmRamMb = AppConfig.RAM_CHOICES[it])
            }
            ui.label(p, "VM CPU cores")
            ui.spinner(p, AppConfig.CPU_CHOICES.map { it.toString() }, AppConfig.CPU_CHOICES.indexOf(work.vmCpus).coerceAtLeast(0)) {
                work = work.copy(vmCpus = AppConfig.CPU_CHOICES[it])
            }
            ui.check(p, "Give the VM a network device (only if the network is allowed)", Cfg.vmNic) { Cfg.vmNic = it }
        }

        ui.header(p, "Window")
        ui.radios(p, listOf("Fullscreen", "Floating window (drag, resize, rotate, pin, opacity, minimize)"),
            work.windowMode.ordinal) { work = work.copy(windowMode = WindowMode.values()[it]); show("env") }
        if (work.windowMode == WindowMode.FLOATING) {
            ui.note(p, "Needs \"Display over other apps\" (you will be asked). Minimize with —; restore from the notification.")
        }
        ui.button(p, "Reset floating window (size, position, rotation, opacity, pin)", 6) {
            startService(Intent(this, TerminalService::class.java).setAction(TerminalService.ACTION_RESET_WINDOW))
            ui.toast("Floating window reset to its defaults.")
        }

        ui.header(p, "While running")
        ui.check(p, "Keep the CPU awake (wake lock)", Cfg.wakeLock) { Cfg.wakeLock = it }
        ui.note(p, "Only needed for long jobs while the screen is off (builds, servers, VM). Costs battery.")
        ui.check(p, "Allow access to shared storage (/sdcard and ~/storage/shared)",
            Cfg.storageAccess && checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) { on ->
            if (on) requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_STORAGE)
            else {
                Cfg.storageAccess = false
                ui.toast("Storage is no longer mounted in new sessions. To also revoke the Android permission, use the button below.")
            }
        }
        ui.button(p, "Open Android app permissions", 4) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        }
        ui.note(p, "Like termux-setup-storage, but on demand. VM mode never has shared storage.")

        if (envTaps >= 8) {
            val report = QemuLauncher.diagnose(this) + "\n\n" + InstallLog.report(this)
            ui.header(p, "Diagnostics")
            ui.button(p, "Copy", 4) {
                val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("Kyanite diagnostics", report))
                ui.toast("Copied")
            }
            ui.note(p, report).apply { typeface = android.graphics.Typeface.MONOSPACE; setTextIsSelectable(true) }
        }
        phoneSection(p)
        return p
    }

    private fun describe(t: Target, m: Mode): String = when {
        t == Target.SYSTEM && m == Mode.NORMAL -> "Runs the active system; everything you change is kept."
        t == Target.SYSTEM && m == Mode.EPHEMERAL ->
            "Runs on a temporary copy of the active system; changes are discarded and the copy is wiped. The system itself is never modified. Flash storage may keep remnants: for no disk traces use VM."
        t == Target.SYSTEM -> "EXPERIMENTAL. The active system is streamed into a QEMU VM and lives only in RAM (decrypted on the fly if it is encrypted). Changes are lost on exit. Much slower than proot."
        m == Mode.NORMAL -> "The shipped image is extracted once and kept (LiveCD with persistence), separate from your systems."
        m == Mode.EPHEMERAL -> "A fresh copy of the shipped image on every start, wiped on exit."
        else -> "EXPERIMENTAL. The shipped image is streamed into a QEMU VM and lives only in RAM. Nothing is written to disk."
    }

    private fun apply() {
        val next = work.copy(configured = true)
        if (next.target == Target.SYSTEM) {
            val id = Cfg.activeSystem
            if (id.isEmpty() || SystemStore.info(id)?.installed != true) {
                ui.toast("Select or create a system first (Systems tab), or use the LiveCD.")
                return
            }
        }
        if (next.mode == Mode.VM && missingVm.isNotEmpty()) { ui.toast("VM mode is not available in this build."); return }
        val restart = !old.configured || old.needsRestart(next)
        next.save(this)
        old = next
        Cfg.lastOpened = System.currentTimeMillis()
        sendApply(restart)
        if (restart || next.windowMode == WindowMode.FULLSCREEN || !Settings.canDrawOverlays(this)) {
            startActivity(Intent(this, MainActivity::class.java))
        }
        finish()
    }

    private fun sendApply(restart: Boolean) {
        startService(Intent(this, TerminalService::class.java)
            .setAction(TerminalService.ACTION_APPLY).putExtra(TerminalService.EXTRA_RESTART, restart))
    }

    // ---- Desktop (GUI)
    private fun sendGui(restartShell: Boolean) {
        startService(Intent(this, TerminalService::class.java)
            .setAction(TerminalService.ACTION_GUI).putExtra(TerminalService.EXTRA_RESTART, restartShell))
    }

    private fun guiTab(): View {
        val p = ui.page()
        ui.header(p, "Desktop", 0)
        val miss = DesktopManager.missing(this)
        if (miss.isNotEmpty()) {
            ui.note(p, L.f("This build does not include: %s", miss.joinToString()), 6)
            return p
        }
        ui.check(p, "Enable the GUI (experimental): Openbox desktop with panels", Cfg.guiEnabled) { on ->
            Cfg.guiEnabled = on; sendGui(false); show("gui")
        }
        ui.note(p, "The desktop runs next to your terminal session (System or LiveCD, not the VM) and starts with it. The first time the GUI is switched on its files are unpacked and Openbox is installed in the system with kpkg (network needed).")
        val st = DesktopManager.state
        val stLabel = when (st) {
            DesktopManager.State.OFF -> "Off"
            DesktopManager.State.STARTING -> "Starting"
            DesktopManager.State.RUNNING -> "Running"
            DesktopManager.State.FAILED -> "Failed"
        }
        ui.note(p, L.t("Status:") + " " + L.t(stLabel) + (DesktopManager.message.takeIf { it.isNotEmpty() }?.let { " - " + L.t(it) } ?: ""), 8)
        ui.button(p, "Refresh status", 2) { show("gui") }

        ui.header(p, "How it opens")
        val shows = DesktopManager.Show.values()
        ui.radios(p, listOf(
            "Normal: uses Kyanite's current window until the GUI is switched off",
            "Windowed: its own floating window (the terminal can be fullscreen or floating)",
            "Fullscreen: its own full-screen window"
        ), when (DesktopManager.show()) { DesktopManager.Show.NORMAL -> 0; DesktopManager.Show.WINDOWED -> 1; else -> 2 }) {
            Cfg.guiShow = when (it) { 0 -> shows[2].name; 1 -> shows[1].name; else -> shows[0].name }
            sendGui(false); show("gui")
        }
        val floating = DesktopManager.show() == DesktopManager.Show.WINDOWED ||
            (DesktopManager.show() == DesktopManager.Show.NORMAL && AppConfig.load(this).windowMode == WindowMode.FLOATING)
        if (floating && !Settings.canDrawOverlays(this)) {
            ui.note(p, "✗ A floating window needs \"Display over other apps\".", 8)
            ui.button(p, "Allow display over other apps", 4) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }

        ui.header(p, "Panels and wallpapers")
        ui.note(p, "The theme is chosen in Appearance.")
        ui.check(p, "Force this theme on the keyboard", Cfg.guiThemeKeyboard) {
            // refused: the page is drawn again, with the box as it was
            if (!KeyboardTab.desktopBusy(this, ui)) { Cfg.guiThemeKeyboard = it; KeyboardTab.syncTheme(this) }
            show("gui")
        }.isEnabled = !DesktopManager.preparing
        if (Cfg.guiThemeKeyboard && !KeyboardTab.isInstalled(this)) {
            ui.note(p, "KyaniteKeyboard is not installed (Settings > Keyboard).")
        }
        ui.label(p, "Size of panels and menus")
        val scales = listOf(100, 125, 150, 175, 200, 250)
        ui.spinner(p, scales.map { "$it %" }, scales.indexOf(Cfg.guiScale).let { if (it < 0) 2 else it }) {
            Cfg.guiScale = scales[it]; sendGui(true)
        }
        ui.check(p, "Top panel (menus, clock)", Cfg.guiTop) { Cfg.guiTop = it; sendGui(true) }
        ui.check(p, "Bottom panel (windows, desktops)", Cfg.guiBottom) { Cfg.guiBottom = it; sendGui(true) }
        ui.check(p, "Open a terminal when the desktop starts", Cfg.guiTerminal) { Cfg.guiTerminal = it; sendGui(true) }
        ui.check(p, "Change the wallpaper automatically", Cfg.guiWallAuto) { Cfg.guiWallAuto = it; sendGui(true) }
        ui.label(p, "Wallpaper interval")
        val mins = listOf(1, 5, 15, 30, 60)
        ui.spinner(p, mins.map { L.f("%d min", it) }, mins.indexOf(Cfg.guiWallMinutes).let { if (it < 0) 1 else it }) {
            Cfg.guiWallMinutes = mins[it]; sendGui(true)
        }
        ui.label(p, "Wallpaper mode")
        val wmodes = listOf("blur", "fill", "fit")
        ui.spinner(p, listOf("Blurred background (whole picture)", "Fill the screen", "Fit inside"), wmodes.indexOf(Cfg.guiWallMode).coerceAtLeast(0)) {
            Cfg.guiWallMode = wmodes[it]; sendGui(true)
        }

        if (AudioServer.available(this)) {
            ui.header(p, "Sound")
            ui.check(p, "Play sound from programs in the desktop (PulseAudio)", Cfg.guiAudio) { Cfg.guiAudio = it; sendGui(false) }
        }

        ui.header(p, "Privacy")
        ui.check(p, "Run Tor (SOCKS proxy on port 9050)", TorManager.enabled(this)) { TorManager.set(applicationContext, it) }

        ui.header(p, "Touch input")
        val inputs = listOf("1", "2", "3")
        ui.spinner(p, listOf("Touchpad (drag moves the pointer)", "Touchscreen (tap clicks where you tap)", "Raw touch for X programs"),
            inputs.indexOf(Cfg.guiInput).coerceAtLeast(0)) { Cfg.guiInput = inputs[it]; ui.toast("Applies the next time the desktop opens") }

        ui.header(p, "Screen")
        ui.check(p, "Use the camera cutout area in full screen", prefs.getBoolean("gui_cutout", true)) {
            prefs.edit().putBoolean("gui_cutout", it).apply()
        }
        ui.check(p, "Real terminal transparency (uses more battery)", prefs.getBoolean("gui_real_alpha", false)) {
            prefs.edit().putBoolean("gui_real_alpha", it).apply()
            ui.toast("Applies the next time the desktop opens")
        }
        clipboardSettings(p)

        ui.header(p, "Tools")
        ui.button(p, "Restart the desktop", 4) {
            Cfg.guiEnabled = false; sendGui(false)
            android.os.Handler(mainLooper).postDelayed({ Cfg.guiEnabled = true; sendGui(false); show("gui") }, 1500)
        }
        ui.button(p, "Show diagnostics", 4) {
            val report = DesktopManager.diagnose(this)
            android.app.AlertDialog.Builder(this).setTitle(L.t("Desktop")).setMessage(report)
                .setPositiveButton(L.t("OK"), null)
                .setNeutralButton(L.t("Copy")) { _, _ ->
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Kyanite desktop diagnostics", report))
                    ui.toast("Copied")
                }.show()
        }
        ui.note(p, "To use the desktop from the terminal (DISPLAY=:1, the kyanite-desktop command) restart the terminal session after switching the GUI on. Edit ~/.config/kyanite/desktop.conf inside Kyanite for more options; lines below the block written by this screen win.", 10)
        return p
    }

    private fun clipboardSettings(p: android.widget.LinearLayout) {
        ui.header(p, "Clipboard")
        ui.check(p, "Clipboard controls", Clip.enabled) { Clip.enabled = it }
        ui.check(p, "Notification with copy, paste and select (applies when the desktop opens)", Clip.notify) { Clip.notify = it }
        Clip.ACTIONS.forEachIndexed { i, action ->
            ui.label(p, Clip.NAMES[i])
            ui.spinner(p, Clip.GESTURE_NAMES, Clip.GESTURES.indexOf(Clip.gesture(action))) {
                Clip.setGesture(action, Clip.GESTURES[it]); show("gui")
            }
            ui.button(p, Clip.label(Clip.key(action)), 2) { captureShortcut(action) }
        }
        ui.label(p, "Gestures: how far apart in height the fingers may be")
        val bands = listOf(20, 33, 50, 100)
        ui.spinner(p, bands.map { "$it %" }, bands.indexOf(Clip.band)) { Clip.band = bands[it] }
        ui.note(p, "Shortcuts need a hardware keyboard. A gesture or shortcut belongs to one action only.")
    }

    private fun captureShortcut(action: String) {
        android.app.AlertDialog.Builder(this).setTitle(L.t("Press Ctrl or Alt + a key"))
            .setNegativeButton(L.t("Cancel"), null)
            .setNeutralButton(L.t("Remove")) { _, _ -> Clip.setKey(action, ""); show("gui") }
            .setOnKeyListener { d, code, e ->
                if (e.action == android.view.KeyEvent.ACTION_DOWN && !android.view.KeyEvent.isModifierKey(code) &&
                    (e.isCtrlPressed || e.isAltPressed)) {
                    Clip.setKey(action, Clip.combo(e)); d.dismiss(); show("gui"); true
                } else false
            }.show()
    }

    // ---- Systems
    private fun busy(): Boolean {
        if (Cfg.sessionRunning) { ui.toast("Stop the running session first (notification > Exit)."); return true }
        return false
    }

    private fun systemsTab(): View {
        val p = ui.page()
        ui.header(p, "Systems", 0)
        ui.note(p, "Create, rename, duplicate, delete, import, export, download, snapshot and restore. Each system is stored on its own and never touches the others.")
        val space = ui.note(p, L.f("Free space: %s · Systems use: calculating…", fmtBytes(filesDir.usableSpace)), 6)
        ui.button(p, "New system from the shipped Kyanite") {
            if (busy()) return@button
            ui.prompt("New system", "Name", "Kyanite") { name ->
                ui.ensureKeyUnlocked {
                    ui.job(L.f("Installing %s", name), { prog ->
                        val s = SystemStore.createFromAsset(name.ifBlank { "Kyanite" }, "system", progress = prog)
                        if (Cfg.activeSystem.isEmpty()) Cfg.activeSystem = s.id
                    }) { show("systems") }
                }
            }
        }
        ui.button(p, "Import a tar / tar.gz / tar.xz / .kya file…", 4) {
            if (busy()) return@button
            picker(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_IMPORT)
        }
        ui.button(p, "Download a rootfs…", 4) { if (!busy()) downloadDialog() }
        ui.header(p, "Installed")
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        p.addView(list)
        systemsList = list
        val all = SystemStore.list()
        if (all.isEmpty()) ui.note(list, "Nothing installed.")
        val rows = ArrayList<Pair<SysInfo, TextView>>()
        for (s in all) {
            val state = when {
                !s.installed -> L.t("not installed")
                s.inUse -> L.t("in use")
                s.archived -> L.t("at rest") + (if (s.encrypted) L.t(", encrypted") else "") + " " + L.t("(archive)")
                else -> L.t("plain")
            }
            val star = if (s.id == Cfg.activeSystem) "★ " else ""
            val t = TextView(this).apply {
                text = L.f("%s%s\n%s · %s · %d snapshot(s)", star, L.t(s.name), L.t(s.kind), state, s.snapshots)
                setTextColor(ui.text); textSize = 14f
                setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10))
                setBackgroundColor(Color.parseColor("#161B22"))
                setOnClickListener { systemActions(s) }
            }
            list.addView(t, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(6) })
            rows.add(Pair(s, t))
        }
        Thread {
            var total = 0L
            for ((si, tv) in rows) {
                val sz = SystemStore.sizeOf(si.id)
                total += sz
                runOnUiThread { if (currentTab == "systems") tv.text = tv.text.toString().replaceFirst("\n", "\n${fmtBytes(sz)} · ") }
            }
            runOnUiThread { if (currentTab == "systems") space.text = L.f("Free space: %s · Systems use: %s", fmtBytes(filesDir.usableSpace), fmtBytes(total)) }
        }.start()
        return p
    }

    private fun systemActions(s: SysInfo) {
        val items = ArrayList<String>()
        val acts = ArrayList<() -> Unit>()
        fun add(t: String, a: () -> Unit) { items += t; acts += a }
        if (s.kind == "system" && s.installed) add("Use as the active system") { Cfg.activeSystem = s.id; show("systems") }
        if (s.kind == "system") add("Rename…") {
            ui.prompt("Rename", "Name", s.name) { SystemStore.rename(s.id, it.ifBlank { s.name }); show("systems") }
        }
        if (s.kind == "system" && s.installed) add("Duplicate…") {
            if (busy()) return@add
            ui.prompt("Duplicate", "Name for the copy", s.name + " " + L.t("copy")) { n ->
                ui.job("Duplicating", { prog -> SystemStore.duplicate(s.id, n, prog) }) { show("systems") }
            }
        }
        if (s.installed) {
            add("Export…") { if (!busy()) exportDialog(s) }
            add("Take snapshot…") {
                if (busy()) return@add
                ui.prompt("Snapshot", "Label", "manual") { label ->
                    ui.ensureKeyUnlocked { ui.job("Snapshot", { prog -> SystemStore.takeSnapshot(s.id, label, prog) }) { show("systems") } }
                }
            }
        }
        add(L.f("Snapshots (%d)…", s.snapshots)) { snapshotsDialog(s) }
        add(if (s.kind == "livecd") "Reset LiveCD persistence…" else "Delete…") {
            if (busy()) return@add
            ui.choose(L.f("Delete %s", s.name), listOf("Delete", "Secure wipe (overwrite with random data, slower)")) { m ->
                ui.job("Deleting", { SystemStore.delete(s.id, if (m == 1) WipeMode.RANDOM else WipeMode.NONE) }) { show("systems") }
            }
        }
        ui.choose(s.name, items) { acts[it]() }
    }

    private fun exportDialog(s: SysInfo) {
        ui.choose(L.f("Export %s", s.name), listOf("Portable .tar.gz", "Portable .tar.xz (smaller, slower)", "This app's .kya (uses the current compression/encryption)")) { f ->
            val fmt = listOf("tgz", "txz", "kya")[f]
            val ext = listOf(".tar.gz", ".tar.xz", ".kya")[f]
            ui.ensureKeyUnlocked {
                pendingExport = Pair(s, fmt)
                picker(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE, s.name.replace(' ', '_') + ext), REQ_EXPORT)
            }
        }
    }

    private fun snapshotsDialog(s: SysInfo) {
        val snaps = SystemStore.snapshots(s.id)
        if (snaps.isEmpty()) { ui.toast("No snapshots yet."); return }
        ui.choose(L.f("Snapshots of %s", s.name), snaps.map { SystemStore.snapshotTitle(it) }) { i ->
            val f = snaps[i]
            ui.choose(SystemStore.snapshotTitle(f), listOf("Restore (replaces the current content)", "Delete")) { a ->
                if (busy()) return@choose
                if (a == 0) ui.confirm("Restore snapshot", L.f("The current content of %s will be replaced.", s.name), "Restore") {
                    ui.ensureKeyUnlocked { ui.job("Restoring", { prog -> SystemStore.restoreSnapshot(s.id, f, prog) }) { show("systems") } }
                } else {
                    ui.job("Deleting", { FsUtil.wipeTree(f, WipeMode.NONE) }) { show("systems") }
                }
            }
        }
    }

    private fun downloadDialog() {
        if (!Cfg.allowNetwork) { ui.toast("The network is disabled (Network tab)."); return }
        val labels = Downloader.CATALOG.map { it.label } + "Custom URL…"
        ui.choose(L.f("Download a rootfs  (free space: %s)", fmtBytes(filesDir.usableSpace)), labels) { i ->
            if (i == Downloader.CATALOG.size) {
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(20), ui.dp(8), ui.dp(20), 0) }
                val u = EditText(this).apply { hint = "https://…/rootfs.tar.gz" }
                val h = EditText(this).apply { hint = L.t("SHA-256 (optional but recommended)") }
                box.addView(u); box.addView(h)
                AlertDialog.Builder(this).setTitle(L.t("Custom rootfs URL")).setView(box)
                    .setPositiveButton(L.t("Next")) { _, _ ->
                        val url = u.text.toString().trim()
                        if (url.startsWith("http")) confirmDownload(L.t("Custom system"), url, h.text.toString().trim().ifEmpty { null })
                        else ui.toast("Enter an http(s) URL")
                    }.setNegativeButton(L.t("Cancel"), null).show()
            } else {
                resolved = null
                ui.job("Looking up…", { _ -> resolved = Downloader.CATALOG[i].resolve() }) { e ->
                    val r = resolved
                    if (e == null && r != null) confirmDownload(r.name, r.url, r.sha256)
                }
            }
        }
    }

    /** Shows the real download size, an estimate of the installed size and the free space, then asks. */
    private fun confirmDownload(name: String, url: String, sha: String?) {
        var size = -1L
        ui.job("Checking size…", { _ -> size = Downloader.size(url) }) { e ->
            if (e != null) return@job
            val free = filesDir.usableSpace
            val est = if (size > 0) size * 3 else -1L   // gz/xz rootfs tarballs typically unpack to ~3x
            val low = est > 0 && free < est + 200L * 1024 * 1024
            ui.confirm(
                L.f("Download %s", name),
                url + "\n\n" + L.f("Download: %s", fmtBytes(size)) + "\n" +
                    L.f("Installed (estimate): %s", if (est > 0) "≈ " + fmtBytes(est) else L.t("unknown")) + "\n" +
                    L.f("Free space: %s", fmtBytes(free)) + "\n" +
                    (if (sha != null) L.t("SHA-256 will be verified.") else L.t("No checksum: the download is not verified.")) +
                    (if (low) "\n\n" + L.t("⚠ There may not be enough free space.") else ""),
                if (low) "Download anyway" else "Download"
            ) { runDownload(url, sha, name) }
        }
    }

    private var resolved: Downloader.Resolved? = null

    private fun runDownload(url: String, sha: String?, name: String) {
        ui.ensureKeyUnlocked {
            ui.job(L.f("Downloading %s", name), { prog ->
                val c = Downloader.open(url)
                val s = SystemStore.importStream(name, c.inputStream, c.contentLengthLong, sha, prog)
                if (Cfg.activeSystem.isEmpty()) Cfg.activeSystem = s.id
            }) { show("systems") }
        }
    }

    // ---- Appearance
    /** KyaniteLauncher has the same themes with the same ids; it ignores this if it is not installed. */
    private fun syncLauncherTheme() {
        if (!Cfg.guiThemeLauncher) return
        for (pkg in listOf("io.github.stringmanolo.KyaniteLauncher", "io.github.stringmanolo.KyaniteLauncher.debug")) {
            runCatching { contentResolver.call(Uri.parse("content://$pkg.control"), "theme", Cfg.guiTheme, null) }
        }
    }

    private fun lookTab(): View {
        val p = ui.page()
        ui.header(p, "Language", 0)
        ui.note(p, "Automatic by default: the system language is used when it is available, otherwise English. Once you pick a language here it is always kept.")
        ui.spinner(p, L.NAMES, L.CODES.indexOf(L.current()).coerceAtLeast(0)) { i ->
            L.choose(L.CODES[i])
            relabel()
            show("look")
        }
        ui.check(p, "Hide Android's status bar (swipe from the top to see it)", Cfg.hideStatusBar) { Cfg.hideStatusBar = it }
        ui.header(p, "Desktop and launcher theme")
        ui.label(p, "Theme")
        // id written to desktop.conf -> name. A theme sets the panels, the Store and the wallpaper.
        val themes = listOf(
            "securitydojo" to "Security Dojo", "lagoa" to "Lagoa", "cristal" to "Cristal",
            "fluido" to "Fluido", "mareira" to "Mareira", "pergameo" to "Pergameo",
            "toxo" to "Toxo", "brote" to "Brote", "nacre" to "Nacre", "faro" to "Faro",
            "ardora" to "Ardora", "beirado" to "Beirado", "constela" to "Constela",
            "caballeros" to "Caballeros", "mago" to "Mago",
            "dojo" to "道場 (Dojo)", "kyanite" to "Kyanite (blue)",
            "panel" to "Panel", "samurai" to "Samurái", "washi" to "Washi",
            "sargadelos" to "Sargadelos", "cies" to "Illas Cíes",
            "bandeira" to "Bandeira", "meigas" to "Meigas",
        )
        ui.spinner(p, themes.map { it.second }, themes.indexOfFirst { it.first == Cfg.guiTheme }.coerceAtLeast(0)) {
            // the theme brings its own wallpaper: the slideshow would replace it
            Cfg.guiTheme = themes[it].first; Cfg.guiWallAuto = false; KeyboardTab.syncTheme(this)
            if (Cfg.guiEnabled) sendGui(true)
            syncLauncherTheme()
            show("look")
        }
        ui.check(p, "Use this theme on KyaniteLauncher too", Cfg.guiThemeLauncher) { Cfg.guiThemeLauncher = it; syncLauncherTheme() }
        ui.header(p, "Appearance")
        ui.note(p, "Changes apply instantly; the session is not restarted.")
        ui.label(p, "Colour scheme")
        val names = Themes.ALL.map { it.name } + "Custom…"
        val sel = if (work.themeId == "custom") Themes.ALL.size else Themes.ALL.indexOfFirst { it.id == work.themeId }.coerceAtLeast(0)
        ui.spinner(p, names, sel) {
            if (it == Themes.ALL.size) customThemeDialog() else { work = work.copy(themeId = Themes.ALL[it].id); pushLook() }
        }
        ui.button(p, "Edit custom colours…", 6) { customThemeDialog() }
        ui.label(p, "Font size (sp)")
        ui.spinner(p, AppConfig.FONT_CHOICES.map { it.toString() }, AppConfig.FONT_CHOICES.indexOf(work.fontSp).let { if (it < 0) 2 else it }) {
            work = work.copy(fontSp = AppConfig.FONT_CHOICES[it]); pushLook()
        }
        ui.check(p, "Bold font", work.fontBold) { work = work.copy(fontBold = it); pushLook() }
        return p
    }

    private fun pushLook() {
        val c = AppConfig.load(this)
        c.copy(themeId = work.themeId, fontSp = work.fontSp, fontBold = work.fontBold).save(this)
        if (old.configured) sendApply(false)
    }

    private fun customThemeDialog() {
        val keys = listOf("background", "foreground", "cursor") + (0..15).map { "color$it" }
        val start = Themes.byId(if (work.themeId == "custom") "custom" else work.themeId)
        val values = mutableListOf(start.bg, start.fg, start.cursor).apply { addAll(start.ansi) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(ui.dp(16), ui.dp(8), ui.dp(16), 0) }
        val fields = ArrayList<EditText>()
        val base = Ui(this)
        base.label(box, "Start from", 0)
        base.spinner(box, Themes.ALL.map { it.name }, Themes.ALL.indexOfFirst { it.id == start.id }.coerceAtLeast(0)) { i ->
            val t = Themes.ALL[i]
            val vs = listOf(t.bg, t.fg, t.cursor) + t.ansi
            vs.forEachIndexed { k, v -> fields[k].setText(v) }
        }
        keys.forEachIndexed { i, k ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val label = TextView(this).apply { text = L.t(k); textSize = 12f }
            val e = EditText(this).apply { setText(values[i]); textSize = 13f; setSingleLine() }
            fields.add(e)
            row.addView(label, LinearLayout.LayoutParams(ui.dp(96), -2))
            row.addView(e, LinearLayout.LayoutParams(0, -2, 1f))
            box.addView(row)
        }
        AlertDialog.Builder(this).setTitle(L.t("Custom colours (#RRGGBB)")).setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(L.t("Save")) { _, _ ->
                val v = fields.map { it.text.toString().trim() }
                if (v.all { runCatching { Color.parseColor(it) }.isSuccess }) {
                    Cfg.customTheme = v.joinToString(",")
                    work = work.copy(themeId = "custom")
                    pushLook(); show("look")
                } else ui.toast("Invalid colour: use #RRGGBB")
            }.setNegativeButton(L.t("Cancel"), null).show()
    }

    // ---- Security
    private fun securityTab(): View {
        val p = ui.page()
        ui.header(p, "PIN lock", 0)
        ui.check(p, "Require a PIN to use the app", Cfg.pinEnabled) { on ->
            if (on) picker(Intent(this, PinActivity::class.java).putExtra(PinActivity.EXTRA_MODE, PinActivity.MODE_SET), REQ_SETPIN)
            else ui.confirm("Disable PIN", "Anyone with the phone will be able to open the app.", "Disable") { AppLock.clearPin(); show("sec") }
        }
        if (Cfg.pinEnabled) {
            ui.button(p, "Change PIN", 4) { picker(Intent(this, PinActivity::class.java).putExtra(PinActivity.EXTRA_MODE, PinActivity.MODE_SET), REQ_SETPIN) }
            ui.button(p, if (Cfg.duressHash.isEmpty()) "Set a duress PIN…" else "Change the duress PIN…", 4) {
                picker(Intent(this, PinActivity::class.java).putExtra(PinActivity.EXTRA_MODE, PinActivity.MODE_DURESS), REQ_DURESS)
            }
            ui.label(p, "Lock again")
            val opts = listOf(0, 1, 5, 15, 60)
            ui.spinner(p, listOf("Whenever the app is left", "After 1 min", "After 5 min", "After 15 min", "After 1 hour"), opts.indexOf(Cfg.pinTimeoutMin).coerceAtLeast(0)) {
                Cfg.pinTimeoutMin = opts[it]
            }
        }

        ui.header(p, "Encryption & compression at rest")
        ui.note(p, "While a system is not in use it is stored as an archive: compressed (saves space with many systems) and/or encrypted with AES-256-GCM. It is unpacked when you start it and packed again when the session ends. Protects stopped systems against malware or backdoors in a running one, and against someone copying your files.")
        ui.label(p, "Compression")
        val comps = listOf("none", "fast", "best")
        ui.spinner(p, listOf("None", "Fast (gzip)", "Best (xz, slow)"), comps.indexOf(Cfg.compression).coerceAtLeast(0)) { i ->
            if (busy()) { show("sec"); return@spinner }
            ui.ensureKeyUnlocked {
                Cfg.compression = comps[i]
                val pol = Policy.current()
                ui.job("Re-packing systems", { prog ->
                    SystemStore.reconcile(pol, { KeyManager.dek() }, if (pol.encrypt) KeyManager.dek() else null, false, prog)
                }) { show("sec") }
            }
        }
        ui.check(p, "Encrypt systems at rest", Cfg.encryptAtRest) { on ->
            if (busy()) { show("sec"); return@check }
            if (on) enableEncryption() else disableEncryption()
        }
        if (Cfg.encryptAtRest) {
            ui.note(p, L.t("Key:") + " " + (if (KeyManager.mode() == "passphrase") L.t("your passphrase (asked once per session; the key is forgotten from memory afterwards)") else L.t("generated by the app, stored in the Android Keystore")))
            ui.button(p, "Change key type / passphrase…", 4) { changeKey() }
            ui.button(p, "Rotate the data key (re-encrypt everything)", 4) { rotateKey() }
        }
        ui.note(p, "proot is not a security boundary: malware running inside a session can read that session's files. Use VM mode for real isolation.")

        ui.header(p, "Privacy")
        ui.check(p, "Block screenshots and hide the app in Recents", Cfg.secureScreen) {
            Cfg.secureScreen = it
            if (it) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
            else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            sendApply(false)
        }
        ui.check(p, "Hide notification content on the lock screen", Cfg.hideNotifContent) { Cfg.hideNotifContent = it }
        ui.check(p, "Disable clipboard copy/paste with Android", Cfg.blockClipboard) { Cfg.blockClipboard = it }
        ui.check(p, "Clear the clipboard when the session ends", Cfg.clearClipboardOnExit) { Cfg.clearClipboardOnExit = it }
        ui.check(p, "End the session when the screen turns off", Cfg.closeOnScreenOff) { Cfg.closeOnScreenOff = it }
        ui.note(p, "Ending the session re-packs (and re-encrypts) the system, and forgets a passphrase key from memory.")

        ui.header(p, "Scheduled wipe")
        ui.note(p, "Irreversibly destroys the selected data when a condition is met. The key is destroyed first (crypto-shredding), then every file is overwritten with random data from a throw-away key, then deleted.")
        ui.check(p, "Enable scheduled wipe", Cfg.wipeEnabled) { on ->
            if (on) ui.confirm("Enable wipe", "Your data will be destroyed IRREVERSIBLY when a condition below is met. Make sure you have backups (Systems > Export).", "Enable") { Cfg.wipeEnabled = true; show("sec") }
            else { Cfg.wipeEnabled = false; show("sec") }
        }
        if (Cfg.wipeEnabled) {
            ui.label(p, "Wipe if the app is not opened for…")
            val hrs = listOf(0, 6, 12, 24, 72, 168, 336, 720)
            ui.spinner(p, listOf("Never", "6 hours", "12 hours", "1 day", "3 days", "7 days", "14 days", "30 days"), hrs.indexOf(Cfg.wipeInactivityHours).coerceAtLeast(0)) { Cfg.wipeInactivityHours = hrs[it] }
            ui.label(p, "Wipe after this many wrong PIN attempts")
            val tries = listOf(0, 3, 5, 10)
            ui.spinner(p, listOf("Never", "3", "5", "10"), tries.indexOf(Cfg.wipeFailedPins).coerceAtLeast(0)) { Cfg.wipeFailedPins = tries[it] }
            ui.check(p, "Wipe when the duress PIN is entered", Cfg.wipeOnDuress) { Cfg.wipeOnDuress = it }
            ui.check(p, "Wipe if USB debugging (ADB) is enabled", Cfg.wipeOnAdb) { Cfg.wipeOnAdb = it }
            val dl = if (Cfg.wipeDeadline > 0) java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(Cfg.wipeDeadline)) else L.t("off")
            ui.button(p, L.f("Wipe on a date: %s", dl), 6) { pickDeadline() }
            ui.header(p, "What to wipe", 10)
            ui.check(p, "Systems", Cfg.wipeSystems) { Cfg.wipeSystems = it }
            ui.check(p, "LiveCD persistence", Cfg.wipeLivecd) { Cfg.wipeLivecd = it }
            ui.check(p, "Snapshots", Cfg.wipeSnapshots) { Cfg.wipeSnapshots = it }
            ui.check(p, "Then fill the free space with random files and delete them (anti-forensics)", Cfg.wipeFillFree) { Cfg.wipeFillFree = it }
            ui.note(p, "The fill step can take a long time and temporarily leaves ~200 MB free. Conditions are checked about every 30 minutes by Android's job scheduler and when the app starts, so timing is approximate.")
        }
        ui.button(p, "Wipe now…", 10) {
            ui.confirm("Wipe now", "This destroys the selected data (see above; if scheduled wipe is off, systems, LiveCD persistence and snapshots) IRREVERSIBLY.", "Continue") {
                ui.prompt("Type WIPE to confirm", "WIPE") { t ->
                    if (t.trim() == "WIPE") {
                        startService(Intent(this, TerminalService::class.java).setAction(TerminalService.ACTION_WIPE).putExtra("reason", "manual").putExtra("force", true))
                        ui.toast("Wipe started (see the notification).")
                    } else ui.toast("Cancelled")
                }
            }
        }
        return p
    }

    private fun pickDeadline() {
        val c = Calendar.getInstance()
        DatePickerDialog(this, { _, y, m, d ->
            TimePickerDialog(this, { _, h, min ->
                val cal = Calendar.getInstance(); cal.set(y, m, d, h, min, 0)
                Cfg.wipeDeadline = cal.timeInMillis; show("sec")
            }, 12, 0, true).show()
        }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
            setButton(AlertDialog.BUTTON_NEUTRAL, L.t("Clear")) { _, _ -> Cfg.wipeDeadline = 0L; show("sec") }
        }.show()
    }

    private fun enableEncryption() {
        ui.choose("Key type", listOf("App-generated key (Android Keystore, nothing to remember)", "My passphrase (asked once per session)")) { m ->
            fun go(mode: String, pass: CharArray?) {
                ui.job("Encrypting systems", { prog ->
                    KeyManager.enable(mode, pass)
                    Cfg.encryptAtRest = true
                    val pol = Policy(true, Compression.of(Cfg.compression))
                    SystemStore.reconcile(pol, { KeyManager.dek() }, KeyManager.dek(), false, prog)
                }) { show("sec") }
            }
            if (m == 0) go("keystore", null) else ui.newPassphrase("Choose a passphrase") { go("passphrase", it) }
        }
    }

    private fun disableEncryption() {
        ui.confirm("Disable encryption", "All systems and snapshots will be decrypted and the key deleted.", "Disable") {
            ui.ensureKeyUnlocked {
                ui.job("Decrypting", { prog ->
                    val old = KeyManager.dek()
                    SystemStore.reconcile(Policy(false, Compression.of(Cfg.compression)), { old }, null, false, prog)
                    Cfg.encryptAtRest = false
                    KeyManager.destroy()
                }) { show("sec") }
            }
        }
    }

    private fun changeKey() {
        ui.ensureKeyUnlocked {
            ui.choose("Key type", listOf("App-generated key (Android Keystore)", "New passphrase")) { m ->
                if (m == 0) { KeyManager.rewrap("keystore", null); ui.toast("Key changed"); show("sec") }
                else ui.newPassphrase("New passphrase") { KeyManager.rewrap("passphrase", it); ui.toast("Passphrase changed"); show("sec") }
            }
        }
    }

    private fun rotateKey() {
        if (busy()) return
        fun go(pass: CharArray?) {
            ui.job("Rotating key", { prog ->
                val old = KeyManager.dek()
                val nw = KeyManager.newDek()
                SystemStore.reconcile(Policy(true, Compression.of(Cfg.compression)), { old }, nw, true, prog)
                if (pass != null) KeyManager.replaceDek(nw, "passphrase", pass) else KeyManager.replaceDek(nw)
            }) { show("sec") }
        }
        ui.confirm("Rotate key", "Every archive is re-encrypted with a new key. Do not interrupt this.", "Rotate") {
            if (KeyManager.mode() == "passphrase") {
                ui.prompt("Passphrase", "Current passphrase", password = true) { s ->
                    if (KeyManager.unlock(s.toCharArray())) go(s.toCharArray()) else ui.toast("Wrong passphrase")
                }
            } else go(null)
        }
    }

    // ---- Network
    private fun networkTab(): View {
        val p = ui.page()
        ui.header(p, "Network", 0)
        ui.check(p, "Allow network access", Cfg.allowNetwork) { on ->
            if (on) { Cfg.allowNetwork = true; NetBlockService.apply(this); show("net") }
            else {
                val c = NetBlockService.consentIntent(this)
                if (c != null) picker(c, REQ_VPN) else { Cfg.allowNetwork = false; NetBlockService.apply(this); show("net") }
            }
        }
        ui.note(p, L.t("Block status:") + " " + when {
            Cfg.allowNetwork -> L.t("not needed (the network is allowed)")
            NetBlockService.active -> L.t("ACTIVE")
            else -> L.t("NOT ACTIVE: sessions refuse to start until it is (fail closed)")
        }, 6)
        ui.note(p, "When off: every process of this app, including your Kyanite systems, cannot reach the network (a local VPN with no exit silently drops their traffic; Android asks for VPN consent once). The VM gets no network device. The app itself will not download rootfs, check for updates, or open the browser.")
        ui.note(p, "For a guarantee that survives this app being killed, enable Android's \"Always-on VPN\" and \"Block connections without VPN\" for Kyanite in the system VPN settings.")
        ui.note(p, "Android cannot remove the INTERNET permission at runtime. A build without it can be produced on request.")
        ui.check(p, "Give the VM a network device (when the network is allowed)", Cfg.vmNic) { Cfg.vmNic = it }
        return p
    }

    // ---- Updates
    // ------------------------------------------------------------------ Firewall

    private var pendingLogDir: String? = null

    private fun firewallTab(): View {
        val p = ui.page()
        ui.header(p, "Firewall", 0)
        ui.check(p, "Ask before every network connection", Cfg.fwEnabled) { Cfg.fwEnabled = it; show("fw") }
        ui.note(p, "When on, programs running in your System or LiveCD (not in the VM) ask for permission before connecting to an IP address, like a desktop firewall. It applies from the next session start. While a question is open, every program is paused.")
        val canOverlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(this)
        if (Cfg.fwEnabled && !canOverlay) {
            ui.note(p, "✗ To show the question over other apps, allow \"Display over other apps\". Without it you only get a notification with Allow / Deny buttons.", 8)
            ui.button(p, "Allow display over other apps", 4) {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
        }
        ui.check(p, "Also show a notification for each question", Cfg.fwNotify) { Cfg.fwNotify = it }
        ui.note(p, "The question itself always appears as a window. The notification is optional and off by default; it is used anyway when the window cannot be shown, so there is always a way to answer.")

        ui.header(p, "When no rule matches")
        val policies = listOf("ask", "allow", "deny")
        ui.radios(p, listOf("Ask me", "Allow", "Deny"), policies.indexOf(Cfg.fwDefault).coerceAtLeast(0)) { Cfg.fwDefault = policies[it] }
        ui.check(p, "Allow local connections (127.0.0.1, ::1) without asking", Cfg.fwLoopback) { Cfg.fwLoopback = it }

        ui.header(p, "Names (local DNS)")
        ui.check(p, "Resolve names with a local DNS", Cfg.fwDns) { Cfg.fwDns = it; show("fw") }
        ui.note(p, "Needs the firewall on. The environment's name lookups (port 53) are sent to a resolver inside Kyanite, which forwards them to the real DNS servers. That lets questions, rules and logs show the domain (example.com) next to the address, and lets a rule that has only a domain block the lookup. It applies from the next session start. Lookups made over HTTPS (DoH) or over another port are not seen.")
        if (Cfg.fwDns) {
            ui.note(p, L.f("Listens on 127.0.0.1:%d (UDP and TCP). Test it inside the environment: dig @127.0.0.1 -p %d example.com", Cfg.fwDnsPort, Cfg.fwDnsPort), 8)
            ui.button(p, "Change the DNS port", 4) {
                ui.prompt("DNS port", "1024-65535", Cfg.fwDnsPort.toString()) { v ->
                    val n = v.trim().toIntOrNull()
                    if (n == null || n < 1024 || n > 65535) ui.toast("Choose a port between 1024 and 65535.")
                    else { Cfg.fwDnsPort = n; show("fw") }
                }
            }
            Firewall.notice?.let { ui.note(p, "✗ $it", 8) }
            ui.check(p, "Put name lookups in the log", Cfg.fwDnsLog) { Cfg.fwDnsLog = it }
            ui.note(p, L.f("DNS servers: %s", if (Cfg.fwDnsUpstream.isEmpty()) L.t("those of the current network") else Cfg.fwDnsUpstream), 8)
            ui.button(p, "Change the DNS servers", 4) {
                ui.prompt("DNS servers", "1.1.1.1, 9.9.9.9 (empty = the network's own)", Cfg.fwDnsUpstream) { v ->
                    val tokens = v.split(',', ' ', ';').map { it.trim() }.filter { it.isNotEmpty() }
                    if (tokens.any { FwMatch.literal(it) == null }) ui.toast("Only IP addresses, separated by commas.")
                    else { Cfg.fwDnsUpstream = tokens.joinToString(", "); show("fw") }
                }
            }
        }

        ui.header(p, "Traffic inspection (HTTP and HTTPS)")
        ui.check(p, "Inspect HTTP and HTTPS traffic", Cfg.fwMitm) { Cfg.fwMitm = it; show("fw") }
        ui.note(p, "Needs the firewall on. Connections to the chosen ports go through a proxy inside Kyanite that opens HTTPS with a certificate of its own, so the traffic can be read, logged, changed or blocked by content rules. Programs have to trust the Kyanite CA: for the session it is added to the certificate bundle they read (nothing is written into the system), which covers curl, wget, git, apt, pip and Node. It does NOT cover programs with their own list of certificates (Go, Java, Firefox), nor those that pin a certificate: those will refuse the connection. Applies from the next session start.")
        if (Cfg.fwMitm) {
            if (!Cfg.fwEnabled) ui.note(p, "✗ Inspection needs \"Ask before every network connection\" (the first box of this screen).", 8)
            Firewall.notice?.let { ui.note(p, "✗ $it", 8) }
            ui.note(p, L.f("Ports inspected: %s   ·   proxy port: %d", Cfg.fwMitmPorts, Cfg.fwMitmPort), 8)
            ui.button(p, "Change the ports to inspect", 4) {
                ui.prompt("Ports to inspect", "80,443", Cfg.fwMitmPorts) { v ->
                    val t = v.trim()
                    if (t.isEmpty() || !FwMatch.validPorts(t)) ui.toast("Use ports like 80,443 or 8000-9000.")
                    else { Cfg.fwMitmPorts = t; show("fw") }
                }
            }
            ui.button(p, "Change the proxy port", 4) {
                ui.prompt("Proxy port", "1024-65535", Cfg.fwMitmPort.toString()) { v ->
                    val n = v.trim().toIntOrNull()
                    if (n == null || n < 1024 || n > 65535) ui.toast("Choose a port between 1024 and 65535.")
                    else { Cfg.fwMitmPort = n; show("fw") }
                }
            }
            ui.check(p, "Show bodies decompressed (gzip, deflate, br, zstd)", Cfg.fwMitmDecompress) { Cfg.fwMitmDecompress = it }
            ui.check(p, "Keep the start of the bodies in the log", Cfg.fwMitmLogBodies) { Cfg.fwMitmLogBodies = it }
            ui.note(p, "Bodies in the log can contain passwords and personal data. They are encrypted like the rest of the log if \"Encrypt the logs\" is on. With decompression off, bodies are logged as they travel.")
            ui.check(p, "Block QUIC (UDP 443) so programs use TCP", Cfg.fwMitmBlockQuic) { Cfg.fwMitmBlockQuic = it }
            ui.note(p, try { L.f("CA fingerprint (SHA-256): %s", FwCa.fingerprint()) } catch (e: Exception) { L.f("Failed: %s", e.message ?: e.javaClass.simpleName) }, 8)
            ui.button(p, "Export the CA certificate", 4) {
                picker(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                    .setType("application/x-pem-file").putExtra(Intent.EXTRA_TITLE, "kyanite-firewall-ca.pem"), REQ_EXPORT_CA)
            }
            ui.button(p, "Create a new CA", 4) {
                ui.confirm("Create a new CA", "The current CA stops being used and a new one is made. Programs that had the old one saved (an exported copy) will refuse the inspection until they get the new one.", "Create") {
                    try { FwCa.reset(); ui.toast("Done") } catch (e: Exception) { ui.toast(L.f("Failed: %s", e.message ?: e.javaClass.simpleName)) }
                    show("fw")
                }
            }
            ui.button(p, "Content rules…", 4) { fwPick(2) }
        }

        ui.header(p, "Incoming traffic (servers)")
        ui.check(p, "Open ports for the servers of the environments", Cfg.fwInbound) { Cfg.fwInbound = it; Firewall.reloadListeners(); show("fw") }
        ui.note(p, "Kyanite listens on a public port and passes what arrives to your server, which listens on another port of this device. Content rules (set to \"only incoming\") can block paths such as /etc, change requests and answers, or reply with your own text, and live editing can hold requests. Works without the firewall questions. With a certificate and key of your server, HTTPS is opened here too.")
        if (Cfg.fwInbound) {
            Firewall.notice?.let { ui.note(p, "✗ $it", 8) }
            ui.button(p, "Incoming ports…", 4) { fwPick(3) }
            ui.button(p, "Content rules…", 4) { fwPick(2) }
        }

        ui.header(p, "Live editing of traffic")
        ui.check(p, "Offer to edit traffic live (like an intercepting proxy)", Cfg.fwIntercept) { Cfg.fwIntercept = it; Firewall.reloadIntercept(); show("fw") }
        ui.note(p, "Each message that matches is held: a notification and an editor screen let you change it as raw HTTP, forward it or drop it with your own answer. The program (or the client of your server) waits meanwhile; an unanswered message is refused. Needs \"Inspect HTTP and HTTPS traffic\" or incoming ports.")
        if (Cfg.fwIntercept) {
            ui.check(p, "Also hold the responses (not only the requests)", Cfg.fwInterceptResp) { Cfg.fwInterceptResp = it; Firewall.reloadIntercept() }
            val sides = listOf("both", "in", "out")
            ui.label(p, "Which traffic")
            ui.spinner(p, listOf(L.t("Incoming and outgoing"), L.t("Only incoming (to my servers)"), L.t("Only outgoing (from programs)")),
                sides.indexOf(Cfg.fwInterceptSide).coerceAtLeast(0)) { Cfg.fwInterceptSide = sides[it]; Firewall.reloadIntercept() }
            ui.note(p, L.f("Only for these domains: %s   ·   refuse after %d s", Cfg.fwInterceptHost.ifEmpty { "*" }, Cfg.fwInterceptTimeout), 8)
            ui.button(p, "Choose the domains", 4) {
                ui.prompt("Domains to hold (empty = all)", "*.example.com", Cfg.fwInterceptHost) { v -> Cfg.fwInterceptHost = v.trim(); Firewall.reloadIntercept(); show("fw") }
            }
            ui.button(p, "Change the time before refusing", 4) {
                ui.prompt("Seconds", "5-600", Cfg.fwInterceptTimeout.toString()) { v ->
                    val n = v.trim().toIntOrNull()
                    if (n == null || n < 5 || n > 600) ui.toast("Choose between 5 and 600 seconds.")
                    else { Cfg.fwInterceptTimeout = n; Firewall.reloadIntercept(); show("fw") }
                }
            }
            ui.button(p, "Open the editor", 4) { expectReturn = true; startActivity(Intent(this, FirewallInterceptActivity::class.java)) }
        }

        ui.header(p, "Rules and log of an environment")
        ui.button(p, "Rules…", 4) { fwPick(0) }
        ui.button(p, "Connection log…", 4) { fwPick(1) }

        ui.header(p, "Connection log")
        ui.check(p, "Save a log of the connections", Cfg.fwLog) { Cfg.fwLog = it; show("fw") }
        ui.check(p, "Encrypt the logs", Cfg.fwLogEncrypt) { on -> setLogEncryption(on) }
        ui.note(p, "A log can contain passwords, tokens and every address you visit. Encrypted logs use a random key that Kyanite creates and keeps for you (protected by the Android Keystore): copies of the files are unreadable without this app. To read them with another program or to export them, untick this box: they are decrypted right away. Tick it again to encrypt them again.")
        ui.note(p, L.f("Folder: %s", FwLog.baseDir().path), 8)
        ui.button(p, "Change the log folder", 4) { pickLogDir() }
        FwLog.lastError?.let { ui.note(p, L.f("Last log error: %s", it), 4) }

        ui.header(p, "Command for scripts")
        ui.check(p, "Add the kyanite-firewall command to the environments", Cfg.fwCli) { Cfg.fwCli = it; show("fw") }
        ui.note(p, "While this is on, the command kyanite-firewall exists inside your System / LiveCD: it reads the log and lists, exports and imports rules, so scripts can configure the firewall of a server. Nothing is installed in the system: the command is only there for sessions started with this box ticked. Run kyanite-firewall help inside.")
        if (Cfg.fwCli) {
            if (!java.io.File(Paths.nativeLibDir(this), "libkyanite-fw.so").exists()) {
                ui.note(p, "✗ This build of Kyanite does not include the command binary, so it will not appear.", 8)
            }
            ui.check(p, "Allow the command to change rules (otherwise it can only read)", Cfg.fwCliWrite) { Cfg.fwCliWrite = it; show("fw") }
            if (Cfg.fwCliWrite) {
                ui.check(p, "Ask me to confirm every change the command makes", Cfg.fwCliConfirm) { Cfg.fwCliConfirm = it }
                ui.note(p, "Careful: any program inside the environment can use the command, including the ones the firewall is meant to control. With confirmation off, a malicious program could allow itself. Keep confirmation on unless you trust everything that runs there.")
            }
        }
        return p
    }

    private fun phoneSection(p: LinearLayout) {
        ui.header(p, "Phone commands")
        ui.check(p, "Add the phone command to the environments", Cfg.phoneCmd) { Cfg.phoneCmd = it; show("env") }
        ui.note(p, "Control the phone from the terminal: run phone help inside. Takes effect in new sessions. Contacts, SMS, calls, brightness and notifications need KyaniteLauncher, which asks for those permissions.")
        if (Cfg.phoneCmd) ui.check(p, "Sudo mode: ask before phone commands (an approval lasts 5 minutes)", Cfg.phoneSudo) { Cfg.phoneSudo = it }
        if (Cfg.phoneCmd && !java.io.File(Paths.nativeLibDir(this), "libkyanite-phone.so").exists()) {
            ui.note(p, "✗ This build of Kyanite does not include the command binary, so it will not appear.", 8)
        }
    }

    private fun setLogEncryption(on: Boolean) {
        val run = {
            ui.job("Converting the logs…", { _ -> FwLog.convertAll(on) }) { err ->
                if (err == null) Cfg.fwLogEncrypt = on
                else ui.toast(L.f("Failed: %s", err.message ?: err.javaClass.simpleName))
                show("fw")
            }
        }
        if (on) run()
        else {
            show("fw")   // puts the box back until the user confirms
            ui.confirm("Decrypt the logs",
                "The existing logs will be rewritten as plain text and new ones will be saved in plain text: any app that can read the folder will be able to read them.",
                "Decrypt") { run() }
        }
    }

    private fun pickLogDir() {
        val downloads = android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS).absolutePath + "/Kyanite-firewall"
        ui.choose("Log folder", listOf("App storage (private, default)", "Downloads/Kyanite-firewall", "Custom folder…")) {
            when (it) {
                0 -> { Cfg.fwLogDir = ""; show("fw") }
                1 -> setLogDir(downloads)
                else -> ui.prompt("Log folder", "/storage/emulated/0/...", Cfg.fwLogDir.ifEmpty { downloads }) { v -> setLogDir(v.trim()) }
            }
        }
    }

    /** Folders outside the app need the storage permission (the same one as "shared storage" in Environment). */
    private fun setLogDir(path: String) {
        if (path.isEmpty()) return
        val own = path.startsWith(filesDir.absolutePath) || (getExternalFilesDir(null)?.let { path.startsWith(it.absolutePath) } == true)
        if (!own && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            pendingLogDir = path
            requestPermissions(arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE), REQ_FWLOG)
            return
        }
        applyLogDir(path)
    }

    private fun applyLogDir(path: String) {
        val ok = try {
            val d = java.io.File(path)
            d.mkdirs()
            val t = java.io.File(d, ".kyanite-write-test")
            t.writeText("x")
            t.delete()
            true
        } catch (e: Exception) { false }
        if (ok) { Cfg.fwLogDir = path; show("fw") } else ui.toast("Cannot write to that folder")
    }

    /** kind: 0 = rules, 1 = connection log, 2 = content rules */
    private fun fwPick(kind: Int) {
        val sc = listOf(SystemStore.LIVECD_ID to "LiveCD") + SystemStore.systems().map { it.id to it.name }
        ui.choose("Choose an environment", sc.map { it.second }) { i ->
            expectReturn = true   // do not lock the app while moving between its own screens
            val cls = when (kind) {
                0 -> FirewallRulesActivity::class.java
                2 -> FirewallContentRulesActivity::class.java
                3 -> FirewallListenersActivity::class.java
                else -> FirewallLogActivity::class.java
            }
            startActivity(Intent(this, cls).putExtra("scope", sc[i].first).putExtra("name", sc[i].second))
        }
    }

    private fun updatesTab(): View {
        val p = ui.page()
        ui.header(p, "Updates", 0)
        ui.note(p, L.f("Current version: %s. Source: github.com/%s releases.", Updater.currentVersion(this), Updater.REPO))
        val modes = listOf("none", "manual", "auto")
        ui.radios(p, listOf("No updates (never contacts GitHub)", "Manual (opens the releases page in your browser, nothing else)", "Automatic (check, download and offer to install)"),
            modes.indexOf(Cfg.updateMode).coerceAtLeast(0)) {
            Cfg.updateMode = modes[it]
            show("upd")
            // Ask for "install unknown apps" NOW. Android would otherwise ask only when the installer opens, after the
            // download, and the install would not continue by itself.
            if (Cfg.updateMode == "auto" && !Updater.canInstall(this)) askInstallPermission()
        }
        if (Cfg.updateMode == "auto") {
            val allowed = Updater.canInstall(this)
            ui.note(p, if (allowed) "✓ Installing updates is allowed." else "✗ Not allowed yet: updates will download but cannot be installed until you allow it.", 8)
            if (!allowed) ui.button(p, "Allow installing updates", 4) { askInstallPermission() }
            ui.label(p, "Check every")
            val hrs = listOf(1, 2, 4, 8, 12, 24, 48, 168)
            ui.spinner(p, hrs.map { if (it < 24) L.f("%d hours", it) else L.f("%d day(s)", it / 24) }, hrs.indexOf(Cfg.updateHours).let { if (it < 0) 3 else it }) { Cfg.updateHours = hrs[it] }
            ui.button(p, "Check now", 8) { checkNow() }
        }
        if (Cfg.updateMode == "manual") {
            ui.button(p, "Open the releases page", 8) {
                if (!Cfg.allowNetwork) ui.toast("The network is disabled (Network tab).")
                else startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Updater.releasesPage())))
            }
        }
        Updater.pendingApk(this)?.let { (apk, ver) ->
            ui.button(p, L.f("Install the downloaded update (%s)", ver), 10) { installDownloaded(apk) }
        }
        if (Cfg.lastUpdateInfo.isNotEmpty()) ui.note(p, L.f("Last check: %s", L.t(Cfg.lastUpdateInfo)), 10)
        ui.note(p, "Android always asks you to confirm an install and only accepts an APK signed with the same key as the installed app. Debug builds (package …debug) are not updated by release APKs.")
        return p
    }

    /** Explains, then opens the Android screen that grants "install unknown apps" to Kyanite. */
    private fun askInstallPermission() {
        ui.confirm(
            "Allow installing updates",
            "Android needs your permission before Kyanite can install updates. Without it the update is downloaded but the installation never starts. On the next screen enable \"Allow from this source\" and press back.",
            "Open Android settings"
        ) { picker(Updater.permissionIntent(this), REQ_UNKNOWN) }
    }

    private fun installDownloaded(apk: java.io.File) {
        if (!Updater.canInstall(this)) { askInstallPermission(); return }
        picker(Updater.installIntent(this, apk), REQ_INSTALL)
    }

    private fun checkNow() {
        var rel: Updater.Release? = null
        var apk: java.io.File? = null
        ui.job("Checking for updates", { prog ->
            val r = Updater.latest()
            rel = r
            Cfg.lastUpdateCheck = System.currentTimeMillis()
            if (Updater.isNewer(r.tag, Updater.currentVersion(this)) && r.apkUrl != null) {
                apk = Updater.download(this, r) { prog(it, L.f("Downloading %s…", r.tag)) }
                Cfg.lastUpdateInfo = L.f("Update %s downloaded", r.tag)
            } else Cfg.lastUpdateInfo = L.f("Up to date (latest %s)", r.tag)
        }) { e ->
            if (e == null) {
                val f = apk
                if (f != null) installDownloaded(f) else ui.toast(Cfg.lastUpdateInfo)
            }
            show("upd")
        }
    }

    // ------------------------------------------------------------------ results

    private fun queryName(uri: Uri): Pair<String, Long> {
        var n = "imported"
        var s = -1L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (i >= 0) n = c.getString(i)
                val z = c.getColumnIndex(OpenableColumns.SIZE)
                if (z >= 0) s = c.getLong(z)
            }
        }
        return Pair(n, s)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PIN -> {
                pinShowing = false
                if (resultCode == RESULT_OK) { content.visibility = View.VISIBLE; AppLock.touch() } else finish()
            }
            REQ_SETPIN, REQ_DURESS -> show("sec")
            REQ_VPN -> {
                if (resultCode == RESULT_OK) { Cfg.allowNetwork = false; NetBlockService.apply(this) }
                show("net")
            }
            REQ_IMPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    val (fn, size) = queryName(uri)
                    ui.prompt(L.f("Import system (file %s, free %s)", fmtBytes(size), fmtBytes(filesDir.usableSpace)), "Name", fn.substringBefore('.')) { name ->
                        ui.ensureKeyUnlocked {
                            ui.job("Importing", { prog ->
                                val ins = contentResolver.openInputStream(uri) ?: throw java.io.IOException("cannot open the file")
                                val s = SystemStore.importFile(name.ifBlank { "Imported" }, ins, size, prog)
                                if (Cfg.activeSystem.isEmpty()) Cfg.activeSystem = s.id
                            }) { show("systems") }
                        }
                    }
                }
            }
            REQ_EXPORT -> {
                val uri = data?.data
                val pe = pendingExport
                if (resultCode == RESULT_OK && uri != null && pe != null) {
                    ui.job(L.f("Exporting %s", pe.first.name), { prog ->
                        prog(50, "Writing…")
                        val os = contentResolver.openOutputStream(uri) ?: throw java.io.IOException("cannot write the file")
                        SystemStore.export(pe.first.id, os, pe.second)
                    }) { if (it == null) ui.toast("Exported") }
                }
                pendingExport = null
            }
            REQ_UNKNOWN -> {
                show("upd")
                val pending = Updater.pendingApk(this)
                if (pending != null && Updater.canInstall(this)) picker(Updater.installIntent(this, pending.first), REQ_INSTALL)
            }
            REQ_EXPORT_CA -> {
                val uri = data?.data
                if (resultCode == Activity.RESULT_OK && uri != null) {
                    try {
                        contentResolver.openOutputStream(uri, "wt")?.use { it.write(FwCa.pem().toByteArray(Charsets.US_ASCII)) }
                        ui.toast("Done")
                    } catch (e: Exception) { ui.toast(L.f("Failed: %s", e.message ?: e.javaClass.simpleName)) }
                }
            }
            REQ_INSTALL -> show("upd")
            KeyboardTab.REQ_PERMISSION, KeyboardTab.REQ_INSTALL -> {
                KeyboardTab.onResult(this, ui, requestCode, resultCode, ::picker)
                show("kbd")
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_FWLOG) {
            val path = pendingLogDir
            pendingLogDir = null
            if (path != null && grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) applyLogDir(path)
            else ui.toast("Permission denied.")
            return
        }
        if (requestCode == REQ_STORAGE) {
            Cfg.storageAccess = grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED
            if (!Cfg.storageAccess) ui.toast("Permission denied.")
            show("env")
        }
    }

    companion object {
        const val EXTRA_TAB = "tab"
        private val TABS = listOf("env" to "Environment", "systems" to "Systems", "look" to "Appearance",
            "gui" to "Desktop", "kbd" to "Keyboard", "sec" to "Security", "net" to "Network", "fw" to "Firewall", "upd" to "Updates")
        private const val REQ_PIN = 1
        private const val REQ_SETPIN = 2
        private const val REQ_DURESS = 3
        private const val REQ_IMPORT = 4
        private const val REQ_EXPORT = 5
        private const val REQ_VPN = 6
        private const val REQ_STORAGE = 7
        private const val REQ_UNKNOWN = 8
        private const val REQ_INSTALL = 9
        private const val REQ_FWLOG = 10
        private const val REQ_EXPORT_CA = 11
    }
}
