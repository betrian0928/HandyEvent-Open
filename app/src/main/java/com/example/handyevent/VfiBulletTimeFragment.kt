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
import android.widget.MediaController
import android.widget.TextView
import android.widget.VideoView
import androidx.appcompat.app.AlertDialog
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * B0 子弹时间 MVP：录 1 秒事件+RGB，处理成 16x 慢动作 MP4 存到 Pictures。
 *
 * 流程：
 *   1) onStart：开 CameraX preview + 加 RGB analyzer + 加 event listener（暂时不收）
 *   2) 用户点 "录 1 秒" → 标记 isRecording=true，开始收 RGB（30 帧）+ events（边到边存）
 *   3) 1 秒后停录，转入处理：bg thread 跑 VfiOfflineProcessor → MP4
 *   4) 完成显示文件路径
 *
 * 限制（B0 MVP）：
 *   - 全在内存，1 秒上限（>1 秒 RGB + 事件可能 OOM）
 *   - 不依赖 RecordingManager（独立路径）
 *   - 不做 phase correlation 标定微对齐（看效果再说）
 */
class VfiBulletTimeFragment : Fragment() {

    companion object {
        private const val TAG = "VfiBulletTime"
        private const val RECORD_DURATION_MS = 2000L
        private const val RGB_W = 1280
        private const val RGB_H = 720
        // 8 = 30fps→240fps（8 倍慢动作，2s 录制 → 16s 播放）
        // dump 全部 60 张 orig + 480 张 interp 到 sessionDir 下两个子文件夹，方便 PC 比对
        private const val INTERMEDIATES_PER_PAIR = 8
        private const val PERM_REQ = 401
        /** 低于此事件数的录制视为事件流断流（2s 正常应有百万级），直接判废 */
        private const val MIN_EVENTS_FOR_VFI = 50_000L
        /** 相机连接后为供电与 USB 链路预留的稳定时间。 */
        private const val CAMERA_SETTLE_MS = 8_000L
        /**
         * 录制事件存储预算（条）。8B/条 × 1600万 = 128MB 堆；超过预算时等距抽稀。
         */
        private const val MAX_STORED_EVENTS = 16_000_000L
    }

    private val mainActivity get() = requireActivity() as MainActivity

