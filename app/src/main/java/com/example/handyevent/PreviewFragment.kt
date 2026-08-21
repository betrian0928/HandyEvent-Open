package com.example.handyevent

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.launch

class PreviewFragment : Fragment() {

    private lateinit var tvConnStatus: TextView
    private lateinit var viewConnDot: View
    private lateinit var tvStreamRate: TextView
    private lateinit var tvEventRate: TextView
    private lateinit var tvCaptured: TextView
    private lateinit var tvStats: TextView
    private lateinit var tvRgbStatus: TextView
    private lateinit var tvAiStatus: TextView
    private lateinit var tvRecordLabel: TextView
    private lateinit var tvRecordingOverlay: TextView
    private lateinit var tvImuOverlay: TextView
    private lateinit var tvVibrationOverlay: TextView
    private lateinit var btnRecord: Button
    private lateinit var btnPause: ImageButton
    private lateinit var tvTimer: TextView
    private lateinit var previewViewRgb: PreviewView
    private lateinit var btnRgbToggle: ImageButton
    private lateinit var btnDetectToggle: ImageButton
    private lateinit var detectionOverlay: DetectionOverlay
    private lateinit var algorithmCoordinator: AlgorithmCoordinator
    private var rgbEnabled = false
    private var detectEnabled = false
    @Volatile private var lastVibrationResult: VibrationFrequencyResult? = null
    private var lastReportedAlgorithmErrorGeneration = -1L
    private var cameraProvider: ProcessCameraProvider? = null
    private var videoCapture: VideoCapture<Recorder>? = null
    private var activeRgbRecording: Recording? = null
    private var rgbRecordStartMs = 0L

    private var roiDragView: RoiDragView? = null

    private val handler = Handler(Looper.getMainLooper())
    private var recordingStartMs = 0L
    private var timedDurationMs = 0L       // 0 = unlimited
    private var stopRecordingRunnable: Runnable? = null
    /** 本段录制是否已就源端断流报过警 —— 只报一次，不刷屏。 */
    private var sourceGapReported = false

    private val timerRunnable = object : Runnable {
        override fun run() {
            if (!mainActivity.isRecording) return
            val elapsed = (System.currentTimeMillis() - recordingStartMs) / 1000f
            val txt = if (timedDurationMs > 0) {
                val remaining = ((timedDurationMs - (System.currentTimeMillis() - recordingStartMs)) / 1000f)
                    .coerceAtLeast(0f)
                "● %05.2fs / %.0fs".format(elapsed, timedDurationMs / 1000f)
            } else {
                "● %05.2fs".format(elapsed)
            }
            // 源端断流当场告警。事后在图库里看到"RAW 源端丢事件"时，那条动作早就
            // 做完了、现场也散了；只有录制中看得见，用户才有机会立刻重来。
            //
            // 注意别靠改配色来报警 —— 这个 overlay 常态就是红的（录制指示），
            // 变红传达不了信息，文字才是唯一可靠的载体。
            val gaps = mainActivity.liveSourceGaps
            tvRecordingOverlay.text = if (gaps > 0) {
                "$txt  ⚠ 断流 %d 处 · 最长 %.0fms".format(gaps, mainActivity.liveMaxTimelineGapMs)
            } else txt
            // 首次出现时额外走一次错误通道，避免用户正盯着画面没看 HUD
            if (gaps > 0 && !sourceGapReported) {
                sourceGapReported = true
                ErrorReporter.warn("Recording",
                    "相机源端开始丢事件，本段录制将不完整 —— 建议停止重录")
            }
            tvTimer.text = "%.0fs".format(elapsed)
            handler.postDelayed(this, 100)
        }
    }

