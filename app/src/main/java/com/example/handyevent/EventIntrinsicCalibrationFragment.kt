package com.example.handyevent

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
import androidx.fragment.app.Fragment
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider

/**
 * 事件相机内参单独标定。
 *
 * 不需要 RGB，工作流：
 * 1. 用户对着闪烁 ChArUco 屏幕（tools/charuco_pattern.html，纯事件建议 20Hz darken）
 * 2. 实时显示事件累积帧 + OpenCV 检测到的角点
 * 3. 检测成功时自动允许采集（或自动采集），保证多姿态、多距离
 * 4. ≥12 个姿态后可求解，≥30 推荐
 * 5. 保存到 calibration/event_intrinsic.json
 */
class EventIntrinsicCalibrationFragment : Fragment() {

    private lateinit var ivPreview: ImageView
    private lateinit var overlay: CornerOverlayView
    private lateinit var tvDetectBadge: TextView
    private lateinit var tvDensityBadge: TextView
    private lateinit var tvProgress: TextView
    private lateinit var tvRms: TextView
    private lateinit var tvAccumValue: TextView
    private lateinit var sliderAccum: Slider
    private lateinit var btnReset: MaterialButton
    private lateinit var btnCapture: MaterialButton
    private lateinit var btnSolve: MaterialButton
    private lateinit var btnSave: MaterialButton
    private lateinit var switchAuto: MaterialSwitch
    private lateinit var thumbnailStrip: LinearLayout
    private lateinit var tvNoThumbHint: TextView

    private var manager: CalibrationManager? = null
    private lateinit var previewBitmap: Bitmap
    private var openCvReady = false

    companion object { private const val TAG = "EvIntrinsicFrag" }

    private val mainActivity get() = requireActivity() as MainActivity
    private val eventRepo = EventStreamRepository.get()

    private var accumWindowMs = 100

    private val uiHandler = Handler(Looper.getMainLooper())
    private var refreshing = false
    private var lastSnapshotVersion = -1L
    private var lastDetectedVersion = -1L

    // OpenCV 检测和采集都放后台跑（detectBoard 可能 30-80ms，tryCaptureCharuco 更慢）
    // 用一个 single-thread executor，detect 和 capture 互斥，避免同时持有 accLock
    private val detectExecutor = Executors.newSingleThreadExecutor()
    private val detectionInFlight = AtomicBoolean(false)
    private val captureInFlight = AtomicBoolean(false)
    private val solveInFlight = AtomicBoolean(false)
    @Volatile private var lastDetection: CalibrationManager.CharucoDetection? = null

    // 自动采集冷却 — 1.5 秒。原来 800ms 在自动模式下分配压力太大触发 GC pause →
    // USB 断开。1.5s 让 ART major GC 有时间在 capture 之间稳定下来。
    private var lastAutoCaptureAtMs = 0L
    private val autoCaptureCooldownMs = 1500L

