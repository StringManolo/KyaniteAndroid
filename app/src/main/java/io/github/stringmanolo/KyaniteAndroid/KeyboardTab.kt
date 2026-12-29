package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import org.json.JSONObject
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Settings > Keyboard: downloads KyaniteKeyboard and manages its settings through its ConfigProvider. */
object KeyboardTab {
    private const val PKG = "io.github.stringmanolo.KyaniteKeyboard"
    private const val LATEST = "https://api.github.com/repos/StringManolo/KyaniteKeyboard/releases/latest"
    private val config = Uri.parse("content://$PKG.config")

    const val REQ_PERMISSION = 20
    const val REQ_INSTALL = 21

    /** While true nothing talks to the keyboard: its package may be half installed. */
    @Volatile var installing = false
        private set

    private const val BUSY = "The desktop is still being prepared. Keyboard options are available when it finishes."

    /** Calls to the keyboard in progress: the desktop waits for them before unpacking. */
    private val calls = AtomicInteger()
    val talking get() = calls.get() > 0

    /**
     * Installing or waking the keyboard while the desktop is being unpacked froze the whole device until the watchdog
     * rebooted it, so the two never run together: the keyboard options are locked meanwhile, and the desktop waits
     * for an open installer or a call in progress.
     */
    fun desktopBusy(act: Activity, ui: Ui): Boolean {
        if (!DesktopManager.preparing) return false
        InstallLog.add(act, "keyboard option refused: the desktop is being prepared")
        ui.toast(BUSY)
        return true
    }

    private fun installedVersion(ctx: Context): String? =
        try { ctx.packageManager.getPackageInfo(PKG, 0).versionName } catch (_: Exception) { null }

    fun isInstalled(ctx: Context) = installedVersion(ctx) != null

    /** Talks to the keyboard. It can start the keyboard's process, so never call it on the main thread. */
    private fun call(ctx: Context, method: String, extras: Bundle? = null): Bundle? {
        if (installing) { InstallLog.add(ctx, "provider $method skipped: installing"); return null }
        // counted before looking at the desktop, so that one of the two always sees the other
        calls.incrementAndGet()
        return try {
            if (DesktopManager.preparing) {
                InstallLog.add(ctx, "provider $method skipped: preparing the desktop")
                null
            } else {
                InstallLog.add(ctx, "provider $method start")
                ctx.contentResolver.call(config, method, null, extras).also { InstallLog.add(ctx, "provider $method done") }
            }
        } catch (e: Exception) {
            InstallLog.add(ctx, "provider $method failed: $e")
            null
        } finally {
            calls.decrementAndGet()
        }
    }

    private fun themeExtras() = Bundle().apply { putString("theme", Cfg.guiTheme) }

    /** Gives the keyboard the desktop theme, if the user asked for it. Both apps use the same theme ids. */
    fun syncTheme(ctx: Context) {
        if (!Cfg.guiThemeKeyboard || installing || DesktopManager.preparing || !isInstalled(ctx)) return
        val app = ctx.applicationContext
        Thread { call(app, "set", themeExtras()) }.start()
    }

    fun build(act: Activity, ui: Ui, launch: (Intent, Int) -> Unit): View {
        val p = ui.page()
        ui.header(p, "KyaniteKeyboard", 0)
        if (installing) {
            ui.note(p, "The installer is open. Come back here when it finishes.")
            ui.button(p, "Refresh status") { installing = false; redraw(p, act, ui, launch) }
            return p
        }
        if (DesktopManager.preparing) {
            ui.note(p, BUSY)
            ui.button(p, "Refresh status") { redraw(p, act, ui, launch) }
            return p
        }
        val version = installedVersion(act)
        InstallLog.add(act, "keyboard tab, installed=${version ?: "no"}")
        if (version == null) {
            ui.note(p, "A separate keyboard app with no permissions. It can be used in any app.")
            ui.button(p, "Download and install") { install(act, ui, launch) }
            return p
        }
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        ui.note(box, "Loading…")
        p.addView(box)
        Thread {
            if (Cfg.guiThemeKeyboard) call(act, "set", themeExtras()) // installed or changed after the box was ticked
            val s = call(act, "get")
            act.runOnUiThread { box.removeAllViews(); fill(box, s, act, ui, launch) }
        }.start()
        return p
    }

    private fun redraw(p: LinearLayout, act: Activity, ui: Ui, launch: (Intent, Int) -> Unit) {
        val parent = p.parent as? android.view.ViewGroup ?: return
        parent.removeAllViews()
        parent.addView(build(act, ui, launch))
    }

