package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import io.github.stringmanolo.KyaniteAndroid.net.CertAuthority
import io.github.stringmanolo.KyaniteAndroid.net.Cidr
import io.github.stringmanolo.KyaniteAndroid.net.ConnInfo
import io.github.stringmanolo.KyaniteAndroid.net.ContentRules
import io.github.stringmanolo.KyaniteAndroid.net.HttpExchange
import io.github.stringmanolo.KyaniteAndroid.net.HttpHooks
import io.github.stringmanolo.KyaniteAndroid.net.Intercept
import io.github.stringmanolo.KyaniteAndroid.net.InterceptProxy
import io.github.stringmanolo.KyaniteAndroid.net.PemKeys
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * The certificate authority that programs inside the environments must trust for their HTTPS to be inspected. Created once
 * and kept: its private key is stored wrapped by a non-exportable Android Keystore key (like the log key), so a copy of the
 * app's files is useless without the app on this phone. Whoever holds this key could impersonate any site to programs that
 * trust it: it never leaves the device and is only trusted by environments while "Inspect HTTP and HTTPS" is on.
 */
object FwCa {
    private const val ALIAS = "kya_mitm_kek_v1"
    private val file get() = File(App.instance.filesDir, "keys/mitm-ca.json")
    @Volatile private var cached: CertAuthority? = null

    @Synchronized fun get(): CertAuthority {
        cached?.let { return it }
        val ca = if (file.exists()) load() else create()
        cached = ca
        return ca
    }

    /** A new CA: programs that trusted the old one will refuse the interception until they get this one. */
    @Synchronized fun reset(): CertAuthority {
        file.delete()
        cached = null
        return get()
    }

    private fun create(): CertAuthority {
        val ca = CertAuthority.generate("Kyanite Firewall CA")
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, kek())
        val j = JSONObject()
            .put("cert", Base64.encodeToString(ca.caCertificateDer(), Base64.NO_WRAP))
            .put("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .put("key", Base64.encodeToString(c.doFinal(ca.caPrivateKeyPkcs8()), Base64.NO_WRAP))
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(j.toString())
        if (!tmp.renameTo(file)) throw IOException("cannot store the CA")
        return ca
    }

    private fun load(): CertAuthority {
        val j = JSONObject(file.readText())
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, kek(), GCMParameterSpec(128, Base64.decode(j.getString("iv"), Base64.NO_WRAP)))
        val key = c.doFinal(Base64.decode(j.getString("key"), Base64.NO_WRAP))
        return CertAuthority.load(Base64.decode(j.getString("cert"), Base64.NO_WRAP), key)
    }

    private fun kek(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setKeySize(256).build()
                )
            }.generateKey()
        }
        return ks.getKey(ALIAS, null) as SecretKey
    }

    /** The CA certificate (public part only) as PEM, for installing it somewhere else. */
    fun pem(): String {
        val b64 = Base64.encodeToString(get().caCertificateDer(), Base64.NO_WRAP)
        return "-----BEGIN CERTIFICATE-----\n" + b64.chunked(64).joinToString("\n") + "\n-----END CERTIFICATE-----\n"
    }

    /** SHA-256 of the certificate, to compare when installing it by hand. */
    fun fingerprint(): String =
        MessageDigest.getInstance("SHA-256").digest(get().caCertificateDer()).joinToString(":") { "%02X".format(it) }

    /**
     * The files the environment gets while inspection is on (bound over the system's, nothing is written into the system):
     * the CA as a PEM of its own, and a copy of the system's certificate bundle with the CA added. Returns null if the CA
     * cannot be made.
     */
    fun guestFiles(ctx: Context, rootDir: File): Pair<File, File>? {
        return try {
            val tmp = Paths.tmpDir(ctx).apply { mkdirs() }
            val pem = File(tmp, "kyanite-firewall-ca.pem")
            pem.writeText(pem())
            val system = listOf("etc/ssl/certs/ca-certificates.crt", "etc/ssl/cert.pem", "etc/pki/tls/certs/ca-bundle.crt")
                .map { File(rootDir, it) }.firstOrNull { it.isFile }
            val bundle = File(tmp, "ca-bundle.crt")
            bundle.writeText((system?.readText() ?: "").trimEnd() + "\n" + pem())
            Pair(bundle, pem)
        } catch (e: Exception) {
            Log.w("FwCa", "cannot prepare the CA files: $e")
            null
        }
    }
}

