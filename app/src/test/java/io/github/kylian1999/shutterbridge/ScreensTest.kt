package io.github.kylian1999.shutterbridge

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import io.github.kylian1999.shutterbridge.data.CameraProfile
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.Settings
import io.github.kylian1999.shutterbridge.fake.FakePhone
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera.Companion.setting
import io.github.kylian1999.shutterbridge.ui.AppViewModel
import io.github.kylian1999.shutterbridge.ui.CameraSession
import io.github.kylian1999.shutterbridge.ui.CameraState
import io.github.kylian1999.shutterbridge.ui.ImportState
import io.github.kylian1999.shutterbridge.ui.RemoteState
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Walks through the screens with a fake camera, in both languages. Nothing may crash and the
 * texts that matter must be there. The pictures end up in app/build/screens to look at.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ScreensTest : FakePhone() {
    @get:Rule val compose = createEmptyComposeRule()
    private lateinit var vm: AppViewModel
    @After fun close() { if (::vm.isInitialized) letGo(vm) }

    private fun jpeg(w: Int, h: Int, color: Int): ByteArray = ByteArrayOutputStream().also { out ->
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }.compress(Bitmap.CompressFormat.JPEG, 80, out)
    }.toByteArray()

    private fun walk(language: String) {
        Settings(app).update { it.copy(updateCheck = false) } // no real requests from a test
        val hues = floatArrayOf(20f, 90f, 160f, 210f, 280f)
        fake.thumb = { jpeg(160, 120, Color.HSVToColor(floatArrayOf(hues[it.handle % 5], .5f, .8f))) }
        fake.picture = jpeg(640, 360, Color.rgb(40, 90, 120))
        fake.fill(9); fake.nameless += 104; fake.refused += 105
        fake.folder(3, 1, "101MSDCF"); fake.file(300, 3, "DSC00010.ARW", 24_000, "20261213T100000")
        fake.settings = {
            FakePtpCamera.settings(
                setting(0x5007, 560, 400, 560, 800), setting(0xD20D, 1, 1, 2), setting(0x500E, 2, 1, 2, 3, 4),
                *(0 until 12).map { setting(0xD300 + it, 1) }.toTypedArray(),
            )
        }
        val first = CameraStore.active!!.id
        CameraStore.update(first) { it.copy(name = "Vlogcamera") }
        CameraStore.add(CameraProfile("", name = "Reserve", model = "ILCE-6400", battery = 40, lastSeen = System.currentTimeMillis() - 90_000_000))
        CameraStore.choose(first)

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { vm = ViewModelProvider(it)[AppViewModel::class.java] }
            fun picture(name: String) {
                compose.waitForIdle()
                scenario.onActivity { activity ->
                    val view = activity.window.decorView
                    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                    view.draw(Canvas(bitmap))
                    File("build/screens").apply { mkdirs() }.resolve("$language-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 90, it) }
                }
            }
            fun until(what: String, done: () -> Boolean) { waitFor(what, done = done); compose.waitForIdle() }
            fun tap(text: Int) = compose.onAllNodesWithText(app.getString(text)).onFirst().performClick()
            fun see(text: String) = compose.onAllNodesWithText(text, substring = true).onFirst().assertExists("not on the screen: $text")

            see("Vlogcamera"); picture("1-home-off")
            tap(R.string.tab_import); picture("2-import-off")
            inRange = false
            vm.connectWifi(); until("the question") { networkRequests == 1 }
            see(app.getString(R.string.action_cancel)); picture("3-connecting")
            tap(R.string.action_cancel)
            until("cancelled") { networkRequests == 0 && !CameraSession.busy }
            inRange = true
            vm.connectWifi()
            until("the card") { (vm.cameraState.value as? CameraState.Ready)?.refreshing == null && vm.cameraState.value is CameraState.Ready }
            repeat(20) { Thread.sleep(20); compose.waitForIdle() } // the thumbnails
            compose.onAllNodes(hasContentDescription("DSC", substring = true)).onFirst().assertExists(); picture("4-card")
            tap(R.string.tab_home); picture("5-home-on")
            vm.importNew()
            until("the import") { vm.importState.value is ImportState.Done }
            picture("6-imported"); vm.dismissImportResult()
            tap(R.string.tab_remote)
            vm.connectRemote()
            until("live view") { vm.remote.state.value is RemoteState.Live && vm.remote.frame.value != null }
            picture("7-remote")
            vm.remote.disconnect(); until("the end") { !vm.remote.active }
            tap(R.string.tab_home)
            compose.onNode(hasContentDescription(app.getString(R.string.settings_title))).performClick()
            picture("8-settings")
            tap(R.string.settings_cameras); picture("9-cameras")
            compose.onAllNodes(hasText(app.getString(R.string.cameras_add))).onFirst().performScrollTo().performClick(); picture("10-add")
            assertNotNull(vm.draft.value)
            tap(R.string.tab_import); compose.waitForIdle()
            assertNull("a camera that is not being added any more must not catch the changes", vm.draft.value)
        }
    }

    @Test @Config(qualifiers = "nl-rNL-w411dp-h900dp-xhdpi") fun dutch() = walk("nl")
    @Test @Config(qualifiers = "en-rUS-w411dp-h900dp-xhdpi") fun english() = walk("en")
}
