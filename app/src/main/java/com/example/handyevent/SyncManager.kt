package com.example.handyevent

import android.content.Context
import android.hardware.camera2.CameraManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.sqrt

/**
 * Estimates the clock offset between the event camera's internal µs clock
 * and the phone's elapsedRealtime clock:
 *
 *   event_ts_µs  ≈  SystemClock.elapsedRealtimeNanos() / 1000  +  clockOffsetUs
 *
 * Two sync methods:
 *   TAP   — user knocks device; IMU accel spike + event burst peak → ~2-5 ms precision
 *   FLASH — LED torch fires at known phone time; event burst peak → ~0.5-1 ms precision
 */
class SyncManager(private val context: Context) {

    data class SyncResult(
        val clockOffsetUs: Long,
        val precisionMs: Int,
        val method: String       // "tap" or "flash"
    )

    enum class State { IDLE, TAP_LISTENING, FLASH_PENDING }

    var state = State.IDLE; private set
    var lastResult: SyncResult? = null

    var onResult:       ((SyncResult) -> Unit)? = null
    var onError:        ((String) -> Unit)? = null
    var onStateChanged: ((State) -> Unit)? = null

    private val handler = Handler(Looper.getMainLooper())

    // Event rate ring buffer: each entry = [cameraTs (Long), count (Long)] for a 5ms window
    private val evtBuf = ArrayDeque<LongArray>(400)
    private var evtWindowId    = Long.MIN_VALUE
    private var evtWindowStart = 0
    private var evtWindowCount = 0
    private val evtLock = Any()

    @Volatile private var tapPhoneNs = 0L

    // ── Feed API (called from background threads) ─────────────────────────

    /** Called from ImuCollector (sensor HandlerThread) on every accelerometer event. */
    fun feedImu(timestampNs: Long, ax: Float, ay: Float, az: Float) {
        if (state != State.TAP_LISTENING) return
        val mag = sqrt((ax * ax + ay * ay + az * az).toDouble()).toFloat()
        if (mag > 20f) {                  // ~2g spike → tap detected
            tapPhoneNs = timestampNs
            state = State.IDLE            // prevent re-trigger while we finalize
            handler.postDelayed({ finalizeTapSync() }, 300)
        }
    }

    /** Called from EventRenderer (USB reader thread) after each event batch. */
    fun feedEvents(cameraTs: Int, count: Int) {
        if (state == State.IDLE) return
        synchronized(evtLock) {
            val wid = cameraTs.toLong() / 5000L
            if (wid != evtWindowId) {
                if (evtWindowCount > 0)
                    evtBuf.addLast(longArrayOf(evtWindowStart.toLong(), evtWindowCount.toLong()))
                if (evtBuf.size > 400) evtBuf.removeFirst()
                evtWindowId    = wid
                evtWindowStart = cameraTs
                evtWindowCount = count
            } else {
                evtWindowCount += count
            }
        }
    }

    // ── Tap Sync ──────────────────────────────────────────────────────────

    fun startTapSync() {
        if (state != State.IDLE) return
        synchronized(evtLock) { evtBuf.clear(); evtWindowId = Long.MIN_VALUE }
        tapPhoneNs = 0L
        state = State.TAP_LISTENING
        onStateChanged?.invoke(state)
        handler.postDelayed({
            if (state == State.TAP_LISTENING) { cancel(); onError?.invoke("超时：未检测到敲击") }
        }, 10_000)
    }

    private fun finalizeTapSync() {
        val t0 = tapPhoneNs
        if (t0 == 0L) { cancel(); return }
        val peakTs = findPeakEventTs()
        onStateChanged?.invoke(State.IDLE)
        if (peakTs == null) {
            onError?.invoke("未检测到事件突增，请对准有纹理的场景再敲击")
            return
        }
        val result = SyncResult(peakTs - t0 / 1000L, precisionMs = 3, method = "tap")
        lastResult = result
        onResult?.invoke(result)
    }

    // ── Flash Sync ────────────────────────────────────────────────────────

    fun startFlashSync() {
        if (state != State.IDLE) return
        synchronized(evtLock) { evtBuf.clear(); evtWindowId = Long.MIN_VALUE }
        state = State.FLASH_PENDING
        onStateChanged?.invoke(state)

        val camMgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = runCatching { camMgr.cameraIdList.firstOrNull() }.getOrNull()
        if (cameraId == null) { onError?.invoke("未找到相机"); cancel(); return }

        val t0Ns = SystemClock.elapsedRealtimeNanos()
        runCatching { camMgr.setTorchMode(cameraId, true) }.onFailure {
            onError?.invoke("闪光灯错误: ${it.message}"); cancel(); return
        }
        handler.postDelayed({ runCatching { camMgr.setTorchMode(cameraId, false) } }, 80)
        handler.postDelayed({ finalizeFlashSync(t0Ns) }, 400)
    }

    private fun finalizeFlashSync(t0Ns: Long) {
        val peakTs = findPeakEventTs()
        state = State.IDLE
        onStateChanged?.invoke(State.IDLE)
        if (peakTs == null) {
            onError?.invoke("未检测到闪光响应，请将相机朝向照明场景")
            return
        }
        val result = SyncResult(peakTs - t0Ns / 1000L, precisionMs = 1, method = "flash")
        lastResult = result
        onResult?.invoke(result)
    }

    // ── Helpers ───────────────────────────────────────────────────────────

    private fun findPeakEventTs(): Long? = synchronized(evtLock) {
        evtBuf.maxByOrNull { it[1] }?.get(0)
    }

    fun cancel() {
        handler.removeCallbacksAndMessages(null)
        state = State.IDLE
        onStateChanged?.invoke(State.IDLE)
    }
}
