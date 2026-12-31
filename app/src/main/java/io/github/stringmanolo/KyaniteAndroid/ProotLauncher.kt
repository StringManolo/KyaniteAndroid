package io.github.stringmanolo.KyaniteAndroid

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import java.io.File
import java.io.FileInputStream

object ProotLauncher {

    /** The part of the proot command line shared by the terminal session and the desktop's own processes. */
    private class Base(val args: ArrayList<String>, val mitmEnv: List<String>)

    private fun base(ctx: Context, rootDir: File, extraBinds: List<Pair<String, String>>, fw: FwSockets?): Base {
        val lib = Paths.nativeLibDir(ctx)
        val root = rootDir.absolutePath
        File(root, "tmp").mkdirs()

        val args = ArrayList<String>()
        args += listOf(
            "proot", "--kill-on-exit", "--link2symlink", "-0", "-r", root,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",
            "-b", "/proc/self/fd:/dev/fd",
            "-b", "/proc/self/fd/0:/dev/stdin",
            "-b", "/proc/self/fd/1:/dev/stdout",
            "-b", "/proc/self/fd/2:/dev/stderr",
            "-b", "$root/tmp:/dev/shm"
        )
        if (fw?.fw != null) args += "--firewall=${fw.fw}"
        // the "kyanite-firewall" command: the client binary and the app's socket are bind-mounted, nothing is written into the system
        if (fw?.ctl != null) {
            val client = File(lib, "libkyanite-fw.so")
            if (client.exists()) {
                args += listOf("-b", "${fw.ctl}:/run/kyanite-firewall.sock", "-b", "${client.absolutePath}:/usr/local/bin/kyanite-firewall")
            }
        }
        // the "phone" command: only while turned on in Settings, bind-mounted like the one above
        if (Cfg.phoneCmd) {
            val client = File(lib, "libkyanite-phone.so")
            val socket = if (client.exists()) PhoneCtl.socket(ctx) else null
            if (socket != null) args += listOf("-b", "$socket:/run/kyanite-phone.sock", "-b", "${client.absolutePath}:/usr/local/bin/phone")
        }
        // HTTPS inspection: the programs must trust the Kyanite CA, so the certificate bundle they read is replaced (bound, not
        // written) by a copy that includes it. Only for sessions started with inspection on.
        val mitmEnv = ArrayList<String>()
        if (fw?.caBundle != null && fw.caPem != null) {
            args += listOf("-b", "${fw.caBundle}:/etc/ssl/certs/ca-certificates.crt", "-b", "${fw.caPem}:/etc/ssl/certs/kyanite-firewall-ca.pem")
            if (File(root, "etc/ssl/cert.pem").isFile) args += listOf("-b", "${fw.caBundle}:/etc/ssl/cert.pem")
            if (File(root, "etc/pki/tls/certs/ca-bundle.crt").isFile) args += listOf("-b", "${fw.caBundle}:/etc/pki/tls/certs/ca-bundle.crt")
            val bundle = "/etc/ssl/certs/ca-certificates.crt"
            for (v in listOf("SSL_CERT_FILE", "CURL_CA_BUNDLE", "REQUESTS_CA_BUNDLE", "PIP_CERT", "GIT_SSL_CAINFO", "AWS_CA_BUNDLE")) mitmEnv += "$v=$bundle"
            mitmEnv += "NODE_EXTRA_CA_CERTS=/etc/ssl/certs/kyanite-firewall-ca.pem"
        }
        for ((name, f) in fakeProc(ctx)) args += listOf("-b", "${f.absolutePath}:/proc/$name")
        for ((host, guest) in extraBinds) args += listOf("-b", "$host:$guest")
        // desktop: the X socket (DISPLAY=:1) and the control / launch-agent sockets (see DesktopManager)
        for ((host, guest) in DesktopManager.binds(ctx)) {
            File(root, guest.removePrefix("/")).mkdirs()
            args += listOf("-b", "$host:$guest")
        }
        // shared storage is opt-in (Settings > Environment) and needs the Android permission, like termux-setup-storage
        if (Cfg.storageAccess &&
            ctx.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        ) {
            File(root, "sdcard").mkdirs()
            File(root, "root/storage/shared").mkdirs()
            args += listOf("-b", "/storage/emulated/0:/sdcard", "-b", "/storage/emulated/0:/root/storage/shared")
        }
        return Base(args, mitmEnv)
    }

    private fun hostEnv(ctx: Context): ArrayList<String> {
        val lib = Paths.nativeLibDir(ctx)
        val tmp = Paths.tmpDir(ctx).apply { mkdirs() }
        val env = ArrayList<String>()
        env += "PROOT_TMP_DIR=${tmp.absolutePath}"
        env += "PROOT_LOADER=$lib/libproot-loader.so"
        if (File(lib, "libproot-loader32.so").exists()) env += "PROOT_LOADER_32=$lib/libproot-loader32.so"
        env += "LD_LIBRARY_PATH=$lib"
        env += "PATH=/system/bin"
        env += "HOME=${ctx.filesDir.absolutePath}"
        env += "TMPDIR=${tmp.absolutePath}"
        return env
    }

