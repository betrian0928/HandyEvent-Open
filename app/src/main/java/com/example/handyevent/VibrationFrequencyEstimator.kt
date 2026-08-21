package com.example.handyevent

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/** Pure-JVM dominant-period estimator used by the event vibration processor. */
internal object VibrationFrequencyEstimator {

    data class Estimate(
        val frequencyHz: Float,
        val confidence: Float,
        val periodSamples: Float,
        val correlation: Float
    )

    /**
     * Estimates the first strong autocorrelation peak in [minFrequencyHz, maxFrequencyHz].
     * A linear trend is removed first so slow event-rate drift does not masquerade as vibration.
     */
    fun estimate(
        signal: FloatArray,
        sampleRateHz: Float,
        minFrequencyHz: Float,
        maxFrequencyHz: Float
    ): Estimate? {
        require(sampleRateHz > 0f)
        require(minFrequencyHz > 0f && maxFrequencyHz > minFrequencyHz)
        if (signal.size < 16) return null

        val minLag = max(2, ceil(sampleRateHz / maxFrequencyHz).toInt())
        val maxLag = floor(sampleRateHz / minFrequencyHz).toInt()
            .coerceAtMost(signal.size / 2)
        if (maxLag <= minLag + 1) return null

        val centered = FloatArray(signal.size)
        val middle = (signal.size - 1) * 0.5
        var mean = 0.0
        for (value in signal) mean += value
        mean /= signal.size

        var indexEnergy = 0.0
        var indexSignal = 0.0
        for (i in signal.indices) {
            val x = i - middle
            indexEnergy += x * x
            indexSignal += x * (signal[i] - mean)
        }
        val slope = if (indexEnergy > 0.0) indexSignal / indexEnergy else 0.0

        var energy = 0.0
        var minValue = Float.POSITIVE_INFINITY
        var maxValue = Float.NEGATIVE_INFINITY
        for (i in signal.indices) {
            val value = (signal[i] - mean - slope * (i - middle)).toFloat()
            centered[i] = value
            energy += value * value
            if (signal[i] < minValue) minValue = signal[i]
            if (signal[i] > maxValue) maxValue = signal[i]
        }
        if (energy < MIN_ENERGY || maxValue - minValue < MIN_RANGE) return null

        val correlations = FloatArray(maxLag + 2) { Float.NaN }
        for (lag in minLag..maxLag) {
            var xy = 0.0
            var xx = 0.0
            var yy = 0.0
            for (i in lag until centered.size) {
                val a = centered[i]
                val b = centered[i - lag]
                xy += a * b
                xx += a * a
                yy += b * b
            }
            val denominator = sqrt(xx * yy)
            correlations[lag] = if (denominator > MIN_ENERGY) {
                (xy / denominator).toFloat().coerceIn(-1f, 1f)
            } else {
                -1f
            }
        }

        var strongestLag = -1
        var strongestCorrelation = MIN_CORRELATION
        for (lag in (minLag + 1) until maxLag) {
            val value = correlations[lag]
            if (value >= correlations[lag - 1] && value > correlations[lag + 1] &&
                value > strongestCorrelation
            ) {
                strongestLag = lag
                strongestCorrelation = value
            }
        }
        if (strongestLag < 0) return null

        // Autocorrelation also peaks at 2T, 3T... Prefer the first strong local peak (T).
        val acceptance = max(MIN_CORRELATION, strongestCorrelation * FIRST_PEAK_RATIO)
        var selectedLag = strongestLag
        for (lag in (minLag + 1)..strongestLag) {
            val value = correlations[lag]
            if (value >= acceptance && value >= correlations[lag - 1] &&
                value > correlations[lag + 1]
            ) {
                selectedLag = lag
                break
            }
        }

        val left = correlations[selectedLag - 1]
        val center = correlations[selectedLag]
        val right = correlations[selectedLag + 1]
        val curvature = left - 2f * center + right
        val offset = if (kotlin.math.abs(curvature) > 1e-6f) {
            (0.5f * (left - right) / curvature).coerceIn(-0.5f, 0.5f)
        } else {
            0f
        }
        val period = selectedLag + offset
        val frequency = sampleRateHz / period
        if (!frequency.isFinite() || frequency !in minFrequencyHz..maxFrequencyHz) return null

        val confidence = ((center - MIN_CORRELATION) / (1f - MIN_CORRELATION))
            .coerceIn(0f, 1f)
        return Estimate(frequency, confidence, period, center)
    }

    private const val MIN_CORRELATION = 0.28f
    private const val FIRST_PEAK_RATIO = 0.82f
    private const val MIN_ENERGY = 1e-6
    private const val MIN_RANGE = 1e-4f
}
