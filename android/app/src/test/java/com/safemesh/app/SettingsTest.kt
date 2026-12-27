package com.safemesh.app

import com.safemesh.app.settings.SettingsPermissionAction
import com.safemesh.app.settings.SettingsPermissionEvaluator
import com.safemesh.app.settings.SettingsPermissionKind
import com.safemesh.app.settings.SettingsPermissionSnapshot
import com.safemesh.app.settings.SettingsPermissionStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsTest {

    @Test
    fun permissionEvaluatorReportsGrantedNotGrantedAndNotRequiredAccurately() {
        val android14Mixed = SettingsPermissionEvaluator.buildPermissionItems(
            SettingsPermissionSnapshot(
                apiLevel = 34,
                hasLocationPermission = true,
                locationPermanentlyDenied = false,
                hasSmsPermission = false,
                hasTelephonyHardware = true,
                smsPermanentlyDenied = false,
                hasCallPhonePermission = true,
                callPhonePermanentlyDenied = false,
                hasNotificationPermission = false,
                notificationPermanentlyDenied = true,
                isBackgroundLocationDeclared = false,
            ),
        ).associateBy { it.kind }

        val callPhone = android14Mixed.getValue(SettingsPermissionKind.CALL_PHONE)
        assertEquals(SettingsPermissionStatus.GRANTED, callPhone.status)
        assertEquals(SettingsPermissionAction.NONE, callPhone.action)

        val loc = android14Mixed.getValue(SettingsPermissionKind.LOCATION)
        assertEquals(SettingsPermissionStatus.GRANTED, loc.status)
        assertEquals(SettingsPermissionAction.NONE, loc.action)

        val sms = android14Mixed.getValue(SettingsPermissionKind.SMS)
        assertEquals(SettingsPermissionStatus.NOT_GRANTED, sms.status)
        assertEquals(SettingsPermissionAction.REQUEST_PERMISSION, sms.action)

        val notif = android14Mixed.getValue(SettingsPermissionKind.NOTIFICATIONS)
        assertEquals(SettingsPermissionStatus.NOT_GRANTED, notif.status)
        assertEquals(SettingsPermissionAction.OPEN_APP_SETTINGS, notif.action)

        val bg = android14Mixed.getValue(SettingsPermissionKind.BACKGROUND_LOCATION)
        assertEquals(SettingsPermissionStatus.NOT_REQUIRED, bg.status)
        assertEquals(SettingsPermissionAction.NONE, bg.action)
    }

    @Test
    fun permissionEvaluatorHandlesLegacyNotificationsAndMissingTelephony() {
        val tabletAndroid12 = SettingsPermissionEvaluator.buildPermissionItems(
            SettingsPermissionSnapshot(
                apiLevel = 31,
                hasLocationPermission = false,
                locationPermanentlyDenied = true,
                hasSmsPermission = false,
                hasTelephonyHardware = false,
                smsPermanentlyDenied = false,
                hasNotificationPermission = true,
                notificationPermanentlyDenied = false,
                isBackgroundLocationDeclared = false,
            ),
        ).associateBy { it.kind }

        val loc = tabletAndroid12.getValue(SettingsPermissionKind.LOCATION)
        assertEquals(SettingsPermissionStatus.NOT_GRANTED, loc.status)
        assertEquals(SettingsPermissionAction.OPEN_APP_SETTINGS, loc.action)

        val sms = tabletAndroid12.getValue(SettingsPermissionKind.SMS)
        assertEquals(SettingsPermissionStatus.NOT_REQUIRED, sms.status)
        assertEquals(SettingsPermissionAction.NONE, sms.action)

        val notif = tabletAndroid12.getValue(SettingsPermissionKind.NOTIFICATIONS)
        assertEquals(SettingsPermissionStatus.NOT_REQUIRED, notif.status)
        assertEquals(SettingsPermissionAction.NONE, notif.action)

        // If user disabled app notifications in system settings below Android 13, prompt App Settings
        val legacyBlockedNotif = SettingsPermissionEvaluator.buildPermissionItems(
            SettingsPermissionSnapshot(
                apiLevel = 31,
                hasLocationPermission = true,
                locationPermanentlyDenied = false,
                hasSmsPermission = true,
                hasTelephonyHardware = true,
                smsPermanentlyDenied = false,
                hasNotificationPermission = false,
                notificationPermanentlyDenied = false,
                isBackgroundLocationDeclared = false,
            ),
        ).associateBy { it.kind }.getValue(SettingsPermissionKind.NOTIFICATIONS)
        assertEquals(SettingsPermissionStatus.NOT_GRANTED, legacyBlockedNotif.status)
        assertEquals(SettingsPermissionAction.OPEN_APP_SETTINGS, legacyBlockedNotif.action)
    }

    @Test
    fun permanentlyDeniedDetectionRequiresPriorPromptAndNoRationale() {
        assertFalse(
            SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
                granted = true,
                promptedBefore = true,
                shouldShowRationale = false,
            ),
        )
        assertFalse(
            SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
                granted = false,
                promptedBefore = false,
                shouldShowRationale = false,
            ),
        )
        assertFalse(
            SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
                granted = false,
                promptedBefore = true,
                shouldShowRationale = true,
            ),
        )
        assertTrue(
            SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
                granted = false,
                promptedBefore = true,
                shouldShowRationale = false,
            ),
        )
    }
}
