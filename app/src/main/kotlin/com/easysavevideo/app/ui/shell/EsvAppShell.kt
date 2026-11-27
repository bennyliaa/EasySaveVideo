package com.easysavevideo.app.ui.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.material3.windowsizeclass.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.NavBackStackEntry
import androidx.navigation.compose.*
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.ui.EsvBrandMark
import com.easysavevideo.app.ui.EsvGlyphs
import androidx.compose.ui.Alignment

@Composable
fun EsvAppShell(controller: NavHostController, initial: EsvDestination,
    windowSize: WindowSizeClass, chromeVisible: Boolean, navigationEnabled: Boolean,
    onNavigate: (EsvDestination) -> Unit, content: @Composable (EsvDestination, NavBackStackEntry) -> Unit) {
    val entry by controller.currentBackStackEntryAsState()
    val destination = EsvDestination.fromRoute(entry?.destination?.route)
    val labels = mapOf(EsvDestination.DISCOVER to R.string.ui_discover,
        EsvDestination.TASKS to R.string.ui_tasks, EsvDestination.RECORD to R.string.ui_record,
        EsvDestination.LIBRARY to R.string.ui_library, EsvDestination.SAFEBOX to R.string.ui_safebox_nav)
    val icons = mapOf(EsvDestination.DISCOVER to EsvGlyphs.discover,
        EsvDestination.TASKS to EsvGlyphs.tasks, EsvDestination.RECORD to EsvGlyphs.record,
        EsvDestination.LIBRARY to EsvGlyphs.library, EsvDestination.SAFEBOX to EsvGlyphs.lock)
    val visuals = LocalEsvVisuals.current
    val headerScroll = rememberScrollState()
    val railScroll = rememberScrollState()
    val bottomScroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val density = LocalDensity.current
        val direction = LocalLayoutDirection.current
        val navigationInsets = NavigationBarDefaults.windowInsets
        val horizontalInsetsDp = with(density) {
            (navigationInsets.getLeft(this, direction) + navigationInsets.getRight(this, direction)).toDp().value
        }
        val layout = shellNavigationLayout(maxWidth.value, maxHeight.value, density.fontScale,
            wideWindow = windowSize.widthSizeClass != WindowWidthSizeClass.Compact,
            lowWindow = windowSize.heightSizeClass == WindowHeightSizeClass.Compact,
            horizontalInsetsDp = horizontalInsetsDp)
        Scaffold(
            contentWindowInsets = if (chromeVisible) ScaffoldDefaults.contentWindowInsets else WindowInsets(0, 0, 0, 0),
            topBar = {
            // PPT 6/34: brand on the start side, Settings as the top auxiliary entry, in one compact row.
            // Discover hosts the entry in its own header row and rail layouts in the rail, so neither
            // spends a separate row on a lone gear (UI V1.1).
            if (chromeVisible && !layout.rail && destination !in PAGE_HOSTED_SETTINGS) Row(Modifier.fillMaxWidth().statusBarsPadding()
                .heightIn(max = layout.headerMaxHeightDp.dp).verticalScroll(headerScroll)
                .padding(horizontal = visuals.spacingSmall),
                horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { onNavigate(EsvDestination.DISCOVER) }, enabled = navigationEnabled,
                    modifier = Modifier.weight(1f, fill = false).heightIn(min = 48.dp)) {
                    EsvBrandMark(visuals.iconSize)
                    Spacer(Modifier.width(visuals.spacingSmall))
                    Text(stringResource(R.string.ui_app_name), style = visuals.sectionTextStyle.copy(color = visuals.colors.text))
                }
                val settingsLabel = stringResource(R.string.ui_settings)
                IconButton(onClick = { onNavigate(EsvDestination.SETTINGS) }, enabled = navigationEnabled,
                    modifier = Modifier.heightIn(min = 48.dp)) {
                    Icon(Icons.Default.Settings, contentDescription = settingsLabel, tint = visuals.colors.text)
                }
            }
        }, bottomBar = {
            if (chromeVisible && !layout.rail) Column(Modifier.fillMaxWidth()) {
                HorizontalDivider(thickness = 1.dp, color = visuals.colors.border.copy(alpha = 0.18f))
                Surface(
                    color = visuals.colors.surface,
                    tonalElevation = 0.dp,
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .windowInsetsPadding(NavigationBarDefaults.windowInsets)
                            .heightIn(max = layout.bottomMaxHeightDp.dp).verticalScroll(bottomScroll)
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        EsvDestination.roots.forEach { root ->
                            val label = stringResource(labels.getValue(root))
                            val active = destination !in listOf(EsvDestination.SETTINGS, EsvDestination.SOURCES) && destination.root == root
                            CompactBottomBarItem(
                                selected = destination !in listOf(EsvDestination.SETTINGS, EsvDestination.SOURCES) && destination.root == root,
                                onClick = { onNavigate(root) }, enabled = navigationEnabled,
                                modifier = Modifier.weight(1f).sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                                alwaysShowLabel = true,
                                selectedIconColor = visuals.colors.onAccent,
                                selectedTextColor = visuals.colors.accent,
                                unselectedIconColor = visuals.colors.muted,
                                unselectedTextColor = visuals.colors.muted,
                                icon = {
                                    Box(
                                        Modifier.size(24.dp).then(
                                            if (active) Modifier.background(visuals.colors.accent, CircleShape) else Modifier
                                        ),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(icons.getValue(root), contentDescription = null, modifier = Modifier.size(16.dp))
                                    }
                                },
                                label = { EsvNavigationLabel(label) },
                            )
                        }
                    }
                }
            }
        }) { padding ->
            Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding)) {
                if (chromeVisible && layout.rail) NavigationRail(
                    modifier = Modifier.width(layout.railWidthDp.dp).fillMaxHeight().verticalScroll(railScroll),
                    containerColor = visuals.colors.surface,
                    header = {
                        EsvBrandMark(visuals.iconSize * 2, Modifier.padding(vertical = visuals.spacingSmall))
                        // Settings stays reachable from the rail on wide windows.
                        IconButton(onClick = { onNavigate(EsvDestination.SETTINGS) }, enabled = navigationEnabled,
                            modifier = Modifier.heightIn(min = 48.dp)) {
                            Icon(Icons.Default.Settings, contentDescription = stringResource(R.string.ui_settings), tint = visuals.colors.text)
                        }
                    }) {
                    val railColors = NavigationRailItemDefaults.colors(
                        selectedIconColor = visuals.colors.onAccent,
                        selectedTextColor = visuals.colors.accent,
                        indicatorColor = visuals.colors.accent,
                        unselectedIconColor = visuals.colors.muted,
                        unselectedTextColor = visuals.colors.muted,
                    )
                    EsvDestination.roots.forEach { root ->
                        val label = stringResource(labels.getValue(root))
                        NavigationRailItem(selected = destination !in listOf(EsvDestination.SETTINGS, EsvDestination.SOURCES) && destination.root == root,
                            onClick = { onNavigate(root) }, enabled = navigationEnabled,
                            modifier = Modifier.fillMaxWidth().sizeIn(minWidth = 48.dp, minHeight = 48.dp),
                            alwaysShowLabel = true,
                            colors = railColors,
                            icon = { Icon(icons.getValue(root), contentDescription = null) },
                            label = { EsvNavigationLabel(label) })
                    }
                }
                Box(Modifier.weight(1f).fillMaxHeight()) {
                    // Discover and Browser on narrow windows host the Settings entry themselves (header row / menu).
                    val pageSettings = if (chromeVisible && !layout.rail && destination in PAGE_HOSTED_SETTINGS)
                        EsvPageSettingsEntry(navigationEnabled) { onNavigate(EsvDestination.SETTINGS) } else null
                    CompositionLocalProvider(LocalEsvPageSettingsEntry provides pageSettings) {
                        NavHost(controller, startDestination = initial.route,
                            enterTransition = { EnterTransition.None }, exitTransition = { ExitTransition.None },
                            popEnterTransition = { EnterTransition.None }, popExitTransition = { ExitTransition.None }) {
                            EsvDestination.entries.forEach { route ->
                                composable(route.route) { exactEntry -> content(route, exactEntry) }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Settings entry a page hosts itself when the shell shows no top bar for it. */
class EsvPageSettingsEntry(val enabled: Boolean, val open: () -> Unit)
val LocalEsvPageSettingsEntry = compositionLocalOf<EsvPageSettingsEntry?> { null }

/** Narrow-window destinations that host Settings or their own single top bar instead of spending a shell row. */
internal val PAGE_HOSTED_SETTINGS = setOf(
    EsvDestination.DISCOVER,
    EsvDestination.BROWSER,
    EsvDestination.TASKS,
    EsvDestination.RECORD,
    EsvDestination.LIBRARY,
    EsvDestination.SAFEBOX,
    EsvDestination.SETTINGS,
    EsvDestination.SOURCES,
)

@Composable
private fun CompactBottomBarItem(
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    alwaysShowLabel: Boolean = true,
    selectedIconColor: androidx.compose.ui.graphics.Color,
    selectedTextColor: androidx.compose.ui.graphics.Color,
    unselectedIconColor: androidx.compose.ui.graphics.Color,
    unselectedTextColor: androidx.compose.ui.graphics.Color,
    icon: @Composable () -> Unit,
    label: @Composable () -> Unit,
) {
    Column(
        modifier = modifier
            .selectable(
                selected = selected,
                onClick = onClick,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Tab,
            )
            .padding(vertical = 2.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(1.dp, Alignment.CenterVertically),
    ) {
        CompositionLocalProvider(LocalContentColor provides if (selected) selectedIconColor else unselectedIconColor) {
            icon()
        }
        if (alwaysShowLabel || selected) {
            CompositionLocalProvider(LocalContentColor provides if (selected) selectedTextColor else unselectedTextColor) {
                label()
            }
        }
    }
}

/**
 * V7 B3: at 2x font a four-item bar split "Discover" mid-word. Labels still wrap and are never truncated; above 1.5x
 * their effective scale is capped at 1.5x (still enlarged) so whole words fit; TalkBack reads the full label.
 */
@Composable
internal fun EsvNavigationLabel(label: String) {
    val fontScale = LocalDensity.current.fontScale
    val style = androidx.compose.material3.MaterialTheme.typography.labelSmall
    val capped = if (fontScale > NAVIGATION_LABEL_MAX_SCALE && style.fontSize.isSp)
        style.copy(fontSize = style.fontSize * (NAVIGATION_LABEL_MAX_SCALE / fontScale),
            lineHeight = if (style.lineHeight.isSp) style.lineHeight * (NAVIGATION_LABEL_MAX_SCALE / fontScale) else style.lineHeight) else style
    Text(label, style = capped, textAlign = TextAlign.Center, softWrap = true)
}

internal const val NAVIGATION_LABEL_MAX_SCALE = 1.5f
