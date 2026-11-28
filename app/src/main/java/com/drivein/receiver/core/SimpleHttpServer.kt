package com.drivein.receiver.core

import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class HttpRequest(
    val method: String,
    val path: String,
    val query: String,
    val version: String,
    private val headers: Map<String, String>,
    val body: ByteArray,
    val remoteAddress: String
) {
    fun header(name: String): String? = headers[name.lowercase()]
    fun headers(): Map<String, String> = headers
}

class HttpResponse(
    val status: Int,
    val reason: String,
    val headers: MutableMap<String, String> = mutableMapOf(),
    val body: ByteArray = ByteArray(0)
) {
    fun header(name: String, value: String): HttpResponse {
        headers[name] = value
        return this
    }

    companion object {
        fun ok(body: String, contentType: String = "text/xml; charset=\"utf-8\""): HttpResponse =
            HttpResponse(200, "OK", mutableMapOf("Content-Type" to contentType), body.toByteArray(Charsets.UTF_8))

        fun text(body: String): HttpResponse = ok(body, "text/plain; charset=utf-8")

        fun empty(status: Int = 200, reason: String = "OK"): HttpResponse =
            HttpResponse(status, reason, mutableMapOf("Content-Length" to "0"))

        fun notFound(): HttpResponse = empty(404, "Not Found")

        fun badRequest(msg: String = "Bad Request"): HttpResponse = empty(400, msg)
    }
}

/**
 * 极简 HTTP/1.1 服务端。
 * 之所以不用 NanoHTTPD：它的 Method 枚举不支持 SUBSCRIBE/UNSUBSCRIBE，而 GENA 事件必须要。
 */
class SimpleHttpServer(
    private val port: Int,
    private val handler: (HttpRequest) -> HttpResponse
) {
    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    @Volatile private var running = false

    fun start() {
        if (running) return
        running = true
        serverSocket = ServerSocket().apply {
            reuseAddress = true
            bind(InetSocketAddress(port))
        }
        thread(name = "http-accept", isDaemon = true) {
            while (running) {
                try {
                    val client = serverSocket?.accept() ?: break
                    pool.execute { serve(client) }
                } catch (e: Exception) {
                    if (!running) break
                    Logger.w("http accept failed", e)
                }
            }
        }
        Logger.i("HTTP server started on :$port")
    }

    fun stop() {
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        pool.shutdownNow()
        Logger.i("HTTP server stopped")
    }

    private fun serve(socket: Socket) {
        try {
            socket.use { s ->
                s.soTimeout = 15_000
                val input = BufferedInputStream(s.getInputStream())
                val request = parseRequest(input, s) ?: return
                Logger.d("${request.method} ${request.path} from ${request.remoteAddress}")
                val response = try {
                    handler(request)
                } catch (t: Throwable) {
                    Logger.w("http handler error", t)
                    HttpResponse.empty(500, "Internal Server Error")
                }
                writeResponse(s.getOutputStream(), response, request)
            }
        } catch (t: Throwable) {
            Logger.w("http serve error", t)
        }
    }

    private fun parseRequest(input: BufferedInputStream, socket: Socket): HttpRequest? {
        val requestLine = readLine(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(Regex("\\s+"))
        if (parts.size < 2) return null
        val method = parts[0].uppercase()
        val target = parts[1]
        val version = parts.getOrElse(2) { "HTTP/1.1" }

        val headers = mutableMapOf<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) {
                headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
            }
        }

        val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
        val body = if (contentLength in 1..(8 * 1024 * 1024)) {
            val buf = ByteArray(contentLength)
            var read = 0
            while (read < contentLength) {
                val n = input.read(buf, read, contentLength - read)
                if (n < 0) break
                read += n
            }
            if (read == contentLength) buf else buf.copyOf(read)
        } else {
            ByteArray(0)
        }

        val qIdx = target.indexOf('?')
        val path = if (qIdx >= 0) target.substring(0, qIdx) else target
        val query = if (qIdx >= 0) target.substring(qIdx + 1) else ""

        return HttpRequest(
            method = method,
            path = path,
            query = query,
            version = version,
            headers = headers,
            body = body,
            remoteAddress = socket.inetAddress?.hostAddress ?: "unknown"
        )
    }

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) {
                if (sb.isNotEmpty() && sb[sb.length - 1] == '\r') sb.setLength(sb.length - 1)
                return sb.toString()
            }
            sb.append(b.toChar())
        }
    }

    private fun writeResponse(out: OutputStream, response: HttpResponse, request: HttpRequest) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ${response.status} ${response.reason}\r\n")
        if (response.headers.keys.none { it.equals("Content-Length", true) }) {
            sb.append("Content-Length: ${response.body.size}\r\n")
        }
        response.headers.forEach { (k, v) ->
            if (!k.equals("Content-Length", true)) sb.append("$k: $v\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (request.method != "HEAD") out.write(response.body)
        out.flush()
    }
}
