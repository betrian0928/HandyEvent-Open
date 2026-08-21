package com.example.handyevent

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * 相机标定 fragment。
 * 所有 OpenCV 调用都被 try-catch 包裹，加载失败时显示错误而不闪退。
 */
class CalibrationFragment : Fragment() {

    companion object { private const val TAG = "Calibration" }

    private val mainActivity get() = requireActivity() as MainActivity

    private lateinit var ivEventDebug: ImageView
    private var debugBitmap: Bitmap? = null
    private lateinit var overlayEvent: CornerOverlayView
    private lateinit var ivRgbFrozen: ImageView

    // 手动 4 点模式
    private var manualMode = false
    private val manualEventPts = mutableListOf<FloatArray>()
    private val manualRgbPts = mutableListOf<FloatArray>()
    private lateinit var previewRgb: PreviewView
    private lateinit var overlayRgb: CornerOverlayView
    private lateinit var tvCount: TextView
    private lateinit var tvStatus: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var btnAuto: MaterialButton
    private lateinit var btnManual: MaterialButton
    private lateinit var btnCalibrate: MaterialButton
    private lateinit var btnReset: MaterialButton

    private var calibrator: CalibrationManager? = null
    private var openCvReady = false
    private val handler = Handler(Looper.getMainLooper())
    private val cvExecutor = Executors.newSingleThreadExecutor()
    private val capturing = AtomicBoolean(false)
    private var autoMode = false
    private var autoCooldownUntil = 0L

    @Volatile private var latestRgbGrayBytes: ByteArray? = null
    @Volatile private var rgbW = 0
    @Volatile private var rgbH = 0
    private var lastShownVersion = -1L
    private var lastEventCornerMs = 0L
    private var lastRgbCornerMs = 0L

    private var cameraProvider: ProcessCameraProvider? = null

    private val uiTicker = object : Runnable {
        override fun run() {
            if (openCvReady && calibrator != null) updateEventPreview()
            handler.postDelayed(this, 200)  // 5 FPS UI 刷新
        }
    }

    override fun onCreateView(inflater: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        inflater.inflate(R.layout.fragment_calibration, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        // 0. 强制横屏（标定页只在横屏使用）
        activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE

        // 1. 先绑定 UI（不碰 OpenCV）
        try {
            view.findViewById<MaterialToolbar>(R.id.toolbarCalibration)
                .setNavigationOnClickListener { mainActivity.closeOverlay() }

            ivEventDebug = view.findViewById(R.id.ivEventDebug)
            overlayEvent = view.findViewById(R.id.overlayEvent)
            ivRgbFrozen  = view.findViewById(R.id.ivRgbFrozen)
            previewRgb   = view.findViewById(R.id.previewRgb)
            overlayRgb   = view.findViewById(R.id.overlayRgb)
            tvCount      = view.findViewById(R.id.tvCapturedCount)
            tvStatus     = view.findViewById(R.id.tvStatusMessage)
            progress     = view.findViewById(R.id.progressCapture)
            btnAuto      = view.findViewById(R.id.btnAutoCapture)
            btnManual    = view.findViewById(R.id.btnManualCapture)
            btnCalibrate = view.findViewById(R.id.btnCalibrate)
            btnReset     = view.findViewById(R.id.btnReset)
        } catch (e: Throwable) {
            Log.e(TAG, "UI 绑定失败", e)
            showFatalError("UI 初始化失败: ${e.message}")
            return
        }

        // 2. 尝试加载 OpenCV
        openCvReady = tryLoadOpenCV()
        if (!openCvReady) {
            tvStatus.text = "OpenCV 不可用，标定功能禁用"
            btnAuto.isEnabled = false
            btnManual.isEnabled = false
            btnCalibrate.isEnabled = false
            btnReset.isEnabled = false
            return
        }

        // 3. 创建 calibrator（涉及 OpenCV 原生调用）
        try {
            calibrator = CalibrationManager(requireContext())
        } catch (e: Throwable) {
            Log.e(TAG, "CalibrationManager 创建失败", e)
            showFatalError("OpenCV 原生库加载失败: ${e.message}")
            return
        }

        // 4. 检查相机连接
        if (!mainActivity.isConnected) {
            AlertDialog.Builder(requireContext())
                .setTitle("事件相机未连接")
                .setMessage("请先在设置里连接事件相机后再标定")
                .setPositiveButton("OK") { _, _ -> mainActivity.closeOverlay() }
                .show()
            return
        }

        // 5. 预分配 reused bitmap（一次性，避免 GC）
        debugBitmap = Bitmap.createBitmap(640, 360, Bitmap.Config.ARGB_8888)

        // 6. 接管事件流，喂给 calibrator
        mainActivity.calibrationListener = { xyp, ts, count ->
            try { calibrator?.feedEvents(xyp, ts, count) }
            catch (e: Throwable) { Log.e(TAG, "feedEvents 异常", e) }
        }
        handler.post(uiTicker)

        // 6. 注册到 RgbCameraRepository 接收帧
        RgbCameraRepository.get().addFrameListener(rgbFrameListener)

        // 7. 启动 RGB
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 200)
        } else {
            startRgbCamera()
        }

