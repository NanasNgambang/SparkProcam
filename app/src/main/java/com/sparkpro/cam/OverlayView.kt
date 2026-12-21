package com.sparkpro.cam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.View
import kotlin.math.abs

class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    var showGrid: Boolean = true
        set(value) { field = value; invalidate() }
    private var rollDegrees: Float = 0f
    private var focusPoint: PointF? = null
    private var focusLocked: Boolean = false
    private var focusHideRunnable: Runnable? = null
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#4DFFFFFF"); strokeWidth = 1.5f }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#CCFFFFFF"); strokeWidth = 3f }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFFB800"); style = Paint.Style.STROKE; strokeWidth = 3f }

    fun setRollDegrees(deg: Float) { rollDegrees = deg; if (showGrid) invalidate() }

    fun showFocusAt(x: Float, y: Float, locked: Boolean) {
        focusPoint = PointF(x, y); focusLocked = locked
        focusHideRunnable?.let { removeCallbacks(it) }; invalidate()
        if (!locked) {
            val r = Runnable { focusPoint = null; invalidate() }
            focusHideRunnable = r; postDelayed(r, 1800L)
        }
    }

    fun clearFocusReticle() {
        focusHideRunnable?.let { removeCallbacks(it) }
        focusPoint = null; focusLocked = false; invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        if (showGrid) {
            canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
            canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, gridPaint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
            canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, gridPaint)
            val cx = w / 2f; val cy = h / 2f
            levelPaint.color = if (abs(rollDegrees) <= 1.0f) Color.parseColor("#FF4ADE80") else Color.parseColor("#AAFFFFFF")
            canvas.drawLine(cx - 110f, cy, cx - 72f, cy, gridPaint)
            canvas.drawLine(cx + 72f, cy, cx + 110f, cy, gridPaint)
            canvas.save(); canvas.rotate(-rollDegrees.coerceIn(-45f, 45f), cx, cy)
            canvas.drawLine(cx - 56f, cy, cx + 56f, cy, levelPaint); canvas.restore()
        }
        val pt = focusPoint ?: return
        val half = if (focusLocked) 54f else 64f
        focusPaint.color = if (focusLocked) Color.parseColor("#FFFFB800") else Color.parseColor("#EEFFFFFF")
        canvas.drawRect(pt.x - half, pt.y - half, pt.x + half, pt.y + half, focusPaint)
    }
}
