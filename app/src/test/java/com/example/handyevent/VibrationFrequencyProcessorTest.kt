package com.example.handyevent

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VibrationFrequencyProcessorTest {

    @Test
    fun periodicEvents_publishFrequencyRpmAndActiveRoi() {
        var frame: AlgorithmFrame? = null
        var failure: Throwable? = null
        val processor = VibrationFrequencyProcessor(
            resultSink = { frame = it },
            failureSink = { _, error -> failure = error }
        )
        val events = ArrayList<Int>()
        val timestamps = ArrayList<Int>()
        val packedBase = (320 shl 11) or (300 shl 1)
        for (timestampUs in 0..1_100_000 step 20_000) {
            // More than 50k events exercises dense-batch sampling and weighted reconstruction.
            repeat(1_000) { index ->
                events += packedBase or (index and 1)
                timestamps += timestampUs
            }
        }

        processor.processEvents(
            events.toIntArray(),
            timestamps.toIntArray(),
            events.size,
            streamGeneration = 7L
        )

        assertEquals(null, failure)
        val output = frame
        assertNotNull(output)
        assertEquals(7L, output!!.streamGeneration)
        assertEquals("event-vibration-frequency-v1", output.algorithmId)
        val vibration = output.vibration
        assertNotNull(vibration)
        assertTrue(abs(vibration!!.frequencyHz!! - 50f) < 0.8f)
        assertTrue(abs(vibration.rpmAssumingOnePulse!! - 3_000f) < 50f)
        assertTrue(vibration.confidence > 0.7f)
        assertTrue(320f in vibration.roi.x1..vibration.roi.x2)
        assertTrue(300f in vibration.roi.y1..vibration.roi.y2)
        assertEquals(1, output.detections.size)
    }
}
