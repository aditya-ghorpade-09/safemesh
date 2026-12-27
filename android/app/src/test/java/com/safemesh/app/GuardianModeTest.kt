package com.safemesh.app

import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.fcm.SafeMeshNotificationManager
import com.safemesh.app.guardian.AcceptedIncidentLocationResult
import com.safemesh.app.guardian.GuardianAssignmentActionResult
import com.safemesh.app.guardian.GuardianAssignmentStatus
import com.safemesh.app.guardian.GuardianAssignmentsLoadResult
import com.safemesh.app.guardian.GuardianGeoMath
import com.safemesh.app.guardian.GuardianLocationEngine
import com.safemesh.app.guardian.GuardianLocationGateway
import com.safemesh.app.guardian.GuardianLocationSample
import com.safemesh.app.guardian.GuardianLocationUploadResult
import com.safemesh.app.guardian.GuardianModeUiState
import com.safemesh.app.guardian.GuardianProfileUpdateResult
import com.safemesh.app.guardian.GuardianRepository
import com.safemesh.app.guardian.GuardianScheduler
import com.safemesh.app.guardian.GuardianSharingStopReason
import com.safemesh.app.location.CancellableScheduledTask
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class RecordingGuardianTransport(
    var handler: (method: String, path: String, body: String?) -> RestResponse,
) : SupabaseRestTransport {
    val calls = mutableListOf<Triple<String, String, String?>>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        calls.add(Triple(method, pathWithQuery, jsonBody))
        return handler(method, pathWithQuery, jsonBody)
    }
}

private class FakeGuardianScheduler : GuardianScheduler {
    data class Delayed(val delayMs: Long, val task: () -> Unit, var cancelled: Boolean = false)

    val delayed = mutableListOf<Delayed>()
    var rejectAsync: Boolean = false

    override fun tryExecuteAsync(task: () -> Unit): Boolean {
        if (rejectAsync) return false
        task()
        return true
    }

    override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
        val item = Delayed(delayMs, task)
        delayed.add(item)
        return object : CancellableScheduledTask {
            override fun cancel() {
                item.cancelled = true
            }
        }
    }

    fun runLastNonCancelled(): Long? {
        val next = delayed.lastOrNull { !it.cancelled } ?: return null
        delayed.remove(next)
        next.task()
        return next.delayMs
    }
}

private class FakeGuardianGateway : GuardianLocationGateway {
    var validSession: Boolean = true
    var locationPermission: Boolean = true
    var locationEnabled: Boolean = true
    var initialLastKnown: GuardianLocationSample? = null
    var uploadHandler: (GuardianLocationSample) -> GuardianLocationUploadResult = { sample ->
        GuardianLocationUploadResult.Uploaded("2026-12-25T12:00:00Z")
    }

    var startCalls = 0
    var stopCalls = 0
    val uploadedSamples = mutableListOf<GuardianLocationSample>()
    val transientErrors = mutableListOf<String>()
    val stopReasons = mutableListOf<GuardianSharingStopReason>()
    private var fixListener: ((GuardianLocationSample) -> Unit)? = null

    override fun hasValidSession(): Boolean = validSession
    override fun hasLocationPermission(): Boolean = locationPermission
    override fun isLocationEnabled(): Boolean = locationEnabled
    override fun currentFreshLastKnownFix(): GuardianLocationSample? = initialLastKnown

    override fun uploadDiscoveryLocation(sample: GuardianLocationSample): GuardianLocationUploadResult {
        uploadedSamples.add(sample)
        return uploadHandler(sample)
    }

    override fun startLocationUpdates(onFix: (GuardianLocationSample) -> Unit): Boolean {
        startCalls++
        fixListener = onFix
        return true
    }

    override fun stopLocationUpdates() {
        stopCalls++
        fixListener = null
    }

    override fun onUploadSucceeded(recordedAtIso: String, accuracyMeters: Double?) = Unit

    override fun onUploadTransientError(message: String) {
        transientErrors.add(message)
    }

    override fun onSharingStopped(reason: GuardianSharingStopReason, message: String?) {
        stopReasons.add(reason)
    }

    fun emitFix(sample: GuardianLocationSample) {
        fixListener?.invoke(sample)
    }
}

class GuardianModeTest {

