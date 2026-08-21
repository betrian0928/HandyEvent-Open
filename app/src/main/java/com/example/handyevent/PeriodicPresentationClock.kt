package com.example.handyevent

/** Fixed sensor-time presentation clock independent of producer batch timing. */
internal class PeriodicPresentationClock {
    var observedFramePeriodUs: Double = 16_667.0
        private set

    private var displayTimestampUs = 0
    private var lastWallNs = 0L
    private var lastInputTimestampUs = 0
    private var remainderUs = 0.0

    fun reset() {
        displayTimestampUs = 0
        lastWallNs = 0L
        lastInputTimestampUs = 0
        remainderUs = 0.0
        observedFramePeriodUs = 16_667.0
    }

    fun advance(
        latestInputTimestampUs: Int,
        wallNs: Long,
        targetRefreshHz: Float,
        rate: Float
    ): Int {
        val inputReset = lastInputTimestampUs != 0 &&
            latestInputTimestampUs < lastInputTimestampUs
        if (displayTimestampUs == 0 || inputReset) {
            displayTimestampUs = latestInputTimestampUs
            lastWallNs = wallNs
            lastInputTimestampUs = latestInputTimestampUs
            remainderUs = 0.0
            return displayTimestampUs
        }

        val wallDeltaUs = if (lastWallNs == 0L) 0.0 else
            ((wallNs - lastWallNs).coerceAtLeast(0L) / 1_000.0).coerceAtMost(50_000.0)
        lastWallNs = wallNs
        lastInputTimestampUs = latestInputTimestampUs
        if (wallDeltaUs in 4_000.0..40_000.0) {
            observedFramePeriodUs = observedFramePeriodUs * 0.9 + wallDeltaUs * 0.1
        }

        val periodUs = 1_000_000.0 / targetRefreshHz.coerceAtLeast(1f)
        val inputLagUs = latestInputTimestampUs - displayTimestampUs
        if (inputLagUs > periodUs * 3.0) {
            // A resumed USB burst must not leave presentation permanently behind. Keep one
            // complete frame of queued events as safety margin and skip only stale preview time.
            displayTimestampUs = latestInputTimestampUs - periodUs.toInt()
            remainderUs = 0.0
        }
        remainderUs += wallDeltaUs * rate.coerceIn(0.1f, 8f)
        val periods = (remainderUs / periodUs).toInt()
        if (periods > 0) {
            val proposed = displayTimestampUs + (periods * periodUs).toInt()
            // USB transfer completion is bursty. Extrapolating without a bound can run the
            // presentation clock tens of milliseconds past the newest queued event, making
            // every pixel expire for one frame. Playback advances latestInputTimestampUs
            // explicitly through true quiet intervals, so this live cap does not hide them.
            // EventRenderer keeps at least two presentation periods in its effective
            // accumulation window, so this bound permits 120 Hz and 2× catch-up without
            // allowing the visualization to age past every queued event.
            val newestSafeTimestampUs = latestInputTimestampUs + (periodUs * 2.0).toInt()
            displayTimestampUs = minOf(proposed, newestSafeTimestampUs)
            remainderUs -= periods * periodUs
        }
        return displayTimestampUs
    }
}
