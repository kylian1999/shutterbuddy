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
    /** Every test its own camera: the app remembers per camera what it cannot do. */
    private val fake = FakePtpCamera(serial = "%032d".format(java.util.concurrent.ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE)))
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
    }

    /** The same list, whether asked for file by file or all at once. */
    @Test fun theWholeCardAtOnceGivesTheSameList() = sameListAtOnce()
    @Test fun theSameByTheBook() { fake.bareEmptyTexts = false; sameListAtOnce() }

    private fun sameListAtOnce() {
        fake.fill(60); fake.folder(3, 1, "101MSDCF")
        fake.file(300, 3, "DSC09999.ARW", date = "20261213T090000"); fake.file(301, 3, "C0001.MP4", date = "20261213T100000")
        fake.file(302, 3, "C0001.XML"); fake.nameless += 105; fake.leftovers += 110..149
        val slowly = open().listFiles()
        val before = fake.requests.count { it == 0x1008 }
        fake.requests.clear(); fake.describesAll = true
        val quickly = open().listFiles()
        assertEquals(slowly.files, quickly.files)
        assertEquals(22, quickly.files.size); assertEquals(1, quickly.unnamed); assertEquals(0, quickly.unread)
        assertEquals("what was deleted is not worth a word", 0, quickly.unknown)
        assertTrue("$before", before > 60)
        assertTrue("${fake.requests.count { it == 0x1008 }}", fake.requests.count { it == 0x1008 } < 12)
    }

    /** The card that took 22 to 33 seconds: 157 deleted files in 25 folders, and 5 photos. */
    @Test fun deletedFilesHardlyCostTime() {
        fake.describesAll = true
        fake.folder(1, 0, "DCIM")
        for (day in 1..25) {
            fake.folder(1 + day, 1, "2026-11-%02d".format(day))
            for (i in 1..7) { val handle = day * 100 + i; fake.file(handle, 1 + day, "DSC%05d.ARW".format(handle)); fake.leftovers += handle }
        }
        fake.folder(50, 1, "2026-12-29"); for (i in 1..5) fake.file(9000 + i, 50, "DSC0999$i.ARW", date = "20261229T12000$i")
        val camera = open(); fake.requests.clear()
        val list = camera.listFiles()
        assertEquals(5, list.files.size); assertEquals(0, list.unknown); assertTrue(list.complete)
        assertTrue("${fake.requests.size} requests instead of more than 200", fake.requests.size < 45)
    }

    /** Asking for everything takes a ZV-E10 seconds: not worth it for a few photos. */
    @Test fun aFewPhotosAreReadOneByOne() {
        fake.fill(10); fake.describesAll = true
        assertEquals(10, open().listFiles().files.size)
        assertFalse(0x9805 in fake.requests)
    }

    @Test fun whatTheWholeCardAnswerLeavesOutIsAskedFor() {
        fake.fill(30); fake.describesAll = true; fake.leavesOut += listOf(1, 107, 108, 130)
        val list = open().listFiles()
        assertEquals(30, list.files.size); assertTrue(list.complete)
    }

    /** Another date would make every photo look new, and import it again. */
    @Test fun aDifferentAnswerForTheWholeCardIsNotUsed() {
        fake.fill(30)
        val right = open().listFiles().files
        fake.describesAll = true; fake.otherDate = "20261209T235959"
        assertEquals(right, open().listFiles().files)
        fake.requests.clear()
        assertEquals(right, open().listFiles().files)
        assertFalse("not asked again", 0x9805 in fake.requests)
    }

    @Test fun cancellingSaysNothingAboutTheCamera() {
        fake.fill(40); fake.describesAll = true; fake.silentOn += 0x9805
        val first = open()
        val reading = kotlin.concurrent.thread { runCatching { first.listFiles() } }
        val until = System.nanoTime() + 5_000_000_000
        while (0x9805 !in fake.requests && System.nanoTime() < until) Thread.sleep(10)
        first.abort(); reading.join(5_000)
        fake.silentOn.clear(); fake.requests.clear()
        assertEquals(40, open().listFiles().files.size)
        assertTrue("asked again", 0x9805 in fake.requests)
    }

    @Test fun aCameraThatNeverAnswersForTheWholeCardIsReadFileByFile() {
        val timeout = PtpCamera.wholeCardTimeoutMs
        PtpCamera.wholeCardTimeoutMs = 300
        try {
            fake.fill(40); fake.describesAll = true; fake.silentOn += 0x9805
            val first = open()
            try { first.listFiles(); fail() } catch (e: IOException) { }
            assertFalse("the app connects again", first.alive)
            assertEquals(40, open().listFiles().files.size)
        } finally { PtpCamera.wholeCardTimeoutMs = timeout }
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
