package com.example.handyevent

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.CharucoBoard
import org.opencv.objdetect.CharucoDetector
import org.opencv.objdetect.Objdetect
import java.io.File

/**
 * 双相机标定核心逻辑。所有 OpenCV 调用都在这里。
 * 对外接口只用基本类型（FloatArray, ByteArray, Bitmap），
 * 这样 fragment 不直接依赖 OpenCV 类型，类加载更安全。
 */
class CalibrationManager(private val context: Context) {

    companion object {
        const val EVENT_W = 1280
        const val EVENT_H = 720
        const val PATTERN_COLS = 9
        const val PATTERN_ROWS = 6
        const val SQUARE_SIZE_M = 0.030
        const val MIN_PAIRS = 12
        const val TARGET_PAIRS = 30
        const val MAX_RMS_ERROR = 2.0
        const val ACCUM_WINDOW_US = 100_000L  // 100ms：纯事件标定配合 20Hz 闪烁约覆盖 2 个周期
        private const val BLINK_MIN_EVENTS_PER_POLARITY = 1f
        private const val OUTLIER_SIGMA = 2.0
        private const val MAX_OUTLIER_PASSES = 3

        // ── Charuco 参数 — 必须跟 tools/generate_charuco.py 保持一致 ─────
        const val CHARUCO_SQUARES_X = 5
        const val CHARUCO_SQUARES_Y = 7
        const val CHARUCO_SQUARE_LEN = 0.04f  // 40mm
        const val CHARUCO_MARKER_LEN = 0.03f  // 30mm
        const val CHARUCO_TOTAL_CORNERS = (CHARUCO_SQUARES_X - 1) * (CHARUCO_SQUARES_Y - 1)  // 24
        const val CHARUCO_MIN_CORNERS_PER_CAPTURE = 8   // 24 中至少看到 1/3 才入库
        private const val TAG = "CalibrationManager"
    }

    private data class PosePair(
        val eventCorners: MatOfPoint2f,
        val rgbCorners: MatOfPoint2f
    )

    private val capturedPairs = mutableListOf<PosePair>()
    private val patternSize = Size(PATTERN_COLS.toDouble(), PATTERN_ROWS.toDouble())

    // 棋盘格 3D 模板（每对一样）
    private val objectPointsTemplate: List<Point3> = (0 until PATTERN_ROWS).flatMap { r ->
        (0 until PATTERN_COLS).map { c ->
            Point3(c * SQUARE_SIZE_M, r * SQUARE_SIZE_M, 0.0)
        }
    }

    // ── 事件累积（双缓冲：USB 写 front，snapshot 线程读 back）─────────
    // 关键：避免 USB 线程在快照时分配 7MB 内存，否则 GC 会 STW 阻塞 USB 通信
    private var onCounts     = FloatArray(EVENT_W * EVENT_H)
    private var offCounts    = FloatArray(EVENT_W * EVENT_H)
    private var onCountsBack = FloatArray(EVENT_W * EVENT_H)
    private var offCountsBack = FloatArray(EVENT_W * EVENT_H)
    // 复用 ByteArray 避免每次快照分配 900KB
    private val byteBufReuse = ByteArray(EVENT_W * EVENT_H)
    private var windowStartUs = -1L
    @Volatile private var accumWindowUs = ACCUM_WINDOW_US

    /** 调整累积窗口（μs）。即时生效，下次到达新阈值时翻页。 */
    fun setAccumWindowUs(us: Long) { accumWindowUs = us.coerceIn(20_000L, 1_000_000L) }
    @Volatile private var lastEventMat: Mat? = null
    @Volatile var snapshotVersion = 0L     // 每次新快照 +1，UI 可据此判断是否需要刷新
        private set
    private val accLock = Any()

