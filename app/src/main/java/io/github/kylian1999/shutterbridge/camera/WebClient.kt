package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.tr
import java.io.BufferedInputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import javax.net.SocketFactory

/**
 * Just enough HTTP for a camera's own little web server. A plain socket rather than Android's
 * client: those servers speak only unencrypted HTTP, which Android refuses app-wide unless it
 * is allowed for every address, and this way requests surely use the camera's network.
 */
class WebClient(private val sockets: SocketFactory) {
    class Response(val status: Int, val headers: Map<String, String>, val body: InputStream, private val connection: Closeable) : Closeable {
        val ok: Boolean get() = status in 200..299
        val length: Long? get() = headers["content-length"]?.toLongOrNull()
        fun text(): String = use { body.readBytes().toString(Charsets.UTF_8) }
        override fun close() { runCatching { connection.close() } }
    }

    class Address(val host: String, val port: Int, val path: String) {
        companion object {
            /** Splits http://host:port/path; the camera's own addresses are always like that. */
            fun parse(url: String): Address? {
                val m = Regex("^http://([^/:]+)(?::(\\d+))?(/.*)?$", RegexOption.IGNORE_CASE).find(url.trim()) ?: return null
                return Address(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: 80, m.groupValues[3].ifEmpty { "/" })
            }
        }
    }

    fun get(to: Address, headers: Map<String, String> = emptyMap(), timeoutMs: Int = READ_TIMEOUT_MS): Response =
        request("GET", to, headers, null, timeoutMs)

    fun post(to: Address, body: String, headers: Map<String, String>, timeoutMs: Int = READ_TIMEOUT_MS): Response =
        request("POST", to, headers, body.toByteArray(), timeoutMs)

    private fun request(method: String, to: Address, headers: Map<String, String>, body: ByteArray?, timeoutMs: Int): Response {
        val socket = sockets.createSocket()
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(to.host, to.port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = timeoutMs
            val all = linkedMapOf("Host" to "${to.host}:${to.port}", "Connection" to "close") + headers +
                if (body != null) mapOf("Content-Length" to body.size.toString()) else emptyMap()
            val head = "$method ${to.path} HTTP/1.1\r\n" + all.entries.joinToString("") { "${it.key}: ${it.value}\r\n" } + "\r\n"
            socket.getOutputStream().apply { write(head.toByteArray(Charsets.ISO_8859_1) + (body ?: ByteArray(0))); flush() }

            val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
            val status = line(input).split(' ').getOrNull(1)?.toIntOrNull() ?: throw IOException(tr(R.string.err_unexpected_answer))
            val answer = HashMap<String, String>()
            while (true) {
                val line = line(input)
                if (line.isEmpty()) break
                val i = line.indexOf(':')
                if (i > 0) answer[line.substring(0, i).trim().lowercase()] = line.substring(i + 1).trim()
            }
            val length = answer["content-length"]?.toLongOrNull()
            val stream = when {
                answer["transfer-encoding"].equals("chunked", ignoreCase = true) -> Chunked(input)
                length != null -> Limited(input, length)
                else -> input
            }
            return Response(status, answer, stream, socket)
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** Ends after [left] bytes; a connection that breaks off earlier is an error, not the end. */
    private class Limited(private val input: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            if (len == 0) return 0
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException(tr(R.string.err_connection_lost))
            left -= n
            return n
        }
    }

    private class Chunked(private val input: InputStream) : InputStream() {
        private var left = 0L
        private var ended = false
        private var first = true
        override fun read(): Int = ByteArray(1).let { if (read(it, 0, 1) < 0) -1 else it[0].toInt() and 0xFF }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (ended) return -1
            if (len == 0) return 0
            if (left == 0L) {
                if (!first) line(input) // the line end after the previous chunk
                first = false
                left = line(input).substringBefore(';').trim().toLongOrNull(16) ?: throw IOException(tr(R.string.err_unexpected_answer))
                if (left == 0L) { ended = true; return -1 }
            }
            val n = input.read(b, off, minOf(len.toLong(), left).toInt())
            if (n < 0) throw EOFException(tr(R.string.err_connection_lost))
            left -= n
            return n
        }
    }

    companion object {
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val READ_TIMEOUT_MS = 20_000

        private fun line(input: InputStream): String {
            val out = StringBuilder()
            while (true) {
                val c = input.read()
                if (c < 0) throw EOFException(tr(R.string.err_connection_lost))
                if (c == '\n'.code) return out.toString().trimEnd('\r')
                if (out.length > 16 * 1024) throw IOException(tr(R.string.err_unexpected_answer))
                out.append(c.toChar())
            }
        }
    }
}
