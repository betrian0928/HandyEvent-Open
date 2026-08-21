package com.example.handyevent

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

class DetectionOverlay @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private var frame: AlgorithmFrame? = null
    private var rotationDegrees: Int = 0

    private val boxPaint = Paint().apply {
        color = Color.parseColor("#00FF88")
        style = Paint.Style.STROKE
        strokeWidth = 3f
        isAntiAlias = true
    }

    private val labelBgPaint = Paint().apply {
        color = Color.parseColor("#AA000000")
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint().apply {
        color = Color.parseColor("#00FF88")
        textSize = 32f
        isAntiAlias = true
    }

    // 复用 Android RectF；坐标变换本身是纯 Kotlin，可在 JVM 单测。
    private val tmpBoxRect = RectF()

    fun updateFrame(value: AlgorithmFrame?) {
        if (value == null && frame == null) return
        frame = value
        invalidate()
    }

    fun setRotationDegrees(value: Int) {
        val normalized = ((value % 360) + 360) % 360
        if (rotationDegrees == normalized) return
        rotationDegrees = normalized
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val current = frame ?: return
        if (current.detections.isEmpty() || width <= 0 || height <= 0) return
        val transform = PreviewGeometryMapper.centerCrop(
            sourceWidth = current.geometry.width,
            sourceHeight = current.geometry.height,
            viewportWidth = width,
            viewportHeight = height,
            rotationDegrees = rotationDegrees
        )

        for (det in current.detections) {
            val box = det.box
            val mapped = transform.mapRect(
                PreviewGeometryMapper.Rect(box.x1, box.y1, box.x2, box.y2)
            )
            val visible = transform.clipToViewport(mapped) ?: continue
            tmpBoxRect.set(visible.left, visible.top, visible.right, visible.bottom)
            canvas.drawRoundRect(tmpBoxRect, 8f, 8f, boxPaint)

            val label = if (current.vibration != null &&
                current.vibration.frequencyHz == null
            ) {
                det.label
            } else "%s %d%%".format(det.label, (det.score * 100).toInt())
            val lw = labelPaint.measureText(label)
            val labelTop = (visible.top - 40f).coerceAtLeast(0f)
            val labelRight = (visible.left + lw + 8f).coerceAtMost(width.toFloat())
            canvas.drawRect(visible.left, labelTop, labelRight, labelTop + 36f, labelBgPaint)
            canvas.drawText(label, visible.left + 4f, labelTop + 28f, labelPaint)
        }
    }
}
