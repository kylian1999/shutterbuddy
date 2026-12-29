package io.github.kylian1999.shutterbridge

import android.app.Application
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import io.github.kylian1999.shutterbridge.data.CameraStore
import io.github.kylian1999.shutterbridge.data.DiagLog
import io.github.kylian1999.shutterbridge.geo.RemoteNotification

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        instance = this
        CameraStore.init(this)
        DiagLog.init(this)
        RemoteNotification.follow(this)
    }

    companion object {
        lateinit var instance: App
            private set
        /** False in unit tests, where there is no app. */
        internal val running: Boolean get() = ::instance.isInitialized
    }
}

/** A translated text from anywhere in the app (English by default, Dutch on Dutch phones). */
fun tr(@StringRes id: Int, vararg args: Any): String =
    if (App.running) App.instance.getString(id, *args) else "text $id ${args.joinToString()}".trim()

/** A translated text that depends on a count, such as "1 file" / "3 files". */
fun trp(@PluralsRes id: Int, count: Int, vararg args: Any): String =
    App.instance.resources.getQuantityString(id, count, *(if (args.isEmpty()) arrayOf<Any>(count) else args))
