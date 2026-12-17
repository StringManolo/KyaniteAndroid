package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.util.Log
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
    val family: Int, val ip: String, val port: Int,
    /** Names the address is known by (from the local DNS), most recent first; empty if unknown. */
    val hosts: List<String> = emptyList()
)

enum class FwVerdict { ALLOW, DENY }

object FwPaths {
    fun safe(scope: String) = scope.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifEmpty { "_" }
    fun scopeDir(scope: String) = File(File(App.instance.filesDir, "fw"), safe(scope))
}

/** What a session needs from the firewall: the sockets of the engine and of the command, and the CA files for inspection. */
class FwSockets(val fw: String?, val ctl: String?, val caBundle: String? = null, val caPem: String? = null)

/** Owns the listeners of the running session: proot's connection questions and (optionally) the command's socket. */
object Firewall {
    /** Something the user should know about the running firewall (an old proot, a busy DNS port...). Shown in Settings > Firewall. */
    @Volatile var notice: String? = null

    /** The sockets of the running session's firewall (the desktop's own proot processes join the same one), or null. */
    @Volatile private var last: FwSockets? = null
    fun current(): FwSockets? = last

    /** Port of the local DNS of the running session, or 0. */
    fun dnsPort(): Int = dns?.port ?: 0

    @Volatile private var engine: FirewallEngine? = null
    @Volatile private var ctl: FirewallCtl? = null
    @Volatile private var dns: FirewallDns? = null
    @Volatile private var mitm: FirewallMitm? = null
    @Volatile private var prompter: FirewallPrompter? = null

    /** The content rules were edited: the running session uses the new ones. */
    fun reloadContentRules() { mitm?.reloadRules() }

    /** What the running session was started with, so the inbound ports can be opened later if they are turned on while it runs. */
    @Volatile private var runApp: Context? = null
    @Volatile private var runScope: String? = null
    @Volatile private var runRoot: java.io.File? = null

    /** The inbound ports were edited (or switched on or off): the running session opens and closes them to match, now. */
    fun reloadListeners() {
        // creating the proxy the first time can take a moment (the certificate authority): not on the screen's thread
        if (mitm == null) Thread({ reloadListenersNow() }, "kyanite-fw-reload").apply { isDaemon = true }.start() else reloadListenersNow()
    }

    @Synchronized private fun reloadListenersNow() {
        var m = mitm
        if (m == null && Cfg.fwInbound) {
            val a = runApp; val s = runScope
            if (a != null && s != null) {
                try {
                    m = FirewallMitm(a, s).also { it.start(runRoot) }
                    mitm = m
                } catch (t: Throwable) {
                    notice = L.f("Inbound ports could not start: %s", t.message ?: t.javaClass.simpleName)
                }
            }
        }
        m?.applyListeners()
    }

    /** The live-editing settings changed. */
    fun reloadIntercept() { mitm?.configureIntercept() }

    /** The live-editing queue of the running session, or null if inspection and inbound ports are both off. */
    fun intercept(): io.github.stringmanolo.KyaniteAndroid.net.Intercept? = mitm?.intercept

    /** One prompter for everything that needs to ask the user, so questions never overlap. */
    @Synchronized fun prompter(ctx: Context): FirewallPrompter =
        prompter ?: FirewallPrompter(ctx.applicationContext).also { prompter = it }

    /** Starts what the settings ask for for [scope] (replacing the previous ones) and returns the unix socket paths. */
    @Synchronized fun start(ctx: Context, scope: String, rootDir: java.io.File? = null): FwSockets {
        stop()
        notice = null
        val app = ctx.applicationContext
        runApp = app; runScope = scope; runRoot = rootDir
        var fw: String? = null
        var cs: String? = null
        var ca: Pair<java.io.File, java.io.File>? = null
        try {
            // inspection of what the programs send out needs the firewall; the ports for servers do not
            val inspect = Cfg.fwEnabled && Cfg.fwMitm
            if (inspect || Cfg.fwInbound) {
                val m = FirewallMitm(app, scope)
                m.start(rootDir)
                mitm = m
                if (inspect && rootDir != null) ca = FwCa.guestFiles(app, rootDir)
            }
            if (Cfg.fwEnabled) {
                if (Cfg.fwDns) {
                    val d = FirewallDns(app, scope)
                    d.start()
                    dns = d
                }
                val e = FirewallEngine(app, scope, dns, mitm)
                e.start()
                engine = e
                fw = e.socketPath
            }
            if (Cfg.fwCli) {
                val c = FirewallCtl(app, scope)
                c.start()
                ctl = c
                cs = c.socketPath
            }
        } catch (t: Throwable) {
            stop()   // do not leave listeners or the prompter's receiver behind
            throw t
        }
        val sockets = FwSockets(fw, cs, ca?.first?.absolutePath, ca?.second?.absolutePath)
        last = sockets
        return sockets
    }

    @Synchronized fun stop() {
        last = null
        engine?.stop(); engine = null
        ctl?.stop(); ctl = null
        dns?.stop(); dns = null
        mitm?.stop(); mitm = null
        runApp = null; runScope = null; runRoot = null
        prompter?.shutdown(); prompter = null
    }
}

/** What to do with one request: allow, deny, or allow but connect somewhere else (the local DNS, later a proxy). */
class FwDecision(val verdict: FwVerdict, val redirectIp: String? = null, val redirectPort: Int = 0)

