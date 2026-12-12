package com.meowcode.android.host

import android.util.Log
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors

/**
 * App 自己在 127.0.0.1 上开的小 HTTP 服务：沙箱里的 MeowCode 主进程（android-bridge.cjs）
 * 通过它调用手机原生能力（打开链接/文件、通知、隐藏浏览器、剪贴板、回到桌面……）。
 * 只接受带 Bearer token 的请求。
 */
class BridgeServer(
    private val token: String,
    private val handler: (op: String, body: JSONObject) -> Any?,
) {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "meow-bridge").apply { isDaemon = true } }
    val port: Int get() = server.localPort
    @Volatile private var closed = false

    fun start() {
        Thread({
            while (!closed) {
                val s = try { server.accept() } catch (_: Exception) { break }
                pool.execute { serve(s) }
            }
        }, "meow-bridge-accept").apply { isDaemon = true }.start()
    }

    fun close() {
        closed = true
        try { server.close() } catch (_: Exception) { }
        pool.shutdownNow()
    }

    private fun serve(socket: Socket) {
        socket.use { s ->
            try {
                s.soTimeout = 120_000
                val input = BufferedInputStream(s.getInputStream())
                val requestLine = readLine(input) ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val path = parts[1].substringBefore('?').trimStart('/')
                val headers = HashMap<String, String>()
                while (true) {
                    val line = readLine(input) ?: break
                    if (line.isEmpty()) break
                    val i = line.indexOf(':')
                    if (i > 0) headers[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(len)
                var off = 0
                while (off < len) { val r = input.read(body, off, len - off); if (r < 0) break; off += r }

                val auth = (headers["authorization"] ?: "").removePrefix("Bearer ").trim()
                if (!MessageDigest.isEqual(auth.toByteArray(), token.toByteArray())) {
                    respond(s, 403, JSONObject().put("error", "forbidden")); return
                }
                val json = try { if (len > 0) JSONObject(String(body, Charsets.UTF_8)) else JSONObject() } catch (_: Exception) { JSONObject() }
                val result = try {
                    handler(path, json)
                } catch (e: Throwable) {
                    Log.w(TAG, "op $path failed", e)
                    respond(s, 500, JSONObject().put("error", e.message ?: e.toString())); return
                }
                respond(s, 200, when (result) {
                    null, Unit -> JSONObject().put("ok", true)
                    is JSONObject -> result
                    else -> JSONObject().put("value", result)
                })
            } catch (e: Exception) {
                Log.w(TAG, "request failed: $e")
            }
        }
    }

    private fun respond(s: Socket, code: Int, json: JSONObject) {
        val bytes = json.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n\r\n"
        val out = s.getOutputStream()
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            if (buf.size() > 64 * 1024) return null
        }
        return buf.toString("UTF-8")
    }

    companion object { private const val TAG = "BridgeServer" }
}
