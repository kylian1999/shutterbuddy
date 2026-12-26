package io.github.kylian1999.shutterbridge.data

import android.content.Context
import io.github.kylian1999.shutterbridge.camera.CameraIdentity
import io.github.kylian1999.shutterbridge.camera.CameraStatus
import io.github.kylian1999.shutterbridge.camera.Protocol
import io.github.kylian1999.shutterbridge.camera.SonyModels
import io.github.kylian1999.shutterbridge.widget.Widgets
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** One of "your cameras": how to reach it, its own settings, and what it last reported. */
data class CameraProfile(
    val id: String,
    /** Name the user gave it; empty means "use the model". */
    val name: String = "",
    val model: String = "",
    val firmware: String = "",
    /** Fingerprints of the serial number the camera has given, over any connection. */
    val bodies: Set<String> = emptySet(),
    /** The one given over USB, where it is certain to stay the same. */
    val usbBody: String? = null,
    val bleAddress: String = "",
    val bleName: String = "",
    val wifiSsid: String = "",
    val wifiPassword: String = "",
    /** Send this camera the phone's location over Bluetooth. */
    val locationToCamera: Boolean = false,
    /** Correction for this camera's clock: minutes to add to its time. */
    val clockOffsetMinutes: Int = 0,
    /** How it answered over Wi-Fi last time. */
    val protocol: Protocol? = null,
    val battery: Int? = null,
    val freeBytes: Long? = null,
    val capacityBytes: Long? = null,
    val shotsLeft: Long? = null,
    val via: String = "",
    val lastSeen: Long = 0,
    /** Photos and videos on the card, and how many of them are not on the phone yet. */
    val cardFiles: Int? = null,
    val newFiles: Int? = null,
    /** When the camera's card was last read. */
    val cardTime: Long = 0,
) {
    val label: String get() = name.ifBlank { model.ifBlank { impliedModel ?: bleName.ifBlank { "Camera" } } }
    val hasWifi: Boolean get() = wifiSsid.isNotBlank() && wifiPassword.isNotBlank()
    val paired: Boolean get() = bleAddress.isNotBlank()

    /** The model as far as it can be told before the camera was ever connected. */
    val impliedModel: String? get() =
        model.ifBlank { null } ?: SonyModels.fromSsid(wifiSsid) ?: SonyModels.modelIn(bleName)

    /** Nothing in it at all: left behind by a setup that was not finished. */
    val isEmpty: Boolean get() = name.isBlank() && model.isBlank() && bodies.isEmpty() && !paired && wifiSsid.isBlank()

    /**
     * Surely not this camera: another model, or another serial number. The number only counts
     * over USB; whether cameras always give the same one over Wi-Fi is not certain, and a wrong
     * guess would add a new camera to the list at every connection.
     */
    fun isOther(identity: CameraIdentity, protocol: Protocol): Boolean {
        if (model.isNotBlank() && identity.model.isNotBlank() && !model.equals(identity.model, ignoreCase = true)) return true
        val body = identity.body ?: return false
        return protocol == Protocol.USB && usbBody != null && body !in bodies && CameraIdentity.comparable(usbBody, body)
    }
}

data class CameraList(val cameras: List<CameraProfile> = emptyList(), val activeId: String? = null) {
    val active: CameraProfile? get() = byId(activeId)
    fun byId(id: String?): CameraProfile? = cameras.firstOrNull { it.id == id }
    fun byAddress(address: String): CameraProfile? =
        cameras.firstOrNull { it.paired && it.bleAddress.equals(address, ignoreCase = true) }

    fun change(id: String, change: (CameraProfile) -> CameraProfile): CameraList =
        copy(cameras = cameras.map { if (it.id == id) change(it) else it })

    /** Without [id]; if it was the active one, the camera seen last takes its place. */
    fun without(id: String): CameraList {
        val rest = cameras.filter { it.id != id }
        return CameraList(rest, if (activeId == id) rest.maxByOrNull { it.lastSeen }?.id else activeId)
    }

