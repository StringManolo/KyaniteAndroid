package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.net.LocalServerSocket
import java.io.File

/** Runs the bundled Tor (SOCKS on 127.0.0.1:9050). proot: echo start|stop | socat - ABSTRACT-CONNECT:kyanite-tor */
object TorManager {
    private var proc: Process? = null
    private fun prefs(c: Context) = c.getSharedPreferences("tor", Context.MODE_PRIVATE)
    fun enabled(c: Context) = prefs(c).getBoolean("on", false)

    fun set(c: Context, on: Boolean) { prefs(c).edit().putBoolean("on", on).apply(); if (on) start(c) else stop() }

    @Synchronized private fun start(c: Context) {
        if (proc != null) return
        val data = File(c.filesDir, "tor").apply { mkdirs() }
        runCatching {
            proc = ProcessBuilder(c.applicationInfo.nativeLibraryDir + "/libtor.so",
                "--SocksPort", "127.0.0.1:9050", "--DataDirectory", data.path,
                "--Log", "notice file ${data.path}/tor.log",
                "--__OwningControllerProcess", android.os.Process.myPid().toString())
                .redirectErrorStream(true).redirectOutput(File(data, "out.log")).start()
        }
    }

    @Synchronized private fun stop() { proc?.destroy(); proc = null }

    fun init(c: Context) {
        if (enabled(c)) start(c)
        Thread {
            runCatching {
                val server = LocalServerSocket("kyanite-tor")
                while (true) server.accept().use { s ->
                    // proot runs with the app's UID; every other app is refused.
                    if (s.peerCredentials.uid == android.os.Process.myUid()) {
                        s.soTimeout = 2000
                        runCatching {
                            when (s.inputStream.bufferedReader().readLine()) { "start" -> set(c, true); "stop" -> set(c, false) }
                            s.outputStream.write("ok\n".toByteArray())
                        }
                    }
                }
            }
        }.apply { isDaemon = true }.start()
    }
}