/** A regular-expression rule about the content of HTTP traffic. See [ContentRules] for what the fields mean. */
data class FwContentRule(
    val id: String, val title: String, val enabled: Boolean, val request: Boolean, val response: Boolean,
    val target: Int, val pattern: String, val ignoreCase: Boolean, val action: Int, val replacement: String,
    val host: String, val exe: String, val anyType: Boolean,
    /** [ContentRules.ANY], [ContentRules.OUTBOUND] or [ContentRules.INBOUND]. */
    val side: Int = ContentRules.ANY,
    /** For Block: the answer's status (0 = 403), text ("" = a note from the firewall) and Content-Type ("" = text/plain). */
    val status: Int = 0, val message: String = "", val contentType: String = "",
    /** Only for incoming traffic from these clients (addresses or ranges, see [Cidr]); "" = any. */
    val client: String = ""
) {
    fun toEngine(): ContentRules.Rule {
        val r = ContentRules.Rule()
        r.id = id; r.title = title; r.enabled = enabled; r.request = request; r.response = response
        r.target = target; r.pattern = pattern; r.ignoreCase = ignoreCase; r.action = action
        r.replacement = replacement; r.host = host; r.exe = exe; r.anyType = anyType
        r.side = side; r.status = status; r.message = message; r.contentType = contentType; r.client = client
        return r
    }

    fun summary(): String {
        val dir = (if (request) "req" else "") + (if (request && response) "+" else "") + (if (response) "resp" else "")
        val t = listOfNotNull(
            if (target and ContentRules.URL != 0) "url" else null,
            if (target and ContentRules.HEADERS != 0) "headers" else null,
            if (target and ContentRules.PATH != 0) "path" else null,
            if (target and ContentRules.BODY != 0) "body" else null
        ).joinToString("+")
        val s = when (side) { ContentRules.INBOUND -> " · in"; ContentRules.OUTBOUND -> " · out"; else -> "" }
        val c = if (client.isNotEmpty()) " · from $client" else ""
        return "$dir · $t$s$c"
    }
}

/** Saved content rules, one ordered list per environment, in the app's private storage. */
object FwContentRules {
    private val cache = HashMap<String, MutableList<FwContentRule>>()
    private fun file(scope: String) = File(FwPaths.scopeDir(scope), "content-rules.json")

    @Synchronized private fun load(scope: String): MutableList<FwContentRule> = cache.getOrPut(scope) { read(scope) }

