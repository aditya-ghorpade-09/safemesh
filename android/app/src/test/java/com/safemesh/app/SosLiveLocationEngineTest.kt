package com.safemesh.app

import com.safemesh.app.data.ActiveIncidentFetchResult
import com.safemesh.app.data.LocationUploadResult
import com.safemesh.app.data.LocationUploadSample
import com.safemesh.app.data.SosIncident
import com.safemesh.app.location.CancellableScheduledTask
import com.safemesh.app.location.LiveLocationGateway
import com.safemesh.app.location.LiveLocationTelemetry
import com.safemesh.app.location.LiveTrackingScheduler
import com.safemesh.app.location.LocationListenerRegistry
import com.safemesh.app.location.SosLiveLocationEngine
import com.safemesh.app.location.SosLiveTrackingStartPolicy
import com.safemesh.app.location.StopTrackingReason
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeTrackingScheduler : LiveTrackingScheduler {
    data class ScheduledItem(
        val delayMs: Long,
        val task: () -> Unit,
        var cancelled: Boolean = false,
    )

    val delayedTasks = mutableListOf<ScheduledItem>()
    var asyncEnqueueHandler: ((() -> Unit) -> Boolean)? = null

    override fun executeAsync(task: () -> Unit) {
        task()
    }

    override fun tryExecuteAsync(task: () -> Unit): Boolean {
        val handler = asyncEnqueueHandler
        return if (handler != null) {
            handler(task)
        } else {
            executeAsync(task)
            true
        }
    }

    override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
        val item = ScheduledItem(delayMs = delayMs, task = task)
        delayedTasks.add(item)
        return object : CancellableScheduledTask {
            override fun cancel() {
                item.cancelled = true
            }
        }
    }

    fun runNextNonCancelledDelayed(): Long? {
        val next = delayedTasks.firstOrNull { !it.cancelled } ?: return null
        delayedTasks.remove(next)
        next.task()
        return next.delayMs
    }

    fun activeDelayedDelays(): List<Long> =
        delayedTasks.filter { !it.cancelled }.map { it.delayMs }
}

private class FakeLiveLocationGateway : LiveLocationGateway {
    var validSession: Boolean = true
    var userId: String? = "citizen-1"
    var locationPermission: Boolean = true
    var verifiedIncidentResult: ActiveIncidentFetchResult = ActiveIncidentFetchResult.Found(
        SosIncident(
            id = "inc-1",
            citizenId = "citizen-1",
            status = "active",
            triggerSource = "manual_sos",
            locationStatus = "live_gps",
            triggeredAt = "2026-12-25T10:00:00Z",
        ),
    )
    var uploadHandler: (LocationUploadSample) -> LocationUploadResult = { sample ->
        LocationUploadResult.Uploaded("live_gps", "2026-12-25T10:00:00Z")
    }
    var lastKnownFix: LiveLocationTelemetry? = null
    var startUpdatesSuccess: Boolean = true

    val uploadedSamples = mutableListOf<LocationUploadSample>()
    var startLocationUpdatesCalls = 0
    var stopLocationUpdatesCalls = 0
    val stopReasons = mutableListOf<StopTrackingReason>()
    private var fixCallback: ((LiveLocationTelemetry) -> Unit)? = null

    override fun hasValidSession(): Boolean = validSession
    override fun currentUserId(): String? = userId
    override fun hasLocationPermission(): Boolean = locationPermission
    override fun fetchVerifiedActiveIncident(): ActiveIncidentFetchResult = verifiedIncidentResult

    override fun uploadLocation(sample: LocationUploadSample): LocationUploadResult {
        uploadedSamples.add(sample)
        return uploadHandler(sample)
    }

    override fun currentLastKnownFix(): LiveLocationTelemetry? = lastKnownFix

    override fun startLocationUpdates(onFix: (LiveLocationTelemetry) -> Unit): Boolean {
        startLocationUpdatesCalls += 1
        fixCallback = onFix
        return startUpdatesSuccess
    }

    override fun stopLocationUpdates() {
        stopLocationUpdatesCalls += 1
        fixCallback = null
    }

    override fun onStopRequested(reason: StopTrackingReason) {
        stopReasons.add(reason)
    }

