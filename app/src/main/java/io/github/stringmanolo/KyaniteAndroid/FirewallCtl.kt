package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.util.Log
import io.github.stringmanolo.KyaniteAndroid.net.Cidr
import io.github.stringmanolo.KyaniteAndroid.net.ContentRules
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/**
 * The server behind the `kyanite-firewall` command that is made available inside the environment while the setting is on
 * (the small client binary and this socket are bind-mounted by proot at /usr/local/bin/kyanite-firewall and
 * /run/kyanite-firewall.sock; nothing is written into the system, so with the setting off the command simply is not there).
 * It lets scripts read the log, list / export / import rules, and create or change them.
 *
 * Wire protocol (the client is deliberately dumb, all the logic lives here and updates with the app):
 *   client -> server: one line with the arguments separated by TAB (\\, \t and \n escaped).
 *   server -> client: frames [type 1 byte][length 4 bytes big endian][payload]:
 *       'O' stdout, 'E' stderr, 'X' exit status (decimal text, last frame),
 *       'I' = "send me your stdin now": the client copies its stdin and then closes its side (only `rules import` asks).
 *
 * Security: every process of the environment can reach this socket. That is the point (scripts), and also why changes are
 * off by default ("Allow the command to change rules") and can ask the user to confirm each one.
 */
class FirewallCtl(private val ctx: Context, private val scope: String) {
    val socketPath: String = File(Paths.tmpDir(ctx).apply { mkdirs() }, "fwctl.sock").absolutePath
    @Volatile private var running = false
    private var server: LocalServerSocket? = null
    private var bound: LocalSocket? = null

