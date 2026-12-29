package io.github.kylian1999.shutterbridge.data

import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.CameraIdentity
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.camera.Protocol
import io.github.kylian1999.shutterbridge.camera.SonyModels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDateTime
import java.time.ZoneId

@RunWith(RobolectricTestRunner::class)
class CamerasTest {
    private var next = 0
    private val newId = { "new${++next}" }
    private fun body(serial: String) = CameraIdentity.bodyId(serial)
    private fun zv(serial: String?) = CameraIdentity("ZV-E10", "2.00", serial?.let(::body))
    private val a = CameraProfile("a", name = "Vlog", model = "ZV-E10", bodies = setOf(body("AAAA1111")!!), usbBody = body("AAAA1111"), wifiSsid = "DIRECT-aa:ZV-E10", wifiPassword = "password", lastSeen = 5)
    private val b = CameraProfile("b", name = "Reserve", model = "ZV-E10", bodies = setOf(body("BBBB2222")!!), usbBody = body("BBBB2222"), wifiSsid = "DIRECT-bb:ZV-E10", wifiPassword = "password", lastSeen = 3)
    private val list = CameraList(listOf(a, b), "a")

    @Test fun twoOfTheSameModelAreToldApart() {
        val (after, id) = list.recognise(zv("BBBB2222"), Protocol.USB, null, newId)
        assertEquals("b", id); assertEquals("b", after.activeId); assertEquals(2, after.cameras.size)
    }

    @Test fun aNewBodyOfAKnownModelIsAdded() {
        val (after, id) = list.recognise(zv("CCCC3333"), Protocol.USB, null, newId)
        assertEquals("new1", id); assertEquals(3, after.cameras.size)
        assertEquals("ZV-E10", after.active!!.model); assertEquals("", after.active!!.wifiSsid)
    }

    @Test fun anotherSerialNumberOverWifiIsNotAnotherCamera() {
        // What the camera gives over Wi-Fi may differ from USB, or per connection.
        val (after, id) = list.recognise(zv("0123456789ABCDEF"), Protocol.PTP_IP, "a", newId)
        assertEquals("a", id); assertEquals(2, after.cameras.size)
        assertEquals("the one from USB stays", body("AAAA1111"), after.byId("a")!!.usbBody)
        // Next time that number is known too.
        assertEquals("a", after.copy(activeId = "b").recognise(zv("0123456789ABCDEF"), Protocol.USB, null, newId).second)
    }

    @Test fun wifiDetailsOfAnotherCameraMoveToIt() {
        // The user typed the details of the A6400 while the ZV-E10 was active.
        val (after, id) = list.recognise(CameraIdentity("ILCE-6400"), Protocol.PTP_IP, "a", newId)
        assertEquals("new1", id)
        assertEquals("", after.byId("a")!!.wifiSsid); assertEquals("Vlog", after.byId("a")!!.name)
        assertEquals("DIRECT-aa:ZV-E10", after.active!!.wifiSsid); assertEquals("ILCE-6400", after.active!!.model)
    }

    @Test fun aCameraThatWasOnlySetUpIsFilledIn() {
        val setUp = CameraList(listOf(CameraProfile("x", name = "Nieuw", bleAddress = "11:22:33:44:55:66", bleName = "ZV-E10")), "x")
        val (after, id) = setUp.recognise(zv("DDDD4444"), Protocol.USB, null, newId)
        assertEquals("x", id); assertEquals("ZV-E10", after.active!!.model); assertEquals("Nieuw", after.active!!.label)
    }

    @Test fun cameraWithoutAModelNameStaysTheSame() {
        val (after, id) = list.recognise(CameraIdentity(""), Protocol.WEB, "b", newId)
        assertEquals("b", id); assertEquals("ZV-E10", after.active!!.model)
    }

    @Test fun removingPicksTheOneSeenLast() {
        assertEquals("b", list.without("a").activeId)
        assertEquals("a", list.without("b").activeId)
        assertNull(CameraList(listOf(a), "a").without("a").activeId)
    }

