package com.example.handyevent

import com.example.handyevent.SensorConfigController.Bias
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ERC + bias register translation.
 *
 * Register addresses, reference values, ranges, and encodings come from OpenEB
 * (imx636_registermap.h / imx636_bias_settings.h / imx636_ll_biases.cpp).
 */
class SensorConfigEspTest {

    private class FakeBus {
        val writes = mutableListOf<Pair<Int, Int>>()
        var failFrom: Int? = null
        fun write(addr: Int, value: Int): Boolean {
            if (failFrom != null && addr == failFrom) return false
            writes.add(addr to value)
            return true
        }
    }

    private fun controller(bus: FakeBus) = SensorConfigController { a, v -> bus.write(a, v) }

    // ── bias encoding ──────────────────────────────────────────────────────

    /** Every OpenEB reference value must encode to the expected register word. */
    @Test
    fun biasEncodingMatchesOpenEbReferenceWords() {
        val referenceWords = mapOf(
            Bias.FO       to (0x1004 to 0x11A10056),
            Bias.HPF      to (0x100C to 0x11A10000),
            Bias.DIFF_ON  to (0x1010 to 0x11A10066),
            Bias.DIFF     to (0x1014 to 0x11A1004D),
            Bias.DIFF_OFF to (0x1018 to 0x11A10039),
            Bias.REFR     to (0x1020 to 0x11A10014)
        )
        for ((bias, expected) in referenceWords) {
            val (addr, word) = expected
            assertEquals("${bias.name} address", addr, bias.addr)
            assertEquals(
                "${bias.name} encoded word",
                word,
                SensorConfigController.biasRegValue(bias, bias.factoryDefault)
            )
        }
    }

    @Test
    fun biasValueLivesInLowByteUnderBiasConf() {
        // DIFF_OFF tops out at 57+190 = 247, so asking for 255 must come back clamped
        assertEquals(0x11A100F7, SensorConfigController.biasRegValue(Bias.DIFF_OFF, 255))
        assertEquals(0x11A10011, SensorConfigController.biasRegValue(Bias.DIFF_ON, 17))
        assertEquals(0x11A100FF, SensorConfigController.biasRegValue(Bias.REFR, 255))
    }

    /** OpenEB expresses limits as offsets from the factory value; check the absolute window. */
    @Test
    fun biasClampsToOpenEbAllowedWindow() {
        assertEquals(102 - 85, Bias.DIFF_ON.minDac)
        assertEquals(102 + 140, Bias.DIFF_ON.maxDac)
        assertEquals(0, Bias.HPF.minDac)                       // 0 + (-0) floored at 0
        assertEquals(255, Bias.REFR.maxDac)                    // 20 + 235 capped at 255
        assertEquals(Bias.DIFF_ON.maxDac, SensorConfigController.clampBiasDac(Bias.DIFF_ON, 999))
        assertEquals(Bias.DIFF_ON.minDac, SensorConfigController.clampBiasDac(Bias.DIFF_ON, -50))
        assertEquals(120, SensorConfigController.clampBiasDac(Bias.HPF, 200))
    }

    /** A DAC value never escapes the byte, whatever is asked for. */
    @Test
    fun biasWordNeverOverflowsTheLowByte() {
        for (bias in Bias.values()) {
            for (req in listOf(-1000, -1, 0, 128, 255, 1000)) {
                val word = SensorConfigController.biasRegValue(bias, req)
                assertEquals("${bias.name} keeps BIAS_CONF", 0x11A10000, word and 0xFFFFFF00.toInt())
                assertTrue("${bias.name} low byte in range", (word and 0xFF) in 0..255)
            }
        }
    }

