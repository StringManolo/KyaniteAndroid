package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.util.AttributeSet
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import com.termux.view.TerminalView

/** Full screen terminal: TerminalView plus the KyaniteKeyboard clipboard menu. */
class KbTerminalView(ctx: Context, attrs: AttributeSet?) : TerminalView(ctx, attrs) {
    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection? =
        KeyboardBridge.terminal(this, outAttrs, super.onCreateInputConnection(outAttrs))
}
