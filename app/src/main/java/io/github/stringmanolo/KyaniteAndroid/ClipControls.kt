package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.app.Dialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.Window
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs

/** What the user chose in Settings > Desktop > Clipboard. Every trigger is independent. */
object Clip {
    const val MENU = "menu"
    const val COPY = "copy"
    const val PASTE = "paste"
    const val ALL = "all"
    const val SELECT = "select"
    val ACTIONS = listOf(MENU, COPY, PASTE, ALL, SELECT)
    val NAMES = listOf("Open the menu", "Copy", "Paste", "Copy all", "Select text")
    val GESTURES = listOf("", "tap3", "tap4", "tap5", "hold3", "hold4")
    val GESTURE_NAMES = listOf("No gesture", "Tap with 3 fingers", "Tap with 4 fingers", "Tap with 5 fingers",
        "Hold 3 fingers", "Hold 4 fingers")

    var enabled: Boolean
        get() = prefs.getBoolean("clip_on", true)
        set(v) { prefs.edit().putBoolean("clip_on", v).apply() }
    var notify: Boolean
        get() = prefs.getBoolean("clip_notify", false)
        set(v) { prefs.edit().putBoolean("clip_notify", v).apply() }
    /** Largest vertical distance between the fingers, in % of the screen height. */
    var band: Int
        get() = prefs.getInt("clip_band", 33)
        set(v) { prefs.edit().putInt("clip_band", v).apply() }

    fun gesture(a: String) = prefs.getString("clip_g_$a", if (a == MENU) "tap4" else "") ?: ""
    /** "ctrl,alt,shift,keycode" as written by [combo], or "". */
    fun key(a: String) = prefs.getString("clip_k_$a", "") ?: ""

    /** One gesture or shortcut does one thing: assigning it again takes it from the previous action. */
    fun setGesture(a: String, v: String) = assign("clip_g_", a, v, ::gesture)
    fun setKey(a: String, v: String) = assign("clip_k_", a, v, ::key)
    private fun assign(prefix: String, a: String, v: String, get: (String) -> String) {
        val e = prefs.edit()
        if (v.isNotEmpty()) ACTIONS.filter { it != a && get(it) == v }.forEach { e.putString(prefix + it, "") }
        e.putString(prefix + a, v).apply()
    }

    fun combo(e: KeyEvent) = "${e.isCtrlPressed},${e.isAltPressed},${e.isShiftPressed},${e.keyCode}"

    fun label(combo: String): String {
        val p = combo.split(',')
        if (p.size != 4) return L.t("No shortcut")
        return listOfNotNull("Ctrl".takeIf { p[0] == "true" }, "Alt".takeIf { p[1] == "true" }, "Shift".takeIf { p[2] == "true" },
            KeyEvent.keyCodeToString(p[3].toInt()).removePrefix("KEYCODE_")).joinToString("+")
    }

    // ------------------------------------------------------------ actions

    private val main = Handler(Looper.getMainLooper())

    fun run(ctx: Context, host: X11Host, action: String) {
        when {
            action == COPY -> host.chord(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_INSERT)
            // only the focused window may read the Android clipboard
            action == PASTE && host.view.hasWindowFocus() -> paste(ctx, host)
            else -> open(ctx, action)
        }
    }

    fun paste(ctx: Context, host: X11Host) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return
        host.type(item.coerceToText(ctx).toString())
    }

    private fun intent(ctx: Context, action: String) =
        Intent(ctx, ClipActivity::class.java).putExtra("action", action)

    private fun open(ctx: Context, action: String) {
        val i = intent(ctx, action)
        if (ctx !is Activity) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        ctx.startActivity(i)
    }

    fun later(ms: Long, block: () -> Unit) { main.postDelayed(block, ms) }

    // ------------------------------------------------------------ notification

    private const val ID = 4711

    fun showNotification(ctx: Context) {
        if (!enabled || !notify) return hideNotification(ctx)
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("clip", L.t("Clipboard"), NotificationManager.IMPORTANCE_LOW))
        }
        fun pi(code: Int, a: String) = PendingIntent.getActivity(
            ctx, code, intent(ctx, a).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT
        )
        @Suppress("DEPRECATION")
        val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(ctx, "clip") else Notification.Builder(ctx)
        b.setContentTitle(L.t("Clipboard")).setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentIntent(pi(20, MENU)).setOngoing(true)
        @Suppress("DEPRECATION")
        listOf(COPY, PASTE, SELECT).forEachIndexed { i, a ->
            b.addAction(0, L.t(NAMES[ACTIONS.indexOf(a)]), pi(21 + i, a))
        }
        nm.notify(ID, b.build())
    }

    fun hideNotification(ctx: Context) =
        (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(ID)
}

