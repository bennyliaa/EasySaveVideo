package com.easysavevideo.app.save

import com.easysavevideo.library.MediaLifecycle
import com.easysavevideo.app.library.destination.OrdinaryDestinationHistory

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.Alignment
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.window.DialogProperties
import com.easysavevideo.app.ui.responsivePaneLayout
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.graphics.Color
import com.easysavevideo.app.ui.EsvAppDialog
import com.easysavevideo.app.ui.shell.EsvDialog
import com.easysavevideo.app.ui.LocalPrivateInputAdmission
import com.easysavevideo.app.ui.LocalPrivatePresentation
import com.easysavevideo.app.ui.CapturedPrivateActions
import com.easysavevideo.app.browser.SystemBrowserHost
import com.easysavevideo.app.theme.*
import androidx.compose.ui.res.stringResource
import com.easysavevideo.app.R
import com.easysavevideo.app.recording.recordingAudioOutcomeResource
import com.easysavevideo.app.recording.recordingStopReasonResource
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.save.*
import java.net.URI

internal const val TASK_LIST_PAGE_SIZE = 10

internal data class TaskPageSlice<T>(
    val pageIndex: Int,
    val totalPages: Int,
    val items: List<T>,
)

internal fun <T> paginateTaskList(
    items: List<T>,
    requestedPage: Int,
    pageSize: Int = TASK_LIST_PAGE_SIZE,
): TaskPageSlice<T> {
    val size = pageSize.coerceAtLeast(1)
    if (items.isEmpty()) return TaskPageSlice(0, 0, emptyList())
    val totalPages = ((items.size - 1) / size) + 1
    val page = requestedPage.coerceIn(0, totalPages - 1)
    return TaskPageSlice(page, totalPages, items.drop(page * size).take(size))
}

internal fun taskRecordIsActive(record: SaveRecord): Boolean =
    taskIsActive(record.task.state) &&
        !(record.task.state == TaskState.WAITING_USER &&
            (record.error != null || (record.request.method == TaskMethod.RECORD && record.transfer == null)))

