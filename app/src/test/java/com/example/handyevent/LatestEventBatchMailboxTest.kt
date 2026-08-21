package com.example.handyevent

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LatestEventBatchMailboxTest {
    @Test
    fun `offer copies data and never retains upstream arrays`() {
        val mailbox = LatestEventBatchMailbox(capacity = 4)
        val upstreamXyp = intArrayOf(10, 20, 30)
        val upstreamTs = intArrayOf(100, 200, 300)

        assertTrue(mailbox.offer(upstreamXyp, upstreamTs, 3, generation = 7L))
        upstreamXyp.fill(-1)
        upstreamTs.fill(-1)

        val batch = requireNotNull(mailbox.poll())
        assertNotSame(upstreamXyp, batch.xyp)
        assertNotSame(upstreamTs, batch.ts)
        assertArrayEquals(intArrayOf(10, 20, 30), batch.xyp.copyOf(batch.count))
        assertArrayEquals(intArrayOf(100, 200, 300), batch.ts.copyOf(batch.count))
        assertEquals(7L, batch.generation)
        mailbox.release(batch)
    }

    @Test
    fun `new offer replaces pending while processing remains untouched`() {
        val mailbox = LatestEventBatchMailbox(capacity = 4)
        mailbox.offer(intArrayOf(1), intArrayOf(10), 1, generation = 1L)
        val processing = requireNotNull(mailbox.poll())

        mailbox.offer(intArrayOf(2), intArrayOf(20), 1, generation = 2L)
        mailbox.offer(intArrayOf(3), intArrayOf(30), 1, generation = 3L)

        assertEquals(1L, processing.generation)
        assertEquals(1, processing.xyp[0])
        assertNull(mailbox.poll())

        mailbox.release(processing)
        val newest = requireNotNull(mailbox.poll())
        assertEquals(3L, newest.generation)
        assertEquals(3, newest.xyp[0])
        assertEquals(30, newest.ts[0])
        mailbox.release(newest)

        assertEquals(
            LatestEventBatchMailbox.Metrics(
                offered = 3L,
                replaced = 1L,
                truncated = 0L,
                copyNs = mailbox.metricsSnapshot().copyNs
            ),
            mailbox.metricsSnapshot()
        )
    }

    @Test
    fun `mailbox reuses exactly two preallocated slots`() {
        val mailbox = LatestEventBatchMailbox(capacity = 2)

        mailbox.offer(intArrayOf(1), intArrayOf(1), 1, generation = 1L)
        val first = requireNotNull(mailbox.poll())
        mailbox.offer(intArrayOf(2), intArrayOf(2), 1, generation = 2L)
        mailbox.release(first)

        val second = requireNotNull(mailbox.poll())
        assertNotSame(first, second)
        mailbox.offer(intArrayOf(3), intArrayOf(3), 1, generation = 3L)
        mailbox.release(second)

        val third = requireNotNull(mailbox.poll())
        assertSame(first, third)
        mailbox.release(third)
    }

    @Test
    fun `oversized or mismatched input publishes common prefix and records truncation`() {
        val mailbox = LatestEventBatchMailbox(capacity = 3)

        assertTrue(mailbox.offer(
            xyp = intArrayOf(1, 2, 3, 4, 5),
            ts = intArrayOf(10, 20, 30, 40),
            count = 5,
            generation = 9L
        ))

        val batch = requireNotNull(mailbox.poll())
        assertEquals(3, batch.count)
        assertArrayEquals(intArrayOf(1, 2, 3), batch.xyp.copyOf(batch.count))
        assertArrayEquals(intArrayOf(10, 20, 30), batch.ts.copyOf(batch.count))
        mailbox.release(batch)
        assertEquals(1L, mailbox.metricsSnapshot().truncated)
    }

    @Test
    fun `clear discards pending but preserves processing ownership and metrics`() {
        val mailbox = LatestEventBatchMailbox(capacity = 2)
        mailbox.offer(intArrayOf(1), intArrayOf(10), 1, generation = 1L)
        val processing = requireNotNull(mailbox.poll())
        mailbox.offer(intArrayOf(2), intArrayOf(20), 1, generation = 2L)

        mailbox.clear()

        assertFalse(mailbox.hasPending())
        assertEquals(1, processing.xyp[0])
        mailbox.release(processing)
        assertNull(mailbox.poll())
        assertEquals(2L, mailbox.metricsSnapshot().offered)
    }

    @Test
    fun `negative count is rejected without changing state or metrics`() {
        val mailbox = LatestEventBatchMailbox(capacity = 2)

        assertFalse(mailbox.offer(intArrayOf(1), intArrayOf(1), -1, generation = 1L))

        assertFalse(mailbox.hasPending())
        assertEquals(
            LatestEventBatchMailbox.Metrics(0L, 0L, 0L, 0L),
            mailbox.metricsSnapshot()
        )
    }

    @Test
    fun `copy time metric is cumulative`() {
        val ticks = longArrayOf(10L, 17L, 30L, 42L)
        var index = 0
        val mailbox = LatestEventBatchMailbox(capacity = 2, nanoTime = { ticks[index++] })

        mailbox.offer(intArrayOf(1), intArrayOf(1), 1, generation = 1L)
        mailbox.offer(intArrayOf(2), intArrayOf(2), 1, generation = 2L)

        val metrics = mailbox.metricsSnapshot()
        assertEquals(2L, metrics.offered)
        assertEquals(1L, metrics.replaced)
        assertEquals(19L, metrics.copyNs)
    }

    @Test
    fun `concurrent offer poll and release never exposes torn data`() {
        val mailbox = LatestEventBatchMailbox(capacity = 32)
        val producerDone = AtomicBoolean(false)
        val failure = AtomicReference<Throwable?>(null)

        val consumer = thread(name = "mailbox-test-consumer") {
            try {
                while (!producerDone.get() || mailbox.hasPending()) {
                    val batch = mailbox.poll()
                    if (batch == null) {
                        Thread.yield()
                        continue
                    }
                    try {
                        val marker = batch.generation.toInt()
                        for (i in 0 until batch.count) {
                            assertEquals(marker, batch.xyp[i])
                            assertEquals(-marker, batch.ts[i])
                        }
                    } finally {
                        mailbox.release(batch)
                    }
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }

        val producer = thread(name = "mailbox-test-producer") {
            try {
                val xyp = IntArray(32)
                val ts = IntArray(32)
                for (generation in 1..5_000) {
                    xyp.fill(generation)
                    ts.fill(-generation)
                    mailbox.offer(xyp, ts, xyp.size, generation.toLong())
                    xyp.fill(Int.MIN_VALUE)
                    ts.fill(Int.MAX_VALUE)
                }
            } finally {
                producerDone.set(true)
            }
        }

        producer.join(5_000)
        consumer.join(5_000)

        assertFalse("producer did not finish", producer.isAlive)
        assertFalse("consumer did not finish", consumer.isAlive)
        assertNull(failure.get())
        assertEquals(5_000L, mailbox.metricsSnapshot().offered)
    }
}
