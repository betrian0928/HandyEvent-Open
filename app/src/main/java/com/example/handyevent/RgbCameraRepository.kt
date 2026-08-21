package com.example.handyevent

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.CopyOnWriteArrayList

/**
 * RGB 摄像头数据源（单例）。
 *
 * 不持有 CameraX 生命周期（CameraX 跟 LifecycleOwner 强耦合，应由 Fragment 自己 bind）。
 * 这个仓库做的事：
 *
 * 1. **统一帧分发**：CalibrationFragment 用 Analyzer，将来 VFI Processor 也用 Analyzer，
 *    都把帧丢到这里，Repository 再广播给所有 [FrameListener]。
 *
 * 2. **Camera2 内参获取**：从 CameraCharacteristics 算像素空间下的 fx/fy/cx/cy/畸变，
 *    供标定和 VFI 使用。
 *
 * 3. **最新帧缓存**：标定的"手动点击"模式可以直接取最新帧而不订阅。
 *
 * ## 集成方式
 *
 * Fragment 端：
 * ```kotlin
 * val imageAnalysis = ImageAnalysis.Builder()
 *     .setBackpressureStrategy(STRATEGY_KEEP_ONLY_LATEST)
 *     .build()
 *     .also { it.setAnalyzer(executor, RgbCameraRepository.get().analyzer) }
 *
 * cameraProvider.bindToLifecycle(this, selector, preview, imageAnalysis)
 *
 * // 加载内参
 * RgbCameraRepository.get().loadIntrinsics(context, CameraSelector.LENS_FACING_BACK)
 * ```
 *
 * 任何消费者（标定、VFI）：
 * ```kotlin
 * RgbCameraRepository.get().addFrameListener { frame ->
 *     // frame.yBytes 是灰度数据，frame.width × frame.height
 * }
 * ```
 */
class RgbCameraRepository private constructor() {

