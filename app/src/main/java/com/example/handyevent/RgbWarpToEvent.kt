package com.example.handyevent

import android.content.Context
import android.graphics.Rect
import android.util.Log
import org.json.JSONObject
import org.opencv.calib3d.Calib3d
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.MatOfPoint2f
import org.opencv.core.MatOfPoint3f
import org.opencv.core.Point
import java.io.File

/**
 * RGB → 事件相机视角 的 warp 表。
 *
 * 思路：
 *   1) load() 读三个标定 JSON
 *   2) buildMaps(actualRgbW, actualRgbH, depthM) 构建 Imgproc.remap 用的 mapX/mapY
 *      —— 对每个事件像素 (eu, ev)，算"假设深度 d 处该方向"对应的 RGB 像素 (ru, rv)。
 *   3) 上层每帧 RGB 用 Imgproc.remap(srcRgb, dst1280x720, mapX, mapY) → 事件坐标系下的 RGB。
 *   4) eventBbox 是 warp 后 dst 里有效（非黑）像素的范围 = 两个 FOV 在事件坐标系下的交集。
 *
 * RGB 帧分辨率（actualRgbW/H）可能跟标定时的不同；buildMaps 自动做线性缩放。
 */
class RgbWarpToEvent(private val context: Context) {

    companion object {
        const val EW = 1280
        const val EH = 720
        private const val TAG = "RgbWarpToEvent"
    }

    /** Remap 表：mapX[ev, eu] = ru，mapY[ev, eu] = rv（actual RGB 像素坐标）。CV_32FC1，EH×EW。*/
    var mapX: Mat? = null
        private set
    var mapY: Mat? = null
        private set

    /** Warp 后有效像素的 bbox（事件坐标系，1280×720 内）*/
    var eventBbox: Rect = Rect(0, 0, EW, EH)
        private set

    private var eventK: Mat? = null
    private var eventD: MatOfDouble? = null
    private var rgbK: Mat? = null
    private var rgbD: MatOfDouble? = null
    private var rgbW = 0
    private var rgbH = 0
    private var R: Mat? = null
    private var T: Mat? = null

    fun load(): String? {
        val dir = File(context.filesDir, "calibration")
        val evFile = File(dir, "event_intrinsic.json")
        val rgbFile = File(dir, "rgb_intrinsic.json")
        val stereoFile = File(dir, "event_rgb_stereo.json")
        if (!evFile.exists())     return "缺 event_intrinsic.json（先做 ① 事件内参标定）"
        if (!rgbFile.exists())    return "缺 rgb_intrinsic.json（先做 ② RGB 内参标定）"
        if (!stereoFile.exists()) return "缺 event_rgb_stereo.json（先做 ③ 联合标定）"
        return try {
            loadEventIntrinsic(evFile)
            loadRgbIntrinsic(rgbFile)
            loadStereo(stereoFile)
            null
        } catch (e: Throwable) {
            Log.e(TAG, "标定 JSON 加载失败", e)
            "标定文件损坏：${e.message}"
        }
    }

