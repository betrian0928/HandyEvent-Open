package com.example.handyevent

import android.content.Context
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Session folder layout:
 *   recordings/
 *     20250526_123456/
 *       events.raw   — Prophesee EVT3 with standard ASCII header
 *       imu.bin      — 44-byte fixed records (see ImuCollector)
 *       rgb.mp4      — CameraX recording (optional)
 *       meta.json    — session metadata + sync info
 */
class RecordingManager(private val context: Context) {

    data class RecordingSession(
        val sessionDir: File,
        val rawFile: File,
        val jsonFile: File,
        val mp4File: File,
        val imuFile: File,
        val stream: OutputStream,
        val profile: DeviceProfile,
        val startMs: Long = System.currentTimeMillis(),
        val eventTsAtStart: Int = 0
    )

    private var session: RecordingSession? = null
    val isRecording    get() = session != null
    val currentMp4File: File? get() = session?.mp4File
    val currentImuFile: File? get() = session?.imuFile

    val recordingsDir: File
        get() = File(context.filesDir, "recordings").also { it.mkdirs() }

    /**
     * [profile] 决定写进 EVT3 头的几何与设备名。
     *
     * 原先 1280×720 是写死的：换一台相机，头信息就开始撒谎，而下游按头解析像素
     * 坐标，错位是静默的。几何必须跟着实际设备走。
     */
    fun start(profile: DeviceProfile, eventTsAtStart: Int = 0): OutputStream? {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val sessionDir = File(recordingsDir, ts).also { it.mkdirs() }
        val raw  = File(sessionDir, "events.raw")
        val json = File(sessionDir, "meta.json")
        val mp4  = File(sessionDir, "rgb.mp4")
        val imu  = File(sessionDir, "imu.bin")
        return try {
            val stream = raw.outputStream()
            stream.write(buildRawHeader(profile))
            session = RecordingSession(sessionDir, raw, json, mp4, imu, stream,
                profile = profile, eventTsAtStart = eventTsAtStart)
            stream
        } catch (_: Exception) { null }
    }

    /** Remove a session that failed before the USB recorder was attached. */
    fun cancelStart() {
        val s = session ?: return
        session = null
        runCatching { s.stream.close() }
        s.sessionDir.deleteRecursively()
    }

    /** [roi] 为录制期间生效的片上硬件 ROI（null = 全幅），写入元数据以保证采集可复现。 */
    /**
     * [ercTargetMev]/[ercDropping]/[biasDacs] 是录制期间生效的片上配置。
     *
     * 必须落盘：开着 ERC 抽样丢弃录出来的数据是被抽稀过的，不记下来就和完整数据
     * 无法区分；bias DAC 同理 —— 只记 preset 名字不够，预设映射会随代码变。
     */
    fun stop(tauMs: Float, biasPreset: String, rgbOffsetMs: Long = -1L,
             clockOffsetUs: Long? = null, roi: android.graphics.Rect? = null,
             integrity: RecordingIntegrity? = null,
             ercTargetMev: Int? = null, ercDropping: Boolean? = null,
             biasDacs: Map<String, Int>? = null,
             previewDecodeBypassed: Boolean? = null) {
        val s = session ?: return
        session = null
        try { s.stream.flush(); s.stream.close() } catch (_: Exception) {}
        val duration = System.currentTimeMillis() - s.startMs
        val hasRgb   = s.mp4File.exists() && s.mp4File.length() > 0
        val imuRecs  = if (s.imuFile.exists()) s.imuFile.length() / 44L else 0L
        s.jsonFile.writeText(buildJson(s, duration, tauMs, biasPreset,
            if (hasRgb) s.mp4File.name else null, rgbOffsetMs, imuRecs, clockOffsetUs, roi,
            integrity, ercTargetMev, ercDropping, biasDacs, previewDecodeBypassed))
    }

    /** Returns session directories sorted newest first. 兼容事件录制 + slowmo 两种 session 类型。 */
    fun listRecordings(): List<File> =
        recordingsDir.listFiles { f ->
            f.isDirectory && (File(f, "events.raw").exists() || File(f, "result.mp4").exists())
        }?.sortedByDescending { it.lastModified() } ?: emptyList()

