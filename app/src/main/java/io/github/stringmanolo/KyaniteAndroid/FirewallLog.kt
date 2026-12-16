package io.github.stringmanolo.KyaniteAndroid

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.KeyStore
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * The random key that encrypts the firewall logs. It is generated here, never shown to the user, and stored wrapped by a
 * non-exportable Android Keystore key: nothing to remember, and a copy of the log files alone is useless. (The flip side:
 * if the app's data is lost the encrypted logs cannot be read any more; untick "Encrypt the logs" to get readable files.)
 */
object FwLogVault {
    private const val ALIAS = "kya_log_kek_v1"
    private val file get() = File(App.instance.filesDir, "keys/log.json")
    @Volatile private var cached: ByteArray? = null

    @Synchronized fun key(): ByteArray {
        cached?.let { return it }
        val k = if (file.exists()) unwrap() else create()
        cached = k
        return k
    }

    private fun create(): ByteArray {
        val k = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, kek())
        val j = JSONObject()
            .put("iv", Base64.encodeToString(c.iv, Base64.NO_WRAP))
            .put("ct", Base64.encodeToString(c.doFinal(k), Base64.NO_WRAP))
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(j.toString())
        if (!tmp.renameTo(file)) throw IOException("cannot store the log key")
        return k
    }

    private fun unwrap(): ByteArray {
        val j = JSONObject(file.readText())
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, kek(), GCMParameterSpec(128, Base64.decode(j.getString("iv"), Base64.NO_WRAP)))
        return c.doFinal(Base64.decode(j.getString("ct"), Base64.NO_WRAP))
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
}

/**
 * Connection log, one folder per environment: <base>/<system id>/connections.log (+ connections.1.log, the previous one).
 * <base> is the app's private storage unless the user picked another folder (e.g. Downloads).
 *
 * Plain format: one JSON object per line.
 * Encrypted format: the 7 bytes "KYLOG1\n", then records [u32 length][12-byte IV][AES-256-GCM ciphertext+tag], every record
 * sealed on its own so a line can be appended without rewriting the file. The format is detected from the file itself,
 * so switching the setting converts the existing files right away ([convertAll]) and a half-converted folder still reads.
 */
/** [op] is connect / sendto / sendmsg / sendmmsg, or "dns" for a name lookup (then [host] is the name and [ip] the answers). */
data class FwEntry(
    val t: Long, val op: String, val pid: Int, val exe: String, val cmd: String,
    val family: Int, val ip: String, val port: Int, val allow: Boolean, val by: String,
    val host: String = "",
    /** For op == "http": the request and the answer; [raw] is the whole JSON line (headers, notes, bodies if they were kept). */
    val method: String = "", val url: String = "", val status: Int = 0, val raw: String = ""
)

object FwLog {
    private val MAGIC = "KYLOG1\n".toByteArray(Charsets.US_ASCII)
    private const val MAX_BYTES = 8L shl 20
    private val lock = Any()
    @Volatile var lastError: String? = null

    fun baseDir(): File =
        Cfg.fwLogDir.takeIf { it.isNotBlank() }?.let { File(it) } ?: File(App.instance.filesDir, "fw-logs")

    private fun dir(scope: String) = File(baseDir(), FwPaths.safe(scope))
    private fun current(scope: String) = File(dir(scope), "connections.log")

    fun record(scope: String, req: FwRequest, verdict: FwVerdict, by: String) {
        if (!Cfg.fwLog) return
        val line = JSONObject()
            .put("t", System.currentTimeMillis())
            .put("op", req.op).put("pid", req.pid).put("exe", req.exe).put("cmd", req.cmd)
            .put("fam", req.family).put("ip", req.ip).put("port", req.port).put("host", req.hosts.firstOrNull() ?: "")
            .put("verdict", if (verdict == FwVerdict.ALLOW) "allow" else "deny").put("by", by)
            .toString()
        write(scope, line)
    }

    /** One name lookup passing through the local DNS. [blocked] = refused by a domain rule. */
    fun recordDns(scope: String, name: String, type: Int, rcode: Int, ips: List<String>, blocked: Boolean) {
        if (!Cfg.fwLog || !Cfg.fwDnsLog) return
        val line = JSONObject()
            .put("t", System.currentTimeMillis()).put("op", "dns").put("pid", 0).put("exe", "").put("cmd", "type $type")
            .put("fam", 0).put("ip", ips.take(4).joinToString(",")).put("port", 53).put("host", name)
            .put("verdict", if (blocked) "deny" else "allow").put("by", if (blocked) "rule" else if (rcode == 0) "dns" else "dns rcode $rcode")
            .toString()
        write(scope, line)
    }

    private const val BODY_KEEP = 64 * 1024

