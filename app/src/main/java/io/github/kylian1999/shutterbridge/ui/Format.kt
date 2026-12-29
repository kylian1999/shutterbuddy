package io.github.kylian1999.shutterbridge.ui

import io.github.kylian1999.shutterbridge.camera.CameraClock
import io.github.kylian1999.shutterbridge.tr
import io.github.kylian1999.shutterbridge.R
import android.text.format.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs


/** In thousands, as on the card itself and in Android's own screens: a 64 GB card is 64 GB. */
fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000 -> String.format(Locale.getDefault(), "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000 -> String.format(Locale.getDefault(), "%.0f MB", bytes / 1e6)
    else -> String.format(Locale.getDefault(), "%.0f kB", bytes / 1e3)
}

fun formatDuration(seconds: Long): String = when {
    seconds < 60 -> tr(R.string.dur_seconds, seconds.toInt())
    seconds < 3600 -> tr(R.string.dur_minutes, (seconds / 60).toInt())
    else -> tr(R.string.dur_hours_minutes, (seconds / 3600).toInt(), ((seconds % 3600) / 60).toInt())
}

fun formatOffset(minutes: Int): String {
    if (minutes == 0) return tr(R.string.dur_minutes, 0)
    val sign = if (minutes > 0) "+" else "−"
    val h = abs(minutes) / 60
    val m = abs(minutes) % 60
    return sign + when {
        h == 0 -> tr(R.string.dur_minutes, m)
        m == 0 -> tr(R.string.dur_hours, h)
        else -> tr(R.string.dur_hours_minutes, h, m)
    }
}

fun formatTime(ms: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(ms))

/** Groups by calendar day. */
fun dayKey(ms: Long): Long {
    val c = Calendar.getInstance().apply { timeInMillis = ms }
    return c.get(Calendar.YEAR) * 1000L + c.get(Calendar.DAY_OF_YEAR)
}

/** The day on the camera's own clock (see [CameraClock]), the same in every time zone. */
fun cameraDay(cameraTime: Long): Long = Math.floorDiv(cameraTime, DAY_MS)

/** "Today", "Yesterday" or the date, for a day from [cameraDay]. */
fun cameraDayLabel(day: Long): String {
    if (day <= 0) return tr(R.string.day_unknown)
    return when (cameraDay(CameraClock.fromPhoneMillis(System.currentTimeMillis())) - day) {
        0L -> tr(R.string.today)
        1L -> tr(R.string.yesterday)
        else -> longDate().apply { timeZone = TimeZone.getTimeZone("UTC") }.format(Date(day * DAY_MS)).replaceFirstChar { it.uppercase() }
    }
}

private const val DAY_MS = 24 * 3600_000L

private fun longDate() = SimpleDateFormat(DateFormat.getBestDateTimePattern(Locale.getDefault(), "EEEEdMMMMyyyy"), Locale.getDefault())

fun dayLabel(ms: Long): String {
    val today = dayKey(System.currentTimeMillis())
    val yesterday = dayKey(System.currentTimeMillis() - 24 * 3600 * 1000)
    return when (dayKey(ms)) {
        today -> tr(R.string.today)
        yesterday -> tr(R.string.yesterday)
        else -> longDate().format(Date(ms)).replaceFirstChar { it.uppercase() }
    }
}