    /** 是否是 B0 子弹时间 session（只有 result.mp4，没有 events.raw）*/
    fun isSlowmoSession(dir: File): Boolean =
        dir.isDirectory && File(dir, "result.mp4").exists() && !File(dir, "events.raw").exists()

    /**
     * Reads meta.json for a session.
     * Accepts: session directory, events.raw path (new format), or legacy *.raw (old format).
     */
    fun readMeta(f: File): Map<String, String>? = try {
        val jsonFile = when {
            f.isDirectory  -> File(f, "meta.json")
            f.name == "events.raw" -> File(f.parentFile, "meta.json")
            else -> File(f.parentFile, f.nameWithoutExtension + ".json")
        }
        CaptureConfig.parseFlatMap(jsonFile.readText())
    } catch (_: Exception) { null }

    fun hasRgb(f: File): Boolean =
        if (f.isDirectory) File(f, "rgb.mp4").let { it.exists() && it.length() > 0 }
        else readMeta(f)?.get("has_rgb") == "true"

    fun deleteRecording(f: File) {
        if (f.isDirectory) f.deleteRecursively()
        else {
            f.delete()
            File(f.parentFile, f.nameWithoutExtension + ".json").delete()
            File(f.parentFile, f.nameWithoutExtension + ".mp4").delete()
        }
    }

    /** Returns the events.raw file inside a session directory. */
    fun eventsFile(sessionDir: File): File = File(sessionDir, "events.raw")

    // ── Prophesee standard RAW header ──────────────────────────────────────
    private fun buildRawHeader(profile: DeviceProfile): ByteArray {
        val date = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val w = profile.width
        val h = profile.height
        return buildString {
            append("% camera_integrator_name ${profile.integrator}\n")
            append("% date $date\n")
            append("% evt 3.0\n")
            append("% format EVT3;height=$h;width=$w\n")
            append("% geometry ${w}x$h\n")
            append("% plugin_name ${profile.displayName}\n")
            append("% end\n")
        }.toByteArray(Charsets.US_ASCII)
    }

