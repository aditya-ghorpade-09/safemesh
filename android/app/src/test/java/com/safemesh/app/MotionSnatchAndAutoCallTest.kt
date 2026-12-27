package com.safemesh.app

import com.safemesh.app.call.AttemptedAutoCallStore
import com.safemesh.app.call.AutoCallContactSelector
import com.safemesh.app.call.AutoCallResult
import com.safemesh.app.call.AutoEmergencyCallCoordinator
import com.safemesh.app.call.EmergencyCallGateway
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.motion.MotionSampleOutcome
import com.safemesh.app.motion.MotionSnatchConstants
import com.safemesh.app.motion.MotionSnatchDetector
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeCallGateway(
    var telephony: Boolean = true,
    var permission: Boolean = true,
    var launchResult: Result<Unit> = Result.success(Unit),
) : EmergencyCallGateway {
    val calledNumbers = mutableListOf<String>()

    override fun hasTelephonyHardware(): Boolean = telephony
    override fun hasCallPhonePermission(): Boolean = permission
    override fun placeOutgoingCall(normalizedPhone: String): Result<Unit> {
        calledNumbers.add(normalizedPhone)
        return launchResult
    }
}

private class InMemoryAttemptedCallStore : AttemptedAutoCallStore {
    val attempted = mutableSetOf<String>()
    override fun hasAttempted(incidentId: String): Boolean = attempted.contains(incidentId)
    override fun markAttempted(incidentId: String) {
        attempted.add(incidentId)
    }

    override fun clear() {
        attempted.clear()
    }
}

class MotionSnatchAndAutoCallTest {

    @Test
    fun motionDetectorEnforcesThresholdCooldownCancellationActiveSosAndCountdownActivation() {
        val detector = MotionSnatchDetector()
        assertEquals(28.0, MotionSnatchConstants.DEFAULT_THRESHOLD_MPS2, 0.01)
        assertEquals(10_000L, MotionSnatchConstants.DEFAULT_COOLDOWN_MS)

        // Normal gravity / below 28.0 m/s^2 ignored
        assertEquals(
            MotionSampleOutcome.IGNORED_BELOW_THRESHOLD,
            detector.onAccelerationSample(0.0, 9.81, 0.0, nowMs = 1_000L, hasActiveSos = false),
        )
        assertFalse(detector.isCountdownActive())

        // Existing active SOS ignores spikes
        assertEquals(
            MotionSampleOutcome.IGNORED_ACTIVE_SOS,
            detector.onAccelerationSample(30.0, 0.0, 0.0, nowMs = 2_000L, hasActiveSos = true),
        )

        // Spike >= 28.0 m/s^2 starts 5-second countdown
        assertEquals(
            MotionSampleOutcome.TRIGGER_COUNTDOWN,
            detector.onAccelerationSample(20.0, 20.0, 5.0, nowMs = 5_000L, hasActiveSos = false),
        )
        assertTrue(detector.isCountdownActive())
        assertEquals(5, detector.currentSecondsRemaining())

        // Another spike during countdown is ignored
        assertEquals(
            MotionSampleOutcome.IGNORED_COUNTDOWN_IN_PROGRESS,
            detector.onAccelerationSample(35.0, 0.0, 0.0, nowMs = 6_000L, hasActiveSos = false),
        )

        // Cancel stops pending SOS without PIN and starts cooldown from cancel time
        assertTrue(detector.cancelCountdown(nowMs = 7_000L))
        assertFalse(detector.isCountdownActive())
        assertEquals(0, detector.currentSecondsRemaining())

        // Within 10s cooldown -> ignored
        assertEquals(
            MotionSampleOutcome.IGNORED_COOLDOWN,
            detector.onAccelerationSample(35.0, 0.0, 0.0, nowMs = 16_999L, hasActiveSos = false),
        )

        // After >= 10s cooldown -> triggers countdown and 5 ticks expire -> activates SOS
        assertEquals(
            MotionSampleOutcome.TRIGGER_COUNTDOWN,
            detector.onAccelerationSample(35.0, 0.0, 0.0, nowMs = 17_000L, hasActiveSos = false),
        )
        repeat(4) {
            assertFalse(detector.tickCountdownSecond(hasActiveSos = false))
        }
        assertTrue(detector.tickCountdownSecond(hasActiveSos = false))
        assertFalse(detector.isCountdownActive())
    }

