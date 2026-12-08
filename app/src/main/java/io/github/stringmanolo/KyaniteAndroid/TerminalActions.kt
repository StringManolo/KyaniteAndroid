package io.github.stringmanolo.KyaniteAndroid

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import com.termux.terminal.TerminalSession

/** Actions on the terminal text shared by the fullscreen Activity (context menu) and the floating window. */
object TerminalActions {

    /**
     * Copies the WHOLE terminal (scrollback + visible screen) to the clipboard in one go: no scrolling, no hand-made selection,
     * and independent of how many rows the window currently shows.
     */
    fun copyFullTerminal(ctx: Context, session: TerminalSession?) {
        if (Cfg.blockClipboard) {
            toast(ctx, L.t("Clipboard access is blocked (Settings > Security)."))
            return
        }
        val text = try { session?.emulator?.screen?.transcriptText } catch (_: Exception) { null }
        if (text.isNullOrEmpty()) {
            toast(ctx, L.t("Nothing to copy."))
            return
        }
        try {
            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                .setPrimaryClip(ClipData.newPlainText("", text))
            toast(ctx, L.f("Terminal copied (%d lines).", text.count { it == '\n' } + 1))
        } catch (e: Exception) {
            toast(ctx, L.f("Failed: %s", e.message ?: e.javaClass.simpleName))
        }
    }

    private fun toast(ctx: Context, msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
}
