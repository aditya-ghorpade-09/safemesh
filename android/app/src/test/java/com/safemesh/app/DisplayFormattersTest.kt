package com.safemesh.app

import com.safemesh.app.ui.components.SafeMeshDisplayFormatters
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class DisplayFormattersTest {

    @Test
    fun `formatRelativeTime returns readable labels across buckets`() {
        val baseMs = 1_735_120_800_000L // 2024-12-25T10:00:00Z

        assertEquals("Not yet", SafeMeshDisplayFormatters.formatRelativeTime(null, baseMs, ZoneOffset.UTC))
        assertEquals("Not yet", SafeMeshDisplayFormatters.formatRelativeTime("   ", baseMs, ZoneOffset.UTC))
        assertEquals("Recently", SafeMeshDisplayFormatters.formatRelativeTime("not-an-iso", baseMs, ZoneOffset.UTC))

        assertEquals(
            "Just now",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-25T09:59:30Z", baseMs, ZoneOffset.UTC),
        )
        assertEquals(
            "1 minute ago",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-25T09:59:00Z", baseMs, ZoneOffset.UTC),
        )
        assertEquals(
            "5 minutes ago",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-25T09:55:00Z", baseMs, ZoneOffset.UTC),
        )
        assertEquals(
            "1 hour ago",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-25T09:00:00Z", baseMs, ZoneOffset.UTC),
        )
        assertEquals(
            "3 hours ago",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-25T07:00:00Z", baseMs, ZoneOffset.UTC),
        )
        assertEquals(
            "Dec 24, 08:30",
            SafeMeshDisplayFormatters.formatRelativeTime("2024-12-24T08:30:00Z", baseMs, ZoneOffset.UTC),
        )
    }

    @Test
    fun `formatTriggerSource maps backend keys to plain language`() {
        assertEquals("Manual SOS Button", SafeMeshDisplayFormatters.formatTriggerSource("manual_sos"))
        assertEquals("Phone-Snatch Motion Alert", SafeMeshDisplayFormatters.formatTriggerSource("motion_detection"))
        assertEquals("Safe Timer Expiry", SafeMeshDisplayFormatters.formatTriggerSource("safe_timer"))
        assertEquals("Emergency SOS", SafeMeshDisplayFormatters.formatTriggerSource(null))
        assertEquals("Emergency SOS", SafeMeshDisplayFormatters.formatTriggerSource("unknown_source"))
    }

    @Test
    fun `formatSosLocationSummary maps location statuses cleanly`() {
        assertEquals("Live GPS location active", SafeMeshDisplayFormatters.formatSosLocationSummary("live_gps"))
        assertEquals("Using last known device location", SafeMeshDisplayFormatters.formatSosLocationSummary("last_known"))
        assertEquals("Location unavailable at trigger", SafeMeshDisplayFormatters.formatSosLocationSummary("unavailable"))
        assertEquals("Checking location status", SafeMeshDisplayFormatters.formatSosLocationSummary(null))
    }
}
