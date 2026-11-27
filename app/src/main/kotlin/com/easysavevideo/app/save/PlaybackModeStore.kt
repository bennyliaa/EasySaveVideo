package com.easysavevideo.app.save

import android.content.Context

/**
 * Persistence for user-selected local video playback loop mode across
 * local player sessions (Library, Tasks preview, SafeBox).
 * Web fullscreen playback intentionally resets to single play every time it opens.
 */
internal object PlaybackModeStore {
    private const val PREFS_NAME = "esv_playback_mode_v1"
    private const val KEY_PLAYER_LOOP_MODE = "player_loop_mode"

    internal fun parsePlayerLoopMode(raw: String?): PlayerLoopMode =
        PlayerLoopMode.entries.firstOrNull { it.name == raw } ?: PlayerLoopMode.PLAY_ONCE

    fun readPlayerLoopMode(context: Context): PlayerLoopMode = runCatching {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        parsePlayerLoopMode(prefs.getString(KEY_PLAYER_LOOP_MODE, null))
    }.getOrDefault(PlayerLoopMode.PLAY_ONCE)

    fun writePlayerLoopMode(context: Context, mode: PlayerLoopMode) {
        runCatching {
            context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_PLAYER_LOOP_MODE, mode.name)
                .apply()
        }
    }
}
