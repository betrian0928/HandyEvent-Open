package com.example.handyevent

/**
 * 设备“被 USB 枚举到”不等于“HandyEvent 能安全驱动”。
 *
 * 同一颗 IMX636 可以装在不同厂商的板卡上；USB 控制协议、端点布局、固件和事件格式
 * 都可能不同。这里把面向用户的兼容级别集中起来，避免 UI 用“已识别”暗示“可以连接”。
 */
enum class DeviceSupportTier {
    /** VID/PID、板卡适配器和已实测 USB 端点指纹全部匹配。 */
    VERIFIED,

    /** VID/PID 命中支持表，但端点布局与实测设备不同；可能是固件或硬件变体。 */
    DESCRIPTOR_MISMATCH,

    /** 知道它是什么设备，但对应的板卡传输适配器尚未实现。 */
    ADAPTER_REQUIRED,

    /** 只有 USB 描述符，不能据此猜测控制协议。 */
    UNKNOWN
}

data class DeviceCompatibilityAssessment(
    val profile: DeviceProfile,
    val tier: DeviceSupportTier,
    val selectedEndpoints: EndpointSelection?,
    val reason: String,
    val nextStep: String
) {
    /** 只有 VERIFIED 才能跨过入口闸门；UsbReader 内仍保留自己的第二道安全检查。 */
    val canConnect: Boolean get() = tier == DeviceSupportTier.VERIFIED

    val tierLabel: String
        get() = when (tier) {
            DeviceSupportTier.VERIFIED            -> "已验证支持"
            DeviceSupportTier.DESCRIPTOR_MISMATCH -> "同型号描述符不匹配"
            DeviceSupportTier.ADAPTER_REQUIRED    -> "已识别，缺少板卡适配器"
            DeviceSupportTier.UNKNOWN             -> "未知设备（仅安全探针）"
        }
}

/**
 * 检查 profile 声明的端点是否在同一个接口上完整出现。
 *
 * [selectEndpoints] 的启发式仍可用于未知设备的诊断，但不能作为“可下发私有命令”的证据。
 */
fun matchesVerifiedEndpointFingerprint(
    profile: DeviceProfile,
    endpoints: List<BulkEndpointDescriptor>
): Boolean {
    val dataIn = profile.dataInAddress ?: return false
    val candidates = endpoints.filter { it.isIn && it.address == dataIn }
    return candidates.any { data ->
        val sameInterface = endpoints.filter { it.interfaceIndex == data.interfaceIndex }
        val commandOutMatches = profile.cmdOutAddress?.let { address ->
            sameInterface.any { !it.isIn && it.address == address }
        } ?: true
        val commandInMatches = profile.cmdInAddress?.let { address ->
            sameInterface.any { it.isIn && it.address == address }
        } ?: true
        commandOutMatches && commandInMatches
    }
}

fun assessDeviceCompatibility(
    profile: DeviceProfile,
    endpoints: List<BulkEndpointDescriptor>
): DeviceCompatibilityAssessment {
    val selected = selectEndpoints(profile, endpoints)

    if (!profile.isKnown) {
        return DeviceCompatibilityAssessment(
            profile = profile,
            tier = DeviceSupportTier.UNKNOWN,
            selectedEndpoints = selected,
            reason = "VID/PID 不在 HandyEvent 设备注册表内，不能由分辨率或端点形状推断控制协议。",
            nextStep = "提交本报告、厂商型号、事件格式和公开 SDK/驱动链接；未知设备不会收到私有命令。"
        )
    }

    if (!profile.canInitialize) {
        return DeviceCompatibilityAssessment(
            profile = profile,
            tier = DeviceSupportTier.ADAPTER_REQUIRED,
            selectedEndpoints = selected,
            reason = "已识别 ${profile.displayName}，但 ${profile.transport} 板卡传输适配器尚未实现。",
            nextStep = "实现并用实机验证该板卡的初始化/寄存器传输；同为 ${profile.sensor} 不代表 USB 协议相同。"
        )
    }

    if (!matchesVerifiedEndpointFingerprint(profile, endpoints)) {
        return DeviceCompatibilityAssessment(
            profile = profile,
            tier = DeviceSupportTier.DESCRIPTOR_MISMATCH,
            selectedEndpoints = selected,
            reason = "VID/PID 命中 ${profile.displayName}，但 USB BULK 端点与已验证样机不一致。",
            nextStep = "不要强制连接；先提交本报告并确认相机型号、固件版本与厂商插件版本。"
        )
    }

    return DeviceCompatibilityAssessment(
        profile = profile,
        tier = DeviceSupportTier.VERIFIED,
        selectedEndpoints = selected,
        reason = "VID/PID、${profile.transport} 适配器和已实测 USB 端点指纹一致。",
        nextStep = "可以连接；若初始化仍失败，请附上本报告与相机固件/插件版本。"
    )
}

/** 生成可直接粘贴到 issue 的文本；不采集序列号，避免无意泄露设备身份。 */
fun buildCompatibilityReport(
    assessment: DeviceCompatibilityAssessment,
    endpoints: List<BulkEndpointDescriptor>
): String = buildString {
    val p = assessment.profile
    appendLine("HandyEvent device compatibility report")
    appendLine("Device       : ${p.displayName}")
    appendLine("VID/PID      : ${p.vidPid}")
    appendLine("Support      : ${assessment.tierLabel}")
    appendLine("Connect      : ${if (assessment.canConnect) "allowed" else "blocked (safe)"}")
    appendLine("Transport    : ${p.transport}")
    appendLine("Sensor       : ${p.sensor}")
    appendLine("Geometry     : ${p.width}x${p.height} (${if (p.geometryKnown) "known" else "assumed"})")
    appendLine("Private cmd  : ${if (assessment.canConnect) "adapter permitted" else "never sent"}")
    appendLine("Reason       : ${assessment.reason}")
    appendLine("Next step    : ${assessment.nextStep}")
    appendLine("BULK endpoints:")
    if (endpoints.isEmpty()) {
        appendLine("  (none)")
    } else {
        endpoints.sortedWith(compareBy<BulkEndpointDescriptor> { it.interfaceIndex }
            .thenBy { it.address })
            .forEach { ep ->
                appendLine(
                    "  if=${ep.interfaceIndex} addr=0x%02X %s maxPkt=%d".format(
                        ep.address, if (ep.isIn) "IN " else "OUT", ep.maxPacketSize
                    )
                )
            }
    }
    assessment.selectedEndpoints?.let { selected ->
        appendLine(
            "Diagnostic pick: if=${selected.interfaceIndex} data=0x%02X cmdOut=%s cmdIn=%s".format(
                selected.dataIn,
                selected.cmdOut?.let { "0x%02X".format(it) } ?: "none",
                selected.cmdIn?.let { "0x%02X".format(it) } ?: "none"
            )
        )
    }
    append("Serial number : intentionally omitted")
}