/** Holds the desktop view and watches for the configured gestures and hardware keyboard shortcuts. */
class ClipGestureLayout(ctx: Context, private val host: () -> X11Host) : FrameLayout(ctx) {
    private var captured = false
    private var failed = false
    private var fingers = 0
    private var since = 0L
    private val start = HashMap<Int, Pair<Float, Float>>()
    private var swallowKey = 0
    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop * 3
    private val hold = Runnable { if (!failed) { failed = true; fire("hold$fingers") } }

    private fun fire(gesture: String) {
        Clip.ACTIONS.firstOrNull { Clip.gesture(it) == gesture }?.let { Clip.run(context, host(), it) }
    }

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            captured = false; failed = false; fingers = 0; start.clear()
        }
        val used = if (Clip.enabled) Clip.ACTIONS.map { Clip.gesture(it) }.filter { it.isNotEmpty() } else emptyList()
        if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val i = e.actionIndex
            start[e.getPointerId(i)] = e.getX(i) to e.getY(i)
        }
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && used.isNotEmpty()) {
            val n = e.pointerCount
            if (!captured && n >= used.minOf { it.last() - '0' }) {
                // from here on the desktop must not see these fingers
                captured = true
                val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                super.dispatchTouchEvent(cancel)
                cancel.recycle()
            }
            if (captured) {
                fingers = n
                since = e.eventTime
                removeCallbacks(hold)
                val ys = (0 until n).map { e.getY(it) }
                failed = ys.maxOf { it } - ys.minOf { it } > resources.displayMetrics.heightPixels * Clip.band / 100f
                if (!failed && "hold$n" in used) postDelayed(hold, 500)
            }
        }
        if (!captured) return super.dispatchTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> for (i in 0 until e.pointerCount) {
                val s = start[e.getPointerId(i)] ?: continue
                if (abs(e.getX(i) - s.first) > slop || abs(e.getY(i) - s.second) > slop) { failed = true; removeCallbacks(hold) }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                if (!failed && e.eventTime - since < 400) fire("tap$fingers")
            }
            MotionEvent.ACTION_CANCEL -> removeCallbacks(hold)
        }
        return true
    }

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (e.action == KeyEvent.ACTION_UP && e.keyCode == swallowKey && swallowKey != 0) { swallowKey = 0; return true }
        if (Clip.enabled && e.action == KeyEvent.ACTION_DOWN) {
            val a = Clip.ACTIONS.firstOrNull { Clip.key(it) == Clip.combo(e) }
            if (a != null) {
                swallowKey = e.keyCode
                if (e.repeatCount == 0) { host().releaseModifiers(); Clip.run(context, host(), a) }
                return true
            }
        }
        return super.dispatchKeyEvent(e)
    }
}

/**
 * Transparent window for the menu, the text selection and everything that has to read the Android clipboard
 * (Android only allows that to the window with the focus). Works over every presenter of the desktop.
 */
