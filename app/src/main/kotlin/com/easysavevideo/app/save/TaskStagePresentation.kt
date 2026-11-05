package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.SavePhase

/** PPT 13 stages. Labels only; every status below is read from the task repository, never inferred. */
internal enum class TaskStage { TRANSFER, VERIFY, PUBLISH }
internal enum class TaskStageStatus { PENDING, ACTIVE, WAITING, DONE, FAILED, CANCELLED }

/**
 * Maps the repository's task state and phase to the three visible stages. Only SUCCEEDED marks the
 * publish stage done; a finished byte transfer ([preparedOutput]) moves the current stage to
 * verification but never shows completion by itself.
 */
internal fun taskStages(state: TaskState, phase: SavePhase?, preparedOutput: Boolean): List<Pair<TaskStage, TaskStageStatus>> {
    val stages = TaskStage.entries
    if (state == TaskState.SUCCEEDED) return stages.map { it to TaskStageStatus.DONE }
    val fallback = if (preparedOutput) 1 else 0
    val (index, status) = when (state) {
        TaskState.QUEUED -> 0 to TaskStageStatus.WAITING
        TaskState.RUNNING -> when (phase) {
            SavePhase.VERIFYING -> 1
            SavePhase.COMMITTING -> 2
            SavePhase.PREPARING, SavePhase.EXECUTING, SavePhase.NORMALIZING, SavePhase.ADOPTING -> 0
            SavePhase.CLEANUP, SavePhase.CANCELLING, null -> fallback
        } to TaskStageStatus.ACTIVE
        TaskState.WAITING_USER, TaskState.INTERRUPTED -> fallback to TaskStageStatus.WAITING
        TaskState.FAILED -> fallback to TaskStageStatus.FAILED
        TaskState.CANCELLED -> fallback to TaskStageStatus.CANCELLED
        TaskState.SUCCEEDED -> error("handled above")
    }
    return stages.mapIndexed { i, stage ->
        stage to when {
            i < index -> TaskStageStatus.DONE
            i == index -> status
            else -> TaskStageStatus.PENDING
        }
    }
}

/** Known transfer fraction only when the repository reports both values; otherwise null (indeterminate). */
internal fun taskTransferFraction(offset: Long?, total: Long?): Float? {
    if (offset == null || total == null || total <= 0 || offset < 0 || offset > total) return null
    return (offset.toDouble() / total.toDouble()).toFloat()
}

/** PPT 12 tabs: active work versus finished history. */
internal fun taskIsActive(state: TaskState): Boolean = !state.isTerminal
