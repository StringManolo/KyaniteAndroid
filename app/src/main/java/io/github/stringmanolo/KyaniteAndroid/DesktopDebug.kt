package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Diagnostics of the desktop, shown in Settings > Desktop > Show diagnostics and kept in files/run/desktop.log
 * (that directory is /run/kyanite inside Kyanite, so `cat /run/kyanite/desktop.log` works there too).
 */
object DesktopDebug {
    /** Appends one line to files/run/desktop.log (kept small). */
    fun append(ctx: Context?, line: String) {
        val c = ctx ?: return
        try {
            val f = File(Paths.runDir(c).apply { mkdirs() }, "desktop.log")
            if (f.length() > 512 * 1024) f.writeText("")
            f.appendText(line + "\n")
        } catch (_: Exception) {}
    }

    /** What the X server needs, as this app sees it right now. */
    fun report(ctx: Context): String {
        val sb = StringBuilder("--- environment ---\n")
        sb.append("android ${Build.VERSION.SDK_INT}, abi ${Build.SUPPORTED_ABIS.joinToString()}, ${Build.MANUFACTURER} ${Build.MODEL}\n")
        val lib = File(Paths.nativeLibDir(ctx))
        for (n in listOf(DesktopAssets.XLORIE, DesktopAssets.DESKTOP)) {
            val f = File(lib, n)
            sb.append("$n: ").append(if (f.exists()) "${f.length()} bytes" else "MISSING").append('\n')
        }
        val gui = Paths.guiDir(ctx)
        sb.append("gui pack: ").append(if (File(gui, ".pack-id").exists()) "unpacked" else "NOT unpacked").append('\n')
        val xkb = File(gui, "xkb")
        sb.append("xkb ${xkb.absolutePath}: ")
        for (p in listOf("rules/evdev", "keycodes/evdev", "types/complete", "symbols/us", "compat/complete")) {
            sb.append(p).append('=').append(if (File(xkb, p).exists()) "ok" else "MISSING").append(' ')
        }
        sb.append("\n  entries: ").append(xkb.list()?.sorted()?.joinToString(" ") ?: "(none)").append('\n')
        val tmp = Paths.x11TmpDir(ctx)
        val sock = Paths.x11Socket(ctx)
        sb.append("TMPDIR ${tmp.absolutePath} dir=${tmp.isDirectory}; socket exists=${sock.exists()}, path length ${sock.absolutePath.length} (limit 107)\n")
        sb.append("app_process: ${Paths.appProcess()} exists=${File(Paths.appProcess()).exists()}, app is ${if (android.os.Build.VERSION.SDK_INT >= 23 && android.os.Process.is64Bit()) "64" else "32"}-bit, libs ${Paths.nativeLibDir(ctx)}, apk ${ctx.applicationInfo.sourceDir}\n")
        sb.append("free space in files/: ${ctx.filesDir.usableSpace / (1024 * 1024)} MB\n")
        return sb.toString()
    }

    /**
     * The native part of the X server writes its messages (and why it aborted) only to the Android log. The app can read
     * its own entries from there; no PC or root needed.
     */
    fun nativeLog(lines: Int = 80, count: Int = 400): String = try {
        val p = ProcessBuilder(
            "/system/bin/logcat", "-d", "-t", count.toString(), "-v", "time",
            "LorieNative:V", "LorieTransport:V", "CmdEntryPoint:V", "tx11-request:V", "X11Host:V", "LorieView:V",
            "AndroidRuntime:V", "DEBUG:V", "libc:V", "System.err:V", "art:W", "*:S"
        ).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(3, TimeUnit.SECONDS)
        if (out.isBlank()) "(the Android log has no entries from the X server)" else out.trim().lines().takeLast(lines).joinToString("\n")
    } catch (e: Exception) {
        "(the Android log cannot be read here: ${e.message})"
    }
}