class ClipActivity : Activity() {
    private var started = false
    private val cm by lazy { getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Cfg.secureScreen) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || started) return
        started = true
        val host = DesktopManager.currentHost()
        if (host == null || AppLock.enabled() && AppLock.isLocked()) return finish()
        act(host, intent.getStringExtra("action") ?: Clip.MENU)
    }

    private fun act(host: X11Host, action: String) {
        when (action) {
            Clip.MENU -> bar(host, listOf("Copy" to Clip.COPY, "Paste" to Clip.PASTE, "More…" to "more"))
            "more" -> bar(host, listOf("Copy all" to Clip.ALL, "Select text" to Clip.SELECT, "Keyboard" to "kbd"))
            Clip.COPY -> { Clip.run(this, host, Clip.COPY); finish() }
            Clip.PASTE -> { Clip.paste(this, host); finish() }
            Clip.ALL -> grabAll(host) { finish() }
            Clip.SELECT -> {
                val old = cm.primaryClip
                grabAll(host) { text ->
                    if (old != null) cm.setPrimaryClip(old)
                    if (text == null) finish() else select(text)
                }
            }
            "kbd" -> { finish(); Clip.later(400) { host.toggleKeyboard() } }
            else -> finish()
        }
    }

    // same colours and shape as the Copy / Paste / More bar of the Kyanite terminal
    private val look by lazy { Themes.byId(AppConfig.load(this).themeId) }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun mix(t: Float): Int {
        fun part(shift: Int): Int {
            val a = look.bgInt shr shift and 255
            return (a + ((look.fgInt shr shift and 255) - a) * t).toInt()
        }
        return android.graphics.Color.rgb(part(16), part(8), part(0))
    }

    private fun panel(content: View, width: Int, height: Int): Dialog {
        content.background = GradientDrawable().apply {
            setColor(mix(0.18f)); setStroke(dp(1), mix(0.45f)); cornerRadius = dp(8).toFloat()
        }
        return Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setContentView(content)
            window?.setBackgroundDrawable(ColorDrawable(0))
            window?.setDimAmount(0f)
            setOnDismissListener { if (!switching) finish() }
            show()
            window?.setLayout(width, height)
        }
    }

    private fun label(s: String, click: () -> Unit) = TextView(this).apply {
        text = L.t(s); textSize = 14f; setTextColor(look.fgInt); gravity = Gravity.CENTER
        setPadding(dp(14), dp(10), dp(14), dp(10))
        setOnClickListener { click() }
    }

    private var switching = false

    private fun bar(host: X11Host, items: List<Pair<String, String>>) {
        val row = LinearLayout(this)
        var dialog: Dialog? = null
        items.forEach { (name, action) ->
            row.addView(label(name) {
                switching = true // the next step finishes the activity itself
                dialog?.dismiss()
                Clip.later(50) { switching = false; act(host, action) }
            })
        }
        dialog = panel(row, -2, -2)
    }

    /** Copies everything from the active window: the terminal key first, then select all + copy for other programs. */
    private fun grabAll(host: X11Host, done: (String?) -> Unit) {
        val marker = "kyanite-" + System.nanoTime()
        val old = cm.primaryClip
        cm.setPrimaryClip(ClipData.newPlainText("Kyanite", marker))
        fun read() = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.takeIf { it != marker }
        host.chord(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_SHIFT_LEFT, KeyEvent.KEYCODE_F9)
        Clip.later(600) {
            val first = read()
            if (first != null) return@later done(first)
            host.chord(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_A)
            // Ctrl+Insert, not Ctrl+C: it never interrupts a program in a terminal
            host.chord(KeyEvent.KEYCODE_CTRL_LEFT, KeyEvent.KEYCODE_INSERT)
            Clip.later(600) {
                val text = read()
                if (text == null) {
                    if (old != null) cm.setPrimaryClip(old)
                    Toast.makeText(this, L.t("This window did not give any text"), Toast.LENGTH_LONG).show()
                }
                done(text)
            }
        }
    }

    /** The history in a native view: one finger scrolls, long press gives Android's selection handles. */
    private fun select(text: String) {
        val view = TextView(this).apply {
            this.text = text
            typeface = android.graphics.Typeface.MONOSPACE
            textSize = 12f
            setTextColor(look.fgInt)
            setTextIsSelectable(true)
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        val scroll = ScrollView(this).apply { addView(view) }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var dialog: Dialog? = null
        box.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        box.addView(label("Close") { dialog?.dismiss() })
        val m = resources.displayMetrics
        dialog = panel(box, m.widthPixels * 95 / 100, m.heightPixels * 80 / 100)
        scroll.post { scroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
}
