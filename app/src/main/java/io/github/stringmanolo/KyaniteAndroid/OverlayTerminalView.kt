package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.view.ActionMode
import android.view.Menu
import android.view.MenuInflater
import android.view.View
import android.widget.PopupMenu
import com.termux.view.TerminalView

/** Where [OverlayTerminalView] shows its Copy / Paste / More buttons (a small bar inside the floating window). */
interface SelectionBarHost {
    /** [selection] = true for the buttons of an active text selection; false for the "More" actions. */
    fun showBar(items: List<Pair<String, () -> Unit>>, selection: Boolean)
    fun hideBar()
}

/**
 * TerminalView for the floating window.
 *
 * Termux's text selection shows Copy / Paste / More in a floating android.view.ActionMode. An ActionMode needs an Activity
 * window; the floating window is a WindowManager overlay without one, so the selection handles appeared but no menu did
 * (fullscreen worked). Here startActionMode() returns our own ActionMode that renders the very same menu (the library's
 * own Copy / Paste / More logic is reused untouched) as a bar inside the window.
 *
 * "More" calls showContextMenu(), which also needs an Activity: it is replaced by a bar with [moreItems].
 */
class OverlayTerminalView(ctx: Context) : TerminalView(ctx, null) {

    var bar: SelectionBarHost? = null
    /** Extra actions behind "More" (e.g. Copy full terminal). */
    var moreItems: () -> List<Pair<String, () -> Unit>> = { emptyList() }

    private var mode: BarActionMode? = null

    override fun onCreateInputConnection(outAttrs: android.view.inputmethod.EditorInfo): android.view.inputmethod.InputConnection? =
        KeyboardBridge.terminal(this, outAttrs, super.onCreateInputConnection(outAttrs))

    override fun startActionMode(callback: ActionMode.Callback?): ActionMode? = begin(callback)

    override fun startActionMode(callback: ActionMode.Callback?, type: Int): ActionMode? = begin(callback)

    private fun begin(cb: ActionMode.Callback?): ActionMode? {
        if (cb == null) return null
        mode?.finish()
        val m = BarActionMode(cb)
        if (!m.start()) return null
        mode = m
        return m
    }

    override fun showContextMenu(): Boolean {
        val items = moreItems()
        if (items.isEmpty()) return false
        bar?.showBar(items.map { (label, run) -> label to { bar?.hideBar(); run() } }, false)
        return true
    }

    private inner class BarActionMode(private val cb: ActionMode.Callback) : ActionMode() {
        // PopupMenu is only used as a ready-made Menu implementation; it is never shown.
        private val menu: Menu = PopupMenu(context, this@OverlayTerminalView).menu
        private var ttl: CharSequence? = null
        private var sub: CharSequence? = null
        private var cv: View? = null
        private var done = false

        fun start(): Boolean {
            if (!cb.onCreateActionMode(this, menu)) return false
            cb.onPrepareActionMode(this, menu)
            render()
            return true
        }

        private fun render() {
            val items = ArrayList<Pair<String, () -> Unit>>()
            for (i in 0 until menu.size()) {
                val item = menu.getItem(i)
                if (!item.isVisible || !item.isEnabled) continue   // e.g. Paste with an empty clipboard
                items += L.t(item.title.toString()) to { cb.onActionItemClicked(this, item); Unit }
            }
            bar?.showBar(items, true)
        }

        override fun invalidate() { if (!done) { cb.onPrepareActionMode(this, menu); render() } }

        override fun finish() {
            if (done) return
            done = true
            bar?.hideBar()
            cb.onDestroyActionMode(this)
            if (mode === this) mode = null
        }

        override fun getMenu(): Menu = menu
        override fun getMenuInflater(): MenuInflater = MenuInflater(context)
        override fun setTitle(t: CharSequence?) { ttl = t }
        override fun setTitle(resId: Int) { ttl = context.getString(resId) }
        override fun setSubtitle(t: CharSequence?) { sub = t }
        override fun setSubtitle(resId: Int) { sub = context.getString(resId) }
        override fun getTitle(): CharSequence? = ttl
        override fun getSubtitle(): CharSequence? = sub
        override fun setCustomView(v: View?) { cv = v }
        override fun getCustomView(): View? = cv
    }
}
