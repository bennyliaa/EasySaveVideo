package com.easysavevideo.app.theme

import androidx.compose.runtime.staticCompositionLocalOf
import com.easysavevideo.core.model.AppDateFormat
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

val LocalEsvDateFormat = staticCompositionLocalOf { AppDateFormat.YMD_DASH }

fun formatEsvDateTime(
    epochMillis: Long,
    format: AppDateFormat,
    locale: Locale = Locale.getDefault(),
): String {
    if (epochMillis <= 0L) return ""
    val date = Date(epochMillis)
    return when (format) {
        AppDateFormat.YMD_DASH -> SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(date)
        AppDateFormat.YMD_SLASH -> SimpleDateFormat("yyyy/MM/dd HH:mm", Locale.ROOT).format(date)
        AppDateFormat.DMY_SLASH -> SimpleDateFormat("dd/MM/yyyy HH:mm", Locale.ROOT).format(date)
        AppDateFormat.MDY_SLASH -> SimpleDateFormat("MM/dd/yyyy HH:mm", Locale.ROOT).format(date)
        AppDateFormat.SYSTEM -> DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(date)
    }
}
