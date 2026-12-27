package com.safemesh.app.safetimer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.safemesh.app.data.SafeTimerClock

enum class SafeTimerAlarmPhase(
    val wireValue: String,
    val action: String,
) {
    EXPIRY("expiry", "com.safemesh.app.action.SAFE_TIMER_EXPIRY"),
    PIN_WINDOW_EXPIRY("pin_window_expiry", "com.safemesh.app.action.SAFE_TIMER_PIN_WINDOW_EXPIRY");

    companion object {
        fun fromAction(action: String?): SafeTimerAlarmPhase? =
            entries.firstOrNull { it.action == action }
    }
}

sealed class AlarmScheduleResult {
    data class ScheduledExact(
        val timerId: String,
        val phase: SafeTimerAlarmPhase,
        val triggerAtElapsedMs: Long,
        val delayMs: Long,
    ) : AlarmScheduleResult()

    data class ScheduledInexact(
        val timerId: String,
        val phase: SafeTimerAlarmPhase,
        val triggerAtElapsedMs: Long,
        val delayMs: Long,
        val reason: String,
    ) : AlarmScheduleResult()

    data class InvalidDeadline(
        val timerId: String,
        val phase: SafeTimerAlarmPhase,
    ) : AlarmScheduleResult()

    data class Unavailable(
        val timerId: String,
        val phase: SafeTimerAlarmPhase,
        val reason: String,
    ) : AlarmScheduleResult()
}

interface SafeTimerAlarmGateway {
    fun canScheduleExactAlarms(): Boolean
    fun scheduleAlarm(
        timerId: String,
        phase: SafeTimerAlarmPhase,
        deadlineIso: String,
        serverClockOffsetMs: Long,
    ): AlarmScheduleResult

    fun cancelAlarm(timerId: String, phase: SafeTimerAlarmPhase)
    fun cancelAllForTimer(timerId: String)
}

data class ComputedAlarmTiming(
    val deadlineServerEpochMs: Long,
    val localWallDeadlineMs: Long,
    val delayMs: Long,
    val triggerAtElapsedMs: Long,
)

object SafeTimerDeadlineCalculator {
    fun computeTiming(
        deadlineIso: String?,
        wallNowMs: Long,
        elapsedNowMs: Long,
        serverClockOffsetMs: Long,
    ): ComputedAlarmTiming? {
        val deadlineServerMs = SafeTimerClock.parseIsoEpochMs(deadlineIso) ?: return null
        val delayMs = SafeTimerClock.remainingMsUntilDeadline(
            deadlineIso = deadlineIso,
            localNowMs = wallNowMs,
            serverClockOffsetMs = serverClockOffsetMs,
        ) ?: return null

        // Use monotonic elapsedRealtime so device wall-clock / timezone changes
        // cannot shift an already-scheduled server deadline.
        val triggerAtElapsedMs = elapsedNowMs + delayMs
        val localWallDeadlineMs = deadlineServerMs - serverClockOffsetMs
        return ComputedAlarmTiming(
            deadlineServerEpochMs = deadlineServerMs,
            localWallDeadlineMs = localWallDeadlineMs,
            delayMs = delayMs,
            triggerAtElapsedMs = triggerAtElapsedMs,
        )
    }

    fun requestCodeFor(timerId: String, phase: SafeTimerAlarmPhase): Int =
        31 * phase.ordinal + timerId.trim().hashCode()
}

/**
 * Schedules and cancels Safe Timer phase deadlines with Android [AlarmManager].
 * Uses `SCHEDULE_EXACT_ALARM` only when permitted (`canScheduleExactAlarms()`),
 * falling back cleanly to `setAndAllowWhileIdle` and surfacing [AlarmScheduleResult.ScheduledInexact]
 * rather than pretending exact scheduling succeeded.
 */
