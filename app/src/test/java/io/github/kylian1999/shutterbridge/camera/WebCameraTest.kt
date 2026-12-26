package io.github.kylian1999.shutterbridge.camera

import android.os.ParcelFileDescriptor
import io.github.kylian1999.shutterbridge.fake.FakeWebServer
import io.github.kylian1999.shutterbridge.fake.FakeWebServer.Companion.reply
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

/** The older cameras, as the public projects that talk to them describe their answers. */
@RunWith(RobolectricTestRunner::class)
class WebCameraTest {
    private val photo = ByteArray(150_000) { (it * 13).toByte() }
    private var folder = "PhotoRoot"
    private var ignoresRange = false
    private var breaksAt = Int.MAX_VALUE

    private val server: FakeWebServer = FakeWebServer { r, out ->
        val action = r.headers["soapaction"].orEmpty().substringAfter('#').trim('"')
        when {
            r.path == "/DmsDescPush.xml" -> out.reply(200, """<?xml version="1.0"?><root xmlns="urn:schemas-upnp-org:device-1-0"><device>
                <friendlyName>DSC-HX90V</friendlyName><modelName>SonyImagingDevice</modelName><UDN>uuid:00000000-0000-0010-8000-1a2b3c4d5e6f</UDN></device></root>""")
            action.startsWith("X_Transfer") -> out.reply(200, "<ok/>")
            action == "Browse" -> browse(r.body)?.let { out.reply(200, it) } ?: out.reply(500, "<fault/>")
            r.path == "/ORG1" -> {
                val from = r.headers["range"]?.takeIf { !ignoresRange }?.removePrefix("bytes=")?.removeSuffix("-")?.toInt() ?: 0
                if (breaksAt < photo.size) {
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${photo.size}\r\n\r\n".toByteArray() + photo.copyOf(breaksAt))
                    breaksAt = Int.MAX_VALUE
                } else out.reply(if (from > 0) 206 else 200, photo.copyOfRange(from, photo.size))
            }
            r.path == "/TN1" -> out.write("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n3\r\nabc\r\n2;x=y\r\nde\r\n0\r\n\r\n".toByteArray())
            else -> out.reply(404, "")
        }
    }

    private fun browse(body: String): String? {
        val id = body.substringAfter("<ObjectID>").substringBefore("</ObjectID>")
        val from = body.substringAfter("<StartingIndex>").substringBefore("<").toInt()
        val count = body.substringAfter("<RequestedCount>").substringBefore("<").toInt()
        fun item(n: Int, title: String, size: Int) = """<item id="i$n"><dc:title>$title</dc:title><dc:date>2017-05-06T07:08:%02d</dc:date>
            <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_TN;DLNA.ORG_CI=1">${server.url}/TN$n</res>
            <res protocolInfo="http-get:*:image/jpeg:DLNA.ORG_PN=JPEG_LRG;DLNA.ORG_CI=1">${server.url}/LRG$n</res>
            <res protocolInfo="http-get:*:image/jpeg:*" size="$size">${server.url}/ORG$n</res></item>""".format(n % 60)
        val all = when (id) {
            folder -> listOf("""<container id="day&amp;1"><dc:title>2017-05-06</dc:title></container>""")
            "day&amp;1" -> (1..230).map { item(it, if (it == 2) "DSC00002.ARW" else "DSC%05d.JPG".format(it), if (it == 1) photo.size else 500) }
            else -> return null
        }
        val page = all.drop(from).take(count)
        val didl = """<DIDL-Lite xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/">${page.joinToString("")}</DIDL-Lite>"""
        return """<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/"><s:Body><u:BrowseResponse xmlns:u="urn:schemas-upnp-org:service:ContentDirectory:1">
            <Result>${didl.replace("&", "&amp;").replace("<", "&lt;")}</Result><NumberReturned>${page.size}</NumberReturned><TotalMatches>${all.size}</TotalMatches></u:BrowseResponse></s:Body></s:Envelope>"""
    }

    private fun open() = WebCamera.open(SocketFactory.getDefault(), "127.0.0.1", server.port)

