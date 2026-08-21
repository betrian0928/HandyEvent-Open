package com.example.handyevent

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButtonToggleGroup
import java.util.concurrent.Executors

/**
 * Phase A：纯 RGB Farnebäck 光流插帧的实时预览页。
 *
 * 上半：原始 RGB（analyzer 给什么显示什么，~30 fps）
 * 下半：插帧后的 RGB（在两帧之间不同 t 时刻反复渲染中间帧）
 *
 * 没用到事件、没用到标定。等 Phase B 再叠上事件流。
 *
 * 性能：CPU 密集（Farnebäck ~25ms + remap ~12ms）。onStart 暂停主消费者。
 */
class VfiPreviewFragment : Fragment() {

    companion object {
        private const val TAG = "VfiPreview"
        // 分析分辨率：720p Farnebäck 在中端机 ~190ms 跑不动；降到 640×360（1/4 像素）
        // 整管线包括显示都在这个分辨率，手机屏幕 PPI 高，肉眼几乎看不出差别
        private const val ANALYSIS_W = 640
        private const val ANALYSIS_H = 360
        private const val PERM_REQ = 301
    }

    private val mainActivity get() = requireActivity() as MainActivity

    private lateinit var ivOriginal: ImageView
    private lateinit var ivInterpolated: ImageView
    private lateinit var tvStat: TextView
    private lateinit var togFps: MaterialButtonToggleGroup

