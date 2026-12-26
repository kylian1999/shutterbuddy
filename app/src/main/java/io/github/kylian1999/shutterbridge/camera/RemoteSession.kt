package io.github.kylian1999.shutterbridge.camera

import java.io.Closeable

/** A camera under remote control over Wi-Fi: live view, settings, shutter and movie button. */
interface RemoteSession : Closeable {
    val identity: CameraIdentity
    val protocol: Protocol

    /** All settings the camera has, brought up to date. */
    fun refresh(): Map<Int, CameraProp>

    fun setProp(code: Int, value: Long): Boolean

    /** Focuses and takes one photo, saved on the card. False when the camera refuses. */
    fun takePhoto(): Boolean

    /** Starts or stops recording. */
    fun movie(start: Boolean): Boolean

    /** One live view frame as JPEG, or null when the camera has none ready. */
    fun liveViewFrame(): ByteArray?

    /** Ends the connection at once, from any thread. */
    fun abort() = close()
}
