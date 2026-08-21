package com.example.handyevent

import android.graphics.Bitmap
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import org.opencv.video.Video
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * Phase A 视频插帧引擎：纯 RGB + OpenCV Farnebäck 光流（轻量配置），不用事件。
 *
 * 单向版（forward only，A → I(t)）+ pre-render ring：
 *   pushFrame：算一次 Farnebäck flow，然后立刻 backward-warp 出 N 个固定 t 的中间帧到 ring。
 *   lookup(targetTimeNs): UI tick 拿当前墙钟时间在 [tA, tB] 区间的相对位置，从 ring 取一帧。
 *
 * 把每 tick 的 warp 工作（~15ms）干掉了，UI tick 变成纯 setImageBitmap。
 * 真正决定显示帧率上限的是 UI 刷新率（120+ fps 可达），不再是 warp 成本。
 */
class VfiEngine(private val width: Int, private val height: Int, val ringSize: Int = 8) {

    companion object {
        private const val TAG = "VfiEngine"
    }

    // ── 状态（stateLock 保护）─────────────────────────────────────────────
    private val stateLock = Any()

    // 两帧 RGB（BGRA from Utils.bitmapToMat），复用，不每次 alloc
    private var frameA: Mat? = null
    private var frameB: Mat? = null
    private var tAns: Long = 0L
    private var tBns: Long = 0L

    private var grayA: Mat? = null
    private var grayB: Mat? = null

    // flow CV_32FC2：每像素 (dx, dy)，只算 A→B
    private var flowAB: Mat? = null

    /** 是否已经至少有两帧 + 一次 flow */
    @Volatile var ready: Boolean = false
        private set

    // ── 工作 buffer（interpolate 用，复用，不锁）──────────────────────────
    private val mapX = Mat(height, width, CvType.CV_32FC1)
    private val mapY = Mat(height, width, CvType.CV_32FC1)
    private val warpedOut = Mat()
    // Mat → Bitmap 复用 ByteBuffer，避开 Utils.matToBitmap 的 JNI 逐行 + 解 premultiplied
    private val rgbaBytes = ByteArray(width * height * 4)
    private val rgbaBuf: ByteBuffer = ByteBuffer.wrap(rgbaBytes)

    // ── Pre-render ring：pushFrame 完后预渲染 N 个 intermediate，UI tick 只 setImageBitmap ──
    private val ringBitmaps = Array(ringSize) {
        Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    }
    @Volatile private var ringTA: Long = 0L
    @Volatile private var ringTB: Long = 0L
    @Volatile private var ringValid: Boolean = false

    // ── 诊断 ──────────────────────────────────────────────────────────────
    @Volatile var lastFlowMs: Long = 0L
        private set
    @Volatile var lastInterpolateMs: Long = 0L
        private set
    @Volatile var pushCount: Long = 0L
        private set
    @Volatile var interpCount: Long = 0L
        private set

    /**
     * 推入新的一帧。调用方负责线程（建议 ImageAnalysis 单线程 executor）。
     * @param bmp ARGB_8888 bitmap，size 必须是 width × height
     * @param timestampNs 拍到这帧的时刻（最好用 image.imageInfo.timestamp）
     */
    fun pushFrame(bmp: Bitmap, timestampNs: Long) {
        if (bmp.width != width || bmp.height != height) {
            Log.w(TAG, "frame size mismatch: ${bmp.width}×${bmp.height} expected ${width}×${height}")
            return
        }
        val t0 = System.currentTimeMillis()
        try {
            synchronized(stateLock) {
                // 滑窗：A ← B；B ← 新帧
                if (frameB != null) {
                    // 让 frameA 复用之前的 frameB 内存，避免 alloc
                    val oldA = frameA
                    frameA = frameB
                    frameB = oldA ?: Mat()
                    val oldGA = grayA
                    grayA = grayB
                    grayB = oldGA ?: Mat()
                    tAns = tBns
                }
                if (frameB == null) frameB = Mat()
                if (grayB == null) grayB = Mat()

                Utils.bitmapToMat(bmp, frameB)
                Imgproc.cvtColor(frameB, grayB, Imgproc.COLOR_RGBA2GRAY)
                tBns = timestampNs

                if (frameA != null && grayA != null) {
                    if (flowAB == null) flowAB = Mat()
                    val gA = grayA!!
                    val gB = grayB!!
                    Video.calcOpticalFlowFarneback(
                        gA, gB, flowAB,
                        0.5, 2, 11, 2, 5, 1.2, 0
                    )
                    ready = true
                }
            }
            pushCount++
            lastFlowMs = System.currentTimeMillis() - t0

            // Flow 算完后立刻预渲染整个 ring —— bg 一次性工作，UI tick 零成本
            if (ready) prerenderRing()
        } catch (e: Throwable) {
            Log.e(TAG, "pushFrame failed", e)
        }
    }

