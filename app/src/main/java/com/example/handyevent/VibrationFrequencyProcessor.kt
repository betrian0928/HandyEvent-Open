package com.example.handyevent

import java.util.Arrays
import java.util.Locale

/**
 * P0 event-only vibration meter.
 *
 * Events are accumulated in 1 ms bins over an 8x5 spatial grid. The most active cell is
 * analyzed with autocorrelation every 200 ms. This is deliberately independent of the USB,
 * decoder and RAW recording path; [AlgorithmCoordinator] owns and feeds this processor.
 */
internal class VibrationFrequencyProcessor(
    private val resultSink: (AlgorithmFrame) -> Unit,
    private val failureSink: (Long, Throwable) -> Unit
) : EventAlgorithmProcessor {

    private val binIds = LongArray(WINDOW_BINS) { EMPTY_BIN }
    private val activity = IntArray(WINDOW_BINS * CELL_COUNT)
    private val polarity = IntArray(WINDOW_BINS * CELL_COUNT)
    private val cellTotals = LongArray(CELL_COUNT)
    private val totalSignal = FloatArray(WINDOW_BINS)
    private val signedSignal = FloatArray(WINDOW_BINS)

    private var timestampEpoch = 0L
    private var lastRawTimestamp = UNSET_TIMESTAMP
    private var firstBin = EMPTY_BIN
    private var newestBin = EMPTY_BIN
    private var lastAnalysisBin = EMPTY_BIN
    private var selectedCell = -1
    private var closed = false

    @Volatile private var lastAnalysisMs = 0L
    @Volatile private var analysisStarts = 0L
    @Volatile private var analysisCompletions = 0L
    @Volatile private var lastWindowAgeUs = 0L
    @Volatile private var lastError: String? = null

    override fun processEvents(
        xyp: IntArray,
        timestamps: IntArray,
        count: Int,
        streamGeneration: Long
    ) {
        if (closed || count <= 0) return
        val safeCount = minOf(count, xyp.size, timestamps.size)
        val stride = ((safeCount + MAX_SAMPLED_EVENTS_PER_BATCH - 1) /
            MAX_SAMPLED_EVENTS_PER_BATCH).coerceAtLeast(1)
        var index = 0
        while (index < safeCount) {
            accumulateEvent(xyp[index], timestamps[index], stride)
            index += stride
        }

        if (newestBin == EMPTY_BIN || firstBin == EMPTY_BIN) return
        lastWindowAgeUs = (newestBin - firstBin + 1L)
            .coerceAtMost(WINDOW_BINS.toLong()) * BIN_WIDTH_US
        if (newestBin - firstBin + 1L < MIN_ANALYSIS_BINS) return
        if (lastAnalysisBin != EMPTY_BIN && newestBin - lastAnalysisBin < ANALYSIS_INTERVAL_BINS) return
        lastAnalysisBin = newestBin
        analyze(streamGeneration)
    }

    private fun accumulateEvent(packed: Int, rawTimestamp: Int, weight: Int) {
        val timestampUs = unwrapTimestamp(rawTimestamp.toLong() and UINT_MASK)
        val bin = timestampUs / BIN_WIDTH_US
        if (firstBin == EMPTY_BIN) firstBin = bin
        if (newestBin == EMPTY_BIN || bin > newestBin) newestBin = bin
        if (bin < newestBin - WINDOW_BINS + 1L) return

        val x = packed ushr 11
        val y = (packed ushr 1) and 0x3FF
        if (x !in 0 until SENSOR_WIDTH || y !in 0 until SENSOR_HEIGHT) return

        val slot = floorMod(bin, WINDOW_BINS)
        if (binIds[slot] != bin) clearSlot(slot, bin)
        val cellX = x * GRID_COLUMNS / SENSOR_WIDTH
        val cellY = y * GRID_ROWS / SENSOR_HEIGHT
        val index = slot * CELL_COUNT + cellY * GRID_COLUMNS + cellX
        activity[index] = if (activity[index] >= Int.MAX_VALUE - weight) {
            Int.MAX_VALUE
        } else {
            activity[index] + weight
        }
        val delta = if (packed and 1 == 1) weight else -weight
        polarity[index] = (polarity[index] + delta)
            .coerceIn(-MAX_BIN_POLARITY, MAX_BIN_POLARITY)
    }

    private fun analyze(streamGeneration: Long) {
        analysisStarts++
        val startedNs = System.nanoTime()
        try {
            Arrays.fill(cellTotals, 0L)
            val oldestBin = newestBin - WINDOW_BINS + 1L
            for (offset in 0 until WINDOW_BINS) {
                val bin = oldestBin + offset
                val slot = floorMod(bin, WINDOW_BINS)
                if (binIds[slot] != bin) continue
                val base = slot * CELL_COUNT
                for (cell in 0 until CELL_COUNT) {
                    cellTotals[cell] += activity[base + cell].toLong()
                }
            }

            val strongestCell = cellTotals.indices.maxByOrNull { cellTotals[it] } ?: return
            selectedCell = chooseStableCell(strongestCell)
            val activeEvents = cellTotals[selectedCell]

            for (offset in 0 until WINDOW_BINS) {
                val bin = oldestBin + offset
                val slot = floorMod(bin, WINDOW_BINS)
                if (binIds[slot] == bin) {
                    val index = slot * CELL_COUNT + selectedCell
                    totalSignal[offset] = activity[index].toFloat()
                    signedSignal[offset] = polarity[index].toFloat()
                } else {
                    totalSignal[offset] = 0f
                    signedSignal[offset] = 0f
                }
            }

            val totalEstimate = VibrationFrequencyEstimator.estimate(
                totalSignal, SAMPLE_RATE_HZ, MIN_FREQUENCY_HZ, MAX_FREQUENCY_HZ
            )
            val signedEstimate = VibrationFrequencyEstimator.estimate(
                signedSignal, SAMPLE_RATE_HZ, MIN_FREQUENCY_HZ, MAX_FREQUENCY_HZ
            )
            val estimate = chooseEstimate(totalEstimate, signedEstimate)
            val activityFactor = (activeEvents.toFloat() / EVENTS_FOR_FULL_CONFIDENCE)
                .coerceIn(0f, 1f)
            val confidence = (estimate?.confidence ?: 0f) * activityFactor
            val stable = estimate != null && confidence >= MIN_RESULT_CONFIDENCE
            val frequencyHz = if (stable) estimate.frequencyHz else null
            val roi = cellBox(selectedCell)
            val eventRate = activeEvents * SAMPLE_RATE_HZ / WINDOW_BINS

            lastAnalysisMs = (System.nanoTime() - startedNs) / 1_000_000L
            val vibration = VibrationFrequencyResult(
                frequencyHz = frequencyHz,
                rpmAssumingOnePulse = frequencyHz?.times(60f),
                confidence = confidence,
                eventsPerSecond = eventRate,
                roi = roi,
                signalKind = if (estimate != null && estimate === signedEstimate) {
                    VibrationSignalKind.SIGNED_POLARITY
                } else {
                    VibrationSignalKind.TOTAL_ACTIVITY
                }
            )
            val detections = listOf(
                AlgorithmDetection(
                    classId = VIBRATION_CLASS_ID,
                    label = frequencyHz?.let { String.format(Locale.US, "%.1f Hz", it) }
                        ?: "分析区域",
                    score = confidence,
                    box = roi
                )
            )
            resultSink(
                AlgorithmFrame(
                    algorithmId = ALGORITHM_ID,
                    streamGeneration = streamGeneration,
                    windowStartTimestampUs = oldestBin * BIN_WIDTH_US,
                    windowEndTimestampUs = (newestBin + 1L) * BIN_WIDTH_US,
                    geometry = SensorGeometry(SENSOR_WIDTH, SENSOR_HEIGHT),
                    detections = detections,
                    inferenceMs = lastAnalysisMs,
                    vibration = vibration
                )
            )
            analysisCompletions++
            lastError = null
        } catch (error: Throwable) {
            lastError = "${error.javaClass.simpleName}: ${error.message}"
            failureSink(streamGeneration, error)
        }
    }

    private fun chooseStableCell(strongestCell: Int): Int {
        if (selectedCell !in 0 until CELL_COUNT) return strongestCell
        val current = cellTotals[selectedCell]
        val challenger = cellTotals[strongestCell]
        return if (challenger > current * CELL_SWITCH_RATIO) strongestCell else selectedCell
    }

    private fun chooseEstimate(
        total: VibrationFrequencyEstimator.Estimate?,
        signed: VibrationFrequencyEstimator.Estimate?
    ): VibrationFrequencyEstimator.Estimate? {
        if (total == null) return signed
        if (signed == null) return total
        val harmonicRatio = total.frequencyHz / signed.frequencyHz
        if (harmonicRatio in 1.8f..2.2f && signed.confidence >= total.confidence * 0.55f) {
            return signed
        }
        return if (signed.confidence > total.confidence) signed else total
    }

    private fun cellBox(cell: Int): AlgorithmBox {
        val column = cell % GRID_COLUMNS
        val row = cell / GRID_COLUMNS
        return AlgorithmBox(
            x1 = column * SENSOR_WIDTH.toFloat() / GRID_COLUMNS,
            y1 = row * SENSOR_HEIGHT.toFloat() / GRID_ROWS,
            x2 = (column + 1) * SENSOR_WIDTH.toFloat() / GRID_COLUMNS,
            y2 = (row + 1) * SENSOR_HEIGHT.toFloat() / GRID_ROWS
        )
    }

    private fun unwrapTimestamp(raw: Long): Long {
        val previous = lastRawTimestamp
        if (previous != UNSET_TIMESTAMP && raw < previous) {
            val backward = previous - raw
            when {
                backward > UINT_HALF_RANGE -> timestampEpoch += UINT_RANGE
                backward > TIMESTAMP_RESET_THRESHOLD_US -> {
                    clearSignal(keepTimestamp = false)
                    lastRawTimestamp = raw
                    return raw
                }
                else -> return timestampEpoch + raw
            }
        }
        if (previous == UNSET_TIMESTAMP || raw >= previous || previous - raw > UINT_HALF_RANGE) {
            lastRawTimestamp = raw
        }
        return timestampEpoch + raw
    }

    private fun clearSlot(slot: Int, bin: Long) {
        val from = slot * CELL_COUNT
        Arrays.fill(activity, from, from + CELL_COUNT, 0)
        Arrays.fill(polarity, from, from + CELL_COUNT, 0)
        binIds[slot] = bin
    }

    private fun clearSignal(keepTimestamp: Boolean) {
        Arrays.fill(binIds, EMPTY_BIN)
        Arrays.fill(activity, 0)
        Arrays.fill(polarity, 0)
        Arrays.fill(cellTotals, 0L)
        Arrays.fill(totalSignal, 0f)
        Arrays.fill(signedSignal, 0f)
        firstBin = EMPTY_BIN
        newestBin = EMPTY_BIN
        lastAnalysisBin = EMPTY_BIN
        selectedCell = -1
        lastWindowAgeUs = 0L
        if (!keepTimestamp) {
            timestampEpoch = 0L
            lastRawTimestamp = UNSET_TIMESTAMP
        }
    }

    override fun reset() = clearSignal(keepTimestamp = false)

    override fun metricsSnapshot() = AlgorithmEngineMetrics(
        lastInferenceMs = lastAnalysisMs,
        inferenceStarts = analysisStarts,
        inferenceCompletions = analysisCompletions,
        lastWindowAgeUs = lastWindowAgeUs,
        lastError = lastError
    )

    override fun close() {
        closed = true
        clearSignal(keepTimestamp = false)
    }

    private fun floorMod(value: Long, divisor: Int): Int {
        val result = value % divisor
        return if (result >= 0) result.toInt() else (result + divisor).toInt()
    }

    private companion object {
        const val ALGORITHM_ID = "event-vibration-frequency-v1"
        const val SENSOR_WIDTH = 1280
        const val SENSOR_HEIGHT = 720
        const val GRID_COLUMNS = 8
        const val GRID_ROWS = 5
        const val CELL_COUNT = GRID_COLUMNS * GRID_ROWS
        const val BIN_WIDTH_US = 1_000L
        const val WINDOW_BINS = 1_024
        const val MIN_ANALYSIS_BINS = 1_024L
        const val ANALYSIS_INTERVAL_BINS = 200L
        const val SAMPLE_RATE_HZ = 1_000f
        const val MAX_SAMPLED_EVENTS_PER_BATCH = 50_000
        const val MIN_FREQUENCY_HZ = 5f
        const val MAX_FREQUENCY_HZ = 250f
        const val EVENTS_FOR_FULL_CONFIDENCE = 2_000f
        const val MIN_RESULT_CONFIDENCE = 0.25f
        const val CELL_SWITCH_RATIO = 1.25
        const val MAX_BIN_POLARITY = 1_000_000
        const val VIBRATION_CLASS_ID = -10
        const val TIMESTAMP_RESET_THRESHOLD_US = 100_000L
        const val UINT_MASK = 0xFFFF_FFFFL
        const val UINT_RANGE = 0x1_0000_0000L
        const val UINT_HALF_RANGE = 0x8000_0000L
        const val UNSET_TIMESTAMP = -1L
        const val EMPTY_BIN = Long.MIN_VALUE
    }
}
