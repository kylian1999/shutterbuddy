package io.github.kylian1999.shutterbridge.fake

import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** The little web server in older cameras: one request per connection. */
class FakeWebServer(private val answer: (Request, OutputStream) -> Unit) : Closeable {
    class Request(val method: String, val path: String, val headers: Map<String, String>, val body: String)
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val url: String get() = "http://127.0.0.1:$port"
    val requests = CopyOnWriteArrayList<Request>()
    private val open = CopyOnWriteArrayList<Socket>()

    init {
        thread(isDaemon = true) {
            while (true) {
                val s = runCatching { server.accept() }.getOrNull() ?: break
                open += s
                thread(isDaemon = true) { runCatching { serve(s) }; runCatching { s.close() } }
            }
        }
    }

    private fun serve(s: Socket) {
        val input = s.getInputStream().buffered()
        val (method, path) = line(input).split(' ')
        val headers = generateSequence { line(input).ifEmpty { null } }.associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        val body = ByteArray(headers["content-length"]?.toInt() ?: 0).also { java.io.DataInputStream(input).readFully(it) }
        val request = Request(method, path, headers, body.toString(Charsets.UTF_8))
        requests += request
        answer(request, s.getOutputStream())
    }

    private fun line(input: InputStream): String {
        val out = StringBuilder()
        while (true) { val c = input.read(); if (c < 0 || c == '\n'.code) return out.toString().trimEnd('\r'); out.append(c.toChar()) }
    }

    override fun close() { runCatching { server.close() }; open.forEach { runCatching { it.close() } } }

    companion object {
        fun OutputStream.reply(status: Int, body: ByteArray, vararg headers: String) {
            write(("HTTP/1.1 $status X\r\nContent-Length: ${body.size}\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n").toByteArray() + body)
        }
        fun OutputStream.reply(status: Int, body: String) = reply(status, body.toByteArray())
    }
}
