package io.github.stringmanolo.KyaniteAndroid

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.Toast
import com.termux.view.TerminalView

/**
 * The link with KyaniteKeyboard (a separate app). The keyboard cannot read the terminal or an X11 window, so their views
 * mark themselves with [CLIP] and run the space-bar clipboard menu here.
 */
object KeyboardBridge {
    const val CLIP = "kyanite.clip"
    private const val COMMAND = "io.github.stringmanolo.kyanite.clip."

    private fun action(command: String?) = command?.takeIf { it.startsWith(COMMAND) }?.removePrefix(COMMAND)

    private fun blocked(ctx: Context): Boolean {
        if (Cfg.blockClipboard) Toast.makeText(ctx, L.t("Clipboard access is blocked (Settings > Security)."), Toast.LENGTH_SHORT).show()
        return Cfg.blockClipboard
    }

    /** Called from the X11 view's input connection. */
    @JvmStatic fun x11(ctx: Context, command: String?): Boolean {
        val a = action(command) ?: return false
        val host = DesktopManager.currentHost() ?: return false
        if (!blocked(ctx)) Clip.run(ctx, host, a)
        return true
    }

    fun terminal(view: TerminalView, attrs: EditorInfo, base: InputConnection?): InputConnection? {
        if (base == null) return null
        attrs.privateImeOptions = CLIP
        return object : InputConnectionWrapper(base, false) {
            override fun performPrivateCommand(command: String?, data: Bundle?): Boolean {
                val a = action(command) ?: return super.performPrivateCommand(command, data)
                val ctx = view.context
                if (blocked(ctx)) return true
                when (a) {
                    "all" -> TerminalActions.copyFullTerminal(ctx, view.currentSession)
                    "paste" -> {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        val item = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)
                        if (item != null) view.currentSession?.emulator?.paste(item.coerceToText(ctx).toString())
                    }
                    else -> Toast.makeText(ctx, L.t("Select the text and use its Copy button."), Toast.LENGTH_SHORT).show()
                }
                return true
            }
        }
    }
}
