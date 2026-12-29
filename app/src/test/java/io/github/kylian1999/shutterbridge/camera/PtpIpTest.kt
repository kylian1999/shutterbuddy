package io.github.kylian1999.shutterbridge.camera

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.LocalDateTime
import javax.net.SocketFactory
import kotlin.concurrent.thread

/** A tiny PTP/IP camera: answers the handshake, GetDeviceInfo and a large data request. */
private class FakeCamera {
    val server = ServerSocket(0)
    val bigData = ByteArray(300_000) { (it * 7).toByte() }
    @Volatile var probesAnswered = 0

    private fun le(n: Int) = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun packet(type: Int, payload: ByteArray) = le(8 + payload.size) + le(type) + payload
    private fun read(input: DataInputStream): Pair<Int, ByteArray> {
        val len = Integer.reverseBytes(input.readInt()); val type = Integer.reverseBytes(input.readInt())
        return type to ByteArray(len - 8).also { input.readFully(it) }
    }

    fun start() {
        thread(isDaemon = true) {
            val cmd = server.accept()
            val cin = DataInputStream(cmd.getInputStream()); val cout = cmd.getOutputStream()
            check(read(cin).first == 1)
            val name = "ZV-E10\u0000".toByteArray(Charsets.UTF_16LE)
            cout.write(packet(2, le(7) + ByteArray(16) + name + le(0x10000)))
            val ev = server.accept()
            val ein = DataInputStream(ev.getInputStream()); val eout = ev.getOutputStream()
            check(read(ein).first == 3)
            eout.write(packet(4, ByteArray(0)))
            eout.write(packet(13, ByteArray(0))) // keep-alive probe
            thread(isDaemon = true) { runCatching { if (read(ein).first == 14) probesAnswered++ } }
            while (true) {
                val (type, p) = runCatching { read(cin) }.getOrNull() ?: break
                check(type == 6)
                val bb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
                bb.int; val code = bb.short.toInt() and 0xFFFF; val tid = bb.int
                fun respond(rc: Int) = cout.write(packet(7, ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN).putShort(rc.toShort()).putInt(tid).array()))
                fun data(bytes: ByteArray) {
                    cout.write(packet(9, le(tid) + ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(bytes.size.toLong()).array()))
                    // split in two data packets, like a camera sending large objects
                    val half = bytes.size / 2
                    cout.write(packet(10, le(tid) + bytes.copyOfRange(0, half)))
                    cout.write(packet(12, le(tid) + bytes.copyOfRange(half, bytes.size)))
                }
                when (code) {
                    0x1001 -> { data(byteArrayOf(1, 2, 3)); respond(0x2001) }
                    0x9211 -> { data(bigData); respond(0x2001) }
                    0x1003 -> { respond(0x2001); break }
                    else -> respond(0x2005)
                }
            }
            cmd.close(); ev.close()
        }
    }
}

class PtpIpTest {
    @Test fun handshakeOperationsAndStreaming() {
        val fake = FakeCamera().also { it.start() }
        val ptp = PtpIp.connect(SocketFactory.getDefault(), "127.0.0.1", "test", port = fake.server.localPort)
        assertEquals("ZV-E10", ptp.cameraName)
        val info = ptp.operation(0x1001)
        assertTrue(info.ok); assertArrayEquals(byteArrayOf(1, 2, 3), info.data)
        assertEquals(0x2005, ptp.operation(0x9999).code)
        val sink = ByteArrayOutputStream()
        val big = ptp.operation(0x9211, 1, 0, 0, 300_000, sink = sink)
        assertTrue(big.ok); assertEquals(0, big.data.size); assertArrayEquals(fake.bigData, sink.toByteArray())
        ptp.close()
        Thread.sleep(200)
        assertEquals(1, fake.probesAnswered)
    }

    @Test fun objectInfoFromARealZvE10() {
        // GetObjectInfo data for C0003.MP4 as the ZV-E10 sent it over Wi-Fi.
        val name = "C0003.MP4"; val date = "20210714T204954"
        fun str(s: String): ByteArray { val b = (s + "\u0000").toByteArray(Charsets.UTF_16LE); return byteArrayOf((s.length + 1).toByte()) + b }
        val head = ByteBuffer.allocate(52).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0x00010001).putShort(0xB982.toShort()).putShort(0).putInt(25172716)
            .putShort(0x3801).putInt(6920).putInt(160).putInt(120).putInt(0).putInt(0).putInt(0)
            .putInt(0x40000010).putShort(0).putInt(0).putInt(0).array()
        val data = head + str(name) + str(date) + str(date) + byteArrayOf(0)
        val info = PtpData.objectInfo(data)!!
        assertEquals(0xB982, info.format); assertEquals(25172716L, info.size)
        assertEquals(name, info.name); assertEquals(date, info.captureDate); assertEquals(0x40000010, info.parent)
        assertEquals(MediaKind.VIDEO, MediaKind.of(info.name))
        // The camera's own clock, whatever the zone behind it says.
        assertEquals(LocalDateTime.parse("2021-07-14T20:49:54"), CameraClock.toLocal(PtpData.parseDate("20210714T204954+1000")))
        assertEquals(0L, PtpData.parseDate("soon")); assertEquals(0L, PtpData.parseDate(null))
        assertArrayEquals(intArrayOf(5, 6), PtpData.intArray(byteArrayOf(2, 0, 0, 0, 5, 0, 0, 0, 6, 0, 0, 0)))
        assertEquals("a list that was cut short is no list", null, PtpData.intArray(byteArrayOf(2, 0, 0, 0, 5, 0, 0, 0)))
    }
}

class CameraStatusTest {
    @Test fun batteryFromRangeAndPlain() {
        // UINT8, get only, default 100, current 64, range 0..100 step 1
        assertEquals(64, PtpData.batteryPercent(byteArrayOf(0x01, 0x50, 0x02, 0x00, 0x00, 100, 64, 0x01, 0, 100, 1)))
        // four bars: current 3 in 0..4 → 75%
        assertEquals(75, PtpData.batteryPercent(byteArrayOf(0x01, 0x50, 0x02, 0x00, 0x00, 4, 3, 0x01, 0, 4, 1)))
        // no form, plain value
        assertEquals(42, PtpData.batteryPercent(byteArrayOf(0x01, 0x50, 0x02, 0x00, 0x00, 0, 42, 0x00)))
        assertEquals(null, PtpData.batteryPercent(byteArrayOf(0x02, 0x50, 0x02, 0x00, 0x00, 0, 42, 0x00)))
    }

    @Test fun storageInfo() {
        val bb = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(4).putShort(3).putShort(0).putLong(64_000_000_000L).putLong(41_000_000_000L).putInt(-1)
        assertEquals(64_000_000_000L to 41_000_000_000L, PtpData.storageInfo(bb.array()))
    }
}