    private lateinit var previewRgb: PreviewView
    private lateinit var tvHint: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvResult: TextView
    private lateinit var btnRecord: MaterialButton
    private lateinit var btnAgain: MaterialButton
    private lateinit var progress: LinearProgressIndicator
    private lateinit var videoResult: VideoView
    private lateinit var ledStream: View
    private lateinit var tvStream: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val cameraExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BulletCam").apply { priority = Thread.NORM_PRIORITY - 1 }
    }
    private val bgExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "BulletBg").apply { priority = Thread.NORM_PRIORITY - 1 }
    }

    private var cameraProvider: ProcessCameraProvider? = null
    private var warper: RgbWarpToEvent? = null
    private val warperReady = AtomicBoolean(false)

    // 录制 buffer
    private val isRecording = AtomicBoolean(false)
    private var recordStartHostNs = 0L
    /** 相机内部 μs → host μs from recordStart 的偏移，第一批事件来时确定 */
    @Volatile private var cameraToHostOffsetUs: Long = Long.MIN_VALUE
    private val rgbFrames = mutableListOf<VfiOfflineProcessor.RgbFrame>()
    private val eventBatches = mutableListOf<VfiOfflineProcessor.EventBatch>()
    private val recordLock = Any()

    // 事件 listener（recording 时收）
    // 关键：必须把事件 ts（相机内部 μs）转成 host μs from recordStart，跟 RGB tsUs 同基准
    /** 最近一次收到事件批的时刻（不分录制与否）——用于录前检测流是否还活着 */
    @Volatile private var lastEventSeenMs = 0L
    /** 本次录制已存/已丢事件数（USB 线程单写，主线程读） */
    @Volatile private var storedEventCount = 0L
    @Volatile private var droppedEventCount = 0L
    /** 批序号，仅用于日志降频 */
    private var batchSeq = 0

    private val eventListener = EventStreamRepository.EventListener { xyp, ts, count ->
        if (count > 0) lastEventSeenMs = SystemClock.elapsedRealtime()
        if (!isRecording.get() || count == 0) return@EventListener
        // 每批 re-anchor cam↔host：原来只首批锚定一次，2s 内若发生 ts wrap 或时钟漂移
        // 后续整段就全错位（in_window=0 → flow=0）。每批重锚后批内事件 ts 仍单调，
        // 跨批衔接由 batch 到达顺序保证。
        val firstCamUs = ts[0].toLong() and 0xFFFFFFFFL
        val hostUs = (SystemClock.elapsedRealtimeNanos() - recordStartHostNs) / 1000L
        val offset = hostUs - firstCamUs
        cameraToHostOffsetUs = offset  // 记最新值，方便 log 观察 drift

        // 预算按录制时间线性发放，超支时按 stride 等距抽稀。
        val allowedSoFar = MAX_STORED_EVENTS * hostUs / (RECORD_DURATION_MS * 1000L) + 200_000L
        val room = (allowedSoFar - storedEventCount).coerceAtMost(count.toLong())
        if (room <= 0) {
            droppedEventCount += count
            return@EventListener
        }
        val stride = ((count + room - 1) / room).toInt().coerceAtLeast(1)
        val keptN = (count + stride - 1) / stride
        val xypCopy = IntArray(keptN)
        val tsHost = IntArray(keptN)
        var w = 0
        var i = 0
        while (i < count) {
            val camUs = ts[i].toLong() and 0xFFFFFFFFL
            tsHost[w] = (camUs + offset).toInt()  // host μs from recordStart
            xypCopy[w] = xyp[i]
            w++
            i += stride
        }
        storedEventCount += w
        if (stride > 1) droppedEventCount += count - w
        // 诊断降频：每 32 批一条（原先逐批打，每秒数百条直接把 logcat 冲烂）
        if ((batchSeq++ and 31) == 0) {
            Log.i(TAG, "evt batch n=$count kept=$w stride=$stride " +
                "host=[${tsHost[0]}..${tsHost[w - 1]}] stored=$storedEventCount")
        }
        synchronized(recordLock) {
            eventBatches.add(VfiOfflineProcessor.EventBatch(xypCopy, tsHost, w))
        }
    }

    // RGB analyzer（recording 时存 bitmap）
    private val analyzer = ImageAnalysis.Analyzer { image: ImageProxy ->
        try {
            if (!isRecording.get()) {
                image.close()
                return@Analyzer
            }
            val src = image.toBitmap()
            // 转 RGB_565 把每帧从 3.69MB 砍到 1.84MB（5s × 150 帧才 276MB 而不是 553MB）
            val bmp = src.copy(android.graphics.Bitmap.Config.RGB_565, false)
            src.recycle()
            // 时间戳（image.imageInfo.timestamp 是 elapsedRealtimeNanos），转 μs
            // 但事件 ts 是相机内部 μs；这俩时基不同
            // MVP 简化：用从录制开始起的 host μs 作为统一时基
            val rgbTsUs = (image.imageInfo.timestamp - recordStartHostNs) / 1000L
            synchronized(recordLock) {
                rgbFrames.add(VfiOfflineProcessor.RgbFrame(bmp, rgbTsUs))
            }
        } catch (e: Throwable) {
            Log.w(TAG, "analyzer 异常: ${e.message}")
        } finally {
            image.close()
        }
    }

    override fun onCreateView(inflater: LayoutInflater, c: ViewGroup?, s: Bundle?): View =
        inflater.inflate(R.layout.fragment_vfi_bullet_time, c, false)

    override fun onViewCreated(view: View, s: Bundle?) {
        view.findViewById<MaterialToolbar>(R.id.toolbarBullet)
            .setNavigationOnClickListener { mainActivity.closeOverlay() }
        previewRgb = view.findViewById(R.id.previewRgb)
        tvHint     = view.findViewById(R.id.tvHint)
        tvStatus   = view.findViewById(R.id.tvStatus)
        tvResult   = view.findViewById(R.id.tvResult)
        btnRecord  = view.findViewById(R.id.btnRecord)
        btnAgain   = view.findViewById(R.id.btnAgain)
        progress   = view.findViewById(R.id.progress)
        videoResult = view.findViewById(R.id.videoResult)
        ledStream  = view.findViewById(R.id.ledStream)
        tvStream   = view.findViewById(R.id.tvStream)
        btnAgain.setOnClickListener { exitPlaybackMode() }

        if (!mainActivity.isConnected) {
            AlertDialog.Builder(requireContext())
                .setTitle("事件相机未连接")
                .setMessage("请先在设置里连接事件相机")
                .setPositiveButton("OK") { _, _ -> mainActivity.closeOverlay() }
                .show()
            return
        }

        // 后台加载 OpenCV + 标定（warper 等首帧 RGB 才能 buildMaps）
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
            // build maps 用预期 RGB 分辨率
            val buildErr = w.buildMaps(RGB_W, RGB_H, 1.0)
            if (buildErr != null) {
                handler.post { showFatal(buildErr) }
                return@execute
            }
            warper = w
            warperReady.set(true)
            handler.post {
                tvStatus.text = "标定就绪。事件 bbox ${w.eventBbox.width()}×${w.eventBbox.height()}"
                btnRecord.isEnabled = true
            }
        }
        btnRecord.isEnabled = false
        btnRecord.setOnClickListener { startRecord() }

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), PERM_REQ)
        } else {
            startRgbCameraWhenSettled()
        }
    }

    /** 等待相机供电与 USB 链路稳定后再启动 CameraX。 */
    private fun startRgbCameraWhenSettled() {
        val since = mainActivity.eventStreamRepo.streamingSinceMs
        val elapsedMs = if (since == 0L) -1L else SystemClock.elapsedRealtime() - since
        if (elapsedMs >= CAMERA_SETTLE_MS) {
            startRgbCamera()
            return
        }
        val waitS = if (elapsedMs < 0) "…" else "${(CAMERA_SETTLE_MS - elapsedMs + 999) / 1000}s"
        tvHint.text = "相机预热 $waitS"
        tvStatus.text = "相机刚上电就开 RGB 会打断事件流（供电瞬态叠加），稳定后自动继续"
        handler.postDelayed({ if (view != null) startRgbCameraWhenSettled() }, 500)
    }

    private fun startRecord() {
        if (!warperReady.get()) return
        if (isRecording.get()) return
        // 流静默时先请求适配器恢复，避免创建空的实验会话。
        val silentMs = SystemClock.elapsedRealtime() - lastEventSeenMs
        if (lastEventSeenMs == 0L || silentMs > 1000) {
            tvHint.text = "事件流静默，自动复活中…"
            tvStatus.text = "USB 事件流静默${if (lastEventSeenMs == 0L) "（进页面后没收到过）" else " ${silentMs / 1000}s"}，" +
                "正在重启相机流水线（约 3s），恢复后自动开录"
            Log.w(TAG, "录制前流死（silent=${silentMs}ms），requestRevive 并等待自动开录")
            mainActivity.eventStreamRepo.requestRevive()
            btnRecord.isEnabled = false
            awaitStreamThenRecord(SystemClock.elapsedRealtime() + 8000)
            return
        }
        synchronized(recordLock) {
            rgbFrames.clear()
            eventBatches.clear()
        }
        recordStartHostNs = SystemClock.elapsedRealtimeNanos()
        cameraToHostOffsetUs = Long.MIN_VALUE  // 重置时基锚点
        storedEventCount = 0L
        droppedEventCount = 0L
        batchSeq = 0
        isRecording.set(true)
        btnRecord.isEnabled = false
        tvHint.text = "录制中…"
        tvStatus.text = "采集 RGB + 事件"
        tvResult.visibility = View.GONE

        handler.postDelayed({ stopRecordAndProcess() }, RECORD_DURATION_MS)
    }

    /** 等事件流复活（300ms 轮询 lastEventSeenMs），活了自动开录；超时给出硬件建议 */
    private fun awaitStreamThenRecord(deadlineMs: Long) {
        handler.postDelayed({
            if (view == null) return@postDelayed
            val fresh = lastEventSeenMs != 0L &&
                SystemClock.elapsedRealtime() - lastEventSeenMs < 400
            when {
                fresh -> {
                    Log.i(TAG, "事件流已复活，自动开录")
                    btnRecord.isEnabled = true
                    startRecord()
                }
                SystemClock.elapsedRealtime() > deadlineMs -> {
                    btnRecord.isEnabled = true
                    tvHint.text = "复活失败，再按一次重试"
                    tvStatus.text = "重启流水线后仍无数据。反复如此的话是 OTG 供电问题——" +
                        "建议带供电的 OTG Y 线（相机吃充电器的电，不吃手机的）"
                }
                else -> awaitStreamThenRecord(deadlineMs)
            }
        }, 300)
    }

    private fun stopRecordAndProcess() {
        isRecording.set(false)
        val rgbCount: Int; val evBatchCount: Int; val evTotalCount: Long
        val lastEvUs: Long; val lastRgbUs: Long
        synchronized(recordLock) {
            rgbCount = rgbFrames.size
            evBatchCount = eventBatches.size
            evTotalCount = eventBatches.sumOf { it.count.toLong() }
            lastEvUs = eventBatches.lastOrNull()?.let { it.ts[it.count - 1].toLong() } ?: 0L
            lastRgbUs = rgbFrames.lastOrNull()?.tsUs ?: 0L
        }
        // 事件覆盖检查：事件流若在录制中途断掉（USB 掉线/传感器停流），断点之后的
        // 窗口 in_window=0 → flow=0 → 假插帧。明确告知而不是静默产出半坏视频
        val evCoverageWarning: String? = if (lastEvUs < lastRgbUs - 300_000L) {
            "⚠ 事件流在 %.2fs 处中断（RGB 录满 %.2fs），之后片段无插帧（USB 中途断流）"
                .format(lastEvUs / 1e6, lastRgbUs / 1e6)
                .also { Log.w(TAG, it) }
        } else null
        tvHint.text = "处理中…"
        tvStatus.text = "录到 $rgbCount RGB / $evBatchCount 事件批 ($evTotalCount events)" +
            (if (droppedEventCount > 0) " · 抽稀丢 ${droppedEventCount / 1000}k（正常，堆预算保护）" else "")
        progress.visibility = View.VISIBLE
        progress.isIndeterminate = false
        progress.progress = 0
        progress.max = 100

        if (rgbCount < 2) {
            tvStatus.text = "RGB 帧不够（< 2），录制失败"
            progress.visibility = View.GONE
            btnRecord.isEnabled = true
            tvHint.text = "重试"
            return
        }
        if (evTotalCount < MIN_EVENTS_FOR_VFI) {
            tvStatus.text = "事件流中断：只收到 $evTotalCount events（正常应百万级）。" +
                "本次录制判废，不生成视频——flow 没有输入必然全零"
            progress.visibility = View.GONE
            btnRecord.isEnabled = true
            tvHint.text = "事件流断了，重录"
            Log.w(TAG, "录制判废：evTotal=$evTotalCount < $MIN_EVENTS_FOR_VFI（USB 断流？）")
            return
        }

        bgExecutor.execute {
            // 写到 app 内 recordings/slowmo_<ts>/result.mp4 → 跟普通录制并列在 Gallery 里
            val ts = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
                .format(java.util.Date())
            val sessionDir = File(mainActivity.recordingManager.recordingsDir,
                "slowmo_$ts").apply { mkdirs() }
            val outFile = File(sessionDir, "result.mp4")

            val rgbCopy: List<VfiOfflineProcessor.RgbFrame>
            val evCopy: List<VfiOfflineProcessor.EventBatch>
            synchronized(recordLock) {
                rgbCopy = rgbFrames.toList()
                evCopy = eventBatches.toList()
            }

            val processor = VfiOfflineProcessor(
                requireContext(), warper!!, INTERMEDIATES_PER_PAIR
            )
            processor.onProgress = { p, msg ->
                handler.post {
                    if (view == null) return@post
                    progress.progress = (p * 100).toInt()
                    tvStatus.text = msg
                }
            }

            try {
                val result = processor.process(rgbCopy, evCopy, outFile)
                // 写 meta.json 让 Gallery 显示元信息
                if (result.exists() && result.length() >= 1024) {
                    File(sessionDir, "meta.json").writeText(buildString {
                        appendLine("{")
                        appendLine("  \"type\": \"slowmo\",")
                        appendLine("  \"device\": \"B0 VfiBulletTime\",")
                        appendLine("  \"format\": \"MP4\",")
                        appendLine("  \"intermediates_per_pair\": $INTERMEDIATES_PER_PAIR,")
                        appendLine("  \"rgb_frames\": $rgbCount,")
                        appendLine("  \"file_size\": ${result.length()},")
                        appendLine("  \"duration_ms\": ${rgbCount * INTERMEDIATES_PER_PAIR * 1000L / 30}")
                        append("}")
                    })
                }
                // 也复制到公共 Movies/HandyEvent/，相册和文件管理器能看到
                val publishedUri = if (result.exists() && result.length() >= 1024) {
                    publishToGallery(result)
                } else null

                handler.post {
                    if (view == null) return@post
                    progress.visibility = View.GONE
                    val exists = result.exists()
                    val size = if (exists) result.length() else 0L
                    tvResult.visibility = View.VISIBLE
                    if (!exists || size < 1024) {
                        tvHint.text = "失败：MP4 没生成"
                        tvStatus.text = "Mp4Encoder 没写出文件（${if (exists) "$size bytes" else "不存在"}）。adb logcat -s Mp4Encoder:* 看原因"
                        tvResult.text = "📁 应在: ${result.absolutePath}\n📂 PNG dump: ${result.parentFile.absolutePath}/${result.nameWithoutExtension}_dump/"
                        btnRecord.isEnabled = true
                    } else {
                        tvHint.text = if (evCoverageWarning != null) "完成（但中途断流）" else "完成 ✓"
                        tvStatus.text = "${rgbCount * INTERMEDIATES_PER_PAIR} 帧 · ${size / 1024} KB" +
                            (evCoverageWarning?.let { "\n$it" } ?: "")
                        val whereText = if (publishedUri != null) {
                            "📁 已存入相册：Movies/HandyEvent/${result.name}"
                        } else {
                            "📁 ${result.absolutePath}（相册发布失败，看 logcat）"
                        }
                        tvResult.text = whereText
                        enterPlaybackMode(result)
                    }
                }
            } catch (e: Throwable) {
                Log.e(TAG, "处理失败", e)
                handler.post {
                    if (view == null) return@post
                    progress.visibility = View.GONE
                    tvHint.text = "失败"
                    tvStatus.text = "处理失败: ${e.javaClass.simpleName}: ${e.message}"
                    btnRecord.isEnabled = true
                }
            } finally {
                rgbCopy.forEach { runCatching { it.bmp.recycle() } }
            }
        }
    }

    /**
     * 把 app-private MP4 发布到公共 Movies/HandyEvent/。
     * Android 10+ 走 MediaStore（不需要存储权限），<10 直接复制到 /sdcard/Movies/。
     * 返回 Uri，null = 发布失败（但 app 自己的副本还在）。
     */
    private fun publishToGallery(src: java.io.File): android.net.Uri? {
        return try {
            val ctx = requireContext()
            val name = src.name
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                // 走 MediaStore（Android 10+ 推荐）
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Video.Media.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(android.provider.MediaStore.Video.Media.RELATIVE_PATH, "Movies/HandyEvent")
                    put(android.provider.MediaStore.Video.Media.IS_PENDING, 1)
                }
                val resolver = ctx.contentResolver
                val uri = resolver.insert(
                    android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return null
                resolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                }
                // mark not pending → 相册立刻可见
                val done = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Video.Media.IS_PENDING, 0)
                }
                resolver.update(uri, done, null, null)
                uri
            } else {
                // 老版本：直接复制到 /sdcard/Movies/HandyEvent/
                val movies = android.os.Environment.getExternalStoragePublicDirectory(
                    android.os.Environment.DIRECTORY_MOVIES
                )
                val handyDir = java.io.File(movies, "HandyEvent").apply { mkdirs() }
                val dst = java.io.File(handyDir, name)
                src.inputStream().use { input ->
                    dst.outputStream().use { input.copyTo(it) }
                }
                // 触发 MediaScanner 让相册收录
                android.media.MediaScannerConnection.scanFile(
                    ctx, arrayOf(dst.absolutePath), arrayOf("video/mp4"), null
                )
                android.net.Uri.fromFile(dst)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "publishToGallery 失败", e)
            null
        }
    }

    /** 处理完成 → 切到播放模式：隐藏相机预览，VideoView 自动播 MP4 */
    private fun enterPlaybackMode(mp4: File) {
        previewRgb.visibility = View.GONE
        btnRecord.visibility = View.GONE
        btnAgain.visibility = View.VISIBLE
        videoResult.visibility = View.VISIBLE

        val mc = MediaController(requireContext())
        mc.setAnchorView(videoResult)
        videoResult.setMediaController(mc)
        videoResult.setVideoURI(android.net.Uri.fromFile(mp4))
        videoResult.setOnPreparedListener { mp ->
            mp.isLooping = true   // 循环播，方便用户反复看上下对比
            videoResult.start()
        }
        videoResult.setOnErrorListener { _, what, extra ->
            tvStatus.text = "播放失败 ($what/$extra) — 文件 OK，可用 ADB pull 出来另存"
            true
        }
    }

    /** 播放模式 → 录制模式：用户按"再录一段" */
    private fun exitPlaybackMode() {
        runCatching { videoResult.stopPlayback() }
        videoResult.visibility = View.GONE
        previewRgb.visibility = View.VISIBLE
        btnAgain.visibility = View.GONE
        btnRecord.visibility = View.VISIBLE
        btnRecord.isEnabled = warperReady.get()
        tvHint.text = "准备 — 按下方按钮录 1 秒"
        tvResult.visibility = View.GONE
    }

    private fun showFatal(msg: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("无法开启子弹时间")
            .setMessage(msg)
            .setPositiveButton("返回") { _, _ -> mainActivity.closeOverlay() }
            .show()
    }

    /** 事件流活性 LED：绿=正常，红=断流。500ms 刷一次；onStop 的 removeCallbacksAndMessages 停掉 */
    private val streamLedTick = object : Runnable {
        override fun run() {
            if (view == null) return
            val silent = lastEventSeenMs == 0L ||
                SystemClock.elapsedRealtime() - lastEventSeenMs > 800
            ledStream.backgroundTintList = android.content.res.ColorStateList.valueOf(
                requireContext().getColor(if (silent) R.color.brand_red else R.color.brand_green))
            tvStream.text = if (silent) "事件流 · 断流" else "事件流 · 正常"
            handler.postDelayed(this, 500)
        }
    }

    override fun onStart() {
        super.onStart()
        mainActivity.suspendMainConsumers = true
        mainActivity.eventStreamRepo.addEventListener(eventListener)
        handler.post(streamLedTick)
    }

    override fun onStop() {
        super.onStop()
        mainActivity.eventStreamRepo.removeEventListener(eventListener)
        mainActivity.suspendMainConsumers = false
        isRecording.set(false)
        handler.removeCallbacksAndMessages(null)
    }

    override fun onRequestPermissionsResult(req: Int, p: Array<String>, r: IntArray) {
        if (req == PERM_REQ && r.firstOrNull() == PackageManager.PERMISSION_GRANTED) startRgbCameraWhenSettled()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        runCatching { videoResult.stopPlayback() }
        runCatching { cameraProvider?.unbindAll() }
        runCatching {
            cameraExecutor.shutdown()
            if (!cameraExecutor.awaitTermination(1, java.util.concurrent.TimeUnit.SECONDS)) {
                cameraExecutor.shutdownNow()
            }
        }
        runCatching {
            bgExecutor.shutdown()
            if (!bgExecutor.awaitTermination(2, java.util.concurrent.TimeUnit.SECONDS)) {
                bgExecutor.shutdownNow()
            }
        }
        synchronized(recordLock) {
            rgbFrames.forEach { runCatching { it.bmp.recycle() } }
            rgbFrames.clear()
            eventBatches.clear()
        }
        warper?.release(); warper = null
        warperReady.set(false)
    }

    private fun startRgbCamera() {
        val future = ProcessCameraProvider.getInstance(requireContext())
        future.addListener({
            try {
                cameraProvider = future.get()
                val resSel = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(RGB_W, RGB_H),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER)
                    )
                    .build()
                val preview = Preview.Builder()
                    .setResolutionSelector(resSel)
                    .build().also { it.setSurfaceProvider(previewRgb.surfaceProvider) }
                val analysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resSel)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build().also { it.setAnalyzer(cameraExecutor, analyzer) }

                cameraProvider?.unbindAll()
                cameraProvider?.bindToLifecycle(
                    viewLifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview, analysis
                )
            } catch (e: Throwable) {
                Log.e(TAG, "RGB 启动失败", e)
                tvStatus.text = "RGB 启动失败"
            }
        }, ContextCompat.getMainExecutor(requireContext()))
    }
}
