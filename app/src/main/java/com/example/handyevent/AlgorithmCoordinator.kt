package com.example.handyevent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Keeps algorithms off the event decode callback and makes overload explicitly latest-wins.
 * Constructing this class is cheap; the selected processor is created only by [enable].
 */
class AlgorithmCoordinator internal constructor(
    private val processorFactory: (
        resultSink: (AlgorithmFrame) -> Unit,
        failureSink: (Long, Throwable) -> Unit
    ) -> EventAlgorithmProcessor,
    private val mailbox: LatestEventBatchMailbox = LatestEventBatchMailbox(),
    private val nanoTime: () -> Long = System::nanoTime
) : AutoCloseable {

    @Suppress("UNUSED_PARAMETER")
    constructor(context: Context) : this(
        processorFactory = { resultSink, failureSink ->
            VibrationFrequencyProcessor(resultSink, failureSink)
        }
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val drainScheduled = AtomicBoolean(false)
    private val admissionSkipped = AtomicLong(0L)
    private val lastPendingCopyNanos = AtomicLong(0L)

    @Volatile private var requestedEnabled = false
    @Volatile private var acceptingGeneration = NO_GENERATION
    @Volatile private var closed = false
    @Volatile private var processor: EventAlgorithmProcessor? = null

    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, "algorithm-coordinator").apply {
            isDaemon = true
            priority = (Thread.NORM_PRIORITY - 1).coerceAtLeast(Thread.MIN_PRIORITY)
        }
    }

    private val _status = MutableStateFlow(AlgorithmStatus())
    val status: StateFlow<AlgorithmStatus> = _status.asStateFlow()

    private val _latestFrame = MutableStateFlow<AlgorithmFrame?>(null)
    val latestFrame: StateFlow<AlgorithmFrame?> = _latestFrame.asStateFlow()

    /** Starts (or reuses) the processor on the dedicated worker. Never initializes it inline. */
    fun enable() {
        val nextGeneration: Long
        synchronized(lock) {
            if (closed || (requestedEnabled && _status.value.phase != AlgorithmPhase.OFF)) return
            requestedEnabled = true
            acceptingGeneration = NO_GENERATION
            nextGeneration = generation.incrementAndGet()
            mailbox.clear()
            _latestFrame.value = null
            _status.value = AlgorithmStatus(AlgorithmPhase.LOADING, nextGeneration)
        }
        executeWorker { enableOnWorker(nextGeneration) }
    }

    /** Stops admission immediately; cleanup is serialized behind any in-flight worker call. */
    fun disable() {
        synchronized(lock) {
            if (closed || (!requestedEnabled && _status.value.phase == AlgorithmPhase.OFF)) return
            requestedEnabled = false
            acceptingGeneration = NO_GENERATION
            val nextGeneration = generation.incrementAndGet()
            mailbox.clear()
            _latestFrame.value = null
            _status.value = AlgorithmStatus(AlgorithmPhase.OFF, nextGeneration)
        }
        executeWorker { processor?.reset() }
    }

    /**
     * Clears algorithm-side stream state after disconnect/reconnect without constructing a processor.
     * If the algorithm is enabled, admission resumes only after reset has run on the worker.
     */
    fun resetStream() {
        val nextGeneration: Long
        val resume: Boolean
        synchronized(lock) {
            if (closed) return
            acceptingGeneration = NO_GENERATION
            nextGeneration = generation.incrementAndGet()
            resume = requestedEnabled
            mailbox.clear()
            _latestFrame.value = null
            _status.value = AlgorithmStatus(
                if (resume) AlgorithmPhase.LOADING else AlgorithmPhase.OFF,
                nextGeneration
            )
        }
        executeWorker {
            processor?.reset()
            if (!isCurrentRequest(nextGeneration)) return@executeWorker
            val available = processor != null
            synchronized(lock) {
                if (!isCurrentRequest(nextGeneration)) return@synchronized
                if (available) {
                    acceptingGeneration = nextGeneration
                    _status.value = AlgorithmStatus(AlgorithmPhase.RUNNING, nextGeneration)
                } else {
                    acceptingGeneration = NO_GENERATION
                    _status.value = AlgorithmStatus(
                        AlgorithmPhase.ERROR,
                        nextGeneration,
                        "Algorithm processor is unavailable"
                    )
                }
            }
        }
    }

    /**
     * Called by the synchronous repository listener. OFF/LOADING is one volatile read and return;
     * RUNNING performs two bounded array copies into coordinator-owned storage.
     */
    fun offerEvents(xyp: IntArray, timestamps: IntArray, count: Int) {
        if (count <= 0) return
        val offered = synchronized(lock) {
            val currentGeneration = acceptingGeneration
            if (currentGeneration == NO_GENERATION || closed) return@synchronized false
            if (mailbox.hasPending()) {
                val now = nanoTime()
                val previous = lastPendingCopyNanos.get()
                if ((previous != 0L && now - previous < MIN_PENDING_REPLACE_NANOS) ||
                    !lastPendingCopyNanos.compareAndSet(previous, now)
                ) {
                    admissionSkipped.incrementAndGet()
                    return@synchronized false
                }
            }
            mailbox.offer(xyp, timestamps, count, currentGeneration)
        }
        if (offered) scheduleDrain()
    }

    fun metricsSnapshot(): AlgorithmMetrics {
        val queue = mailbox.metricsSnapshot()
        return AlgorithmMetrics(
            engine = processor?.metricsSnapshot() ?: AlgorithmEngineMetrics(),
            offeredBatches = queue.offered,
            replacedBatches = queue.replaced,
            admissionSkippedBatches = admissionSkipped.get(),
            truncatedBatches = queue.truncated,
            copyNanos = queue.copyNs
        )
    }

    private fun enableOnWorker(targetGeneration: Long) {
        if (!isCurrentRequest(targetGeneration)) return
        val existing = processor
        val candidate = if (existing == null) {
            try {
                processorFactory(::publishFrame, ::publishError)
            } catch (error: Throwable) {
                publishError(targetGeneration, error)
                return
            }
        } else existing

        var accepted = false
        var retainedForPendingRequest = false
        synchronized(lock) {
            if (isCurrentRequest(targetGeneration)) {
                if (existing == null) processor = candidate
                acceptingGeneration = targetGeneration
                _status.value = AlgorithmStatus(AlgorithmPhase.RUNNING, targetGeneration)
                accepted = true
            } else if (existing == null && !closed && requestedEnabled && processor == null) {
                // A reset or quick off/on changed generation while loading. Reuse the completed
                // session; the already queued lifecycle command will reset it before admission.
                processor = candidate
                retainedForPendingRequest = true
            }
        }
        // disable() may win while factory is still loading. Never retain that cancelled session.
        if (!accepted && !retainedForPendingRequest && existing == null) {
            runCatching { candidate.close() }
        }
    }

    private fun scheduleDrain() {
        if (!drainScheduled.compareAndSet(false, true)) return
        if (!executeWorker(::drainOne)) drainScheduled.set(false)
    }

    /** Processes one batch so lifecycle commands can interleave with sustained event input. */
    private fun drainOne() {
        val batch = mailbox.poll()
        if (batch != null) {
            try {
                if (acceptingGeneration == batch.generation) {
                    processor?.processEvents(batch.xyp, batch.ts, batch.count, batch.generation)
                }
            } catch (error: Throwable) {
                publishError(batch.generation, error)
            } finally {
                mailbox.release(batch)
            }
        }

        drainScheduled.set(false)
        if (mailbox.hasPending() && acceptingGeneration != NO_GENERATION) scheduleDrain()
    }

    private fun publishFrame(frame: AlgorithmFrame) {
        synchronized(lock) {
            if (!closed && requestedEnabled && acceptingGeneration == frame.streamGeneration) {
                _latestFrame.value = frame
            }
        }
    }

    private fun publishError(targetGeneration: Long, error: Throwable) {
        val message = "${error.javaClass.simpleName}: ${error.message ?: "unknown error"}"
        synchronized(lock) {
            if (!isCurrentRequest(targetGeneration)) return
            acceptingGeneration = NO_GENERATION
            mailbox.clear()
            _status.value = AlgorithmStatus(AlgorithmPhase.ERROR, targetGeneration, message)
        }
        runCatching { android.util.Log.e("AlgorithmCoordinator", "algorithm failure", error) }
    }

    private fun isCurrentRequest(targetGeneration: Long): Boolean =
        !closed && requestedEnabled && generation.get() == targetGeneration

    private fun executeWorker(task: () -> Unit): Boolean = try {
        executor.execute(task)
        true
    } catch (_: RejectedExecutionException) {
        false
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            requestedEnabled = false
            acceptingGeneration = NO_GENERATION
            mailbox.clear()
            _latestFrame.value = null
            _status.value = AlgorithmStatus(AlgorithmPhase.OFF, generation.incrementAndGet())
        }
        executeWorker {
            runCatching { processor?.reset() }
            runCatching { processor?.close() }
            processor = null
        }
        executor.shutdown()
        if (!executor.awaitTermination(3, TimeUnit.SECONDS)) executor.shutdownNow()
    }

    private companion object {
        const val NO_GENERATION = -1L
        const val MIN_PENDING_REPLACE_NANOS = 8_000_000L
    }
}
