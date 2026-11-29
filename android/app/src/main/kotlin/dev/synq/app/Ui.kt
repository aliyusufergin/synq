package dev.synq.app

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView

/**
 * The building blocks of synq's screen in plain framework views (no AndroidX): a graphite
 * palette with one orange accent, light or dark with the system, as in the "dots" design.
 */
class Ui(private val context: Context) {
    val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private fun pick(light: Long, dark: Long) = (if (night) dark else light).toInt()

    val background = pick(0xFFEEEEEE, 0xFF0C0C0C)
    val card = pick(0xFFFFFFFF, 0xFF1A1A1A)
    val hero = pick(0xFFF7F7F7, 0xFF161616)
    val sheet = pick(0xFFEEEEEE, 0xFF141414)
    val chip = pick(0xFFFFFFFF, 0xFF222222)
    val soft = pick(0xFFF2F2F2, 0xFF262626)  // icon circles, explanation boxes
    val track = pick(0xFFE2E2E2, 0xFF2E2E2E)
    val outline = pick(0xFFCFCFCF, 0xFF3A3A3A)
    val line = pick(0xFFF0F0F0, 0xFF262626)
    val text = pick(0xFF111111, 0xFFF2F2F2)
    val secondary = pick(0xFF5F5F5F, 0xFFA0A0A0)
    val faint = pick(0xFF9A9A9A, 0xFF7C7C7C)
    val dotOff = pick(0xFFD6D6D6, 0xFF333333)
    val dotDim = pick(0xFFB5B5B5, 0xFF555555)
    /** Bright orange for dots and marks; white text never sits on it. */
    val accent = pick(0xFFFF4A1C, 0xFFFF5A2E)
    /** Darker orange for filled buttons, so white text on it stays readable. */
    val accentFill = 0xFFD33A12.toInt()
    val accentText = pick(0xFFB22A0A, 0xFFFF9C80)
    val danger = pick(0xFFC2300E, 0xFFFF8A6B)

    fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()
    fun dpf(v: Float) = v * context.resources.displayMetrics.density

    fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

    fun oval(color: Int, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
        if (stroke > 0) setStroke(dp(stroke), strokeColor)
    }

    /** A ripple over [shape] (or over nothing, bounded by [radius]). */
    fun pressable(shape: Drawable?, radius: Int): Drawable =
        RippleDrawable(ColorStateList.valueOf(secondary and 0x33FFFFFF), shape, rounded(Color.WHITE, radius))

    fun column(gap: Int = 0) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (gap > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(0, dp(gap)) }
        }
    }

    fun row(gap: Int = 0) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (gap > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(dp(gap), 0) }
        }
    }

    fun card(color: Int = card, radius: Int = 24) = column().apply { background = rounded(color, radius) }

    private val faces = HashMap<String, Typeface>()

    /** Inter Tight (or JetBrains Mono for addresses and keys) at [weight], from the bundled variable fonts. */
    fun font(weight: Int, mono: Boolean = false): Typeface = faces.getOrPut("$mono/$weight") {
        try {
            Typeface.Builder(context.assets, if (mono) "fonts/JetBrainsMono.ttf" else "fonts/InterTight.ttf")
                .setFontVariationSettings("'wght' $weight")
                .setWeight(weight)
                .build()
        } catch (e: Exception) {
            Typeface.create(if (mono) Typeface.MONOSPACE else Typeface.DEFAULT, weight, false)
        }
    }

    fun label(s: CharSequence = "", size: Float = 15f, color: Int = text, weight: Int = 400) = TextView(context).apply {
        text = s
        textSize = size
        setTextColor(color)
        typeface = font(weight)
        setLineSpacing(0f, 1.15f)
    }

    /** Uppercase status chip: a dot and a word. */
    inner class Chip {
        val dot = View(context)
        val word = label(size = 11f, weight = 600).apply { letterSpacing = 0.08f; isAllCaps = true }
        val view = row(6).apply {
            background = rounded(chip, 999)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            addView(dot, dp(7), dp(7))
            addView(word)
        }
        fun set(text: String, dotColor: Int) {
            word.text = text
            dot.background = oval(dotColor)
        }
    }

    /** Pill buttons: filled orange, inverse (text-coloured), or outlined. */
    enum class Kind { ACCENT, INVERSE, OUTLINE, SOFT }

    fun pill(label: String, kind: Kind, small: Boolean = false, onClick: () -> Unit) = label(label, if (small) 13f else 15f, weight = 500).apply {
        gravity = Gravity.CENTER
        minHeight = dp(if (small) 40 else 48)
        setPadding(dp(if (small) 16 else 20), 0, dp(if (small) 16 else 20), 0)
        val ui = this@Ui  // inside apply, `text` and `background` would be the TextView's own
        val (fill, ink) = when (kind) {
            Kind.ACCENT -> ui.accentFill to Color.WHITE
            Kind.INVERSE -> ui.text to ui.background
            Kind.OUTLINE -> Color.TRANSPARENT to ui.text
            Kind.SOFT -> ui.soft to ui.text
        }
        setTextColor(ink)
        background = pressable(rounded(fill, 999, if (kind == Kind.OUTLINE) 1 else 0, outline), 999)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun icon(res: Int, tint: Int = text, size: Int = 20) = android.widget.ImageView(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(tint)
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    /** A circle with an icon in it. */
    fun badge(res: Int, fill: Int, tint: Int, size: Int = 32, iconSize: Int = 17) = android.widget.FrameLayout(context).apply {
        background = oval(fill)
        addView(icon(res, tint, iconSize).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(dp(iconSize), dp(iconSize), Gravity.CENTER)
        })
        layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
    }

    fun switch(checked: Boolean, onChange: (Boolean) -> Unit) = Switch(context).apply {
        isChecked = checked
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Color.WHITE, if (night) 0xFFBDBDBD.toInt() else Color.WHITE))
        trackTintList = ColorStateList(states, intArrayOf(accentFill, outline))
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    fun divider() = View(context).apply { setBackgroundColor(line) }

    fun ellipsize(t: TextView) = t.apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END }
}
