package com.easysavevideo.app.save

import com.easysavevideo.core.model.TaskMethod
import com.easysavevideo.core.model.TaskState
import com.easysavevideo.save.SaveError
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** A process-wide CookieHandler (installed by the system MediaHTTPService) is a restart condition, not protection. */
class SaveNetworkRestartNoticeTest {
    @Test fun policyBlockWithGlobalCookieHandlerAsksForRestart() {
        assertEquals(SaveRuntimeNotice.Fixed(SaveRuntimeFixedNotice.SAVE_NETWORK_RESTART_REQUIRED),
            saveRuntimeFailureNotice(SaveError.POLICY_BLOCKED, globalCookieStore = true))
        for (method in listOf(TaskMethod.DIRECT, TaskMethod.STREAM))
            assertEquals(SaveFailureAdvice.RESTART_REQUIRED,
                saveFailureAdvice(TaskState.FAILED, method, SaveError.POLICY_BLOCKED, globalCookieStore = true))
        assertFalse(SaveFailureAdvice.RESTART_REQUIRED.canReturnToBrowser)
    }

    @Test fun policyBlockWithoutGlobalCookieHandlerKeepsProtectedAdvice() {
        assertEquals(SaveRuntimeNotice.Failure(SaveRuntimeFailureCode.POLICY_BLOCKED),
            saveRuntimeFailureNotice(SaveError.POLICY_BLOCKED, globalCookieStore = false))
        assertEquals(SaveFailureAdvice.PROTECTED,
            saveFailureAdvice(TaskState.FAILED, TaskMethod.DIRECT, SaveError.POLICY_BLOCKED, globalCookieStore = false))
    }

    @Test fun otherErrorsIgnoreTheCookieHandler() {
        for (error in SaveError.entries.filter { it != SaveError.POLICY_BLOCKED }) {
            assertEquals(error.name, saveRuntimeFailureNotice(error, globalCookieStore = false),
                saveRuntimeFailureNotice(error, globalCookieStore = true))
            assertEquals(error.name, saveFailureAdvice(TaskState.FAILED, TaskMethod.DIRECT, error, globalCookieStore = false),
                saveFailureAdvice(TaskState.FAILED, TaskMethod.DIRECT, error, globalCookieStore = true))
        }
        assertEquals(SaveFailureAdvice.PROTECTED,
            saveFailureAdvice(TaskState.FAILED, TaskMethod.DIRECT, SaveError.PROTECTED_MEDIA, globalCookieStore = true))
    }
}
