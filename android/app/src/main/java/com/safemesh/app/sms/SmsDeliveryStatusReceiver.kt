package com.safemesh.app.sms

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.safemesh.app.data.SharedPrefsDeviceStateStore
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.newBoundedDaemonExecutor
import java.time.Instant
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.RejectedExecutionException

/**
 * Receives Android [android.telephony.SmsManager] `sentIntent` and `deliveryIntent` broadcasts
 * and syncs confirmed delivery states to SafeMesh's `sync-sms-delivery` Edge Function.
 */
class SmsDeliveryStatusReceiver : BroadcastReceiver() {

    interface StatusListener {
        fun onSmsStatusUpdated(
            incidentId: String,
            contactId: String,
            status: SmsSyncStatus,
            errorMessage: String?,
        )
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null || intent.action != ACTION_SMS_STATUS) return
        val incidentId = intent.getStringExtra(EXTRA_INCIDENT_ID)?.trim().orEmpty()
        val contactId = intent.getStringExtra(EXTRA_CONTACT_ID)?.trim().orEmpty()
        val phase = intent.getStringExtra(EXTRA_PHASE)?.trim().orEmpty()
        if (incidentId.isEmpty() || contactId.isEmpty()) return

        val partIndex = intent.getIntExtra(EXTRA_PART_INDEX, 0).coerceAtLeast(0)
        val partCount = intent.getIntExtra(EXTRA_PART_COUNT, 1).coerceAtLeast(1)
        val resultCode = resultCode

        val mappedOutcome: Pair<SmsSyncStatus, String?>? = when (phase) {
            PHASE_SENT -> partTracker.recordSentPart(
                incidentId = incidentId,
                contactId = contactId,
                partIndex = partIndex,
                partCount = partCount,
                resultCode = resultCode,
            )
            PHASE_DELIVERED -> partTracker.recordDeliveredPart(
                incidentId = incidentId,
                contactId = contactId,
                partIndex = partIndex,
                partCount = partCount,
                resultCode = resultCode,
            )?.let { it to null }
            else -> null
        }
        if (mappedOutcome == null) return

        val (status, errorMessage) = mappedOutcome
        val nowIso = Instant.now().toString()
        val report = SmsDeliveryReportItem(
            incidentId = incidentId,
            emergencyContactId = contactId,
            status = status,
            sentAt = if (status == SmsSyncStatus.SENT) nowIso else null,
            deliveredAt = if (status == SmsSyncStatus.DELIVERED) nowIso else null,
            errorMessage = errorMessage,
        )

        notifyListeners(incidentId, contactId, status, errorMessage)

        val pendingResult = goAsync()
        val appContext = context.applicationContext
        val enqueued = try {
            syncExecutor.execute {
                try {
                    val stateStore = SharedPrefsDeviceStateStore(appContext)
                    val authRepo = SupabaseAuthRepository.create(appContext)
                    val repo = SmsFallbackRepository.create(authRepo, stateStore)
                    val res = repo.syncDeliveries(listOf(report))
                    if (res is SmsSyncResult.Failed) {
                        Log.w(TAG, "SMS status sync failed for incident=$incidentId: ${res.message}")
                    }
                } finally {
                    pendingResult.finish()
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "SMS status sync queue full for incident=$incidentId")
            false
        }

        if (!enqueued) {
            pendingResult.finish()
        }
    }

    companion object {
        private const val TAG = "SmsDeliveryReceiver"
        const val ACTION_SMS_STATUS = "com.safemesh.app.sms.ACTION_SMS_STATUS"
        const val EXTRA_INCIDENT_ID = "extra_sms_incident_id"
        const val EXTRA_CONTACT_ID = "extra_sms_contact_id"
        const val EXTRA_PHASE = "extra_sms_phase"
        const val EXTRA_PART_INDEX = "extra_sms_part_index"
        const val EXTRA_PART_COUNT = "extra_sms_part_count"
        const val PHASE_SENT = "sent"
        const val PHASE_DELIVERED = "delivered"

        private val partTracker = SmsPartTracker()
        private val syncExecutor = newBoundedDaemonExecutor(
            threadNamePrefix = "safemesh-sms-sync",
            workerCount = 1,
            queueCapacity = 16,
        )
        private val listeners = CopyOnWriteArraySet<StatusListener>()

        fun addStatusListener(listener: StatusListener) {
            listeners.add(listener)
        }

        fun removeStatusListener(listener: StatusListener) {
            listeners.remove(listener)
        }

        private fun notifyListeners(
            incidentId: String,
            contactId: String,
            status: SmsSyncStatus,
            errorMessage: String?,
        ) {
            listeners.forEach { listener ->
                runCatching { listener.onSmsStatusUpdated(incidentId, contactId, status, errorMessage) }
            }
        }
    }
}