    private fun read(scope: String): MutableList<FwContentRule> {
        val out = ArrayList<FwContentRule>()
        try {
            val f = file(scope)
            if (f.exists()) {
                val a = JSONObject(f.readText()).getJSONArray("rules")
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    out.add(FwContentRule(
                        o.optString("id"), o.optString("title"), o.optBoolean("enabled", true), o.optBoolean("request", true),
                        o.optBoolean("response", false), o.optInt("target", ContentRules.BODY), o.optString("pattern"),
                        o.optBoolean("ignoreCase", true), o.optInt("action", ContentRules.NOTE), o.optString("replacement"),
                        o.optString("host"), o.optString("exe"), o.optBoolean("anyType", false),
                        o.optInt("side", ContentRules.ANY), o.optInt("status", 0), o.optString("message"), o.optString("contentType"), o.optString("client")
                    ))
                }
            }
        } catch (e: Exception) {
            Log.w("FwContentRules", "unreadable for $scope: $e")
        }
        return out
    }

    private fun save(scope: String, l: List<FwContentRule>) {
        val a = JSONArray()
        for (r in l) a.put(JSONObject().put("id", r.id).put("title", r.title).put("enabled", r.enabled).put("request", r.request)
            .put("response", r.response).put("target", r.target).put("pattern", r.pattern).put("ignoreCase", r.ignoreCase)
            .put("action", r.action).put("replacement", r.replacement).put("host", r.host).put("exe", r.exe).put("anyType", r.anyType)
            .put("side", r.side).put("status", r.status).put("message", r.message).put("contentType", r.contentType).put("client", r.client))
        val f = file(scope)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(JSONObject().put("v", 1).put("rules", a).toString())
        if (!tmp.renameTo(f)) throw IOException("cannot save the content rules")
        Firewall.reloadContentRules()
    }

    @Synchronized fun list(scope: String): List<FwContentRule> = load(scope).toList()

    /** Returns an error text if the regular expression is not valid. */
    fun check(pattern: String, ignoreCase: Boolean, client: String = ""): String? {
        val r = ContentRules.Rule(); r.pattern = pattern; r.ignoreCase = ignoreCase; r.client = client
        return r.compile()
    }

    /** What the saved rules of [scope] would do with a request like this (nothing is sent): the lines of what matched and the verdict. */
    fun test(scope: String, inbound: Boolean, client: String, host: String, method: String, target: String, headers: String, body: String): List<String> {
        val rules = ContentRules()
        rules.set(list(scope).filter { it.enabled }.map { it.toEngine() })
        return rules.test(inbound, client, host, method, target, headers, body)
    }

    @Synchronized fun add(scope: String, rule: FwContentRule): FwContentRule {
        val l = load(scope)
        val r = rule.copy(id = kotlin.random.Random.nextInt(0x100000, 0xffffff).toString(16))
        l.add(r)
        save(scope, l)
        return r
    }

    @Synchronized fun update(scope: String, rule: FwContentRule): Boolean {
        val l = load(scope)
        val i = l.indexOfFirst { it.id == rule.id }
        if (i < 0) return false
        l[i] = rule
        save(scope, l)
        return true
    }

    @Synchronized fun remove(scope: String, id: String): Boolean {
        val l = load(scope)
        if (!l.removeAll { it.id == id }) return false
        save(scope, l)
        return true
    }

    @Synchronized fun move(scope: String, id: String, delta: Int): Boolean {
        val l = load(scope)
        val i = l.indexOfFirst { it.id == id }
        if (i < 0) return false
        val j = (i + delta).coerceIn(0, l.size - 1)
        if (j != i) { val r = l.removeAt(i); l.add(j, r); save(scope, l) }
        return true
    }
}

/**
 * A public port for a server of an environment: Kyanite listens on [port] (reachable from the network when [bind] is 0.0.0.0)
 * and hands what arrives to the server, which listens on [backendPort] of 127.0.0.1. With [certPath] and [keyPath] (files inside
 * the environment, PEM) the TLS is ended here and the server behind speaks plain HTTP.
 */
data class FwListener(
    val id: String, val name: String, val enabled: Boolean, val bind: String, val port: Int, val backendPort: Int,
    val certPath: String, val keyPath: String, val trustForwarded: Boolean,
    /** Who may connect: addresses or ranges (see [Cidr]); "" = anybody. */
    val allow: String = ""
) {
    val tls: Boolean get() = certPath.isNotEmpty()
    fun summary(): String = "$bind:$port → 127.0.0.1:$backendPort" + (if (tls) " · TLS" else "") + (if (allow.isNotEmpty()) " · only $allow" else "")
}

/** Saved inbound ports, one list per environment. */
object FwListeners {
    private val cache = HashMap<String, MutableList<FwListener>>()
    private fun file(scope: String) = File(FwPaths.scopeDir(scope), "listeners.json")

    @Synchronized private fun load(scope: String): MutableList<FwListener> = cache.getOrPut(scope) { read(scope) }