        btnAuto.setOnClickListener      { toggleAutoMode() }
        btnManual.setOnClickListener    { tryCapture() }
        btnCalibrate.setOnClickListener { runCalibration() }
        btnReset.setOnClickListener {
            calibrator?.reset()
            updateCountUi()
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnManualMode)
            .setOnClickListener { enterManualMode() }
        updateCountUi()
    }

    private fun tryLoadOpenCV(): Boolean {
        return try {
            val cls = Class.forName("org.opencv.android.OpenCVLoader")
            val method = cls.getMethod("initLocal")
            val ok = method.invoke(null) as? Boolean ?: false
            Log.i(TAG, "OpenCV initLocal returned $ok")
            ok
        } catch (e: ClassNotFoundException) {
            Log.e(TAG, "OpenCV class 找不到，依赖未正确添加")
            false
        } catch (e: NoSuchMethodError) {
            Log.e(TAG, "OpenCV initLocal 方法不存在（版本太低？）", e)
            false
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "OpenCV 原生库加载失败", e)
            false
        } catch (e: Throwable) {
            Log.e(TAG, "OpenCV 加载异常", e)
            false
        }
    }

    private fun showFatalError(msg: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("标定无法启动")
            .setMessage(msg)
            .setPositiveButton("返回") { _, _ -> mainActivity.closeOverlay() }
            .show()
    }

    override fun onRequestPermissionsResult(req: Int, p: Array<String>, r: IntArray) {
        if (req == 200 && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCamera()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mainActivity.calibrationListener = null
        RgbCameraRepository.get().removeFrameListener(rgbFrameListener)
        debugBitmap?.recycle()
        debugBitmap = null
        runCatching { cameraProvider?.unbindAll() }
        handler.removeCallbacks(uiTicker)
        handler.removeCallbacksAndMessages(null)
        // 先关 executor 等待飞行中的任务返回，再 release calibrator —— 否则 Mat 被释放时
        // OpenCV native 调用还在跑会 SIGSEGV
        runCatching {
            cvExecutor.shutdown()
            if (!cvExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                cvExecutor.shutdownNow()
            }
        }
        runCatching { calibrator?.shutdown() }
        calibrator = null
        // 恢复原方向
        activity?.requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    // ── RGB ────────────────────────────────────────────────────────────────

    private fun startRgbCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewRgb.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build().also {
                        // 用 Repository 的统一 Analyzer：提取 Y 通道 + 广播给所有 listener
                        it.setAnalyzer(cvExecutor, RgbCameraRepository.get().analyzer)
                    }
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview, analysis
                )
                // 加载 Camera2 内参，供标定/VFI 使用
                RgbCameraRepository.get().loadIntrinsics(requireContext())
            } catch (e: Throwable) {
                Log.e(TAG, "RGB 相机启动失败", e)
                tvStatus.text = "RGB 相机启动失败"
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    // 这个 fragment 自己消费 Repository 的帧，做角点检测
    private val rgbFrameListener = RgbCameraRepository.FrameListener { frame ->
        latestRgbGrayBytes = frame.yBytes
        rgbW = frame.width
        rgbH = frame.height

        // 节流：500ms 一次角点检测
        val now = System.currentTimeMillis()
        if (now - lastRgbCornerMs >= 500) {
            lastRgbCornerMs = now
            val arr = calibrator?.detectCornersInGrayBytes(frame.yBytes, frame.width, frame.height)
            handler.post {
                overlayRgb.setCorners(arr, frame.width, frame.height, CalibrationManager.PATTERN_COLS)
                maybeAutoCapture(arr != null)
            }
        }
    }

    // ── Event ──────────────────────────────────────────────────────────────

    /** uiTicker 触发：刷新灰度预览（OpenCV 视角）+ 跑角点检测 */
    private fun updateEventPreview() {
        val cal = calibrator ?: return
        val ver = cal.snapshotVersion
        if (ver == lastShownVersion) return
        lastShownVersion = ver

        // 1. 更新灰度预览（用户能直接看到 OpenCV 看到什么）
        debugBitmap?.let { bmp ->
            if (cal.fillDebugBitmap(bmp)) {
                ivEventDebug.setImageBitmap(bmp)
            }
        }

        // 2. 角点检测节流（手动模式下不跑）
        if (manualMode) return
        val now = System.currentTimeMillis()
        if (now - lastEventCornerMs < 500) return
        lastEventCornerMs = now

        cvExecutor.execute {
            try {
                val arr = cal.detectCornersInEvent()
                handler.post {
                    overlayEvent.setCorners(arr,
                        CalibrationManager.EVENT_W, CalibrationManager.EVENT_H,
                        CalibrationManager.PATTERN_COLS)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "事件角点检测异常", e)
            }
        }
    }

    // ── Capture ────────────────────────────────────────────────────────────

    private fun toggleAutoMode() {
        autoMode = !autoMode
        btnAuto.text = if (autoMode) "自动采集 ◉" else "自动采集"
        tvStatus.text = if (autoMode) "保持移动相机，检测到棋盘自动采集" else "等待手动采集"
    }

    private fun maybeAutoCapture(rgbHasCorners: Boolean) {
        if (!autoMode || !rgbHasCorners) return
        if (System.currentTimeMillis() < autoCooldownUntil) return
        tryCapture()
    }

    private fun tryCapture() {
        if (capturing.get()) return
        val rgbBytes = latestRgbGrayBytes ?: run {
            tvStatus.text = "等待 RGB 帧"; return
        }
        val cal = calibrator ?: return
        capturing.set(true)
        cvExecutor.execute {
            val ok = try {
                cal.tryCapturePair(rgbBytes, rgbW, rgbH)
            } catch (e: Throwable) {
                Log.e(TAG, "capture 异常", e); false
            }
            handler.post {
                capturing.set(false)
                if (ok) {
                    autoCooldownUntil = System.currentTimeMillis() + 800
                    tvStatus.text = "✓ 采集成功"
                    updateCountUi()
                } else {
                    tvStatus.text = "✗ 角点检测失败或姿态重复"
                }
            }
        }
    }

    private fun updateCountUi() {
        val n = calibrator?.capturedCount() ?: 0
        tvCount.text = "已采集 $n / ${CalibrationManager.TARGET_PAIRS}"
        progress.progress = min(n, CalibrationManager.TARGET_PAIRS)
        btnCalibrate.isEnabled = n >= CalibrationManager.MIN_PAIRS
    }

    // ── Solve ──────────────────────────────────────────────────────────────

    private fun runCalibration() {
        tvStatus.text = "求解中…"
        btnCalibrate.isEnabled = false
        cvExecutor.execute {
            try {
                val cal = calibrator ?: return@execute
                val result = cal.solveDefault(rgbW, rgbH)
                handler.post {
                    if (result == null) {
                        showError("样本不足或求解失败")
                        return@post
                    }
                    val rms = result[0]
                    if (rms > CalibrationManager.MAX_RMS_ERROR) {
                        AlertDialog.Builder(requireContext())
                            .setTitle("精度不足")
                            .setMessage("重投影误差 %.2f px（建议 < %.1f）。是否仍要保存？"
                                .format(rms, CalibrationManager.MAX_RMS_ERROR))
                            .setPositiveButton("仍保存") { _, _ ->
                                cal.saveLastResult(requireContext())
                                close("已保存（精度不足）")
                            }
                            .setNegativeButton("重做", null)
                            .show()
                    } else {
                        cal.saveLastResult(requireContext())
                        close("✓ 标定成功 RMS=%.2f px".format(rms))
                    }
                    btnCalibrate.isEnabled = true
                }
            } catch (e: Throwable) {
                Log.e(TAG, "求解异常", e)
                handler.post { showError("异常: ${e.message}") }
            }
        }
    }

    private fun close(message: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("标定结果")
            .setMessage(message)
            .setPositiveButton("完成") { _, _ -> mainActivity.closeOverlay() }
            .show()
    }

    private fun showError(msg: String) {
        tvStatus.text = msg
        btnCalibrate.isEnabled = (calibrator?.capturedCount() ?: 0) >= CalibrationManager.MIN_PAIRS
    }

    // ── 手动 4 点对齐 ──────────────────────────────────────────────────

    private fun enterManualMode() {
        if (manualMode) return
        if (latestRgbGrayBytes == null || calibrator?.lastEventDensity ?: 0 == 0L) {
            tvStatus.text = "等待画面准备就绪…"
            return
        }
        manualMode = true
        autoMode = false
        manualEventPts.clear()
        manualRgbPts.clear()
        handler.removeCallbacks(uiTicker)   // 停止刷新，冻结当前帧

        // 冻结 RGB：把当前灰度字节转成 bitmap 盖在 PreviewView 上
        val yb = latestRgbGrayBytes ?: return
        val w = rgbW; val h = rgbH
        val frozenBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val argb = IntArray(w * h)
        for (i in 0 until w * h) {
            val v = yb[i].toInt() and 0xFF
            argb[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        frozenBmp.setPixels(argb, 0, w, 0, 0, w, h)
        ivRgbFrozen.setImageBitmap(frozenBmp)
        ivRgbFrozen.visibility = View.VISIBLE

        overlayEvent.setCorners(null, 0, 0)
        overlayRgb.setCorners(null, 0, 0)

        // 触摸监听
        ivEventDebug.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_DOWN && manualEventPts.size < 4) {
                val pt = viewToImage(v as ImageView, ev.x, ev.y,
                    CalibrationManager.EVENT_W, CalibrationManager.EVENT_H)
                manualEventPts.add(floatArrayOf(pt.x, pt.y))
                redrawManualOverlay()
                updateManualHint()
            }
            true
        }
        ivRgbFrozen.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_DOWN
                && manualRgbPts.size < manualEventPts.size) {
                val pt = viewToImage(v as ImageView, ev.x, ev.y, w, h)
                manualRgbPts.add(floatArrayOf(pt.x, pt.y))
                redrawManualOverlay()
                updateManualHint()
                if (manualEventPts.size == 4 && manualRgbPts.size == 4) {
                    solveManualHomography()
                }
            }
            true
        }

        updateManualHint()
    }

    private fun updateManualHint() {
        val side = when {
            manualEventPts.size < 4 && manualEventPts.size == manualRgbPts.size ->
                "请点击【事件画面】第 ${manualEventPts.size + 1} 个角"
            manualRgbPts.size < manualEventPts.size ->
                "请点击【RGB 画面】第 ${manualRgbPts.size + 1} 个对应角"
            else -> "求解中…"
        }
        tvStatus.text = side
        tvCount.text = "事件 ${manualEventPts.size}/4 · RGB ${manualRgbPts.size}/4"
    }

    private fun redrawManualOverlay() {
        val evFlat = FloatArray(manualEventPts.size * 2)
        manualEventPts.forEachIndexed { i, p -> evFlat[i * 2] = p[0]; evFlat[i * 2 + 1] = p[1] }
        overlayEvent.setCorners(evFlat, CalibrationManager.EVENT_W, CalibrationManager.EVENT_H, 4)

        val rgbFlat = FloatArray(manualRgbPts.size * 2)
        manualRgbPts.forEachIndexed { i, p -> rgbFlat[i * 2] = p[0]; rgbFlat[i * 2 + 1] = p[1] }
        overlayRgb.setCorners(rgbFlat, rgbW, rgbH, 4)
    }

    private fun solveManualHomography() {
        cvExecutor.execute {
            val H = calibrator?.solveHomography(manualEventPts, manualRgbPts)
            handler.post {
                if (H == null) {
                    tvStatus.text = "✗ Homography 求解失败"
                    return@post
                }
                calibrator?.saveHomography(requireContext(), H)
                AlertDialog.Builder(requireContext())
                    .setTitle("手动对齐完成")
                    .setMessage("已保存 homography 到 calibration/default.json\n" +
                        "H = [%.3f, %.3f, %.3f,\n     %.3f, %.3f, %.3f,\n     %.3f, %.3f, %.3f]".format(
                            H[0], H[1], H[2], H[3], H[4], H[5], H[6], H[7], H[8]))
                    .setPositiveButton("完成") { _, _ -> mainActivity.closeOverlay() }
                    .show()
            }
        }
    }

    /** ImageView (fitCenter) 触摸坐标 → 原图坐标 */
    private fun viewToImage(view: ImageView, vx: Float, vy: Float, imgW: Int, imgH: Int): android.graphics.PointF {
        val vw = view.width.toFloat()
        val vh = view.height.toFloat()
        val scale = minOf(vw / imgW, vh / imgH)
        val displayW = imgW * scale
        val displayH = imgH * scale
        val offX = (vw - displayW) / 2f
        val offY = (vh - displayH) / 2f
        return android.graphics.PointF(((vx - offX) / scale).coerceIn(0f, imgW.toFloat()),
                                       ((vy - offY) / scale).coerceIn(0f, imgH.toFloat()))
    }
}