    fun emitFix(fix: LiveLocationTelemetry) {
        fixCallback?.invoke(fix)
    }
}

class SosLiveLocationEngineTest {

    @Test
    fun startPolicyEnforcesForegroundGatingDuplicatesAndPermissions() {
        val activeInc = SosIncident("inc-1", "u-1", "active", "manual_sos", "live_gps", "2026-12-25T10:00:00Z")

        assertEquals(
            SosLiveTrackingStartPolicy.Decision.START_SERVICE,
            SosLiveTrackingStartPolicy.evaluateStart(activeInc, true, true, true, null),
        )
        assertEquals(
            SosLiveTrackingStartPolicy.Decision.ALREADY_ACTIVE,
            SosLiveTrackingStartPolicy.evaluateStart(activeInc, true, true, true, "inc-1"),
        )
        assertEquals(
            SosLiveTrackingStartPolicy.Decision.DEFER_UNTIL_FOREGROUND,
            SosLiveTrackingStartPolicy.evaluateStart(activeInc, true, true, false, null),
        )
        assertEquals(
            SosLiveTrackingStartPolicy.Decision.MISSING_PERMISSION,
            SosLiveTrackingStartPolicy.evaluateStart(activeInc, true, false, true, null),
        )
        assertEquals(
            SosLiveTrackingStartPolicy.Decision.NO_ACTIVE_INCIDENT,
            SosLiveTrackingStartPolicy.evaluateStart(activeInc.copy(status = "cancelled"), true, true, true, null),
        )
    }

    @Test
    fun duplicateStartIsIgnoredAfterActiveVerification() {
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { 1_700_000_000_000L })

        engine.start("inc-1")
        engine.start("inc-1")

