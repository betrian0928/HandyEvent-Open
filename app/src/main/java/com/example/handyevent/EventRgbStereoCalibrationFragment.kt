package com.example.handyevent

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * RGB + Event 联合标定。事件内参从 event_intrinsic.json 加载并固定（CALIB_FIX_INTRINSIC），
 * 只解 RGB 内参 + R/T 外参。
 *
 * Charuco 同时在两个相机上检测；只有共视角点 ≥ 8 才允许采集。
 */
class EventRgbStereoCalibrationFragment : Fragment() {

    private lateinit var ivEvent: ImageView
    private lateinit var overlayEv: CornerOverlayView
    private lateinit var previewRgb: PreviewView
    private lateinit var overlayRgb: CornerOverlayView
    private lateinit var tvEventBadge: TextView
    private lateinit var tvRgbBadge: TextView
    private lateinit var tvCommonBadge: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvRms: TextView
    private lateinit var btnReset: MaterialButton
    private lateinit var btnCapture: MaterialButton
    private lateinit var btnSolve: MaterialButton
    private lateinit var btnSave: MaterialButton
    private lateinit var switchAuto: MaterialSwitch
    private lateinit var thumbStrip: LinearLayout
    private lateinit var tvNoThumbHint: TextView

    private var manager: CalibrationManager? = null
    private lateinit var previewBitmap: Bitmap        // 原生横屏 640×360
    private lateinit var rotatedEventBitmap: Bitmap   // 旋转后的竖屏 360×640
    private lateinit var rotatedCanvas: android.graphics.Canvas
    private val rotationMatrix = android.graphics.Matrix()
    private var openCvReady = false

    private val mainActivity get() = requireActivity() as MainActivity
    private val eventRepo = EventStreamRepository.get()
    private val rgbRepo = RgbCameraRepository.get()

    // RGB latest frame
    @Volatile private var latestRgbY: ByteArray? = null
    @Volatile private var latestRgbW = 0
    @Volatile private var latestRgbH = 0

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshing = false
    private var lastEventVersion = -1L

