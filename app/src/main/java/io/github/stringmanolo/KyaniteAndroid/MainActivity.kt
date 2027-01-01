package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.text.InputType
import android.view.ContextMenu
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView

class MainActivity : Activity(), TerminalService.Listener, DesktopManager.Presenter {

    override fun attachBaseContext(base: Context) { super.attachBaseContext(L.wrap(base)) }

    private lateinit var rootView: View
    private lateinit var terminalView: TerminalView
    private lateinit var extraKeys: ExtraKeysView
    private lateinit var installPanel: View
    private lateinit var installStatus: TextView
    private lateinit var installProgress: ProgressBar
    private lateinit var panelAction: Button
    private lateinit var panelAction2: Button
    private lateinit var btnSettings: TextView

    private var service: TerminalService? = null
    private var bound = false
    private var promptedFirstRun = false
    private var waitingOverlay = false
    private var pinShowing = false
    private var expectReturn = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        applySecure()
        setContentView(R.layout.activity_main)
        rootView = findViewById(R.id.root)
        terminalView = findViewById(R.id.terminal_view)
        extraKeys = findViewById(R.id.extra_keys)
        installPanel = findViewById(R.id.install_panel)
        installStatus = findViewById(R.id.install_status)
        installProgress = findViewById(R.id.install_progress)
        panelAction = findViewById(R.id.btn_panel_action)
        panelAction2 = findViewById(R.id.btn_panel_action2)
        btnSettings = findViewById(R.id.btn_settings)
        btnSettings.setOnClickListener { openSettings() }

        terminalView.setTerminalViewClient(TermViewClient({ extraKeys }, { showKeyboard() }, { d -> service?.changeFont(d) }))
        // The "More" entry of the selection toolbar (Copy / Paste / More) opens this context menu
        registerForContextMenu(terminalView)
        extraKeys.sessionProvider = { service?.session }
        applyAppearance(AppConfig.load(this)) // must run before a session is attached
        findViewById<View>(android.R.id.content).viewTreeObserver.addOnGlobalLayoutListener { fitScreen() }

        val i = Intent(this, TerminalService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
        bound = bindService(i, connection, Context.BIND_AUTO_CREATE)
    }

