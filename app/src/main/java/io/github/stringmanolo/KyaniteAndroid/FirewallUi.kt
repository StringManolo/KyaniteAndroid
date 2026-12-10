package io.github.stringmanolo.KyaniteAndroid

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The look of the firewall screens: the same flat, dark, square-cornered style as the settings (background #0B0E11, cards
 * #161B22, accent #58A6FF), with monospace text for everything technical and outlined text buttons instead of filled ones.
 */
object FwUi {
    val BG = Color.parseColor("#0B0E11")
    val PANEL = Color.parseColor("#12171C")
    val CARD = Color.parseColor("#161B22")
    val LINE = Color.parseColor("#30363D")
    val TEXT = Color.parseColor("#C9D1D9")
    val DIM = Color.parseColor("#8B949E")
    val ACCENT = Color.parseColor("#58A6FF")
    val OK = Color.parseColor("#3FB950")
    val BAD = Color.parseColor("#F85149")
    val WARN = Color.parseColor("#D29922")

    fun dp(ctx: Context, v: Int) =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun alpha(color: Int, a: Int) = Color.argb(a, Color.red(color), Color.green(color), Color.blue(color))

    fun mono(ctx: Context, s: CharSequence, size: Float = 12f, color: Int = TEXT, bold: Boolean = false): TextView =
        TextView(ctx).apply {
            text = s
            textSize = size
            setTextColor(color)
            typeface = if (bold) Typeface.create(Typeface.MONOSPACE, Typeface.BOLD) else Typeface.MONOSPACE
        }

    fun frame(ctx: Context, fill: Int, stroke: Int, radiusDp: Int = 0): GradientDrawable = GradientDrawable().apply {
        setColor(fill)
        setStroke(dp(ctx, 1), stroke)
        cornerRadius = dp(ctx, radiusDp).toFloat()
    }

    /** Outlined, square, monospace caps; fills with a tint while pressed. */
    fun button(ctx: Context, label: String, color: Int, onClick: () -> Unit): TextView =
        mono(ctx, label.uppercase(), 12f, color, bold = true).apply {
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 10), dp(ctx, 9), dp(ctx, 10), dp(ctx, 9))
            isClickable = true
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), frame(ctx, alpha(color, 70), color))
                addState(intArrayOf(), frame(ctx, Color.TRANSPARENT, color))
            }
            setOnClickListener { onClick() }
        }

    /** A square one-glyph button: ▲ ▼ ✎ ✕ + … */
    fun glyph(ctx: Context, g: String, color: Int = DIM, onClick: () -> Unit): TextView =
        mono(ctx, g, 15f, color, bold = true).apply {
            gravity = Gravity.CENTER
            minWidth = dp(ctx, 36)
            minHeight = dp(ctx, 36)
            isClickable = true
            background = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), frame(ctx, alpha(ACCENT, 60), Color.TRANSPARENT))
                addState(intArrayOf(), frame(ctx, Color.TRANSPARENT, Color.TRANSPARENT))
            }
            setOnClickListener { onClick() }
        }

    fun divider(ctx: Context): View = View(ctx).apply { setBackgroundColor(LINE) }

    fun lp(ctx: Context, top: Int = 0, w: Int = -1, h: Int = -2) =
        LinearLayout.LayoutParams(w, h).apply { topMargin = dp(ctx, top) }

    /** "[x] LABEL   value": a checkbox row in the style of the rest. [change] gets the new state. */
    fun toggle(ctx: Context, label: String, value: String, on: Boolean, change: (Boolean) -> Unit): LinearLayout {
        var state = on
        val box = mono(ctx, if (state) "[x]" else "[ ]", 13f, ACCENT, bold = true)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(ctx, 7), 0, dp(ctx, 7))
            isClickable = true
        }
        row.addView(box, LinearLayout.LayoutParams(dp(ctx, 34), -2))
        row.addView(mono(ctx, label.uppercase(), 11f, DIM), LinearLayout.LayoutParams(dp(ctx, 76), -2))
        row.addView(mono(ctx, value, 13f, TEXT), LinearLayout.LayoutParams(0, -2, 1f))
        row.setOnClickListener {
            state = !state
            box.text = if (state) "[x]" else "[ ]"
            change(state)
        }
        return row
    }
}