    /** 一帧灰度图（Y 通道）+ 元数据 */
    data class FrameData(
        val yBytes: ByteArray,
        val width: Int,
        val height: Int,
        val timestampNs: Long
    ) {
        // 自定义 equals/hashCode 避免 IntelliJ 警告（ByteArray 内容相同判定）
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FrameData) return false
            return timestampNs == other.timestampNs && width == other.width
        }
        override fun hashCode(): Int = timestampNs.hashCode()
    }

    /** RGB 相机内参（像素空间）*/
    data class CameraIntrinsics(
        val fxPx: Float,
        val fyPx: Float,
        val cxPx: Float,
        val cyPx: Float,
        val width: Int,
        val height: Int,
        val distortion: FloatArray? = null
    )

    fun interface FrameListener {
        fun onFrame(frame: FrameData)
    }

    // ── 状态 ──────────────────────────────────────────────────────────────
    private val _intrinsics = MutableStateFlow<CameraIntrinsics?>(null)
    val intrinsics: StateFlow<CameraIntrinsics?> = _intrinsics.asStateFlow()

    @Volatile var latestFrame: FrameData? = null
        private set

    // ── 帧分发 ────────────────────────────────────────────────────────────
    private val listeners = CopyOnWriteArrayList<FrameListener>()

    fun addFrameListener(l: FrameListener) { listeners.add(l) }
    fun removeFrameListener(l: FrameListener) {
        listeners.remove(l)
        // 最后一个 listener 走了 → 释放 latestFrame + 整池，不长期占着 ~8MB
        if (listeners.isEmpty()) {
            latestFrame = null
            for (i in 0 until POOL_SIZE) byteArrayPool[i] = null
            poolByteSize = -1
            poolNextIdx = 0
        }
    }

    // 4 槽 ByteArray pool（消除 60MB/s GC 压力 = 1080p×30fps 时的 2MB/frame）
    // 旋转使用：每帧写一个新槽，latestFrame.yBytes 在 ~3 帧后会被覆盖。
    // 契约：消费者不要把 yBytes 引用保留超过 ~100ms（3 帧），需要稳定就 copy。
    private val POOL_SIZE = 4
    private val byteArrayPool = arrayOfNulls<ByteArray>(POOL_SIZE)
    private var poolNextIdx = 0
    private var poolByteSize = -1

    private fun acquireByteArray(size: Int): ByteArray {
        // 分辨率变化时整池作废
        if (size != poolByteSize) {
            for (i in 0 until POOL_SIZE) byteArrayPool[i] = null
            poolByteSize = size
            poolNextIdx = 0
        }
        val arr = byteArrayPool[poolNextIdx] ?: ByteArray(size).also { byteArrayPool[poolNextIdx] = it }
        poolNextIdx = (poolNextIdx + 1) % POOL_SIZE
        return arr
    }

    /**
     * 给 ImageAnalysis 用的 Analyzer。直接传给 `imageAnalysis.setAnalyzer(executor, this.analyzer)`。
     * 提取 Y 通道（灰度），分发给所有 listener。
     *
     * 注意：[FrameData.yBytes] 来自一个 4 槽循环 pool。消费者在 listener 回调内同步读是安全的；
     * 通过 [latestFrame] 异步读则只能保证大约 100ms 有效，超过需要自己 copy。
     */
    val analyzer: ImageAnalysis.Analyzer = ImageAnalysis.Analyzer { image ->
        try {
            val yPlane = image.planes[0]
            val ySize = yPlane.buffer.remaining()
            val yBytes = acquireByteArray(ySize)
            yPlane.buffer.get(yBytes)
            val frame = FrameData(yBytes, image.width, image.height, image.imageInfo.timestamp)
            latestFrame = frame
            for (l in listeners) {
                try { l.onFrame(frame) }
                catch (e: Throwable) { ErrorReporter.warn(TAG, "Frame listener crashed: ${e.message}") }
            }
        } catch (e: Throwable) {
            ErrorReporter.warn(TAG, "Frame extraction failed: ${e.message}")
        } finally {
            image.close()
        }
    }

    // ── Camera2 内参获取 ─────────────────────────────────────────────────

    /**
     * 加载 RGB 相机的内参。从 CameraCharacteristics 计算像素空间下的 fx/fy/cx/cy。
     *
     * @param lensFacing CameraSelector.LENS_FACING_BACK 或 LENS_FACING_FRONT
     * @param targetWidth 预期使用的预览分辨率宽度（用来缩放 cx/cy）
     */
    fun loadIntrinsics(
        context: Context,
        lensFacing: Int = CameraSelector.LENS_FACING_BACK,
        targetWidth: Int = 1920,
        targetHeight: Int = 1080
    ) {
        try {
            val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val cameraIds = cm.cameraIdList
            val cameraId = cameraIds.firstOrNull { id ->
                val ch = cm.getCameraCharacteristics(id)
                val facing = ch.get(CameraCharacteristics.LENS_FACING)
                (lensFacing == CameraSelector.LENS_FACING_BACK && facing == CameraCharacteristics.LENS_FACING_BACK) ||
                (lensFacing == CameraSelector.LENS_FACING_FRONT && facing == CameraCharacteristics.LENS_FACING_FRONT)
            } ?: run {
                ErrorReporter.warn(TAG, "找不到目标 RGB 相机")
                return
            }

            val ch = cm.getCameraCharacteristics(cameraId)

            val focalsMm = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
            val sensorSize = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val pixelArray = ch.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)

            if (focalsMm == null || sensorSize == null || pixelArray == null) {
                ErrorReporter.warn(TAG, "Camera2 特性缺失，无法算 RGB 内参")
                return
            }

            val focalMm = focalsMm[0]   // 通常只有一个值（定焦）或第一项是最小焦距
            // 像素空间下的焦距：focal_px = focal_mm × pixel_size_px / sensor_size_mm
            // 等价于 focal_mm × image_width_px / sensor_width_mm
            val fxPx = focalMm * targetWidth / sensorSize.width
            val fyPx = focalMm * targetHeight / sensorSize.height

            val intrin = CameraIntrinsics(
                fxPx = fxPx,
                fyPx = fyPx,
                cxPx = targetWidth / 2f,
                cyPx = targetHeight / 2f,
                width = targetWidth,
                height = targetHeight,
                distortion = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P)
                    ch.get(CameraCharacteristics.LENS_DISTORTION)
                else null
            )
            _intrinsics.value = intrin
            ErrorReporter.info(TAG, "RGB 内参: fx=$fxPx fy=$fyPx (camera $cameraId)")
        } catch (e: Throwable) {
            ErrorReporter.warn(TAG, "加载 RGB 内参失败: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "RgbCameraRepo"
        @Volatile private var instance: RgbCameraRepository? = null
        fun get(): RgbCameraRepository {
            return instance ?: synchronized(this) {
                instance ?: RgbCameraRepository().also { instance = it }
            }
        }
    }
}