    fun start() {
        File(socketPath).delete()
        val ls = LocalSocket()
        ls.bind(LocalSocketAddress(socketPath, LocalSocketAddress.Namespace.FILESYSTEM))
        try { Os.chmod(socketPath, 384) } catch (_: Exception) {}
        bound = ls
        server = LocalServerSocket(ls.fileDescriptor)
        running = true
        Thread({ acceptLoop() }, "kyanite-fwctl-accept").apply { isDaemon = true; start() }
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
            Thread({ serve(c) }, "kyanite-fwctl-conn").apply { isDaemon = true; start() }
        }
    }

    // ------------------------------------------------------------------ transport

    private class Io(val inp: InputStream, val out: OutputStream) {
        private fun frame(type: Char, data: ByteArray) {
            val h = ByteArray(5)
            h[0] = type.code.toByte()
            h[1] = (data.size ushr 24).toByte(); h[2] = (data.size ushr 16).toByte()
            h[3] = (data.size ushr 8).toByte(); h[4] = data.size.toByte()
            out.write(h); out.write(data); out.flush()
        }
        fun say(s: String) = frame('O', s.toByteArray(Charsets.UTF_8))
        fun warn(s: String) = frame('E', s.toByteArray(Charsets.UTF_8))
        fun exit(code: Int) = frame('X', code.toString().toByteArray())

        /** Asks the client for its stdin and reads it to the end (at most 8 MiB). */
        fun stdin(): String {
            frame('I', ByteArray(0))
            val buf = ByteArrayOutputStream()
            val b = ByteArray(8192)
            while (true) {
                val n = inp.read(b)
                if (n < 0) break
                buf.write(b, 0, n)
                if (buf.size() > (8 shl 20)) throw IOException("input too large")
            }
            return buf.toString("UTF-8")
        }
    }

    private fun readLine(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (c == '\n'.code) return buf.toString("UTF-8")
            buf.write(c)
            if (buf.size() > (1 shl 20)) throw IOException("request too large")
        }
    }

    private fun unescape(s: String): String {
        if (!s.contains('\\')) return s
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); '\\' -> sb.append('\\'); else -> sb.append(s[i + 1]) }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    private fun serve(c: LocalSocket) {
        try {
            val io = Io(c.inputStream, c.outputStream)
            val line = readLine(io.inp) ?: return
            val args = if (line.isEmpty()) emptyList() else line.split('\t').map { unescape(it) }
            val code = try { run(args, io) } catch (e: Exception) {
                io.warn("error: ${e.message ?: e.javaClass.simpleName}\n"); 1
            }
            io.exit(code)
        } catch (e: Exception) {
            Log.w("FirewallCtl", "connection ended: $e")
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------ commands

    private class Opts(args: List<String>, val flags: Set<String>, val values: Set<String>) {
        val pos = ArrayList<String>()
        val v = HashMap<String, String>()
        val f = HashSet<String>()
        var error: String? = null

        init {
            var i = 0
            while (i < args.size) {
                val a = args[i]
                if (a.startsWith("--")) {
                    val eq = a.indexOf('=')
                    val name = if (eq > 0) a.substring(2, eq) else a.substring(2)
                    if (name in flags) f.add(name)
                    else if (name in values) {
                        if (eq > 0) v[name] = a.substring(eq + 1)
                        else if (i + 1 < args.size) { i++; v[name] = args[i] }
                        else error = "missing value for --$name"
                    } else error = "unknown option --$name"
                } else pos.add(a)
                i++
            }
        }
    }

    private fun label() = SystemStore.info(scope)?.name ?: scope

    private fun run(args: List<String>, io: Io): Int {
        if (!Cfg.fwCli) {
            io.warn("The firewall command is disabled in Kyanite (Settings > Firewall).\n")
            return 3
        }
        val cmd = args.firstOrNull() ?: "help"
        val rest = args.drop(1)
        return when (cmd) {
            "help", "-h", "--help" -> { io.say(HELP); 0 }
            "status" -> status(io)
            "rules" -> rules(rest, io)
            "allow", "deny" -> addRule(cmd == "allow", rest, io)
            "rm" -> byId(rest, io, "remove") { id -> if (FwRules.remove(scope, id)) 0 else notFound(io, id) }
            "enable" -> byId(rest, io, "enable") { id -> setEnabled(id, true, io) }
            "disable" -> byId(rest, io, "disable") { id -> setEnabled(id, false, io) }
            "move" -> move(rest, io)
            "group" -> group(rest, io)
            "log" -> log(rest, io)
            "hosts" -> hosts(rest, io)
            "content" -> content(rest, io)
            "inbound" -> inbound(rest, io)
            else -> { io.warn("unknown command: $cmd\nTry: kyanite-firewall help\n"); 2 }
        }
    }

    /** Checks that changes are allowed and, if the user asked for it, that they confirm this one. */
    private fun mayChange(io: Io, what: String, detail: List<String> = emptyList()): Boolean {
        if (!Cfg.fwCliWrite) {
            io.warn("Changes from the command are disabled. Enable \"Allow the command to change rules\" in Kyanite > Settings > Firewall.\n")
            return false
        }
        if (Cfg.fwCliConfirm) {
            val ok = Firewall.prompter(ctx).confirm(label(), "Allow this change?", listOf(what) + detail)
            if (!ok) { io.warn("Denied by the user.\n"); return false }
        }
        return true
    }

    private fun notFound(io: Io, id: String): Int { io.warn("no rule with id $id\n"); return 1 }

    private fun status(io: Io): Int {
        val sb = StringBuilder()
        sb.append("environment : ").append(label()).append('\n')
        sb.append("firewall    : ").append(if (Cfg.fwEnabled) "on" else "off").append('\n')
        sb.append("no rule     : ").append(Cfg.fwDefault).append('\n')
        sb.append("local       : ").append(if (Cfg.fwLoopback) "allowed without asking" else "asked like the rest").append('\n')
        sb.append("names       : ").append(if (!Cfg.fwDns) "off (Resolve names)" else if (Firewall.dnsPort() > 0) "local DNS on 127.0.0.1:${Firewall.dnsPort()} (UDP and TCP)" else "on, starts with the next session").append('\n')
        sb.append("inspection  : ").append(if (Cfg.fwMitm) "HTTP/HTTPS on ports ${Cfg.fwMitmPorts}, ${FwContentRules.list(scope).size} content rule(s)" else "off").append('\n')
        sb.append("incoming    : ").append(if (Cfg.fwInbound) "${FwListeners.list(scope).count { it.enabled }} port(s) open" else "off").append('\n')
        sb.append("live edit   : ").append(if (Cfg.fwIntercept) "on (${Cfg.fwInterceptSide}${if (Cfg.fwInterceptResp) ", also responses" else ""})" else "off").append('\n')
        sb.append("rules       : ").append(FwRules.count(scope)).append('\n')
        sb.append("log         : ").append(if (Cfg.fwLog) "on" else "off")
            .append(if (Cfg.fwLog && Cfg.fwLogEncrypt) " (encrypted)" else "").append('\n')
        sb.append("changes     : ").append(if (Cfg.fwCliWrite) (if (Cfg.fwCliConfirm) "allowed, each one confirmed" else "allowed") else "read-only").append('\n')
        io.say(sb.toString())
        return 0
    }

    /** Rules about the content of HTTP traffic (regular expressions): list, add, remove, switch, move. */
    private fun content(args: List<String>, io: Io): Int {
        val sub = args.firstOrNull() ?: "list"
        val rest = if (args.isEmpty()) args else args.drop(1)
        val usage = "usage: content [list] | add --regex R [options] | rm ID | enable ID | disable ID | move ID up|down | test --path P [options]\n"
        // (the answer of a Block rule: --status 404 --body "..." --content-type text/html)
        when (sub) {
            "list" -> {
                val sb = StringBuilder()
                for (r in FwContentRules.list(scope)) {
                    val a = when (r.action) { ContentRules.BLOCK -> "BLOCK" + (if (r.status > 0) " ${r.status}" else ""); ContentRules.REPLACE -> "REPLACE"; ContentRules.ADDHEADER -> "HEADER"; else -> "NOTE" }
                    sb.append(String.format("%-6s %-3s %-7s /%s/", r.id, if (r.enabled) "on" else "off", a, r.pattern))
                    if (r.action == ContentRules.REPLACE || r.action == ContentRules.ADDHEADER) sb.append(" -> ").append(r.replacement)
                    if (r.action == ContentRules.BLOCK && r.message.isNotEmpty()) sb.append(" says ").append(r.message.take(40).replace('\n', ' '))
                    sb.append("   [").append(r.summary()).append("]")
                    if (r.title.isNotEmpty()) sb.append("   # ").append(r.title)
                    sb.append('\n')
                }
                io.say(sb.toString())
                return 0
            }
            "add" -> {
                val o = Opts(rest, setOf("case-sensitive", "any-type"), setOf("regex", "action", "replace", "target", "direction", "host", "program", "title", "side", "status", "body", "content-type", "client"))
                if (o.error != null) { io.warn(o.error + "\n"); return 2 }
                val pat = o.v["regex"] ?: run { io.warn("--regex is required\n"); return 2 }
                val action = when (o.v["action"] ?: "note") {
                    "note" -> ContentRules.NOTE; "block" -> ContentRules.BLOCK; "replace" -> ContentRules.REPLACE; "header" -> ContentRules.ADDHEADER
                    else -> { io.warn("--action is note, block, replace or header\n"); return 2 }
                }
                var target = 0
                for (t in (o.v["target"] ?: "body").split(',')) when (t.trim()) {
                    "url" -> target = target or ContentRules.URL
                    "headers" -> target = target or ContentRules.HEADERS
                    "body" -> target = target or ContentRules.BODY
                    "path" -> target = target or ContentRules.PATH
                    else -> { io.warn("--target is a list of url, path, headers, body\n"); return 2 }
                }
                val side = when (o.v["side"] ?: "any") {
                    "any" -> ContentRules.ANY; "in" -> ContentRules.INBOUND; "out" -> ContentRules.OUTBOUND
                    else -> { io.warn("--side is any, in (arriving at an incoming port) or out (sent by programs here)\n"); return 2 }
                }
                val status = if (o.v["status"] == null) 0 else (o.v["status"]!!.toIntOrNull() ?: 0)
                if (o.v["status"] != null && (status < 200 || status > 599)) { io.warn("--status is a number from 200 to 599\n"); return 2 }
                if (action == ContentRules.ADDHEADER && !(o.v["replace"] ?: "").contains(':')) { io.warn("with --action header, --replace is the header to set: \"Name: value\"\n"); return 2 }
                val dir = o.v["direction"] ?: "request"
                if (dir !in listOf("request", "response", "both")) { io.warn("--direction is request, response or both\n"); return 2 }
                val ignoreCase = "case-sensitive" !in o.f
                val err = FwContentRules.check(pat, ignoreCase)
                if (err != null) { io.warn("invalid regular expression: $err\n"); return 2 }
                val client = o.v["client"] ?: ""
                Cidr.check(client)?.let { io.warn("--client: $it\n"); return 2 }
                if (client.isNotEmpty() && side == ContentRules.OUTBOUND) { io.warn("--client is for incoming traffic: use it with --side in (or any)\n"); return 2 }
                val rule = FwContentRule("", o.v["title"] ?: "", true, dir != "response", dir != "request", target, pat, ignoreCase, action,
                    o.v["replace"] ?: "", o.v["host"] ?: "", o.v["program"] ?: "", "any-type" in o.f,
                    side, status, o.v["body"] ?: "", o.v["content-type"] ?: "", client)
                if (!mayChange(io, "add a content rule: /$pat/ (${rule.summary()})", listOf("action: " + (o.v["action"] ?: "note")))) return 4
                // a rule with a title replaces the one with the same title, so a script can run twice
                val same = if (rule.title.isNotEmpty()) FwContentRules.list(scope).firstOrNull { it.title == rule.title } else null
                val saved = if (same != null) { FwContentRules.update(scope, rule.copy(id = same.id)); same } else FwContentRules.add(scope, rule)
                io.say(saved.id + "\n")
                return 0
            }
            "test" -> {
                // tries the saved rules on an invented request, without sending anything: what would happen to it?
                val o = Opts(rest, setOf("out"), setOf("client", "host", "method", "path", "header", "body"))
                if (o.error != null) { io.warn(o.error + "\n"); return 2 }
                val path = o.v["path"] ?: run { io.warn("--path is required, e.g. --path /etc/passwd\n"); return 2 }
                val client = o.v["client"] ?: "203.0.113.7"
                Cidr.check(client)?.let { io.warn("--client: $it\n"); return 2 }
                val lines = FwContentRules.test(scope, "out" !in o.f, client, o.v["host"] ?: "example.com", (o.v["method"] ?: "GET").uppercase(), path, (o.v["header"] ?: "").replace("\\n", "\n"), o.v["body"] ?: "")
                io.say(lines.joinToString("\n") + "\n")
                return if (lines.last().startsWith("=> BLOCKED")) 1 else 0
            }
            "rm", "enable", "disable" -> {
                if (rest.size != 1) { io.warn(usage); return 2 }
                val r = FwContentRules.list(scope).firstOrNull { it.id == rest[0] } ?: return notFound(io, rest[0])
                if (!mayChange(io, "$sub content rule ${r.id}", listOf("/${r.pattern}/"))) return 4
                if (sub == "rm") FwContentRules.remove(scope, r.id) else FwContentRules.update(scope, r.copy(enabled = sub == "enable"))
                return 0
            }
            "move" -> {
                if (rest.size != 2 || rest[1] !in listOf("up", "down")) { io.warn(usage); return 2 }
                val r = FwContentRules.list(scope).firstOrNull { it.id == rest[0] } ?: return notFound(io, rest[0])
                if (!mayChange(io, "move content rule ${r.id} ${rest[1]}", listOf("/${r.pattern}/"))) return 4
                FwContentRules.move(scope, r.id, if (rest[1] == "up") -1 else 1)
                return 0
            }
            else -> { io.warn(usage); return 2 }
        }
    }

    /** Ports that Kyanite opens for the servers of this environment: what arrives is checked by the rules, then goes to the server. */
    private fun inbound(args: List<String>, io: Io): Int {
        val sub = args.firstOrNull() ?: "list"
        val rest = if (args.isEmpty()) args else args.drop(1)
        val usage = "usage: inbound [list] | add --port N --to M [options] | rm ID | enable ID | disable ID\n"
        when (sub) {
            "list" -> {
                val sb = StringBuilder()
                for (l in FwListeners.list(scope)) {
                    sb.append(String.format("%-6s %-3s %s", l.id, if (l.enabled) "on" else "off", l.summary()))
                    if (l.name.isNotEmpty()) sb.append("   # ").append(l.name)
                    sb.append('\n')
                }
                io.say(sb.toString())
                if (!Cfg.fwInbound) io.warn("(incoming ports are off: Kyanite > Settings > Firewall > Incoming traffic)\n")
                return 0
            }
            "add" -> {
                val o = Opts(rest, setOf("trust-forwarded"), setOf("port", "to", "name", "bind", "cert", "key", "allow"))
                if (o.error != null) { io.warn(o.error + "\n"); return 2 }
                val port = o.v["port"]?.toIntOrNull() ?: run { io.warn("--port is required (the public port, 1024-65535)\n"); return 2 }
                val to = o.v["to"]?.toIntOrNull() ?: run { io.warn("--to is required (the port your server listens on, at 127.0.0.1)\n"); return 2 }
                val l = FwListener("", o.v["name"] ?: "", true, o.v["bind"] ?: "0.0.0.0", port, to, o.v["cert"] ?: "", o.v["key"] ?: "", "trust-forwarded" in o.f, o.v["allow"] ?: "")
                // a port with the same name is replaced, so a script can run twice
                val same = if (l.name.isNotEmpty()) FwListeners.list(scope).firstOrNull { it.name == l.name } else null
                val err = FwListeners.check(scope, if (same != null) l.copy(id = same.id) else l)
                if (err != null) { io.warn(L.t(err) + "\n"); return 2 }
                if (l.bind == "0.0.0.0" && l.allow.isEmpty()) io.warn("(note: anybody on the network can connect to this port; restrict it with --allow 192.168.1.0/24)\n")
                if (!mayChange(io, "open the port ${l.port} for a server on 127.0.0.1:${l.backendPort}", listOf(l.summary()) + (if (l.bind == "0.0.0.0") listOf("reachable from the network") else emptyList()))) return 4
                val saved = if (same != null) { FwListeners.update(scope, l.copy(id = same.id)); same } else FwListeners.add(scope, l)
                io.say(saved.id + "\n")
                if (!Cfg.fwInbound) io.warn("(incoming ports are off: turn them on in Kyanite > Settings > Firewall > Incoming traffic)\n")
                return 0
            }
            "rm", "enable", "disable" -> {
                if (rest.size != 1) { io.warn(usage); return 2 }
                val l = FwListeners.list(scope).firstOrNull { it.id == rest[0] } ?: return notFound(io, rest[0])
                if (!mayChange(io, "$sub the incoming port ${l.port}", listOf(l.summary()))) return 4
                if (sub == "rm") FwListeners.remove(scope, l.id) else {
                    val n = l.copy(enabled = sub == "enable")
                    val err = FwListeners.check(scope, n)
                    if (err != null) { io.warn(L.t(err) + "\n"); return 2 }
                    FwListeners.update(scope, n)
                }
                return 0
            }
            else -> { io.warn(usage); return 2 }
        }
    }

    /** The names the local DNS has seen for addresses: "hosts" lists them all, "hosts IP" the names of one address. */
    private fun hosts(args: List<String>, io: Io): Int {
        if (args.size > 1) { io.warn("usage: hosts [IP]\n"); return 2 }
        if (!Cfg.fwDns) io.warn("(\"Resolve names\" is off: no names are learned. Settings > Firewall.)\n")
        if (args.size == 1) {
            val n = FwHosts.names(args[0])
            io.say(n.joinToString("\n") + (if (n.isEmpty()) "" else "\n"))
            return if (n.isEmpty()) 1 else 0
        }
        val sb = StringBuilder()
        for ((ip, names) in FwHosts.dump()) sb.append(String.format("%-40s %s\n", ip, names.joinToString(" ")))
        io.say(sb.toString())
        return 0
    }

    private fun rules(args: List<String>, io: Io): Int {
        val sub = args.firstOrNull()
        return when (sub) {
            null, "list" -> {
                val o = Opts(if (sub == null) args else args.drop(1), setOf("json"), emptySet())
                if (o.error != null) { io.warn(o.error + "\n"); return 2 }
                if ("json" in o.f) { io.say(FwRules.exportJson(scope) + "\n"); return 0 }
                val sb = StringBuilder()
                for (g in FwRules.groups(scope)) {
                    sb.append("== ").append(if (g.name.isEmpty()) "General" else g.name).append(if (g.enabled) "" else "  (disabled)").append('\n')
                    for (r in g.rules) {
                        sb.append(String.format("%-6s %-3s %-5s %s", r.id, if (r.enabled) "on" else "off", if (r.allow) "ALLOW" else "DENY", r.pattern()))
                        if (r.title != r.pattern()) sb.append("   # ").append(r.title)
                        sb.append('\n')
                    }
                }
                io.say(sb.toString())
                0
            }
            "export" -> { io.say(FwRules.exportJson(scope) + "\n"); 0 }
            "import" -> {
                val o = Opts(args.drop(1), setOf("replace"), emptySet())
                if (o.error != null) { io.warn(o.error + "\n"); return 2 }
                val replace = "replace" in o.f
                if (!mayChange(io, if (replace) "Import rules, REPLACING the current ones" else "Import rules (added to the current ones)")) return 4
                val text = io.stdin()
                val added = FwRules.importJson(scope, text, replace)
                io.say("imported $added rule(s)" + (if (FwRules.lastSkipped > 0) ", skipped ${FwRules.lastSkipped} invalid" else "") + "\n")
                0
            }
            else -> { io.warn("usage: rules [list|export|import [--replace]]\n"); 2 }
        }
    }

    private fun addRule(allow: Boolean, args: List<String>, io: Io): Int {
        val o = Opts(args, setOf("top", "all"), setOf("program", "address", "port", "host", "title", "group"))
        if (o.error != null) { io.warn(o.error + "\n"); return 2 }
        if (o.pos.isNotEmpty()) { io.warn("unexpected argument: ${o.pos[0]}\n"); return 2 }
        val exe = o.v["program"] ?: ""
        val ip = o.v["address"] ?: ""
        val ports = o.v["port"] ?: ""
        val host = (o.v["host"] ?: "").trim()
        if (!FwMatch.validIp(ip)) { io.warn("invalid --address (an IP, a CIDR like 10.0.0.0/8, or *)\n"); return 2 }
        if (!FwMatch.validPorts(ports)) { io.warn("invalid --port (e.g. 53, 80,443, 8000-9000, or *)\n"); return 2 }
        if (FwMatch.any(exe) && FwMatch.any(ip) && FwMatch.any(ports) && FwMatch.any(host) && "all" !in o.f) {
            io.warn("this rule would match everything; add --all if that is what you want\n"); return 2
        }
        val rule = FwRule("", o.v["title"] ?: "", true, allow, exe, ip, ports, host).withTitleIfEmpty()
        if (!mayChange(io, (if (allow) "ALLOW " else "DENY ") + rule.pattern(), listOf("title: " + rule.title))) return 4
        val saved = FwRules.upsertByTitle(scope, rule, o.v["group"] ?: "", "top" in o.f)
        io.say(saved.id + "\n")
        return 0
    }

    private fun byId(args: List<String>, io: Io, verb: String, act: (String) -> Int): Int {
        if (args.size != 1) { io.warn("usage: $verb ID\n"); return 2 }
        val found = FwRules.find(scope, args[0]) ?: return notFound(io, args[0])
        if (!mayChange(io, "$verb rule ${args[0]}", listOf(found.second.pattern()))) return 4
        return act(args[0])
    }

    private fun setEnabled(id: String, on: Boolean, io: Io): Int {
        val f = FwRules.find(scope, id) ?: return notFound(io, id)
        FwRules.update(scope, f.second.copy(enabled = on))
        return 0
    }

    private fun move(args: List<String>, io: Io): Int {
        if (args.size != 2) { io.warn("usage: move ID up|down|top|bottom\n"); return 2 }
        val delta = when (args[1]) { "up" -> -1; "down" -> 1; "top" -> Int.MIN_VALUE; "bottom" -> Int.MAX_VALUE
            else -> { io.warn("usage: move ID up|down|top|bottom\n"); return 2 } }
        val f = FwRules.find(scope, args[0]) ?: return notFound(io, args[0])
        if (!mayChange(io, "move rule ${args[0]} ${args[1]}", listOf(f.second.pattern()))) return 4
        FwRules.move(scope, args[0], delta)
        return 0
    }

    private fun group(args: List<String>, io: Io): Int {
        val usage = "usage: group add NAME | rm NAME | rename OLD NEW | on NAME | off NAME\n"
        val sub = args.firstOrNull() ?: run { io.warn(usage); return 2 }
        val a = args.drop(1)
        val ok: Boolean
        when (sub) {
            "add" -> { if (a.size != 1) { io.warn(usage); return 2 }
                if (!mayChange(io, "add group ${a[0]}")) return 4
                ok = FwRules.addGroup(scope, a[0]) }
            "rm" -> { if (a.size != 1) { io.warn(usage); return 2 }
                if (!mayChange(io, "delete group ${a[0]} and ITS RULES")) return 4
                ok = FwRules.removeGroup(scope, a[0]) }
            "rename" -> { if (a.size != 2) { io.warn(usage); return 2 }
                if (!mayChange(io, "rename group ${a[0]} to ${a[1]}")) return 4
                ok = FwRules.renameGroup(scope, a[0], a[1]) }
            "on", "off" -> { if (a.size != 1) { io.warn(usage); return 2 }
                if (!mayChange(io, "turn group ${a[0]} $sub")) return 4
                ok = FwRules.setGroupEnabled(scope, a[0], sub == "on") }
            else -> { io.warn(usage); return 2 }
        }
        if (!ok) { io.warn("not possible (the group does not exist, already exists, or is \"General\")\n"); return 1 }
        return 0
    }

    private fun log(args: List<String>, io: Io): Int {
        if (args.firstOrNull() == "clear") {
            if (!mayChange(io, "clear the connection log")) return 4
            FwLog.clear(scope)
            return 0
        }
        val o = Opts(args, setOf("allow", "deny", "json"), setOf("tail"))
        if (o.error != null) { io.warn(o.error + "\n"); return 2 }
        val n = (o.v["tail"]?.toIntOrNull() ?: 50).coerceIn(1, 100000)
        var list = FwLog.entries(scope, if ("allow" in o.f || "deny" in o.f) 100000 else n)
        if ("allow" in o.f) list = list.filter { it.allow }
        if ("deny" in o.f) list = list.filter { !it.allow }
        list = list.takeLast(n)
        val sb = StringBuilder()
        for (e in list) {
            if ("json" in o.f) {
                sb.append(JSONObject().put("t", e.t).put("op", e.op).put("pid", e.pid).put("exe", e.exe).put("cmd", e.cmd)
                    .put("fam", e.family).put("ip", e.ip).put("port", e.port).put("host", e.host).put("verdict", if (e.allow) "allow" else "deny").put("by", e.by).toString())
            } else sb.append(FwLog.text(e))
            sb.append('\n')
        }
        io.say(sb.toString())
        if (list.isEmpty() && !Cfg.fwLog) io.warn("(the log is off: Settings > Firewall > Save a log of the connections)\n")
        return 0
    }

    companion object {
        const val HELP = """kyanite-firewall: read the connection log and manage the firewall rules of this environment.

  status                          what is on and how many rules there are
  rules [--json]                  list the rules (groups, order, ids)
  rules export                    the rules as JSON on stdout
  rules import [--replace]        read rules as JSON from stdin (add them, or replace all)
  allow|deny [options]            create a rule; prints its id
      --program P    program name or path, * and ? allowed (curl, /usr/bin/*)
      --address A    IP or CIDR (93.184.216.34, 10.0.0.0/8, 2001:db8::/32)
      --host D       domain, * allowed (example.com, *.example.com); needs "Resolve names". A rule with only a domain
                     also blocks the lookup of that name
      --port N       53, 80,443, 8000-9000
      --title T      a rule with this title is replaced instead of duplicated, so scripts can run twice
      --group G      section of the list (created if needed)   --top   first in its section
      --all          allow a rule that matches everything
  rm ID | enable ID | disable ID  change a rule
  move ID up|down|top|bottom      change the order (the first matching rule decides)
  group add|rm|rename|on|off ...  sections of the list
  log [--tail N] [--allow|--deny] [--json]    recent connections and name lookups;  log clear
  hosts [IP]                      names the local DNS has seen for addresses
  content [list]                  rules about what travels inside HTTP/HTTPS (regular expressions), needs "Inspect HTTP and HTTPS"
  content add --regex R [--action note|block|replace|header] [--replace TEXT] [--target url,path,headers,body]
              [--direction request|response|both] [--side any|in|out] [--host D] [--program P] [--title T]
              [--status 404] [--body TEXT] [--content-type T] [--case-sensitive] [--any-type]
      block   answers instead of the server (or of the client) with --status (default 403), --body and --content-type
      header  sets the header given in --replace ("Name: value") when the regex matches
      path    the request path and query, also as the server will read it (after %xx, "..", "//", ";x=1"), so
              /%65tc/passwd does not get round a rule for ^/etc
      --side  in = only what arrives at an incoming port, out = only what programs here send
      --client  only for incoming traffic from these addresses or ranges (203.0.113.0/24, 10.0.0.5; comma separated)
  content rm|enable|disable ID | move ID up|down
  content test --path P [--client IP] [--host H] [--method M] [--header 'A: b\nC: d'] [--body T] [--out]
      tries the saved rules on an invented request and says what would happen (nothing is sent). Exit 1 if it would be blocked.

  inbound [list]                  ports Kyanite opens for the servers of this environment (needs "Incoming traffic")
  inbound add --port N --to M [--name X] [--bind 0.0.0.0] [--allow RANGES] [--cert FILE --key FILE] [--trust-forwarded]
      --allow  who may connect: addresses or ranges, comma separated (192.168.1.0/24,10.0.0.5); anybody else is closed at once
      Kyanite listens on N (1024-65535) and sends what arrives to your server on 127.0.0.1:M. With --cert and --key
      (PEM files inside this environment) TLS ends in Kyanite and your server speaks plain HTTP. The server sees
      the client in X-Forwarded-For. A port with the same --name is replaced.
  inbound rm|enable|disable ID

Example: refuse /etc and /.git on a web server on port 3000, answered as 404:
  kyanite-firewall inbound add --name web --port 8080 --to 3000
  kyanite-firewall content add --regex '^/(etc|\.git)(/|$)' --target path --side in --action block --status 404 \
      --body 'Blocked by Kyanite firewall' --title 'no etc'
  kyanite-firewall content test --path /%65tc/passwd        # => BLOCKED with 404 by "no etc"

Changes need "Allow the command to change rules" in Kyanite > Settings > Firewall, and may ask the user to confirm each one.
Exit status: 0 ok, 1 failed, 2 wrong usage, 3 command disabled, 4 changes not allowed, 5 reserved.
"""
    }
}
