package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.fake.FakePtpCamera
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.Closeable
import java.io.IOException
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import javax.net.SocketFactory

/** Android's side of joining a network, played by the test. */
private class FakeJoiner : WifiJoiner {
    class Request(val ssid: String, val bssid: String?, val events: WifiJoiner.Events) : Closeable {
        @Volatile var closed = false
        override fun close() { closed = true }
    }
    val requests = CopyOnWriteArrayList<Request>()
    /** What Android does with a request; nothing when the user has yet to answer. */
    @Volatile var answer: (Request) -> Unit = { }
    override fun join(ssid: String, password: String, bssid: String?, timeoutMs: Int, events: WifiJoiner.Events): Closeable =
        Request(ssid, bssid, events).also { requests += it; answer(it) }
    /** Requests Android still holds for the app. A second one would fight with the first. */
    val open get() = requests.filter { !it.closed }
}

private class FakeNetwork(override val cameraAddress: String = "127.0.0.1") : JoinedNetwork {
    override val sockets: SocketFactory = SocketFactory.getDefault()
}

private class MemoryAccessPoints : AccessPoints {
    val known = HashMap<String, String>()
    override fun get(ssid: String) = known[ssid]
    override fun remember(ssid: String, bssid: String) { known[ssid] = bssid }
    override fun forget(ssid: String) { known.remove(ssid) }
}

@RunWith(RobolectricTestRunner::class)
class CameraNetworkTest {
    private val joiner = FakeJoiner()
    private val points = MemoryAccessPoints()
    private val network = CameraNetwork(joiner, points)
    private val joins: (FakeJoiner.Request) -> Unit = { it.events.joined(FakeNetwork()) }

    private fun run(test: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) = runBlocking { withTimeout(20_000, test) }

    /** The fault in 0.4.4: after cancelling once, nothing could connect until the app was restarted. */
    @Test fun cancellingWhileAndroidAsksLeavesNothingBehind() = run {
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { network.join("cam", "password") {} }
        assertEquals(1, joiner.open.size)
        waiting.cancelAndJoin()
        assertEquals("the request is withdrawn", 0, joiner.open.size)
        joiner.answer = joins
        val lease = network.join("cam", "password") {}
        assertTrue(network.isUp(lease))
    }

    @Test fun joiningJustAsItIsCancelledIsUndone() = run {
        val waiting = launch(Dispatchers.Default) { network.join("cam", "password") {} }
        while (joiner.requests.isEmpty()) delay(1)
        waiting.cancel()
        joiner.requests.single().events.joined(FakeNetwork())
        waiting.join()
        assertEquals(0, joiner.open.size)
    }

    @Test fun theOtherScreenTakesOverWithoutLeaving() = run {
        joiner.answer = joins
        var importHeardLoss = 0; var remoteHeardLoss = 0
        val import = network.join("cam", "password") { importHeardLoss++ }
        val remote = network.join("cam", "password") { remoteHeardLoss++ }
        assertEquals("one request to Android for both", 1, joiner.requests.size)
        assertSame(import.network, remote.network)
        network.leave(import) // the import cleans up after itself; the remote stays connected
        assertTrue(network.isUp(remote)); assertFalse(network.isUp(import))
        joiner.requests.single().events.lost()
        assertEquals(0, importHeardLoss); assertEquals(1, remoteHeardLoss)
        assertFalse(network.isUp(remote))
        assertEquals(0, joiner.open.size)
    }

    @Test fun anotherCameraReplacesTheFirst() = run {
        joiner.answer = joins
        val one = network.join("one", "password") {}
        val two = network.join("two", "password") {}
        assertNotSame(one.network, two.network)
        assertEquals(listOf("two"), joiner.open.map { it.ssid })
    }

    @Test fun knownAccessPointFirstThenTheName() = run {
        points.known["cam"] = "aa:bb:cc:dd:ee:ff"
        joiner.answer = { r -> if (r.bssid != null) r.events.unavailable() else { r.events.accessPoint("11:22:33:44:55:66"); r.events.joined(FakeNetwork()) } }
        network.join("cam", "password") {}
        assertEquals(listOf("aa:bb:cc:dd:ee:ff", null), joiner.requests.map { it.bssid })
        assertEquals("11:22:33:44:55:66", points.known["cam"])
        assertEquals(1, joiner.open.size)
    }

    @Test fun connectingAgainOnlyLooksForTheSameCamera() = run {
        points.known["cam"] = "aa:bb:cc:dd:ee:ff"
        joiner.answer = { it.events.unavailable() }
        try { network.join("cam", "password", again = true) {}; fail() } catch (e: IOException) { }
        assertEquals("no question on the screen", listOf<String?>("aa:bb:cc:dd:ee:ff"), joiner.requests.map { it.bssid })
        assertEquals("and it is not forgotten", "aa:bb:cc:dd:ee:ff", points.known["cam"])
    }

