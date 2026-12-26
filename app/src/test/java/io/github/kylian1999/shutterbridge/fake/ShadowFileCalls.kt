package io.github.kylian1999.shutterbridge.fake

import android.system.StructStat
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowLinux
import org.robolectric.util.ReflectionHelpers
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * The file calls Robolectric leaves out, so videos can be changed as on a phone. Photos can only
 * be read: Java closes a file when ExifInterface is done with one stream, Android does not. What
 * is written into photos is tested on a phone, by ImporterTest in androidTest.
 */
@Implements(className = "libcore.io.Linux", isInAndroidSdk = false)
class ShadowFileCalls : ShadowLinux() {
    @Implementation public override fun fstat(fd: FileDescriptor): StructStat =
        StructStat(0, 0, 0, 0, 0, 0, 0, FileInputStream(fd).channel.size(), 0, 0, 0, 0, 0)

    @Implementation fun dup(fd: FileDescriptor): FileDescriptor =
        RandomAccessFile("/proc/self/fd/${ReflectionHelpers.getField<Int>(fd, "fd")}", "rw").fd

    @Implementation fun pwrite(fd: FileDescriptor, bytes: ByteArray, at: Int, count: Int, offset: Long): Int =
        FileOutputStream(fd).channel.write(ByteBuffer.wrap(bytes, at, count), offset)
}