    private fun fill(p: LinearLayout, s: Bundle?, act: Activity, ui: Ui, launch: (Intent, Int) -> Unit) {
        fun set(put: Bundle.() -> Unit) {
            if (desktopBusy(act, ui)) return
            val extras = Bundle().apply(put)
            Thread { call(act, "set", extras) }.start()
        }
        if (s == null) {
            ui.note(p, "The keyboard did not answer. Open it once and come back.")
        } else {
            ui.note(p, when {
                s.getBoolean("selected") -> "It is your current keyboard."
                s.getBoolean("enabled") -> "Enabled, but another keyboard is selected."
                else -> "Not enabled in Android yet."
            })
        }
        ui.button(p, "Enable or disable in Android") {
            if (!desktopBusy(act, ui)) launch(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS), 0)
        }
        ui.button(p, "Choose default keyboard") {
            if (!desktopBusy(act, ui)) (act.getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
        }
        if (s != null) {
            ui.header(p, "Layout")
            ui.radios(p, listOf("Hacker's Keyboard", "Gboard"), if (s.getBoolean("gboard")) 1 else 0) { i -> set { putBoolean("gboard", i == 1) } }
            ui.header(p, "Theme")
            if (Cfg.guiThemeKeyboard) {
                ui.note(p, "The theme follows the desktop theme (Settings > Desktop).")
            } else {
                val ids = s.getStringArray("themeIds") ?: emptyArray()
                val names = s.getStringArray("themeNames") ?: emptyArray()
                ui.spinner(p, names.toList(), ids.indexOf(s.getString("theme")).coerceAtLeast(0)) { i -> set { putString("theme", ids[i]) } }
            }
            ui.check(p, "Show special keys", s.getBoolean("extra")) { v -> set { putBoolean("extra", v) } }
            ui.check(p, "Vibrate on key press", s.getBoolean("vibrate")) { v -> set { putBoolean("vibrate", v) } }
        }
        p.addView(EditText(act).apply {
            hint = L.t("Try it here")
            setOnTouchListener { _, e -> e.action == MotionEvent.ACTION_DOWN && desktopBusy(act, ui) }
        })
        ui.button(p, "Check for keyboard updates") { install(act, ui, launch) }
    }

    private fun install(act: Activity, ui: Ui, launch: (Intent, Int) -> Unit) {
        if (desktopBusy(act, ui)) return
        val allowed = Updater.canInstall(act)
        InstallLog.add(act, "install button, canInstall=$allowed")
        // the permission comes first: nothing is downloaded or installed without it
        if (!allowed) {
            ui.confirm("Allow installing the keyboard",
                "Android needs your permission before Kyanite can install the keyboard. On the next screen enable \"Allow from this source\" and press back.",
                "Open Android settings") { launch(Updater.permissionIntent(act), REQ_PERMISSION) }
            return
        }
        download(act, ui, launch)
    }

    fun onResult(act: Activity, ui: Ui, request: Int, result: Int, launch: (Intent, Int) -> Unit) {
        if (request == REQ_PERMISSION) {
            val allowed = Updater.canInstall(act)
            InstallLog.add(act, "back from permission screen, canInstall=$allowed")
            if (allowed) download(act, ui, launch)
        } else if (request == REQ_INSTALL) {
            installing = false
            InstallLog.add(act, "installer closed, result=$result, installed=${installedVersion(act) ?: "no"}")
        }
    }

    private fun download(act: Activity, ui: Ui, launch: (Intent, Int) -> Unit) {
        val current = installedVersion(act)
        var apk: File? = null
        var upToDate = false
        ui.job(if (current == null) "Downloading keyboard" else "Checking for updates", job@{ progress ->
            InstallLog.add(act, "asking for the latest release, installed=${current ?: "no"}")
            val release = JSONObject(Downloader.text(LATEST))
            val tag = release.getString("tag_name")
            InstallLog.add(act, "latest release $tag")
            if (current != null && !Updater.isNewer(tag, current)) {
                upToDate = true
                return@job
            }
            val assets = release.getJSONArray("assets")
            val url = (0 until assets.length()).map { assets.getJSONObject(it) }
                .first { it.getString("name").endsWith(".apk") }.getString("browser_download_url")
            val out = File(File(act.cacheDir, "updates").apply { mkdirs() }, "keyboard.apk")
            progress(0, "Downloading keyboard")
            Downloader.open(url).inputStream.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            progress(100, "Downloading keyboard")
            val info = act.packageManager.getPackageArchiveInfo(out.path, 0)
            InstallLog.add(act, "downloaded ${out.length()} bytes, package=${info?.packageName} version=${info?.versionName}")
            check(info?.packageName == PKG) { "unexpected APK" }
            apk = out
        }, { error ->
            val file = apk
            if (error != null) InstallLog.add(act, "download failed: $error")
            if (error == null && file != null) {
                // checked again: the desktop may have been switched on during the download
                if (!desktopBusy(act, ui)) {
                    installing = true
                    InstallLog.add(act, "opening the installer")
                    // without NEW_TASK, so that Android tells us when the installer closes
                    launch(Updater.installIntent(act, file).apply { flags = Intent.FLAG_GRANT_READ_URI_PERMISSION }, REQ_INSTALL)
                }
            }
            else if (error == null && upToDate) ui.toast(L.f("The keyboard is up to date (%s)", current))
            else ui.toast("Could not download the keyboard")
        })
    }
}
