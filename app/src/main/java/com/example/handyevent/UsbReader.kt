package com.example.handyevent

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Build
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.util.Log
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

private const val TAG = "UsbReader"
private const val BULK_TIMEOUT_MS = 100
// Buffer size and request count jointly bound preview latency and usbfs in-flight memory.
// Keep their product comfortably below common usbfs limits when tuning either value.
private const val BUFFER_SIZE = 1024 * 128                // 128 KB per URB (~10 ms observed target)
private const val WRITE_POOL_SIZE = 128                   // 16 MB async recording buffer, unchanged
private const val NUM_USB_REQUESTS = 64                   // 8 MB in flight, unchanged
private const val REQUEST_WAIT_TIMEOUT_MS = 2000L
// EVT3 vector tokens can expand by 6x. Decode a large URB in bounded regions so
// the fixed output arrays can never fill and silently discard the rest.
private const val DECODE_CHUNK_BYTES = 16 * 1024
// 预览缓冲刻意小：预览可丢，录制不可丢。3 MB 足够吸收渲染线程的抖动，
// 又不至于在解码跟不上时积累出巨大的显示延迟。
private const val PREVIEW_POOL_SIZE = 24
private const val RECORDING_DRAIN_TIMEOUT_MS = 3_000L

/**
 * Per-session proof of RAW integrity.
 *
 * Two independent failure locations are deliberately not merged:
 *   - **Host path** — blocks accepted for recording but never reached disk. [isClean].
 *   - **Source path** — the camera stopped emitting for whole stretches of the timeline,
 *     so the events never existed in the file to begin with. [isSourceContinuous].
 *
 * A session may pass the host check while still containing source-timeline gaps, so both
 * dimensions are reported independently.
 */
data class RecordingIntegrity(
    val sessionId: Long,
    val enqueuedBlocks: Long,
    val enqueuedBytes: Long,
    val writtenBlocks: Long,
    val writtenBytes: Long,
    val droppedBlocks: Long,
    val droppedBytes: Long,
    val writeErrors: Long,
    val maxQueueDepth: Int,
    val usbWaitErrors: Long,
    val usbRequeueFailures: Long,
    val evt3TimeHighTokens: Long,
    val evt3TimeHighJumps: Long,
    val maxTimeHighStep: Int,
    val maxUsbBlockGapMs: Float,
    val oddLengthUsbBlocks: Long,
    val drainCompleted: Boolean,
    /** EVT3 `OTHERS` (0xE) monitoring events — the sensor's own drop/count telemetry. */
    val evt3MonitorTokens: Long = 0L,
    /** EVT3 `CONTINUED_4`/`CONTINUED_12` (0x7/0xF) payload tokens carried by the above. */
    val evt3ContinuationTokens: Long = 0L,
    /**
     * Preview blocks the decode thread could not keep up with, so they were dropped.
     *
     * Preview-only: the RAW on disk is unaffected. Non-zero simply means the renderer
     * was outrun, which is the intended relief valve — before the decode moved off the
     * USB reader thread, the same overload stalled the camera instead.
     */
    val previewBlocksDropped: Long = 0L
) {
    /** Host side: every block accepted for recording reached disk intact. */
    val isClean: Boolean get() = drainCompleted && enqueuedBlocks > 0 &&
        enqueuedBlocks == writtenBlocks && enqueuedBytes == writtenBytes &&
        droppedBlocks == 0L && writeErrors == 0L &&
        usbWaitErrors == 0L && usbRequeueFailures == 0L

    /**
     * Source side: the EVT3 timebase advanced without skipping.
     *
     * `TIME_HIGH` is a keep-alive — the sensor emits it on a fixed cadence even when the
     * scene produces no events, so a skipped step is the stream going silent, not a quiet
     * scene. Any skipped step counts as a source-timeline discontinuity.
     */
    val isSourceContinuous: Boolean get() = evt3TimeHighJumps == 0L

    /** Longest timeline hole, in ms. One `TIME_HIGH` step = 4096 µs. */
    val maxTimelineGapMs: Float
        get() = if (evt3TimeHighJumps == 0L) 0f else maxTimeHighStep * 4.096f

    /**
     * Host-path loss outranks source-path loss: it is the more severe defect and the only
     * one the app can actually fix on its own.
     */
    val status: String get() = when {
        enqueuedBlocks == 0L -> "empty"
        !isClean -> "corrupt"
        !isSourceContinuous -> "source_gaps"
        else -> "ok"
    }
}

