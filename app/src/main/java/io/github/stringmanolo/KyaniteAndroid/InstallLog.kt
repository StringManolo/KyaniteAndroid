package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.os.Build
import android.os.SystemClock
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Trace of the keyboard installation, shown in Settings > Environment > Diagnostics. Every line is synced to disk,
 * so the last step survives a freeze followed by a reboot.
 */
object InstallLog {
    private fun file(ctx: Context) = File(Paths.runDir(ctx).apply { mkdirs() }, "install.log")

    @Synchronized fun add(ctx: Context, msg: String) {
        try {
            val f = file(ctx)
            if (f.length() > 64 * 1024) f.writeText(f.readText().takeLast(32 * 1024))
            val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.ROOT).format(Date())
            // "up" restarts from zero after a reboot
            FileOutputStream(f, true).use { o ->
                o.write("$time up=${SystemClock.elapsedRealtime() / 1000}s $msg\n".toByteArray())
                o.fd.sync()
            }
        } catch (_: Exception) { }
    }

    @Synchronized fun report(ctx: Context): String {
        val log = try { file(ctx).readText() } catch (_: Exception) { "(empty)" }
        return "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.DISPLAY}\n$log"
    }
}
