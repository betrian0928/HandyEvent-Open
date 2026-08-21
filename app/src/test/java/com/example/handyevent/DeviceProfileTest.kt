package com.example.handyevent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** 设备注册表与确定性的端点选取。 */
class DeviceProfileTest {

    private val sampleEndpoints = listOf(
        BulkEndpointDescriptor(interfaceIndex = 0, address = 0x81, isIn = true,  maxPacketSize = 1024),
        BulkEndpointDescriptor(interfaceIndex = 0, address = 0x82, isIn = true,  maxPacketSize = 1024),
        BulkEndpointDescriptor(interfaceIndex = 0, address = 0x02, isIn = false, maxPacketSize = 1024)
    )

    @Test
    fun findsKnownDevices() {
        assertEquals(DeviceProfile.EVK4, DeviceProfile.find(0x04B4, 0x00F5))
        assertNull(DeviceProfile.find(0x1234, 0x5678))
    }

    @Test
    fun unknownDeviceIsSynthesizedNotNull() {
        val p = DeviceProfile.unknown(0x1234, 0x5678)
        assertFalse(p.isKnown)
        assertFalse(p.canInitialize)
        assertFalse(p.supportsRegisterAccess)
        // 几何是假设值，必须自报家门
        assertFalse(p.geometryKnown)
        assertEquals("0x1234:0x5678", p.vidPid)
    }

    @Test
    fun openSourceCoreHasNoBundledHardwareAdapter() {
        assertFalse(DeviceProfile.EVK4.canInitialize)
        assertFalse(DeviceProfile.EVK4.supportsRegisterAccess)
    }

    @Test
    fun heuristicSelectionIsDeterministic() {
        val pick = selectEndpoints(DeviceProfile.unknown(0x1111, 0x2222), sampleEndpoints)!!
        assertEquals(0x81, pick.dataIn)
        assertEquals(0x82, pick.cmdIn)
        assertEquals(0x02, pick.cmdOut)
    }

    /** 包长优先于地址：数据端点通常协商到更大的包。 */
    @Test
    fun largestPacketWinsOverLowerAddress() {
        val eps = listOf(
            BulkEndpointDescriptor(0, 0x81, isIn = true, maxPacketSize = 64),
            BulkEndpointDescriptor(0, 0x83, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(0, 0x01, isIn = false, maxPacketSize = 64)
        )
        val pick = selectEndpoints(DeviceProfile.unknown(1, 2), eps)!!
        assertEquals(0x83, pick.dataIn)
        assertEquals(0x81, pick.cmdIn)
    }

    @Test
    fun fallsBackWhenProfileAddressAbsent() {
        val eps = listOf(
            BulkEndpointDescriptor(0, 0x83, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(0, 0x03, isIn = false, maxPacketSize = 1024)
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
        val pick = selectEndpoints(profile, eps)!!
        assertEquals(0x83, pick.dataIn)
        assertEquals(0x03, pick.cmdOut)
        assertNull(pick.cmdIn)
    }

    /** 所有端点必须同接口 —— Android 按接口 claim，跨接口的选择拿不到。 */
    @Test
    fun selectionStaysOnOneInterface() {
        val eps = listOf(
            BulkEndpointDescriptor(0, 0x81, isIn = true, maxPacketSize = 512),
            BulkEndpointDescriptor(1, 0x82, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(1, 0x83, isIn = true, maxPacketSize = 1024),
            BulkEndpointDescriptor(1, 0x02, isIn = false, maxPacketSize = 1024)
        )
        val pick = selectEndpoints(DeviceProfile.unknown(1, 2), eps)!!
        // 接口 1 的 BULK IN 更多，应当选它
        assertEquals(1, pick.interfaceIndex)
        assertEquals(0x82, pick.dataIn)
        assertEquals(0x83, pick.cmdIn)
        assertEquals(0x02, pick.cmdOut)
    }

    @Test
    fun noBulkInMeansNotACamera() {
        assertNull(selectEndpoints(DeviceProfile.unknown(1, 2), emptyList()))
        assertNull(selectEndpoints(
            DeviceProfile.unknown(1, 2),
            listOf(BulkEndpointDescriptor(0, 0x01, isIn = false, maxPacketSize = 512))
        ))
    }

    /** 只有一个 IN 端点时不该凭空造出命令响应口。 */
    @Test
    fun singleInEndpointLeavesCmdInNull() {
        val pick = selectEndpoints(
            DeviceProfile.unknown(1, 2),
            listOf(BulkEndpointDescriptor(0, 0x81, isIn = true, maxPacketSize = 1024))
        )!!
        assertEquals(0x81, pick.dataIn)
        assertNull(pick.cmdIn)
        assertNull(pick.cmdOut)
    }
}
