package com.example.handyevent

import android.content.Context
import android.net.wifi.WifiManager
import android.text.format.Formatter
import java.io.File
import java.io.OutputStream
import java.io.PrintWriter
import java.net.ServerSocket
import java.net.Socket

/**
 * Minimal HTTP server that serves session files over WiFi.
 *
 * 所有路由都在一个**每次启动重新生成的随机 token** 之下（PRD S1）：
 *
 *   GET /{token}/                          → HTML session list
 *   GET /{token}/zip/{sessionName}.zip     → full session ZIP (includes imu.csv)
 *   GET /{token}/csv/{sessionName}/imu.csv → IMU CSV only
 *
 * 在此之前这个服务器零鉴权：只要和手机同一个局域网，任何人访问 `:8080` 就能
 * 列出并下载全部录制。实验室 WiFi 上尚可，接到会场或公共网络就是直接泄露。
 *
 * 选 URL 内嵌 token 而不是 Basic Auth / 登录表单，是因为使用场景是「把链接发给
 * 自己的电脑」：curl、浏览器、扫码都能直接用，不需要交互式输入。token 随
 * [stop] 失效，泄露出去的旧链接下次启动就不通了。
 *
 * ⚠ 这仍是明文 HTTP，token 在同一网段可被嗅探。它防的是「同网段任何人随手
 * 就能拖走全部数据」，不是防定向攻击。真要保密就别在不可信网络上开。
 */
