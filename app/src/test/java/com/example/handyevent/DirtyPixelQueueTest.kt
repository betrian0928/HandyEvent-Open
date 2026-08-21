package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DirtyPixelQueueTest {
    @Test
    fun coalescesRepeatedPixelUntilDrain() {
        val queue = DirtyPixelQueue(pixelCount = 8, capacity = 8)
        assertTrue(queue.offer(3))
        assertTrue(queue.offer(3))
        assertEquals(1, queue.depth())

        val drained = mutableListOf<Int>()
        val count = queue.drain { drained += it }
        assertEquals(1, count)
        assertEquals(listOf(3), drained)
    }

    @Test
    fun drainedPixelCanBeQueuedAgain() {
        val queue = DirtyPixelQueue(pixelCount = 8, capacity = 8)
        queue.offer(5)
        queue.drain { }

        assertTrue(queue.offer(5))
        assertEquals(1, queue.depth())
    }

    @Test
    fun fullQueueDoesNotStrandRejectedPixel() {
        val queue = DirtyPixelQueue(pixelCount = 4, capacity = 4)
        repeat(4) { assertTrue(queue.offer(it)) }

        // The consumer clears pending before publishing its read sequence. An
        // immediate producer retry can see a full ring, but must not strand the
        // pixel in pending=true after that rejection.
        queue.drain(maxItems = 1) { pixel -> assertFalse(queue.offer(pixel)) }
        assertTrue(queue.offer(0))
        queue.drain { }
        assertEquals(0, queue.depth())
    }

}
