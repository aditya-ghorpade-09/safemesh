package com.safemesh.app.sms

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat

/**
 * Android [SmsManager] implementation using the device's SIM card without requesting
 * `READ_PHONE_STATE`. Never reports an SMS as delivered upon submission.
 */
class AndroidSmsSenderGateway(
    context: Context,
) : SmsSenderGateway {
    private val appContext = context.applicationContext

    override fun hasSmsPermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    override fun isSimReady(): Boolean {
        val pm = appContext.packageManager
        val hasTelephony = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING) ||
                pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        } else {
            pm.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        }
        if (!hasTelephony) return false

        val tm = appContext.getSystemService(TelephonyManager::class.java) ?: return false
        if (tm.simState == TelephonyManager.SIM_STATE_READY) return true
        return (0..1).any { slot ->
            runCatching { tm.getSimState(slot) == TelephonyManager.SIM_STATE_READY }.getOrDefault(false)
        }
    }

    @SuppressLint("MissingPermission")
    override fun sendSms(
        incidentId: String,
        contactId: String,
        destinationPhone: String,
        message: String,
    ): SmsSendSubmissionResult {
        if (!hasSmsPermission()) {
            return SmsSendSubmissionResult.Failed("SMS permission not granted.")
        }
        if (!isSimReady()) {
            return SmsSendSubmissionResult.Failed("No active SIM card available.")
        }
        val smsManager = resolveSmsManager()
            ?: return SmsSendSubmissionResult.Failed("Android SmsManager unavailable on this device.")

        return runCatching {
            val parts = smsManager.divideMessage(message)
            if (parts == null || parts.isEmpty()) {
                return SmsSendSubmissionResult.Failed("Unable to segment SMS message.")
            }

            if (parts.size == 1) {
                val sentPi = buildCallbackPendingIntent(
                    incidentId = incidentId,
                    contactId = contactId,
                    phase = SmsDeliveryStatusReceiver.PHASE_SENT,
                    partIndex = 0,
                    partCount = 1,
                )
                val deliveryPi = buildCallbackPendingIntent(
                    incidentId = incidentId,
                    contactId = contactId,
                    phase = SmsDeliveryStatusReceiver.PHASE_DELIVERED,
                    partIndex = 0,
                    partCount = 1,
                )
                smsManager.sendTextMessage(
                    destinationPhone,
                    null,
                    parts[0],
                    sentPi,
                    deliveryPi,
                )
            } else {
                val count = parts.size
                val sentIntents = ArrayList<PendingIntent>(count)
                val deliveryIntents = ArrayList<PendingIntent>(count)
                for (index in 0 until count) {
                    sentIntents.add(
                        buildCallbackPendingIntent(
                            incidentId = incidentId,
                            contactId = contactId,
                            phase = SmsDeliveryStatusReceiver.PHASE_SENT,
                            partIndex = index,
                            partCount = count,
                        ),
                    )
                    deliveryIntents.add(
                        buildCallbackPendingIntent(
                            incidentId = incidentId,
                            contactId = contactId,
                            phase = SmsDeliveryStatusReceiver.PHASE_DELIVERED,
                            partIndex = index,
                            partCount = count,
                        ),
                    )
                }
                smsManager.sendMultipartTextMessage(
                    destinationPhone,
                    null,
                    parts,
                    sentIntents,
                    deliveryIntents,
                )
            }
            SmsSendSubmissionResult.Submitted
        }.getOrElse { err ->
            SmsSendSubmissionResult.Failed(
                err.message?.takeIf { it.isNotBlank() } ?: "SmsManager failed to submit SOS SMS.",
            )
        }
    }

    private fun resolveSmsManager(): SmsManager? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(SmsManager::class.java)
        } else {
            @Suppress("DEPRECATION")
            SmsManager.getDefault()
        }

    private fun buildCallbackPendingIntent(
        incidentId: String,
        contactId: String,
        phase: String,
        partIndex: Int,
        partCount: Int,
    ): PendingIntent {
        val intent = Intent(appContext, SmsDeliveryStatusReceiver::class.java).apply {
            action = SmsDeliveryStatusReceiver.ACTION_SMS_STATUS
            `package` = appContext.packageName
            putExtra(SmsDeliveryStatusReceiver.EXTRA_INCIDENT_ID, incidentId)
            putExtra(SmsDeliveryStatusReceiver.EXTRA_CONTACT_ID, contactId)
            putExtra(SmsDeliveryStatusReceiver.EXTRA_PHASE, phase)
            putExtra(SmsDeliveryStatusReceiver.EXTRA_PART_INDEX, partIndex)
            putExtra(SmsDeliveryStatusReceiver.EXTRA_PART_COUNT, partCount)
        }
        val requestCode = "$incidentId:$contactId:$phase:$partIndex".hashCode()
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        return PendingIntent.getBroadcast(appContext, requestCode, intent, flags)
    }
}
