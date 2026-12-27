package com.safemesh.app.safetimer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Handles explicit Safe Timer phase deadlines scheduled through [SafeTimerAlarmScheduler].
 * Exported=false in AndroidManifest.xml so external apps cannot spoof alarm broadcasts.
 */
class SafeTimerAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val phase = SafeTimerAlarmPhase.fromAction(intent.action) ?: return
        val timerId = intent.getStringExtra(SafeTimerAlarmScheduler.EXTRA_TIMER_ID)?.trim().orEmpty()
        if (timerId.isEmpty()) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        executeBroadcastSafely(
            executor = receiverExecutor,
            onFinish = { pendingResult.finish() },
        ) {
            val coordinator = SafeTimerRuntime.createCoordinator(appContext)
            when (phase) {
                SafeTimerAlarmPhase.EXPIRY -> coordinator.handleFirstDeadlineAlarm(timerId)
                SafeTimerAlarmPhase.PIN_WINDOW_EXPIRY -> coordinator.handleSecondDeadlineAlarm(timerId)
            }
        }
    }

    private companion object {
        val receiverExecutor: Executor = Executors.newSingleThreadExecutor()
    }
}

internal fun executeBroadcastSafely(
    executor: Executor,
    onFinish: () -> Unit,
    work: () -> Unit,
) {
    try {
        executor.execute {
            try {
                work()
            } catch (err: Throwable) {
                runCatching {
                    Log.e("SafeTimerReceiver", "Broadcast work failed: ${err.javaClass.simpleName}")
                }
            } finally {
                onFinish()
            }
        }
    } catch (err: Throwable) {
        runCatching {
            Log.e("SafeTimerReceiver", "Broadcast dispatch failed: ${err.javaClass.simpleName}")
        }
        onFinish()
    }
}
