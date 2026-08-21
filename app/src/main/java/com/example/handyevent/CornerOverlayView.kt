package com.example.handyevent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * 透明叠加层：在事件/RGB 预览上画检测到的棋盘格角点。
 * 不依赖 OpenCV，角点用扁平 FloatArray [x0, y0, x1, y1, ...] 传入。
 */
class CornerOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    @Volatile private var corners: FloatArray? = null
    @Volatile private var sourceW = 0
    @Volatile private var sourceH = 0
    @Volatile private var patternCols = 9

    private val dotPaint = Paint().apply {
        color = Color.parseColor("#00FF88")
        style = Paint.Style.FILL
        isAntiAlias = true
    }
    private val linePaint = Paint().apply {
        color = Color.parseColor("#9900FF88")
        style = Paint.Style.STROKE
        strokeWidth = 2f
        isAntiAlias = true
    }
    private val missPaint = Paint().apply {
        color = Color.parseColor("#FFFF5252")
        style = Paint.Style.STROKE
        strokeWidth = 4f
        isAntiAlias = true
    }

    /**
     * @param flatCorners [x0, y0, x1, y1, ...] 或 null 表示未检测到
     * @param cols 棋盘格列数（用于按行连线）
     */
    fun setCorners(flatCorners: FloatArray?, sourceW: Int, sourceH: Int, cols: Int = 9) {
        this.corners = flatCorners
        this.sourceW = sourceW
        this.sourceH = sourceH
        this.patternCols = cols
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val arr = corners
        if (arr == null || arr.isEmpty() || sourceW == 0) {
            canvas.drawRect(4f, 4f, w - 4f, h - 4f, missPaint)
            return
        }
        val sx = w / sourceW
        val sy = h / sourceH
        val cols = patternCols.coerceAtLeast(1)

        // 按行连线
        var i = 0
        while (i < arr.size - 2) {
            val idx = i / 2
            if (idx % cols != cols - 1) {
                canvas.drawLine(
                    arr[i] * sx, arr[i + 1] * sy,
                    arr[i + 2] * sx, arr[i + 3] * sy,
                    linePaint
                )
            }
            i += 2
        }

        // 角点
        var j = 0
        while (j < arr.size - 1) {
            canvas.drawCircle(arr[j] * sx, arr[j + 1] * sy, 5f, dotPaint)
            j += 2
        }
    }
}
