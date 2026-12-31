package io.github.stringmanolo.KyaniteAndroid

import android.bluetooth.BluetoothAdapter
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.system.Os
import android.util.Log
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The server behind the `phone` command of the environments (tools/kyanite-phone.c), bind-mounted by proot only while
 * Settings > Environment > Phone commands is on. Same wire protocol as [FirewallCtl].
 *
 * Security: every program of the environment can reach this socket, so it is off by default. Kyanite itself holds none of
 * the sensitive permissions: contacts, SMS, calls, brightness and notifications are KyaniteLauncher's, which the user
 * allows one by one, and which confirms on screen every SMS, call, unlock or unhide.
 */
object PhoneCtl {
    private var server: LocalServerSocket? = null
    private var bound: LocalSocket? = null
    @Volatile private var app: Context? = null

    private val LAUNCHERS = listOf("io.github.stringmanolo.KyaniteLauncher", "io.github.stringmanolo.KyaniteLauncher.debug")

    /** Starts the server once per process and returns the path of its socket, or null if it could not be created. */
    @Synchronized fun socket(ctx: Context): String? {
        app = ctx.applicationContext
        val path = File(Paths.tmpDir(ctx).apply { mkdirs() }, "phone.sock").absolutePath
        if (server != null && File(path).exists()) return path
        return try {
            try { server?.close() } catch (_: Exception) {}
            try { bound?.close() } catch (_: Exception) {}
            File(path).delete()
            val ls = LocalSocket()
            ls.bind(LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(path, 384)
            val s = LocalServerSocket(ls.fileDescriptor)
            bound = ls
            server = s
            Thread({ acceptLoop(s) }, "kyanite-phone-accept").apply { isDaemon = true; start() }
            path
        } catch (e: Exception) {
            Log.w("PhoneCtl", "cannot listen: $e")
            server = null
            null
        }
    }

    private fun acceptLoop(s: LocalServerSocket) {
        while (true) {
            val c = try { s.accept() } catch (e: IOException) { break }
            Thread({ serve(c) }, "kyanite-phone-conn").apply { isDaemon = true; start() }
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
        fun say(s: String) = frame('O', (s + "\n").toByteArray(Charsets.UTF_8))
        fun warn(s: String) = frame('E', (s + "\n").toByteArray(Charsets.UTF_8))
        fun exit(code: Int) = frame('X', code.toString().toByteArray())
    }

    private class Fail(message: String, val code: Int = 1) : Exception(message)

    private fun readLine(inp: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val c = inp.read()
            if (c < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (c == '\n'.code) return buf.toString("UTF-8")
            buf.write(c)
            if (buf.size() > 65536) throw IOException("request too large")
        }
    }

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); else -> sb.append(n) }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }

    /** Text that other people wrote (SMS, contacts) must not reach the terminal with control characters in it. */
    private fun clean(s: String?) = (s ?: "").map { if (it.isISOControl()) ' ' else it }.joinToString("")

    private fun serve(c: LocalSocket) {
        try {
            val io = Io(c.inputStream, c.outputStream)
            val line = readLine(io.inp) ?: return
            val args = if (line.isEmpty()) emptyList() else line.split('\t').map { unescape(it) }
            val code = try {
                val ctx = app ?: throw Fail("Kyanite is not ready")
                if (!Cfg.phoneCmd) throw Fail("Phone commands are turned off in Kyanite (Settings > Environment).", 3)
                run(ctx, args, io)
                0
            } catch (e: Fail) {
                io.warn(e.message ?: "failed"); e.code
            } catch (e: Exception) {
                io.warn("error: ${e.message ?: e.javaClass.simpleName}"); 1
            }
            io.exit(code)
        } catch (e: Exception) {
            Log.w("PhoneCtl", "connection ended: $e")
        } finally {
            try { c.close() } catch (_: Exception) {}
        }
    }

    // ------------------------------------------------------------------ commands

    private fun run(ctx: Context, args: List<String>, io: Io) {
        val rest = args.drop(1)
        when (args.firstOrNull() ?: "help") {
            "help", "-h", "--help" -> io.say(HELP)
            "status" -> status(ctx, io)
            "apps" -> apps(ctx, rest.joinToString(" "), io)
            "open" -> open(ctx, rest.joinToString(" "))
            "info" -> start(ctx, Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${find(ctx, rest.joinToString(" ")).pkg}")))
            // Android shows its own confirmation
            "uninstall" -> start(ctx, Intent(Intent.ACTION_DELETE, Uri.parse("package:${find(ctx, rest.joinToString(" ")).pkg}")))
            "settings" -> settings(ctx, rest.firstOrNull() ?: "")
            "torch" -> torch(ctx, rest.firstOrNull())
            "volume" -> volume(ctx, rest, io)
            "brightness" -> relay(ctx, "phone_brightness", rest.firstOrNull(), io)
            "battery" -> io.say(battery(ctx))
            "wifi" -> wifi(ctx, rest.firstOrNull(), io)
            "bluetooth" -> bluetooth(rest.firstOrNull(), io)
            "contacts" -> relay(ctx, "phone_contacts", rest.joinToString(" "), io)
            "sms" -> sms(ctx, rest, io)
            "call" -> confirmed(ctx, "call", phoneNumber(rest.joinToString("")), null, io)
            "notifications" -> relay(ctx, "phone_notifications", null, io)
            "launcher" -> launcher(ctx, rest, io)
            else -> throw Fail("unknown command: ${args[0]}\nTry: phone help", 2)
        }
    }

    private fun start(ctx: Context, intent: Intent) {
        // Android 10+ silently drops activity starts from an app that is not visible, unless it may draw over others.
        if (Build.VERSION.SDK_INT >= 29 && !visible() && !Settings.canDrawOverlays(ctx))
            throw Fail("Android only lets Kyanite open screens while it is in front (or with \"draw over other apps\").")
        ctx.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun visible(): Boolean {
        val info = android.app.ActivityManager.RunningAppProcessInfo()
        android.app.ActivityManager.getMyMemoryState(info)
        // a foreground service alone does not count, only something on screen
        return info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND ||
            info.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
    }

    private class App(val label: String, val pkg: String, val component: ComponentName)

    private fun installed(ctx: Context): List<App> {
        val pm = ctx.packageManager
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { App(clean(it.loadLabel(pm).toString()), it.activityInfo.packageName, ComponentName(it.activityInfo.packageName, it.activityInfo.name)) }
            .sortedBy { it.label.lowercase() }
    }

    private fun find(ctx: Context, name: String): App {
        if (name.isBlank()) throw Fail("which app? See: phone apps", 2)
        val all = installed(ctx)
        val exact = all.filter { it.pkg == name || it.label.equals(name, true) }
        val found = exact.ifEmpty { all.filter { it.label.startsWith(name, true) } }
            .ifEmpty { all.filter { it.label.contains(name, true) } }
        if (found.isEmpty()) throw Fail("no app called \"$name\"")
        if (found.map { it.pkg }.distinct().size > 1)
            throw Fail("more than one app matches:\n" + found.joinToString("\n") { "  ${it.label}  (${it.pkg})" })
        return found[0]
    }

    private fun apps(ctx: Context, filter: String, io: Io) {
        val found = installed(ctx).filter { it.label.contains(filter, true) || it.pkg.contains(filter, true) }
        io.say(found.joinToString("\n") { "%-28s %s".format(it.label, it.pkg) })
    }

    private fun open(ctx: Context, name: String) {
        val app = find(ctx, name)
        // an app locked in KyaniteLauncher is not opened from here without the launcher asking for the PIN
        val launcher = launcherPackage(ctx)
        if (launcher != null) {
            val state = ask(ctx, launcher, "locked", app.pkg, null)
            if (state.getBoolean("locked")) { launcherConfirm(ctx, launcher, "open", app.component.flattenToString()); return }
        }
        start(ctx, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setComponent(app.component)
            .addFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
    }

    private val SCREENS = linkedMapOf(
        "home" to Settings.ACTION_HOME_SETTINGS, "wifi" to Settings.ACTION_WIFI_SETTINGS,
        "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS, "data" to Settings.ACTION_DATA_ROAMING_SETTINGS,
        "airplane" to Settings.ACTION_AIRPLANE_MODE_SETTINGS, "network" to Settings.ACTION_WIRELESS_SETTINGS,
        "sound" to Settings.ACTION_SOUND_SETTINGS, "display" to Settings.ACTION_DISPLAY_SETTINGS,
        "apps" to Settings.ACTION_APPLICATION_SETTINGS, "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
        "battery" to Intent.ACTION_POWER_USAGE_SUMMARY, "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS,
        "security" to Settings.ACTION_SECURITY_SETTINGS, "date" to Settings.ACTION_DATE_SETTINGS,
        "language" to Settings.ACTION_LOCALE_SETTINGS, "keyboard" to Settings.ACTION_INPUT_METHOD_SETTINGS,
        "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS, "about" to Settings.ACTION_DEVICE_INFO_SETTINGS
    )

    private fun settings(ctx: Context, name: String) {
        if (name.isEmpty()) return start(ctx, Intent(Settings.ACTION_SETTINGS))
        val action = SCREENS[name] ?: throw Fail("screens: ${SCREENS.keys.joinToString(" ")}", 2)
        start(ctx, Intent(action))
    }

    private fun torch(ctx: Context, what: String?) {
        if (Build.VERSION.SDK_INT < 23) throw Fail("needs Android 6 or newer")
        val on = onOff(what, "phone torch on|off")
        val cm = ctx.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
            ?: throw Fail("this phone has no flash")
        cm.setTorchMode(id, on)
    }

    private fun onOff(what: String?, usage: String) = when (what) {
        "on" -> true
        "off" -> false
        else -> throw Fail("usage: $usage", 2)
    }

    private fun percent(s: String?): Int {
        val n = s?.removeSuffix("%")?.toIntOrNull()
        if (n == null || n < 0 || n > 100) throw Fail("give a number from 0 to 100", 2)
        return n
    }

    private val STREAMS = linkedMapOf(
        "media" to AudioManager.STREAM_MUSIC, "ring" to AudioManager.STREAM_RING,
        "alarm" to AudioManager.STREAM_ALARM, "notification" to AudioManager.STREAM_NOTIFICATION
    )

    private fun volume(ctx: Context, args: List<String>, io: Io) {
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        fun line(name: String, id: Int) = "%-13s %3d%%".format(name, am.getStreamVolume(id) * 100 / maxOf(1, am.getStreamMaxVolume(id)))
        if (args.isEmpty()) return io.say(STREAMS.entries.joinToString("\n") { line(it.key, it.value) })
        val named = STREAMS[args[0]]
        val id = named ?: AudioManager.STREAM_MUSIC
        val value = args.getOrNull(if (named != null) 1 else 0)
        // zero on the ringer needs "do not disturb" access: Android throws, and the message says so
        if (value != null) am.setStreamVolume(id, (percent(value) * am.getStreamMaxVolume(id) + 50) / 100, 0)
        io.say(line(if (named != null) args[0] else "media", id))
    }

    private fun battery(ctx: Context): String {
        val i = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return "unknown"
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) * 100 / maxOf(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100))
        val charging = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10.0
        return "$level%  ${if (charging) "charging" else "on battery"}  ${"%.1f".format(Locale.US, temp)} °C"
    }

    @Suppress("DEPRECATION")
    private fun wifi(ctx: Context, what: String?, io: Io) {
        val w = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        if (what == null) return io.say(if (w.isWifiEnabled) "on" else "off")
        if (!w.setWifiEnabled(onOff(what, "phone wifi [on|off]"))) throw Fail("Android refused. Use: phone settings wifi")
    }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun bluetooth(what: String?, io: Io) {
        val b = BluetoothAdapter.getDefaultAdapter() ?: throw Fail("this phone has no Bluetooth")
        if (what == null) return io.say(if (b.isEnabled) "on" else "off")
        val on = onOff(what, "phone bluetooth [on|off]")
        if (b.isEnabled == on) return
        if (!(if (on) b.enable() else b.disable())) throw Fail("Android refused. Use: phone settings bluetooth")
    }

    private fun phoneNumber(s: String): String {
        val n = s.filter { it !in " -()" }
        if (n.isEmpty() || !n.all { it.isDigit() || it == '+' }) throw Fail("that is not a phone number", 2)
        return n
    }

    /** What needs a permission is done by KyaniteLauncher, which holds them all. */
    private fun relay(ctx: Context, method: String, arg: String?, io: Io) {
        val pkg = launcherPackage(ctx) ?: throw Fail("this needs KyaniteLauncher installed", 3)
        val out = ask(ctx, pkg, method, arg, null).getString("out") ?: ""
        if (out.isNotEmpty()) io.say(out)
    }

    /** The launcher shows exactly what will happen and only does it if the user says so. */
    private fun confirmed(ctx: Context, action: String, number: String, text: String?, io: Io) {
        val pkg = launcherPackage(ctx) ?: throw Fail("this needs KyaniteLauncher installed", 3)
        launcherConfirm(ctx, pkg, action, number, text)
        io.say("Confirm on the screen.")
    }

    private fun sms(ctx: Context, args: List<String>, io: Io) {
        when (args.firstOrNull() ?: "list") {
            "list" -> relay(ctx, "phone_sms", args.getOrNull(1), io)
            "send" -> {
                val to = phoneNumber(args.getOrNull(1) ?: "")
                val text = args.drop(2).joinToString(" ")
                if (text.isEmpty()) throw Fail("usage: phone sms send <number> <text>", 2)
                if (text.length > 480) throw Fail("that message is too long to review on screen (480 characters at most)", 2)
                confirmed(ctx, "sms", to, text, io)
            }
            else -> throw Fail("usage: phone sms list [n] | phone sms send <number> <text>", 2)
        }
    }

    // ------------------------------------------------------------------ KyaniteLauncher

    private fun launcherPackage(ctx: Context): String? =
        LAUNCHERS.firstOrNull { try { ctx.packageManager.getPackageInfo(it, 0); true } catch (_: PackageManager.NameNotFoundException) { false } }

    private fun ask(ctx: Context, pkg: String, method: String, arg: String?, extras: Bundle?): Bundle {
        val r = try { ctx.contentResolver.call(Uri.parse("content://$pkg.control"), method, arg, extras) } catch (_: IllegalArgumentException) { null }
            ?: throw Fail("KyaniteLauncher did not answer (update it)")
        r.getString("error")?.let { throw Fail(it) }
        return r
    }

    private fun launcherConfirm(ctx: Context, pkg: String, action: String, target: String, text: String? = null) {
        start(ctx, Intent("$pkg.CONFIRM").setClassName(pkg, "io.github.stringmanolo.KyaniteLauncher.ConfirmActivity")
            .putExtra("action", action).putExtra("target", target).putExtra("text", text))
    }

    private fun launcher(ctx: Context, args: List<String>, io: Io) {
        val pkg = launcherPackage(ctx) ?: throw Fail("KyaniteLauncher is not installed")
        val cmd = args.firstOrNull() ?: "status"
        val value = args.drop(1).joinToString(" ")
        when (cmd) {
            "status" -> io.say(ask(ctx, pkg, "status", null, null).getString("out") ?: "")
            "mode", "theme" -> {
                val out = ask(ctx, pkg, cmd, value.ifEmpty { null }, null).getString("out") ?: ""
                if (out.isNotEmpty()) io.say(out)
            }
            "hide", "lock" -> ask(ctx, pkg, cmd, find(ctx, value).component.flattenToString(), null)
            "unhide", "unlock" -> {
                launcherConfirm(ctx, pkg, cmd, find(ctx, value).component.flattenToString())
                io.say("Confirm on the screen.")
            }
            else -> throw Fail("usage: phone launcher status|mode|theme|hide|unhide|lock|unlock", 2)
        }
    }

    private fun status(ctx: Context, io: Io) {
        io.say("battery        ${battery(ctx)}")
        val pkg = launcherPackage(ctx) ?: return io.say("launcher       not installed")
        io.say("launcher       $pkg")
        relay(ctx, "phone_status", null, io)
    }

    private val HELP = """
phone: control this phone from the terminal

  phone apps [text]             list apps
  phone open <app>              open an app (name or package)
  phone info <app>              its page in Android settings
  phone uninstall <app>         Android asks you to confirm
  phone settings [screen]       open Android settings (wifi, sound, display, battery, data, airplane...)

  phone torch on|off
  phone volume [media|ring|alarm|notification] [0-100]
  phone brightness [0-100|auto]
  phone battery
  phone wifi [on|off]
  phone bluetooth [on|off]

  phone contacts [text]
  phone sms list [n]
  phone sms send <number> <text>    asks on screen every time
  phone call <number>               asks on screen every time
  phone notifications

  phone launcher status
  phone launcher mode [bar|grid|terminal]
  phone launcher theme [name]
  phone launcher hide|lock <app>
  phone launcher unhide|unlock <app>   the launcher asks for your PIN

  phone status                  what is allowed
""".trim('\n')
}
