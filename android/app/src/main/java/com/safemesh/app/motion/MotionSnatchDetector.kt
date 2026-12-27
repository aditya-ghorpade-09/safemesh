package com.safemesh.app.motion

import android.content.Context
import kotlin.math.sqrt

object MotionSnatchConstants {
    const val DEFAULT_THRESHOLD_MPS2 = 28.0
    const val DEFAULT_COOLDOWN_MS = 10_000L
    const val COUNTDOWN_SECONDS = 5
}

enum class MotionSampleOutcome {
    IGNORED_BELOW_THRESHOLD,
    IGNORED_INVALID_SAMPLE,
    IGNORED_ACTIVE_SOS,
    IGNORED_COUNTDOWN_IN_PROGRESS,
    IGNORED_COOLDOWN,
    TRIGGER_COUNTDOWN,
}

/**
 * Pure JVM-testable accelerometer snatch detector implementing:
 * - Default threshold: 28.0 m/s² total acceleration magnitude
 * - Default cooldown: 10 seconds between triggers/cancellations
 * - 5-second cancelable countdown without PIN before SOS activation
 * - Non-interference when an SOS is already active
 */
class MotionSnatchDetector(
    private val thresholdMps2: Double = MotionSnatchConstants.DEFAULT_THRESHOLD_MPS2,
    private val cooldownMs: Long = MotionSnatchConstants.DEFAULT_COOLDOWN_MS,
) {
    private var lastTriggerOrCancelMs: Long? = null
    private var countdownActive: Boolean = false
    private var secondsRemaining: Int = 0

    @Synchronized
    fun isCountdownActive(): Boolean = countdownActive

    @Synchronized
    fun currentSecondsRemaining(): Int = secondsRemaining

    @Synchronized
    fun onAccelerationSample(
        x: Double,
        y: Double,
        z: Double,
        nowMs: Long,
        hasActiveSos: Boolean,
    ): MotionSampleOutcome {
        if (!x.isFinite() || !y.isFinite() || !z.isFinite() || nowMs <= 0L) {
            return MotionSampleOutcome.IGNORED_INVALID_SAMPLE
        }
        if (hasActiveSos) {
            return MotionSampleOutcome.IGNORED_ACTIVE_SOS
        }
        if (countdownActive) {
            return MotionSampleOutcome.IGNORED_COUNTDOWN_IN_PROGRESS
        }
        val mag = computeMagnitude(x, y, z)
        if (!mag.isFinite() || mag < thresholdMps2) {
            return MotionSampleOutcome.IGNORED_BELOW_THRESHOLD
        }
        val lastMs = lastTriggerOrCancelMs
        if (lastMs != null && (nowMs - lastMs) < cooldownMs) {
            return MotionSampleOutcome.IGNORED_COOLDOWN
        }

        lastTriggerOrCancelMs = nowMs
        countdownActive = true
        secondsRemaining = MotionSnatchConstants.COUNTDOWN_SECONDS
        return MotionSampleOutcome.TRIGGER_COUNTDOWN
    }

    /**
     * Advances the countdown by 1 second. Returns true when countdown expires and SOS should activate.
     */
    @Synchronized
    fun tickCountdownSecond(hasActiveSos: Boolean): Boolean {
        if (!countdownActive) return false
        if (hasActiveSos) {
            countdownActive = false
            secondsRemaining = 0
            return false
        }
        val next = (secondsRemaining - 1).coerceAtLeast(0)
        secondsRemaining = next
        if (next == 0) {
            countdownActive = false
            return true
        }
        return false
    }

    @Synchronized
    fun cancelCountdown(nowMs: Long): Boolean {
        if (!countdownActive) return false
        countdownActive = false
        secondsRemaining = 0
        if (nowMs > 0L) {
            lastTriggerOrCancelMs = nowMs
        }
        return true
    }

    @Synchronized
    fun reset() {
        lastTriggerOrCancelMs = null
        countdownActive = false
        secondsRemaining = 0
    }

    companion object {
        fun computeMagnitude(x: Double, y: Double, z: Double): Double =
            sqrt(x * x + y * y + z * z)
    }
}

object MotionFeaturePreferences {
    private const val PREFS_NAME = "safemesh_ui_prefs"
    private const val KEY_MOTION_DETECTION_ENABLED = "motion_detection_enabled"
    private const val KEY_AUTO_CALL_ENABLED = "auto_call_first_contact_enabled"

    fun isMotionDetectionEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_MOTION_DETECTION_ENABLED, false)

    fun setMotionDetectionEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_MOTION_DETECTION_ENABLED, enabled)
            .apply()
    }

    fun isAutoCallEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_AUTO_CALL_ENABLED, false)

    fun setAutoCallEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_CALL_ENABLED, enabled)
            .apply()
    }
}
