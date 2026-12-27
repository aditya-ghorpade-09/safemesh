package com.safemesh.app.fcm

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.safemesh.app.MainActivity
import com.safemesh.app.R
import java.util.concurrent.atomic.AtomicInteger

/**
 * Manages the `safemesh_sos_alerts`, `safemesh_safe_timer`, and `safemesh_sos_live_tracking`
 * channels, Android 13+ notification permissions, and privacy-preserving notification display.
 */
object SafeMeshNotificationManager {
    const val SOS_CHANNEL_ID = "safemesh_sos_alerts"
    const val SAFE_TIMER_CHANNEL_ID = "safemesh_safe_timer"
    const val SOS_LIVE_TRACKING_CHANNEL_ID = "safemesh_sos_live_tracking"
    const val MOTION_DETECTION_CHANNEL_ID = "safemesh_motion_detection"
    const val SNATCH_COUNTDOWN_CHANNEL_ID = "safemesh_snatch_countdown"
    const val SAFE_TIMER_NOTIFICATION_ID = 2001
    const val SOS_LIVE_TRACKING_NOTIFICATION_ID = 3001
    const val MOTION_DETECTION_NOTIFICATION_ID = 4001
    const val SNATCH_COUNTDOWN_NOTIFICATION_ID = 4002
    const val SOS_ALERT_NOTIFICATION_TAG = "safemesh_sos_alert"
    const val EXTRA_INCIDENT_ID = "extra_incident_id"
    const val EXTRA_TRIGGER_SOURCE = "extra_trigger_source"
    const val EXTRA_NOTIFICATION_TYPE = "extra_notification_type"
    const val EXTRA_RECIPIENT_TYPE = "extra_recipient_type"
    const val RAW_FCM_INCIDENT_ID = "incident_id"
    const val RAW_FCM_TRIGGER_SOURCE = "trigger_source"
    const val RAW_FCM_NOTIFICATION_TYPE = "type"
    const val RAW_FCM_RECIPIENT_TYPE = "recipient_type"
    const val EXTRA_SAFE_TIMER_ID = "extra_safe_timer_id"
    const val EXTRA_OPEN_SAFE_TIMER = "extra_open_safe_timer"
    const val EXTRA_OPEN_SNATCH_COUNTDOWN = "extra_open_snatch_countdown"
    private val INCIDENT_ID_REGEX = Regex("^[A-Za-z0-9_-]{3,64}$")

