package io.github.stringmanolo.KyaniteAndroid

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Newer KyaniteDesktop releases without rebuilding the APK. The two binaries of the latest release are downloaded,
 * checked against its SHA256SUMS and used instead of the ones in the APK.
 *
 * [dir] must be outside the rootfs: one of the binaries runs outside proot, so nothing inside may replace it.
 * That is also why the app downloads them and not the Store.
 */
class DesktopUpdater(
    private val dir: File,
    /** Release the APK was built with, and its CPU: from the asset gui/desktop.tag. */
    private val bundled: String,
    private val arch: String,
    private val repo: String = "https://github.com/StringManolo/KyaniteDesktop",
) {
    class Binaries(val tag: String, val native: File, val rootfs: File)

    private val tagFile = File(dir, "tag")
    private val baseFile = File(dir, "base")
    private val badFile = File(dir, "bad")

    private fun read(f: File) = if (f.isFile) f.readText().trim() else ""

    private fun binaries(tag: String) =
        File(dir, "v/$tag").let { Binaries(tag, File(it, "libkyanite-desktop.so"), File(it, "kyanite-desktop")) }

    /** The downloaded release to run, or null for the one in the APK. */
    @Synchronized
    fun current(): Binaries? {
        // A new APK brings its own desktop: what was downloaded for the old one is dropped.
        if (read(baseFile) != bundled) forget()
        val tag = read(tagFile)
        if (tag.isEmpty()) return null
        val b = binaries(tag)
        return if (b.native.isFile && b.rootfs.isFile) b else null
    }

    private fun forget() {
        tagFile.delete()
        File(dir, "v").deleteRecursively()
    }

    /** The downloaded release does not start: go back to the APK's and do not fetch it again. */
    @Synchronized
    fun reject() {
        val tag = read(tagFile)
        if (tag.isNotEmpty()) badFile.writeText(tag)
        forget()
    }

    /** Downloads the latest release if it is another one. Returns its tag when there is something new to start. */
    fun fetch(): String? {
        val tag = latestTag() ?: return null
        val have = current()?.tag
        if (tag == (have ?: bundled) || tag == read(badFile)) return null
        if (tag == bundled) {
            // the newer release was withdrawn
            synchronized(this) { forget() }
            return tag
        }
        val base = "$repo/releases/download/$tag"
        val sums = open("$base/SHA256SUMS").inputStream.bufferedReader().use { it.readLines() }
            .mapNotNull { l -> l.trim().split(Regex("\\s+")).takeIf { it.size == 2 }?.let { it[1] to it[0] } }
            .toMap()
        val part = File(dir, "part").apply { deleteRecursively(); mkdirs() }
        try {
            download(base, "libkyanite-desktop-android-$arch.so", sums, File(part, "libkyanite-desktop.so"))
            download(base, "kyanite-desktop-linux-musl-$arch", sums, File(part, "kyanite-desktop"))
            synchronized(this) {
                val dst = File(dir, "v/$tag")
                dst.deleteRecursively()
                dst.parentFile?.mkdirs()
                check(part.renameTo(dst)) { "cannot move the download into place" }
                baseFile.writeText(bundled)
                tagFile.writeText(tag)
                // the one that may be running stays; older ones go
                File(dir, "v").listFiles()?.forEach { if (it.name != tag && it.name != have) it.deleteRecursively() }
            }
            return tag
        } finally {
            part.deleteRecursively()
        }
    }

    private fun open(url: String, follow: Boolean = true) =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = follow
        }

    /** `releases/latest` redirects to `releases/tag/<tag>` (no API, so no rate limit). */
    private fun latestTag(): String? {
        val c = open("$repo/releases/latest", follow = false)
        try {
            c.responseCode
            val tag = c.getHeaderField("Location")?.substringAfter("/releases/tag/", "") ?: return null
            return tag.takeIf { it.matches(Regex("[A-Za-z0-9_-][A-Za-z0-9._-]*")) }
        } finally {
            c.disconnect()
        }
    }

    private fun download(base: String, name: String, sums: Map<String, String>, dst: File) {
        val want = sums[name] ?: error("$name is not in SHA256SUMS")
        val digest = MessageDigest.getInstance("SHA-256")
        open("$base/$name").inputStream.use { input ->
            dst.outputStream().use { out ->
                val buf = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                }
            }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == want) { "$name: wrong sha256" }
        check(dst.setExecutable(true, false)) { "$name: cannot make it executable" }
    }
}
