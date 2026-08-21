package com.example.handyevent

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import org.opencv.android.Utils
import org.opencv.core.Mat
import org.opencv.imgproc.Imgproc
import java.io.File
import java.nio.ByteBuffer

/**
 * H.264 MP4 编码器（B0 用：把一堆 Bitmap 帧编成 MP4 文件）。
 *
 * 用法：
 *   val enc = Mp4Encoder(File("out.mp4"), W, H, fps = 30, bitrate = 8_000_000)
 *   enc.start()
 *   for (frame in frames) enc.encodeFrame(frame)
 *   enc.finish()
 *
 * 输入：ARGB Bitmap（任意分辨率，但要跟构造时一致）
 * 内部：bitmap → RGBA Mat → YUV NV12 → MediaCodec → MediaMuxer
 */
class Mp4Encoder(
    private val outFile: File,
    private val width: Int,
    private val height: Int,
    private val fps: Int = 30,
    private val bitrate: Int = 8_000_000
) {
    companion object {
        private const val TAG = "Mp4Encoder"
        private const val MIME = "video/avc"
        // 0 = 全部 I-frame（all-intra）→ 每帧自包含，moov 写残也能播一半
        // 短视频（<10s）选 0 性价比高，文件大一点但稳得多
        private const val IFRAME_INTERVAL_S = 0
        private const val TIMEOUT_US = 10_000L
    }

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var trackIdx = -1
    private var muxerStarted = false
    private var framesSent = 0L
    private var samplesWritten = 0L      // 真的进 muxer 的样本数（不含 CODEC_CONFIG）
    private val bufInfo = MediaCodec.BufferInfo()

    // RGBA → YUV 转换复用
    private val rgbaMat = Mat()
    private val yuvMat = Mat()
    // 预分配 yuv / nv12 buffer —— 不每帧 alloc（480 帧×1.4MB×2 = 1.3GB 堆压力消失）
    private val yuvBufReuse = ByteArray((width * height * 3) / 2)
    private val nv12BufReuse = ByteArray((width * height * 3) / 2)
    /** 编码器选 SemiPlanar (NV12) 时为 true；选 Planar (I420) 时为 false。start() 里设 */
    private var useSemiPlanar = true

    fun start() {
        require(width % 2 == 0 && height % 2 == 0) { "W/H 必须偶数" }

        // 查 encoder 支持的 color format，选一个能用的
        val codecList = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
        val encInfo = codecList.codecInfos.firstOrNull {
            it.isEncoder && MIME in it.supportedTypes
        } ?: throw IllegalStateException("找不到 $MIME 编码器")
        val supported = encInfo.getCapabilitiesForType(MIME).colorFormats
        // 顺序按现代 Android 偏好：NV12 优先；Flexible 实际多半也是 NV12；I420 仅作 fallback
        // 关键：Flexible 不能简单当 Planar 处理 —— 多数设备底层是 NV12，发 I420 字节 → 解出黑屏
        val preferOrder = intArrayOf(
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar,  // NV12 标准
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,    // 当 NV12 试
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar       // I420 兜底
        )
        val chosenFmt = preferOrder.firstOrNull { it in supported.toList() }
            ?: throw IllegalStateException("encoder 支持的 color formats: ${supported.toList()} 都不在我们能产的 YUV420 系列里")
        // 严格 Planar 才发 I420；其它（含 Flexible）都按 NV12 字节布局发送
        useSemiPlanar = (chosenFmt != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar)
        Log.i(TAG, "encoder=${encInfo.name}, chosen color format=0x${chosenFmt.toString(16)}, " +
                "semiPlanar=$useSemiPlanar (supported=${supported.toList().map { "0x${it.toString(16)}" }})")

        val format = MediaFormat.createVideoFormat(MIME, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, chosenFmt)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, IFRAME_INTERVAL_S)
        }

        codec = try {
            MediaCodec.createEncoderByType(MIME).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }.also { Log.i(TAG, "MediaCodec started OK ${width}x${height}") }
        } catch (e: Throwable) {
            Log.e(TAG, "❌ MediaCodec configure/start 失败", e)
            throw e
        }

        muxer = try {
            MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                .also { Log.i(TAG, "MediaMuxer created OK at ${outFile.absolutePath}") }
        } catch (e: Throwable) {
            Log.e(TAG, "❌ MediaMuxer 构造失败 path=${outFile.absolutePath}", e)
            runCatching { codec?.stop(); codec?.release() }
            codec = null
            throw e
        }
        framesSent = 0L
        samplesWritten = 0L
        muxerStarted = false
    }

    fun encodeFrame(bmp: Bitmap) {
        require(bmp.width == width && bmp.height == height) { "frame size mismatch" }
        val c = codec ?: return

        // 1. bitmap → RGBA Mat → YUV I420 → 按 encoder 偏好转 NV12 or 直接用 I420
        Utils.bitmapToMat(bmp, rgbaMat)
        Imgproc.cvtColor(rgbaMat, yuvMat, Imgproc.COLOR_RGBA2YUV_I420)
        yuvMat.get(0, 0, yuvBufReuse)
        val nv12 = if (useSemiPlanar) {
            i420ToNv12InPlace(yuvBufReuse, nv12BufReuse, width, height)
            nv12BufReuse
        } else {
            // encoder 要的是 Planar (I420)，直接送 yuvBufReuse 即可，无需重排
            yuvBufReuse
        }

        // 2. 排队到 codec
        val inIdx = c.dequeueInputBuffer(TIMEOUT_US)
        if (inIdx >= 0) {
            val inBuf = c.getInputBuffer(inIdx)!!
            inBuf.clear()
            inBuf.put(nv12)
            val ptsUs = framesSent * 1_000_000L / fps
            c.queueInputBuffer(inIdx, 0, nv12.size, ptsUs, 0)
            framesSent++
        } else {
            Log.w(TAG, "dequeueInputBuffer timeout, dropping frame")
        }

        // 3. 抽走已编码的（非阻塞）
        drain(false)
    }

    /** 编码结束：发 EOS、drain 完所有、关 muxer */
    fun finish() {
        val c = codec ?: return
        Log.i(TAG, "finish() framesSent=$framesSent  muxerStarted=$muxerStarted")

        // 尝试送 EOS，多等一会儿（500ms）确保 input buffer 拿得到
        var eosQueued = false
        var attempt = 0
        while (!eosQueued && attempt < 10) {
            val inIdx = c.dequeueInputBuffer(50_000L)   // 50ms × 10 = 500ms 总上限
            if (inIdx >= 0) {
                c.queueInputBuffer(inIdx, 0, 0,
                    framesSent * 1_000_000L / fps,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                eosQueued = true
            }
            attempt++
        }
        if (!eosQueued) Log.w(TAG, "couldn't queue EOS after ${attempt}×50ms — drain 可能不完整")

        // drain 时给一个绝对超时，避免 codec hang 时无限等
        try {
            drainWithDeadline(deadlineMs = System.currentTimeMillis() + 3000)
        } catch (e: Throwable) {
            Log.e(TAG, "drain 异常 — 已写 $samplesWritten samples", e)
        }

        runCatching { c.stop(); c.release() }
            .onFailure { Log.w(TAG, "codec.stop 失败: ${it.message}") }
        Log.i(TAG, "codec stopped, before muxer.stop  samplesWritten=$samplesWritten muxerStarted=$muxerStarted")

        // 关 muxer —— 这里 MOOV 才真的会被写入
        if (muxerStarted && samplesWritten > 0) {
            val stopOk = runCatching { muxer?.stop() }
                .onFailure { Log.e(TAG, "❌ muxer.stop 抛出 → MOOV 没写、视频 0 秒: ${it.javaClass.simpleName}: ${it.message}", it) }
                .isSuccess
            if (stopOk) Log.i(TAG, "✓ muxer.stop OK — MOOV 已写入")
        } else {
            Log.e(TAG, "❌ muxer 没启动 (started=$muxerStarted) 或 0 样本 ($samplesWritten) → 文件无效")
        }
        runCatching { muxer?.release() }
            .onFailure { Log.w(TAG, "muxer.release 失败: ${it.message}") }

        codec = null; muxer = null
        rgbaMat.release(); yuvMat.release()

        val sizeKb = outFile.length() / 1024
        Log.i(TAG, "MP4 done: ${outFile.absolutePath}  framesSent=$framesSent samplesWritten=$samplesWritten size=${sizeKb}KB")
        if (samplesWritten == 0L) {
            Log.e(TAG, "❌ 0 个样本写入 muxer — 视频文件无效（即使有 size 也是 0 秒）")
        }
    }

    private fun drainWithDeadline(deadlineMs: Long) {
        val c = codec ?: return
        val m = muxer ?: return
        while (System.currentTimeMillis() < deadlineMs) {
            val outIdx = c.dequeueOutputBuffer(bufInfo, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    // 在 EOS 后允许多等；非 EOS 阶段不会进这里（用旧 drain）
                    continue
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) {
                        Log.w(TAG, "format changed twice — 忽略后一次（部分设备会这样）")
                    } else {
                        trackIdx = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                        Log.i(TAG, "muxer started, track=$trackIdx")
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = c.getOutputBuffer(outIdx)
                    if (outBuf != null) {
                        if (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            bufInfo.size = 0
                        }
                        if (bufInfo.size > 0 && muxerStarted) {
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + bufInfo.size)
                            runCatching {
                                m.writeSampleData(trackIdx, outBuf, bufInfo)
                                samplesWritten++
                            }.onFailure { Log.w(TAG, "writeSampleData failed: ${it.message}") }
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
        Log.w(TAG, "drain hit deadline after ${(deadlineMs - System.currentTimeMillis()).coerceAtLeast(0)}ms remaining; samples=$samplesWritten")
    }

    private fun drain(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return
        while (true) {
            val outIdx = c.dequeueOutputBuffer(bufInfo, TIMEOUT_US)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return // 非 EOS 阶段：取完就走
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (muxerStarted) {
                        Log.w(TAG, "format changed twice — 忽略")
                    } else {
                        trackIdx = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                        Log.i(TAG, "muxer started, track=$trackIdx")
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = c.getOutputBuffer(outIdx)
                    if (outBuf != null) {
                        if (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                            bufInfo.size = 0
                        }
                        if (bufInfo.size > 0 && muxerStarted) {
                            outBuf.position(bufInfo.offset)
                            outBuf.limit(bufInfo.offset + bufInfo.size)
                            runCatching {
                                m.writeSampleData(trackIdx, outBuf, bufInfo)
                                samplesWritten++
                            }.onFailure { Log.w(TAG, "writeSampleData failed: ${it.message}") }
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false)
                    if (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }
    }

    /** I420 (planar) → NV12 (Y plane + interleaved UV)，就地写入 out（不分配）*/
    private fun i420ToNv12InPlace(i420: ByteArray, out: ByteArray, w: Int, h: Int) {
        val ySize = w * h
        val chromaSize = w * h / 4
        // Y plane: 直拷
        System.arraycopy(i420, 0, out, 0, ySize)
        val uStart = ySize
        val vStart = ySize + chromaSize
        for (i in 0 until chromaSize) {
            out[ySize + i * 2]     = i420[uStart + i]
            out[ySize + i * 2 + 1] = i420[vStart + i]
        }
    }
}