    @Test fun readsTheWholeCardInPages() = server.use {
        for (root in listOf("PhotoRoot", "PushRoot")) {
            folder = root
            val camera = open()
            assertEquals("DSC-HX90V", camera.identity.model); assertTrue(camera.identity.body != null)
            val list = camera.listFiles()
            assertTrue(list.complete); assertEquals(230, list.files.size)
            val first = list.files.first { it.name == "DSC00001.JPG" }
            assertEquals(photo.size.toLong(), first.size)
            assertEquals(LocalDateTime.parse("2017-05-06T07:08:01"), CameraClock.toLocal(first.cameraTime))
            assertEquals("a JPEG copy is not a RAW file", MediaKind.PHOTO, list.files.first { it.name == "DSC00002.JPG" }.kind)
            assertArrayEquals("abcde".toByteArray(), camera.thumbnail(first))
            assertEquals(first, camera.relocate(first))
            camera.close()
            assertTrue(server.requests.any { "X_TransferEnd" in it.headers["soapaction"].orEmpty() })
        }
    }

    @Test fun carriesOnAfterABreak() = server.use {
        val target = File.createTempFile("web", ".jpg")
        for (whole in listOf(false, true)) {
            ignoresRange = whole; breaksAt = 60_000
            val camera = open(); val file = camera.listFiles().files.first { it.name == "DSC00001.JPG" }
            var got = 0L
            ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE).use { fd ->
                try { camera.download(file, fd, AtomicBoolean()) { got = it }; fail() } catch (e: IOException) { }
                assertEquals(60_000L, got)
                assertTrue("one broken download is not a lost camera", camera.alive)
                camera.download(file, fd, AtomicBoolean(), got) { got = it }
            }
            assertArrayEquals(photo, target.readBytes())
        }
    }

    @Test fun noticesThatTheCameraIsGone() {
        val camera = open()
        server.close()
        try { camera.listFiles(); fail() } catch (e: IOException) { }
        assertFalse(camera.alive)
    }

    @Test fun refusesHarmfulXml() {
        try { WebCamera.describe("<!DOCTYPE a [<!ENTITY x SYSTEM \"file:///etc/passwd\">]><root>&x;</root>"); fail() } catch (e: IOException) { }
    }
}

@RunWith(RobolectricTestRunner::class)
class WebRemoteTest {
    private val calls = CopyOnWriteArrayList<String>()
    private var inRecMode = false
    private var mode = "still"
    private var recording = false
    private var aperture = "5.6"
    private var slowPhotos = 0
    @Volatile private var streams = 0
    @Volatile private var breakStream = false

    private fun packet(kind: Int, picture: ByteArray): ByteArray = byteArrayOf(0xFF.toByte(), kind.toByte(), 0, 1, 0, 0, 0, 0) +
        ByteBuffer.allocate(128).putInt(0x24356879).put((picture.size shr 16).toByte()).putShort(picture.size.toShort()).put(3).array() + picture + ByteArray(3)

    private val server: FakeWebServer = FakeWebServer { r, out ->
        if (r.path == "/liveview" && breakStream) out.reply(503, "") else if (r.path == "/liveview") {
            streams++
            out.write("HTTP/1.1 200 OK\r\n\r\n".toByteArray())
            while (!breakStream) { out.write(packet(2, ByteArray(40)) + packet(1, "picture".toByteArray())); out.flush(); Thread.sleep(10) }
        } else {
        val q = JSONObject(r.body)
        val params = q.getJSONArray("params")
        calls += q.getString("method") + params.let { if (it.length() == 0) "" else it.toString() }
        fun result(vararg values: Any) = JSONObject().put("result", JSONArray(values.toList())).put("id", 1).toString()
        fun error(code: Int) = JSONObject().put("error", JSONArray(listOf(code, "no"))).put("id", 1).toString()
        val apis = if (!inRecMode) listOf("startRecMode", "getEvent") else listOf("actTakePicture", "startMovieRec", "stopMovieRec", "setShootMode",
            "startLiveview", "stopLiveview", "stopRecMode", "setFNumber", "setExposureCompensation", "getEvent")
        out.reply(200, when (q.getString("method")) {
            "getAvailableApiList" -> result(JSONArray(apis))
            "startRecMode" -> { inRecMode = true; result(0) }
            "getEvent" -> if (q.getString("version") in listOf("1.3", "1.2")) error(14) else result(
                JSONObject().put("type", "availableApiList").put("names", JSONArray(apis)), JSONObject.NULL,
                JSONObject().put("type", "cameraStatus").put("cameraStatus", if (recording) "MovieRecording" else "IDLE"),
                JSONArray(listOf(JSONObject().put("type", "storageInformation").put("recordTarget", true).put("numberOfRecordableImages", 812))),
                JSONObject().put("type", "shootMode").put("currentShootMode", mode),
                JSONObject().put("type", "exposureCompensation").put("currentExposureCompensation", -2).put("minExposureCompensation", -9).put("maxExposureCompensation", 9).put("stepIndexOfExposureCompensation", 1),
                JSONObject().put("type", "fNumber").put("currentFNumber", aperture).put("fNumberCandidates", JSONArray(listOf("4.0", "5.6", "8.0"))),
                JSONObject().put("type", "isoSpeedRate").put("currentIsoSpeedRate", "AUTO").put("isoSpeedRateCandidates", JSONArray(listOf("AUTO", "100"))),
            )
            "setFNumber" -> { aperture = params.getString(0); result(0) }
            "setExposureCompensation" -> result(0)
            "setShootMode" -> { mode = params.getString(0); result(0) }
            "actTakePicture" -> if (slowPhotos > 0) error(40403) else result(JSONArray(listOf("http://x/a.jpg")))
            "awaitTakePicture" -> if (--slowPhotos > 0) error(40403) else result(JSONArray(listOf("http://x/a.jpg")))
            "startMovieRec" -> { recording = true; result(0) }
            "stopMovieRec" -> { recording = false; result("") }
            "startLiveview" -> result("${this.server.url}/liveview")
            else -> result(0)
        })
        }
    }

