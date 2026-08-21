package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceCompatibilityTest {
    private val sampleEndpoints = listOf(
        BulkEndpointDescriptor(0, 0x81, isIn = true, maxPacketSize = 1024),
        BulkEndpointDescriptor(0, 0x82, isIn = true, maxPacketSize = 1024),
        BulkEndpointDescriptor(0, 0x02, isIn = false, maxPacketSize = 1024)
    )

    @Test
    fun sameSensorOnEvk4StillRequiresItsBoardAdapter() {
        val result = assessDeviceCompatibility(DeviceProfile.EVK4, sampleEndpoints)

        assertEquals("IMX636", result.profile.sensor)
        assertEquals(DeviceSupportTier.ADAPTER_REQUIRED, result.tier)
        assertFalse(result.canConnect)
    }

    @Test
    fun unknownDeviceNeverBecomesSupportedFromEndpointShapeAlone() {
        val result = assessDeviceCompatibility(
            DeviceProfile.unknown(0x1234, 0x5678, "Community camera"),
            sampleEndpoints
        )

        assertEquals(DeviceSupportTier.UNKNOWN, result.tier)
        assertFalse(result.canConnect)
    }

    @Test
    fun endpointFingerprintMustStayOnOneInterface() {
        val splitAcrossInterfaces = listOf(
            BulkEndpointDescriptor(0, 0x81, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(1, 0x82, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(1, 0x02, isIn = false, maxPacketSize = 1024)
        )

        val profile = DeviceProfile(
            vendorId = 1,
            productId = 2,
            displayName = "Reference camera",
            integrator = "community",
            sensor = "IMX636",
            width = 1280,
            height = 720,
            transport = BoardTransport.TREUZELL,
            dataInAddress = 0x81,
            cmdOutAddress = 0x02,
            cmdInAddress = 0x82
        )

        assertFalse(matchesVerifiedEndpointFingerprint(profile, splitAcrossInterfaces))
    }

    @Test
    fun reportIsIssueReadyAndOmitsSerialNumber() {
        val result = assessDeviceCompatibility(
            DeviceProfile.unknown(0x1234, 0x5678, "Community camera"),
            sampleEndpoints
        )
        val report = buildCompatibilityReport(result, sampleEndpoints)

        assertTrue(report.contains("0x1234:0x5678"))
        assertTrue(report.contains("blocked (safe)"))
        assertTrue(report.contains("addr=0x81"))
        assertTrue(report.contains("Serial number : intentionally omitted"))
    }
}
