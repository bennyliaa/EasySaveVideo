package com.easysavevideo.app.browser.privacy

import android.content.Context
import android.os.Looper
import com.easysavevideo.app.browser.BrowserInputPolicy
import com.easysavevideo.app.browser.gecko.GeckoRuntimeOwner
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.MediaSession
import java.util.WeakHashMap

/** Application/process-owned. Never instantiate another backend to pretend a loaded profile is unloaded. */
internal class AndroidPrivateProfileBackend(context: Context) : PrivateProfileBackend {
    private val appContext = context.applicationContext
    private val loaded = mutableSetOf<PrivateProfileName>()
    private val boundViews = WeakHashMap<GeckoView, PrivateProfileName>()
    private val mediaSessions = WeakHashMap<GeckoView, MediaSession>()
    private val mutedViews = WeakHashMap<GeckoView, Boolean>()
    private val partitionedCookies = HashMap<PrivateProfileName, MutableMap<String, String>>()
    private val unreleasedProfiles = mutableSetOf<PrivateProfileName>()

    private fun main() { check(Looper.myLooper() == Looper.getMainLooper()) }

    override fun capabilities(): PrivateProfileCapabilities {
        main()
        return try {
            val available = GeckoRuntimeOwner.get(appContext).available
            PrivateProfileCapabilities(
                multiProfile = available,
                deleteData = available,
                muteAudio = available,
            )
        } catch (_: RuntimeException) {
            PrivateProfileCapabilities(false, false, false)
        }
    }

    override fun create(name: PrivateProfileName) {
        main()
        if (!GeckoRuntimeOwner.get(appContext).available) throw UnsupportedOperationException()
        loaded += name
        partitionedCookies.getOrPut(name) { HashMap() }
    }

    override fun fence(name: PrivateProfileName) {
        main()
        check(name in loaded)
        check(name !in unreleasedProfiles)
    }

    fun unpublishedReleaseFailed(session: PrivateBrowsingSession) {
        main()
        unreleasedProfiles += session.name
    }

    override fun clearData(name: PrivateProfileName, done: () -> Unit) {
        main()
        check(name !in unreleasedProfiles)
        loaded.remove(name)
        partitionedCookies.remove(name)
        GeckoRuntimeOwner.get(appContext).clearPrivateContextData(name.value, done)
    }

    override fun retireUnloadedMetadata(name: PrivateProfileName) {
        main()
        check(name !in loaded)
        partitionedCookies.remove(name)
        GeckoRuntimeOwner.get(appContext).clearPrivateContextData(name.value) {}
    }

    /** Caller must invoke immediately after new GeckoView(), before session attachment or navigation. */
    fun bindNewView(session: PrivateBrowsingSession, view: GeckoView) {
        main()
        check(GeckoRuntimeOwner.get(appContext).available)
        check(session.isLive())
        check(session.name in loaded)
        check(view !in boundViews)
        boundViews[view] = session.name
        mutedViews[view] = true
        mediaSessions[view]?.muteAudio(true)
        check(session.isLive())
    }

    fun attachMediaSession(view: GeckoView, mediaSession: MediaSession?) {
        main()
        if (mediaSession == null) {
            mediaSessions.remove(view)
            return
        }
        mediaSessions[view] = mediaSession
        if (mutedViews[view] != false) {
            mediaSession.muteAudio(true)
        }
    }

    fun mute(view: GeckoView, muted: Boolean) {
        main()
        check(view in boundViews)
        mutedViews[view] = muted
        mediaSessions[view]?.muteAudio(muted)
    }

    fun requireBound(session: PrivateBrowsingSession, view: GeckoView) {
        main()
        check(session.isLive())
        check(boundViews[view] == session.name)
    }

    fun recordPartitionedCookie(session: PrivateBrowsingSession, sourceUrl: String, cookieHeader: String?) {
        main()
        check(session.isLive())
        val origin = BrowserInputPolicy.origin(sourceUrl) ?: return
        val jar = partitionedCookies.getOrPut(session.name) { HashMap() }
        if (cookieHeader.isNullOrBlank()) jar.remove(origin) else jar[origin] = cookieHeader
    }

    fun clearPartitionedCookies(session: PrivateBrowsingSession) {
        main()
        partitionedCookies[session.name]?.clear()
    }

    /** Never returns ordinary cookies, including when an entry has retired. */
    fun cookie(session: PrivateBrowsingSession, source: String): String? {
        main()
        check(session.isLive())
        val origin = BrowserInputPolicy.origin(source) ?: return null
        return partitionedCookies[session.name]?.get(origin)
    }
}
