package com.example.handyevent

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AlgorithmCoordinatorTest {

    @Test
    fun `off does not construct processor or copy offered arrays`() {
        val factoryCalls = AtomicInteger()
        val clockCalls = AtomicInteger()
        val mailbox = LatestEventBatchMailbox(capacity = 4) {
            clockCalls.incrementAndGet().toLong()
        }
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                factoryCalls.incrementAndGet()
                FakeProcessor(sink)
            },
            mailbox = mailbox
        )

        try {
            coordinator.offerEvents(
                xyp = intArrayOf(1, 2, 3),
                timestamps = intArrayOf(10, 20, 30),
                count = 3
            )

            assertEquals(0, factoryCalls.get())
            assertEquals(0, clockCalls.get())
            assertEquals(0L, coordinator.metricsSnapshot().offeredBatches)
            assertEquals(0L, coordinator.metricsSnapshot().copyNanos)
            assertEquals(AlgorithmPhase.OFF, coordinator.status.value.phase)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `enable constructs processor asynchronously on coordinator thread`() {
        val callerThread = Thread.currentThread().name
        val factoryThread = AtomicReference<String>()
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val factoryTimedOut = AtomicBoolean(false)
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                factoryThread.set(Thread.currentThread().name)
                factoryEntered.countDown()
                if (!releaseFactory.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                    factoryTimedOut.set(true)
                }
                FakeProcessor(sink)
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()

            assertTrue("factory was not entered", factoryEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(AlgorithmPhase.LOADING, coordinator.status.value.phase)
            assertNotEquals(callerThread, factoryThread.get())
            assertEquals("algorithm-coordinator", factoryThread.get())

            releaseFactory.countDown()
            assertEquals(AlgorithmPhase.RUNNING, coordinator.awaitStatus().phase)
            assertFalse("factory wait timed out", factoryTimedOut.get())
        } finally {
            releaseFactory.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `disable while factory loads closes the cancelled processor`() {
        val factoryEntered = CountDownLatch(1)
        val releaseFactory = CountDownLatch(1)
        val processorClosed = CountDownLatch(1)
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                factoryEntered.countDown()
                releaseFactory.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                FakeProcessor(sink, onClose = { processorClosed.countDown() })
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()
            assertTrue(factoryEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            coordinator.disable()
            assertEquals(AlgorithmPhase.OFF, coordinator.status.value.phase)
            releaseFactory.countDown()

            assertTrue(
                "cancelled processor was retained",
                processorClosed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
            )
            assertEquals(AlgorithmPhase.OFF, coordinator.status.value.phase)
        } finally {
            releaseFactory.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `offer copies upstream arrays before processor reads them`() {
        val processEntered = CountDownLatch(1)
        val allowRead = CountDownLatch(1)
        val processed = CountDownLatch(1)
        val seenXyp = AtomicReference<IntArray>()
        val seenTs = AtomicReference<IntArray>()
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                FakeProcessor(sink) { xyp, ts, count, _ ->
                    processEntered.countDown()
                    allowRead.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    seenXyp.set(xyp.copyOf(count))
                    seenTs.set(ts.copyOf(count))
                    processed.countDown()
                }
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()
            coordinator.awaitStatus()
            val upstreamXyp = intArrayOf(11, 22, 33)
            val upstreamTs = intArrayOf(101, 202, 303)

            coordinator.offerEvents(upstreamXyp, upstreamTs, count = 3)
            assertTrue("processor did not start", processEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            upstreamXyp.fill(-1)
            upstreamTs.fill(-1)
            allowRead.countDown()

            assertTrue("processor did not finish", processed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertArrayEquals(intArrayOf(11, 22, 33), seenXyp.get())
            assertArrayEquals(intArrayOf(101, 202, 303), seenTs.get())
        } finally {
            allowRead.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `pending capacity one bounds copies and processes latest admitted batch`() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val latestProcessed = CountDownLatch(1)
        val processedMarkers = CopyOnWriteArrayList<Int>()
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                FakeProcessor(sink) { xyp, _, _, _ ->
                    val marker = xyp[0]
                    processedMarkers += marker
                    if (marker == 1) {
                        firstEntered.countDown()
                        releaseFirst.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    }
                    if (marker == 3) latestProcessed.countDown()
                }
            },
            mailbox = LatestEventBatchMailbox(capacity = 4),
            nanoTime = { 100_000_000L }
        )

        try {
            coordinator.enable()
            coordinator.awaitStatus()
            coordinator.offerEvents(intArrayOf(1), intArrayOf(10), count = 1)
            assertTrue("first batch did not start", firstEntered.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))

            coordinator.offerEvents(intArrayOf(2), intArrayOf(20), count = 1)
            coordinator.offerEvents(intArrayOf(3), intArrayOf(30), count = 1)
            coordinator.offerEvents(intArrayOf(4), intArrayOf(40), count = 1)
            releaseFirst.countDown()

            assertTrue("latest batch was not processed", latestProcessed.await(TIMEOUT_SECONDS, TimeUnit.SECONDS))
            assertEquals(listOf(1, 3), processedMarkers.toList())
            assertEquals(3L, coordinator.metricsSnapshot().offeredBatches)
            assertEquals(1L, coordinator.metricsSnapshot().replacedBatches)
            assertEquals(1L, coordinator.metricsSnapshot().admissionSkippedBatches)
        } finally {
            releaseFirst.countDown()
            coordinator.close()
        }
    }

    @Test
    fun `result from generation before disable is ignored after re-enable`() {
        val resultSink = AtomicReference<(AlgorithmFrame) -> Unit>()
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                resultSink.set(sink)
                FakeProcessor(sink)
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()
            val firstGeneration = coordinator.awaitStatus().generation
            coordinator.disable()
            coordinator.enable()
            val current = coordinator.awaitStatus { status ->
                status.phase == AlgorithmPhase.RUNNING && status.generation > firstGeneration
            }

            val stale = frame(firstGeneration)
            resultSink.get().invoke(stale)
            assertNull(coordinator.latestFrame.value)

            val fresh = frame(current.generation)
            resultSink.get().invoke(fresh)
            assertSame(fresh, coordinator.latestFrame.value)
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `asynchronous processor failure transitions current generation to error`() {
        val failureSink = AtomicReference<(Long, Throwable) -> Unit>()
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, failure ->
                failureSink.set(failure)
                FakeProcessor(sink)
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()
            val running = coordinator.awaitStatus()
            failureSink.get().invoke(running.generation, IllegalStateException("inference failed"))

            val error = coordinator.awaitStatus { it.phase == AlgorithmPhase.ERROR }
            assertEquals(running.generation, error.generation)
            assertTrue(error.message.orEmpty().contains("inference failed"))
        } finally {
            coordinator.close()
        }
    }

    @Test
    fun `factory failure requires disable before explicit retry`() {
        val factoryCalls = AtomicInteger()
        val coordinator = AlgorithmCoordinator(
            processorFactory = { sink, _ ->
                if (factoryCalls.incrementAndGet() == 1) {
                    throw IllegalStateException("first load fails")
                }
                FakeProcessor(sink)
            },
            mailbox = LatestEventBatchMailbox(capacity = 4)
        )

        try {
            coordinator.enable()
            val error = coordinator.awaitStatus { it.phase == AlgorithmPhase.ERROR }
            assertTrue(error.message.orEmpty().contains("first load fails"))
            assertEquals(1, factoryCalls.get())

            coordinator.enable()
            coordinator.offerEvents(intArrayOf(1), intArrayOf(10), count = 1)
            assertEquals(1, factoryCalls.get())
            assertEquals(0L, coordinator.metricsSnapshot().offeredBatches)
            assertEquals(AlgorithmPhase.ERROR, coordinator.status.value.phase)

            coordinator.disable()
            coordinator.enable()
            assertEquals(AlgorithmPhase.RUNNING, coordinator.awaitStatus().phase)
            assertEquals(2, factoryCalls.get())
        } finally {
            coordinator.close()
        }
    }

    private fun AlgorithmCoordinator.awaitStatus(
        predicate: (AlgorithmStatus) -> Boolean = { it.phase == AlgorithmPhase.RUNNING }
    ): AlgorithmStatus = runBlocking {
        withTimeout(TIMEOUT_SECONDS * 1_000L) { status.first(predicate) }
    }

    private fun frame(generation: Long) = AlgorithmFrame(
        algorithmId = "fake",
        streamGeneration = generation,
        windowStartTimestampUs = 100L,
        windowEndTimestampUs = 200L,
        geometry = SensorGeometry(width = 1280, height = 720),
        detections = emptyList(),
        inferenceMs = 1L
    )

    private class FakeProcessor(
        @Suppress("unused") private val resultSink: (AlgorithmFrame) -> Unit,
        private val onClose: () -> Unit = {},
        private val onProcess: (
            xyp: IntArray,
            timestamps: IntArray,
            count: Int,
            generation: Long
        ) -> Unit = { _, _, _, _ -> }
    ) : EventAlgorithmProcessor {

        override fun processEvents(
            xyp: IntArray,
            timestamps: IntArray,
            count: Int,
            streamGeneration: Long
        ) = onProcess(xyp, timestamps, count, streamGeneration)

        override fun reset() = Unit

        override fun metricsSnapshot() = AlgorithmEngineMetrics()

        override fun close() = onClose()
    }

    companion object {
        private const val TIMEOUT_SECONDS = 5L
    }
}
