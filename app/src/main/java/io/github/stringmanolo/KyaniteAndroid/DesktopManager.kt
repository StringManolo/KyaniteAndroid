package io.github.stringmanolo.KyaniteAndroid

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.termux.x11.CmdEntryPoint
import java.io.BufferedReader
import android.os.SystemClock
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.io.InputStreamReader
import java.util.Locale

/**
 * Kyanite Desktop: an X server (Termux:X11's, running as a child process of this app), the native desktop shell
 * (panel, menus, wallpapers: libkyanite-desktop.so, outside proot for speed) and a launch agent inside the rootfs
 * (programs started from the panel run there, together with Openbox).
 *
 *   X server    app_process -> com.termux.x11.CmdEntryPoint, socket files/run/x/.X11-unix/X1
 *   shell       libkyanite-desktop.so start   (talks to the X socket directly; HOME is the rootfs' /root, so its
 *               configuration is the same file Kyanite sees at ~/.config/kyanite/desktop.conf)
 *   agent       kyanite-desktop agent         (inside proot: /run/kyanite is files/run, /tmp/.X11-unix is the X socket)
 *
 * The screen can be shown three ways ([Show]); each window that can host it is a [Presenter].
 */
object DesktopManager {
    enum class State { OFF, STARTING, RUNNING, FAILED }
    enum class Show { FULLSCREEN, WINDOWED, NORMAL }

    /** A window that can show the desktop: the desktop activity, its floating window, or the terminal's window. */
    interface Presenter {
        /** Put the desktop in this window. Returns false when it cannot be done right now. */
        fun showDesktop(): Boolean
        fun hideDesktop()
        fun hasDesktop(): Boolean
    }

    @Volatile var state = State.OFF
        private set
    @Volatile var message = ""
        private set

    /** Start threads that may still be unpacking: switching the GUI off does not stop one at once. */
    private val unpacking = AtomicInteger()
    /** The GUI is being extracted or installed. */
    val preparing get() = state == State.STARTING || unpacking.get() > 0

    private const val TAG = "DesktopManager"
    /** Exit status of the desktop when "Update desktop" is pressed in the Store (RESTART_FOR_UPDATE there). */
    private const val RESTART_FOR_UPDATE = 42
    private val main = Handler(Looper.getMainLooper())

    private var app: Context? = null
    private var plan: Plan? = null
    private var generation = 0
    private var xProc: Process? = null
    private var shellProc: Process? = null
    private var agentProc: Process? = null
    private var binder: IBinder? = null
    private var receiver: BroadcastReceiver? = null
    private var host: X11Host? = null
    private var updater: DesktopUpdater? = null
    /** The downloaded release in use; null: the desktop of the APK. */
    private var downloaded: DesktopUpdater.Binaries? = null
    private var shellStarted = 0L
    private val tail = ArrayDeque<String>()
    private val presenters = LinkedHashMap<String, Presenter>()
    private var shownBy: String? = null
    private var lastOpen = 0L

    fun show(): Show = runCatching { Show.valueOf(Cfg.guiShow) }.getOrDefault(Show.NORMAL)

    /** Why the GUI cannot run in this build (empty = fine). */
    fun missing(ctx: Context): List<String> = DesktopAssets.missingParts(ctx)

    fun canDrawOverlays(ctx: Context) = Settings.canDrawOverlays(ctx)

    /** Binds that sessions and the desktop's own proot processes share while the GUI is on. */
    fun binds(ctx: Context): List<Pair<String, String>> {
        if (!Cfg.guiEnabled || missing(ctx).isNotEmpty()) return emptyList()
        val x = File(Paths.x11TmpDir(ctx), ".X11-unix").apply { mkdirs() }
        val run = Paths.runDir(ctx).apply { mkdirs() }
        return listOf(x.absolutePath to "/tmp/.X11-unix", run.absolutePath to "/run/kyanite")
    }

