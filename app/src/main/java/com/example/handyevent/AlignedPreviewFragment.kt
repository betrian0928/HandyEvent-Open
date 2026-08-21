package com.example.handyevent

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Rect
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.util.Size
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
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
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

/**
 * 对比预览：
 *   上 = 事件画面（1280×720，裁剪到 eventBbox）
 *   下 = RGB warp 到事件相机坐标系（用 OpenCV remap，固定 1m 深度），裁剪到同一 eventBbox
 * 两个画面在事件坐标系里像素一一对应。
 *
 * 性能：CPU 密集（remap 每帧 ~15ms + bitmap↔Mat ~10ms）。onStart 暂停主消费者。
 */
class AlignedPreviewFragment : Fragment() {

    companion object {
        private const val TAG = "AlignedPreview"
        private const val EW = RgbWarpToEvent.EW
        private const val EH = RgbWarpToEvent.EH
        private const val COLOR_ON  = 0xFFFF3344.toInt()
        private const val COLOR_OFF = 0xFF3399FF.toInt()
        private const val TICK_MS = 33L
        private const val DECAY_MUL = 6
        private const val DECAY_SHIFT = 3
        private const val DECAY_CUTOFF = 16
        // RGB analysis 分辨率
        private const val RGB_ANALYSIS_W = 1280
        private const val RGB_ANALYSIS_H = 720
        private const val DEPTH_M = 1.0
    }

    private val mainActivity get() = requireActivity() as MainActivity

