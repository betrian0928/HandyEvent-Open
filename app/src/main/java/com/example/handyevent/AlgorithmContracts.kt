package com.example.handyevent

/** Coordinates algorithm work without leaking detector-specific types into the UI. */
enum class AlgorithmPhase { OFF, LOADING, RUNNING, ERROR }

data class AlgorithmStatus(
    val phase: AlgorithmPhase = AlgorithmPhase.OFF,
    val generation: Long = 0L,
    val message: String? = null
)

data class SensorGeometry(
    val width: Int,
    val height: Int
)

data class AlgorithmBox(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float
)

data class AlgorithmDetection(
    val classId: Int,
    val label: String,
    val score: Float,
    val box: AlgorithmBox
)

enum class VibrationSignalKind { TOTAL_ACTIVITY, SIGNED_POLARITY }

/** P0 vibration result. RPM is only valid when one measured period equals one revolution. */
data class VibrationFrequencyResult(
    val frequencyHz: Float?,
    val rpmAssumingOnePulse: Float?,
    val confidence: Float,
    val eventsPerSecond: Float,
    val roi: AlgorithmBox,
    val signalKind: VibrationSignalKind
)

/** Immutable result in sensor-native, top-left coordinates. */
data class AlgorithmFrame(
    val algorithmId: String,
    val streamGeneration: Long,
    val windowStartTimestampUs: Long,
    val windowEndTimestampUs: Long,
    val geometry: SensorGeometry,
    val detections: List<AlgorithmDetection>,
    val inferenceMs: Long,
    val vibration: VibrationFrequencyResult? = null
)

data class AlgorithmEngineMetrics(
    val lastInferenceMs: Long = 0L,
    val inferenceStarts: Long = 0L,
    val inferenceCompletions: Long = 0L,
    val lastWindowAgeUs: Long = 0L,
    val lastError: String? = null
)

data class AlgorithmMetrics(
    val engine: AlgorithmEngineMetrics = AlgorithmEngineMetrics(),
    val offeredBatches: Long = 0L,
    val replacedBatches: Long = 0L,
    val admissionSkippedBatches: Long = 0L,
    val truncatedBatches: Long = 0L,
    val copyNanos: Long = 0L
)

internal interface EventAlgorithmProcessor : AutoCloseable {
    fun processEvents(xyp: IntArray, timestamps: IntArray, count: Int, streamGeneration: Long)
    fun reset()
    fun metricsSnapshot(): AlgorithmEngineMetrics
}
