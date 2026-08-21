package com.example.handyevent

import java.util.concurrent.atomic.AtomicLong

/**
 * Bounded SPSC queue that preserves the sensor timestamp of every preview event.
 *
 * USB/file decoding is the sole producer and the render thread is the sole
 * consumer. The consumer drains only events due for a fixed presentation time;
 * file/USB batch boundaries therefore cannot become display frame boundaries.
 */
internal class EventTimelineQueue(capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0 && capacity and (capacity - 1) == 0) {
            "capacity must be a power of two"
        }
    }

    private val xyp = IntArray(capacity)
    private val timestamps = IntArray(capacity)
    private val mask = capacity - 1

    private var producerSequence = 0L
    private var consumerSequence = 0L
    private var consumerLastDrainedTimestamp = 0
    private val publishedWrite = AtomicLong(0L)
    private val publishedRead = AtomicLong(0L)
    private val dropped = AtomicLong(0L)
    private var producerLastAcceptedTimestamp = 0

    fun offerBatch(
        xypSource: IntArray,
        timestampSource: IntArray,
        offset: Int,
        count: Int
    ): Int = offerSampledBatch(xypSource, timestampSource, offset, count, count)

    /**
     * Offers at most [sampleLimit] events, choosing the newest event in evenly-sized
     * source bins. Sensor resolution and time coverage remain full; only redundant
     * preview events are reduced. Intentionally unsampled events are not overflows.
     */
    fun offerSampledBatch(
        xypSource: IntArray,
        timestampSource: IntArray,
        offset: Int,
        count: Int,
        sampleLimit: Int
    ): Int {
        val start = offset.coerceAtLeast(0)
        val end = minOf(
            start + count.coerceAtLeast(0),
            xypSource.size,
            timestampSource.size
        )
        val sourceCount = (end - start).coerceAtLeast(0)
        val samples = minOf(sourceCount, sampleLimit.coerceAtLeast(0))
        if (samples == 0) return 0
        var write = producerSequence
        var accepted = 0
        var droppedHere = 0L
        val read = publishedRead.get()

        for (sample in 0 until samples) {
            val relativeIndex = ((((sample + 1).toLong() * sourceCount) / samples) - 1L)
                .toInt().coerceIn(0, sourceCount - 1)
            val i = start + relativeIndex
            val packed = xypSource[i]
            if (write - read >= xyp.size) {
                droppedHere += (samples - sample).toLong()
                break
            }
            val slot = (write and mask.toLong()).toInt()
            xyp[slot] = packed
            timestamps[slot] = timestampSource[i]
            producerLastAcceptedTimestamp = timestampSource[i]
            write++
            accepted++
        }

        producerSequence = write
        publishedWrite.lazySet(write)
        if (droppedHere > 0) dropped.addAndGet(droppedHere)
        return accepted
    }

    /** Producer-thread only; valid after a non-zero offer result. */
    fun lastAcceptedTimestamp(): Int = producerLastAcceptedTimestamp

    /** Drain timestamp-ordered events no newer than [presentationTimestampUs]. */
    fun drainUntil(
        presentationTimestampUs: Int,
        maxItems: Int = Int.MAX_VALUE,
        consume: (packedXyp: Int, timestampUs: Int) -> Unit
    ): Int {
        val availableEnd = publishedWrite.get()
        val itemLimit = maxItems.coerceAtLeast(0)
        var read = consumerSequence
        var drained = 0
        var sincePublish = 0

        while (read < availableEnd && drained < itemLimit) {
            val slot = (read and mask.toLong()).toInt()
            val timestamp = timestamps[slot]
            if (timestamp > presentationTimestampUs) break
            consume(xyp[slot], timestamp)
            consumerLastDrainedTimestamp = timestamp
            read++
            drained++
            sincePublish++
            if (sincePublish == PUBLISH_READ_EVERY) {
                publishedRead.lazySet(read)
                sincePublish = 0
            }
        }

        consumerSequence = read
        publishedRead.lazySet(read)
        return drained
    }

    /**
     * Render-thread only. If due events remain behind the per-frame budget, draw at
     * the timestamp actually applied to pixel state instead of expiring that state
     * against a future timestamp.
     */
    fun safePresentationTimestamp(requestedTimestampUs: Int): Int {
        val availableEnd = publishedWrite.get()
        if (consumerSequence >= availableEnd || consumerLastDrainedTimestamp == 0) {
            return requestedTimestampUs
        }
        val nextSlot = (consumerSequence and mask.toLong()).toInt()
        return if (timestamps[nextSlot] <= requestedTimestampUs)
            minOf(requestedTimestampUs, consumerLastDrainedTimestamp)
        else requestedTimestampUs
    }

    fun depth(): Int = (publishedWrite.get() - publishedRead.get())
        .coerceIn(0L, xyp.size.toLong()).toInt()

    fun overflowCount(): Long = dropped.get()

    /** Call only at a stopped producer/render lifecycle boundary. */
    fun clear() {
        producerSequence = 0L
        consumerSequence = 0L
        consumerLastDrainedTimestamp = 0
        publishedWrite.set(0L)
        publishedRead.set(0L)
        dropped.set(0L)
        producerLastAcceptedTimestamp = 0
    }

    companion object {
        // 2,097,152 events = 16 MB. This covers well over one display period
        // even during dense motion while remaining modest on modern phones.
        const val DEFAULT_CAPACITY = 1 shl 21
        private const val PUBLISH_READ_EVERY = 4096
    }
}
