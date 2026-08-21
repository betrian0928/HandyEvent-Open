package com.example.handyevent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import java.io.File

/**
 * B0 离线 VFI 处理器：把"1 秒事件 + RGB"加工成"16 倍慢动作 MP4"。
 *
 * 工作在事件坐标系（1280×720）。流程：
 *   1) RgbWarpToEvent 把每张 RGB 搬到事件坐标系
 *   2) 对每对相邻 RGB (Aᵢ, Aᵢ₊₁)：
 *      a) EventFlowEngine 用 [tᵢ, tᵢ₊₁] 内的事件构 time-surface → 算 flow
 *      b) 对 N=16 个 t = j/16 (j=0..15)，backward warp Aᵢ by flow * t * windowDuration_μs
 *      c) 写进输出帧列表
 *   3) Mp4Encoder 把所有帧编成 MP4
 *
 * 不做：phase correlation 微对齐（先看效果再说）、双向 warp（单向先 ship）
 */
class VfiOfflineProcessor(
    private val context: Context,
    private val warper: RgbWarpToEvent,
    private val intermediatesPerPair: Int = 16
) {

    companion object {
        private const val TAG = "VfiOfflineProcessor"
        const val EW = 1280
        const val EH = 720
    }

    /** 一条事件批：xyp / ts 是从 EventStreamRepository.EventListener 拿到的 */
    data class EventBatch(val xyp: IntArray, val ts: IntArray, val count: Int)

    /** 一帧 RGB + 时间戳（μs，跟事件时间戳同基准） */
    data class RgbFrame(val bmp: Bitmap, val tsUs: Long)

    /** 处理进度回调（0.0 - 1.0） */
    var onProgress: ((Float, String) -> Unit)? = null

    /**
     * 同步处理。在工作线程调用，可能耗时几秒到几十秒。
     * @return 输出 MP4 文件，失败抛 Exception
     */
    fun process(
        rgbFrames: List<RgbFrame>,
        events: List<EventBatch>,
        outFile: File
    ): File {
        require(rgbFrames.size >= 2) { "至少需要 2 张 RGB 帧" }

        // 0. 改成流式：不再 upfront warp 全部 RGB 占 ~110MB
        // 只维护 (prev, cur) 两张 warped bitmap，处理完一对就 recycle prev
        report(0.05f, "准备流式处理 ${rgbFrames.size} 张 RGB")

        // 1. 初始化 engines
        val flowEng = EventFlowEngine(EW, EH)
        val pairCount = rgbFrames.size - 1
        val totalFrames = pairCount * intermediatesPerPair

        // 2. 输出 MP4，目标播放 30fps（240 帧 = 8 秒、480 帧 = 16 秒慢动作）
        val enc = Mp4Encoder(outFile, EW, EH, fps = 30, bitrate = 8_000_000)
        enc.start()

        // 复用 Mat（每对清掉，每帧 warp 进同一个）
        val aMat = Mat()
        val intermediateMat = Mat()
        val mapX = Mat(EH, EW, CvType.CV_32FC1)
        val mapY = Mat(EH, EW, CvType.CV_32FC1)
        val xInit = Mat(EH, EW, CvType.CV_32FC1)
        val yInit = Mat(EH, EW, CvType.CV_32FC1)
        // 初始化网格 (xInit[y, x] = x, yInit[y, x] = y)
        val n = EW * EH
        val xArr = FloatArray(n); val yArr = FloatArray(n)
        for (y in 0 until EH) for (x in 0 until EW) {
            xArr[y * EW + x] = x.toFloat()
            yArr[y * EW + x] = y.toFloat()
        }
        xInit.put(0, 0, xArr); yInit.put(0, 0, yArr)
        val flowChs = ArrayList<Mat>(2).apply { add(Mat()); add(Mat()) }
        val outBmp = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
        // 三栏对比帧：上 = 原始 warped（每 8 帧重复一张）、中 = 插帧、下 = 差分热力图。
        // 指示灯亮 = 该栏本帧画面真的变了（原始栏 8 帧亮一次；插帧栏常亮才说明 flow 在干活）
        val compositeBmp = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
        val compositeCanvas = Canvas(compositeBmp)
        val srcRect = Rect(0, 0, EW, EH)
        val panelH = EH / 3
        val topDst = Rect(0, 0, EW, panelH)
        val bottomDst = Rect(0, panelH, EW, panelH * 2)
        val diffDst = Rect(0, panelH * 2, EW, EH)
        val labelPaint = Paint().apply {
            color = Color.YELLOW; textSize = 36f; isAntiAlias = true
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
        }
        val ledOnPaint = Paint().apply { color = Color.GREEN; isAntiAlias = true }
        val ledOffPaint = Paint().apply { color = Color.DKGRAY; isAntiAlias = true }
        // 差分热力图工作区（复用）
        val diffMat = Mat(); val diffGray = Mat(); val diffAmp = Mat(); val diffColor = Mat()
        val prevInterp = Mat()   // 上一帧插帧结果，做相邻帧差分
        val diffBmp = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)

        // 流式 warp：维护 prevWarped 复用
        var prevWarped: Bitmap? = null
        var prevTs: Long = 0L
        // 全帧 dump → externalFilesDir 下，PC 用 USB MTP 直接拷
        // 路径：/sdcard/Android/data/<pkg>/files/slowmo_dumps/<session_name>/{orig,interp}/
        val sessionName = outFile.parentFile.name
        val publicBase = File(context.getExternalFilesDir(null),
            "slowmo_dumps/$sessionName").apply { mkdirs() }
        val origDir = File(publicBase, "orig").apply { mkdirs() }
        val interpDir = File(publicBase, "interp").apply { mkdirs() }
        val flowDir = File(publicBase, "flow").apply { mkdirs() }
        val diffDir = File(publicBase, "diff").apply { mkdirs() }
        Log.i(TAG, "orig dump: ${origDir.absolutePath}")
        Log.i(TAG, "interp dump: ${interpDir.absolutePath}")
        Log.i(TAG, "flow dump: ${flowDir.absolutePath}")
        Log.i(TAG, "diff dump: ${diffDir.absolutePath}")
        var origIdx = 0
        var interpIdx = 0
        try {
            // 3. 遍历每对 RGB（流式）
            var frameIdx = 0
            for (i in 0 until pairCount) {
                // 第一次：先 warp 第 0 张
                if (prevWarped == null) {
                    val w0 = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
                    warpRgbToEventCoords(rgbFrames[0].bmp, w0)
                    prevWarped = w0
                    prevTs = rgbFrames[0].tsUs
                    // dump 第 0 张 orig
                    runCatching {
                        File(origDir, "orig_%03d.png".format(origIdx++)).outputStream().use {
                            w0.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                    }
                }
                // warp 下一张到事件坐标系
                val curWarped = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
                warpRgbToEventCoords(rgbFrames[i + 1].bmp, curWarped)
                val tA = prevTs
                val tB = rgbFrames[i + 1].tsUs
                val span = (tB - tA).coerceAtLeast(1L)

                // 3a. 用窗口 [tA, tB] 内的事件构 time-surface
                //     event.ts 和 RGB.tsUs 都是 "host μs from recordStart"，可直接比
                flowEng.reset(tA)
                for (batch in events) {
                    flowEng.addEvents(batch.xyp, batch.ts, batch.count, tsEndAbsUs = tB)
                }
                val flow = flowEng.computeFlow()   // CV_32FC2，单位 px/μs

                // 3b. 准备 A 帧 Mat（用 prevWarped）
                Utils.bitmapToMat(prevWarped, aMat)

                // 3c. 拆 flow 通道，给每个 t 构 map + warp
                Core.split(flow, flowChs)
                val flowX = flowChs[0]   // CV_32FC1, px/μs
                val flowY = flowChs[1]

                // ── 诊断：events 落窗口数 + flow 极值 + 一张 magnitude PNG ──
                run {
                    var inWin = 0
                    for (b in events) {
                        for (k in 0 until b.count) {
                            val t = b.ts[k].toLong()
                            if (t in tA..tB) inWin++
                        }
                    }
                    val mmX = Core.minMaxLoc(flowX)
                    val mmY = Core.minMaxLoc(flowY)
                    Log.i(TAG, ("pair %d [tA=%d tB=%d span=%d] in_window=%d " +
                        "flowX=[%.3e..%.3e] flowY=[%.3e..%.3e]").format(
                        i, tA, tB, span, inWin,
                        mmX.minVal, mmX.maxVal, mmY.minVal, mmY.maxVal))
                    // dump flow magnitude grayscale PNG（放大 1e5 让微小 flow 可见）
                    runCatching {
                        val mag = Mat(); Core.magnitude(flowX, flowY, mag)
                        Core.multiply(mag, Scalar(1e5), mag)
                        val mag8u = Mat(); mag.convertTo(mag8u, CvType.CV_8UC1)
                        val flowBmp = Bitmap.createBitmap(EW, EH, Bitmap.Config.ARGB_8888)
                        Utils.matToBitmap(mag8u, flowBmp)
                        File(flowDir, "flow_p%03d.png".format(i)).outputStream().use {
                            flowBmp.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                        flowBmp.recycle(); mag.release(); mag8u.release()
                    }
                }

                for (j in 0 until intermediatesPerPair) {
                    val t = j.toFloat() / intermediatesPerPair  // [0, 1)
                    val scale = (t * span).toDouble()  // 该时刻的位移 = flow * (t * span_μs)

                    // backward warp: dst[y, x] = src[y - dy, x - dx]
                    // mapX = xInit - scale * flowX
                    Core.addWeighted(xInit, 1.0, flowX, -scale, 0.0, mapX)
                    Core.addWeighted(yInit, 1.0, flowY, -scale, 0.0, mapY)

                    Imgproc.remap(
                        aMat, intermediateMat, mapX, mapY,
                        Imgproc.INTER_LINEAR, Core.BORDER_REPLICATE, Scalar(0.0)
                    )
                    Utils.matToBitmap(intermediateMat, outBmp)

                    // 帧间差分热力图：|本帧 − 上一帧|。运动边缘恒定发光 = 插帧每帧都在动；
                    // 熄灭的段落 = flow 没干活。不能用 |插帧−冻结A|：那个在每对 j=0 归零，
                    // 8 帧周期的亮度锯齿看起来就是闪烁
                    if (prevInterp.empty()) intermediateMat.copyTo(prevInterp)
                    Core.absdiff(intermediateMat, prevInterp, diffMat)
                    intermediateMat.copyTo(prevInterp)
                    Imgproc.cvtColor(diffMat, diffGray, Imgproc.COLOR_RGBA2GRAY)
                    val meanDiff = Core.mean(diffGray).`val`[0]
                    diffGray.convertTo(diffAmp, CvType.CV_8UC1, 3.0)  // Sobel 归一化后步长恢复正常，×3 即可
                    Imgproc.applyColorMap(diffAmp, diffColor, Imgproc.COLORMAP_JET)
                    Imgproc.cvtColor(diffColor, diffColor, Imgproc.COLOR_BGR2RGBA)
                    Utils.matToBitmap(diffColor, diffBmp)

                    // 三栏合成 + 更新指示灯 + 帧计数
                    compositeCanvas.drawBitmap(prevWarped, srcRect, topDst, null)
                    compositeCanvas.drawBitmap(outBmp, srcRect, bottomDst, null)
                    compositeCanvas.drawBitmap(diffBmp, srcRect, diffDst, null)
                    compositeCanvas.drawCircle(32f, 28f, 12f, if (j == 0) ledOnPaint else ledOffPaint)
                    compositeCanvas.drawText("原始 30fps  #%d".format(i), 56f, 40f, labelPaint)
                    compositeCanvas.drawCircle(32f, panelH + 28f, 12f, if (meanDiff > 0.2) ledOnPaint else ledOffPaint)
                    compositeCanvas.drawText("插帧 ${intermediatesPerPair}x  #%d".format(interpIdx), 56f, panelH + 40f, labelPaint)
                    compositeCanvas.drawText("帧间变化 |Δ帧|  mean=%.2f".format(meanDiff), 56f, panelH * 2 + 40f, labelPaint)
                    enc.encodeFrame(compositeBmp)

                    // 全帧 dump 插帧序列 + 帧间差分热力图（同号对应）
                    runCatching {
                        File(diffDir, "diff_%03d.png".format(interpIdx)).outputStream().use {
                            diffBmp.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                    }
                    runCatching {
                        File(interpDir, "interp_%03d.png".format(interpIdx++)).outputStream().use {
                            outBmp.compress(Bitmap.CompressFormat.PNG, 90, it)
                        }
                    }

                    frameIdx++
                    if (frameIdx % 8 == 0) {
                        val p = 0.10f + 0.85f * (frameIdx.toFloat() / totalFrames)
                        report(p, "编码 $frameIdx / $totalFrames 帧")
                    }
                }

                // dump 这对的 "B 帧"（即 curWarped）作为下一对的 orig
                runCatching {
                    File(origDir, "orig_%03d.png".format(origIdx++)).outputStream().use {
                        curWarped.compress(Bitmap.CompressFormat.PNG, 90, it)
                    }
                }
                // 流式推进：recycle prev、curWarped 变 prev
                prevWarped?.recycle()
                prevWarped = curWarped
                prevTs = tB
            }
            Log.i(TAG, "dump 完成：orig=$origIdx 张，interp=$interpIdx 张")

            report(0.97f, "结束编码 / 收尾")
            enc.finish()
            report(1.00f, "完成")
        } finally {
            // 清理
            aMat.release(); intermediateMat.release()
            mapX.release(); mapY.release()
            xInit.release(); yInit.release()
            flowChs.forEach { it.release() }
            diffMat.release(); diffGray.release(); diffAmp.release(); diffColor.release()
            prevInterp.release()
            diffBmp.recycle()
            outBmp.recycle()
            compositeBmp.recycle()
            prevWarped?.recycle()  // 最后一个 prev
            flowEng.release()
        }

        return outFile
    }

    /** 把 RGB bitmap 通过 warper 的 mapX/mapY warp 到事件坐标系 */
    private fun warpRgbToEventCoords(src: Bitmap, dst: Bitmap) {
        val mx = warper.mapX ?: error("warper.mapX 未就绪，先调 buildMaps")
        val my = warper.mapY ?: error("warper.mapY 未就绪")
        val srcMat = Mat()
        val dstMat = Mat()
        try {
            Utils.bitmapToMat(src, srcMat)
            Imgproc.remap(srcMat, dstMat, mx, my,
                Imgproc.INTER_LINEAR, Core.BORDER_CONSTANT, Scalar(0.0, 0.0, 0.0, 0.0))
            Utils.matToBitmap(dstMat, dst)
        } finally {
            srcMat.release(); dstMat.release()
        }
    }

    private fun report(p: Float, msg: String) {
        Log.i(TAG, "[${"%.0f".format(p * 100)}%] $msg")
        onProgress?.invoke(p, msg)
    }
}