    private val eventListener = EventStreamRepository.EventListener { xyp, ts, count ->
        try { manager?.feedEvents(xyp, ts, count) }
        catch (e: Throwable) { Log.e(TAG, "feedEvents 异常", e) }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View = inflater.inflate(R.layout.fragment_event_intrinsic, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        ivPreview      = view.findViewById(R.id.ivEventPreview)
        overlay        = view.findViewById(R.id.overlayCorners)
        tvDetectBadge  = view.findViewById(R.id.tvDetectBadge)
        tvDensityBadge = view.findViewById(R.id.tvDensityBadge)
        tvProgress     = view.findViewById(R.id.tvProgress)
        tvRms          = view.findViewById(R.id.tvRms)
        tvAccumValue   = view.findViewById(R.id.tvAccumValue)
        sliderAccum    = view.findViewById(R.id.sliderAccum)
        btnReset       = view.findViewById(R.id.btnReset)
        btnCapture     = view.findViewById(R.id.btnCapture)
        btnSolve       = view.findViewById(R.id.btnSolve)
        btnSave        = view.findViewById(R.id.btnSave)
        switchAuto     = view.findViewById(R.id.switchAutoCapture)
        thumbnailStrip = view.findViewById(R.id.thumbnailStrip)
        tvNoThumbHint  = view.findViewById(R.id.tvNoThumbHint)

        view.findViewById<MaterialToolbar>(R.id.toolbarEvIntrinsic).setNavigationOnClickListener {
            mainActivity.closeOverlay()
        }

        // ── 加载 OpenCV（不加载就什么都跑不了）─────────────────────────────
        openCvReady = tryLoadOpenCV()
        if (!openCvReady) {
            tvDetectBadge.text = "OpenCV 加载失败 — 标定不可用"
            btnReset.isEnabled = false
            btnCapture.isEnabled = false
            btnSolve.isEnabled = false
            btnSave.isEnabled = false
            sliderAccum.isEnabled = false
            switchAuto.isEnabled = false
            ErrorReporter.report(TAG, "OpenCV 原生库加载失败")
            return
        }

        // ── 创建 manager（依赖 OpenCV 原生库）────────────────────────────
        try {
            manager = CalibrationManager(requireContext())
        } catch (e: Throwable) {
            Log.e(TAG, "CalibrationManager 创建失败", e)
            tvDetectBadge.text = "标定管理器初始化失败"
            ErrorReporter.report(TAG, "CalibrationManager 创建失败: ${e.message}")
            return
        }

        // 用 1280×720/4 大小做预览缩放，节省主线程拷贝
        previewBitmap = Bitmap.createBitmap(
            CalibrationManager.EVENT_W / 2,
            CalibrationManager.EVENT_H / 2,
            Bitmap.Config.ARGB_8888
        )

        // 检查相机连接（没连接的话标定毫无意义）
        if (!mainActivity.isConnected) {
            tvDetectBadge.text = "事件相机未连接 — 请先在设置里连接"
            ErrorReporter.warn(TAG, "事件相机未连接")
        }

        // ── 累积窗口滑块 ─────────────────────────────────────────────────
        sliderAccum.addOnChangeListener { _, value, _ ->
            accumWindowMs = value.toInt()
            tvAccumValue.text = "${accumWindowMs}ms"
            manager?.setAccumWindowUs(accumWindowMs * 1000L)
        }

        // ── 按钮 ─────────────────────────────────────────────────────────
        btnReset.setOnClickListener {
            manager?.resetCharuco()
            thumbnailStrip.removeAllViews()
            thumbnailStrip.addView(tvNoThumbHint)
            tvRms.text = "RMS: —"
            btnSave.isEnabled = false
            updateProgress()  // 会把求解按钮还原为"再拍 12 张"+ disabled
        }

        btnCapture.setOnClickListener {
            doCapture(manual = true)
        }

        btnSolve.setOnClickListener {
            val mgr = manager ?: return@setOnClickListener
            if (!solveInFlight.compareAndSet(false, true)) return@setOnClickListener
            btnSolve.isEnabled = false
            btnReset.isEnabled = false
            btnCapture.isEnabled = false
            switchAuto.isEnabled = false
            sliderAccum.isEnabled = false
            val priorText = btnSolve.text
            btnSolve.text = "求解中..."
            tvRms.text = "RMS: 求解中..."
            detectExecutor.execute {
                val r = try { mgr.solveCharucoIntrinsic() }
                        catch (e: Throwable) { Log.e(TAG, "solveCharucoIntrinsic crashed", e); null }
                uiHandler.post {
                    solveInFlight.set(false)
                    btnSolve.isEnabled = true
                    btnReset.isEnabled = true
                    btnCapture.isEnabled = (lastDetection?.cornerCount ?: 0) >=
                        CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE
                    switchAuto.isEnabled = true
                    sliderAccum.isEnabled = true
                    btnSolve.text = priorText
                    if (r == null) {
                        tvRms.text = "RMS: 失败"
                        showSolveFailureDialog(mgr.lastSolveError ?: "未知原因")
                    } else {
                        val used = mgr.lastCharucoInlierCount
                        val rejected = mgr.lastCharucoRejectedCount
                        tvRms.text = "RMS: %.3fpx · %d张有效 · 剔除%d张"
                            .format(r[0], used, rejected)
                        btnSave.isEnabled = true
                        ErrorReporter.info(
                            "EvCalib",
                            ("求解成功 RMS=%.3fpx，有效%d张，剔除%d张；" +
                                "fx=%.1f fy=%.1f cx=%.1f cy=%.1f").format(
                                r[0], used, rejected, r[1], r[2], r[3], r[4]
                            )
                        )
                    }
                }
            }
        }

        btnSave.setOnClickListener {
            manager?.saveEventIntrinsics(requireContext())
            ErrorReporter.info("EvCalib", "已保存到 calibration/event_intrinsic.json")
        }

        switchAuto.setOnCheckedChangeListener { _, _ -> /* 状态由 doCapture 读取 */ }

        updateProgress()
    }

    override fun onStart() {
        super.onStart()
        // 暂停主界面的 renderer + ONNX detector，腾出 CPU 给 Charuco 标定。
        // 不暂停的话四个工作线程同时跑会让 USB callback 线程饿死、设备断开。
        mainActivity.suspendMainConsumers = true
        eventRepo.addEventListener(eventListener)
        startRefreshLoop()
    }

    override fun onStop() {
        super.onStop()
        mainActivity.suspendMainConsumers = false  // 恢复主界面
        eventRepo.removeEventListener(eventListener)
        refreshing = false
        uiHandler.removeCallbacksAndMessages(null)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        if (::previewBitmap.isInitialized && !previewBitmap.isRecycled) previewBitmap.recycle()
        // 先停 executor 等任务返回，再 release Mat —— 否则任务里 native 调用读已释放 Mat → SIGSEGV
        runCatching {
            detectExecutor.shutdown()
            if (!detectExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                detectExecutor.shutdownNow()
            }
        }
        manager?.shutdown()  // shutdown 内部已经包了 resetCharuco/reset/release
        manager = null
    }

    private fun startRefreshLoop() {
        refreshing = true
        uiHandler.post(object : Runnable {
            override fun run() {
                if (!refreshing) return
                refreshOnce()
                uiHandler.postDelayed(this, 60) // ~16fps，够用
            }
        })
    }

    private fun refreshOnce() {
        val mgr = manager ?: return
        // 1. 新快照 → 更新预览图 + 触发后台检测
        val version = mgr.snapshotVersion
        if (version != lastSnapshotVersion) {
            lastSnapshotVersion = version
            if (mgr.fillDebugBitmap(previewBitmap)) {
                ivPreview.setImageBitmap(previewBitmap)
            }
            // 后台跑检测（不阻塞 UI）
            if (detectionInFlight.compareAndSet(false, true)) {
                val target = version
                detectExecutor.execute {
                    val det = try { mgr.probeCharucoDetection() } catch (e: Throwable) { null }
                    lastDetection = det
                    lastDetectedVersion = target
                    detectionInFlight.set(false)
                }
            }
        }

        // 2. 把最新的检测结果渲染到 UI
        val det = lastDetection ?: return
        // 注意 Charuco 用单点绘制，不连线（不像 chessboard 的网格）
        overlay.setCorners(
            det.cornersFlat,
            CalibrationManager.EVENT_W,
            CalibrationManager.EVENT_H,
            cols = 1  // 设为 1，让 CornerOverlayView 不画行连线
        )

        val total = CalibrationManager.CHARUCO_TOTAL_CORNERS
        if (det.success) {
            tvDetectBadge.setTextColor(0xFF4CAF50.toInt())
            tvDetectBadge.text = "✓ ${det.cornerCount}/$total 角点 · ${det.markerCount} markers"
            btnCapture.isEnabled = det.cornerCount >= CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE
            if (switchAuto.isChecked && btnCapture.isEnabled && !solveInFlight.get()) {
                val now = System.currentTimeMillis()
                if (now - lastAutoCaptureAtMs >= autoCaptureCooldownMs) {
                    doCapture(manual = false)
                    lastAutoCaptureAtMs = now
                }
            }
        } else {
            tvDetectBadge.setTextColor(0xFFFF5252.toInt())
            tvDetectBadge.text = "✗ 未检测到 Charuco 板 · ${det.markerCount} markers 可见"
            btnCapture.isEnabled = false
        }
        tvDensityBadge.text = "blink px: ${det.eventDensity}"
    }

    private fun doCapture(manual: Boolean) {
        val mgr = manager ?: return
        if (solveInFlight.get()) return
        // 防止同时多次 capture（手动+自动撞车，或自动连发）
        if (!captureInFlight.compareAndSet(false, true)) return

        detectExecutor.execute {
            val ok = try { mgr.tryCaptureCharuco() }
                     catch (e: Throwable) { Log.e(TAG, "tryCaptureCharuco crashed", e); false }
                     finally { /* released below */ }
            val idx = mgr.charucoCount() - 1
            val thumb = if (ok && idx >= 0) mgr.getCharucoThumbnail(idx) else null

            uiHandler.post {
                captureInFlight.set(false)
                if (!ok) {
                    if (manual) ErrorReporter.warn(
                        "EvCalib",
                        "采集失败 — 角点不足（需 ≥${CalibrationManager.CHARUCO_MIN_CORNERS_PER_CAPTURE}）或与已采集姿态过于接近"
                    )
                    return@post
                }
                thumb?.let { addThumbnail(idx, it) }
                updateProgress()   // 这里会自动更新「求解」按钮的文字和可用状态
            }
        }
    }

    private fun addThumbnail(idx: Int, bmp: Bitmap) {
        val mgr = manager ?: return
        if (mgr.charucoCount() == 1) thumbnailStrip.removeAllViews()

        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = dp(6)
            layoutParams = lp
        }
        val iv = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(80), dp(45))
            setImageBitmap(bmp)
            setBackgroundColor(0xFF111111.toInt())
            setOnLongClickListener {
                // 长按删除 — 用当前 strip 中的位置（删过别人后旧 idx 失效）
                val pos = thumbnailStrip.indexOfChild(container)
                if (pos < 0) return@setOnLongClickListener false
                val m = manager ?: return@setOnLongClickListener false
                m.removeCharucoCapture(pos)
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
        container.tag = idx
        thumbnailStrip.addView(container)
    }

