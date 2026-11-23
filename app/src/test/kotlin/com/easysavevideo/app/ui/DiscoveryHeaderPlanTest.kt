package com.easysavevideo.app.ui

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Discover header plan B + C (manager-approved 2026-11-07): notices move to the results; large text collapses. */
class DiscoveryHeaderPlanTest {
    private val app = listOf(File("src"), File("app/src")).first { it.isDirectory }
    private val screen by lazy { File(app, "main/kotlin/com/easysavevideo/app/ui/DiscoveryScreen.kt").readText() }

    @Test fun headerCollapsesOnlyForMeasuredOverflowAfterAnAppliedSearch() {
        val m = ::discoveryHeaderMode
        assertEquals(DiscoveryHeaderMode.FULL, m(null, 240f, true, false, false))
        assertEquals(DiscoveryHeaderMode.FULL, m(200f, 240f, true, false, false))
        assertEquals(DiscoveryHeaderMode.FULL, m(240f, 240f, true, false, false)) // boundary: fits exactly
        assertEquals(DiscoveryHeaderMode.COLLAPSED, m(240.5f, 240f, true, false, false))
        assertEquals(DiscoveryHeaderMode.EXPANDED, m(400f, 240f, true, false, true))
        // A new tab or no applied query always shows the inputs, so first use can type.
        assertEquals(DiscoveryHeaderMode.FULL, m(400f, 240f, true, true, false))
        assertEquals(DiscoveryHeaderMode.FULL, m(400f, 240f, false, false, false))
        assertEquals(DiscoveryHeaderMode.FULL, m(Float.NaN, 240f, true, false, false))
        assertEquals(DiscoveryHeaderMode.FULL, m(400f, Float.POSITIVE_INFINITY, true, false, false))
    }

    @Test fun readingPositionsStayResultRelativeAroundTheLeadingStatusItem() {
        assertEquals(1, DISCOVERY_STATUS_LEADING_ITEMS)
        assertEquals(0 to 0, discoveryGridRestoreTarget(0, 0, 1)) // top shows the status area again
        assertEquals(1 to 30, discoveryGridRestoreTarget(0, 30, 1))
        assertEquals(6 to 12, discoveryGridRestoreTarget(5, 12, 1))
        assertEquals(0 to 0, discoveryGridResultPosition(0, 40, 1)) // status first visible = top of results
        assertEquals(0 to 7, discoveryGridResultPosition(1, 7, 1))
        assertEquals(4 to 9, discoveryGridResultPosition(5, 9, 1))
        assertEquals(5 to 12, discoveryGridRestoreTarget(5, 12, 0))
        assertEquals(5 to 12, discoveryGridResultPosition(5, 12, 0))
        for (index in 0..20) for (offset in listOf(0, 1, 50)) {
            val (grid, gridOffset) = discoveryGridRestoreTarget(index, offset, 1)
            assertEquals(index to offset, discoveryGridResultPosition(grid, gridOffset, 1))
        }
    }

    @Test fun headerInputsContainNoNoticesAndTheStatusAreaHoldsThemAll() {
        val header = screen.substringAfter("if (headerMode != DiscoveryHeaderMode.COLLAPSED) {")
            .substringBefore("if (headerMode == DiscoveryHeaderMode.COLLAPSED)")
        val status = screen.substringAfter("val statusArea: @Composable (Int?) -> Unit = { columns ->")
            .substringBefore("EsvBackdrop(Modifier.fillMaxSize())")
        val notices = listOf("R.string.flow_discoveryscreen_6", "R.string.discovery_copy_0", "R.string.flow_discoveryscreen_7",
            "R.string.discovery_copy_1", "R.string.discovery_copy_2", "R.string.discovery_copy_3", "R.string.discovery_copy_4",
            "noticeText(it, presentationCopy)", "R.string.discovery_open_unavailable", "R.string.flow_discoveryscreen_9",
            "statusText(state.status", "R.string.flow_discoveryscreen_8", "R.string.discovery_copy_5", "R.string.discovery_copy_6",
            "R.string.discovery_grid_adapted")
        for (notice in notices) {
            assertFalse("header still has $notice", header.contains(notice))
            assertTrue("status area lacks $notice", status.contains(notice))
        }
        // The demo notice keeps its error colour; order is unchanged (search state, demo, ..., details, columns).
        assertTrue(status.contains("stringResource(R.string.flow_discoveryscreen_7), color = v.colors.error"))
        val order = notices.map { status.indexOf(it) }
        assertEquals(order.sorted(), order)
        // Input-bound draft errors and the status toggle stay with the inputs.
        assertTrue(header.contains("validation.error?.let"))
        assertTrue(header.contains("if (!newTab && paneLayout.split) statusToggle()"))
        assertEquals(1, Regex(Regex.escape("R.string.discovery_grid_adapted")).findAll(screen).count())
    }

