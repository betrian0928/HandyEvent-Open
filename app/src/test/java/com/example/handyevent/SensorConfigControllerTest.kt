package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * IMX636 位图 ROI 掩码生成的单元测试（PRD R1）。
 *
 * 盯的是三件最容易错、且错了只有上机才发现的事：
 *  1. **位序** —— 寄存器 i 的 bit b 对应列/行 `i*32+b`
 *  2. **极性** —— effective 字段低有效（0=放行，1=屏蔽），写反了会导致「设了 ROI 反而只剩框外」
 *  3. **y22 边界** —— `td_roi_y22` 的 effective 只有 16 bit，越界置位会踩到未文档化的保留位
 *
 * 掩码函数是纯函数、不碰 Android 类型，所以能在 JVM 单测里直接跑。
 */
class SensorConfigControllerTest {

    private val w = SensorConfigController.CAM_W   // 1280
    private val h = SensorConfigController.CAM_H   // 720
    private val xRegs = 40
    private val yRegs = 23

    @Test
    fun `全幅时掩码全为0_与init序列写入的字节一致`() {
        for (i in 0 until xRegs) {
            assertEquals("列寄存器 $i", 0, SensorConfigController.columnMask(i, 0, w))
        }
        for (i in 0 until yRegs) {
            assertEquals("行寄存器 $i", 0, SensorConfigController.rowMask(i, 0, h))
        }
    }

    @Test
    fun `四分之一面积ROI的边界寄存器`() {
        val l = 320; val r = 960; val t = 180; val b = 540

        // 完全在框外 → 全屏蔽
        assertEquals(-1, SensorConfigController.columnMask(0, l, r))   // 列 0..31
        assertEquals(-1, SensorConfigController.columnMask(9, l, r))   // 列 288..319
        assertEquals(-1, SensorConfigController.columnMask(30, l, r))  // 列 960..991
        // 完全在框内 → 全放行
        assertEquals(0, SensorConfigController.columnMask(10, l, r))   // 列 320..351
        assertEquals(0, SensorConfigController.columnMask(29, l, r))   // 列 928..959

        // 部分命中：行 160..191，其中 180..191 在框内 → 低 20 位屏蔽、高 12 位放行
        assertEquals(0x000FFFFF, SensorConfigController.rowMask(5, t, b))
        // 行 512..543，其中 512..539 在框内 → 高 4 位屏蔽
        assertEquals(0xF0000000.toInt(), SensorConfigController.rowMask(16, t, b))
    }

    @Test
    fun `放行位数精确等于ROI宽高`() {
        val l = 320; val r = 960; val t = 180; val b = 540

        var cols = 0
        for (i in 0 until xRegs) {
            cols += 32 - Integer.bitCount(SensorConfigController.columnMask(i, l, r))
        }
        assertEquals("放行列数", r - l, cols)

        var rows = 0
        for (i in 0 until yRegs) {
            val bits = if (i == yRegs - 1) 16 else 32
            rows += bits - Integer.bitCount(SensorConfigController.rowMask(i, t, b))
        }
        assertEquals("放行行数", b - t, rows)
    }

    @Test
    fun `y22高16位恒为0`() {
        for (top in listOf(0, 100, 700, 719)) {
            val v = SensorConfigController.rowMask(yRegs - 1, top, h)
            assertEquals("top=$top 时 y22 高位被污染", 0, v ushr 16)
        }
        // 整段落在 ROI 之外时低 16 位应全屏蔽
        assertEquals(0xFFFF, SensorConfigController.rowMask(yRegs - 1, 0, 100))
    }

    @Test
    fun `寄存器容量恰好覆盖传感器分辨率`() {
        assertEquals("40 × 32 bit 应覆盖 1280 列", w, xRegs * 32)
        assertEquals("22 × 32 + 16 bit 应覆盖 720 行", h, (yRegs - 1) * 32 + 16)
    }

    @Test
    fun `单列ROI只放行一位`() {
        val v = SensorConfigController.columnMask(0, 5, 6)
        assertEquals("放行列数应为 1", 1, 32 - Integer.bitCount(v))
        assertEquals("放行的必须是 bit5", 0, v and (1 shl 5))
        assertEquals("其余 31 位必须全屏蔽", 31, Integer.bitCount(v))
    }
}
