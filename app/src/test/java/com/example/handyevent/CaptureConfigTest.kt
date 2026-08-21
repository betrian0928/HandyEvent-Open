package com.example.handyevent

import com.example.handyevent.SensorConfigController.Bias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 配置序列化（PRD R7b）。
 *
 * 重点不是"能存能读"，而是**不能读错**：喂进来的通常是一整份 meta.json，里面
 * 绝大多数字段与配置无关，其中 width/height 还会和 ROI 撞名。读错一个 ROI 会让
 * 下一次采集悄悄用错视场，而 RAW 里看不出任何异常。
 */
class CaptureConfigTest {

    @Test
    fun roundTripsThroughJson() {
        val cfg = CaptureConfig(
            roi = CaptureConfig.RoiSpec(320, 180, 640, 360),
            ercTargetMev = 90,
            ercDropping = true,
            biasDacs = mapOf(Bias.DIFF_ON to 120, Bias.REFR to 30)
        )
        val back = CaptureConfig.parse(cfg.toJson())
        assertEquals(cfg.roi, back.roi)
        assertEquals(90, back.ercTargetMev)
        assertEquals(true, back.ercDropping)
        assertEquals(120, back.biasDacs[Bias.DIFF_ON])
        assertEquals(30, back.biasDacs[Bias.REFR])
    }

    /** 全幅（无 ROI）必须回读成 null，不能变成一个覆盖全画幅的假 ROI。 */
    @Test
    fun fullFrameStaysNull() {
        val cfg = CaptureConfig(ercTargetMev = 50)
        assertNull(CaptureConfig.parse(cfg.toJson()).roi)
    }

    /** 关键回归：不带 ROI 的 meta.json，顶层 width/height 不得被当成 ROI。 */
    @Test
    fun metaImageGeometryIsNotMistakenForRoi() {
        val meta = """
            {
              "device": "Reference camera",
              "width": 1280,
              "height": 720,
              "erc_target_mev_s": 21000,
              "bias_dac_diff_on": 102
            }
        """.trimIndent()
        val cfg = CaptureConfig.parse(meta)
        assertNull("顶层图像宽高被误读成了 ROI", cfg.roi)
        assertEquals(21000, cfg.ercTargetMev)
        assertEquals(102, cfg.biasDacs[Bias.DIFF_ON])
    }

    /** 旧格式：嵌套 roi 对象被正则拍平，靠 on_chip 标记识别。 */
    @Test
    fun legacyNestedRoiIsRecovered() {
        val meta = """
            {
              "width": 1280,
              "height": 720,
              "roi": {"x": 320, "y": 180, "width": 640, "height": 360, "on_chip": true},
              "erc_target_mev_s": 70
            }
        """.trimIndent()
        val cfg = CaptureConfig.parse(meta)
        assertEquals(CaptureConfig.RoiSpec(320, 180, 640, 360), cfg.roi)
        assertEquals(70, cfg.ercTargetMev)
    }

    /** 新写法的 roi_* 优先于任何裸键。 */
    @Test
    fun flatRoiKeysWinOverNested() {
        val meta = """
            {
              "width": 1280, "height": 720,
              "roi": {"x": 1, "y": 2, "width": 3, "height": 4, "on_chip": true},
              "roi_x": 320, "roi_y": 180, "roi_width": 640, "roi_height": 360
            }
        """.trimIndent()
        assertEquals(CaptureConfig.RoiSpec(320, 180, 640, 360), CaptureConfig.parse(meta).roi)
    }

    /** 越界的 bias 必须钳进允许区间，而不是原样下发。 */
    @Test
    fun biasIsClampedOnImport() {
        val cfg = CaptureConfig.parse("""{"bias_dac_diff_on": 9999, "bias_dac_refr": -5}""")
        assertEquals(Bias.DIFF_ON.maxDac, cfg.biasDacs[Bias.DIFF_ON])
        assertEquals(Bias.REFR.minDac, cfg.biasDacs[Bias.REFR])
    }

    /** 粘错内容要能和"配置就是全默认"区分开。 */
    @Test
    fun garbageParsesToEmpty() {
        assertTrue(CaptureConfig.parse("hello world").isEmpty)
        assertTrue(CaptureConfig.parse("{}").isEmpty)
        assertTrue(!CaptureConfig(ercTargetMev = 50).isEmpty)
    }

    /** 缺省字段不得被补成默认值——导入只写了 ERC 的配置不该顺手重置 bias。 */
    @Test
    fun absentFieldsStayAbsent() {
        val cfg = CaptureConfig.parse("""{"erc_target_mev_s": 90}""")
        assertNull(cfg.roi)
        assertNull(cfg.ercDropping)
        assertTrue(cfg.biasDacs.isEmpty())
    }

    @Test
    fun summaryReadsAsHuman() {
        val s = CaptureConfig(
            roi = CaptureConfig.RoiSpec(320, 180, 640, 360),
            ercTargetMev = SensorConfigController.ERC_TARGET_UNLIMITED_MEV,
            biasDacs = mapOf(Bias.DIFF_ON to Bias.DIFF_ON.factoryDefault)
        ).summary()
        assertTrue(s.contains("640×360"))
        assertTrue(s.contains("无上限"))
        assertTrue(s.contains("出厂值"))
    }
}