    /**
     * 构建针对实际 RGB 帧分辨率的 remap 表。
     */
    fun buildMaps(actualRgbW: Int, actualRgbH: Int, depthM: Double): String? {
        val ek = eventK; val ed = eventD; val rk = rgbK; val rd = rgbD
        val r = R; val t = T
        if (ek == null || ed == null || rk == null || rd == null || r == null || t == null) {
            return "未 load()"
        }
        require(depthM > 0)
        // 所有 native Mat 都用 try/finally 包，异常路径也能 release（防 native 堆漏）
        val ptsRaw = MatOfPoint2f()
        val ptsNorm = MatOfPoint2f()
        val obj3d = Mat(EW * EH, 1, CvType.CV_32FC3)
        val rvec = Mat()
        val out2f = MatOfPoint2f()
        try {
            val n = EW * EH
            val pts = arrayOfNulls<Point>(n)
            var idx = 0
            for (y in 0 until EH) {
                val yy = y + 0.5
                for (x in 0 until EW) {
                    pts[idx++] = Point(x + 0.5, yy)
                }
            }
            @Suppress("UNCHECKED_CAST")
            ptsRaw.fromArray(*(pts as Array<Point>))

            Calib3d.undistortPoints(ptsRaw, ptsNorm, ek, ed)
            val normArr = FloatArray(n * 2)
            ptsNorm.get(0, 0, normArr)

            val obj3dData = FloatArray(n * 3)
            val df = depthM.toFloat()
            for (i in 0 until n) {
                obj3dData[i * 3 + 0] = normArr[i * 2 + 0] * df
                obj3dData[i * 3 + 1] = normArr[i * 2 + 1] * df
                obj3dData[i * 3 + 2] = df
            }
            obj3d.put(0, 0, obj3dData)

            Calib3d.Rodrigues(r, rvec)
            Calib3d.projectPoints(MatOfPoint3f(obj3d), rvec, t, rk, rd, out2f)
            val outArr = FloatArray(n * 2)
            out2f.get(0, 0, outArr)

            val sx = actualRgbW.toFloat() / rgbW
            val sy = actualRgbH.toFloat() / rgbH
            val mxArr = FloatArray(n)
            val myArr = FloatArray(n)
            var minX = Int.MAX_VALUE; var minY = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE; var maxY = Int.MIN_VALUE
            for (i in 0 until n) {
                val ru = outArr[i * 2 + 0] * sx
                val rv = outArr[i * 2 + 1] * sy
                if (ru.isNaN() || rv.isNaN() ||
                    ru < 0 || ru >= actualRgbW || rv < 0 || rv >= actualRgbH) {
                    mxArr[i] = -1f
                    myArr[i] = -1f
                } else {
                    mxArr[i] = ru
                    myArr[i] = rv
                    val ex = i % EW
                    val ey = i / EW
                    if (ex < minX) minX = ex
                    if (ey < minY) minY = ey
                    if (ex > maxX) maxX = ex
                    if (ey > maxY) maxY = ey
                }
            }

            mapX?.release(); mapY?.release()
            val mx = Mat(EH, EW, CvType.CV_32FC1); mx.put(0, 0, mxArr); mapX = mx
            val my = Mat(EH, EW, CvType.CV_32FC1); my.put(0, 0, myArr); mapY = my

            eventBbox = if (minX == Int.MAX_VALUE) Rect(0, 0, 0, 0)
                        else Rect(minX, minY, maxX + 1, maxY + 1)

            Log.i(TAG, "remap maps built: actual_rgb=${actualRgbW}x${actualRgbH} " +
                    "(calib=${rgbW}x${rgbH}) depth=${depthM}m eventBbox=$eventBbox")
            return if (eventBbox.width() <= 8 || eventBbox.height() <= 8)
                "warp 后有效区域太小（标定差 / 深度不合理）：${eventBbox.width()}×${eventBbox.height()}"
            else null
        } catch (e: Throwable) {
            Log.e(TAG, "buildMaps 失败", e)
            return "warp 表构建失败：${e.message}"
        } finally {
            ptsRaw.release(); ptsNorm.release()
            obj3d.release(); rvec.release(); out2f.release()
        }
    }

    private fun loadEventIntrinsic(file: File) {
        val j = JSONObject(file.readText())
        val fx = j.getDouble("fx"); val fy = j.getDouble("fy")
        val cx = j.getDouble("cx"); val cy = j.getDouble("cy")
        val d = j.getJSONArray("distortion")
        eventK = makeK(fx, fy, cx, cy)
        eventD = MatOfDouble(d.getDouble(0), d.getDouble(1), d.getDouble(2), d.getDouble(3), d.getDouble(4))
    }

    private fun loadRgbIntrinsic(file: File) {
        val j = JSONObject(file.readText())
        val fx = j.getDouble("fx"); val fy = j.getDouble("fy")
        val cx = j.getDouble("cx"); val cy = j.getDouble("cy")
        val d = j.getJSONArray("distortion")
        rgbK = makeK(fx, fy, cx, cy)
        rgbD = MatOfDouble(d.getDouble(0), d.getDouble(1), d.getDouble(2), d.getDouble(3), d.getDouble(4))
        rgbW = j.optInt("rgb_w", 0)
        rgbH = j.optInt("rgb_h", 0)
        require(rgbW > 0 && rgbH > 0) { "rgb_intrinsic.json 缺 rgb_w/rgb_h" }
    }

    private fun loadStereo(file: File) {
        val j = JSONObject(file.readText())
        val rArr = j.getJSONArray("rotation")
        val tArr = j.getJSONArray("translation_m")
        val rData = DoubleArray(9) { rArr.getDouble(it) }
        R = Mat(3, 3, CvType.CV_64F).apply { put(0, 0, *rData) }
        val tData = DoubleArray(3) { tArr.getDouble(it) }
        T = Mat(3, 1, CvType.CV_64F).apply { put(0, 0, *tData) }
    }

    private fun makeK(fx: Double, fy: Double, cx: Double, cy: Double): Mat =
        Mat(3, 3, CvType.CV_64F).apply {
            put(0, 0, fx); put(0, 1, 0.0); put(0, 2, cx)
            put(1, 0, 0.0); put(1, 1, fy); put(1, 2, cy)
            put(2, 0, 0.0); put(2, 1, 0.0); put(2, 2, 1.0)
        }

    fun release() {
        mapX?.release(); mapY?.release()
        eventK?.release(); eventD?.release()
        rgbK?.release(); rgbD?.release()
        R?.release(); T?.release()
        mapX = null; mapY = null
        eventK = null; eventD = null; rgbK = null; rgbD = null
        R = null; T = null
    }
}