    private val handler = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VfiAnalyzer").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    // analyzer 解耦：pushFrame 的 Farnebäck 在这里跑，不阻塞相机
    private val vfiBgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "VfiBg").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private var cameraProvider: ProcessCameraProvider? = null

    /** pushFrame 单槽队列：analyzer 入队最新一帧，bg 取走处理 */
    private val vfiLock = Any()
    private var pendingPushBmp: Bitmap? = null
    private var pendingPushTs: Long = 0L
    private val pushBusy = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 真实拿到的帧分辨率（首帧后定下） */
    @Volatile private var actualW = 0
    @Volatile private var actualH = 0
    private var engine: VfiEngine? = null

    /** "原始"双缓冲：analyzer 写一个、UI 显示另一个，避免每帧 alloc */
    private val origLock = Any()
    private var origPool: Array<Bitmap>? = null
    private var origWriteIdx = 0
    private var origPendingIdx = -1
    private var origDisplayIdx = 1

    // "插帧" panel 直接显示 engine.lookup() 返回的 bitmap ref（engine 内部 ring），不需要自己池

    /** 用于显示原始 RGB 的最近时间戳 + analyzer 喂的 timestamp，供 interpolate 用 */
    @Volatile private var lastFrameTimeNs = 0L

    /** UI tick 间隔（ms），按目标帧率反算 */
    @Volatile private var tickMs = 16L  // 默认 60 fps

    /** 真实测得的插帧 tick 速率（每秒 tick 多少次） */
    private var lastFpsLogMs = 0L
    private var fpsTickCount = 0
    @Volatile private var actualFps = 0

    private val analyzer = ImageAnalysis.Analyzer { image: ImageProxy ->
        try {
            val w = image.width
            val h = image.height
            if (actualW == 0) {
                actualW = w; actualH = h
                handler.post { initEngineAndPools(w, h) }
            }
            // 拿 analyzer 自己的写槽
            val origIdx = synchronized(origLock) { origWriteIdx }
            val pool = origPool
            val origTarget = pool?.get(origIdx)
            if (origTarget != null && origTarget.width == w && origTarget.height == h) {
                val src = image.toBitmap()
                // 1) 给"原始" panel 拷贝一份（快，~3-5ms）
                val canvas = android.graphics.Canvas(origTarget)
                canvas.drawBitmap(src, 0f, 0f, null)
                lastFrameTimeNs = image.imageInfo.timestamp
                synchronized(origLock) {
                    val oldPending = origPendingIdx
                    origPendingIdx = origIdx
                    origWriteIdx = if (oldPending >= 0) oldPending
                                   else (0..2).first { it != origIdx && it != origDisplayIdx }
                }

                // 2) 把 src 单槽交给 bg executor 跑 Farnebäck（不阻塞相机）
                //    上一帧没被处理的 → 直接 recycle，永远只保最新
                val stale: Bitmap?
                synchronized(vfiLock) {
                    stale = pendingPushBmp
                    pendingPushBmp = src
                    pendingPushTs = lastFrameTimeNs
                }
                stale?.recycle()
                if (pushBusy.compareAndSet(false, true)) {
                    vfiBgExecutor.execute { drainPushQueue() }
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "analyzer 异常: ${e.message}")
        } finally {
            image.close()
        }
    }

    private fun drainPushQueue() {
        try {
            while (true) {
                val b: Bitmap?
                val t: Long
                synchronized(vfiLock) {
                    b = pendingPushBmp
                    t = pendingPushTs
                    pendingPushBmp = null
                }
                if (b == null) break
                try { engine?.pushFrame(b, t) }
                catch (e: Throwable) { Log.w(TAG, "pushFrame 异常: ${e.message}") }
                finally { b.recycle() }
            }
        } finally {
            pushBusy.set(false)
        }
        // 复查：set false 与 analyzer 入队的窗口里可能漏单 → 再触发一次
        val again = synchronized(vfiLock) { pendingPushBmp != null }
        if (again && pushBusy.compareAndSet(false, true)) {
            vfiBgExecutor.execute { drainPushQueue() }
        }
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            if (view == null) return
            try {
                // 原始画面：拿 pending → display
                val newOrigIdx = synchronized(origLock) {
                    val p = origPendingIdx
                    if (p < 0) -1
                    else {
                        origDisplayIdx = p
                        origPendingIdx = -1
                        p
                    }
                }
                if (newOrigIdx >= 0) {
                    origPool?.get(newOrigIdx)?.let { ivOriginal.setImageBitmap(it) }
                }

                // 插帧画面：从 engine ring 取最近的预渲染帧（零计算）
                val eng = engine
                if (eng != null) {
                    val now = SystemClock.elapsedRealtimeNanos()
                    val frame = eng.lookup(now)
                    if (frame != null) ivInterpolated.setImageBitmap(frame)
                }

                // 帧率统计
                fpsTickCount++
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastFpsLogMs >= 1000) {
                    actualFps = fpsTickCount
                    fpsTickCount = 0
                    lastFpsLogMs = nowMs
                    val flowMs = eng?.lastFlowMs ?: 0L
                    val intMs  = eng?.lastInterpolateMs ?: 0L
                    tvStat.text = "实际 ${actualFps} fps  flow ${flowMs}ms  warp ${intMs}ms"
                }
            } catch (e: Throwable) {
                Log.w(TAG, "tick 异常: ${e.message}")
            }
            handler.postDelayed(this, tickMs)
        }
    }

    override fun onCreateView(inflater: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        inflater.inflate(R.layout.fragment_vfi_preview, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbarVfi)
            .setNavigationOnClickListener { mainActivity.closeOverlay() }
        ivOriginal     = view.findViewById(R.id.ivOriginal)
        ivInterpolated = view.findViewById(R.id.ivInterpolated)
        tvStat         = view.findViewById(R.id.tvStat)
        togFps         = view.findViewById(R.id.togFps)

        // 默认 60 fps
        togFps.check(R.id.fps60)
        tickMs = 16L
        togFps.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            tickMs = when (checkedId) {
                R.id.fps30  -> 33L
                R.id.fps60  -> 16L
                R.id.fps120 -> 8L
                R.id.fps240 -> 4L
                else -> 16L
            }
        }

        // OpenCV 异步初始化
        Thread {
            val ok = try {
                val cls = Class.forName("org.opencv.android.OpenCVLoader")
                cls.getMethod("initLocal").invoke(null) as? Boolean ?: false
            } catch (e: Throwable) { Log.e(TAG, "opencv load failed", e); false }
            if (!ok) handler.post { showFatal("OpenCV 加载失败") }
        }.start()

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), PERM_REQ)
        } else {
            startRgbCamera()
        }
    }

    private fun initEngineAndPools(w: Int, h: Int) {
        if (engine != null) return
        engine = VfiEngine(w, h)
        origPool = Array(3) { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }
        Log.i(TAG, "engine + pools 初始化 ${w}x${h}")
    }

    private fun showFatal(msg: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("无法开启实时插帧")
            .setMessage(msg)
            .setPositiveButton("返回") { _, _ -> mainActivity.closeOverlay() }
            .show()
    }

    override fun onStart() {
        super.onStart()
        // VFI 不依赖事件，但暂停主消费者可以省 CPU 给 Farnebäck
        mainActivity.suspendMainConsumers = true
        handler.post(uiTicker)
    }

    override fun onStop() {
        super.onStop()
        mainActivity.suspendMainConsumers = false
        handler.removeCallbacks(uiTicker)
    }

    override fun onRequestPermissionsResult(req: Int, p: Array<String>, r: IntArray) {
        if (req == PERM_REQ && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCamera()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { cameraProvider?.unbindAll() }
        // 先关 analyzer + bg executor 等飞行中的任务返回，再 release engine / recycle bitmap
        runCatching {
            cameraExecutor.shutdown()
            if (!cameraExecutor.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) {
                cameraExecutor.shutdownNow()
            }
        }
        runCatching {
            vfiBgExecutor.shutdown()
            if (!vfiBgExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                vfiBgExecutor.shutdownNow()
            }
        }
        synchronized(vfiLock) {
            pendingPushBmp?.recycle()
            pendingPushBmp = null
        }
        ivOriginal.setImageDrawable(null)
        ivInterpolated.setImageDrawable(null)
        engine?.release(); engine = null  // release 内部 ring bitmaps
        origPool?.forEach { runCatching { it.recycle() } }; origPool = null
    }

    private fun startRgbCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val resSel = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(ANALYSIS_W, ANALYSIS_H),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER)
                    )
                    .build()
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resSel)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build().also { it.setAnalyzer(cameraExecutor, analyzer) }

                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    analysis
                )
            } catch (e: Throwable) {
                Log.e(TAG, "RGB 启动失败", e)
                tvStat.text = "RGB 启动失败"
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }
}