@Composable
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
fun SaveTaskScreen(
    runtime: AndroidSaveRuntime,
    browser: SystemBrowserHost,
    onRecord: (() -> Unit)? = null,
    onPreview: ((SaveRecord) -> Unit)? = null,
    onLibrary: (() -> Unit)? = null,
    onBrowser: (() -> Unit)? = null,
    onOpenSourceInMode1: ((String) -> Unit)? = null,
    onBack: () -> Unit,
    canOpenBrowserForAuthentication: () -> Boolean = { false },
    recoveryIsCurrent: (AndroidSaveRuntime) -> Boolean = { false },
    canAct: () -> Boolean,
) {
    val v = LocalEsvVisuals.current
    val inputAdmission = LocalPrivateInputAdmission.current
    val privateMode = LocalPrivatePresentation.current
    val actions = remember(runtime, browser, privateMode, inputAdmission, canAct) {
        CapturedPrivateActions(privateMode, inputAdmission, canAct)
    }
    DisposableEffect(actions) { onDispose { actions.close() } }
    val taskAdmission = remember(actions) { actions::isCurrent }
    val currentRecoveryAdmission by rememberUpdatedState(recoveryIsCurrent)
    val recoveryAction = remember(runtime) { runtime.recoveryRetryAction { currentRecoveryAdmission(runtime) } }
    DisposableEffect(recoveryAction) { onDispose { recoveryAction.close() } }
    var selectedTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    var multiSelectMode by rememberSaveable { mutableStateOf(false) }
    var checkedTaskIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var pendingDeleteTaskIds by remember { mutableStateOf<List<String>>(emptyList()) }
    // Until the user picks a tab, open the in-progress tab whenever any task is still active.
    var tabChoice by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var taskPageIndex by rememberSaveable { mutableStateOf(0) }
    var taskPageSize by rememberSaveable { mutableStateOf(TASK_LIST_PAGE_SIZE) }
    val showActive = tabChoice ?: runtime.records.any { taskRecordIsActive(it) }
    val listState = rememberLazyListState()
    val headerScroll = rememberScrollState()
    val detailScroll = remember(selectedTaskId) { androidx.compose.foundation.ScrollState(0) }
    val detail = selectedTaskDetail(runtime.records, selectedTaskId)
    LaunchedEffect(runtime.ready) {
        if (runtime.ready) runtime.refreshLibraryDisposition()
    }
    LaunchedEffect(runtime.records) {
        val present = runtime.records.mapTo(HashSet()) { it.task.taskId }
        val filtered = checkedTaskIds.filterTo(LinkedHashSet()) { it in present }
        if (filtered.size != checkedTaskIds.size) checkedTaskIds = filtered
        if (present.isEmpty() && multiSelectMode) multiSelectMode = false
        if (selectedTaskId != null && selectedTaskId !in present) selectedTaskId = null
    }
    CompositionLocalProvider(LocalPrivateInputAdmission provides taskAdmission) {
    BackHandler(onBack = { actions.run(onBack) })
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            // PPT 12: title + multi-select + settings entry on one row; utilities live at the top of the list.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                EsvText(stringResource(R.string.flow_savetaskscreen_0), style = v.titleTextStyle, modifier = Modifier.weight(1f))
                if (runtime.records.isNotEmpty() && selectedTaskId == null) {
                    TextButton(
                        onClick = { actions.run { multiSelectMode = !multiSelectMode; checkedTaskIds = emptySet() } },
                        modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 36.dp),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    ) {
                        Text(
                            stringResource(if (multiSelectMode) R.string.task_v3_select_done else R.string.task_v3_select_mode),
                            style = esvChipStyle(),
                            maxLines = 1,
                        )
                    }
                }
                com.easysavevideo.app.ui.DiscoverySettingsButton()
            }
            if (runtime.draining) EsvText(if (runtime.networkDraining) stringResource(R.string.final_copy_46)
                else stringResource(R.string.final_copy_47), color = v.colors.error)
            runtime.notice?.let { text ->
                Row(
                    Modifier.fillMaxWidth()
                        .background(v.colors.surface, RoundedCornerShape(v.corner))
                        .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                        .padding(start = v.spacingCompact, end = v.spacingExtraSmall, top = v.spacingExtraSmall, bottom = v.spacingExtraSmall),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
                ) {
                    Box(Modifier.weight(1f)) {
                        EsvText(saveRuntimeNoticeText(text), color = v.colors.error)
                    }
                    TextButton(onClick = { actions.run(runtime::dismissNotice) }, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text(stringResource(R.string.flow_savetaskscreen_10), style = esvChipStyle(), maxLines = 1)
                    }
                }
            }
            SaveMethodAlternativeFeedback(runtime)
            // Independent of records/counts: a failed journal snapshot must not hide local repair.
            // PPT 14: recovery results are grouped in one titled notice; actions are unchanged.
            if (runtime.pendingSaveRecoveries.isNotEmpty() || runtime.recoveryCancelTaskIds.isNotEmpty())
                EsvText(stringResource(R.string.task_v3_recovery_title), style = v.sectionTextStyle)
            runtime.pendingSaveRecoveries.forEach { ticket ->
                EsvText(stringResource(R.string.save_recovery_failed, ticket.taskId.take(8)), color = v.colors.error)
                EsvButton(stringResource(R.string.save_recovery_retry), onClick = { actions.run { recoveryAction.invoke(ticket) } },
                    enabled = ticket.taskId !in runtime.pendingCommands)
                EsvSecondaryButton(stringResource(R.string.flow_savetaskscreen_21), onClick = { actions.run { recoveryAction.cancel(ticket.taskId, runtime::cancel) } },
                    enabled = ticket.taskId !in runtime.pendingCommands)
            }
            runtime.recoveryCancelTaskIds.forEach { taskId ->
                EsvText(stringResource(R.string.save_recovery_cancel_pending, taskId.take(8)), color = v.colors.error)
                EsvSecondaryButton(stringResource(R.string.flow_savetaskscreen_21), onClick = { actions.run { recoveryAction.cancel(taskId, runtime::cancel) } },
                    enabled = taskId !in runtime.pendingCommands)
            }
            runtime.destinations?.let { destinations ->
                if (destinations.notice != null) OrdinaryDestinationHistory(destinations)
            }
        }
    }
    val taskUtilities: @Composable () -> Unit = {
        val actionPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp)
        val utilityChipStyle = esvChipStyle().copy(lineHeight = 13.sp)
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
                verticalArrangement = Arrangement.spacedBy(1.dp),
            ) {
                onRecord?.let { open -> TextButton(onClick = { actions.run(open) }, modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 24.dp).height(26.dp), contentPadding = actionPadding) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.record, contentDescription = null, Modifier.size(14.dp))
                    Text(stringResource(R.string.flow_savetaskscreen_3), modifier = Modifier.padding(start = v.spacingExtraSmall), style = utilityChipStyle, maxLines = 1)
                } }
            }
        }
    }
    EsvBackdrop(Modifier.fillMaxSize()) {
      BoxWithConstraints(Modifier.fillMaxSize().imePadding()) {
        val layout = responsivePaneLayout(maxWidth.value, maxHeight.value, LocalDensity.current.fontScale, v.spacingMedium.value)
        Column(Modifier.fillMaxSize()) {
          // Phones open one task's details in place of the list (PPT 13); wide windows show both (PPT 14).
          val phoneDetail = !layout.split && detail != null
          BackHandler(enabled = phoneDetail) { actions.run { selectedTaskId = null } }
          BackHandler(enabled = multiSelectMode && !phoneDetail) { actions.run { multiSelectMode = false; checkedTaskIds = emptySet() } }
          if (!phoneDetail) Column(
              Modifier.fillMaxWidth()
                  .padding(horizontal = v.spacingMedium)
                  .padding(top = v.spacingSmall)
                  .heightIn(max = layout.headerMaxHeightDp.dp)
                  .verticalScroll(headerScroll),
          ) {
            header()
            if (layout.split && onRecord != null) taskUtilities()
          }
          Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (layout.split) v.spacingMedium else 0.dp)) {
            val listModifier = if (layout.split) Modifier.width((layout.sideWidthDp + v.spacingMedium.value).dp).fillMaxHeight() else Modifier.fillMaxSize()
            val activeCount = runtime.records.count { taskRecordIsActive(it) }
            val shown = runtime.records.filter { taskRecordIsActive(it) == showActive }
            val taskPage = paginateTaskList(shown, taskPageIndex, taskPageSize)
            LaunchedEffect(taskPage.pageIndex, showActive, taskPageSize) {
                if (taskPageIndex != taskPage.pageIndex) taskPageIndex = taskPage.pageIndex
                listState.scrollToItem(0)
            }
            if (phoneDetail) Column(
                Modifier.fillMaxSize()
                    .padding(horizontal = v.spacingMedium, vertical = v.spacingSmall)
                    .verticalScroll(detailScroll),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
              Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                TextButton(onClick = { actions.run { selectedTaskId = null } }, modifier = Modifier.heightIn(min = 48.dp)) {
                  Icon(com.easysavevideo.app.ui.EsvGlyphs.chevronStart, contentDescription = null, Modifier.size(v.iconSize))
                  Text(stringResource(R.string.task_v3_back_to_list), style = esvCompactBodyStyle())
                }
                Text(
                  stringResource(R.string.task_detail_heading),
                  style = esvSubheadingStyle(),
                  color = v.colors.text,
                  maxLines = 1,
                  overflow = TextOverflow.Ellipsis,
                  textAlign = TextAlign.Center,
                  modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(48.dp))
              }
              SaveTaskDetail(detail!!, runtime, browser, onRecord, onOpenSourceInMode1, onPreview, onBrowser, canOpenBrowserForAuthentication)
            } else Column(listModifier) {
              LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = listState,
                contentPadding = PaddingValues(horizontal = v.spacingMedium, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
              ) {
                if (!layout.split && onRecord != null) item(key = "esv:task-utilities") {
                  Column(
                    Modifier.fillMaxWidth()
                      .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
                      .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                      .padding(horizontal = v.spacingSmall, vertical = 2.dp),
                  ) {
                    taskUtilities()
                  }
                }
                // PPT 12 tabs: in progress versus finished; counts come from the repository records.
                item(key = "esv:task-tabs") {
                  Box(Modifier.fillMaxWidth()) {
                    Box(
                      Modifier.matchParentSize()
                        .padding(vertical = v.spacingExtraSmall)
                        .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
                    )
                    Row(
                      Modifier.fillMaxWidth()
                        .padding(horizontal = v.spacingExtraSmall)
                        .selectableGroup(),
                      horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                      verticalAlignment = Alignment.CenterVertically,
                    ) {
                      TaskSegmentTab(stringResource(R.string.task_v3_tab_active, activeCount), showActive, onClick = { actions.run { tabChoice = true; taskPageIndex = 0 } }, Modifier.weight(1f))
                      TaskSegmentTab(stringResource(R.string.task_v3_tab_done, runtime.records.size - activeCount), !showActive, onClick = { actions.run { tabChoice = false; taskPageIndex = 0 } }, Modifier.weight(1f))
                    }
                  }
                }
                if (multiSelectMode && taskPage.items.isNotEmpty()) item(key = "esv:task-multi-bar") {
                  val visibleIds = taskPage.items.map { it.task.taskId }
                  val selectedVisible = visibleIds.count { it in checkedTaskIds }
                  val allSelected = selectedVisible == visibleIds.size
                  Row(
                    Modifier.fillMaxWidth()
                      .background(v.colors.elevated, RoundedCornerShape(v.cardCorner))
                      .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                      .padding(horizontal = v.spacingSmall, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                  ) {
                    EsvText(
                      stringResource(R.string.task_v3_selected_count, selectedVisible),
                      style = esvChipStyle(),
                      modifier = Modifier.weight(1f),
                      maxLines = 1,
                    )
                    TextButton(
                      onClick = {
                        actions.run {
                          checkedTaskIds = if (allSelected) checkedTaskIds - visibleIds.toSet() else checkedTaskIds + visibleIds
                        }
                      },
                      modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                      Text(
                        stringResource(if (allSelected) R.string.task_v3_select_none else R.string.task_v3_select_all),
                        style = esvChipStyle(),
                        maxLines = 1,
                      )
                    }
                    TextButton(
                      onClick = {
                        actions.run {
                          val ids = visibleIds.filter { it in checkedTaskIds }
                          if (ids.isNotEmpty()) pendingDeleteTaskIds = ids
                        }
                      },
                      enabled = selectedVisible > 0,
                      modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                      Text(
                        stringResource(R.string.task_v3_delete),
                        style = esvChipStyle(),
                        color = if (selectedVisible > 0) v.colors.error else v.colors.muted,
                        maxLines = 1,
                      )
                    }
                    TextButton(
                      onClick = { actions.run { multiSelectMode = false; checkedTaskIds = emptySet() } },
                      modifier = Modifier.defaultMinSize(minWidth = 1.dp, minHeight = 32.dp),
                      contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                      Text(stringResource(R.string.task_v3_select_done), style = esvChipStyle(), maxLines = 1)
                    }
                  }
                }
                if (!runtime.ready) item(key = "esv:task-loading") {
                  EsvText(stringResource(R.string.flow_savetaskscreen_11), style = v.captionTextStyle, color = v.colors.muted)
                } else if (runtime.records.isEmpty()) item(key = "esv:task-empty-root") {
                  Column(
                    Modifier
                      .fillMaxWidth()
                      .padding(top = v.spacingSmall)
                      .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                      .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                      .padding(v.spacingLarge),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
                  ) {
                    Box(
                      Modifier.size(48.dp).background(v.colors.accent.copy(alpha = 0.12f), CircleShape),
                      contentAlignment = Alignment.Center,
                    ) {
                      Icon(com.easysavevideo.app.ui.EsvGlyphs.tasks, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
                    }
                    Text(
                      stringResource(R.string.flow_savetaskscreen_12),
                      style = esvCompactBodyStyle().copy(color = v.colors.muted),
                      textAlign = TextAlign.Center,
                    )
                  }
                }
                if (runtime.ready && runtime.records.isNotEmpty() && shown.isEmpty()) item(key = "esv:task-empty") {
                  Box(
                    Modifier
                      .fillMaxWidth()
                      .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                      .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
                      .padding(v.spacingMedium),
                    contentAlignment = Alignment.Center,
                  ) {
                    Text(
                      stringResource(R.string.task_v3_empty_tab),
                      style = esvCompactBodyStyle().copy(color = v.colors.muted),
                      textAlign = TextAlign.Center,
                    )
                  }
                }
                items(taskPage.items, key = { it.task.taskId }) { record ->
                  TaskListCard(
                    record = record,
                    selected = record.task.taskId == selectedTaskId,
                    onSelect = {
                      actions.run {
                        if (multiSelectMode) {
                          val id = record.task.taskId
                          checkedTaskIds = if (id in checkedTaskIds) checkedTaskIds - id else checkedTaskIds + id
                        } else {
                          selectedTaskId = record.task.taskId
                        }
                      }
                    },
                    fileName = runtime.taskDisplayNames[record.task.taskId],
                    createdAtMillis = runtime.taskTimestamps[record.task.taskId],
                    sourceUrl = runtime.taskSourceUrls[record.task.taskId],
                    onOpenSourceUrl = if (onOpenSourceInMode1 == null) null else ({ url -> actions.run { onOpenSourceInMode1(url) } }),
                    multiSelect = multiSelectMode,
                    checked = record.task.taskId in checkedTaskIds,
                    onLongSelect = { actions.run { pendingDeleteTaskIds = listOf(record.task.taskId) } },
                  )
                }
                if (false) item(key = "esv:task-paging") { Spacer(Modifier.height(0.dp)) }
              }
              val displayTotalPages = taskPage.totalPages.coerceAtLeast(1)
              HorizontalDivider(thickness = 1.dp, color = v.colors.border.copy(alpha = 0.16f))
              Box(
                modifier = Modifier
                  .fillMaxWidth()
                  .background(v.colors.surface)
                  .padding(horizontal = 4.dp, vertical = 2.dp),
              ) {
                com.easysavevideo.app.ui.EsvPaginationBar(
                  currentPage = taskPage.pageIndex,
                  totalPages = displayTotalPages,
                  pageSize = taskPageSize,
                  enabled = true,
                  prevEnabled = taskPage.pageIndex > 0,
                  nextEnabled = taskPage.pageIndex < displayTotalPages - 1,
                  onPrevious = { actions.run { taskPageIndex = (taskPage.pageIndex - 1).coerceAtLeast(0) } },
                  onNext = { actions.run { taskPageIndex = (taskPage.pageIndex + 1).coerceAtMost(displayTotalPages - 1) } },
                  onSelectPage = { page -> actions.run { taskPageIndex = page } },
                  pageSizeChoices = com.easysavevideo.app.ui.ESV_PAGER_PAGE_SIZE_CHOICES,
                  onSelectPageSize = { size -> actions.run { taskPageSize = size; taskPageIndex = 0 } },
                  prevDescription = stringResource(R.string.task_v3_page_prev),
                  nextDescription = stringResource(R.string.task_v3_page_next),
                  summaryDescription = stringResource(R.string.task_v3_page_summary, taskPage.pageIndex + 1, displayTotalPages, shown.size),
                )
              }
            }
            if (layout.split) Column(
                Modifier.weight(1f)
                    .fillMaxHeight()
                    .padding(end = v.spacingMedium, top = v.spacingSmall, bottom = v.spacingSmall)
                    .verticalScroll(detailScroll),
                verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            ) {
              EsvText(stringResource(R.string.task_detail_heading), style = v.sectionTextStyle)
              if (detail != null) SaveTaskDetail(detail, runtime, browser, onRecord, onOpenSourceInMode1, onPreview, onBrowser, canOpenBrowserForAuthentication)
              else EsvText(stringResource(if (selectedTaskId == null) R.string.task_detail_empty else R.string.task_detail_unavailable))
              if (selectedTaskId != null) EsvButton(stringResource(R.string.task_detail_clear), onClick = { actions.run { selectedTaskId = null } })
            }
          }
        }
      }
    }
    if (pendingDeleteTaskIds.isNotEmpty()) {
      var deleteDownloadedVideos by remember(pendingDeleteTaskIds) { mutableStateOf(false) }
      EsvDialog(onDismissRequest = { actions.run { pendingDeleteTaskIds = emptyList() } }) {
        Column(
          Modifier.widthIn(max = 520.dp).fillMaxWidth()
            .clip(RoundedCornerShape(v.sheetCorner))
            .background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.sheetCorner))
            .padding(v.spacingLarge),
          verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
        ) {
          val deleteCount = pendingDeleteTaskIds.size
          EsvText(
            if (deleteCount == 1) stringResource(R.string.task_v3_delete_single_title)
            else stringResource(R.string.task_v3_delete_batch_title, deleteCount),
            style = v.titleTextStyle,
          )
          EsvText(
            stringResource(if (deleteDownloadedVideos) R.string.task_v3_delete_video_warning else R.string.task_v3_delete_body),
            style = v.captionTextStyle,
            color = if (deleteDownloadedVideos) v.colors.error else v.colors.muted,
          )
          Row(
            Modifier.fillMaxWidth()
              .clip(RoundedCornerShape(v.corner))
              .clickable(role = Role.Checkbox) { actions.run { deleteDownloadedVideos = !deleteDownloadedVideos } }
              .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Checkbox(
              checked = deleteDownloadedVideos,
              onCheckedChange = null,
              colors = CheckboxDefaults.colors(
                checkedColor = v.colors.error,
                uncheckedColor = v.colors.muted,
                checkmarkColor = v.colors.onAccent,
              ),
            )
            Spacer(Modifier.width(v.spacingSmall))
            EsvText(stringResource(R.string.task_v3_delete_video_checkbox), style = esvCompactBodyStyle())
          }
          EsvDestructiveButton(
            stringResource(R.string.task_v3_delete_confirm),
            onClick = {
              actions.run {
                val ids = pendingDeleteTaskIds
                val deleteVideos = deleteDownloadedVideos
                pendingDeleteTaskIds = emptyList()
                multiSelectMode = false
                checkedTaskIds = emptySet()
                if (selectedTaskId in ids) selectedTaskId = null
                if (deleteVideos) runtime.deleteTasks(ids, true) else runtime.deleteTasks(ids)
              }
            },
            modifier = Modifier.fillMaxWidth(),
          )
          EsvSecondaryButton(
            stringResource(R.string.task_v3_delete_cancel),
            onClick = { actions.run { pendingDeleteTaskIds = emptyList() } },
            modifier = Modifier.fillMaxWidth(),
          )
        }
      }
    }
    }
}

