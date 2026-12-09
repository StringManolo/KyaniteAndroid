package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStreamReader

/**
 * Application side of proot's `--firewall=SOCKET` extension (proot-firewall/src/extension/firewall/firewall.c).
 *
 * proot writes one line per connection attempt ("Q seq op pid exe cmdline family ip port", tab separated) and stays
 * paused until it reads "A" (allow) or "D" (deny). The decision comes from, in this order: local connections (if the
 * user allows them), a saved rule, the default policy, and finally a question to the user ([FirewallPrompter]).
 * It is synchronous on purpose: while a question is open every program is paused. Nothing here ever answers "A" by
 * default: if anything fails, proot itself denies.
 */
data class FwRequest(
    val seq: Long, val op: String, val pid: Int, val exe: String, val cmd: String,
    val family: Int, val ip: String, val port: Int
)

enum class FwVerdict { ALLOW, DENY }

/** exe == "" means any program, ip == "" any address, port == 0 any port. */
data class FwRule(val exe: String, val ip: String, val port: Int, val allow: Boolean) {
    fun matches(r: FwRequest) =
        (exe.isEmpty() || exe == r.exe) && (ip.isEmpty() || ip == r.ip) && (port == 0 || port == r.port)

    /** The more fields a rule pins down, the more specific it is. */
    val weight: Int get() = (if (exe.isNotEmpty()) 1 else 0) + (if (ip.isNotEmpty()) 1 else 0) + (if (port != 0) 1 else 0)

    fun describe(): String =
        (if (allow) L.t("ALLOW") else L.t("DENY")) + "  " +
            (if (exe.isEmpty()) L.t("any program") else exe) + " → " +
            (if (ip.isEmpty()) L.t("any address") else ip) + ":" + (if (port == 0) L.t("any port") else port.toString())
}

object FwPaths {
    fun safe(scope: String) = scope.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "_" }
    fun scopeDir(scope: String) = File(File(App.instance.filesDir, "fw"), safe(scope))
}

/** Saved decisions, one list per environment (system id or "livecd"). Always in the app's private storage. */
object FwRules {
    private val cache = HashMap<String, MutableList<FwRule>>()

    private fun file(scope: String) = File(FwPaths.scopeDir(scope), "rules.json")

    @Synchronized private fun load(scope: String): MutableList<FwRule> = cache.getOrPut(scope) { read(scope) }

    private fun read(scope: String): MutableList<FwRule> {
        val out = ArrayList<FwRule>()
        try {
            val f = file(scope)
            if (f.exists()) {
                val a = JSONArray(f.readText())
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    out.add(FwRule(o.getString("exe"), o.getString("ip"), o.getInt("port"), o.getBoolean("allow")))
                }
            }
        } catch (e: Exception) {
            Log.w("Firewall", "rules unreadable for $scope: $e")
        }
        return out
    }

    private fun save(scope: String, list: List<FwRule>) {
        val a = JSONArray()
        for (r in list) a.put(JSONObject().put("exe", r.exe).put("ip", r.ip).put("port", r.port).put("allow", r.allow))
        val f = file(scope)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(a.toString())
        if (!tmp.renameTo(f)) throw IOException("cannot save the firewall rules")
    }

    @Synchronized fun list(scope: String): List<FwRule> = load(scope).toList()

    @Synchronized fun add(scope: String, r: FwRule) {
        val l = load(scope)
        l.removeAll { it.exe == r.exe && it.ip == r.ip && it.port == r.port }
        l.add(r)
        save(scope, l)
    }

    @Synchronized fun remove(scope: String, r: FwRule) {
        val l = load(scope)
        l.remove(r)
        save(scope, l)
    }

    /** Most specific matching rule; on a tie a deny wins. */
    @Synchronized fun lookup(scope: String, req: FwRequest): FwRule? =
        load(scope).filter { it.matches(req) }
            .sortedWith(compareByDescending<FwRule> { it.weight }.thenByDescending { !it.allow })
            .firstOrNull()
}

object Firewall {
    @Volatile private var engine: FirewallEngine? = null

    /** Starts (replacing any previous one) the listener for [scope] and returns the unix socket path for `--firewall=`. */
    @Synchronized fun start(ctx: Context, scope: String): String {
        engine?.stop()
        val e = FirewallEngine(ctx.applicationContext, scope)
        try {
            e.start()
        } catch (t: Throwable) {
            e.stop()   // do not leave the prompter's receiver registered
            throw t
        }
        engine = e
        return e.socketPath
    }

    @Synchronized fun stop() {
        engine?.stop()
        engine = null
    }
}

class FirewallEngine(private val ctx: Context, private val scope: String) {
    val socketPath: String = File(Paths.tmpDir(ctx).apply { mkdirs() }, "fw.sock").absolutePath

    private val prompter = FirewallPrompter(ctx)
    private val promptLock = Any()
    // a one-off answer is remembered for a few seconds, so a program that retries (DNS sends the same query twice) is not asked again
    private val onceCache = HashMap<String, Pair<Long, FwVerdict>>()
    @Volatile private var running = false
    private var server: LocalServerSocket? = null
    private var bound: LocalSocket? = null