    @Test
    fun sosRepositorySendsMotionDetectionTriggerSource() {
        var capturedTriggerSource: String? = null
        val transport = object : SupabaseRestTransport {
            override fun request(
                method: String,
                pathWithQuery: String,
                accessToken: String,
                jsonBody: String?,
                extraHeaders: Map<String, String>,
            ): RestResponse {
                capturedTriggerSource = JSONObject(jsonBody!!).getString("trigger_source")
                return RestResponse(
                    201,
                    """{"created":true,"duplicate_prevented":false,"incident":{"id":"inc-motion-1","citizen_id":"u-1","status":"active","trigger_source":"motion_detection","location_status":"live_gps","triggered_at":"2026-12-25T16:00:00Z"}}""",
                )
            }
        }
        val repo = SosRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )
        val res = repo.dispatchSos(
            capturedLocation = CapturedSosLocation(
                locationStatus = "live_gps",
                latitude = 12.9716,
                longitude = 77.5946,
                accuracyMeters = 5.0,
                recordedAtIso = "2026-12-25T16:00:00Z",
                statusMessage = "Live",
            ),
            triggerSource = "motion_detection",
        )
        assertTrue(res is SosDispatchResult.Active)
        assertEquals("motion_detection", capturedTriggerSource)
    }

    @Test
    fun autoCallSelectsHighestPriorityContactEnforcesGuardsAndIsIdempotentPerIncident() {
        val contacts = listOf(
            EmergencyContact("c2", "u-1", "Backup", "+15550100002", priorityOrder = 2),
            EmergencyContact("c1", "u-1", "Primary", " +1 (555) 010-0001 ", priorityOrder = 1),
        )
        val selected = AutoCallContactSelector.selectFirstCallableContact(contacts)
        assertEquals("Primary", selected?.contact?.name)
        assertEquals("+15550100001", selected?.normalizedPhone)
        assertNull(AutoCallContactSelector.selectFirstCallableContact(emptyList()))

        // Missing CALL_PHONE permission -> does not place call
        val missingPermGw = FakeCallGateway(permission = false)
        val missingPermCoord = AutoEmergencyCallCoordinator(missingPermGw, InMemoryAttemptedCallStore())
        val permRes = missingPermCoord.attemptAutoCallForNewIncident("inc-1", true, true, contacts)
        assertTrue(permRes is AutoCallResult.PermissionMissing)
        assertEquals(0, missingPermGw.calledNumbers.size)

        // Missing contact -> NoValidContact
        val noContactGw = FakeCallGateway()
        val noContactCoord = AutoEmergencyCallCoordinator(noContactGw, InMemoryAttemptedCallStore())
        assertTrue(noContactCoord.attemptAutoCallForNewIncident("inc-2", true, true, emptyList()) is AutoCallResult.NoValidContact)
        assertEquals(0, noContactGw.calledNumbers.size)

        // Disabled -> Disabled
        val disabledGw = FakeCallGateway()
        assertTrue(
            AutoEmergencyCallCoordinator(disabledGw, InMemoryAttemptedCallStore())
                .attemptAutoCallForNewIncident("inc-3", true, false, contacts) is AutoCallResult.Disabled,
        )
        assertEquals(0, disabledGw.calledNumbers.size)

        // Valid new activation calls #1 contact once, prevents duplicate on retry/rotation/already-active
        val okGw = FakeCallGateway()
        val store = InMemoryAttemptedCallStore()
        val okCoord = AutoEmergencyCallCoordinator(okGw, store)
        val firstRes = okCoord.attemptAutoCallForNewIncident("inc-4", true, true, contacts)
        assertTrue(firstRes is AutoCallResult.Initiated)
        assertEquals(listOf("+15550100001"), okGw.calledNumbers)

        val repeatRes = okCoord.attemptAutoCallForNewIncident("inc-4", true, true, contacts)
        assertTrue(repeatRes is AutoCallResult.AlreadyAttempted)
        assertEquals(1, okGw.calledNumbers.size)

        // Already-active incident (e.g. session restore) never calls
        assertTrue(okCoord.attemptAutoCallForNewIncident("inc-5", false, true, contacts) is AutoCallResult.AlreadyAttempted)
        assertEquals(1, okGw.calledNumbers.size)

        // Rejected by Android OS reports failure without claiming initiated
        val rejectedGw = FakeCallGateway(launchResult = Result.failure(SecurityException("bg start blocked")))
        val rejectedRes = AutoEmergencyCallCoordinator(rejectedGw, InMemoryAttemptedCallStore())
            .attemptAutoCallForNewIncident("inc-6", true, true, contacts)
        assertTrue(rejectedRes is AutoCallResult.RejectedBySystem)
    }
}
