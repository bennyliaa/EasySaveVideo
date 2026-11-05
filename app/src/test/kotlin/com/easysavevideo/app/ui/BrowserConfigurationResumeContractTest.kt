package com.easysavevideo.app.ui

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** V2 acceptance: a size/configuration change reopens the current browser address once and never saves. */
class BrowserConfigurationResumeContractTest {
    private val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
    private fun source(path: String) = File(root, "com/easysavevideo/app/$path").readText()

    @Test fun onlyAConfigurationChangeOnTheBrowserArmsTheResume() {
        val main = source("MainActivity.kt")
        assertTrue(main.contains("outState.putBoolean(\"esv_browser_configuration_resume\", isChangingConfigurations && activeDestination == EsvDestination.BROWSER)"))
        assertTrue(main.contains("resumeBrowserAfterConfiguration = savedInstanceState?.getBoolean(\"esv_browser_configuration_resume\") == true"))
        assertTrue(main.contains("resumeAfterConfiguration = resumeBrowserAfterConfiguration, onResumeHandled = { resumeBrowserAfterConfiguration = false }"))
    }
    @Test fun resumeReloadsThroughTheRootGuardAndNeverInspectsOrSaves() {
        val screen = source("ui/BrowserScreen.kt")
        val effect = screen.substringAfter("LaunchedEffect(resumeAfterConfiguration) {").substringBefore("val backSelection")
        assertTrue(effect.contains("latestRootActionAllowed()"))
        assertTrue(screen.contains("val latestRootActionAllowed by rememberUpdatedState({ rootActionAllowed() })"))
        assertTrue(effect.contains("browser.reload()"))
        assertTrue(effect.contains("tab.incognito"))
        assertTrue(effect.contains("onResumeHandled()"))
        for (forbidden in listOf("onSave(", "choose(", "navigate(", "onRecording(", "enterPrivateMode("))
            assertFalse(forbidden, effect.contains(forbidden))
        assertEquals(1, Regex("browser.reload\\(\\)").findAll(effect).count())
    }
}