    private lateinit var panelEvent: FrameLayout
    private lateinit var panelRgb: FrameLayout
    private lateinit var ivEvent: ImageView
    private lateinit var ivRgb: ImageView
    private lateinit var tvStatus: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AlignedBg").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val cameraExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AlignedRgb").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var warper: RgbWarpToEvent? = null
    private val warperLoaded = AtomicBoolean(false)  // load() 完成（K/D/R/T 都在）
    private val mapsReady = AtomicBoolean(false)     // buildMaps 完成（mapX/mapY 可用）

    /** 事件画面 bitmap，size = EW × EH。USB 线程写像素，UI tick 刷到 ImageView。 */
    private lateinit var eventBitmap: Bitmap
    private val eventPixels = IntArray(EW * EH)

    /**
     * RGB warp 三槽位 bitmap 池（零分配，避免每帧 3.5MB native bitmap alloc → 110MB/s GC 压力）
     * 任意时刻：writeSlot 给 warp 写，pendingSlot 等 UI 取，displaySlot 给 ImageView 显示。
     * 三个 index 在 rgbLock 下互不相等（pendingSlot 可为 -1 = 无 pending）。
     */
    private val rgbLock = Any()
    private lateinit var rgbPool: Array<Bitmap>
    private var writeSlot = 0
    private var pendingSlot = -1
    private var displaySlot = 1

    /** 后台用：复用的源 Mat / dst Mat */
    private var srcMatReuse: Mat? = null
    private var dstMatReuse: Mat? = null
    private val warpingNow = AtomicBoolean(false)

    // ViewTreeObserver listeners 必须存 ref，否则 onDestroyView 没法 remove，Fragment 会泄露
    private val eventLayoutListener = ViewTreeObserver.OnGlobalLayoutListener { applyEventMatrix() }
    private val rgbLayoutListener = ViewTreeObserver.OnGlobalLayoutListener { applyRgbMatrix() }

    /** 第一次拿到 RGB 帧时，根据其尺寸 build maps */
    @Volatile private var firstFrameW = 0
    @Volatile private var firstFrameH = 0

    private val eventListener = EventStreamRepository.EventListener { xyp, _, count ->
        val pix = eventPixels
        var i = 0
        while (i < count) {
            val v = xyp[i]
            val x = v ushr 11
            val y = (v ushr 1) and 0x3FF
            val p = v and 1
            if (x < EW && y < EH) {
                pix[y * EW + x] = if (p == 1) COLOR_ON else COLOR_OFF
            }
            i++
        }
    }

    private val analyzer = ImageAnalysis.Analyzer { image: ImageProxy ->
        try {
            // 第一次拿到帧 → 触发 buildMaps
            if (!mapsReady.get() && warperLoaded.get() &&
                firstFrameW == 0) {
                firstFrameW = image.width
                firstFrameH = image.height
                bgExecutor.execute { buildMapsOnFirstFrame() }
            }

            if (!mapsReady.get()) return@Analyzer  // 还没准备好就丢掉这一帧
            if (!warpingNow.compareAndSet(false, true)) return@Analyzer  // 上一帧还在 warp，跳过这帧

            val bmp = image.toBitmap()
            // 在 analyzer 线程做 warp（图省事；分到 bgExecutor 也行）
            try {
                warpFrameToEventCoords(bmp)
            } finally {
                bmp.recycle()
                warpingNow.set(false)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "analyzer 异常: ${e.message}")
            warpingNow.set(false)
        } finally {
            image.close()
        }
    }

    private fun buildMapsOnFirstFrame() {
        val w = warper ?: return
        val err = w.buildMaps(firstFrameW, firstFrameH, DEPTH_M)
        handler.post {
            if (view == null) return@post
            if (err != null) {
                tvStatus.text = err
                return@post
            }
            tvStatus.text = "warp @ %.2fm  bbox %d×%d".format(
                DEPTH_M, w.eventBbox.width(), w.eventBbox.height())
            applyMatrices()
        }
        mapsReady.set(true)
    }

    /** 把一帧 RGB warp 到事件坐标系，写入池里的 writeSlot，发布为 pendingSlot */
    private fun warpFrameToEventCoords(src: Bitmap) {
        val w = warper ?: return
        val mx = w.mapX ?: return
        val my = w.mapY ?: return

        // 拿 writeSlot 的 bitmap —— 它不是 pending 也不是 display
        val targetIdx = synchronized(rgbLock) { writeSlot }
        val target = rgbPool[targetIdx]

        // src → srcMat（复用）
        val srcMat = srcMatReuse ?: Mat().also { srcMatReuse = it }
        Utils.bitmapToMat(src, srcMat)
        val dstMat = dstMatReuse ?: Mat().also { dstMatReuse = it }

        Imgproc.remap(
            srcMat, dstMat, mx, my,
            Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0, 0.0)
        )
        Utils.matToBitmap(dstMat, target)

        synchronized(rgbLock) {
            // 旧 pending 被新 pending 覆盖 —— 它就是新 write 的备选
            val oldPending = pendingSlot
            pendingSlot = targetIdx
            writeSlot = if (oldPending >= 0) oldPending
                        else (0..2).first { it != targetIdx && it != displaySlot }
        }
    }

    private val uiTicker = object : Runnable {
        override fun run() {
            if (view == null) return
            try {
                // 事件画面
                eventBitmap.setPixels(eventPixels, 0, EW, 0, 0, EW, EH)
                ivEvent.invalidate()
                decayEventPixels()

                // RGB warped 画面：从池里取 pendingSlot 作为新 display
                val newIdx: Int = synchronized(rgbLock) {
                    val p = pendingSlot
                    if (p < 0) -1
                    else {
                        displaySlot = p
                        pendingSlot = -1
                        p
                    }
                }
                if (newIdx >= 0) {
                    ivRgb.setImageBitmap(rgbPool[newIdx])
                }
            } catch (e: Throwable) {
                Log.w(TAG, "tick 异常: ${e.message}")
            }
            handler.postDelayed(this, TICK_MS)
        }
    }

    private fun decayEventPixels() {
        val buf = eventPixels
        var i = 0
        val n = buf.size
        while (i < n) {
            val v = buf[i]
            if (v != 0) {
                val a = (v ushr 24) and 0xFF
                val newA = (a * DECAY_MUL) ushr DECAY_SHIFT
                buf[i] = if (newA < DECAY_CUTOFF) 0 else (newA shl 24) or (v and 0x00FFFFFF)
            }
            i++
        }
    }

    override fun onCreateView(inflater: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        inflater.inflate(R.layout.fragment_aligned_preview, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbarAligned)
            .setNavigationOnClickListener { mainActivity.closeOverlay() }
        panelEvent = view.findViewById(R.id.panelEvent)
        panelRgb   = view.findViewById(R.id.panelRgb)
        ivEvent    = view.findViewById(R.id.ivEvent)
        ivRgb      = view.findViewById(R.id.ivRgb)
        tvStatus   = view.findViewById(R.id.tvStatus)

        eventBitmap = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
        ivEvent.setImageBitmap(eventBitmap)
        rgbPool = Array(3) { Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888) }
        // 初始空白显示槽
        ivRgb.setImageBitmap(rgbPool[displaySlot])

        if (!mainActivity.isConnected) {
            AlertDialog.Builder(requireContext())
                .setTitle("事件相机未连接")
                .setMessage("请先在设置里连接事件相机")
                .setPositiveButton("OK") { _, _ -> mainActivity.closeOverlay() }
                .show()
            return
        }

        bgExecutor.execute {
            val opencvOk = try {
                val cls = Class.forName("org.opencv.android.OpenCVLoader")
                cls.getMethod("initLocal").invoke(null) as? Boolean ?: false
            } catch (e: Throwable) { Log.e(TAG, "opencv load failed", e); false }
            if (!opencvOk) {
                handler.post { showFatal("OpenCV 加载失败") }
                return@execute
            }
            val w = RgbWarpToEvent(requireContext())
            val err = w.load()
            if (err != null) {
                handler.post { showFatal(err) }
                return@execute
            }
            warper = w
            warperLoaded.set(true)
            handler.post { tvStatus.text = "等待 RGB 第一帧…" }
        }

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 201)
        } else {
            startRgbCamera()
        }

        panelEvent.viewTreeObserver.addOnGlobalLayoutListener(eventLayoutListener)
        panelRgb.viewTreeObserver.addOnGlobalLayoutListener(rgbLayoutListener)
    }

    private fun applyMatrices() {
        applyEventMatrix()
        applyRgbMatrix()
    }

    private fun computeCropMatrix(srcW: Int, srcH: Int, bbox: Rect,
                                  viewW: Int, viewH: Int): Matrix? {
        if (srcW <= 0 || srcH <= 0 || viewW <= 0 || viewH <= 0) return null
        if (bbox.width() <= 0 || bbox.height() <= 0) return null
        val bw = bbox.width().toFloat()
        val bh = bbox.height().toFloat()
        val s = min(viewW / bw, viewH / bh)
        val drawnW = bw * s
        val drawnH = bh * s
        val offX = (viewW - drawnW) / 2f
        val offY = (viewH - drawnH) / 2f
        val m = Matrix()
        m.postTranslate(-bbox.left.toFloat(), -bbox.top.toFloat())
        m.postScale(s, s)
        m.postTranslate(offX, offY)
        return m
    }

    private fun applyEventMatrix() {
        val w = warper ?: return
        val m = computeCropMatrix(EW, EH, w.eventBbox, panelEvent.width, panelEvent.height) ?: return
        ivEvent.imageMatrix = m
        ivEvent.invalidate()
    }

    private fun applyRgbMatrix() {
        val w = warper ?: return
        // warp 后的图就是 EW×EH，跟事件画面一样
        val m = computeCropMatrix(EW, EH, w.eventBbox, panelRgb.width, panelRgb.height) ?: return
        ivRgb.imageMatrix = m
        ivRgb.invalidate()
    }

    private fun showFatal(msg: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("无法开启对比预览")
            .setMessage(msg)
            .setPositiveButton("返回") { _, _ -> mainActivity.closeOverlay() }
            .show()
    }

    override fun onStart() {
        super.onStart()
        mainActivity.suspendMainConsumers = true
        mainActivity.eventStreamRepo.addEventListener(eventListener)
        handler.post(uiTicker)
    }

    override fun onStop() {
        super.onStop()
        mainActivity.eventStreamRepo.removeEventListener(eventListener)
        mainActivity.suspendMainConsumers = false
        handler.removeCallbacks(uiTicker)
        java.util.Arrays.fill(eventPixels, 0)
    }

    override fun onRequestPermissionsResult(req: Int, p: Array<String>, r: IntArray) {
        if (req == 201 && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCamera()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { cameraProvider?.unbindAll() }
        // 先关 cameraExecutor 等飞行中的 warp 任务结束，再 recycle bitmap/release Mat
        // 否则 analyzer 还在跑时 setImageBitmap(已 recycle) 会噪音 log（且潜在 setBitmap on recycled）
        runCatching {
            cameraExecutor.shutdown()
            if (!cameraExecutor.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) {
                cameraExecutor.shutdownNow()
            }
        }
        runCatching { panelEvent.viewTreeObserver.removeOnGlobalLayoutListener(eventLayoutListener) }
        runCatching { panelRgb.viewTreeObserver.removeOnGlobalLayoutListener(rgbLayoutListener) }
        ivEvent.setImageDrawable(null)
        ivRgb.setImageDrawable(null)
        eventBitmap.recycle()
        synchronized(rgbLock) {
            for (b in rgbPool) runCatching { b.recycle() }
            pendingSlot = -1
        }
        warper?.release(); warper = null
        warperLoaded.set(false); mapsReady.set(false)
        srcMatReuse?.release(); srcMatReuse = null
        dstMatReuse?.release(); dstMatReuse = null
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { bgExecutor.shutdownNow() }
    }

    private fun startRgbCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val resSel = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(RGB_ANALYSIS_W, RGB_ANALYSIS_H),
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
                tvStatus.text = "RGB 启动失败"
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }
}
