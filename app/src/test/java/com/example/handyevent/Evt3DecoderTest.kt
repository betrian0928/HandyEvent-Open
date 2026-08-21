package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Test

class Evt3DecoderTest {

    @Test
    fun `16 KB maximum vector expansion fits playback buffers`() {
        val raw = ByteArray(16 * 1024)
        var word = 0

        fun put(type: Int, payload: Int) {
            val token = (type shl 12) or (payload and 0x0FFF)
            raw[word * 2] = token.toByte()
            raw[word * 2 + 1] = (token ushr 8).toByte()
            word++
        }

        put(0x8, 0)       // TIME_HIGH establishes the time base
        put(0x0, 0)       // Y
        put(0x3, 0)       // VECT_BASE_X
        while (word * 2 < raw.size) put(0x4, 0x0FFF)

        val xyp = IntArray(150_000)
        val ts = IntArray(150_000)
        val count = Evt3Decoder().decode(raw, raw.size, xyp, ts)

        assertEquals((raw.size / 2 - 3) * 12, count)
    }

    @Test
    fun `offset decode starts at requested token`() {
        val raw = ByteArray(10)
        fun put(byteOffset: Int, type: Int, payload: Int) {
            val token = (type shl 12) or (payload and 0x0FFF)
            raw[byteOffset] = token.toByte()
            raw[byteOffset + 1] = (token ushr 8).toByte()
        }
        put(4, 0x8, 1)
        put(6, 0x0, 7)
        put(8, 0x2, 11)

        val xyp = IntArray(4)
        val ts = IntArray(4)
        val count = Evt3Decoder().decode(raw, 4, 6, xyp, ts)

        assertEquals(1, count)
        assertEquals(11, xyp[0] ushr 11)
        assertEquals(7, (xyp[0] ushr 1) and 0x03FF)
    }
}
