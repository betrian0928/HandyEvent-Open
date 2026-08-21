package com.example.handyevent

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.HandlerThread
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Collects accelerometer + gyroscope + magnetometer on a dedicated HandlerThread
 * and writes 44-byte binary records to imu.bin.
 *
 * Record layout (little-endian):
 *   [0..7]   timestamp_ns  Long   — SensorEvent.timestamp (device boot clock, ns)
 *   [8..19]  ax ay az      Float  — accelerometer m/s²
 *   [20..31] gx gy gz      Float  — gyroscope rad/s
 *   [32..43] mx my mz      Float  — magnetometer µT (0 if sensor absent)
 *
 * Requires android.permission.HIGH_SAMPLING_RATE_SENSORS in AndroidManifest.xml
 * for rates above 200 Hz on Android 12+.
 */
class ImuCollector(context: Context) : SensorEventListener {

    private val sensorMgr = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val accel = sensorMgr.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val gyro  = sensorMgr.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val mag   = sensorMgr.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

    private var sensorThread: HandlerThread? = null
    private var outStream: BufferedOutputStream? = null
    private val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)

    @Volatile private var ax = 0f; @Volatile private var ay = 0f; @Volatile private var az = 0f
    @Volatile private var gx = 0f; @Volatile private var gy = 0f; @Volatile private var gz = 0f
    @Volatile private var mx = 0f; @Volatile private var my = 0f; @Volatile private var mz = 0f

    private var recordCount = 0L
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Called on main thread every ~20 gyro samples with (ax,ay,az, gx,gy,gz, recordCount). */
    var onStats: ((Float, Float, Float, Float, Float, Float, Long) -> Unit)? = null

    var syncManager: SyncManager? = null

    val isAvailable: Boolean get() = accel != null && gyro != null

    fun start(imuFile: File) {
        recordCount = 0L
        outStream = BufferedOutputStream(FileOutputStream(imuFile), 64 * 1024)

        val thread = HandlerThread("imu-collector").also { it.start() }
        sensorThread = thread
        val handler = android.os.Handler(thread.looper)

        // Try SENSOR_DELAY_FASTEST; fall back to SENSOR_DELAY_GAME if SecurityException
        val rate = SensorManager.SENSOR_DELAY_FASTEST
        fun register(sensor: Sensor?) {
            sensor ?: return
            try {
                sensorMgr.registerListener(this, sensor, rate, handler)
            } catch (_: SecurityException) {
                sensorMgr.registerListener(this, sensor, SensorManager.SENSOR_DELAY_GAME, handler)
            }
        }
        register(accel)
        register(gyro)
        register(mag)
    }

    fun stop() {
        onStats = null
        sensorMgr.unregisterListener(this)
        sensorThread?.quitSafely()
        sensorThread = null
        try { outStream?.flush(); outStream?.close() } catch (_: Exception) {}
        outStream = null
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_ACCELEROMETER  -> {
                ax = event.values[0]; ay = event.values[1]; az = event.values[2]
                syncManager?.feedImu(event.timestamp, ax, ay, az)
            }
            Sensor.TYPE_GYROSCOPE      -> {
                gx = event.values[0]; gy = event.values[1]; gz = event.values[2]
                writeRecord(event.timestamp)
            }
            Sensor.TYPE_MAGNETIC_FIELD -> { mx = event.values[0]; my = event.values[1]; mz = event.values[2] }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {}

    private fun writeRecord(timestampNs: Long) {
        val out = outStream ?: return
        buf.clear()
        buf.putLong(timestampNs)
        buf.putFloat(ax); buf.putFloat(ay); buf.putFloat(az)
        buf.putFloat(gx); buf.putFloat(gy); buf.putFloat(gz)
        buf.putFloat(mx); buf.putFloat(my); buf.putFloat(mz)
        try { out.write(buf.array()) } catch (_: Exception) {}
        recordCount++
        if (recordCount % 20L == 0L) {
            val snapAx = ax; val snapAy = ay; val snapAz = az
            val snapGx = gx; val snapGy = gy; val snapGz = gz
            val cnt = recordCount
            mainHandler.post { onStats?.invoke(snapAx, snapAy, snapAz, snapGx, snapGy, snapGz, cnt) }
        }
    }
}
