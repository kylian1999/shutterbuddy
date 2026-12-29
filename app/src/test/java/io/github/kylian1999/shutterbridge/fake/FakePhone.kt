package io.github.kylian1999.shutterbridge.fake

import android.app.Application
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.os.Looper
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ApplicationProvider
import io.github.kylian1999.shutterbridge.camera.AndroidWifi
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.ImportedStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.CameraSession
import io.github.kylian1999.shutterbridge.ui.RemoteController
import org.junit.After
import org.junit.Assert.fail
import org.junit.Before
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetwork
import java.net.Inet4Address
import java.net.InetAddress
import java.time.Duration

/** A phone with one camera set up, for tests of the whole app. The test plays Android's Wi-Fi. */
abstract class FakePhone {
    protected lateinit var app: Application
    protected lateinit var media: FakeMedia
    protected lateinit var fake: FakePtpCamera
    protected val wifi by lazy { app.getSystemService(ConnectivityManager::class.java) }
    protected val answered = HashSet<ConnectivityManager.NetworkCallback>()
    protected var requests = 0
    /** Whether "Android" finds the camera's network. */
    protected var inRange = true
    /** Out of range: whether "Android" has given up looking, or is still at it. */
    protected var gone = false

    @Before fun start() {
        app = ApplicationProvider.getApplicationContext()
        // Objects that live as long as the app: a new test is a new start.
        forget(CameraSession, "app"); forget(AndroidWifi::class.java, "wifi"); forget(AndroidWifi::class.java, "network")
        forget(ImportedStore::class.java, "shared"); forget(Settings::class.java, "shared")
        forget(ViewModelProvider.AndroidViewModelFactory::class.java, "_instance")
        CameraStore.init(app)
        media = Robolectric.setupContentProvider(FakeMedia::class.java, "media")
        fake = camera()
        fake.picture = "jpeg".toByteArray()
        fake.settings = { FakePtpCamera.settings(*(0 until 12).map { FakePtpCamera.setting(0xD300 + it, 1) }.toTypedArray()) }
        CameraStore.add(CameraProfile("", wifiSsid = "DIRECT-aa:ZV-E10", wifiPassword = "password"))
    }

    @After fun stop() {
        fake.close()
    }

    /** Tests run in several processes at once; each has its camera at an address of its own. */
    private val host = "127.0.0.${1 + (System.getProperty("org.gradle.test.worker")?.toIntOrNull() ?: 0) % 250}"
    protected fun camera(model: String = "ZV-E10", serial: String = "00000000000000003282933003712340") = FakePtpCamera(model, serial, 15740, host)

    protected fun forget(where: Any, field: String) {
        val type = where as? Class<*> ?: where.javaClass
        type.getDeclaredField(field).apply { isAccessible = true; set(null, null) }
    }

    /** Android's part: grants every new network request while the camera is in range. */
    protected fun android() {
        for (callback in shadowOf(wifi).networkCallbacks.toList()) {
            if (!inRange) { if (gone) callback.onUnavailable(); continue }
            if (!answered.add(callback)) continue
            requests++
            val network = ShadowNetwork.newInstance(100 + requests)
            callback.onAvailable(network)
            callback.onLinkPropertiesChanged(network, LinkProperties().apply { dhcpServerAddress = InetAddress.getByName(host) as Inet4Address })
        }
    }

    protected fun loseNetwork() {
        fake.dropAll()
        shadowOf(wifi).networkCallbacks.filter { it in answered }.forEach { it.onLost(ShadowNetwork.newInstance(100)) }
    }

    protected fun waitFor(what: String, seconds: Int = 15, done: () -> Boolean) {
        val until = System.nanoTime() + seconds * 1_000_000_000L
        while (true) {
            android()
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(20)) // waiting goes faster than in real life
            if (done()) return
            if (System.nanoTime() > until) fail("waited for $what; camera ${CameraSession.state.value.toString().take(200)}, import ${CameraSession.importState.value}")
            Thread.sleep(2)
        }
    }

    /** Android's list of network requests this app has open. */
    protected val networkRequests: Int get() = shadowOf(wifi).networkCallbacks.size

    protected fun letGo(vm: AppViewModel) {
        CameraSession.cancelImport(); CameraSession.disconnect(); vm.remote.disconnect()
        // Also its goodbye: when the test ends first, that never comes, and the next test sees it as active.
        waitFor("everything to end") { !CameraSession.busy && !vm.remote.active && !RemoteController.anyActive }
        CameraSession.dismissImportResult()
    }
}
