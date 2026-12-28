package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import org.json.JSONObject
import java.io.File

/** Settings > Keyboard: downloads KyaniteKeyboard and manages its settings through its ConfigProvider. */
object KeyboardTab {
    private const val PKG = "io.github.stringmanolo.KyaniteKeyboard"
    private const val LATEST = "https://api.github.com/repos/StringManolo/KyaniteKeyboard/releases/latest"
    private val config = Uri.parse("content://$PKG.config")

    private fun installedVersion(ctx: Context): String? =
        try { ctx.packageManager.getPackageInfo(PKG, 0).versionName } catch (_: Exception) { null }

    fun isInstalled(ctx: Context) = installedVersion(ctx) != null

    /** Gives the keyboard the desktop theme, if the user asked for it. Both apps use the same theme ids. */
    fun syncTheme(ctx: Context) {
        if (!Cfg.guiThemeKeyboard || !isInstalled(ctx)) return
        try {
            ctx.contentResolver.call(config, "set", null, Bundle().apply { putString("theme", Cfg.guiTheme) })
        } catch (_: Exception) { }
    }

    fun build(act: Activity, ui: Ui, leaving: () -> Unit): View {
        val p = ui.page()
        ui.header(p, "KyaniteKeyboard", 0)
        if (!isInstalled(act)) {
            ui.note(p, "A separate keyboard app with no permissions. It can be used in any app.")
            ui.button(p, "Download and install") { install(act, ui, leaving) }
            return p
        }
        fun call(method: String, extras: Bundle? = null): Bundle? =
            try { act.contentResolver.call(config, method, null, extras) } catch (_: Exception) { null }
        fun set(fill: Bundle.() -> Unit) { call("set", Bundle().apply(fill)) }

        syncTheme(act) // the keyboard may have been installed or changed after the box was ticked
        val s = call("get")
        if (s == null) {
            ui.note(p, "The keyboard did not answer. Open it once and come back.")
        } else {
            ui.note(p, when {
                s.getBoolean("selected") -> "It is your current keyboard."
                s.getBoolean("enabled") -> "Enabled, but another keyboard is selected."
                else -> "Not enabled in Android yet."
            })
        }
        ui.button(p, "Enable or disable in Android") { leaving(); act.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) }
        ui.button(p, "Choose default keyboard") {
            (act.getSystemService(Activity.INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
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
        p.addView(EditText(act).apply { hint = L.t("Try it here") })
        ui.button(p, "Check for keyboard updates") { install(act, ui, leaving) }
        return p
    }

    private fun install(act: Activity, ui: Ui, leaving: () -> Unit) {
        if (!Updater.canInstall(act)) { leaving(); act.startActivity(Updater.permissionIntent(act)); return }
        val current = installedVersion(act)
        var apk: File? = null
        var upToDate = false
        ui.job(if (current == null) "Downloading keyboard" else "Checking for updates", job@{ _ ->
            val release = JSONObject(Downloader.text(LATEST))
            if (current != null && !Updater.isNewer(release.getString("tag_name"), current)) {
                upToDate = true
                return@job
            }
            val assets = release.getJSONArray("assets")
            val url = (0 until assets.length()).map { assets.getJSONObject(it) }
                .first { it.getString("name").endsWith(".apk") }.getString("browser_download_url")
            val out = File(File(act.cacheDir, "updates").apply { mkdirs() }, "keyboard.apk")
            Downloader.open(url).inputStream.use { i -> out.outputStream().use { o -> i.copyTo(o) } }
            check(act.packageManager.getPackageArchiveInfo(out.path, 0)?.packageName == PKG) { "unexpected APK" }
            apk = out
        }, { error ->
            val file = apk
            if (error == null && file != null) { leaving(); act.startActivity(Updater.installIntent(act, file)) }
            else if (error == null && upToDate) ui.toast(L.f("The keyboard is up to date (%s)", current))
            else ui.toast("Could not download the keyboard")
        })
    }
}