    /** Drops half-made cameras and an active camera that is not in the list. */
    fun tidy(): CameraList {
        val kept = cameras.filter { !it.isEmpty }
        return CameraList(kept, activeId?.takeIf { id -> kept.any { it.id == id } } ?: kept.maxByOrNull { it.lastSeen }?.id)
    }

    /**
     * A camera has answered: which of these is it? Returns the list with that camera brought up
     * to date and active, and its id. A camera nobody knew yet is added.
     *
     * [usedId] is the camera whose Wi-Fi details were used to connect; null over USB, where
     * nothing says beforehand which camera is on the cable.
     */
    fun recognise(identity: CameraIdentity, protocol: Protocol, usedId: String?, newId: () -> String): Pair<CameraList, String> {
        val used = byId(usedId)
        val sameBody = identity.body?.let { body -> cameras.firstOrNull { body in it.bodies } }
        var list = this
        fun added(camera: CameraProfile) = camera.also { list = list.copy(cameras = list.cameras + it) }
        val match: CameraProfile = when {
            used != null && (sameBody == null || sameBody.id == used.id) && !used.isOther(identity, protocol) -> used
            used != null -> {
                // These Wi-Fi details turn out to be another camera's: hand them over.
                val rest = used.copy(wifiSsid = "", wifiPassword = "", protocol = null)
                val nothingLeft = rest.copy(name = "").isEmpty
                list = if (nothingLeft) list.without(used.id) else list.change(used.id) { rest }
                (sameBody ?: added(CameraProfile(newId(), name = if (nothingLeft) used.name else "")))
                    .copy(wifiSsid = used.wifiSsid, wifiPassword = used.wifiPassword)
            }
            sameBody != null -> sameBody
            else -> {
                val possible = cameras.filter { !it.isOther(identity, protocol) }
                val sameModel = possible.filter { it.impliedModel.equals(identity.model, ignoreCase = true) }
                sameModel.firstOrNull { it.id == activeId } ?: sameModel.maxByOrNull { it.lastSeen }
                    // Set up, but never connected, so its model is not known yet: probably this one.
                    ?: possible.firstOrNull { it.id == activeId && (it.impliedModel == null || identity.model.isBlank()) }
                    ?: added(CameraProfile(newId()))
            }
        }
        val now = match.copy(
            model = identity.model.ifBlank { match.model },
            firmware = identity.firmware ?: match.firmware,
            bodies = (match.bodies + listOfNotNull(identity.body)).toList().takeLast(MAX_BODIES).toSet(),
            usbBody = identity.body.takeIf { protocol == Protocol.USB } ?: match.usbBody,
        )
        return list.change(now.id) { now }.copy(activeId = now.id) to now.id
    }

    private companion object { const val MAX_BODIES = 8 }
}

/** What the app last heard from the active camera, for the overview and the home screen widget. */
data class LastStatus(
    val model: String = "",
    val battery: Int? = null,
    val freeBytes: Long? = null,
    val capacityBytes: Long? = null,
    val shotsLeft: Long? = null,
    val via: String = "",
    val time: Long = 0,
    val firmware: String = "",
    val cardFiles: Int? = null,
    val newFiles: Int? = null,
    val cardTime: Long = 0,
) {
    companion object {
        fun of(p: CameraProfile?): LastStatus = if (p == null) LastStatus() else LastStatus(
            p.model, p.battery, p.freeBytes, p.capacityBytes, p.shotsLeft, p.via, p.lastSeen, p.firmware, p.cardFiles, p.newFiles, p.cardTime,
        )
    }
}

/**
 * The list of cameras: the only place that knows how to reach a camera and what it last said.
 * Everything in the app that is about "the camera" is about the active one, unless it is
 * connected to a camera already; then it keeps that camera's id.
 */
object CameraStore {
    private const val PREFS = "cameras"
    private const val VERSION = 2
    private lateinit var app: Context
    private val _state = MutableStateFlow(CameraList())
    val state: StateFlow<CameraList> = _state
    private val _status = MutableStateFlow(LastStatus())
    /** The last status of the active camera. */
    val status: StateFlow<LastStatus> = _status

    /** When the user last picked a camera by hand: that choice is not overruled for a while. */
    @Volatile var chosenAt = 0L
        private set

