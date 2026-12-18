package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

/**
 * ABI of the running process. [android.os.Process.is64Bit] is used instead of Build.SUPPORTED_ABIS because a
 * 32-bit APK can run on an arm64 phone, and then the 32-bit userland is the one that matters.
 */
object Abi {
    val is64: Boolean = android.os.Process.is64Bit()
    /** Name used by the Kyanite release assets and by Alpine / Arch Linux ARM. */
    val kyanite: String = if (is64) "aarch64" else "armv7"
    val alpine: String = if (is64) "aarch64" else "armv7"
    val archLinuxArm: String = if (is64) "aarch64" else "armv7"
    /** Debian / Ubuntu name. */
    val debian: String = if (is64) "arm64" else "armhf"
    /** Name of the ABI folder / APK flavour. */
    val apk: String = if (is64) "arm64-v8a" else "armeabi-v7a"
}

object Paths {
    val ROOTFS_ASSET: String get() = "rootfs/kyanite-${Abi.kyanite}.tar.xz"

    fun legacyRoot(ctx: Context, name: String) = File(ctx.filesDir, "rootfs/$name")
    fun ephemeralBase(ctx: Context) = File(ctx.filesDir, "eph")
    /** Where the VM engine (QEMU + its libs, kernel, initramfs) is unpacked on first use; see [QemuLauncher.ensureEngine]. */
    fun vmDir(ctx: Context) = File(ctx.filesDir, "vm")
    fun tmpDir(ctx: Context) = File(ctx.filesDir, "tmp")
    fun fakeProcDir(ctx: Context) = File(ctx.filesDir, "fakeproc")
    fun nativeLibDir(ctx: Context): String = ctx.applicationInfo.nativeLibraryDir

    /**
     * The app_process of the same bitness as this app. The X server runs inside it and loads the app's own native
     * libraries (lib/arm for a 32-bit app, lib/arm64 for a 64-bit one); a 64-bit app_process cannot load a 32-bit
     * libXlorie.so ("is 32-bit instead of 64-bit") and the other way round. A 32-bit build (armeabi-v7a) is a 32-bit
     * process even on a 64-bit phone, so the plain /system/bin/app_process (64-bit there) is the wrong one.
     */
    fun appProcess(): String {
        if (android.os.Build.VERSION.SDK_INT < 23) return "/system/bin/app_process"
        val want = if (android.os.Process.is64Bit()) "/system/bin/app_process64" else "/system/bin/app_process32"
        return if (java.io.File(want).exists()) want else "/system/bin/app_process"
    }

    // ---- desktop (GUI)
    /** The unpacked GUI pack (xkb data, wallpapers, the rootfs build of kyanite-desktop); see [DesktopAssets]. */
    fun guiDir(ctx: Context) = File(ctx.filesDir, "gui")
    /** Short path on purpose (unix socket paths are limited to ~108 bytes). Shared with the rootfs at /run/kyanite. */
    fun runDir(ctx: Context) = File(ctx.filesDir, "run")
    /** TMPDIR of the X server: its socket is x/.X11-unix/X1, shared with the rootfs at /tmp/.X11-unix. */
    fun x11TmpDir(ctx: Context) = File(runDir(ctx), "x")
    fun x11Socket(ctx: Context) = File(x11TmpDir(ctx), ".X11-unix/X1")

    /** Marker lives next to the rootfs dir, never inside it. */
    fun okMarker(root: File) = File(root.parentFile, root.name + ".ok")
}

enum class WipeMode { NONE, ZERO, RANDOM }

object FsUtil {
    /** lstat-based existence check: true for dangling symlinks too. */
    fun exists(f: File): Boolean = try { Os.lstat(f.path); true } catch (e: Exception) { false }

    /** Recursive delete that never follows symlinks. */
    fun deleteTree(f: File): Unit = wipeTree(f, false)

    fun wipeTree(f: File, overwrite: Boolean): Unit = wipeTree(f, if (overwrite) WipeMode.RANDOM else WipeMode.NONE)

    /**
     * Recursive delete that never follows symlinks. With [mode] RANDOM regular files are overwritten in place with
     * CSPRNG bytes (a throw-away AES-CTR key: "encrypt with a random key, then delete"), ZERO with zeros, and
     * fsync'ed before unlinking. NOTE: on flash storage (F2FS, wear levelling) this does NOT guarantee that old
     * blocks are gone; real RAM-only operation (VM mode) and crypto-shredding of encrypted archives do.
     */
    fun wipeTree(f: File, mode: WipeMode) {
        val st = try { Os.lstat(f.path) } catch (e: Exception) { return }
        if (OsConstants.S_ISDIR(st.st_mode)) {
            try { Os.chmod(f.path, 448) } catch (_: Exception) {} // 0700
            f.listFiles()?.forEach { wipeTree(it, mode) }
        } else if (mode != WipeMode.NONE && OsConstants.S_ISREG(st.st_mode) && st.st_size > 0) {
            try {
                Os.chmod(f.path, 384) // 0600
                val rnd = if (mode == WipeMode.RANDOM) RandomStream() else null
                RandomAccessFile(f, "rw").use { raf ->
                    val buf = ByteArray(1 shl 16)
                    var left = st.st_size
                    while (left > 0) {
                        val n = minOf(left, buf.size.toLong()).toInt()
                        rnd?.fill(buf, n)
                        raf.write(buf, 0, n)
                        left -= n
                    }
                    raf.fd.sync()
                }
            } catch (_: Exception) {}
        }
        f.delete()
    }

    /** Copies a tree preserving symlinks and mode bits (never follows symlinks). */
    fun copyTree(src: File, dst: File, onFile: (Int) -> Unit = {}) {
        var count = 0
        fun rec(s: File, d: File) {
            val st = Os.lstat(s.path)
            when {
                OsConstants.S_ISLNK(st.st_mode) -> Os.symlink(Os.readlink(s.path), d.path)
                OsConstants.S_ISDIR(st.st_mode) -> {
                    d.mkdirs()
                    Os.chmod(d.path, (st.st_mode and 0xFFF) or 448)
                    s.listFiles()?.forEach { rec(it, File(d, it.name)) }
                }
                OsConstants.S_ISREG(st.st_mode) -> {
                    FileInputStream(s).use { i -> FileOutputStream(d).use { o -> i.copyTo(o, 1 shl 16) } }
                    Os.chmod(d.path, (st.st_mode and 0xFFF) or 384)
                    if (++count % 200 == 0) onFile(count)
                }
            }
        }
        rec(src, dst)
    }
}

/** Temporary roots for ephemeral mode. Anything left here (crash, kill) is wiped on the next launch. */
object Ephemeral {
    fun newDir(ctx: Context): File =
        File(Paths.ephemeralBase(ctx), "s${System.currentTimeMillis()}").also { it.mkdirs() }

    fun sweep(ctx: Context) {
        Paths.ephemeralBase(ctx).listFiles()?.forEach { FsUtil.wipeTree(it, true) }
    }
}
