package com.example.handyevent

/**
 * A two-slot, latest-wins hand-off for decoded event batches.
 *
 * The producer synchronously copies every accepted offer into one of two preallocated slots,
 * so the caller may immediately reuse or mutate its input arrays. At most one slot can be held
 * by a consumer ([processing]) and at most one slot can be waiting ([pending]). If another batch
 * arrives while one is already pending, the pending slot is overwritten with the newer batch.
 * The slot currently being processed is never modified.
 *
 * [poll] and [release] deliberately form an ownership pair. A consumer may read a returned
 * [Batch] until it calls [release], and must not retain the batch or its arrays afterwards.
 */
class LatestEventBatchMailbox internal constructor(
    val capacity: Int,
    private val nanoTime: () -> Long
) {
    constructor(capacity: Int = DEFAULT_CAPACITY) : this(capacity, System::nanoTime)

    init {
        require(capacity > 0) { "capacity must be positive" }
    }

    /** A preallocated mailbox slot. Its arrays remain stable for the lifetime of the mailbox. */
    class Batch internal constructor(capacity: Int) {
        val xyp: IntArray = IntArray(capacity)
        val ts: IntArray = IntArray(capacity)

        var count: Int = 0
            internal set

        var generation: Long = 0L
            internal set
    }

    /** Cumulative counters since construction. [truncated] counts offers, not omitted events. */
    data class Metrics(
        val offered: Long,
        val replaced: Long,
        val truncated: Long,
        val copyNs: Long
    )

    private val lock = Any()
    private val slots = arrayOf(Batch(capacity), Batch(capacity))

    private var processing: Batch? = null
    private var pending: Batch? = null

    private var offeredCount = 0L
    private var replacedCount = 0L
    private var truncatedCount = 0L
    private var totalCopyNs = 0L

    /**
     * Copies and publishes the newest batch.
     *
     * A non-negative [count] is always accepted. If it exceeds [capacity] or either source array,
     * the common available prefix is published and the truncation counter is incremented. The
     * return value is false only for a negative count, which is rejected without changing state.
     */
    fun offer(xyp: IntArray, ts: IntArray, count: Int, generation: Long): Boolean {
        if (count < 0) return false

        synchronized(lock) {
            val replacingPending = pending != null
            val target = pending ?: freeSlotLocked()
            val copiedCount = minOf(count, capacity, xyp.size, ts.size)

            val copyStartNs = nanoTime()
            xyp.copyInto(target.xyp, endIndex = copiedCount)
            ts.copyInto(target.ts, endIndex = copiedCount)
            val elapsedNs = (nanoTime() - copyStartNs).coerceAtLeast(0L)

            target.count = copiedCount
            target.generation = generation
            pending = target

            offeredCount++
            if (replacingPending) replacedCount++
            if (copiedCount < count) truncatedCount++
            totalCopyNs += elapsedNs
        }
        return true
    }

    /**
     * Acquires the pending batch for processing, or returns null.
     *
     * Only one consumer can own a batch at once. Processing happens outside the mailbox lock;
     * producers remain free to copy into the other slot while the returned arrays are in use.
     */
    fun poll(): Batch? = synchronized(lock) {
        if (processing != null) return@synchronized null
        val batch = pending ?: return@synchronized null
        pending = null
        processing = batch
        batch
    }

    /** Releases the exact batch returned by [poll], making its slot writable again. */
    fun release(batch: Batch) {
        synchronized(lock) {
            require(slots.any { it === batch }) { "batch does not belong to this mailbox" }
            check(processing === batch) { "batch is not the currently processing slot" }
            processing = null
        }
    }

    /**
     * Discards only the unread pending batch. A batch already owned by a consumer remains valid
     * until [release] and is never cleared or overwritten underneath that consumer.
     */
    fun clear() {
        synchronized(lock) {
            pending = null
        }
    }

    fun hasPending(): Boolean = synchronized(lock) { pending != null }

    fun metricsSnapshot(): Metrics = synchronized(lock) {
        Metrics(
            offered = offeredCount,
            replaced = replacedCount,
            truncated = truncatedCount,
            copyNs = totalCopyNs
        )
    }

    /** Called only while [lock] is held and only when no pending slot exists. */
    private fun freeSlotLocked(): Batch {
        return if (slots[0] !== processing) slots[0] else slots[1]
    }

    companion object {
        const val DEFAULT_CAPACITY = 300_000
    }
}
