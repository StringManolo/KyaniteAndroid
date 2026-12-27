package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.os.IBinder
import android.view.KeyEvent
import android.view.View
import com.termux.x11.Prefs
import com.termux.x11.MainActivity as X11Client

/**
 * One X11 screen (a Termux:X11 LorieView with its touch / keyboard handling). A presenter - the fullscreen desktop
 * activity, the desktop's floating window, or the terminal's own window - creates one with [DesktopManager.createHost]
 * and puts [view] on screen; when it goes away it calls [DesktopManager.releaseHost].
 */
class X11Host(base: Context, onExit: () -> Unit) {
    @Volatile var connected = false
        private set

    private val prefs: Prefs = Prefs().also {
        val app = base.applicationContext
        it.attach(app, app.getSharedPreferences("x11prefs", Context.MODE_PRIVATE))
        it.touchMode.put(Cfg.guiInput)
    }

    val client: X11Client = X11Client(base, prefs, object : X11Client.Callbacks {
        override fun onExitRequested() = onExit()
        override fun onConnectionChanged(connected: Boolean) { this@X11Host.connected = connected }
    })

    val view: View = ClipGestureLayout(base) { this }.also { it.addView(client.createView()) }

    /** Call once [view] is on screen. */
    fun start() = client.start()
    fun connect(binder: IBinder) = client.connectToService(binder)
    fun toggleKeyboard() = client.toggleKeyboardVisibility()
    fun destroy() = client.destroy()

    private fun key(code: Int, down: Boolean) { client.lorieView?.sendKeyEvent(0, code, down) }

    /** Presses the keys in order and releases them backwards. */
    fun chord(vararg codes: Int) {
        codes.forEach { key(it, true) }
        codes.reversed().forEach { key(it, false) }
    }

    fun releaseModifiers() {
        for (c in KeyEvent.KEYCODE_ALT_LEFT..KeyEvent.KEYCODE_SHIFT_RIGHT) key(c, false) // alt and shift
        key(KeyEvent.KEYCODE_CTRL_LEFT, false); key(KeyEvent.KEYCODE_CTRL_RIGHT, false)
    }

    /** Types text into the focused X window. Trailing newlines are dropped: a pasted command never runs on its own. */
    fun type(raw: String) {
        raw.replace("\r", "").trimEnd('\n').split('\n').forEachIndexed { i, line ->
            if (i > 0) chord(KeyEvent.KEYCODE_ENTER)
            if (line.isNotEmpty()) client.lorieView?.sendTextEvent(line.toByteArray(Charsets.UTF_8))
        }
    }
}