    private fun read(scope: String): MutableList<FwListener> {
        val out = ArrayList<FwListener>()
        try {
            val f = file(scope)
            if (f.exists()) {
                val a = JSONObject(f.readText()).getJSONArray("listeners")
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i)
                    out.add(FwListener(o.optString("id"), o.optString("name"), o.optBoolean("enabled", true), o.optString("bind", "0.0.0.0"),
                        o.optInt("port"), o.optInt("backendPort"), o.optString("certPath"), o.optString("keyPath"), o.optBoolean("trustForwarded", false), o.optString("allow")))
                }
            }
        } catch (e: Exception) {
            Log.w("FwListeners", "unreadable for $scope: $e")
        }
        return out
    }

    private fun save(scope: String, l: List<FwListener>) {
        val a = JSONArray()
        for (r in l) a.put(JSONObject().put("id", r.id).put("name", r.name).put("enabled", r.enabled).put("bind", r.bind).put("port", r.port)
            .put("backendPort", r.backendPort).put("certPath", r.certPath).put("keyPath", r.keyPath).put("trustForwarded", r.trustForwarded).put("allow", r.allow))
        val f = file(scope)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(JSONObject().put("v", 1).put("listeners", a).toString())
        if (!tmp.renameTo(f)) throw IOException("cannot save the inbound ports")
        Firewall.reloadListeners()
    }

    @Synchronized fun list(scope: String): List<FwListener> = load(scope).toList()

    /** Returns what is wrong with [l], or null. */
    fun check(scope: String, l: FwListener): String? {
        if (l.port < 1024 || l.port > 65535) return "The public port must be between 1024 and 65535 (Android does not let apps use lower ones)."
        if (l.backendPort < 1 || l.backendPort > 65535) return "The server port must be between 1 and 65535."
        if (l.backendPort == l.port && (l.bind == "0.0.0.0" || l.bind == "127.0.0.1")) return "The server must listen on a different port than the public one."
        if (!Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(l.bind)) return "The address to listen on must be an IPv4 address (0.0.0.0 = all, 127.0.0.1 = this device only)."
        Cidr.check(l.allow)?.let { return "The allowed clients: $it" }
        if (l.certPath.isEmpty() != l.keyPath.isEmpty()) return "For TLS give both the certificate file and the key file (or neither)."
        if (l.enabled && list(scope).any { it.id != l.id && it.enabled && it.port == l.port }) return "Another inbound port already uses this port."
        return null
    }

    @Synchronized fun add(scope: String, l: FwListener): FwListener {
        val x = load(scope)
        val r = l.copy(id = kotlin.random.Random.nextInt(0x100000, 0xffffff).toString(16))
        x.add(r)
        save(scope, x)
        return r
    }

    @Synchronized fun update(scope: String, l: FwListener): Boolean {
        val x = load(scope)
        val i = x.indexOfFirst { it.id == l.id }
        if (i < 0) return false
        x[i] = l
        save(scope, x)
        return true
    }

    @Synchronized fun remove(scope: String, id: String): Boolean {
        val x = load(scope)
        if (!x.removeAll { it.id == id }) return false
        save(scope, x)
        return true
    }
}

/**
 * Tells the user that a message is waiting to be edited (a notification, and the editor screen when it can be opened) and lets the
 * editor screen know when the queue changes. The queue itself is [Intercept].
 */
object FwInterceptUi : Intercept.Listener {
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile var visible = false
    @Volatile private var ctx: Context? = null
    private const val CHANNEL = "firewall-edit"
    private const val NOTIF_ID = 4243

    fun attach(c: Context) { ctx = c.applicationContext }

    @Suppress("DEPRECATION")
    override fun onHeld(h: Intercept.Held) {
        val c = ctx ?: return
        val i = android.content.Intent(c, FirewallInterceptActivity::class.java)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        try {
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, L.t("Traffic waiting to be edited"), android.app.NotificationManager.IMPORTANCE_HIGH))
            }
            val pi = android.app.PendingIntent.getActivity(c, 0, i, android.app.PendingIntent.FLAG_UPDATE_CURRENT)
            val b: android.app.Notification.Builder =
                if (android.os.Build.VERSION.SDK_INT >= 26) android.app.Notification.Builder(c, CHANNEL) else android.app.Notification.Builder(c)
            b.setSmallIcon(android.R.drawable.ic_dialog_alert)
                .setContentTitle(L.t("Traffic waiting to be edited"))
                .setContentText(if (Cfg.hideNotifContent) L.t("A message is held.") else h.title().take(120))
                .setContentIntent(pi)
                .setOngoing(true)
            if (android.os.Build.VERSION.SDK_INT < 26) b.setPriority(android.app.Notification.PRIORITY_HIGH)
            nm.notify(NOTIF_ID, b.build())
        } catch (e: Exception) { Log.w("FwInterceptUi", "notification failed: $e") }
        // with "draw over other apps" (which the firewall questions already use) the editor may open by itself
        if (!visible) try { c.startActivity(i) } catch (e: Exception) { /* the notification is the way in */ }
        onChange?.invoke()
    }

    override fun onReleased(h: Intercept.Held) {
        val c = ctx
        if (c != null && Firewall.intercept()?.held()?.isEmpty() != false) {
            try { (c.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager).cancel(NOTIF_ID) } catch (_: Exception) {}
        }
        onChange?.invoke()
    }
}

