package com.easysavevideo.app.ui.shell

import android.os.Build
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.easysavevideo.core.model.AppLanguage

/** The app language chosen in settings; unlike LocalContext it survives into Dialog and Popup windows. */
val LocalEsvAppLanguage = staticCompositionLocalOf { AppLanguage.SYSTEM }

/** API33+ uses platform per-app locales; API31/32 use the existing settings owner. */
@Composable
fun EsvLocaleHost(language: AppLanguage, content: @Composable () -> Unit) {
    val base = LocalContext.current
    val configuration = LocalConfiguration.current
    if (Build.VERSION.SDK_INT >= 33 || language == AppLanguage.SYSTEM) {
        CompositionLocalProvider(LocalEsvAppLanguage provides language, content = content)
    } else {
        val localized = remember(base, configuration, language) {
            esvLocalizedContext(base, configuration, language)
        }
        CompositionLocalProvider(LocalEsvAppLanguage provides language, LocalContext provides localized,
            LocalConfiguration provides localized.resources.configuration, content = content)
    }
}

/**
 * A Dialog or Popup window re-provides LocalContext/LocalConfiguration from the Activity, which on
 * API31/32 drops the in-app language. Re-apply the captured language inside the new window.
 */
@Composable
fun EsvWindowLocale(content: @Composable () -> Unit) = EsvLocaleHost(LocalEsvAppLanguage.current, content)

/** Every app dialog goes through here so its copy follows the in-app language on API31/32 as well. */
@Composable
fun EsvDialog(onDismissRequest: () -> Unit, properties: DialogProperties = DialogProperties(), content: @Composable () -> Unit) {
    val language = LocalEsvAppLanguage.current
    Dialog(onDismissRequest = onDismissRequest, properties = properties) { EsvLocaleHost(language, content) }
}
