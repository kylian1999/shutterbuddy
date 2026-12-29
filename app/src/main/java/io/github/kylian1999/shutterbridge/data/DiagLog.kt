package io.github.kylian1999.shutterbridge.data

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Extended diagnostics, off by default. While on, everything the app logs (also the detail
 * lines from [trace]: every camera request, Bluetooth message and state change) is written to a
 * file in the app's own storage, so a problem can be read back afterwards and shared.
 * Passwords are never logged; Wi-Fi network names and Bluetooth addresses are left out too.
 */
object DiagLog {
    private const val TAG = "ShutterBuddyDiag"
    private const val MAX_BYTES = 4L * 1024 * 1024
    private val _enabled = MutableStateFlow(false)
    val enabled: StateFlow<Boolean> = _enabled

    /** True while extended diagnostics are on: cheap to check before building a trace line. */
    @Volatile var on = false
        private set
    private var reader: java.lang.Process? = null
    private lateinit var dir: File

    fun init(context: Context) {
        dir = File(context.filesDir, "diagnostics").apply { mkdirs() }
        val enabled = context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE).getBoolean("enabled", false)
        if (enabled) start(context)
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences("diagnostics", Context.MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply()
        if (enabled) start(context) else stop()
    }

    /** A detail line, only logged while extended diagnostics are on. */
    fun trace(area: String, message: () -> String) {
        if (on) Log.d(TAG, "[$area] ${message()}")
    }

    private fun current() = File(dir, "log.txt")
    private fun previous() = File(dir, "log.1.txt")

    @Synchronized
    private fun start(context: Context) {
        if (on) return
        on = true
        _enabled.value = true
        Log.i(TAG, "Extended diagnostics on: ${header(context).replace('\n', ' ')}")
        // The app may read its own log lines; copy them into the file as they come.
        thread(isDaemon = true, name = "diagnostics") {
            try {
                val p = ProcessBuilder("logcat", "-v", "threadtime", "--pid=${Process.myPid()}", "-T", "1")
                    .redirectErrorStream(true).start()
                reader = p
                var out = current().apply { if (!exists()) writeText(header(context) + "\n") }.let { java.io.FileOutputStream(it, true) }
                var size = current().length()
                p.inputStream.bufferedReader().forEachLine { line ->
                    if (!on) return@forEachLine
                    val bytes = (line + "\n").toByteArray()
                    out.write(bytes)
                    size += bytes.size
                    if (size > MAX_BYTES) {
                        out.close()
                        previous().delete()
                        current().renameTo(previous())
                        out = java.io.FileOutputStream(current(), true)
                        size = 0
                    }
                }
                out.close()
            } catch (e: Exception) {
                Log.w(TAG, "Diagnostics log stopped", e)
            }
        }
    }

    @Synchronized
    private fun stop() {
        if (!on) return
        Log.i(TAG, "Extended diagnostics off")
        on = false
        _enabled.value = false
        reader?.destroy()
        reader = null
    }

    fun sizeBytes(): Long = if (::dir.isInitialized) current().length() + previous().length() else 0

    fun clear() {
        previous().delete()
        current().writeText("")
    }

    /** Shares the log as one text file (older part first). */
    fun share(context: Context) {
        val out = File(File(context.cacheDir, "share").apply { mkdirs() }, "shutterbuddy-diagnostics.txt")
        out.writeText(header(context) + "\n\n")
        if (previous().exists()) out.appendBytes(previous().readBytes())
        if (current().exists()) out.appendBytes(current().readBytes())
        val uri = FileProvider.getUriForFile(context, context.packageName + ".files", out)
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "ShutterBuddy diagnostics")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** Which cameras are saved and what is known of each; no names, addresses or passwords. */
    private fun cameras(): String {
        val list = CameraStore.list
        return "Cameras (${list.cameras.size}): " + list.cameras.joinToString("; ") { c ->
            "${c.model.ifBlank { "model unknown" }} ${c.firmware}".trim() + (if (c.id == list.activeId) " [active]" else "") +
                " paired=${c.paired} wifiSaved=${c.hasWifi} protocol=${c.protocol ?: "-"} locationToCamera=${c.locationToCamera} clock=${c.clockOffsetMinutes}"
        }
    }

    private fun header(context: Context): String {
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val s = Settings(context).state.value
        return listOf(
            "ShutterBuddy $version diagnostics, ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}",
            "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "Settings: autoStart=${s.autoStart} autoImport=${s.autoImport} importRaw=${s.importRaw} geotag=${s.geotag} route=${s.tracking}",
            cameras(),
        ).joinToString("\n")
    }
}
