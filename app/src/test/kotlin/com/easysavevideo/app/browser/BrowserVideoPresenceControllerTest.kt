package com.easysavevideo.app.browser

import org.junit.Assert.*
import org.junit.Test

class BrowserVideoPresenceControllerTest {
    private class Fixture {
        var time = 0L
        data class Work(val due: Long, val action: () -> Unit, var cancelled: Boolean = false)
        val work = mutableListOf<Work>()
        val replies = mutableListOf<(String?) -> Unit>()
        val owners = mutableListOf<Any>()
        var state = BrowserVideoPresence.UNKNOWN
        val controller = BrowserVideoPresenceController({ time }, { delay, action ->
            val item = Work(time + delay, action); work += item
            val cancel: () -> Unit = { item.cancelled = true }; cancel
        }, { target, reply -> owners += target.owner; replies += reply }, { state = it })
        fun advance(amount: Long = 0) {
            val end = time + amount
            while (true) {
                val next = work.filter { !it.cancelled && it.due <= end }.minByOrNull { it.due } ?: break
                work.remove(next); time = next.due; next.action()
            }
            time = end
        }
        fun target() = BrowserVideoPresenceTarget(Any(), BrowserVideoPresenceBudget(), 1, 1, 1)
    }
    @Test fun exactBooleanOnlyNeverConflatesUnknownAndNegative() {
        assertEquals(BrowserVideoPresence.PRESENT, BrowserVideoPresenceController.decode("true"))
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, BrowserVideoPresenceController.decode("false"))
        listOf(null, "null", "\"true\"", " true", "TRUE", "0", "{}", "a".repeat(10000)).forEach {
            assertEquals(BrowserVideoPresence.UNKNOWN, BrowserVideoPresenceController.decode(it))
        }
    }
    @Test fun repeatedUpdatesDoNotScanAndPositiveStopsRetry() {
        val f = Fixture(); val target = f.target()
        repeat(100) { f.controller.update(target) }; f.advance()
        assertEquals(1, f.replies.size); f.replies[0]("true"); f.advance(60000)
        assertEquals(BrowserVideoPresence.PRESENT, f.state); assertEquals(1, f.replies.size)
    }
    @Test fun negativeGetsOnlyOneDelayedRecheck() {
        val f = Fixture(); f.controller.update(f.target()); f.advance(); f.replies[0]("false")
        f.advance(1499); assertEquals(1, f.replies.size)
        f.advance(1); assertEquals(2, f.replies.size); f.replies[1]("false"); f.advance(60000)
        assertEquals(2, f.replies.size); assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)
    }
    @Test fun timeoutLateAndDuplicateRepliesCannotOverwriteNewResult() {
        val f = Fixture(); f.controller.update(f.target()); f.advance(); f.advance(1500)
        assertEquals(2, f.replies.size)
        f.replies[0]("true"); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.replies[1]("false"); f.replies[1]("true")
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)
    }
    @Test fun hiddenBackgroundOrDisabledCancelsAllScheduledWork() {
        val f = Fixture(); f.controller.update(f.target()); f.advance(); f.controller.update(null)
        f.replies[0]("true"); f.advance(60000)
        assertEquals(1, f.replies.size); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
    }
    @Test fun switchAwayAndBackCannotReuseOldCallbackOrRefundBudget() {
        val f = Fixture(); val target = f.target(); f.controller.update(target); f.advance()
        f.controller.update(null); f.controller.update(target.copy(interaction = 2)); f.advance(1500)
        f.replies[0]("true"); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.replies[1]("false"); f.controller.update(null); f.controller.update(target.copy(interaction = 3)); f.advance(60000)
        assertEquals(2, f.replies.size); assertEquals(2, target.document.attempts)
    }
    // V2 acceptance: returning from the task page to the same document keeps its delivered PRESENT answer.
    @Test fun returningToTheSameObservedDocumentKeepsPresentWithoutANewEvaluation() {
        val f = Fixture(); val target = f.target(); f.controller.update(target); f.advance(); f.replies[0]("true")
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        f.controller.update(null); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.controller.update(target.copy(interaction = 2)); f.advance(60000)
        assertEquals(BrowserVideoPresence.PRESENT, f.state); assertEquals(1, f.replies.size); assertEquals(1, target.document.attempts)
        // A new navigation of that document is a different view and must be evaluated again.
        f.controller.update(null); f.controller.update(target.copy(navigation = 2)); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.advance(60000); assertEquals(2, f.replies.size)
    }
    @Test fun eachNavigationIdentityInvalidatesLateCallback() {
        listOf<(BrowserVideoPresenceTarget) -> BrowserVideoPresenceTarget>(
            { it.copy(owner = Any()) }, { it.copy(document = BrowserVideoPresenceBudget()) },
            { it.copy(epoch = 2) }, { it.copy(interaction = 2) }, { it.copy(navigation = 2) },
        ).forEach { replace ->
            val f = Fixture(); val target = f.target(); f.controller.update(target); f.advance()
            f.controller.update(replace(target)); f.replies[0]("true")
            assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        }
    }
    @Test fun sameDocumentHistoryDoesNotRefundAttempts() {
        val f = Fixture(); val target = f.target(); f.controller.update(target); f.advance(); f.replies[0]("false")
        f.controller.update(target.copy(navigation = 2)); f.advance(1500); f.replies[1]("false")
        f.controller.update(target.copy(navigation = 3)); f.advance(60000)
        assertEquals(2, f.replies.size)
    }
    @Test fun globalBudgetSurvivesNewDocumentsAndHasNoEndlessRetry() {
        val f = Fixture()
        repeat(10) { f.controller.update(f.target()); f.advance(1500); f.replies.lastOrNull()?.invoke("true") }
        assertEquals(8, f.replies.size); f.advance(60000); assertEquals(8, f.replies.size)
        f.controller.update(f.target()); f.advance(); assertEquals(9, f.replies.size)
    }
    @Test fun closeCancelsAndCannotRestart() {
        val f = Fixture(); f.controller.update(f.target()); f.advance(); f.controller.close()
        f.replies[0]("true"); f.controller.update(f.target()); f.advance(60000)
        assertEquals(1, f.replies.size); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
    }
    @Test fun retiringBeforeInitialDispatchExecutesNothing() {
        val f = Fixture(); f.controller.update(f.target()); f.controller.update(null); f.advance(60000)
        assertTrue(f.replies.isEmpty())
    }
    @Test fun evaluationExceptionIsUnknownAndStillBounded() {
        var count = 0; val f = Fixture()
        val controller = BrowserVideoPresenceController({ f.time }, { delay, action ->
            val item = Fixture.Work(f.time + delay, action); f.work += item
            val cancel: () -> Unit = { item.cancelled = true }; cancel
        }, { _, _ -> count++; throw IllegalStateException() }, { f.state = it })
        controller.update(f.target()); f.advance(60000)
        assertEquals(2, count); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
    }
    @Test fun rateBudgetIsRollingAcrossThirtySecondBoundary() {
        val f = Fixture()
        f.controller.update(f.target()); f.advance(); f.replies.last()("true")
        f.advance(18000)
        repeat(7) { f.advance(1500); f.controller.update(f.target()); f.advance(); f.replies.last()("true") }
        assertEquals(8, f.replies.size)
        // The first attempt aged out at 30_000ms, while the seven recent attempts still consume their slots.
        f.advance(1500); f.controller.update(f.target()); f.advance(); f.replies.last()("true")
        assertEquals(9, f.replies.size)
        f.controller.update(f.target()); f.advance(1500)
        assertEquals(9, f.replies.size)
    }

    @Test fun pauseResumeSameTargetStillRejectsOldGeneration() {
        val f = Fixture(); val target = f.target(); f.controller.update(target); f.advance()
        f.controller.update(null); f.controller.update(target); f.advance(1500)
        assertEquals(2, f.replies.size)
        f.replies[0]("true"); assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.replies[1]("false"); assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)
        assertEquals(2, target.document.attempts)
    }

    @Test fun budgetsIncreasedToFourPerDocumentAndEightPerWindow() {
        assertEquals(4, BrowserVideoPresenceController.MAX_PER_DOCUMENT)
        assertEquals(8, BrowserVideoPresenceController.MAX_PER_WINDOW)
    }

    @Test fun userInteractionRechecksOnceWithinRateAndDocumentBudget() {
        val f = Fixture()
        val target = f.target()
        f.controller.update(target); f.advance(); f.replies[0]("false")
        f.advance(1500); f.replies[1]("false")
        f.advance(60000)
        assertEquals(2, f.replies.size)
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)

        // Rapid interactions coalesce and respect MIN_INTERVAL_MILLIS.
        f.controller.notifyUserInteraction(target)
        f.controller.notifyUserInteraction(target)
        f.advance()
        assertEquals(3, f.replies.size)
        f.replies[2]("false")
        f.advance(60000)
        // Does not endlessly poll after interaction re-check.
        assertEquals(3, f.replies.size)

        // Next interaction after cooldown runs immediately and promotes PRESENT.
        f.controller.notifyUserInteraction(target)
        f.advance()
        assertEquals(4, f.replies.size)
        f.replies[3]("true")
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        assertEquals(4, target.document.attempts)

        // Budget exhausted at MAX_PER_DOCUMENT = 4; switching away and back does not refund.
        f.controller.update(null)
        f.controller.update(target.copy(interaction = 2))
        f.advance(60000)
        assertEquals(4, f.replies.size)
    }

    @Test fun userInteractionStopsAtMaxPerDocumentEvenWhenStillNotObserved() {
        val f = Fixture()
        val target = f.target()
        f.controller.update(target); f.advance(); f.replies[0]("false")
        f.advance(1500); f.replies[1]("false")
        f.advance(1500); f.controller.notifyUserInteraction(target); f.advance(); f.replies[2]("false")
        f.advance(1500); f.controller.notifyUserInteraction(target); f.advance(); f.replies[3]("false")
        f.advance(5000); f.controller.notifyUserInteraction(target); f.advance(60000)
        assertEquals(4, f.replies.size)
        assertEquals(4, target.document.attempts)
    }

    @Test fun userInteractionIgnoredWhenHiddenClosedOrAlreadyPresent() {
        val f = Fixture()
        val target = f.target()
        f.controller.notifyUserInteraction(null)
        f.controller.notifyUserInteraction(target)
        f.advance(60000)
        assertTrue(f.replies.isEmpty())

        f.controller.update(target); f.advance(); f.replies[0]("true")
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        f.advance(5000); f.controller.notifyUserInteraction(target); f.advance(60000)
        assertEquals(1, f.replies.size)

        f.controller.close()
        f.controller.notifyUserInteraction(f.target()); f.advance(60000)
        assertEquals(1, f.replies.size)
    }

    @Test fun userInteractionRespectsMinIntervalAfterRecentAttempt() {
        val f = Fixture()
        val target = f.target()
        f.controller.update(target); f.advance(); f.replies[0]("false")
        f.advance(1500); f.replies[1]("false")
        f.advance(500)
        f.controller.notifyUserInteraction(target)
        f.advance(999)
        assertEquals(2, f.replies.size)
        f.advance(1)
        assertEquals(3, f.replies.size)
    }

    @Test fun passiveCuePromotionUpdatesNotObservedAndUnknownStopsTimersAndRetainsDocumentPresence() {
        val f = Fixture()
        val target = f.target()
        f.controller.update(target); f.advance(); f.replies[0]("false")
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)

        // Passive cue promotes active document to PRESENT and cancels scheduled retry timer.
        f.controller.notifyPassiveCuePresent(target)
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        f.advance(60_000)
        assertEquals(1, f.replies.size)

        // Switching to another tab and back retains observedPresent without scanning again.
        val other = f.target()
        f.controller.update(other); f.advance(); f.replies[1]("false")
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)
        f.controller.update(target); f.advance(60_000)
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        assertEquals(2, f.replies.size)

        // Late negative JS response for a promoted UNKNOWN target is ignored.
        val unknownTarget = f.target()
        f.controller.update(unknownTarget); f.advance()
        assertEquals(3, f.replies.size)
        f.controller.notifyPassiveCuePresent(unknownTarget)
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
        f.replies[2]("false")
        assertEquals(BrowserVideoPresence.PRESENT, f.state)
    }

    @Test fun passiveCueRejectionForNullClosedOrMismatchedTarget() {
        val f = Fixture()
        val target = f.target()
        f.controller.update(target); f.advance(); f.replies[0]("false")
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)

        f.controller.notifyPassiveCuePresent(null)
        f.controller.notifyPassiveCuePresent(BrowserVideoPresenceTarget(Any(), target.document, target.epoch, target.navigation, 1L))
        f.controller.notifyPassiveCuePresent(BrowserVideoPresenceTarget(target.owner, BrowserVideoPresenceBudget(), target.epoch, target.navigation, 1L))
        f.controller.notifyPassiveCuePresent(BrowserVideoPresenceTarget(target.owner, target.document, target.epoch + 1, target.interaction, target.navigation))
        f.controller.notifyPassiveCuePresent(BrowserVideoPresenceTarget(target.owner, target.document, target.epoch, target.interaction, target.navigation + 1))
        assertEquals(BrowserVideoPresence.NOT_OBSERVED, f.state)
        assertNull(target.document.observedPresent)

        f.controller.close()
        assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        f.controller.notifyPassiveCuePresent(target)
        assertEquals(BrowserVideoPresence.UNKNOWN, f.state)
        assertNull(target.document.observedPresent)
    }
}