    val list: CameraList get() = _state.value
    val active: CameraProfile? get() = _state.value.active

    fun init(context: Context) {
        app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val saved = prefs.getString("list", null)?.let { CameraJson.decode(it) }
            ?.let { CameraList(it, prefs.getString("active", null)) }
        val list = (if (prefs.getInt("version", 1) < VERSION) migrate(saved ?: CameraList()) else saved ?: CameraList()).tidy()
        _state.value = list
        _status.value = LastStatus.of(list.active)
        save(list)
    }

    @Synchronized
    private fun set(change: (CameraList) -> CameraList) {
        val before = _state.value
        val after = change(before)
        if (after == before) return
        _state.value = after
        save(after)
        val status = LastStatus.of(after.active)
        if (status != _status.value || after.activeId != before.activeId) {
            _status.value = status
            Widgets.update(app)
        }
    }

    fun update(id: String, change: (CameraProfile) -> CameraProfile) = set { it.change(id, change) }

    /** Makes [id] the active camera because the user asked for it. */
    fun choose(id: String) {
        chosenAt = System.currentTimeMillis()
        activate(id)
    }

    fun activate(id: String) = set { l -> if (l.byId(id) == null) l else l.copy(activeId = id) }

    /** Adds [camera] to the list and makes it active. */
    fun add(camera: CameraProfile): String {
        val p = camera.copy(id = newId())
        chosenAt = System.currentTimeMillis()
        set { it.copy(cameras = it.cameras + p, activeId = p.id) }
        return p.id
    }

    fun remove(id: String) {
        set { it.without(id) }
        CardCache.remove(app, id)
    }

    /** A camera has answered; see [CameraList.recognise]. Returns its id. */
    @Synchronized
    fun recognise(identity: CameraIdentity, protocol: Protocol, usedId: String?): String {
        var id = ""
        set { list ->
            val (next, found) = list.recognise(identity, protocol, usedId, ::newId)
            id = found
            next.change(found) {
                it.copy(
                    via = if (protocol == Protocol.USB) "USB" else "wifi", lastSeen = System.currentTimeMillis(),
                    protocol = if (protocol == Protocol.USB) it.protocol else protocol,
                )
            }
        }
        return id
    }

    /** Battery and card space as the camera just told them; unknown fields keep their last value. */
    fun report(id: String, status: CameraStatus, shotsLeft: Long? = null) = update(id) {
        it.copy(
            battery = status.batteryPercent ?: it.battery, freeBytes = status.freeBytes ?: it.freeBytes,
            capacityBytes = status.capacityBytes ?: it.capacityBytes, shotsLeft = shotsLeft ?: it.shotsLeft,
            lastSeen = System.currentTimeMillis(),
        )
    }

    /** What is on the card, after reading all of it. */
    fun reportCard(id: String, files: Int, newFiles: Int) =
        update(id) { it.copy(cardFiles = files, newFiles = newFiles, cardTime = System.currentTimeMillis()) }

    private fun migrate(saved: CameraList): CameraList {
        val settings = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val status = app.getSharedPreferences("camera_status", Context.MODE_PRIVATE)
        val list = migrated(saved, settings.all, status.all, ::newId)
        // Written first, so nothing is lost if the app is stopped right here. After that the
        // Wi-Fi password should not linger in a second place.
        save(list.tidy())
        settings.edit().remove("bleAddress").remove("bleName").remove("wifiSsid").remove("wifiPassword")
            .remove("locationToCamera").remove("clockOffset").apply()
        status.edit().clear().apply()
        return list
    }

    private fun newId() = UUID.randomUUID().toString()

    private fun save(list: CameraList) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("list", CameraJson.encode(list.cameras)).putString("active", list.activeId).putInt("version", VERSION).apply()
    }
}

