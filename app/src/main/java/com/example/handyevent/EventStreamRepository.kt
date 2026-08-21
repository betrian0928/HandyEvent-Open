package com.example.handyevent

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.OutputStream
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 事件相机数据源单例。
 *
 * 把 USB 设备打开、相机初始化、事件分发、连接状态从 MainActivity 抽离出来。
 * 任何 Fragment / ViewModel / 业务组件都从这里订阅状态和事件。
 *
 * ## 两种订阅模式
 *
 * - **状态（StateFlow）**：连接状态、统计、录制状态。任何 UI 都可以 `collect`
 *   ```kotlin
 *   lifecycleScope.launch {
 *       repo.connectionState.collect { state -> tvStatus.text = state.message }
 *   }
 *   ```
 *
 * - **事件流（Listener）**：高频原始事件批。低延迟同步分发，多个 listener 并行处理。
 *   ```kotlin
 *   val l: EventListener = { xyp, ts, n -> renderer.pushEventsBatch(xyp, ts, n) }
 *   repo.addEventListener(l)
 *   ...
 *   repo.removeEventListener(l)
 *   ```
 *   注意：xyp/ts 数组在 listener 返回后会被复用，**不要在监听器外保存引用**。
 *
 * ## 不在 Repository 里的事
 *
 * - USB 设备发现 / 权限请求：仍在 MainActivity（需要 Android Context + BroadcastReceiver）
 * - 录制文件管理（RecordingManager）：业务对象，与 Repository 协作但不归 Repository
 * - 渲染、检测、标定：这些是事件的"消费者"，订阅 Repository 的事件流
 */
class EventStreamRepository private constructor() {

    enum class Phase {
        IDLE,           // 没设备
        CONNECTING,     // 正在打开
        INITIALIZING,   // 相机初始化中
        STREAMING,      // 正常数据流
        ERROR           // 故障
    }

    data class ConnectionState(
        val phase: Phase = Phase.IDLE,
        val message: String = "未连接",
        val deviceName: String? = null,
        val probeInfo: String = ""
    )

    data class StreamStats(
        val bytesPerSec: Long = 0L,
        val totalBytes: Long = 0L,
        val packetCount: Long = 0L,
        /**
         * 解码后的事件率（事件/秒）。
         *
         * 这是唯一能和 ERC 目标率直接比较的量 —— 之前 app 只统计 MB/s，而 ERC 的
         * 阈值是按事件计的，导致拍摄时根本看不出自己离触发节流还有多远。
         */
        val eventsPerSec: Long = 0L
    )

    /** 高频事件批的监听器。回调里 xyp/ts 数组不可保存。 */
    fun interface EventListener {
        fun onEvents(xyp: IntArray, ts: IntArray, count: Int)
    }

    // ── 状态流 ────────────────────────────────────────────────────────────
    private val _connectionState = MutableStateFlow(ConnectionState())
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _stats = MutableStateFlow(StreamStats())
    val stats: StateFlow<StreamStats> = _stats.asStateFlow()

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()

    // ── 事件监听器（多消费者）─────────────────────────────────────────────
    private val listeners = CopyOnWriteArrayList<EventListener>()

    fun addEventListener(l: EventListener) { listeners.add(l) }
    fun removeEventListener(l: EventListener) { listeners.remove(l) }

    // ── 兼容接口（让旧代码继续工作的桥接）────────────────────────────────
    var reader: UsbReader? = null
        private set

    val isConnected: Boolean get() = reader?.isOpen() == true

