package io.github.kylian1999.shutterbridge.camera

import android.os.ParcelFileDescriptor
import android.util.Log
import io.github.kylian1999.shutterbridge.R
import io.github.kylian1999.shutterbridge.data.Diagnostics
import io.github.kylian1999.shutterbridge.tr
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.SAXException
import java.io.FileOutputStream
import java.io.IOException
import java.time.LocalDateTime
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.net.SocketFactory
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.withLock

/**
 * An older Sony camera in "Send to Smartphone" mode (about 2013 to 2018, and a few later ones):
 * the card is offered as a UPnP media server on port 64321. Two extra requests of Sony's tell
 * the camera that a transfer starts and ends. Depending on what was chosen on the camera, the
 * photos are in PushRoot (picked on the camera) or PhotoRoot (everything).
 */
class WebCamera private constructor(
    private val client: WebClient,
    private val sockets: AbortableSockets,
    private val host: String,
    private val port: Int,
) : CameraSource {
    override val protocol: Protocol get() = Protocol.WEB
    override var identity: CameraIdentity = CameraIdentity("")
        private set
    @Volatile override var alive: Boolean = true
        private set

    private class Item(val url: String, val thumbUrl: String?)
    private val items = HashMap<Int, Item>()
    private var root = PUSH_ROOT
    private val turn = ReentrantLock(true)

    private fun start(report: MutableList<String>) {
        client.get(at("/DmsDescPush.xml")).let { answer ->
            val ok = answer.ok
            val text = answer.text()
            if (!ok) throw WrongModeException(tr(R.string.err_no_session))
            identity = describe(text)
        }
        report += "Model: Sony ${identity.model}, firmware ${identity.firmware ?: "?"}"
        val begin = push("X_TransferStart", "")
        report += "X_TransferStart: $begin"
        // The camera refuses the folder that does not belong to the choice made on it.
        root = listOf(PUSH_ROOT, PHOTO_ROOT).firstOrNull { browse(it, 0, 1) != null } ?: throw IOException(tr(R.string.err_card_not_released))
        report += "Folder: $root"
    }

    private fun at(path: String) = WebClient.Address(host, port, path)

    /** Asks for one page of a folder; null when the camera refuses. */
    private fun browse(folder: String, from: Int, count: Int): Page? {
        val answer = soap(CONTENT_DIRECTORY, "/upnp/control/ContentDirectory", "Browse",
            "<ObjectID>${escape(folder)}</ObjectID><BrowseFlag>BrowseDirectChildren</BrowseFlag><Filter>*</Filter>" +
                "<StartingIndex>$from</StartingIndex><RequestedCount>$count</RequestedCount><SortCriteria></SortCriteria>")
        if (!answer.ok) { answer.close(); return null }
        val page = xml(answer.text()).documentElement
        val result = page.all("Result").firstOrNull()?.textContent.orEmpty()
        fun number(name: String) = page.all(name).firstOrNull()?.textContent?.trim()?.toIntOrNull() ?: 0
        val children = if (result.isBlank()) emptyList() else xml(result).documentElement.childElements()
        return Page(children, number("NumberReturned"), number("TotalMatches"))
    }

    private class Page(val children: List<Element>, val returned: Int, val total: Int)

    private fun push(action: String, arguments: String): Int =
        soap(PUSH_LIST, "/upnp/control/XPushList", action, arguments).use { it.status }

    private fun soap(service: String, path: String, action: String, arguments: String): WebClient.Response = client.post(
        at(path),
        "<?xml version=\"1.0\" encoding=\"UTF-8\"?>" +
            "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">" +
            "<s:Body><u:$action xmlns:u=\"$service\">$arguments</u:$action></s:Body></s:Envelope>",
        mapOf("Content-Type" to "text/xml; charset=\"utf-8\"", "SOAPACTION" to "\"$service#$action\""),
    )

    override fun listFiles(known: List<CameraFile>, onProgress: (Int, List<CameraFile>) -> Unit): CardListing = locked {
        val files = ArrayList<CameraFile>()
        var seen = 0
        var unread = 0
        items.clear()
        fun folder(id: String, depth: Int) {
            var from = 0
            while (true) {
                val page = browse(id, from, PAGE)
                if (page == null) { unread++; return }
                for (child in page.children) {
                    if (child.localName == "container" && depth < MAX_DEPTH) folder(child.getAttribute("id"), depth + 1)
                    else if (child.localName == "item") {
                        val copies = child.childElements().filter { it.localName == "res" && it.textContent.isNotBlank() }
                        if (copies.isEmpty()) unread++ else item(child, copies, files.size)?.let { files += it }
                    }
                    onProgress(++seen, files)
                }
                from += page.returned
                if (page.returned <= 0 || from >= page.total) return
            }
        }
        folder(root, 0)
        CardListing(files.sortedByDescending { it.cameraTime }, unread).also { listed = it.files }
    }

    /**
     * One photo or video. It comes with several addresses: the original and smaller copies. For
     * RAW files these cameras offer only a JPEG copy over Wi-Fi, so that is what it is called then.
     * Null for anything the app does not import.
     */
    private fun item(e: Element, copies: List<Element>, handle: Int): CameraFile? {
        val title = e.all("title").firstOrNull()?.textContent?.trim().orEmpty()
        val thumb = copies.firstOrNull { "JPEG_TN" in it.getAttribute("protocolInfo") }
        val best = copies.maxBy { rank(it) }
        val url = best.textContent.trim()
        val isJpeg = "image/jpeg" in best.getAttribute("protocolInfo")
        val name = when {
            MediaKind.of(title) == MediaKind.RAW && isJpeg -> title.substringBeforeLast('.') + ".JPG"
            MediaKind.of(title) != null -> title
            title.isNotEmpty() && isJpeg -> "$title.JPG"
            title.isNotEmpty() && "video/mp4" in best.getAttribute("protocolInfo") -> "$title.MP4"
            else -> return null
        }
        val date = e.all("date").firstOrNull()?.textContent?.trim().orEmpty()
        val time = runCatching { CameraClock.toMillis(LocalDateTime.parse(date.take(19).let { if (it.length == 10) it + "T00:00:00" else it })) }.getOrDefault(0L)
        items[handle] = Item(url, thumb?.textContent?.trim() ?: e.all("albumArtURI").firstOrNull()?.textContent?.trim())
        return CameraFile(handle, name, best.getAttribute("size").toLongOrNull() ?: 0L, time, MediaKind.of(name) ?: return null)
    }

    /** The original first, then the copies from large to small. */
    private fun rank(copy: Element): Long {
        val kind = copy.getAttribute("protocolInfo")
        val size = copy.getAttribute("size").toLongOrNull() ?: 0L
        val order = when {
            "JPEG_TN" in kind -> 0L
            "JPEG_SM" in kind -> 1L
            "JPEG_MED" in kind -> 2L
            "JPEG_LRG" in kind -> 3L
            else -> 4L
        }
        return (order shl 56) or size.coerceAtMost((1L shl 56) - 1)
    }

    override fun relocate(file: CameraFile): CameraFile? {
        if (items.isEmpty()) listFiles()
        return listed.firstOrNull { it.key == file.key }
    }
    private var listed: List<CameraFile> = emptyList()

    override fun thumbnail(file: CameraFile): ByteArray? = runCatching {
        val url = items[file.handle]?.thumbUrl ?: return null
        locked { client.get(WebClient.Address.parse(url) ?: return@locked null).use { if (it.ok) it.body.readBytes() else null } }
    }.getOrNull()

    override fun download(file: CameraFile, target: ParcelFileDescriptor, cancelled: AtomicBoolean, startAt: Long, onProgress: (Long) -> Unit) {
        val refused = CameraRefusedException(tr(R.string.err_transfer_failed, file.name))
        val to = items[file.handle]?.let { WebClient.Address.parse(it.url) } ?: throw refused
        locked {
            client.get(to, if (startAt > 0) mapOf("Range" to "bytes=$startAt-") else emptyMap()).use { answer ->
                if (!answer.ok) throw refused
                // A camera that ignores the range sends the file from the start again.
                var offset = if (answer.status == 206) startAt else 0L
                val out = FileOutputStream(target.fileDescriptor)
                out.channel.truncate(offset)
                out.channel.position(offset)
                val end = answer.length?.let { offset + it }
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    if (cancelled.get()) throw CancellationException()
                    val n = answer.body.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    offset += n
                    onProgress(offset)
                }
                out.flush()
                if (offset == 0L || (end != null && offset != end)) throw refused
            }
        }
    }

    override fun status(): CameraStatus = CameraStatus()

    private fun <T> locked(request: () -> T): T = turn.withLock {
        if (!alive) throw IOException(tr(R.string.err_connection_lost))
        try {
            request()
        } catch (e: CameraRefusedException) {
            throw e
        } catch (e: IOException) {
            // Every request is a connection of its own, so ask whether the camera is still there.
            if (!runCatching { client.get(at("/DmsDescPush.xml"), timeoutMs = 4_000).use { it.ok } }.getOrDefault(false)) alive = false
            throw e
        }
    }

    override fun close() {
        if (!alive) return
        // Also ends "Send to Smartphone" on the camera, like Sony's own app does.
        runCatching { push("X_TransferEnd", "<ErrCode>0</ErrCode>") }
        abort()
    }

    override fun abort() {
        alive = false
        sockets.abort()
    }

    companion object {
        private const val TAG = "ShutterBuddy"
        const val PORT = 64321
        private const val PAGE = 100
        private const val MAX_DEPTH = 6
        private const val PUSH_ROOT = "PushRoot"
        private const val PHOTO_ROOT = "PhotoRoot"
        private const val CONTENT_DIRECTORY = "urn:schemas-upnp-org:service:ContentDirectory:1"
        private const val PUSH_LIST = "urn:schemas-sony-com:service:XPushList:1"

        fun open(factory: SocketFactory, host: String, port: Int = PORT): WebCamera {
            val sockets = AbortableSockets(factory)
            val camera = WebCamera(WebClient(sockets), sockets, host, port)
            val report = arrayListOf("Protocol: UPnP push")
            try {
                camera.start(report)
            } catch (e: Exception) {
                if (report.size > 1) Diagnostics.record("wifi-import", report + "Failed: ${e.message}")
                camera.abort()
                throw e
            }
            Diagnostics.record("wifi-import", report)
            Log.i(TAG, "Web transfer ready: ${camera.identity.model}, ${camera.root}")
            return camera
        }

        /** Model and an id for this body from the camera's own description. */
        internal fun describe(description: String): CameraIdentity {
            val root = xml(description).documentElement
            fun value(name: String) = root.all(name).firstOrNull()?.textContent?.trim().orEmpty()
            // The model name can be a general one ("SonyImagingDevice"); then the other has it.
            val model = listOf(value("modelName"), value("friendlyName"), value("modelNumber")).firstNotNullOfOrNull(SonyModels::modelIn)
            return CameraIdentity(model.orEmpty(), null, CameraIdentity.bodyId(value("UDN").removePrefix("uuid:")))
        }

        private fun xml(text: String): Document {
            // A camera has no use for these, and they are how XML does harm.
            if ("<!DOCTYPE" in text || "<!ENTITY" in text) throw IOException(tr(R.string.err_unexpected_answer))
            return try {
                DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                    .newDocumentBuilder().parse(text.trim().byteInputStream())
            } catch (e: SAXException) {
                throw IOException(tr(R.string.err_unexpected_answer), e)
            }
        }

        private fun Element.childElements(): List<Element> =
            (0 until childNodes.length).map { childNodes.item(it) }.filter { it.nodeType == Node.ELEMENT_NODE }.map { it as Element }

        private fun Element.all(name: String): List<Element> =
            getElementsByTagNameNS("*", name).let { list -> (0 until list.length).map { list.item(it) as Element } }

        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    }
}
