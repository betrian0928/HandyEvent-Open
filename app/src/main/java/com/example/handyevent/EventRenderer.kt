package com.example.handyevent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.os.Build
import android.view.SurfaceHolder
import android.view.Surface
import android.view.SurfaceView
import java.nio.IntBuffer
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.math.exp

class EventRenderer(private val surface: SurfaceView) : SurfaceHolder.Callback {

    enum class DisplayMode { ACCUMULATION, TIME_SURFACE }

    data class PerformanceSnapshot(
        val backend: String = "Canvas",
        val fps: Float = 0f,
        val frameWorkMs: Float = 0f,
        val maxFrameGapMs: Float = 0f,
        val maxBatchGapMs: Float = 0f,
        val queueDepth: Int = 0,
        val queueOverflows: Long = 0,
        val previewDivisor: Int = 1
    )

    companion object {
        const val CAM_W      = 1280
        const val CAM_H      = 720
        private const val TARGET_REFRESH_HZ = 60f
        private const val TAU_MS_DEF = 30f
        private const val MAX_AGE_MS = 300
        private const val WHITE      = 0xFFFFFFFF.toInt()
        private const val PREVIEW_RATE_INITIAL = 4_000_000.0
        private const val PREVIEW_RATE_MIN = 1_000_000.0
        // Below 131,072 events/frame × 60 Hz, leaving headroom to drain bursts.
        private const val PREVIEW_RATE_MAX = 7_000_000.0
        private const val PREVIEW_BURST_EVENTS = 180_000.0
        private const val MAX_PREVIEW_EVENTS_PER_FRAME = 131_072

        // Metavision Dark palette
        private const val ACCUM_BG   = 0xFF1E2534.toInt()   // dark blue-gray background
        private const val ACCUM_ON   = 0xFFFFFFFF.toInt()   // ON  → white
        private const val ACCUM_OFF  = 0xFF407EC8.toInt()   // OFF → blue  RGB(64,126,200)
    }

    /** Rendering mode: Metavision accumulation window or classic Time Surface. */
    @Volatile var displayMode: DisplayMode = DisplayMode.ACCUMULATION

    /** Accumulation window in ms (Metavision default = 10ms). */
    @Volatile var accumulationMs: Int = 10

    /** Sensor-time advance per wall-clock period; playback changes this for 0.5–4×. */
    @Volatile var timelineRate: Float = 1f

    private val holder = surface.holder

    private val lastTs  = IntArray(CAM_W * CAM_H) { -1 }
    private val lastPol = ByteArray(CAM_W * CAM_H)
    @Volatile var nowTs = 0
        private set

    @Volatile var performanceSnapshot = PerformanceSnapshot()
        private set

    var syncManager: SyncManager? = null

    @Volatile var hotPixelMask:      BooleanArray?     = null
    @Volatile var hotPixelDetector:  HotPixelDetector? = null
    /**
     * 当前硬件 ROI 的边界框，**仅用于叠加显示**，不参与事件过滤。
     * 真正的过滤在传感器片上完成（`SensorConfigController.setRoi`）。
     * 由 `MainActivity.applyRoi` 与硬件配置同步赋值；null = 全幅，不画框。
     */
    @Volatile var roiRect: android.graphics.Rect?      = null

    // Exp-decay LUT
    private val expLut = IntArray(MAX_AGE_MS + 1)
    @Volatile private var tauMs = TAU_MS_DEF
    init { holder.addCallback(this); rebuildLut(TAU_MS_DEF) }

    fun setTau(ms: Float) {
        tauMs = ms.coerceAtLeast(1f)
        rebuildLut(tauMs)
    }
    private fun rebuildLut(tau: Float) {
        for (i in expLut.indices)
            expLut[i] = (exp(-i / tau) * 255).toInt().coerceIn(0, 255)
    }

    private val renderW = CAM_W
    private val renderH = CAM_H
    private var pixels = IntArray(CAM_W * CAM_H) { WHITE }
    private var bitmap = Bitmap.createBitmap(CAM_W, CAM_H, Bitmap.Config.ARGB_8888)
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    // 复用 RectF 避免每帧分配（hot draw path）
    private val tmpFitRect = RectF()
    private val tmpDrawRect = RectF()
    private val roiPaint    = Paint().apply {
        color = Color.YELLOW; style = Paint.Style.STROKE; strokeWidth = 2f
    }

