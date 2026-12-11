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

/**
 * The rules of one environment: groups (sections) with titles, in the order they are evaluated (first matching enabled rule
 * wins, groups top to bottom, rules top to bottom). Add, edit, reorder, switch on/off, import and export as JSON.
 */
class FirewallRulesActivity : Activity() {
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
        root.addView(FwUi.mono(this, L.t("Firewall rules") + " · " + envName, 17f, Color.WHITE, bold = true)
            .apply { setPadding(dp(16), dp(14), dp(16), 0) })
        summary = FwUi.mono(this, "", 11f, FwUi.DIM).apply { setPadding(dp(16), dp(2), dp(16), dp(8)) }
        root.addView(summary)

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        fun add(label: String, color: Int, click: () -> Unit) =
            bar.addView(FwUi.button(this, L.t(label), color, click), LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        add("+ Rule", FwUi.OK) { editRule(null, "") }
        add("+ Group", FwUi.ACCENT) { newGroup() }
        add("Import", FwUi.ACCENT) { importRules() }
        add("Export", FwUi.ACCENT) { exportRules() }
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

    // ------------------------------------------------------------------ list

    private fun render() {
        list.removeAllViews()
        val groups = FwRules.groups(scope)
        val total = groups.sumOf { it.rules.size }
        summary.text = L.f("%d rule(s) · the first enabled rule that matches decides", total)
        if (total == 0) {
            list.addView(FwUi.mono(this, L.t("No rules yet. Rules are also created from the questions the firewall asks."), 12f, FwUi.DIM),
                FwUi.lp(this, 16))
        }
        for (g in groups) addGroup(g)
    }

    private fun addGroup(g: FwGroup) {
        val card = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.CARD) }
        val general = g.name.isEmpty()

        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(2), dp(4), dp(2)) }
        head.addView(FwUi.glyph(this, if (g.enabled) "[x]" else "[ ]", FwUi.ACCENT) {
            FwRules.setGroupEnabled(scope, g.name, !g.enabled); render()
        })
        head.addView(FwUi.mono(this, (if (general) L.t("General") else g.name) + "  (${g.rules.size})", 13f, FwUi.ACCENT, bold = true)
            .apply { alpha = if (g.enabled) 1f else 0.5f },
            LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        head.addView(FwUi.glyph(this, "+", FwUi.OK) { editRule(null, g.name) })
        if (!general) {
            head.addView(FwUi.glyph(this, "▲") { FwRules.moveGroup(scope, g.name, -1); render() })
            head.addView(FwUi.glyph(this, "▼") { FwRules.moveGroup(scope, g.name, 1); render() })
            head.addView(FwUi.glyph(this, "✎") { renameGroup(g.name) })
            head.addView(FwUi.glyph(this, "✕", FwUi.BAD) { deleteGroup(g) })
        }
        card.addView(head)
        card.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))
        for (r in g.rules) card.addView(ruleRow(g, r))
        list.addView(card, FwUi.lp(this, 10))
    }

    private fun ruleRow(g: FwGroup, r: FwRule): View {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(4), dp(4), dp(4)) }
        row.alpha = if (r.enabled && g.enabled) 1f else 0.5f
        row.addView(FwUi.glyph(this, if (r.enabled) "[x]" else "[ ]", FwUi.ACCENT) {
            FwRules.update(scope, r.copy(enabled = !r.enabled)); render()
        })

        val center = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; isClickable = true; setOnClickListener { editRule(r, g.name) } }
        val verdict = if (r.allow) "ALLOW" else "DENY"
        val l1 = SpannableStringBuilder(verdict + "  " + r.title)
        l1.setSpan(ForegroundColorSpan(if (r.allow) FwUi.OK else FwUi.BAD), 0, verdict.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        l1.setSpan(StyleSpan(Typeface.BOLD), 0, verdict.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        center.addView(FwUi.mono(this, l1, 12f, FwUi.TEXT))
        if (r.title != r.pattern()) center.addView(FwUi.mono(this, r.pattern(), 11f, FwUi.DIM))
        row.addView(center, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })

        row.addView(FwUi.glyph(this, "▲") { FwRules.move(scope, r.id, -1); render() })
        row.addView(FwUi.glyph(this, "▼") { FwRules.move(scope, r.id, 1); render() })
        row.addView(FwUi.glyph(this, "✕", FwUi.BAD) {
            ui.confirm("Delete the rule", r.title, "Delete") { FwRules.remove(scope, r.id); render() }
        })
        return row
    }

    // ------------------------------------------------------------------ groups

    private fun newGroup() = ui.prompt("New group", "Name") { name ->
        if (!FwRules.addGroup(scope, name.trim())) ui.toast("That name is empty or already used.") else render()
    }

    private fun renameGroup(old: String) = ui.prompt("Rename the group", "Name", old) { name ->
        if (!FwRules.renameGroup(scope, old, name.trim())) ui.toast("That name is empty or already used.") else render()
    }

    private fun deleteGroup(g: FwGroup) =
        ui.confirm("Delete the group", L.f("Delete \"%s\" and its %d rule(s)?", g.name, g.rules.size), "Delete") {
            FwRules.removeGroup(scope, g.name); render()
        }

    // ------------------------------------------------------------------ editor

    private fun field(box: LinearLayout, label: String, hint: String, value: String): EditText {
        box.addView(FwUi.mono(this, label.uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        val e = EditText(this)
        e.setText(value)
        e.hint = hint
        e.setTextColor(FwUi.TEXT)
        e.setHintTextColor(FwUi.DIM)
        e.typeface = Typeface.MONOSPACE
        e.textSize = 13f
        e.setSingleLine(true)
        e.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        e.background = FwUi.frame(this, FwUi.BG, FwUi.LINE)
        e.setPadding(dp(10), dp(8), dp(10), dp(8))
        box.addView(e, FwUi.lp(this, 3))
        return e
    }

    /** Create ([existing] == null) or edit a rule. [group] is where a new rule goes / where the edited one is. */
    private fun editRule(existing: FwRule?, group: String) {
        var allow = existing?.allow ?: true
        var target = group
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(8), dp(18), 0) }

        val title = field(box, L.t("Title"), L.t("e.g. DNS for dig"), existing?.title ?: "")

        box.addView(FwUi.mono(this, L.t("Action").uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val bAllow = FwUi.button(this, L.t("Allow"), FwUi.OK) {}
        val bDeny = FwUi.button(this, L.t("Deny"), FwUi.BAD) {}
        fun styleAction() { bAllow.alpha = if (allow) 1f else 0.3f; bDeny.alpha = if (allow) 0.3f else 1f }
        bAllow.setOnClickListener { allow = true; styleAction() }
        bDeny.setOnClickListener { allow = false; styleAction() }
        styleAction()
        actions.addView(bAllow, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = dp(4) })
        actions.addView(bDeny, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(4) })
        box.addView(actions, FwUi.lp(this, 3))

        val exe = field(box, L.t("Program"), L.t("curl, /usr/bin/*, * = any"), existing?.exe ?: "")
        val host = field(box, L.t("Domain"), L.t("example.com, *.example.com, * = any"), existing?.host ?: "")
        val ip = field(box, L.t("Address"), L.t("93.184.216.34, 10.0.0.0/8, * = any"), existing?.ip ?: "")
        val ports = field(box, L.t("Ports"), L.t("53, 80,443, 8000-9000, * = any"), existing?.ports ?: "")

        box.addView(FwUi.mono(this, L.t("Group").uppercase(), 10f, FwUi.DIM), FwUi.lp(this, 10))
        fun groupLabel(g: String) = (if (g.isEmpty()) L.t("General") else g) + "  ▾"
        val bGroup = FwUi.button(this, groupLabel(target), FwUi.ACCENT) {}
        bGroup.setOnClickListener {
            val names = FwRules.groups(scope).map { it.name }
            ui.choose("Group", names.map { if (it.isEmpty()) L.t("General") else it } + L.t("New group…")) { i ->
                if (i < names.size) { target = names[i]; bGroup.text = groupLabel(target).uppercase() }
                else ui.prompt("New group", "Name") { n ->
                    if (n.isNotBlank()) { FwRules.addGroup(scope, n.trim()); target = n.trim(); bGroup.text = groupLabel(target).uppercase() }
                }
            }
        }
        box.addView(bGroup, FwUi.lp(this, 3))

        box.addView(FwUi.mono(this, L.t("Empty or * means any. The first enabled rule that matches decides, so order matters. A domain only matches if the local DNS (Settings > Firewall > Resolve names) saw it looked up. A rule with only a domain also blocks the name lookup itself."), 11f, FwUi.DIM), FwUi.lp(this, 12))

        val dialog = AlertDialog.Builder(this)
            .setTitle(L.t(if (existing == null) "New rule" else "Edit rule"))
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton(L.t("Save"), null)
            .setNegativeButton(L.t("Cancel"), null)
            .create()
        dialog.show()
        // validate before closing: the dialog stays open on a mistake
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val x = exe.text.toString().trim(); val a = ip.text.toString().trim(); val p = ports.text.toString().trim()
            if (!FwMatch.validIp(a)) { ui.toast("Invalid address: an IP, a CIDR like 10.0.0.0/8, or *"); return@setOnClickListener }
            if (!FwMatch.validPorts(p)) { ui.toast("Invalid ports: like 53, 80,443 or 8000-9000, or *"); return@setOnClickListener }
            val rule = FwRule(existing?.id ?: "", title.text.toString().trim(), existing?.enabled ?: true, allow, x, a, p, host.text.toString().trim())
            if (existing == null) FwRules.add(scope, rule, target)
            else { FwRules.update(scope, rule); if (target != group) FwRules.moveToGroup(scope, existing.id, target) }
            dialog.dismiss()
            render()
        }
    }

    // ------------------------------------------------------------------ import / export

    private fun fileName() = "kyanite-rules-" + FwPaths.safe(envName) + ".json"

    private fun exportRules() {
        expectReturn = true
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json").putExtra(Intent.EXTRA_TITLE, fileName()), REQ_EXPORT)
    }

    private fun importRules() {
        expectReturn = true
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), REQ_IMPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        when (requestCode) {
            REQ_PIN -> {
                pinShowing = false
                if (resultCode == RESULT_OK) { root.visibility = View.VISIBLE; AppLock.touch(); render() } else finish()
            }
            REQ_EXPORT -> if (resultCode == RESULT_OK && uri != null) {
                try {
                    contentResolver.openOutputStream(uri, "wt")?.use { it.write(FwRules.exportJson(scope).toByteArray(Charsets.UTF_8)) }
                    ui.toast("Done")
                } catch (e: Exception) { ui.toast(L.f("Failed: %s", e.message ?: e.javaClass.simpleName)) }
            }
            REQ_IMPORT -> if (resultCode == RESULT_OK && uri != null) {
                val text = try {
                    val b = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: ByteArray(0)
                    if (b.size > (8 shl 20)) null else String(b, Charsets.UTF_8)
                } catch (e: Exception) { null }
                if (text == null) { ui.toast("Cannot read that file."); return }
                ui.choose("Import the rules", listOf("Add them to the current rules", "Replace all the current rules")) { i ->
                    try {
                        val n = FwRules.importJson(scope, text, replace = i == 1)
                        ui.toast(L.f("Imported %d rule(s), skipped %d invalid.", n, FwRules.lastSkipped))
                    } catch (e: Exception) {
                        ui.toast("That is not a valid rules file.")
                    }
                    render()
                }
            }
        }
    }

    companion object {
        const val EXTRA_SCOPE = "scope"
        const val EXTRA_NAME = "name"
        private const val REQ_PIN = 1
        private const val REQ_IMPORT = 2
        private const val REQ_EXPORT = 3
    }
}