    @Test fun halfMadeCamerasDisappear() {
        val tidy = CameraList(listOf(CameraProfile("empty"), a), "empty").tidy()
        assertEquals(listOf("a"), tidy.cameras.map { it.id }); assertEquals("a", tidy.activeId)
    }

    @Test fun savesAndLoadsEverything() {
        val full = a.copy(
            firmware = "2.00", bleAddress = "11:22:33:44:55:66", bleName = "ZV-E10", locationToCamera = true, clockOffsetMinutes = -61,
            protocol = Protocol.PTP_IP, battery = 80, freeBytes = 1L shl 40, capacityBytes = 1L shl 41, shotsLeft = 812, via = "wifi", cardFiles = 163, newFiles = 0, cardTime = 9,
        )
        assertEquals(listOf(full, CameraProfile("empty")), CameraJson.decode(CameraJson.encode(listOf(full, CameraProfile("empty")))))
        assertNull(CameraJson.decode("not a list"))
        // As 0.4.4 wrote it.
        val old = CameraJson.decode("""[{"id":"q","name":"","model":"ZV-E10","bleAddress":"","bleName":"","wifiSsid":"s","wifiPassword":"p","battery":-1,"via":"wifi","lastSeen":7}]""")!!.single()
        assertEquals("ZV-E10", old.model); assertEquals(emptySet<String>(), old.bodies)
    }

    @Test fun takesOverTheOldSettings() {
        val saved = CameraList(listOf(a.copy(bodies = emptySet(), usbBody = null), b), "a")
        val settings = mapOf("bleAddress" to "11:22:33:44:55:66", "bleName" to "ZV-E10", "wifiSsid" to "DIRECT-new:ZV-E10", "wifiPassword" to "newpass1", "locationToCamera" to true, "clockOffset" to 5)
        val status = mapOf("model" to "ZV-E10", "battery" to 64, "free" to 100L, "capacity" to 200L, "time" to 77L, "via" to "wifi", "cardFiles" to 163)
        val after = migrated(saved, settings, status, newId)
        after.active!!.let {
            assertEquals("a", it.id); assertEquals("DIRECT-new:ZV-E10", it.wifiSsid); assertTrue(it.locationToCamera)
            assertEquals(64, it.battery); assertEquals(77L, it.lastSeen); assertEquals(5, it.clockOffsetMinutes)
        }
        assertEquals("the other camera keeps its own", "DIRECT-bb:ZV-E10", after.byId("b")!!.wifiSsid)
        // Someone who used the app before there was a list, and someone who never did.
        assertEquals("ZV-E10", migrated(CameraList(), settings, status, newId).active!!.model)
        assertEquals(emptyList<CameraProfile>(), migrated(CameraList(), emptyMap<String, Any>(), emptyMap<String, Any>(), newId).tidy().cameras)
    }

    @Test fun modelNames() {
        assertEquals("ZV-E10", SonyModels.fromSsid("DIRECT-aBC0:ZV-E10"))
        assertEquals("ILCE-7M4", SonyModels.fromSsid("DIRECT-x1:ILCE-7M4"))
        assertNull("a name of your own", SonyModels.fromSsid("DIRECT-x1:Kylians camera"))
        assertNull(SonyModels.fromSsid("Thuis:ZV-E10"))
        listOf("ZV-E10", "ILCE-6400", "ZV-1F", "ILME-FX30", "DSC-RX100M7").forEach { assertTrue(it, SonyModels.looksLikeCamera(it)) }
        listOf("WH-1000XM5", "LE_WF-1000XM4", "SRS-XB43", "").forEach { assertFalse(it, SonyModels.looksLikeCamera(it)) }
    }
}

@RunWith(RobolectricTestRunner::class)
class ImportedFilesTest {
    private fun at(clock: String) = CameraClock.toMillis(LocalDateTime.parse(clock))
    private fun file(name: String, size: Long, clock: String, unnamed: Boolean = false) = CameraFile(1, name, size, at(clock), MediaKind.PHOTO, unnamed = unnamed)
    private val photo = file("DSC00001.JPG", 1234, "2026-12-09T12:00:01")

