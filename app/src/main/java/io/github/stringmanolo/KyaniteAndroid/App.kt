package io.github.stringmanolo.KyaniteAndroid

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import kotlin.reflect.KProperty

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        TorManager.init(this)
        instance = this
        Cfg.sessionRunning = false  // a previous process may have died mid-session
        CrashLog.install(this)
        if (CrashLog.recoverPrevious(this)) {
            android.os.Handler(mainLooper).post {
                android.widget.Toast.makeText(this,
                    L.t("The app crashed while the desktop was on. The GUI was switched off; see Settings > Desktop > Show diagnostics."),
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
        Maintenance.schedule(this)
        if (!Cfg.allowNetwork) try { NetBlockService.apply(this) } catch (_: Exception) {}
    }

    companion object {
        lateinit var instance: App
            private set
    }
}

internal val prefs: SharedPreferences
    get() = App.instance.getSharedPreferences("settings2", Context.MODE_PRIVATE)

private class BoolP(val k: String, val d: Boolean) {
    operator fun getValue(t: Any?, p: KProperty<*>) = prefs.getBoolean(k, d)
    operator fun setValue(t: Any?, p: KProperty<*>, v: Boolean) { prefs.edit().putBoolean(k, v).apply() }
}
private class IntP(val k: String, val d: Int) {
    operator fun getValue(t: Any?, p: KProperty<*>) = prefs.getInt(k, d)
    operator fun setValue(t: Any?, p: KProperty<*>, v: Int) { prefs.edit().putInt(k, v).apply() }
}
private class LongP(val k: String, val d: Long) {
    operator fun getValue(t: Any?, p: KProperty<*>) = prefs.getLong(k, d)
    operator fun setValue(t: Any?, p: KProperty<*>, v: Long) { prefs.edit().putLong(k, v).apply() }
}
private class StrP(val k: String, val d: String) {
    operator fun getValue(t: Any?, p: KProperty<*>) = prefs.getString(k, d) ?: d
    operator fun setValue(t: Any?, p: KProperty<*>, v: String) { prefs.edit().putString(k, v).apply() }
}

/** Everything that is not part of [AppConfig]. Each property is read from / written to SharedPreferences directly. */
object Cfg {
    // ---- firewall (proot's --firewall extension; see FirewallEngine.kt)
    var fwEnabled by BoolP("fw_enabled", false)
    var fwDefault by StrP("fw_default", "ask")              // what to do when no rule matches: ask | allow | deny
    var fwLoopback by BoolP("fw_loopback", true)            // 127.0.0.1 / ::1 pass without asking
    var fwLog by BoolP("fw_log", false)
    var fwLogEncrypt by BoolP("fw_log_encrypt", true)       // on by default: logs can hold passwords and tokens
    var fwLogDir by StrP("fw_log_dir", "")                  // "" = app private storage
    var fwDns by BoolP("fw_dns", false)                     // local DNS: shows domains, can block them, redirects port 53 to the app
    var fwDnsLog by BoolP("fw_dns_log", true)               // ...and the name lookups go to the log (when the log is on)
    var fwDnsPort by IntP("fw_dns_port", 3053)              // where the local DNS listens (127.0.0.1, UDP and TCP)
    var fwDnsUpstream by StrP("fw_dns_upstream", "")        // "" = the DNS servers of the current network
    var fwMitm by BoolP("fw_mitm", false)                   // inspect HTTP and HTTPS (needs the firewall)
    var fwMitmPorts by StrP("fw_mitm_ports", "80,443")      // destination ports sent through the inspection proxy
    var fwMitmPort by IntP("fw_mitm_port", 3080)            // where the proxy listens (127.0.0.0/8, TCP)
    var fwMitmDecompress by BoolP("fw_mitm_decompress", true)   // show bodies decompressed (gzip, deflate, br, zstd)
    var fwMitmLogBodies by BoolP("fw_mitm_log_bodies", false)   // keep (the start of) the bodies in the log
    var fwMitmBlockQuic by BoolP("fw_mitm_block_quic", true)    // refuse UDP to port 443 so programs fall back to TCP
    var fwInbound by BoolP("fw_inbound", false)             // listen on public ports for the servers of the environments (reverse proxy)
    var fwIntercept by BoolP("fw_intercept", false)         // offer to edit traffic live: hold each message until the user forwards it
    var fwInterceptResp by BoolP("fw_intercept_resp", false)    // ...also the responses, not only the requests
    var fwInterceptSide by StrP("fw_intercept_side", "both")    // ...of "in" (arriving), "out" (leaving) or "both"
    var fwInterceptHost by StrP("fw_intercept_host", "")        // ...only for these domains (* allowed), "" = all
    var fwInterceptTimeout by IntP("fw_intercept_timeout", 60)  // seconds before an unanswered message is refused
    var fwNotify by BoolP("fw_notify", false)               // notifications for the questions (the window is always used when it can be)
    var fwCli by BoolP("fw_cli", false)                     // the "kyanite-firewall" command inside the environments
    var fwCliWrite by BoolP("fw_cli_write", false)          // ...may it change rules, or only read?
    var fwCliConfirm by BoolP("fw_cli_confirm", true)       // ...and does every change ask the user first

    // ---- the "phone" command inside the environments (see PhoneCtl)
    var guiThemeLauncher by BoolP("gui_theme_launcher", true)  // the desktop theme also themes KyaniteLauncher
    var hideStatusBar by BoolP("hide_status_bar", true)  // the terminal uses the whole screen
    var phoneCmd by BoolP("phone_cmd", false)
    var phoneSudo by BoolP("phone_sudo", true)              // ...and does every command ask the user first

    // ---- desktop (GUI): see DesktopManager
    var guiEnabled by BoolP("gui_enabled", false)
    var guiShow by StrP("gui_show", "NORMAL")              // FULLSCREEN | WINDOWED | NORMAL (see GuiShow)
    var guiTheme by StrP("gui_theme", "securitydojo")              // desktop and Store theme, see Settings > Desktop
    var guiThemeKeyboard by BoolP("gui_theme_kbd", false)  // KyaniteKeyboard uses the desktop theme
    var guiScale by IntP("gui_scale", 150)                 // panel / menu scale, percent
    var guiTop by BoolP("gui_top", true)
    var guiBottom by BoolP("gui_bottom", true)
    var guiTerminal by BoolP("gui_terminal", true)         // open a terminal when the desktop starts
    var guiWallAuto by BoolP("gui_wall_auto", false)
    var guiWallMinutes by IntP("gui_wall_minutes", 5)
    var guiWallMode by StrP("gui_wall_mode", "blur")       // blur | fill | fit
    var guiInput by StrP("gui_input", "2")                 // 1 touchpad | 2 touchscreen (tap = click) | 3 raw touch
    var guiAudio by BoolP("gui_audio", true)                // PulseAudio next to the desktop (see AudioServer)

    // ---- first run
    /** true once the first-run setup has been decided (done or skipped). Never reset: deleting Kyanite later must not bring it back. */
    var firstRunDone by BoolP("first_run_done", false)
    /** set by the first-run setup, consumed (and always cleared) by SessionPlanner.prepare. */
    var firstInstallPending by BoolP("first_install_pending", false)

    // ---- systems / run
    var activeSystem by StrP("active_system", "")
    var wakeLock by BoolP("wake_lock", false)
    var closeOnScreenOff by BoolP("close_on_screen_off", false)
    var storageAccess by BoolP("storage_access", false)
    var customTheme by StrP("custom_theme", "")

    // ---- security: at-rest protection
    var encryptAtRest by BoolP("encrypt_at_rest", false)
    var compression by StrP("compression", "none")        // none | fast | best

    // ---- security: PIN
    var pinEnabled by BoolP("pin_enabled", false)
    var pinHash by StrP("pin_hash", "")
    var pinSalt by StrP("pin_salt", "")
    var duressHash by StrP("duress_hash", "")
    var duressSalt by StrP("duress_salt", "")
    var pinTimeoutMin by IntP("pin_timeout_min", 0)        // 0 = lock whenever the app leaves the foreground
    var failedPins by IntP("failed_pins", 0)

    // ---- privacy
    var secureScreen by BoolP("secure_screen", false)
    var hideNotifContent by BoolP("hide_notif", false)
    var blockClipboard by BoolP("block_clipboard", false)
    var clearClipboardOnExit by BoolP("clear_clipboard", false)

    // ---- network
    var allowNetwork by BoolP("allow_network", true)
    var vmNic by BoolP("vm_nic", true)

    // ---- updates
    var updateMode by StrP("update_mode", "none")          // none | manual | auto
    var updateHours by IntP("update_hours", 8)
    var lastUpdateCheck by LongP("last_update_check", 0L)
    var lastUpdateInfo by StrP("last_update_info", "")

    // ---- scheduled wipe
    var wipeEnabled by BoolP("wipe_enabled", false)
    var wipeInactivityHours by IntP("wipe_inactivity_h", 0)  // 0 = off
    var wipeDeadline by LongP("wipe_deadline", 0L)           // epoch ms, 0 = off
    var wipeFailedPins by IntP("wipe_failed_pins", 0)        // 0 = off
    var wipeOnDuress by BoolP("wipe_on_duress", false)
    var wipeOnAdb by BoolP("wipe_on_adb", false)
    var wipeSystems by BoolP("wipe_systems", true)
    var wipeLivecd by BoolP("wipe_livecd", true)
    var wipeSnapshots by BoolP("wipe_snapshots", true)
    var wipeFillFree by BoolP("wipe_fill_free", false)
    var lastOpened by LongP("last_opened", 0L)
    var sessionRunning by BoolP("session_running", false)

    // ---- crash-loop protection: after a failed / very short session the app does NOT relaunch by itself
    var autoLaunchBlocked by BoolP("auto_blocked", false)
    var lastEnded by StrP("last_ended", "")
}
