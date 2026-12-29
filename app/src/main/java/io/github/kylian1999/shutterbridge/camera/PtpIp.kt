package io.github.kylian1999.shutterbridge.camera

import android.os.SystemClock
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.DiagLog
import io.github.kylian1999.shutterbridge.tr
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import kotlin.concurrent.thread
import kotlin.concurrent.withLock

/** A PTP response: its code and the data the camera sent with it (empty when streamed). */
class PtpResult(val code: Int, val data: ByteArray) {
    val ok: Boolean get() = code == PtpIp.RESPONSE_OK
}

/**
 * PTP over TCP (PTP/IP, CIPA DC-005), as Sony cameras offer on port 15740 in their Wi-Fi
 * modes. One command connection for requests and data, one event connection that only
 * needs to be drained.
 *
 * The camera answers one request at a time, so every request takes a lock. It is a fair one:
 * a thumbnail gets its turn between two parts of an import instead of waiting for the end.
 */
class PtpIp private constructor(
    private val command: Socket,
    private val event: Socket,
    private val input: DataInputStream,
    /** Name the camera reported during the handshake. */
    val cameraName: String,
) : Closeable {
    private val output = command.getOutputStream()
    private val turn = ReentrantLock(true)
    private var transaction = 0
    @Volatile private var closed = false

    /** False once a request failed or the connection was closed: then every request fails at once. */
    val alive: Boolean get() = !closed

    init {
        // The camera sends events and keep-alive probes on the event connection; read them so
        // it never blocks, and answer probes.
        thread(isDaemon = true, name = "ptpip-events") {
            runCatching {
                val events = DataInputStream(event.getInputStream())
                val out = event.getOutputStream()
                while (!closed) {
                    if (readPacket(events).first == PROBE_REQUEST) out.write(packet(PROBE_RESPONSE, ByteArray(0)))
                }
            }
        }
    }

    /**
     * How long a request may wait for the next bytes from the camera. Downloads use a shorter
     * wait: a camera that goes quiet mid-file rarely recovers, and reconnecting is quicker.
     */
    var readTimeoutMs: Int
        get() = command.soTimeout
        set(value) { runCatching { command.soTimeout = value } }

    /**
     * Sends operation [code] with [params]. Data the camera returns is collected and returned,
     * or, with [sink], written to it as it arrives (then [PtpResult.data] is empty).
     */
    fun operation(code: Int, vararg params: Int, sink: OutputStream? = null): PtpResult =
        exchange(code, params, null, sink)

    /** Sends operation [code] with [data] for the camera (e.g. setting a property). */
    fun operationOut(code: Int, data: ByteArray, vararg params: Int): PtpResult =
        exchange(code, params, data, null)

    private fun exchange(code: Int, params: IntArray, data: ByteArray?, sink: OutputStream?): PtpResult = turn.withLock {
        if (closed) throw IOException(tr(R.string.err_connection_lost))
        val started = if (DiagLog.on) SystemClock.elapsedRealtime() else 0L
        fun trace(outcome: () -> String) = DiagLog.trace("ptp") {
            "%04X(%s) %s %dms".format(code, params.joinToString(",") { "%X".format(it) }, outcome(), SystemClock.elapsedRealtime() - started)
        }
        try {
            send(code, params, data)
            receive(sink).also { r -> trace { "-> %04X %dB".format(r.code, r.data.size) } }
        } catch (e: Exception) {
            trace { "FAILED ($e) after" }
            // After a failure requests and answers are out of step: a late answer would be
            // taken for the next request's. Drop the connection instead.
            abort()
            throw e
        }
    }

    private fun send(code: Int, params: IntArray, data: ByteArray?) {
        val tid = ++transaction
        val body = ByteBuffer.allocate(10 + 4 * params.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(if (data == null) DATAPHASE_NONE_OR_IN else DATAPHASE_OUT).putShort(code.toShort()).putInt(tid)
        params.forEach { body.putInt(it) }
        output.write(packet(OPERATION_REQUEST, body.array()))
        if (data != null) {
            output.write(packet(START_DATA, ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(tid).putLong(data.size.toLong()).array()))
            output.write(packet(END_DATA, ByteBuffer.allocate(4 + data.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(tid).put(data).array()))
        }
        output.flush()
    }

    private fun receive(sink: OutputStream?): PtpResult {
        val collected = if (sink == null) ByteArrayOutputStream() else null
        val target: OutputStream = sink ?: collected!!
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val (type, size) = readHeader(input)
            when (type) {
                DATA, END_DATA -> {
                    if (size < 4) throw IOException(tr(R.string.err_bad_packet))
                    input.discard(4) // transaction id
                    var remaining = size - 4
                    while (remaining > 0) {
                        val n = input.read(buffer, 0, minOf(buffer.size, remaining))
                        if (n < 0) throw IOException(tr(R.string.err_connection_lost))
                        target.write(buffer, 0, n)
                        remaining -= n
                    }
                }
                OPERATION_RESPONSE -> {
                    if (size < 2 || size > 1024) throw IOException(tr(R.string.err_bad_packet))
                    val response = ByteArray(size).also { input.readFully(it) }
                    val resultCode = (response[0].toInt() and 0xFF) or ((response[1].toInt() and 0xFF) shl 8)
                    return PtpResult(resultCode, collected?.toByteArray() ?: ByteArray(0))
                }
                else -> input.discard(size)
            }
        }
    }

    /** Drops the connection at once, also while another thread waits for the camera. */
    fun abort() {
        closed = true
        runCatching { command.close() }
        runCatching { event.close() }
    }

    /** Says goodbye to the camera first, so it is ready for the next connection sooner. */
    override fun close() {
        if (closed) return
        readTimeoutMs = CLOSE_TIMEOUT_MS
        runCatching { operation(CLOSE_SESSION) }
        abort()
    }

    companion object {
        const val PORT = 15740
        const val RESPONSE_OK = 0x2001
        const val CLOSE_SESSION = 0x1003
        const val DEFAULT_READ_TIMEOUT_MS = 45_000
        /** While opening: a camera that is ready answers within seconds, and trying again is cheap. */
        const val OPEN_READ_TIMEOUT_MS = 15_000
        private const val CLOSE_TIMEOUT_MS = 3_000

        private const val INIT_COMMAND_REQUEST = 1
        private const val INIT_COMMAND_ACK = 2
        private const val INIT_EVENT_REQUEST = 3
        private const val INIT_EVENT_ACK = 4
        private const val INIT_FAIL = 5
        private const val OPERATION_REQUEST = 6
        private const val OPERATION_RESPONSE = 7
        private const val START_DATA = 9
        private const val DATA = 10
        private const val END_DATA = 12
        private const val PROBE_REQUEST = 13
        private const val PROBE_RESPONSE = 14
        private const val DATAPHASE_NONE_OR_IN = 1
        private const val DATAPHASE_OUT = 2
        private const val MAX_PACKET = 64 * 1024 * 1024

        /** Connects and does the PTP/IP handshake on both connections. */
        fun connect(
            factory: SocketFactory, host: String, clientName: String,
            timeoutMs: Int = 10_000, port: Int = PORT,
        ): PtpIp {
            val command = open(factory, host, port, timeoutMs)
            var event: Socket? = null
            try {
                val uuid = UUID.randomUUID()
                val name = (clientName + "\u0000").toByteArray(Charsets.UTF_16LE)
                val init = ByteBuffer.allocate(16 + name.size + 4).order(ByteOrder.LITTLE_ENDIAN)
                    .putLong(uuid.mostSignificantBits).putLong(uuid.leastSignificantBits)
                    .put(name).putInt(0x00010000)
                command.getOutputStream().write(packet(INIT_COMMAND_REQUEST, init.array()))
                // One reader for the whole life of the connection: a second one would miss
                // whatever the first had already read ahead.
                val input = DataInputStream(command.getInputStream().buffered(256 * 1024))
                val (type, payload) = readPacket(input)
                if (type == INIT_FAIL) throw IOException(tr(R.string.err_camera_refuses))
                if (type != INIT_COMMAND_ACK || payload.size < 4) throw IOException(tr(R.string.err_unexpected_answer))
                val connection = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN).int
                val cameraName = runCatching {
                    String(payload, 20, payload.size - 24, Charsets.UTF_16LE).substringBefore('\u0000')
                }.getOrDefault("")

                event = open(factory, host, port, timeoutMs)
                event.getOutputStream().write(
                    packet(INIT_EVENT_REQUEST, ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(connection).array())
                )
                val (eventType, _) = readPacket(DataInputStream(event.getInputStream()))
                if (eventType != INIT_EVENT_ACK) throw IOException(tr(R.string.err_no_event_channel))
                event.soTimeout = 0
                return PtpIp(command, event, input, cameraName)
            } catch (e: Exception) {
                runCatching { command.close() }
                runCatching { event?.close() }
                throw e
            }
        }

        private fun open(factory: SocketFactory, host: String, port: Int, timeoutMs: Int): Socket {
            val socket = factory.createSocket()
            try {
                socket.tcpNoDelay = true
                socket.receiveBufferSize = 4 * 1024 * 1024
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                socket.soTimeout = OPEN_READ_TIMEOUT_MS
                return socket
            } catch (e: Exception) {
                runCatching { socket.close() }
                throw e
            }
        }

        private fun packet(type: Int, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(8 + payload.size).putInt(type).put(payload).array()

        /** The type of the next packet and the size of what follows its header. */
        private fun readHeader(input: DataInputStream): Pair<Int, Int> {
            val length = readIntLE(input)
            if (length < 8 || length > MAX_PACKET) throw IOException(tr(R.string.err_bad_packet))
            return readIntLE(input) to length - 8
        }

        private fun readPacket(input: DataInputStream): Pair<Int, ByteArray> {
            val (type, size) = readHeader(input)
            return type to ByteArray(size).also { input.readFully(it) }
        }

        private fun readIntLE(input: DataInputStream): Int = Integer.reverseBytes(input.readInt())

        private fun DataInputStream.discard(n: Int) {
            var left = n
            while (left > 0) {
                val skipped = skipBytes(left)
                if (skipped <= 0) { readByte(); left-- } else left -= skipped
            }
        }
    }
}