    private fun buildJson(
        s: RecordingSession, durationMs: Long, tauMs: Float,
        biasPreset: String, rgbFile: String?, rgbOffsetMs: Long,
        imuRecords: Long, clockOffsetUs: Long? = null,
        roi: android.graphics.Rect? = null,
        integrity: RecordingIntegrity? = null,
        ercTargetMev: Int? = null,
        ercDropping: Boolean? = null,
        biasDacs: Map<String, Int>? = null,
        previewDecodeBypassed: Boolean? = null
    ): String {
        val startStr = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(s.startMs))
        return buildString {
            appendLine("{")
            appendLine("  \"device\": \"${s.profile.displayName}\",")
            appendLine("  \"device_vid_pid\": \"${s.profile.vidPid}\",")
            appendLine("  \"sensor\": \"${s.profile.sensor}\",")
            appendLine("  \"format\": \"EVT3\",")
            appendLine("  \"width\": ${s.profile.width},")
            appendLine("  \"height\": ${s.profile.height},")
            // 未知设备的几何是按 IMX636 假设的，必须落盘 —— 否则下游无从知道
            // RAW 头里那个 1280x720 是实测还是猜的
            if (!s.profile.geometryKnown) appendLine("  \"geometry_assumed\": true,")
            appendLine("  \"bias_preset\": \"$biasPreset\",")
            // 片上硬件 ROI（PRD R1 / AC6）：on_chip=true 表示框外事件在传感器里就没产生，
            // 与软件裁剪不同 —— 复现采集条件时必须区分。
            if (roi != null) {
                appendLine("  \"roi\": {\"x\": ${roi.left}, \"y\": ${roi.top}, " +
                    "\"width\": ${roi.width()}, \"height\": ${roi.height()}, \"on_chip\": true},")
                // 同时写一份扁平键：嵌套对象经 readMeta 那条正则会拍成裸 x/width，
                // 和图像宽高等键撞名。CaptureConfig 只认这组前缀键。
                appendLine("  \"roi_x\": ${roi.left},")
                appendLine("  \"roi_y\": ${roi.top},")
                appendLine("  \"roi_width\": ${roi.width()},")
                appendLine("  \"roi_height\": ${roi.height()},")
            }
            // 片上事件率控制：dropping 开着表示这段数据被 ERC 抽稀过，不记就无法
            // 与完整数据区分。target 记 MEv/s，与 0x600C 的换算见 SensorConfigController。
            if (ercTargetMev != null) appendLine("  \"erc_target_mev_s\": $ercTargetMev,")
            if (ercDropping != null) appendLine("  \"erc_graceful_dropping\": $ercDropping,")
            // 主机侧负载是否被摘掉 —— 分析空洞归因时这是关键实验变量，不记就只能靠猜
            if (previewDecodeBypassed != null)
                appendLine("  \"preview_decode_bypassed\": $previewDecodeBypassed,")
            // 扁平键而非嵌套对象：readMeta 是一条正则的朴素解析器，嵌套对象会被拆得很难看
            biasDacs?.forEach { (name, dac) ->
                appendLine("  \"bias_dac_${name.lowercase(Locale.US)}\": $dac,")
            }
            appendLine("  \"tau_ms\": ${tauMs.toInt()},")
            appendLine("  \"start_time\": \"$startStr\",")
            appendLine("  \"duration_ms\": $durationMs,")
            appendLine("  \"file_size\": ${s.rawFile.length()},")
            if (integrity != null) {
                appendLine("  \"raw_integrity\": \"${integrity.status}\",")
                appendLine("  \"raw_session_id\": ${integrity.sessionId},")
                appendLine("  \"raw_blocks_enqueued\": ${integrity.enqueuedBlocks},")
                appendLine("  \"raw_bytes_enqueued\": ${integrity.enqueuedBytes},")
                appendLine("  \"raw_blocks_written\": ${integrity.writtenBlocks},")
                appendLine("  \"raw_bytes_written\": ${integrity.writtenBytes},")
                appendLine("  \"raw_dropped_blocks\": ${integrity.droppedBlocks},")
                appendLine("  \"raw_dropped_bytes\": ${integrity.droppedBytes},")
                appendLine("  \"raw_write_errors\": ${integrity.writeErrors},")
                appendLine("  \"raw_max_queue_depth\": ${integrity.maxQueueDepth},")
                appendLine("  \"usb_wait_errors\": ${integrity.usbWaitErrors},")
                appendLine("  \"usb_requeue_failures\": ${integrity.usbRequeueFailures},")
                appendLine("  \"evt3_time_high_tokens\": ${integrity.evt3TimeHighTokens},")
                appendLine("  \"evt3_time_high_jumps\": ${integrity.evt3TimeHighJumps},")
                appendLine("  \"evt3_max_time_high_step\": ${integrity.maxTimeHighStep},")
                appendLine("  \"evt3_max_timeline_gap_ms\": ${"%.3f".format(Locale.US, integrity.maxTimelineGapMs)},")
                appendLine("  \"evt3_source_continuous\": ${integrity.isSourceContinuous},")
                // Sensor-side monitoring channel (event-drop / rate-control counters live
                // here). Raw counts only; offline analysis decodes the subtypes.
                appendLine("  \"evt3_monitor_tokens\": ${integrity.evt3MonitorTokens},")
                appendLine("  \"evt3_continuation_tokens\": ${integrity.evt3ContinuationTokens},")
                // 预览通道丢块数：只影响画面、不影响 RAW。非零表示渲染跟不上而被
                // 主动丢弃 —— 这是预期的泄压阀，解码移出 USB 读线程之前，同样的
                // 过载是直接把相机拖停的。
                appendLine("  \"preview_blocks_dropped\": ${integrity.previewBlocksDropped},")
                appendLine("  \"max_usb_block_gap_ms\": ${"%.3f".format(Locale.US, integrity.maxUsbBlockGapMs)},")
                appendLine("  \"odd_length_usb_blocks\": ${integrity.oddLengthUsbBlocks},")
                appendLine("  \"raw_drain_completed\": ${integrity.drainCompleted},")
            }
            appendLine("  \"event_ts_at_start_us\": ${s.eventTsAtStart},")
            appendLine("  \"imu_records\": $imuRecords,")
            if (clockOffsetUs != null) appendLine("  \"clock_offset_us\": $clockOffsetUs,")
            if (rgbFile != null) {
                appendLine("  \"rgb_file\": \"$rgbFile\",")
                appendLine("  \"rgb_offset_ms\": $rgbOffsetMs,")
            }
            appendLine("  \"has_rgb\": ${rgbFile != null}")
            append("}")
        }
    }
}
