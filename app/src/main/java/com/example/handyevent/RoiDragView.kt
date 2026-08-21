package com.example.handyevent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PointF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.sqrt

/**
 * 4-corner perspective alignment box overlaid on the RGB preview.
 * Each corner can be dragged independently for rough RGB-to-Event registration.
 */
class RoiDragView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    // Corners in normalised view space (0–1): TL, TR, BR, BL
    private val corners = Array(4) { PointF() }

    private val linePaint = Paint().apply {
        color = Color.YELLOW
        style = Paint.Style.STROKE
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(14f, 7f), 0f)
    }
    private val handleFill = Paint().apply { color = Color.YELLOW }
    private val handleRing  = Paint().apply {
        color = Color.BLACK; style = Paint.Style.STROKE; strokeWidth = 2f
    }
    private val labelPaint = Paint().apply {
        color = Color.YELLOW; textSize = 34f; isFakeBoldText = true
    }
    private val HANDLE_R   = 28f   // visual radius
    private val TOUCH_R    = 52f   // touch detection radius

    private var activeIdx  = -1

    init { reset() }

    fun reset() {
        corners[0].set(0.1f, 0.1f)   // TL
        corners[1].set(0.9f, 0.1f)   // TR
        corners[2].set(0.9f, 0.9f)   // BR
        corners[3].set(0.1f, 0.9f)   // BL
        invalidate()
    }

    /** Corners as PointF array in normalised coordinates (0–1). */
    fun getCorners(): Array<PointF> = corners.map { PointF(it.x, it.y) }.toTypedArray()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val px = corners.map { it.x * w }
        val py = corners.map { it.y * h }

        // Quad border
        for (i in 0..3) {
            val j = (i + 1) % 4
            canvas.drawLine(px[i], py[i], px[j], py[j], linePaint)
        }

        // Corner handles
        for (i in 0..3) {
            canvas.drawCircle(px[i], py[i], HANDLE_R, handleFill)
            canvas.drawCircle(px[i], py[i], HANDLE_R, handleRing)
        }

        // Label
        canvas.drawText("对齐框", px[0] + 6f, py[0] - 12f, labelPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat(); val h = height.toFloat()
        val x = event.x; val y = event.y

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activeIdx = corners.indexOfFirst { c ->
                    val dx = c.x * w - x; val dy = c.y * h - y
                    sqrt(dx * dx + dy * dy) < TOUCH_R
                }
                return activeIdx >= 0
            }
            MotionEvent.ACTION_MOVE -> {
                if (activeIdx >= 0) {
                    corners[activeIdx].set(
                        (x / w).coerceIn(0f, 1f),
                        (y / h).coerceIn(0f, 1f)
                    )
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> activeIdx = -1
        }
        return activeIdx >= 0
    }
}
