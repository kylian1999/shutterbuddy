package io.github.kylian1999.shutterbridge

import android.content.ContentUris
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.exifinterface.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.FileSource
import io.github.kylian1999.shutterbridge.camera.MediaKind
import io.github.kylian1999.shutterbridge.data.AppSettings
import io.github.kylian1999.shutterbridge.geo.Fix
import io.github.kylian1999.shutterbridge.geo.Track
import io.github.kylian1999.shutterbridge.transfer.ImportJob
import io.github.kylian1999.shutterbridge.transfer.Importer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Runs the real import path (MediaStore, EXIF, MP4, XMP) with local files instead of a camera. */
@RunWith(AndroidJUnit4::class)
class ImporterTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val testCtx = InstrumentationRegistry.getInstrumentation().context
    private val resolver = ctx.contentResolver

    private class LocalSource(val files: Map<Int, File>) : FileSource {
        override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
            FileOutputStream(target.fileDescriptor).use { out -> files.getValue(file.handle).inputStream().use { it.copyTo(out) } }
            onProgress(file.size)
        }
    }

    @Test
    fun importsAndGeotagsPhotoVideoAndRaw() {
        val shot = "2026:12:01 12:00:00"
        val shotMs = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).parse(shot)!!.time
        val dir = ctx.cacheDir
        val id = System.currentTimeMillis() % 100000

        val jpg = File(dir, "src.jpg").apply {
            val bmp = Bitmap.createBitmap(64, 48, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
            outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
            ExifInterface(path).apply { setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, shot); saveAttributes() }
        }
        val raw = File(dir, "src.arw").apply { writeBytes(jpg.readBytes()) }
        val mp4 = File(dir, "src.mp4").apply { testCtx.assets.open("clip.mp4").use { i -> outputStream().use { i.copyTo(it) } } }

        val files = listOf(
            CameraFile(1, "T$id.JPG", jpg.length(), 0, MediaKind.PHOTO),
            CameraFile(2, "T$id.ARW", raw.length(), 0, MediaKind.RAW),
            CameraFile(3, "C$id.MP4", mp4.length(), CameraClock.fromPhoneMillis(shotMs + 60_000), MediaKind.VIDEO),
        )
        val track = Track(listOf(
            Fix(shotMs - 120_000, 52.0, 4.0, 1.0, 5f),
            Fix(shotMs + 120_000, 52.2, 4.2, 3.0, 5f),
        ))
        val result = Importer(ctx).importAll(
            LocalSource(mapOf(1 to jpg, 2 to raw, 3 to mp4)), ImportJob(files, "ZV-E10", AppSettings(), track = track),
            AtomicBoolean(false), onImported = {},
        ) {}

        assertEquals(result.failed.toString(), emptyList<String>(), result.failed)
        assertEquals(3, result.imported)
        assertEquals(3, result.withLocation)

        // Photo: EXIF GPS, halfway between the two route points.
        val photoUri = find(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "T$id.JPG")
        resolver.openFileDescriptor(photoUri, "r")!!.use {
            val ll = ExifInterface(it.fileDescriptor).latLong
            assertNotNull("JPEG has no GPS", ll)
            assertEquals(52.1, ll!![0], 1e-4)
            assertEquals(4.1, ll[1], 1e-4)
        }
        // Video: location readable by Android's own metadata reader.
        val videoUri = find(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), "C$id.MP4")
        MediaMetadataRetriever().apply {
            setDataSource(ctx, videoUri)
            val loc = extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION)
            // One minute after the photo: three quarters of the way between the route points.
            assertTrue("video location: $loc", loc != null && loc.startsWith("+52.1500+004.1500"))
            assertNotNull(extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))
            release()
        }
        // RAW: file plus sidecar in Documents.
        val filesUri = MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        find(filesUri, "T$id.ARW")
        val xmp = find(filesUri, "T$id.xmp")
        val text = resolver.openInputStream(xmp)!!.use { it.readBytes().decodeToString() }
        assertTrue(text, text.contains("exif:GPSLatitude=\"52,6.000000N\""))
    }

    private fun find(collection: android.net.Uri, name: String): android.net.Uri {
        resolver.query(
            collection, arrayOf(MediaStore.MediaColumns._ID),
            "${MediaStore.MediaColumns.DISPLAY_NAME} = ?", arrayOf(name), null,
        )!!.use { c ->
            assertTrue("$name not found in $collection", c.moveToFirst())
            return ContentUris.withAppendedId(collection, c.getLong(0))
        }
    }
}