@Composable
private fun SaveTaskDetail(record: SaveRecord, runtime: AndroidSaveRuntime, browser: SystemBrowserHost,
    onRecord: (() -> Unit)?, onOpenSourceInMode1: ((String) -> Unit)?,
    onPreview: ((SaveRecord) -> Unit)?, onBrowser: (() -> Unit)?,
    canOpenBrowserForAuthentication: () -> Boolean) {
    val admission = LocalPrivateInputAdmission.current
    val v = LocalEsvVisuals.current
    val dateFormat = LocalEsvDateFormat.current
    val locales = androidx.compose.ui.platform.LocalConfiguration.current.locales
    val locale = if (locales.isEmpty) java.util.Locale.ROOT else locales[0]
    val formattedDate = runtime.taskTimestamps[record.task.taskId]?.takeIf { it > 0L }?.let { formatEsvDateTime(it, dateFormat, locale) }.orEmpty()
    val sourceUrl = runtime.taskSourceUrls[record.task.taskId]
    val unresumableRecording = record.task.state == TaskState.WAITING_USER && record.request.method == TaskMethod.RECORD && record.transfer == null
    val failed = record.task.state == TaskState.FAILED || (record.task.state == TaskState.WAITING_USER && record.error != null) || unresumableRecording
    Column(Modifier.fillMaxWidth()
        .border(v.borderWidth, v.colors.border.copy(alpha = 0.18f), RoundedCornerShape(v.cardCorner))
        .background(v.colors.surface, RoundedCornerShape(v.cardCorner))
        .padding(v.spacingMedium),
        verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
            val fileName = runtime.taskDisplayNames[record.task.taskId]
            if (fileName != null) EsvText(fileName, style = esvSubheadingStyle(), maxLines = 2)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                EsvText(
                    if (formattedDate.isNotEmpty()) "${stringResource(taskMethodTextResource(record.request.method))} · $formattedDate"
                    else stringResource(taskMethodTextResource(record.request.method)),
                    style = if (fileName != null) v.captionTextStyle else esvSubheadingStyle(),
                    color = if (fileName != null) v.colors.muted else v.colors.text,
                    modifier = Modifier.weight(1f),
                )
                Box(Modifier.background(v.colors.elevated, RoundedCornerShape(v.corner))
                    .padding(horizontal = v.spacingSmall, vertical = 2.dp)) {
                    EsvText(stringResource(taskStateTextResource(record)), style = v.captionTextStyle,
                        color = if (failed) v.colors.error else v.colors.muted)
                }
            }
            val hasSourceUrl = !sourceUrl.isNullOrBlank()
            val canOpenDetailSource = hasSourceUrl && onOpenSourceInMode1 != null
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(v.corner))
                    .then(
                        if (canOpenDetailSource) {
                            Modifier
                                .background(v.colors.accent.copy(alpha = 0.08f), RoundedCornerShape(v.corner))
                                .clickable(role = Role.Button) {
                                    if (admission()) onOpenSourceInMode1!!(sourceUrl!!)
                                }
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                        } else {
                            Modifier.padding(vertical = 2.dp)
                        },
                    ),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(
                    com.easysavevideo.app.ui.EsvGlyphs.link,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                    tint = if (canOpenDetailSource) v.colors.accent else v.colors.muted,
                )
                Text(
                    text = if (hasSourceUrl) {
                        stringResource(R.string.task_v8_source_url_prefix, sourceUrl!!)
                    } else {
                        stringResource(R.string.task_v8_source_url_unknown)
                    },
                    style = v.captionTextStyle.copy(
                        color = if (canOpenDetailSource) v.colors.accent else v.colors.muted,
                        fontWeight = if (canOpenDetailSource) FontWeight.Medium else FontWeight.Normal,
                        textDirection = androidx.compose.ui.text.style.TextDirection.Ltr,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
            }
        }
        // PPT 13: download -> verify -> add to library, then the repository-reported progress.
        TaskStageList(record)
        if (record.task.state == TaskState.SUCCEEDED) {
            runtime.discoverySaveOutcomes[record.task.taskId]?.let { outcome ->
                EsvText(stringResource(saveDiscoveryOutcomeResource(outcome.history)), style = v.captionTextStyle, color = v.colors.muted)
            }
            val evidence = record.verification
            val disposition = record.receipt?.let { runtime.mediaDispositions[it.mediaId] }
            EsvText(when (disposition) {
                MediaLifecycle.READY -> stringResource(R.string.flow_disposition_ready)
                MediaLifecycle.DELETE_PENDING -> stringResource(R.string.flow_disposition_pending)
                MediaLifecycle.DELETED -> stringResource(R.string.flow_disposition_deleted)
                null -> stringResource(R.string.flow_disposition_unknown)
            }, style = v.captionTextStyle, color = v.colors.muted)
            if (evidence != null) EsvText(stringResource(R.string.save_display_verified,
                saveSizeText(evidence.sizeBytes), saveResolutionText(evidence.width, evidence.height),
                saveSecondsText(evidence.durationMillis / 1000), saveAudioTracksText(evidence.audioTrackCount)), style = v.captionTextStyle)
            onPreview?.let { preview -> EsvCompactPrimaryButton(stringResource(R.string.flow_savetaskscreen_16), onClick = { if (admission()) preview(record) }, enabled = disposition == MediaLifecycle.READY && runtime.currentRecordingId == null && !runtime.draining) }
        } else if (!failed && record.task.state in setOf(TaskState.RUNNING, TaskState.WAITING_USER, TaskState.QUEUED)) {
            Column(Modifier.fillMaxWidth().background(v.colors.elevated, RoundedCornerShape(v.corner))
                .padding(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                val checkpoint = record.checkpoint
                val bytes = record.transfer?.bytesOnDisk
                EsvText(if (bytes != null) {
                        stringResource(R.string.flow_output_pending, saveSizeText(bytes))
                    }
                    else if (checkpoint != null) stringResource(R.string.flow_transfer_progress, saveSizeText(checkpoint.offset), saveSizeText(checkpoint.totalBytes))
                    else if (record.request.method == TaskMethod.RECORD) stringResource(R.string.flow_record_progress)
                    else stringResource(R.string.flow_progress_unknown), style = v.captionTextStyle)
                TaskProgressBlock(record)
            }
        } else if (!failed && !record.task.state.isTerminal) {
            Column(Modifier.fillMaxWidth().background(v.colors.elevated, RoundedCornerShape(v.corner))
                .padding(v.spacingSmall), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                TaskProgressBlock(record)
            }
        }
        record.transfer?.recordingExpectation?.let { recording ->
            EsvText(stringResource(R.string.save_display_recording,
                saveDurationText(recording.effectiveDurationUs),
                saveResolutionText(recording.actualProfile.width, recording.actualProfile.height)), style = v.captionTextStyle)
            EsvText(stringResource(recordingAudioOutcomeResource(recording.audioOutcome)), style = v.captionTextStyle)
            EsvText(stringResource(recordingStopReasonResource(recording.stopReason)), style = v.captionTextStyle)
        }
        if (record.request.method == TaskMethod.RECORD && record.task.state == TaskState.RUNNING) onRecord?.let { open ->
            EsvCompactPrimaryButton(stringResource(R.string.flow_savetaskscreen_19), onClick = { if (admission()) open() })
        }
        if (saveFailureAdvice(record.task.state, record.request.method, record.error) == null) {
            record.error?.let { EsvText(stringResource(saveFailureTextResource(it)), color = v.colors.error, style = v.captionTextStyle) }
        }
        SaveFailureGuidance(record, runtime, null)
        SaveAuthenticationGuidance(record, runtime, onBrowser, canOpenBrowserForAuthentication)
        SaveAuthenticationOriginGuidance(record, runtime, browser, onBrowser, canOpenBrowserForAuthentication)
        if (record.task.state == TaskState.WAITING_USER) EsvText(if (unresumableRecording)
            stringResource(R.string.final_copy_48)
        else when (record.waitReason) {
            SaveWaitReason.BACKGROUND -> stringResource(R.string.final_copy_49)
            SaveWaitReason.AUTHENTICATION -> stringResource(R.string.final_copy_50)
            SaveWaitReason.NETWORK -> stringResource(if (record.error == SaveError.WIFI_REQUIRED) {
                if (record.request.method == TaskMethod.STREAM && record.transfer == null) R.string.save_wifi_stream_wait else R.string.save_wifi_required
            } else R.string.final_copy_51)
            SaveWaitReason.STORAGE -> stringResource(R.string.final_copy_52)
            else -> stringResource(R.string.final_copy_53)
        }, style = v.captionTextStyle, color = if (unresumableRecording) v.colors.error else v.colors.muted)
        if (record.task.taskId in runtime.pendingCommands) EsvText(stringResource(R.string.flow_savetaskscreen_20), style = v.captionTextStyle)
        Column(verticalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            if (record.task.state == TaskState.WAITING_USER &&
                (record.request.method != TaskMethod.RECORD || record.transfer != null)) EsvCompactPrimaryButton(stringResource(if (record.request.method == TaskMethod.RECORD) R.string.flow_reverify else R.string.flow_resume), onClick = { if (admission()) runtime.resume(record.task.taskId, browser) },
                modifier = Modifier.fillMaxWidth(), enabled = !runtime.draining && record.task.taskId !in runtime.pendingCommands)
            if (!record.task.state.isTerminal) EsvDestructiveButton(stringResource(if (failed) R.string.task_v3_delete else R.string.flow_savetaskscreen_21), onClick = { if (admission()) runtime.cancel(record.task.taskId) },
                modifier = Modifier.fillMaxWidth(), enabled = record.task.taskId !in runtime.pendingCommands)
        }
    }
}

