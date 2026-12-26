package io.github.kylian1999.shutterbridge.data

import android.content.Context
import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.camera.CameraFile
import io.github.kylian1999.shutterbridge.camera.MediaKind
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * What was on a camera's card last time, so the gallery shows at once while the card is read
 * again. Kept per camera, not per model: two of the same have different photos.
 */
object CardCache {
    private fun file(context: Context, name: String) =
        File(File(context.filesDir, "cards").apply { mkdirs() }, hash(name) + ".json")

    fun load(context: Context, camera: CameraProfile): List<CameraFile> = runCatching {
        val own = file(context, camera.id)
        if (own.exists()) decode(own.readText()) else fromModelFile(context, camera)
    }.getOrDefault(emptyList())

    fun save(context: Context, cameraId: String, files: List<CameraFile>) {
        runCatching {
            val f = file(context, cameraId)
            val tmp = File(f.path + ".tmp")
            tmp.writeText(encode(files))
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    fun remove(context: Context, cameraId: String) { file(context, cameraId).delete() }

    internal fun encode(files: List<CameraFile>): String = JSONArray().also { all ->
        files.forEach {
            all.put(JSONObject().put("n", it.name).put("s", it.size).put("c", it.cameraTime).put("k", it.kind.name).apply { if (it.unnamed) put("u", true); if (it.missed > 0) put("m", it.missed) })
        }
    }.toString()

    internal fun decode(text: String): List<CameraFile> {
        val all = JSONArray(text)
        return (0 until all.length()).map { i ->
            val o = all.getJSONObject(i)
            // Up to 0.4.4 the time ("t") was in the phone's time zone.
            val time = if (o.has("c")) o.getLong("c") else CameraClock.fromPhoneMillis(o.getLong("t"))
            CameraFile(0, o.getString("n"), o.getLong("s"), time, MediaKind.valueOf(o.getString("k")), cached = true, unnamed = o.optBoolean("u"), missed = o.optInt("m"))
        }
    }

    /** The list an earlier version kept per model: the first camera of that model takes it over. */
    private fun fromModelFile(context: Context, camera: CameraProfile): List<CameraFile> {
        val old = file(context, camera.model.ifBlank { return emptyList() })
        if (!old.exists()) return emptyList()
        val text = old.readText()
        val files = decode(text)
        val times = JSONArray(text)
        files.forEachIndexed { i, f ->
            times.getJSONObject(i).optLong("t").takeIf { it != 0L }?.let { ThumbCache.rename(context, "${f.name}|${f.size}|$it", f) }
        }
        save(context, camera.id, files)
        old.delete()
        return files
    }
}

/** Thumbnails on disk, by file (name, size, date): they stay valid across sessions. */
object ThumbCache {
    private const val MAX_BYTES = 150L * 1024 * 1024

    private fun dir(context: Context) = File(context.cacheDir, "thumbs").apply { mkdirs() }
    private fun file(context: Context, key: String) = File(dir(context), hash(key) + ".jpg")

    fun get(context: Context, f: CameraFile): ByteArray? =
        runCatching { file(context, f.key).takeIf { it.exists() }?.readBytes() }.getOrNull()

    fun put(context: Context, f: CameraFile, bytes: ByteArray) {
        runCatching { file(context, f.key).writeBytes(bytes) }
    }

    internal fun rename(context: Context, oldKey: String, f: CameraFile) {
        runCatching { file(context, oldKey).takeIf { it.exists() }?.renameTo(file(context, f.key)) }
    }

    /** Keeps the cache under its size limit, dropping the oldest thumbnails first. */
    fun trim(context: Context) {
        runCatching {
            val files = dir(context).listFiles()?.sortedBy { it.lastModified() } ?: return
            var total = files.sumOf { it.length() }
            for (f in files) {
                if (total <= MAX_BYTES) break
                total -= f.length()
                f.delete()
            }
        }
    }
}

private fun hash(text: String): String =
    MessageDigest.getInstance("SHA-1").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
