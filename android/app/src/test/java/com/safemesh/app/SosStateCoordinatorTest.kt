package com.safemesh.app

import com.safemesh.app.data.ActiveIncidentFetchResult
import com.safemesh.app.data.ActiveIncidentSyncCoordinator
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SosConfirmationCountdownReducer
import com.safemesh.app.data.SosConfirmationCountdownState
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.data.UiCallbackSessionFence
import com.safemesh.app.data.newBoundedDaemonExecutor
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class StubRefreshTransport : SupabaseRestTransport {
    var handler: (method: String, path: String) -> RestResponse = { _, _ -> RestResponse(200, "[]") }

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse = handler(method, pathWithQuery)
}

class SosStateCoordinatorTest {

    @Test
    fun countdownPausesDuringPermissionRequestAndResumesOnGrantWithoutPrematureDispatch() {
        var state = SosConfirmationCountdownState()
        assertEquals(5, state.secondsRemaining)

        // Tick once before prompt
        val (afterOne, disp1) = SosConfirmationCountdownReducer.onSecondTick(state)
        state = afterOne
        assertFalse(disp1)
        assertEquals(4, state.secondsRemaining)

        // Permission dialog opens -> ticks must pause at 4
        state = SosConfirmationCountdownReducer.beginPermissionRequest(state)
        assertTrue(state.isAwaitingPermission)
        val (whilePaused, dispPaused) = SosConfirmationCountdownReducer.onSecondTick(state)
        assertFalse(dispPaused)
        assertEquals(4, whilePaused.secondsRemaining)

        // Permission granted -> resumes at 4 without immediate dispatch
        state = SosConfirmationCountdownReducer.onPermissionResult(whilePaused, granted = true)
        assertFalse(state.isAwaitingPermission)
        assertFalse(state.permissionDeniedNotice)
        assertFalse(state.dispatchTriggered)
        assertEquals(4, state.secondsRemaining)

        // Remaining ticks advance down to zero and dispatch once
        repeat(3) {
            val (s, d) = SosConfirmationCountdownReducer.onSecondTick(state)
            state = s
            assertFalse(d)
        }
        val (finalState, dispFinal) = SosConfirmationCountdownReducer.onSecondTick(state)
        state = finalState
        assertTrue(dispFinal)
        assertEquals(0, state.secondsRemaining)

        // Extra tick or Send Now click cannot trigger a duplicate dispatch
        val (_, dupTick) = SosConfirmationCountdownReducer.onSecondTick(state)
        val (_, dupClick) = SosConfirmationCountdownReducer.requestManualDispatchNow(state)
        assertFalse(dupTick)
        assertFalse(dupClick)
    }

    @Test
    fun countdownResumesOnPermissionDenialWithNoticeAndNoFabricatedLocation() {
        var state = SosConfirmationCountdownReducer.beginPermissionRequest(SosConfirmationCountdownState())
        state = SosConfirmationCountdownReducer.onPermissionResult(state, granted = false)

        assertFalse(state.isAwaitingPermission)
        assertTrue(state.permissionDeniedNotice)
        assertFalse(state.dispatchTriggered)
        assertEquals(5, state.secondsRemaining)

        val (afterTick, disp) = SosConfirmationCountdownReducer.onSecondTick(state)
        assertFalse(disp)
        assertEquals(4, afterTick.secondsRemaining)
    }

    @Test
    fun activeIncidentRefreshUpdatesClearsStaleAndPreservesOnNetworkFailure() {
        val transport = StubRefreshTransport()
        val repo = SosRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt" },
            userIdProvider = { "u-1" },
        )
        val coordinator = ActiveIncidentSyncCoordinator()
        val inlineRun: (() -> Unit) -> Boolean = { it(); true }

