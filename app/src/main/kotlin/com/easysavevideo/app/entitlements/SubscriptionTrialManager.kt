package com.easysavevideo.app.entitlements

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.easysavevideo.app.BuildConfig
import com.easysavevideo.core.domain.FeatureGate
import com.easysavevideo.core.model.BuildFeaturePolicy
import com.easysavevideo.core.model.EntitlementSnapshot
import com.easysavevideo.core.model.Feature
import com.easysavevideo.core.model.FeatureRequest
import com.easysavevideo.core.model.PlatformCapabilities
import kotlin.math.ceil

/**
 * Coordinates the unified 3-mode video save subscription (Direct, Stream, Record),
 * local 7-day free trial metadata, and the development-period subscription ON/OFF toggle.
 */
object SubscriptionTrialManager {
    const val FREE_TRIAL_DAYS: Int = 7
    const val FREE_TRIAL_DURATION_MILLIS: Long = 7L * 24L * 60L * 60L * 1_000L
    private const val PREFS_NAME = "esv_subscription_trial_v1"
    private const val KEY_TRIAL_START_MS = "trial_start_epoch_ms"
    private const val KEY_DEV_SUBSCRIPTION_ENABLED = "dev_subscription_enabled"

    val UNIFIED_SAVE_FEATURES: List<Feature> = listOf(
        Feature.DIRECT_SAVE,
        Feature.STREAM_SAVE,
        Feature.RECORD_SAVE,
    )

    private val gate = FeatureGate()
    private val unifiedPlatform = PlatformCapabilities(UNIFIED_SAVE_FEATURES.toSet())

    var devSubscriptionEnabled by mutableStateOf(true)
        private set

    var trialStartEpochMillis by mutableStateOf(0L)
        private set

    var stateRevision by mutableIntStateOf(0)
        private set

    @Synchronized
    fun ensureInitialized(context: Context, nowMillis: Long = System.currentTimeMillis()) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var startMs = prefs.getLong(KEY_TRIAL_START_MS, 0L)
        if (startMs <= 0L) {
            startMs = nowMillis.coerceAtLeast(1L)
            prefs.edit().putLong(KEY_TRIAL_START_MS, startMs).apply()
        }
        trialStartEpochMillis = startMs
        val defaultEnabled = isWithinFreeTrialWindow(startMs, nowMillis)
        val enabled = if (prefs.contains(KEY_DEV_SUBSCRIPTION_ENABLED)) {
            prefs.getBoolean(KEY_DEV_SUBSCRIPTION_ENABLED, defaultEnabled)
        } else {
            defaultEnabled
        }
        devSubscriptionEnabled = enabled
        if (BuildConfig.DEBUG) {
            BuildEntitlements.applyDevSubscription(enabled)
        }
        stateRevision++
    }

    @Synchronized
    fun setDevSubscription(context: Context, enabled: Boolean) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (trialStartEpochMillis <= 0L) {
            val now = System.currentTimeMillis().coerceAtLeast(1L)
            trialStartEpochMillis = now
            prefs.edit()
                .putLong(KEY_TRIAL_START_MS, now)
                .putBoolean(KEY_DEV_SUBSCRIPTION_ENABLED, enabled)
                .apply()
        } else {
            prefs.edit().putBoolean(KEY_DEV_SUBSCRIPTION_ENABLED, enabled).apply()
        }
        devSubscriptionEnabled = enabled
        if (BuildConfig.DEBUG) {
            BuildEntitlements.applyDevSubscription(enabled)
        }
        stateRevision++
    }

    fun isWithinFreeTrialWindow(startMillis: Long, nowMillis: Long): Boolean {
        if (startMillis <= 0L || nowMillis < startMillis) return true
        return nowMillis - startMillis < FREE_TRIAL_DURATION_MILLIS
    }

    fun remainingTrialDays(startMillis: Long = trialStartEpochMillis, nowMillis: Long = System.currentTimeMillis()): Int {
        if (startMillis <= 0L) return FREE_TRIAL_DAYS
        val elapsed = (nowMillis - startMillis).coerceAtLeast(0L)
        val remainingMs = (FREE_TRIAL_DURATION_MILLIS - elapsed).coerceAtLeast(0L)
        if (remainingMs == 0L) return 0
        val dayMs = 24.0 * 60.0 * 60.0 * 1_000.0
        return ceil(remainingMs / dayMs).toInt().coerceIn(1, FREE_TRIAL_DAYS)
    }

    /** True iff all 3 unified save modes (Direct, Stream, Record) are authorized by [snapshot]. */
    fun isSaveSubscriptionSatisfied(
        snapshot: EntitlementSnapshot,
        nowMillis: Long = System.currentTimeMillis(),
    ): Boolean = UNIFIED_SAVE_FEATURES.all { feature ->
        gate.evaluate(
            request = FeatureRequest(feature),
            snapshot = snapshot,
            platform = unifiedPlatform,
            policy = BuildFeaturePolicy(),
            nowMillis = nowMillis,
        ).allowed
    }
}