    private val mainActivity get() = requireActivity() as MainActivity

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View =
        inflater.inflate(R.layout.fragment_preview, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        tvConnStatus       = view.findViewById(R.id.tvConnStatus)
        viewConnDot        = view.findViewById(R.id.viewConnDot)
        tvStreamRate       = view.findViewById(R.id.tvStreamRate)
        tvEventRate        = view.findViewById(R.id.tvEventRate)
        tvCaptured         = view.findViewById(R.id.tvCaptured)
        tvStats            = view.findViewById(R.id.tvStats)
        tvRgbStatus        = view.findViewById(R.id.tvRgbStatus)
        tvAiStatus         = view.findViewById(R.id.tvAiStatus)
        tvRecordLabel      = view.findViewById(R.id.tvRecordLabel)
        tvRecordingOverlay = view.findViewById(R.id.tvRecordingOverlay)
        tvImuOverlay       = view.findViewById(R.id.tvImuOverlay)
        tvVibrationOverlay = view.findViewById(R.id.tvVibrationOverlay)

        // 订阅中央错误流，自动 Snackbar 提示
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                ErrorReporter.errors.collect { err ->
                    val color = when (err.severity) {
                        ErrorReporter.AppError.Severity.ERROR,
                        ErrorReporter.AppError.Severity.FATAL -> 0xFFFF5252.toInt()
                        ErrorReporter.AppError.Severity.WARN  -> 0xFFFFC107.toInt()
                        else -> 0xFF00D4FF.toInt()
                    }
                    com.google.android.material.snackbar.Snackbar.make(
                        view, err.userMessage,
                        com.google.android.material.snackbar.Snackbar.LENGTH_LONG
                    ).setBackgroundTint(color).show()
                }
            }
        }
        btnRecord          = view.findViewById(R.id.btnRecord)
        btnPause           = view.findViewById(R.id.btnPause)
        tvTimer            = view.findViewById(R.id.tvTimer)

        mainActivity.attachRenderer(view.findViewById<SurfaceView>(R.id.surfaceView))
        algorithmCoordinator = mainActivity.algorithms
        detectEnabled = algorithmCoordinator.status.value.phase != AlgorithmPhase.OFF

        mainActivity.onConnStatus = { msg -> updateConnectionStatus(msg) }
        mainActivity.onStats      = { bps, total, packets, evPerSec ->
            tvStreamRate.text = formatRate(bps)
            tvCaptured.text = formatBytes(total)

            // 事件率 vs ERC 目标 —— 超标就是 84ms 停流的前兆，必须能当场看见。
            // MB/s 和 ERC 阈值不是同一个量纲，光看 MB/s 判断不出还剩多少余量。
            val mev = evPerSec / 1_000_000.0
            val target = mainActivity.currentErcTargetMev
            val noCap = target >= SensorConfigController.ERC_TARGET_UNLIMITED_MEV
            // 无上限时不显示分母 —— "61.3/20971" 只是噪音，看的是绝对速率
            tvEventRate.text =
                if (noCap) "%.1f MEv/s".format(java.util.Locale.US, mev)
                else "%.1f/%d MEv/s".format(java.util.Locale.US, mev, target)
            tvEventRate.setTextColor(requireContext().getColor(when {
                noCap               -> R.color.text_tertiary
                mev >= target       -> R.color.status_error
                mev >= target * 0.8 -> R.color.status_ready
                else                -> R.color.text_tertiary
            }))
            tvStats.text = if (detectEnabled) {
                val status = algorithmCoordinator.status.value
                val metrics = algorithmCoordinator.metricsSnapshot()
                val engine = metrics.engine
                when (status.phase) {
                    AlgorithmPhase.LOADING -> "VIB STARTING\n等待事件时间窗"
                    AlgorithmPhase.ERROR -> "VIB ERROR\n${status.message.orEmpty().take(22)}"
                    AlgorithmPhase.RUNNING -> {
                        val droppedCount =
                            metrics.replacedBatches + metrics.admissionSkippedBatches
                        val dropped = if (droppedCount > 0) " · D$droppedCount" else ""
                        val reading = lastVibrationResult?.frequencyHz?.let {
                            "%.1fHz".format(java.util.Locale.US, it)
                        } ?: "SEARCHING"
                        engine.lastError?.let { "VIB ERROR\n${it.take(22)}" }
                            ?: ("VIB $reading · ${engine.lastInferenceMs}ms\n" +
                                "scan ${engine.inferenceCompletions}/${engine.inferenceStarts} · " +
                                "win ${engine.lastWindowAgeUs / 1000}ms$dropped")
                    }
                    AlgorithmPhase.OFF -> "VIB OFF"
                }
            } else {
                if (mainActivity.isConnected) {
                    val perf = mainActivity.renderer?.performanceSnapshot
                    if (perf != null) {
                        val backend = if (perf.backend.startsWith("OpenGL")) "GPU" else "CPU"
                        val overflow = if (perf.queueOverflows > 0) " · O${perf.queueOverflows}" else ""
                        val work = if (backend == "GPU") {
                            "F${perf.maxFrameGapMs.toInt()} U${perf.maxBatchGapMs.toInt()} Q${perf.queueDepth}"
                        } else {
                            val reason = perf.backend.substringAfter("Canvas:", "").trim()
                            if (reason.isNotEmpty()) "ERR ${reason.take(28)}" else "Q ${perf.queueDepth}"
                        }
                        val previewRate = if (perf.previewDivisor > 1)
                            "P1/${perf.previewDivisor}" else "P1/1"
                        "$backend ${perf.fps.toInt()} FPS · RAW FULL\n$previewRate · $work$overflow"
                    } else {
                        "EVENT LIVE\n${packets} packets"
                    }
                } else "EVENT IDLE"
            }
            tvStats.contentDescription = "事件预览状态：${tvStats.text}"
        }
        updateConnectionStatus(mainActivity.lastConnStatus)

        // Record button: tap = start/stop, long press = duration picker
        btnRecord.setOnClickListener { toggleRecording() }
        btnRecord.setOnLongClickListener { showDurationPicker(); true }

        // Pause button (shown while recording)
        btnPause.setOnClickListener { stopRecording() }

        // Gallery + Settings buttons (top-right)
        view.findViewById<ImageButton>(R.id.btnOpenGallery).setOnClickListener {
            mainActivity.showGallery()
        }
        view.findViewById<ImageButton>(R.id.btnOpenSettings).setOnClickListener {
            mainActivity.showSettings()
        }

        // 手动旋转事件画面（每次 +90°，持久化到 DataStore）
        view.findViewById<ImageButton>(R.id.btnRotateEvent).setOnClickListener {
            mainActivity.renderer?.let {
                val newRot = (it.manualRotation + 90) % 360
                it.manualRotation = newRot
                detectionOverlay.setRotationDegrees(newRot)
                mainActivity.settings.setEventRotation(newRot)
                android.widget.Toast.makeText(requireContext(),
                    "事件旋转: $newRot°", android.widget.Toast.LENGTH_SHORT).show()
            }
        }

        // RGB toggle
        previewViewRgb = view.findViewById<PreviewView>(R.id.previewViewRgb).also {
            // COMPATIBLE = TextureView，遵守正常 View z-order，不会遮挡顶部按钮
            it.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
        btnRgbToggle   = view.findViewById(R.id.btnRgbToggle)
        btnRgbToggle.setOnClickListener { toggleRgb() }
        updateRgbDot()

        // Detection toggle
        detectionOverlay = view.findViewById(R.id.detectionOverlay)
        detectionOverlay.setRotationDegrees(mainActivity.renderer?.manualRotation ?: 0)
        btnDetectToggle  = view.findViewById(R.id.btnDetectToggle)
        btnDetectToggle.setOnClickListener { toggleDetection() }
        observeAlgorithmState()
        updateDetectDot(algorithmCoordinator.status.value)

        // Alignment box (no button yet — activate via code when needed)
        roiDragView = view.findViewById(R.id.roiDragView)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        cameraProvider?.unbindAll()
        mainActivity.onConnStatus = null
        mainActivity.onStats      = null
        handler.removeCallbacksAndMessages(null)
    }

    private fun toggleRecording() {
        if (mainActivity.isRecording) {
            stopRecording()
        } else {
            startRecording(timedDurationMs)
        }
    }

    fun startRecording(durationMs: Long) {
        timedDurationMs = durationMs
        val ok = mainActivity.startRecording()
        if (!ok) { appendLog("[Record] Failed to start"); return }

        recordingStartMs = System.currentTimeMillis()
        tvRecordingOverlay.visibility = View.VISIBLE
        sourceGapReported = false
        btnRecord.setBackgroundResource(R.drawable.bg_record_active)
        btnRecord.contentDescription = "停止并保存录制"
        btnPause.visibility = View.VISIBLE
        tvRecordLabel.text = "停止"
        tvRecordLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.status_error))
        tvTimer.text = "00s"
        handler.post(timerRunnable)

        // Show IMU overlay if sensor is available
        if (mainActivity.imuCollector.isAvailable) {
            tvImuOverlay.visibility = View.VISIBLE
            mainActivity.imuCollector.onStats = { ax, ay, az, gx, gy, gz, count ->
                tvImuOverlay.text = "ax%+.2f ay%+.2f az%+.2f\ngx%+.2f gy%+.2f gz%+.2f\nIMU %d".format(
                    ax, ay, az, gx, gy, gz, count
                )
            }
        }

        // Start RGB recording if camera is active
        if (rgbEnabled) startRgbRecording()

        if (durationMs > 0) {
            stopRecordingRunnable = Runnable { stopRecording() }.also {
                handler.postDelayed(it, durationMs)
            }
        }
    }

    private fun stopRecording() {
        stopRecordingRunnable?.let { handler.removeCallbacks(it) }
        stopRecordingRunnable = null
        handler.removeCallbacks(timerRunnable)

        // Stop event stream immediately
        mainActivity.stopEventRecording()

        if (activeRgbRecording != null) {
            // CameraX will call finalizeRecording() in Finalize callback
            activeRgbRecording?.stop()
            activeRgbRecording = null
        } else {
            mainActivity.finalizeRecording(-1L)
        }

        tvRecordingOverlay.visibility = View.GONE
        tvImuOverlay.visibility = View.GONE
        btnRecord.setBackgroundResource(R.drawable.bg_record_idle)
        btnRecord.contentDescription = "开始录制；长按选择录制时长"
        btnPause.visibility = View.GONE
        tvRecordLabel.text = "录制"
        tvRecordLabel.setTextColor(ContextCompat.getColor(requireContext(), R.color.text_secondary))
        tvTimer.text = "READY"
    }

    private fun startRgbRecording() {
        val vCap = videoCapture
        if (vCap == null) { appendLog("[RGB] ✗ videoCapture=null"); return }

        val mp4File = mainActivity.recordingManager.currentMp4File
        if (mp4File == null) { appendLog("[RGB] ✗ mp4File=null"); return }

        appendLog("[RGB] 开始写入 → ${mp4File.name}")
        rgbRecordStartMs = System.currentTimeMillis()

        try {
            val outputOptions = FileOutputOptions.Builder(mp4File).build()
            activeRgbRecording = vCap.output
                .prepareRecording(requireContext(), outputOptions)
                .start(ContextCompat.getMainExecutor(requireContext())) { event ->
                    when (event) {
                        is VideoRecordEvent.Start    -> appendLog("[RGB] ✓ 录制开始")
                        is VideoRecordEvent.Finalize -> {
                            if (event.hasError()) {
                                appendLog("[RGB] ✗ 错误 code=${event.error}: ${event.cause?.message}")
                            } else {
                                appendLog("[RGB] ✓ 已保存 ${mp4File.length() / 1024}KB")
                            }
                            mainActivity.finalizeRecording(rgbRecordStartMs - recordingStartMs)
                        }
                        else -> {}
                    }
                }
        } catch (e: Exception) {
            appendLog("[RGB] ✗ 异常: ${e.message}")
            mainActivity.finalizeRecording(-1L)   // still save event metadata
        }
    }

    private fun showDurationPicker() {
        val options = arrayOf("1 秒", "5 秒", "10 秒", "30 秒", "1 分钟", "不限时")
        val durMs   = longArrayOf(1_000, 5_000, 10_000, 30_000, 60_000, 0)
        AlertDialog.Builder(requireContext())
            .setTitle("录制时长")
            .setItems(options) { _, which ->
                timedDurationMs = durMs[which]
                startRecording(timedDurationMs)
            }
            .show()
    }

    private fun appendLog(msg: String) {
        android.util.Log.d("PreviewFragment", msg)
    }

    // ── RGB Camera ────────────────────────────────────────────────────────
    private fun toggleRgb() {
        if (!rgbEnabled) {
            if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 100)
                return
            }
            startRgbCamera()
        } else {
            stopRgbCamera()
        }
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<String>, results: IntArray) {
        if (req == 100 && results.firstOrNull() == PackageManager.PERMISSION_GRANTED)
            startRgbCamera()
    }

    private fun updateRgbDot() {
        val color = if (rgbEnabled) R.color.status_live else R.color.text_secondary
        btnRgbToggle.setColorFilter(
            ContextCompat.getColor(requireContext(), color),
            android.graphics.PorterDuff.Mode.SRC_IN
        )
        btnRgbToggle.isSelected = rgbEnabled
        btnRgbToggle.contentDescription = if (rgbEnabled) "关闭 RGB 相机" else "开启 RGB 相机"
        tvRgbStatus.text = if (rgbEnabled) "RGB ON" else "RGB OFF"
        tvRgbStatus.setTextColor(ContextCompat.getColor(
            requireContext(), if (rgbEnabled) R.color.status_live else R.color.text_tertiary
        ))
    }

    // ── Event vibration-frequency detection ───────────────────────────────
    private fun toggleDetection() {
        if (algorithmCoordinator.status.value.phase == AlgorithmPhase.OFF) {
            algorithmCoordinator.enable()
        } else {
            algorithmCoordinator.disable()
        }
    }

    private fun observeAlgorithmState() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    algorithmCoordinator.status.collect { status ->
                        detectEnabled = status.phase != AlgorithmPhase.OFF
                        updateDetectDot(status)
                        if (status.phase == AlgorithmPhase.ERROR &&
                            status.generation != lastReportedAlgorithmErrorGeneration
                        ) {
                            lastReportedAlgorithmErrorGeneration = status.generation
                            ErrorReporter.report(
                                "Algorithm",
                                "振动频率检测启动失败：${status.message ?: "未知错误"}"
                            )
                        }
                    }
                }
                launch {
                    algorithmCoordinator.latestFrame.collect { frame ->
                        lastVibrationResult = frame?.vibration
                        detectionOverlay.updateFrame(frame)
                        updateVibrationOverlay(algorithmCoordinator.status.value)
                    }
                }
            }
        }
    }

    private fun updateDetectDot(status: AlgorithmStatus) {
        val color = when (status.phase) {
            AlgorithmPhase.RUNNING -> R.color.status_live
            AlgorithmPhase.LOADING -> R.color.status_ready
            AlgorithmPhase.ERROR -> R.color.status_error
            AlgorithmPhase.OFF -> R.color.text_secondary
        }
        btnDetectToggle.setColorFilter(
            ContextCompat.getColor(requireContext(), color),
            android.graphics.PorterDuff.Mode.SRC_IN
        )
        btnDetectToggle.isSelected = status.phase != AlgorithmPhase.OFF
        btnDetectToggle.contentDescription = when (status.phase) {
            AlgorithmPhase.OFF -> "开启振动频率检测"
            AlgorithmPhase.LOADING -> "取消振动频率检测启动"
            AlgorithmPhase.RUNNING -> "关闭振动频率检测"
            AlgorithmPhase.ERROR -> "关闭错误提示后可重试振动检测"
        }
        tvAiStatus.text = when (status.phase) {
            AlgorithmPhase.OFF -> "VIB OFF"
            AlgorithmPhase.LOADING -> "VIB LOAD"
            AlgorithmPhase.RUNNING -> "VIB ON"
            AlgorithmPhase.ERROR -> "VIB ERR"
        }
        tvAiStatus.setTextColor(ContextCompat.getColor(requireContext(), when (status.phase) {
            AlgorithmPhase.RUNNING -> R.color.status_live
            AlgorithmPhase.LOADING -> R.color.status_ready
            AlgorithmPhase.ERROR -> R.color.status_error
            AlgorithmPhase.OFF -> R.color.text_tertiary
        }))
        detectionOverlay.visibility =
            if (status.phase == AlgorithmPhase.RUNNING) View.VISIBLE else View.GONE
        updateVibrationOverlay(status)
        if (status.phase == AlgorithmPhase.OFF) {
            lastVibrationResult = null
            detectionOverlay.updateFrame(null)
        }
    }

    private fun updateVibrationOverlay(status: AlgorithmStatus) {
        tvVibrationOverlay.visibility =
            if (status.phase == AlgorithmPhase.OFF) View.GONE else View.VISIBLE
        tvVibrationOverlay.setTextColor(ContextCompat.getColor(requireContext(), when (status.phase) {
            AlgorithmPhase.ERROR -> R.color.status_error
            AlgorithmPhase.LOADING -> R.color.status_ready
            AlgorithmPhase.RUNNING -> R.color.status_live
            AlgorithmPhase.OFF -> R.color.text_tertiary
        }))
        tvVibrationOverlay.text = when (status.phase) {
            AlgorithmPhase.OFF -> ""
            AlgorithmPhase.LOADING -> "VIBRATION\n积累事件中…"
            AlgorithmPhase.ERROR -> "VIBRATION ERROR\n${status.message.orEmpty().take(26)}"
            AlgorithmPhase.RUNNING -> {
                val result = lastVibrationResult
                val frequency = result?.frequencyHz
                if (result == null || frequency == null) {
                    val rate = result?.eventsPerSecond?.div(1_000f) ?: 0f
                    "VIBRATION\n寻找稳定周期\nROI %.1f kEv/s".format(
                        java.util.Locale.US, rate
                    )
                } else {
                    val confidence = (result.confidence * 100f).toInt()
                    "%.1f Hz\n≈ %.0f RPM*\n*1周期/转 · 可信%d%%".format(
                        java.util.Locale.US,
                        frequency,
                        result.rpmAssumingOnePulse ?: 0f,
                        confidence
                    )
                }
            }
        }
        tvVibrationOverlay.contentDescription = when (status.phase) {
            AlgorithmPhase.RUNNING -> {
                val result = lastVibrationResult
                result?.frequencyHz?.let {
                    "振动主频 %.1f 赫兹；按每转一次周期估算，约 %.0f 转每分钟；可信度百分之 %d".format(
                        java.util.Locale.US,
                        it,
                        result.rpmAssumingOnePulse ?: 0f,
                        (result.confidence * 100f).toInt()
                    )
                } ?: "正在寻找稳定振动周期"
            }
            AlgorithmPhase.LOADING -> "振动频率检测正在启动"
            AlgorithmPhase.ERROR -> "振动频率检测错误"
            AlgorithmPhase.OFF -> "振动频率检测已关闭"
        }
    }

    private fun startRgbCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            cameraProvider = future.get()
            val preview = Preview.Builder().build()
                .also { it.setSurfaceProvider(previewViewRgb.surfaceProvider) }
            val recorder = Recorder.Builder()
                .setQualitySelector(QualitySelector.fromOrderedList(
                    listOf(Quality.HD, Quality.SD, Quality.LOWEST)
                ))
                .build()
            videoCapture = VideoCapture.withOutput(recorder)
            try {
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    videoCapture!!
                )
                view?.findViewById<android.widget.FrameLayout>(R.id.rgbContainer)?.visibility = View.VISIBLE
                rgbEnabled = true
                updateRgbDot()
            } catch (e: Exception) {
                appendLog("[RGB] 启动失败: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    private fun stopRgbCamera() {
        cameraProvider?.unbindAll()
        view?.findViewById<android.widget.FrameLayout>(R.id.rgbContainer)?.visibility = View.GONE
        rgbEnabled = false
        updateRgbDot()
    }

    private fun updateConnectionStatus(message: String) {
        val lower = message.lowercase()
        val (dot, color) = when {
            mainActivity.isConnected ->
                R.drawable.bg_status_dot_live to R.color.status_live
            lower.contains("ready") || lower.contains("found") ->
                R.drawable.bg_status_dot_ready to R.color.status_ready
            lower.contains("fail") || lower.contains("error") ||
                lower.contains("denied") || lower.contains("not supported") ->
                R.drawable.bg_status_dot_error to R.color.status_error
            else ->
                R.drawable.bg_status_dot_offline to R.color.status_offline
        }
        viewConnDot.setBackgroundResource(dot)
        tvConnStatus.setTextColor(ContextCompat.getColor(requireContext(), color))
        tvConnStatus.text = message
        tvConnStatus.contentDescription = "事件相机状态：$message"
    }

    private fun formatRate(bytesPerSecond: Long): String =
        if (bytesPerSecond >= 1_000_000L) "%.1f MB/s".format(bytesPerSecond / 1_000_000.0)
        else "%.0f KB/s".format(bytesPerSecond / 1_000.0)

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_073_741_824L -> "%.2f GB".format(bytes / 1_073_741_824.0)
        bytes >= 1_048_576L     -> "%.1f MB".format(bytes / 1_048_576.0)
        else                    -> "%.0f KB".format(bytes / 1024.0)
    }
}
