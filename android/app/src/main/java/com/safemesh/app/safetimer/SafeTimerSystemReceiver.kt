package com.safemesh.app.safetimer

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * Reconciles persisted Safe Timer state after device reboot, package replacement,
 * or exact-alarm permission state changes. Never assumes a saved timer is still active.
 */
class SafeTimerSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!isSupportedAction(intent.action)) return

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        executeBroadcastSafely(
            executor = receiverExecutor,
            onFinish = { pendingResult.finish() },
        ) {
            val coordinator = SafeTimerRuntime.createCoordinator(appContext)
            coordinator.handleSystemRecovery()
        }
    }

    internal companion object {
        val SUPPORTED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED,
        )
        private val receiverExecutor: Executor = Executors.newSingleThreadExecutor()

        fun isSupportedAction(action: String?): Boolean = action != null && action in SUPPORTED_ACTIONS
    }
}