        assertTrue(engine.isRunning())
        assertEquals("inc-1", engine.currentVerifiedIncidentId())
        assertEquals(1, gateway.startLocationUpdatesCalls)
    }

    @Test
    fun minimumUploadIntervalEnforces10sSpacing() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start("inc-1")

        // First fix uploads immediately
        gateway.emitFix(LiveLocationTelemetry(12.9716, 77.5946, 5.0, clockMs - 500L, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)

        // Second fix 3s later is throttled (scheduled for 7s remaining), not uploaded immediately
        clockMs += 3_000L
        gateway.emitFix(LiveLocationTelemetry(12.9717, 77.5947, 4.0, clockMs - 200L, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)
        assertTrue(scheduler.activeDelayedDelays().contains(7_000L))

        // Advance past 10s interval and run deferred flush -> uploads latest fix
        clockMs += 7_000L
        scheduler.runNextNonCancelledDelayed()
        assertEquals(2, gateway.uploadedSamples.size)
        assertEquals(12.9717, gateway.uploadedSamples[1].latitude, 0.0001)
    }

    @Test
    fun backendInactiveIncidentOrCancellationStopsServiceImmediately() {
        var clockMs = 1_700_000_000_000L
        val gateway1 = FakeLiveLocationGateway().apply {
            verifiedIncidentResult = ActiveIncidentFetchResult.None
        }
        val engine1 = SosLiveLocationEngine(gateway1, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engine1.start("inc-1")
        assertFalse(engine1.isRunning())
        assertEquals(listOf(StopTrackingReason.INACTIVE_INCIDENT), gateway1.stopReasons)
        assertEquals(0, gateway1.startLocationUpdatesCalls)

        // Upload receiving InactiveIncident stops service cleanly
        val gateway2 = FakeLiveLocationGateway().apply {
            uploadHandler = { LocationUploadResult.InactiveIncident("closed") }
        }
        val engine2 = SosLiveLocationEngine(gateway2, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engine2.start("inc-1")
        gateway2.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 500L, isMock = false))
        assertFalse(engine2.isRunning())
        assertEquals(listOf(StopTrackingReason.INACTIVE_INCIDENT), gateway2.stopReasons)

        // Explicit cancellation stop cancels timers and clears state
        val gateway3 = FakeLiveLocationGateway()
        val sched3 = FakeTrackingScheduler()
        val engine3 = SosLiveLocationEngine(gateway3, sched3, nowMsProvider = { clockMs })
        engine3.start("inc-1")
        engine3.stop(StopTrackingReason.EXPLICIT_STOP)
        assertFalse(engine3.isRunning())
        assertNull(engine3.currentVerifiedIncidentId())
        assertEquals(1, gateway3.stopLocationUpdatesCalls)
        assertEquals(listOf(StopTrackingReason.EXPLICIT_STOP), gateway3.stopReasons)
    }

    @Test
    fun permissionRevocationAndInvalidSessionStopTrackingImmediately() {
        val clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val engine = SosLiveLocationEngine(gateway, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engine.start("inc-1")
        assertTrue(engine.isRunning())

        gateway.locationPermission = false
        gateway.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 500L, isMock = false))
        assertFalse(engine.isRunning())
        assertEquals(listOf(StopTrackingReason.PERMISSION_REVOKED), gateway.stopReasons)

        val gatewayAuth = FakeLiveLocationGateway()
        val engineAuth = SosLiveLocationEngine(gatewayAuth, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engineAuth.start("inc-1")
        gatewayAuth.validSession = false
        gatewayAuth.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 500L, isMock = false))
        assertFalse(engineAuth.isRunning())
        assertEquals(listOf(StopTrackingReason.UNAUTHENTICATED), gatewayAuth.stopReasons)
    }

    @Test
    fun transientNetworkFailuresUseBoundedRetriesWithoutBurstUploadsOrInfiniteLoop() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(
            gateway = gateway,
            scheduler = scheduler,
            nowMsProvider = { clockMs },
            maxConsecutiveTransientFailures = 3,
        )

        engine.start("inc-1")
        gateway.uploadHandler = { LocationUploadResult.TransientError("offline") }

        // Fail #1 -> schedules 15_000 ms retry
        gateway.emitFix(LiveLocationTelemetry(12.9701, 77.5901, 5.0, clockMs - 100L, isMock = false))
        assertTrue(engine.isRunning())
        assertTrue(scheduler.activeDelayedDelays().contains(15_000L))

        // While offline, two newer fixes arrive -> only latest (12.9703) is kept, NO burst queue
        clockMs += 5_000L
        gateway.emitFix(LiveLocationTelemetry(12.9702, 77.5902, 5.0, clockMs - 100L, isMock = false))
        clockMs += 5_000L
        gateway.emitFix(LiveLocationTelemetry(12.9703, 77.5903, 5.0, clockMs - 100L, isMock = false))

        // Retry #1 runs (now network recovers) -> uploads ONLY the latest sample (12.9703)
        clockMs += 5_000L
        gateway.uploadHandler = { LocationUploadResult.Uploaded("live_gps", "2026-12-25T10:00:15Z") }
        // Run the 15s retry task specifically (watchdog was scheduled earlier at the same 15s interval)
        val retry15 = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 15_000L }
        scheduler.delayedTasks.remove(retry15)
        retry15.task()

        assertEquals(2, gateway.uploadedSamples.size) // initial failed attempt + single recovered latest upload
        assertEquals(12.9703, gateway.uploadedSamples[1].latitude, 0.0001)

        // Now test bounded backoff progression (15s -> 30s -> 60s -> stop after max=3)
        gateway.uploadHandler = { LocationUploadResult.TransientError("offline") }
        clockMs += 15_000L
        gateway.emitFix(LiveLocationTelemetry(12.9704, 77.5904, 5.0, clockMs - 100L, isMock = false))
        assertTrue(scheduler.activeDelayedDelays().contains(15_000L))
        val r1 = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 15_000L }
        scheduler.delayedTasks.remove(r1)
        clockMs += 15_000L
        r1.task()
        assertTrue(scheduler.activeDelayedDelays().contains(30_000L))

        val r2 = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 30_000L }
        scheduler.delayedTasks.remove(r2)
        clockMs += 30_000L
        r2.task()
        assertTrue(scheduler.activeDelayedDelays().contains(60_000L))

        val r3 = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 60_000L }
        scheduler.delayedTasks.remove(r3)
        clockMs += 60_000L
        r3.task()
        // Failure #4 exceeds maxConsecutiveTransientFailures=3 -> stops bounded retry loop cleanly
        assertFalse(engine.isRunning())
        assertEquals(listOf(StopTrackingReason.RETRY_LIMIT_EXCEEDED), gateway.stopReasons)
    }

    @Test
    fun startupVerificationTransientErrorDoesNotClearIncidentAndRetriesSafely() {
        val clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway().apply {
            verifiedIncidentResult = ActiveIncidentFetchResult.Failed("network timeout")
        }
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start("inc-1")
        assertTrue(engine.isRunning())
        assertNull(engine.currentVerifiedIncidentId())
        assertEquals(0, gateway.startLocationUpdatesCalls)
        assertTrue(scheduler.activeDelayedDelays().contains(15_000L))

        // Recovers on retry
        gateway.verifiedIncidentResult = ActiveIncidentFetchResult.Found(
            SosIncident("inc-1", "citizen-1", "active", "manual_sos", "live_gps", "2026-12-25T10:00:00Z"),
        )
        scheduler.runNextNonCancelledDelayed()
        assertEquals("inc-1", engine.currentVerifiedIncidentId())
        assertEquals(1, gateway.startLocationUpdatesCalls)
    }

    @Test
    fun outOfOrderAndEqualTimestampFixesNeverOverwriteNewerPendingFix() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start("inc-1")

        // 1. Upload initial fix at T = 8s -> lastUploadedFixEpochMs = T0 + 8_000
        val t8 = clockMs - 2_000L
        gateway.emitFix(LiveLocationTelemetry(12.9708, 77.5908, 10.0, t8, isMock = false))
        assertEquals(1, gateway.uploadedSamples.size)

        // Advance 3s (still within 10s upload throttle window)
        clockMs += 3_000L
        // 2. Newer fix at T = 10s with 40m accuracy arrives -> held as pendingFix
        val t10 = t8 + 2_000L
        gateway.emitFix(LiveLocationTelemetry(12.9710, 77.5910, 40.0, t10, isMock = false))

        // 3. Equal-to-lastUploaded fix (T = 8s) and older cached fix (T = 7s, 5m accuracy) arrive -> ignored
        gateway.emitFix(LiveLocationTelemetry(12.9708, 77.5908, 3.0, t8, isMock = false))
        val t7 = t8 - 1_000L
        gateway.emitFix(LiveLocationTelemetry(12.9707, 77.5907, 5.0, t7, isMock = false))

        // 4. Advance past 10s throttle and flush -> ONLY the 10s fix uploads
        clockMs += 7_000L
        val throttleTask = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 7_000L }
        scheduler.delayedTasks.remove(throttleTask)
        throttleTask.task()

        assertEquals(2, gateway.uploadedSamples.size)
        assertEquals(t10, gateway.uploadedSamples[1].recordedAtEpochMs)
        assertEquals(12.9710, gateway.uploadedSamples[1].latitude, 0.0001)

        // Verify accuracy-based tie-breaking still works when both candidates are > lastUploaded
        clockMs += 3_000L
        val t12 = t10 + 2_000L
        val t13 = t10 + 3_000L
        gateway.emitFix(LiveLocationTelemetry(12.9712, 77.5912, 40.0, t12, isMock = false))
        gateway.emitFix(LiveLocationTelemetry(12.9713, 77.5913, 6.0, t13, isMock = false))
        clockMs += 7_000L
        val throttle2 = scheduler.delayedTasks.last { !it.cancelled && it.delayMs == 7_000L }
        scheduler.delayedTasks.remove(throttle2)
        throttle2.task()

        assertEquals(3, gateway.uploadedSamples.size)
        assertEquals(t13, gateway.uploadedSamples[2].recordedAtEpochMs)
        assertEquals(6.0, gateway.uploadedSamples[2].accuracyMeters!!, 0.01)
    }

    @Test
    fun rejectedSampleIsDroppedWithoutRetryOrStoppingTracking() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler()
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start("inc-1")
        // Clear initial watchdog so retry checks are unambiguous
        val watchdog = scheduler.delayedTasks.first()
        scheduler.delayedTasks.remove(watchdog)

        // First sample gets HTTP 400 Rejected
        gateway.uploadHandler = { LocationUploadResult.Rejected("constraint rejected", 400) }
        val tBad = clockMs - 500L
        gateway.emitFix(LiveLocationTelemetry(12.9701, 77.5901, 10.0, tBad, isMock = false))

        assertTrue(engine.isRunning())
        assertTrue(gateway.stopReasons.isEmpty())
        assertTrue("Rejected sample must not schedule a retry", scheduler.activeDelayedDelays().isEmpty())

        // Subsequent valid sample uploads cleanly once past cooldown
        clockMs += 11_000L
        gateway.uploadHandler = { LocationUploadResult.Uploaded("live_gps", "2026-12-25T10:00:11Z") }
        gateway.emitFix(LiveLocationTelemetry(12.9702, 77.5902, 6.0, clockMs - 200L, isMock = false))

        assertEquals(2, gateway.uploadedSamples.size)
        assertEquals(12.9702, gateway.uploadedSamples[1].latitude, 0.0001)
        assertTrue(engine.isRunning())
    }

    @Test
    fun unauthenticated401AndForbidden403RecheckBehaveCorrectly() {
        var clockMs = 1_700_000_000_000L

        // HTTP 401 -> stops immediately with UNAUTHENTICATED
        val gw401 = FakeLiveLocationGateway().apply {
            uploadHandler = { LocationUploadResult.Unauthenticated("expired") }
        }
        val engine401 = SosLiveLocationEngine(gw401, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engine401.start("inc-1")
        gw401.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 200L, isMock = false))
        assertFalse(engine401.isRunning())
        assertEquals(listOf(StopTrackingReason.UNAUTHENTICATED), gw401.stopReasons)

        // HTTP 403 when backend recheck confirms None -> stops with INACTIVE_INCIDENT
        val gw403Inactive = FakeLiveLocationGateway().apply {
            uploadHandler = {
                verifiedIncidentResult = ActiveIncidentFetchResult.None
                LocationUploadResult.Forbidden("rls blocked")
            }
        }
        val engine403Inactive = SosLiveLocationEngine(gw403Inactive, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engine403Inactive.start("inc-1")
        gw403Inactive.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 200L, isMock = false))
        assertFalse(engine403Inactive.isRunning())
        assertEquals(listOf(StopTrackingReason.INACTIVE_INCIDENT), gw403Inactive.stopReasons)

        // HTTP 403 when backend recheck confirms still active -> retries with backoff, keeps running
        val sched403Active = FakeTrackingScheduler()
        val gw403Active = FakeLiveLocationGateway().apply {
            uploadHandler = { LocationUploadResult.Forbidden("transient auth policy") }
        }
        val engine403Active = SosLiveLocationEngine(gw403Active, sched403Active, nowMsProvider = { clockMs })
        engine403Active.start("inc-1")
        gw403Active.emitFix(LiveLocationTelemetry(12.97, 77.59, 5.0, clockMs - 200L, isMock = false))
        assertTrue(engine403Active.isRunning())
        assertTrue(sched403Active.activeDelayedDelays().contains(15_000L))
    }

    @Test
    fun incidentMismatchAndWatchdogPermissionRevocationStopCleanly() {
        val clockMs = 1_700_000_000_000L

        // Startup incident ID mismatch
        val gwMismatch = FakeLiveLocationGateway()
        val engineMismatch = SosLiveLocationEngine(gwMismatch, FakeTrackingScheduler(), nowMsProvider = { clockMs })
        engineMismatch.start("inc-other")
        assertFalse(engineMismatch.isRunning())
        assertEquals(listOf(StopTrackingReason.INCIDENT_MISMATCH), gwMismatch.stopReasons)
        assertEquals(0, gwMismatch.startLocationUpdatesCalls)

        // Watchdog detects permission revocation with zero location callbacks
        val gwWatchdog = FakeLiveLocationGateway()
        val schedWatchdog = FakeTrackingScheduler()
        val engineWatchdog = SosLiveLocationEngine(gwWatchdog, schedWatchdog, nowMsProvider = { clockMs })
        engineWatchdog.start("inc-1")
        assertTrue(engineWatchdog.isRunning())

        gwWatchdog.locationPermission = false
        val watchdogDelay = schedWatchdog.runNextNonCancelledDelayed()
        assertEquals(SosLiveLocationEngine.WATCHDOG_INTERVAL_MS, watchdogDelay)
        assertFalse(engineWatchdog.isRunning())
        assertEquals(listOf(StopTrackingReason.PERMISSION_REVOKED), gwWatchdog.stopReasons)
    }

    @Test
    fun locationListenerRegistryIsThreadSafeAndRemovesEveryListenerExactlyOnce() {
        val registry = LocationListenerRegistry<String>()
        val pool = Executors.newFixedThreadPool(4)
        val removed = Collections.synchronizedList(mutableListOf<String>())
        try {
            val startLatch = CountDownLatch(1)
            val addTasks = (1..200).map { idx ->
                pool.submit {
                    startLatch.await(2, TimeUnit.SECONDS)
                    val listener = "listener-$idx"
                    if (!registry.addIfOpen(listener)) {
                        // Rollback simulation if closeAndDrain already closed registry
                        removed.add("rollback-$listener")
                    }
                }
            }
            val drainTask = pool.submit {
                startLatch.await(2, TimeUnit.SECONDS)
                removed.addAll(registry.drainActive())
                Thread.sleep(5)
                removed.addAll(registry.closeAndDrain())
            }
            startLatch.countDown()
            addTasks.forEach { it.get(5, TimeUnit.SECONDS) }
            drainTask.get(5, TimeUnit.SECONDS)

            // Final drain must be empty and closed must reject subsequent adds
            assertTrue(registry.isClosed())
            assertFalse(registry.addIfOpen("listener-late"))
            assertTrue(registry.drainActive().isEmpty())

            // Every listener-1..200 was accounted for exactly once (either drained or rolled back)
            val normalized = removed.map { it.removePrefix("rollback-") }
            assertEquals(200, normalized.size)
            assertEquals(200, normalized.toSet().size)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun executorSaturationSchedulesRetryWithoutStrandingUploadInFlightOrDroppingValidFixes() {
        var clockMs = 1_700_000_000_000L
        val gateway = FakeLiveLocationGateway()
        val scheduler = FakeTrackingScheduler().apply {
            // Simulate saturated uploadExecutor during startup verification
            asyncEnqueueHandler = { false }
        }
        val engine = SosLiveLocationEngine(gateway, scheduler, nowMsProvider = { clockMs })

        engine.start("inc-1")
        assertTrue(engine.isRunning())
        assertTrue(scheduler.activeDelayedDelays().isNotEmpty())

        // Queue clears -> verification retry succeeds
        scheduler.asyncEnqueueHandler = null
        scheduler.runNextNonCancelledDelayed()
        assertEquals("inc-1", engine.currentVerifiedIncidentId())

        // Saturate upload queue when a valid GPS fix arrives -> must not drop or strand uploadInFlight
        scheduler.asyncEnqueueHandler = { false }
        gateway.emitFix(LiveLocationTelemetry(12.9716, 77.5946, 5.0, clockMs - 200L, isMock = false))
        assertEquals(0, gateway.uploadedSamples.size)
        assertTrue(engine.isRunning())
        assertTrue(scheduler.activeDelayedDelays().isNotEmpty())

        // Queue clears -> scheduled retry flushes the buffered valid fix
        // (run the last non-cancelled delayed task so we execute the upload retry rather than the earlier watchdog)
        scheduler.asyncEnqueueHandler = null
        clockMs += 15_000L
        val retryUpload = scheduler.delayedTasks.last { !it.cancelled }
        scheduler.delayedTasks.remove(retryUpload)
        retryUpload.task()
        assertEquals(1, gateway.uploadedSamples.size)
        assertEquals(12.9716, gateway.uploadedSamples[0].latitude, 0.0001)

        // Normal cadence continues uploading subsequent valid fixes cleanly
        clockMs += 10_000L
        gateway.emitFix(LiveLocationTelemetry(12.9720, 77.5950, 4.0, clockMs - 100L, isMock = false))
        assertEquals(2, gateway.uploadedSamples.size)
    }
}