    /**
     * 片上 ESP 配置（PRD R1–R5，当前含硬件 ROI）。
     * 进程级持有：断线重连后 [SensorConfigController.activeRoi] 仍在，
     * 由 `UsbReader.onCameraInitialized` 钩子自动重新下发。
     */
    val sensorConfig = SensorConfigController { addr, value ->
        reader?.writeRegister(addr, value) ?: false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 事件计数与上次统计时刻 —— 只由 USB 读线程写，用于算 [StreamStats.eventsPerSec]。 */
    private val eventCounter = java.util.concurrent.atomic.AtomicLong()
    @Volatile private var lastStatsNs = 0L

    // ── 主流程 ────────────────────────────────────────────────────────────

    /**
     * 打开设备 → init → 启动流。
     * 整个过程异步在 IO 线程跑，通过 connectionState 反馈进度。
     */
    fun connect(device: UsbDevice, usbManager: UsbManager) {
        scope.launch { doConnect(device, usbManager) }
    }

    private suspend fun doConnect(device: UsbDevice, usbManager: UsbManager) {
        val name = DeviceProfile.of(device).displayName

        _connectionState.value = ConnectionState(Phase.CONNECTING, "正在打开...", name)

        val r = UsbReader(
            device = device,
            usbManager = usbManager,
            onStats = { bps, total, pkts ->
                // 事件率按两次 onStats 之间实际经过的时间算，不假设回调周期
                val now = System.nanoTime()
                val elapsedNs = if (lastStatsNs == 0L) 0L else now - lastStatsNs
                lastStatsNs = now
                val n = eventCounter.getAndSet(0L)
                val evPerSec = if (elapsedNs > 0L) n * 1_000_000_000L / elapsedNs else 0L
                _stats.value = StreamStats(bps, total, pkts, evPerSec)
            },
            onError = { msg ->
                ErrorReporter.report("USB", msg)
            },
            onFirstData = { msg ->
                Log.d(TAG, "First data: $msg")
            },
            onEvents = { xyp, ts, count ->
                // 单次原子加，不是每事件一次 —— 这条在 USB 读线程上，不能加负担
                eventCounter.addAndGet(count.toLong())
                // 同步分发给所有 listener；他们处理完才返回 USB 线程
                for (l in listeners) {
                    try { l.onEvents(xyp, ts, count) }
                    catch (e: Throwable) { ErrorReporter.warn(TAG, "Listener crashed: ${e.message}") }
                }
            }
        )

        val probe = r.probe()
        val openErr = r.open()
        if (openErr != null) {
            _connectionState.value = ConnectionState(Phase.ERROR, "打开失败: $openErr")
            ErrorReporter.report("USB", "打开失败: $openErr")
            return
        }

        reader = r
        r.bypassPreviewDecodeWhileRecording = bypassPreviewDecodeWhileRecording
        // init 序列会把片上 ESP 配置复位；自愈时也走同一入口，因此挂钩重下发。
        // 必须在首次 initialize() 之前挂上（全幅时 reapply 是空操作，无副作用）。
        r.onCameraInitialized = { sensorConfig.reapply() }
        _connectionState.value = ConnectionState(Phase.INITIALIZING, "初始化相机...", name, probe)

        val initErr = withContext(Dispatchers.IO) { r.initialize() }
        if (initErr != null) {
            _connectionState.value = ConnectionState(Phase.ERROR, "初始化失败: $initErr", name, probe)
            ErrorReporter.report("Camera", "初始化失败: $initErr")
            r.stop()
            reader = null
            return
        }

        r.startReading()
        streamingSinceMs = android.os.SystemClock.elapsedRealtime()
        _connectionState.value = ConnectionState(Phase.STREAMING, "已连接 — 流式接收中", name, probe)
        ErrorReporter.info("Camera", "相机就绪")
    }

    /**
     * 录制中的源端断流次数（-1 = 未录制），以及最长空洞毫秒数。
     *
     * 直通 [UsbReader] 的原子计数，不缓存 —— HUD 每 100ms 读一次，缓存只会带来
     * 滞后而没有任何收益。
     */
    val liveSourceGaps: Long get() = reader?.liveSourceGaps ?: -1L
    val liveMaxTimelineGapMs: Float get() = reader?.liveMaxTimelineGapMs ?: 0f

    /** 当前连接设备的画像 —— 录制元数据与 RAW 头的几何都取自这里。 */
    val deviceProfile: DeviceProfile? get() = reader?.profile

    /** 请求立即重启相机流水线（事件流静默时由 B0 等场景主动触发，≤2s 后生效） */
    fun requestRevive() { reader?.requestRevive() }

    /** 进入 STREAMING 的时刻（elapsedRealtime ms），0=未在流。
     *  B0 用它判断相机是否"刚上电"——上电瞬态期间再开 CameraX 必断流 */
    @Volatile var streamingSinceMs: Long = 0L
        private set

    fun disconnect() {
        if (_isRecording.value) stopRecording()
        streamingSinceMs = 0L
        reader?.stop()
        reader = null
        _connectionState.value = ConnectionState(Phase.IDLE, "已断开")
        _stats.value = StreamStats()
    }

    fun startRecording(stream: OutputStream): Boolean {
        val started = reader?.startRecording(stream) == true
        _isRecording.value = started
        return started
    }

    fun stopRecording(): RecordingIntegrity? {
        val integrity = reader?.stopRecordingAndDrain()
        _isRecording.value = false
        return integrity
    }

    /**
     * 录制期间跳过预览解码（诊断兼保命开关）。
     *
     * 主机跟不上会让相机 FIFO 堵住并丢事件，产生与硬件极限同形的空洞；关掉解码
     * 是目前唯一能在同一台设备上分离"手机侧"与"相机侧"的判据。
     */
    @Volatile
    var bypassPreviewDecodeWhileRecording = false
        set(v) { field = v; reader?.bypassPreviewDecodeWhileRecording = v }

    /** 写寄存器（bias/ERC 调整等），返回是否成功。在 IO 线程执行。 */
    suspend fun writeRegister(addr: Int, value: Int): Boolean = withContext(Dispatchers.IO) {
        reader?.writeRegister(addr, value) ?: false
    }

    /**
     * 下发硬件 ROI（PRD R1）。`null` = 全幅。
     * 内部是 65 条阻塞式寄存器写入，已切到 IO 线程。
     */
    suspend fun setRoi(rect: android.graphics.Rect?): Boolean = withContext(Dispatchers.IO) {
        sensorConfig.setRoi(rect)
    }

    /**
     * ERC 目标事件率（PRD R5）。init 写死 50 MEv/s，超标即整段节流 ~85ms —— 这是
     * 周期性黑屏的直接成因，不是 USB 带宽墙。
     */
    suspend fun setErcTargetMev(mevPerSec: Int): Boolean = withContext(Dispatchers.IO) {
        sensorConfig.setErcTargetMev(mevPerSec)
    }

    /** ERC 优雅丢弃（t_dropping）。关闭 = 恢复 init 的已验证状态。 */
    suspend fun setErcGracefulDropping(enabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        sensorConfig.setErcGracefulDropping(enabled)
    }

    /** 单个 bias 参数。 */
    suspend fun setBias(bias: SensorConfigController.Bias, dac: Int): Boolean =
        withContext(Dispatchers.IO) { sensorConfig.setBias(bias, dac) }

    /** 对比度档位（只动 DIFF_ON / DIFF_OFF）。 */
    suspend fun applyContrastPreset(level: String): Boolean = withContext(Dispatchers.IO) {
        sensorConfig.applyContrastPreset(level)
    }

    /**
     * 回读一组 ESP 寄存器的原始响应，用于上机核对写入是否真的生效。
     *
     * 响应帧的字段布局尚未确定（app 此前从未解析过读回响应），所以这里**只返回原始
     * 字节**，由调用方打印。上机看过真实响应后再补解码，不在这里猜格式。
     */
    suspend fun dumpEspRegisters(): String = withContext(Dispatchers.IO) {
        reader?.dumpRegisters(SensorConfigController.DIAGNOSTIC_REGISTERS) ?: "未连接"
    }

    companion object {
        private const val TAG = "EventStreamRepo"
        @Volatile private var instance: EventStreamRepository? = null
        fun get(): EventStreamRepository {
            return instance ?: synchronized(this) {
                instance ?: EventStreamRepository().also { instance = it }
            }
        }
    }
}
