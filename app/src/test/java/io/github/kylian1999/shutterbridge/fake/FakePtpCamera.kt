package io.github.kylian1999.shutterbridge.fake

import java.io.Closeable
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A Sony camera made of a server socket: speaks PTP/IP with Sony's extensions, serves a card
 * with folders, takes photos, and has the bad habits that were seen on real ones.
 */
class FakePtpCamera(
    val model: String = "ZV-E10",
    val serial: String = "00000000000000003282933003712340",
    port: Int = 0,
    host: String = "127.0.0.1",
) : Closeable {
    class Item(
        val handle: Int, val parent: Int, val name: String, val data: ByteArray? = null,
        val date: String = "20261209T120000", val storage: Int = CARD,
    ) {
        val format: Int = when {
            data == null -> 0x3001
            name.endsWith("ARW") -> 0xB101
            name.endsWith("MP4") -> 0xB982
            else -> 0x3801
        }
    }

    @Volatile var cards = listOf(CARD)
    val items = CopyOnWriteArrayList<Item>()

    // ---- Habits ----

    /** Names are only given for files in the folder that was listed last, as a ZV-E10 does. */
    @Volatile var namesNeedListing = false
    /** Files whose name GetObjectInfo leaves empty, whatever you do. */
    val nameless: MutableSet<Int> = Collections.synchronizedSet(HashSet())
    @Volatile var tellsNameByProperty = false
    /** Files whose type is left open as well (0x3000, "undefined"). */
    val typeless: MutableSet<Int> = Collections.synchronizedSet(HashSet())
    /** Deleted, but still listed: no name, size or date, as a ZV-E10 did for 157 files. */
    val leftovers: MutableSet<Int> = Collections.synchronizedSet(HashSet())
    /** Describes the whole card in one answer (0x9805); [leavesOut] is missing from it. */
    @Volatile var describesAll = false
    val leavesOut: MutableSet<Int> = Collections.synchronizedSet(HashSet())
    /** Empty texts in that answer are a length of 1 and nothing else, as a ZV-E10 writes them. */
    @Volatile var bareEmptyTexts = true
    /** The date the whole-card answer gives every file, when it is not the right one. */
    @Volatile var otherDate: String? = null
    /** Files the camera refuses to describe. */
    val refused: MutableSet<Int> = Collections.synchronizedSet(HashSet())
    /** Switching off: from this many descriptions on, everything is refused. */
    @Volatile var shutsDownAfter = Int.MAX_VALUE
    /** Requests that are never answered. */
    val silentOn: MutableSet<Int> = Collections.synchronizedSet(hashSetOf(0x1014))
    /** Breaks the connection once, after sending this many bytes of files. */
    @Volatile var breaksAfterBytes = Long.MAX_VALUE
    @Volatile var openSessionAnswer = OK
    /** Milliseconds before each part of a file. */
    @Volatile var slowMs = 0L

    // ---- Remote control ----

    @Volatile var settings: () -> ByteArray = { ByteArray(8) }
    @Volatile var picture: ByteArray = ByteArray(0)
    @Volatile var thumb: (Item) -> ByteArray = { byteArrayOf(1, 2, 3) }
    /** What was pressed (true) and released (false), and what was set. */
    val buttons = CopyOnWriteArrayList<Pair<Int, Boolean>>()
    val sets = CopyOnWriteArrayList<Pair<Int, ByteArray>>()

    val sessions = AtomicInteger()
    val requests = CopyOnWriteArrayList<Int>()
    @Volatile var functions = CopyOnWriteArrayList<Int>()
    private val sentBytes = java.util.concurrent.atomic.AtomicLong()
    private val open = CopyOnWriteArrayList<Socket>()
    private val server = bind(host, port)
    val port: Int get() = server.localPort
    /** How many command connections are open right now. */
    val connections: Int get() = open.count { !it.isClosed }

    init {
        thread(isDaemon = true, name = "fake-camera") {
            while (true) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { serve(socket) }; runCatching { socket.close() } }
            }
        }
    }

    fun folder(handle: Int, parent: Int, name: String, storage: Int = CARD) { items += Item(handle, parent, name, storage = storage) }
    fun file(handle: Int, parent: Int, name: String, size: Int = 1000, date: String = "20261209T120000", storage: Int = CARD) {
        items += Item(handle, parent, name, ByteArray(size) { (it * 31 + handle).toByte() }, date, storage)
    }

    /** The usual folders with [count] photos, handles counting up from [first]. */
    fun fill(count: Int, size: Int = 1000, first: Int = 100) {
        folder(1, 0, "DCIM"); folder(2, 1, "100MSDCF")
        for (i in 1..count) file(first + i, 2, "DSC%05d.JPG".format(i), size, "20261209T12%02d%02d".format(i / 60, i % 60))
    }

    /** Pulls the plug on everyone who is connected. */
    fun dropAll() { open.forEach { runCatching { it.close() } }; open.clear() }

    override fun close() { runCatching { server.close() }; dropAll() }

    private fun serve(socket: Socket) {
        open += socket
        val input = DataInputStream(socket.getInputStream().buffered())
        val out = socket.getOutputStream()
        when (read(input).first) {
            1 -> {
                out.write(packet(2, le(7) + ByteArray(16) + (model + "\u0000").toByteArray(Charsets.UTF_16LE) + le(0x10000)))
                sessions.incrementAndGet()
                commands(socket, input, out)
            }
            3 -> { open -= socket; out.write(packet(4, ByteArray(0))); while (true) read(input) }
        }
    }

    private fun commands(socket: Socket, input: DataInputStream, out: OutputStream) {
        var listed = 0
        var described = 0
        while (true) {
            val (type, payload) = read(input)
            if (type != 6) continue
            val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
            val sends = bb.int == 2
            val code = bb.short.toInt() and 0xFFFF
            val tid = bb.int
            val p = IntArray(bb.remaining() / 4) { bb.int }
            val sent = if (sends) { read(input); read(input).second.let { it.copyOfRange(4, it.size) } } else ByteArray(0)
            requests += code
            if (code in silentOn) continue

            fun respond(result: Int) = out.write(packet(7, ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort(result.toShort()).putInt(tid).array()))
            fun data(bytes: ByteArray) {
                out.write(packet(9, le(tid) + le(bytes.size) + le(0)))
                val half = bytes.size / 2
                out.write(packet(10, le(tid) + bytes.copyOfRange(0, half)))
                out.write(packet(12, le(tid) + bytes.copyOfRange(half, bytes.size)))
                respond(OK)
            }
            fun ints(list: List<Int>) = data(list.fold(le(list.size)) { a, b -> a + le(b) })

            when (code) {
                0x1001 -> data(deviceInfo())
                0x9210 -> { functions += p[1]; respond(openSessionAnswer) }
                0x9201, 0x9202, 0x9212 -> respond(OK)
                0x1004 -> ints(cards)
                0x1005 -> data(ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN).putShort(4).putShort(3).putShort(0)
                    .putLong(64_000_000_000).putLong(41_000_000_000).array())
                0x1007 -> {
                    val parent = if (p[2] == -1) 0 else p[2]
                    listed = parent
                    ints(items.filter { it.storage == p[0] && it.parent == parent }.map { it.handle })
                }
                0x1008 -> {
                    val item = items.firstOrNull { it.handle == p[0] }
                    if (item == null || p[0] in refused || ++described > shutsDownAfter) respond(0x2002)
                    else data(info(item, if (p[0] in nameless || (namesNeedListing && item.data != null && listed != item.parent)) "" else item.name))
                }
                0x9803 -> {
                    val item = items.firstOrNull { it.handle == p[0] }
                    if (item != null && p[1] == 0xDC07 && tellsNameByProperty) data(string(item.name)) else respond(0x2002)
                }
                0x9805 -> if (!describesAll) respond(0x2005) else data(describeAll())
                0x100A -> items.firstOrNull { it.handle == p[0] }?.let { data(thumb(it)) } ?: respond(0x2009)
                0x9211 -> {
                    val bytes = items.firstOrNull { it.handle == p[0] }?.data
                    val from = (p[1].toLong() and 0xFFFFFFFFL) or (p[2].toLong() shl 32)
                    if (bytes == null || from >= bytes.size) respond(0x2009)
                    else {
                        val part = bytes.copyOfRange(from.toInt(), minOf(bytes.size.toLong(), from + p[3]).toInt())
                        out.write(packet(9, le(tid) + le(part.size) + le(0)))
                        for (at in part.indices step PIECE) {
                            if (slowMs > 0) Thread.sleep(slowMs)
                            val piece = part.copyOfRange(at, minOf(part.size, at + PIECE))
                            if (sentBytes.addAndGet(piece.size.toLong()) > breaksAfterBytes) {
                                breaksAfterBytes = Long.MAX_VALUE
                                socket.close(); return
                            }
                            out.write(packet(if (at + PIECE >= part.size) 12 else 10, le(tid) + piece))
                        }
                        respond(OK)
                    }
                }
                0x9209 -> data(settings())
                0x9207 -> { buttons += p[0] to (sent[0].toInt() == 2); respond(OK) }
                0x9205 -> { sets += p[0] to sent; respond(OK) }
                0x1009 -> if (picture.isEmpty()) respond(0x2009) else data(le(8) + le(picture.size) + picture)
                0x1003 -> { respond(OK); socket.close(); return }
                else -> respond(0x2005)
            }
        }
    }

    private fun deviceInfo(): ByteArray {
        fun list(vararg codes: Int) = codes.fold(le(codes.size)) { a, b -> a + le(b).copyOf(2) }
        return byteArrayOf(100, 0) + le(0x11) + byteArrayOf(100, 0) + string("Sony PTP Extensions") + byteArrayOf(0, 0) +
            list(0x1001, 0x1007, 0x1008, 0x9201, 0x9210, 0x9211, 0x9212, 0x9803, *(if (describesAll) intArrayOf(0x9805) else IntArray(0))) + list() + list() + list() + list() +
            string("Sony Corporation") + string(model) + string("2.00") + string(serial)
    }

    /** As a ZV-E10 answers: storage, type, protection, size, name, and for files the date and picture size. */
    private fun describeAll(): ByteArray {
        val parts = items.filter { it.handle !in leavesOut }.flatMap { item ->
            fun part(property: Int, type: Int, value: ByteArray) = le(item.handle) + le(property).copyOf(2) + le(type).copyOf(2) + value
            fun text(s: String) = if (s.isEmpty()) (if (bareEmptyTexts) byteArrayOf(1) else byteArrayOf(1, 0, 0)) else string(s)
            val gone = item.handle in leftovers
            listOf(
                part(0xDC01, 6, le(item.storage)), part(0xDC02, 4, le(item.format).copyOf(2)), part(0xDC03, 4, le(0).copyOf(2)),
                part(0xDC04, 8, le(if (gone) 0 else item.data?.size ?: 0) + le(0)),
                part(0xDC07, 0xFFFF, text(if (gone || item.handle in nameless) "" else item.name)),
            ) + if (item.data == null) emptyList() else listOf(
                part(0xDC08, 0xFFFF, string(if (gone) NO_DATE else otherDate ?: item.date)), part(0xDC87, 6, le(6000)), part(0xDC88, 6, le(4000)), part(0xDC44, 0xFFFF, text("")),
            )
        }
        return parts.fold(java.io.ByteArrayOutputStream().apply { write(le(parts.size)) }) { all, part -> all.apply { write(part) } }.toByteArray()
    }

    private fun info(item: Item, name: String): ByteArray = if (item.handle in leftovers) info(Item(item.handle, item.parent, item.name, ByteArray(0), NO_DATE, item.storage), "", item.format) else info(item, name, item.format)

    private fun info(item: Item, name: String, format: Int): ByteArray = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
        .putInt(item.storage).putShort((if (item.handle in typeless) 0x3000 else format).toShort()).putShort(0).putInt(item.data?.size ?: 0)
        .putShort(0x3808).putInt(3).putInt(160).putInt(120).putInt(0).putInt(0).putInt(0)
        .putInt(item.parent).putShort(0).putInt(0).putInt(0).array() + string(name) + string(item.date) + string(item.date) + byteArrayOf(0)

    companion object {
        /** A camera that was just switched off can hold on to its port for a moment. */
        private fun bind(host: String, port: Int): ServerSocket {
            repeat(100) {
                try { return ServerSocket(port, 10, InetAddress.getByName(host)) } catch (e: java.net.BindException) { Thread.sleep(20) }
            }
            return ServerSocket(port, 10, InetAddress.getByName(host))
        }

        private const val NO_DATE = "00000000T000000"
        const val CARD = 0x00010001
        const val CARD_2 = 0x00020001
        const val OK = 0x2001
        private const val PIECE = 16 * 1024

        fun le(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
        private fun string(s: String): ByteArray =
            if (s.isEmpty()) byteArrayOf(0) else byteArrayOf((s.length + 1).toByte()) + (s + "\u0000").toByteArray(Charsets.UTF_16LE)
        private fun packet(type: Int, payload: ByteArray) = le(8 + payload.size) + le(type) + payload
        private fun read(input: DataInputStream): Pair<Int, ByteArray> {
            val length = Integer.reverseBytes(input.readInt())
            val type = Integer.reverseBytes(input.readInt())
            return type to ByteArray(length - 8).also { input.readFully(it) }
        }

        /** One setting as SDIO_GetAllExtDevicePropInfo gives it: 16 bit, with a list of choices. */
        fun setting(code: Int, value: Int, vararg choices: Int): ByteArray {
            fun u16(n: Int) = le(n).copyOf(2)
            val list = u16(choices.size) + choices.fold(ByteArray(0)) { a, b -> a + u16(b) }
            return u16(code) + u16(4) + byteArrayOf(1, 1) + u16(value) + u16(value) +
                if (choices.isEmpty()) byteArrayOf(0) else byteArrayOf(2) + list + list
        }
        fun settings(vararg all: ByteArray): ByteArray = le(all.size) + le(0) + all.fold(ByteArray(0)) { a, b -> a + b }
    }
}
