package io.github.kylian1999.shutterbridge.transfer

import android.app.Application
import android.graphics.Bitmap
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.CameraRefusedException
import io.github.kylian1999.shutterbridge.camera.FileSource
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.data.AppSettings
import io.github.kylian1999.shutterbridge.fake.FakeMedia
import io.github.kylian1999.shutterbridge.fake.ShadowFileCalls
import io.github.kylian1999.shutterbridge.geo.Fix
import io.github.kylian1999.shutterbridge.geo.Track
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicBoolean

/** What ends up on the phone: place, time and the right folder. See [ShadowFileCalls] for photos. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(shadows = [ShadowFileCalls::class])
class ImporterTest {
    private lateinit var app: Application
    private lateinit var media: FakeMedia
    private val local = LocalDateTime.parse("2026-12-01T12:00:00")
    private val shot = CameraClock.toMillis(local)

    @Before fun start() {
        app = ApplicationProvider.getApplicationContext()
        media = Robolectric.setupContentProvider(FakeMedia::class.java, "media")
    }

    /** Files by handle; a handle that is not there is one the camera refuses. */
    private class Local(val files: Map<Int, ByteArray>, val broken: Boolean = false) : FileSource {
        var asked = 0
        override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
            asked++
            if (broken) throw IOException("strange answer")
            val bytes = files[file.handle] ?: throw CameraRefusedException("refused")
            ParcelFileDescriptor.AutoCloseOutputStream(target.dup()).use { it.write(bytes) }
            onProgress(bytes.size.toLong())
        }
    }

    private fun jpeg(date: String? = "2026:12:01 12:00:00", gps: Boolean = false): ByteArray = File.createTempFile("src", ".jpg").run {
        outputStream().use { Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 90, it) }
        ExifInterface(path).apply {
            date?.let { setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, it) }
            if (gps) setLatLong(35.0, 139.0)
            saveAttributes()
        }
        readBytes()
    }

    /** A route around [time], in [zone]: twelve hundredths of a degree per minute or so. */
    private fun track(zone: String, time: Long = local.atZone(ZoneId.of(zone)).toInstant().toEpochMilli()) =
        Track(listOf(Fix(time - 120_000, 52.0, 4.0, 1.0, 5f, zone), Fix(time + 120_000, 52.2, 4.2, 3.0, 5f, zone)))

    private fun import(source: FileSource, files: List<CameraFile>, track: Track? = null, offset: Int = 0, settings: AppSettings = AppSettings()) =
        Importer(app).importAll(source, ImportJob(files, "ZV-E10", settings, offset, track), AtomicBoolean(), onImported = {}) {}

    private fun entry(name: String) = media.entries.values.single { it.name == name }
    private fun CameraFile(handle: Int, name: String, kind: MediaKind, time: Long = shot) = CameraFile(handle, name, 1000, time, kind)

    @Test fun photoRawAndVideoGetTheirPlace() {
        val clip = javaClass.getResourceAsStream("/clip.mp4")!!.readBytes()
        val photo = jpeg()
        val result = import(
            Local(mapOf(1 to photo, 2 to photo, 3 to clip)),
            listOf(CameraFile(1, "A.JPG", MediaKind.PHOTO), CameraFile(2, "A.ARW", MediaKind.RAW), CameraFile(3, "C.MP4", MediaKind.VIDEO, shot + 60_000)),
            track("Europe/Amsterdam"),
        )
        assertEquals(emptyList<String>(), result.failed); assertEquals(3, result.imported)
        assertEquals(local.atZone(ZoneId.of("Europe/Amsterdam")).toInstant().toEpochMilli(), entry("A.JPG").values.getAsLong(MediaStore.MediaColumns.DATE_TAKEN))
        assertArrayEquals("RAW stays as it was", photo, entry("A.ARW").file.readBytes())
        assertTrue(entry("A.xmp").file.readText().contains("exif:GPSLatitude=\"52,6.000000N\""))
        assertTrue(entry("C.MP4").file.readBytes().toString(Charsets.ISO_8859_1).contains("+52.1500+004.1500"))
        assertEquals("DCIM/ZV-E10", entry("A.JPG").values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
        assertEquals("Documents/ZV-E10 RAW", entry("A.ARW").values.getAsString(MediaStore.MediaColumns.RELATIVE_PATH))
    }

    /** Taken in Tokyo with the clock on Tokyo time, imported at home in Amsterdam. */
    @Test fun aTripGetsTheTimeOfThatPlace() {
        import(Local(mapOf(1 to jpeg())), listOf(CameraFile(1, "A.JPG", MediaKind.PHOTO)), track("Asia/Tokyo"))
        assertEquals(local.atZone(ZoneId.of("Asia/Tokyo")).toInstant().toEpochMilli(), entry("A.JPG").values.getAsLong(MediaStore.MediaColumns.DATE_TAKEN))
    }

    @Test fun aClockThatIsOffIsCorrected() {
        // The clock is ten minutes slow: the route is found ten minutes later.
        val real = local.plusMinutes(10).atZone(ZoneId.of("Europe/Amsterdam")).toInstant().toEpochMilli()
        import(Local(mapOf(1 to jpeg())), listOf(CameraFile(1, "A.ARW", MediaKind.RAW)), track("Europe/Amsterdam", real), offset = 10, settings = AppSettings(maxGapMinutes = 3))
        assertEquals(real, entry("A.ARW").values.getAsLong(MediaStore.MediaColumns.DATE_TAKEN))
        assertTrue(entry("A.xmp").file.readText().contains("52,6.000000N"))
    }

    @Test fun placeFromTheCameraStays() {
        val result = import(Local(mapOf(1 to jpeg(gps = true))), listOf(CameraFile(1, "A.ARW", MediaKind.RAW)), track("Europe/Amsterdam"))
        assertEquals(1, result.withLocation)
        assertTrue("no other place next to it", media.entries.values.none { it.name == "A.xmp" })
    }

    @Test fun oneRefusedFileDoesNotStopTheRest() {
        val files = (1..4).map { CameraFile(it, "F$it.JPG", MediaKind.PHOTO) }
        val result = import(Local(mapOf(1 to jpeg(), 3 to jpeg(date = null), 4 to jpeg())), files)
        assertEquals(3, result.imported); assertEquals(1, result.failed.size); assertNull(result.stoppedBecause)
        assertTrue("nothing half on the phone", media.entries.values.none { it.pending })
    }

    /** An older camera breaks off one download, while it still answers other requests. */
    @Test fun aBrokenDownloadCarriesOn() {
        val photo = jpeg()
        val starts = ArrayList<Long>()
        val source = object : FileSource {
            override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
                starts += startAt
                val end = if (starts.size == 1) 100 else photo.size
                FileOutputStream(target.fileDescriptor).let { it.channel.position(startAt); it.write(photo, startAt.toInt(), end - startAt.toInt()) }
                onProgress(end.toLong())
                if (starts.size == 1) throw java.io.EOFException("gone")
            }
        }
        val result = Importer(app).importAll(source, ImportJob(listOf(CameraFile(1, "A.ARW", MediaKind.RAW)), "ZV-E10", AppSettings()), AtomicBoolean(), reconnect = { source }, onImported = {}) {}
        assertEquals(emptyList<String>(), result.failed); assertEquals(listOf(0L, 100L), starts)
        assertArrayEquals(photo, entry("A.ARW").file.readBytes())
    }

    /** Android closes an app that starts such a service and then does not show its notification. */
    @Test fun theServiceShowsItselfAlsoWhenTheImportIsOver() {
        val service = Robolectric.buildService(ImportService::class.java).create().startCommand(0, 1)
        assertEquals(2, shadowOf(service.get()).lastForegroundNotificationId)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
    }

    @Test fun stopsWhenEverythingFails() {
        val source = Local(emptyMap(), broken = true)
        val result = import(source, (1..100).map { CameraFile(it, "F$it.JPG", MediaKind.PHOTO) })
        assertEquals("not a hundred times the same", 5, source.asked)
        assertNotNull(result.stoppedBecause); assertEquals(95, result.notTried); assertEquals(0, media.entries.size)
    }
}
