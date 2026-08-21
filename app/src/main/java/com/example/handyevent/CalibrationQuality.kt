package com.example.handyevent

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/** Pure calibration-quality helpers kept independent from Android and OpenCV. */
internal object CalibrationQuality {

    data class PoseSignature(
        val centerX: Double,
        val centerY: Double,
        val scale: Double,
        val principalAngleRad: Double,
        val shapeRatio: Double
    )

    data class OutlierSelection(
        val indices: IntArray,
        val mean: Double,
        val standardDeviation: Double,
        val threshold: Double
    )

    /** Writes a binary mask of pixels activated by both event polarities. */
    fun buildBlinkingMask(
        onCounts: FloatArray,
        offCounts: FloatArray,
        output: ByteArray,
        minimumEventsPerPolarity: Float
    ): Long {
        require(onCounts.size == offCounts.size && onCounts.size == output.size)
        require(minimumEventsPerPolarity > 0f)

        var blinkingPixels = 0L
        for (i in onCounts.indices) {
            val blinking = onCounts[i] >= minimumEventsPerPolarity &&
                offCounts[i] >= minimumEventsPerPolarity
            output[i] = if (blinking) 0xFF.toByte() else 0
            if (blinking) blinkingPixels++
        }
        return blinkingPixels
    }

    /**
     * Selects views above mean + [sigma] * standard deviation. A selection is
     * returned only when removing it still leaves at least [minimumInliers].
     */
    fun selectReprojectionOutliers(
        errors: DoubleArray,
        sigma: Double,
        minimumInliers: Int
    ): OutlierSelection {
        require(sigma > 0.0)
        require(minimumInliers >= 1)

        val finite = errors.filter { it.isFinite() }
        if (finite.isEmpty()) {
            return OutlierSelection(IntArray(0), Double.NaN, Double.NaN, Double.NaN)
        }

        val mean = finite.average()
        val variance = finite.sumOf { value ->
            val delta = value - mean
            delta * delta
        } / finite.size
        val std = sqrt(max(variance, 0.0))
        val threshold = mean + sigma * std

        val candidates = errors.indices.filter { index ->
            val error = errors[index]
            !error.isFinite() || error > threshold
        }
        val removableCount = (errors.size - minimumInliers).coerceAtLeast(0)
        if (candidates.isEmpty() || removableCount == 0) {
            return OutlierSelection(IntArray(0), mean, std, threshold)
        }

        val selected = candidates
            .sortedByDescending { index -> errors[index].takeIf { it.isFinite() } ?: Double.POSITIVE_INFINITY }
            .take(removableCount)
            .sorted()
            .toIntArray()
        return OutlierSelection(selected, mean, std, threshold)
    }

    /** Builds a translation/scale/orientation/shape signature from x,y pairs. */
    fun poseSignature(corners: FloatArray): PoseSignature? {
        val count = corners.size / 2
        if (count < 4) return null

        var centerX = 0.0
        var centerY = 0.0
        for (i in 0 until count) {
            centerX += corners[i * 2]
            centerY += corners[i * 2 + 1]
        }
        centerX /= count
        centerY /= count

        var covarianceX = 0.0
        var covarianceY = 0.0
        var covarianceXY = 0.0
        for (i in 0 until count) {
            val dx = corners[i * 2] - centerX
            val dy = corners[i * 2 + 1] - centerY
            covarianceX += dx * dx
            covarianceY += dy * dy
            covarianceXY += dx * dy
        }
        covarianceX /= count
        covarianceY /= count
        covarianceXY /= count

        val trace = covarianceX + covarianceY
        if (trace <= 1e-9) return null
        val discriminant = sqrt(
            max(0.0, (covarianceX - covarianceY) * (covarianceX - covarianceY) +
                4.0 * covarianceXY * covarianceXY)
        )
        val lambdaMax = max((trace + discriminant) * 0.5, 1e-9)
        val lambdaMin = max((trace - discriminant) * 0.5, 0.0)

        return PoseSignature(
            centerX = centerX,
            centerY = centerY,
            scale = sqrt(trace),
            principalAngleRad = 0.5 * atan2(2.0 * covarianceXY, covarianceX - covarianceY),
            shapeRatio = sqrt(lambdaMin / lambdaMax)
        )
    }

    /**
     * Reject only genuinely repeated views. A board at the same center but with
     * a useful change in distance, roll or perspective remains admissible.
     */
    fun isNearDuplicate(
        first: PoseSignature,
        second: PoseSignature,
        imageDiagonal: Double
    ): Boolean {
        if (first.scale <= 0.0 || second.scale <= 0.0 || imageDiagonal <= 0.0) return false
        val centerDistance = hypot(first.centerX - second.centerX, first.centerY - second.centerY)
        val relativeScaleDelta = abs(ln(first.scale / second.scale))
        val angleDelta = principalAngleDistance(first.principalAngleRad, second.principalAngleRad)
        val shapeDelta = abs(first.shapeRatio - second.shapeRatio)

        return centerDistance < imageDiagonal * 0.035 &&
            relativeScaleDelta < 0.12 &&
            angleDelta < Math.toRadians(8.0) &&
            shapeDelta < 0.08
    }

    private fun principalAngleDistance(first: Double, second: Double): Double {
        var delta = abs(first - second) % PI
        if (delta > PI * 0.5) delta = PI - delta
        return delta
    }
}