    @Test fun statusAreaLeadsEveryResultsBody() {
        val grid = screen.substringAfter("LazyVerticalGrid(GridCells.Fixed(columns), state = grid")
        val first = grid.substringBefore("items(state.results, key = { it.resultId })")
        assertTrue(first.contains("item(key = DISCOVERY_STATUS_ITEM_KEY, span = { GridItemSpan(maxLineSpan) }) { statusArea(columns) }"))
        val pending = screen.substringAfter("if (bodyState == DiscoveryBodyState.PENDING_CANDIDATES) {").substringBefore("PendingCandidateCards(")
        assertTrue(pending.contains("statusArea(columns)"))
        assertTrue(screen.substringBefore("// PPT 6: quick entries").trimEnd().endsWith("statusArea(null)"))
        assertEquals(4, Regex("""statusArea\((columns|null)\)""").findAll(screen).count())
        val emptyBody = screen.substringAfter("// Empty/ended bodies: the status area comes before the empty-state card.")
        assertTrue(emptyBody.trimStart().startsWith("statusArea(null)"))
        assertTrue(screen.contains("leadingItems = DISCOVERY_STATUS_LEADING_ITEMS,"))
        assertTrue(screen.contains(".filter { it != DISCOVERY_STATUS_ITEM_KEY }"))
    }

    @Test fun collapsedHeaderIsAtLeast48dpWithALiveRegionAndPairedCopy() {
        val parts = File(app, "main/kotlin/com/easysavevideo/app/ui/DiscoveryHeaderMode.kt").readText()
        assertTrue(parts.contains("heightIn(min = 48.dp)"))
        assertTrue(parts.contains("liveRegion = LiveRegionMode.Polite"))
        assertTrue(parts.contains("stringResource(R.string.discovery_header_edit_description, appliedQuery)"))
        assertFalse(parts.contains("Log."))
        assertTrue(screen.contains("measuredInputHeight by remember(density.fontScale, maxWidth)"))
        assertTrue(screen.contains("recentQueries.record(draft.query); headerExpandedFor = null"))
        for (locale in listOf("values", "values-zh-rCN")) {
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File(app, "main/res/$locale/discovery_header.xml")).getElementsByTagName("string")
            val keys = (0 until nodes.length).associate { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
            assertEquals(setOf("discovery_header_edit", "discovery_header_edit_description", "discovery_header_collapse"), keys.keys)
            assertTrue(keys.getValue("discovery_header_edit_description").contains("%1\$s"))
        }
    }

    @Test fun imeInsetDoesNotShrinkHeaderMeasurementOrCollapseFocusedInputs() {
        assertTrue(screen.contains("BoxWithConstraints(Modifier.fillMaxSize()) {"))
        assertFalse(screen.contains("BoxWithConstraints(Modifier.fillMaxSize().imePadding())"))
        assertTrue(screen.contains("Row(Modifier.fillMaxSize().imePadding().padding(horizontal = if (paneLayout.split) v.spacingMedium else v.spacingCompact, vertical = v.spacingSmall)"))
        assertTrue(screen.contains("onFocusChanged { headerInputFocused = it.hasFocus }"))
        assertTrue(screen.contains("|| headerInputFocused"))
    }

    @Test fun pendingCandidateTabsSitOutsideBoundedScrollableHeader() {
        val headerScrollSection = screen.substringAfter("heightIn(max = headerCap).verticalScroll(headerScroll)")
            .substringBefore("if (state.pendingCandidates.isNotEmpty())")
        assertTrue(headerScrollSection.contains("R.string.discovery_header_collapse"))
        val afterCollapse = headerScrollSection.substringAfter("R.string.discovery_header_collapse")
        assertTrue(afterCollapse.contains('}'))
        assertTrue(afterCollapse.substringAfter('}').contains('}'))
        val between = screen.substringAfter("if (state.pendingCandidates.isNotEmpty())")
            .substringBefore("BoxWithConstraints(Modifier.weight(1f).fillMaxWidth())")
        assertTrue(between.contains("EsvSegmentedTabs("))
    }
}
