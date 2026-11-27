package com.easysavevideo.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.easysavevideo.app.R
import com.easysavevideo.app.browser.bookmarks.AndroidBookmarkRuntime
import com.easysavevideo.app.browser.bookmarks.BookmarkNoticeRow
import com.easysavevideo.app.browser.bookmarks.BrowserBookmark
import com.easysavevideo.app.browser.history.AndroidHistoryRuntime
import com.easysavevideo.app.browser.history.BrowserHistoryItem
import com.easysavevideo.app.browser.history.HistoryClearConfirmation
import com.easysavevideo.app.browser.history.HistoryNoticeRow
import com.easysavevideo.app.theme.EsvCompactPrimaryButton
import com.easysavevideo.app.theme.EsvDestructiveButton
import com.easysavevideo.app.theme.EsvSecondaryButton
import com.easysavevideo.app.theme.EsvText
import com.easysavevideo.app.theme.LocalEsvDateFormat
import com.easysavevideo.app.theme.LocalEsvVisuals
import com.easysavevideo.app.theme.esvCardBorderColor
import com.easysavevideo.app.theme.esvChipStyle
import com.easysavevideo.app.theme.esvCompactBodyStyle
import com.easysavevideo.app.theme.formatEsvDateTime
import com.easysavevideo.app.ui.shell.EsvDialog
import java.util.Locale

