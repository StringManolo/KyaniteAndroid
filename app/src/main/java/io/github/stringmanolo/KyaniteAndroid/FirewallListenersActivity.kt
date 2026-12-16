package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Ports that Kyanite opens for the servers of an environment (a web server, an API...): what arrives is checked by the content
 * rules (and can be held for editing) and then sent to the server, which listens on a port of its own at 127.0.0.1. With a
 * certificate and key (PEM files inside the environment) the TLS ends in Kyanite and the server behind speaks plain HTTP.
 */
class FirewallListenersActivity : Activity() {
    private lateinit var scope: String
    private lateinit var envName: String
    private lateinit var ui: Ui
    private lateinit var root: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var summary: TextView
    private var pinShowing = false
    private var expectReturn = false

    private fun dp(v: Int) = FwUi.dp(this, v)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        if (Cfg.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        ui = Ui(this)
        scope = intent.getStringExtra(EXTRA_SCOPE) ?: SystemStore.LIVECD_ID
        envName = intent.getStringExtra(EXTRA_NAME) ?: scope

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.BG) }
        root.addView(FwUi.mono(this, L.t("Incoming ports") + " · " + envName, 17f, Color.WHITE, bold = true)
            .apply { setPadding(dp(16), dp(14), dp(16), 0) })
        summary = FwUi.mono(this, "", 11f, FwUi.DIM).apply { setPadding(dp(16), dp(2), dp(16), dp(8)) }
        root.addView(summary)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        bar.addView(FwUi.button(this, L.t("+ Port"), FwUi.OK) { edit(null) },
            LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        root.addView(bar)
        root.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(24)) }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        expectReturn = false
        if (AppLock.isLocked() && !pinShowing) {
            pinShowing = true
            root.visibility = View.INVISIBLE
            startActivityForResult(Intent(this, PinActivity::class.java), REQ_PIN)
        } else if (!pinShowing) {
            AppLock.touch()
            render()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!expectReturn) AppLock.onLeftForeground()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_PIN) {
            pinShowing = false
            if (resultCode == RESULT_OK) { root.visibility = View.VISIBLE; AppLock.touch(); render() } else finish()
        }
    }

    private fun render() {
        list.removeAllViews()
        val items = FwListeners.list(scope)
        summary.text = if (Cfg.fwInbound) L.f("%d port(s) · changes apply at once while the environment runs", items.size)
        else L.t("Off: turn on \"Incoming traffic\" in Settings > Firewall for these ports to open.")
        if (items.isEmpty()) {
            list.addView(FwUi.mono(this, L.t("No ports yet. Example: public port 8080 → your server on port 3000. Then use content rules (\"only incoming\") to block paths such as /etc or to answer with your own text."), 12f, FwUi.DIM), FwUi.lp(this, 16))
        }
        Firewall.notice?.let {
            list.addView(FwUi.mono(this, "✗ $it", 11f, FwUi.BAD), FwUi.lp(this, 8))
        }
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.CARD) }
        for ((i, l) in items.withIndex()) {
            if (i > 0) card.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
            card.addView(row(l))
        }
        if (items.isNotEmpty()) list.addView(card, FwUi.lp(this, 10))
    }

    private fun row(l: FwListener): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(4), dp(4)) }
        row.alpha = if (l.enabled) 1f else 0.5f
        row.addView(FwUi.glyph(this, if (l.enabled) "[x]" else "[ ]", FwUi.ACCENT) { toggle(l) })
        val center = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; setOnClickListener { edit(l) } }
        center.addView(FwUi.mono(this, l.name.ifEmpty { "port ${l.port}" }, 12f, FwUi.TEXT, bold = true))
        center.addView(FwUi.mono(this, l.summary(), 11f, FwUi.ACCENT))
        if (l.bind == "0.0.0.0") center.addView(FwUi.mono(this, L.t("reachable from the network"), 10f, FwUi.WARN))
        if (l.enabled && Cfg.fwInbound) center.addView(FwUi.mono(this, FwNet.urls(l).joinToString("\n"), 10f, FwUi.DIM))
        if (l.allow.isEmpty() && l.bind == "0.0.0.0") center.addView(FwUi.mono(this, L.t("anybody on the network can connect: limit it with \"Allowed clients\""), 10f, FwUi.WARN))
        row.addView(center, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        row.addView(FwUi.glyph(this, "✕", FwUi.BAD) { ui.confirm("Delete the port", l.summary(), "Delete") { FwListeners.remove(scope, l.id); render() } })
        return row
    }

    private fun toggle(l: FwListener) {
        val n = l.copy(enabled = !l.enabled)
        val err = FwListeners.check(scope, n)
        if (err != null) { ui.toast(err); return }
        FwListeners.update(scope, n)
        render()
    }

    private fun field(box: LinearLayout, label: String, hint: String, value: String, number: Boolean = false): EditText {
        box.addView(FwUi.mono(this, label.uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        val e = EditText(this)
        e.setText(value); e.hint = hint
        e.setTextColor(FwUi.TEXT); e.setHintTextColor(FwUi.DIM)
        e.typeface = Typeface.MONOSPACE; e.textSize = 13f; e.setSingleLine(true)
        e.inputType = if (number) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = FwUi.frame(this, FwUi.BG, FwUi.LINE)
        e.setPadding(dp(10), dp(8), dp(10), dp(8))
        box.addView(e, FwUi.lp(this, 3))
        return e
    }

    private fun edit(existing: FwListener?) {
        var allNetworks = (existing?.bind ?: "0.0.0.0") == "0.0.0.0"
        var trust = existing?.trustForwarded ?: false
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), 0) }
        val name = field(box, L.t("Name"), L.t("e.g. web"), existing?.name ?: "")
        val port = field(box, L.t("Public port (1024-65535)"), "8080", existing?.port?.toString() ?: "", true)
        val to = field(box, L.t("Your server listens on port (at 127.0.0.1)"), "3000", existing?.backendPort?.toString() ?: "", true)
        box.addView(FwUi.toggle(this, L.t("network"), L.t("reachable from other devices (0.0.0.0)"), allNetworks) { allNetworks = it })
        val allow = field(box, L.t("Allowed clients (addresses or ranges, empty = anybody)"), "192.168.1.0/24, 10.0.0.5", existing?.allow ?: "")
        val cert = field(box, L.t("TLS: certificate file inside the environment (empty = no TLS)"), "/etc/letsencrypt/live/example.org/fullchain.pem", existing?.certPath ?: "")
        val key = field(box, L.t("TLS: key file inside the environment"), "/etc/letsencrypt/live/example.org/privkey.pem", existing?.keyPath ?: "")
        box.addView(FwUi.toggle(this, L.t("proxy"), L.t("I am behind another proxy: keep its X-Forwarded-For"), trust) { trust = it })
        box.addView(FwUi.mono(this, L.t("Your server must NOT also listen on the public port. With TLS here, your server receives plain HTTP and is told the original client in X-Forwarded-For / -Proto / -Host. Keys must be unencrypted PEM (RSA or EC)."), 11f, FwUi.DIM), FwUi.lp(this, 12))

        val dialog = AlertDialog.Builder(this)
            .setTitle(L.t(if (existing == null) "New incoming port" else "Edit incoming port"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(L.t("Save"), null)
            .setNegativeButton(L.t("Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val l = FwListener(existing?.id ?: "", name.text.toString().trim(), existing?.enabled ?: true,
                if (allNetworks) "0.0.0.0" else "127.0.0.1", port.text.toString().toIntOrNull() ?: 0, to.text.toString().toIntOrNull() ?: 0,
                cert.text.toString().trim(), key.text.toString().trim(), trust, allow.text.toString().trim())
            val err = FwListeners.check(scope, l)
            if (err != null) { ui.toast(err); return@setOnClickListener }
            if (existing == null) FwListeners.add(scope, l) else FwListeners.update(scope, l)
            dialog.dismiss()
            render()
        }
    }

    companion object {
        const val EXTRA_SCOPE = "scope"
        const val EXTRA_NAME = "name"
        private const val REQ_PIN = 1
    }
}
