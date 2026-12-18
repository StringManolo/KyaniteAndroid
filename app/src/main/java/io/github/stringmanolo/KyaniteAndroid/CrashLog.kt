package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Keeps what a crash of the app (or of the native X server code loaded into it) leaves behind, so it can be read
 * afterwards in Settings > Desktop > Show diagnostics, without a PC or root.
 *
 * While the desktop is on there is a marker file (files/run/desktop.active). A clean stop (or a failure the app survived,
 * which is already in desktop.log) removes it. If it is still there when the app starts, the previous process died with
 * the desktop on: the Android log of that crash is saved to files/run/desktop-crash.log and, when it really was a crash,
 * the GUI is switched off so the app does not crash again at once (and the settings can be reached).
 */
object CrashLog {
    private const val MARK = "desktop.active"
    private const val FILE = "desktop-crash.log"
    private val CRASH_SIGNS = listOf(
        "FATAL EXCEPTION", "Fatal signal", "SIGSEGV", "SIGABRT", "SIGBUS", "JNI DETECTED ERROR",
        "NoSuchMethodError", "NoSuchFieldError", "UnsatisfiedLinkError", "AbstractMethodError"
    )

    private fun dir(ctx: Context) = Paths.runDir(ctx).apply { mkdirs() }
    private fun now() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date())

    /** Also records Java crashes of any thread (the Android log keeps them too, but only for a while). */
    fun install(ctx: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try { append(ctx, "[app-crash ${now()}] thread ${t.name}\n" + Log.getStackTraceString(e)) } catch (_: Throwable) {}
            previous?.uncaughtException(t, e)
        }
    }

    fun markActive(ctx: Context) { try { File(dir(ctx), MARK).writeText(now()) } catch (_: Exception) {} }
    fun markClean(ctx: Context) { try { File(dir(ctx), MARK).delete() } catch (_: Exception) {} }

    /** Call once from Application.onCreate. Returns true when the GUI was switched off because the last run crashed. */
    fun recoverPrevious(ctx: Context): Boolean {
        val m = File(dir(ctx), MARK)
        if (!m.exists()) return false
        val since = try { m.readText().trim() } catch (_: Exception) { "?" }
        m.delete()
        val log = compact(DesktopDebug.nativeLog(lines = 500, count = 3000))
        val crashed = CRASH_SIGNS.any { log.contains(it) }
        append(ctx, "=== The app stopped while the desktop was on (desktop started $since; found at ${now()}) ===\n" +
            (if (crashed) "" else "(no crash in the Android log: the system or the user ended the app)\n") + log)
        if (!crashed) return false
        Cfg.guiEnabled = false
        return true
    }

    /** The last crash only, from its start (signal, abort message, first frames) and without the runtime's own frames. */
    fun last(ctx: Context): String = try {
        val f = File(dir(ctx), FILE)
        if (!f.isFile) "" else {
            val t = f.readText()
            val i = maxOf(t.lastIndexOf("=== The app stopped"), t.lastIndexOf("[app-crash"))
            compact(t.substring(maxOf(i, 0))).take(9000)
        }
    } catch (_: Exception) { "" }

    private val NOISE = listOf(
        "libart.so", "/system/framework/", "boot.oat", "boot-framework.oat", "jit-cache",
        "libandroid_runtime.so", "app_process64", "__libc_init"
    )
    private val MEMORY_DUMP = Regex("\\(\\d+\\):\\s+[0-9a-f]{8,}\\s")
    private val TIME_PREFIX = Regex("^\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d\\.\\d+ ")

    /** Drops what never helps (ART / framework frames, memory dumps) and the timestamps; safe to apply twice. */
    fun compact(raw: String): String = raw.lines()
        .filter { l -> NOISE.none { l.contains(it) } && !MEMORY_DUMP.containsMatchIn(l) }
        .joinToString("\n") { TIME_PREFIX.replace(it, "").take(230) }

    private fun append(ctx: Context, text: String) {
        val f = File(dir(ctx), FILE)
        if (f.length() > 200 * 1024) f.writeText("")
        f.appendText(text.trimEnd() + "\n\n")
    }
}