    // 快照处理放专用后台线程，USB 线程不阻塞
    private val snapshotExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "CalibSnapshot").apply { priority = Thread.NORM_PRIORITY - 1 }
        }
    private val snapshotInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // CLAHE 是 native handle，复用单例，shutdown 时释放
    @Volatile private var sharedClahe: org.opencv.imgproc.CLAHE? = null
    private val claheLock = Any()   // 防懒初始化竞态双创建（双创建 = 一个 native handle 泄漏）

    fun shutdown() {
        snapshotExecutor.shutdownNow()
        synchronized(accLock) {
            lastEventMat?.release()
            lastEventMat = null
        }
        // 释放所有捕获组 + thumbnail (native Mat + native bitmap)
        runCatching { reset() }
        runCatching { resetEventOnly() }
        runCatching { resetCharuco() }
        runCatching { resetRgbCharuco() }
        runCatching { resetStereo() }
        // 释放加载的内参 Mat
        runCatching { loadedEventK?.release(); loadedEventK = null }
        runCatching { loadedEventD?.release(); loadedEventD = null }
        runCatching { loadedRgbK?.release(); loadedRgbK = null }
        runCatching { loadedRgbD?.release(); loadedRgbD = null }
        runCatching { sharedClahe?.collectGarbage(); sharedClahe = null }
    }

    fun feedEvents(xypBuf: IntArray, tsBuf: IntArray, count: Int) {
        if (count == 0) return
        // 设计目标：USB 线程零分配，最小持锁。
        // 双缓冲：USB 写 front (onCounts/offCounts)，触发快照时把 front/back 整体互换，
        // 然后清 front（即旧 back）。snapshot 线程持有 back 直到处理完。
        var triggerSnapshot = false
        synchronized(accLock) {
            var maxTs = 0L
            for (i in 0 until count) {
                val xyp = xypBuf[i]
                val x = xyp ushr 11
                val y = (xyp ushr 1) and 0x3FF
                val ts = tsBuf[i].toLong() and 0xFFFFFFFFL
                if (ts > maxTs) maxTs = ts
                if (x >= EVENT_W || y >= EVENT_H) continue
                val idx = y * EVENT_W + x
                if (xyp and 1 == 1) onCounts[idx] += 1f else offCounts[idx] += 1f
            }
            if (windowStartUs < 0) windowStartUs = maxTs
            if (maxTs - windowStartUs >= accumWindowUs) {
                // 只有上一帧 snapshot 处理完了才换缓冲，否则丢这一窗
                // （back buffer 仍被 snapshot 线程持有时，不能动）
                if (snapshotInFlight.compareAndSet(false, true)) {
                    // 交换前后台 — 仅交换引用，O(1)，无分配
                    val tmpOn = onCounts;  onCounts  = onCountsBack;  onCountsBack  = tmpOn
                    val tmpOff = offCounts; offCounts = offCountsBack; offCountsBack = tmpOff
                    // 旧 back 现在变成新 front — 必须清零（持锁内做，但 fill 比 copyOf 快得多）
                    java.util.Arrays.fill(onCounts, 0f)
                    java.util.Arrays.fill(offCounts, 0f)
                    windowStartUs = maxTs
                    triggerSnapshot = true
                } else {
                    // 背压：上一帧 snapshot 还没好，丢弃本窗，原地清零
                    java.util.Arrays.fill(onCounts, 0f)
                    java.util.Arrays.fill(offCounts, 0f)
                    windowStartUs = maxTs
                }
            }
        }
        if (triggerSnapshot) {
            // back buffer 现在被 snapshot 线程"借用"，直到它把 snapshotInFlight 置回 false
            snapshotExecutor.execute {
                try { snapshotFromBack() }
                catch (e: Throwable) { Log.e(TAG, "snapshotFromBack crashed", e) }
                finally { snapshotInFlight.set(false) }
            }
        }
    }

    /** 在 snapshot 线程：从 back buffer 读累积数据，做 OpenCV 处理。零分配（除 OpenCV Mat）。 */
    private fun snapshotFromBack() {
        val onArr = onCountsBack
        val offArr = offCountsBack

        // 闪烁像素必须在同一个累积窗内同时出现 ON/OFF 极性。输出二值图，
        // 避免单向运动边缘和大部分背景噪声进入后续 Charuco 检测。
        lastEventDensity = CalibrationQuality.buildBlinkingMask(
            onArr,
            offArr,
            byteBufReuse,
            BLINK_MIN_EVENTS_PER_POLARITY
        )

        val raw = Mat(EVENT_H, EVENT_W, CvType.CV_8UC1)
        var smoothed: Mat? = Mat()
        try {
            raw.put(0, 0, byteBufReuse)
            Imgproc.medianBlur(raw, smoothed, 3)

            val transferred = smoothed!!
            smoothed = null
            synchronized(accLock) {
                lastEventMat?.release()
                lastEventMat = transferred
                snapshotVersion++
            }
        } finally {
            raw.release()
            smoothed?.release()
        }
    }

    @Volatile var lastEventDensity: Long = 0    // 非零像素数，<5000 通常意味着运动不足

    fun getEventSnapshotBitmap(): Bitmap? {
        val mat = synchronized(accLock) { lastEventMat } ?: return null
        return try {
            val rgba = Mat()
            Imgproc.cvtColor(mat, rgba, Imgproc.COLOR_GRAY2RGBA)
            val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            rgba.release()
            bmp
        } catch (e: Throwable) { null }
    }

    /**
     * 把当前 OpenCV 处理用的灰度图填到给定 Bitmap（reuse，避免 GC）
     * @param target 必须已分配，大小可以小于 EVENT_W×EVENT_H
     */
    fun fillDebugBitmap(target: Bitmap): Boolean {
        val mat = synchronized(accLock) { lastEventMat?.clone() } ?: return false
        val resized = Mat()
        val rgba = Mat()
        return try {
            if (mat.cols() != target.width || mat.rows() != target.height) {
                Imgproc.resize(mat, resized, Size(target.width.toDouble(), target.height.toDouble()))
            } else {
                mat.copyTo(resized)
            }
            Imgproc.cvtColor(resized, rgba, Imgproc.COLOR_GRAY2RGBA)
            Utils.matToBitmap(rgba, target)
            true
        } catch (e: Throwable) {
            false
        } finally {
            mat.release()
            resized.release()
            rgba.release()
        }
    }

    // ── 角点检测（多策略）────────────────────────────────────────────────

    /** 上次成功使用的策略名（UI 反馈用） */
    @Volatile var lastStrategy: String = "none"
        private set

    private enum class Strategy(val displayName: String) {
        RAW("raw"),                 // 直接拿灰度图
        EQUALIZED("hist-eq"),       // 全局直方图均衡
        CLAHE("CLAHE"),             // 限制对比度的局部均衡，应对亮度不均
        ADAPTIVE_BIN("adaptive"),   // 自适应阈值二值化
        OTSU_BIN("otsu"),           // OTSU 二值化 + 形态学闭运算
        INVERTED("invert");         // 反色，处理颜色被反转的情况
    }

    /**
     * 多策略角点检测。按顺序尝试不同预处理直到 findChessboardCorners 成功。
     * 找到角点后用原灰度图做亚像素精化（不用预处理后的图，避免精度损失）。
     */
    private fun detectChessboard(gray: Mat): MatOfPoint2f? {
        val baseFlags = Calib3d.CALIB_CB_ADAPTIVE_THRESH or
                        Calib3d.CALIB_CB_NORMALIZE_IMAGE or
                        Calib3d.CALIB_CB_FAST_CHECK

        for (s in Strategy.values()) {
            val input = preprocess(gray, s) ?: continue
            val corners = MatOfPoint2f()
            val found = try {
                Calib3d.findChessboardCorners(input, patternSize, corners, baseFlags)
            } catch (e: Throwable) { false }
            if (input !== gray) input.release()
            if (found) {
                try {
                    val criteria = TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 30, 0.01)
                    Imgproc.cornerSubPix(gray, corners, Size(11.0, 11.0), Size(-1.0, -1.0), criteria)
                } catch (_: Throwable) { /* ignore subpix failure */ }
                lastStrategy = s.displayName
                return corners
            }
            corners.release()
        }
        lastStrategy = "fail"
        return null
    }

    private fun preprocess(gray: Mat, strategy: Strategy): Mat? = try {
        when (strategy) {
            Strategy.RAW -> gray
            Strategy.EQUALIZED -> Mat().also { Imgproc.equalizeHist(gray, it) }
            Strategy.CLAHE -> {
                // CLAHE 是 native handle，每次 new 不释放会泄漏。复用单例，创建加锁防竞态。
                val clahe = synchronized(claheLock) {
                    sharedClahe ?: Imgproc.createCLAHE(3.0, Size(8.0, 8.0))
                        .also { sharedClahe = it }
                }
                Mat().also { clahe.apply(gray, it) }
            }
            Strategy.ADAPTIVE_BIN -> Mat().also {
                Imgproc.adaptiveThreshold(
                    gray, it, 255.0,
                    Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
                    Imgproc.THRESH_BINARY, 31, 5.0
                )
            }
            Strategy.OTSU_BIN -> {
                val bin = Mat()
                Imgproc.threshold(gray, bin, 0.0, 255.0,
                    Imgproc.THRESH_BINARY or Imgproc.THRESH_OTSU)
                val kernel = Imgproc.getStructuringElement(Imgproc.MORPH_RECT, Size(3.0, 3.0))
                Imgproc.morphologyEx(bin, bin, Imgproc.MORPH_CLOSE, kernel)
                kernel.release()
                bin
            }
            Strategy.INVERTED -> Mat().also { Core.bitwise_not(gray, it) }
        }
    } catch (e: Throwable) { null }

    /** 从灰度字节流（如 Y 通道）做角点检测，返回扁平 [x0,y0,x1,y1,...] */
    fun detectCornersInGrayBytes(yBytes: ByteArray, w: Int, h: Int): FloatArray? {
        if (yBytes.size < w * h) return null
        var mat: Mat? = null
        var corners: org.opencv.core.MatOfPoint2f? = null
        return try {
            mat = Mat(h, w, CvType.CV_8UC1)
            mat.put(0, 0, yBytes)
            corners = detectChessboard(mat)
            if (corners == null) null else matOfPointToFlat(corners)
        } catch (e: Throwable) { null }
        finally {
            mat?.release()
            corners?.release()
        }
    }

    /** 在最近的事件累积帧上检测角点 */
    fun detectCornersInEvent(): FloatArray? {
        // 必须 clone：snapshot 线程随时可能 release lastEventMat（snapshotFromBack），
        // 在锁外直接用共享引用是 native use-after-free（同 probeEventDetection 的模式）
        val mat = synchronized(accLock) { lastEventMat?.clone() } ?: return null
        return try {
            val corners = detectChessboard(mat)
            if (corners == null) null
            else {
                val flat = matOfPointToFlat(corners)
                corners.release()
                flat
            }
        } catch (e: Throwable) { null }
        finally { mat.release() }
    }

    private fun matOfPointToFlat(corners: MatOfPoint2f): FloatArray {
        val pts = corners.toArray()
        val out = FloatArray(pts.size * 2)
        for (i in pts.indices) {
            out[i * 2]     = pts[i].x.toFloat()
            out[i * 2 + 1] = pts[i].y.toFloat()
        }
        return out
    }

    // ── 事件单相机采集（独立于 stereo 流程）─────────────────────────────

    private data class EventCapture(
        val corners: MatOfPoint2f,
        val thumbnail: Bitmap   // 160×90 缩略图，UI 显示用
    )

    private val capturedEventOnly = mutableListOf<EventCapture>()

    fun eventOnlyCount() = capturedEventOnly.size

    /** UI 显示用：每帧的检测结果（是否成功 + 当前角点扁平数组 + 策略名）*/
    data class LiveDetection(
        val success: Boolean,
        val corners: FloatArray?,   // 扁平 [x0,y0,x1,y1,...]，单位事件像素
        val strategy: String,
        val cornerCount: Int,
        val eventDensity: Long
    )

    /** 在当前事件累积帧上跑一次检测，返回结果但不入库 */
    fun probeEventDetection(): LiveDetection {
        val mat = synchronized(accLock) { lastEventMat?.clone() }
            ?: return LiveDetection(false, null, "no-frame", 0, 0L)
        return try {
            val corners = detectChessboard(mat)
            if (corners == null) {
                LiveDetection(false, null, lastStrategy, 0, lastEventDensity)
            } else {
                val flat = matOfPointToFlat(corners)
                corners.release()
                LiveDetection(true, flat, lastStrategy, flat.size / 2, lastEventDensity)
            }
        } finally { mat.release() }
    }

    /**
     * 把当前事件帧角点保存到事件单相机采集列表。
     * @return true=成功 + 与现有姿态不重复
     */
    fun tryCaptureEventOnly(): Boolean {
        val mat = synchronized(accLock) { lastEventMat?.clone() } ?: return false
        val corners = detectChessboard(mat)
        if (corners == null) { mat.release(); return false }

        if (isTooSimilarEventOnly(corners)) {
            corners.release(); mat.release(); return false
        }

        // 生成缩略图（160×90，画上角点）
        val thumb = renderThumbnailWithCorners(mat, corners, 160, 90)
        mat.release()

        capturedEventOnly.add(EventCapture(corners, thumb))
        return true
    }

    private fun isTooSimilarEventOnly(newCorners: MatOfPoint2f): Boolean {
        val center = computeCenter(newCorners)
        for (c in capturedEventOnly) {
            val old = computeCenter(c.corners)
            val dx = center.x - old.x
            val dy = center.y - old.y
            if (Math.sqrt(dx * dx + dy * dy) < 40.0) return true
        }
        return false
    }

    private fun renderThumbnailWithCorners(
        gray: Mat, corners: MatOfPoint2f, tw: Int, th: Int
    ): Bitmap {
        val resized = Mat()
        Imgproc.resize(gray, resized, Size(tw.toDouble(), th.toDouble()))
        val rgba = Mat()
        Imgproc.cvtColor(resized, rgba, Imgproc.COLOR_GRAY2RGBA)
        // 把角点等比例缩放后画上去
        val sx = tw.toDouble() / EVENT_W
        val sy = th.toDouble() / EVENT_H
        for (p in corners.toArray()) {
            Imgproc.circle(rgba, Point(p.x * sx, p.y * sy), 1, Scalar(0.0, 255.0, 100.0, 255.0), -1)
        }
        val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
        Utils.matToBitmap(rgba, bmp)
        resized.release(); rgba.release()
        return bmp
    }

    fun getEventOnlyThumbnail(idx: Int): Bitmap? =
        capturedEventOnly.getOrNull(idx)?.thumbnail

    fun removeEventOnlyCapture(idx: Int) {
        if (idx in capturedEventOnly.indices) {
            val c = capturedEventOnly.removeAt(idx)
            c.corners.release()
            c.thumbnail.recycle()
        }
    }

    fun resetEventOnly() {
        for (c in capturedEventOnly) {
            c.corners.release()
            c.thumbnail.recycle()
        }
        capturedEventOnly.clear()
    }

    /**
     * 事件相机单相机内参求解。
     * @return [rms, fx, fy, cx, cy, k1, k2, p1, p2, k3] 共 10 个 double，或 null
     */
    fun solveEventIntrinsic(): DoubleArray? {
        if (capturedEventOnly.size < MIN_PAIRS) return null

        val objList = capturedEventOnly.map {
            MatOfPoint3f().apply { fromList(objectPointsTemplate) }
        }
        val imgList = capturedEventOnly.map { it.corners }

        val K = Mat(); val D = Mat()
        val rvecs = mutableListOf<Mat>()
        val tvecs = mutableListOf<Mat>()

        return try {
            val rms = Calib3d.calibrateCamera(
                objList, imgList,
                Size(EVENT_W.toDouble(), EVENT_H.toDouble()),
                K, D, rvecs, tvecs
            )
            val k = DoubleArray(9); K.get(0, 0, k)
            val d = DoubleArray(5)
            // distortion 可能少于 5 个，按实际大小拷
            val dRows = D.rows() * D.cols()
            val dRaw = DoubleArray(dRows); D.get(0, 0, dRaw)
            for (i in 0 until minOf(5, dRows)) d[i] = dRaw[i]

            val out = DoubleArray(10).apply {
                this[0] = rms
                this[1] = k[0]   // fx
                this[2] = k[4]   // fy
                this[3] = k[2]   // cx
                this[4] = k[5]   // cy
                this[5] = d[0]   // k1
                this[6] = d[1]   // k2
                this[7] = d[2]   // p1
                this[8] = d[3]   // p2
                this[9] = d[4]   // k3
            }
            lastEventIntrinsic = out
            lastEventIntrinsicSource = EventIntrinsicSource.CLASSIC_CHESSBOARD
            lastCharucoSolveReport = null
            out
        } catch (e: Throwable) {
            null
        } finally {
            objList.forEach { it.release() }
            K.release(); D.release()
            rvecs.forEach { it.release() }
            tvecs.forEach { it.release() }
        }
    }

    private enum class EventIntrinsicSource { CLASSIC_CHESSBOARD, CHARUCO }

    private data class CharucoSolveReport(
        val totalViewCount: Int,
        val usedCaptureIndices: IntArray,
        val rejectedCaptureIndices: IntArray,
        val perViewRmsErrors: DoubleArray
    )

    @Volatile private var lastEventIntrinsic: DoubleArray? = null
    @Volatile private var lastEventIntrinsicSource: EventIntrinsicSource? = null
    @Volatile private var lastCharucoSolveReport: CharucoSolveReport? = null
    @Volatile var lastSolveError: String? = null   // null = 成功；非空 = 用户可读的失败原因
        private set

    val lastCharucoInlierCount: Int
        get() = lastCharucoSolveReport?.usedCaptureIndices?.size ?: 0
    val lastCharucoRejectedCount: Int
        get() = lastCharucoSolveReport?.rejectedCaptureIndices?.size ?: 0

    fun saveEventIntrinsics(context: Context, profileName: String = "event_intrinsic") {
        val r = lastEventIntrinsic ?: return
        val source = lastEventIntrinsicSource
        val charucoReport = lastCharucoSolveReport
        val dir = File(context.filesDir, "calibration").apply { mkdirs() }
        val json = JSONObject().apply {
            put("type", "event_intrinsic")
            put("rms_error_px", r[0])
            put("fx", r[1]); put("fy", r[2])
            put("cx", r[3]); put("cy", r[4])
            put("distortion", JSONArray().apply {
                put(r[5]); put(r[6]); put(r[7]); put(r[8]); put(r[9])
            })
            put("event_w", EVENT_W)
            put("event_h", EVENT_H)
            if (source == EventIntrinsicSource.CHARUCO) {
                put("pattern_type", "charuco")
                put("dictionary", "DICT_4X4_50")
                put("pattern_squares_x", CHARUCO_SQUARES_X)
                put("pattern_squares_y", CHARUCO_SQUARES_Y)
                put("pattern_cols", CHARUCO_SQUARES_X - 1)
                put("pattern_rows", CHARUCO_SQUARES_Y - 1)
                put("square_size_m", CHARUCO_SQUARE_LEN.toDouble())
                put("marker_size_m", CHARUCO_MARKER_LEN.toDouble())
                put("num_poses_total", charucoReport?.totalViewCount ?: capturedCharuco.size)
                put("num_poses", charucoReport?.usedCaptureIndices?.size ?: capturedCharuco.size)
                put("outlier_rule", "per_view_rms_mean_plus_${OUTLIER_SIGMA.toInt()}_std")
                charucoReport?.let { report ->
                    put("used_pose_indices", JSONArray().apply {
                        report.usedCaptureIndices.forEach { put(it + 1) }
                    })
                    put("rejected_pose_indices", JSONArray().apply {
                        report.rejectedCaptureIndices.forEach { put(it + 1) }
                    })
                    put("per_view_rms_error_px", JSONArray().apply {
                        report.perViewRmsErrors.forEach { put(it) }
                    })
                }
            } else {
                put("pattern_type", "chessboard")
                put("pattern_cols", PATTERN_COLS)
                put("pattern_rows", PATTERN_ROWS)
                put("square_size_m", SQUARE_SIZE_M)
                put("num_poses", capturedEventOnly.size)
            }
            put("timestamp", System.currentTimeMillis())
        }
        File(dir, "$profileName.json").writeText(json.toString(2))
    }

    // ── 事件相机内参（从 JSON 加载，用于 stereo 标定）────────────────────

    private var loadedEventK: Mat? = null
    private var loadedEventD: MatOfDouble? = null

    /** stereo 标定前调用：从 event_intrinsic.json 读出已经求好的事件内参 */
    fun loadEventIntrinsicFromJson(context: Context, profileName: String = "event_intrinsic"): Boolean {
        val file = File(File(context.filesDir, "calibration"), "$profileName.json")
        if (!file.exists()) return false
        return try {
            val json = JSONObject(file.readText())
            val fx = json.getDouble("fx"); val fy = json.getDouble("fy")
            val cx = json.getDouble("cx"); val cy = json.getDouble("cy")
            val dist = json.getJSONArray("distortion")
            loadedEventK?.release()
            loadedEventD?.release()
            loadedEventK = makeK(fx, fy, cx, cy)
            loadedEventD = MatOfDouble(
                dist.getDouble(0), dist.getDouble(1),
                dist.getDouble(2), dist.getDouble(3), dist.getDouble(4)
            )
            true
        } catch (e: Throwable) {
            Log.e(TAG, "loadEventIntrinsicFromJson failed", e)
            false
        }
    }

    val hasLoadedEventIntrinsic: Boolean get() = loadedEventK != null

    private var loadedRgbK: Mat? = null
    private var loadedRgbD: MatOfDouble? = null
    private var loadedRgbW: Int = 0
    private var loadedRgbH: Int = 0

    fun loadRgbIntrinsicFromJson(context: Context, profileName: String = "rgb_intrinsic"): Boolean {
        val file = File(File(context.filesDir, "calibration"), "$profileName.json")
        if (!file.exists()) return false
        return try {
            val json = JSONObject(file.readText())
            val fx = json.getDouble("fx"); val fy = json.getDouble("fy")
            val cx = json.getDouble("cx"); val cy = json.getDouble("cy")
            val dist = json.getJSONArray("distortion")
            loadedRgbK?.release()
            loadedRgbD?.release()
            loadedRgbK = makeK(fx, fy, cx, cy)
            loadedRgbD = MatOfDouble(
                dist.getDouble(0), dist.getDouble(1),
                dist.getDouble(2), dist.getDouble(3), dist.getDouble(4)
            )
            loadedRgbW = json.optInt("rgb_w", 0)
            loadedRgbH = json.optInt("rgb_h", 0)
            true
        } catch (e: Throwable) {
            Log.e(TAG, "loadRgbIntrinsicFromJson failed", e)
            false
        }
    }

    val hasLoadedRgbIntrinsic: Boolean get() = loadedRgbK != null
    val loadedRgbSize: Pair<Int, Int>? get() =
        if (loadedRgbW > 0 && loadedRgbH > 0) Pair(loadedRgbW, loadedRgbH) else null

    // ── Charuco 事件单相机标定 ──────────────────────────────────────────

    private data class CharucoCapture(
        val charucoCorners: Mat,  // Nx2 float32
        val charucoIds: Mat,      // Nx1 int32
        val thumbnail: Bitmap,
        val poseSignature: CalibrationQuality.PoseSignature
    )

    private val capturedCharuco = mutableListOf<CharucoCapture>()

    // 懒初始化 — 让 manager 构造在 OpenCV 没初始化时也能不崩
    private val arucoDict by lazy {
        Objdetect.getPredefinedDictionary(Objdetect.DICT_4X4_50)
    }
    private val charucoBoard by lazy {
        CharucoBoard(
            Size(CHARUCO_SQUARES_X.toDouble(), CHARUCO_SQUARES_Y.toDouble()),
            CHARUCO_SQUARE_LEN, CHARUCO_MARKER_LEN, arucoDict
        )
    }
    private val charucoDetector by lazy { CharucoDetector(charucoBoard) }

    fun charucoCount() = capturedCharuco.size

    /** Charuco 单帧探测结果 */
    data class CharucoDetection(
        val success: Boolean,
        val cornersFlat: FloatArray?,   // 扁平 [x0,y0,x1,y1,...]，N 个角点
        val ids: IntArray?,             // 对应的 charuco corner ids（用于 UI 提示哪些找到了）
        val cornerCount: Int,
        val markerCount: Int,           // 仅作 UI 反馈用
        val eventDensity: Long
    )

    fun probeCharucoDetection(): CharucoDetection {
        val snap = synchronized(accLock) { lastEventMat?.clone() }
            ?: return CharucoDetection(false, null, null, 0, 0, 0L)
        val corners = Mat()
        val ids = Mat()
        val markerCorners = java.util.ArrayList<Mat>()
        val markerIds = Mat()
        try {
            try {
                charucoDetector.detectBoard(snap, corners, ids, markerCorners, markerIds)
            } catch (e: Throwable) {
                Log.w(TAG, "detectBoard failed: ${e.message}")
                return CharucoDetection(false, null, null, 0, 0, lastEventDensity)
            }
            val n = corners.rows()
            val nMarkers = markerIds.rows()
            if (n < 4) {
                return CharucoDetection(false, null, null, n, nMarkers, lastEventDensity)
            }
            val flat = FloatArray(n * 2)
            corners.get(0, 0, flat)
            val idArr = IntArray(n)
            ids.get(0, 0, idArr)
            return CharucoDetection(true, flat, idArr, n, nMarkers, lastEventDensity)
        } catch (e: Throwable) {
            Log.e(TAG, "probeCharucoDetection failed", e)
            return CharucoDetection(false, null, null, 0, 0, lastEventDensity)
        } finally {
            // 单一释放点：无论走哪条路径，所有原生 Mat 都释放
            snap.release()
            corners.release()
            ids.release()
            markerIds.release()
            markerCorners.forEach { it.release() }
        }
    }

    /** 尝试把当前帧的 Charuco 检测结果入库。最少需要 [CHARUCO_MIN_CORNERS_PER_CAPTURE] 个角点。 */
    fun tryCaptureCharuco(): Boolean {
        val snap = synchronized(accLock) { lastEventMat?.clone() } ?: return false
        val corners = Mat()
        val ids = Mat()
        val markerCorners = java.util.ArrayList<Mat>()
        val markerIds = Mat()
        // 成功入库后 corners/ids 所有权移交给 CharucoCapture；其它情况都释放。
        var keepCornersIds = false
        try {
            try {
                charucoDetector.detectBoard(snap, corners, ids, markerCorners, markerIds)
            } catch (e: Throwable) {
                Log.w(TAG, "detectBoard in capture failed: ${e.message}")
                return false
            }
            val n = corners.rows()
            if (n < CHARUCO_MIN_CORNERS_PER_CAPTURE) return false
            val cornersFlat = FloatArray(n * 2)
            corners.get(0, 0, cornersFlat)
            val poseSignature = CalibrationQuality.poseSignature(cornersFlat) ?: return false
            if (isCharucoTooSimilar(poseSignature)) return false

            val thumb = renderCharucoThumbnail(snap, corners, 160, 90)
            capturedCharuco.add(CharucoCapture(corners, ids, thumb, poseSignature))
            keepCornersIds = true
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "tryCaptureCharuco failed", e)
            return false
        } finally {
            snap.release()
            markerIds.release()
            markerCorners.forEach { it.release() }
            if (!keepCornersIds) {
                corners.release()
                ids.release()
            }
        }
    }

    private fun isCharucoTooSimilar(newPose: CalibrationQuality.PoseSignature): Boolean =
        capturedCharuco.any { capture ->
            CalibrationQuality.isNearDuplicate(
                newPose,
                capture.poseSignature,
                imageDiagonal = Math.hypot(EVENT_W.toDouble(), EVENT_H.toDouble())
            )
        }

    private fun charucoCenter(corners: Mat): Point {
        val n = corners.rows()
        if (n == 0) return Point(0.0, 0.0)
        val data = FloatArray(n * 2)
        corners.get(0, 0, data)
        var sx = 0.0; var sy = 0.0
        for (i in 0 until n) { sx += data[i * 2]; sy += data[i * 2 + 1] }
        return Point(sx / n, sy / n)
    }

    private fun renderCharucoThumbnail(gray: Mat, corners: Mat, tw: Int, th: Int): Bitmap {
        val resized = Mat()
        val rgba = Mat()
        try {
            Imgproc.resize(gray, resized, Size(tw.toDouble(), th.toDouble()))
            Imgproc.cvtColor(resized, rgba, Imgproc.COLOR_GRAY2RGBA)
            val sx = tw.toDouble() / EVENT_W
            val sy = th.toDouble() / EVENT_H
            val n = corners.rows()
            if (n > 0) {
                val data = FloatArray(n * 2)
                corners.get(0, 0, data)
                for (i in 0 until n) {
                    Imgproc.circle(
                        rgba,
                        Point(data[i * 2] * sx, data[i * 2 + 1] * sy),
                        1, Scalar(0.0, 220.0, 80.0, 255.0), -1
                    )
                }
            }
            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            return bmp
        } finally {
            resized.release()
            rgba.release()
        }
    }

    fun getCharucoThumbnail(idx: Int): Bitmap? = capturedCharuco.getOrNull(idx)?.thumbnail

    fun removeCharucoCapture(idx: Int) {
        if (idx in capturedCharuco.indices) {
            val c = capturedCharuco.removeAt(idx)
            c.charucoCorners.release()
            c.charucoIds.release()
            c.thumbnail.recycle()
        }
    }

    fun resetCharuco() {
        for (c in capturedCharuco) {
            c.charucoCorners.release()
            c.charucoIds.release()
            c.thumbnail.recycle()
        }
        capturedCharuco.clear()
        lastCharucoSolveReport = null
        if (lastEventIntrinsicSource == EventIntrinsicSource.CHARUCO) {
            lastEventIntrinsic = null
            lastEventIntrinsicSource = null
        }
    }

    // ── Charuco RGB 单相机标定（结构跟 event 单标平行，但数据从 RGB 帧来）──

    private data class CharucoRgbCapture(
        val corners: Mat,        // Nx2 float32
        val ids: Mat,            // Nx1 int32
        val thumbnail: Bitmap,
        val width: Int, val height: Int
    )

    private val capturedRgbCharuco = mutableListOf<CharucoRgbCapture>()

    fun rgbCharucoCount() = capturedRgbCharuco.size
    fun getRgbCharucoThumbnail(idx: Int): Bitmap? =
        capturedRgbCharuco.getOrNull(idx)?.thumbnail
    fun removeRgbCharucoCapture(idx: Int) {
        if (idx in capturedRgbCharuco.indices) {
            val c = capturedRgbCharuco.removeAt(idx)
            c.corners.release(); c.ids.release(); c.thumbnail.recycle()
        }
    }
    fun resetRgbCharuco() {
        for (c in capturedRgbCharuco) {
            c.corners.release(); c.ids.release(); c.thumbnail.recycle()
        }
        capturedRgbCharuco.clear()
    }

    /** 单帧 RGB 探测，UI 用 */
    fun probeRgbCharuco(yBytes: ByteArray, w: Int, h: Int): CharucoDetection {
        if (yBytes.size < w * h) return CharucoDetection(false, null, null, 0, 0, 0L)
        val mat = Mat(h, w, CvType.CV_8UC1)
        val corners = Mat(); val ids = Mat()
        val mc = java.util.ArrayList<Mat>(); val mi = Mat()
        try {
            mat.put(0, 0, yBytes)
            try { charucoDetector.detectBoard(mat, corners, ids, mc, mi) }
            catch (e: Throwable) {
                Log.w(TAG, "rgb probe detectBoard failed: ${e.message}")
                return CharucoDetection(false, null, null, 0, 0, 0L)
            }
            val n = corners.rows()
            val nMarkers = mi.rows()
            if (n < 4) return CharucoDetection(false, null, null, n, nMarkers, 0L)
            val flat = FloatArray(n * 2); corners.get(0, 0, flat)
            val idArr = IntArray(n); ids.get(0, 0, idArr)
            return CharucoDetection(true, flat, idArr, n, nMarkers, 0L)
        } finally {
            mat.release(); corners.release(); ids.release(); mi.release()
            mc.forEach { it.release() }
        }
    }

    fun tryCaptureRgbCharuco(yBytes: ByteArray, w: Int, h: Int): Boolean {
        if (yBytes.size < w * h) return false
        val mat = Mat(h, w, CvType.CV_8UC1)
        val corners = Mat(); val ids = Mat()
        val mc = java.util.ArrayList<Mat>(); val mi = Mat()
        var keep = false
        try {
            mat.put(0, 0, yBytes)
            try { charucoDetector.detectBoard(mat, corners, ids, mc, mi) }
            catch (e: Throwable) {
                Log.e(TAG, "rgb capture detectBoard failed", e); return false
            }
            val n = corners.rows()
            if (n < CHARUCO_MIN_CORNERS_PER_CAPTURE) return false
            if (isRgbCharucoTooSimilar(corners, w, h)) return false
            val thumb = renderRgbThumbnail(mat, corners, w, h, 160, 90)
            capturedRgbCharuco.add(CharucoRgbCapture(corners, ids, thumb, w, h))
            keep = true
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "tryCaptureRgbCharuco failed", e); return false
        } finally {
            mat.release()
            mi.release(); mc.forEach { it.release() }
            if (!keep) { corners.release(); ids.release() }
        }
    }

    private fun isRgbCharucoTooSimilar(newCorners: Mat, w: Int, h: Int): Boolean {
        val newCenter = charucoCenter(newCorners)
        for (c in capturedRgbCharuco) {
            val old = charucoCenter(c.corners)
            val dx = newCenter.x - old.x; val dy = newCenter.y - old.y
            // 用 RGB 实际尺寸的 5% 作为最小距离阈值
            val thresh = minOf(w, h) * 0.05
            if (Math.sqrt(dx * dx + dy * dy) < thresh) return true
        }
        return false
    }

    private fun renderRgbThumbnail(
        gray: Mat, corners: Mat, w: Int, h: Int, tw: Int, th: Int
    ): Bitmap {
        val resized = Mat()
        val rgba = Mat()
        try {
            Imgproc.resize(gray, resized, Size(tw.toDouble(), th.toDouble()))
            Imgproc.cvtColor(resized, rgba, Imgproc.COLOR_GRAY2RGBA)
            val sx = tw.toDouble() / w; val sy = th.toDouble() / h
            val n = corners.rows()
            if (n > 0) {
                val data = FloatArray(n * 2); corners.get(0, 0, data)
                for (i in 0 until n) {
                    Imgproc.circle(
                        rgba,
                        Point(data[i * 2] * sx, data[i * 2 + 1] * sy),
                        1, Scalar(0.0, 220.0, 80.0, 255.0), -1
                    )
                }
            }
            val bmp = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888)
            Utils.matToBitmap(rgba, bmp)
            return bmp
        } finally {
            resized.release(); rgba.release()
        }
    }

    /**
     * 解 RGB 内参（基于 capturedRgbCharuco）。
     * @return [rms, fx, fy, cx, cy, k1, k2, p1, p2, k3]
     */
    fun solveRgbIntrinsic(w: Int, h: Int): DoubleArray? {
        lastSolveError = null
        if (capturedRgbCharuco.size < MIN_PAIRS) {
            lastSolveError = "采集数不足：${capturedRgbCharuco.size}/$MIN_PAIRS"
            return null
        }
        val objList = mutableListOf<Mat>()
        val imgList = mutableListOf<Mat>()
        for (c in capturedRgbCharuco) {
            val (obj, img) = buildCharucoObjImg(c.corners, c.ids) ?: continue
            objList.add(obj); imgList.add(img)
        }
        if (objList.size < MIN_PAIRS) {
            lastSolveError = "有效姿态不足：${objList.size}/${capturedRgbCharuco.size}"
            objList.forEach { it.release() }
            imgList.forEach { it.release() }
            return null
        }

        val K = Mat(); val D = Mat()
        val rvecs = mutableListOf<Mat>()
        val tvecs = mutableListOf<Mat>()
        return try {
            val rms = Calib3d.calibrateCamera(
                objList, imgList, Size(w.toDouble(), h.toDouble()),
                K, D, rvecs, tvecs
            )
            if (rms.isNaN() || rms.isInfinite()) {
                lastSolveError = "数值不稳定（NaN）"; return null
            }
            if (rms > 5.0) {
                lastSolveError = "RMS=%.2fpx 过大".format(rms); return null
            }
            val k = DoubleArray(9); K.get(0, 0, k)
            val d = DoubleArray(5)
            val dRows = D.rows() * D.cols()
            val dRaw = DoubleArray(dRows); D.get(0, 0, dRaw)
            for (i in 0 until minOf(5, dRows)) d[i] = dRaw[i]
            val out = DoubleArray(10).apply {
                this[0] = rms
                this[1] = k[0]; this[2] = k[4]
                this[3] = k[2]; this[4] = k[5]
                this[5] = d[0]; this[6] = d[1]
                this[7] = d[2]; this[8] = d[3]
                this[9] = d[4]
            }
            lastRgbIntrinsic = out
            lastRgbIntrinsicSize = Pair(w, h)
            out
        } catch (e: Throwable) {
            Log.e(TAG, "solveRgbIntrinsic threw", e)
            lastSolveError = "OpenCV 错误: ${e.message}"
            null
        } finally {
            objList.forEach { it.release() }
            imgList.forEach { it.release() }
            K.release(); D.release()
            rvecs.forEach { it.release() }
            tvecs.forEach { it.release() }
        }
    }

    @Volatile private var lastRgbIntrinsic: DoubleArray? = null
    @Volatile private var lastRgbIntrinsicSize: Pair<Int, Int>? = null

    fun saveRgbIntrinsics(context: Context, profileName: String = "rgb_intrinsic") {
        val r = lastRgbIntrinsic ?: return
        val size = lastRgbIntrinsicSize ?: return
        val dir = File(context.filesDir, "calibration").apply { mkdirs() }
        val json = JSONObject().apply {
            put("type", "rgb_intrinsic")
            put("rms_error_px", r[0])
            put("fx", r[1]); put("fy", r[2])
            put("cx", r[3]); put("cy", r[4])
            put("distortion", JSONArray().apply {
                put(r[5]); put(r[6]); put(r[7]); put(r[8]); put(r[9])
            })
            put("rgb_w", size.first)
            put("rgb_h", size.second)
            put("num_poses", capturedRgbCharuco.size)
            put("timestamp", System.currentTimeMillis())
        }
        File(dir, "$profileName.json").writeText(json.toString(2))
    }

    // ── Charuco RGB+Event 立体标定 ──────────────────────────────────────

    private data class CharucoStereoCapture(
        val eventCorners: Mat,  // Nx2 float32 (event)
        val eventIds: Mat,      // Nx1 int32
        val rgbCorners: Mat,    // Nx2 float32 (rgb)
        val rgbIds: Mat,        // Nx1 int32
        val thumbnail: Bitmap
    )

    private val capturedStereo = mutableListOf<CharucoStereoCapture>()

    fun stereoCharucoCount() = capturedStereo.size

    /** RGB 帧上检测 Charuco（停留在 stereo Fragment，用于"按帧是否能采集"的反馈）*/
    data class StereoLiveDetection(
        val eventSuccess: Boolean,
        val rgbSuccess: Boolean,
        val eventCount: Int,
        val rgbCount: Int,
        val commonCount: Int,           // event 和 rgb 都检测到的 ID 数（必须 ≥6 才有意义）
        val eventCornersFlat: FloatArray?,
        val rgbCornersFlat: FloatArray?,
        val eventDensity: Long
    )

    /**
     * 一次 stereo 探测：用最近的事件累积帧 + 输入的 RGB 灰度。
     * 不修改任何持久状态，只返回检测结果给 UI 显示。
     */
    fun probeCharucoStereo(rgbYBytes: ByteArray?, rgbW: Int, rgbH: Int): StereoLiveDetection {
        val ev = probeCharucoDetection()

        var rgbCorners: FloatArray? = null
        var rgbIds: IntArray? = null
        if (rgbYBytes != null && rgbYBytes.size >= rgbW * rgbH) {
            val mat = Mat(rgbH, rgbW, CvType.CV_8UC1)
            val corners = Mat(); val ids = Mat()
            val mc = java.util.ArrayList<Mat>(); val mi = Mat()
            try {
                mat.put(0, 0, rgbYBytes)
                try { charucoDetector.detectBoard(mat, corners, ids, mc, mi) }
                catch (e: Throwable) { Log.w(TAG, "rgb detectBoard failed: ${e.message}") }
                val n = corners.rows()
                if (n >= 4) {
                    rgbCorners = FloatArray(n * 2); corners.get(0, 0, rgbCorners)
                    rgbIds = IntArray(n); ids.get(0, 0, rgbIds)
                }
            } finally {
                mat.release(); corners.release(); ids.release(); mi.release()
                mc.forEach { it.release() }
            }
        }

        val common = if (ev.ids != null && rgbIds != null) {
            val rgbSet = rgbIds.toHashSet()
            ev.ids.count { it in rgbSet }
        } else 0

        return StereoLiveDetection(
            eventSuccess = ev.success,
            rgbSuccess = rgbCorners != null,
            eventCount = ev.cornerCount,
            rgbCount = rgbCorners?.let { it.size / 2 } ?: 0,
            commonCount = common,
            eventCornersFlat = ev.cornersFlat,
            rgbCornersFlat = rgbCorners,
            eventDensity = ev.eventDensity
        )
    }

    /**
     * 拍一对 stereo 姿态。两边都要检测到 ≥ MIN_CORNERS_PER_CAPTURE
     * 且至少有 N 个共视 ID。
     */
    fun tryCaptureCharucoStereo(rgbYBytes: ByteArray, rgbW: Int, rgbH: Int): Boolean {
        val snap = synchronized(accLock) { lastEventMat?.clone() } ?: return false
        val rgbMat = Mat(rgbH, rgbW, CvType.CV_8UC1)
        val evCorners = Mat(); val evIds = Mat()
        val evMc = java.util.ArrayList<Mat>(); val evMi = Mat()
        val rgbCorners = Mat(); val rgbIds = Mat()
        val rgbMc = java.util.ArrayList<Mat>(); val rgbMi = Mat()
        var keep = false
        try {
            rgbMat.put(0, 0, rgbYBytes)
            try {
                charucoDetector.detectBoard(snap, evCorners, evIds, evMc, evMi)
                charucoDetector.detectBoard(rgbMat, rgbCorners, rgbIds, rgbMc, rgbMi)
            } catch (e: Throwable) {
                Log.e(TAG, "stereo detectBoard failed", e)
                return false
            }
            val nE = evCorners.rows()
            val nR = rgbCorners.rows()
            if (nE < CHARUCO_MIN_CORNERS_PER_CAPTURE || nR < CHARUCO_MIN_CORNERS_PER_CAPTURE) return false

            // 共视 ID 数
            val evIdArr = IntArray(nE); evIds.get(0, 0, evIdArr)
            val rgbIdArr = IntArray(nR); rgbIds.get(0, 0, rgbIdArr)
            val rgbSet = rgbIdArr.toHashSet()
            val common = evIdArr.count { it in rgbSet }
            if (common < CHARUCO_MIN_CORNERS_PER_CAPTURE) return false

            if (isStereoTooSimilar(evCorners)) return false

            val thumb = renderCharucoThumbnail(snap, evCorners, 160, 90)
            capturedStereo.add(CharucoStereoCapture(evCorners, evIds, rgbCorners, rgbIds, thumb))
            keep = true
            return true
        } catch (e: Throwable) {
            Log.e(TAG, "tryCaptureCharucoStereo failed", e)
            return false
        } finally {
            snap.release()
            rgbMat.release()
            evMi.release(); evMc.forEach { it.release() }
            rgbMi.release(); rgbMc.forEach { it.release() }
            if (!keep) {
                evCorners.release(); evIds.release()
                rgbCorners.release(); rgbIds.release()
            }
        }
    }

    private fun isStereoTooSimilar(newEventCorners: Mat): Boolean {
        val center = charucoCenter(newEventCorners)
        for (c in capturedStereo) {
            val old = charucoCenter(c.eventCorners)
            val dx = center.x - old.x; val dy = center.y - old.y
            if (Math.sqrt(dx * dx + dy * dy) < 40.0) return true
        }
        return false
    }

    fun getStereoThumbnail(idx: Int): Bitmap? = capturedStereo.getOrNull(idx)?.thumbnail
    fun removeStereoCapture(idx: Int) {
        if (idx in capturedStereo.indices) {
            val c = capturedStereo.removeAt(idx)
            c.eventCorners.release(); c.eventIds.release()
            c.rgbCorners.release(); c.rgbIds.release()
            c.thumbnail.recycle()
        }
    }
    fun resetStereo() {
        for (c in capturedStereo) {
            c.eventCorners.release(); c.eventIds.release()
            c.rgbCorners.release(); c.rgbIds.release()
            c.thumbnail.recycle()
        }
        capturedStereo.clear()
    }

    @Volatile private var lastStereoResult: DoubleArray? = null

    /**
     * 解 stereo 外参（两边 K 都从 JSON 加载好，CALIB_FIX_INTRINSIC 只解 R/T）。
     *
     * @return 13 个 double：
     *   [0]    stereo RMS
     *   [1..9] R（3×3 旋转，行优先）
     *   [10..12] T（平移，米）
     */
    fun solveStereoCharuco(rgbW: Int, rgbH: Int): DoubleArray? {
        lastSolveError = null
        if (loadedEventK == null) {
            lastSolveError = "事件内参未加载 — 请先去「事件相机内参单标」求解并保存"
            return null
        }
        if (loadedRgbK == null) {
            lastSolveError = "RGB 内参未加载 — 请先去「RGB 相机内参单标」求解并保存"
            return null
        }
        if (capturedStereo.size < MIN_PAIRS) {
            lastSolveError = "stereo 采集数不足：${capturedStereo.size}/$MIN_PAIRS"
            return null
        }

        val innerCols = CHARUCO_SQUARES_X - 1
        val maxId = innerCols * (CHARUCO_SQUARES_Y - 1)

        val objList = mutableListOf<Mat>()
        val evList = mutableListOf<Mat>()
        val rgbList = mutableListOf<Mat>()

        for (c in capturedStereo) {
            val nE = c.eventCorners.rows()
            val nR = c.rgbCorners.rows()
            val evFlat = FloatArray(nE * 2); c.eventCorners.get(0, 0, evFlat)
            val evIdArr = IntArray(nE); c.eventIds.get(0, 0, evIdArr)
            val rgbFlat = FloatArray(nR * 2); c.rgbCorners.get(0, 0, rgbFlat)
            val rgbIdArr = IntArray(nR); c.rgbIds.get(0, 0, rgbIdArr)

            val rgbIndex = HashMap<Int, Int>()
            for (i in 0 until nR) rgbIndex[rgbIdArr[i]] = i

            val objPts = mutableListOf<Point3>()
            val evPts = mutableListOf<Point>()
            val rgbPts = mutableListOf<Point>()
            for (i in 0 until nE) {
                val id = evIdArr[i]
                if (id < 0 || id >= maxId) continue
                val rgbIdx = rgbIndex[id] ?: continue
                val row = id / innerCols
                val col = id % innerCols
                objPts.add(Point3(
                    (col + 1).toDouble() * CHARUCO_SQUARE_LEN,
                    (row + 1).toDouble() * CHARUCO_SQUARE_LEN,
                    0.0
                ))
                evPts.add(Point(evFlat[i * 2].toDouble(), evFlat[i * 2 + 1].toDouble()))
                rgbPts.add(Point(
                    rgbFlat[rgbIdx * 2].toDouble(),
                    rgbFlat[rgbIdx * 2 + 1].toDouble()
                ))
            }
            if (objPts.size >= 6) {
                objList.add(MatOfPoint3f().apply { fromList(objPts) })
                evList.add(MatOfPoint2f().apply { fromList(evPts) })
                rgbList.add(MatOfPoint2f().apply { fromList(rgbPts) })
            }
        }
        if (objList.size < MIN_PAIRS) {
            lastSolveError = "共视姿态不足 ${objList.size}/${capturedStereo.size}。\n" +
                "拍每张时确保两个相机都能完整看到 Charuco 板"
            objList.forEach { it.release() }
            evList.forEach { it.release() }
            rgbList.forEach { it.release() }
            return null
        }

        // 两边 K 都从 JSON 加载，clone 后送进 stereoCalibrate（OpenCV 不修改它们）
        val eventK = loadedEventK!!.clone()
        val eventD = loadedEventD ?: MatOfDouble(0.0, 0.0, 0.0, 0.0, 0.0)
        val rgbK = loadedRgbK!!.clone()
        val rgbD = loadedRgbD ?: MatOfDouble(0.0, 0.0, 0.0, 0.0, 0.0)
        val R = Mat(); val T = Mat(); val E = Mat(); val F = Mat()

        return try {
            val rmsStereo = Calib3d.stereoCalibrate(
                objList, evList, rgbList,
                eventK, eventD, rgbK, rgbD,
                Size(EVENT_W.toDouble(), EVENT_H.toDouble()),
                R, T, E, F,
                Calib3d.CALIB_FIX_INTRINSIC,
                TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 50, 1e-6)
            )
            if (rmsStereo.isNaN() || rmsStereo.isInfinite()) {
                lastSolveError = "数值不稳定（NaN）— 共视姿态退化或角点匹配错"
                return null
            }
            if (rmsStereo > 5.0) {
                lastSolveError = "stereo RMS=%.1fpx 过大（应 <2px）".format(rmsStereo)
                return null
            }
            val rData = DoubleArray(9); R.get(0, 0, rData)
            val tData = DoubleArray(3); T.get(0, 0, tData)
            val out = DoubleArray(13).apply {
                this[0] = rmsStereo
                System.arraycopy(rData, 0, this, 1, 9)
                System.arraycopy(tData, 0, this, 10, 3)
            }
            lastStereoResult = out
            out
        } catch (e: Throwable) {
            Log.e(TAG, "stereoCalibrate threw", e)
            lastSolveError = "OpenCV 错误：${e.javaClass.simpleName}: ${e.message}"
            null
        } finally {
            objList.forEach { it.release() }
            evList.forEach { it.release() }
            rgbList.forEach { it.release() }
            eventK.release(); rgbK.release()
            // distortion：只释放 fallback 新建的；loaded 的归 loadedEventD/loadedRgbD 管
            if (eventD !== loadedEventD) eventD.release()
            if (rgbD !== loadedRgbD) rgbD.release()
            R.release(); T.release(); E.release(); F.release()
        }
    }

    /** 辅助：从 Charuco corners+ids 构造 (3D object Mat, 2D image Mat)。失败返回 null */
    private fun buildCharucoObjImg(corners: Mat, ids: Mat): Pair<MatOfPoint3f, MatOfPoint2f>? {
        val n = corners.rows()
        if (n < 4) return null
        val innerCols = CHARUCO_SQUARES_X - 1
        val maxId = innerCols * (CHARUCO_SQUARES_Y - 1)
        val cornersFlat = FloatArray(n * 2); corners.get(0, 0, cornersFlat)
        val idArr = IntArray(n); ids.get(0, 0, idArr)
        val objPts = mutableListOf<Point3>()
        val imgPts = mutableListOf<Point>()
        for (i in 0 until n) {
            val id = idArr[i]
            if (id < 0 || id >= maxId) continue
            val row = id / innerCols
            val col = id % innerCols
            objPts.add(Point3(
                (col + 1).toDouble() * CHARUCO_SQUARE_LEN,
                (row + 1).toDouble() * CHARUCO_SQUARE_LEN,
                0.0
            ))
            imgPts.add(Point(cornersFlat[i * 2].toDouble(), cornersFlat[i * 2 + 1].toDouble()))
        }
        if (objPts.size < 4) return null
        return Pair(
            MatOfPoint3f().apply { fromList(objPts) },
            MatOfPoint2f().apply { fromList(imgPts) }
        )
    }

    fun saveStereoResult(context: Context, profileName: String = "event_rgb_stereo"): Boolean {
        val r = lastStereoResult ?: return false
        val dir = File(context.filesDir, "calibration").apply { mkdirs() }
        val json = JSONObject().apply {
            put("type", "event_rgb_stereo")
            put("stereo_rms_px", r[0])
            put("rotation", JSONArray((1..9).map { r[it] }))
            put("translation_m", JSONArray((10..12).map { r[it] }))
            put("event_w", EVENT_W)
            put("event_h", EVENT_H)
            put("num_poses", capturedStereo.size)
            put("source_event_intrinsic", "event_intrinsic.json")
            put("source_rgb_intrinsic", "rgb_intrinsic.json")
            put("timestamp", System.currentTimeMillis())
        }
        File(dir, "$profileName.json").writeText(json.toString(2))
        return true
    }

    private data class CharucoCalibrationPass(
        val rms: Double,
        val cameraMatrix: Mat,
        val distortion: Mat,
        val perViewErrors: DoubleArray
    ) {
        fun release() {
            cameraMatrix.release()
            distortion.release()
        }
    }

    private fun runCharucoCalibrationPass(
        objectPoints: List<Mat>,
        imagePoints: List<Mat>,
        activeIndices: List<Int>
    ): CharucoCalibrationPass {
        val selectedObjectPoints = activeIndices.map { objectPoints[it] }
        val selectedImagePoints = activeIndices.map { imagePoints[it] }
        val cameraMatrix = Mat()
        val distortion = Mat()
        val rvecs = mutableListOf<Mat>()
        val tvecs = mutableListOf<Mat>()
        val intrinsicStd = Mat()
        val extrinsicStd = Mat()
        val perViewErrorsMat = Mat()

        try {
            val rms = Calib3d.calibrateCameraExtended(
                selectedObjectPoints,
                selectedImagePoints,
                Size(EVENT_W.toDouble(), EVENT_H.toDouble()),
                cameraMatrix,
                distortion,
                rvecs,
                tvecs,
                intrinsicStd,
                extrinsicStd,
                perViewErrorsMat,
                0,
                TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 100, 1e-9)
            )
            val errorCount = perViewErrorsMat.total().toInt()
            if (errorCount != activeIndices.size) {
                throw IllegalStateException(
                    "OpenCV returned $errorCount per-view errors for ${activeIndices.size} views"
                )
            }
            val perViewErrors = DoubleArray(errorCount)
            if (errorCount > 0) perViewErrorsMat.get(0, 0, perViewErrors)
            return CharucoCalibrationPass(rms, cameraMatrix, distortion, perViewErrors)
        } catch (error: Throwable) {
            cameraMatrix.release()
            distortion.release()
            throw error
        } finally {
            rvecs.forEach { it.release() }
            tvecs.forEach { it.release() }
            intrinsicStd.release()
            extrinsicStd.release()
            perViewErrorsMat.release()
        }
    }

    /**
     * 用累积的 Charuco 角点解事件相机内参。
     * @return [rms, fx, fy, cx, cy, k1, k2, p1, p2, k3]，或 null
     */
    fun solveCharucoIntrinsic(): DoubleArray? {
        lastSolveError = null
        lastCharucoSolveReport = null
        if (lastEventIntrinsicSource == EventIntrinsicSource.CHARUCO) {
            lastEventIntrinsic = null
            lastEventIntrinsicSource = null
        }
        if (capturedCharuco.size < MIN_PAIRS) {
            lastSolveError = "采集数不足：${capturedCharuco.size}/$MIN_PAIRS"
            return null
        }

        val objList = mutableListOf<Mat>()
        val imgList = mutableListOf<Mat>()
        val validCaptureIndices = mutableListOf<Int>()
        var cornerTotal = 0

        // 不用 matchImagePoints（Java 绑定对 Charuco 有歧义）— 直接用 ID 算 3D 板坐标。
        // Charuco 内角点 ID 排列：scanline 从上左到下右，间距 = SQUARE_LEN。
        val innerCols = CHARUCO_SQUARES_X - 1   // 4 for 5×7
        val innerRows = CHARUCO_SQUARES_Y - 1   // 6 for 5×7
        val maxId = innerCols * innerRows       // 24

        for ((captureIndex, c) in capturedCharuco.withIndex()) {
            val n = c.charucoCorners.rows()
            if (n < 4) continue

            val cornersFlat = FloatArray(n * 2)
            c.charucoCorners.get(0, 0, cornersFlat)
            val idArr = IntArray(n)
            c.charucoIds.get(0, 0, idArr)

            val objPts = mutableListOf<Point3>()
            val imgPts = mutableListOf<Point>()
            for (i in 0 until n) {
                val id = idArr[i]
                if (id < 0 || id >= maxId) continue
                val row = id / innerCols
                val col = id % innerCols
                // 内角点 (r, c) 在板坐标系下的位置：从左上角算起、跨过 1 格 = 1 SQUARE_LEN
                objPts.add(Point3(
                    (col + 1).toDouble() * CHARUCO_SQUARE_LEN,
                    (row + 1).toDouble() * CHARUCO_SQUARE_LEN,
                    0.0
                ))
                imgPts.add(Point(
                    cornersFlat[i * 2].toDouble(),
                    cornersFlat[i * 2 + 1].toDouble()
                ))
            }
            if (objPts.size >= 4) {
                objList.add(MatOfPoint3f().apply { fromList(objPts) })
                imgList.add(MatOfPoint2f().apply { fromList(imgPts) })
                validCaptureIndices.add(captureIndex)
                cornerTotal += objPts.size
            }
        }
        if (objList.size < MIN_PAIRS) {
            lastSolveError = "有效姿态不足：${objList.size}/${capturedCharuco.size} " +
                "张通过校验。每张姿态需要 Charuco 板更清晰、检测到 ≥4 个对应角点"
            objList.forEach { it.release() }
            imgList.forEach { it.release() }
            return null
        }

        // 检查姿态多样性：板中心在图像中的散布。如果都集中在中心区域 → 退化
        val centerVar = computeCenterVariance()
        Log.d(TAG, "solveCharucoIntrinsic: ${objList.size} valid poses, " +
                "$cornerTotal total corners, center variance = $centerVar")

        var activeIndices = objList.indices.toMutableList()
        val rejectedCaptureIndices = mutableListOf<Int>()
        var finalPass: CharucoCalibrationPass? = null

        return try {
            var outlierPass = 0
            while (true) {
                finalPass?.release()
                finalPass = null
                val currentPass = runCharucoCalibrationPass(objList, imgList, activeIndices)
                finalPass = currentPass
                val selection = CalibrationQuality.selectReprojectionOutliers(
                    currentPass.perViewErrors,
                    sigma = OUTLIER_SIGMA,
                    minimumInliers = MIN_PAIRS
                )
                Log.d(
                    TAG,
                    "Charuco pass=$outlierPass views=${activeIndices.size} " +
                        "rms=${currentPass.rms} mean=${selection.mean} " +
                        "std=${selection.standardDeviation} threshold=${selection.threshold} " +
                        "reject=${selection.indices.contentToString()}"
                )
                if (selection.indices.isEmpty() || outlierPass >= MAX_OUTLIER_PASSES) break

                val rejectedLocalIndices = selection.indices.toSet()
                selection.indices.forEach { localIndex ->
                    val objectListIndex = activeIndices[localIndex]
                    rejectedCaptureIndices.add(validCaptureIndices[objectListIndex])
                }
                activeIndices = activeIndices.filterIndexed { localIndex, _ ->
                    localIndex !in rejectedLocalIndices
                }.toMutableList()
                outlierPass++
            }

            val pass = finalPass ?: throw IllegalStateException("标定没有产生结果")
            val rms = pass.rms
            // 退化判定：RMS 大 / NaN / Inf
            if (rms.isNaN() || rms.isInfinite()) {
                lastSolveError = "数值不稳定（NaN）。最常见原因：所有姿态在**同一平面**" +
                    "（只有左右上下平移，没有倾斜）。\n\n" +
                    "解决：手持手机，把 Charuco 板**斜对着**手机拍，左右各倾斜 30-45° 各拍 3-4 张。"
                return null
            }
            if (rms > MAX_RMS_ERROR) {
                lastSolveError = "RMS = %.2fpx 过大（应 ≤%.1fpx）。姿态多样性可能不足，"
                    .format(rms, MAX_RMS_ERROR) +
                    "或角点检测有误。重置后重新拍摄，覆盖：\n" +
                    "• 3-4 个不同距离\n" +
                    "• 3-4 个不同倾斜角度（包括左右各 30° 倾斜）\n" +
                    "• 板子覆盖图像的四个角"
                return null
            }
            val k = DoubleArray(9); pass.cameraMatrix.get(0, 0, k)
            val d = DoubleArray(5)
            val dRows = pass.distortion.rows() * pass.distortion.cols()
            val dRaw = DoubleArray(dRows); pass.distortion.get(0, 0, dRaw)
            for (i in 0 until minOf(5, dRows)) d[i] = dRaw[i]

            if (k[0] <= 0.0 || k[4] <= 0.0 || k.any { !it.isFinite() } || d.any { !it.isFinite() }) {
                lastSolveError = "相机参数数值无效。请增加不同距离、倾斜角度和画面边缘位置的姿态后重试。"
                return null
            }

            val out = DoubleArray(10).apply {
                this[0] = rms
                this[1] = k[0]; this[2] = k[4]   // fx, fy
                this[3] = k[2]; this[4] = k[5]   // cx, cy
                this[5] = d[0]; this[6] = d[1]   // k1, k2
                this[7] = d[2]; this[8] = d[3]   // p1, p2
                this[9] = d[4]                   // k3
            }
            val usedCaptureIndices = activeIndices
                .map { objectListIndex -> validCaptureIndices[objectListIndex] }
                .toIntArray()
            lastCharucoSolveReport = CharucoSolveReport(
                totalViewCount = capturedCharuco.size,
                usedCaptureIndices = usedCaptureIndices,
                rejectedCaptureIndices = rejectedCaptureIndices.distinct().sorted().toIntArray(),
                perViewRmsErrors = pass.perViewErrors.copyOf()
            )
            lastEventIntrinsic = out
            lastEventIntrinsicSource = EventIntrinsicSource.CHARUCO
            out
        } catch (e: Throwable) {
            Log.e(TAG, "calibrateCamera threw", e)
            lastSolveError = "OpenCV 内部错误: ${e.javaClass.simpleName}: ${e.message}\n\n" +
                "（通常意味着姿态严重退化 — 所有捕获在同一视角）"
            null
        } finally {
            objList.forEach { it.release() }
            imgList.forEach { it.release() }
            finalPass?.release()
        }
    }

    /** 计算已采集姿态的中心点在事件图像里的位置方差（用于诊断 — 越小说明姿态越集中）*/
    private fun computeCenterVariance(): Double {
        if (capturedCharuco.size < 2) return 0.0
        val centers = capturedCharuco.map { charucoCenter(it.charucoCorners) }
        val mx = centers.sumOf { it.x } / centers.size
        val my = centers.sumOf { it.y } / centers.size
        var sum = 0.0
        for (c in centers) {
            val dx = c.x - mx; val dy = c.y - my
            sum += dx * dx + dy * dy
        }
        return sum / centers.size
    }

    // ── Stereo 双相机采集（保留原接口）───────────────────────────────────

    fun capturedCount() = capturedPairs.size

    /**
     * 同时采集事件和 RGB 角点。
     * @return true=两边都成功 + 与现有姿态不重复
     */
    fun tryCapturePair(rgbYBytes: ByteArray, rgbW: Int, rgbH: Int): Boolean {
        val eventMat = synchronized(accLock) { lastEventMat?.clone() } ?: return false
        val evCorners = detectChessboard(eventMat)
        eventMat.release()
        if (evCorners == null) return false

        val rgbMat = Mat(rgbH, rgbW, CvType.CV_8UC1).apply { put(0, 0, rgbYBytes) }
        val rgbCorners = detectChessboard(rgbMat)
        rgbMat.release()
        if (rgbCorners == null) { evCorners.release(); return false }

        if (isTooSimilar(evCorners)) {
            evCorners.release(); rgbCorners.release()
            return false
        }

        capturedPairs.add(PosePair(evCorners, rgbCorners))
        return true
    }

    private fun isTooSimilar(newCorners: MatOfPoint2f): Boolean {
        val center = computeCenter(newCorners)
        for (p in capturedPairs) {
            val old = computeCenter(p.eventCorners)
            val dx = center.x - old.x
            val dy = center.y - old.y
            if (Math.sqrt(dx * dx + dy * dy) < 40.0) return true
        }
        return false
    }

    private fun computeCenter(pts: MatOfPoint2f): Point {
        val arr = pts.toArray()
        var sx = 0.0; var sy = 0.0
        for (p in arr) { sx += p.x; sy += p.y }
        return Point(sx / arr.size, sy / arr.size)
    }

    fun reset() {
        for (p in capturedPairs) { p.eventCorners.release(); p.rgbCorners.release() }
        capturedPairs.clear()
        synchronized(accLock) {
            lastEventMat?.release(); lastEventMat = null
            windowStartUs = -1L
            onCounts.fill(0f); offCounts.fill(0f)
            // 双缓冲：背景缓冲也清零（如果 snapshot 还没跑完，等它自然结束）
            onCountsBack.fill(0f); offCountsBack.fill(0f)
        }
    }

    // ── 求解 ──────────────────────────────────────────────────────────────

    @Volatile private var lastResult: DoubleArray? = null  // [rms, r9*9, t*3]

    /** 用占位内参做求解。返回 [rms, R_flat(9), T(3)] 共 13 个 double */
    fun solveDefault(rgbW: Int, rgbH: Int): DoubleArray? {
        if (capturedPairs.size < MIN_PAIRS) return null

        val eventK = makeK(900.0, 900.0, EVENT_W / 2.0, EVENT_H / 2.0)
        val eventD = MatOfDouble(0.0, 0.0, 0.0, 0.0, 0.0)
        val rgbK   = makeK(rgbW * 0.9, rgbW * 0.9, rgbW / 2.0, rgbH / 2.0)
        val rgbD   = MatOfDouble(0.0, 0.0, 0.0, 0.0, 0.0)

        val objList = capturedPairs.map {
            MatOfPoint3f().apply { fromList(objectPointsTemplate) }
        }
        val evList  = capturedPairs.map { it.eventCorners }
        val rgbList = capturedPairs.map { it.rgbCorners }

        val R = Mat(); val T = Mat(); val E = Mat(); val F = Mat()

        return try {
            val rms = Calib3d.stereoCalibrate(
                objList, evList, rgbList,
                eventK, eventD, rgbK, rgbD,
                Size(EVENT_W.toDouble(), EVENT_H.toDouble()),
                R, T, E, F,
                Calib3d.CALIB_FIX_INTRINSIC,
                TermCriteria(TermCriteria.COUNT + TermCriteria.EPS, 50, 1e-6)
            )
            val rData = DoubleArray(9); R.get(0, 0, rData)
            val tData = DoubleArray(3); T.get(0, 0, tData)
            val out = DoubleArray(13)
            out[0] = rms
            System.arraycopy(rData, 0, out, 1, 9)
            System.arraycopy(tData, 0, out, 10, 3)
            lastResult = out
            out
        } catch (e: Throwable) {
            null
        } finally {
            objList.forEach { it.release() }
            eventK.release(); rgbK.release()
            eventD.release(); rgbD.release()   // MatOfDouble 也是 native handle
            R.release(); T.release(); E.release(); F.release()
        }
    }

    private fun makeK(fx: Double, fy: Double, cx: Double, cy: Double): Mat {
        return Mat(3, 3, CvType.CV_64F).apply {
            put(0, 0, fx); put(0, 1, 0.0); put(0, 2, cx)
            put(1, 0, 0.0); put(1, 1, fy); put(1, 2, cy)
            put(2, 0, 0.0); put(2, 1, 0.0); put(2, 2, 1.0)
        }
    }

    /**
     * 用 4+ 对手动点击点求 homography（事件坐标 → RGB 坐标）
     * 简单粗暴但可靠的对齐方式
     */
    fun solveHomography(eventPts: List<FloatArray>, rgbPts: List<FloatArray>): DoubleArray? {
        if (eventPts.size < 4 || eventPts.size != rgbPts.size) return null
        return try {
            val src = MatOfPoint2f().apply {
                fromArray(*eventPts.map { Point(it[0].toDouble(), it[1].toDouble()) }.toTypedArray())
            }
            val dst = MatOfPoint2f().apply {
                fromArray(*rgbPts.map { Point(it[0].toDouble(), it[1].toDouble()) }.toTypedArray())
            }
            val H = Calib3d.findHomography(src, dst)
            val hData = DoubleArray(9)
            H.get(0, 0, hData)
            src.release(); dst.release(); H.release()
            hData
        } catch (e: Throwable) { null }
    }

    fun saveHomography(context: Context, H: DoubleArray, profileName: String = "default") {
        val dir = File(context.filesDir, "calibration").apply { mkdirs() }
        val json = JSONObject().apply {
            put("type", "homography")
            put("homography", JSONArray(H.toList()))
            put("event_w", EVENT_W)
            put("event_h", EVENT_H)
            put("timestamp", System.currentTimeMillis())
        }
        File(dir, "$profileName.json").writeText(json.toString(2))
    }

    // ── 持久化 ────────────────────────────────────────────────────────────

    fun saveLastResult(context: Context, profileName: String = "default") {
        val r = lastResult ?: return
        val dir = File(context.filesDir, "calibration").apply { mkdirs() }
        val json = JSONObject().apply {
            put("rms_error_px", r[0])
            put("rotation", JSONArray((1..9).map { r[it] }))
            put("translation_m", JSONArray((10..12).map { r[it] }))
            put("event_w", EVENT_W)
            put("event_h", EVENT_H)
            put("pattern_cols", PATTERN_COLS)
            put("pattern_rows", PATTERN_ROWS)
            put("square_size_m", SQUARE_SIZE_M)
            put("timestamp", System.currentTimeMillis())
        }
        File(dir, "$profileName.json").writeText(json.toString(2))
    }
}