    /** 用当前 flowAB 预渲染 ring 里 N 个固定 t 的中间帧。在调用 pushFrame 的 bg 线程跑。 */
    private fun prerenderRing() {
        val a: Mat; val fAB: Mat
        val ta: Long; val tb: Long
        synchronized(stateLock) {
            a = frameA ?: return
            fAB = flowAB ?: return
            ta = tAns; tb = tBns
        }
        try {
            Core.split(fAB, flowCh)
            val n = ringSize
            for (j in 0 until n) {
                val t = j.toFloat() / n
                // mapX = xInit - flowX * t
                Core.addWeighted(xInit, 1.0, flowCh[0], -t.toDouble(), 0.0, mapX)
                Core.addWeighted(yInit, 1.0, flowCh[1], -t.toDouble(), 0.0, mapY)
                Imgproc.remap(a, warpedOut, mapX, mapY,
                    Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, Scalar(0.0))
                warpedOut.get(0, 0, rgbaBytes)
                rgbaBuf.rewind()
                ringBitmaps[j].copyPixelsFromBuffer(rgbaBuf)
            }
            ringTA = ta; ringTB = tb
            ringValid = true
        } catch (e: Throwable) {
            Log.w(TAG, "prerenderRing failed: ${e.message}")
        }
    }

    /**
     * UI tick 调：根据当前时刻在 [tA, tB] 的位置返回 ring 中合适的一帧。
     * 不做任何 warp / Mat 操作，零成本。
     */
    fun lookup(targetTimeNs: Long): Bitmap? {
        if (!ringValid) return null
        val ta = ringTA; val tb = ringTB
        val span = (tb - ta).toFloat()
        if (span <= 0f) return ringBitmaps[0]
        val t = ((targetTimeNs - ta).toFloat() / span).coerceIn(0f, 0.999f)
        val idx = (t * ringSize).toInt().coerceIn(0, ringSize - 1)
        return ringBitmaps[idx]
    }

    /**
     * 拿 [targetTimeNs] 时刻的中间帧。
     * @return true 成功（out 已填）；false 还没准备好 / target 越界
     */
    fun interpolate(targetTimeNs: Long, out: Bitmap): Boolean {
        if (!ready) return false
        if (out.width != width || out.height != height) {
            Log.w(TAG, "out size mismatch")
            return false
        }
        val t0 = System.currentTimeMillis()
        try {
            // 单向 snapshot：只要 A 和 flowAB
            val a: Mat; val fAB: Mat
            val ta: Long; val tb: Long
            synchronized(stateLock) {
                a = frameA!!; fAB = flowAB!!
                ta = tAns; tb = tBns
            }
            val span = (tb - ta).toDouble()
            if (span <= 0) return false
            val t = ((targetTimeNs - ta).toDouble() / span).coerceIn(0.0, 1.0).toFloat()

            // 单次 backward warp from A by flowAB × t
            buildBackwardMaps(fAB, t)
            Imgproc.remap(a, warpedOut, mapX, mapY, Imgproc.INTER_LINEAR,
                Core.BORDER_REPLICATE, Scalar(0.0))

            // 快速路径：Mat → ByteArray → Bitmap.copyPixelsFromBuffer，比 Utils.matToBitmap 快 ~6ms
            // warpedOut 是 CV_8UC4 (RGBA)，bitmap ARGB_8888 内存布局一致
            warpedOut.get(0, 0, rgbaBytes)
            rgbaBuf.rewind()
            out.copyPixelsFromBuffer(rgbaBuf)
            interpCount++
            lastInterpolateMs = System.currentTimeMillis() - t0
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "interpolate failed", e)
            return false
        }
    }

    /**
     * 构 backward warp 的 map：mapX[y,x] = x - flow.x × scale，mapY 同理。
     * flow 是 CV_32FC2，拆成两个 CV_32FC1 channel 处理。
     */
    private val flowCh = ArrayList<Mat>(2).apply {
        add(Mat()); add(Mat())
    }
    private val xCoords = Mat()
    private val yCoords = Mat()
    private val xInit = Mat(height, width, CvType.CV_32FC1)
    private val yInit = Mat(height, width, CvType.CV_32FC1)
    private var coordsInited = false

    private fun buildBackwardMaps(flow: Mat, scale: Float) {
        // 初始化网格坐标（一次性）
        if (!coordsInited) {
            val xArr = FloatArray(width * height)
            val yArr = FloatArray(width * height)
            for (y in 0 until height) for (x in 0 until width) {
                xArr[y * width + x] = x.toFloat()
                yArr[y * width + x] = y.toFloat()
            }
            xInit.put(0, 0, xArr)
            yInit.put(0, 0, yArr)
            coordsInited = true
        }

        // 拆 flow 的两个通道
        Core.split(flow, flowCh)
        // mapX = xInit - scale × flow.x   （backward warp）
        Core.addWeighted(xInit, 1.0, flowCh[0], -scale.toDouble(), 0.0, mapX)
        Core.addWeighted(yInit, 1.0, flowCh[1], -scale.toDouble(), 0.0, mapY)
    }

    /** 释放所有 native Mat。Fragment.onDestroyView 调。 */
    fun release() {
        synchronized(stateLock) {
            frameA?.release(); frameA = null
            frameB?.release(); frameB = null
            grayA?.release(); grayA = null
            grayB?.release(); grayB = null
            flowAB?.release(); flowAB = null
            ready = false
            ringValid = false
        }
        mapX.release(); mapY.release()
        warpedOut.release()
        flowCh.forEach { it.release() }; flowCh.clear()
        xCoords.release(); yCoords.release()
        xInit.release(); yInit.release()
        ringBitmaps.forEach { runCatching { it.recycle() } }
    }
}
