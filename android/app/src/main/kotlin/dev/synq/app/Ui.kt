package dev.synq.app

import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The few building blocks of synq's screen, in plain framework views (no AndroidX): cards, a
 * title, body text and buttons. Colours follow the system's dynamic palette on Android 12+ and a
 * graphite palette (the icon's) before that, light or dark with the system.
 */
class Ui(private val context: Context) {
    private val night = context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    private val dynamic = Build.VERSION.SDK_INT >= 31

    private fun sys(id: Int, fallback: Int) = if (dynamic) context.getColor(id) else fallback
    private fun pick(light: Int, dark: Int) = if (night) dark else light

    val background = pick(sys(android.R.color.system_neutral1_10, 0xFFF6F6F8.toInt()), sys(android.R.color.system_neutral1_900, 0xFF141518.toInt()))
    val surface = pick(sys(android.R.color.system_neutral1_50, 0xFFEBEBEF.toInt()), sys(android.R.color.system_neutral1_800, 0xFF26272B.toInt()))
    val text = pick(sys(android.R.color.system_neutral1_900, 0xFF1B1C1F.toInt()), sys(android.R.color.system_neutral1_50, 0xFFF2F2F4.toInt()))
    val secondary = pick(sys(android.R.color.system_neutral2_700, 0xFF5C5E66.toInt()), sys(android.R.color.system_neutral2_200, 0xFFA9ABB3.toInt()))
    val accent = pick(sys(android.R.color.system_accent1_600, 0xFF34353B.toInt()), sys(android.R.color.system_accent1_200, 0xFFE2E2E6.toInt()))
    val onAccent = pick(Color.WHITE, sys(android.R.color.system_accent1_800, 0xFF1B1C1F.toInt()))
    val danger = pick(0xFFB3261E.toInt(), 0xFFF2B8B5.toInt())
    val ok = pick(0xFF1E8E3E.toInt(), 0xFF81C995.toInt())
    val waiting = pick(0xFFB06000.toInt(), 0xFFFDD663.toInt())

    fun dp(v: Int) = (v * context.resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(radius).toFloat() }

    fun column(gap: Int = 0) = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        if (gap > 0) {
            showDividers = LinearLayout.SHOW_DIVIDER_MIDDLE
            dividerDrawable = GradientDrawable().apply { setSize(0, dp(gap)) }
        }
    }

    fun card() = column(12).apply {
        background = rounded(surface, 24)
        setPadding(dp(20), dp(18), dp(20), dp(18))
    }

    fun heading(s: String) = TextView(context).apply {
        text = s
        textSize = 13f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        letterSpacing = 0.04f
        setTextColor(secondary)
    }

    fun body(s: CharSequence = "", size: Float = 15f, color: Int = this.text) = TextView(context).apply {
        text = s
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.15f)
    }

    /** Filled for the main action, outlined (tonal) otherwise. */
    fun button(label: String, primary: Boolean = false, onClick: () -> Unit) = Button(context).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        stateListAnimator = null
        minHeight = dp(48)
        setPadding(dp(20), 0, dp(20), 0)
        val fill = if (primary) accent else Color.TRANSPARENT
        setTextColor(if (primary) onAccent else accent)
        val shape = rounded(fill, 24).apply { if (!primary) setStroke(dp(1), secondary) }
        background = RippleDrawable(ColorStateList.valueOf(secondary and 0x33FFFFFF), shape, rounded(Color.WHITE, 24))
        setOnClickListener { onClick() }
    }

    /** A tappable row: a title and a line under it. */
    fun row(title: String, detail: TextView, titleColor: Int = text, onClick: () -> Unit) = column().apply {
        addView(body(title, 16f, titleColor))
        addView(detail.apply { textSize = 14f; setTextColor(secondary) })
        minimumHeight = dp(48)
        gravity = Gravity.CENTER_VERTICAL
        isClickable = true
        background = RippleDrawable(ColorStateList.valueOf(secondary and 0x33FFFFFF), null, rounded(Color.WHITE, 12))
        setOnClickListener { onClick() }
    }

    fun dot(color: Int) = View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(color) } }
}
