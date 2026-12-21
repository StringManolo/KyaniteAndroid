package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.CountingInputStream
import java.io.BufferedInputStream
import java.io.File

/**
 * Sound for Kyanite Desktop: PulseAudio (Termux's build, linked against Android's libc) running OUTSIDE proot, because
 * only an Android process can open AAudio / OpenSL ES. Programs inside the rootfs are plain clients: they reach it
 * through files/run/pulse.sock, which they see as /run/kyanite/pulse.sock (PULSE_SERVER).
 *
 *   audio/engine.tar.xz  ->  files/audio/   pulseaudio, its modules and libraries (see bash/pack_audio_engine.sh)
 */
object AudioServer {
    private const val ASSET = "audio/engine.tar.xz"
    private const val ID_ASSET = "audio/engine.id"
    private const val BIN = "pulseaudio"
    private const val SOCKET = "pulse.sock"
    const val CLIENT_SERVER = "unix:/run/kyanite/$SOCKET"

    private var proc: Process? = null

    fun available(ctx: Context): Boolean = try { ctx.assets.open(ID_ASSET).close(); true } catch (e: Exception) { false }

    private fun dir(ctx: Context) = File(ctx.filesDir, "audio")

    private fun unpack(ctx: Context, progress: Progress): File {
        val dir = dir(ctx)
        val id = ctx.assets.open(ID_ASSET).use { it.readBytes().toString(Charsets.UTF_8).trim() }
        val marker = File(dir, ".engine-id")
        if (marker.isFile && marker.readText() == id && File(dir, BIN).exists()) return dir
        FsUtil.deleteTree(dir)
        dir.mkdirs()
        ctx.assets.open(ASSET, AssetManager.ACCESS_STREAMING).use { raw ->
            val total = raw.available().toLong().coerceAtLeast(1L)
            val counting = CountingInputStream(raw)
            val tar = XZCompressorInputStream(BufferedInputStream(counting, 1 shl 16))
            RootfsInstaller(ctx).extractTarStream(tar, dir, progress, { counting.bytesRead }, total, false)
        }
        check(File(dir, BIN).setExecutable(true, false)) { "the audio archive is incomplete" }
        marker.writeText(id)
        return dir
    }

    /**
     * Starts the server if it is not running. Never throws: without sound the desktop still works.
     * OpenSL ES first (what Termux enables by default); AAudio (Android 8+) only if it cannot be loaded.
     */
    @Synchronized fun start(ctx: Context, progress: Progress, log: (String) -> Unit) {
        if (!Cfg.guiAudio || !available(ctx) || proc?.isAlive == true) return
        try {
            val dir = unpack(ctx, progress)
            val sinks = if (Build.VERSION.SDK_INT >= 26) listOf("module-sles-sink", "module-aaudio-sink")
                        else listOf("module-sles-sink")
            for (sink in sinks) {
                val p = launch(ctx, dir, sink, log)
                // a sink that cannot be loaded makes the daemon exit at once (".fail" in the script)
                Thread.sleep(700)
                if (p.isAlive) { proc = p; log("[audio] started with $sink"); return }
            }
            log("[audio] could not start")
        } catch (t: Throwable) {
            log("[audio] $t")
        }
    }

    private fun launch(ctx: Context, dir: File, sink: String, log: (String) -> Unit): Process {
        val run = Paths.runDir(ctx).apply { mkdirs() }
        val state = File(dir, "state").apply { mkdirs() }
        val sock = File(run, SOCKET).apply { delete() }
        // auth-anonymous: the socket lives in the app's private directory, no other Android app can reach it
        val script = File(dir, "kyanite.pa")
        script.writeText(
            ".fail\n" +
                "load-module module-native-protocol-unix socket=${sock.absolutePath} auth-anonymous=1\n" +
                "load-module $sink\n" +
                ".nofail\n" +
                "load-module module-suspend-on-idle\n"
        )
        val conf = File(dir, "daemon.conf").apply { writeText("") }
        // shared memory cannot cross into proot (different /dev/shm): audio goes through the socket
        val pb = ProcessBuilder(
            File(dir, BIN).absolutePath, "-n", "-F", script.absolutePath, "-p", dir.absolutePath,
            "--daemonize=no", "--use-pid-file=no", "--exit-idle-time=-1", "--disable-shm=true",
            "--log-target=stderr", "--log-level=info"
        ).redirectErrorStream(true)
        pb.directory(dir)
        val env = pb.environment()
        env["HOME"] = state.absolutePath
        env["TMPDIR"] = Paths.tmpDir(ctx).apply { mkdirs() }.absolutePath
        env["PULSE_RUNTIME_PATH"] = state.absolutePath
        env["PULSE_STATE_PATH"] = state.absolutePath
        env["PULSE_CONFIG"] = conf.absolutePath
        env["LD_LIBRARY_PATH"] = dir.absolutePath
        val p = pb.start()
        Thread({
            try { p.inputStream.bufferedReader().forEachLine { log("[audio] $it") } } catch (_: Exception) {}
        }, "kyanite-audio-log").start()
        return p
    }

    @Synchronized fun stop(ctx: Context) {
        proc?.destroy()
        proc = null
        File(Paths.runDir(ctx), SOCKET).delete()
    }
}
