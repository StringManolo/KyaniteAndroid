package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.os.IBinder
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

    val view: View = client.createView()

    /** Call once [view] is on screen. */
    fun start() = client.start()
    fun connect(binder: IBinder) = client.connectToService(binder)
    fun toggleKeyboard() = client.toggleKeyboardVisibility()
    fun destroy() = client.destroy()
}
