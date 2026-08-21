package com.example.handyevent

import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.locks.LockSupport

class PlaybackEngine(
    private val file: File,
    private val renderer: EventRenderer,
    private val onProgress: (Float) -> Unit,
    private val onFinished: () -> Unit,
    /** Camera µs timestamp when recording started — events before this are skipped. */
    private val eventTsAtStart: Int = 0
) {
    companion object {
        /** Small timestamp windows keep file IO chunk size out of visual pacing. */
        private const val RAW_READ_BYTES = 16 * 1024
        private const val PLAYBACK_SLICE_US = 4_000L
        private const val MAX_EVENTS_PER_SLICE = 20_000
        private const val PROGRESS_INTERVAL_NS = 100_000_000L
        private const val MAX_PARK_NS = 4_000_000L
    }

    @Volatile var speed: Float = 1.0f
        set(value) {
            field = value.coerceIn(0.1f, 8f)
            renderer.timelineRate = field
        }
    @Volatile private var playing = false
    private var thread: Thread? = null

    val dataOffset: Long = findDataOffset()
    val fileDataSize: Long = (file.length() - dataOffset).coerceAtLeast(1)

    fun play() {
        if (playing) return
        playing = true
        renderer.timelineRate = speed
        android.util.Log.i("PlaybackEngine", "play() dataOffset=$dataOffset fileSize=${file.length()} eventTsAtStart=$eventTsAtStart")
        renderer.start()
        thread = Thread({ playLoop() }, "playback").also { it.isDaemon = true; it.start() }
    }

    fun pause() {
        playing = false
        thread?.interrupt()
        thread?.join(500)
        thread = null
    }

    fun stop() {
        pause()
        renderer.stop()
    }

    val isPlaying get() = playing

    // ── Playback loop ──────────────────────────────────────────────────────
    private fun playLoop() {
        try {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(dataOffset)
                // A VECT_12 token can expand two raw bytes into 12 events. A
                // 16 KB read therefore tops out below 100k decoded events and
                // cannot silently overflow the 150k output arrays.
                val buf    = ByteArray(RAW_READ_BYTES)
                val xypBuf = IntArray(150_000)
                val tsBuf  = IntArray(150_000)
                val decoder = Evt3Decoder()

                var eventStartUs = -1L
                var lastScheduledEventUs = -1L
                var playbackDeadlineNs = 0L
                var lastProgressNs = 0L

                var iterCount = 0
                while (playing) {
                    val n = raf.read(buf)
                    if (n <= 0) {
                        android.util.Log.w("PlaybackEngine", "read returned $n at iter=$iterCount, ending")
                        onFinished(); break
                    }

                    val count = decoder.decode(buf, n, xypBuf, tsBuf)
                    if (iterCount < 5) {
                        android.util.Log.i("PlaybackEngine", "iter=$iterCount read=$n decoded=$count " +
                            (if (count > 0) "tsFirst=${tsBuf[0]} tsLast=${tsBuf[count-1]}" else ""))
                    }
                    iterCount++
                    if (count > 0) {
                        // Skip pre-recording events (those before the button press)
                        var firstValid = 0
                        if (eventTsAtStart > 0 && eventStartUs < 0) {
                            while (firstValid < count && tsBuf[firstValid] < eventTsAtStart) firstValid++
                            if (firstValid == count) continue   // whole batch is pre-recording
                        }

                        // Use FIRST event of first valid batch as pace start
                        if (eventStartUs < 0) {
                            eventStartUs = tsBuf[firstValid].toLong()
                            lastScheduledEventUs = eventStartUs
                            playbackDeadlineNs = System.nanoTime()
                            android.util.Log.i("PlaybackEngine", "eventStartUs=$eventStartUs (anchor)")
                        }

                        // File reads are deliberately decoupled from presentation. A 64 KB
                        // block can represent wildly different durations as event density
                        // changes, so schedule small timestamp slices instead of sleeping for
                        // the block's final timestamp and publishing the whole block at once.
                        var sliceStart = firstValid
                        while (playing && sliceStart < count) {
                            val sliceStartUs = tsBuf[sliceStart].toLong()
                            val sliceLimitUs = sliceStartUs + PLAYBACK_SLICE_US
                            var sliceEnd = sliceStart + 1
                            while (sliceEnd < count &&
                                sliceEnd - sliceStart < MAX_EVENTS_PER_SLICE &&
                                tsBuf[sliceEnd].toLong() < sliceLimitUs
                            ) {
                                sliceEnd++
                            }

                            val sliceEventUs = tsBuf[sliceEnd - 1].toLong()
                            val eventDeltaUs = (sliceEventUs - lastScheduledEventUs).coerceAtLeast(0L)
                            val currentSpeed = speed.coerceIn(0.1f, 8f)
                            val previousDeadlineNs = playbackDeadlineNs
                            playbackDeadlineNs += (eventDeltaUs * 1_000.0 / currentSpeed).toLong()

                            // Queue the complete slice before its timestamp is due. The
                            // renderer's independent clock will consume it at the correct
                            // periodic frame boundary, so file IO never directly presents.
                            renderer.pushEventsBatch(
                                xypBuf,
                                tsBuf,
                                count = sliceEnd - sliceStart,
                                offset = sliceStart,
                                publishClock = false
                            )

                            while (playing) {
                                val nowNs = System.nanoTime()
                                val remainingNs = playbackDeadlineNs - nowNs
                                if (remainingNs <= 0L) break

                                // With no events, EventRenderer's sensor-capped clock would
                                // otherwise stop. Interpolate the recording timestamp while
                                // waiting so accumulation decay and motion remain continuous.
                                val scheduledSpanNs = playbackDeadlineNs - previousDeadlineNs
                                if (eventDeltaUs > 0L && scheduledSpanNs > 0L) {
                                    val elapsedNs = (nowNs - previousDeadlineNs)
                                        .coerceIn(0L, scheduledSpanNs)
                                    val clockUs = lastScheduledEventUs +
                                        eventDeltaUs * elapsedNs / scheduledSpanNs
                                    renderer.advanceEventClock(clockUs.toInt())
                                }
                                LockSupport.parkNanos(minOf(remainingNs, MAX_PARK_NS))
                                if (Thread.interrupted()) break
                            }
                            if (!playing) break

                            renderer.advanceEventClock(sliceEventUs.toInt())
                            lastScheduledEventUs = sliceEventUs
                            sliceStart = sliceEnd
                        }
                    }

                    val progressNowNs = System.nanoTime()
                    if (progressNowNs - lastProgressNs >= PROGRESS_INTERVAL_NS) {
                        lastProgressNs = progressNowNs
                        val progress = (raf.filePointer - dataOffset).toFloat() / fileDataSize
                        onProgress(progress.coerceIn(0f, 1f))
                    }
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) { onFinished() }
    }

    // ── Find byte offset where binary data starts (after "% end\n") ────────
    private fun findDataOffset(): Long {
        return try {
            val header = ByteArray(4096)
            val n = file.inputStream().use { it.read(header) }
            val s = String(header, 0, n, Charsets.US_ASCII)
            val idx = s.indexOf("% end\n")
            if (idx >= 0) (idx + "% end\n".length).toLong() else 0L
        } catch (_: Exception) { 0L }
    }
}
