package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class ExportHelperTest {

    @Test
    fun writeImuCsvStreamsCompleteRecordsAndIgnoresTrailingBytes() {
        val data = ByteBuffer.allocate(89).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(2) { record ->
                putLong(1_000L + record)
                repeat(9) { value -> putFloat(record * 10f + value + 0.5f) }
            }
            put(0x7F)
        }.array()
        val file = File.createTempFile("handyevent-imu", ".bin")
        try {
            file.writeBytes(data)
            val output = ByteArrayOutputStream()

            ExportHelper.writeImuCsv(file, output)

            val lines = output.toString(Charsets.UTF_8.name()).trim().lines()
            assertEquals(3, lines.size)
            assertEquals(
                "timestamp_ns,ax_ms2,ay_ms2,az_ms2,gx_rads,gy_rads,gz_rads,mx_uT,my_uT,mz_uT",
                lines[0]
            )
            assertTrue(lines[1].startsWith("1000,0.500000,1.500000"))
            assertTrue(lines[2].startsWith("1001,10.500000,11.500000"))
        } finally {
            file.delete()
        }
    }
}