    fun createSession(
        ctx: Context, rootDir: File, client: TerminalSessionClient,
        extraBinds: List<Pair<String, String>> = emptyList(),
        fwScope: String? = null
    ): TerminalSession {
        // Firewall: if it cannot be set up the session does not start (fail closed), it never runs unprotected.
        val fw = if (fwScope != null && (Cfg.fwEnabled || Cfg.fwCli || Cfg.fwInbound)) Firewall.start(ctx, fwScope, rootDir) else null
        val lib = Paths.nativeLibDir(ctx)
        val root = rootDir.absolutePath
        val b = base(ctx, rootDir, extraBinds, fw)
        val args = b.args

        val hasBash = FsUtil.exists(File(root, "usr/bin/bash")) || FsUtil.exists(File(root, "bin/bash"))
        val display = if (DesktopManager.binds(ctx).isNotEmpty()) arrayOf("DISPLAY=:1") else emptyArray()
        val audio = if (display.isNotEmpty() && AudioServer.available(ctx))
            arrayOf("PULSE_SERVER=${AudioServer.CLIENT_SERVER}") else emptyArray()
        args += listOf(
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root", "USER=root", "LOGNAME=root", if (hasBash) "SHELL=/bin/bash" else "SHELL=/bin/sh",
            "TERM=xterm-256color", "COLORTERM=truecolor", "LANG=C.UTF-8",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            *display,
            *audio,
            *b.mitmEnv.toTypedArray(),
            if (hasBash) "/bin/bash" else "/bin/sh", if (hasBash) "--login" else "-l"
        )

        return TerminalSession(
            "$lib/libproot.so", ctx.filesDir.absolutePath,
            args.toTypedArray(), hostEnv(ctx).toTypedArray(), 5000, client
        )
    }

    /**
     * Starts a background program inside the rootfs (no terminal): used by the desktop for the launch agent and for
     * first-run package installation. The firewall applies exactly as for sessions (the same scope, fail closed).
     */
    fun startProcess(
        ctx: Context, rootDir: File, extraBinds: List<Pair<String, String>>, fwScope: String?,
        command: List<String>, env: List<String> = emptyList()
    ): Process {
        // Joins the firewall the session already started (starting another would stop that one). Fail closed.
        val fw = if (fwScope != null && (Cfg.fwEnabled || Cfg.fwCli || Cfg.fwInbound)) {
            Firewall.current() ?: throw IllegalStateException("the firewall is not running")
        } else null
        val lib = Paths.nativeLibDir(ctx)
        val b = base(ctx, rootDir, extraBinds, fw)
        val argv = ArrayList<String>()
        argv += "$lib/libproot.so"
        argv.addAll(b.args.drop(1)) // args[0] is argv[0] ("proot") for TerminalSession; the executable is given separately here
        argv += listOf(
            "-w", "/root",
            "/usr/bin/env", "-i",
            "HOME=/root", "USER=root", "LOGNAME=root", "SHELL=/bin/sh",
            "TERM=xterm-256color", "LANG=C.UTF-8", "DISPLAY=:1",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            *b.mitmEnv.toTypedArray(),
            "PULSE_SERVER=${AudioServer.CLIENT_SERVER}",
            *env.toTypedArray()
        )
        argv.addAll(command)
        val pb = ProcessBuilder(argv).redirectErrorStream(true)
        pb.directory(ctx.filesDir)
        pb.environment().clear()
        for (kv in hostEnv(ctx)) {
            val i = kv.indexOf('=')
            pb.environment()[kv.substring(0, i)] = kv.substring(i + 1)
        }
        return pb.start()
    }

    private fun readable(path: String): Boolean = try {
        FileInputStream(path).use { it.read() }; true
    } catch (e: Exception) { false }

    /** Android 8+ hides several /proc files from apps; bind plausible replacements for the ones we can't read. */
    private fun fakeProc(ctx: Context): Map<String, File> {
        val dir = Paths.fakeProcDir(ctx).apply { mkdirs() }
        val out = LinkedHashMap<String, File>()
        fun add(name: String, content: String) {
            if (readable("/proc/$name")) return
            val f = File(dir, name)
            f.writeText(content)
            out[name] = f
        }
        add("stat", "cpu  1957 0 2877 93280 262 342 254 87 0 0\ncpu0 1957 0 2877 93280 262 342 254 87 0 0\n" +
                "intr 63361 0 0 0\nctxt 38014093\nbtime 1767225600\nprocesses 26442\nprocs_running 1\nprocs_blocked 0\n")
        add("loadavg", "0.54 0.41 0.30 1/1043 12345\n")
        add("uptime", "284684.56 513853.46\n")
        add("version", "Linux version 6.1.0 (proot@android) (gcc 12.2.0) #1 SMP PREEMPT Thu Jan 1 00:00:00 UTC 2026\n")
        return out
    }
}
