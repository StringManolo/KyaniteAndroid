package io.github.stringmanolo.KyaniteAndroid

import android.app.Activity
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout

/**
 * Desktop mode "fullscreen": the desktop in its own full-screen activity (its own task, so it sits next to the
 * terminal's window instead of replacing it). Leaving it (Back, or the GUI switched off) goes back to the terminal.
 */
class DesktopActivity : Activity(), DesktopManager.Presenter {
    private lateinit var frame: FrameLayout
    private var host: X11Host? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28 && prefs.getBoolean("gui_cutout", true)) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        if (Cfg.secureScreen) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        frame = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        setContentView(frame)
        immersive()
        DesktopManager.register("activity", this)
    }

    private fun immersive() {
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE or
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) immersive()
    }

    override fun showDesktop(): Boolean {
        if (host != null) return true
        val h = DesktopManager.createHost(this) { finish() }
        host = h
        frame.addView(h.view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        h.view.post { DesktopManager.attached(h) }
        return true
    }

    override fun hideDesktop() {
        host?.let {
            frame.removeView(it.view)
            DesktopManager.releaseHost(it)
        }
        host = null
        if (!isFinishing) finish()
    }

    override fun hasDesktop() = host != null

    override fun onDestroy() {
        DesktopManager.unregister("activity", this)
        host?.let { DesktopManager.releaseHost(it) }
        host = null
        super.onDestroy()
    }
}
