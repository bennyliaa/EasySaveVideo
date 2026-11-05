package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.SavePhase
import org.junit.Assert.*
import org.junit.Test

/** PPT 12/13: stages and progress come only from repository state; nothing is inferred as success. */
class TaskStagePresentationTest {
    private fun statuses(state: TaskState, phase: SavePhase? = null, prepared: Boolean = false) =
        taskStages(state, phase, prepared).map { it.second }
    private val P = TaskStageStatus.PENDING; private val A = TaskStageStatus.ACTIVE; private val W = TaskStageStatus.WAITING
    private val D = TaskStageStatus.DONE; private val F = TaskStageStatus.FAILED; private val C = TaskStageStatus.CANCELLED

    @Test fun onlySucceededCompletesEveryStage() {
        assertEquals(listOf(D, D, D), statuses(TaskState.SUCCEEDED))
        for (state in TaskState.entries.filter { it != TaskState.SUCCEEDED })
            for (phase in listOf(null) + SavePhase.entries) for (prepared in listOf(false, true))
                assertNotEquals("$state $phase $prepared", D, statuses(state, phase, prepared).last())
    }
    @Test fun runningFollowsTheRepositoryPhase() {
        assertEquals(listOf(A, P, P), statuses(TaskState.RUNNING, SavePhase.EXECUTING))
        assertEquals(listOf(A, P, P), statuses(TaskState.RUNNING, SavePhase.NORMALIZING, prepared = true))
        assertEquals(listOf(D, A, P), statuses(TaskState.RUNNING, SavePhase.VERIFYING, prepared = true))
        assertEquals(listOf(D, D, A), statuses(TaskState.RUNNING, SavePhase.COMMITTING, prepared = true))
        assertEquals(listOf(D, A, P), statuses(TaskState.RUNNING, null, prepared = true))
    }
    @Test fun waitingFailedAndCancelledStopAtTheCurrentStage() {
        assertEquals(listOf(W, P, P), statuses(TaskState.QUEUED))
        assertEquals(listOf(W, P, P), statuses(TaskState.WAITING_USER))
        assertEquals(listOf(D, W, P), statuses(TaskState.INTERRUPTED, prepared = true))
        assertEquals(listOf(F, P, P), statuses(TaskState.FAILED))
        assertEquals(listOf(D, F, P), statuses(TaskState.FAILED, prepared = true))
        assertEquals(listOf(C, P, P), statuses(TaskState.CANCELLED))
    }
    @Test fun progressIsKnownOnlyWithBothRepositoryValues() {
        assertNull(taskTransferFraction(null, 100)); assertNull(taskTransferFraction(10, null))
        assertNull(taskTransferFraction(10, 0)); assertNull(taskTransferFraction(-1, 10)); assertNull(taskTransferFraction(11, 10))
        assertEquals(0.5f, taskTransferFraction(50, 100)!!, 0.0001f)
        assertEquals(1f, taskTransferFraction(100, 100)!!, 0.0001f)
    }
    @Test fun tabsSplitActiveFromFinished() {
        assertTrue(taskIsActive(TaskState.RUNNING)); assertTrue(taskIsActive(TaskState.WAITING_USER)); assertTrue(taskIsActive(TaskState.INTERRUPTED))
        assertFalse(taskIsActive(TaskState.SUCCEEDED)); assertFalse(taskIsActive(TaskState.FAILED)); assertFalse(taskIsActive(TaskState.CANCELLED))
    }
}
