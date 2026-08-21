package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class PreviewGeometryMapperTest {

    private val sample = PreviewGeometryMapper.Rect(
        left = 100f,
        top = 50f,
        right = 300f,
        bottom = 150f
    )

    @Test
    fun `zero degrees preserves native coordinates in matching viewport`() {
        val transform = transform(rotation = 0, viewportWidth = 1280, viewportHeight = 720)

        assertRect(sample, transform.mapRect(sample))
        assertRect(
            PreviewGeometryMapper.Rect(0f, 0f, 1280f, 720f),
            transform.mapRect(PreviewGeometryMapper.Rect(0f, 0f, 1280f, 720f))
        )
    }

    @Test
    fun `ninety degrees rotates clockwise in matching portrait viewport`() {
        val transform = transform(rotation = 90, viewportWidth = 720, viewportHeight = 1280)

        assertRect(
            PreviewGeometryMapper.Rect(570f, 100f, 670f, 300f),
            transform.mapRect(sample)
        )
        assertPoint(720f, 0f, transform.mapPoint(0f, 0f))
        assertPoint(0f, 0f, transform.mapPoint(0f, 720f))
    }

    @Test
    fun `one hundred eighty degrees flips both axes`() {
        val transform = transform(rotation = 180, viewportWidth = 1280, viewportHeight = 720)

        assertRect(
            PreviewGeometryMapper.Rect(980f, 570f, 1180f, 670f),
            transform.mapRect(sample)
        )
    }

    @Test
    fun `two hundred seventy degrees rotates counterclockwise in portrait viewport`() {
        val transform = transform(rotation = 270, viewportWidth = 720, viewportHeight = 1280)

        assertRect(
            PreviewGeometryMapper.Rect(50f, 980f, 150f, 1180f),
            transform.mapRect(sample)
        )
        assertPoint(0f, 1280f, transform.mapPoint(0f, 0f))
        assertPoint(720f, 1280f, transform.mapPoint(0f, 720f))
    }

    @Test
    fun `center crop uses larger scale and symmetric offset`() {
        val transform = transform(rotation = 0, viewportWidth = 720, viewportHeight = 720)

        assertEquals(1f, transform.scale, EPSILON)
        assertEquals(-280f, transform.offsetX, EPSILON)
        assertEquals(0f, transform.offsetY, EPSILON)
        assertPoint(360f, 360f, transform.mapPoint(640f, 360f))
        assertRect(
            PreviewGeometryMapper.Rect(-280f, 0f, 1000f, 720f),
            transform.mapRect(PreviewGeometryMapper.Rect(0f, 0f, 1280f, 720f))
        )
    }

    @Test
    fun `rotation happens before center crop`() {
        val transform = transform(rotation = 90, viewportWidth = 1280, viewportHeight = 720)
        val fullFrame = transform.mapRect(PreviewGeometryMapper.Rect(0f, 0f, 1280f, 720f))

        assertEquals(1280f / 720f, transform.scale, EPSILON)
        assertEquals(0f, fullFrame.left, EPSILON)
        assertEquals(1280f, fullFrame.right, EPSILON)
        assertEquals((720f - 1280f * transform.scale) / 2f, fullFrame.top, EPSILON)
        assertEquals((720f + 1280f * transform.scale) / 2f, fullFrame.bottom, EPSILON)
    }

    @Test
    fun `viewport clipping is explicit and can reject fully cropped boxes`() {
        val transform = transform(rotation = 0, viewportWidth = 720, viewportHeight = 720)
        val mappedFullFrame = transform.mapRect(PreviewGeometryMapper.Rect(0f, 0f, 1280f, 720f))

        assertRect(
            PreviewGeometryMapper.Rect(0f, 0f, 720f, 720f),
            transform.clipToViewport(mappedFullFrame)!!
        )
        val fullyCropped = transform.mapRect(PreviewGeometryMapper.Rect(0f, 10f, 100f, 100f))
        assertNull(transform.clipToViewport(fullyCropped))
    }

    @Test
    fun `equivalent rotations are normalized`() {
        val negative = transform(rotation = -90, viewportWidth = 720, viewportHeight = 1280)
        val wrapped = transform(rotation = 630, viewportWidth = 720, viewportHeight = 1280)

        assertEquals(270, negative.rotationDegrees)
        assertEquals(270, wrapped.rotationDegrees)
        assertRect(negative.mapRect(sample), wrapped.mapRect(sample))
    }

    @Test
    fun `invalid dimensions and non-orthogonal rotation fail fast`() {
        assertThrows(IllegalArgumentException::class.java) {
            PreviewGeometryMapper.centerCrop(0, 720, 1280, 720, 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PreviewGeometryMapper.centerCrop(1280, 720, 1280, 720, 45)
        }
    }

    private fun transform(
        rotation: Int,
        viewportWidth: Int,
        viewportHeight: Int
    ) = PreviewGeometryMapper.centerCrop(
        sourceWidth = 1280,
        sourceHeight = 720,
        viewportWidth = viewportWidth,
        viewportHeight = viewportHeight,
        rotationDegrees = rotation
    )

    private fun assertPoint(
        expectedX: Float,
        expectedY: Float,
        actual: PreviewGeometryMapper.Point
    ) {
        assertEquals(expectedX, actual.x, EPSILON)
        assertEquals(expectedY, actual.y, EPSILON)
    }

    private fun assertRect(
        expected: PreviewGeometryMapper.Rect,
        actual: PreviewGeometryMapper.Rect
    ) {
        assertEquals(expected.left, actual.left, EPSILON)
        assertEquals(expected.top, actual.top, EPSILON)
        assertEquals(expected.right, actual.right, EPSILON)
        assertEquals(expected.bottom, actual.bottom, EPSILON)
    }

    companion object {
        private const val EPSILON = 0.001f
    }
}
