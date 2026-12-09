package io.github.stringmanolo.KyaniteAndroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import java.util.concurrent.CountDownLatch

class FwAnswer(val verdict: FwVerdict, val rule: FwRule?)

/**
 * Asks the user "allow this connection?". The question is shown as a small window over whatever is on screen (needs the
 * "draw over other apps" permission, which floating mode already uses) AND as a notification with Allow / Deny buttons, so
 * there is always a way to answer. The first answer wins. [ask] blocks the calling thread until somebody answers: that is
 * what keeps the traced program paused. The notification buttons only give a one-off answer; the window can also save a rule.
 */
class FirewallPrompter(private val ctx: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private class Pending(val req: FwRequest, val label: String) {
        val latch = CountDownLatch(1)
        @Volatile var answer: FwAnswer? = null
        var overlay: View? = null
        var scopeIdx = 0
    }

    @Volatile private var pending: Pending? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            val p = pending ?: return
            if (i.getLongExtra("seq", -1L) != p.req.seq) return
            finish(p, if (i.getBooleanExtra("allow", false)) FwVerdict.ALLOW else FwVerdict.DENY, false)
        }
    }

    init {
        ctx.registerReceiver(receiver, IntentFilter(ACTION))
    }

    /** Blocks until answered. If the prompter is shut down meanwhile the answer is deny. */
    fun ask(label: String, req: FwRequest): FwAnswer {
        val p = Pending(req, label)
        pending = p
        main.post { show(p) }
        try { p.latch.await() } catch (_: InterruptedException) {}
        pending = null
        main.post { dismiss(p) }
        return p.answer ?: FwAnswer(FwVerdict.DENY, null)
    }

    fun shutdown() {
        pending?.latch?.countDown()
        try { ctx.unregisterReceiver(receiver) } catch (_: Exception) {}
    }

    private fun finish(p: Pending, verdict: FwVerdict, remember: Boolean) {
        if (p.latch.count == 0L) return
        val r = p.req
        val rule = if (!remember) null else when (p.scopeIdx) {
            0 -> FwRule(r.exe, r.ip, r.port, verdict == FwVerdict.ALLOW)
            1 -> FwRule(r.exe, r.ip, 0, verdict == FwVerdict.ALLOW)
            else -> FwRule(r.exe, "", 0, verdict == FwVerdict.ALLOW)
        }
        p.answer = FwAnswer(verdict, rule)
        p.latch.countDown()
    }

    // ---------------------------------------------------------------- UI (main thread)

    private fun show(p: Pending) {
        if (p.latch.count == 0L) return
        notifyUser(p)
        val canOverlay = Build.VERSION.SDK_INT < 23 || Settings.canDrawOverlays(ctx)
        if (canOverlay) {
            try { showOverlay(p) } catch (e: Exception) { Log.w("Firewall", "overlay failed: $e") }
        }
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
            val i = Intent(ACTION).setPackage(ctx.packageName).putExtra("seq", p.req.seq).putExtra("allow", allow)
            return PendingIntent.getBroadcast(ctx, if (allow) 1 else 2, i, PendingIntent.FLAG_UPDATE_CURRENT)
        }
        val b: Notification.Builder =
            if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, CHANNEL) else Notification.Builder(ctx)
        val r = p.req
        b.setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setContentTitle(L.t("Allow this connection?"))
            .setContentText(if (Cfg.hideNotifContent) L.t("A program wants to connect.") else "${exeName(r)} → ${r.ip}:${r.port}")
            .setOngoing(true)
            .addAction(0, L.t("Allow once"), action(true))
            .addAction(0, L.t("Deny once"), action(false))
        if (Build.VERSION.SDK_INT < 26) b.setPriority(Notification.PRIORITY_HIGH)
        nm.notify(NOTIF_ID, b.build())
    }

    @Suppress("DEPRECATION")
    private fun showOverlay(p: Pending) {
        val r = p.req
        val bg = Color.parseColor("#161B22")
        val fg = Color.parseColor("#E6EDF3")
        val muted = Color.parseColor("#8B949E")
        fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(12))
            background = GradientDrawable().apply {
                setColor(bg); cornerRadius = dp(12).toFloat(); setStroke(dp(1), Color.parseColor("#30363D"))
            }
        }
        fun text(s: String, size: Float, color: Int, bold: Boolean = false, mono: Boolean = false, top: Int = 0): TextView =
            TextView(ctx).apply {
                this.text = s; textSize = size; setTextColor(color)
                if (bold) setTypeface(typeface, Typeface.BOLD)
                if (mono) typeface = Typeface.MONOSPACE
                setPadding(0, dp(top), 0, 0)
            }

        root.addView(text(L.t("Allow this connection?"), 17f, fg, bold = true))
        root.addView(text(L.f("Environment: %s", p.label), 12f, muted, top = 2))
        root.addView(text(L.t("Program"), 12f, muted, top = 10))
        root.addView(text(r.exe, 14f, fg, mono = true))
        root.addView(text(L.t("Destination"), 12f, muted, top = 8))
        val svc = serviceName(r.port)
        root.addView(text("${r.ip} : ${r.port}" + if (svc.isNotEmpty()) "  ($svc)" else "", 14f, fg, mono = true))
        root.addView(text("${r.op}, IPv${r.family}, pid ${r.pid}" + if (r.cmd.isNotEmpty()) "\n${r.cmd.take(160)}" else "", 11f, muted, top = 6))

        // what an "always" button remembers
        val scopes = ArrayList<String>()
        scopes.add(L.t("Remember: this program → this address and port"))
        scopes.add(L.t("Remember: this program → this address, any port"))
        if (r.exe != "?") scopes.add(L.t("Remember: this program → anywhere"))
        val scopeBtn = text(scopes[0] + "  ▾", 12f, Color.parseColor("#58A6FF"), top = 12)
        scopeBtn.setOnClickListener {
            p.scopeIdx = (p.scopeIdx + 1) % scopes.size
            scopeBtn.text = scopes[p.scopeIdx] + "  ▾"
        }
        root.addView(scopeBtn)

        fun btn(label: String, color: String, allow: Boolean, remember: Boolean): Button = Button(ctx).apply {
            text = label; isAllCaps = false; textSize = 13f; setTextColor(Color.WHITE)
            background = GradientDrawable().apply { setColor(Color.parseColor(color)); cornerRadius = dp(8).toFloat() }
            setOnClickListener { finish(p, if (allow) FwVerdict.ALLOW else FwVerdict.DENY, remember) }
        }
        fun row(vararg b: Button): LinearLayout = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
            for (x in b) addView(x, LinearLayout.LayoutParams(0, dp(44), 1f).apply { setMargins(dp(3), 0, dp(3), 0) })
        }
        root.addView(row(btn(L.t("Allow once"), "#238636", true, false), btn(L.t("Always allow"), "#1F6F2D", true, true)))
        root.addView(row(btn(L.t("Deny once"), "#DA3633", false, false), btn(L.t("Always deny"), "#9E2926", false, true)))

        val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE
        val width = (ctx.resources.displayMetrics.widthPixels * 0.92f).toInt()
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

    companion object {
        private const val ACTION = "io.github.stringmanolo.KyaniteAndroid.FW_ANSWER"
        private const val CHANNEL = "firewall"
        private const val NOTIF_ID = 4242
    }
}