    private fun open() = WebRemote.open(SocketFactory.getDefault(), "127.0.0.1", "ILCE-6000", listOf(server.port))

    @Test fun controlsAnOlderCamera() = server.use {
        val remote = open()
        val props = remote.refresh()
        assertEquals("ILCE-6000", remote.identity.model)
        props[SonyProps.F_NUMBER]!!.let {
            assertEquals("f/5.6", it.text()); assertTrue(it.canChange); assertEquals(listOf("f/4.0", "f/5.6", "f/8.0"), it.choices.map(it::text))
        }
        assertFalse("may be read but not set", props[SonyProps.ISO]!!.canChange)
        assertEquals(812L, props[SonyProps.SHOTS_LEFT]!!.value)
        assertEquals("−0.7".replace('.', java.text.DecimalFormatSymbols.getInstance().decimalSeparator), props[SonyProps.EXPOSURE_BIAS]!!.text())
        assertTrue(remote.setProp(SonyProps.F_NUMBER, 2))
        assertEquals("f/8.0", remote.refresh()[SonyProps.F_NUMBER]!!.text())
        remote.setProp(SonyProps.EXPOSURE_BIAS, 3)
        assertTrue("setExposureCompensation[3]" in calls)

        slowPhotos = 2
        assertTrue(remote.takePhoto())
        assertEquals(2, calls.count { it == "awaitTakePicture" })
        assertTrue(remote.movie(true))
        assertTrue("switches to movie mode by itself", calls.indexOf("setShootMode[\"movie\"]") in 0 until calls.indexOf("startMovieRec"))
        assertEquals(1L, remote.refresh()[SonyProps.MOVIE_RECORDING]!!.value)
        assertTrue(remote.movie(false))

        fun picture(): ByteArray? {
            val until = System.nanoTime() + 6_000_000_000
            while (System.nanoTime() < until) { remote.liveViewFrame()?.let { return it }; Thread.sleep(5) }
            return null
        }
        assertArrayEquals("picture".toByteArray(), picture())
        // Switching modes ends the stream for a while; it comes back by itself.
        breakStream = true; Thread.sleep(1_200); remote.liveViewFrame()
        breakStream = false
        assertArrayEquals("picture".toByteArray(), picture())
        assertEquals(2, streams); assertTrue(calls.count { it == "startLiveview" } > 1)
        remote.close()
        assertTrue("stopRecMode" in calls)
    }

    @Test fun nobodyThereIsAConnectException() {
        server.close()
        try { open(); fail() } catch (e: java.net.ConnectException) { /* so the other protocol gets its turn */ }
    }

    @Test fun rejectsAStreamThatIsNotLiveView() {
        try { LiveViewStream.next(DataInputStream(ByteArrayInputStream(ByteArray(300)))); fail() } catch (e: IOException) { }
        assertNull(LiveViewStream.next(DataInputStream(ByteArrayInputStream(packet(2, ByteArray(10))))))
    }
}