    fun diagnose(ctx: Context): String {
        val sb = StringBuilder()
        val m = missing(ctx)
        sb.append("state: ").append(state).append(if (message.isNotEmpty()) " ($message)" else "").append('\n')
        if (m.isNotEmpty()) sb.append("missing: ").append(m.joinToString()).append('\n')
        sb.append('\n').append(DesktopDebug.report(ctx)).append('\n')
        val crash = CrashLog.last(ctx)
        if (crash.isNotBlank()) sb.append("--- last crash of the app (also files/run/desktop-crash.log) ---\n").append(crash).append('\n')
        sb.append("--- log (also in /run/kyanite/desktop.log inside Kyanite) ---\n")
        synchronized(tail) { for (l in tail.takeLast(70)) sb.append(l).append('\n') }
        return sb.toString().trim()
    }

    // ------------------------------------------------------------------ session hooks (TerminalService)

    fun onSessionStarted(ctx: Context, p: Plan) {
        plan = p
        apply(ctx, restartShell = false)
    }

    fun onSessionStopped(ctx: Context) {
        plan = null
        stop()
    }

    /** The settings changed (or the GUI was switched on / off): make the running state match. */
    fun apply(ctx: Context, restartShell: Boolean) {
        app = ctx.applicationContext
        val p = plan
        val want = Cfg.guiEnabled && p?.root != null
        when {
            want && (state == State.OFF || state == State.FAILED) -> start(p!!)
            !want && state != State.OFF -> stop()
            want && state == State.RUNNING -> {
                if (restartShell) restartShell(p!!)
                // the sound switch applies at once, without restarting the desktop
                val c = ctx.applicationContext
                Thread { if (Cfg.guiAudio) AudioServer.start(c, { _, _ -> }, ::log) else AudioServer.stop(c) }.start()
                main.post { refresh() }
            }
            else -> main.post { refresh() }
        }
    }

    // ------------------------------------------------------------------ presenters

    @Synchronized fun register(key: String, p: Presenter) {
        presenters[key] = p
        main.post { refresh() }
    }

    @Synchronized fun unregister(key: String, p: Presenter) {
        if (presenters[key] === p) presenters.remove(key)
        if (shownBy == key) shownBy = null
    }

    /** Creates the X11 view for a presenter ([base] decides the Context: an Activity or a service). */
    fun createHost(base: Context, onExit: () -> Unit): X11Host {
        val h = X11Host(base, onExit)
        host = h
        Clip.showNotification(base.applicationContext)
        return h
    }

    fun currentHost() = host

    /** Call after the host's view is on screen: starts looking for the X server (and connects if we already know it). */
    fun attached(h: X11Host) {
        h.start()
        binder?.let { h.connect(it) }
    }

    fun releaseHost(h: X11Host) {
        if (host === h) { host = null; Clip.hideNotification(App.instance) }
        h.destroy()
    }

    /** Which presenter should show the desktop right now. */
    private fun wanted(ctx: Context): String? {
        if (!Cfg.guiEnabled || state != State.RUNNING) return null
        return when (show()) {
            Show.FULLSCREEN -> "activity"
            Show.WINDOWED -> "overlay"
            Show.NORMAL -> if (AppConfig.load(ctx).windowMode == WindowMode.FLOATING) "terminal-window" else "terminal-activity"
        }
    }