    /** As the terminal of KyaniteLauncher, this screen is home: Back closes the keyboard but does not leave it. */
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(terminalView.windowToken, 0)
        if (!isLauncherTerminal()) super.onBackPressed()
    }

    private fun isLauncherTerminal(): Boolean {
        // without a running session Back keeps working, so a broken system never traps anybody
        if (service?.session == null) return false
        val home = packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            ?.activityInfo?.packageName ?: return false
        if (!home.startsWith("io.github.stringmanolo.KyaniteLauncher")) return false
        return runCatching {
            contentResolver.call(android.net.Uri.parse("content://$home.control"), "mode", null, null)?.getString("out") == "terminal"
        }.getOrDefault(false)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyStatusBar()
    }

    @Suppress("DEPRECATION")
    private fun applyStatusBar() {
        window.decorView.systemUiVisibility =
            if (Cfg.hideStatusBar) View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY else 0
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = if (Cfg.hideStatusBar) android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                else android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        }
    }

    /** A full screen window is not resized for the keyboard: pad what it covers, and the camera notch. */
    private fun fitScreen() {
        val content = findViewById<View>(android.R.id.content)
        var top = 0
        var bottom = 0
        if (Cfg.hideStatusBar) {
            val frame = android.graphics.Rect().also { content.getWindowVisibleDisplayFrame(it) }
            val at = IntArray(2).also { content.getLocationOnScreen(it) }
            val covered = at[1] + content.height - frame.bottom
            if (covered > content.height * 0.15f) bottom = covered
            if (Build.VERSION.SDK_INT >= 28) top = content.rootWindowInsets?.displayCutout?.safeInsetTop ?: 0
        }
        if (content.paddingTop != top || content.paddingBottom != bottom) content.setPadding(0, top, 0, bottom)
    }

    override fun onResume() {
        super.onResume()
        applyStatusBar()
        DesktopManager.register("terminal-activity", this)
        extraKeys.refreshVisibility()
        expectReturn = false
        terminalView.onScreenUpdated()
        if (AppLock.isLocked()) {
            requestPin()
        } else {
            AppLock.touch()
            if (waitingOverlay && Settings.canDrawOverlays(this)) {
                waitingOverlay = false
                service?.present(true)
            }
        }
    }

    override fun onStop() {
        super.onStop()
        if (!expectReturn && !pinShowing) AppLock.onLeftForeground()
    }

    // ---- desktop mode "normal": this window shows the desktop instead of the terminal until the GUI is switched off
    private var desktopLayer: FrameLayout? = null
    private var desktopHost: X11Host? = null

    override fun showDesktop(): Boolean {
        if (desktopHost != null) return true
        val layer = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        findViewById<ViewGroup>(android.R.id.content).addView(
            layer, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )
        val h = DesktopManager.createHost(this) { Cfg.guiEnabled = false; DesktopManager.apply(this, false) }
        desktopLayer = layer
        desktopHost = h
        layer.addView(h.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        h.view.post { DesktopManager.attached(h); h.client.lorieView?.requestFocus() }
        return true
    }

    override fun hideDesktop() {
        desktopHost?.let { DesktopManager.releaseHost(it) }
        desktopHost = null
        desktopLayer?.let { (it.parent as? ViewGroup)?.removeView(it) }
        desktopLayer = null
    }

    override fun hasDesktop() = desktopHost != null

    override fun onDestroy() {
        DesktopManager.unregister("terminal-activity", this)
        hideDesktop()
        service?.let { if (it.listener === this) it.listener = null }
        if (isFinishing) service?.stopIfIdle()
        if (bound) { unbindService(connection); bound = false }
        super.onDestroy()
    }

    private fun applySecure() {
        if (Cfg.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    // ------------------------------------------------------------------ "More" menu of the text selection

    override fun onCreateContextMenu(menu: ContextMenu, v: View, info: ContextMenu.ContextMenuInfo?) {
        if (v === terminalView) menu.add(Menu.NONE, MENU_COPY_ALL, Menu.NONE, L.t("Copy full terminal"))
    }

    override fun onContextItemSelected(item: MenuItem): Boolean {
        if (item.itemId == MENU_COPY_ALL) {
            TerminalActions.copyFullTerminal(this, service?.session)
            return true
        }
        return super.onContextItemSelected(item)
    }

    // ------------------------------------------------------------------ PIN

    private fun requestPin() {
        if (pinShowing) return
        pinShowing = true
        rootView.visibility = View.INVISIBLE
        startActivityForResult(Intent(this, PinActivity::class.java), REQ_PIN)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PIN) {
            pinShowing = false
            if (resultCode == RESULT_OK) {
                rootView.visibility = View.VISIBLE
                AppLock.touch()
                service?.present(true)
            } else {
                finish()
            }
        }
    }

    // ------------------------------------------------------------------ service

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val s = (binder as TerminalService.LocalBinder).service
            service = s
            s.listener = this@MainActivity
            val cfg = AppConfig.load(this@MainActivity)
            val cur = s.session
            when {
                !cfg.configured && !Cfg.firstRunDone && SystemStore.list().isEmpty() -> {
                    // FIRST RUN ONLY: install the bundled Kyanite as a persistent system and start it, so a new user never has
                    // to find the Systems tab. The flag is set before anything starts: if the user later deletes Kyanite and
                    // opens the app with no system, nothing is installed again (the normal "no system selected" panel shows).
                    Cfg.firstRunDone = true
                    Cfg.firstInstallPending = true
                    val first = cfg.copy(configured = true)
                    first.save(this@MainActivity)
                    showPanel(0, "Installing Kyanite (first run only)…")
                    s.launch(first)
                }
                !cfg.configured -> {
                    // nothing is installed or started before the user chooses
                    showPanel(0, "Welcome. Choose how to start: System, LiveCD or VM.", "Choose environment") { openSettings() }
                    if (!promptedFirstRun) { promptedFirstRun = true; openSettings() }
                }
                s.preparing -> {
                    val p = s.lastProgress
                    showPanel(p?.first ?: 0, p?.second ?: "Preparing…")
                }
                cur != null && cur.isRunning -> s.present(true)
                s.lastError != null -> onFailed(s.lastError!!)
                Cfg.autoLaunchBlocked -> showPanel2(
                    L.t(Cfg.lastEnded.ifEmpty { "The last session failed." }) + "\n\n" + L.t("Not restarting automatically."),
                    "Retry", { retry() }, "Settings", { openSettings() }
                )
                else -> {
                    showPanel(0, "Preparing…")
                    s.launch(cfg)
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName) { service = null }
    }

    private fun openSettings() {
        expectReturn = true
        startActivity(Intent(this, SettingsActivity::class.java))
    }

    private fun attachFullscreen(session: TerminalSession) {
        installPanel.visibility = View.GONE
        terminalView.attachSession(session)
        terminalView.requestFocus()
    }

    private fun showPanel(pct: Int, msg: String, actionLabel: String? = null, action: (() -> Unit)? = null) {
        installPanel.visibility = View.VISIBLE
        installProgress.progress = pct
        installProgress.visibility = if (actionLabel == null) View.VISIBLE else View.GONE
        installStatus.text = L.t(msg)
        if (actionLabel != null && action != null) {
            panelAction.text = L.t(actionLabel)
            panelAction.visibility = View.VISIBLE
            panelAction.setOnClickListener { action() }
        } else {
            panelAction.visibility = View.GONE
        }
        panelAction2.visibility = View.GONE
    }

    /** Panel with two buttons (used when a session ended or failed: the app never closes by itself). */
    private fun showPanel2(msg: String, l1: String, a1: () -> Unit, l2: String, a2: () -> Unit) {
        showPanel(0, msg, l1, a1)
        panelAction2.text = L.t(l2)
        panelAction2.visibility = View.VISIBLE
        panelAction2.setOnClickListener { a2() }
    }

    private fun retry() {
        Cfg.autoLaunchBlocked = false
        showPanel(0, "Preparing…")
        service?.launch(AppConfig.load(this))
    }

    private fun applyAppearance(cfg: AppConfig) {
        val th = Themes.byId(cfg.themeId)
        rootView.setBackgroundColor(th.bgInt)
        installPanel.setBackgroundColor(th.bgInt)
        installStatus.setTextColor(th.fgInt)
        btnSettings.setTextColor(th.fgInt)
        window.statusBarColor = th.bgInt
        extraKeys.applyTheme(th.bgInt, th.fgInt)
        terminalView.setTextSize((cfg.fontSp * resources.displayMetrics.scaledDensity).toInt())
        terminalView.setTypeface(
            if (cfg.fontBold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
        )
        applySecure()
        terminalView.onScreenUpdated()
    }

    private fun showKeyboard() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(terminalView, InputMethodManager.SHOW_IMPLICIT)
    }

    // ---- TerminalService.Listener (always called on the main thread) ----
    override fun onProgress(percent: Int, message: String) = showPanel(percent, message)
    override fun onSessionReady(session: TerminalSession) = attachFullscreen(session)
    override fun onFloatingShown() { finish() }
    override fun onNeedUnlock() = requestPin()
    override fun onNeedOverlayPermission() {
        waitingOverlay = true
        showPanel(
            0,
            "Floating window mode needs the \"Display over other apps\" permission.",
            "Grant permission"
        ) {
            expectReturn = true
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        }
    }
    override fun onNeedPassphrase() {
        showPanel(0, "This system is encrypted. Enter your passphrase to unlock it.", "Enter passphrase") { askPassphrase() }
        askPassphrase()
    }

    private fun askPassphrase() {
        val e = EditText(this)
        e.hint = L.t("Passphrase")
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        AlertDialog.Builder(this).setTitle(L.t("Unlock encryption key")).setView(e)
            .setPositiveButton(L.t("Unlock")) { _, _ ->
                if (KeyManager.unlock(e.text.toString().toCharArray())) {
                    showPanel(0, "Preparing…")
                    service?.launch(AppConfig.load(this))
                } else {
                    Toast.makeText(this, L.t("Wrong passphrase"), Toast.LENGTH_LONG).show()
                    askPassphrase()
                }
            }.setNegativeButton(L.t("Cancel"), null).show()
    }

    override fun onFailed(message: String) {
        showPanel2(L.f("Could not start:\n%s", L.t(message)), "Retry", { retry() }, "Settings", { openSettings() })
    }
    override fun onScreenChanged() { terminalView.onScreenUpdated() }
    override fun onColorsChanged() { terminalView.invalidate() }
    override fun onSessionEnded(message: String) {
        showPanel2(L.t(message) + "\n\n" + L.t("The app stays open so you can restart or change the environment."),
            "Restart", { retry() }, "Settings", { openSettings() })
    }
    override fun onExitRequested() { finish() }
    override fun onAppearanceChanged(cfg: AppConfig) = applyAppearance(cfg)

    companion object {
        private const val REQ_PIN = 11
        private const val MENU_COPY_ALL = 21
    }
}
