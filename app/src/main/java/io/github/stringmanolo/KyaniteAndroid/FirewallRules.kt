package io.github.stringmanolo.KyaniteAndroid

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.InetAddress

/**
 * One firewall rule. Patterns: exe = program name or path with * and ? ("curl", "/usr/bin/<program>"), ip = address or CIDR
 * ("93.184.216.34", "10.0.0.0/8", "2001:db8::/32"), ports = "53", "80,443", "8000-9000". Empty or "*" = anything.
 */
data class FwRule(
    val id: String, val title: String, val enabled: Boolean, val allow: Boolean,
    val exe: String, val ip: String, val ports: String,
    /** A domain pattern ("example.com", "*.example.com"). Needs the local DNS ("Resolve names") to know which names an address has. */
    val host: String = ""
) {
    fun matches(r: FwRequest) =
        FwMatch.exe(exe, r.exe) && FwMatch.ip(ip, r.ip) && FwMatch.ports(ports, r.port) && FwMatch.host(host, r.hosts)

    /** True for a rule about a domain and nothing else: it can also be applied when the name is looked up. */
    fun domainOnly() = !FwMatch.any(host) && FwMatch.any(exe) && FwMatch.any(ip) && FwMatch.any(ports)

    /** "curl → example.com 10.0.0.0/8 : 53" */
    fun pattern(): String {
        val where = listOf(host, ip).filter { !FwMatch.any(it) }.joinToString(" ").ifEmpty { "*" }
        return (if (FwMatch.any(exe)) "*" else exe) + " → " + where + " : " + (if (FwMatch.any(ports)) "*" else ports)
    }

    fun withTitleIfEmpty() = if (title.isNotBlank()) this else copy(title = pattern())
}

/** A named section of rules. Evaluation order: groups top to bottom, rules top to bottom; the first enabled match decides. */
data class FwGroup(val name: String, val enabled: Boolean, val rules: List<FwRule>)

object FwMatch {
    fun any(p: String) = p.isEmpty() || p == "*"

    fun exe(pattern: String, exe: String): Boolean {
        if (any(pattern)) return true
        val target = if (pattern.contains('/')) exe else exe.substringAfterLast('/')
        return glob(pattern, target)
    }

    /** Shell-like wildcard match: * = any run of characters, ? = one character. */
    fun glob(p: String, s: String): Boolean {
        var pi = 0; var si = 0; var star = -1; var mark = 0
        while (si < s.length) {
            if (pi < p.length && p[pi] == '*') { star = pi++; mark = si }
            else if (pi < p.length && (p[pi] == '?' || p[pi] == s[si])) { pi++; si++ }
            else if (star >= 0) { pi = star + 1; si = ++mark }
            else return false
        }
        while (pi < p.length && p[pi] == '*') pi++
        return pi == p.length
    }

    private val V4 = Regex("^\\d{1,3}(\\.\\d{1,3}){3}$")