/** The list of cameras as text. Fields that are missing (from an older version) get their default. */
internal object CameraJson {
    fun encode(cameras: List<CameraProfile>): String = JSONArray().also { all ->
        cameras.forEach { p ->
            all.put(JSONObject().apply {
                put("id", p.id); put("name", p.name); put("model", p.model); put("firmware", p.firmware)
                put("bodies", JSONArray(p.bodies.toList())); put("usbBody", p.usbBody)
                put("bleAddress", p.bleAddress); put("bleName", p.bleName)
                put("wifiSsid", p.wifiSsid); put("wifiPassword", p.wifiPassword)
                put("locationToCamera", p.locationToCamera); put("clockOffset", p.clockOffsetMinutes)
                put("protocol", p.protocol?.name) // a null value leaves the field out
                put("battery", p.battery); put("free", p.freeBytes); put("capacity", p.capacityBytes); put("shots", p.shotsLeft)
                put("via", p.via); put("lastSeen", p.lastSeen)
                put("cardFiles", p.cardFiles); put("newFiles", p.newFiles); put("cardTime", p.cardTime)
            })
        }
    }.toString()

    fun decode(json: String): List<CameraProfile>? = runCatching {
        val all = JSONArray(json)
        (0 until all.length()).map { i ->
            val o = all.getJSONObject(i)
            fun int(name: String) = if (o.isNull(name)) null else o.optInt(name)
            fun long(name: String) = if (o.isNull(name)) null else o.optLong(name)
            CameraProfile(
                id = o.getString("id"), name = o.optString("name"), model = o.optString("model"), firmware = o.optString("firmware"),
                bodies = o.optJSONArray("bodies")?.let { b -> (0 until b.length()).map { b.getString(it) }.toSet() } ?: emptySet(),
                usbBody = o.optString("usbBody").ifBlank { null },
                bleAddress = o.optString("bleAddress"), bleName = o.optString("bleName"),
                wifiSsid = o.optString("wifiSsid"), wifiPassword = o.optString("wifiPassword"),
                locationToCamera = o.optBoolean("locationToCamera"), clockOffsetMinutes = o.optInt("clockOffset"),
                protocol = Protocol.entries.firstOrNull { it.name == o.optString("protocol") },
                battery = int("battery"), freeBytes = long("free"), capacityBytes = long("capacity"), shotsLeft = long("shots"),
                via = o.optString("via"), lastSeen = o.optLong("lastSeen"),
                cardFiles = int("cardFiles"), newFiles = int("newFiles"), cardTime = o.optLong("cardTime"),
            )
        }
    }.getOrNull()
}

/**
 * Up to 0.4.4 the active camera's details lived in the settings, copied from and to the list,
 * and the last status was one for all cameras. Brings both into the list.
 */
internal fun migrated(saved: CameraList, settings: Map<String, *>, status: Map<String, *>, newId: () -> String): CameraList {
    fun text(from: Map<String, *>, name: String) = (from[name] as? String).orEmpty()
    fun int(name: String) = status[name] as? Int
    fun long(name: String) = status[name] as? Long
    val offset = settings["clockOffset"] as? Int ?: 0
    val model = text(status, "model")

    val start = if (saved.active != null) saved else newId().let { id -> CameraList(saved.cameras + CameraProfile(id, model = model), id) }
    return start.copy(cameras = start.cameras.map { it.copy(clockOffsetMinutes = offset) }).change(start.activeId!!) { p ->
        val linked = p.copy(
            bleAddress = text(settings, "bleAddress").ifBlank { p.bleAddress }, bleName = text(settings, "bleName").ifBlank { p.bleName },
            wifiSsid = text(settings, "wifiSsid").ifBlank { p.wifiSsid }, wifiPassword = text(settings, "wifiPassword").ifBlank { p.wifiPassword },
            locationToCamera = settings["locationToCamera"] as? Boolean ?: p.locationToCamera,
        )
        // The status of another camera than the active one belongs to nobody in particular.
        if (model.isBlank() || (p.model.isNotBlank() && p.model != model)) linked
        else linked.copy(
            model = model, firmware = text(status, "firmware"),
            battery = int("battery"), freeBytes = long("free"), capacityBytes = long("capacity"), shotsLeft = long("shots"),
            via = text(status, "via"), lastSeen = long("time") ?: 0,
            cardFiles = int("cardFiles"), newFiles = int("newFiles"), cardTime = long("cardTime") ?: 0,
        )
    }
}