    /** A body for the log: text if it is text, else base64 ("b64:..."); only the first 64 KiB. */
    private fun bodyField(b: ByteArray, partial: Boolean): String {
        val n = minOf(b.size, BODY_KEEP)
        val head = b.copyOf(n)
        val text = try {
            val dec = Charsets.UTF_8.newDecoder()
            dec.decode(java.nio.ByteBuffer.wrap(head)).toString()
        } catch (e: Exception) { null }
        val tail = if (b.size > n || partial) "\n[... cut]" else ""
        return if (text != null && text.none { it < ' ' && it != '\n' && it != '\r' && it != '\t' }) text + tail
        else "b64:" + android.util.Base64.encodeToString(head, android.util.Base64.NO_WRAP) + (if (tail.isEmpty()) "" else " [cut]")
    }

    /** One HTTP exchange that went through the inspection proxy. */
    fun recordHttp(scope: String, x: io.github.stringmanolo.KyaniteAndroid.net.HttpExchange, error: String?) {
        if (!Cfg.fwLog) return
        val j = JSONObject()
            .put("t", x.startedAt).put("op", "http").put("pid", x.conn.pid).put("exe", if (x.conn.inbound) "inbound:" + x.conn.listener else x.conn.exe)
            .put("cmd", if (x.conn.inbound) "from " + x.conn.peer else x.conn.cmd)
            .put("fam", 0).put("ip", x.conn.ip).put("port", x.conn.port).put("host", x.conn.host)
            .put("verdict", if (x.blocked) "deny" else "allow").put("by", if (x.blocked) "rule: ${x.blockReason}" else "mitm")
            .put("method", x.method).put("url", x.url()).put("status", if (x.blocked) x.blockStatus else x.status).put("tls", x.conn.tls)
            .put("reqHeaders", x.headerLines(true).joinToString("\n")).put("respHeaders", x.headerLines(false).joinToString("\n"))
            .put("reqBytes", x.reqBody.size).put("respBytes", x.respBody.size)
        if (x.notes.isNotEmpty()) j.put("notes", JSONArray(x.notes))
        if (error != null) j.put("error", error)
        if (Cfg.fwMitmLogBodies) {
            if (x.reqBody.isNotEmpty()) j.put("reqBody", bodyField(x.reqBody, x.reqBodyPartial)).put("reqEnc", x.reqEncoding)
            if (x.respBody.isNotEmpty()) j.put("respBody", bodyField(x.respBody, x.respBodyPartial)).put("respEnc", x.respEncoding)
        }
        write(scope, j.toString())
    }

    /** Something the inspection could not do (a program that does not trust the CA, a bad server certificate...). */
    fun recordNote(scope: String, c: io.github.stringmanolo.KyaniteAndroid.net.ConnInfo, message: String) {
        if (!Cfg.fwLog) return
        val j = JSONObject()
            .put("t", System.currentTimeMillis()).put("op", "note").put("pid", c.pid).put("exe", c.exe).put("cmd", message.take(500))
            .put("fam", 0).put("ip", c.ip).put("port", c.port).put("host", c.host)
            .put("verdict", "deny").put("by", "mitm")
        write(scope, j.toString())
    }

    private fun write(scope: String, line: String) {
        synchronized(lock) {
            try {
                append(current(scope), line)
                lastError = null
            } catch (e: Exception) {
                // never fall back to writing in clear text when encryption was asked for
                lastError = e.message ?: e.javaClass.simpleName
                Log.w("FwLog", "cannot write the log: $e")
            }
        }
    }

    private fun append(f: File, line: String) {
        f.parentFile?.mkdirs()
        if (f.length() > MAX_BYTES) {
            val old = File(f.parentFile, "connections.1.log")
            old.delete()
            f.renameTo(old)
        }
        // an existing file keeps its own format until convertAll() changes it
        val enc = if (f.exists() && f.length() > 0) isEncrypted(f) else Cfg.fwLogEncrypt
        val bytes = if (enc) seal(line.toByteArray(Charsets.UTF_8)) else (line + "\n").toByteArray(Charsets.UTF_8)
        FileOutputStream(f, true).use { out ->
            if (enc && f.length() == 0L) out.write(MAGIC)
            out.write(bytes)
        }
    }

    fun isEncrypted(f: File): Boolean {
        if (f.length() < MAGIC.size) return false
        return FileInputStream(f).use { inp ->
            val b = ByteArray(MAGIC.size)
            var r = 0
            while (r < b.size) {
                val k = inp.read(b, r, b.size - r)
                if (k < 0) return@use false
                r += k
            }
            b.contentEquals(MAGIC)
        }
    }

