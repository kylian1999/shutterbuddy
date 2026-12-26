package io.github.kylian1999.shutterbridge.geo

import android.Manifest
import android.os.Looper
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.fake.FakePhone
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.RemoteController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import java.time.Duration

/** Which camera is active when several of yours turn on and off, and when the app runs for them. */
@RunWith(RobolectricTestRunner::class)
class PresenceTest : FakePhone() {
    private lateinit var one: String
    private lateinit var two: String
    private val a = "11:22:33:44:55:66"
    private val b = "AA:BB:CC:DD:EE:FF"

    @Before fun pair() {
        one = CameraStore.active!!.id
        CameraStore.update(one) { it.copy(bleAddress = a, bleName = "ZV-E10") }
        two = CameraStore.add(CameraProfile("", bleAddress = b, bleName = "ILCE-6400"))
        CameraStore.activate(one)
        CameraStore::class.java.getDeclaredField("chosenAt").apply { isAccessible = true; set(CameraStore, 0L) }
        shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_SCAN)
    }
    @After fun forget() { CameraPresence.forgetAll(); idle(1) }

    private fun idle(seconds: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(seconds))
    private fun seen(address: String?, on: Boolean = true) = CameraPresence.onPresence(app, address, on)
    private val active get() = CameraStore.active!!.id

    @Test fun theCameraThatTurnsOnBecomesActive() {
        seen(b.lowercase())
        assertEquals(two, active); assertTrue(CameraPresence.isOn(b)); assertFalse(CameraPresence.isOn(a))
        assertNotNull("the app starts for it", shadowOf(app).nextStartedService)
    }

    @Test fun notRightAfterYouPickedOne() {
        CameraStore.choose(two); CameraStore.choose(one)
        seen(b)
        assertEquals(one, active)
        assertTrue("but it is known to be on", CameraPresence.isOn(b))
    }

    @Test fun notWhileTheOtherIsInUse() {
        val vm = AppViewModel(app)
        vm.connectRemote(); waitFor("live view") { RemoteController.anyActive && fake.sessions.get() == 1 }
        CameraStore::class.java.getDeclaredField("chosenAt").apply { isAccessible = true; set(CameraStore, 0L) }
        val using = active
        seen(b)
        assertEquals(using, active)
        letGo(vm)
        waitFor("the end") { !RemoteController.anyActive }
    }

    @Test fun offOnlyCountsAfterAWhile() {
        seen(a); seen(a, on = false); idle(20)
        assertTrue(CameraPresence.isOn(a))
        seen(a); idle(60) // it was only quiet for a moment
        assertTrue(CameraPresence.isOn(a))
        seen(a, on = false); seen(a, on = false); idle(60)
        assertFalse(CameraPresence.isOn(a))
    }

    /** Android closes an app that starts such a service and then lets it end without a notification. */
    @Test fun theServiceShowsItselfBeforeItEnds() {
        val service = Robolectric.buildService(LocationService::class.java).create().startCommand(0, 1)
        assertEquals(1, shadowOf(service.get()).lastForegroundNotificationId)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        assertFalse(LocationService.active.value)
    }

    @Test fun turningTheRouteOnAndOffQuicklyLeavesNothing() {
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
        val settings = Settings(app)
        settings.update { it.copy(tracking = true) }; LocationService.refresh(app)
        assertNotNull(shadowOf(app).nextStartedService)
        settings.update { it.copy(tracking = false) }; LocationService.refresh(app)
        assertNull("not stopped before it is there", shadowOf(app).nextStoppedService)
        val service = Robolectric.buildService(LocationService::class.java).create().startCommand(0, 1)
        assertTrue(shadowOf(service.get()).isStoppedBySelf)
        LocationService.refresh(app)
        assertNotNull(shadowOf(app).nextStoppedService)
    }
}
