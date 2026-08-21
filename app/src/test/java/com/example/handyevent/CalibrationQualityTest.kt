package com.example.handyevent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CalibrationQualityTest {

    @Test
    fun `blinking mask keeps only pixels with both polarities`() {
        val on = floatArrayOf(0f, 2f, 0f, 3f, 1f)
        val off = floatArrayOf(0f, 0f, 4f, 2f, 1f)
        val output = ByteArray(on.size)

        val count = CalibrationQuality.buildBlinkingMask(on, off, output, minimumEventsPerPolarity = 1f)

        assertTrue(count == 2L)
        assertArrayEquals(byteArrayOf(0, 0, 0, 0xFF.toByte(), 0xFF.toByte()), output)
    }

    @Test
    fun `selects gross reprojection outlier`() {
        val errors = DoubleArray(15) { 0.5 + (it % 3) * 0.05 }.apply { this[14] = 5.0 }

        val result = CalibrationQuality.selectReprojectionOutliers(errors, sigma = 2.0, minimumInliers = 12)

        assertArrayEquals(intArrayOf(14), result.indices)
    }

    @Test
    fun `does not remove a view below minimum inlier count`() {
        val errors = DoubleArray(12) { 0.5 }.apply { this[11] = 8.0 }

        val result = CalibrationQuality.selectReprojectionOutliers(errors, sigma = 2.0, minimumInliers = 12)

        assertTrue(result.indices.isEmpty())
    }

    @Test
    fun `uniform errors have no outliers`() {
        val errors = doubleArrayOf(0.7, 0.8, 0.75, 0.72, 0.78, 0.76)

        val result = CalibrationQuality.selectReprojectionOutliers(errors, sigma = 2.0, minimumInliers = 4)

        assertTrue(result.indices.isEmpty())
    }

    @Test
    fun `near-identical board views are duplicates`() {
        val first = signature(rectangle(centerX = 500f, centerY = 300f, width = 240f, height = 360f))
        val second = signature(rectangle(centerX = 515f, centerY = 310f, width = 245f, height = 365f))

        assertTrue(CalibrationQuality.isNearDuplicate(first, second, imageDiagonal = 1468.0))
    }

    @Test
    fun `same center with useful scale change is retained`() {
        val first = signature(rectangle(centerX = 500f, centerY = 300f, width = 240f, height = 360f))
        val second = signature(rectangle(centerX = 500f, centerY = 300f, width = 340f, height = 510f))

        assertFalse(CalibrationQuality.isNearDuplicate(first, second, imageDiagonal = 1468.0))
    }

    @Test
    fun `distant board view is retained`() {
        val first = signature(rectangle(centerX = 300f, centerY = 200f, width = 240f, height = 360f))
        val second = signature(rectangle(centerX = 700f, centerY = 450f, width = 240f, height = 360f))

        assertFalse(CalibrationQuality.isNearDuplicate(first, second, imageDiagonal = 1468.0))
    }

    private fun signature(points: FloatArray): CalibrationQuality.PoseSignature =
        requireNotNull(CalibrationQuality.poseSignature(points))

    private fun rectangle(
        centerX: Float,
        centerY: Float,
        width: Float,
        height: Float
    ): FloatArray {
        val left = centerX - width / 2f
        val right = centerX + width / 2f
        val top = centerY - height / 2f
        val bottom = centerY + height / 2f
        return floatArrayOf(
            left, top,
            centerX, top,
            right, top,
            left, centerY,
            centerX, centerY,
            right, centerY,
            left, bottom,
            centerX, bottom,
            right, bottom
        )
    }
}
