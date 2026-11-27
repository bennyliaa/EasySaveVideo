package com.easysavevideo.app.save

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackModeStoreTest {
    private val appRoot = listOf(File("src"), File("app/src")).first { it.isDirectory }.parentFile

    @Test
    fun parsePlayerLoopModePreservesAllValidModesAndFallsBackSafely() {
        for (mode in PlayerLoopMode.entries) {
            assertEquals(mode, PlaybackModeStore.parsePlayerLoopMode(mode.name))
        }
        assertEquals(PlayerLoopMode.PLAY_ONCE, PlaybackModeStore.parsePlayerLoopMode(null))
        assertEquals(PlayerLoopMode.PLAY_ONCE, PlaybackModeStore.parsePlayerLoopMode(""))
        assertEquals(PlayerLoopMode.PLAY_ONCE, PlaybackModeStore.parsePlayerLoopMode("INVALID"))
    }

    @Test
    fun localPlayerPersistsLoopModeWhileBrowserFullscreenAlwaysResetsToSinglePlay() {
        val player = File(appRoot, "src/main/kotlin/com/easysavevideo/app/save/MediaPlayerScreen.kt").readText()
        assertTrue(player.contains("PlaybackModeStore.readPlayerLoopMode(context)"))
        assertTrue(player.contains("PlaybackModeStore.writePlayerLoopMode(context, next)"))

        val browser = File(appRoot, "src/main/kotlin/com/easysavevideo/app/browser/SystemBrowserHost.kt").readText()
        assertFalse(browser.contains("PlaybackModeStore"))
        assertTrue(browser.contains("var fullscreenLoopEnabled by mutableStateOf(false)"))
        assertTrue(browser.contains("fullscreenLoopEnabled = false"))
        assertTrue(browser.contains("geckoOwner.bridge.setVideoLoop(session, false)"))
    }
}