    /** Main thread. Shows the desktop in the right window, hides it from the others, opens the window if needed. */
    @Synchronized fun refresh() {
        val ctx = app ?: return
        val want = wanted(ctx)
        for ((k, p) in presenters.toMap()) if (k != want && p.hasDesktop()) p.hideDesktop()
        if (want == null) { shownBy = null; return }
        val p = presenters[want]
        if (p != null) {
            if (!p.hasDesktop() && p.showDesktop()) shownBy = want
            return
        }
        // the window does not exist yet: open it (once; the window registers itself a moment later)
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastOpen < 2500) return
        lastOpen = now
        try {
            when (want) {
                "activity" -> ctx.startActivity(Intent(ctx, DesktopActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                "overlay" -> {
                    if (canDrawOverlays(ctx)) FloatingDesktopWindow(ctx).open()
                    else message = "Needs \"Display over other apps\" (Settings > Desktop)"
                }
                "terminal-activity" ->
                    if (canDrawOverlays(ctx)) ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                // "terminal-window": the terminal's floating window registers itself when it is shown
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cannot open the desktop window: $t")
        }
    }

    // ------------------------------------------------------------------ start / stop

    private fun log(line: String) {
        Log.i(TAG, line)
        synchronized(tail) { tail.addLast(line); while (tail.size > 300) tail.removeFirst() }
        DesktopDebug.append(app, line)
    }

    private fun setState(s: State, msg: String = "") {
        state = s
        message = msg
        app?.let { c ->
            when (s) {
                State.STARTING -> CrashLog.markActive(c)
                State.OFF, State.FAILED -> CrashLog.markClean(c)
                else -> {}
            }
        }
        main.post { refresh() }
    }

    private fun start(p: Plan) {
        val ctx = app ?: return
        val gen = ++generation
        val miss = missing(ctx)
        if (miss.isNotEmpty()) {
            setState(State.FAILED, L.f("This build does not include: %s", miss.joinToString()))
            return
        }
        setState(State.STARTING, "Preparing the desktop…")
        Thread({
            try {
                var traced = 0L
                val progress: Progress = { pct, msg ->
                    // switched off (or off and on again) meanwhile: stop unpacking, the newer start does it
                    if (gen != generation) throw CancellationException("desktop start superseded")
                    message = "$msg $pct%"
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (now - traced > 2000) { traced = now; trace(ctx, "$msg $pct%") }
                }
                val root = p.root!!
                // one start at a time: two of them would unpack over each other in the same directories
                synchronized(prepareLock) {
                    unpacking.incrementAndGet()
                    try {
                        // never unpack while Android is installing the keyboard (see KeyboardTab.desktopBusy); the limit
                        // is for an installer that never reports back
                        var waited = 0
                        while ((KeyboardTab.installing || KeyboardTab.talking) && gen == generation && waited < 300) {
                            message = if (KeyboardTab.installing) "Waiting for the keyboard installer…" else "Waiting for the keyboard…"
                            Thread.sleep(1000)
                            waited++
                        }
                        if (gen != generation) return@Thread
                        trace(ctx, "unpacking the desktop pack")
                        DesktopAssets.ensureUnpacked(ctx, progress)
                        updater = DesktopAssets.updater(ctx)
                        downloaded = updater?.current()
                        trace(ctx, "copying binary and wallpapers into the system")
                        DesktopAssets.installIntoRoot(ctx, root, downloaded?.rootfs)
                        updateMarker(root).delete()
                        trace(ctx, "installing Openbox from the APK")
                        DesktopAssets.installDepsIntoRoot(ctx, root, progress) // Openbox from the APK; installDependencies() is the fallback
                        writeConfig(root)
                    } finally {
                        unpacking.decrementAndGet()
                    }
                }
                if (gen != generation) return@Thread

                trace(ctx, "starting the X server")
                registerReceiver(ctx)
                startServer(ctx, gen)
                if (gen != generation) return@Thread

                trace(ctx, "checking dependencies (kpkg if something is missing)")
                installDependencies(ctx, p, gen)
                trace(ctx, "starting sound")
                AudioServer.start(ctx, progress, ::log)
                if (gen != generation) { AudioServer.stop(ctx); return@Thread }
                trace(ctx, "starting the desktop")
                startAgent(ctx, p, gen)
                startShell(ctx, root, gen)
                if (gen != generation) return@Thread
                setState(State.RUNNING)
                trace(ctx, "running")
                checkForUpdate(root)
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
                if (gen == generation) {
                    killAll()
                    if (downloaded != null) {
                        rejectUpdate()
                        main.post { if (gen == generation) start(p) }
                        return@Thread
                    }
                    setState(State.FAILED, t.message ?: t.javaClass.simpleName)
                }
            } finally {
                // a theme chosen while the keyboard was locked reaches it now (does nothing if still preparing)
                KeyboardTab.syncTheme(ctx)
            }
        }, "kyanite-desktop-start").start()
    }

    private val prepareLock = Any()

    /** Synced to disk: after a freeze and reboot the last line says where it was (Settings, diagnostics). */
    private fun trace(ctx: Context, step: String) {
        val mem = android.app.ActivityManager.MemoryInfo()
        (ctx.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mem)
        InstallLog.add(ctx, "gui: $step (free ram ${mem.availMem shr 20} MB, free disk ${ctx.filesDir.usableSpace shr 20} MB)")
    }

    private fun stop() {
        generation++
        killAll()
        binder = null
        app?.let { unregisterReceiver(it) }
        setState(State.OFF)
        main.post {
            for (p in presenters.values.toList()) if (p.hasDesktop()) p.hideDesktop()
            shownBy = null
        }
    }

    private fun restartShell(p: Plan) {
        val ctx = app ?: return
        val gen = generation
        Thread({
            try {
                writeConfig(p.root!!)
                kill(shellProc); shellProc = null
                if (gen == generation) startShell(ctx, p.root, gen)
            } catch (t: Throwable) {
                Log.w(TAG, "restart failed", t)
                if (gen == generation) setState(State.FAILED, t.message ?: t.javaClass.simpleName)
            }
        }, "kyanite-desktop-restart").start()
    }

    // ------------------------------------------------------------------ newer desktop releases

    /** The Store shows "Update desktop" while this file exists. */
    private fun updateMarker(root: File) = File(root, "root/.cache/kyanite-desktop/update-ready")

    private fun checkForUpdate(root: File) {
        val u = updater ?: return
        Thread({
            try {
                val tag = u.fetch() ?: return@Thread
                log("desktop release $tag downloaded")
                val marker = updateMarker(root)
                marker.parentFile?.mkdirs()
                marker.delete() // never write through a link made inside the system
                marker.writeText(tag)
            } catch (t: Throwable) {
                log("desktop update check failed: ${t.message}")
            }
        }, "kyanite-desktop-update").start()
    }

    private fun rejectUpdate() {
        log("desktop ${downloaded?.tag} does not start: back to the one of the app")
        updater?.reject()
        downloaded = null
    }

    /** Shell and agent again, with the release to use now. The X server and its window stay. */
    private fun restartDesktop(p: Plan) {
        val ctx = app ?: return
        val gen = generation
        val old = listOfNotNull(shellProc, agentProc)
        shellProc = null
        agentProc = null
        Thread({
            try {
                for (proc in old) {
                    proc.destroy()
                    try {
                        if (!proc.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) proc.destroyForcibly()
                    } catch (_: NoSuchMethodError) { Thread.sleep(1500) } // before Android 8
                }
                if (gen != generation) return@Thread
                for (n in listOf("ctl.sock", "agent.sock")) File(Paths.runDir(ctx), n).delete()
                val root = p.root!!
                downloaded = updater?.current()
                DesktopAssets.installIntoRoot(ctx, root, downloaded?.rootfs)
                updateMarker(root).delete()
                startAgent(ctx, p, gen)
                if (gen == generation) startShell(ctx, root, gen)
            } catch (t: Throwable) {
                Log.w(TAG, "restart for update failed", t)
                if (gen != generation) return@Thread
                if (downloaded != null) {
                    rejectUpdate()
                    main.post { if (gen == generation) restartDesktop(p) }
                } else {
                    killAll()
                    setState(State.FAILED, t.message ?: t.javaClass.simpleName)
                }
            }
        }, "kyanite-desktop-update-restart").start()
    }

    private fun killAll() {
        kill(shellProc); shellProc = null
        kill(agentProc); agentProc = null
        kill(xProc); xProc = null
        app?.let { AudioServer.stop(it) }
        for (n in listOf("ctl.sock", "agent.sock")) File(Paths.runDir(app ?: return), n).delete()
    }

    private fun kill(p: Process?) {
        if (p == null) return
        p.destroy() // SIGTERM: the shell and the X server shut down cleanly
        Thread {
            try { if (!p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)) p.destroyForcibly() } catch (_: Exception) {}
        }.start()
    }

    /** Reads a child's output into the diagnostics tail (and returns when the process ends). */
    private fun pump(name: String, p: Process, onEnd: (Int) -> Unit = {}) {
        Thread({
            try {
                BufferedReader(InputStreamReader(p.inputStream)).use { r ->
                    while (true) { val l = r.readLine() ?: break; log("[$name] $l") }
                }
            } catch (_: Exception) {}
            val code = try { p.waitFor() } catch (_: Exception) { -1 }
            log("[$name] exited ($code)")
            onEnd(code)
        }, "kyanite-$name-log").start()
    }

    // ------------------------------------------------------------------ X server

    private fun registerReceiver(ctx: Context) {
        unregisterReceiver(ctx)
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val b = findBinder(i) ?: return
                binder = b
                host?.let { if (!it.connected) it.connect(b) }
            }
        }
        ctx.registerReceiver(r, IntentFilter(CmdEntryPoint.ACTION_START))
        receiver = r
    }

    private fun unregisterReceiver(ctx: Context) {
        receiver?.let { try { ctx.unregisterReceiver(it) } catch (_: Exception) {} }
        receiver = null
    }

    /** The server sends its binder as extras[null] -> Bundle -> [null] -> IBinder (see CmdEntryPoint.createIntent). */
    @Suppress("DEPRECATION")
    private fun findBinder(i: Intent): IBinder? {
        val ex = i.extras ?: return null
        for (k in ex.keySet()) {
            val v = ex.get(k)
            if (v is Bundle) for (kk in v.keySet()) { val b = v.get(kk); if (b is IBinder) return b }
        }
        return null
    }

    private fun startServer(ctx: Context, gen: Int) {
        val gui = Paths.guiDir(ctx)
        val tmp = Paths.x11TmpDir(ctx)
        File(tmp, ".X11-unix").mkdirs()
        File(tmp, ".X11-unix/X1").delete()
        File(tmp, ".X1-lock").delete()

        val cmd = listOf(
            Paths.appProcess(), "-Xnoimage-dex2oat", "/",
            "--nice-name=kyanite-x11", "com.termux.x11.CmdEntryPoint", ":1", "-ac"
        )
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.directory(ctx.filesDir)
        val env = pb.environment()
        env["TMPDIR"] = tmp.absolutePath
        env["XKB_CONFIG_ROOT"] = File(gui, "xkb").absolutePath
        env["CLASSPATH"] = ctx.applicationInfo.sourceDir
        env["KYANITE_PKG"] = ctx.packageName
        env["KYANITE_XLORIE"] = File(Paths.nativeLibDir(ctx), DesktopAssets.XLORIE).absolutePath
        val proc = pb.start()
        xProc = proc
        pump("x11", proc) { code ->
            DesktopDebug.nativeLog().lines().filter { it.isNotBlank() }.forEach { log("[x11-native] $it") }
            if (gen == generation && state == State.RUNNING) setState(State.FAILED, L.f("The X server stopped (%s)", code))
        }

        // wait for the socket (the server is ready to accept clients)
        val sock = Paths.x11Socket(ctx)
        val deadline = System.currentTimeMillis() + 20_000
        while (!sock.exists()) {
            if (gen != generation) return
            if (!proc.isAlive) {
                Thread.sleep(1200) // let the log readers finish
                throw IllegalStateException(L.f("The X server stopped at start. Settings > Desktop > Show diagnostics has the details. (%s)", lastLines(1)))
            }
            if (System.currentTimeMillis() > deadline) throw IllegalStateException(L.t("The X server did not start in time"))
            Thread.sleep(100)
        }
    }

    private fun lastLines(n: Int): String = synchronized(tail) { tail.takeLast(n).joinToString(" | ") }

    // ------------------------------------------------------------------ inside the rootfs

    /** First run on Kyanite: Openbox and xterm are installed with kpkg (the desktop binary does it, see src/deps.rs). */
    private fun installDependencies(ctx: Context, p: Plan, gen: Int) {
        val root = p.root!!
        if ((File(root, "usr/bin/openbox").exists() || File(root, "bin/openbox").exists()) && File(root, "usr/bin/urxvt").exists()) return
        message = "Installing Openbox (first run)…"
        val proc = ProotLauncher.startProcess(
            ctx, root, p.binds, p.fwScope,
            listOf("/usr/local/bin/kyanite-desktop", "deps")
        )
        pump("deps", proc)
        val code = proc.waitFor()
        if (gen != generation) return
        if (code != 0 && !(File(root, "usr/bin/openbox").exists() || File(root, "bin/openbox").exists())) {
            throw IllegalStateException(L.f("Could not install Openbox (%s). Is the network allowed?", lastLines(2)))
        }
    }

    private fun startAgent(ctx: Context, p: Plan, gen: Int) {
        val proc = ProotLauncher.startProcess(
            ctx, p.root!!, p.binds, p.fwScope,
            listOf("/usr/local/bin/kyanite-desktop", "agent", "--agent-socket", "/run/kyanite/agent.sock")
        )
        agentProc = proc
        pump("agent", proc)
        val sock = File(Paths.runDir(ctx), "agent.sock")
        val deadline = System.currentTimeMillis() + 15_000
        while (!sock.exists()) {
            if (gen != generation) return
            if (!proc.isAlive) throw IllegalStateException(L.f("The launch agent did not start: %s", lastLines(3)))
            if (System.currentTimeMillis() > deadline) throw IllegalStateException(L.t("The launch agent did not start in time"))
            Thread.sleep(100)
        }
    }

    // ------------------------------------------------------------------ native shell

    private fun startShell(ctx: Context, root: File, gen: Int) {
        val exe = downloaded?.native ?: File(Paths.nativeLibDir(ctx), DesktopAssets.DESKTOP)
        val run = Paths.runDir(ctx)
        val pb = ProcessBuilder(exe.absolutePath, "start").redirectErrorStream(true)
        pb.directory(ctx.filesDir)
        val env = pb.environment()
        env.clear()
        env["PATH"] = "/system/bin"
        env["HOME"] = File(root, "root").absolutePath
        env["TMPDIR"] = Paths.tmpDir(ctx).apply { mkdirs() }.absolutePath
        env["KYANITE_ROOTFS"] = root.absolutePath
        env["KYANITE_X11_SOCKET"] = Paths.x11Socket(ctx).absolutePath
        env["KYANITE_DESKTOP_SOCK"] = File(run, "ctl.sock").absolutePath
        env["KYANITE_AGENT_SOCK"] = File(run, "agent.sock").absolutePath
        env["KYANITE_START_WM"] = "0"
        env["KYANITE_AGENT_WM"] = "1"
        env["KYANITE_WALLPAPER_SYSTEM_DIR"] = File(root, "usr/share/kyanite-desktop/wallpapers").absolutePath
        env["XDG_DATA_DIRS"] = "${root.absolutePath}/usr/local/share:${root.absolutePath}/usr/share"
        env["USER"] = "root"
        val proc = pb.start()
        shellProc = proc
        shellStarted = SystemClock.elapsedRealtime()
        pump("desktop", proc) { code ->
            if (code != 0) DesktopDebug.nativeLog().lines().filter { it.isNotBlank() }.forEach { log("[desktop-native] $it") }
            main.post {
                if (gen != generation || shellProc !== proc) return@post
                val p = plan
                val early = SystemClock.elapsedRealtime() - shellStarted < 20_000
                if (p != null && code == RESTART_FOR_UPDATE) {
                    restartDesktop(p)
                } else if (p != null && code != 0 && early && downloaded != null) {
                    rejectUpdate()
                    restartDesktop(p)
                } else if (state == State.RUNNING) {
                    setState(State.FAILED, L.f("The desktop stopped (%s)", code))
                }
            }
        }
    }

    // ------------------------------------------------------------------ configuration shared with Kyanite

    private const val BEGIN = "# >>> kyanite-android (written by Settings > Desktop; lines after this block win)"
    private const val END = "# <<< kyanite-android"

    /** The managed block of ~/.config/kyanite/desktop.conf and the runtime state (slideshow / mode). */
    private fun writeConfig(root: File) {
        val dir = File(root, "root/.config/kyanite").apply { mkdirs() }
        val minutes = Cfg.guiWallMinutes.coerceAtLeast(1)
        val block = buildString {
            append(BEGIN).append('\n')
            append("theme = ").append(Cfg.guiTheme).append('\n')
            append("scale = ").append(String.format(Locale.ROOT, "%.2f", Cfg.guiScale / 100.0)).append('\n')
            append("top = ").append(Cfg.guiTop).append('\n')
            append("bottom = ").append(Cfg.guiBottom).append('\n')
            append("start_terminal = ").append(Cfg.guiTerminal).append('\n')
            // urxvt (transparency) when installed, xterm otherwise
            val urxvt = File(root, "usr/bin/urxvt").exists()
            if (urxvt) File(root, "root/.urxvt/ext").apply { mkdirs() }.resolve("kyanite-clip").writeText(URXVT_CLIP)
            append(if (urxvt) "terminal = urxvt\n" else "terminal = xterm\n")
            append("terminal_transparency = ").append(if (prefs.getBoolean("gui_real_alpha", false)) "real" else "wallpaper").append('\n')
            append("kpkg_packages = curl openbox rxvt-unicode xcompmgr\n")
            append("wallpaper_auto = ").append(Cfg.guiWallAuto).append('\n')
            append("wallpaper_interval = ").append(minutes).append("m\n")
            append("wallpaper_mode = ").append(Cfg.guiWallMode).append('\n')
            append(END).append('\n')
        }
        val f = File(dir, "desktop.conf")
        val old = if (f.isFile) f.readText() else ""
        f.writeText(block + stripBlock(old))

        // runtime state wins over the file: keep the current wallpaper index, apply the settings' slideshow / mode
        val st = File(dir, "desktop.state")
        val keep = if (st.isFile) st.readLines().filter { it.startsWith("index=") } else emptyList()
        st.writeText(
            (keep + listOf("auto=${Cfg.guiWallAuto}", "interval=${minutes * 60}s", "mode=${Cfg.guiWallMode}")).joinToString("\n") + "\n"
        )
    }

    /** urxvt extension: a mouse selection goes to the clipboard; action "all" copies the whole history. ($ is written as §) */
    private val URXVT_CLIP = """
sub grab { my (§self, §t) = @_; §self->selection(§t, 1); §self->selection_grab(urxvt::CurrentTime, 1) }
sub on_sel_grab { grab(§_[0], §_[0]->selection) }
sub on_action {
    my (§self, §action) = @_;
    return unless §action eq "all";
    my §text = "";
    for my §r (§self->top_row .. §self->nrow - 1) {
        my §line = §self->ROW_t(§r);
        if (§self->ROW_is_longer(§r)) { §text .= §line } else { §line =~ s/\s+§//; §text .= "§line\n" }
    }
    §text =~ s/\s+§//;
    grab(§self, §text);
    1
}
""".replace('§', '$')

    private fun stripBlock(text: String): String {
        val a = text.indexOf(BEGIN)
        if (a < 0) return text
        val b = text.indexOf(END, a)
        if (b < 0) return text.substring(0, a)
        return text.substring(0, a) + text.substring(b + END.length).trimStart('\n')
    }
}