class SafeTimerAlarmScheduler(
    context: Context,
    private val wallNowProvider: () -> Long = { System.currentTimeMillis() },
    private val elapsedNowProvider: () -> Long = { SystemClock.elapsedRealtime() },
) : SafeTimerAlarmGateway {
    private val appContext = context.applicationContext
    private val alarmManager: AlarmManager? =
        appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager

    override fun canScheduleExactAlarms(): Boolean = Companion.canScheduleExactAlarms(appContext)

    override fun scheduleAlarm(
        timerId: String,
        phase: SafeTimerAlarmPhase,
        deadlineIso: String,
        serverClockOffsetMs: Long,
    ): AlarmScheduleResult {
        val trimmedId = timerId.trim()
        if (trimmedId.isEmpty()) {
            return AlarmScheduleResult.InvalidDeadline(trimmedId, phase)
        }
        val timing = SafeTimerDeadlineCalculator.computeTiming(
            deadlineIso = deadlineIso,
            wallNowMs = wallNowProvider(),
            elapsedNowMs = elapsedNowProvider(),
            serverClockOffsetMs = serverClockOffsetMs,
        ) ?: return AlarmScheduleResult.InvalidDeadline(trimmedId, phase)

        val manager = alarmManager ?: return AlarmScheduleResult.Unavailable(
            timerId = trimmedId,
            phase = phase,
            reason = "AlarmManager service unavailable.",
        )

        val pendingIntent = buildPendingIntent(
            timerId = trimmedId,
            phase = phase,
            deadlineIso = deadlineIso,
            flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        ) ?: return AlarmScheduleResult.InvalidDeadline(trimmedId, phase)

        if (canScheduleExactAlarms()) {
            try {
                manager.setExactAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    timing.triggerAtElapsedMs,
                    pendingIntent,
                )
                return AlarmScheduleResult.ScheduledExact(
                    timerId = trimmedId,
                    phase = phase,
                    triggerAtElapsedMs = timing.triggerAtElapsedMs,
                    delayMs = timing.delayMs,
                )
            } catch (_: SecurityException) {
                // Fall back to inexact scheduling if special access was revoked concurrently.
            }
        }

        manager.setAndAllowWhileIdle(
            AlarmManager.ELAPSED_REALTIME_WAKEUP,
            timing.triggerAtElapsedMs,
            pendingIntent,
        )
        return AlarmScheduleResult.ScheduledInexact(
            timerId = trimmedId,
            phase = phase,
            triggerAtElapsedMs = timing.triggerAtElapsedMs,
            delayMs = timing.delayMs,
            reason = "Exact alarm permission is not granted; delivery may be delayed under Doze.",
        )
    }

    override fun cancelAlarm(timerId: String, phase: SafeTimerAlarmPhase) {
        val trimmedId = timerId.trim()
        if (trimmedId.isEmpty()) return
        val manager = alarmManager ?: return
        val existing = buildPendingIntent(
            timerId = trimmedId,
            phase = phase,
            deadlineIso = null,
            flags = PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE,
        )
        if (existing != null) {
            manager.cancel(existing)
            existing.cancel()
        }
    }

    override fun cancelAllForTimer(timerId: String) {
        cancelAlarm(timerId, SafeTimerAlarmPhase.EXPIRY)
        cancelAlarm(timerId, SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY)
    }

    private fun buildPendingIntent(
        timerId: String,
        phase: SafeTimerAlarmPhase,
        deadlineIso: String?,
        flags: Int,
    ): PendingIntent? {
        val intent = Intent(appContext, SafeTimerAlarmReceiver::class.java).apply {
            action = phase.action
            data = Uri.parse("safemesh://safe-timer/${phase.wireValue}/$timerId")
            putExtra(EXTRA_TIMER_ID, timerId)
            putExtra(EXTRA_PHASE, phase.wireValue)
            if (!deadlineIso.isNullOrBlank()) {
                putExtra(EXTRA_DEADLINE_ISO, deadlineIso.trim())
            }
        }
        return PendingIntent.getBroadcast(
            appContext,
            SafeTimerDeadlineCalculator.requestCodeFor(timerId, phase),
            intent,
            flags,
        )
    }

    companion object {
        const val EXTRA_TIMER_ID = "extra_safe_timer_id"
        const val EXTRA_PHASE = "extra_safe_timer_phase"
        const val EXTRA_DEADLINE_ISO = "extra_safe_timer_deadline_iso"

        fun canScheduleExactAlarms(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            val manager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
            return manager.canScheduleExactAlarms()
        }

        fun createExactAlarmSettingsIntent(context: Context): Intent? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
            return Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
                data = Uri.parse("package:${context.packageName}")
            }
        }
    }
}