        // 1. Backend reports active incident -> populates state
        transport.handler = { _, _ ->
            RestResponse(
                200,
                """[{"id":"inc-1","citizen_id":"u-1","status":"active","trigger_source":"manual_sos","location_status":"live_gps","triggered_at":"2026-12-25T10:00:00Z"}]""",
            )
        }
        var appliedCount = 0
        assertTrue(
            coordinator.refreshIfIdle(
                hasSession = true,
                runInBackground = inlineRun,
                fetcher = { repo.fetchActiveIncidentResult() },
                onApplied = { inc, _, cleared ->
                    appliedCount++
                    assertEquals("inc-1", inc?.id)
                    assertFalse(cleared)
                },
            ),
        )
        assertEquals(1, appliedCount)
        assertEquals("inc-1", coordinator.snapshot().first?.id)

        // 2. Network error occurs -> MUST preserve existing active incident
        transport.handler = { _, _ -> throw IOException("offline") }
        coordinator.refreshIfIdle(
            hasSession = true,
            runInBackground = inlineRun,
            fetcher = { repo.fetchActiveIncidentResult() },
            onApplied = { _, _, _ -> appliedCount++ },
        )
        assertEquals(1, appliedCount)
        assertEquals("inc-1", coordinator.snapshot().first?.id)

