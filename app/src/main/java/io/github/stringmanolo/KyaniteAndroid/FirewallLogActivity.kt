package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView

/** The connection log of one environment: filter by verdict or text, details per entry, make a rule from an entry, export. */
class FirewallLogActivity : Activity() {
    private lateinit var scope: String
    private lateinit var envName: String
    private lateinit var ui: Ui
    private lateinit var root: LinearLayout
    private lateinit var summary: TextView
    private lateinit var listView: ListView
    private lateinit var empty: TextView
    private val adapter = Adapter()
    private var all: List<FwEntry> = emptyList()
    private var shown: List<FwEntry> = emptyList()
    private var verdictFilter = 0          // 0 all, 1 allow, 2 deny
    private var query = ""
    private var pinShowing = false
    private var expectReturn = false
    private val filterButtons = ArrayList<TextView>()

    private fun dp(v: Int) = FwUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Cfg.secureScreen) window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        ui = Ui(this)
        scope = intent.getStringExtra(EXTRA_SCOPE) ?: SystemStore.LIVECD_ID
        envName = intent.getStringExtra(EXTRA_NAME) ?: scope

        root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(FwUi.BG) }
        root.addView(FwUi.mono(this, L.t("Firewall log") + " · " + envName, 17f, Color.WHITE, bold = true)
            .apply { setPadding(dp(16), dp(14), dp(16), 0) })
        summary = FwUi.mono(this, "", 11f, FwUi.DIM).apply { setPadding(dp(16), dp(2), dp(16), dp(8)) }
        root.addView(summary)

        // verdict filter (segmented) + text filter
        val seg = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(6)) }
        val labels = listOf("All", "Allowed", "Denied")
        val colors = listOf(FwUi.ACCENT, FwUi.OK, FwUi.BAD)
        for (i in labels.indices) {
            val b = FwUi.button(this, L.t(labels[i]), colors[i]) { verdictFilter = i; applyFilter() }
            filterButtons.add(b)
            seg.addView(b, LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        }
        root.addView(seg)
        val search = EditText(this).apply {
            hint = L.t("filter: program, address or port")
            setHintTextColor(FwUi.DIM); setTextColor(FwUi.TEXT)
            typeface = android.graphics.Typeface.MONOSPACE; textSize = 13f; setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            background = FwUi.frame(this@FirewallLogActivity, FwUi.PANEL, FwUi.LINE)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { query = s?.toString()?.trim()?.lowercase() ?: ""; applyFilter() }
                override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
                override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            })
        }
        root.addView(search, LinearLayout.LayoutParams(-1, -2).apply { setMargins(dp(16), 0, dp(16), dp(8)) })

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; setPadding(dp(12), 0, dp(12), dp(8)) }
        fun act(label: String, color: Int, click: () -> Unit) =
            bar.addView(FwUi.button(this, L.t(label), color, click), LinearLayout.LayoutParams(0, -2, 1f).apply { setMargins(dp(4), 0, dp(4), 0) })
        act("Refresh", FwUi.ACCENT) { load() }
        act("Export", FwUi.ACCENT) { export() }
        act("Clear", FwUi.BAD) { ui.confirm("Clear the log", "Delete the connection log of this environment?", "Delete") { FwLog.clear(scope); load() } }
        root.addView(bar)
        root.addView(FwUi.divider(this), FwUi.lp(this, 0, -1, 1))

        listView = ListView(this).apply {
            divider = null
            setBackgroundColor(FwUi.BG)
            this.adapter = this@FirewallLogActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let { details(it) } }
        }
        empty = FwUi.mono(this, "", 12f, FwUi.DIM).apply { setPadding(dp(16), dp(16), dp(16), 0) }
        root.addView(empty)
        root.addView(listView, LinearLayout.LayoutParams(-1, 0, 1f))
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
            load()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!expectReturn) AppLock.onLeftForeground()
    }

    private fun load() {
        summary.text = L.t("Loading…")
        Thread {
            val entries = try { FwLog.entries(scope, MAX_ROWS) } catch (e: Exception) { emptyList() }
            runOnUiThread { all = entries; applyFilter() }
        }.start()
    }

    private fun applyFilter() {
        for ((i, b) in filterButtons.withIndex()) b.alpha = if (i == verdictFilter) 1f else 0.4f
        shown = all.asReversed().filter { e ->
            (verdictFilter == 0 || (verdictFilter == 1) == e.allow) &&
                (query.isEmpty() || e.exe.lowercase().contains(query) || e.ip.contains(query) || e.port.toString() == query ||
                    e.cmd.lowercase().contains(query) || e.host.lowercase().contains(query))
        }
        adapter.notifyDataSetChanged()
        summary.text = L.f("%d of %d entries · newest first", shown.size, all.size)
        empty.text = when {
            shown.isNotEmpty() -> ""
            all.isNotEmpty() -> L.t("Nothing matches the filter.")
            !Cfg.fwLog -> L.t("The log is off. Turn on \"Save a log of the connections\" in Settings > Firewall.")
            else -> L.t("The log is empty.")
        }
        empty.visibility = if (empty.text.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ rows

    private fun serviceName(port: Int): String = when (port) {
        53 -> "DNS"; 80 -> "HTTP"; 443 -> "HTTPS"; 22 -> "SSH"; 123 -> "NTP"; 25, 465, 587 -> "SMTP"; 993 -> "IMAPS"
        else -> ""
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = shown.size
        override fun getItem(position: Int) = shown[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val e = shown[position]
            val color = if (e.allow) FwUi.OK else FwUi.BAD
            val row = LinearLayout(this@FirewallLogActivity).apply { orientation = LinearLayout.HORIZONTAL }
            row.addView(View(this@FirewallLogActivity).apply { setBackgroundColor(color) }, LinearLayout.LayoutParams(dp(3), -1))

            val col = LinearLayout(this@FirewallLogActivity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(9), dp(12), dp(9)) }
            val verdict = if (e.allow) "ALLOW" else "DENY "
            val who = if (e.op == "dns") "DNS" else if (e.op == "note") "INSPECTION" else e.exe.substringAfterLast('/').ifEmpty { "?" }
            val l1 = SpannableStringBuilder(verdict + "  " + who)
            l1.setSpan(ForegroundColorSpan(color), 0, verdict.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            l1.setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, l1.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            col.addView(FwUi.mono(this@FirewallLogActivity, l1, 13f, FwUi.TEXT))
            val svc = serviceName(e.port)
            if (e.op == "dns") {
                col.addView(FwUi.mono(this@FirewallLogActivity, "${e.host}  →  ${e.ip.ifEmpty { "-" }}", 12f, FwUi.TEXT))
            } else if (e.op == "http") {
                col.addView(FwUi.mono(this@FirewallLogActivity, "${e.method} ${e.url}", 12f, FwUi.TEXT))
                col.addView(FwUi.mono(this@FirewallLogActivity, "→ ${e.status}", 12f, if (e.status in 200..399) FwUi.OK else FwUi.WARN))
            } else if (e.op == "note") {
                col.addView(FwUi.mono(this@FirewallLogActivity, e.cmd, 12f, FwUi.WARN))
            } else {
                col.addView(FwUi.mono(this@FirewallLogActivity, "→ ${e.ip} : ${e.port}" + if (svc.isNotEmpty()) "  ($svc)" else "", 12f, FwUi.TEXT))
                if (e.host.isNotEmpty()) col.addView(FwUi.mono(this@FirewallLogActivity, e.host, 12f, FwUi.ACCENT))
            }
            col.addView(FwUi.mono(this@FirewallLogActivity, "${FwLog.fmtTime(e.t)} · ${e.op} · ${e.by}", 10f, FwUi.DIM))
            row.addView(col, LinearLayout.LayoutParams(0, -2, 1f))

            val wrap = LinearLayout(this@FirewallLogActivity).apply { orientation = LinearLayout.VERTICAL }
            wrap.addView(row)
            wrap.addView(FwUi.divider(this@FirewallLogActivity), FwUi.lp(this@FirewallLogActivity, 0, -1, 1))
            return wrap
        }
    }

    // ------------------------------------------------------------------ detail, rule, export

    /** A whole HTTP exchange as text: what was asked, what was answered, what the rules did, and the bodies if they were kept. */
    private fun httpDetails(e: FwEntry): String {
        val j = try { org.json.JSONObject(e.raw) } catch (x: Exception) { return e.raw }
        val sb = StringBuilder()
        sb.append(FwLog.fmtTime(e.t, true)).append("  ").append(if (e.allow) "ALLOW" else "DENY").append("  (").append(e.by).append(")\n")
        sb.append(e.exe).append("  pid ").append(e.pid).append("\n\n")
        sb.append(e.method).append(' ').append(e.url).append("\n→ ").append(e.status).append("\n")
        j.optJSONArray("notes")?.let { a -> for (i in 0 until a.length()) sb.append("• ").append(a.getString(i)).append('\n') }
        if (j.has("error")) sb.append("error: ").append(j.getString("error")).append('\n')
        sb.append("\n--- request headers\n").append(j.optString("reqHeaders"))
        if (j.has("reqBody")) sb.append("\n--- request body").append(if (j.optString("reqEnc").isNotEmpty()) " (was ${j.optString("reqEnc")})" else "").append('\n').append(j.optString("reqBody")).append('\n')
        sb.append("\n--- response headers\n").append(j.optString("respHeaders"))
        if (j.has("respBody")) sb.append("\n--- response body").append(if (j.optString("respEnc").isNotEmpty()) " (was ${j.optString("respEnc")})" else "").append('\n').append(j.optString("respBody")).append('\n')
        return sb.toString()
    }

    private fun details(e: FwEntry) {
        if (e.op == "http") {
            val tv = TextView(this).apply {
                text = httpDetails(e)
                typeface = android.graphics.Typeface.MONOSPACE; textSize = 11f; setTextColor(FwUi.TEXT)
                setTextIsSelectable(true); setPadding(dp(16), dp(12), dp(16), dp(4))
            }
            AlertDialog.Builder(this).setTitle("${e.method} ${e.host}").setView(ScrollView(this).apply { addView(tv) })
                .setNeutralButton(L.t("Close"), null).show()
            return
        }
        val body = TextView(this).apply {
            text = L.t("time") + "     " + FwLog.fmtTime(e.t, true) + "\n" +
                L.t("verdict") + "  " + (if (e.allow) "ALLOW" else "DENY") + "  (" + e.by + ")\n" +
                L.t("program") + "  " + e.exe + "\n" +
                L.t("dest") + "     " + e.ip + " : " + e.port + (if (e.family != 0) "  IPv" + e.family else "") + "\n" +
                (if (e.host.isNotEmpty()) L.t("host") + "     " + e.host + "\n" else "") +
                L.t("via") + "      " + e.op + " · pid " + e.pid + "\n" +
                (if (e.cmd.isNotEmpty()) L.t("cmd") + "      " + e.cmd else "")
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextColor(FwUi.TEXT)
            setTextIsSelectable(true)
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        val exeName = e.exe.substringAfterLast('/')
        AlertDialog.Builder(this).setTitle(exeName.ifEmpty { "?" }).setView(body)
            .setPositiveButton(L.t("Rule: allow this")) { _, _ -> makeRule(e, true) }
            .setNegativeButton(L.t("Rule: deny this")) { _, _ -> makeRule(e, false) }
            .setNeutralButton(L.t("Close"), null)
            .show()
    }

    /** A rule for exactly this program, address and port, in the group "From log". */
    private fun makeRule(e: FwEntry, allow: Boolean) {
        val exe = if (e.exe == "?") "" else e.exe   // full path, like the rules made from the questions
        // a lookup entry becomes a rule about the domain (it also blocks the lookup); a connection one about program + address + port
        val rule = if (e.op == "dns") FwRule("", "", true, allow, "", "", "", e.host)
        else FwRule("", "", true, allow, exe, e.ip, e.port.toString())
        val r = FwRules.add(scope, rule, "From log", top = true)
        ui.toast(L.f("Rule created: %s", r.pattern()))
    }

    private fun export() {
        expectReturn = true
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json").putExtra(Intent.EXTRA_TITLE, "kyanite-firewall-log-" + FwPaths.safe(envName) + ".jsonl"), REQ_EXPORT)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            REQ_PIN -> {
                pinShowing = false
                if (resultCode == RESULT_OK) { root.visibility = View.VISIBLE; AppLock.touch(); load() } else finish()
            }
            REQ_EXPORT -> {
                val uri = data?.data
                if (resultCode == RESULT_OK && uri != null) {
                    Thread {
                        val msg = try {
                            val text = FwLog.plainText(scope)
                            contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
                            "Done"
                        } catch (ex: Exception) { L.f("Failed: %s", ex.message ?: ex.javaClass.simpleName) }
                        runOnUiThread { ui.toast(msg) }
                    }.start()
                }
            }
        }
    }

    companion object {
        const val EXTRA_SCOPE = "scope"
        const val EXTRA_NAME = "name"
        private const val MAX_ROWS = 2000
        private const val REQ_PIN = 1
        private const val REQ_EXPORT = 2
    }
}
