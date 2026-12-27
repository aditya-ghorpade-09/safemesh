package com.safemesh.app.fcm

import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.safemesh.app.data.DeviceSyncCoordinator

/**
 * Handles FCM token refreshes and incoming SOS push messages.
 * Delivery receipts (`record_fcm_delivery_receipt`) are recorded exclusively here
 * when a push message is genuinely received with an `idempotency_key`.
 */
class SafeMeshFirebaseMessagingService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        if (token.isNotBlank()) {
            DeviceSyncCoordinator.syncTokenAsync(applicationContext, token)
        }
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)

        val data = remoteMessage.data
        val incidentId = data["incident_id"]
        val triggerSource = data["trigger_source"]
        val notificationType = data["type"]
        val recipientType = data["recipient_type"]
        val idempotencyKey = data["idempotency_key"]

        val title = remoteMessage.notification?.title ?: data["title"]
        val body = remoteMessage.notification?.body ?: data["body"]

        SafeMeshNotificationManager.showSosNotification(
            context = applicationContext,
            title = title,
            body = body,
            incidentId = incidentId,
            triggerSource = triggerSource,
            notificationType = notificationType,
            recipientType = recipientType,
        )

        if (!idempotencyKey.isNullOrBlank()) {
            DeviceSyncCoordinator.recordDeliveryReceiptAsync(applicationContext, idempotencyKey)
        }
    }
}
