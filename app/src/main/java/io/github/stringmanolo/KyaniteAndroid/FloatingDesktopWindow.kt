package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Desktop mode "windowed": the desktop in its own floating window (an overlay, like the terminal's floating window),
 * so the terminal can be fullscreen or floating next to it. Drag it by the title bar, resize from the corner.
 *
 * Layout, top to bottom: title bar, the desktop, a footer strip with the resize grip. The grip lives in the footer
 * (not on top of the desktop), so it never covers the panel's bottom-right corner (the last workspace button).
 */
class FloatingDesktopWindow(private val ctx: Context) : DesktopManager.Presenter {
    private val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val dp = ctx.resources.displayMetrics.density
    private val prefs = ctx.getSharedPreferences("float_gui", Context.MODE_PRIVATE)
    private val content = FrameLayout(ctx)
    private val root: LinearLayout
    private val lp: WindowManager.LayoutParams
    private var host: X11Host? = null
    private var shown = false
    private var focusable = false
    private var wantKeyboard = false

    init {
        val dm = ctx.resources.displayMetrics
        val w = prefs.getInt("w", (dm.widthPixels * 0.9f).toInt()).coerceIn(dp(220), dm.widthPixels)
        val h = prefs.getInt("h", (dm.heightPixels * 0.55f).toInt()).coerceIn(dp(160), dm.heightPixels)
        lp = WindowManager.LayoutParams(
            w, h,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            // NOT_TOUCH_MODAL matters once the window is focusable: without it a focusable window swallows every touch on
            // the screen, so no ACTION_OUTSIDE ever arrives to give the focus back and no other app can be used.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = prefs.getInt("x", dp(8)); y = prefs.getInt("y", dp(48))
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        }

        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#263746"))
            setPadding(dp(8), 0, dp(4), 0)
        }
        bar.addView(TextView(ctx).apply {
            text = "Kyanite Desktop"; setTextColor(Color.parseColor("#E8F7FA")); textSize = 13f
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun button(label: String, onClick: () -> Unit) = TextView(ctx).apply {
            text = label; textSize = 16f; gravity = Gravity.CENTER; setTextColor(Color.parseColor("#E8F7FA"))
            setOnClickListener { onClick() }
        }.also { bar.addView(it, LinearLayout.LayoutParams(dp(40), dp(34))) }
        button("⌨") { toggleKeyboard() }
        button("⛶") { switchTo(DesktopManager.Show.FULLSCREEN) }
        button("▣") { switchTo(DesktopManager.Show.NORMAL) }
        // Closing the desktop must also close this window when the session is already gone (the terminal was closed
        // first): then there is no desktop left for the manager to hide, so the window is removed here directly.
        button("✕") { Cfg.guiEnabled = false; DesktopManager.apply(ctx, false); close() }

        // drag by the title bar
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = lp.x; oy = lp.y }
                MotionEvent.ACTION_MOVE -> { lp.x = ox + (e.rawX - sx).toInt(); lp.y = oy + (e.rawY - sy).toInt(); update() }
                MotionEvent.ACTION_UP -> save()
            }
            true
        }

        // resize from the bottom-right corner: the grip sits in a footer strip below the desktop
        val grip = TextView(ctx).apply {
            text = "◢"; textSize = 14f; gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#8855D6E8"))
        }
        var rw = 0; var rh = 0
        grip.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; rw = lp.width; rh = lp.height }
                MotionEvent.ACTION_MOVE -> {
                    val dm2 = ctx.resources.displayMetrics
                    lp.width = (rw + (e.rawX - sx).toInt()).coerceIn(dp(220), dm2.widthPixels)
                    lp.height = (rh + (e.rawY - sy).toInt()).coerceIn(dp(160), dm2.heightPixels)
                    update()
                }
                MotionEvent.ACTION_UP -> save()
            }
            true
        }
        val footer = FrameLayout(ctx).apply { setBackgroundColor(Color.parseColor("#263746")) }
        footer.addView(grip, FrameLayout.LayoutParams(dp(48), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.END))

        root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            addView(bar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(34)))
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(footer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(22)))
        }
        // touching the desktop gives the window the keyboard focus; touching outside gives it back
        content.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) setFocusable(true)
            false
        }
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) setFocusable(false)
            false
        }
        // the keyboard can only be shown once the window really has the focus (it is created without it)
        root.viewTreeObserver.addOnWindowFocusChangeListener { has -> if (has && wantKeyboard) showIme() }
    }

    private fun dp(v: Int) = (v * dp).toInt()

    private fun switchTo(s: DesktopManager.Show) {
        Cfg.guiShow = s.name
        DesktopManager.apply(ctx, false)
    }

    /** The ⌨ button: the window is not focusable by default, so it must first become focusable and get the focus; only then does the IME attach. */
    private fun toggleKeyboard() {
        val v = host?.client?.lorieView ?: return
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val visible = Build.VERSION.SDK_INT >= 30 && v.rootWindowInsets?.isVisible(WindowInsets.Type.ime()) == true
        if (visible) {
            wantKeyboard = false
            imm.hideSoftInputFromWindow(v.windowToken, 0)
            return
        }
        wantKeyboard = true
        if (!focusable) setFocusable(true)      // setFocusable(true) leaves wantKeyboard alone
        v.requestFocus()
        if (root.hasWindowFocus()) showIme()    // otherwise the window focus listener does it
    }

    private fun showIme() {
        wantKeyboard = false
        val v = host?.client?.lorieView ?: return
        v.requestFocus()
        val imm = ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        fun attempt() {
            if (!shown || host == null) return
            imm.restartInput(v)
            if (!imm.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)) imm.showSoftInput(v, 0)
            if (Build.VERSION.SDK_INT >= 30) v.windowInsetsController?.show(WindowInsets.Type.ime())
        }
        // the IME service needs a moment to see the new window focus: try now and again shortly after
        v.post { attempt() }
        v.postDelayed({ attempt() }, 250)
    }

    private fun setFocusable(on: Boolean) {
        if (focusable == on || !shown) return
        focusable = on
        if (!on) {
            wantKeyboard = false
            host?.client?.lorieView?.let {
                (ctx.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0)
            }
        }
        lp.flags = if (on) lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        else lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        update()
    }

    private fun update() {
        if (shown) try { wm.updateViewLayout(root, lp) } catch (_: Exception) {}
    }

    private fun save() {
        prefs.edit().putInt("x", lp.x).putInt("y", lp.y).putInt("w", lp.width).putInt("h", lp.height).apply()
    }

    /** Adds the window; it registers as a presenter and the manager then puts the desktop in it. */
    fun open() {
        if (shown) return
        try {
            wm.addView(root, lp)
            shown = true
            DesktopManager.register("overlay", this)
        } catch (t: Throwable) {
            shown = false
        }
    }

    fun close() {
        hideDesktop()
        if (shown) try { wm.removeView(root) } catch (_: Exception) {}
        shown = false
        DesktopManager.unregister("overlay", this)
    }

    override fun showDesktop(): Boolean {
        if (!shown) return false
        if (host != null) return true
        val h = DesktopManager.createHost(ctx) { close() }
        host = h
        content.addView(h.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        h.view.post { DesktopManager.attached(h) }
        return true
    }

    override fun hideDesktop() {
        host?.let {
            content.removeView(it.view)
            DesktopManager.releaseHost(it)
        }
        host = null
        // The window itself goes away when the mode is no longer "windowed" or when the desktop is not running any
        // more (an empty black window would be left behind, e.g. after the terminal session was closed first).
        val stay = Cfg.guiEnabled && DesktopManager.show() == DesktopManager.Show.WINDOWED &&
            DesktopManager.state == DesktopManager.State.RUNNING
        if (shown && !stay) {
            try { wm.removeView(root) } catch (_: Exception) {}
            shown = false
            DesktopManager.unregister("overlay", this)
        }
    }

    override fun hasDesktop() = host != null
}
