package io.github.kylian1999.shutterbridge

import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.fake.FakePhone
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.CameraSession
import io.github.kylian1999.shutterbridge.ui.CameraState
import io.github.kylian1999.shutterbridge.ui.ImportState
import io.github.kylian1999.shutterbridge.ui.RemoteController
import io.github.kylian1999.shutterbridge.ui.RemoteState
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * The whole app but its screens, against a fake camera: the real connection code, card
 * reading, importer and remote control, with the test playing Android's Wi-Fi.
 */
@RunWith(RobolectricTestRunner::class)
class AppFlowTest : FakePhone() {
    private lateinit var vm: AppViewModel

    @Before fun open() { vm = AppViewModel(app) }
    @After fun close() = letGo(vm)

    private val ready get() = (vm.cameraState.value as? CameraState.Ready)?.takeIf { it.refreshing == null }
    private val done get() = (vm.importState.value as? ImportState.Done)?.result
    private val live get() = (vm.remote.state.value as? RemoteState.Live)?.takeIf { !it.reconnecting }
    private fun disconnect() {
        vm.disconnect()
        waitFor("the camera and its network to be let go") { !CameraSession.busy && networkRequests == 0 }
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
            waitFor("the request to Android") { networkRequests == 1 }
            vm.disconnect()
            waitFor("the end") { !CameraSession.busy && networkRequests == 0 }
            assertEquals(CameraState.NoCamera, vm.cameraState.value)
        }
        vm.connectRemote()
        waitFor("the request for the remote") { networkRequests == 1 }
        vm.remote.disconnect()
        waitFor("the end of it") { !vm.remote.active && networkRequests == 0 }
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
        waitFor("the end", seconds = 3) { !CameraSession.busy && networkRequests == 0 }
        fake.silentOn -= 0x1001
        connect()
    }

    /** Otherwise the phone stays on the camera's Wi-Fi long after you stopped. */
    @Test fun stoppingTheRemoteLeavesTheNetwork() {
        vm.connectRemote(); waitFor("live view") { live != null }
        vm.remote.disconnect()
        waitFor("the network to be let go", seconds = 5) { !RemoteController.anyActive && networkRequests == 0 }
        // The same after coming from an import.
        connect(); vm.connectRemote(); waitFor("live view again") { live != null }
        vm.remote.disconnect()
        waitFor("the network to be let go again", seconds = 5) { !RemoteController.anyActive && networkRequests == 0 }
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
        assertEquals(0, networkRequests)
        inRange = true
        fake = camera().apply { fill(6, size = 1000) }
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
        CameraStore.active!!.let { assertEquals(30, it.cardFiles); assertEquals(27, it.newFiles) }
        disconnect()
        fake.refused.clear(); fake.nameless.clear()
        connect()
        assertEquals(30, vm.newFiles().size); assertEquals(0, ready!!.unread)
    }

    /** One damaged file for good, and the rest was deleted on the camera. */
    @Test fun deletedFilesDoNotHauntTheList() {
        fake.fill(10); fake.refused += 101
        connect(); disconnect()
        fake.items.removeAll { it.handle in 104..110 }
        val shown = (1..3).map { connect(); ready!!.files.size.also { disconnect() } }
        assertEquals(listOf(9, 9, 2), shown)
        assertEquals(2, CameraStore.active!!.cardFiles)
    }

    @Test fun quicklyStoppingAndStartingTheRemoteCounts() {
        vm.connectRemote(); waitFor("live view") { live != null }
        assertTrue(RemoteController.anyActive)
        vm.remote.disconnect(); vm.remote.connect()
        waitFor("live view again") { live != null && fake.sessions.get() == 2 }
        assertTrue("another camera must not take over now", RemoteController.anyActive)
        vm.remote.disconnect(); waitFor("the end") { !RemoteController.anyActive }
    }

    @Test fun aCameraThatSwitchesOffWhileReadingSaysSo() {
        fake.fill(40); fake.shutsDownAfter = 15
        vm.connectWifi()
        waitFor("the message") { vm.cameraState.value is CameraState.Failed }
        waitFor("nothing left behind") { !CameraSession.busy && networkRequests == 0 }
        fake.shutsDownAfter = Int.MAX_VALUE
        connect()
        assertEquals(40, ready!!.files.size)
    }

    @Test fun anotherCameraGetsItsOwnPlace() {
        fake.fill(1); connect(); disconnect()
        val first = CameraStore.active!!.id
        fake.close(); fake = camera("ILCE-6400", "77777777").apply { fill(3) }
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