@Composable
fun SaveSelectionDialog(runtime: AndroidSaveRuntime, browser: SystemBrowserHost) {
    val request = runtime.currentSelectionPresentationIdentity ?: return
    if (runtime.backgroundSaveInFlight) return
    if (runtime.preparingStream || runtime.hlsPreparation != null) {
        HlsSelectionDialog(runtime, request)
        return
    }
    if (runtime.selection == null) return
    val v = LocalEsvVisuals.current
    EsvAppDialog(request, { runtime.currentSelectionPresentationIdentity === request }, runtime::dismissSelection,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
            contentAlignment = Alignment.BottomCenter) {
            SaveSelectionPanel(runtime, browser, Modifier.heightIn(max = 680.dp), SaveSelectionPresentation.FLOATING)
        }
    }

}
enum class SaveSelectionPresentation { INLINE, FLOATING }
internal data class SaveSelectionVisuals(val background: Color, val corner: Dp, val padding: Dp)
internal fun saveSelectionVisuals(v: EsvComposeVisuals, presentation: SaveSelectionPresentation) = when (presentation) {
    SaveSelectionPresentation.INLINE -> SaveSelectionVisuals(v.colors.surface, v.cardCorner, v.spacingMedium)
    SaveSelectionPresentation.FLOATING -> SaveSelectionVisuals(v.colors.elevated, v.sheetCorner, v.spacingExtraLarge)
}