        // 3. Backend confirms empty [] (resolved remotely) -> clears stale state
        transport.handler = { _, _ -> RestResponse(200, "[]") }
        var clearedStaleFlag = false
        coordinator.refreshIfIdle(
            hasSession = true,
            runInBackground = inlineRun,
            fetcher = { repo.fetchActiveIncidentResult() },
            onApplied = { inc, res, cleared ->
                appliedCount++
                assertNull(inc)
                assertNull(res)
                clearedStaleFlag = cleared
            },
        )
        assertEquals(2, appliedCount)
        assertTrue(clearedStaleFlag)
        assertNull(coordinator.snapshot().first)
    }

    @Test
    fun concurrentRefreshIsPreventedAndMutationWinsOverInFlightRefresh() {
        val executor = Executors.newFixedThreadPool(2)
        try {
            val coordinator = ActiveIncidentSyncCoordinator()
            val fetchStarted = CountDownLatch(1)
            val allowFetchFinish = CountDownLatch(1)
            val fetchCompleted = CountDownLatch(1)
            val fetchCalls = AtomicInteger(0)
            var staleCallbackInvoked = false

            // Start refresh while cache is empty; server would return stale inc-old
            val startedFirst = coordinator.refreshIfIdle(
                hasSession = true,
                runInBackground = { block ->
                    executor.execute(block)
                    true
                },
                fetcher = {
                    fetchCalls.incrementAndGet()
                    fetchStarted.countDown()
                    allowFetchFinish.await(2, TimeUnit.SECONDS)
                    fetchCompleted.countDown()
                    ActiveIncidentFetchResult.Found(
                        SosIncident("inc-old", "u-1", "active", "manual_sos", "unavailable", "2026-12-25T10:00:00Z"),
                    )
                },
                onApplied = { _, _, _ -> staleCallbackInvoked = true },
            )
            assertTrue(startedFirst)
            assertTrue(fetchStarted.await(1, TimeUnit.SECONDS))

            // Second concurrent refresh while first is in flight must be rejected
            val startedSecond = coordinator.refreshIfIdle(
                hasSession = true,
                runInBackground = { block ->
                    executor.execute(block)
                    true
                },
                fetcher = {
                    fetchCalls.incrementAndGet()
                    ActiveIncidentFetchResult.None
                },
                onApplied = { _, _, _ -> },
            )
            assertFalse(startedSecond)

            // Meanwhile a cancel/dispatch mutation occurs and finishes
            val newerIncident = SosIncident("inc-new", "u-1", "active", "manual_sos", "live_gps", "2026-12-25T10:01:00Z")
            coordinator.beginMutation()
            coordinator.endMutationSuccess(
                newerIncident,
                SosDispatchResult.Active(newerIncident, true, false, 1, 1, false, emptyList(), null),
            )

            // Unblock stale in-flight refresh -> must discard its result and keep inc-new
            allowFetchFinish.countDown()
            assertTrue(fetchCompleted.await(1, TimeUnit.SECONDS))
            Thread.sleep(50)

            assertEquals(1, fetchCalls.get())
            assertFalse(staleCallbackInvoked)
            assertEquals("inc-new", coordinator.snapshot().first?.id)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun uiCallbackSessionFenceRejectsCrossUserPostSignOutAndDestroyedCallbacks() {
        val fence = UiCallbackSessionFence()

        val (preAuthEpoch, preAuthUser) = fence.capture()
        assertNull(preAuthUser)
        assertTrue(fence.isValidPreAuthRequest(preAuthEpoch, isActivityDestroyed = false))
        assertFalse(fence.isValidPreAuthRequest(preAuthEpoch, isActivityDestroyed = true))

        // Signing in invalidates pre-auth capture and establishes epoch for user-a
        fence.onSessionSignedIn("user-a")
        assertFalse(fence.isValidPreAuthRequest(preAuthEpoch, isActivityDestroyed = false))

        val (epochA, userA) = fence.capture()
        assertEquals("user-a", userA)
        assertTrue(fence.isValidFor(epochA, userA, isActivityDestroyed = false))
        assertFalse(fence.isValidFor(epochA, "user-b", isActivityDestroyed = false))
        assertFalse(fence.isValidFor(epochA, userA, isActivityDestroyed = true))

        // Sign-out invalidates prior callbacks, even if the exact same user signs back in
        fence.onSessionCleared()
        assertFalse(fence.isValidFor(epochA, userA, isActivityDestroyed = false))

        fence.onSessionSignedIn("user-a")
        assertFalse(fence.isValidFor(epochA, userA, isActivityDestroyed = false))

        val (newEpochA, newUserA) = fence.capture()
        assertTrue(fence.isValidFor(newEpochA, newUserA, isActivityDestroyed = false))
    }

    @Test
    fun activeIncidentSyncCoordinatorResetsInFlightWhenQueueRejects() {
        val coordinator = ActiveIncidentSyncCoordinator()
        var fetchCalls = 0
        var applied = false

        val rejected = coordinator.refreshIfIdle(
            hasSession = true,
            runInBackground = { false },
            fetcher = {
                fetchCalls++
                ActiveIncidentFetchResult.None
            },
            onApplied = { _, _, _ -> applied = true },
        )
        assertFalse(rejected)
        assertEquals(0, fetchCalls)
        assertFalse(applied)

        // refreshInFlight must have been reset so a subsequent retry succeeds cleanly
        val accepted = coordinator.refreshIfIdle(
            hasSession = true,
            runInBackground = { task ->
                task()
                true
            },
            fetcher = {
                fetchCalls++
                ActiveIncidentFetchResult.None
            },
            onApplied = { _, _, _ -> applied = true },
        )
        assertTrue(accepted)
        assertEquals(1, fetchCalls)
        assertTrue(applied)
    }

    @Test
    fun boundedDaemonExecutorRejectsSaturationAndCompletesInFlightTasksOnGracefulShutdown() {
        val exec = newBoundedDaemonExecutor(
            threadNamePrefix = "test-sos-exec",
            workerCount = 1,
            queueCapacity = 2,
        ) as ThreadPoolExecutor
        val workerStarted = CountDownLatch(1)
        val releaseWorker = CountDownLatch(1)
        val completedCount = AtomicInteger(0)
        val workerWasDaemon = AtomicBoolean(false)

        try {
            // 1 active worker task + 2 queued tasks = full capacity (3)
            exec.execute {
                workerWasDaemon.set(Thread.currentThread().isDaemon)
                workerStarted.countDown()
                releaseWorker.await(2, TimeUnit.SECONDS)
                completedCount.incrementAndGet()
            }
            assertTrue(workerStarted.await(1, TimeUnit.SECONDS))

            exec.execute { completedCount.incrementAndGet() }
            exec.execute { completedCount.incrementAndGet() }

            var rejected = false
            try {
                exec.execute { completedCount.incrementAndGet() }
            } catch (_: RejectedExecutionException) {
                rejected = true
            }
            assertTrue(rejected)
            assertTrue(workerWasDaemon.get())

            // Graceful shutdown allows in-flight + queued SOS/cancel work to finish
            exec.shutdown()
            releaseWorker.countDown()
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(3, completedCount.get())
        } finally {
            releaseWorker.countDown()
            exec.shutdownNow()
        }
    }
}
