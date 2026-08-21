package com.example.handyevent

/**
 * Pure-Kotlin mapping from sensor-native coordinates to preview coordinates.
 *
 * The transform intentionally mirrors [EventRenderer]'s presentation order:
 * rotate the sensor image around its centre, then scale the rotated image with
 * centre-crop semantics. It contains no Android graphics types, so algorithm
 * geometry can be verified on the JVM and shared by any future overlay.
 */
object PreviewGeometryMapper {

    data class Point(val x: Float, val y: Float)

    data class Rect(
        val left: Float,
        val top: Float,
        val right: Float,
        val bottom: Float
    ) {
        init {
            require(listOf(left, top, right, bottom).all(Float::isFinite)) {
                "Rectangle coordinates must be finite"
            }
        }
    }

    /** Immutable transform for one source geometry, viewport and rotation. */
    class Transform internal constructor(
        val sourceWidth: Float,
        val sourceHeight: Float,
        val viewportWidth: Float,
        val viewportHeight: Float,
        rotationDegrees: Int
    ) {
        val rotationDegrees: Int = normalizeRotation(rotationDegrees)
        val rotatedWidth: Float =
            if (this.rotationDegrees == 90 || this.rotationDegrees == 270) sourceHeight
            else sourceWidth
        val rotatedHeight: Float =
            if (this.rotationDegrees == 90 || this.rotationDegrees == 270) sourceWidth
            else sourceHeight

        /** Same `maxOf(widthScale, heightScale)` used by EventRenderer. */
        val scale: Float = maxOf(
            viewportWidth / rotatedWidth,
            viewportHeight / rotatedHeight
        )

        /** Negative when centre-crop removes content along the horizontal axis. */
        val offsetX: Float = (viewportWidth - rotatedWidth * scale) / 2f

        /** Negative when centre-crop removes content along the vertical axis. */
        val offsetY: Float = (viewportHeight - rotatedHeight * scale) / 2f

        init {
            require(sourceWidth.isFinite() && sourceWidth > 0f) {
                "sourceWidth must be finite and greater than zero"
            }
            require(sourceHeight.isFinite() && sourceHeight > 0f) {
                "sourceHeight must be finite and greater than zero"
            }
            require(viewportWidth.isFinite() && viewportWidth > 0f) {
                "viewportWidth must be finite and greater than zero"
            }
            require(viewportHeight.isFinite() && viewportHeight > 0f) {
                "viewportHeight must be finite and greater than zero"
            }
        }

        fun mapPoint(x: Float, y: Float): Point {
            require(x.isFinite() && y.isFinite()) { "Point coordinates must be finite" }
            val rotated = when (rotationDegrees) {
                0 -> Point(x, y)
                90 -> Point(sourceHeight - y, x)
                180 -> Point(sourceWidth - x, sourceHeight - y)
                270 -> Point(y, sourceWidth - x)
                else -> error("Rotation was not normalized")
            }
            return Point(
                x = offsetX + rotated.x * scale,
                y = offsetY + rotated.y * scale
            )
        }

        /**
         * Maps an axis-aligned sensor rectangle. Coordinates are normalized so
         * callers may pass either corner order; the result is not viewport-clamped.
         */
        fun mapRect(rect: Rect): Rect {
            val x1 = minOf(rect.left, rect.right)
            val x2 = maxOf(rect.left, rect.right)
            val y1 = minOf(rect.top, rect.bottom)
            val y2 = maxOf(rect.top, rect.bottom)
            val p1 = mapPoint(x1, y1)
            val p2 = mapPoint(x2, y1)
            val p3 = mapPoint(x1, y2)
            val p4 = mapPoint(x2, y2)
            return Rect(
                left = minOf(p1.x, p2.x, p3.x, p4.x),
                top = minOf(p1.y, p2.y, p3.y, p4.y),
                right = maxOf(p1.x, p2.x, p3.x, p4.x),
                bottom = maxOf(p1.y, p2.y, p3.y, p4.y)
            )
        }

        /** Returns the visible portion of [rect], or null when it is fully cropped. */
        fun clipToViewport(rect: Rect): Rect? {
            val left = maxOf(0f, rect.left)
            val top = maxOf(0f, rect.top)
            val right = minOf(viewportWidth, rect.right)
            val bottom = minOf(viewportHeight, rect.bottom)
            return if (right > left && bottom > top) Rect(left, top, right, bottom) else null
        }
    }

    fun centerCrop(
        sourceWidth: Int,
        sourceHeight: Int,
        viewportWidth: Int,
        viewportHeight: Int,
        rotationDegrees: Int
    ): Transform = Transform(
        sourceWidth = sourceWidth.toFloat(),
        sourceHeight = sourceHeight.toFloat(),
        viewportWidth = viewportWidth.toFloat(),
        viewportHeight = viewportHeight.toFloat(),
        rotationDegrees = rotationDegrees
    )

    private fun normalizeRotation(rotationDegrees: Int): Int {
        val normalized = ((rotationDegrees % 360) + 360) % 360
        require(normalized % 90 == 0) {
            "Only orthogonal rotations are supported: $rotationDegrees"
        }
        return normalized
    }
}
