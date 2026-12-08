package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.content.res.AssetManager
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.utils.CountingInputStream
import java.io.BufferedInputStream
import java.io.File

/**
 * VM mode: qemu-system-aarch64 (TCG, no KVM) booting a tiny initramfs that receives the rootfs into RAM.
 *
 * QEMU, its shared libraries, the kernel and the initramfs are NOT installed with the APK: they travel as one solid xz
 * archive (assets/vm/engine.tar.xz, see bash/pack_vm_engine.sh) and are unpacked into files/vm the first time VM mode
 * is started (and again only when the archive changes, tracked by assets/vm/engine.id). Users who never use the VM never
 * pay the disk space for it.
 */
object QemuLauncher {
    const val ENGINE_ASSET = "vm/engine.tar.xz"
    private const val ENGINE_ID_ASSET = "vm/engine.id"
    private const val QEMU_BIN = "qemu-system-aarch64"

    private fun hasAsset(ctx: Context, name: String) = try { ctx.assets.open(name).close(); true } catch (e: Exception) { false }

    /** What is missing for VM mode (empty = available). Shown in the settings screen. */
    fun missingParts(ctx: Context): List<String> {
        // No 32-bit host QEMU is available (upstream dropped 32-bit hosts and Termux only ships aarch64 builds).
        if (!Abi.is64) return listOf("not available on 32-bit ARM devices")
        val m = ArrayList<String>()
        if (!hasAsset(ctx, ENGINE_ASSET)) m += "asset $ENGINE_ASSET"
        if (!hasAsset(ctx, ENGINE_ID_ASSET)) m += "asset $ENGINE_ID_ASSET"
        return m
    }

    /** True only if this build shipped the VM engine (see .github/actions/prepare-assets). */
    fun available(ctx: Context): Boolean = missingParts(ctx).isEmpty()

    private fun engineId(ctx: Context): String =
        ctx.assets.open(ENGINE_ID_ASSET).use { it.readBytes().toString(Charsets.UTF_8).trim() }

    private fun engineReady(ctx: Context, dir: File, id: String): Boolean {
        val marker = File(dir, ".engine-id")
        return marker.exists() && marker.readText() == id &&
            File(dir, QEMU_BIN).exists() && File(dir, "Image").exists() && File(dir, "initramfs.cpio.gz").exists()
    }

    fun diagnose(ctx: Context): String {
        val dir = Paths.vmDir(ctx)
        val lib = File(Paths.nativeLibDir(ctx))
        fun yn(b: Boolean) = if (b) "yes" else "NO"
        // size is only known for stored (uncompressed) assets, which is how Gradle packs *.xz (see app/build.gradle)
        val engineSize = try { ctx.assets.openFd(ENGINE_ASSET).use { it.length } } catch (e: Exception) { -1L }
        val unpacked = if (File(dir, QEMU_BIN).exists()) "yes (${fmtBytes(treeSize(dir))} on disk)" else "not yet (unpacked on first VM start)"
        return "nativeLibraryDir: ${lib.path} (${lib.list()?.size ?: -1} files)\n" +
            "libproot.so: ${yn(File(lib, "libproot.so").exists())}\n" +
            "asset $ENGINE_ASSET: ${if (engineSize >= 0) "yes (${fmtBytes(engineSize)})" else yn(hasAsset(ctx, ENGINE_ASSET))}\n" +
            "VM engine unpacked: $unpacked\n" +
            "asset ${Paths.ROOTFS_ASSET}: ${yn(hasAsset(ctx, Paths.ROOTFS_ASSET))}"
    }

    /**
     * Unpacks the VM engine into files/vm if it is not there yet (first VM start, or the shipped engine changed) and returns
     * the directory. The unpacking is atomic from the caller's point of view: a partial tree is removed on failure.
     * Kernel and initramfs are not secret, so they may live on disk; the rootfs never does (VmFeeder streams it).
     */
    fun ensureEngine(ctx: Context, progress: Progress): File {
        val dir = Paths.vmDir(ctx)
        val id = engineId(ctx)
        if (engineReady(ctx, dir, id)) return dir
        progress(0, "Unpacking the VM engine (first VM start only)…")
        FsUtil.deleteTree(dir)
        dir.mkdirs()
        try {
            ctx.assets.open(ENGINE_ASSET, AssetManager.ACCESS_STREAMING).use { raw ->
                val total = raw.available().toLong().coerceAtLeast(1L)
                val counting = CountingInputStream(raw)
                val tar = XZCompressorInputStream(BufferedInputStream(counting, 1 shl 16))
                RootfsInstaller(ctx).extractTarStream(tar, dir, progress, { counting.bytesRead }, total, false)
            }
            val qemu = File(dir, QEMU_BIN)
            if (!qemu.exists() || !File(dir, "Image").exists() || !File(dir, "initramfs.cpio.gz").exists()) {
                throw IllegalStateException("the VM engine archive is incomplete")
            }
            qemu.setExecutable(true, false)
            File(dir, ".engine-id").writeText(id)
        } catch (t: Throwable) {
            FsUtil.deleteTree(dir)
            throw t
        }
        return dir
    }

    fun createSession(ctx: Context, cfg: AppConfig, feederPort: Int, client: TerminalSessionClient): TerminalSession {
        val vm = Paths.vmDir(ctx)   // already unpacked by ensureEngine() in SessionPlanner
        val tmp = Paths.tmpDir(ctx).apply { mkdirs() }

        val args = arrayListOf(
            QEMU_BIN,
            "-machine", "virt", "-cpu", "max",
            "-smp", cfg.vmCpus.toString(), "-m", cfg.vmRamMb.toString(),
            "-accel", "tcg,thread=multi",
            "-kernel", File(vm, "Image").path,
            "-initrd", File(vm, "initramfs.cpio.gz").path,
            "-append", "console=ttyAMA0 loglevel=3 panic=-1 rdinit=/init",
            "-display", "none", "-monitor", "none", "-no-reboot",
            // console on the pty; signal=off so Ctrl-C reaches the guest instead of killing QEMU
            "-chardev", "stdio,id=con,signal=off", "-serial", "chardev:con",
            // rootfs channel: QEMU connects to VmFeeder; guest sees it as /dev/vport0p1
            "-device", "virtio-serial-device",
            "-chardev", "socket,id=rootfs,host=127.0.0.1,port=$feederPort",
            "-device", "virtserialport,chardev=rootfs,name=rootfs"
        )
        if (Cfg.allowNetwork && Cfg.vmNic) {
            // user-mode (slirp) networking; without this the guest has no network device at all
            args += listOf("-netdev", "user,id=n0", "-device", "virtio-net-device,netdev=n0")
        }
        // QEMU's shared libraries sit next to the binary (RPATH $ORIGIN); LD_LIBRARY_PATH is a belt-and-braces fallback
        val env = arrayOf(
            "LD_LIBRARY_PATH=${vm.absolutePath}",
            "PATH=/system/bin",
            "HOME=${ctx.filesDir.absolutePath}",
            "TMPDIR=${tmp.absolutePath}"
        )
        return TerminalSession(
            File(vm, QEMU_BIN).path, ctx.filesDir.absolutePath,
            args.toTypedArray(), env, 5000, client
        )
    }
}
