package dev.synq.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The status picture on the main screen: a grid of dots where lit dots are big and coloured and
 * the rest are small and faint. Shows "ON" when connected, a dim "OFF" while the Mac is out of
 * reach, and two separate rings while no Mac is paired.
 */
class DotMatrix(context: Context, private val ui: Ui) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var cols = 1
    private var rows = 9
    private var cells = IntArray(cols * rows)  // 0 = off, else the dot's colour
    private var big = ui.dpf(10f)
    private val small = ui.dpf(3f)
    private val gap = ui.dpf(4f)

    enum class Picture { ON, OFF, APART }

    private var picture: Picture? = null

    fun show(p: Picture) {
        if (p == picture) return
        picture = p
        when (p) {
            Picture.ON -> word("ON", intArrayOf(ui.text, ui.accent), 10f)
            Picture.OFF -> word("OFF", intArrayOf(ui.dotDim, ui.dotDim, ui.dotDim), 9f)
            Picture.APART -> rings()
        }
        contentDescription = when (p) { Picture.ON -> "Connected"; Picture.OFF -> "Not connected"; Picture.APART -> "Not paired" }
        requestLayout()
        invalidate()
    }

    private fun word(w: String, colors: IntArray, dotDp: Float) {
        cols = w.length * 6 + 3
        rows = 9
        big = ui.dpf(dotDp)
        cells = IntArray(cols * rows)
        for (y in 0 until rows) for (x in 0 until cols) {
            val gy = y - 1
            val i = (x - 2) / 6
            val gx = (x - 2) % 6
            if (gy !in 0..6 || x < 2 || i >= w.length || gx > 4) continue
            if (GLYPHS.getValue(w[i])[gy][gx] == '#') cells[y * cols + x] = colors[i]
        }
    }

    private fun rings() {
        cols = 24
        rows = 11
        big = ui.dpf(8f)
        cells = IntArray(cols * rows)
        for (y in 0 until rows) for (x in 0 until cols) {
            val left = abs(hypot(x - 5.5, y - 5.0) - 4.3) < 0.6
            val right = abs(hypot(x - 17.5, y - 5.0) - 4.3) < 0.6
            if (left) cells[y * cols + x] = ui.text
            if (right) cells[y * cols + x] = ui.accent
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((cols * big + (cols - 1) * gap).toInt() + 1, (rows * big + (rows - 1) * gap).toInt() + 1)
    }

    override fun onDraw(canvas: Canvas) {
        for (y in 0 until rows) for (x in 0 until cols) {
            val c = cells[y * cols + x]
            val cx = x * (big + gap) + big / 2
            val cy = y * (big + gap) + big / 2
            paint.color = if (c == 0) ui.dotOff else c
            canvas.drawCircle(cx, cy, (if (c == 0) small else big) / 2, paint)
        }
    }

    private companion object {
        val GLYPHS = mapOf(
            'O' to listOf(" ### ", "#   #", "#   #", "#   #", "#   #", "#   #", " ### "),
            'N' to listOf("#   #", "##  #", "# # #", "#  ##", "#   #", "#   #", "#   #"),
            'F' to listOf("#####", "#    ", "#    ", "#### ", "#    ", "#    ", "#    "),
        )
    }
}