    /** Getting these backwards would speed the sensor up when asked to slow it down. */
    @Test
    fun rateDirectionMetadataMatchesProphseeManual() {
        assertTrue("raising FO widens bandwidth -> more events", Bias.FO.raisesRateWhenIncreased)
        assertTrue("raising REFR shortens refractory -> more events", Bias.REFR.raisesRateWhenIncreased)
        assertTrue("raising DIFF_ON raises threshold -> fewer events", !Bias.DIFF_ON.raisesRateWhenIncreased)
        assertTrue("raising DIFF_OFF raises threshold -> fewer events", !Bias.DIFF_OFF.raisesRateWhenIncreased)
        assertTrue("raising HPF narrows bandwidth -> fewer events", !Bias.HPF.raisesRateWhenIncreased)
    }

    /** "low" must mean fewer events: both contrast thresholds move UP from default. */
    @Test
    fun lowPresetRaisesBothContrastThresholds() {
        val low = SensorConfigController.contrastPreset("low")
        val high = SensorConfigController.contrastPreset("high")
        val mid = SensorConfigController.contrastPreset("medium")

        assertTrue(low.getValue(Bias.DIFF_ON) > Bias.DIFF_ON.factoryDefault)
        assertTrue(low.getValue(Bias.DIFF_OFF) > Bias.DIFF_OFF.factoryDefault)
        assertTrue(high.getValue(Bias.DIFF_ON) < Bias.DIFF_ON.factoryDefault)
        assertTrue(high.getValue(Bias.DIFF_OFF) < Bias.DIFF_OFF.factoryDefault)
        assertEquals(Bias.DIFF_ON.factoryDefault, mid.getValue(Bias.DIFF_ON))
        assertEquals(Bias.DIFF_OFF.factoryDefault, mid.getValue(Bias.DIFF_OFF))
    }

    // ── ERC ────────────────────────────────────────────────────────────────

    /** 0x600C = 0x2710 encodes the 50 MEv/s reference policy. */
    @Test
    fun ercTargetMatchesReferencePolicy() {
        assertEquals(0x2710, SensorConfigController.ercTargetRegValue(50))
        assertEquals(50, SensorConfigController.ercRegValueToMev(0x2710))
        assertEquals(50, SensorConfigController.ERC_DEFAULT_TARGET_MEV)
    }

    @Test
    fun ercTargetScalesByFiveThousand() {
        assertEquals(20_000, SensorConfigController.ercTargetRegValue(100))
        assertEquals(200, SensorConfigController.ercTargetRegValue(1))
        assertEquals(1, SensorConfigController.ercTargetRegValue(0))          // floored, never 0
        assertEquals(0x3FFFFF, SensorConfigController.ercTargetRegValue(1_000_000))  // 22-bit field
    }

    @Test
    fun setErcTargetWritesOnlyTheTargetRegister() {
        val bus = FakeBus()
        val c = controller(bus)
        assertTrue(c.setErcTargetMev(100))
        assertEquals(listOf(0x600C to 20_000), bus.writes)
        assertEquals(100, c.ercTargetMev)
    }

    /** h/v dropping need LUTs this app has never written, so enabling must not touch them. */
    @Test
    fun enablingGracefulDroppingTouchesOnlyTimeDropping() {
        val bus = FakeBus()
        val c = controller(bus)
        assertTrue(c.setErcGracefulDropping(true))
        assertEquals(listOf(0x6050 to 1), bus.writes)
        assertEquals(true, c.ercDroppingEnabled)
    }

    /** Disabling restores the exact init state: all three controls explicitly zero. */
    @Test
    fun disablingGracefulDroppingZeroesAllThreeControls() {
        val bus = FakeBus()
        val c = controller(bus)
        assertTrue(c.setErcGracefulDropping(false))
        assertEquals(listOf(0x6050 to 0, 0x6060 to 0, 0x6070 to 0), bus.writes)
    }

    /** erc_en is bit0 of 0x6028; init writes 0x3, so bit1 must survive the toggle. */
    @Test
    fun ercEnableTogglesOnlyBitZero() {
        val bus = FakeBus()
        val c = controller(bus)
        c.setErcEnabled(true)
        c.setErcEnabled(false)
        assertEquals(listOf(0x6028 to 0x3, 0x6028 to 0x2), bus.writes)
    }

