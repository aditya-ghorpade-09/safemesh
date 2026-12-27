package com.safemesh.app

import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.LocationCaptureIssue
import com.safemesh.app.safetytoolkit.LocationShareMessageResult
import com.safemesh.app.safetytoolkit.SafetyToolkitContent
import com.safemesh.app.safetytoolkit.SafetyToolkitShareFormatter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SafetyToolkitTest {

    @Test
    fun checklistDefaultAndToggleStateWorkCleanly() {
        val initial = SafetyToolkitContent.defaultChecklist()
        assertEquals(4, initial.size)
        assertTrue(initial.all { !it.checked })

        val toggledOnce = SafetyToolkitContent.toggleChecklistItem(initial, "charge_phone")
        assertTrue(toggledOnce.first { it.id == "charge_phone" }.checked)
        assertEquals(1, toggledOnce.count { it.checked })

        val toggledTwice = SafetyToolkitContent.toggleChecklistItem(toggledOnce, "charge_phone")
        assertFalse(toggledTwice.first { it.id == "charge_phone" }.checked)

        // Unknown ID leaves existing checklist unchanged
        val unchanged = SafetyToolkitContent.toggleChecklistItem(toggledOnce, "unknown_item")
        assertEquals(toggledOnce, unchanged)
    }

    @Test
    fun locationShareMessageBuildsRealMapsLinkAndHandlesUnavailableStates() {
        val liveRes = SafetyToolkitShareFormatter.buildLocationShareMessage(
            captured = CapturedSosLocation(
                locationStatus = "live_gps",
                latitude = 12.971600,
                longitude = 77.594600,
                accuracyMeters = 7.0,
                recordedAtIso = "2026-12-25T13:30:00Z",
                issue = LocationCaptureIssue.NONE,
                statusMessage = "Live GPS coordinates captured.",
            ),
            senderName = "Asha",
        )
        assertTrue(liveRes is LocationShareMessageResult.Ready)
        val liveReady = liveRes as LocationShareMessageResult.Ready
        assertFalse(liveReady.isLastKnown)
        assertEquals("https://maps.google.com/?q=12.971600,77.594600", liveReady.mapsUrl)
        assertTrue(liveReady.message.contains("Asha"))
        assertTrue(liveReady.message.contains("Current GPS location:"))
        assertTrue(liveReady.message.contains(liveReady.mapsUrl))

        val lastKnownRes = SafetyToolkitShareFormatter.buildLocationShareMessage(
            captured = CapturedSosLocation(
                locationStatus = "last_known",
                latitude = 12.971600,
                longitude = 77.594600,
                accuracyMeters = 20.0,
                recordedAtIso = "2026-12-25T13:15:00Z",
                issue = LocationCaptureIssue.TIMEOUT,
                statusMessage = "Using last known location.",
            ),
        )
        assertTrue(lastKnownRes is LocationShareMessageResult.Ready)
        val lastKnownReady = lastKnownRes as LocationShareMessageResult.Ready
        assertTrue(lastKnownReady.isLastKnown)
        assertTrue(lastKnownReady.message.contains("2026-12-25T13:15:00Z"))
        assertTrue(lastKnownReady.message.contains("https://maps.google.com/?q=12.971600,77.594600"))

        val unavailableRes = SafetyToolkitShareFormatter.buildLocationShareMessage(
            captured = CapturedSosLocation(
                locationStatus = "unavailable",
                issue = LocationCaptureIssue.GPS_DISABLED,
                statusMessage = "GPS off",
            ),
        )
        assertTrue(unavailableRes is LocationShareMessageResult.Unavailable)
        val unavailable = unavailableRes as LocationShareMessageResult.Unavailable
        assertEquals(LocationCaptureIssue.GPS_DISABLED, unavailable.issue)
        assertTrue(unavailable.errorMessage.contains("turned off"))

        // Invalid out-of-range coordinates rejected safely
        assertNull(SafetyToolkitShareFormatter.buildGoogleMapsLink(95.0, 77.0))
        assertEquals("112", SafetyToolkitShareFormatter.sanitizeDialNumber("112"))
        assertEquals("+919876543210", SafetyToolkitShareFormatter.sanitizeDialNumber("+91 98765-43210"))
    }

    @Test
    fun emergencyDialPresetsContainExpectedHelplinesWithSafeNumbers() {
        val presets = SafetyToolkitContent.emergencyDialPresets().associateBy { it.id }
        assertEquals("112", presets.getValue("emergency_112").number)
        assertEquals("100", presets.getValue("police_100").number)
        assertEquals("108", presets.getValue("ambulance_108").number)
        assertEquals("101", presets.getValue("fire_101").number)
        presets.values.forEach { preset ->
            assertEquals(preset.number, SafetyToolkitShareFormatter.sanitizeDialNumber(preset.number))
        }
    }
}
