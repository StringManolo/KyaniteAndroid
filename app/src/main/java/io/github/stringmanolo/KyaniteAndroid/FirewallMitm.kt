package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import io.github.stringmanolo.KyaniteAndroid.net.CertAuthority
import io.github.stringmanolo.KyaniteAndroid.net.ConnInfo
import io.github.stringmanolo.KyaniteAndroid.net.ContentRules
import io.github.stringmanolo.KyaniteAndroid.net.HttpExchange
import io.github.stringmanolo.KyaniteAndroid.net.HttpHooks
import io.github.stringmanolo.KyaniteAndroid.net.InterceptProxy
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
    val host: String, val exe: String, val anyType: Boolean
) {
    fun toEngine(): ContentRules.Rule {
        val r = ContentRules.Rule()
        r.id = id; r.title = title; r.enabled = enabled; r.request = request; r.response = response
        r.target = target; r.pattern = pattern; r.ignoreCase = ignoreCase; r.action = action
        r.replacement = replacement; r.host = host; r.exe = exe; r.anyType = anyType
        return r
    }

    fun summary(): String {
        val dir = (if (request) "req" else "") + (if (request && response) "+" else "") + (if (response) "resp" else "")
        val t = listOfNotNull(
            if (target and ContentRules.URL != 0) "url" else null,
            if (target and ContentRules.HEADERS != 0) "headers" else null,
            if (target and ContentRules.BODY != 0) "body" else null
        ).joinToString("+")
        return "$dir · $t"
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
                        o.optString("host"), o.optString("exe"), o.optBoolean("anyType", false)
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
            .put("action", r.action).put("replacement", r.replacement).put("host", r.host).put("exe", r.exe).put("anyType", r.anyType))
        val f = file(scope)
        f.parentFile?.mkdirs()
        val tmp = File(f.path + ".tmp")
        tmp.writeText(JSONObject().put("v", 1).put("rules", a).toString())
        if (!tmp.renameTo(f)) throw IOException("cannot save the content rules")
        Firewall.reloadContentRules()
    }

    @Synchronized fun list(scope: String): List<FwContentRule> = load(scope).toList()

    /** Returns an error text if the regular expression is not valid. */
    fun check(pattern: String, ignoreCase: Boolean): String? {
        val r = ContentRules.Rule(); r.pattern = pattern; r.ignoreCase = ignoreCase
        return r.compile()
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
 * The inspection of HTTP and HTTPS for one session: the proxy, the table that tells which real destination each local address
 * stands for, the content rules, and the log. The engine sends a program's connection here by answering R with a local address
 * from [aliasFor]; the proxy sees which address the program connected to and so knows where it was really going.
 */
class FirewallMitm(private val ctx: Context, private val scope: String) {
    private class Dest(val key: String, val ip: String, val port: Int, val exe: String, val cmd: String, val pid: Int)

    private val rules = ContentRules()
    private var proxy: InterceptProxy? = null
    var port = 0
        private set

    // alias (127.x.y.z) -> destination, in access order; the oldest go when there are too many
    private val aliases = LinkedHashMap<String, Dest>(256, 0.75f, true)
    private val aliasOf = HashMap<String, String>()
    private var next = 0

    fun start() {
        reloadRules()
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
    }

    fun stop() {
        proxy?.stop()
        proxy = null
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
        override fun wantReadableResponse(x: HttpExchange) = Cfg.fwMitmLogBodies || rules.readsResponses(x)

        override fun wantRequestBody(x: HttpExchange): Int =
            maxOf(rules.wantBody(x, true), if (Cfg.fwMitmLogBodies) HttpHooks.BODY_LOOK else HttpHooks.BODY_NONE)

        override fun wantResponseBody(x: HttpExchange): Int =
            maxOf(rules.wantBody(x, false), if (Cfg.fwMitmLogBodies) HttpHooks.BODY_LOOK else HttpHooks.BODY_NONE)

        override fun onRequest(x: HttpExchange) = rules.apply(x, true)
        override fun onResponse(x: HttpExchange) = rules.apply(x, false)
        override fun onDone(x: HttpExchange, error: String?) = FwLog.recordHttp(scope, x, error)
        override fun onStream(conn: ConnInfo, fromClient: Boolean, data: ByteArray, len: Int) {}

        override fun onConnectionError(conn: ConnInfo, error: String) {
            FwLog.recordNote(scope, conn, error)
            Firewall.notice = error.take(300)
        }
    }
}
