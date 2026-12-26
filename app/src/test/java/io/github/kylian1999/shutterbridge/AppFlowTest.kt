package io.github.kylian1999.shutterbridge

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import io.github.kylian1999.shutterbridge.camera.AndroidWifi
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.ImportedStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.fake.FakeMedia
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.CameraSession
import io.github.kylian1999.shutterbridge.ui.CameraState
import io.github.kylian1999.shutterbridge.ui.ImportState
import io.github.kylian1999.shutterbridge.ui.RemoteState
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Duration

/**
 * The whole app but its screens, against a fake camera: the real connection code, card
 * reading, importer and remote control, with the test playing Android's Wi-Fi.
 */
@RunWith(RobolectricTestRunner::class)
class AppFlowTest {
    private lateinit var app: Application
    private lateinit var media: FakeMedia
    private lateinit var vm: AppViewModel
    private lateinit var fake: FakePtpCamera
    private val wifi by lazy { app.getSystemService(ConnectivityManager::class.java) }
    private val answered = HashSet<ConnectivityManager.NetworkCallback>()
    private var requests = 0
    /** Whether "Android" finds the camera's network. */
    private var inRange = true
    /** Out of range: whether "Android" has given up looking, or is still at it. */
    private var gone = false

    @Before fun start() {
        app = ApplicationProvider.getApplicationContext()
        // Objects that live as long as the app: a new test is a new start.
        forget(CameraSession, "app"); forget(AndroidWifi::class.java, "wifi"); forget(AndroidWifi::class.java, "network")
        forget(ImportedStore::class.java, "shared"); forget(Settings::class.java, "shared")
        CameraStore.init(app)
        media = Robolectric.setupContentProvider(FakeMedia::class.java, "media")
        fake = FakePtpCamera(port = 15740)
        fake.picture = "jpeg".toByteArray()
        fake.settings = { FakePtpCamera.settings(*(0 until 12).map { FakePtpCamera.setting(0xD300 + it, 1) }.toTypedArray()) }
        CameraStore.add(CameraProfile("", wifiSsid = "DIRECT-aa:ZV-E10", wifiPassword = "password"))
        vm = AppViewModel(app)
    }

    @After fun stop() {
        CameraSession.cancelImport(); CameraSession.disconnect(); vm.remote.disconnect()
        waitFor("everything to end") { !CameraSession.busy && !vm.remote.active }
        CameraSession.dismissImportResult()
        fake.close()
    }

    private fun forget(where: Any, field: String) {
        val type = where as? Class<*> ?: where.javaClass
        type.getDeclaredField(field).apply { isAccessible = true; set(null, null) }
    }

    /** Android's part: grants every new network request while the camera is in range. */
    private fun android() {
        for (callback in shadowOf(wifi).networkCallbacks.toList()) {
            if (!inRange) { if (gone) callback.onUnavailable(); continue }
            if (!answered.add(callback)) continue
            requests++
            val network = ShadowNetwork.newInstance(100 + requests)
            callback.onAvailable(network)
            callback.onLinkPropertiesChanged(network, LinkProperties().apply { dhcpServerAddress = InetAddress.getByName("127.0.0.1") as Inet4Address })
        }
    }

    private fun loseNetwork() {
        fake.dropAll()
        shadowOf(wifi).networkCallbacks.filter { it in answered }.forEach { it.onLost(ShadowNetwork.newInstance(100)) }
    }

