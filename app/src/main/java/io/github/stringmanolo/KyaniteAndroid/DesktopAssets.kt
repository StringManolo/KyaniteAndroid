package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.content.res.AssetManager
import android.system.Os
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.CountingInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

/**
 * The GUI pack: everything the desktop needs that is not a native library. It ships compressed (xz -9e) and is only
 * unpacked the first time the GUI is switched on (or when the shipped pack changed).
 *
 *   gui/gui.tar.xz  ->  files/gui/
 *       xkb/                  keyboard data of the X server (XKB_CONFIG_ROOT)
 *       wallpapers/           the Kyanite wallpapers
 *       bin/kyanite-desktop   the rootfs build of the desktop binary (musl): launch agent + command line inside Kyanite
 *
 * Native libraries (libXlorie.so = the X server, libkyanite-desktop.so = panel / session / wallpapers) are jniLibs.
 */
object DesktopAssets {
    const val PACK = "gui/gui.tar.xz"
    private const val PACK_ID = "gui/gui.id"
    const val XLORIE = "libXlorie.so"
    const val DESKTOP = "libkyanite-desktop.so"

    private fun hasAsset(ctx: Context, name: String) = try { ctx.assets.open(name).close(); true } catch (e: Exception) { false }

    /** Parts missing from this build (the GUI is then unavailable and the settings say why). */
    fun missingParts(ctx: Context): List<String> {
        val out = ArrayList<String>()
        if (!hasAsset(ctx, PACK)) out += "GUI pack"
        if (!File(Paths.nativeLibDir(ctx), XLORIE).exists()) out += "X server ($XLORIE)"
        if (!File(Paths.nativeLibDir(ctx), DESKTOP).exists()) out += "desktop ($DESKTOP)"
        return out
    }

    private fun packId(ctx: Context): String = try {
        ctx.assets.open(PACK_ID).use { it.readBytes().toString(Charsets.UTF_8).trim() }
    } catch (e: Exception) { "" }

    private fun ready(dir: File, id: String) =
        id.isNotEmpty() && File(dir, ".pack-id").let { it.isFile && it.readText().trim() == id } &&
            File(dir, "bin/kyanite-desktop").exists() && File(dir, "xkb/rules").exists()

    /** Unpacks the GUI pack into files/gui if it is not there yet (or changed) and returns the directory. */
    fun ensureUnpacked(ctx: Context, progress: Progress): File {
        val dir = Paths.guiDir(ctx)
        val id = packId(ctx)
        if (ready(dir, id)) return dir
        progress(0, "Unpacking the desktop (first time only)…")
        FsUtil.deleteTree(dir)
        dir.mkdirs()
        try {
            ctx.assets.open(PACK, AssetManager.ACCESS_STREAMING).use { raw ->
                val total = raw.available().toLong().coerceAtLeast(1L)
                val counting = CountingInputStream(raw)
                val tar = XZCompressorInputStream(BufferedInputStream(counting, 1 shl 16))
                RootfsInstaller(ctx).extractTarStream(tar, dir, progress, { counting.bytesRead }, total, false)
            }
            if (!File(dir, "bin/kyanite-desktop").exists() || !File(dir, "xkb/rules").exists()) {
                throw IllegalStateException("the desktop archive is incomplete")
            }
            File(dir, "bin/kyanite-desktop").setExecutable(true, false)
            File(dir, ".pack-id").writeText(id)
        } catch (t: Throwable) {
            FsUtil.deleteTree(dir)
            throw t
        }
        return dir
    }

    private fun copyFile(src: File, dst: File, mode: Int) {
        dst.parentFile?.mkdirs()
        FileInputStream(src).use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 1 shl 16) } }
        Os.chmod(dst.path, mode)
    }

    /**
     * Puts the rootfs-side pieces into the running system: the desktop binary (agent + command line) and the wallpapers.
     * Cheap when nothing changed. Never touches anything else in the system.
     */
    fun installIntoRoot(ctx: Context, root: File) {
        val gui = Paths.guiDir(ctx)
        val id = packId(ctx)

        val bin = File(gui, "bin/kyanite-desktop")
        val dstBin = File(root, "usr/local/bin/kyanite-desktop")
        if (!dstBin.exists() || dstBin.length() != bin.length()) copyFile(bin, dstBin, 493) // 0755

        val wallDst = File(root, "usr/share/kyanite-desktop/wallpapers")
        val marker = File(root, "usr/share/kyanite-desktop/.pack-id")
        if (!marker.isFile || marker.readText().trim() != id) {
            FsUtil.deleteTree(wallDst)
            File(gui, "wallpapers").listFiles()?.forEach { copyFile(it, File(wallDst, it.name), 420) } // 0644
            marker.parentFile?.mkdirs()
            marker.writeText(id)
        }
        File(root, "tmp/.X11-unix").mkdirs()
        File(root, "run/kyanite").mkdirs()
        File(root, "root/.config/kyanite").mkdirs()
        File(root, "root/Pictures/Wallpapers").mkdirs()
    }
}