    private val cvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "StereoCalib").apply { priority = Thread.NORM_PRIORITY }
    }
    private val detectInFlight = AtomicBoolean(false)
    private val captureInFlight = AtomicBoolean(false)
    @Volatile private var lastDetection: CalibrationManager.StereoLiveDetection? = null

    private var lastAutoCaptureMs = 0L
    private val autoCooldownMs = 1500L

    private var cameraProvider: ProcessCameraProvider? = null

    private val eventListener = EventStreamRepository.EventListener { xyp, ts, count ->
        try { manager?.feedEvents(xyp, ts, count) }
        catch (e: Throwable) { Log.e(TAG, "feedEvents 异常", e) }
    }

    private val rgbFrameListener = RgbCameraRepository.FrameListener { frame ->
        latestRgbY = frame.yBytes
        latestRgbW = frame.width
        latestRgbH = frame.height
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, saved: Bundle?
    ): View = inflater.inflate(R.layout.fragment_event_rgb_stereo, container, false)

    override fun onViewCreated(view: View, saved: Bundle?) {
        super.onViewCreated(view, saved)

        ivEvent       = view.findViewById(R.id.ivEventPreviewStereo)
        overlayEv     = view.findViewById(R.id.overlayEventStereo)
        previewRgb    = view.findViewById(R.id.previewRgbStereo)
        overlayRgb    = view.findViewById(R.id.overlayRgbStereo)
        tvEventBadge  = view.findViewById(R.id.tvEventBadge)
        tvRgbBadge    = view.findViewById(R.id.tvRgbBadge)
        tvCommonBadge = view.findViewById(R.id.tvCommonBadge)
        tvProgress    = view.findViewById(R.id.tvStereoProgress)
        tvRms         = view.findViewById(R.id.tvStereoRms)
        btnReset      = view.findViewById(R.id.btnStereoReset)
        btnCapture    = view.findViewById(R.id.btnStereoCapture)
        btnSolve      = view.findViewById(R.id.btnStereoSolve)
        btnSave       = view.findViewById(R.id.btnStereoSave)
        switchAuto    = view.findViewById(R.id.switchStereoAuto)
        thumbStrip    = view.findViewById(R.id.stereoThumbStrip)
        tvNoThumbHint = view.findViewById(R.id.tvNoStereoHint)

        view.findViewById<MaterialToolbar>(R.id.toolbarStereo).setNavigationOnClickListener {
            mainActivity.closeOverlay()
        }

        openCvReady = tryLoadOpenCV()
        if (!openCvReady) {
            tvProgress.text = "OpenCV 加载失败 — 标定不可用"
            disableAllControls()
            return
        }

        try {
            manager = CalibrationManager(requireContext())
        } catch (e: Throwable) {
            Log.e(TAG, "manager 创建失败", e)
            tvProgress.text = "标定管理器初始化失败"
            return
        }

        // 加载两边的内参（事件 + RGB 都必须先单标过）
        val evLoaded = manager?.loadEventIntrinsicFromJson(requireContext()) ?: false
        val rgbLoaded = manager?.loadRgbIntrinsicFromJson(requireContext()) ?: false
        if (!evLoaded || !rgbLoaded) {
            val missing = mutableListOf<String>()
            if (!evLoaded)  missing.add("事件内参")
            if (!rgbLoaded) missing.add("RGB 内参")
            tvProgress.text = "❌ 缺少 ${missing.joinToString("、")} — 请先单标"
            disableAllControls()
            return
        }

        previewBitmap = Bitmap.createBitmap(
            CalibrationManager.EVENT_W / 2,
            CalibrationManager.EVENT_H / 2,
            Bitmap.Config.ARGB_8888
        )
        // 旋转后的尺寸 = 长宽互换
        rotatedEventBitmap = Bitmap.createBitmap(
            CalibrationManager.EVENT_H / 2,
            CalibrationManager.EVENT_W / 2,
            Bitmap.Config.ARGB_8888
        )
        rotatedCanvas = android.graphics.Canvas(rotatedEventBitmap)

        // ── 按钮 ─────────────────────────────────────────────────────────
        btnReset.setOnClickListener {
            manager?.resetStereo()
            thumbStrip.removeAllViews()
            thumbStrip.addView(tvNoThumbHint)
            tvRms.text = "RMS: —"
            btnSave.isEnabled = false
            updateProgress()
        }

        btnCapture.setOnClickListener { doCapture(manual = true) }

        btnSolve.setOnClickListener {
            val mgr = manager ?: return@setOnClickListener
            val prior = btnSolve.text
            btnSolve.isEnabled = false
            btnSolve.text = "求解中..."
            tvRms.text = "RMS: 求解中..."
            cvExecutor.execute {
                val r = try { mgr.solveStereoCharuco(latestRgbW, latestRgbH) }
                        catch (e: Throwable) { Log.e(TAG, "solveStereoCharuco crashed", e); null }
                uiHandler.post {
                    btnSolve.isEnabled = true
                    btnSolve.text = prior
                    if (r == null) {
                        tvRms.text = "RMS: 失败"
                        showFailureDialog(mgr.lastSolveError ?: "未知错误")
                    } else {
                        // r[0]=stereo RMS, r[1..9]=R, r[10..12]=T (m)
                        val tx = r[10]; val ty = r[11]; val tz = r[12]
                        val baseline = Math.sqrt(tx * tx + ty * ty + tz * tz)
                        tvRms.text = "RMS: %.3fpx · baseline: %.1fcm".format(
                            r[0], baseline * 100
                        )
                        btnSave.isEnabled = true
                        showSuccessDialog(r, baseline)
                    }
                }
            }
        }

        btnSave.setOnClickListener {
            val ok = manager?.saveStereoResult(requireContext()) ?: false
            if (ok) ErrorReporter.info("Stereo", "保存到 calibration/event_rgb_stereo.json")
            else ErrorReporter.warn("Stereo", "保存失败 — 先求解再保存")
        }

        updateProgress()
    }

    private fun disableAllControls() {
        btnReset.isEnabled = false
        btnCapture.isEnabled = false
        btnSolve.isEnabled = false
        btnSave.isEnabled = false
        switchAuto.isEnabled = false
    }

    override fun onStart() {
        super.onStart()
        mainActivity.suspendMainConsumers = true   // 关闭主界面消费者，避免 CPU 抢占
        eventRepo.addEventListener(eventListener)
        rgbRepo.addFrameListener(rgbFrameListener)
        if (manager != null) {
            startRgbCamera()
            startRefreshLoop()
        }
    }

    override fun onStop() {
        super.onStop()
        mainActivity.suspendMainConsumers = false
        eventRepo.removeEventListener(eventListener)
        rgbRepo.removeFrameListener(rgbFrameListener)
        refreshing = false
        uiHandler.removeCallbacksAndMessages(null)
        cameraProvider?.unbindAll()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (::previewBitmap.isInitialized && !previewBitmap.isRecycled) previewBitmap.recycle()
        if (::rotatedEventBitmap.isInitialized && !rotatedEventBitmap.isRecycled) rotatedEventBitmap.recycle()
        // 先停 executor 等任务返回，再 release Mat
        runCatching {
            cvExecutor.shutdown()
            if (!cvExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                cvExecutor.shutdownNow()
            }
        }
        manager?.shutdown()
        manager = null
    }

    private fun startRgbCamera() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 201)
            return
        }
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewRgb.surfaceProvider)
                }
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build().also { it.setAnalyzer(cvExecutor, rgbRepo.analyzer) }
                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview, analysis
                )
            } catch (e: Throwable) {
                Log.e(TAG, "RGB 相机启动失败", e)
                ErrorReporter.warn("Stereo", "RGB 相机启动失败: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(req, perms, r)
        if (req == 201 && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCamera()
    }

    private fun startRefreshLoop() {
        refreshing = true
        uiHandler.post(object : Runnable {
            override fun run() {
                if (!refreshing) return
                refreshOnce()
                uiHandler.postDelayed(this, 80)
            }
        })
    }

    private fun refreshOnce() {
        val mgr = manager ?: return
        val version = mgr.snapshotVersion
        if (version != lastEventVersion) {
            lastEventVersion = version
            if (mgr.fillDebugBitmap(previewBitmap)) {
                // 旋转 90° CW 后显示，让 event 视图竖屏跟 RGB 对齐
                rotationMatrix.reset()
                rotationMatrix.postRotate(90f)
                rotationMatrix.postTranslate(previewBitmap.height.toFloat(), 0f)
                rotatedCanvas.drawColor(android.graphics.Color.BLACK)
                rotatedCanvas.drawBitmap(previewBitmap, rotationMatrix, null)
                ivEvent.setImageBitmap(rotatedEventBitmap)
            }
            if (detectInFlight.compareAndSet(false, true)) {
                val rgbBytes = latestRgbY
                val rw = latestRgbW
                val rh = latestRgbH
                cvExecutor.execute {
                    val det = try { mgr.probeCharucoStereo(rgbBytes, rw, rh) }
                              catch (e: Throwable) { null }
                    lastDetection = det
                    detectInFlight.set(false)
                }
            }
        }

        val det = lastDetection ?: return
        // 角点也要按同样的 90° CW 旋转：原 (x, y) 在 W×H 里 → (H-y, x) 在 H×W
        overlayEv.setCorners(
            rotateCornersCW90(det.eventCornersFlat,
                              CalibrationManager.EVENT_W, CalibrationManager.EVENT_H),
            CalibrationManager.EVENT_H,   // 旋转后的 sourceW = 720
            CalibrationManager.EVENT_W,   // 旋转后的 sourceH = 1280
            cols = 1
        )
        overlayRgb.setCorners(
            det.rgbCornersFlat,
            latestRgbW.coerceAtLeast(1),
            latestRgbH.coerceAtLeast(1),
            cols = 1
        )

        tvEventBadge.text = if (det.eventSuccess) "EVENT ✓ ${det.eventCount}" else "EVENT ✗"
        tvEventBadge.setTextColor(if (det.eventSuccess) 0xFF4CAF50.toInt() else 0xFFFF5252.toInt())
        tvRgbBadge.text = if (det.rgbSuccess) "RGB ✓ ${det.rgbCount}" else "RGB ✗"
        tvRgbBadge.setTextColor(if (det.rgbSuccess) 0xFF4CAF50.toInt() else 0xFFFF5252.toInt())

        val canCapture = det.commonCount >= CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE
        tvCommonBadge.text = if (canCapture) {
            "共视角点: ${det.commonCount} / ${CalibrationManager.CHARUCO_TOTAL_CORNERS} ✓ 可采集"
        } else {
            "共视角点: ${det.commonCount} / ${CalibrationManager.CHARUCO_TOTAL_CORNERS}（需 ≥${CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE}）"
        }
        tvCommonBadge.setTextColor(if (canCapture) 0xFF4CAF50.toInt() else 0xFFB0B0B0.toInt())
        btnCapture.isEnabled = canCapture && !captureInFlight.get()

        if (canCapture && switchAuto.isChecked) {
            val now = System.currentTimeMillis()
            if (now - lastAutoCaptureMs >= autoCooldownMs) {
                doCapture(manual = false)
                lastAutoCaptureMs = now
            }
        }
    }

    private fun doCapture(manual: Boolean) {
        val mgr = manager ?: return
        val rgbBytes = latestRgbY ?: return
        if (latestRgbW == 0 || latestRgbH == 0) return
        if (!captureInFlight.compareAndSet(false, true)) return

        val w = latestRgbW; val h = latestRgbH
        cvExecutor.execute {
            val ok = try { mgr.tryCaptureCharucoStereo(rgbBytes, w, h) }
                     catch (e: Throwable) { Log.e(TAG, "tryCaptureCharucoStereo crashed", e); false }
            val idx = mgr.stereoCharucoCount() - 1
            val thumb = if (ok && idx >= 0) mgr.getStereoThumbnail(idx) else null
            uiHandler.post {
                captureInFlight.set(false)
                if (!ok) {
                    if (manual) ErrorReporter.warn("Stereo", "采集失败 — 共视点不足或姿态与已采集过于接近")
                    return@post
                }
                thumb?.let { addThumbnail(idx, it) }
                updateProgress()
            }
        }
    }

    private fun addThumbnail(idx: Int, bmp: Bitmap) {
        val mgr = manager ?: return
        if (mgr.stereoCharucoCount() == 1) thumbStrip.removeAllViews()

        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            layoutParams = lp
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(45))
            setImageBitmap(bmp)
            setBackgroundColor(0xFF111111.toInt())
            setOnLongClickListener {
                val pos = thumbStrip.indexOfChild(container)
                if (pos < 0) return@setOnLongClickListener false
                val m = manager ?: return@setOnLongClickListener false
                m.removeStereoCapture(pos)
                rebuildThumbnails()
                updateProgress()
                true
            }
        }
        val label = TextView(requireContext()).apply {
            text = "#${idx + 1}"
            setTextColor(0xFFB0B0B0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            gravity = android.view.Gravity.CENTER
        }
        container.addView(iv)
        container.addView(label)
        thumbStrip.addView(container)
    }

    private fun rebuildThumbnails() {
        thumbStrip.removeAllViews()
        val mgr = manager ?: run { thumbStrip.addView(tvNoThumbHint); return }
        val n = mgr.stereoCharucoCount()
        if (n == 0) {
            thumbStrip.addView(tvNoThumbHint)
            return
        }
        for (i in 0 until n) mgr.getStereoThumbnail(i)?.let { addThumbnail(i, it) }
    }

    private fun updateProgress() {
        val n = manager?.stereoCharucoCount() ?: 0
        val min = CalibrationManager.MIN_PAIRS
        val mgr = manager
        val evOk  = mgr?.hasLoadedEventIntrinsic == true
        val rgbOk = mgr?.hasLoadedRgbIntrinsic == true
        val loadHint = "EV: ${if (evOk) "✓" else "✗"}  RGB: ${if (rgbOk) "✓" else "✗"}"
        tvProgress.text = "进度: $n/$min · $loadHint"
        if (n >= min && evOk && rgbOk) {
            btnSolve.isEnabled = true
            btnSolve.text = "求解 ($n 对)"
        } else {
            btnSolve.isEnabled = false
            btnSolve.text = "求解（再拍 ${(min - n).coerceAtLeast(0)} 对）"
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    /** CW 90° 旋转扁平角点：原 (x, y) 在 sourceW×sourceH 里 → (sourceH-y, x) 在 sourceH×sourceW 里 */
    private fun rotateCornersCW90(corners: FloatArray?, sourceW: Int, sourceH: Int): FloatArray? {
        if (corners == null) return null
        val out = FloatArray(corners.size)
        var i = 0
        while (i < corners.size - 1) {
            val x = corners[i]; val y = corners[i + 1]
            out[i]     = sourceH - y
            out[i + 1] = x
            i += 2
        }
        return out
    }

    private fun showSuccessDialog(r: DoubleArray, baselineM: Double) {
        val rotDeg = rotationAxisAngleDeg(r)
        val msg = buildString {
            append("Stereo RMS: %.3f px\n".format(r[0]))
            append("Baseline:   %.1f cm\n".format(baselineM * 100))
            append("Translation (m): (%.3f, %.3f, %.3f)\n".format(r[10], r[11], r[12]))
            append("Rotation 主轴角: %.1f°\n\n".format(rotDeg))
            append("（如果你的物理 mounting 是 90° 错位，主轴角应该接近 90°）")
        }
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("Stereo 标定成功")
            .setMessage(msg)
            .setPositiveButton("保存") { d, _ ->
                manager?.saveStereoResult(requireContext())
                ErrorReporter.info("Stereo", "已保存 event_rgb_stereo.json")
                d.dismiss()
            }
            .setNegativeButton("不保存") { d, _ -> d.dismiss() }
            .show()
    }

    /** 从扁平 R (r[1..9]) 取出旋转的主轴角度（度），用 trace(R) = 1 + 2cosθ */
    private fun rotationAxisAngleDeg(r: DoubleArray): Double {
        val trace = r[1] + r[5] + r[9]  // R[0][0] + R[1][1] + R[2][2]
        val cos = ((trace - 1.0) / 2.0).coerceIn(-1.0, 1.0)
        return Math.toDegrees(Math.acos(cos))
    }

    private fun showFailureDialog(reason: String) {
        val n = manager?.stereoCharucoCount() ?: 0
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("Stereo 求解失败")
            .setMessage("$reason\n\n已采集对数: $n")
            .setPositiveButton("继续") { d, _ -> d.dismiss() }
            .setNegativeButton("全部重置") { d, _ ->
                manager?.resetStereo()
                thumbStrip.removeAllViews()
                thumbStrip.addView(tvNoThumbHint)
                tvRms.text = "RMS: —"
                btnSave.isEnabled = false
                updateProgress()
                d.dismiss()
            }
            .show()
    }

    private fun tryLoadOpenCV(): Boolean = try {
        val cls = Class.forName("org.opencv.android.OpenCVLoader")
        val method = cls.getMethod("initLocal")
        (method.invoke(null) as? Boolean) ?: false
    } catch (e: Throwable) {
        Log.e(TAG, "OpenCV 加载失败", e); false
    }

    companion object { private const val TAG = "StereoCalibFrag" }
}
