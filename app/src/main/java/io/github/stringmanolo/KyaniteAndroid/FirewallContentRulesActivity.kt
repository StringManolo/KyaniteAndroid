package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.stringmanolo.KyaniteAndroid.net.Cidr
import io.github.stringmanolo.KyaniteAndroid.net.ContentRules

/**
 * Rules about what travels inside HTTP and HTTPS (while "Inspect HTTP and HTTPS traffic" is on): a regular expression looked for in
 * the URL, the headers or the body of requests and / or responses, to note it, block the exchange or replace the text. The
 * first rules in the list run first. Examples: block anything with an AWS key, hide a token before it leaves, mark responses
 * that contain an e-mail address.
 */
class FirewallContentRulesActivity : Activity() {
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
        root.addView(FwUi.mono(this, L.t("Content rules") + " · " + envName, 17f, Color.WHITE, bold = true)
            .apply { setPadding(dp(16), dp(14), dp(16), 0) })
        summary = FwUi.mono(this, "", 11f, FwUi.DIM).apply { setPadding(dp(16), dp(2), dp(16), dp(8)) }
        root.addView(summary)
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        bar.addView(FwUi.button(this, L.t("+ Rule"), FwUi.OK) { editRule(null) },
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
        val rules = FwContentRules.list(scope)
        summary.text = L.f("%d rule(s) · they run in this order, on traffic that goes through the inspection", rules.size)
        if (rules.isEmpty()) {
            list.addView(FwUi.mono(this, L.t("No rules yet. Example: block anything that contains an AWS key, with the pattern AKIA[0-9A-Z]{16}."), 12f, FwUi.DIM), FwUi.lp(this, 16))
        }
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.CARD) }
        for ((i, r) in rules.withIndex()) {
            if (i > 0) card.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
            card.addView(row(r))
        }
        if (rules.isNotEmpty()) list.addView(card, FwUi.lp(this, 10))
    }

    private fun actionName(a: Int) = when (a) { ContentRules.BLOCK -> "BLOCK"; ContentRules.REPLACE -> "REPLACE"; ContentRules.ADDHEADER -> "HEADER"; else -> "NOTE" }
    private fun actionColor(a: Int) = when (a) { ContentRules.BLOCK -> FwUi.BAD; ContentRules.REPLACE -> FwUi.WARN; ContentRules.ADDHEADER -> FwUi.OK; else -> FwUi.ACCENT }

    private fun row(r: FwContentRule): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(4), dp(4)) }
        row.alpha = if (r.enabled) 1f else 0.5f
        row.addView(FwUi.glyph(this, if (r.enabled) "[x]" else "[ ]", FwUi.ACCENT) { FwContentRules.update(scope, r.copy(enabled = !r.enabled)); render() })
        val center = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; setOnClickListener { editRule(r) } }
        val name = actionName(r.action)
        val l1 = SpannableStringBuilder(name + "  " + r.title.ifEmpty { r.pattern })
        l1.setSpan(ForegroundColorSpan(actionColor(r.action)), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        l1.setSpan(StyleSpan(Typeface.BOLD), 0, name.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        center.addView(FwUi.mono(this, l1, 12f, FwUi.TEXT))
        val scopeText = listOf(r.host, r.exe).filter { it.isNotEmpty() }.joinToString(" · ")
        val shown = when (r.action) {
            ContentRules.REPLACE, ContentRules.ADDHEADER -> " → ${r.replacement}"
            ContentRules.BLOCK -> if (r.status > 0 || r.message.isNotEmpty()) " → ${if (r.status > 0) r.status else 403} ${r.message.take(30).replace('\n', ' ')}" else ""
            else -> ""
        }
        center.addView(FwUi.mono(this, "/${r.pattern}/$shown", 11f, FwUi.ACCENT))
        center.addView(FwUi.mono(this, r.summary() + (if (scopeText.isEmpty()) "" else " · $scopeText"), 10f, FwUi.DIM))
        row.addView(center, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        row.addView(FwUi.glyph(this, "▲") { FwContentRules.move(scope, r.id, -1); render() })
        row.addView(FwUi.glyph(this, "▼") { FwContentRules.move(scope, r.id, 1); render() })
        row.addView(FwUi.glyph(this, "✕", FwUi.BAD) { ui.confirm("Delete the rule", r.title.ifEmpty { r.pattern }, "Delete") { FwContentRules.remove(scope, r.id); render() } })
        return row
    }

    private fun field(box: LinearLayout, label: String, hint: String, value: String): EditText {
        box.addView(FwUi.mono(this, label.uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        val e = EditText(this)
        e.setText(value); e.hint = hint
        e.setTextColor(FwUi.TEXT); e.setHintTextColor(FwUi.DIM)
        e.typeface = Typeface.MONOSPACE; e.textSize = 13f; e.setSingleLine(true)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = FwUi.frame(this, FwUi.BG, FwUi.LINE)
        e.setPadding(dp(10), dp(8), dp(10), dp(8))
        box.addView(e, FwUi.lp(this, 3))
        return e
    }

    private fun editRule(existing: FwContentRule?) {
        var request = existing?.request ?: true
        var response = existing?.response ?: false
        var target = existing?.target ?: ContentRules.BODY
        var action = existing?.action ?: ContentRules.NOTE
        var ignoreCase = existing?.ignoreCase ?: true
        var anyType = existing?.anyType ?: false
        var side = existing?.side ?: ContentRules.ANY
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), 0) }

        val title = field(box, L.t("Title"), L.t("e.g. AWS keys"), existing?.title ?: "")
        val pattern = field(box, L.t("Regular expression"), "AKIA[0-9A-Z]{16}", existing?.pattern ?: "")

        box.addView(FwUi.mono(this, L.t("Action").uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bs = listOf(ContentRules.NOTE to FwUi.ACCENT, ContentRules.BLOCK to FwUi.BAD, ContentRules.REPLACE to FwUi.WARN, ContentRules.ADDHEADER to FwUi.OK).map { (a, c) ->
            Pair(a, FwUi.button(this, L.t(actionName(a).lowercase().replaceFirstChar { it.uppercase() }), c) {})
        }
        fun styleActions() { for ((a, b) in bs) b.alpha = if (a == action) 1f else 0.3f }
        for ((a, b) in bs) {
            b.setOnClickListener { action = a; styleActions() }
            actions.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        styleActions()
        box.addView(actions, FwUi.lp(this, 3))
        val replacement = field(box, L.t("Replace with (Replace: $1 = group 1) · or the header to set (Header)"), L.t("text, or  X-Frame-Options: DENY"), existing?.replacement ?: "")
        val status = field(box, L.t("Answer of a Block: status"), "403", existing?.status?.takeIf { it > 0 }?.toString() ?: "")
        val message = field(box, L.t("Answer of a Block: text"), L.t("empty = a note from the firewall"), existing?.message ?: "")
        val ctype = field(box, L.t("Answer of a Block: Content-Type"), "text/plain; charset=utf-8", existing?.contentType ?: "")

        box.addView(FwUi.mono(this, L.t("Look in").uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 12))
        box.addView(FwUi.toggle(this, L.t("requests"), "", request) { request = it })
        box.addView(FwUi.toggle(this, L.t("responses"), "", response) { response = it })
        box.addView(FwUi.toggle(this, L.t("url"), "", target and ContentRules.URL != 0) { target = if (it) target or ContentRules.URL else target and ContentRules.URL.inv() })
        box.addView(FwUi.toggle(this, L.t("path"), L.t("(safe against %65tc, .. and //)"), target and ContentRules.PATH != 0) { target = if (it) target or ContentRules.PATH else target and ContentRules.PATH.inv() })
        box.addView(FwUi.toggle(this, L.t("headers"), "", target and ContentRules.HEADERS != 0) { target = if (it) target or ContentRules.HEADERS else target and ContentRules.HEADERS.inv() })
        box.addView(FwUi.toggle(this, L.t("body"), "", target and ContentRules.BODY != 0) { target = if (it) target or ContentRules.BODY else target and ContentRules.BODY.inv() })
        box.addView(FwUi.toggle(this, L.t("ignore case"), "", ignoreCase) { ignoreCase = it })
        box.addView(FwUi.toggle(this, L.t("any body"), L.t("(also binary)"), anyType) { anyType = it })

        box.addView(FwUi.mono(this, L.t("Traffic").uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 12))
        ui.spinner(box, listOf(L.t("Any traffic"), L.t("Only what programs here send out"), L.t("Only what arrives at an incoming port")),
            when (side) { ContentRules.OUTBOUND -> 1; ContentRules.INBOUND -> 2; else -> 0 }) { side = when (it) { 1 -> ContentRules.OUTBOUND; 2 -> ContentRules.INBOUND; else -> ContentRules.ANY } }
        val host = field(box, L.t("Only for these domains"), L.t("*.example.com, empty = any"), existing?.host ?: "")
        val exe = field(box, L.t("Only for this program"), L.t("curl, empty = any"), existing?.exe ?: "")
        val client = field(box, L.t("Only for these clients (incoming traffic)"), "203.0.113.0/24, 10.0.0.5", existing?.client ?: "")
        box.addView(FwUi.mono(this, L.t("A rule that blocks or replaces holds the whole body until it is checked (up to 8 MB; bigger ones pass untouched). A very slow expression is cut off after 0.2 s and skipped."), 11f, FwUi.DIM), FwUi.lp(this, 12))

        val dialog = AlertDialog.Builder(this)
            .setTitle(L.t(if (existing == null) "New content rule" else "Edit content rule"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(L.t("Save"), null)
            .setNegativeButton(L.t("Cancel"), null)
            .create()
        dialog.show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pat = pattern.text.toString()
            if (pat.isEmpty()) { ui.toast("Write a regular expression."); return@setOnClickListener }
            val cerr = Cidr.check(client.text.toString())
            if (cerr != null) { ui.toast(L.f("Clients: %s", cerr)); return@setOnClickListener }
            val err = FwContentRules.check(pat, ignoreCase)
            if (err != null) { ui.toast(L.f("Invalid expression: %s", err)); return@setOnClickListener }
            if (!request && !response) { ui.toast("Choose requests, responses or both."); return@setOnClickListener }
            if (target == 0) { ui.toast("Choose where to look: url, path, headers or body."); return@setOnClickListener }
            val st = status.text.toString().trim().toIntOrNull() ?: 0
            if (status.text.toString().trim().isNotEmpty() && (st < 200 || st > 599)) { ui.toast("The status must be a number from 200 to 599."); return@setOnClickListener }
            if (action == ContentRules.ADDHEADER && !replacement.text.toString().contains(':')) { ui.toast("For Header write the header as  Name: value"); return@setOnClickListener }
            val rule = FwContentRule(existing?.id ?: "", title.text.toString().trim(), existing?.enabled ?: true, request, response,
                target, pat, ignoreCase, action, replacement.text.toString(), host.text.toString().trim(), exe.text.toString().trim(), anyType,
                side, st, message.text.toString(), ctype.text.toString().trim(), client.text.toString().trim())
            if (existing == null) FwContentRules.add(scope, rule) else FwContentRules.update(scope, rule)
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
