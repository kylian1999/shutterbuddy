package io.github.kylian1999.shutterbridge.camera

import android.os.ParcelFileDescriptor
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.SocketFactory

@RunWith(RobolectricTestRunner::class)
class PtpCameraTest {
    private val fake = FakePtpCamera()
    private var camera: PtpCamera? = null

    @After fun close() { camera?.close(); fake.close() }

    private fun open() = PtpCamera.open(SocketFactory.getDefault(), "127.0.0.1", fake.port).also { camera = it }

    @Test fun readsFoldersNewestFirst() {
        fake.fill(3)
        fake.folder(3, 1, "101MSDCF"); fake.file(300, 3, "DSC09999.ARW", date = "20261213T090000")
        fake.folder(4, 0, "M4ROOT"); fake.folder(5, 4, "CLIP"); fake.file(400, 5, "C0001.MP4", date = "20261210T090000"); fake.file(401, 5, "C0001M01.XML")
        val list = open().listFiles()
        assertTrue(list.complete)
        assertEquals(listOf("DSC09999.ARW", "C0001.MP4", "DSC00003.JPG", "DSC00002.JPG", "DSC00001.JPG"), list.files.map { it.name })
        assertEquals(CameraIdentity("ZV-E10", "2.00", CameraIdentity.bodyId(fake.serial)), camera!!.identity)
        assertEquals(41_000_000_000, camera!!.status().freeBytes)
    }

    @Test fun readsBothCardsAndHighHandles() {
        fake.cards = listOf(FakePtpCamera.CARD, 0x00030000, FakePtpCamera.CARD_2)
        fake.fill(1)
        fake.folder(0xC0000001.toInt(), 0, "DCIM", FakePtpCamera.CARD_2)
        fake.file(0xC0000002.toInt(), 0xC0000001.toInt(), "DSC00077.JPG", storage = FakePtpCamera.CARD_2)
        assertEquals(setOf("DSC00001.JPG", "DSC00077.JPG"), open().listFiles().files.map { it.name }.toSet())
    }

    @Test fun namesThatNeedTheFolderListedComeAnyway() {
        fake.namesNeedListing = true
        fake.fill(3)
        // A folder in the same folder: listing it makes the camera forget the names of the rest.
        fake.folder(50, 2, "SUBDIR"); fake.file(51, 50, "DSC00900.JPG")
        val list = open().listFiles()
        assertEquals(0, list.unnamed)
        assertEquals(4, list.files.size)
    }

    @Test fun namesCanComeFromTheProperty() {
        fake.fill(3); fake.nameless += listOf(101, 102, 103); fake.tellsNameByProperty = true
        val list = open().listFiles()
        assertEquals(0, list.unnamed)
        assertEquals(setOf("DSC00001.JPG", "DSC00002.JPG", "DSC00003.JPG"), list.files.map { it.name }.toSet())
    }

    @Test fun filesWithoutANameAreShownAndRecognised() {
        fake.fill(3); fake.nameless += listOf(101, 102)
        val before = CameraFile(0, "DSC00001.JPG", 1000, PtpData.parseDate("20261209T120001"), MediaKind.PHOTO, cached = true)
        val list = open().listFiles(listOf(before))
        assertEquals(3, list.files.size)
        assertEquals(2, list.unnamed)
        val byHandle = list.files.associateBy { it.handle }
        assertEquals("same size and time as last time", "DSC00001.JPG", byHandle[101]!!.name)
        assertEquals("named after its date", "20261209_120002.JPG", byHandle[102]!!.name)
        assertFalse(byHandle[103]!!.unnamed)
    }

    /** A ZV-E10 did this for 157 things on its card: say so, whatever they are. */
    @Test fun whatHasNoNameAndNoTypeIsCounted() {
        fake.fill(5); fake.nameless += listOf(101, 102, 103); fake.typeless += listOf(101, 102, 103)
        val list = open().listFiles()
        assertEquals(3, list.unknown); assertEquals(2, list.files.size); assertTrue(list.complete)
        assertFalse("not without being asked", 0x9211 in fake.requests)
    }