    private const val DEFAULT_TITLE = "SafeMesh Emergency Alert"
    private const val DEFAULT_BODY =
        "An emergency SOS alert is active nearby. Open SafeMesh to view and respond."
    private const val LIVE_TRACKING_TITLE = "SafeMesh SOS Active"
    private const val LIVE_TRACKING_BODY =
        "Live safety location updates are active until SOS is cancelled or resolved."
    private val fallbackNotificationId = AtomicInteger(1000)

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SOS_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            SOS_CHANNEL_ID,
            context.getString(R.string.fcm_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.fcm_channel_description)
            enableVibration(true)
            enableLights(true)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Dedicated low-importance silent channel for Safe Timer countdown and the
     * 30-second silent PIN cancellation window (no sound, vibration, or heads-up).
     */
    fun ensureSafeTimerChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SAFE_TIMER_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            SAFE_TIMER_CHANNEL_ID,
            context.getString(R.string.safe_timer_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.safe_timer_channel_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Dedicated low-importance silent ongoing channel for foreground SOS live-location
     * sharing (ID 3001, untagged foreground service namespace; distinct from Safe Timer 2001).
     */
    fun ensureSosLiveTrackingChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return

        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SOS_LIVE_TRACKING_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            SOS_LIVE_TRACKING_CHANNEL_ID,
            context.getString(R.string.sos_live_tracking_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.sos_live_tracking_channel_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildSosLiveTrackingNotification(context: Context): Notification {
        ensureSosLiveTrackingChannel(context)
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            SOS_LIVE_TRACKING_NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(context, SOS_LIVE_TRACKING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle(LIVE_TRACKING_TITLE)
            .setContentText(LIVE_TRACKING_BODY)
            .setStyle(NotificationCompat.BigTextStyle().bigText(LIVE_TRACKING_BODY))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(pendingIntent)
            .build()
    }

    fun showSosLiveTrackingNotification(context: Context): Boolean {
        val notification = buildSosLiveTrackingNotification(context)
        if (!hasNotificationPermission(context)) return false
        NotificationManagerCompat.from(context).notify(SOS_LIVE_TRACKING_NOTIFICATION_ID, notification)
        return true
    }

    fun dismissSosLiveTrackingNotification(context: Context) {
        NotificationManagerCompat.from(context).cancel(SOS_LIVE_TRACKING_NOTIFICATION_ID)
    }

    data class SosNotificationTapTarget(
        val incidentId: String?,
        val triggerSource: String?,
        val notificationType: String?,
        val recipientType: String?,
        val openGuardianAssignments: Boolean,
    )

    fun resolveSosNotificationTap(
        incidentIdExtra: String?,
        triggerSourceExtra: String?,
        notificationTypeExtra: String?,
        recipientTypeExtra: String?,
    ): SosNotificationTapTarget {
        val incidentId = sanitizeIncidentId(incidentIdExtra)
        val triggerSource = triggerSourceExtra?.trim()?.takeIf { it.isNotEmpty() }
        val notificationType = notificationTypeExtra?.trim()?.takeIf { it.isNotEmpty() }
        val recipientType = recipientTypeExtra?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        return SosNotificationTapTarget(
            incidentId = incidentId,
            triggerSource = triggerSource,
            notificationType = notificationType,
            recipientType = recipientType,
            openGuardianAssignments = recipientType == "guardian" && incidentId != null,
        )
    }

    internal fun parseSosNotificationTap(readExtra: (String) -> String?): SosNotificationTapTarget {
        fun firstValid(vararg keys: String): String? =
            keys.firstNotNullOfOrNull { key ->
                runCatching { readExtra(key) }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() }
            }

        return resolveSosNotificationTap(
            incidentIdExtra = listOf(EXTRA_INCIDENT_ID, RAW_FCM_INCIDENT_ID)
                .firstNotNullOfOrNull { key ->
                    sanitizeIncidentId(runCatching { readExtra(key) }.getOrNull())
                },
            triggerSourceExtra = firstValid(EXTRA_TRIGGER_SOURCE, RAW_FCM_TRIGGER_SOURCE),
            notificationTypeExtra = firstValid(EXTRA_NOTIFICATION_TYPE, RAW_FCM_NOTIFICATION_TYPE),
            recipientTypeExtra = firstValid(EXTRA_RECIPIENT_TYPE, RAW_FCM_RECIPIENT_TYPE),
        )
    }

    fun parseSosNotificationTap(intent: Intent?): SosNotificationTapTarget {
        if (intent == null) {
            return resolveSosNotificationTap(null, null, null, null)
        }
        return parseSosNotificationTap { key -> intent.getStringExtra(key) }
    }

    private fun sanitizeIncidentId(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.equals("null", ignoreCase = true) || trimmed.equals("undefined", ignoreCase = true)) {
            return null
        }
        return trimmed.takeIf { INCIDENT_ID_REGEX.matches(it) }
    }

    fun hasNotificationPermission(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            return NotificationManagerCompat.from(context).areNotificationsEnabled()
        }
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun showSosNotification(
        context: Context,
        title: String?,
        body: String?,
        incidentId: String?,
        triggerSource: String?,
        notificationType: String?,
        recipientType: String? = null,
    ): Boolean {
        ensureNotificationChannel(context)
        if (!hasNotificationPermission(context)) {
            return false
        }

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (!incidentId.isNullOrBlank()) {
                putExtra(EXTRA_INCIDENT_ID, incidentId.trim())
            }
            if (!triggerSource.isNullOrBlank()) {
                putExtra(EXTRA_TRIGGER_SOURCE, triggerSource.trim())
            }
            if (!notificationType.isNullOrBlank()) {
                putExtra(EXTRA_NOTIFICATION_TYPE, notificationType.trim())
            }
            if (!recipientType.isNullOrBlank()) {
                putExtra(EXTRA_RECIPIENT_TYPE, recipientType.trim())
            }
        }

        val requestCode = incidentId?.hashCode() ?: fallbackNotificationId.incrementAndGet()
        val pendingIntent = PendingIntent.getActivity(
            context,
            requestCode,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val safeTitle = title?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_TITLE
        val safeBody = body?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_BODY

        val notification = NotificationCompat.Builder(context, SOS_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle(safeTitle)
            .setContentText(safeBody)
            .setStyle(NotificationCompat.BigTextStyle().bigText(safeBody))
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        // Use a dedicated notification tag so alert IDs never collide with Safe Timer (2001)
        // or foreground live-tracking (3001) untagged IDs.
        val notificationId = incidentId?.hashCode() ?: requestCode
        NotificationManagerCompat.from(context).notify(SOS_ALERT_NOTIFICATION_TAG, notificationId, notification)
        return true
    }

    fun showActiveSafeTimerNotification(
        context: Context,
        timerId: String,
        deadlineLocalWallMs: Long?,
        exactScheduleMissing: Boolean = false,
    ): Boolean {
        ensureSafeTimerChannel(context)
        if (!hasNotificationPermission(context)) return false

        val body = if (exactScheduleMissing) {
            "Safe Timer is running. Exact alarm access is disabled; expiry may be slightly delayed."
        } else {
            "Safe Timer is active. Open SafeMesh to extend or stop with your Safety PIN."
        }
        val builder = buildSilentSafeTimerNotification(
            context = context,
            timerId = timerId,
            title = "Safe Timer Active",
            body = body,
            ongoing = true,
            autoCancel = false,
        )
        if (deadlineLocalWallMs != null && deadlineLocalWallMs > System.currentTimeMillis()) {
            builder
                .setWhen(deadlineLocalWallMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        }

        NotificationManagerCompat.from(context).notify(SAFE_TIMER_NOTIFICATION_ID, builder.build())
        return true
    }

    fun showExpiryPendingSafeTimerNotification(
        context: Context,
        timerId: String,
        windowDeadlineLocalWallMs: Long?,
        exactScheduleMissing: Boolean = false,
    ): Boolean {
        ensureSafeTimerChannel(context)
        if (!hasNotificationPermission(context)) return false

        val body = if (exactScheduleMissing) {
            "Safe Timer expired. Open SafeMesh and enter your Safety PIN to cancel (exact alarm is off; local trigger may be delayed)."
        } else {
            "Open SafeMesh and enter your Safety PIN within the 30-second window to cancel."
        }
        val builder = buildSilentSafeTimerNotification(
            context = context,
            timerId = timerId,
            title = "Safe Timer Expired — Enter PIN",
            body = body,
            ongoing = true,
            autoCancel = false,
        )
        if (windowDeadlineLocalWallMs != null && windowDeadlineLocalWallMs > System.currentTimeMillis()) {
            builder
                .setWhen(windowDeadlineLocalWallMs)
                .setShowWhen(true)
                .setUsesChronometer(true)
                .setChronometerCountDown(true)
        }

        NotificationManagerCompat.from(context).notify(SAFE_TIMER_NOTIFICATION_ID, builder.build())
        return true
    }

    fun showSafeTimerOutcomeNotification(
        context: Context,
        timerId: String,
        title: String,
        body: String,
        incidentId: String? = null,
    ): Boolean {
        ensureSafeTimerChannel(context)
        if (!hasNotificationPermission(context)) return false

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SAFE_TIMER_ID, timerId.trim())
            putExtra(EXTRA_OPEN_SAFE_TIMER, true)
            if (!incidentId.isNullOrBlank()) {
                putExtra(EXTRA_INCIDENT_ID, incidentId.trim())
                putExtra(EXTRA_TRIGGER_SOURCE, "safe_timer")
            }
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            SAFE_TIMER_NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, SAFE_TIMER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setOngoing(false)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        NotificationManagerCompat.from(context).notify(SAFE_TIMER_NOTIFICATION_ID, notification)
        return true
    }

    fun dismissSafeTimerNotification(context: Context) {
        NotificationManagerCompat.from(context).cancel(SAFE_TIMER_NOTIFICATION_ID)
    }

    fun ensureMotionDetectionChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(MOTION_DETECTION_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            MOTION_DETECTION_CHANNEL_ID,
            context.getString(R.string.motion_detection_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.motion_detection_channel_description)
            setSound(null, null)
            enableVibration(false)
            enableLights(false)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    fun ensureSnatchCountdownChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(SNATCH_COUNTDOWN_CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            SNATCH_COUNTDOWN_CHANNEL_ID,
            context.getString(R.string.snatch_countdown_channel_name),
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = context.getString(R.string.snatch_countdown_channel_description)
            enableVibration(true)
            enableLights(true)
        }
        manager.createNotificationChannel(channel)
    }

    fun buildMotionDetectionActiveNotification(context: Context): Notification {
        ensureMotionDetectionChannel(context)
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            MOTION_DETECTION_NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(context, MOTION_DETECTION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle("SafeMesh Motion Detection Active")
            .setContentText("Monitoring accelerometer for suspected phone snatching. Disable in Settings.")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setSilent(true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setContentIntent(pendingIntent)
            .build()
    }

    fun showSnatchCountdownNotification(
        context: Context,
        secondsRemaining: Int,
        cancelPendingIntent: PendingIntent,
    ): Boolean {
        ensureSnatchCountdownChannel(context)
        if (!hasNotificationPermission(context)) return false

        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_OPEN_SNATCH_COUNTDOWN, true)
        }
        val tapPendingIntent = PendingIntent.getActivity(
            context,
            SNATCH_COUNTDOWN_NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(context, SNATCH_COUNTDOWN_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle("Suspected Phone Snatch Detected")
            .setContentText("SOS activating in ${secondsRemaining}s unless cancelled.")
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(tapPendingIntent)
            .addAction(0, "Cancel SOS", cancelPendingIntent)
            .build()

        NotificationManagerCompat.from(context).notify(SNATCH_COUNTDOWN_NOTIFICATION_ID, notification)
        return true
    }

    fun dismissMotionNotifications(context: Context) {
        NotificationManagerCompat.from(context).cancel(MOTION_DETECTION_NOTIFICATION_ID)
        NotificationManagerCompat.from(context).cancel(SNATCH_COUNTDOWN_NOTIFICATION_ID)
    }

    fun dismissSnatchCountdownNotification(context: Context) {
        NotificationManagerCompat.from(context).cancel(SNATCH_COUNTDOWN_NOTIFICATION_ID)
    }

    fun shouldOpenSnatchCountdown(intent: Intent?): Boolean =
        intent?.getBooleanExtra(EXTRA_OPEN_SNATCH_COUNTDOWN, false) == true

    private fun buildSilentSafeTimerNotification(
        context: Context,
        timerId: String,
        title: String,
        body: String,
        ongoing: Boolean,
        autoCancel: Boolean,
    ): NotificationCompat.Builder {
        val tapIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SAFE_TIMER_ID, timerId.trim())
            putExtra(EXTRA_OPEN_SAFE_TIMER, true)
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            SAFE_TIMER_NOTIFICATION_ID,
            tapIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(context, SAFE_TIMER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sos_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(autoCancel)
            .setContentIntent(pendingIntent)
    }
}