@Composable
internal fun DiscoveryHistorySheetDialog(
    runtime: AndroidHistoryRuntime,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val dateFormat = LocalEsvDateFormat.current
    val locales = LocalConfiguration.current.locales
    val locale = if (locales.isEmpty) Locale.ROOT else locales[0]
    val state = runtime.state
    var filterQuery by rememberSaveable { mutableStateOf("") }
    var pageIndex by rememberSaveable { mutableIntStateOf(0) }
    var pageSize by rememberSaveable { mutableIntStateOf(20) }
    var pendingClearAll by remember(runtime) { mutableStateOf<HistoryClearConfirmation?>(null) }
    val listState = rememberLazyListState()

    LaunchedEffect(runtime) {
        runtime.load()
    }
    DisposableEffect(runtime) {
        onDispose {
            pendingClearAll?.let(runtime::cancel)
        }
    }

    val filteredItems = remember(state.items, filterQuery) {
        val q = filterQuery.trim()
        if (q.isEmpty()) {
            state.items
        } else {
            state.items.filter { item ->
                item.title.contains(q, ignoreCase = true) || item.address.contains(q, ignoreCase = true)
            }
        }
    }
    val totalPages = if (filteredItems.isEmpty()) 1 else ((filteredItems.size - 1) / pageSize.coerceAtLeast(1)) + 1
    val clampedPage = pageIndex.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    val pagedItems = remember(filteredItems, clampedPage, pageSize) {
        val size = pageSize.coerceAtLeast(1)
        filteredItems.drop(clampedPage * size).take(size)
    }
    LaunchedEffect(filterQuery, pageSize) {
        pageIndex = 0
        listState.scrollToItem(0)
    }

    EsvDialog(
        onDismissRequest = {
            pendingClearAll?.let(runtime::cancel)
            pendingClearAll = null
            onDismiss()
        },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val sheetShape = RoundedCornerShape(v.sheetCorner)
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = v.spacingSmall, vertical = v.spacingSmall)
                .clip(sheetShape)
                .background(v.colors.bg, sheetShape)
                .border(v.borderWidth, esvCardBorderColor(), sheetShape),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface)
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingCompact),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = EsvGlyphs.history,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = v.colors.accent,
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    EsvText(
                        text = stringResource(R.string.disc_v8_history_title),
                        style = v.sectionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                    )
                    EsvText(
                        text = stringResource(R.string.disc_v8_history_count, state.items.size),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                        maxLines = 1,
                    )
                }
                if (state.items.isNotEmpty() && !state.busy) {
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                        TextButton(
                            onClick = {
                                if (pendingClearAll == null) {
                                    pendingClearAll = runtime.requestClear()
                                }
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                            modifier = Modifier.heightIn(min = 34.dp),
                        ) {
                            Icon(
                                imageVector = EsvGlyphs.trash,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = v.colors.error,
                            )
                            Spacer(Modifier.size(4.dp))
                            Text(
                                text = stringResource(R.string.disc_v8_history_clear_all),
                                style = esvChipStyle().copy(color = v.colors.error, fontWeight = FontWeight.Medium),
                                maxLines = 1,
                            )
                        }
                    }
                }
                IconButton(
                    onClick = {
                        pendingClearAll?.let(runtime::cancel)
                        pendingClearAll = null
                        onDismiss()
                    },
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = EsvGlyphs.close,
                        contentDescription = stringResource(R.string.disc_v8_history_close),
                        modifier = Modifier.size(20.dp),
                        tint = v.colors.text,
                    )
                }
            }
            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))

            // Search bar & notices
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                SheetSearchField(
                    value = filterQuery,
                    onValueChange = { filterQuery = it },
                    placeholder = stringResource(R.string.disc_v8_history_search_hint),
                )
                state.notice?.let { notice ->
                    HistoryNoticeRow(notice, runtime::dismissNotice)
                }
            }

            // Content list
            if (filteredItems.isEmpty()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(v.spacingLarge),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall, Alignment.CenterVertically),
                ) {
                    DiscoveryEmptyGraphic()
                    DiscoveryCenteredText(
                        text = stringResource(
                            if (state.items.isEmpty()) R.string.disc_v8_history_empty_title
                            else R.string.disc_v8_history_search_empty,
                        ),
                        style = v.sectionTextStyle,
                        color = v.colors.text,
                    )
                    if (state.items.isEmpty()) {
                        DiscoveryCenteredText(
                            text = stringResource(R.string.disc_v8_history_empty_hint),
                            style = v.captionTextStyle,
                            color = v.colors.muted,
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingExtraSmall),
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    items(pagedItems, key = { it.id }) { item ->
                        HistoryItemCard(
                            item = item,
                            formattedDate = formatEsvDateTime(item.visitedAtMillis, dateFormat, locale),
                            enabled = !state.busy && pendingClearAll == null,
                            onOpen = {
                                val target = runtime.row(item)?.let(runtime::addressForOpen) ?: item.address
                                onDismiss()
                                onOpenUrl(target)
                            },
                            onRemove = {
                                runtime.row(item)?.let { token ->
                                    runtime.requestRemove(token)?.let(runtime::confirm)
                                }
                            },
                        )
                    }
                }
            }

            // Pinned bottom pagination bar
            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface)
                    .padding(horizontal = v.spacingSmall, vertical = 4.dp),
            ) {
                EsvPaginationBar(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    pageSize = pageSize,
                    enabled = !state.busy && filteredItems.isNotEmpty(),
                    onSelectPage = { pageIndex = it },
                    pageSizeChoices = ESV_PAGER_PAGE_SIZE_CHOICES,
                    onSelectPageSize = { pageSize = it },
                )
            }
        }
    }

    pendingClearAll?.let { confirmation ->
        EsvDialog(
            onDismissRequest = {
                runtime.cancel(confirmation)
                pendingClearAll = null
            },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        ) {
            val confirmShape = RoundedCornerShape(v.sheetCorner)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.elevated, confirmShape)
                    .border(v.borderWidth, esvCardBorderColor(), confirmShape)
                    .padding(v.spacingLarge),
                verticalArrangement = Arrangement.spacedBy(v.spacingMedium),
            ) {
                EsvText(stringResource(R.string.history_clear_title), style = v.titleTextStyle)
                EsvText(stringResource(R.string.history_clear_message), style = esvCompactBodyStyle())
                EsvDestructiveButton(
                    stringResource(R.string.history_clear),
                    onClick = {
                        pendingClearAll = null
                        runtime.confirm(confirmation)
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                EsvSecondaryButton(
                    stringResource(R.string.history_cancel),
                    onClick = {
                        runtime.cancel(confirmation)
                        pendingClearAll = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun HistoryItemCard(
    item: BrowserHistoryItem,
    formattedDate: String,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val cardShape = RoundedCornerShape(v.cardCorner)
    val openDesc = stringResource(R.string.history_open_description, item.title)
    val removeDesc = stringResource(R.string.history_remove_description, item.title)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(v.colors.surface, cardShape)
            .border(v.borderWidth, esvCardBorderColor(), cardShape)
            .clickable(enabled = enabled, onClickLabel = openDesc, role = Role.Button, onClick = onOpen)
            .padding(start = v.spacingCompact, end = v.spacingExtraSmall, top = v.spacingSmall, bottom = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(v.colors.accent.copy(alpha = 0.10f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = EsvGlyphs.link,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = v.colors.accent,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            EsvText(
                text = item.title,
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2,
            )
            Text(
                text = item.address,
                style = v.captionTextStyle.copy(color = v.colors.muted, textDirection = TextDirection.Ltr),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (formattedDate.isNotEmpty()) {
                EsvText(
                    text = formattedDate,
                    style = v.captionTextStyle,
                    color = v.colors.muted,
                    maxLines = 1,
                )
            }
        }
        IconButton(
            onClick = onRemove,
            enabled = enabled,
            modifier = Modifier
                .size(40.dp)
                .semantics { contentDescription = removeDesc },
        ) {
            Icon(
                imageVector = EsvGlyphs.trash,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = v.colors.muted,
            )
        }
    }
}

@Composable
internal fun DiscoveryBookmarksSheetDialog(
    runtime: AndroidBookmarkRuntime,
    onOpenUrl: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val focus = LocalFocusManager.current
    val state = runtime.state
    var filterQuery by rememberSaveable { mutableStateOf("") }
    var showAddForm by rememberSaveable { mutableStateOf(false) }
    var addAddress by rememberSaveable { mutableStateOf("") }
    var addTitle by rememberSaveable { mutableStateOf("") }
    var addError by rememberSaveable { mutableStateOf(false) }
    var pageIndex by rememberSaveable { mutableIntStateOf(0) }
    var pageSize by rememberSaveable { mutableIntStateOf(20) }
    val listState = rememberLazyListState()

    LaunchedEffect(runtime) {
        runtime.load()
    }

    val filteredItems = remember(state.items, filterQuery) {
        val q = filterQuery.trim()
        if (q.isEmpty()) {
            state.items
        } else {
            state.items.filter { item ->
                item.title.contains(q, ignoreCase = true) || item.address.contains(q, ignoreCase = true)
            }
        }
    }
    val totalPages = if (filteredItems.isEmpty()) 1 else ((filteredItems.size - 1) / pageSize.coerceAtLeast(1)) + 1
    val clampedPage = pageIndex.coerceIn(0, (totalPages - 1).coerceAtLeast(0))
    val pagedItems = remember(filteredItems, clampedPage, pageSize) {
        val size = pageSize.coerceAtLeast(1)
        filteredItems.drop(clampedPage * size).take(size)
    }
    LaunchedEffect(filterQuery, pageSize) {
        pageIndex = 0
        listState.scrollToItem(0)
    }

    EsvDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        val sheetShape = RoundedCornerShape(v.sheetCorner)
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = v.spacingSmall, vertical = v.spacingSmall)
                .clip(sheetShape)
                .background(v.colors.bg, sheetShape)
                .border(v.borderWidth, esvCardBorderColor(), sheetShape),
        ) {
            // Top bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface)
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingCompact),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = EsvGlyphs.bookmark,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = v.colors.accent,
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    EsvText(
                        text = stringResource(R.string.disc_v8_bookmarks_title),
                        style = v.sectionTextStyle.copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 1,
                    )
                    EsvText(
                        text = stringResource(R.string.disc_v8_bookmarks_count, state.items.size),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                        maxLines = 1,
                    )
                }
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    TextButton(
                        onClick = {
                            showAddForm = !showAddForm
                            addError = false
                        },
                        enabled = !state.busy,
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        modifier = Modifier.heightIn(min = 34.dp),
                    ) {
                        Icon(
                            imageVector = if (showAddForm) EsvGlyphs.minus else EsvGlyphs.plus,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = v.colors.accent,
                        )
                        Spacer(Modifier.size(4.dp))
                        Text(
                            text = stringResource(
                                if (showAddForm) R.string.disc_v8_bookmarks_add_cancel
                                else R.string.disc_v8_bookmarks_add_toggle,
                            ),
                            style = esvChipStyle().copy(color = v.colors.accent, fontWeight = FontWeight.SemiBold),
                            maxLines = 1,
                        )
                    }
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(38.dp),
                ) {
                    Icon(
                        imageVector = EsvGlyphs.close,
                        contentDescription = stringResource(R.string.disc_v8_history_close),
                        modifier = Modifier.size(20.dp),
                        tint = v.colors.text,
                    )
                }
            }
            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))

            // Search + optional quick-add card
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
                if (showAddForm) {
                    val addShape = RoundedCornerShape(v.cardCorner)
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(v.colors.surface, addShape)
                            .border(v.borderWidth, esvCardBorderColor(), addShape)
                            .padding(v.spacingCompact),
                        verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                    ) {
                        SheetSearchField(
                            value = addAddress,
                            onValueChange = {
                                addAddress = it
                                addError = false
                            },
                            placeholder = stringResource(R.string.disc_v8_bookmarks_add_url_hint),
                            leadingGlyph = EsvGlyphs.link,
                            keyboardType = KeyboardType.Uri,
                        )
                        SheetSearchField(
                            value = addTitle,
                            onValueChange = { addTitle = it },
                            placeholder = stringResource(R.string.disc_v8_bookmarks_add_title_hint),
                            leadingGlyph = EsvGlyphs.bookmark,
                        )
                        if (addError) {
                            EsvText(
                                text = stringResource(R.string.disc_v8_bookmarks_add_invalid),
                                style = v.captionTextStyle,
                                color = v.colors.error,
                            )
                        }
                        EsvCompactPrimaryButton(
                            text = stringResource(R.string.disc_v8_bookmarks_add_save),
                            onClick = {
                                if (runtime.addManual(addAddress, addTitle.takeIf { it.isNotBlank() })) {
                                    focus.clearFocus()
                                    addAddress = ""
                                    addTitle = ""
                                    addError = false
                                    showAddForm = false
                                } else if (state.notice == null) {
                                    addError = true
                                }
                            },
                            enabled = state.ready && !state.busy && addAddress.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                            icon = EsvGlyphs.check,
                        )
                    }
                }
                SheetSearchField(
                    value = filterQuery,
                    onValueChange = { filterQuery = it },
                    placeholder = stringResource(R.string.disc_v8_bookmarks_search_hint),
                )
                state.notice?.let { notice ->
                    BookmarkNoticeRow(notice, runtime::dismissNotice)
                }
            }

            // Content list
            if (filteredItems.isEmpty()) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(v.spacingLarge),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall, Alignment.CenterVertically),
                ) {
                    DiscoveryEmptyGraphic()
                    DiscoveryCenteredText(
                        text = stringResource(
                            if (state.items.isEmpty()) R.string.disc_v8_bookmarks_empty_title
                            else R.string.disc_v8_bookmarks_search_empty,
                        ),
                        style = v.sectionTextStyle,
                        color = v.colors.text,
                    )
                    if (state.items.isEmpty()) {
                        DiscoveryCenteredText(
                            text = stringResource(R.string.disc_v8_bookmarks_empty_hint),
                            style = v.captionTextStyle,
                            color = v.colors.muted,
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingExtraSmall),
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    items(pagedItems, key = { it.id }) { item ->
                        BookmarkItemCard(
                            item = item,
                            enabled = state.ready && !state.busy,
                            onOpen = {
                                val target = runtime.addressForOpen(item) ?: item.address
                                onDismiss()
                                onOpenUrl(target)
                            },
                            onRemove = { runtime.remove(item) },
                        )
                    }
                }
            }

            // Pinned bottom pagination bar
            HorizontalDivider(color = v.colors.border.copy(alpha = 0.16f))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(v.colors.surface)
                    .padding(horizontal = v.spacingSmall, vertical = 4.dp),
            ) {
                EsvPaginationBar(
                    currentPage = clampedPage,
                    totalPages = totalPages,
                    pageSize = pageSize,
                    enabled = !state.busy && filteredItems.isNotEmpty(),
                    onSelectPage = { pageIndex = it },
                    pageSizeChoices = ESV_PAGER_PAGE_SIZE_CHOICES,
                    onSelectPageSize = { pageSize = it },
                )
            }
        }
    }
}

