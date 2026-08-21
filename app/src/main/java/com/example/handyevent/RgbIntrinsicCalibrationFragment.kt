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
 * RGB 相机单标 — 只用 CameraX + Charuco，不需要事件相机。
 */
class RgbIntrinsicCalibrationFragment : Fragment() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: CornerOverlayView
    private lateinit var tvBadge: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvRms: TextView
    private lateinit var btnReset: MaterialButton
    private lateinit var btnCapture: MaterialButton
    private lateinit var btnSolve: MaterialButton
    private lateinit var btnSave: MaterialButton
    private lateinit var switchAuto: MaterialSwitch
    private lateinit var thumbStrip: LinearLayout
    private lateinit var tvNoHint: TextView

    private var manager: CalibrationManager? = null
    private var openCvReady = false

    private val mainActivity get() = requireActivity() as MainActivity
    private val rgbRepo = RgbCameraRepository.get()

    @Volatile private var latestRgbY: ByteArray? = null
    @Volatile private var latestRgbW = 0
    @Volatile private var latestRgbH = 0
    @Volatile private var lastProcessedFrameNs = -1L

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshing = false

    private val cvExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "RgbCalib").apply { priority = Thread.NORM_PRIORITY }
    }
    private val detectInFlight = AtomicBoolean(false)
    private val captureInFlight = AtomicBoolean(false)
    @Volatile private var lastDetection: CalibrationManager.CharucoDetection? = null

    private var lastAutoCaptureMs = 0L
    private val autoCooldownMs = 1500L

    private var cameraProvider: ProcessCameraProvider? = null

    private val rgbFrameListener = RgbCameraRepository.FrameListener { frame ->
        latestRgbY = frame.yBytes
        latestRgbW = frame.width
        latestRgbH = frame.height
    }

    override fun onCreateView(i: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        i.inflate(R.layout.fragment_rgb_intrinsic, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        super.onViewCreated(view, s)

        previewView = view.findViewById(R.id.previewRgbIntrinsic)
        overlay     = view.findViewById(R.id.overlayRgbIntrinsic)
        tvBadge     = view.findViewById(R.id.tvRgbDetectBadge)
        tvProgress  = view.findViewById(R.id.tvRgbProgress)
        tvRms       = view.findViewById(R.id.tvRgbRms)
        btnReset    = view.findViewById(R.id.btnRgbReset)
        btnCapture  = view.findViewById(R.id.btnRgbCapture)
        btnSolve    = view.findViewById(R.id.btnRgbSolve)
        btnSave     = view.findViewById(R.id.btnRgbSave)
        switchAuto  = view.findViewById(R.id.switchRgbAuto)
        thumbStrip  = view.findViewById(R.id.rgbThumbStrip)
        tvNoHint    = view.findViewById(R.id.tvNoRgbThumbHint)

        view.findViewById<MaterialToolbar>(R.id.toolbarRgbIntrinsic)
            .setNavigationOnClickListener { mainActivity.closeOverlay() }

        openCvReady = tryLoadOpenCV()
        if (!openCvReady) {
            tvBadge.text = "OpenCV 加载失败"
            disableAll()
            return
        }

        try { manager = CalibrationManager(requireContext()) }
        catch (e: Throwable) {
            Log.e(TAG, "manager 创建失败", e)
            tvBadge.text = "标定管理器初始化失败"
            return
        }

        btnReset.setOnClickListener {
            manager?.resetRgbCharuco()
            thumbStrip.removeAllViews()
            thumbStrip.addView(tvNoHint)
            tvRms.text = "RMS: —"
            btnSave.isEnabled = false
            updateProgress()
        }
        btnCapture.setOnClickListener { doCapture(true) }
        btnSolve.setOnClickListener {
            val mgr = manager ?: return@setOnClickListener
            val w = latestRgbW; val h = latestRgbH
            if (w == 0 || h == 0) return@setOnClickListener
            btnSolve.isEnabled = false
            tvRms.text = "RMS: 求解中..."
            cvExecutor.execute {
                val r = try { mgr.solveRgbIntrinsic(w, h) }
                        catch (e: Throwable) { Log.e(TAG, "solveRgbIntrinsic crashed", e); null }
                uiHandler.post {
                    btnSolve.isEnabled = true
                    if (r == null) {
                        tvRms.text = "RMS: 失败"
                        showFailureDialog(mgr.lastSolveError ?: "未知错误")
                    } else {
                        tvRms.text = "RMS: %.3fpx · fx=%.0f fy=%.0f".format(r[0], r[1], r[2])
                        btnSave.isEnabled = true
                        ErrorReporter.info(
                            "RgbCalib",
                            "求解成功 RMS=%.3fpx fx=%.1f fy=%.1f cx=%.1f cy=%.1f".format(
                                r[0], r[1], r[2], r[3], r[4]
                            )
                        )
                    }
                }
            }
        }
        btnSave.setOnClickListener {
            manager?.saveRgbIntrinsics(requireContext())
            ErrorReporter.info("RgbCalib", "已保存到 calibration/rgb_intrinsic.json")
        }
        updateProgress()
    }

    private fun disableAll() {
        btnReset.isEnabled = false
        btnCapture.isEnabled = false
        btnSolve.isEnabled = false
        btnSave.isEnabled = false
        switchAuto.isEnabled = false
    }

    override fun onStart() {
        super.onStart()
        rgbRepo.addFrameListener(rgbFrameListener)
        if (manager != null) {
            startRgbCamera()
            startRefreshLoop()
        }
    }

    override fun onStop() {
        super.onStop()
        rgbRepo.removeFrameListener(rgbFrameListener)
        refreshing = false
        uiHandler.removeCallbacksAndMessages(null)
        cameraProvider?.unbindAll()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        // 先停 executor 等任务返回，再 release Mat
        runCatching {
            cvExecutor.shutdown()
            if (!cvExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                cvExecutor.shutdownNow()
            }
        }
        manager?.shutdown()  // 完整释放（含 resetRgbCharuco + loaded K/D）
        manager = null
    }

    private fun startRgbCamera() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 202)
            return
        }
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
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
                ErrorReporter.warn("RgbCalib", "RGB 相机启动失败: ${e.message}")
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }

    override fun onRequestPermissionsResult(req: Int, perms: Array<String>, r: IntArray) {
        super.onRequestPermissionsResult(req, perms, r)
        if (req == 202 && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCamera()
    }

    private fun startRefreshLoop() {
        refreshing = true
        uiHandler.post(object : Runnable {
            override fun run() {
                if (!refreshing) return
                refreshOnce()
                uiHandler.postDelayed(this, 100)
            }
        })
    }

    private fun refreshOnce() {
        val mgr = manager ?: return
        val yBytes = latestRgbY ?: return
        val w = latestRgbW; val h = latestRgbH
        if (w == 0 || h == 0) return

        // 限制后台探测频率：每收到新帧就标记，但只有上次探测完了才下一个
        if (detectInFlight.compareAndSet(false, true)) {
            cvExecutor.execute {
                val det = try { mgr.probeRgbCharuco(yBytes, w, h) }
                          catch (e: Throwable) { null }
                lastDetection = det
                detectInFlight.set(false)
            }
        }

        val det = lastDetection ?: return
        overlay.setCorners(det.cornersFlat, w, h, cols = 1)
        val total = CalibrationManager.CHARUCO_TOTAL_CORNERS
        if (det.success) {
            tvBadge.setTextColor(0xFF4CAF50.toInt())
            tvBadge.text = "✓ ${det.cornerCount}/$total 角点"
            btnCapture.isEnabled = det.cornerCount >= CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE && !captureInFlight.get()
            if (switchAuto.isChecked && btnCapture.isEnabled) {
                val now = System.currentTimeMillis()
                if (now - lastAutoCaptureMs >= autoCooldownMs) {
                    doCapture(false)
                    lastAutoCaptureMs = now
                }
            }
        } else {
            tvBadge.setTextColor(0xFFFF5252.toInt())
            tvBadge.text = "✗ 未检测到 Charuco 板"
            btnCapture.isEnabled = false
        }
    }

    private fun doCapture(manual: Boolean) {
        val mgr = manager ?: return
        val yBytes = latestRgbY ?: return
        val w = latestRgbW; val h = latestRgbH
        if (w == 0 || h == 0) return
        if (!captureInFlight.compareAndSet(false, true)) return
        cvExecutor.execute {
            val ok = try { mgr.tryCaptureRgbCharuco(yBytes, w, h) }
                     catch (e: Throwable) { Log.e(TAG, "tryCaptureRgbCharuco crashed", e); false }
            val idx = mgr.rgbCharucoCount() - 1
            val thumb = if (ok && idx >= 0) mgr.getRgbCharucoThumbnail(idx) else null
            uiHandler.post {
                captureInFlight.set(false)
                if (!ok) {
                    if (manual) ErrorReporter.warn(
                        "RgbCalib",
                        "采集失败 — 角点不足或姿态与已采集过于接近"
                    )
                    return@post
                }
                thumb?.let { addThumbnail(idx, it) }
                updateProgress()
            }
        }
    }

    private fun addThumbnail(idx: Int, bmp: Bitmap) {
        val mgr = manager ?: return
        if (mgr.rgbCharucoCount() == 1) thumbStrip.removeAllViews()

        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(45))
            setImageBitmap(bmp)
            setBackgroundColor(0xFF111111.toInt())
            setOnLongClickListener {
                val pos = thumbStrip.indexOfChild(container)
                if (pos < 0) return@setOnLongClickListener false
                val m = manager ?: return@setOnLongClickListener false
                m.removeRgbCharucoCapture(pos)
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
        container.addView(iv); container.addView(label)
        thumbStrip.addView(container)
    }

    private fun rebuildThumbnails() {
        thumbStrip.removeAllViews()
        val mgr = manager ?: run { thumbStrip.addView(tvNoHint); return }
        val n = mgr.rgbCharucoCount()
        if (n == 0) { thumbStrip.addView(tvNoHint); return }
        for (i in 0 until n) mgr.getRgbCharucoThumbnail(i)?.let { addThumbnail(i, it) }
    }

    private fun updateProgress() {
        val n = manager?.rgbCharucoCount() ?: 0
        val min = CalibrationManager.MIN_PAIRS
        tvProgress.text = "进度: $n/$min（最小） · $n/${CalibrationManager.TARGET_PAIRS}（推荐）"
        if (n >= min) { btnSolve.isEnabled = true; btnSolve.text = "求解 ($n 张)" }
        else { btnSolve.isEnabled = false; btnSolve.text = "求解（再拍 ${min - n} 张）" }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun showFailureDialog(reason: String) {
        val n = manager?.rgbCharucoCount() ?: 0
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("RGB 求解失败")
            .setMessage("$reason\n\n已采集: $n 张")
            .setPositiveButton("继续") { d, _ -> d.dismiss() }
            .setNegativeButton("全部重置") { d, _ ->
                manager?.resetRgbCharuco()
                thumbStrip.removeAllViews(); thumbStrip.addView(tvNoHint)
                tvRms.text = "RMS: —"; btnSave.isEnabled = false
                updateProgress(); d.dismiss()
            }.show()
    }

    private fun tryLoadOpenCV(): Boolean = try {
        val cls = Class.forName("org.opencv.android.OpenCVLoader")
        val method = cls.getMethod("initLocal")
        (method.invoke(null) as? Boolean) ?: false
    } catch (e: Throwable) { Log.e(TAG, "OpenCV 加载失败", e); false }

    companion object { private const val TAG = "RgbIntrinsicFrag" }
}
