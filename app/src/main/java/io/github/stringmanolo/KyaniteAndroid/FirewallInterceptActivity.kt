package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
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
import io.github.stringmanolo.KyaniteAndroid.net.Intercept

/**
 * The messages held for editing (Settings > Firewall > "Offer to edit traffic live"): pick one, change the raw HTTP text if you
 * want (first line, headers, an empty line, the body), then Forward it, or Drop it with an answer of your own. The connection
 * of the program (or of the client of your server) waits meanwhile; an unanswered message is refused after the time set in
 * Settings.
 */
class FirewallInterceptActivity : Activity() {
    private lateinit var ui: Ui
    private lateinit var root: LinearLayout
    private lateinit var queue: LinearLayout
    private lateinit var editorBox: LinearLayout
    private lateinit var status: TextView
    private var selected = -1L
    private var editor: EditText? = null
    private val drafts = HashMap<Long, String>()
    private var pinShowing = false
    private var expectReturn = false

    private fun dp(v: Int) = FwUi.dp(this, v)

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        if (Cfg.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        ui = Ui(this)
        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.BG) }
        root.addView(FwUi.mono(this, L.t("Edit traffic live"), 17f, Color.WHITE, bold = true).apply { setPadding(dp(16), dp(14), dp(16), 0) })
        status = FwUi.mono(this, "", 11f, FwUi.DIM).apply { setPadding(dp(16), dp(2), dp(16), dp(8)) }
        root.addView(status)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        bar.addView(FwUi.button(this, L.t("Forward all"), FwUi.OK) { Firewall.intercept()?.forwardAll() },
            LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        bar.addView(FwUi.button(this, L.t("Stop offering"), FwUi.WARN) {
            Cfg.fwIntercept = false
            Firewall.reloadIntercept()      // also lets everything that is held go on
            render()
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        root.addView(bar)
        root.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
        queue = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(4), dp(12), dp(4)) }
        root.addView(ScrollView(this).apply { addView(queue) }, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
        editorBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(8), dp(12), dp(8)) }
        root.addView(editorBox, LinearLayout.LayoutParams(-1, 0, 2f))
        setContentView(root)
    }

    override fun onResume() {
        super.onResume()
        expectReturn = false
        FwInterceptUi.visible = true
        FwInterceptUi.onChange = { runOnUiThread { render() } }
        if (AppLock.isLocked() && !pinShowing) {
            pinShowing = true
            root.visibility = View.INVISIBLE
            startActivityForResult(Intent(this, PinActivity::class.java), REQ_PIN)
        } else if (!pinShowing) {
            AppLock.touch()
            render()
        }
    }

    override fun onPause() {
        super.onPause()
        FwInterceptUi.visible = false
        FwInterceptUi.onChange = null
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
        val ic = Firewall.intercept()
        val held = ic?.held()?.filter { it.decision() == Intercept.WAITING } ?: emptyList()
        status.text = when {
            ic == null -> L.t("No session is running with inspection or incoming ports.")
            !Cfg.fwIntercept -> L.t("Live editing is off (Settings > Firewall).")
            held.isEmpty() -> L.t("Waiting for traffic… nothing is held.")
            else -> L.f("%d held · unanswered messages are refused after %d s", held.size, Cfg.fwInterceptTimeout)
        }
        queue.removeAllViews()
        for (h in held) {
            val row = FwUi.mono(this, (if (h.request) "REQ  " else "RESP ") + h.title(), 12f, if (h.id == selected) FwUi.ACCENT else FwUi.TEXT)
            row.setPadding(dp(4), dp(8), dp(4), dp(8))
            row.isClickable = true
            row.setOnClickListener { remember(); selected = h.id; render() }
            queue.addView(row)
        }
        if (held.none { it.id == selected }) selected = held.firstOrNull()?.id ?: -1L
        val cur = held.firstOrNull { it.id == selected }
        // do not rebuild the editor while it is being typed in: only when the message shown changes
        if (cur == null) { editorBox.removeAllViews(); editor = null; return }
        if (editor != null && editor!!.tag == cur.id) return
        editorBox.removeAllViews()
        val e = EditText(this)
        e.tag = cur.id
        e.setText(drafts[cur.id] ?: cur.raw)
        e.setTextColor(FwUi.TEXT); e.typeface = Typeface.MONOSPACE; e.textSize = 12f
        e.gravity = Gravity.TOP or Gravity.START
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.setHorizontallyScrolling(true)
        e.background = FwUi.frame(this, FwUi.BG, FwUi.LINE)
        e.setPadding(dp(8), dp(8), dp(8), dp(8))
        editor = e
        editorBox.addView(e, LinearLayout.LayoutParams(-1, 0, 1f))
        if (!cur.bodyIncluded) editorBox.addView(FwUi.mono(this, L.t("The body is not shown (binary or too big): it goes on unchanged."), 10f, FwUi.DIM), FwUi.lp(this, 4))
        val buttons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(FwUi.button(this, L.t("Forward"), FwUi.OK) { forward(cur) }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) })
        buttons.addView(FwUi.button(this, L.t("Drop…"), FwUi.BAD) { drop(cur) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        editorBox.addView(buttons, FwUi.lp(this, 6))
    }

    private fun remember() { editor?.let { e -> (e.tag as? Long)?.let { drafts[it] = e.text.toString() } } }

    private fun forward(h: Intercept.Held) {
        val text = editor?.text?.toString() ?: h.raw
        val err = Intercept.validate(text, h.request)
        if (err != null) { ui.toast(L.f("Cannot send this: %s", err)); return }
        drafts.remove(h.id); editor = null
        Firewall.intercept()?.forward(h.id, text)
    }

    private fun drop(h: Intercept.Held) {
        ui.prompt("Answer instead (status and text)", "403 Blocked", "403 Blocked by Kyanite firewall") { v ->
            val t = v.trim()
            val code = t.substringBefore(' ').toIntOrNull()
            if (code == null || code < 200 || code > 599) { ui.toast("Start with a status from 200 to 599, e.g. 404 Not found"); return@prompt }
            drafts.remove(h.id); editor = null
            Firewall.intercept()?.drop(h.id, code, t.substringAfter(' ', "").ifEmpty { "Dropped by the user (Kyanite firewall).\n" })
        }
    }

    companion object { private const val REQ_PIN = 1 }
}