    // ── SPSC dirty-pixel queue ─────────────────────────────────────────────
    // One full-resolution source index is queued at most once until consumed.
    // Unlike the previous AtomicInteger/getAndSet buffer, this ring cannot reset
    // underneath the producer and never strands a pixel when capacity is hit.
    @Volatile private var dirtyQueue = DirtyPixelQueue(CAM_W * CAM_H)
    // GLES compute consumes the timestamp queue directly. Canvas fallback uses
    // the dirty-pixel queue after applying due events on the render thread.
    @Volatile private var gpuEventIngestActive = false
    @Volatile private var timelineQueue = EventTimelineQueue()
    private var previewBudgetEvents = PREVIEW_BURST_EVENTS
    private var previewBudgetWallNs = System.nanoTime()
    @Volatile private var adaptivePreviewRate = PREVIEW_RATE_INITIAL
    private val previewDivisorPeak = java.util.concurrent.atomic.AtomicInteger(1)
    private var stablePreviewSeconds = 0

    // Active list maintained exclusively by render thread
    private val dirtySet    = BooleanArray(CAM_W * CAM_H)
    private val activeList  = IntArray(CAM_W * CAM_H)
    private var activeSize  = 0

    // ── Lifecycle ─────────────────────────────────────────────────────────
    @Volatile private var shouldRender = false
    @Volatile private var running      = false
    @Volatile private var resetRequested = true
    private var renderThread: Thread?  = null

    private val presentationClock = PeriodicPresentationClock()
    @Volatile private var lastBatchWallNs = 0L
    private val maxBatchGapNs = AtomicLong(0L)

    fun start() {
        // Swapping the queue avoids resetting sequence counters underneath a
        // USB batch that may already be finishing during reconnect.
        dirtyQueue = DirtyPixelQueue(CAM_W * CAM_H)
        timelineQueue = EventTimelineQueue()
        previewBudgetEvents = PREVIEW_BURST_EVENTS
        previewBudgetWallNs = System.nanoTime()
        adaptivePreviewRate = PREVIEW_RATE_INITIAL
        previewDivisorPeak.set(1)
        stablePreviewSeconds = 0
        lastTs.fill(-1); lastPol.fill(0); nowTs = 0
        presentationClock.reset()
        lastBatchWallNs = 0L; maxBatchGapNs.set(0L)
        resetRequested = true
        shouldRender = true
    }

    private fun bgColor() = if (displayMode == DisplayMode.ACCUMULATION) ACCUM_BG else WHITE