    @Test fun notFoundIsAnErrorAndCanBeTriedAgain() = run {
        joiner.answer = { it.events.unavailable() }
        try { network.join("cam", "password") {}; fail() } catch (e: IOException) { }
        assertEquals(0, joiner.open.size)
        joiner.answer = joins
        assertTrue(network.isUp(network.join("cam", "password") {}))
    }

    @Test fun lostBeforeItWasReadyDoesNotHang() = run {
        joiner.answer = { it.events.lost() }
        try { network.join("cam", "password") {}; fail() } catch (e: IOException) { }
        assertEquals(0, joiner.open.size)
    }
}

@RunWith(RobolectricTestRunner::class)
class CameraConnectorTest {
    private val joiner = FakeJoiner().apply { answer = { it.events.joined(FakeNetwork()) } }
    private val network = CameraNetwork(joiner, MemoryAccessPoints())
    private fun connector(blocked: (Throwable) -> IOException? = { null }) = CameraConnector(blocked, attempts = 3, pauseMs = 20)
    private class Session : Closeable { val closed = CompletableDeferred<Unit>(); override fun close() { closed.complete(Unit) } }

    /** A camera that accepts the connection and then says nothing, as one that is waking up does. */
    @Test fun cancellingStopsWaitingForASilentCamera() = runBlocking {
        ServerSocket(0).use { silent ->
            val started = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.Default) {
                connector().connect(network, "cam", "password", {}) { sockets, host ->
                    started.complete(Unit)
                    PtpCamera.open(sockets, host, silent.localPort)
                }
            }
            started.await(); delay(100)
            val began = System.nanoTime()
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue("cancelled at once", System.nanoTime() - began < 1_000_000_000)
            assertEquals("the network is given up", 0, joiner.open.size)
        }
        // And straight on to a camera that does answer.
        FakePtpCamera().use { fake ->
            fake.fill(1)
            val (lease, camera) = connector().connect(network, "cam", "password", {}) { sockets, host -> PtpCamera.open(sockets, host, fake.port) }
            assertTrue(network.isUp(lease)); assertTrue(camera.alive)
            camera.close(); network.leave(lease)
        }
    }

    @Test fun aSessionNobodyWaitsForIsClosed() = runBlocking {
        val session = Session()
        val opening = CompletableDeferred<Unit>()
        val job = async(Dispatchers.Default) {
            connector().open(FakeNetwork()) { _, _ -> opening.complete(Unit); Thread.sleep(200); session }
        }
        opening.await()
        job.cancelAndJoin()
        withTimeout(3_000) { session.closed.await() }
    }

    @Test fun triesAgainWhileTheCameraWakesUp() = runBlocking {
        var tries = 0
        connector().open(FakeNetwork()) { _, _ -> if (++tries < 3) throw IOException("not yet") else Session() }
        assertEquals(3, tries)
    }

    @Test fun someAnswersAreFinal() = runBlocking {
        var tries = 0
        try { connector().open<Session>(FakeNetwork()) { _, _ -> tries++; throw WrongModeException("other mode") }; fail() }
        catch (e: WrongModeException) { assertEquals(1, tries) }
        tries = 0
        val vpn = IOException("your VPN blocks it")
        try {
            connector { e -> vpn.takeIf { AndroidWifi.isPermissionDenied(e) } }
                .open<Session>(FakeNetwork()) { _, _ -> tries++; throw SocketException("bind failed: EPERM (Operation not permitted)") }
            fail()
        } catch (e: IOException) { assertSame(vpn, e); assertEquals(1, tries) }
    }

    @Test fun joinsAgainWhenTheNetworkWasOnItsWayOut() = runBlocking {
        var opened = 0
        val (lease, _) = connector().connect(network, "cam", "password", {}) { _, _ ->
            if (joiner.requests.size == 1) { opened++; joiner.requests[0].events.lost(); throw IOException("gone") }
            Session()
        }
        assertTrue(network.isUp(lease))
        assertEquals(2, joiner.requests.size)
    }

    @Test fun findsOutWhichProtocolACameraSpeaks() {
        fun refused() = java.net.ConnectException("refused")
        assertEquals("ptp", SonyWifi.firstThatAnswers(null, { "ptp" }, { "web" }))
        assertEquals("web", SonyWifi.firstThatAnswers(null, { throw refused() }, { "web" }))
        assertEquals("web", SonyWifi.firstThatAnswers(Protocol.WEB, { fail(); "" }, { "web" }))
        assertEquals("ptp", SonyWifi.firstThatAnswers(Protocol.WEB, { "ptp" }, { throw refused() }))
        // A camera that answered and then failed is not asked in another language.
        try { SonyWifi.firstThatAnswers(null, { throw IOException("handshake") }, { fail(); "" }) } catch (e: IOException) { assertEquals("handshake", e.message) }
        // "Not in that mode" says more than "nobody there".
        try { SonyWifi.firstThatAnswers<String>(null, { throw refused() }, { throw WrongModeException("mode") }); fail() }
        catch (e: IOException) { assertEquals("mode", e.message) }
    }
}
