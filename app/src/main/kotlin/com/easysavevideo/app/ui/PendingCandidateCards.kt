package com.easysavevideo.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.easysavevideo.app.R
import com.easysavevideo.app.theme.*
import com.easysavevideo.discovery.PendingVideoCandidate
import com.easysavevideo.discovery.SourceAdmissionStatus

/** Optional footer slot supplied by DiscoveryScreen without altering [PendingCandidateCards]'s call signature. */
internal val LocalPendingCandidateFooter = staticCompositionLocalOf<@Composable () -> Unit> { {} }

/** Optional hoisted grid scroll state supplied by DiscoveryScreen without changing [PendingCandidateCards]'s signature. */
internal val LocalPendingCandidateGridState = staticCompositionLocalOf<LazyGridState?> { null }

/** Visual placeholder cards without any network fetch: no image, page, media, or metadata request occurs here. */
@OptIn(ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun PendingCandidateCards(candidates: List<PendingVideoCandidate>, columns: Int,
    admission: Map<String, SourceAdmissionStatus> = emptyMap(),
    onEvaluate: ((PendingVideoCandidate) -> Unit)? = null,
    onVerify: (PendingVideoCandidate) -> Unit,
    onLongClick: ((PendingVideoCandidate) -> Unit)? = null,
    onOpen: (PendingVideoCandidate) -> Unit) {
    val v = LocalEsvVisuals.current
    val footer = LocalPendingCandidateFooter.current
    val hoistedGridState = LocalPendingCandidateGridState.current
    val descLineSp = if (v.captionTextStyle.lineHeight.isSp) v.captionTextStyle.lineHeight.value else 16f
    val maxDescHeight = (descLineSp * LocalDensity.current.fontScale * 2.2f).dp
    val gridContent: LazyGridScope.() -> Unit = {
        item(key = "pending-notice", span = { GridItemSpan(maxLineSpan) }) {
            Column(
                Modifier.fillMaxWidth()
                    .background(v.colors.elevated, RoundedCornerShape(v.corner))
                    .border(v.borderWidth, esvCardBorderColor(), RoundedCornerShape(v.corner))
                    .padding(horizontal = v.spacingCompact, vertical = v.spacingSmall),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                EsvText(stringResource(R.string.discovery_pending_notice_candidates), style = v.captionTextStyle, color = v.colors.error)
                EsvText(stringResource(R.string.discovery_pending_notice_scope), style = v.captionTextStyle, color = v.colors.muted)
                EsvText(stringResource(R.string.discovery_pending_cues_scope_summary), style = v.captionTextStyle, color = v.colors.muted)
            }
        }
        items(candidates, key = { "pending-${it.candidateId}" }) { candidate ->
            val cardShape = RoundedCornerShape(v.cardCorner)
            val topShape = RoundedCornerShape(topStart = v.cardCorner, topEnd = v.cardCorner)
            val skyBrush = Brush.verticalGradient(listOf(v.colors.surface, v.colors.accent.copy(alpha = 0.16f)))
            val waveBack = v.colors.accent.copy(alpha = 0.08f)
            val waveFront = v.colors.accent.copy(alpha = 0.14f)
            val longClickLabel = stringResource(R.string.discovery_blacklist_long_press_label)
            Column(
                Modifier.fillMaxWidth()
                    .clip(cardShape)
                    .border(v.borderWidth, esvCardBorderColor(), cardShape)
                    .background(v.colors.surface, cardShape)
                    .combinedClickable(
                        onClick = { onOpen(candidate) },
                        onLongClick = onLongClick?.let { handler -> { handler(candidate) } },
                        onClickLabel = stringResource(R.string.discovery_pending_open),
                        onLongClickLabel = if (onLongClick != null) longClickLabel else null,
                        role = Role.Button,
                    ),
            ) {
                // Static 16:9 coastal placeholder backed exclusively by SkinKit tokens (zero network requests).
                Box(
                    Modifier.fillMaxWidth()
                        .aspectRatio(16f / 9f)
                        .clip(topShape)
                        .background(skyBrush, topShape),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.matchParentSize()) {
                        val w = size.width
                        val h = size.height
                        val back = Path().apply {
                            moveTo(0f, h * 0.56f)
                            cubicTo(w * 0.30f, h * 0.38f, w * 0.64f, h * 0.72f, w, h * 0.48f)
                            lineTo(w, h)
                            lineTo(0f, h)
                            close()
                        }
                        drawPath(back, color = waveBack)
                        val front = Path().apply {
                            moveTo(0f, h * 0.74f)
                            cubicTo(w * 0.35f, h * 0.86f, w * 0.70f, h * 0.62f, w, h * 0.72f)
                            lineTo(w, h)
                            lineTo(0f, h)
                            close()
                        }
                        drawPath(front, color = waveFront)
                    }
                    Box(
                        Modifier.size(34.dp).background(v.colors.surface.copy(alpha = 0.80f), CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(EsvGlyphs.link, contentDescription = null, modifier = Modifier.size(18.dp), tint = v.colors.accent)
                    }
                    Box(
                        Modifier.align(Alignment.TopStart)
                            .padding(6.dp)
                            .background(v.colors.surface.copy(alpha = 0.92f), RoundedCornerShape(v.sheetCorner))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    ) {
                        EsvText(stringResource(R.string.discovery_pending_badge), style = v.captionTextStyle, color = v.colors.error, maxLines = 1)
                    }
                    DiscoveryDurationBadge(Modifier.align(Alignment.BottomEnd)) {
                        EsvText(stringResource(R.string.flow_duration_unknown), style = v.captionTextStyle, color = esvDurationPillFg(), maxLines = 1)
                    }
                }
                val microStyle = v.captionTextStyle.copy(
                    fontSize = v.captionTextStyle.fontSize * 0.88f,
                    lineHeight = v.captionTextStyle.lineHeight * 0.86f,
                )
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    EsvText(
                        candidate.sourceReported?.sourceName ?: stringResource(R.string.discovery_pending_site_unknown),
                        style = v.captionTextStyle,
                        color = v.colors.muted,
                        maxLines = 1,
                    )
                    EsvText(
                        candidate.sourceReported?.title ?: stringResource(R.string.flow_title_unknown),
                        style = esvCompactBodyStyle().copy(fontWeight = FontWeight.SemiBold),
                        maxLines = 2,
                    )
                    Box(Modifier.fillMaxWidth().heightIn(max = maxDescHeight).clipToBounds()) {
                        candidate.sourceReported?.description?.take(320)?.let { EsvText(it, style = v.captionTextStyle) }
                    }
                    Column(
                        Modifier.fillMaxWidth()
                            .background(v.colors.elevated, RoundedCornerShape(v.corner))
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(1.dp),
                    ) {
                        EsvText(stringResource(R.string.discovery_pending_sources, candidate.provenance.sorted().joinToString()), style = microStyle, color = v.colors.muted, maxLines = 1)
                        EsvText(stringResource(R.string.discovery_pending_unverified_metadata), style = microStyle, color = v.colors.muted, maxLines = 1)
                        EsvText(stringResource(R.string.discovery_pending_admission_notice), style = microStyle, color = v.colors.muted, maxLines = 1)
                        EsvText(stringResource(R.string.discovery_copy_5,
                            stringResource(discoverySourceAdmissionLabel(admission[candidate.candidateId] ?: SourceAdmissionStatus.UNCONFIGURED))), style = microStyle, color = v.colors.muted, maxLines = 1)
                        candidate.verification?.let { summary ->
                            EsvText(stringResource(R.string.discovery_copy_6,
                                stringResource(discoveryVerificationOutcomeLabel(summary.outcome)),
                                stringResource(discoveryVerificationEvidenceLabel(summary.evidence))), style = microStyle, color = v.colors.muted, maxLines = 2)
                        }
                        candidate.reason?.let { reason ->
                            EsvText(
                                stringResource(pendingCandidateReasonLabel(reason)),
                                style = microStyle,
                                color = if (pendingCandidateReasonIsWarning(reason)) v.colors.error else v.colors.muted,
                            )
                        }
                        val cue = candidate.cue
                        val durationParts = if (cue.hasDurationHint) {
                            pendingReportedDurationParts(candidate.sourceReported?.reportedDurationMs)
                        } else {
                            null
                        }
                        if (cue.keywordMatched || cue.hasVideoUrlHint || cue.hasDurationHint || cue.hasThumbnailHint) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(v.spacingExtraSmall),
                                verticalArrangement = Arrangement.spacedBy(1.dp),
                            ) {
                                EsvText(stringResource(R.string.discovery_pending_cues_header), style = microStyle, color = v.colors.muted)
                                if (cue.keywordMatched) {
                                    EsvText(stringResource(R.string.discovery_pending_cue_keyword_matched), style = microStyle, color = v.colors.accent)
                                }
                                if (cue.hasVideoUrlHint) {
                                    EsvText(stringResource(R.string.discovery_pending_cue_video_url), style = microStyle, color = v.colors.muted)
                                }
                                if (cue.hasDurationHint) {
                                    val durationText = when {
                                        durationParts == null -> stringResource(R.string.discovery_pending_cue_duration)
                                        durationParts.first > 0L -> stringResource(
                                            R.string.discovery_pending_cue_duration_hms,
                                            durationParts.first,
                                            durationParts.second,
                                            durationParts.third,
                                        )
                                        else -> stringResource(
                                            R.string.discovery_pending_cue_duration_ms,
                                            durationParts.second,
                                            durationParts.third,
                                        )
                                    }
                                    EsvText(durationText, style = microStyle, color = v.colors.muted)
                                }
                                if (cue.hasThumbnailHint) {
                                    EsvText(stringResource(R.string.discovery_pending_cue_thumbnail), style = microStyle, color = v.colors.muted)
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextButton(
                            onClick = { onVerify(candidate) }, enabled = !candidate.verificationActive && candidate.verification == null,
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                        ) {
                            Text(
                                stringResource(pendingVerificationActionLabel(candidate.verificationActive, candidate.verification != null)),
                                style = microStyle,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (com.easysavevideo.app.BuildConfig.DEBUG && onEvaluate != null) {
                            TextButton(
                                onClick = { onEvaluate(candidate) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    stringResource(R.string.evaluation_open),
                                    style = microStyle,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
        item(key = "pending-footer", span = { GridItemSpan(maxLineSpan) }) {
            footer()
        }
    }
    if (hoistedGridState != null) {
        LazyVerticalGrid(
            GridCells.Fixed(columns),
            state = hoistedGridState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = v.spacingSmall),
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            content = gridContent,
        )
    } else {
        LazyVerticalGrid(
            GridCells.Fixed(columns),
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = v.spacingSmall),
            horizontalArrangement = Arrangement.spacedBy(v.spacingSmall),
            verticalArrangement = Arrangement.spacedBy(v.spacingSmall),
            content = gridContent,
        )
    }
}
