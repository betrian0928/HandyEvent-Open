package com.example.handyevent

import android.util.Log
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc

/**
 * 事件相机时间面光流引擎（B0 离线 VFI 用）。
 *
 * 原理：
 *   每个像素维护"最近一次事件的相对时间戳" → time-surface T(x, y)
 *   对 T 做 Sobel → ∇T = (gx, gy)
 *   速度场（每像素 px/μs）：v = ∇T / ||∇T||²
 *     - 物理意义：T 在运动方向上越大代表越晚被事件触发；梯度方向 = 运动方向，幅度反比于速度
 *     - ||∇T||² 太小（梯度噪声）→ flow = 0（不可信区域）
 *
 * 单位：T 是 μs，输出 flow 是 px / μs。乘以窗口 μs 数即得"该窗口内位移"。
 *
 * 使用：
 *   val eng = EventFlowEngine(W, H)
 *   eng.reset()
 *   eng.addEvents(xyp, ts, count)   // 多次调
 *   val flow = eng.computeFlow()   // CV_32FC2 (vx, vy) per px / μs
 *
 * 非线程安全。调用方负责单线程使用。
 */
class EventFlowEngine(val width: Int, val height: Int) {

    companion object {
        private const val TAG = "EventFlowEngine"
        /** ||∇T||² 小于此值的像素 flow 直接置 0（避免除零爆炸） */
        private const val MIN_GRAD_MAG2 = 1e-3
        /** Gaussian blur 平滑 time-surface，去高频噪声（事件抖动） */
        private const val BLUR_KSIZE = 5
        private const val BLUR_SIGMA = 1.5
    }

    /** Time-surface 数据：IntArray (μs) 比 Mat per-pixel put 快两个数量级 */
    private val tsArr = IntArray(width * height)

    // 工作 Mat（reuse，不每次 alloc）
    private val tsMat   = Mat(height, width, CvType.CV_32SC1)
    private val tsFloat = Mat(height, width, CvType.CV_32FC1)
    private val gradX   = Mat()
    private val gradY   = Mat()
    private val gx2     = Mat()
    private val gy2     = Mat()
    private val gradMag2 = Mat()
    private val flowX   = Mat()
    private val flowY   = Mat()
    private val flowXY  = Mat()  // CV_32FC2 输出
    // 噪声抑制工作区（类字段复用、release 释放）
    private val mask8   = Mat()
    private val mask32  = Mat()
    private val maskDen = Mat()
    private val mfX     = Mat()
    private val mfY     = Mat()

    /** 当前窗口的"零时刻"（μs），用于把绝对事件时间戳折算成相对值 */
    private var tsBaseUs: Long = 0L

    /** 累积事件数（用于诊断 / 判断是否有足够信号） */
    var eventCount: Long = 0L
        private set

    /** 清空 time-surface，开始新一段窗口。tsBase = 这段窗口起点（绝对 μs）*/
    fun reset(tsBaseUs: Long) {
        java.util.Arrays.fill(tsArr, 0)
        this.tsBaseUs = tsBaseUs
        eventCount = 0L
    }

    /**
     * 添加一批事件到 time-surface。
     * @param xyp 打包的事件位置 + 极性
     * @param ts 事件绝对时间戳（必须跟 [reset] 的 tsBaseUs 在同一时间基；
     *           推荐统一用"host μs"，调用方负责把相机内部 μs 转过来）
     * @param count 有效条目数
     * @param tsEndAbsUs 时间窗口上限（绝对）。超过此值的事件不进 time-surface。默认无限。
     */
    fun addEvents(xyp: IntArray, ts: IntArray, count: Int, tsEndAbsUs: Long = Long.MAX_VALUE) {
        val W = width
        val H = height
        val base = tsBaseUs
        var i = 0
        while (i < count) {
            val v = xyp[i]
            val x = v ushr 11
            val y = (v ushr 1) and 0x3FF
            if (x < W && y < H) {
                val absTs = ts[i].toLong()
                if (absTs in base..tsEndAbsUs) {
                    tsArr[y * W + x] = (absTs - base).toInt()
                }
            }
            i++
        }
        eventCount += count
    }

    /**
     * 由当前 time-surface 算 flow。
     * @return flowXY 共享引用（CV_32FC2）—— 下次 computeFlow 会覆盖，调用方要立即用 / clone
     */
    fun computeFlow(): Mat {
        // 1. IntArray → Mat → Float Mat（一次性，不每像素 put）
        tsMat.put(0, 0, tsArr)
        tsMat.convertTo(tsFloat, CvType.CV_32FC1)

        // 2a. 在模糊前按邻域密度清除孤立事件；3×3 内至少两个事件像素才保留。
        Core.compare(tsMat, Scalar(0.0), mask8, Core.CMP_GT)
        mask8.convertTo(mask32, CvType.CV_32FC1, 1.0 / 255.0)
        Imgproc.boxFilter(mask32, maskDen, -1, Size(3.0, 3.0))   // 邻域事件密度（归一化均值）
        Imgproc.threshold(maskDen, maskDen, 0.17, 1.0, Imgproc.THRESH_BINARY)  // ≥2/9 保留
        Core.multiply(tsFloat, maskDen, tsFloat)

        // 2. 平滑（去事件抖动）
        Imgproc.GaussianBlur(
            tsFloat, tsFloat,
            Size(BLUR_KSIZE.toDouble(), BLUR_KSIZE.toDouble()),
            BLUR_SIGMA
        )

        // 3. Sobel 梯度；scale=1/8 归一化 ksize=3 的核响应。
        Imgproc.Sobel(tsFloat, gradX, CvType.CV_32F, 1, 0, 3, 0.125, 0.0)
        Imgproc.Sobel(tsFloat, gradY, CvType.CV_32F, 0, 1, 3, 0.125, 0.0)

        // 4. ||∇T||² = gx² + gy²，clamp 下限避免除零
        Core.multiply(gradX, gradX, gx2)
        Core.multiply(gradY, gradY, gy2)
        Core.add(gx2, gy2, gradMag2)
        // OpenCV 没直接的 element-wise max with scalar；用 threshold + add 实现 max(gradMag2, MIN)
        // 简化：直接给 gradMag2 加一个小常数（避免除零）。等效于 ||∇T||² + ε
        Core.add(gradMag2, Scalar(MIN_GRAD_MAG2), gradMag2)

        // 5. flow = ∇T / ||∇T||²  （element-wise division）
        Core.divide(gradX, gradMag2, flowX)
        Core.divide(gradY, gradMag2, flowY)

        // 5b. 3×3 中值滤波杀残余离群矢量（时间面已去噪，这里只是轻量收尾）
        Imgproc.medianBlur(flowX, mfX, 3)
        Imgproc.medianBlur(flowY, mfY, 3)

        // 6. 合并成 CV_32FC2
        Core.merge(listOf(mfX, mfY), flowXY)

        return flowXY
    }

    /** 释放所有 native Mat */
    fun release() {
        tsMat.release()
        tsFloat.release()
        gradX.release(); gradY.release()
        gx2.release(); gy2.release(); gradMag2.release()
        flowX.release(); flowY.release()
        mask8.release(); mask32.release(); maskDen.release(); mfX.release(); mfY.release()
        flowXY.release()
    }
}
