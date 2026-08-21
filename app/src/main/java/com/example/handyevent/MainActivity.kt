package com.example.handyevent

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TAG = "HandyEvent"
        private const val ACTION_USB_PERMISSION = "com.example.handyevent.USB_PERMISSION"

        @Volatile private var sharedAlgorithms: AlgorithmCoordinator? = null
        private val algorithmInitLock = Any()

        /** 进程级轻量协调器；这里只建队列，算法只会在用户开启后由 worker 激活。 */
        fun ensureSharedAlgorithms(appCtx: Context): AlgorithmCoordinator {
            sharedAlgorithms?.let { return it }
            return synchronized(algorithmInitLock) {
                sharedAlgorithms ?: AlgorithmCoordinator(appCtx).also { sharedAlgorithms = it }
            }
        }
    }

    // ── USB ────────────────────────────────────────────────────────────────
    private lateinit var usbManager: UsbManager
    private var targetDevice: UsbDevice? = null

    /** 事件流数据源（单例），新代码请直接用这个；老代码通过 reader / 回调访问 */
    val eventStreamRepo = EventStreamRepository.get()

    /** 兼容老代码：直接代理到 Repository */
    private val usbReader: UsbReader? get() = eventStreamRepo.reader

    // ── Renderer ──────────────────────────────────────────────────────────
    var renderer: EventRenderer? = null

    // ── Recording ─────────────────────────────────────────────────────────
    val recordingManager by lazy { RecordingManager(this) }
    val imuCollector     by lazy { ImuCollector(this) }
    val syncManager      by lazy { SyncManager(this) }
    val wifiServer       by lazy { WifiFileServer(this, recordingManager.recordingsDir) }
    /** Activity recreate 时复用；构造本身不会启动算法计算。 */
    val algorithms: AlgorithmCoordinator get() = ensureSharedAlgorithms(applicationContext)
    var isRecording = false
        private set
    private var pendingRecordingIntegrity: RecordingIntegrity? = null
    // ── Settings (持久化到 DataStore，重启不丢) ───────────────────────────
    val settings by lazy { SettingsRepository.get(this) }

    // 这些 getter/setter 兼容老代码：读时返回缓存值，写时同步落盘
    var defaultRecordingDurationMs: Long
        get() = settings.recDurationMs
        set(v) { settings.setRecDurationMs(v) }

    var currentBiasPreset: String
        get() = settings.biasPreset
        set(v) { settings.setBiasPreset(v) }

    var currentTauMs: Float
        get() = settings.tauMs
        set(v) { settings.setTauMs(v) }

    var lastUsbProbeInfo  = ""

    // ── Fragment callbacks (set by PreviewFragment) ───────────────────────
    var onUsbHostStatus:  ((String) -> Unit)? = null
    var onConnStatus:     ((String) -> Unit)? = null
    /** (bytesPerSec, totalBytes, packetCount, eventsPerSec) */
    var onStats:          ((Long, Long, Long, Long) -> Unit)? = null
    var onLog:            ((String) -> Unit)? = null
    var onConnectEnabled:      ((Boolean) -> Unit)? = null
    var onRecordingFinalized:  (() -> Unit)?         = null
    var calibrationListener:   ((IntArray, IntArray, Int) -> Unit)? = null

    /**
     * 暂停 renderer + algorithm 消费事件。事件相机内参标定页用：
     * 防止算法处理 + Charuco detectBoard 同时跑导致 CPU 饱和、USB 断开。
     * calibrationListener 不受影响。
     */
    @Volatile var suspendMainConsumers = false

    /** 主消费 listener — 必须存 ref，否则 onDestroy 无法从 repo 取下来，会造成 Activity 泄露 */
    private val mainEventListener = EventStreamRepository.EventListener { xyp, ts, count ->
        if (!suspendMainConsumers) {
            renderer?.pushEventsBatch(xyp, ts, count)
            // 绝不通过 getter 初始化算法；VIB OFF 时 sharedAlgorithms 为空或立即返回。
            sharedAlgorithms?.offerEvents(xyp, ts, count)
        }
        calibrationListener?.invoke(xyp, ts, count)
    }

    // Cached state for when fragment re-attaches
    var lastUsbHostStatus = "USB Host: checking..."
    var lastConnStatus    = "Not connected"
    var connectEnabled    = false
    val isConnected get() = usbReader?.isOpen() == true

    // ── Fragments ─────────────────────────────────────────────────────────
    private val previewFragment  = PreviewFragment()
    private val galleryFragment  = GalleryFragment()
    private val settingsFragment = SettingsFragment()

    // ── USB BroadcastReceiver ─────────────────────────────────────────────
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    val device  = getUsbDevice(intent)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && device != null) {
                        log("[Perm] GRANTED — ${device.productName}")
                        ErrorReporter.info("USB", "权限已授予：${device.productName}")
                        targetDevice = device
                        publishCompatibility(refreshDeviceDiagnostics(device))
                    } else {
                        log("[Perm] DENIED")
                        ErrorReporter.warn("USB", "权限被拒绝，无法连接事件相机")
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    log("[Attach] ${getUsbDevice(intent)?.productName ?: "unknown"}")
                    ErrorReporter.info("USB", "设备已连接：${getUsbDevice(intent)?.productName ?: "未知"}")
                    scanDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    log("[Detach] camera disconnected")
                    ErrorReporter.warn("USB", "事件相机已断开")
                    disconnectReader()
                    targetDevice = null
                    notifyConnectEnabled(false)
                }
            }
        }
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────
    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val overlay = findViewById<android.widget.FrameLayout>(R.id.overlayContainer)
                if (overlay.visibility == View.VISIBLE) {
                    closeOverlay()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val sb = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(sb.left, sb.top, sb.right, sb.bottom)
            insets
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        // Show PreviewFragment as the permanent base
        supportFragmentManager.beginTransaction()
            .replace(R.id.mainContainer, previewFragment)
            .commit()

        registerUsbReceiver()
        checkUsbHostSupport()
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) scanDevices()

        // === Repository 集成 ===
        // 1) 全局事件 listener：转发到 renderer/algorithm/calibration
        //    suspendMainConsumers=true 时跳过 renderer+algorithm（标定页等需要独占 CPU 的场景）
        eventStreamRepo.addEventListener(mainEventListener)

        // 2) 热降级：CPU 过热时自动关掉 algorithm / 暂停消费者，防 USB 因调度抢占断开
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            pm.addThermalStatusListener { status ->
                when (status) {
                    android.os.PowerManager.THERMAL_STATUS_MODERATE -> {
                        Log.w(TAG, "thermal MODERATE → 关 algorithm")
                        sharedAlgorithms?.disable()
                        ErrorReporter.warn("Thermal", "CPU 过热 — 已暂停振动频率检测，待降温")
                    }
                    android.os.PowerManager.THERMAL_STATUS_SEVERE,
                    android.os.PowerManager.THERMAL_STATUS_CRITICAL -> {
                        Log.e(TAG, "thermal SEVERE → 暂停主消费 + 停录制")
                        suspendMainConsumers = true
                        if (isRecording) stopRecording()
                        ErrorReporter.report("Thermal", "CPU 严重过热 — 已暂停采集 + 停止录制")
                    }
                    else -> { /* NONE / LIGHT 不动 */ }
                }
            }
        }

        // 2) 观察 Repository 状态，桥接到旧的 onConnStatus / onStats 回调
        lifecycleScope.launch {
            eventStreamRepo.connectionState.collect { s ->
                lastConnStatus = s.message
                onConnStatus?.invoke(s.message)
                if (s.probeInfo.isNotEmpty()) {
                    targetDevice?.let { refreshDeviceDiagnostics(it, s.probeInfo) }
                        ?: run { lastUsbProbeInfo = s.probeInfo }
                }
                // Streaming 状态触发 renderer.start()
                if (s.phase == EventStreamRepository.Phase.STREAMING) {
                    renderer?.start()
                    // 持久化的 bias 档位此前只在用户点按钮时才下发，于是元数据写着
                    // "low" 而寄存器其实还是出厂值（20260817_193057 就是这样）。
                    // 连上就补发一次，让标称与硬件一致；之后的断流自愈由
                    // SensorConfigController.reapply 覆盖。
                    if (eventStreamRepo.sensorConfig.biasSnapshot().none { (b, v) ->
                            v != b.factoryDefault
                        }) {
                        applyBiasPreset(currentBiasPreset)
                    }
                }
            }
        }
        lifecycleScope.launch {
            eventStreamRepo.stats.collect { st ->
                onStats?.invoke(st.bytesPerSec, st.totalBytes, st.packetCount, st.eventsPerSec)
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (wifiServer.isRunning) wifiServer.stop()
        disconnectReader()
        runCatching { eventStreamRepo.removeEventListener(mainEventListener) }
        // 不在这里 close sharedAlgorithms —— 它是进程级单例，Activity recreate 时下个实例还要用
        // 进程结束时 OS 会回收算法处理器资源
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
    }

    // ── Called by PreviewFragment when its SurfaceView is ready ───────────
    fun attachRenderer(surfaceView: SurfaceView) {
        if (renderer == null) {
            renderer = EventRenderer(surfaceView).also {
                it.syncManager = syncManager
                // 从持久化设置恢复旋转角度
                it.manualRotation = settings.eventRotation
                it.accumulationMs = settings.accumulationMs
                it.setTau(settings.tauMs)
                it.displayMode = when (settings.displayMode) {
                    "TIME_SURFACE" -> EventRenderer.DisplayMode.TIME_SURFACE
                    else            -> EventRenderer.DisplayMode.ACCUMULATION
                }
            }
        }
        imuCollector.syncManager = syncManager
    }

    // ── USB actions (called by fragments) ─────────────────────────────────
    /**
     * 兼容报告只读取 Android 已经枚举出的描述符，不打开设备、不下发控制命令。
     * [usbProbeInfo] 由已存在的连接状态带回来时直接复用，避免重复创建探针对象。
     */
    private fun refreshDeviceDiagnostics(
        device: UsbDevice,
        usbProbeInfo: String? = null
    ): DeviceCompatibilityAssessment {
        val endpoints = device.bulkEndpointDescriptors()
        val assessment = assessDeviceCompatibility(DeviceProfile.of(device), endpoints)
        val descriptorReport = usbProbeInfo ?: UsbReader(
            device, usbManager, onStats = { _, _, _ -> }, onError = {}
        ).probe()
        lastUsbProbeInfo = buildCompatibilityReport(assessment, endpoints) +
            "\n\nUSB descriptor details\n" + descriptorReport
        return assessment
    }

    private fun publishCompatibility(assessment: DeviceCompatibilityAssessment) {
        notifyConnectEnabled(assessment.canConnect)
        val p = assessment.profile
        when (assessment.tier) {
            DeviceSupportTier.VERIFIED ->
                setConnStatus("${p.displayName} 已验证 — 可以连接")

            DeviceSupportTier.DESCRIPTOR_MISMATCH -> {
                setConnStatus("${p.displayName} 端点与已验证版本不同 — 已安全阻止连接")
                ErrorReporter.warn("USB", "${assessment.reason} ${assessment.nextStep}")
            }

            DeviceSupportTier.ADAPTER_REQUIRED -> {
                setConnStatus("${p.displayName} 已识别 — 尚缺 ${p.transport} 适配器")
                ErrorReporter.warn("USB", "${assessment.reason} ${assessment.nextStep}")
            }

            DeviceSupportTier.UNKNOWN -> {
                setConnStatus("未知设备 ${p.vidPid} — 已生成兼容报告，未发送私有命令")
                ErrorReporter.warn("USB", "${assessment.reason} ${assessment.nextStep}")
            }
        }
    }

    /**
     * 扫描并挑出最合适的事件相机。
     *
     * 原实现只认死 VID/PID，插上别的相机一律"未找到"，用户拿不到任何可诊断信息。
     * 现在按 [DeviceCompatibilityAssessment] 分档：只有实测身份与端点指纹都匹配时
     * 才允许连接；其余设备仍会被选中并生成报告，但不会进入传输层。
     */
    fun scanDevices() {
        val devices = usbManager.deviceList
        if (devices.isEmpty()) {
            setConnStatus("未发现任何 USB 设备")
            notifyConnectEnabled(false)
            return
        }

        // 只有带 BULK IN 端点的设备才可能是事件相机；集线器、充电器等直接排除
        val candidates = devices.values
            .map { device ->
                val profile = DeviceProfile.of(device)
                Triple(device, profile,
                    assessDeviceCompatibility(profile, device.bulkEndpointDescriptors()))
            }
            .filter { (dev, _, _) -> dev.bulkEndpointDescriptors().any { it.isIn } }
            .sortedByDescending { (_, _, assessment) ->
                when (assessment.tier) {
                    DeviceSupportTier.VERIFIED            -> 3
                    DeviceSupportTier.DESCRIPTOR_MISMATCH -> 2
                    DeviceSupportTier.ADAPTER_REQUIRED    -> 1
                    DeviceSupportTier.UNKNOWN             -> 0
                }
            }

        if (candidates.isEmpty()) {
            setConnStatus("${devices.size} 个 USB 设备，均无 BULK IN 端点")
            notifyConnectEnabled(false)
            log("[Scan] 无事件相机候选：" + devices.values.joinToString {
                "0x%04X:0x%04X".format(it.vendorId, it.productId)
            })
            return
        }

        val (device, profile, _) = candidates.first()
        if (!usbManager.hasPermission(device)) {
            requestPermission(device)
            return
        }

        targetDevice = device
        publishCompatibility(refreshDeviceDiagnostics(device))

        if (candidates.size > 1) {
            log("[Scan] ${candidates.size} 个候选，已选 ${profile.displayName}；" +
                "其余：" + candidates.drop(1).joinToString { it.second.vidPid })
        }
    }

    fun connectReader() {
        val device = targetDevice ?: run {
            ErrorReporter.warn("USB", "未找到事件相机，请先扫描")
            return
        }
        if (renderer == null) {
            ErrorReporter.warn("USB", "渲染器未就绪，请稍后重试")
            return
        }
        // UI 按钮不是安全边界：即使外部代码直接调用，也必须重新核对设备指纹。
        val assessment = assessDeviceCompatibility(
            DeviceProfile.of(device), device.bulkEndpointDescriptors()
        )
        if (!assessment.canConnect) {
            publishCompatibility(assessment)
            ErrorReporter.warn("USB", "连接已阻止：${assessment.tierLabel}")
            return
        }
        // 完全委托给 Repository（异步连接 + init + start）
        eventStreamRepo.connect(device, usbManager)
    }

    fun disconnectReader() {
        if (isRecording) stopRecording()
        renderer?.stop()
        eventStreamRepo.disconnect()
        // 断流只清已存在的算法状态，不能因此触发算法初始化。
        sharedAlgorithms?.resetStream()
    }

    // ── Recording (called by PreviewFragment) ──────────────────────────────
    fun startRecording(): Boolean {
        if (!eventStreamRepo.isConnected) {
            ErrorReporter.warn("Recording", "未连接事件相机，无法开始录制")
            return false
        }
        // 几何与设备名一律取自画像，不再用 productName —— 那是厂商随手填的字符串，
        // 既不保证存在，也和 RAW 头需要的 EVT3 几何毫无关系。
        val profile = eventStreamRepo.deviceProfile
            ?: targetDevice?.let { DeviceProfile.of(it) }
            ?: DeviceProfile.unknown(0, 0, "unavailable")
        val stream = recordingManager.start(profile, renderer?.nowTs ?: 0) ?: run {
            ErrorReporter.report("Recording", "录制启动失败：无法创建文件")
            return false
        }
        pendingRecordingIntegrity = null
        if (!eventStreamRepo.startRecording(stream)) {
            recordingManager.cancelStart()
            ErrorReporter.report("Recording", "录制启动失败：RAW 写盘器未就绪")
            return false
        }
        recordingManager.currentImuFile?.let { imuCollector.start(it) }
        isRecording = true
        log("[Rec] Started → ${recordingManager.recordingsDir}")
        ErrorReporter.info("Recording", "开始录制")
        return true
    }

    /** Step 1: stop event stream immediately (call from UI thread). */
    fun stopEventRecording() {
        val integrity = eventStreamRepo.stopRecording()
        if (integrity != null) {
            pendingRecordingIntegrity = integrity
            when (integrity.status) {
                "ok" -> log("[Rec] RAW integrity OK: ${integrity.writtenBlocks} blocks, " +
                    "${integrity.writtenBytes} bytes, queue max=${integrity.maxQueueDepth}")
                "empty" -> ErrorReporter.report("Recording", "RAW 录制为空：没有收到任何 USB 数据块")
                // Everything the phone received reached disk; the camera itself went
                // silent. Report it separately so the next step is "cut the event rate",
                // not "debug the writer".
                "source_gaps" -> ErrorReporter.report(
                    "Recording",
                    "RAW 源端丢事件：时间轴断了 ${integrity.evt3TimeHighJumps} 处，" +
                        "最长 ${"%.0f".format(integrity.maxTimelineGapMs)} ms。" +
                        "手机侧写盘完好，建议收紧 ROI 或降低事件率后重录"
                )
                else -> ErrorReporter.report(
                    "Recording",
                    "RAW 完整性失败：丢块=${integrity.droppedBlocks}，写入错误=${integrity.writeErrors}，" +
                        "USB错误=${integrity.usbWaitErrors + integrity.usbRequeueFailures}"
                )
            }
        }
        imuCollector.stop()
        isRecording = false
        log("[Rec] Event stream stopped")
    }

    /** Step 2: finalize metadata — called after RGB recording also finishes. */
    fun finalizeRecording(rgbOffsetMs: Long = -1L) {
        recordingManager.stop(currentTauMs, currentBiasPreset, rgbOffsetMs,
            syncManager.lastResult?.clockOffsetUs, currentRoi, pendingRecordingIntegrity,
            ercTargetMev = currentErcTargetMev,
            ercDropping = currentErcDropping,
            biasDacs = eventStreamRepo.sensorConfig.biasSnapshot()
                .mapKeys { it.key.name },
            previewDecodeBypassed = bypassPreviewDecodeWhileRecording)
        pendingRecordingIntegrity = null
        log("[Rec] Saved — sync=${syncManager.lastResult?.let { "${it.clockOffsetUs}µs (${it.method})" } ?: "none"}")
        runOnUiThread { onRecordingFinalized?.invoke() }
    }

    /** Convenience: stop event + finalize in one call (use when no RGB). */
    fun stopRecording() {
        stopEventRecording()
        finalizeRecording(-1L)
    }

    // ── Bias presets ──────────────────────────────────────────────────────
    fun showOverlay(fragment: Fragment, tag: String) {
        val overlay = findViewById<android.widget.FrameLayout>(R.id.overlayContainer)
        val enterDistance = 10f * resources.displayMetrics.density

        // A short surface transition makes navigation feel continuous without touching the
        // camera, renderer, USB reader, or recording threads. System animator scale still
        // controls this animation, including the user's remove-animations preference.
        overlay.animate().cancel()
        overlay.alpha = 0f
        overlay.translationY = enterDistance
        overlay.visibility = View.VISIBLE
        supportFragmentManager.beginTransaction()
            .replace(R.id.overlayContainer, fragment, tag)
            .commit()
        overlay.post {
            if (overlay.visibility == View.VISIBLE) {
                overlay.animate()
                    .alpha(1f)
                    .translationY(0f)
                    .setDuration(180L)
                    .start()
            }
        }
    }

    fun closeOverlay() {
        val overlay = findViewById<android.widget.FrameLayout>(R.id.overlayContainer)
        if (overlay.visibility != View.VISIBLE) return
        val exitDistance = 6f * resources.displayMetrics.density

        overlay.animate().cancel()
        overlay.animate()
            .alpha(0f)
            .translationY(exitDistance)
            .setDuration(140L)
            .withEndAction {
                supportFragmentManager.findFragmentById(R.id.overlayContainer)?.let {
                    val transaction = supportFragmentManager.beginTransaction().remove(it)
                    if (supportFragmentManager.isStateSaved) transaction.commitAllowingStateLoss()
                    else transaction.commit()
                }
                overlay.visibility = View.GONE
                overlay.alpha = 1f
                overlay.translationY = 0f
            }
            .start()
    }

    fun showPlayback(sessionDir: java.io.File) {
        // 自动分流：slowmo session 走专用 VideoView 播放器
        if (recordingManager.isSlowmoSession(sessionDir)) {
            showOverlay(SlowmoPlaybackFragment.newInstance(sessionDir.absolutePath), "slowmo_playback")
        } else {
            showOverlay(
                PlaybackFragment.newInstance(recordingManager.eventsFile(sessionDir).absolutePath),
                "playback"
            )
        }
    }
    fun closePlayback() = closeOverlay()

    fun showGallery()      = showOverlay(galleryFragment,  "gallery")
    fun showSettings()     = showOverlay(settingsFragment, "settings")
    fun showCalibration()  = showOverlay(CalibrationFragment(), "calibration")
    fun showEventIntrinsic() = showOverlay(EventIntrinsicCalibrationFragment(), "event_intrinsic")
    fun showRgbIntrinsic()   = showOverlay(RgbIntrinsicCalibrationFragment(), "rgb_intrinsic")
    fun showEventRgbStereo() = showOverlay(EventRgbStereoCalibrationFragment(), "event_rgb_stereo")
    fun showAlignedPreview() = showOverlay(AlignedPreviewFragment(), "aligned_preview")
    fun showVfiPreview()     = showOverlay(VfiPreviewFragment(), "vfi_preview")
    fun showVfiBulletTime()  = showOverlay(VfiBulletTimeFragment(), "vfi_bullet")

    /** 对比度档位；地址、编码和范围统一由 [SensorConfigController] 按 OpenEB 处理。 */
    fun applyBiasPreset(preset: String, onDone: (() -> Unit)? = null) {
        currentBiasPreset = preset
        if (!eventStreamRepo.isConnected) { log("[Bias] Not connected"); onDone?.invoke(); return }
        lifecycleScope.launch {
            val ok = eventStreamRepo.applyContrastPreset(preset)
            val snap = eventStreamRepo.sensorConfig.biasSnapshot()
            log("[Bias] $preset → diff_on=${snap[SensorConfigController.Bias.DIFF_ON]}, " +
                "diff_off=${snap[SensorConfigController.Bias.DIFF_OFF]} ok=$ok")
            // 回调在主线程：下发是异步的，UI 必须等真正写完再回显，否则滑条会
            // 显示用户请求的值而不是实际生效的值（两者会因钳位而不同）
            onDone?.invoke()
        }
    }

    /** 当前生效的 bias 快照（含未改动的出厂值），供设置页回显。 */
    fun biasSnapshot(): Map<SensorConfigController.Bias, Int> =
        eventStreamRepo.sensorConfig.biasSnapshot()

    /** 单个 bias 参数（PRD R7a），供设置页做逐参数微调。 */
    fun applyBias(bias: SensorConfigController.Bias, dac: Int, onDone: (() -> Unit)? = null) {
        if (!eventStreamRepo.isConnected) { log("[Bias] Not connected"); onDone?.invoke(); return }
        lifecycleScope.launch {
            val ok = eventStreamRepo.setBias(bias, dac)
            val actual = eventStreamRepo.sensorConfig.biasSnapshot()[bias]
            log("[Bias] ${bias.name} → $actual (请求 $dac，区间 ${bias.minDac}..${bias.maxDac}) ok=$ok")
            onDone?.invoke()
        }
    }

    /**
     * 六个 bias 全部写回出厂值（PRD R7a）。
     *
     * 不是"重新跑 init"——那会连带复位 ROI/ERC，把另外两个旋钮一起清掉。这里只
     * 逐个写回 [SensorConfigController.Bias.factoryDefault]，其余配置原样保留。
     */
    fun resetBiasToFactory(onDone: (() -> Unit)? = null) {
        if (!eventStreamRepo.isConnected) { log("[Bias] Not connected"); onDone?.invoke(); return }
        lifecycleScope.launch {
            var ok = true
            for (b in SensorConfigController.Bias.values()) {
                ok = eventStreamRepo.setBias(b, b.factoryDefault) && ok
            }
            currentBiasPreset = "medium"
            log("[Bias] 全部恢复出厂值 ok=$ok")
            onDone?.invoke()
        }
    }

    /** ERC 目标事件率；修改策略后应结合时间轴连续性与适配器能力验证。 */
    fun applyErcTarget(mevPerSec: Int) {
        if (!eventStreamRepo.isConnected) { log("[ERC] 未连接"); return }
        lifecycleScope.launch {
            val ok = eventStreamRepo.setErcTargetMev(mevPerSec)
            log("[ERC] 目标率 → $mevPerSec MEv/s ok=$ok")
        }
    }

    /**
     * ERC 优雅丢弃（t_dropping）。
     *
     * 关 = init 的已验证状态：超标就整段节流。
     * 开 = 超标时按时间抽样丢弃，画面降密度但不再出现 84ms 空洞。
     */
    fun applyErcDropping(enabled: Boolean) {
        if (!eventStreamRepo.isConnected) { log("[ERC] 未连接"); return }
        lifecycleScope.launch {
            val ok = eventStreamRepo.setErcGracefulDropping(enabled)
            log("[ERC] 优雅丢弃 → ${if (enabled) "开" else "关"} ok=$ok")
        }
    }

    /** 回读 ESP 寄存器原始响应，用于核对写入是否真的生效（PRD T7）。 */
    fun dumpEspRegisters() {
        if (!eventStreamRepo.isConnected) { log("[Reg] 未连接"); return }
        lifecycleScope.launch { log(eventStreamRepo.dumpEspRegisters()) }
    }

    /** 当前生效的硬件 ROI（null = 全幅）。 */
    val currentRoi: android.graphics.Rect? get() = eventStreamRepo.sensorConfig.activeRoi

    /**
     * 录制时暂停预览解码。用来分离"手机跟不上"与"相机扛不住"——两者在 RAW 里
     * 产生的空洞完全同形，只能靠摘掉主机负载来区分。
     */
    var bypassPreviewDecodeWhileRecording: Boolean
        get() = eventStreamRepo.bypassPreviewDecodeWhileRecording
        set(v) {
            eventStreamRepo.bypassPreviewDecodeWhileRecording = v
            log("[Diag] 录制时暂停预览解码 → ${if (v) "开" else "关"}")
        }

    /**
     * 录制中的源端断流次数（-1 = 未录制）与最长空洞。
     *
     * 供 HUD 当场告警用。判据和事后的完整性判定是同一个（TIME_HIGH 跳变），
     * 所以 HUD 报了警，停止后的 meta 里一定是 source_gaps —— 两者不会打架。
     */
    val liveSourceGaps: Long get() = eventStreamRepo.liveSourceGaps
    val liveMaxTimelineGapMs: Float get() = eventStreamRepo.liveMaxTimelineGapMs

    /** 当前 ERC 目标事件率（MEv/s）。尚未连接时回显连接策略，而不是 init 的瞬时值。 */
    val currentErcTargetMev: Int
        get() = eventStreamRepo.sensorConfig.ercTargetMev
            ?: SensorConfigController.ERC_CONNECT_POLICY_MEV

    /** ERC 是否已开启优雅丢弃。未改动过时是 init 的状态（关）。 */
    val currentErcDropping: Boolean
        get() = eventStreamRepo.sensorConfig.ercDroppingEnabled ?: false

    /**
     * 下发硬件 ROI（PRD R1）。传 null 恢复全幅。
     *
     * 与「透视对齐框」（RoiDragView）是两个概念，别混：
     *  - 透视对齐框：软件层的 RGB↔事件视场配准辅助，四角可独立拖拽，不影响传感器出流
     *  - 硬件 ROI：片上矩形窗口，框外事件根本不会产生，直接省 USB 带宽 / 解码 CPU / 供电
     *
     * IMX636 的位图 ROI 是列掩码 × 行掩码的交集，只能表达矩形，做不了透视四边形。
     */
    /** 当前生效的片上配置快照（PRD R7b）。 */
    fun currentCaptureConfig(): CaptureConfig = CaptureConfig(
        roi = currentRoi?.let { CaptureConfig.RoiSpec.of(it) },
        ercTargetMev = currentErcTargetMev,
        ercDropping = currentErcDropping,
        biasDacs = eventStreamRepo.sensorConfig.biasSnapshot()
    )

    /**
     * 整体下发一份配置（PRD R7b）。
     *
     * 顺序与 [SensorConfigController.reapply] 一致：bias → ROI → ERC。ESP 管线顺序
     * 是 ROI→AFK→Trail→ERC，ERC 必须最后配，否则它会按尚未生效的事件率去限流。
     *
     * 只下发配置里存在的字段：缺省项保持现状，而不是被悄悄重置成默认值 —— 导入
     * 一份只写了 ERC 的配置，不应该顺手把 bias 也推回出厂。
     */
    fun applyCaptureConfig(cfg: CaptureConfig, onDone: (() -> Unit)? = null) {
        if (!eventStreamRepo.isConnected) { log("[Config] 未连接"); onDone?.invoke(); return }
        lifecycleScope.launch {
            var ok = true
            for ((bias, dac) in cfg.biasDacs) {
                ok = eventStreamRepo.setBias(bias, dac) && ok
            }
            if (cfg.roi != null || cfg.ercTargetMev != null || cfg.ercDropping != null) {
                cfg.roi?.let {
                    ok = eventStreamRepo.setRoi(it.toRect()) && ok
                    renderer?.roiRect = eventStreamRepo.sensorConfig.activeRoi
                }
                cfg.ercDropping?.let { ok = eventStreamRepo.setErcGracefulDropping(it) && ok }
                cfg.ercTargetMev?.let { ok = eventStreamRepo.setErcTargetMev(it) && ok }
            }
            log("[Config] 已应用：${cfg.summary()} ok=$ok")
            ErrorReporter.info("Config",
                if (ok) "配置已应用：${cfg.summary()}" else "配置部分下发失败，详见日志")
            onDone?.invoke()
        }
    }

    fun applyRoi(rect: android.graphics.Rect?) {
        if (!eventStreamRepo.isConnected) { log("[ROI] 未连接"); return }
        lifecycleScope.launch {
            val ok  = eventStreamRepo.setRoi(rect)
            // 与硬件状态保持一致；renderer 侧仅用于叠加显示边界框
            renderer?.roiRect = eventStreamRepo.sensorConfig.activeRoi
            val pct = eventStreamRepo.sensorConfig.areaPercent(eventStreamRepo.sensorConfig.activeRoi)
            log("[ROI] ${rect?.let { "${it.width()}×${it.height()} @(${it.left},${it.top}) = $pct% 全幅" } ?: "全幅"} ok=$ok")
        }
    }

    // ── Helpers ───────────────────────────────────────────────────────────
    private fun checkUsbHostSupport() {
        val ok = packageManager.hasSystemFeature("android.hardware.usb.host")
        val msg = if (ok) "USB Host: SUPPORTED" else "USB Host: NOT SUPPORTED"
        lastUsbHostStatus = msg
        onUsbHostStatus?.invoke(msg)
    }

    private fun setConnStatus(msg: String) {
        lastConnStatus = msg
        onConnStatus?.invoke(msg)
    }

    private fun notifyConnectEnabled(en: Boolean) {
        connectEnabled = en
        onConnectEnabled?.invoke(en)
    }

    private fun log(msg: String) {
        Log.d(TAG, msg)
        onLog?.invoke(msg)
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        try {
            ContextCompat.registerReceiver(
                this,
                usbReceiver,
                filter,
                ContextCompat.RECEIVER_EXPORTED
            )
        } catch (e: Exception) { Log.e(TAG, "registerReceiver: $e") }
    }

    private fun requestPermission(device: UsbDevice) {
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            else PendingIntent.FLAG_UPDATE_CURRENT
            val pi = PendingIntent.getBroadcast(this, device.deviceId, Intent(ACTION_USB_PERMISSION), flags)
            usbManager.requestPermission(device, pi)
        } catch (e: Exception) { Log.e(TAG, "requestPermission: $e") }
    }

    private fun getUsbDevice(intent: Intent): UsbDevice? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
    } catch (_: Exception) { null }
}
