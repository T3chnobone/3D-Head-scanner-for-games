package com.headscan

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/** The erase brush's outline under the finger (and in the middle of the screen while the size slider moves). */
class BrushRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private var cx = 0f
    private var cy = 0f
    private var r = 0f
    private var shown = false
    private val outer = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 4f; color = 0xAA000000.toInt() }
    private val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2f; color = 0xFFFFFFFF.toInt() }

    init { isClickable = false; isFocusable = false }

    fun showAt(x: Float, y: Float, radius: Float) {
        post { cx = x; cy = y; r = radius; shown = true; invalidate() }
    }

    fun hide() { post { shown = false; invalidate() } }

    override fun onDraw(canvas: Canvas) {
        if (!shown || r <= 0f) return
        canvas.drawCircle(cx, cy, r, outer)
        canvas.drawCircle(cx, cy, r, inner)
    }
}
