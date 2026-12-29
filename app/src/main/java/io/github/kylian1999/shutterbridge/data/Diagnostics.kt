package io.github.kylian1999.shutterbridge.data

import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.kylian1999.shutterbridge.App
import io.github.kylian1999.shutterbridge.camera.CameraIdentity
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * What each connection learned about the camera: model, firmware and the operations,
 * settings and Bluetooth services it offers. People with another camera share this report
 * so support can be added. It holds no serial numbers, addresses, network names or passwords.
 */
object Diagnostics {
    private const val PREFS = "diagnostics"
    private const val MAX_LINES = 400

    /** Saves what one connection type learned, replacing its previous report. */
    fun record(channel: String, lines: List<String>) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())
        val text = (listOf("[$channel] $stamp") + lines.take(MAX_LINES)).joinToString("\n")
        runCatching {
            App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(channel, text).apply()
        }
    }

    /** Adds one line, such as an error, to a channel's report. */
    fun note(channel: String, line: String) {
        val prefs = runCatching { App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE) }.getOrNull() ?: return
        val old = prefs.getString(channel, null) ?: "[$channel]"
        if (old.endsWith("\n$line")) return
        // The same few notes come back at every connection: keep the report readable.
        val lines = (old.lines() + line).let { if (it.size > MAX_LINES) it.take(MAX_LINES / 2) + it.takeLast(MAX_LINES / 2) else it }
        prefs.edit().putString(channel, lines.joinToString("\n")).apply()
    }

    fun hasAny(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all.isNotEmpty()

    fun report(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull()
        val head = listOf(
            "ShutterBuddy $version",
            "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}",
        )
        val sections = CHANNELS.mapNotNull { prefs.getString(it, null) }
        return (head + "" + sections.joinToString("\n\n")).joinToString("\n")
    }

    /** The connection types this report covers so far, and whether each has been recorded. */
    fun channels(context: Context): Map<String, Boolean> {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return CHANNELS.associateWith { prefs.contains(it) }
    }

    /** "Model: Sony ZV-E10, firmware 2.00" from the report, for the issue title. */
    fun modelLine(context: Context): String? =
        report(context).lineSequence().firstOrNull { it.startsWith("Model: ") }?.removePrefix("Model: ")

    /**
     * The GitHub form for a camera report, filled in where the address stays short enough;
     * a long report does not fit and is pasted by hand.
     */
    fun issueUrl(context: Context, withReport: Boolean): String {
        val enc = { v: String -> java.net.URLEncoder.encode(v, "UTF-8") }
        val base = "$REPO_URL/issues/new?template=camera-report.yml"
        val model = modelLine(context)?.let { "&model=" + enc(it) + "&title=" + enc("Camera report: $it") } ?: ""
        val report = if (withReport) "&report=" + enc(report(context)) else ""
        return base + model + report
    }

    /** True when the whole report fits in the form's web address. */
    fun fitsInUrl(context: Context): Boolean = issueUrl(context, true).length <= MAX_URL

    const val REPO_URL = "https://github.com/kylian1999/shutterbuddy"
    private const val MAX_URL = 7000
    private val CHANNELS = listOf("usb", "wifi-import", "wifi-remote", "bluetooth")

    fun share(context: Context) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "ShutterBuddy camera report")
            .putExtra(Intent.EXTRA_TEXT, report(context))
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    fun hex(codes: Collection<Int>): String = codes.sorted().joinToString(" ") { "%04X".format(it) }
}

/** The standard PTP DeviceInfo dataset (operation 0x1001). */
data class PtpDeviceInfo(
    val vendorExtension: Int,
    val vendorExtensionVersion: Int,
    val operations: Set<Int>,
    val events: Set<Int>,
    val properties: Set<Int>,
    val manufacturer: String,
    val model: String,
    val version: String,
    /** Only a fingerprint of the serial number: enough to recognise the camera, no use to anyone else. */
    val body: String?,
) {
    /** For the camera report: everything except what identifies this one camera. */
    fun describe(): List<String> = listOf(
        "Model: $manufacturer $model, firmware $version",
        "Vendor extension: 0x%08X v%d".format(vendorExtension, vendorExtensionVersion),
        "Operations: ${Diagnostics.hex(operations)}",
        "Events: ${Diagnostics.hex(events)}",
        "Properties: ${Diagnostics.hex(properties)}",
    )

    companion object {
        fun parse(data: ByteArray): PtpDeviceInfo? = runCatching {
            val bb = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
            fun u16() = bb.short.toInt() and 0xFFFF
            fun str(): String {
                val n = bb.get().toInt() and 0xFF
                if (n == 0) return ""
                val chars = CharArray(n) { bb.short.toInt().toChar() }
                return String(chars).trimEnd('\u0000')
            }
            fun list(): Set<Int> = List(bb.int) { u16() }.toSet()
            u16() // standard version
            val ext = bb.int
            val extVersion = u16()
            str() // vendor extension description
            u16() // functional mode
            val ops = list(); val events = list(); val props = list()
            list(); list() // capture and image formats
            val manufacturer = str(); val model = str(); val version = str()
            // Some cameras leave the serial number out altogether.
            val serial = runCatching { str() }.getOrNull()
            PtpDeviceInfo(ext, extVersion, ops, events, props, manufacturer, model, version, CameraIdentity.bodyId(serial))
        }.getOrNull()
    }
}
