package io.github.stringmanolo.KyaniteAndroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch

class FwAnswer(val verdict: FwVerdict, val rule: FwRule?)

/**
 * Asks the user. Two kinds of question, both answered by the same window: "allow this connection?" (from proot, see
 * [FirewallEngine]) and "allow this change?" (from the firewall command, see [FirewallCtl]).
 *
 * The question is a small window over whatever is on screen (needs "draw over other apps", which floating mode already
 * uses). A notification with Allow / Deny buttons is shown too, but only if the user ticked "Show notifications" or if
 * the window cannot be shown: there must always be a way to answer, because the program that asked stays paused until
 * somebody does. The first answer wins. [ask] and [confirm] block the calling thread, one question at a time.
 */
class FirewallPrompter(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val askLock = Any()
    @Volatile private var closed = false
    private var counter = 0L

    private class Pending(val id: Long, val label: String, val req: FwRequest?, val title: String, val lines: List<String>, val tag: String = "FIREWALL · COMMAND") {
        val latch = CountDownLatch(1)
        @Volatile var answer: FwAnswer? = null
        var overlay: View? = null
        // what a saved rule pins down (connection questions only)
        var useExe = true
        var useHost = false
        var useIp = true
        var usePort = true
    }

    @Volatile private var pending: Pending? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val p = pending ?: return
            if (i.getLongExtra("id", -1L) != p.id) return
            finish(p, if (i.getBooleanExtra("allow", false)) FwVerdict.ALLOW else FwVerdict.DENY, false)
        }
    }

    init {
        ctx.registerReceiver(receiver, IntentFilter(ACTION))
    }

    /** Blocks until answered. Anything but an explicit answer (shutdown included) is a deny. */
    fun ask(label: String, req: FwRequest): FwAnswer = synchronized(askLock) {
        if (closed) return@synchronized FwAnswer(FwVerdict.DENY, null)
        val p = Pending(++counter, label, req, "", emptyList())
        if (req.exe == "?") p.useExe = false
        // a name says more than an address that belongs to a CDN: when it is known, a saved rule uses it by default
        if (req.hosts.isNotEmpty()) { p.useHost = true; p.useIp = false }
        wait(p)
        p.answer ?: FwAnswer(FwVerdict.DENY, null)
    }

    /** "Allow this change?" for the firewall command. Returns true only if the user allowed it. */
    fun confirm(label: String, title: String, lines: List<String>, tag: String = "FIREWALL · COMMAND"): Boolean = synchronized(askLock) {
        if (closed) return@synchronized false
        val p = Pending(++counter + 1_000_000_000L, label, null, title, lines, tag)
        wait(p)
        p.answer?.verdict == FwVerdict.ALLOW
    }

    private fun wait(p: Pending) {
        pending = p
        main.post { show(p) }
        try { p.latch.await() } catch (_: InterruptedException) {}
        pending = null
        main.post { dismiss(p) }
    }

    fun shutdown() {
        closed = true
        pending?.latch?.countDown()
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    private fun finish(p: Pending, verdict: FwVerdict, remember: Boolean) {
        if (p.latch.count == 0L) return
        val r = p.req
        val rule = if (!remember || r == null) null else FwRule(
            "", "", true, verdict == FwVerdict.ALLOW,
            if (p.useExe) r.exe else "", if (p.useIp) r.ip else "", if (p.usePort) r.port.toString() else "",
            if (p.useHost) r.hosts.firstOrNull() ?: "" else ""
        ).withTitleIfEmpty()
        p.answer = FwAnswer(verdict, rule)
        p.latch.countDown()
    }

    // ---------------------------------------------------------------- UI (main thread)

    private fun show(p: Pending) {
        if (p.latch.count == 0L) return
        var shown = false
        val canOverlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
        if (canOverlay) {
            try { showOverlay(p); shown = true } catch (e: Exception) { Log.w("Firewall", "overlay failed: $e") }
        }
        // the notification is optional, unless it is the only way left to answer
        if (Cfg.fwNotify || !shown) notifyUser(p)
    }

    private fun dismiss(p: Pending) {
        nm.cancel(NOTIF_ID)
        p.overlay?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        p.overlay = null
    }

    private fun exeName(r: FwRequest) = r.exe.substringAfterLast('/').ifEmpty { "?" }

    private fun serviceName(port: Int): String = when (port) {
        53 -> "DNS"; 80 -> "HTTP"; 443 -> "HTTPS"; 22 -> "SSH"; 123 -> "NTP"; 25, 465, 587 -> "SMTP"; 993 -> "IMAPS"
        else -> ""
    }

    @Suppress("DEPRECATION")
    private fun notifyUser(p: Pending) {
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, L.t("Firewall questions"), NotificationManager.IMPORTANCE_HIGH))
        }
        fun action(allow: Boolean): PendingIntent {
            val i = Intent(ACTION).setPackage(ctx.packageName).putExtra("id", p.id).putExtra("allow", allow)
            return PendingIntent.getBroadcast(ctx, if (allow) 1 else 2, i, PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val b: Notification.Builder =
            if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
        val r = p.req
        val title = if (r != null) L.t("Allow this connection?") else L.t(p.title)
        val text = when {
            Cfg.hideNotifContent -> L.t("A program wants to connect.")
            r != null -> "${exeName(r)} → ${r.hosts.firstOrNull() ?: r.ip}:${r.port}"
            else -> p.lines.firstOrNull() ?: ""
        }
        b.setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .addAction(0, L.t("Allow once"), action(true))
            .addAction(0, L.t("Deny once"), action(false))
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH)
        nm.notify(NOTIF_ID, b.build())
    }

    private fun row(label: String, value: String, valueColor: Int = FwUi.TEXT): LinearLayout {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(FwUi.mono(ctx, label.uppercase(), 11f, FwUi.DIM), LinearLayout.LayoutParams(FwUi.dp(ctx, 52), -2))
        row.addView(FwUi.mono(ctx, value, 13f, valueColor), LinearLayout.LayoutParams(0, -2, 1f))
        return row
    }

    @Suppress("DEPRECATION")
    private fun showOverlay(p: Pending) {
        val dp = { v: Int -> FwUi.dp(ctx, v) }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = FwUi.frame(ctx, FwUi.BG, FwUi.LINE, 2)
        }

        // header: what asks, and for which environment
        val head = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        head.addView(FwUi.mono(ctx, "▌" + L.t(if (p.req != null) "FIREWALL" else p.tag), 13f, FwUi.ACCENT, bold = true),
            LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(FwUi.mono(ctx, p.label, 11f, FwUi.DIM))
        root.addView(head)
        root.addView(FwUi.divider(ctx), FwUi.lp(ctx, 8, -1, 1))

        val r = p.req
        if (r != null) buildConnection(root, p, r) else buildConfirm(root, p)

        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        val screen = ctx.resources.displayMetrics.widthPixels
        val width = minOf((screen * 0.94f).toInt(), dp(520))
        val lp = WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.y = dp(56)
        wm.addView(root, lp)
        p.overlay = root
    }

    private fun buildConfirm(root: LinearLayout, p: Pending) {
        root.addView(FwUi.mono(ctx, L.t(p.title), 14f, FwUi.TEXT, bold = true), FwUi.lp(ctx, 8))
        for (line in p.lines) root.addView(FwUi.mono(ctx, line, 12f, FwUi.TEXT), FwUi.lp(ctx, 4))
        root.addView(FwUi.mono(ctx, L.t("A script or program inside this environment asked for this change."), 11f, FwUi.DIM), FwUi.lp(ctx, 8))
        val buttons = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.addView(FwUi.button(ctx, L.t("Allow"), FwUi.OK) { finish(p, FwVerdict.ALLOW, false) }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = FwUi.dp(ctx, 4) })
        buttons.addView(FwUi.button(ctx, L.t("Deny"), FwUi.BAD) { finish(p, FwVerdict.DENY, false) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = FwUi.dp(ctx, 4) })
        root.addView(buttons, FwUi.lp(ctx, 12))
    }

    private fun buildConnection(root: LinearLayout, p: Pending, r: FwRequest) {
        val svc = serviceName(r.port)
        root.addView(row(L.t("prog"), r.exe), FwUi.lp(ctx, 8))
        root.addView(row(L.t("dest"), "${r.ip} : ${r.port}" + if (svc.isNotEmpty()) "  ($svc)" else ""), FwUi.lp(ctx, 3))
        if (r.hosts.isNotEmpty()) {
            val more = if (r.hosts.size > 1) "  (+${r.hosts.size - 1})" else ""
            root.addView(row(L.t("host"), r.hosts[0] + more), FwUi.lp(ctx, 3))
        }
        root.addView(row(L.t("via"), "${r.op} · IPv${r.family} · pid ${r.pid}", FwUi.DIM), FwUi.lp(ctx, 3))
        if (r.cmd.isNotEmpty()) root.addView(row(L.t("cmd"), r.cmd.take(160), FwUi.DIM), FwUi.lp(ctx, 3))
        root.addView(FwUi.divider(ctx), FwUi.lp(ctx, 8, -1, 1))

        // what "save as rule" pins down: each line is a condition of the rule; a cleared one means "anything"
        root.addView(FwUi.mono(ctx, L.t("RULE · what to remember (cleared = any)"), 10f, FwUi.DIM), FwUi.lp(ctx, 8))
        val preview = FwUi.mono(ctx, "", 12f, FwUi.ACCENT)
        val saveRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val allowSave = FwUi.button(ctx, L.t("Allow + rule"), FwUi.OK) { finish(p, FwVerdict.ALLOW, true) }
        val denySave = FwUi.button(ctx, L.t("Deny + rule"), FwUi.BAD) { finish(p, FwVerdict.DENY, true) }

        fun refresh() {
            val exe = if (p.useExe) r.exe else "*"   // the full path is what the saved rule matches
            val where = listOf(if (p.useHost) r.hosts.firstOrNull() ?: "" else "", if (p.useIp) r.ip else "").filter { it.isNotEmpty() }
                .joinToString(" ").ifEmpty { "*" }
            val port = if (p.usePort) r.port.toString() else "*"
            val any = !p.useExe && !p.useHost && !p.useIp && !p.usePort
            preview.text = if (any) L.t("matches EVERYTHING: not allowed as a rule") else "⇒ $exe → $where : $port"
            preview.setTextColor(if (any) FwUi.WARN else FwUi.ACCENT)
            // a rule that matches everything is never created from here (use the rules screen on purpose)
            for (b in listOf(allowSave, denySave)) { b.alpha = if (any) 0.35f else 1f; b.isEnabled = !any }
        }

        if (r.exe == "?") root.addView(row(L.t("program"), L.t("unknown"), FwUi.DIM), FwUi.lp(ctx, 2))
        else root.addView(FwUi.toggle(ctx, L.t("program"), r.exe, p.useExe) { p.useExe = it; refresh() })
        if (r.hosts.isNotEmpty()) root.addView(FwUi.toggle(ctx, L.t("domain"), r.hosts[0], p.useHost) { p.useHost = it; refresh() })
        root.addView(FwUi.toggle(ctx, L.t("address"), r.ip, p.useIp) { p.useIp = it; refresh() })
        root.addView(FwUi.toggle(ctx, L.t("port"), r.port.toString() + if (svc.isNotEmpty()) " ($svc)" else "", p.usePort) { p.usePort = it; refresh() })
        root.addView(preview, FwUi.lp(ctx, 4))
        refresh()
        root.addView(FwUi.divider(ctx), FwUi.lp(ctx, 10, -1, 1))

        root.addView(FwUi.mono(ctx, L.t("THIS ATTEMPT ONLY"), 10f, FwUi.DIM), FwUi.lp(ctx, 8))
        val once = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        once.addView(FwUi.button(ctx, L.t("Allow"), FwUi.OK) { finish(p, FwVerdict.ALLOW, false) }, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = FwUi.dp(ctx, 4) })
        once.addView(FwUi.button(ctx, L.t("Deny"), FwUi.BAD) { finish(p, FwVerdict.DENY, false) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = FwUi.dp(ctx, 4) })
        root.addView(once, FwUi.lp(ctx, 4))

        root.addView(FwUi.mono(ctx, L.t("AND SAVE THE RULE ABOVE"), 10f, FwUi.DIM), FwUi.lp(ctx, 10))
        saveRow.addView(allowSave, LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = FwUi.dp(ctx, 4) })
        saveRow.addView(denySave, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = FwUi.dp(ctx, 4) })
        root.addView(saveRow, FwUi.lp(ctx, 4))
    }

    companion object {
        private const val ACTION = "io.github.stringmanolo.KyaniteAndroid.FW_ANSWER"
        private const val CHANNEL = "firewall"
        private const val NOTIF_ID = 4242
    }
}