    private fun seal(plain: ByteArray): ByteArray {
        val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(FwLogVault.key(), "AES"), GCMParameterSpec(128, iv))
        c.updateAAD(MAGIC)
        val ct = c.doFinal(plain)
        return ByteBuffer.allocate(4 + iv.size + ct.size).putInt(iv.size + ct.size).put(iv).put(ct).array()
    }

    private fun open(rec: ByteArray): ByteArray {
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, SecretKeySpec(FwLogVault.key(), "AES"), GCMParameterSpec(128, rec, 0, 12))
        c.updateAAD(MAGIC)
        return c.doFinal(rec, 12, rec.size - 12)
    }

    /** Calls [each] with every line of the file, decrypting if needed. A torn last record (app killed mid-write) is ignored. */
    private fun readLines(f: File, each: (String) -> Unit) {
        if (!f.exists() || f.length() == 0L) return
        if (!isEncrypted(f)) {
            f.useLines(Charsets.UTF_8) { seq -> seq.forEach { if (it.isNotEmpty()) each(it) } }
            return
        }
        DataInputStream(BufferedInputStream(FileInputStream(f))).use { inp ->
            inp.readFully(ByteArray(MAGIC.size))
            while (true) {
                val len = try { inp.readInt() } catch (e: EOFException) { break }
                if (len < 12 + 16 || len > (1 shl 20)) throw IOException("corrupt log")
                val rec = ByteArray(len)
                try { inp.readFully(rec) } catch (e: EOFException) { break }
                each(String(open(rec), Charsets.UTF_8))
            }
        }
    }

    /** Encrypts (true) or decrypts (false) every log file under the log folder, right now, one file at a time and atomically. */
    fun convertAll(encrypt: Boolean) {
        synchronized(lock) {
            val files = ArrayList<File>()
            baseDir().listFiles()?.forEach { d ->
                d.listFiles()?.forEach { f -> if (f.isFile && f.name.matches(Regex("connections(\\.1)?\\.log"))) files.add(f) }
            }
            for (f in files) {
                if (isEncrypted(f) == encrypt) continue
                val tmp = File(f.path + ".tmp")
                try {
                    FileOutputStream(tmp).use { out ->
                        if (encrypt) out.write(MAGIC)
                        readLines(f) { line ->
                            out.write(if (encrypt) seal(line.toByteArray(Charsets.UTF_8)) else (line + "\n").toByteArray(Charsets.UTF_8))
                        }
                    }
                    if (!tmp.renameTo(f)) throw IOException("cannot replace ${f.name}")
                } catch (t: Throwable) {
                    tmp.delete()
                    throw t
                }
            }
        }
    }

    /** The last [max] raw JSON lines (older file first). Unreadable files are reported as a line starting with '!'. */
    private fun lastLines(scope: String, max: Int): List<String> {
        val d = dir(scope)
        val keep = ArrayDeque<String>()
        synchronized(lock) {
            for (f in listOf(File(d, "connections.1.log"), File(d, "connections.log"))) {
                try {
                    readLines(f) { line ->
                        keep.addLast(line)
                        if (keep.size > max) keep.removeFirst()
                    }
                } catch (e: Exception) {
                    keep.addLast("!${f.name}: ${e.message}")
                }
            }
        }
        return keep.toList()
    }

    /** The last [max] entries, oldest first. Lines that cannot be parsed are skipped. */
    fun entries(scope: String, max: Int): List<FwEntry> = lastLines(scope, max).mapNotNull { parse(it) }

    /** Everything, decrypted, one JSON object per line: what "export" writes. Works whether the files are encrypted or not. */
    fun plainText(scope: String): String =
        lastLines(scope, Int.MAX_VALUE).filter { !it.startsWith("!") }.joinToString("\n", postfix = "\n")

    fun parse(line: String): FwEntry? = try {
        val j = JSONObject(line)
        FwEntry(
            j.getLong("t"), j.optString("op"), j.optInt("pid"), j.optString("exe"), j.optString("cmd"),
            j.optInt("fam"), j.optString("ip"), j.optInt("port"), j.optString("verdict") == "allow", j.optString("by"),
            j.optString("host"), j.optString("method"), j.optString("url"), j.optInt("status"), line
        )
    } catch (e: Exception) { null }

    fun fmtTime(t: Long, full: Boolean = false): String =
        SimpleDateFormat(if (full) "yyyy-MM-dd HH:mm:ss" else "MM-dd HH:mm:ss", Locale.US).format(Date(t))

    /** One line for the terminal: "07-21 12:01:02 ALLOW curl -> 93.184.216.34:443 (connect, rule, pid 12)". */
    fun text(e: FwEntry): String {
        val verdict = if (e.allow) "ALLOW" else "DENY "
        if (e.op == "dns") return "${fmtTime(e.t)}  $verdict  dns ${e.host} -> ${e.ip.ifEmpty { "-" }}  (${e.by})"
        if (e.op == "http") return "${fmtTime(e.t)}  $verdict  ${e.exe.substringAfterLast('/').ifEmpty { "?" }}  ${e.method} ${e.url} -> ${e.status}  (${e.by})"
        if (e.op == "note") return "${fmtTime(e.t)}  note  ${e.host}: ${e.cmd}"
        val name = if (e.host.isNotEmpty()) " [${e.host}]" else ""
        return "${fmtTime(e.t)}  $verdict  ${e.exe.substringAfterLast('/').ifEmpty { "?" }} -> ${e.ip}:${e.port}$name  (${e.op}, ${e.by}, pid ${e.pid})"
    }

    fun clear(scope: String) {
        synchronized(lock) {
            val d = dir(scope)
            File(d, "connections.log").delete()
            File(d, "connections.1.log").delete()
        }
    }
}
