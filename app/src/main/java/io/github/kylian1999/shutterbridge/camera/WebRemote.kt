package io.github.kylian1999.shutterbridge.camera

import android.util.Log
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.ConnectException
import java.util.concurrent.atomic.AtomicReference
import javax.net.SocketFactory
import kotlin.concurrent.thread

/**
 * An older Sony camera in "Ctrl w/ Smartphone" (or Smart Remote) mode: Sony's Camera Remote API,
 * JSON requests over HTTP and live view as one endless stream of pictures.
 *
 * These cameras describe settings in words ("5.6", "1/60") with a list of what is possible now.
 * Here a setting's value is its place in that list, and [CameraProp.texts] holds the words.
 */
class WebRemote private constructor(
    private val client: WebClient,
    private val sockets: AbortableSockets,
    private val address: WebClient.Address,
    model: String,
) : RemoteSession {
    override val protocol: Protocol get() = Protocol.WEB
    override val identity = CameraIdentity(model)

    /** The setting as Sony names it, and what the app knows it as. */
    private class Setting(val name: String, val code: Int)
    private val settings = listOf(
        Setting("ExposureMode", SonyProps.EXPOSURE_MODE), Setting("FNumber", SonyProps.F_NUMBER),
        Setting("ShutterSpeed", SonyProps.SHUTTER), Setting("IsoSpeedRate", SonyProps.ISO),
        Setting("FocusMode", SonyProps.FOCUS_MODE), Setting("WhiteBalanceMode", SonyProps.WHITE_BALANCE),
    )
    private val props = HashMap<Int, CameraProp>()
    private var apis: Set<String> = emptySet()
    private var shootMode = ""
    private var eventVersion = "1.0"
    @Volatile private var closed = false
    private val frame = AtomicReference<ByteArray?>()

    private fun call(method: String, vararg params: Any, version: String = "1.0", timeoutMs: Int = 10_000): JSONArray {
        if (closed) throw IOException(tr(R.string.err_connection_lost))
        val body = JSONObject().put("method", method).put("params", JSONArray(params.toList())).put("id", 1).put("version", version)
        val text = client.post(address, body.toString(), mapOf("Content-Type" to "application/json"), timeoutMs).text()
        val answer = try { JSONObject(text) } catch (e: JSONException) { throw IOException(tr(R.string.err_unexpected_answer), e) }
        answer.optJSONArray("error")?.let { throw ApiException(it.optInt(0), it.optString(1)) }
        return answer.optJSONArray("result") ?: answer.optJSONArray("results") ?: JSONArray()
    }

    /** The camera understood the request but will not do it (now). */
    private class ApiException(val code: Int, message: String) : IOException("$message ($code)")

    private fun start(report: MutableList<String>) {
        apis = available()
        report += "APIs: " + apis.sorted().joinToString(" ")
        // Many models only offer the controls after this.
        if ("startRecMode" in apis) {
            call("startRecMode")
            for (i in 0 until 20) {
                apis = available()
                if ("actTakePicture" in apis || "startMovieRec" in apis || "startLiveview" in apis) break
                Thread.sleep(250)
            }
            report += "After startRecMode: " + apis.sorted().joinToString(" ")
        }
        // Newer versions tell more (battery, focus mode); ask for the newest the camera knows.
        eventVersion = EVENT_VERSIONS.firstOrNull { v -> runCatching { call("getEvent", false, version = v) }.isSuccess } ?: "1.0"
        refresh()
        report += "Events: v$eventVersion; settings: " + props.values.joinToString(" ") { "%04X=%s".format(it.code, it.text()) }
        if ("startLiveview" in apis) startLiveView()
    }

    private fun available(): Set<String> = call("getAvailableApiList").optJSONArray(0)?.let { list ->
        (0 until list.length()).map { list.optString(it) }.toSet()
    } ?: emptySet()

    override fun refresh(): Map<Int, CameraProp> {
        val events = try { call("getEvent", false, version = eventVersion) } catch (e: ApiException) { return HashMap(props) }
        for (i in 0 until events.length()) {
            // Most entries are one object; a few are a list of them (one per card, per battery).
            when (val e = events.opt(i)) {
                is JSONObject -> event(e)
                is JSONArray -> (0 until e.length()).mapNotNull { e.optJSONObject(it) }.forEach { event(it) }
            }
        }
        return HashMap(props)
    }

    private fun event(e: JSONObject) {
        when (val type = e.optString("type")) {
            "availableApiList" -> e.optJSONArray("names")?.let { n -> apis = (0 until n.length()).map { n.optString(it) }.toSet() }
            "shootMode" -> shootMode = e.optString("currentShootMode")
            "cameraStatus" -> plain(SonyProps.MOVIE_RECORDING, if (e.optString("cameraStatus") == "MovieRecording") 1 else 0)
            "storageInformation" -> if (e.optBoolean("recordTarget", true)) plain(SonyProps.SHOTS_LEFT, e.optLong("numberOfRecordableImages", 0))
            "batteryInfo" -> e.optJSONArray("batteryInfo")?.optJSONObject(0)?.let { b ->
                val full = b.optInt("levelDenom", 0); val now = b.optInt("levelNumer", -1)
                if (full > 0 && now >= 0) plain(SonyProps.BATTERY, now * 100L / full)
            }
            "exposureCompensation" -> exposureCompensation(e)
            "whiteBalance" -> words(settings.last(), e.optString("currentWhiteBalanceMode"), emptyList())
            else -> settings.firstOrNull { it.name.replaceFirstChar(Char::lowercase) == type }?.let { s ->
                val list = e.optJSONArray("${type}Candidates")
                words(s, e.optString("current${s.name}"), list?.let { l -> (0 until l.length()).map { l.optString(it) } } ?: emptyList())
            }
        }
    }

    private fun plain(code: Int, value: Long) { props[code] = CameraProp(code, 0, false, true, value) }

    private fun words(setting: Setting, current: String, choices: List<String>) {
        if (current.isEmpty()) { props.remove(setting.code); return }
        val all = if (current in choices) choices else listOf(current) + choices
        props[setting.code] = CameraProp(
            setting.code, 0, writable = "set${setting.name}" in apis, enabled = true, value = all.indexOf(current).toLong(),
            choices = choices.map { all.indexOf(it).toLong() },
            texts = all.withIndex().associate { (i, text) -> i.toLong() to shown(setting.code, text) },
        )
        words[setting.code] = all
    }
    private val words = HashMap<Int, List<String>>()

    private fun shown(code: Int, text: String): String = when (code) {
        SonyProps.F_NUMBER -> "f/$text"
        SonyProps.EXPOSURE_MODE -> when (text) {
            "Program Auto" -> "P"; "Aperture" -> "A"; "Shutter" -> "S"; "Manual" -> "M"
            "Intelligent Auto" -> "AUTO"; "Superior Auto" -> "AUTO+"
            else -> text
        }
        else -> text
    }

    /** Given in steps of 1/3 or 1/2 EV; the app counts in thousandths, like the newer cameras. */
    private fun exposureCompensation(e: JSONObject) {
        val steps = if (e.optInt("stepIndexOfExposureCompensation") == 2) 2 else 3
        val min = e.optInt("minExposureCompensation"); val max = e.optInt("maxExposureCompensation")
        val now = e.optInt("currentExposureCompensation")
        val values = (min..max).map { it.toLong() }
        props[SonyProps.EXPOSURE_BIAS] = CameraProp(
            SonyProps.EXPOSURE_BIAS, 0, writable = "setExposureCompensation" in apis, enabled = true, value = now.toLong(),
            choices = values,
            texts = (values + now.toLong()).associateWith { SonyProps.format(SonyProps.EXPOSURE_BIAS, Math.round(it * 1000.0 / steps)) },
        )
    }

    override fun setProp(code: Int, value: Long): Boolean {
        val sent = runCatching {
            if (code == SonyProps.EXPOSURE_BIAS) call("setExposureCompensation", value.toInt())
            else {
                val name = settings.firstOrNull { it.code == code }?.name ?: return false
                call("set$name", words[code]?.getOrNull(value.toInt()) ?: return false)
            }
        }
        sent.exceptionOrNull()?.let { if (it !is ApiException) throw it else Log.w(TAG, "Setting refused: ${it.message}") }
        return sent.isSuccess
    }

    /** The camera takes photos only in its photo mode and films only in its movie mode. */
    private fun mode(wanted: String) {
        if (shootMode == wanted || "setShootMode" !in apis) return
        call("setShootMode", wanted)
        for (i in 0 until 20) {
            refresh()
            if (shootMode == wanted) return
            Thread.sleep(150)
        }
    }

    override fun takePhoto(): Boolean = refusable {
        mode("still")
        try {
            call("actTakePicture", timeoutMs = 30_000)
        } catch (e: ApiException) {
            // A long exposure: the photo is still being made. Wait for it rather than call it failed.
            if (e.code != STILL_CAPTURING) throw e
            for (i in 0 until 10) {
                try { call("awaitTakePicture", timeoutMs = 60_000); break }
                catch (again: ApiException) { if (again.code != STILL_CAPTURING) throw again }
            }
        }
    }

    override fun movie(start: Boolean): Boolean = refusable {
        if (start) mode("movie")
        call(if (start) "startMovieRec" else "stopMovieRec")
    }

    private fun refusable(action: () -> Unit): Boolean = try {
        action(); true
    } catch (e: ApiException) {
        Log.w(TAG, "Camera refused: ${e.message}")
        false
    }

    // ---------- Live view ----------

    override fun liveViewFrame(): ByteArray? = frame.getAndSet(null)

    /**
     * Reads the stream on its own thread and keeps the newest picture; older ones are skipped.
     * Cameras end the stream now and then, when switching between photo and movie for instance.
     * Then it is asked for again for as long as the session lasts; whether the camera itself is
     * still there shows from the other requests.
     */
    private fun startLiveView() {
        fun ask() = WebClient.Address.parse(call("startLiveview").optString(0)) ?: throw IOException(tr(R.string.err_unexpected_answer))
        var from = ask()
        thread(isDaemon = true, name = "web-liveview") {
            var failures = 0
            while (!closed) {
                try {
                    if (failures > 0) from = ask()
                    client.get(from).use { answer ->
                        val input = DataInputStream(answer.body)
                        while (!closed) {
                            LiveViewStream.next(input)?.let { frame.set(it) }
                            failures = 0
                        }
                    }
                } catch (e: Exception) {
                    if (closed) return@thread
                    Log.w(TAG, "Live view stream stopped: ${e.message}")
                    failures++
                    Thread.sleep(minOf(500L * failures, 3_000L))
                }
            }
        }
    }

    override fun close() {
        if (closed) return
        runCatching { if ("stopLiveview" in apis) call("stopLiveview", timeoutMs = 2_000) }
        runCatching { if ("stopRecMode" in apis) call("stopRecMode", timeoutMs = 2_000) }
        abort()
    }

    override fun abort() {
        closed = true
        sockets.abort()
    }

    companion object {
        private const val TAG = "ShutterBuddy"
        private const val STILL_CAPTURING = 40403
        private val EVENT_VERSIONS = listOf("1.3", "1.2", "1.1", "1.0")
        /** Where cameras of different years put the same service. */
        val PORTS = listOf(8080, 10000)

        fun open(factory: SocketFactory, host: String, model: String?, ports: List<Int> = PORTS): WebRemote {
            var refused: IOException? = null
            for (port in ports) {
                val sockets = AbortableSockets(factory)
                val remote = WebRemote(WebClient(sockets), sockets, WebClient.Address(host, port, "/sony/camera"), model.orEmpty())
                val report = arrayListOf("Model: Sony ${model ?: "?"}", "Protocol: Camera Remote API, port $port")
                try {
                    remote.start(report)
                    Diagnostics.record("wifi-remote", report)
                    return remote
                } catch (e: ConnectException) {
                    remote.abort()
                    refused = e
                } catch (e: Exception) {
                    remote.abort()
                    if (report.size > 2) Diagnostics.record("wifi-remote", report + "Failed: ${e.message}")
                    throw e
                }
            }
            throw refused!!
        }
    }
}

/**
 * The live view stream: packets with an 8 byte header (FF, kind, number, time), a 128 byte
 * header with the size of the picture, the picture, and some padding. All numbers big-endian.
 */
internal object LiveViewStream {
    private const val START = 0x24356879
    private const val PICTURE = 1
    private const val MAX_PICTURE = 8 * 1024 * 1024

    /** The next picture, or null when the packet held something else (focus frames). */
    fun next(input: DataInputStream): ByteArray? {
        val start = input.readUnsignedByte()
        val kind = input.readUnsignedByte()
        input.readFully(ByteArray(6))
        if (start != 0xFF || input.readInt() != START) throw IOException(tr(R.string.err_unexpected_answer))
        val size = (input.readUnsignedByte() shl 16) or input.readUnsignedShort()
        val padding = input.readUnsignedByte()
        if (size > MAX_PICTURE) throw IOException(tr(R.string.err_unexpected_answer))
        input.readFully(ByteArray(120))
        val data = ByteArray(size).also { input.readFully(it) }
        input.readFully(ByteArray(padding))
        return data.takeIf { kind == PICTURE && size > 0 }
    }
}
