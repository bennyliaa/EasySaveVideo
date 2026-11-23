package com.easysavevideo.app.discovery

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiscoveryOsPowerRefreshOnSearchTest {
    private val appMainDir = listOf(
        File("src/main/kotlin/com/easysavevideo/app"),
        File("app/src/main/kotlin/com/easysavevideo/app"),
    ).first { it.isDirectory }

    private fun freshSnapshot() = DiscoveryOsPowerSnapshot(
        state = OsObservationState.OBSERVING,
        battery = OsSignalAge.FRESH,
        saver = OsSignalAge.FRESH,
        thermal = OsSignalAge.FRESH,
        network = OsSignalAge.FRESH,
    )

    @Test fun staleOsSignalsReturnsFalseUnlessObservingWithNonFreshChannel() {
        val fresh = freshSnapshot()
        assertFalse(hasStaleOsSignals(fresh))
        for (state in listOf(OsObservationState.STOPPED, OsObservationState.CLOSED, OsObservationState.UNAVAILABLE)) {
            assertFalse(hasStaleOsSignals(DiscoveryOsPowerSnapshot(state = state)))
            assertFalse(hasStaleOsSignals(fresh.copy(state = state)))
        }
        for (age in listOf(OsSignalAge.EXPIRED, OsSignalAge.UNKNOWN)) {
            assertTrue(hasStaleOsSignals(fresh.copy(battery = age)))
            assertTrue(hasStaleOsSignals(fresh.copy(saver = age)))
            assertTrue(hasStaleOsSignals(fresh.copy(thermal = age)))
            assertTrue(hasStaleOsSignals(fresh.copy(network = age)))
        }
    }

    @Test fun explicitUserDemandPathsRefreshExpiredOsSignalsBeforeStartingCoordinatorWork() {
        val controller = File(appMainDir, "discovery/AndroidDiscoveryController.kt").readText()
        val submitFilter = controller.substringAfter("fun submitFilterDraft(").substringBefore("private fun configurationCurrent(")
        val search = controller.substringAfter("fun search(").substringBefore("fun updateSort(")
        val movePage = controller.substringAfter("fun movePage(").substringBefore("fun showMaterializedPage(")
        val retry = controller.substringAfter("fun retry()").substringBefore("fun refreshHistoryStatistics(")

        for (body in listOf(submitFilter, search, movePage, retry)) {
            assertTrue(body.contains("ensureFreshOsSignalsForExplicitDemand(c)"))
        }
        assertTrue(submitFilter.indexOf("ensureFreshOsSignalsForExplicitDemand(c)") < submitFilter.indexOf("c.start("))
        assertTrue(search.indexOf("ensureFreshOsSignalsForExplicitDemand(c)") < search.indexOf("coordinator?.start("))
        assertTrue(movePage.indexOf("ensureFreshOsSignalsForExplicitDemand(c)") < movePage.indexOf("DiscoveryPagerPolicy.canAdvance("))
        assertTrue(retry.indexOf("ensureFreshOsSignalsForExplicitDemand(c)") < retry.indexOf("c.requestMore()"))
    }

    @Test fun pausedDiscoveryBodyExposesDirectSystemSignalRefreshAction() {
        val screen = File(appMainDir, "ui/DiscoveryScreen.kt").readText()
        val emptyBody = screen.substringAfter("} else if (bodyState != DiscoveryBodyState.CONTENT)")
            .substringBefore("if (bodyState in DISCOVERY_EMPTY_RESULT_STATES) DiscoveryEmptyTips()")
        assertTrue(emptyBody.contains("bodyState == DiscoveryBodyState.SUSPENDED"))
        assertTrue(emptyBody.contains("stringResource(R.string.finite_power_refresh)"))
        assertTrue(emptyBody.contains("controller::refreshSystemSignals"))
    }

    @Test fun emptyPeriodicSaveScanProbesReadOnlyAndControllerAppliesLifecycleAtomically() {
        val saveRuntime = File(appMainDir, "save/AndroidSaveRuntime.kt").readText()
        val publishBody = saveRuntime.substringAfter("private fun publishRecords(scheduleExpiry:")
            .substringBefore("private fun resourcesDraining()")
        assertTrue(publishBody.contains("if (coordinator.hasTerminalCleanupDue())"))
        val probeIndex = publishBody.indexOf("if (coordinator.hasTerminalCleanupDue())")
        val sweepIndex = publishBody.indexOf("coordinator.sweepTerminalCleanup(")
        assertTrue(probeIndex >= 0 && sweepIndex > probeIndex)

        val controller = File(appMainDir, "discovery/AndroidDiscoveryController.kt").readText()
        val applyBody = controller.substringAfter("private fun applyLifecycle(").substringBefore("fun setVisibility(")
        assertTrue(applyBody.contains("c.setLifecycle("))

        val screen = File(appMainDir, "ui/DiscoveryScreen.kt").readText()
        val tabs = screen.substringAfter("if (state.pendingCandidates.isNotEmpty()) EsvSegmentedTabs(").substringBefore("BoxWithConstraints(")
        assertTrue(tabs.contains("selectedIndex = if (bodyState == DiscoveryBodyState.PENDING_CANDIDATES) 1 else 0"))
    }
}
