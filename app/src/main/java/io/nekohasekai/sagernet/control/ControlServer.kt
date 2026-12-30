package io.nekohasekai.sagernet.control

import android.content.Context
import io.nekohasekai.sagernet.ktx.Logs
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Minimal localhost-only HTTP/JSON server.
 *
 * Battery/perf contract:
 *  - lives only while VpnService is alive (started in VpnService.onCreate, stopped in killProcesses/onDestroy)
 *  - one daemon accept thread blocked in accept(); no polling/timers
 *  - no idle worker threads: cached pool with 0 core threads and 30s keep-alive, daemon threads
 *  - no access log / disk writes per request
 */
object ControlServer {
    const val PORT = 19090
    private const val MAX_HEADER_BYTES = 16 * 1024
    private const val MAX_BODY_BYTES = 256 * 1024
    private const val MAX_WORKERS = 8
    private const val TOKEN_FILE = "control.token"

    @Volatile
    private var running = false
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var executor: ThreadPoolExecutor? = null
    private var authToken: String = ""

    @Synchronized
    fun start(context: Context) {
        if (running) return
        val token = loadOrCreateToken(context.applicationContext)
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), PORT), 16)

        val seq = AtomicInteger(0)
        val factory = ThreadFactory { r ->
            Thread(r, "nbx-worker-${seq.incrementAndGet()}").apply { isDaemon = true }
        }
        val pool = ThreadPoolExecutor(
            0, MAX_WORKERS, 30L, TimeUnit.SECONDS, SynchronousQueue<Runnable>(), factory
        )
        authToken = token
        serverSocket = socket
        executor = pool
        running = true
        val thread = Thread({ acceptLoop(socket) }, "nbx-control-accept")
        thread.isDaemon = true
        acceptThread = thread
        thread.start()
    }

    @Synchronized
    fun stop() {
        if (!running && serverSocket == null) return
        running = false
        runCatching { serverSocket?.close() }
        serverSocket = null
        runCatching { acceptThread?.interrupt() }
        acceptThread = null
        runCatching { executor?.shutdownNow() }
        executor = null
        authToken = ""
    }

    private fun loadOrCreateToken(context: Context): String {
        val file = File(context.filesDir, TOKEN_FILE)
        if (file.exists()) {
            val existing = runCatching { file.readText().trim() }.getOrDefault("")
            if (existing.length >= 32) {
                runCatching {
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                    file.setExecutable(false, false)
                }
                return existing
            }
        }
        val bytes = ByteArray(32)
        SecureRandom().nextBytes(bytes)
        val token = buildString(bytes.size * 2) {
            for (b in bytes) {
                val v = b.toInt() and 0xff
                append("0123456789abcdef"[v ushr 4])
                append("0123456789abcdef"[v and 0x0f])
            }
        }
        file.writeText(token)
        runCatching {
            file.setReadable(true, true)
            file.setWritable(true, true)
            file.setExecutable(false, false)
        }
        return token
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running) {
            val client = try {
                socket.accept()
            } catch (e: SocketException) {
                if (running) Logs.w("control accept closed: ${e.message}")
                break
            } catch (e: Throwable) {
                if (running) Logs.w("control accept failed: ${e.message}")
                continue
            }
            try {
                executor?.execute { handle(client) }
                    ?: runCatching { client.close() }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private data class Request(
        val method: String,
        val path: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private fun handle(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val request = try {
                readRequest(input)
            } catch (e: ApiException) {
                writeError(socket, e)
                return
            } catch (_: Throwable) {
                return
            }
            val token = authToken
            if (token.isNotEmpty() && !isAuthorized(request.headers, token)) {
                writeError(socket, ApiException(401, "unauthorized", "missing or invalid bearer token"))
                return
            }
            try {
                val data = ControlBridge.dispatch(request.method, request.path, request.body)
                val payload = JSONObject().put("ok", true).put("data", data)
                writeResponse(socket, 200, "OK", payload)
            } catch (e: ApiException) {
                writeError(socket, e)
            } catch (e: Throwable) {
                writeError(
                    socket,
                    ApiException(500, "internal_error", e.message ?: e.javaClass.simpleName),
                )
            }
        } catch (_: Throwable) {
            // Client disconnected or socket write failed; nothing to do.
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun writeError(socket: Socket, error: ApiException) {
        val payload = JSONObject().put("ok", false).put(
            "error",
            JSONObject().put("code", error.code).put("message", error.message)
        )
        runCatching { writeResponse(socket, error.status, reasonPhrase(error.status), payload) }
    }

    private fun reasonPhrase(status: Int): String = when (status) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        else -> "Internal Server Error"
    }

    private fun readRequest(input: InputStream): Request {
        val headerBytes = ByteArrayOutputStream(256)
        val terminator = byteArrayOf(13, 10, 13, 10)
        var matched = 0
        while (matched < 4) {
            val b = input.read()
            if (b < 0) {
                if (headerBytes.size() == 0) throw ApiException(400, "bad_request", "empty request")
                throw ApiException(400, "bad_request", "incomplete request headers")
            }
            headerBytes.write(b)
            if (headerBytes.size() > MAX_HEADER_BYTES) {
                throw ApiException(431, "headers_too_large", "request headers too large")
            }
            val byte = b.toByte()
            if (byte == terminator[matched]) {
                matched++
            } else {
                matched = if (byte == terminator[0]) 1 else 0
            }
        }
        val text = String(headerBytes.toByteArray(), Charsets.ISO_8859_1)
        val lines = text.split("\r\n")
        if (lines.isEmpty()) throw ApiException(400, "bad_request", "missing request line")
        val parts = lines[0].split(' ', limit = 3)
        if (parts.size < 3) throw ApiException(400, "bad_request", "malformed request line")
        val method = parts[0].uppercase()
        val target = parts[1]
        val path = target.substringBefore('?')
        val headers = HashMap<String, String>()
        for (i in 1 until lines.size) {
            val line = lines[i]
            if (line.isEmpty()) continue
            val idx = line.indexOf(':')
            if (idx <= 0) throw ApiException(400, "bad_request", "malformed header")
            val key = line.substring(0, idx).trim().lowercase()
            val value = line.substring(idx + 1).trim()
            headers[key] = value
        }
        if (headers.containsKey("transfer-encoding")) {
            throw ApiException(400, "bad_request", "chunked request body is not supported")
        }
        val lengthText = headers["content-length"]
        val length = if (lengthText == null) 0 else {
            val parsed = lengthText.toIntOrNull()
                ?: throw ApiException(400, "bad_request", "invalid content-length")
            if (parsed < 0) throw ApiException(400, "bad_request", "invalid content-length")
            parsed
        }
        if (length > MAX_BODY_BYTES) {
            throw ApiException(413, "payload_too_large", "request body exceeds 256 KiB")
        }
        val body = ByteArray(length)
        var offset = 0
        while (offset < length) {
            val n = input.read(body, offset, length - offset)
            if (n < 0) throw ApiException(400, "bad_request", "incomplete request body")
            offset += n
        }
        return Request(method, path, headers, body)
    }

    private fun isAuthorized(headers: Map<String, String>, token: String): Boolean {
        val auth = headers["authorization"] ?: return false
        if (!auth.startsWith("Bearer ")) return false
        val provided = auth.substring(7).trim()
        return MessageDigest.isEqual(
            provided.toByteArray(Charsets.UTF_8),
            token.toByteArray(Charsets.UTF_8)
        )
    }

    private fun writeResponse(socket: Socket, status: Int, reason: String, payload: JSONObject) {
        val bytes = payload.toString().toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status $reason\r\n" +
            "Content-Type: application/json; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\n" +
            "Connection: close\r\n" +
            "\r\n"
        val output: OutputStream = socket.getOutputStream()
        output.write(head.toByteArray(Charsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }
}
