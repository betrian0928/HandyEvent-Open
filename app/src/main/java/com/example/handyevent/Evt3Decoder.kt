package com.example.handyevent

/**
 * Stateful EVT3 decoder.
 *
 * decode() writes events into two pre-allocated arrays (no heap allocation in hot path):
 *   xypBuf[i] = (x shl 11) or (y shl 1) or polarity
 *   tsBuf[i]  = timestamp in µs (Int, monotonic via timeHigh-wrap tracking)
 *
 * EVT3 raw timestamp is 24-bit (timeHigh:12 + timeLow:12) and wraps every 2^24 µs ≈ 16.7s.
 * We track wraps in `timeHighEpoch` to produce monotonic timestamps up to ~35min (signed Int).
 *
 * Returns the number of events written.
 */
class Evt3Decoder {
    private var currentY      = 0
    private var baseX         = 0
    private var basePolarity  = 0
    private var timeHigh      = 0L
    private var timeLow       = 0L
    private var timeHighEpoch = 0L   // 累计的 timeHigh 回绕，单位 µs（每次 += 2^24）
    private var hasTimeBase   = false  // 见到第一个 TH 之前不发事件，避免时间戳错乱

    private val currentTs: Int
        get() = (timeHighEpoch + ((timeHigh shl 12) or timeLow)).toInt()

    fun decode(buf: ByteArray, length: Int, xypBuf: IntArray, tsBuf: IntArray): Int =
        decode(buf, 0, length, xypBuf, tsBuf)

    /** Decode one token-aligned region without copying it into a second array. */
    fun decode(
        buf: ByteArray,
        offset: Int,
        length: Int,
        xypBuf: IntArray,
        tsBuf: IntArray
    ): Int {
        var count = 0
        val max = minOf(xypBuf.size, tsBuf.size)
        var i = offset.coerceIn(0, buf.size)
        val end = (i.toLong() + length.coerceAtLeast(0)).coerceAtMost(buf.size.toLong()).toInt()
        while (i + 1 < end) {
            val token   = (buf[i].toInt() and 0xFF) or ((buf[i + 1].toInt() and 0xFF) shl 8)
            val type    = (token ushr 12) and 0xF
            val payload =  token and 0xFFF
            i += 2

            when (type) {
                0x0 -> currentY = payload and 0x7FF

                0x2 -> if (hasTimeBase && count < max) {
                    xypBuf[count] = ((payload and 0x7FF) shl 11) or (currentY shl 1) or ((payload ushr 11) and 1)
                    tsBuf[count]  = currentTs
                    count++
                }

                0x3 -> {
                    basePolarity = (payload ushr 11) and 1
                    baseX        =  payload and 0x7FF
                }

                0x4 -> if (hasTimeBase) {
                    val ts = currentTs
                    for (bit in 0..11) {
                        if ((payload ushr bit) and 1 == 1 && count < max) {
                            xypBuf[count] = ((baseX + bit) shl 11) or (currentY shl 1) or basePolarity
                            tsBuf[count]  = ts
                            count++
                        }
                    }
                    baseX += 12
                } else {
                    baseX += 12
                }

                0x5 -> if (hasTimeBase) {
                    val ts = currentTs
                    for (bit in 0..7) {
                        if ((payload ushr bit) and 1 == 1 && count < max) {
                            xypBuf[count] = ((baseX + bit) shl 11) or (currentY shl 1) or basePolarity
                            tsBuf[count]  = ts
                            count++
                        }
                    }
                    baseX += 8
                } else {
                    baseX += 8
                }

                0x6 -> timeLow = payload.toLong()

                0x8 -> {
                    val newTimeHigh = payload.toLong()
                    // 回绕检测：高位往回跳 → 累加一个 2^24 µs 的 epoch
                    if (hasTimeBase && newTimeHigh < timeHigh) {
                        timeHighEpoch += (1L shl 24)
                    }
                    timeHigh = newTimeHigh
                    hasTimeBase = true   // 收到第一个 TH，时间基准建立
                }
            }
        }
        return count
    }
}
