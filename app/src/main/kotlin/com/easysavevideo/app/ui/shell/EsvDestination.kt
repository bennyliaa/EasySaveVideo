package com.easysavevideo.app.ui.shell

/** Finite compile-time destinations. Arguments never contain page addresses or media. */
enum class EsvDestination(val route: String) {
    DISCOVER("discover"), TASKS("tasks"), RECORD("record"), LIBRARY("library"), SAFEBOX("safebox"),
    SETTINGS("settings"), BROWSER("browser"), SOURCES("sources"), EDITOR("editor"), VAULT("vault");

    val root: EsvDestination get() = when (this) {
        BROWSER -> DISCOVER
        EDITOR, VAULT -> LIBRARY
        SETTINGS, SOURCES -> DISCOVER
        else -> this
    }
    companion object {
        val roots = listOf(DISCOVER, TASKS, LIBRARY, SAFEBOX)
        fun fromRoute(route: String?) = entries.firstOrNull { it.route == route } ?: DISCOVER
    }
}

/** "Back to browsing" target: the existing browser tab whenever one is open, otherwise Discover. */
internal fun browsingReturnTarget(openTabs: Int): EsvDestination =
    if (openTabs > 0) EsvDestination.BROWSER else EsvDestination.DISCOVER
