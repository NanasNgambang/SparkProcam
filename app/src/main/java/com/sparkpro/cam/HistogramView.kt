package com.sparkpro.cam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class HistogramView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {
    private var bins = FloatArray(64)
    private var clipHighlightPct = 0f
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#880A0A0D") }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#44FFFFFF"); style = Paint.Style.STROKE; strokeWidth = 2f }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#26FFFFFF"); strokeWidth = 1f }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#BFFFFFFF"); style = Paint.Style.FILL }
    private val clipBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFF3B30"); style = Paint.Style.FILL }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFF3B30"); textSize = 22f; isFakeBoldText = true }
    private val path = Path()
    private val rect = RectF()

    fun updateHistogram(newBins: FloatArray, highlightClipPercent: Float) {
        if (newBins.size == bins.size) {
            bins = newBins
            clipHighlightPct = highlightClipPercent
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        rect.set(1f, 1f, w - 1f, h - 1f)
        canvas.drawRoundRect(rect, 14f, 14f, bgPaint)
        canvas.drawRoundRect(rect, 14f, 14f, borderPaint)
        val pad = 8f; val plotW = w - pad * 2f; val plotH = h - pad * 2f
        for (i in 1..3) { val gx = pad + plotW * (i / 4f); canvas.drawLine(gx, pad, gx, h - pad, gridPaint) }
        val maxVal = bins.maxOrNull()?.coerceAtLeast(0.001f) ?: 1f
        val step = plotW / (bins.size - 1)
        path.reset(); path.moveTo(pad, h - pad)
        for (i in bins.indices) {
            val norm = (bins[i] / maxVal).coerceIn(0f, 1f)
            path.lineTo(pad + i * step, (h - pad) - norm * plotH)
        }
        path.lineTo(w - pad, h - pad); path.close(); canvas.drawPath(path, fillPaint)
        if (clipHighlightPct >= 1.5f) {
            canvas.drawRect(w - pad - 8f, pad, w - pad, h - pad, clipBarPaint)
            canvas.drawText(String.format("CLIP %.0f%%", clipHighlightPct), pad + 2f, pad + 20f, textPaint)
        }
    }
}