/**
 * The inspection of HTTP and HTTPS for one session: the proxy, the table that tells which real destination each local address
 * stands for, the content rules, and the log. The engine sends a program's connection here by answering R with a local address
 * from [aliasFor]; the proxy sees which address the program connected to and so knows where it was really going.
 */
class FirewallMitm(private val ctx: Context, private val scope: String) {
    private class Dest(val key: String, val ip: String, val port: Int, val exe: String, val cmd: String, val pid: Int)

    private val rules = ContentRules()
    private var proxy: InterceptProxy? = null
    private var rootDir: File? = null
    /** Messages held for the user to edit; see [Cfg.fwIntercept]. */
    val intercept = Intercept()
    var port = 0
        private set

    // alias (127.x.y.z) -> destination, in access order; the oldest go when there are too many
    private val aliases = LinkedHashMap<String, Dest>(256, 0.75f, true)
    private val aliasOf = HashMap<String, String>()
    private var next = 0

    fun start(root: File? = null) {
        rootDir = root
        reloadRules()
        FwInterceptUi.attach(ctx)
        intercept.setListener(FwInterceptUi)
        configureIntercept()
        val opts = InterceptProxy.Options()
        opts.decompress = Cfg.fwMitmDecompress
        opts.maxBody = 8L shl 20
        val p = InterceptProxy(FwCa.get(), InterceptProxy.Resolver { c -> resolve(c) }, Hooks(), opts)
        port = try {
            p.start(Cfg.fwMitmPort)
        } catch (e: IOException) {
            val chosen = p.start(0)
            Firewall.notice = L.f("Inspection port %d was busy: using %d instead.", Cfg.fwMitmPort, chosen)
            chosen
        }
        proxy = p
        applyListeners()
    }

    fun stop() {
        intercept.configure(false, false, Intercept.SIDE_ANY, "", 1000)   // let go of whatever is held
        proxy?.stop()
        proxy = null
    }

    fun configureIntercept() {
        val side = when (Cfg.fwInterceptSide) { "in" -> Intercept.SIDE_IN; "out" -> Intercept.SIDE_OUT; else -> Intercept.SIDE_ANY }
        intercept.configure(Cfg.fwIntercept, Cfg.fwInterceptResp, side, Cfg.fwInterceptHost, Cfg.fwInterceptTimeout * 1000L)
    }