    @Test
    fun repositoryUpdatesGuardianProfileAndEnforcesUnavailableWhenDisabled() {
        val transport = RecordingGuardianTransport { _, _, body ->
            val obj = JSONObject(body!!)
            val enabled = obj.getBoolean("is_guardian_mode_enabled")
            val availability = obj.getString("guardian_availability")
            RestResponse(
                200,
                """[{"id":"u-1","full_name":"Guardian User","is_guardian_mode_enabled":$enabled,"guardian_availability":"$availability","has_safety_pin":true}]""",
            )
        }
        val repo = GuardianRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )

        // Even if caller passes available while disabled, repository enforces unavailable
        val disabledRes = repo.updateGuardianProfileStatus(
            enabled = false,
            availability = GuardianModeUiState.AVAILABILITY_AVAILABLE,
        )
        assertTrue(disabledRes is GuardianProfileUpdateResult.Updated)
        val disabledPayload = JSONObject(transport.calls[0].third!!)
        assertFalse(disabledPayload.getBoolean("is_guardian_mode_enabled"))
        assertEquals("unavailable", disabledPayload.getString("guardian_availability"))

        val enabledRes = repo.updateGuardianProfileStatus(
            enabled = true,
            availability = GuardianModeUiState.AVAILABILITY_AVAILABLE,
        )
        assertTrue(enabledRes is GuardianProfileUpdateResult.Updated)
        val profile = (enabledRes as GuardianProfileUpdateResult.Updated).profile
        assertTrue(profile.isGuardianModeEnabled)
        assertEquals("available", profile.guardianAvailability)
    }

    @Test
    fun repositoryValidatesAndPostsExactUpdateGuardianLocationContract() {
        val clockMs = 1_700_000_000_000L
        val transport = RecordingGuardianTransport { _, _, _ ->
            RestResponse(200, """{"updated":true}""")
        }
        val repo = GuardianRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
            nowMsProvider = { clockMs },
        )

        // Mock / stale fixes rejected locally before network call
        val mockRes = repo.updateGuardianDiscoveryLocation(
            GuardianLocationSample(12.97, 77.59, 5.0, clockMs - 500L, isMock = true),
        )
        assertTrue(mockRes is GuardianLocationUploadResult.InvalidSample)
        assertEquals(0, transport.calls.size)

        val staleRes = repo.updateGuardianDiscoveryLocation(
            GuardianLocationSample(12.97, 77.59, 5.0, clockMs - 150_000L, isMock = false),
        )
        assertTrue(staleRes is GuardianLocationUploadResult.InvalidSample)
        assertEquals(0, transport.calls.size)

        // Valid fix posts to /functions/v1/update-guardian-location
        val okRes = repo.updateGuardianDiscoveryLocation(
            GuardianLocationSample(12.9716, 77.5946, 12.0, clockMs - 1_000L, isMock = false),
        )
        assertTrue(okRes is GuardianLocationUploadResult.Uploaded)
        assertEquals("/functions/v1/update-guardian-location", transport.calls[0].second)
        val body = JSONObject(transport.calls[0].third!!)
        assertEquals(12.9716, body.getDouble("latitude"), 0.0001)
        assertEquals(77.5946, body.getDouble("longitude"), 0.0001)
        assertEquals(12.0, body.getDouble("accuracy_meters"), 0.0001)
        assertTrue(body.getString("recorded_at").isNotBlank())

        // 403 maps cleanly to NotAvailable
        transport.handler = { _, _, _ ->
            RestResponse(403, """{"error":"Discovery location can only be updated when Guardian Mode is enabled"}""")
        }
        val res403 = repo.updateGuardianDiscoveryLocation(
            GuardianLocationSample(12.9716, 77.5946, 12.0, clockMs - 500L, isMock = false),
        )
        assertTrue(res403 is GuardianLocationUploadResult.NotAvailable)
    }

    @Test
    fun engineAvoidsDuplicateUpdatesAndHonorsMovementAndHeartbeatIntervals() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeGuardianGateway()
        val scheduler = FakeGuardianScheduler()
        val engine = GuardianLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start()
        assertTrue(engine.isRunning())

        // First fix uploads immediately
        gateway.emitFix(GuardianLocationSample(12.9716, 77.5946, 8.0, clockMs - 500L, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)

        // Duplicate fix with same recordedAtEpochMs is ignored completely
        clockMs += 70_000L
        gateway.emitFix(GuardianLocationSample(12.9716, 77.5946, 8.0, clockMs - 70_500L, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)

        // Stationary fix at +70s (< 120s heartbeat, moved < 15m) is deferred instead of uploaded immediately
        gateway.emitFix(GuardianLocationSample(12.97162, 77.59462, 8.0, clockMs - 200L, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)
        assertTrue(scheduler.delayed.any { !it.cancelled && it.delayMs == 50_000L })

        // At +120s total, heartbeat flushes the stationary update
        clockMs += 50_000L
        scheduler.runLastNonCancelled()
        assertEquals(2, gateway.uploadedSamples.size)

        // Moving > 15m after 60s uploads immediately
        clockMs += 60_000L
        val movedLat = 12.9722 // ~64m north
        assertTrue(GuardianGeoMath.distanceMeters(12.97162, 77.59462, movedLat, 77.59462) > 15.0)
        gateway.emitFix(GuardianLocationSample(movedLat, 77.59462, 6.0, clockMs - 100L, isMock = false))
        assertEquals(3, gateway.uploadedSamples.size)
    }

    @Test
    fun engineStopsOnPermissionLossGpsDisabledServer403AndSignOut() {
        val clockMs = 1_700_000_000_000L

        // Denied permission prevents start
        val gwDenied = FakeGuardianGateway().apply { locationPermission = false }
        val engineDenied = GuardianLocationEngine(gwDenied, FakeGuardianScheduler(), nowMsProvider = { clockMs })
        engineDenied.start()
        assertFalse(engineDenied.isRunning())
        assertEquals(listOf(GuardianSharingStopReason.PERMISSION_REVOKED), gwDenied.stopReasons)

        // Disabled GPS stops active sharing on next check
        val gwGpsOff = FakeGuardianGateway()
        val engineGpsOff = GuardianLocationEngine(gwGpsOff, FakeGuardianScheduler(), nowMsProvider = { clockMs })
        engineGpsOff.start()
        gwGpsOff.locationEnabled = false
        gwGpsOff.emitFix(GuardianLocationSample(12.97, 77.59, 5.0, clockMs - 100L, isMock = false))
        assertFalse(engineGpsOff.isRunning())
        assertEquals(listOf(GuardianSharingStopReason.GPS_DISABLED), gwGpsOff.stopReasons)

        // 403 NotAvailable from backend stops sharing cleanly
        val gw403 = FakeGuardianGateway().apply {
            uploadHandler = { GuardianLocationUploadResult.NotAvailable("Guardian mode off") }
        }
        val engine403 = GuardianLocationEngine(gw403, FakeGuardianScheduler(), nowMsProvider = { clockMs })
        engine403.start()
        gw403.emitFix(GuardianLocationSample(12.97, 77.59, 5.0, clockMs - 100L, isMock = false))
        assertFalse(engine403.isRunning())
        assertEquals(listOf(GuardianSharingStopReason.NOT_AVAILABLE_ON_SERVER), gw403.stopReasons)

        // Transient error keeps running and schedules bounded retry; explicit stop cancels retries
        val schedRetry = FakeGuardianScheduler()
        val gwTransient = FakeGuardianGateway().apply {
            uploadHandler = { GuardianLocationUploadResult.TransientError("offline") }
        }
        val engineTransient = GuardianLocationEngine(gwTransient, schedRetry, nowMsProvider = { clockMs })
        engineTransient.start()
        gwTransient.emitFix(GuardianLocationSample(12.97, 77.59, 5.0, clockMs - 100L, isMock = false))
        assertTrue(engineTransient.isRunning())
        assertEquals(1, gwTransient.transientErrors.size)
        assertTrue(schedRetry.delayed.any { !it.cancelled && it.delayMs == 15_000L })

        engineTransient.stop(GuardianSharingStopReason.SIGNED_OUT)
        assertFalse(engineTransient.isRunning())
        assertTrue(schedRetry.delayed.all { it.cancelled })
    }

    @Test
    fun stopWaitsForInFlightUploadBeforeClearingProfileAndBlocksPostStopUpdates() {
        val clockMs = 1_700_000_000_000L
        val uploadExecutor = Executors.newSingleThreadExecutor()
        val profileExecutor = Executors.newSingleThreadExecutor()
        try {
            val timeline = Collections.synchronizedList(mutableListOf<String>())
            val uploadEntered = CountDownLatch(1)
            val allowUploadFinish = CountDownLatch(1)
            val profilePatchFinished = CountDownLatch(1)
            val uploadCount = AtomicInteger(0)

            val asyncScheduler = object : GuardianScheduler {
                val delayed = mutableListOf<FakeGuardianScheduler.Delayed>()
                override fun tryExecuteAsync(task: () -> Unit): Boolean {
                    uploadExecutor.execute(task)
                    return true
                }

                override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
                    val item = FakeGuardianScheduler.Delayed(delayMs, task)
                    delayed.add(item)
                    return object : CancellableScheduledTask {
                        override fun cancel() {
                            item.cancelled = true
                        }
                    }
                }
            }

            val gateway = FakeGuardianGateway().apply {
                uploadHandler = {
                    val n = uploadCount.incrementAndGet()
                    timeline.add("upload_start_$n")
                    uploadEntered.countDown()
                    allowUploadFinish.await(3, TimeUnit.SECONDS)
                    timeline.add("upload_finish_$n")
                    GuardianLocationUploadResult.Uploaded("2026-12-25T12:00:00Z")
                }
            }

            val engine = GuardianLocationEngine(gateway, asyncScheduler, nowMsProvider = { clockMs })
            engine.start()
            val gen = engine.currentGeneration()
            assertTrue(gen > 0L)

            // Trigger an upload that blocks in flight
            gateway.emitFix(GuardianLocationSample(12.9716, 77.5946, 5.0, clockMs - 500L, isMock = false))
            assertTrue(uploadEntered.await(2, TimeUnit.SECONDS))

            // User taps Stop Location Sharing (or Sign Out) while upload #1 is still in flight
            engine.stop(GuardianSharingStopReason.EXPLICIT_STOP)
            assertFalse(engine.isRunning())

            // Any late GPS fixes or manual refresh callbacks after stop must be ignored immediately
            gateway.emitFix(GuardianLocationSample(12.9720, 77.5950, 5.0, clockMs - 100L, isMock = false))
            assertFalse(
                engine.submitManualFix(
                    gen,
                    GuardianLocationSample(12.9721, 77.5951, 5.0, clockMs - 50L, isMock = false),
                ),
            )

            // Simulate backgroundExecutor awaiting in-flight upload before PATCHing profile unavailable
            profileExecutor.execute {
                val drained = engine.awaitNoUploadInFlight(3_000L)
                assertTrue(drained)
                timeline.add("profile_unavailable_patch")
                profilePatchFinished.countDown()
            }

            // Profile PATCH must NOT run before the in-flight upload completes
            Thread.sleep(60)
            assertFalse(timeline.contains("profile_unavailable_patch"))

            // Finish in-flight upload -> profile PATCH now executes strictly afterward
            allowUploadFinish.countDown()
            assertTrue(profilePatchFinished.await(2, TimeUnit.SECONDS))

            // Run any delayed callbacks that might have existed -> zero post-stop uploads
            asyncScheduler.delayed.forEach { it.task() }
            Thread.sleep(30)

            assertEquals(1, uploadCount.get())
            assertEquals(
                listOf("upload_start_1", "upload_finish_1", "profile_unavailable_patch"),
                timeline,
            )
            assertEquals(1, gateway.stopCalls)
        } finally {
            uploadExecutor.shutdownNow()
            profileExecutor.shutdownNow()
        }
    }

    @Test
    fun repositoryFetchesAndParsesOwnGuardianAssignments() {
        val transport = RecordingGuardianTransport { method, path, _ ->
            assertEquals("GET", method)
            assertTrue(path.startsWith("/rest/v1/guardian_assignments?"))
            assertTrue(path.contains("guardian_id=eq.u-1"))
            RestResponse(
                200,
                """
                [
                  {
                    "id":"asg-1",
                    "incident_id":"inc-1",
                    "guardian_id":"u-1",
                    "status":"notified",
                    "distance_meters":42.5,
                    "accepted_with_concurrent_warning":false,
                    "notified_at":"2026-12-25T10:00:00Z",
                    "responded_at":null,
                    "withdrawn_at":null,
                    "expired_at":null
                  },
                  {
                    "id":"asg-2",
                    "incident_id":"inc-2",
                    "guardian_id":"u-1",
                    "status":"accepted",
                    "distance_meters":18.0,
                    "accepted_with_concurrent_warning":true,
                    "notified_at":"2026-12-25T09:50:00Z",
                    "responded_at":"2026-12-25T09:51:00Z",
                    "withdrawn_at":null,
                    "expired_at":null
                  }
                ]
                """.trimIndent(),
            )
        }
        val repo = GuardianRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )

        val res = repo.fetchOwnAssignments()
        assertTrue(res is GuardianAssignmentsLoadResult.Loaded)
        val items = (res as GuardianAssignmentsLoadResult.Loaded).assignments
        assertEquals(2, items.size)
        assertEquals(GuardianAssignmentStatus.NOTIFIED, items[0].status)
        assertEquals(42.5, items[0].distanceMeters ?: 0.0, 0.01)
        assertFalse(items[0].acceptedWithConcurrentWarning)
        assertEquals(GuardianAssignmentStatus.ACCEPTED, items[1].status)
        assertTrue(items[1].acceptedWithConcurrentWarning)
        assertEquals("2026-12-25T09:51:00Z", items[1].respondedAt)
    }

    @Test
    fun repositoryHandlesAssignmentRespondConcurrentWarningAcceptRejectAndWithdraw() {
        val transport = RecordingGuardianTransport { _, path, body ->
            val payload = JSONObject(body!!)
            when (path) {
                "/rest/v1/rpc/respond_to_guardian_assignment" -> {
                    when (payload.getString("p_decision")) {
                        "accepted" -> {
                            if (!payload.getBoolean("p_acknowledge_concurrent")) {
                                RestResponse(
                                    200,
                                    """{"accepted":false,"warning_required":true,"concurrent_active_incidents":2}""",
                                )
                            } else {
                                RestResponse(
                                    200,
                                    """{"accepted":true,"accepted_with_concurrent_warning":true,"concurrent_active_incidents":2}""",
                                )
                            }
                        }
                        "rejected" -> RestResponse(200, """{"rejected":true}""")
                        else -> RestResponse(400, """{"message":"bad decision"}""")
                    }
                }
                "/rest/v1/rpc/withdraw_from_guardian_assignment" -> RestResponse(200, "true")
                else -> RestResponse(404, "[]")
            }
        }
        val repo = GuardianRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )

        val warnRes = repo.respondToAssignment("inc-1", "accepted", acknowledgeConcurrent = false)
        assertEquals(GuardianAssignmentActionResult.ConcurrentWarningRequired(2), warnRes)

        val ackRes = repo.respondToAssignment("inc-1", "accepted", acknowledgeConcurrent = true)
        assertEquals(GuardianAssignmentActionResult.Accepted(withConcurrentWarning = true), ackRes)

        val rejectRes = repo.respondToAssignment("inc-2", "rejected", rejectionReason = "Too far")
        assertEquals(GuardianAssignmentActionResult.Rejected, rejectRes)
        val rejectPayload = JSONObject(transport.calls[2].third!!)
        assertEquals("Too far", rejectPayload.getString("p_rejection_reason"))

        val withdrawRes = repo.withdrawFromAssignment("inc-1", withdrawalReason = "Handed off")
        assertEquals(GuardianAssignmentActionResult.Withdrawn, withdrawRes)
        val withdrawPayload = JSONObject(transport.calls[3].third!!)
        assertEquals("inc-1", withdrawPayload.getString("p_incident_id"))
        assertEquals("Handed off", withdrawPayload.getString("p_withdrawal_reason"))
    }

    @Test
    fun repositoryFetchesAcceptedIncidentLocationPreferringLatestStreamAndEnforcesActiveStatus() {
        var incidentStatus = "active"
        var includeLocationUpdate = true
        val transport = RecordingGuardianTransport { _, path, _ ->
            when {
                path.startsWith("/rest/v1/incidents?") -> {
                    if (incidentStatus == "missing") {
                        RestResponse(200, "[]")
                    } else {
                        RestResponse(
                            200,
                            """
                            [
                              {
                                "id":"inc-9",
                                "status":"$incidentStatus",
                                "trigger_source":"manual_sos",
                                "location_status":"live_gps",
                                "initial_latitude":12.9700,
                                "initial_longitude":77.5900,
                                "initial_accuracy_meters":15.0,
                                "initial_location_recorded_at":"2026-12-25T10:00:00Z",
                                "triggered_at":"2026-12-25T10:00:00Z"
                              }
                            ]
                            """.trimIndent(),
                        )
                    }
                }
                path.startsWith("/rest/v1/location_updates?") -> {
                    if (includeLocationUpdate) {
                        RestResponse(
                            200,
                            """
                            [
                              {
                                "latitude":12.9725,
                                "longitude":77.5960,
                                "accuracy_meters":5.5,
                                "location_source":"live_gps",
                                "recorded_at":"2026-12-25T10:01:30Z"
                              }
                            ]
                            """.trimIndent(),
                        )
                    } else {
                        RestResponse(200, "[]")
                    }
                }
                else -> RestResponse(404, "[]")
            }
        }
        val repo = GuardianRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "u-1" },
        )

        // Prefers latest location_updates coordinates when active
        val streamRes = repo.fetchAcceptedIncidentLocation("inc-9")
        assertTrue(streamRes is AcceptedIncidentLocationResult.Found)
        val streamLoc = (streamRes as AcceptedIncidentLocationResult.Found).location
        assertEquals(12.9725, streamLoc.latitude ?: 0.0, 0.0001)
        assertEquals(77.5960, streamLoc.longitude ?: 0.0, 0.0001)
        assertEquals(5.5, streamLoc.accuracyMeters ?: 0.0, 0.01)
        assertEquals("2026-12-25T10:01:30Z", streamLoc.recordedAtIso)

        // Falls back to incidents initial_* when location_updates is empty
        includeLocationUpdate = false
        val fallbackRes = repo.fetchAcceptedIncidentLocation("inc-9")
        assertTrue(fallbackRes is AcceptedIncidentLocationResult.Found)
        val fallbackLoc = (fallbackRes as AcceptedIncidentLocationResult.Found).location
        assertEquals(12.9700, fallbackLoc.latitude ?: 0.0, 0.0001)
        assertEquals(77.5900, fallbackLoc.longitude ?: 0.0, 0.0001)
        assertEquals("2026-12-25T10:00:00Z", fallbackLoc.recordedAtIso)

        // Inactive incident returns UnavailableOrClosed
        incidentStatus = "cancelled"
        assertEquals(
            AcceptedIncidentLocationResult.UnavailableOrClosed,
            repo.fetchAcceptedIncidentLocation("inc-9"),
        )

        // Empty result returns UnavailableOrClosed
        incidentStatus = "missing"
        assertEquals(
            AcceptedIncidentLocationResult.UnavailableOrClosed,
            repo.fetchAcceptedIncidentLocation("inc-9"),
        )
    }

    @Test
    fun notificationTapResolutionRoutesGuardianRecipientOnlyWhenIncidentPresent() {
        val guardianTap = SafeMeshNotificationManager.resolveSosNotificationTap(
            incidentIdExtra = "inc-123",
            triggerSourceExtra = "manual_sos",
            notificationTypeExtra = "sos_alert",
            recipientTypeExtra = "guardian",
        )
        assertEquals("inc-123", guardianTap.incidentId)
        assertEquals("guardian", guardianTap.recipientType)
        assertTrue(guardianTap.openGuardianAssignments)

        val emergencyContactTap = SafeMeshNotificationManager.resolveSosNotificationTap(
            incidentIdExtra = "inc-123",
            triggerSourceExtra = "manual_sos",
            notificationTypeExtra = "sos_alert",
            recipientTypeExtra = "emergency_contact",
        )
        assertEquals("inc-123", emergencyContactTap.incidentId)
        assertFalse(emergencyContactTap.openGuardianAssignments)

        val missingIncidentTap = SafeMeshNotificationManager.resolveSosNotificationTap(
            incidentIdExtra = "   ",
            triggerSourceExtra = null,
            notificationTypeExtra = "sos_alert",
            recipientTypeExtra = "guardian",
        )
        assertNull(missingIncidentTap.incidentId)
        assertFalse(missingIncidentTap.openGuardianAssignments)
    }

    @Test
    fun parseSosNotificationTapHandlesForegroundBackgroundCitizenMissingAndUnknownInputs() {
        val sampleIncidentId = "20ed2654-a7b7-4656-93be-37486f73cc83"

        // 1. Foreground Guardian notification extras (extra_*)
        val fgGuardianMap = mapOf(
            SafeMeshNotificationManager.EXTRA_INCIDENT_ID to sampleIncidentId,
            SafeMeshNotificationManager.EXTRA_RECIPIENT_TYPE to "guardian",
            SafeMeshNotificationManager.EXTRA_TRIGGER_SOURCE to "manual_sos",
            SafeMeshNotificationManager.EXTRA_NOTIFICATION_TYPE to "sos_alert",
        )
        val fgGuardian = SafeMeshNotificationManager.parseSosNotificationTap { fgGuardianMap[it] }
        assertEquals(sampleIncidentId, fgGuardian.incidentId)
        assertEquals("guardian", fgGuardian.recipientType)
        assertEquals("manual_sos", fgGuardian.triggerSource)
        assertEquals("sos_alert", fgGuardian.notificationType)
        assertTrue(fgGuardian.openGuardianAssignments)

        // 2. Background/terminated Guardian raw FCM data extras
        val bgGuardianMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_INCIDENT_ID to sampleIncidentId,
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "guardian",
            SafeMeshNotificationManager.RAW_FCM_TRIGGER_SOURCE to "safe_timer",
            SafeMeshNotificationManager.RAW_FCM_NOTIFICATION_TYPE to "sos_alert",
        )
        val bgGuardian = SafeMeshNotificationManager.parseSosNotificationTap { bgGuardianMap[it] }
        assertEquals(sampleIncidentId, bgGuardian.incidentId)
        assertEquals("guardian", bgGuardian.recipientType)
        assertEquals("safe_timer", bgGuardian.triggerSource)
        assertEquals("sos_alert", bgGuardian.notificationType)
        assertTrue(bgGuardian.openGuardianAssignments)

        // 3. Citizen / emergency contact routing preserves incident metadata without opening Guardian Mode
        val citizenBgMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_INCIDENT_ID to sampleIncidentId,
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "emergency_contact",
            SafeMeshNotificationManager.RAW_FCM_TRIGGER_SOURCE to "manual_sos",
            SafeMeshNotificationManager.RAW_FCM_NOTIFICATION_TYPE to "sos_alert",
        )
        val citizenBg = SafeMeshNotificationManager.parseSosNotificationTap { citizenBgMap[it] }
        assertEquals(sampleIncidentId, citizenBg.incidentId)
        assertEquals("emergency_contact", citizenBg.recipientType)
        assertEquals("manual_sos", citizenBg.triggerSource)
        assertFalse(citizenBg.openGuardianAssignments)

        // 4. Missing, invalid, or malformed extra reading never crashes or opens Guardian Mode
        val missingIncidentMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "guardian",
            SafeMeshNotificationManager.RAW_FCM_NOTIFICATION_TYPE to "sos_alert",
        )
        val missingIncident = SafeMeshNotificationManager.parseSosNotificationTap { missingIncidentMap[it] }
        assertNull(missingIncident.incidentId)
        assertFalse(missingIncident.openGuardianAssignments)

        val invalidIncidentMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_INCIDENT_ID to "null",
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "guardian",
        )
        val nullStringIncident = SafeMeshNotificationManager.parseSosNotificationTap { invalidIncidentMap[it] }
        assertNull(nullStringIncident.incidentId)
        assertFalse(nullStringIncident.openGuardianAssignments)

        val malformedIncidentMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_INCIDENT_ID to "../bad id",
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "guardian",
        )
        val malformedIncident = SafeMeshNotificationManager.parseSosNotificationTap { malformedIncidentMap[it] }
        assertNull(malformedIncident.incidentId)
        assertFalse(malformedIncident.openGuardianAssignments)

        val throwingLookup = SafeMeshNotificationManager.parseSosNotificationTap { key ->
            if (key == SafeMeshNotificationManager.EXTRA_INCIDENT_ID) {
                throw IllegalStateException("Malformed parcelable extra")
            }
            null
        }
        assertNull(throwingLookup.incidentId)
        assertFalse(throwingLookup.openGuardianAssignments)

        // Null Intent returns safe empty target
        val nullIntentTarget = SafeMeshNotificationManager.parseSosNotificationTap(null as android.content.Intent?)
        assertNull(nullIntentTarget.incidentId)
        assertFalse(nullIntentTarget.openGuardianAssignments)

        // 5. Unknown recipient type never routes to Guardian Mode
        val unknownRecipientMap = mapOf(
            SafeMeshNotificationManager.RAW_FCM_INCIDENT_ID to sampleIncidentId,
            SafeMeshNotificationManager.RAW_FCM_RECIPIENT_TYPE to "unknown_role",
        )
        val unknownRecipient = SafeMeshNotificationManager.parseSosNotificationTap { unknownRecipientMap[it] }
        assertEquals(sampleIncidentId, unknownRecipient.incidentId)
        assertEquals("unknown_role", unknownRecipient.recipientType)
        assertFalse(unknownRecipient.openGuardianAssignments)
    }
}