    @Test fun lookingCloserSurvivesACameraThatStopsAnswering() {
        org.robolectric.shadows.ShadowLog.setLoggable("ShutterBuddyProbe", android.util.Log.DEBUG)
        fake.fill(5); fake.nameless += 101; fake.typeless += 101
        assertEquals(4, open().listFiles().files.size)
        assertTrue(0x9211 in fake.requests && 0x100A in fake.requests)
        fake.nameless += 102; fake.typeless += 102; fake.silentOn += 0x100A
        assertEquals("the list is there all the same", 3, open().listFiles().files.size)
    }

    @Test fun refusedFilesMakeTheListIncomplete() {
        fake.fill(4); fake.refused += 102
        val list = open().listFiles()
        assertEquals(1, list.unread); assertFalse(list.complete); assertEquals(3, list.files.size)
    }

    @Test fun aCameraThatSwitchesOffIsNotAnEmptyCard() {
        fake.fill(40); fake.shutsDownAfter = 12
        val camera = open()
        try {
            camera.listFiles()
            fail("a card that stopped halfway was taken for the whole card")
        } catch (e: IOException) { /* so the list from last time stays */ }
        assertTrue("the connection itself is fine", camera.alive)
    }

    @Test fun aStretchOfDamagedFilesDoesNotHideTheRest() {
        fake.fill(60); fake.refused += 120..145
        val list = open().listFiles()
        assertEquals(26, list.unread); assertEquals(34, list.files.size)
    }

    @Test fun findsAFileBackUnderAnotherNumber() {
        fake.fill(3)
        val files = open().listFiles().files
        val wanted = files.first { it.name == "DSC00003.JPG" }
        assertEquals(wanted, camera!!.relocate(wanted))
        // DSC00001 was deleted on the camera; the others moved up.
        fake.items.clear()
        fake.folder(1, 0, "DCIM"); fake.folder(2, 1, "100MSDCF")
        fake.file(101, 2, "DSC00002.JPG", date = "20261209T120002"); fake.file(102, 2, "DSC00003.JPG", date = "20261209T120003")
        assertEquals(102, camera!!.relocate(wanted)?.handle)
        assertNull(camera!!.relocate(files.first { it.name == "DSC00001.JPG" }))
    }

    @Test fun findsAFileBackWhenNamesNeedListing() {
        fake.namesNeedListing = true; fake.fill(3)
        val wanted = open().listFiles().files.first { it.name == "DSC00002.JPG" }
        camera!!.close()
        fake.requests.clear()
        assertEquals(wanted.handle, open().relocate(wanted)?.handle)
        assertTrue("found by itself, without reading the whole card", fake.requests.count { it == 0x1008 } < 6)
    }

    @Test fun carriesOnWhereItStopped() {
        fake.fill(1, size = 200_000)
        val file = open().listFiles().files.single()
        val target = File.createTempFile("import", ".jpg")
        fake.breaksAfterBytes = 100_000
        var got = 0L
        ParcelFileDescriptor.open(target, ParcelFileDescriptor.MODE_READ_WRITE).use { fd ->
            try { camera!!.download(file, fd, AtomicBoolean()) { got = it }; fail("the connection broke") } catch (e: IOException) { }
            assertFalse(camera!!.alive)
            assertTrue("$got", got in 1..100_000)
            open().download(camera!!.relocate(file)!!, fd, AtomicBoolean(), got) { got = it }
        }
        assertEquals(200_000L, got)
        assertArrayEquals(fake.items.last().data, target.readBytes())
    }

    @Test fun refusesTheWrongMode() {
        fake.fill(1); fake.openSessionAnswer = 0x2006
        try { open(); fail() } catch (e: IOException) { assertNotNull(e.message) }
    }
}