    // ── reapply ────────────────────────────────────────────────────────────

    /** Init resets the whole ESP block, so anything configured must be re-sent. */
    @Test
    fun reapplyResendsBiasAndErcAfterReinit() {
        val bus = FakeBus()
        val c = controller(bus)
        c.setBias(Bias.DIFF_ON, 142)
        c.setErcTargetMev(90)
        c.setErcGracefulDropping(true)
        bus.writes.clear()

        c.reapply()

        assertTrue("bias re-sent", bus.writes.contains(0x1010 to 0x11A1008E))
        assertTrue("erc target re-sent", bus.writes.contains(0x600C to 18_000))
        assertTrue("dropping re-sent", bus.writes.contains(0x6050 to 1))
        // signal chain order: analogue front end before the ESP rate controller
        assertTrue(
            "bias must precede ERC",
            bus.writes.indexOfFirst { it.first == 0x1010 } < bus.writes.indexOfFirst { it.first == 0x600C }
        )
    }

    /**
     * A fresh connect must NOT inherit the init sequence's 50 MEv/s.
     *
     * That value is the documented cause of the periodic ~84 ms blackouts, so the
     * connect-time policy has to overwrite it even when the user has configured
     * nothing. This is the one thing that makes the fix take effect without a tap.
     */
    @Test
    fun reapplyOverridesInitTargetEvenWithNoUserConfig() {
        val bus = FakeBus()
        controller(bus).reapply()
        val expected = SensorConfigController.ercTargetRegValue(
            SensorConfigController.ERC_CONNECT_POLICY_MEV
        )
        assertEquals(listOf(0x600C to expected), bus.writes)
        assertTrue(
            "policy must differ from the init value that causes the stalls",
            SensorConfigController.ERC_CONNECT_POLICY_MEV !=
                SensorConfigController.ERC_DEFAULT_TARGET_MEV
        )
    }

    /** An explicit user choice outranks the connect-time policy. */
    @Test
    fun reapplyKeepsUserChosenTargetOverPolicy() {
        val bus = FakeBus()
        val c = controller(bus)
        c.setErcTargetMev(70)
        bus.writes.clear()
        c.reapply()
        assertEquals(listOf(0x600C to 14_000), bus.writes)
    }

    /** "Unlimited" must saturate the 22-bit field rather than wrap or clamp low. */
    @Test
    fun unlimitedTargetSaturatesTheField() {
        val reg = SensorConfigController.ercTargetRegValue(
            SensorConfigController.ERC_TARGET_UNLIMITED_MEV
        )
        assertEquals(0x3FFFFF, reg)
        assertTrue(
            "unlimited must sit far above any real sensor output",
            SensorConfigController.ERC_TARGET_UNLIMITED_MEV > 1000
        )
    }

    @Test
    fun biasSnapshotFallsBackToFactoryDefaults() {
        val bus = FakeBus()
        val c = controller(bus)
        c.setBias(Bias.REFR, 40)
        val snap = c.biasSnapshot()
        assertEquals(40, snap[Bias.REFR])
        assertEquals(Bias.DIFF_ON.factoryDefault, snap[Bias.DIFF_ON])
        assertEquals(Bias.values().size, snap.size)
    }

    @Test
    fun diagnosticRegisterListCoversErcAndAllBiases() {
        val addrs = SensorConfigController.DIAGNOSTIC_REGISTERS.map { it.second }
        for (bias in Bias.values()) assertTrue("${bias.name} listed", addrs.contains(bias.addr))
        for (erc in listOf(0x6008, 0x600C, 0x6028, 0x6050, 0x6060, 0x6070)) {
            assertTrue("0x${erc.toString(16)} listed", addrs.contains(erc))
        }
    }
}
