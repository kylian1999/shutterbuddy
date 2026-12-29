package io.github.kylian1999.shutterbridge.camera

import io.github.kylian1999.shutterbridge.fake.FakePtpCamera
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera.Companion.setting
import io.github.kylian1999.shutterbridge.fake.FakePtpCamera.Companion.settings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory

@RunWith(RobolectricTestRunner::class)
class PtpRemoteTest {
    private val fake = FakePtpCamera().apply { picture = "jpeg".toByteArray() }
    @After fun close() = fake.close()
    private fun open() = PtpRemote.open(SocketFactory.getDefault(), "127.0.0.1", fake.port)
    private val filler = (0 until 12).map { setting(0xD300 + it, 1) }.toTypedArray()

    @Test fun waitsForFocusAndLetsGo() {
        val asked = AtomicInteger()
        // The autofocus needs a few looks before it has something.
        fake.settings = {
            val found = if (fake.buttons.isEmpty()) 1 else if (asked.incrementAndGet() < 5) 1 else 2
            settings(setting(SonyProps.FOCUS_MODE, 2, 2, 1), setting(SonyProps.FOCUS_FOUND, found), *filler)
        }
        val remote = open()
        assertEquals(listOf(0), fake.functions)
        assertTrue(remote.takePhoto())
        assertEquals("the shutter only goes once the camera has focus", 5, asked.get())
        assertEquals(listOf(0xD2C1 to true, 0xD2C2 to true, 0xD2C2 to false, 0xD2C1 to false), fake.buttons)
        assertArrayEquals("jpeg".toByteArray(), remote.liveViewFrame())
        remote.close()
    }

    @Test fun manualFocusDoesNotWait() {
        fake.settings = { settings(setting(SonyProps.FOCUS_MODE, 1, 2, 1), setting(SonyProps.FOCUS_FOUND, 1), *filler) }
        val remote = open()
        val began = System.nanoTime()
        remote.takePhoto()
        assertTrue("${(System.nanoTime() - began) / 1e6} ms", System.nanoTime() - began < 500_000_000)
        remote.close()
    }

    @Test fun readsAndSetsSettings() {
        fake.settings = { settings(setting(SonyProps.F_NUMBER, 560, 400, 560, 800), setting(SonyProps.DRIVE, 1, 1, 0x8010, 0x7777), *filler) }
        val remote = open()
        val props = remote.refresh()
        assertEquals(listOf("f/4", "f/8"), props[SonyProps.F_NUMBER]!!.let { p -> listOf(p.text(400), p.text(800)) })
        assertTrue(props[SonyProps.DRIVE]!!.canChange)
        assertTrue(SonyProps.hasName(SonyProps.DRIVE, 0x8010)); assertFalse(SonyProps.hasName(SonyProps.DRIVE, 0x7777))
        assertTrue(remote.setProp(SonyProps.F_NUMBER, 800))
        assertEquals(SonyProps.F_NUMBER, fake.sets.single().first)
        assertArrayEquals(byteArrayOf(0x20, 0x03), fake.sets.single().second)
        assertFalse("a setting this camera does not have", remote.setProp(SonyProps.ISO, 100))
        remote.close()
    }
}