    fun start() {
        val f = File(socketPath)
        f.delete()
        val ls = LocalSocket()
        ls.bind(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
        try { Os.chmod(socketPath, 384) } catch (_: Exception) {}   // 0600
        bound = ls
        server = LocalServerSocket(ls.fileDescriptor)
        running = true
        Thread({ acceptLoop() }, "kyanite-fw-accept").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        prompter.shutdown()
        try { server?.close() } catch (_: Exception) {}
        try { bound?.close() } catch (_: Exception) {}
        server = null
        bound = null
        File(socketPath).delete()
    }

    private fun acceptLoop() {
        while (running) {
            val c = (try { server?.accept() } catch (e: IOException) { null }) ?: break
            if (!peerOk(c)) {
                Log.w("Firewall", "connection from an unexpected process refused")
                try { c.close() } catch (_: Exception) {}
                continue
            }
            Thread({ serve(c) }, "kyanite-fw-conn").apply { isDaemon = true; start() }
        }
    }

    /**
     * Only the proot process may talk to us: the programs running inside proot share this app's uid and could otherwise
     * connect to the socket and flood the user with questions. If the peer cannot be identified at all we let it
     * through (the socket is mode 0600 inside the app's private directory anyway).
     */
    private fun peerOk(c: LocalSocket): Boolean {
        val cred = try { c.peerCredentials } catch (e: Exception) { return true }
        if (cred.uid != android.os.Process.myUid()) return false
        val exe = try { Os.readlink("/proc/${cred.pid}/exe") } catch (e: Exception) { return true }
        return exe.endsWith("libproot.so")
    }

    private fun serve(c: LocalSocket) {
        try {
            val inp = BufferedReader(InputStreamReader(c.inputStream, Charsets.UTF_8))
            val out = c.outputStream
            while (running) {
                val line = inp.readLine() ?: break
                val req = parse(line)
                val verdict = if (req == null) FwVerdict.DENY else decide(req)
                out.write((if (verdict == FwVerdict.ALLOW) "A\n" else "D\n").toByteArray())
                out.flush()
            }
        } catch (e: Exception) {
            if (running) Log.w("Firewall", "connection ended: $e")
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    private fun decide(req: FwRequest): FwVerdict {
        var verdict: FwVerdict
        var by: String
        if (Cfg.fwLoopback && isLoopback(req.ip)) {
            verdict = FwVerdict.ALLOW; by = "local"
        } else {
            val rule = FwRules.lookup(scope, req)
            if (rule != null) {
                verdict = if (rule.allow) FwVerdict.ALLOW else FwVerdict.DENY; by = "rule"
            } else when (Cfg.fwDefault) {
                "allow" -> { verdict = FwVerdict.ALLOW; by = "default" }
                "deny" -> { verdict = FwVerdict.DENY; by = "default" }
                else -> {
                    val r = askUser(req)
                    verdict = r.first; by = r.second
                }
            }
        }
        FwLog.record(scope, req, verdict, by)
        return verdict
    }

    /** One question at a time; the rules are looked at again once it is our turn (an earlier answer may cover this one). */
    private fun askUser(req: FwRequest): Pair<FwVerdict, String> = synchronized(promptLock) {
        val key = req.exe + "|" + req.ip + "|" + req.port
        val now = System.currentTimeMillis()
        val cached = onceCache[key]
        if (cached != null && now - cached.first < 5000) return@synchronized Pair(cached.second, "prompt")
        val rule = FwRules.lookup(scope, req)
        if (rule != null) return@synchronized Pair(if (rule.allow) FwVerdict.ALLOW else FwVerdict.DENY, "rule")

        val label = SystemStore.info(scope)?.name ?: scope
        val a = prompter.ask(label, req)
        if (a.rule != null) {
            try { FwRules.add(scope, a.rule) } catch (e: Exception) { Log.w("Firewall", "cannot save rule: $e") }
        } else {
            onceCache[key] = Pair(System.currentTimeMillis(), a.verdict)
        }
        Pair(a.verdict, "prompt")
    }

    companion object {
        fun isLoopback(ip: String) =
            ip.startsWith("127.") || ip == "0.0.0.0" || ip == "::1" || ip == "::" || ip.startsWith("::ffff:127.")

        fun parse(line: String): FwRequest? {
            val f = line.split('\t')
            if (f.size != 9 || f[0] != "Q") return null
            val seq = f[1].toLongOrNull() ?: return null
            val pid = f[3].toIntOrNull() ?: return null
            val fam = f[6].toIntOrNull() ?: return null
            val port = f[8].toIntOrNull() ?: return null
            return FwRequest(seq, f[2], pid, unescape(f[4]), unescape(f[5]), fam, f[7], port)
        }

        /** Undoes proot's escaping: \xHH for tab, newline, backslash and control characters. */
        fun unescape(s: String): String {
            if (!s.contains('\\')) return s
            val out = ByteArrayOutputStream()
            val b = s.toByteArray(Charsets.UTF_8)
            var i = 0
            while (i < b.size) {
                if (b[i] == '\\'.code.toByte() && i + 3 < b.size && b[i + 1] == 'x'.code.toByte()) {
                    val v = String(b, i + 2, 2, Charsets.US_ASCII).toIntOrNull(16)
                    if (v != null) { out.write(v); i += 4; continue }
                }
                out.write(b[i].toInt()); i++
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
