package com.example.handyevent

import android.content.Context
import android.content.Intent
import androidx.core.content.FileProvider
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

object ExportHelper {

    private const val AUTHORITY = "com.example.handyevent.fileprovider"

    /** Create a ZIP and open the system share sheet. */
    fun shareAsZip(context: Context, sessions: List<File>, zipName: String = "handyevent_export.zip") {
        val zipFile = File(context.cacheDir, zipName)
        if (!buildZip(sessions, zipFile)) return
        shareZip(context, zipFile)
    }

    /** Open the share sheet for a ZIP already prepared on a worker thread. */
    fun shareZip(context: Context, zipFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(context, AUTHORITY, zipFile)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "导出录制文件"))
    }.isSuccess

    /** Build a ZIP file on disk (used by WifiFileServer for direct download). */
    fun buildZipFile(sessions: List<File>, dest: File): Boolean = buildZip(sessions, dest)

    private fun buildZip(sessions: List<File>, dest: File): Boolean = try {
        ZipOutputStream(dest.outputStream().buffered(128 * 1024)).use { zos ->
            for (f in sessions) {
                if (f.isDirectory) {
                    f.listFiles()?.forEach { child ->
                        zos.putNextEntry(ZipEntry("${f.name}/${child.name}"))
                        child.inputStream().use { it.copyTo(zos) }
                        zos.closeEntry()
                    }
                    // Append imu.csv alongside imu.bin
                    val imuBin = File(f, "imu.bin")
                    if (imuBin.exists() && imuBin.length() > 0) {
                        zos.putNextEntry(ZipEntry("${f.name}/imu.csv"))
                        writeImuCsv(imuBin, zos)
                        zos.closeEntry()
                    }
                } else {
                    zos.putNextEntry(ZipEntry(f.name))
                    f.inputStream().use { it.copyTo(zos) }
                    zos.closeEntry()
                }
            }
        }
        true
    } catch (_: Exception) { false }

    /** Stream CSV directly into the ZIP; long recordings never build a huge String in RAM. */
    fun writeImuCsv(imuFile: File, output: OutputStream) {
        output.write("timestamp_ns,ax_ms2,ay_ms2,az_ms2,gx_rads,gy_rads,gz_rads,mx_uT,my_uT,mz_uT\n".toByteArray())
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val tmp = ByteArray(44)
        DataInputStream(BufferedInputStream(imuFile.inputStream(), 64 * 1024)).use { inp ->
            while (true) {
                try {
                    inp.readFully(tmp)
                } catch (_: EOFException) {
                    break
                }
                buf.clear(); buf.put(tmp); buf.flip()
                val ts = buf.getLong()
                val values = FloatArray(9) { buf.getFloat() }
                val line = ("$ts," + values.joinToString(",") { "%.6f".format(java.util.Locale.US, it) } + "\n")
                output.write(line.toByteArray())
            }
        }
    }

    /**
     * Convert imu.bin (44-byte records) to CSV string.
     * Columns: timestamp_ns, ax_ms2, ay_ms2, az_ms2, gx_rads, gy_rads, gz_rads, mx_uT, my_uT, mz_uT
     */
    fun imuBinToCsv(imuFile: File): String = buildString {
        appendLine("timestamp_ns,ax_ms2,ay_ms2,az_ms2,gx_rads,gy_rads,gz_rads,mx_uT,my_uT,mz_uT")
        val buf = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        val tmp = ByteArray(44)
        DataInputStream(BufferedInputStream(imuFile.inputStream())).use { inp ->
            while (true) {
                try {
                    inp.readFully(tmp)
                } catch (_: EOFException) {
                    break
                }
                buf.clear(); buf.put(tmp); buf.flip()
                val ts = buf.getLong()
                val ax = buf.getFloat(); val ay = buf.getFloat(); val az = buf.getFloat()
                val gx = buf.getFloat(); val gy = buf.getFloat(); val gz = buf.getFloat()
                val mx = buf.getFloat(); val my = buf.getFloat(); val mz = buf.getFloat()
                appendLine("$ts,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f,%.6f"
                    .format(ax, ay, az, gx, gy, gz, mx, my, mz))
            }
        }
    }
}
