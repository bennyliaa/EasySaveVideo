package com.easysavevideo.app.ui.shell

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.browser.BrowserCacheClearResult
import com.easysavevideo.app.diagnostics.AppMaintenanceClearResult
import com.easysavevideo.app.diagnostics.clearAppLogsAndCacheFiles
import com.easysavevideo.app.storage.AndroidErrorSink
import com.easysavevideo.app.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Settings section providing log-redaction notice and one-tap confirmation to clear app logs and cache.
 */
@Composable
internal fun AppLogAndCacheSettingsSection(
    context: Context,
    errorSink: AndroidErrorSink,
    enabled: Boolean,
    clearBrowserCache: () -> BrowserCacheClearResult,
) {
    val v = LocalEsvVisuals.current
    val scope = rememberCoroutineScope()
    var confirmOpen by remember { mutableStateOf(false) }
    var clearing by remember { mutableStateOf(false) }
    var lastResult by remember { mutableStateOf<AppMaintenanceClearResult?>(null) }

    HorizontalDivider(color = v.colors.border.copy(alpha = 0.18f))
    EsvText(stringResource(R.string.settings_app_maintenance_title), style = v.sectionTextStyle)
    EsvText(
        stringResource(R.string.settings_app_maintenance_summary),
        style = v.captionTextStyle,
        color = v.colors.muted,
    )
    lastResult?.let { result ->
        val message = if (result.deletedFiles > 0) {
            val formattedSize = Formatter.formatShortFileSize(context, result.freedBytes)
            stringResource(R.string.settings_app_maintenance_done, result.deletedFiles, formattedSize)
        } else {
            stringResource(R.string.settings_app_maintenance_done_cache_only)
        }
        EsvText(message, style = v.captionTextStyle, color = v.colors.accent)
    }
    EsvDestructiveButton(
        text = stringResource(R.string.settings_app_maintenance_button),
        onClick = { confirmOpen = true },
        enabled = enabled && !clearing,
        modifier = Modifier.fillMaxWidth(),
    )

    if (confirmOpen) {
        EsvDialog(onDismissRequest = { if (!clearing) confirmOpen = false }) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface, RoundedCornerShape(v.corner))
                    .padding(v.spacingMedium),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                EsvText(stringResource(R.string.settings_app_maintenance_confirm_title), style = v.titleTextStyle)
                EsvText(stringResource(R.string.settings_app_maintenance_confirm_body), style = v.captionTextStyle)
                EsvButton(
                    text = stringResource(R.string.settings_app_maintenance_cancel),
                    onClick = { confirmOpen = false },
                    enabled = !clearing,
                    modifier = Modifier.fillMaxWidth(),
                )
                EsvDestructiveButton(
                    text = stringResource(R.string.settings_app_maintenance_confirm_action),
                    onClick = {
                        if (clearing) return@EsvDestructiveButton
                        clearing = true
                        confirmOpen = false
                        val browserResult = clearBrowserCache()
                        scope.launch {
                            val result = withContext(Dispatchers.IO) {
                                clearAppLogsAndCacheFiles(
                                    context = context,
                                    errorSink = errorSink,
                                    browserCacheResult = browserResult,
                                )
                            }
                            lastResult = result
                            clearing = false
                        }
                    },
                    enabled = enabled && !clearing,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