    /** Bytes of an IP literal, or null if the text is not one. Never does a DNS lookup. (::ffff:a.b.c.d comes back as 4 bytes.) */
    fun literal(s: String): ByteArray? {
        val t = s.trim()
        val ok = V4.matches(t) || (t.contains(':') && t.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' })
        if (!ok) return null
        return try { InetAddress.getByName(t).address } catch (e: Exception) { null }
    }

    fun ip(pattern: String, ip: String): Boolean {
        if (any(pattern)) return true
        val addr = literal(ip) ?: return false
        val slash = pattern.indexOf('/')
        if (slash < 0) return literal(pattern)?.contentEquals(addr) == true
        val net = literal(pattern.substring(0, slash)) ?: return false
        val bits = pattern.substring(slash + 1).toIntOrNull() ?: return false
        if (net.size != addr.size || bits < 0 || bits > net.size * 8) return false
        for (i in 0 until bits) {
            val m = 0x80 shr (i % 8)
            if ((net[i / 8].toInt() and m) != (addr[i / 8].toInt() and m)) return false
        }
        return true
    }

    fun validIp(pattern: String): Boolean {
        if (any(pattern)) return true
        val slash = pattern.indexOf('/')
        if (slash < 0) return literal(pattern) != null
        val net = literal(pattern.substring(0, slash)) ?: return false
        val bits = pattern.substring(slash + 1).toIntOrNull() ?: return false
        return bits in 0..(net.size * 8)
    }

    /** "53", "80,443", "8000-9000", "*". Returns false for anything else. */
    fun validPorts(spec: String): Boolean {
        if (any(spec)) return true
        return spec.split(',').all { part ->
            val p = part.trim()
            val dash = p.indexOf('-')
            if (dash < 0) p.toIntOrNull()?.let { it in 1..65535 } == true
            else {
                val a = p.substring(0, dash).trim().toIntOrNull()
                val b = p.substring(dash + 1).trim().toIntOrNull()
                a != null && b != null && a in 1..65535 && b in a..65535
            }
        }
    }

    /** Domain patterns are matched, case-insensitively, against every name the address is known by. Unknown names never match. */
    fun host(pattern: String, hosts: List<String>): Boolean {
        if (any(pattern)) return true
        val p = pattern.trim().lowercase()
        return hosts.any { glob(p, it) }
    }

    fun ports(spec: String, port: Int): Boolean {
        if (any(spec)) return true
        for (part in spec.split(',')) {
            val p = part.trim()
            val dash = p.indexOf('-')
            if (dash < 0) { if (p.toIntOrNull() == port) return true }
            else {
                val a = p.substring(0, dash).trim().toIntOrNull() ?: continue
                val b = p.substring(dash + 1).trim().toIntOrNull() ?: continue
                if (port in a..b) return true
            }
        }
        return false
    }
}

/**
 * Saved rules, one set per environment (system id or "livecd"), in the app's private storage.
 * Stored as {"v":2,"groups":[{"name":..,"enabled":..,"rules":[..]}]}; the group named "" is "General" and always comes first.
 * The old format (a flat list ordered by nothing in particular) is converted the first time it is read, most specific first,
 * which is what the old matching did.
 */
object FwRules {
    private class G(var name: String, var enabled: Boolean, val rules: MutableList<FwRule>)

    private val cache = HashMap<String, MutableList<G>>()
    private const val FORMAT = "kyanite-firewall-rules"

    private fun file(scope: String) = File(FwPaths.scopeDir(scope), "rules.json")

    @Synchronized private fun load(scope: String): MutableList<G> = cache.getOrPut(scope) { ensureGeneral(read(scope)) }

    private fun ensureGeneral(l: MutableList<G>): MutableList<G> {
        val i = l.indexOfFirst { it.name == "" }
        if (i < 0) l.add(0, G("", true, ArrayList()))
        else if (i > 0) { val g = l.removeAt(i); l.add(0, g) }
        return l
    }

    private fun newId(l: List<G>): String {
        while (true) {
            val id = kotlin.random.Random.nextInt(0x100000, 0xffffff).toString(16).padStart(6, '0')
            if (l.none { g -> g.rules.any { it.id == id } }) return id
        }
    }

    private fun parseRule(o: JSONObject, id: String): FwRule? {
        val exe = o.optString("exe", ""); val ip = o.optString("ip", ""); val ports = o.optString("ports", "")
        if (!FwMatch.validIp(ip) || !FwMatch.validPorts(ports)) return null
        return FwRule(id, o.optString("title", ""), o.optBoolean("enabled", true), o.optBoolean("allow", false), exe, ip, ports,
            o.optString("host", "").trim()).withTitleIfEmpty()
    }

    private fun read(scope: String): MutableList<G> {
        val out = ArrayList<G>()
        try {
            val f = file(scope)
            if (!f.exists()) return out
            val text = f.readText().trim()
            if (text.startsWith("[")) {
                // v1: [{exe, ip, port, allow}], matched by specificity (deny first on ties)
                val a = JSONArray(text)
                val old = ArrayList<JSONObject>()
                for (i in 0 until a.length()) old.add(a.getJSONObject(i))
                fun weight(o: JSONObject) = (if (o.optString("exe").isNotEmpty()) 1 else 0) + (if (o.optString("ip").isNotEmpty()) 1 else 0) + (if (o.optInt("port") != 0) 1 else 0)
                old.sortWith(compareByDescending<JSONObject> { weight(it) }.thenBy { if (it.optBoolean("allow")) 1 else 0 })
                val g = G("", true, ArrayList())
                out.add(g)
                for (o in old) {
                    val port = o.optInt("port")
                    val r = FwRule(newId(out), "", true, o.optBoolean("allow"), o.optString("exe"), o.optString("ip"), if (port == 0) "" else port.toString())
                    g.rules.add(r.withTitleIfEmpty())
                }
            } else {
                val ga = JSONObject(text).getJSONArray("groups")
                for (i in 0 until ga.length()) {
                    val go = ga.getJSONObject(i)
                    val g = G(go.optString("name", ""), go.optBoolean("enabled", true), ArrayList())
                    val ra = go.optJSONArray("rules") ?: JSONArray()
                    for (j in 0 until ra.length()) {
                        val o = ra.getJSONObject(j)
                        val id = o.optString("id", "").ifEmpty { newId(out + g) }
                        parseRule(o, id)?.let { g.rules.add(it) }
                    }
                    out.add(g)
                }
            }
        } catch (e: Exception) {
            Log.w("FwRules", "rules unreadable for $scope: $e")
        }
        return out
    }