    fun stop() {
        shouldRender = false; nowTs = 0; presentationClock.reset()
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        android.util.Log.e("EventRenderer", "surfaceCreated, currentRotation=${getDisplayRotationDegrees()}")
        running = true
        val targetRefreshHz = preferredRefreshRate()
        renderThread = Thread({
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    holder.surface.setFrameRate(
                        targetRefreshHz, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE
                    )
                }
            }
            val gpuCandidate = OpenGlEventBackend(holder.surface)
            var gpu = gpuCandidate.takeIf { it.initialize() }
            var gpuFailure = if (gpu == null) gpuCandidate.initializationError else null
            gpuEventIngestActive = gpu != null
            val frameNs = (1_000_000_000.0 / targetRefreshHz).toLong()
            var nextFrameNs = System.nanoTime()
            var statsStartNs = nextFrameNs
            var statsFrames = 0
            var statsWorkNs = 0L
            var lastFrameStartNs = 0L
            var statsMaxFrameGapNs = 0L
            while (running) {
                // Sample before draining. The post-render depth is usually near
                // zero and hides the burst that actually determined frame cost.
                val queueAtFrameStart = timelineQueue
                val depthBeforeRender = queueAtFrameStart.depth()
                val t0 = System.nanoTime()
                if (lastFrameStartNs != 0L) {
                    statsMaxFrameGapNs = maxOf(statsMaxFrameGapNs, t0 - lastFrameStartNs)
                }
                lastFrameStartNs = t0
                val currentGpu = gpu
                val frameWorkNs: Long
                if (currentGpu != null) {
                    if (resetRequested) {
                        resetRequested = false
                        currentGpu.clearState()
                    }
                    val active = shouldRender && nowTs != 0
                    val displayTime = if (active) advanceDisplayClock(targetRefreshHz) else 0
                    val frame = holder.surfaceFrame
                    currentGpu.render(
                        source = this@EventRenderer,
                        displayNow = displayTime,
                        active = active,
                        mode = displayMode,
                        accumulationMs = effectiveAccumulationMs(),
                        fadeTailMs = effectiveFadeTailMs(),
                        tauMs = tauMs,
                        rotation = manualRotation,
                        roi = roiRect,
                        surfaceWidth = frame.width(),
                        surfaceHeight = frame.height()
                    )
                    // eglSwapBuffers may wait for VSYNC. That wait means pacing
                    // is healthy, not that event processing exceeded its budget.
                    frameWorkNs = System.nanoTime() - t0
                    if (!currentGpu.swapBuffers()) {
                        android.util.Log.e("EventRenderer", "eglSwapBuffers failed; switching to Canvas")
                        currentGpu.release()
                        gpu = null
                        gpuFailure = "eglSwapBuffers failed"
                        gpuEventIngestActive = false
                        resetRequested = true
                    }
                } else {
                    renderFrame(targetRefreshHz)
                    frameWorkNs = System.nanoTime() - t0
                }
                val queue = timelineQueue

                statsFrames++
                statsWorkNs += frameWorkNs
                val statsNow = System.nanoTime()
                if (statsNow - statsStartNs >= 1_000_000_000L) {
                    val elapsed = statsNow - statsStartNs
                    val measuredFps = statsFrames * 1_000_000_000f / elapsed
                    val maxGapMs = statsMaxFrameGapNs / 1_000_000f
                    if (gpu != null) {
                        val overloaded = measuredFps < 55f || maxGapMs > 28f ||
                            depthBeforeRender > 262_144
                        val comfortablyStable = measuredFps >= 58f && maxGapMs < 24f &&
                            depthBeforeRender < 65_536
                        when {
                            overloaded -> {
                                adaptivePreviewRate = (adaptivePreviewRate * 0.65)
                                    .coerceAtLeast(PREVIEW_RATE_MIN)
                                stablePreviewSeconds = 0
                            }
                            comfortablyStable -> {
                                stablePreviewSeconds++
                                // Five stable seconds, then only a 5% probe. This avoids the
                                // former 10%-per-second ramp that overshot around 4–5 seconds.
                                if (stablePreviewSeconds >= 5) {
                                    adaptivePreviewRate = (adaptivePreviewRate * 1.05)
                                        .coerceAtMost(PREVIEW_RATE_MAX)
                                    stablePreviewSeconds = 0
                                }
                            }
                            else -> stablePreviewSeconds = 0
                        }
                    }
                    performanceSnapshot = PerformanceSnapshot(
                        backend = if (gpu != null) "OpenGL ES 3.1 Compute"
                            else "Canvas: ${gpuFailure ?: "unknown GPU initialization error"}",
                        fps = measuredFps,
                        frameWorkMs = statsWorkNs / statsFrames.coerceAtLeast(1) / 1_000_000f,
                        maxFrameGapMs = statsMaxFrameGapNs / 1_000_000f,
                        maxBatchGapMs = maxBatchGapNs.getAndSet(0L) / 1_000_000f,
                        queueDepth = depthBeforeRender,
                        queueOverflows = queue.overflowCount(),
                        previewDivisor = previewDivisorPeak.getAndSet(1)
                    )
                    statsStartNs = statsNow; statsFrames = 0; statsWorkNs = 0L
                    statsMaxFrameGapNs = 0L
                }

                // Monotonic deadline pacing avoids Thread.sleep(ms) truncation
                // jitter and does not accumulate delay after an over-budget frame.
                nextFrameNs += frameNs
                val remaining = nextFrameNs - System.nanoTime()
                if (remaining > 0) LockSupport.parkNanos(remaining)
                else if (remaining < -frameNs) nextFrameNs = System.nanoTime()
            }
            gpu?.release()
            gpuEventIngestActive = false
        }, "evt-render").also { it.isDaemon = true; it.start() }
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        android.util.Log.e("EventRenderer", "surfaceChanged ${width}x${height}, rotation=${getDisplayRotationDegrees()}")
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        running = false; renderThread?.join(); renderThread = null
    }

    // ── Event ingestion — USB thread, NO lock ─────────────────────────────
    fun pushEventsBatch(
        xypBuf: IntArray,
        tsBuf: IntArray,
        count: Int,
        offset: Int = 0,
        publishClock: Boolean = true
    ) {
        val start = offset.coerceAtLeast(0)
        val end = minOf(start + count.coerceAtLeast(0), xypBuf.size, tsBuf.size)
        val processedCount = (end - start).coerceAtLeast(0)
        if (processedCount > 0) {
            val batchWallNs = System.nanoTime()
            val previousBatchNs = lastBatchWallNs
            if (previousBatchNs != 0L) recordMax(maxBatchGapNs, batchWallNs - previousBatchNs)
            lastBatchWallNs = batchWallNs
        }
        val inputMaxTs = if (processedCount > 0) maxOf(nowTs, tsBuf[end - 1]) else nowTs
        val detector = hotPixelDetector

        if (detector != null) {
            for (i in start until end) {
                val packed = xypBuf[i]
                val x = packed ushr 11
                val y = (packed ushr 1) and 0x3FF
                if (x in 0 until CAM_W && y in 0 until CAM_H) {
                    detector.increment(y * CAM_W + x)
                }
            }
        }

        val sampleLimit = previewSampleLimit(processedCount)
        val divisor = if (sampleLimit > 0)
            ((processedCount + sampleLimit - 1) / sampleLimit).coerceAtLeast(1) else 1
        previewDivisorPeak.getAndUpdate { old -> maxOf(old, divisor) }
        val accepted = timelineQueue.offerSampledBatch(
            xypBuf, tsBuf, start, processedCount, sampleLimit
        )
        // Never advance presentation beyond events that actually entered the preview queue.
        // RAW recording is independent and remains lossless even when this preview queue is full.
        if (publishClock && accepted > 0) {
            nowTs = maxOf(nowTs, timelineQueue.lastAcceptedTimestamp())
        }
        if (processedCount > 0) syncManager?.feedEvents(inputMaxTs, processedCount)
    }

    /** USB/playback producer thread only. Token bucket protects fixed-rate presentation. */
    private fun previewSampleLimit(eventCount: Int): Int {
        if (eventCount <= 0) return 0
        val nowNs = System.nanoTime()
        val elapsedNs = (nowNs - previewBudgetWallNs).coerceIn(0L, 250_000_000L)
        previewBudgetWallNs = nowNs
        previewBudgetEvents = minOf(
            PREVIEW_BURST_EVENTS,
            previewBudgetEvents + elapsedNs * adaptivePreviewRate / 1_000_000_000.0
        )
        val allowed = minOf(eventCount, previewBudgetEvents.toInt().coerceAtLeast(1))
        previewBudgetEvents = (previewBudgetEvents - allowed).coerceAtLeast(0.0)
        return allowed
    }

    /**
     * Advance playback time even when the recording contains no events.
     * Live ingestion never calls this; it exists so a quiet interval fades
     * smoothly instead of freezing at its last event and jumping at the next one.
     */
    fun advanceEventClock(timestampUs: Int) {
        if (timestampUs > nowTs) nowTs = timestampUs
    }

    // ── Render — render thread only ───────────────────────────────────────
    private fun renderFrame(targetRefreshHz: Float) {
        if (resetRequested) {
            resetRequested = false
            resetCpuPreview()
        }

        if (!shouldRender || nowTs == 0) {
            lockAndDraw { it.drawColor(bgColor()) }
            return
        }

        val requestedNow = advanceDisplayClock(targetRefreshHz)
        applyDueEventsToCpu(requestedNow)
        val now = timelineQueue.safePresentationTimestamp(requestedNow)

        // 1. Drain the full-resolution queue used only by Canvas fallback.
        dirtyQueue.drain { sourceIdx ->
            val sourceTs = lastTs[sourceIdx]
            if (sourceTs < 0) return@drain
            if (!dirtySet[sourceIdx]) {
                dirtySet[sourceIdx] = true
                activeList[activeSize++] = sourceIdx
            }
        }

        if (activeSize == 0) {
            lockAndDraw { canvas ->
                canvas.drawColor(if (displayMode == DisplayMode.ACCUMULATION) ACCUM_BG else Color.BLACK)
                drawBitmapRotated(canvas, bitmap, bitmapPaint)
            }
            return
        }

        // 2. Process only active pixels — track dirty row range for setPixels optimisation
        var minY = renderH; var maxY = 0
        var newSize = 0
        val isAccum = displayMode == DisplayMode.ACCUMULATION
        val winUs   = effectiveAccumulationMs() * 1000L
        val fadeUs  = effectiveFadeTailMs() * 1000L
        val bg      = bgColor()

        for (i in 0 until activeSize) {
            val idx = activeList[i]
            val t   = lastTs[idx]

            if (t < 0) { pixels[idx] = bg; dirtySet[idx] = false; continue }

            val ageMs = ((now - t) / 1000).coerceIn(0, MAX_AGE_MS)

            val color = if (isAccum) {
                val ageUs = (now - t).toLong().coerceAtLeast(0L)
                val eventColor = if (lastPol[idx] == 1.toByte()) ACCUM_ON else ACCUM_OFF
                when {
                    ageUs <= winUs -> eventColor
                    ageUs >= winUs + fadeUs -> bg
                    else -> {
                        val alpha = (((winUs + fadeUs - ageUs) * 255L) / fadeUs)
                            .toInt().coerceIn(0, 255)
                        blendArgb(bg, eventColor, alpha)
                    }
                }
            } else {
                // ── Time Surface: exponential decay ──
                val intens = expLut[ageMs]
                if (intens == 0) {
                    WHITE
                } else {
                    val fade = 255 - intens
                    if (lastPol[idx] == 1.toByte())
                        0xFF000000.toInt() or (255 shl 16) or (fade shl 8) or fade
                    else
                        0xFF000000.toInt() or (fade shl 16) or (fade shl 8) or 255
                }
            }

            pixels[idx] = color
            // Every changed pixel expands the dirty row span, including pixels fading to bg.
            val row = idx / renderW
            if (row < minY) minY = row
            if (row > maxY) maxY = row
            if (color == bg) {
                dirtySet[idx] = false   // fully faded/expired → remove from active list
            } else {
                activeList[newSize++] = idx
            }
        }
        activeSize = newSize

        // 3. Upload only the rows that changed (saves 30-70% of setPixels work
        //    when motion is localised; worst case = full frame = same as before)
        if (minY <= maxY) {
            bitmap.setPixels(pixels, minY * renderW, renderW,
                0, minY, renderW, maxY - minY + 1)
        }

        lockAndDraw { canvas ->
            canvas.drawColor(Color.BLACK)
            drawBitmapRotated(canvas, bitmap, bitmapPaint)
        }
    }

    /**
     * Periodic presentation clock shared by Canvas and OpenGL.
     *
     * It advances in exact sensor-time periods derived from wall time and never
     * waits for a USB/file batch. If the compositor skips a refresh, intermediate
     * presentation timestamps are skipped rather than replayed in a burst.
     */
    private fun advanceDisplayClock(targetRefreshHz: Float): Int {
        return presentationClock.advance(
            latestInputTimestampUs = nowTs,
            wallNs = System.nanoTime(),
            targetRefreshHz = targetRefreshHz,
            rate = timelineRate
        )
    }

    /** Two-period over-accumulation prevents temporal holes at 60 Hz. */
    private fun effectiveAccumulationMs(): Int =
        maxOf(
            accumulationMs,
            kotlin.math.ceil(presentationClock.observedFramePeriodUs * 2.0 / 1_000.0).toInt()
        )

    /** One display period of soft decay avoids a hard all-pixel cutoff. */
    private fun effectiveFadeTailMs(): Int =
        kotlin.math.ceil(presentationClock.observedFramePeriodUs / 1_000.0)
            .toInt().coerceIn(8, 20)

    private fun blendArgb(background: Int, foreground: Int, alpha: Int): Int {
        val inverse = 255 - alpha
        val r = (((foreground ushr 16) and 0xFF) * alpha +
            ((background ushr 16) and 0xFF) * inverse) / 255
        val g = (((foreground ushr 8) and 0xFF) * alpha +
            ((background ushr 8) and 0xFF) * inverse) / 255
        val b = ((foreground and 0xFF) * alpha + (background and 0xFF) * inverse) / 255
        return 0xFF000000.toInt() or (r shl 16) or (g shl 8) or b
    }

    /** Apply only events due for this periodic frame; future events stay queued. */
    private fun applyDueEventsToCpu(presentationTimestampUs: Int) {
        val mask = hotPixelMask
        val shouldQueueDirty = !gpuEventIngestActive
        timelineQueue.drainUntil(
            presentationTimestampUs, MAX_PREVIEW_EVENTS_PER_FRAME
        ) { packed, timestamp ->
            val x = packed ushr 11
            val y = (packed ushr 1) and 0x3FF
            if (x !in 0 until CAM_W || y !in 0 until CAM_H) return@drainUntil
            val idx = y * CAM_W + x
            if (mask != null && mask[idx]) return@drainUntil
            lastTs[idx] = timestamp
            lastPol[idx] = (packed and 1).toByte()
            if (shouldQueueDirty) dirtyQueue.offer(idx)
        }
    }

    /**
     * Render-thread bridge for the GLES compute backend. Each pair written to
     * [destination] is packedXyp, timestampUs. The return value counts consumed
     * queue entries (including masked/invalid ones), allowing bounded draining
     * without leaving a filtered head segment stuck in the queue.
     */
    internal fun drainDueEventsTo(
        presentationTimestampUs: Int,
        destination: IntBuffer,
        maxItems: Int
    ): Int {
        val mask = hotPixelMask
        return timelineQueue.drainUntil(presentationTimestampUs, maxItems) { packed, timestamp ->
            val x = packed ushr 11
            val y = (packed ushr 1) and 0x3FF
            if (x !in 0 until CAM_W || y !in 0 until CAM_H) return@drainUntil
            val idx = y * CAM_W + x
            if (mask != null && mask[idx]) return@drainUntil
            destination.put(packed)
            destination.put(timestamp)
        }
    }

    /** Render-thread only; see EventTimelineQueue.safePresentationTimestamp. */
    internal fun safeGpuPresentationTimestamp(requestedTimestampUs: Int): Int =
        timelineQueue.safePresentationTimestamp(requestedTimestampUs)

    private fun recordMax(target: AtomicLong, value: Long) {
        var current = target.get()
        while (value > current && !target.compareAndSet(current, value)) current = target.get()
    }

    private fun preferredRefreshRate(): Float {
        return TARGET_REFRESH_HZ
    }

    @Suppress("unused")
    private fun drawBg() = lockAndDraw { it.drawColor(bgColor()) }

    private inline fun lockAndDraw(block: (Canvas) -> Unit) {
        val canvas: Canvas? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            holder.lockHardwareCanvas() else holder.lockCanvas()
        canvas ?: return
        try {
            block(canvas)
            val roi = roiRect
            if (roi != null && canvas.width > 0) {
                val dst = fitRect(canvas.width.toFloat(), canvas.height.toFloat())
                val sx = dst.width() / CAM_W; val sy = dst.height() / CAM_H
                canvas.drawRect(dst.left + roi.left * sx, dst.top + roi.top * sy,
                    dst.left + roi.right * sx, dst.top + roi.bottom * sy, roiPaint)
            }
        } finally { holder.unlockCanvasAndPost(canvas) }
    }

    /** Render-thread only. Canvas fallback is also kept at native resolution. */
    private fun resetCpuPreview() {
        val old = bitmap
        pixels = IntArray(renderW * renderH) { bgColor() }
        bitmap = Bitmap.createBitmap(renderW, renderH, Bitmap.Config.ARGB_8888)
        bitmap.setPixels(pixels, 0, renderW, 0, 0, renderW, renderH)
        if (!old.isRecycled) old.recycle()

        dirtySet.fill(false); activeSize = 0
    }

    private fun fitRect(cw: Float, ch: Float): RectF {
        val scale = minOf(cw / CAM_W, ch / CAM_H)
        val w = CAM_W * scale; val h = CAM_H * scale
        tmpFitRect.set((cw - w) / 2f, (ch - h) / 2f, (cw + w) / 2f, (ch + h) / 2f)
        return tmpFitRect
    }

    /** 手动设定的旋转角度（0, 90, 180, 270），默认 90° 适配横屏 */
    @Volatile var manualRotation: Int = 90

    private fun getDisplayRotationDegrees(): Int = manualRotation

    /**
     * 在已旋转的画布上绘制 CAM_W×CAM_H bitmap。
     * 使用 centerCrop 风格：铺满显示区域，超出部分裁剪。
     */
    private fun drawBitmapRotated(canvas: Canvas, bmp: Bitmap, paint: Paint) {
        val cw = canvas.width.toFloat()
        val ch = canvas.height.toFloat()
        val rot = getDisplayRotationDegrees()

        canvas.save()
        canvas.translate(cw / 2f, ch / 2f)
        canvas.rotate(rot.toFloat())

        // 旋转 90/270 后画布有效宽高互换
        val rotated = rot == 90 || rot == 270
        val effW = if (rotated) ch else cw
        val effH = if (rotated) cw else ch

        // centerCrop：取较大缩放系数，铺满区域（会裁剪长边）
        val scale = maxOf(effW / bmp.width, effH / bmp.height)
        val w = bmp.width * scale
        val h = bmp.height * scale

        tmpDrawRect.set(-w / 2f, -h / 2f, w / 2f, h / 2f)
        canvas.drawBitmap(bmp, null, tmpDrawRect, paint)
        canvas.restore()
    }

}