@Composable
fun SaveSelectionPanel(runtime: AndroidSaveRuntime, browser: SystemBrowserHost, modifier: Modifier = Modifier,
    presentation: SaveSelectionPresentation = SaveSelectionPresentation.INLINE, onRecord: (() -> Unit)? = null) {
    val v = LocalEsvVisuals.current
    val selection = runtime.selection ?: return
    val admission = LocalPrivateInputAdmission.current
    fun ownsSelection() = admission() && runtime.selection === selection &&
        runtime.currentSelectionPresentationIdentity === selection
    val panel = saveSelectionVisuals(v, presentation)
    Column(modifier.fillMaxWidth().background(panel.background, RoundedCornerShape(panel.corner))
        .verticalScroll(rememberScrollState()).padding(panel.padding), verticalArrangement = Arrangement.spacedBy(v.spacingCompact)) {
        if (presentation == SaveSelectionPresentation.FLOATING) Box(
            Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.size(width = 36.dp, height = 4.dp).background(v.colors.border.copy(alpha = 0.35f), CircleShape))
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            EsvText(stringResource(R.string.flow_savetaskscreen_22), style = esvSubheadingStyle(), modifier = Modifier.weight(1f))
            IconButton(onClick = { if (ownsSelection()) runtime.dismissSelection() },
                modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                Icon(com.easysavevideo.app.ui.EsvGlyphs.close,
                    contentDescription = stringResource(R.string.flow_savetaskscreen_32), tint = v.colors.muted)
            }
        }
        // One line by default; the full candidate and access notes stay one tap away.
        var notesOpen by remember(selection) { mutableStateOf(false) }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            EsvText(stringResource(R.string.save_v2_disclaimer_short), style = v.captionTextStyle, color = v.colors.muted,
                modifier = Modifier.weight(1f))
            TextButton(onClick = { notesOpen = !notesOpen }, modifier = Modifier.heightIn(min = 48.dp),
                contentPadding = PaddingValues(horizontal = v.spacingSmall)) {
                Text(stringResource(if (notesOpen) R.string.save_v2_learn_less else R.string.save_v2_learn_more),
                    style = esvChipStyle(), maxLines = 1)
            }
        }
        if (notesOpen) {
            EsvText(stringResource(R.string.flow_savetaskscreen_23), style = v.captionTextStyle, color = v.colors.muted)
            EsvText(stringResource(R.string.flow_savetaskscreen_24), style = v.captionTextStyle, color = v.colors.muted)
        }
        // PPT 10: one card per detected media; each states its method, Free / Save Pro, and that size is unknown.
        selection.candidates.forEach { candidate ->
            Column(Modifier.fillMaxWidth().border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.cardCorner))
                .background(v.colors.surface, RoundedCornerShape(v.cardCorner)).padding(v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                    Box(Modifier.size(width = 76.dp, height = 46.dp)
                        .background(v.colors.accent.copy(alpha = 0.12f), RoundedCornerShape(v.corner)),
                        contentAlignment = Alignment.Center) {
                        Icon(if (candidate.method == TaskMethod.STREAM) com.easysavevideo.app.ui.EsvGlyphs.link else com.easysavevideo.app.ui.EsvGlyphs.play,
                            contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.accent)
                        candidate.durationMillis?.let { durationMs ->
                            Box(Modifier.align(Alignment.BottomEnd).padding(2.dp)
                                .background(esvDurationPillBg(), RoundedCornerShape(v.corner))
                                .padding(horizontal = v.spacingExtraSmall)) {
                                EsvText(saveDurationText(durationMs * 1000L), style = v.captionTextStyle, color = esvDurationPillFg(), maxLines = 1)
                            }
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(v.spacingExtraSmall)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                            EsvText(pageSaveCandidateLabel(candidate.displayIndices), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold), modifier = Modifier.weight(1f))
                            SaveTierBadge(candidate.method)
                        }
                        EsvText(stringResource(R.string.save_display_candidate,
                            URI(candidate.url.value).host ?: stringResource(R.string.final_copy_54),
                            if (candidate.width != null && candidate.height != null) saveResolutionText(candidate.width, candidate.height)
                                else stringResource(R.string.final_copy_55),
                            candidate.durationMillis?.let { saveSecondsText(it / 1000) } ?: stringResource(R.string.final_copy_56)),
                            style = v.captionTextStyle, color = v.colors.muted)
                        EsvText(stringResource(R.string.save_v2_size_unknown), style = v.captionTextStyle, color = v.colors.muted)
                    }
                }
                EsvCompactPrimaryButton(when {
                    candidate.protected -> stringResource(R.string.final_copy_57)
                    !candidate.supported -> stringResource(R.string.final_copy_58)
                    runtime.isSaveMethodDisabled(candidate.method) -> stringResource(R.string.save_runtime_notice_method_disabled)
                    !runtime.canSave(candidate.method) -> stringResource(R.string.final_copy_59)
                    !runtime.canStartSave(candidate.method) -> stringResource(R.string.save_runtime_notice_save_unavailable)
                    candidate.method == TaskMethod.STREAM -> stringResource(R.string.final_copy_60)
                    else -> stringResource(R.string.final_copy_61)
                },
                    onClick = { if (ownsSelection() && selection.isCurrent()) runtime.choose(candidate, browser) },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = candidate.supported && !candidate.protected && runtime.canStartSave(candidate.method) && ownsSelection() && selection.isCurrent(),
                    icon = if (candidate.method == TaskMethod.DIRECT && candidate.supported && !candidate.protected && runtime.canStartSave(candidate.method)) com.easysavevideo.app.ui.EsvGlyphs.download else null)
            }
        }
        // The destination is chosen by the existing picker after a method starts; this row only says so.
        Row(Modifier.fillMaxWidth()
            .background(v.colors.surface, RoundedCornerShape(v.corner))
            .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
            .padding(v.spacingSmall), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
            Icon(com.easysavevideo.app.ui.EsvGlyphs.library, contentDescription = null, Modifier.size(v.iconSize), tint = v.colors.muted)
            Column(Modifier.weight(1f)) {
                EsvText(stringResource(R.string.save_v2_destination_title), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                EsvText(stringResource(R.string.save_v2_destination_body), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
        EsvText(stringResource(R.string.save_v2_methods_title), style = esvSubheadingStyle())
        listOf(TaskMethod.DIRECT, TaskMethod.STREAM, TaskMethod.RECORD).forEach { method ->
            val available = !runtime.isSaveMethodDisabled(method) && runtime.canSave(method)
            Row(Modifier.fillMaxWidth()
                .background(v.colors.surface, RoundedCornerShape(v.corner))
                .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                .padding(horizontal = v.spacingSmall, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                Box(Modifier.size(32.dp).background(v.colors.accent.copy(alpha = 0.12f), RoundedCornerShape(v.corner)),
                    contentAlignment = Alignment.Center) {
                    Icon(taskMethodGlyph(method), contentDescription = null, Modifier.size(18.dp), tint = v.colors.accent)
                }
                Column(Modifier.weight(1f)) {
                    EsvText(stringResource(when (method) {
                        TaskMethod.DIRECT -> R.string.save_v2_method_direct
                        TaskMethod.STREAM -> R.string.save_v2_method_stream
                        else -> R.string.save_v2_method_record
                    }), style = esvCompactBodyStyle().copy(fontWeight = FontWeight.Medium))
                    EsvText(stringResource(when (method) {
                        TaskMethod.DIRECT -> R.string.save_v2_method_direct_body
                        TaskMethod.STREAM -> R.string.save_v2_method_stream_body
                        else -> R.string.save_v2_method_record_body
                    }), style = v.captionTextStyle, color = v.colors.muted)
                    EsvText(stringResource(when {
                        runtime.isSaveMethodDisabled(method) -> R.string.save_runtime_notice_method_disabled
                        !runtime.canSave(method) && method == TaskMethod.RECORD -> R.string.save_v2_record_pro_required
                        !runtime.canSave(method) -> R.string.final_copy_59
                        else -> R.string.save_v2_available
                    }), style = v.captionTextStyle, color = if (available) v.colors.accent else v.colors.muted)
                }
                SaveTierBadge(method)
            }
            // ③ is never started from here: it opens the existing recording flow (user confirmation, then system grant).
            if (method == TaskMethod.RECORD && onRecord != null) TextButton(onClick = { if (ownsSelection()) { runtime.dismissSelection(); onRecord() } },
                modifier = Modifier.heightIn(min = 48.dp)) { Text(stringResource(R.string.save_v2_open_record), style = esvChipStyle(), maxLines = 1) }
        }
        EsvSecondaryButton(stringResource(R.string.flow_savetaskscreen_32), onClick = { if (ownsSelection()) runtime.dismissSelection() },
            modifier = Modifier.fillMaxWidth())
    }
}

/** PPT 10/34 marking: ① is free; ② and ③ belong to Save Pro. Display only; access checks stay in the runtime. */
@Composable
internal fun SaveTierBadge(method: TaskMethod) {
    val v = LocalEsvVisuals.current
    val free = method == TaskMethod.DIRECT
    Box(Modifier.border(v.borderWidth, v.colors.accent, RoundedCornerShape(v.corner))
        .background(if (free) v.colors.accent else v.colors.surface, RoundedCornerShape(v.corner))
        .padding(horizontal = v.spacingSmall, vertical = v.spacingExtraSmall)) {
        EsvText(stringResource(if (free) R.string.save_v2_free else R.string.save_v2_pro), style = v.captionTextStyle,
            color = if (free) v.colors.onAccent else v.colors.accent, maxLines = 1)
    }
}
@Composable
private fun HlsSelectionDialog(runtime: AndroidSaveRuntime, request: Any) {
    val v = LocalEsvVisuals.current
    val prepared = runtime.hlsPreparation
    EsvAppDialog(request, { runtime.currentSelectionPresentationIdentity === request }, runtime::dismissSelection,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize().padding(horizontal = v.spacingSmall, vertical = v.spacingSmall),
            contentAlignment = Alignment.BottomCenter) {
        val admission = LocalPrivateInputAdmission.current
        fun ownsPreparation() = admission() && runtime.currentSelectionPresentationIdentity === request &&
            runtime.hlsPreparation === prepared
        Column(Modifier.fillMaxWidth().heightIn(max = 680.dp).background(v.colors.elevated, RoundedCornerShape(v.sheetCorner))
            .verticalScroll(rememberScrollState()).padding(v.spacingLarge), verticalArrangement = Arrangement.spacedBy(v.spacingMedium)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(v.spacingSmall)) {
                EsvText(stringResource(R.string.flow_savetaskscreen_26), style = esvSubheadingStyle(), modifier = Modifier.weight(1f))
                IconButton(onClick = { if (ownsPreparation()) runtime.dismissSelection() },
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)) {
                    Icon(com.easysavevideo.app.ui.EsvGlyphs.close,
                        contentDescription = stringResource(R.string.flow_savetaskscreen_32), tint = v.colors.muted)
                }
            }
            EsvText(stringResource(R.string.flow_savetaskscreen_27), style = v.captionTextStyle)
            if (prepared == null) EsvText(stringResource(R.string.flow_savetaskscreen_28))
            else {
                if (runtime.alternativePrepared) EsvText(stringResource(R.string.save_alternative_ready), style = v.captionTextStyle)
                EsvText(stringResource(R.string.save_display_hls_budget, saveSizeText(prepared.bytesTransferred)), style = v.captionTextStyle)
                if (prepared.directMedia) EsvButton(stringResource(R.string.flow_savetaskscreen_30), onClick = { if (ownsPreparation()) runtime.chooseHlsVariant(null) },
                    enabled = ownsPreparation() && runtime.canStartSave(TaskMethod.STREAM))
                prepared.variants.forEach { variant ->
                    val metadata = variant.metadata
                    val width = metadata.width
                    val height = metadata.height
                    val size = if (width != null && height != null) saveResolutionText(width, height)
                        else stringResource(R.string.save_display_resolution_undeclared)
                    EsvButton(stringResource(R.string.save_display_hls_variant,
                        saveIntegerText(variant.index.toLong() + 1), size, saveIntegerText(metadata.bandwidth / 1000)),
                        onClick = { if (ownsPreparation()) runtime.chooseHlsVariant(variant.identity) },
                        enabled = ownsPreparation() && runtime.canStartSave(TaskMethod.STREAM))
                }
            }
            EsvSecondaryButton(stringResource(R.string.flow_savetaskscreen_32), onClick = { if (ownsPreparation()) runtime.dismissSelection() },
                modifier = Modifier.fillMaxWidth())
        }
        }
    }
}

/** Capsule-style tab item aligned with EsvSegmentedTabs while preserving per-tab click contracts. */
@Composable
private fun TaskSegmentTab(label: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val v = LocalEsvVisuals.current
    val innerShape = RoundedCornerShape(v.sheetCorner)
    val bgModifier = if (selected) Modifier.background(v.colors.accent, innerShape) else Modifier
    Box(
        modifier = modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp, horizontal = 2.dp)
                .heightIn(min = 36.dp)
                .clip(innerShape)
                .then(bgModifier)
                .padding(horizontal = v.spacingSmall, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = esvChipStyle().copy(
                    color = if (selected) v.colors.onAccent else v.colors.text,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                ),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
