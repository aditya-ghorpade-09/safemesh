package com.safemesh.app.settings

enum class SettingsPermissionKind {
    LOCATION,
    SMS,
    CALL_PHONE,
    NOTIFICATIONS,
    BACKGROUND_LOCATION,
}

enum class SettingsPermissionStatus(val label: String) {
    GRANTED("Granted"),
    NOT_GRANTED("Not Granted"),
    NOT_REQUIRED("Not Required"),
}

enum class SettingsPermissionAction(val buttonLabel: String?) {
    NONE(null),
    REQUEST_PERMISSION("Request Permission"),
    OPEN_APP_SETTINGS("Open App Settings"),
}

data class SettingsPermissionItem(
    val kind: SettingsPermissionKind,
    val title: String,
    val status: SettingsPermissionStatus,
    val explanation: String,
    val action: SettingsPermissionAction,
)

data class SettingsPermissionSnapshot(
    val apiLevel: Int,
    val hasLocationPermission: Boolean,
    val locationPermanentlyDenied: Boolean,
    val hasSmsPermission: Boolean,
    val hasTelephonyHardware: Boolean,
    val smsPermanentlyDenied: Boolean,
    val hasCallPhonePermission: Boolean = false,
    val callPhonePermanentlyDenied: Boolean = false,
    val hasNotificationPermission: Boolean,
    val notificationPermanentlyDenied: Boolean,
    val isBackgroundLocationDeclared: Boolean,
)

object SettingsPermissionEvaluator {
    private const val ANDROID_13_TIRAMISU_API = 33

    fun isPermanentlyDeniedAfterPrompt(
        granted: Boolean,
        promptedBefore: Boolean,
        shouldShowRationale: Boolean,
    ): Boolean = !granted && promptedBefore && !shouldShowRationale