@Composable
private fun BookmarkItemCard(
    item: BrowserBookmark,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    val v = LocalEsvVisuals.current
    val cardShape = RoundedCornerShape(v.cardCorner)
    val openDesc = stringResource(R.string.bookmark_open_description, item.title)
    val removeDesc = stringResource(R.string.bookmark_remove_description, item.title)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(v.colors.surface, cardShape)
            .border(v.borderWidth, esvCardBorderColor(), cardShape)
            .clickable(enabled = enabled, onClickLabel = openDesc, role = Role.Button, onClick = onOpen)
            .padding(start = v.spacingCompact, end = v.spacingExtraSmall, top = v.spacingSmall, bottom = v.spacingSmall),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
    ) {
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(v.colors.accent.copy(alpha = 0.10f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = EsvGlyphs.bookmark,
                contentDescription = null,
                modifier = Modifier.size(17.dp),
                tint = v.colors.accent,
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            EsvText(
                text = item.title,
                style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                maxLines = 2,
            )
            Text(
                text = item.address,
                style = v.captionTextStyle.copy(color = v.colors.muted, textDirection = TextDirection.Ltr),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = onRemove,
            enabled = enabled,
            modifier = Modifier
                .size(40.dp)
                .semantics { contentDescription = removeDesc },
        ) {
            Icon(
                imageVector = EsvGlyphs.trash,
                contentDescription = null,
                modifier = Modifier.size(18.dp),
                tint = v.colors.muted,
            )
        }
    }
}

@Composable
private fun SheetSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    leadingGlyph: androidx.compose.ui.graphics.vector.ImageVector = EsvGlyphs.search,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    val v = LocalEsvVisuals.current
    val focus = LocalFocusManager.current
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(v.corner)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 38.dp)
            .background(v.colors.surface, shape)
            .border(v.borderWidth, if (focused) v.colors.accent else esvCardBorderColor(), shape)
            .padding(start = v.spacingSmall, end = 4.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
    ) {
        Icon(
            imageVector = leadingGlyph,
            contentDescription = null,
            modifier = Modifier.size(16.dp),
            tint = if (focused) v.colors.accent else v.colors.muted,
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 4.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = esvCompactBodyStyle().copy(color = v.colors.muted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .onFocusChanged { focused = it.hasFocus },
                textStyle = esvCompactBodyStyle().copy(color = v.colors.text),
                cursorBrush = SolidColor(v.colors.accent),
                keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
            )
        }
        if (value.isNotEmpty()) {
            IconButton(
                onClick = { onValueChange("") },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    imageVector = EsvGlyphs.close,
                    contentDescription = null,
                    modifier = Modifier.size(15.dp),
                    tint = v.colors.muted,
                )
            }
        }
    }
}