    @Test fun remembersAcrossTimeZones() {
        // 0.4.4 kept the time as the phone saw it: the same photo in Amsterdam and in Tokyo.
        for (zone in listOf("Europe/Amsterdam", "Asia/Tokyo", "Asia/Kathmandu", "Pacific/Kiritimati")) {
            val phone = LocalDateTime.parse("2026-12-09T12:00:01").atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
            assertTrue(zone, photo in ImportedFiles().plus(listOf("DSC00001.JPG|1234|$phone")))
        }
    }

    @Test fun otherFilesAreNew() {
        val have = ImportedFiles().plus(listOf(photo.key))
        assertTrue(photo in have)
        assertFalse(file("DSC00001.JPG", 1235, "2026-12-09T12:00:01") in have)
        assertFalse("the counter went round", file("DSC00001.JPG", 1234, "2026-12-25T08:30:00") in have)
        assertFalse("a burst has the same time", file("DSC00002.JPG", 1234, "2026-12-09T12:00:01") in have)
        assertFalse("seconds differ, so no time zone", file("DSC00001.JPG", 1234, "2026-12-09T13:00:02") in have)
    }

    @Test fun recognisesAFileThatLostItsName() {
        val have = ImportedFiles().plus(listOf(photo.key))
        assertTrue(file("20261209_120001.JPG", 1234, "2026-12-09T12:00:01", unnamed = true) in have)
        assertFalse(file("20261209_120002.JPG", 1234, "2026-12-09T12:00:02", unnamed = true) in have)
    }

    @Test fun aFileThatGetsItsNameLaterIsNotNew() {
        val have = ImportedFiles().plus(listOf(ImportedFiles.keyOf(file("20261209_120001.JPG", 1234, "2026-12-09T12:00:01", unnamed = true))))
        assertTrue("still without a name", file("20261209_120001.JPG", 1234, "2026-12-09T12:00:01", unnamed = true) in have)
        assertTrue("now with its name", photo in have)
        assertFalse(file("DSC00001.JPG", 1234, "2026-12-09T12:00:02") in have)
    }

    /** RAW files can all be the same size, and a burst has the same second. */
    @Test fun aBurstIsRatherImportedTwiceThanMissed() {
        fun raw(n: Int) = file("DSC0000$n.ARW", 24_000_000, "2026-12-09T12:00:01")
        fun nameless(n: Int) = file("20261209_120001-$n.ARW", 24_000_000, "2026-12-09T12:00:01", unnamed = true)
        val one = ImportedFiles().plus(listOf(ImportedFiles.keyOf(nameless(1))))
        assertEquals("one of these is here, but which?", emptySet<String>(), one.among(listOf(raw(1), raw(2), raw(3))))
        val named = ImportedFiles().plus(listOf(raw(1).key))
        assertEquals("another one has that name", setOf(raw(1).key), named.among(listOf(raw(1), nameless(2))))
        val all = named.plus(listOf(raw(2).key, raw(3).key))
        assertEquals(3, all.among(listOf(raw(1), nameless(2), nameless(3))).size)
    }

    @Test fun countsEveryFileOnce() {
        val have = ImportedFiles().plus(listOf(photo.key, photo.key, "broken", "a|b", "DSC|x|1|2"))
        assertEquals(2, have.count)
    }

    @Test fun cardListSurvivesSaving() {
        val files = listOf(photo, file("20261209_120002.JPG", 5_000_000_000, "2026-12-09T12:00:02", unnamed = true))
        assertEquals(files.map { it.copy(handle = 0, cached = true) }, CardCache.decode(CardCache.encode(files)))
        val phone = LocalDateTime.parse("2026-12-09T12:00:01").atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        assertEquals("as 0.4.4 wrote it", photo.key, CardCache.decode("""[{"n":"DSC00001.JPG","s":1234,"t":$phone,"k":"PHOTO"}]""").single().key)
    }
}