    fun buildPermissionItems(snapshot: SettingsPermissionSnapshot): List<SettingsPermissionItem> {
        val locationItem = if (snapshot.hasLocationPermission) {
            SettingsPermissionItem(
                kind = SettingsPermissionKind.LOCATION,
                title = "Location",
                status = SettingsPermissionStatus.GRANTED,
                explanation = "Enables live GPS capture during SOS alerts, Safe Route walking directions, and Guardian 100m matching.",
                action = SettingsPermissionAction.NONE,
            )
        } else {
            SettingsPermissionItem(
                kind = SettingsPermissionKind.LOCATION,
                title = "Location",
                status = SettingsPermissionStatus.NOT_GRANTED,
                explanation = if (snapshot.locationPermanentlyDenied) {
                    "Location permission was permanently denied. Open App Settings to allow location access for SOS, Safe Route, and Guardian Mode."
                } else {
                    "Needed to share your GPS position in SOS alerts, calculate walking routes, and participate in Guardian Mode."
                },
                action = if (snapshot.locationPermanentlyDenied) {
                    SettingsPermissionAction.OPEN_APP_SETTINGS
                } else {
                    SettingsPermissionAction.REQUEST_PERMISSION
                },
            )
        }

        val smsItem = when {
            !snapshot.hasTelephonyHardware -> SettingsPermissionItem(
                kind = SettingsPermissionKind.SMS,
                title = "SMS",
                status = SettingsPermissionStatus.NOT_REQUIRED,
                explanation = "Not required on this device because cellular SMS telephony hardware is unavailable.",
                action = SettingsPermissionAction.NONE,
            )
            snapshot.hasSmsPermission -> SettingsPermissionItem(
                kind = SettingsPermissionKind.SMS,
                title = "SMS",
                status = SettingsPermissionStatus.GRANTED,
                explanation = "Enables automatic emergency fallback texts through your SIM when an SOS is dispatched.",
                action = SettingsPermissionAction.NONE,
            )
            else -> SettingsPermissionItem(
                kind = SettingsPermissionKind.SMS,
                title = "SMS",
                status = SettingsPermissionStatus.NOT_GRANTED,
                explanation = if (snapshot.smsPermanentlyDenied) {
                    "SMS permission was permanently denied. Open App Settings to allow SIM fallback emergency messages."
                } else {
                    "Allows SafeMesh to send SIM-based emergency fallback texts to SMS-enabled contacts during an SOS."
                },
                action = if (snapshot.smsPermanentlyDenied) {
                    SettingsPermissionAction.OPEN_APP_SETTINGS
                } else {
                    SettingsPermissionAction.REQUEST_PERMISSION
                },
            )
        }

        val callPhoneItem = when {
            !snapshot.hasTelephonyHardware -> SettingsPermissionItem(
                kind = SettingsPermissionKind.CALL_PHONE,
                title = "Phone Call (Auto-Call SOS)",
                status = SettingsPermissionStatus.NOT_REQUIRED,
                explanation = "Not required on this device because cellular telephony hardware is unavailable.",
                action = SettingsPermissionAction.NONE,
            )
            snapshot.hasCallPhonePermission -> SettingsPermissionItem(
                kind = SettingsPermissionKind.CALL_PHONE,
                title = "Phone Call (Auto-Call SOS)",
                status = SettingsPermissionStatus.GRANTED,
                explanation = "Allows SafeMesh to automatically call your #1 emergency contact when Auto-Call is enabled and SOS activates.",
                action = SettingsPermissionAction.NONE,
            )
            else -> SettingsPermissionItem(
                kind = SettingsPermissionKind.CALL_PHONE,
                title = "Phone Call (Auto-Call SOS)",
                status = SettingsPermissionStatus.NOT_GRANTED,
                explanation = if (snapshot.callPhonePermanentlyDenied) {
                    "Phone Call permission was permanently denied. Open App Settings if you enable Auto-Call First Contact."
                } else {
                    "Optional: only used when Auto-Call First Emergency Contact is enabled to place an outgoing SOS call."
                },
                action = if (snapshot.callPhonePermanentlyDenied) {
                    SettingsPermissionAction.OPEN_APP_SETTINGS
                } else {
                    SettingsPermissionAction.REQUEST_PERMISSION
                },
            )
        }

        val notificationsItem = when {
            snapshot.apiLevel < ANDROID_13_TIRAMISU_API && snapshot.hasNotificationPermission ->
                SettingsPermissionItem(
                    kind = SettingsPermissionKind.NOTIFICATIONS,
                    title = "Notifications",
                    status = SettingsPermissionStatus.NOT_REQUIRED,
                    explanation = "Runtime notification permission is not required below Android 13; alerts are enabled.",
                    action = SettingsPermissionAction.NONE,
                )
            snapshot.apiLevel < ANDROID_13_TIRAMISU_API ->
                SettingsPermissionItem(
                    kind = SettingsPermissionKind.NOTIFICATIONS,
                    title = "Notifications",
                    status = SettingsPermissionStatus.NOT_GRANTED,
                    explanation = "App notifications are turned off in Android system settings. Open App Settings to re-enable SOS and Safe Timer alerts.",
                    action = SettingsPermissionAction.OPEN_APP_SETTINGS,
                )
            snapshot.hasNotificationPermission ->
                SettingsPermissionItem(
                    kind = SettingsPermissionKind.NOTIFICATIONS,
                    title = "Notifications",
                    status = SettingsPermissionStatus.GRANTED,
                    explanation = "Displays high-priority SOS alerts, Guardian requests, and ongoing Safe Timer notifications.",
                    action = SettingsPermissionAction.NONE,
                )
            else ->
                SettingsPermissionItem(
                    kind = SettingsPermissionKind.NOTIFICATIONS,
                    title = "Notifications",
                    status = SettingsPermissionStatus.NOT_GRANTED,
                    explanation = if (snapshot.notificationPermanentlyDenied) {
                        "Notifications were permanently denied. Open App Settings to receive SOS, Guardian, and Safe Timer alerts."
                    } else {
                        "Required on Android 13+ to display incoming SOS alerts, Guardian invitations, and foreground status."
                    },
                    action = if (snapshot.notificationPermanentlyDenied) {
                        SettingsPermissionAction.OPEN_APP_SETTINGS
                    } else {
                        SettingsPermissionAction.REQUEST_PERMISSION
                    },
                )
        }

        val backgroundLocationItem = if (!snapshot.isBackgroundLocationDeclared) {
            SettingsPermissionItem(
                kind = SettingsPermissionKind.BACKGROUND_LOCATION,
                title = "Background Location",
                status = SettingsPermissionStatus.NOT_REQUIRED,
                explanation = "Not requested by SafeMesh V1. Active SOS and Guardian sharing run only via visible foreground location services.",
                action = SettingsPermissionAction.NONE,
            )
        } else {
            SettingsPermissionItem(
                kind = SettingsPermissionKind.BACKGROUND_LOCATION,
                title = "Background Location",
                status = SettingsPermissionStatus.NOT_GRANTED,
                explanation = "Background location access is managed through Android App Settings.",
                action = SettingsPermissionAction.OPEN_APP_SETTINGS,
            )
        }

        return listOf(locationItem, smsItem, callPhoneItem, notificationsItem, backgroundLocationItem)
    }
}
