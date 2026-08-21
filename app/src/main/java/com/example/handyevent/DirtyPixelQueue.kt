package com.example.handyevent

import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * Single-producer/single-consumer queue for dirty sensor pixels.
 *
 * The USB/playback thread is the only producer and the render thread is the only
 * consumer. A pixel is coalesced while it is pending: the producer keeps writing
 * its latest timestamp/polarity in EventRenderer, while this queue stores only
 * the pixel index. The consumer clears the pending flag *before* reading that
 * latest state, so an event racing with the drain is either included in the
 * current frame or safely enqueued for the next one.
 */
internal class DirtyPixelQueue(
    private val pixelCount: Int,
    capacity: Int = DEFAULT_CAPACITY
) {
    init {
        require(pixelCount > 0)
        require(capacity > 0 && capacity and (capacity - 1) == 0) {
            "capacity must be a power of two"
        }
        require(capacity >= pixelCount) {
            "capacity must cover every sensor pixel"
        }
    }

    private val buffer = IntArray(capacity)
    private val mask = capacity - 1
    private val pending = AtomicIntegerArray(pixelCount)

    // Only the producer writes producerSequence; only the consumer writes
    // consumerSequence. Published copies provide the cross-thread barriers.
    private var producerSequence = 0L
    private var consumerSequence = 0L
    private val publishedWrite = AtomicLong(0L)
    private val publishedRead = AtomicLong(0L)
    private val overflowCounter = AtomicLong(0L)

    fun offer(pixelIndex: Int): Boolean {
        if (pixelIndex !in 0 until pixelCount) return false
        if (pending.get(pixelIndex) != 0) return true
        if (!pending.compareAndSet(pixelIndex, 0, 1)) return true

        val write = producerSequence
        if (write - publishedRead.get() >= buffer.size) {
            // Crucially, do not set pending[] on failure. A later event for this
            // pixel can retry instead of becoming permanently stranded.
            pending.set(pixelIndex, 0)
            overflowCounter.incrementAndGet()
            return false
        }

        buffer[(write and mask.toLong()).toInt()] = pixelIndex
        producerSequence = write + 1
        publishedWrite.lazySet(producerSequence)
        return true
    }

    /** Drains a stable producer snapshot without resetting a shared counter. */
    fun drain(maxItems: Int = Int.MAX_VALUE, consume: (Int) -> Unit): Int {
        val start = consumerSequence
        val end = minOf(publishedWrite.get(), consumerSequence + maxItems.coerceAtLeast(0).toLong())
        var read = consumerSequence
        var sincePublish = 0

        while (read < end) {
            val pixelIndex = buffer[(read and mask.toLong()).toInt()]
            // Clear first. See the class-level race contract.
            pending.set(pixelIndex, 0)
            consume(pixelIndex)
            read++
            sincePublish++

            // Free slots during a large drain so the producer cannot observe a
            // falsely full ring while the consumer is already making progress.
            if (sincePublish == PUBLISH_READ_EVERY) {
                publishedRead.lazySet(read)
                sincePublish = 0
            }
        }

        consumerSequence = read
        publishedRead.lazySet(read)
        return (read - start).toInt()
    }

    fun depth(): Int = (publishedWrite.get() - publishedRead.get())
        .coerceIn(0L, buffer.size.toLong()).toInt()

    fun overflowCount(): Long = overflowCounter.get()

    /** Call only while event production is stopped (connect/start boundary). */
    fun clear() {
        for (i in 0 until pixelCount) pending.set(i, 0)
        producerSequence = 0L
        consumerSequence = 0L
        publishedWrite.set(0L)
        publishedRead.set(0L)
        overflowCounter.set(0L)
    }

    companion object {
        // Two full sensor frames. This also covers entries re-enqueued while a
        // previous frame is being consumed, without silently dropping updates.
        const val DEFAULT_CAPACITY = 1 shl 21
        private const val PUBLISH_READ_EVERY = 4096
    }
}