    private fun rebuildThumbnails() {
        thumbnailStrip.removeAllViews()
        val mgr = manager ?: run { thumbnailStrip.addView(tvNoThumbHint); return }
        val n = mgr.charucoCount()
        if (n == 0) {
            thumbnailStrip.addView(tvNoThumbHint)
            return
        }
        for (i in 0 until n) {
            mgr.getCharucoThumbnail(i)?.let { addThumbnail(i, it) }
        }
    }

    private fun updateProgress() {
        val n = manager?.charucoCount() ?: 0
        val min = CalibrationManager.MIN_PAIRS
        tvProgress.text = "进度: $n/$min（最小） · $n/${CalibrationManager.TARGET_PAIRS}（推荐）"
        updateSolveButton(n)
    }

    /** 求解按钮文案和状态。disabled 时显示还差多少；enabled 时强调"可求解" */
    private fun updateSolveButton(n: Int) {
        val min = CalibrationManager.MIN_PAIRS
        if (n >= min) {
            btnSolve.isEnabled = true
            btnSolve.text = "求解 ($n 张)"
        } else {
            btnSolve.isEnabled = false
            btnSolve.text = "求解（再拍 ${min - n} 张）"
        }
    }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun showSolveFailureDialog(reason: String) {
        val n = manager?.charucoCount() ?: 0
        androidx.appcompat.app.AlertDialog.Builder(requireContext())
            .setTitle("求解失败")
            .setMessage("$reason\n\n已采集: $n 张")
            .setPositiveButton("继续采集") { d, _ -> d.dismiss() }
            .setNegativeButton("全部重置") { d, _ ->
                manager?.resetCharuco()
                thumbnailStrip.removeAllViews()
                thumbnailStrip.addView(tvNoThumbHint)
                tvRms.text = "RMS: —"
                btnSave.isEnabled = false
                updateProgress()
                d.dismiss()
            }
            .show()
    }

    /** 加载 OpenCV 原生库（跟 CalibrationFragment 同样的反射式加载，避免硬依赖类符号）*/
    private fun tryLoadOpenCV(): Boolean = try {
        val cls = Class.forName("org.opencv.android.OpenCVLoader")
        val method = cls.getMethod("initLocal")
        (method.invoke(null) as? Boolean) ?: false
    } catch (e: Throwable) {
        Log.e(TAG, "OpenCV 加载失败", e)
        false
    }
}
