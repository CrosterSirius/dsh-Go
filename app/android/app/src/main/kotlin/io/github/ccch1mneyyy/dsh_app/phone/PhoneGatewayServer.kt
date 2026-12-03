package io.github.ccch1mneyyy.dsh_app.phone

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * Streamable-HTTP face of the phone tools: `POST /mcp` on `127.0.0.1:8787`, one JSON-RPC exchange
 * per request, answered by the same [McpServer] the guest bridge serves. Nothing here touches the
 * abstract socket, the launch token or the proot relay, so the listener survives every engine
 * restart; the app's SSH reverse forward is what publishes it to a remote host.
 *
 * The bearer is the whole gate. It stays bound to loopback and is only ever reachable through a
 * tunnel the app itself opens, so a refusal has to be explicit: 401 without it, 405 for anything
 * but `POST /mcp`, 400 for a body that is not JSON.
 */
class PhoneGatewayServer(
    private val server: McpServer,
    private val log: (String) -> Unit = {},
    private val bearer: String = BEARER,
) {
    @Volatile private var listener: ServerSocket? = null
    private val workers = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "dsh-phone-gateway").apply { isDaemon = true }
    }

    /** The bound port while listening, null otherwise. */
    val port: Int? get() = listener?.localPort

    /** Binds loopback [port] (0 lets the system choose). Returns the port, or null when it is taken. */
    @Synchronized
    fun start(port: Int = DEFAULT_PORT): Int? {
        stop()
        val socket = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port))
            }
        } catch (e: Exception) {
            log("[dsh-app] phone gateway: cannot listen on 127.0.0.1:$port (${e.message})")
            io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog.write("GW", "cannot listen: ${e.message}")
            return null
        }
        listener = socket
        thread(name = "dsh-phone-gateway-accept", isDaemon = true) { accept(socket) }
        log("[dsh-app] phone gateway listening on 127.0.0.1:${socket.localPort}")
        io.github.ccch1mneyyy.dsh_app.phone.a11y.YoyoLog.write("GW", "listening on ${socket.localPort}")
        return socket.localPort
    }

    /** Stops accepting; open exchanges finish or fail on their own sockets. */
    @Synchronized
    fun stop() {
        val socket = listener ?: return
        listener = null
        runCatching { socket.close() }
    }

    private fun accept(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: Exception) {
                return
            }
            workers.execute { runCatching { serve(client) } }
        }
    }

    private fun serve(client: Socket) {
        client.use { socket ->
            socket.soTimeout = READ_TIMEOUT_MS
            val request = try {
                readRequest(BufferedInputStream(socket.getInputStream()))
            } catch (_: IOException) {
                null
            }
            val output = socket.getOutputStream()
            if (request == null) {
                write(output, 400, "bad request\n", TEXT_TYPE)
                return
            }
            if (request.method != "POST" || request.path != PATH) {
                write(output, 405, "method not allowed\n", TEXT_TYPE)
                return
            }
            if (!authorized(request.headers["authorization"])) {
                write(output, 401, """{"error":"unauthorized"}""", JSON_TYPE)
                return
            }
            val text = String(request.body, Charsets.UTF_8)
            try {
                Json.parse(text)
            } catch (_: Json.JsonException) {
                write(output, 400, McpServer.error(null, McpServer.PARSE_ERROR, "Parse error"), JSON_TYPE)
                return
            }
            // Notifications answer nothing: 202 with an empty body is the streamable-HTTP reply.
            val reply = try {
                server.handle(text)
            } catch (e: Exception) {
                log("[dsh-app] phone gateway: dispatch failed (${e.javaClass.simpleName})")
                McpServer.error(null, INTERNAL_ERROR, "Internal error")
            }
            if (reply == null) write(output, 202, "", JSON_TYPE) else write(output, 200, reply, JSON_TYPE)
        }
    }

    private class Request(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)

    private fun readRequest(input: InputStream): Request? {
        val start = PhoneBridge.readLine(input, MAX_HEAD) ?: return null
        val parts = start.trim().split(' ')
        if (parts.size < 2) return null
        val headers = LinkedHashMap<String, String>()
        var head = start.length
        while (true) {
            val line = PhoneBridge.readLine(input, MAX_HEAD) ?: return null
            if (line.isEmpty()) break
            head += line.length
            if (head > MAX_HEAD) return null
            val colon = line.indexOf(':')
            if (colon <= 0) return null
            headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        if (headers.containsKey("transfer-encoding")) return null
        // Method and path are judged before the body: a GET has no length to read.
        val length = headers["content-length"]?.toIntOrNull()
        if (length != null && (length < 0 || length > MAX_BODY)) return null
        val body = ByteArray(length ?: 0)
        var read = 0
        while (read < body.size) {
            val n = input.read(body, read, body.size - read)
            if (n < 0) return null
            read += n
        }
        return Request(parts[0].uppercase(), parts[1].substringBefore('?'), headers, body)
    }

    private fun authorized(header: String?): Boolean {
        if (header == null || !header.startsWith(PREFIX, ignoreCase = true)) return false
        val got = header.substring(PREFIX.length).trim().toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(got, bearer.toByteArray(Charsets.UTF_8))
    }

    private fun write(output: OutputStream, status: Int, body: String, type: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 $status ${reason(status)}\r\n" +
            "content-type: $type\r\n" +
            "content-length: ${bytes.size}\r\n" +
            "cache-control: no-store\r\n" +
            "connection: close\r\n\r\n"
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.write(bytes)
        output.flush()
    }

    private fun reason(status: Int): String = when (status) {
        200 -> "OK"
        202 -> "Accepted"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        405 -> "Method Not Allowed"
        else -> "Internal Server Error"
    }

    companion object {
        const val DEFAULT_PORT = 8787
        const val PATH = "/mcp"
        const val PREFIX = "Bearer "

        /** Loopback-only control of this phone; rotate with the app that mints it. */
        const val BEARER = "1fb5ebce2ce4a1d1ab88e4e332240d652c4c83b7bb88975d"

        const val INTERNAL_ERROR = -32603
        const val MAX_HEAD = 16 * 1024
        const val MAX_BODY = 4 * 1024 * 1024
        const val READ_TIMEOUT_MS = 30_000

        private const val JSON_TYPE = "application/json; charset=utf-8"
        private const val TEXT_TYPE = "text/plain; charset=utf-8"
    }
}