    private fun toJson(l: List<G>): JSONObject {
        val ga = JSONArray()
        for (g in l) {
            val ra = JSONArray()
            for (r in g.rules) {
                ra.put(JSONObject().put("id", r.id).put("title", r.title).put("enabled", r.enabled).put("allow", r.allow)
                    .put("exe", r.exe).put("ip", r.ip).put("ports", r.ports).put("host", r.host))
            }
            ga.put(JSONObject().put("name", g.name).put("enabled", g.enabled).put("rules", ra))
        }
        return JSONObject().put("format", FORMAT).put("v", 2).put("groups", ga)
    }

    private fun save(scope: String, l: List<G>) {
        val f = file(scope)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(toJson(l).toString())
        if (!tmp.renameTo(f)) throw IOException("cannot save the firewall rules")
    }

    private fun snapshot(l: List<G>) = l.map { FwGroup(it.name, it.enabled, it.rules.toList()) }

    // ------------------------------------------------------------------ queries

    @Synchronized fun groups(scope: String): List<FwGroup> = snapshot(load(scope))

    @Synchronized fun count(scope: String): Int = load(scope).sumOf { it.rules.size }

    /** The first enabled rule (in group order, then rule order) that matches. */
    @Synchronized fun lookup(scope: String, req: FwRequest): FwRule? {
        for (g in load(scope)) {
            if (!g.enabled) continue
            for (r in g.rules) if (r.enabled && r.matches(req)) return r
        }
        return null
    }

    /**
     * Should looking up [name] be refused (NXDOMAIN)? Only rules about a domain and nothing else count, in the usual order:
     * the first enabled one that matches decides, so an allow above a deny keeps the name.
     */
    @Synchronized fun dnsBlocked(scope: String, name: String): Boolean {
        val names = listOf(name.lowercase())
        for (g in load(scope)) {
            if (!g.enabled) continue
            for (r in g.rules) if (r.enabled && r.domainOnly() && FwMatch.host(r.host, names)) return !r.allow
        }
        return false
    }

    @Synchronized fun find(scope: String, id: String): Pair<String, FwRule>? {
        for (g in load(scope)) for (r in g.rules) if (r.id == id) return Pair(g.name, r)
        return null
    }

    // ------------------------------------------------------------------ rules

    /** New rule with a fresh id. [top] puts it first in its group. */
    @Synchronized fun add(scope: String, rule: FwRule, group: String = "", top: Boolean = false): FwRule {
        val l = load(scope)
        val g = l.firstOrNull { it.name == group } ?: G(group, true, ArrayList()).also { l.add(it) }
        val r = rule.copy(id = newId(l)).withTitleIfEmpty()
        if (top) g.rules.add(0, r) else g.rules.add(r)
        save(scope, l)
        return r
    }

    /** A rule with a title replaces the rule that already has that title (keeps its place); otherwise it is added. For scripts that run twice. */
    @Synchronized fun upsertByTitle(scope: String, rule: FwRule, group: String = "", top: Boolean = false): FwRule {
        if (rule.title.isNotBlank()) {
            val l = load(scope)
            for (g in l) {
                val i = g.rules.indexOfFirst { it.title == rule.title }
                if (i >= 0) {
                    val r = rule.copy(id = g.rules[i].id)
                    g.rules[i] = r
                    save(scope, l)
                    return r
                }
            }
        }
        return add(scope, rule, group, top)
    }

    @Synchronized fun update(scope: String, rule: FwRule): Boolean {
        val l = load(scope)
        for (g in l) {
            val i = g.rules.indexOfFirst { it.id == rule.id }
            if (i >= 0) { g.rules[i] = rule.withTitleIfEmpty(); save(scope, l); return true }
        }
        return false
    }

    @Synchronized fun remove(scope: String, id: String): Boolean {
        val l = load(scope)
        for (g in l) if (g.rules.removeAll { it.id == id }) { save(scope, l); return true }
        return false
    }