class WifiFileServer(
    private val context: Context,
    private val recordingsDir: File,
    val port: Int = 8080
) {
    @Volatile var isRunning = false
        private set

    private var serverSocket: ServerSocket? = null

    /** 本次会话的访问 token；未启动时为 null。每次 [start] 重新生成。 */
    @Volatile private var token: String? = null

    val localUrl: String get() {
        val ip = try {
            @Suppress("DEPRECATION")
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            Formatter.formatIpAddress(wm.connectionInfo.ipAddress)
        } catch (_: Exception) { "?" }
        val t = token ?: return "http://$ip:$port"
        return "http://$ip:$port/$t/"
    }

    fun start(): Boolean = try {
        // 64 bit：局域网内穷举不现实，又短到能显示在一行里
        token = java.security.SecureRandom().let { rng ->
            val b = ByteArray(8).also { rng.nextBytes(it) }
            b.joinToString("") { "%02x".format(it) }
        }
        serverSocket = ServerSocket(port)
        isRunning = true
        Thread({
            while (isRunning) {
                try {
                    val client = serverSocket?.accept() ?: break
                    Thread({ handleClient(client) }).also { it.isDaemon = true; it.start() }
                } catch (_: Exception) { break }
            }
        }, "wifi-server").also { it.isDaemon = true; it.start() }
        true
    } catch (_: Exception) { false }

    fun stop() {
        isRunning = false
        // token 一并作废：停服后泄露出去的旧链接不该在下次启动时复活
        token = null
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    // ── Request handling ──────────────────────────────────────────────────

    private fun handleClient(socket: Socket) {
        try {
            val line = socket.getInputStream().bufferedReader().readLine() ?: return
            val rawPath = line.split(" ").getOrNull(1) ?: "/"
            // 去掉查询串再比对，避免 `/{token}/?x=1` 这类写法被判为无效
            val path = rawPath.substringBefore('?')

            val t = token
            val prefix = if (t == null) null else "/$t"
            if (prefix == null || !(path == prefix || path.startsWith("$prefix/"))) {
                // 明确回 403 而不是 404：直接敲裸 IP 的多半是本人，得告诉他为什么不通
                respond(socket, 403, "text/plain; charset=utf-8",
                    "403 —— 需要带访问令牌的完整地址，请在 app 的「WiFi 传输」里复制。"
                        .toByteArray())
                return
            }

            val sub = path.removePrefix(prefix).ifEmpty { "/" }
            when {
                sub == "/" -> serveHtml(socket, buildIndexHtml(prefix))
                sub.startsWith("/zip/") ->
                    serveZip(socket, sub.removePrefix("/zip/").removeSuffix(".zip"))
                sub.startsWith("/csv/") ->
                    serveCsv(socket, sub.removePrefix("/csv/").substringBefore("/"))
                else -> respond(socket, 404, "text/plain", "Not found".toByteArray())
            }
        } catch (_: Exception) {
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun serveHtml(socket: Socket, html: String) {
        respond(socket, 200, "text/html; charset=utf-8", html.toByteArray())
    }

    private fun serveZip(socket: Socket, sessionName: String) {
        val dir = resolveSessionDir(sessionName)
        if (dir == null) { respond(socket, 404, "text/plain", "Not found".toByteArray()); return }
        val zip = File(context.cacheDir, "$sessionName.zip")
        if (!ExportHelper.buildZipFile(listOf(dir), zip)) {
            respond(socket, 500, "text/plain", "Build failed".toByteArray()); return
        }
        streamFile(socket, zip, "application/zip", "$sessionName.zip")
    }

    private fun serveCsv(socket: Socket, sessionName: String) {
        val dir = resolveSessionDir(sessionName)
        if (dir == null) { respond(socket, 404, "text/plain", "Not found".toByteArray()); return }
        val imuBin = File(dir, "imu.bin")
        if (!imuBin.exists()) { respond(socket, 404, "text/plain", "No IMU data".toByteArray()); return }
        val out = socket.getOutputStream()
        val pw = PrintWriter(out)
        pw.println("HTTP/1.1 200 OK")
        pw.println("Content-Type: text/csv; charset=utf-8")
        pw.println("Content-Disposition: attachment; filename=\"imu.csv\"")
        pw.println("Connection: close")
        pw.println()
        pw.flush()
        ExportHelper.writeImuCsv(imuBin, out)
        out.flush()
    }

    private fun resolveSessionDir(sessionName: String): File? {
        if (!sessionName.matches(Regex("[A-Za-z0-9_-]+"))) return null
        val root = recordingsDir.canonicalFile
        val candidate = File(root, sessionName).canonicalFile
        return candidate.takeIf { it.parentFile == root && it.isDirectory }
    }

    // ── HTTP primitives ───────────────────────────────────────────────────

    private fun respond(
        socket: Socket, code: Int, type: String, body: ByteArray,
        disposition: String? = null
    ) {
        val out: OutputStream = socket.getOutputStream()
        val pw = PrintWriter(out)
        pw.println("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}")
        pw.println("Content-Type: $type")
        pw.println("Content-Length: ${body.size}")
        pw.println("Cache-Control: no-store")
        if (disposition != null) pw.println("Content-Disposition: $disposition")
        pw.println("Connection: close")
        pw.println()
        pw.flush()
        out.write(body)
        out.flush()
    }

    private fun streamFile(socket: Socket, file: File, type: String, filename: String) {
        val out: OutputStream = socket.getOutputStream()
        val pw = PrintWriter(out)
        pw.println("HTTP/1.1 200 OK")
        pw.println("Content-Type: $type")
        pw.println("Content-Length: ${file.length()}")
        pw.println("Content-Disposition: attachment; filename=\"$filename\"")
        pw.println("Connection: close")
        pw.println()
        pw.flush()
        file.inputStream().use { it.copyTo(out) }
        out.flush()
    }

    // ── HTML page ─────────────────────────────────────────────────────────

    private fun buildIndexHtml(prefix: String): String {
        val sessions = recordingsDir
            .listFiles { f -> f.isDirectory && File(f, "events.raw").exists() }
            ?.sortedByDescending { it.lastModified() } ?: emptyList()

        val rows = sessions.joinToString("\n") { s ->
            val meta = readMeta(s)
            val dur  = meta["duration_ms"]?.toLongOrNull()?.let { "${it / 1000}s" } ?: "—"
            val mb   = "%.1f MB".format(File(s, "events.raw").length() / 1_048_576.0)
            val imu  = meta["imu_records"]?.let { "$it 条 IMU" } ?: ""
            val rgb  = if (meta["has_rgb"] == "true") " RGB" else ""
            val sync = meta["clock_offset_us"]?.let { "SYNC ${it}µs" } ?: ""
            """<tr>
  <td>${s.name}</td><td>$dur</td><td>$mb</td>
  <td>$imu$rgb $sync</td>
  <td><a href="$prefix/zip/${s.name}.zip">下载 ZIP</a>
      ${if (imu.isNotEmpty()) "　<a href=\"$prefix/csv/${s.name}/imu.csv\">下载 CSV</a>" else ""}</td>
</tr>"""
        }

        return """<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>HandyEvent</title>
<style>
  body{font-family:system-ui,sans-serif;background:#070A14;color:#fff;padding:24px;margin:0}
  h2{color:#00D4FF;margin-bottom:4px}
  .sub{color:#B8C3D9;font-size:12px;margin-bottom:20px}
  table{border-collapse:collapse;width:100%}
  th{text-align:left;padding:10px 12px;border-bottom:1px solid #465775;color:#929DB2;font-size:12px}
  td{padding:12px;border-bottom:1px solid #2A3551;font:13px ui-monospace,monospace}
  tr:hover td{background:#171F33}
  a{color:#00D4FF;text-decoration:none;display:inline-block;padding:10px 4px}
  a:hover{text-decoration:underline}
</style></head>
<body>
<h2>HandyEvent Sessions</h2>
<div class="sub">在同一 WiFi 下可直接下载 → ZIP 包含 events.raw / imu.bin / imu.csv / rgb.mp4 / meta.json</div>
<table>
<tr><th>Session</th><th>时长</th><th>大小</th><th>数据</th><th>下载</th></tr>
$rows
</table>
</body></html>"""
    }

    private fun readMeta(dir: File): Map<String, String> = try {
        CaptureConfig.parseFlatMap(File(dir, "meta.json").readText())
    } catch (_: Exception) { emptyMap() }
}