    private fun waitFor(what: String, seconds: Int = 15, done: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (true) {
            android()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)) // waiting goes faster than in real life
            if (done()) return
            if (System.nanoTime() > until) fail("waited for $what; camera ${vm.cameraState.value.toString().take(200)}, remote ${vm.remote.state.value}, import ${vm.importState.value}")
            Thread.sleep(2)
        }
    }

    private val ready get() = (vm.cameraState.value as? CameraState.Ready)?.takeIf { it.refreshing == null }
    private val done get() = (vm.importState.value as? ImportState.Done)?.result
    private val live get() = (vm.remote.state.value as? RemoteState.Live)?.takeIf { !it.reconnecting }
    private fun disconnect() {
        vm.disconnect()
        waitFor("the camera and its network to be let go") { !CameraSession.busy && shadowOf(wifi).networkCallbacks.isEmpty() }
    }
    private fun connect() { vm.connectWifi(); waitFor("the card") { ready != null } }
    private val saved get() = media.entries.values.filter { !it.pending }.associate { it.name to it.file.readBytes() }

    @Test fun importsWhatIsNewAndRemembersIt() {
        fake.fill(5)
        connect()
        assertEquals("ZV-E10", CameraStore.active!!.model); assertEquals(1, CameraStore.list.cameras.size)
        assertEquals(5, vm.newFiles().size)
        vm.importNew()
        waitFor("the import") { done != null }
        assertEquals(5, done!!.imported); assertEquals(emptyList<String>(), done!!.failed)
        assertEquals(5, saved.size)
        fake.items.filter { it.data != null }.forEach { assertArrayEquals(it.name, it.data, saved[it.name]) }
        assertEquals("the home screen knows it too", 0, CameraStore.status.value.newFiles)

        // The next day: one more photo, and the numbers of all files have shifted.
        CameraSession.dismissImportResult(); disconnect()
        fake.items.clear(); fake.fill(6, first = 500)
        connect()
        assertEquals(listOf("DSC00006.JPG"), vm.newFiles().map { it.name })
    }

    /** What went wrong in 0.4.4: cancel once, and Wi-Fi did nothing until the app was restarted. */
    @Test fun cancellingNeverGetsStuck() {
        fake.fill(2)
        inRange = false
        repeat(3) {
            vm.connectWifi()
            waitFor("the request to Android") { shadowOf(wifi).networkCallbacks.size == 1 }
            vm.disconnect()
            waitFor("the end") { !CameraSession.busy && shadowOf(wifi).networkCallbacks.isEmpty() }
            assertEquals(CameraState.NoCamera, vm.cameraState.value)
        }
        vm.connectRemote()
        waitFor("the request for the remote") { shadowOf(wifi).networkCallbacks.size == 1 }
        vm.remote.disconnect()
        waitFor("the end of it") { !vm.remote.active && shadowOf(wifi).networkCallbacks.isEmpty() }
        inRange = true
        vm.connectRemote()
        waitFor("live view") { live != null && vm.remote.frame.value != null }
        connect()
        assertEquals(2, ready!!.files.size)
        assertFalse(vm.remote.active)
    }

    @Test fun cancellingWhileTheCameraSaysNothing() {
        fake.fill(2); fake.silentOn += 0x1001
        vm.connectWifi()
        waitFor("the camera to be asked") { 0x1001 in fake.requests }
        vm.disconnect()
        waitFor("the end", seconds = 3) { !CameraSession.busy && shadowOf(wifi).networkCallbacks.isEmpty() }
        fake.silentOn -= 0x1001
        connect()
    }

    @Test fun goesFromImportToRemoteAndBackOnOneNetwork() {
        fake.fill(3)
        connect()
        vm.connectRemote()
        waitFor("live view") { live != null }
        connect()
        assertEquals("Android was asked once", 1, requests)
        assertEquals(listOf(1, 0, 1), fake.functions)
        waitFor("the remote session to be gone") { fake.connections == 1 }
    }

    @Test fun anImportSurvivesALostConnection() {
        fake.fill(4, size = 300_000); fake.breaksAfterBytes = 500_000
        connect()
        vm.importNew()
        waitFor("the import") { done != null }
        assertEquals(4, done!!.imported); assertNull(done!!.stoppedBecause)
        fake.items.filter { it.data != null }.forEach { assertArrayEquals(it.name, it.data, saved[it.name]) }
        assertEquals(2, fake.sessions.get())
        assertNotNull("still connected afterwards", ready)
    }

    @Test fun anImportSurvivesLosingTheNetwork() {
        fake.fill(6, size = 300_000); fake.slowMs = 3
        connect()
        vm.importNew()
        waitFor("some files") { ((vm.importState.value as? ImportState.Running)?.progress?.index ?: 0) >= 2 }
        loseNetwork()
        waitFor("the import") { done != null }
        assertEquals(6, done!!.imported)
        assertEquals("joined again", 2, requests)
        fake.items.filter { it.data != null }.forEach { assertArrayEquals(it.name, it.data, saved[it.name]) }
    }

    @Test fun aCameraThatIsGoneStopsTheImportAndSaysSo() {
        fake.fill(6, size = 300_000); fake.slowMs = 3
        connect()
        vm.importNew()
        waitFor("some files") { ((vm.importState.value as? ImportState.Running)?.progress?.index ?: 0) >= 2 }
        val copied = fake.items.size
        inRange = false; gone = true
        fake.close(); loseNetwork()
        waitFor("the import to give up", seconds = 40) { done != null }
        assertNotNull(done!!.stoppedBecause); assertTrue(done!!.notTried > 0); assertTrue(copied > done!!.imported)
        assertEquals("nothing half on the phone", 0, media.entries.values.count { it.pending })
        waitFor("the message") { vm.cameraState.value is CameraState.Failed }
        assertEquals(0, shadowOf(wifi).networkCallbacks.size)
        inRange = true
        fake = FakePtpCamera(port = 15740).apply { fill(6, size = 1000) }
        connect()
    }

    @Test fun stoppingAnImportKeepsTheCamera() {
        fake.fill(6, size = 300_000); fake.slowMs = 3
        connect(); vm.importNew()
        waitFor("some files") { ((vm.importState.value as? ImportState.Running)?.progress?.index ?: 0) >= 1 }
        vm.cancelImport()
        waitFor("the end") { done != null }
        assertTrue(done!!.cancelled); assertNotNull(ready)
        assertEquals(6 - done!!.imported, vm.newFiles().size)
        CameraSession.dismissImportResult(); vm.importNew()
        waitFor("the rest") { done != null }
        assertEquals(6, saved.size)
    }

    @Test fun theRemoteComesBackByItself() {
        vm.connectRemote()
        waitFor("live view") { live != null }
        fake.dropAll()
        waitFor("trying again") { (vm.remote.state.value as? RemoteState.Live)?.reconnecting == true || fake.sessions.get() > 1 }
        waitFor("live view again") { live != null && fake.sessions.get() == 2 }
        assertEquals("the network was still fine", 1, requests)
        loseNetwork()
        waitFor("live view on a new network") { live != null && fake.sessions.get() == 3 }
        assertEquals(2, requests)
        vm.remote.takePhoto()
        waitFor("the photo") { fake.buttons.size == 4 }
    }

    @Test fun halfAListIsNotTheTruth() {
        fake.fill(30)
        connect(); disconnect()
        // Next time the camera describes only some of them.
        fake.refused += listOf(105, 106); fake.nameless += 107
        connect()
        ready!!.let {
            assertEquals(30, it.files.size); assertEquals(2, it.unread); assertEquals(2, it.files.count { f -> f.cached })
            assertEquals("DSC00007.JPG", it.files.single { f -> f.unnamed }.name)
        }
        assertEquals("only what the camera can give right now", 27, vm.newFiles().size)
        disconnect()
        fake.refused.clear(); fake.nameless.clear()
        connect()
        assertEquals(30, vm.newFiles().size); assertEquals(0, ready!!.unread)
    }

    @Test fun aCameraThatSwitchesOffWhileReadingSaysSo() {
        fake.fill(40); fake.shutsDownAfter = 15
        vm.connectWifi()
        waitFor("the message") { vm.cameraState.value is CameraState.Failed }
        waitFor("nothing left behind") { !CameraSession.busy && shadowOf(wifi).networkCallbacks.isEmpty() }
        fake.shutsDownAfter = Int.MAX_VALUE
        connect()
        assertEquals(40, ready!!.files.size)
    }

    @Test fun anotherCameraGetsItsOwnPlace() {
        fake.fill(1); connect(); disconnect()
        val first = CameraStore.active!!.id
        fake.close(); fake = FakePtpCamera("ILCE-6400", "77777777", 15740).apply { fill(3) }
        vm.startAddCamera()
        assertTrue(vm.finishAddCamera("Tweede", "DIRECT-bb:ILCE-6400", "password"))
        connect()
        assertEquals(2, CameraStore.list.cameras.size)
        CameraStore.active!!.let { assertEquals("Tweede", it.label); assertEquals("ILCE-6400", it.model); assertEquals(3, it.cardFiles) }
        vm.selectCamera(first)
        waitFor("the other to be let go") { !CameraSession.busy }
        assertEquals("ZV-E10", CameraStore.status.value.model); assertEquals(1, CameraStore.status.value.cardFiles)
        vm.startAddCamera(); vm.cancelAddCamera()
        assertEquals("nothing left of a camera that was not added", 2, CameraStore.list.cameras.size)
    }
}
