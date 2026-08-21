package com.example.handyevent

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VibrationFrequencyEstimatorTest {

    @Test
    fun sineWave_recoversFrequency() {
        val signal = FloatArray(1_024) { i ->
            (4.0 * sin(2.0 * PI * 50.0 * i / 1_000.0)).toFloat()
        }

        val estimate = VibrationFrequencyEstimator.estimate(signal, 1_000f, 5f, 250f)

        assertNotNull(estimate)
        assertTrue(abs(estimate!!.frequencyHz - 50f) < 0.6f)
        assertTrue(estimate.confidence > 0.8f)
    }

    @Test
    fun pulseTrain_recoversDominantPeriod() {
        val signal = FloatArray(1_024) { i -> if (i % 10 == 0) 8f else 0f }

        val estimate = VibrationFrequencyEstimator.estimate(signal, 1_000f, 5f, 250f)

        assertNotNull(estimate)
        assertTrue(abs(estimate!!.frequencyHz - 100f) < 1.0f)
        assertTrue(estimate.confidence > 0.7f)
    }

    @Test
    fun linearDriftWithoutPeriod_isRejected() {
        val signal = FloatArray(1_024) { it * 0.01f }

        assertNull(VibrationFrequencyEstimator.estimate(signal, 1_000f, 5f, 250f))
    }

    @Test
    fun constantSignal_isRejected() {
        val signal = FloatArray(1_024) { 7f }

        assertNull(VibrationFrequencyEstimator.estimate(signal, 1_000f, 5f, 250f))
    }
}