    /** Moves a rule inside its group: delta -1 = up, +1 = down; Int.MIN_VALUE = to the top, Int.MAX_VALUE = to the bottom. */
    @Synchronized fun move(scope: String, id: String, delta: Int): Boolean {
        val l = load(scope)
        for (g in l) {
            val i = g.rules.indexOfFirst { it.id == id }
            if (i < 0) continue
            val j = when (delta) { Int.MIN_VALUE -> 0; Int.MAX_VALUE -> g.rules.size - 1; else -> (i + delta).coerceIn(0, g.rules.size - 1) }
            if (j != i) { val r = g.rules.removeAt(i); g.rules.add(j, r); save(scope, l) }
            return true
        }
        return false
    }

    /** Moves a rule to the end of another group (created if needed). */
    @Synchronized fun moveToGroup(scope: String, id: String, group: String): Boolean {
        val l = load(scope)
        val src = l.firstOrNull { g -> g.rules.any { it.id == id } } ?: return false
        if (src.name == group) return true
        val r = src.rules.first { it.id == id }
        src.rules.remove(r)
        (l.firstOrNull { it.name == group } ?: G(group, true, ArrayList()).also { l.add(it) }).rules.add(r)
        save(scope, l)
        return true
    }

    // ------------------------------------------------------------------ groups

    @Synchronized fun addGroup(scope: String, name: String): Boolean {
        val l = load(scope)
        if (name.isBlank() || l.any { it.name == name }) return false
        l.add(G(name, true, ArrayList()))
        save(scope, l)
        return true
    }

    @Synchronized fun renameGroup(scope: String, old: String, new: String): Boolean {
        val l = load(scope)
        if (old == "" || new.isBlank() || l.any { it.name == new }) return false
        val g = l.firstOrNull { it.name == old } ?: return false
        g.name = new
        save(scope, l)
        return true
    }

    /** Deletes the group and the rules in it. "General" cannot be deleted. */
    @Synchronized fun removeGroup(scope: String, name: String): Boolean {
        if (name == "") return false
        val l = load(scope)
        if (!l.removeAll { it.name == name }) return false
        save(scope, l)
        return true
    }

    @Synchronized fun setGroupEnabled(scope: String, name: String, on: Boolean): Boolean {
        val l = load(scope)
        val g = l.firstOrNull { it.name == name } ?: return false
        g.enabled = on
        save(scope, l)
        return true
    }

    /** Moves a group up (-1) or down (+1); "General" stays first. */
    @Synchronized fun moveGroup(scope: String, name: String, delta: Int): Boolean {
        val l = load(scope)
        val i = l.indexOfFirst { it.name == name }
        if (i <= 0) return false
        val j = (i + delta).coerceIn(1, l.size - 1)
        if (j != i) { val g = l.removeAt(i); l.add(j, g); save(scope, l) }
        return true
    }

    // ------------------------------------------------------------------ import / export

    @Synchronized fun exportJson(scope: String): String = toJson(load(scope)).toString(2)

    /**
     * Reads a file made by [exportJson] (or by the command). [replace] drops the current rules first; otherwise groups and rules
     * are added to the current ones, skipping rules that are already there (same group, action and patterns). Returns the
     * number of rules added; rules with an invalid address or port are skipped and counted in [lastSkipped].
     */
    @Volatile var lastSkipped = 0

    @Synchronized fun importJson(scope: String, text: String, replace: Boolean): Int {
        val root = JSONObject(text.trim())
        val ga = root.getJSONArray("groups")
        val l = if (replace) ensureGeneral(ArrayList()) else load(scope)
        var added = 0
        var skipped = 0
        for (i in 0 until ga.length()) {
            val go = ga.getJSONObject(i)
            val name = go.optString("name", "")
            val g = l.firstOrNull { it.name == name } ?: G(name, go.optBoolean("enabled", true), ArrayList()).also { l.add(it) }
            val ra = go.optJSONArray("rules") ?: JSONArray()
            for (j in 0 until ra.length()) {
                val r = parseRule(ra.getJSONObject(j), "")
                if (r == null) { skipped++; continue }
                if (g.rules.any { it.allow == r.allow && it.exe == r.exe && it.ip == r.ip && it.ports == r.ports && it.host == r.host }) continue
                g.rules.add(r.copy(id = newId(l)))
                added++
            }
        }
        lastSkipped = skipped
        save(scope, l)
        cache[scope] = l
        return added
    }
}