class FirewallEngine(
    private val ctx: Context, private val scope: String,
    private val dns: FirewallDns? = null, private val mitm: FirewallMitm? = null
) {
    val socketPath: String = File(Paths.tmpDir(ctx).apply { mkdirs() }, "fw.sock").absolutePath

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
            // A proot that understands redirects starts the conversation with "H<tab>2". An older one never says it, and reads
            // any answer other than A as a deny: it must never be sent an R.
            var redirects = false
            while (running) {
                val line = inp.readLine() ?: break
                if (line.startsWith("H\t")) {
                    redirects = (line.substring(2).trim().toIntOrNull() ?: 0) >= 2
                    continue
                }
                val req = parse(line)
                // the answer carries the number of the request it answers (proot checks it)
                val answer = if (req == null) "D\t0\n" else {
                    val d = decide(req.copy(hosts = FwHosts.names(req.ip)), redirects)
                    when {
                        d.verdict == FwVerdict.DENY -> "D\t${req.seq}\n"
                        d.redirectIp != null -> "R\t${req.seq}\t${d.redirectIp}\t${d.redirectPort}\n"
                        else -> "A\t${req.seq}\n"
                    }
                }
                out.write(answer.toByteArray())
                out.flush()
            }
        } catch (e: Exception) {
            if (running) Log.w("Firewall", "connection ended: $e")
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    /**
     * In this order: our own resolver is always reachable; local addresses (if the user allows them); a saved rule; with the
     * local DNS on, name lookups (port 53) go to it without a question per server; the default policy; the user.
     * Whenever a name lookup is allowed and the local DNS is on, it is sent to the local DNS.
     */
    private fun decide(req: FwRequest, redirects: Boolean): FwDecision {
        val toOurDns = dns != null && req.ip == "127.0.0.1" && req.port == dns.port
        if (toOurDns) return FwDecision(FwVerdict.ALLOW)

        val lookup = dns != null && req.port == 53
        var verdict: FwVerdict
        var by: String
        if (Cfg.fwLoopback && isLoopback(req.ip) && !lookup) {
            verdict = FwVerdict.ALLOW; by = "local"
        } else {
            val rule = FwRules.lookup(scope, req)
            if (rule != null) {
                verdict = if (rule.allow) FwVerdict.ALLOW else FwVerdict.DENY; by = "rule"
            } else if (lookup) {
                verdict = FwVerdict.ALLOW; by = "dns"
            } else when (Cfg.fwDefault) {
                "allow" -> { verdict = FwVerdict.ALLOW; by = "default" }
                "deny" -> { verdict = FwVerdict.DENY; by = "default" }
                else -> {
                    val r = askUser(req)
                    verdict = r.first; by = r.second
                }
            }
        }
        // name lookups are not logged here: the local DNS logs each name (a connection line per DNS server would only be noise)
        if (!(lookup && by == "dns")) FwLog.record(scope, req, verdict, by)
        if (verdict == FwVerdict.ALLOW && lookup && dns != null) {
            if (redirects) return FwDecision(verdict, "127.0.0.1", dns.port)
            // the lookup is allowed as it is (so names keep resolving), but it cannot be sent to the local DNS
            Firewall.notice = L.t("This proot is too old to redirect name lookups: update proot-firewall (v0.0.3 or newer). Domains are not shown until then.")
        }
        // HTTP and HTTPS go through the inspection proxy (TCP only: UDP to these ports is QUIC, which cannot be inspected)
        if (verdict == FwVerdict.ALLOW && mitm != null && Cfg.fwMitm && !lookup && !isLoopback(req.ip) && FwMatch.ports(Cfg.fwMitmPorts, req.port)) {
            if (req.op == "connect") {
                if (redirects) return FwDecision(verdict, mitm.aliasFor(req), mitm.port)
                Firewall.notice = L.t("This proot is too old to redirect connections: update proot-firewall. HTTP and HTTPS are not inspected until then.")
            } else if (Cfg.fwMitmBlockQuic && req.port == 443) {
                FwLog.record(scope, req, FwVerdict.DENY, "quic")
                return FwDecision(FwVerdict.DENY)     // the program falls back to TCP, which can be inspected
            }
        }
        return FwDecision(verdict)
    }

    /** One question at a time; the rules are looked at again once it is our turn (an earlier answer may cover this one). */
    private fun askUser(req: FwRequest): Pair<FwVerdict, String> = synchronized(promptLock) {
        val key = req.exe + "|" + req.ip + "|" + req.port
        val now = System.currentTimeMillis()
        val cached = onceCache[key]
        if (cached != null && now - cached.first < 5000) return@synchronized Pair(cached.second, "prompt")
        val rule = FwRules.lookup(scope, req)
        if (rule != null) return@synchronized Pair(if (rule.allow) FwVerdict.ALLOW else FwVerdict.DENY, "rule")

        if (!running) return@synchronized Pair(FwVerdict.DENY, "prompt")
        val label = SystemStore.info(scope)?.name ?: scope
        val a = Firewall.prompter(ctx).ask(label, req)
        val saved = a.rule
        if (saved != null) {
            try { FwRules.add(scope, saved, "Prompts", top = true) } catch (e: Exception) { Log.w("Firewall", "cannot save rule: $e") }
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
