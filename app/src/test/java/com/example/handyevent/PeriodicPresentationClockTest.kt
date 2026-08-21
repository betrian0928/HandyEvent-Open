package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PeriodicPresentationClockTest {
    @Test
    fun `clock advances while latest event timestamp is unchanged`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        assertEquals(100_000, clock.advance(100_000, originNs, 60f, 1f))
        val next = clock.advance(100_000, originNs + 17_000_000L, 60f, 1f)
        assertTrue(next in 116_665..116_667)
    }

    @Test
    fun `clock never outruns newest queued event by more than accumulation window`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        clock.advance(100_000, originNs, 60f, 1f)
        clock.advance(100_000, originNs + 17_000_000L, 60f, 1f)
        val held = clock.advance(100_000, originNs + 117_000_000L, 60f, 1f)
        assertTrue(held in 133_332..133_334)
    }

    @Test
    fun `clock reanchors one frame behind a resumed producer`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        clock.advance(100_000, originNs, 60f, 1f)
        clock.advance(100_000, originNs + 100_000_000L, 60f, 1f)
        val resumed = clock.advance(300_000, originNs + 117_000_000L, 60f, 1f)
        assertTrue(resumed in 299_998..300_000)
    }

    @Test
    fun `missed display refresh skips timestamps instead of replaying backlog`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        clock.advance(500_000, originNs, 120f, 1f)
        val next = clock.advance(500_000, originNs + 17_000_000L, 120f, 1f)
        assertTrue(next in 516_665..516_667)
    }

    @Test
    fun `playback rate scales sensor time`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        clock.advance(200_000, originNs, 60f, 2f)
        val next = clock.advance(200_000, originNs + 17_000_000L, 60f, 2f)
        assertTrue(next in 233_332..233_334)
    }

    @Test
    fun `timestamp reset reanchors immediately`() {
        val clock = PeriodicPresentationClock()
        val originNs = 1_000_000_000L
        clock.advance(900_000, originNs, 60f, 1f)
        clock.advance(920_000, originNs + 17_000_000L, 60f, 1f)
        assertEquals(100, clock.advance(100, originNs + 34_000_000L, 60f, 1f))
    }
}