    /** Opens the inbound ports that are saved and on, and closes the rest. A port that cannot be opened is reported in Settings. */
    @Synchronized fun applyListeners() {
        val p = proxy ?: return
        p.closeListeners()
        if (!Cfg.fwInbound) return
        for (l in FwListeners.list(scope)) {
            if (!l.enabled) continue
            try {
                val jl = InterceptProxy.Listener()
                jl.name = l.name.ifEmpty { "port ${l.port}" }
                jl.bind = l.bind; jl.port = l.port; jl.backendHost = "127.0.0.1"; jl.backendPort = l.backendPort
                jl.trustForwarded = l.trustForwarded; jl.allow = l.allow
                if (l.tls) jl.tls = PemKeys.sslContext(readInEnvironment(l.certPath), readInEnvironment(l.keyPath))
                p.listen(jl)
            } catch (e: Exception) {
                Firewall.notice = L.f("Inbound port %d could not start: %s", l.port, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /** A file of the environment (a certificate, a key) by its path inside it; never one outside it. */
    private fun readInEnvironment(path: String): String {
        val root = rootDir ?: throw IOException("the folder of the environment is not known")
        val f = File(root, path.trimStart('/')).canonicalFile
        if (!f.path.startsWith(root.canonicalPath + File.separator)) throw IOException("$path is not inside the environment")
        if (!f.isFile) throw IOException("$path does not exist in the environment")
        return f.readText()
    }

    fun reloadRules() = rules.set(FwContentRules.list(scope).map { it.toEngine() })

    /** A local address that stands for this request's real destination (one per program and destination). */
    @Synchronized fun aliasFor(req: FwRequest): String {
        val key = req.ip + "|" + req.port + "|" + req.exe
        aliasOf[key]?.let { if (aliases.containsKey(it)) return it }
        if (aliases.size >= 8192) {
            val it = aliases.entries.iterator()
            val oldest = it.next()
            it.remove()
            aliasOf.remove(oldest.value.key)
        }
        val idx = next++
        val alias = "127.${64 + idx / 254 / 256}.${idx / 254 % 256}.${idx % 254 + 1}"
        aliases[alias] = Dest(key, req.ip, req.port, req.exe, req.cmd, req.pid)
        aliasOf[key] = alias
        return alias
    }

    private fun resolve(c: Socket): InterceptProxy.Target? {
        val d = synchronized(this) { aliases[c.localAddress.hostAddress] } ?: return null
        val info = ConnInfo()
        info.exe = d.exe; info.cmd = d.cmd; info.pid = d.pid
        return InterceptProxy.Target(d.ip, d.port, FwHosts.names(d.ip).firstOrNull() ?: "", info)
    }

    private inner class Hooks : HttpHooks {
        override fun wantReadableResponse(x: HttpExchange) = Cfg.fwMitmLogBodies || rules.readsResponses(x) || intercept.wants(x, false)

        override fun wantRequestBody(x: HttpExchange): Int =
            maxOf(rules.wantBody(x, true), if (Cfg.fwMitmLogBodies) HttpHooks.BODY_LOOK else HttpHooks.BODY_NONE,
                if (intercept.wants(x, true)) HttpHooks.BODY_EDIT else HttpHooks.BODY_NONE)

        override fun wantResponseBody(x: HttpExchange): Int =
            maxOf(rules.wantBody(x, false), if (Cfg.fwMitmLogBodies) HttpHooks.BODY_LOOK else HttpHooks.BODY_NONE,
                if (intercept.wants(x, false)) HttpHooks.BODY_EDIT else HttpHooks.BODY_NONE)

        // the rules first (they may block or change it); what is left is offered to the user
        override fun onRequest(x: HttpExchange) { rules.apply(x, true); if (intercept.wants(x, true)) intercept.hold(x, true) }
        override fun onResponse(x: HttpExchange) { rules.apply(x, false); if (intercept.wants(x, false)) intercept.hold(x, false) }
        override fun onDone(x: HttpExchange, error: String?) = FwLog.recordHttp(scope, x, error)
        override fun onStream(conn: ConnInfo, fromClient: Boolean, data: ByteArray, len: Int) {}

        override fun onConnectionError(conn: ConnInfo, error: String) {
            FwLog.recordNote(scope, conn, error)
            Firewall.notice = error.take(300)
        }
    }
}

/** Addresses of this device that other devices on the network can use to reach an incoming port. */
object FwNet {
    fun lanAddresses(): List<String> {
        val out = ArrayList<String>()
        try {
            val e = java.net.NetworkInterface.getNetworkInterfaces() ?: return out
            for (ni in e) {
                if (!ni.isUp || ni.isLoopback || ni.isVirtual) continue
                for (a in ni.inetAddresses) if (a is java.net.Inet4Address && !a.isLoopbackAddress && !a.isLinkLocalAddress) out.add(a.hostAddress ?: continue)
            }
        } catch (ex: Exception) {
            Log.w("FwNet", "no network list: $ex")
        }
        return out
    }

    /** Where a client can open [l]: "http(s)://address:port" for each address of this device (only this device when it is not on the network). */
    fun urls(l: FwListener): List<String> {
        val scheme = if (l.tls) "https" else "http"
        val hosts = if (l.bind == "0.0.0.0") listOf("127.0.0.1") + lanAddresses() else listOf("127.0.0.1")
        return hosts.map { "$scheme://$it:${l.port}" }
    }
}