data class EndpointInfo(
    val iface: UsbInterface,
    val endpoint: UsbEndpoint
)

/**
 * 实际选中的三个端点。地址不再假定固定 —— 由 [selectEndpoints] 依据设备画像或
 * 启发式挑出。硬件控制协议由 [CameraControlAdapter] 隔离。
 */
data class DeviceEndpoints(
    val iface: UsbInterface,
    val dataIn: UsbEndpoint,          // 事件流
    val cmdOut: UsbEndpoint?,         // 命令下发
    val cmdIn: UsbEndpoint?           // 命令响应
)

class UsbReader(
    private val device: UsbDevice,
    private val usbManager: UsbManager,
    private val onStats: (bytesPerSec: Long, totalBytes: Long, packetCount: Long) -> Unit,
    private val onError: (String) -> Unit,
    private val onFirstData: ((String) -> Unit)? = null,
    private val onEvents: ((xypBuf: IntArray, tsBuf: IntArray, count: Int) -> Unit)? = null
) {
    private var connection: UsbDeviceConnection? = null
    private var endpoints: DeviceEndpoints? = null
    private var controlAdapter: CameraControlAdapter? = null

    /**
     * 这台设备的画像 —— 决定端点怎么挑、能不能下发初始化和寄存器命令。
     *
     * 认不出的设备也会拿到一份 UNKNOWN 画像，但不会收到控制命令。
     */
    val profile: DeviceProfile = DeviceProfile.of(device)

    @Volatile private var running = false

    /**
     * 录制期间连预览入队都跳过，把 USB 读线程的负担压到绝对最低。
     *
     * 解码本身已经移到独立线程（见读循环注释），正常情况下不需要这个开关。留着
     * 是为了在极端速率下还能再省掉一次 memcpy，以及作为归因实验的对照手段。
     */
    @Volatile var bypassPreviewDecodeWhileRecording = false

    private var readerThread: Thread? = null
    private var previewThread: Thread? = null

    /**
     * 预览通道：读线程只拷贝入队，解码在 usb-preview 线程上做。
     *
     * 池子刻意开得小（3 MB）且**满了就丢**：预览是可丢的，录制不是。丢块会让
     * [Evt3Decoder] 的 currentY / baseX 短暂失同步，但 ADDR_Y 平均每 6 个 token
     * 就出现一次，下一帧就自愈——这点画面瑕疵远比拖垮采集划算。
     */
    private data class PreviewBlock(val buf: ByteArray, val len: Int)
    private val previewBufferPool =
        java.util.concurrent.ArrayBlockingQueue<ByteArray>(PREVIEW_POOL_SIZE)
    private val previewQueue =
        java.util.concurrent.ArrayBlockingQueue<PreviewBlock>(PREVIEW_POOL_SIZE)
    private val droppedPreviewBlocks = AtomicLong()

    /** 预览通道因跟不上而丢弃的块数 —— 只影响画面，不影响 RAW。 */
    val previewBlocksDropped: Long get() = droppedPreviewBlocks.get()

    /**
     * 录制进行中的源端断流次数；未在录制时为 -1。
     *
     * 判据与事后的完整性判定完全一致（TIME_HIGH 值跳变 > 1），只是提前到录制当场。
     * 事后才知道数据废了，意味着那条动作已经做完、现场也散了；当场知道才能重来。
     */
    val liveSourceGaps: Long get() = activeRecording?.evt3TimeHighJumps?.get() ?: -1L

    /** 录制进行中观察到的最长时间轴空洞（ms）；未在录制时为 0。 */
    val liveMaxTimelineGapMs: Float
        get() = activeRecording?.let { sink ->
            if (sink.evt3TimeHighJumps.get() == 0L) 0f
            else sink.maxTimeHighStep.get() * 4.096f
        } ?: 0f

    /** 读线程调用：一次 memcpy 入队，绝不阻塞。 */
    private fun offerPreview(src: ByteArray, len: Int) {
        val buf = previewBufferPool.poll()
        if (buf == null) { droppedPreviewBlocks.incrementAndGet(); return }
        System.arraycopy(src, 0, buf, 0, len)
        if (!previewQueue.offer(PreviewBlock(buf, len))) {
            previewBufferPool.offer(buf)
            droppedPreviewBlocks.incrementAndGet()
        }
    }
    private var writerThread: Thread? = null
    private var firstDataReported = false
    private val decoder = Evt3Decoder()
    private val xypBuf = IntArray(300_000)
    private val tsBuf  = IntArray(300_000)

    // 异步磁盘写入：数据项绑定录制会话，禁止旧队列写入新文件。
    private class RecordingSink(
        val id: Long,
        val stream: OutputStream,
        val usbWaitErrorsAtStart: Long,
        val usbRequeueFailuresAtStart: Long,
        val previewDropsAtStart: Long
    ) {
        val enqueuedBlocks = AtomicLong()
        val enqueuedBytes = AtomicLong()
        val writtenBlocks = AtomicLong()
        val writtenBytes = AtomicLong()
        val droppedBlocks = AtomicLong()
        val droppedBytes = AtomicLong()
        val writeErrors = AtomicLong()
        val maxQueueDepth = java.util.concurrent.atomic.AtomicInteger()
        val lossReported = AtomicBoolean()
        val evt3TimeHighTokens = AtomicLong()
        val evt3TimeHighJumps = AtomicLong()
        val maxTimeHighStep = java.util.concurrent.atomic.AtomicInteger()
        val maxUsbBlockGapNs = AtomicLong()
        val oddLengthUsbBlocks = AtomicLong()
        val evt3MonitorTokens = AtomicLong()
        val evt3ContinuationTokens = AtomicLong()
        private var lastTimeHigh = -1
        private var lastUsbBlockNs = 0L

        /** Called only by the USB reader thread while holding recordLock. */
        fun observeRawBlock(buf: ByteArray, length: Int, arrivalNs: Long) {
            if (lastUsbBlockNs != 0L) {
                val gap = (arrivalNs - lastUsbBlockNs).coerceAtLeast(0L)
                maxUsbBlockGapNs.getAndUpdate { old -> maxOf(old, gap) }
            }
            lastUsbBlockNs = arrivalNs
            if (length and 1 != 0) oddLengthUsbBlocks.incrementAndGet()

            var offset = 0
            // Accumulate per block, publish once — these fire ~50k/s and must not add
            // an atomic RMW per token to the USB reader thread.
            var monitorTokens = 0
            var continuationTokens = 0
            while (offset + 1 < length) {
                val token = (buf[offset].toInt() and 0xFF) or
                    ((buf[offset + 1].toInt() and 0xFF) shl 8)
                when (token ushr 12) {
                    0x8 -> {
                        val value = token and 0x0FFF
                        evt3TimeHighTokens.incrementAndGet()
                        if (lastTimeHigh >= 0) {
                            val step = (value - lastTimeHigh + 4096) and 0x0FFF
                            if (step > 1) evt3TimeHighJumps.incrementAndGet()
                            maxTimeHighStep.getAndUpdate { old -> maxOf(old, step) }
                        }
                        lastTimeHigh = value
                    }
                    // OTHERS + its continuation payload: the sensor's own monitoring
                    // channel, which is where event-drop and rate-control counters are
                    // reported. Counted only — the subtype encoding has not been verified
                    // against this hardware, so decoding stays in offline analysis instead
                    // of being guessed at on the capture path.
                    0xE -> monitorTokens++
                    0x7, 0xF -> continuationTokens++
                }
                offset += 2
            }
            if (monitorTokens > 0) evt3MonitorTokens.addAndGet(monitorTokens.toLong())
            if (continuationTokens > 0) evt3ContinuationTokens.addAndGet(continuationTokens.toLong())
        }

        fun snapshot(
            drainCompleted: Boolean,
            usbWaitErrorsNow: Long,
            usbRequeueFailuresNow: Long,
            previewDropsNow: Long
        ) = RecordingIntegrity(
            sessionId = id,
            enqueuedBlocks = enqueuedBlocks.get(),
            enqueuedBytes = enqueuedBytes.get(),
            writtenBlocks = writtenBlocks.get(),
            writtenBytes = writtenBytes.get(),
            droppedBlocks = droppedBlocks.get(),
            droppedBytes = droppedBytes.get(),
            writeErrors = writeErrors.get(),
            maxQueueDepth = maxQueueDepth.get(),
            usbWaitErrors = (usbWaitErrorsNow - usbWaitErrorsAtStart).coerceAtLeast(0L),
            usbRequeueFailures = (usbRequeueFailuresNow - usbRequeueFailuresAtStart).coerceAtLeast(0L),
            evt3TimeHighTokens = evt3TimeHighTokens.get(),
            evt3TimeHighJumps = evt3TimeHighJumps.get(),
            maxTimeHighStep = maxTimeHighStep.get(),
            maxUsbBlockGapMs = maxUsbBlockGapNs.get() / 1_000_000f,
            oddLengthUsbBlocks = oddLengthUsbBlocks.get(),
            drainCompleted = drainCompleted,
            evt3MonitorTokens = evt3MonitorTokens.get(),
            evt3ContinuationTokens = evt3ContinuationTokens.get(),
            previewBlocksDropped = (previewDropsNow - previewDropsAtStart).coerceAtLeast(0L)
        )
    }

    private sealed class WriteCommand {
        data class Data(
            val buf: ByteArray,
            val len: Int,
            val sink: RecordingSink
        ) : WriteCommand()
        data class Drain(
            val sink: RecordingSink,
            val latch: CountDownLatch
        ) : WriteCommand()
    }

    private val writeBufferPool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(WRITE_POOL_SIZE)
    // +1 guarantees that a drain barrier always fits behind all pooled data blocks.
    private val writeQueue = java.util.concurrent.ArrayBlockingQueue<WriteCommand>(WRITE_POOL_SIZE + 1)
    private val recordLock = Any()
    private val recordingIds = AtomicLong()
    private val totalDroppedWrites = AtomicLong()
    private val usbWaitErrors = AtomicLong()
    private val usbRequeueFailures = AtomicLong()
    @Volatile private var activeRecording: RecordingSink? = null

    fun startRecording(stream: OutputStream): Boolean = synchronized(recordLock) {
        if (!running || activeRecording != null) return@synchronized false
        activeRecording = RecordingSink(
            id = recordingIds.incrementAndGet(),
            stream = stream,
            usbWaitErrorsAtStart = usbWaitErrors.get(),
            usbRequeueFailuresAtStart = usbRequeueFailures.get(),
            previewDropsAtStart = droppedPreviewBlocks.get()
        )
        true
    }

    /**
     * Detaches the active session and waits until every preceding data item is written.
     * The enqueue path uses the same lock, so no item for this session can appear after
     * the drain barrier.
     */
    fun stopRecordingAndDrain(timeoutMs: Long = RECORDING_DRAIN_TIMEOUT_MS): RecordingIntegrity? {
        lateinit var sink: RecordingSink
        val latch = CountDownLatch(1)
        val barrierQueued = synchronized(recordLock) {
            sink = activeRecording ?: return null
            activeRecording = null
            writeQueue.offer(WriteCommand.Drain(sink, latch))
        }
        val drained = barrierQueued && try {
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (!drained) sink.writeErrors.incrementAndGet()
        return sink.snapshot(drained, usbWaitErrors.get(), usbRequeueFailures.get(),
            droppedPreviewBlocks.get())
    }

    // Returns a human-readable description of all interfaces/endpoints, or an error string.
    fun probe(): String {
        val sb = StringBuilder()
        sb.appendLine("Device: ${device.productName}")
        sb.appendLine("VID/PID: 0x${device.vendorId.toString(16).uppercase()} / 0x${device.productId.toString(16).uppercase()}")

        // USB speed detection
        val usbVersion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) device.version else "unknown"
        var maxBulkPkt = 0
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK && ep.maxPacketSize > maxBulkPkt)
                    maxBulkPkt = ep.maxPacketSize
            }
        }
        // 检测"设备是 SS、但 link 协商成 HS"——这就是仿冒/损坏 USB 3.0 cable 的特征
        val devClaimsSs = usbVersion.toString().let { it.startsWith("3.") }
        val speedStr = when {
            maxBulkPkt >= 1024 -> "USB 3.0 SuperSpeed ✓ (maxPkt=$maxBulkPkt)"
            maxBulkPkt == 512 && devClaimsSs ->
                "⚠ DEVICE IS SS BUT LINK = High Speed (maxPkt=$maxBulkPkt) — 多半是线/接口接触不良！"
            maxBulkPkt == 512  -> "USB 2.0 High Speed  (maxPkt=$maxBulkPkt)"
            maxBulkPkt > 0     -> "USB 1.1 Full Speed  (maxPkt=$maxBulkPkt)"
            else               -> "Unknown"
        }
        sb.appendLine("USB version : $usbVersion")
        sb.appendLine("USB speed   : $speedStr")
        sb.appendLine("Interfaces  : ${device.interfaceCount}")
        sb.appendLine()

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            sb.appendLine("Interface $i — class=${iface.interfaceClass} subclass=${iface.interfaceSubclass} proto=${iface.interfaceProtocol}")
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                val dir = if (ep.direction == UsbConstants.USB_DIR_IN) "IN" else "OUT"
                val type = when (ep.type) {
                    UsbConstants.USB_ENDPOINT_XFER_BULK -> "BULK"
                    UsbConstants.USB_ENDPOINT_XFER_INT  -> "INT"
                    UsbConstants.USB_ENDPOINT_XFER_ISOC -> "ISOC"
                    UsbConstants.USB_ENDPOINT_XFER_CONTROL -> "CTRL"
                    else -> "?"
                }
                val marker = if (ep.direction == UsbConstants.USB_DIR_IN && ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) " ◀ bulk IN" else ""
                sb.appendLine("  EP$j: addr=0x${ep.address.toString(16)} $dir $type maxPkt=${ep.maxPacketSize}$marker")
            }
            sb.appendLine()
        }
        return sb.toString()
    }

    // Opens the device and maps all three endpoints.
    // Returns null on success, error string on failure.
    fun open(): String? {
        val conn = usbManager.openDevice(device)
            ?: return "openDevice() failed — is permission granted?"

        // 枚举所有接口上的 BULK 端点，交给 selectEndpoints 按设备画像/启发式挑选。
        // 原实现把 0x81/0x82 写死在这里，换一台端点编号不同的相机就直接开不了。
        val descriptors = device.bulkEndpointDescriptors()

        val pick = selectEndpoints(profile, descriptors) ?: run {
            conn.close()
            return "未找到 BULK IN 端点（共 ${descriptors.size} 个 BULK 端点）—— " +
                "${profile.displayName} ${profile.vidPid} 不像事件相机"
        }

        val iface = device.getInterface(pick.interfaceIndex)
        fun endpointAt(addr: Int?): UsbEndpoint? {
            if (addr == null) return null
            for (j in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(j)
                if (ep.address == addr) return ep
            }
            return null
        }
        val epIn = endpointAt(pick.dataIn) ?: run {
            conn.close(); return "端点 0x${pick.dataIn.toString(16)} 在接口 ${pick.interfaceIndex} 上找不到"
        }
        val cmdOut = endpointAt(pick.cmdOut)
        val cmdIn  = endpointAt(pick.cmdIn)

        if (!conn.claimInterface(iface, true)) {
            conn.close()
            return "claimInterface(${iface.id}) failed"
        }

        connection = conn
        endpoints = DeviceEndpoints(iface, epIn, cmdOut, cmdIn)
        Log.d(TAG, "Opened ${profile.displayName} ${profile.vidPid} [${profile.transport}] " +
            "iface=${pick.interfaceIndex} dataIn=0x${epIn.address.toString(16)} " +
            "cmdOut=${cmdOut?.let{"0x${it.address.toString(16)}"}} cmdIn=${cmdIn?.let{"0x${it.address.toString(16)}"}}")
        return null
    }

    /**
     * 初始化序列跑完后的回调。
     *
     * init 会把片上 ESP 配置（ROI 等）复位为全幅，而断流自愈也走 [initialize]
     * 重发整套序列，所以用户配置必须在这里重新下发，否则一次自愈之后就无声失效。
     *
     * 运行在调用 [initialize] 的线程上：首次连接是 IO 线程，自愈时是 USB 读线程。
     */
    @Volatile var onCameraInitialized: (() -> Unit)? = null

    fun initialize(): String? {
        val conn = connection ?: return "Not opened"
        val eps  = endpoints  ?: return "No endpoints"
        runCatching { controlAdapter?.close() }
        controlAdapter = null
        val adapter = CameraAdapterRegistry.create(profile.transport, conn, eps)
            ?: return "${profile.displayName} 没有已注册的相机控制适配器；开源核心不会猜测或下发厂商命令"
        return try {
            val error = adapter.initialize()
            if (error != null) {
                runCatching { adapter.close() }
                return error
            }
            controlAdapter = adapter
            runCatching { onCameraInitialized?.invoke() }
                .onFailure { Log.w(TAG, "post-init hook failed: ${it.message}") }
            null
        } catch (e: Exception) {
            runCatching { adapter.close() }
            "Init failed: ${e.message}"
        }
    }

    /** Register access is delegated to the separately supplied hardware adapter. */
    fun writeRegister(addr: Int, value: Int): Boolean =
        controlAdapter?.writeRegister(addr, value) == true

    fun readRegisterRaw(addr: Int): ByteArray? = controlAdapter?.readRegisterRaw(addr)

    /**
     * Read a named set of registers and format the raw responses for the log.
     *
     * Intended for on-device verification that a write actually took effect (PRD T7),
     * which is the precondition for touching ERC at all.
     */
    fun dumpRegisters(regs: List<Pair<String, Int>>): String = buildString {
        appendLine("寄存器回读（由相机适配器返回原始字节）")
        for ((name, addr) in regs) {
            val resp = readRegisterRaw(addr)
            val hex = resp?.joinToString(" ") { "%02X".format(it) } ?: "<无响应>"
            appendLine("  0x${addr.toString(16).uppercase().padStart(4, '0')} $name")
            appendLine("      $hex")
        }
    }

    // 一次性分配（不在 startReading 里重复分配，避免 native 内存累积）
    private val usbBuffers: Array<java.nio.ByteBuffer> = Array(NUM_USB_REQUESTS) {
        java.nio.ByteBuffer.allocateDirect(BUFFER_SIZE)
    }
    private val tempArr = ByteArray(BUFFER_SIZE)
    private var usbRequests: Array<android.hardware.usb.UsbRequest?>? = null

    fun startReading() {
        val conn = connection ?: return
        val ep = endpoints?.dataIn ?: return

        running = true
        firstDataReported = false

        // 初始化写缓冲池
        writeBufferPool.clear()
        writeQueue.clear()
        repeat(WRITE_POOL_SIZE) { writeBufferPool.offer(ByteArray(BUFFER_SIZE)) }

        // 预览通道
        previewBufferPool.clear()
        previewQueue.clear()
        repeat(PREVIEW_POOL_SIZE) { previewBufferPool.offer(ByteArray(BUFFER_SIZE)) }
        droppedPreviewBlocks.set(0L)

        totalDroppedWrites.set(0L)
        usbWaitErrors.set(0L)
        usbRequeueFailures.set(0L)

        // 独立预览解码线程 —— 把 token 扫描和渲染分发从 USB 读线程上摘走。
        // 优先级低于读线程：预览落后就丢块，绝不反压采集。
        previewThread = Thread {
            Log.d(TAG, "Preview decode thread started")
            while (running || previewQueue.isNotEmpty()) {
                val item = try {
                    previewQueue.poll(200, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) { null } ?: continue

                var offset = 0
                var eventCount = 0
                while (offset + 1 < item.len) {
                    // USB EVT3 transfers and this chunk size are token aligned.
                    val decodeLength = minOf(DECODE_CHUNK_BYTES, item.len - offset) and -2
                    if (decodeLength <= 0) break
                    val count = try {
                        decoder.decode(item.buf, offset, decodeLength, xypBuf, tsBuf)
                    } catch (e: Throwable) {
                        Log.e(TAG, "preview decode failed", e); 0
                    }
                    if (count > 0) {
                        eventCount += count
                        runCatching { onEvents?.invoke(xypBuf, tsBuf, count) }
                    }
                    offset += decodeLength
                }
                previewBufferPool.offer(item.buf)

                if (!firstDataReported && eventCount > 0) {
                    firstDataReported = true
                    onFirstData?.invoke("First packet: $eventCount events decoded")
                }
            }
            Log.d(TAG, "Preview decode thread stopped (dropped=${droppedPreviewBlocks.get()})")
        }.also {
            it.name = "usb-preview"; it.isDaemon = true
            it.priority = Thread.NORM_PRIORITY - 1
            it.start()
        }

        // 独立写入线程
        writerThread = Thread {
            Log.d(TAG, "Writer thread started")
            while (running || writeQueue.isNotEmpty()) {
                try {
                    val item = writeQueue.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                        ?: continue
                    when (item) {
                        is WriteCommand.Data -> {
                            try {
                                item.sink.stream.write(item.buf, 0, item.len)
                                item.sink.writtenBlocks.incrementAndGet()
                                item.sink.writtenBytes.addAndGet(item.len.toLong())
                            } catch (e: Throwable) {
                                item.sink.writeErrors.incrementAndGet()
                                onError("RAW 写入失败：${e.message ?: e.javaClass.simpleName}")
                                Log.e(TAG, "recording writer error, session=${item.sink.id}", e)
                            } finally {
                                writeBufferPool.offer(item.buf)
                            }
                        }
                        is WriteCommand.Drain -> {
                            try {
                                item.sink.stream.flush()
                            } catch (e: Throwable) {
                                item.sink.writeErrors.incrementAndGet()
                                onError("RAW 刷盘失败：${e.message ?: e.javaClass.simpleName}")
                                Log.e(TAG, "recording flush error, session=${item.sink.id}", e)
                            } finally {
                                item.latch.countDown()
                            }
                        }
                    }
                } catch (e: Throwable) {
                    Log.e(TAG, "writer error", e)
                }
            }
            Log.d(TAG, "Writer thread stopped")
        }.also { it.name = "usb-writer"; it.isDaemon = true; it.priority = Thread.NORM_PRIORITY; it.start() }

        readerThread = Thread {
            val requests = Array<android.hardware.usb.UsbRequest?>(NUM_USB_REQUESTS) { null }

            // 初始化并挂队列
            for (i in 0 until NUM_USB_REQUESTS) {
                val req = android.hardware.usb.UsbRequest()
                req.initialize(conn, ep)
                req.clientData = i
                requests[i] = req
                usbBuffers[i].clear()
                val queued = runCatching { req.queue(usbBuffers[i], BUFFER_SIZE) }
                    .getOrDefault(false)
                if (!queued) usbRequeueFailures.incrementAndGet()
            }
            usbRequests = requests

            var totalBytes = 0L
            var packetCount = 0L
            var windowBytes = 0L
            var windowStart = System.currentTimeMillis()
            var lastDataMs = System.currentTimeMillis()
            var deadWindows = 0   // 连续"5s 无数据"窗口数，决定恢复手段升级
            reviveRequested = false

            Log.d(TAG, "Async URB read thread started, $NUM_USB_REQUESTS requests of $BUFFER_SIZE bytes each")

            while (running) {
                // 带超时的 requestWait（API 26+），低版本回退到无超时
                val completed = try {
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                        conn.requestWait(REQUEST_WAIT_TIMEOUT_MS)
                    } else {
                        conn.requestWait()
                    }
                } catch (e: Exception) {
                    usbWaitErrors.incrementAndGet()
                    Log.e(TAG, "requestWait failed", e)
                    null
                }

                if (completed == null) {
                    // 超时：检查是否长时间无数据，或上层主动请求立即复活
                    val reviveNow = reviveRequested
                    if (reviveNow || System.currentTimeMillis() - lastDataMs > 5000) {
                        reviveRequested = false
                        deadWindows++
                        if (reviveNow || deadWindows >= 2) {
                            // Re-run the registered adapter after repeated silent windows.
                            Log.w(TAG, "Stream dead after ${deadWindows - 1} URB relaunches; re-running camera init")
                            val err = runCatching { initialize() }.getOrElse { it.message }
                            Log.w(TAG, "Camera re-init ${if (err == null) "OK" else "failed: $err"}")
                        } else {
                            Log.w(TAG, "No data for >5s; relaunching all URBs to recover")
                        }
                        // 重新挂所有 URB（re-init 后传感器恢复出流，由这些 URB 接住）
                        for (i in 0 until NUM_USB_REQUESTS) {
                            requests[i]?.let {
                                usbBuffers[i].clear()
                                val queued = runCatching { it.queue(usbBuffers[i], BUFFER_SIZE) }
                                    .getOrDefault(false)
                                if (!queued) usbRequeueFailures.incrementAndGet()
                            }
                        }
                        lastDataMs = System.currentTimeMillis()
                    }
                    continue
                }
                if (!running) break

                val idx = completed.clientData as? Int ?: continue
                val buf = usbBuffers[idx]
                val n = buf.position()

                if (n > 0) {
                    lastDataMs = System.currentTimeMillis()
                    deadWindows = 0
                    reviveRequested = false
                    totalBytes += n; windowBytes += n; packetCount++

                    buf.position(0)
                    buf.get(tempArr, 0, n)

                    // The USB pipeline has priority over recording and preview. The completed
                    // direct buffer is safe to reuse as soon as its bytes are copied to tempArr.
                    buf.clear()
                    if (running) {
                        val queued = try { completed.queue(buf, BUFFER_SIZE) } catch (e: Exception) {
                            Log.e(TAG, "URB requeue failed", e)
                            false
                        }
                        if (!queued) usbRequeueFailures.incrementAndGet()
                    }

                    // Preserve RAW before preview decoding. Session snapshot + enqueue is atomic
                    // with stopRecordingAndDrain(), preventing stop/new-session races.
                    var wasRecording = false
                    synchronized(recordLock) {
                        activeRecording?.let { sink ->
                            wasRecording = true
                            sink.observeRawBlock(tempArr, n, android.os.SystemClock.elapsedRealtimeNanos())
                            val writeBuf = writeBufferPool.poll()
                            if (writeBuf != null) {
                                System.arraycopy(tempArr, 0, writeBuf, 0, n)
                                if (writeQueue.offer(WriteCommand.Data(writeBuf, n, sink))) {
                                    sink.enqueuedBlocks.incrementAndGet()
                                    sink.enqueuedBytes.addAndGet(n.toLong())
                                    val depth = writeQueue.size
                                    sink.maxQueueDepth.getAndUpdate { old -> maxOf(old, depth) }
                                } else {
                                    writeBufferPool.offer(writeBuf)
                                    sink.droppedBlocks.incrementAndGet()
                                    sink.droppedBytes.addAndGet(n.toLong())
                                    totalDroppedWrites.incrementAndGet()
                                    reportRecordingLossOnce(sink)
                                }
                            } else {
                                sink.droppedBlocks.incrementAndGet()
                                sink.droppedBytes.addAndGet(n.toLong())
                                totalDroppedWrites.incrementAndGet()
                                reportRecordingLossOnce(sink)
                            }
                        }
                    }

                    // Keep preview decoding off the USB completion thread so URBs are requeued
                    // promptly. The bounded preview queue may drop visual work without affecting RAW.
                    if (!(bypassPreviewDecodeWhileRecording && wasRecording)) {
                        offerPreview(tempArr, n)
                    }

                } else {
                    buf.clear()
                    if (running) {
                        val queued = try { completed.queue(buf, BUFFER_SIZE) } catch (e: Exception) {
                            Log.e(TAG, "empty URB requeue failed", e)
                            false
                        }
                        if (!queued) usbRequeueFailures.incrementAndGet()
                    }
                }

                val now = System.currentTimeMillis()
                if (now - windowStart >= 1000) {
                    val bps = windowBytes * 1000 / (now - windowStart)
                    onStats(bps, totalBytes, packetCount)
                    val dropped = totalDroppedWrites.get()
                    if (dropped > 0) {
                        // Report cumulative host-path loss once per statistics window.
                        Log.e(TAG, "⚠ Dropped writes cumulative: $dropped (pool=$WRITE_POOL_SIZE)")
                    }
                    windowBytes = 0
                    windowStart = now
                }
            }

            // 清理
            for (req in requests) {
                req?.let {
                    runCatching { it.cancel() }
                    runCatching { it.close() }
                }
            }
            usbRequests = null
            val dropped = totalDroppedWrites.get()
            Log.d(TAG, "Read thread stopped. total=$totalBytes bytes, $packetCount packets, droppedWrites=$dropped")
            if (dropped > 0) Log.e(TAG, "❌ 共丢盘 $dropped 次，回放会有 gap")
        }.also { it.name = "usb-reader"; it.isDaemon = true; it.priority = Thread.NORM_PRIORITY + 2; it.start() }
    }

    /** 上层主动请求立即重启相机流水线（读线程在下一个 requestWait 超时点执行，延迟 ≤2s） */
    @Volatile private var reviveRequested = false
    fun requestRevive() { reviveRequested = true }

    fun stop() {
        running = false
        // API 26+ relies on requestWait timeout so the reader thread owns request cancellation.
        // This avoids cross-thread cancellation racing with a blocked native requestWait.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.O) {
            // 低版本 requestWait 无超时参数，不 cancel 会永远卡住，只能保留风险路径
            usbRequests?.forEach { runCatching { it?.cancel() } }
        }
        // Join longer than requestWait timeout before closing the shared connection.
        readerThread?.join(REQUEST_WAIT_TIMEOUT_MS + 500)
        writerThread?.join(1000)
        // 预览线程 poll 超时 200ms，给足一轮就够；它只碰预览缓冲，不影响 RAW
        previewThread?.join(1000)
        readerThread = null
        writerThread = null
        previewThread = null
        runCatching { controlAdapter?.close() }
        controlAdapter = null
        endpoints?.let { connection?.releaseInterface(it.iface) }
        connection?.close()
        connection = null
        endpoints = null
        Log.d(TAG, "UsbReader stopped")
    }

    fun isOpen() = connection != null

    private fun reportRecordingLossOnce(sink: RecordingSink) {
        if (sink.lossReported.compareAndSet(false, true)) {
            onError("RAW 写盘缓冲区已溢出，本段录制将标记为不完整")
        }
    }
}
