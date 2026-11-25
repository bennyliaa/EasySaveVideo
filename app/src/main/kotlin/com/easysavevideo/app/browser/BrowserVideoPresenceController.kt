package com.easysavevideo.app.browser

/** Advisory DOM evidence only; never proof of playability, exportability, rights, or identity. */
internal enum class BrowserVideoPresence { PRESENT, NOT_OBSERVED, UNKNOWN }

/** Process-local lifetime of one actual document; switching away never refunds its budget. */
internal class BrowserVideoPresenceBudget {
    var attempts: Int = 0; internal set
    internal var autoAttempts: Int = 0
    // A PRESENT answer delivered for this exact document view (owner, epoch, navigation). Returning to it
    // (for example after the task page) reuses that answer instead of spending a new evaluation.
    internal var observedPresent: Triple<Any, Long, Long>? = null
}

/** No page strings. Owner/document identity prevents same-URL reload and switch-back borrowing. */
internal data class BrowserVideoPresenceTarget(
    val owner: Any,
    val document: BrowserVideoPresenceBudget,
    val epoch: Long,
    val interaction: Long,
    val navigation: Long,
)

/** Main-thread coordinator with injected native scheduling. Nothing is installed into the page. */
internal class BrowserVideoPresenceController(
    private val now: () -> Long,
    private val schedule: (Long, () -> Unit) -> (() -> Unit),
    private val evaluate: (BrowserVideoPresenceTarget, (String?) -> Unit) -> Unit,
    private val changed: (BrowserVideoPresence) -> Unit,
) {
    private var target: BrowserVideoPresenceTarget? = null
    private var generation = 0L
    private var cancelScheduled: (() -> Unit)? = null
    private var cancelTimeout: (() -> Unit)? = null
    private val recentAttempts = ArrayList<Long>(MAX_PER_WINDOW)
    private var lastAttempt: Long? = null
    private var closed = false

    fun update(value: BrowserVideoPresenceTarget?) {
        if (closed || value == target) return
        generation++
        cancelPending()
        target = value
        if (value != null && value.document.observedPresent == Triple(value.owner, value.epoch, value.navigation)) {
            changed(BrowserVideoPresence.PRESENT); return
        }
        changed(BrowserVideoPresence.UNKNOWN)
        if (value != null) queue(value, generation, autoRetry = true)
    }

    /** Re-checks once within the per-document and rate budgets after user click/scroll on an SPA. */
    fun notifyUserInteraction(value: BrowserVideoPresenceTarget?) {
        if (closed || value == null) return
        val currentTarget = target ?: return
        if (value != currentTarget) {
            if (value.owner === currentTarget.owner && value.document === currentTarget.document &&
                value.epoch == currentTarget.epoch && value.navigation == currentTarget.navigation) {
                generation++
                cancelPending()
                target = value
            } else {
                update(value)
                return
            }
        }
        if (value.document.observedPresent == Triple(value.owner, value.epoch, value.navigation)) return
        if (cancelScheduled != null || cancelTimeout != null) return
        if (value.document.attempts >= MAX_PER_DOCUMENT) return
        queue(value, generation, autoRetry = false)
    }

    /**
     * Promotes the current active document to PRESENT from a verified passive media cue without
     * borrowing across tabs, epochs, or navigations.
     */
    fun notifyPassiveCuePresent(value: BrowserVideoPresenceTarget?) {
        if (closed || value == null) return
        val currentTarget = target ?: return
        if (value.owner !== currentTarget.owner ||
            value.document !== currentTarget.document ||
            value.epoch != currentTarget.epoch ||
            value.navigation != currentTarget.navigation
        ) {
            return
        }
        val expectedKey = Triple(currentTarget.owner, currentTarget.epoch, currentTarget.navigation)
        if (currentTarget.document.observedPresent == expectedKey) return
        generation++
        cancelPending()
        target = value
        value.document.observedPresent = expectedKey
        changed(BrowserVideoPresence.PRESENT)
    }

    private fun queue(value: BrowserVideoPresenceTarget, token: Long, autoRetry: Boolean) {
        if (value.document.attempts >= MAX_PER_DOCUMENT) return
        if (autoRetry && value.document.autoAttempts >= MAX_AUTO_PER_DOCUMENT) return
        val time = now()
        val last = lastAttempt
        val delay = if (last == null || time < last) 0L else (MIN_INTERVAL_MILLIS - (time - last)).coerceAtLeast(0)
        cancelScheduled = schedule(delay) {
            cancelScheduled = null
            if (closed || generation != token || target != value) return@schedule
            val currentTime = now()
            recentAttempts.removeAll { currentTime < it || currentTime - it >= WINDOW_MILLIS }
            // Budget exhaustion does not schedule an endless cooldown/retry loop.
            if (recentAttempts.size >= MAX_PER_WINDOW || value.document.attempts >= MAX_PER_DOCUMENT) return@schedule
            if (autoRetry && value.document.autoAttempts >= MAX_AUTO_PER_DOCUMENT) return@schedule
            recentAttempts.add(currentTime); value.document.attempts++; lastAttempt = currentTime
            if (autoRetry) value.document.autoAttempts++
            var delivered = false
            fun deliver(raw: String?) {
                if (closed || token != generation || target != value || delivered) return
                delivered = true
                cancelTimeout?.invoke(); cancelTimeout = null
                val result = decode(raw)
                if (result == BrowserVideoPresence.PRESENT) value.document.observedPresent = Triple(value.owner, value.epoch, value.navigation)
                changed(result)
                if (autoRetry && result != BrowserVideoPresence.PRESENT) queue(value, token, autoRetry = true)
            }
            cancelTimeout = schedule(TIMEOUT_MILLIS) { deliver(null) }
            try { evaluate(value, ::deliver) } catch (_: RuntimeException) { deliver(null) }
        }
    }

    fun close() {
        if (closed) return
        closed = true; generation++; target = null; cancelPending()
        changed(BrowserVideoPresence.UNKNOWN)
    }
    private fun cancelPending() {
        cancelScheduled?.invoke(); cancelScheduled = null
        cancelTimeout?.invoke(); cancelTimeout = null
    }

    companion object {
        // Conservative engineering defaults, not externally specified product settings.
        const val MAX_PER_DOCUMENT = 4
        const val MAX_PER_WINDOW = 8
        private const val MAX_AUTO_PER_DOCUMENT = 2
        const val WINDOW_MILLIS = 30_000L
        const val MIN_INTERVAL_MILLIS = 1_500L
        const val TIMEOUT_MILLIS = 1_000L
        fun decode(raw: String?): BrowserVideoPresence = when (raw) {
            "true" -> BrowserVideoPresence.PRESENT
            "false" -> BrowserVideoPresence.NOT_OBSERVED
            else -> BrowserVideoPresence.UNKNOWN
        }
    }
}
