package com.example.handyevent

import android.content.Context
import java.io.File

/**
 * Counts events per pixel during a sampling window, then marks the top-N% most
 * active pixels as "hot" (noise sources that fire without real scene changes).
 */
class HotPixelDetector(private val context: Context) {

    companion object {
        const val CAM_W = EventRenderer.CAM_W
        const val CAM_H = EventRenderer.CAM_H
        private const val MASK_FILE = "hotpixels.bin"
        // Top 0.5 % of pixels by event count are considered hot
        private const val HOT_PERCENT = 0.005f
    }

    private val counts = IntArray(CAM_W * CAM_H)
    @Volatile var active = false
        private set

    fun start() { counts.fill(0); active = true }

    /** Called from USB/render thread — must be fast. */
    fun increment(pixelIdx: Int) { counts[pixelIdx]++ }

    /**
     * Stop counting and compute the mask.
     * Returns (mask, hotCount).
     */
    fun finish(): Pair<BooleanArray, Int> {
        active = false
        val total = counts.sumOf { it.toLong() }
        if (total == 0L) return Pair(BooleanArray(CAM_W * CAM_H), 0)

        // Threshold = value at the (1 - HOT_PERCENT) percentile
        val sorted = counts.sortedDescending()
        val threshIdx = (CAM_W * CAM_H * HOT_PERCENT).toInt().coerceIn(1, sorted.size - 1)
        val threshold = sorted[threshIdx].coerceAtLeast(1)

        val mask = BooleanArray(CAM_W * CAM_H) { i -> counts[i] >= threshold }
        val hotCount = mask.count { it }
        return Pair(mask, hotCount)
    }

    // ── Persistence ───────────────────────────────────────────────────────

    fun saveMask(mask: BooleanArray) {
        try {
            val file = File(context.filesDir, MASK_FILE)
            file.outputStream().use { out ->
                val bytes = ByteArray(mask.size) { if (mask[it]) 1 else 0 }
                out.write(bytes)
            }
        } catch (_: Exception) {}
    }

    fun loadMask(): BooleanArray? {
        return try {
            val file = File(context.filesDir, MASK_FILE)
            if (!file.exists()) return null
            val bytes = file.readBytes()
            if (bytes.size != CAM_W * CAM_H) return null
            BooleanArray(bytes.size) { bytes[it] == 1.toByte() }
        } catch (_: Exception) { null }
    }

    fun hasSavedMask() = File(context.filesDir, MASK_FILE).exists()

    fun clearSavedMask() = File(context.filesDir, MASK_FILE).delete()
}
