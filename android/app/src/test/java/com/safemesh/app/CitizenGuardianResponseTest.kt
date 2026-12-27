package com.safemesh.app

import com.safemesh.app.data.CitizenGuardianResponseTracker
import com.safemesh.app.data.GuardianResponseCountResult
import com.safemesh.app.data.GuardianResponseScheduler
import com.safemesh.app.data.GuardianResponseUiState
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.location.CancellableScheduledTask
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CitizenGuardianResponseTest {

    private class FakeTransport(
        private val responder: (method: String, pathWithQuery: String, jsonBody: String?) -> RestResponse,
    ) : SupabaseRestTransport {
        val calls = mutableListOf<Triple<String, String, String?>>()

        override fun request(
            method: String,
            pathWithQuery: String,
            accessToken: String,
            jsonBody: String?,
            extraHeaders: Map<String, String>,
        ): RestResponse {
            calls += Triple(method, pathWithQuery, jsonBody)
            return responder(method, pathWithQuery, jsonBody)
        }
    }

    private class ManualResponseScheduler : GuardianResponseScheduler {
        val pendingAsync = mutableListOf<() -> Unit>()
        val scheduledDelays = mutableListOf<Pair<Long, () -> Unit>>()
        var cancelledTaskCount = 0

        override fun tryExecuteAsync(task: () -> Unit): Boolean {
            pendingAsync += task
            return true
        }

        override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
            val entry = delayMs to task
            scheduledDelays += entry
            return object : CancellableScheduledTask {
                override fun cancel() {
                    if (scheduledDelays.remove(entry)) {
                        cancelledTaskCount += 1
                    }
                }
            }
        }

        override fun dispatchToMain(task: () -> Unit) {
            task()
        }

        fun runNextAsync(): Boolean {
            if (pendingAsync.isEmpty()) return false
            val next = pendingAsync.removeAt(0)
            next()
            return true
        }

        fun runNextScheduledPoll(): Boolean {
            if (scheduledDelays.isEmpty()) return false
            val (_, task) = scheduledDelays.removeAt(0)
            task()
            return true
        }
    }

    private fun buildRepository(transport: FakeTransport, token: String? = "jwt-token"): SosRepository =
        SosRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { token },
            userIdProvider = { "citizen-1" },
        )

    @Test
    fun `repository parses zero one and multiple accepted guardians via scoped RPC`() {
        val transportZero = FakeTransport { _, _, _ -> RestResponse(200, "0") }
        val repoZero = buildRepository(transportZero)
        assertEquals(GuardianResponseCountResult.Count(0), repoZero.fetchAcceptedGuardianCount("inc-1"))
        assertEquals("/rest/v1/rpc/get_citizen_accepted_guardian_count", transportZero.calls.single().second)
        assertEquals("inc-1", JSONObject(transportZero.calls.single().third!!).getString("p_incident_id"))

        val repoOne = buildRepository(FakeTransport { _, _, _ -> RestResponse(200, "1") })
        assertEquals(GuardianResponseCountResult.Count(1), repoOne.fetchAcceptedGuardianCount("inc-1"))

        val repoMany = buildRepository(FakeTransport { _, _, _ -> RestResponse(200, "4") })
        assertEquals(GuardianResponseCountResult.Count(4), repoMany.fetchAcceptedGuardianCount("inc-1"))
    }

    @Test
    fun `repository flags unauthorized incident access cleanly`() {
        val transport = FakeTransport { _, _, _ ->
            RestResponse(403, """{"message":"Not authorized to view Guardian responses for this incident"}""")
        }
        val repo = buildRepository(transport)
        val result = repo.fetchAcceptedGuardianCount("other-citizen-inc")
        assertTrue(result is GuardianResponseCountResult.Failed)
        result as GuardianResponseCountResult.Failed
        assertTrue(result.isUnauthorized)
    }

    @Test
    fun `ui state messages match zero one multiple loading and error requirements`() {
        assertEquals(
            "Checking Guardian responses...",
            GuardianResponseUiState(incidentId = "inc-1", isLoading = true).primaryStatusMessage(),
        )
        assertEquals(
            "Waiting for a nearby Guardian to respond.",
            GuardianResponseUiState(incidentId = "inc-1", acceptedCount = 0).primaryStatusMessage(),
        )
        assertEquals(
            "1 Guardian is responding to your emergency.",
            GuardianResponseUiState(incidentId = "inc-1", acceptedCount = 1).primaryStatusMessage(),
        )
        assertEquals(
            "3 Guardians are responding to your emergency.",
            GuardianResponseUiState(incidentId = "inc-1", acceptedCount = 3).primaryStatusMessage(),
        )
        assertEquals(
            "Guardian response status temporarily unavailable.",
            GuardianResponseUiState(incidentId = "inc-1", hasError = true).primaryStatusMessage(),
        )
    }

    @Test
    fun `tracker reflects acceptance rejection neutrality and withdrawal across 10s polls`() {
        val responses = ArrayDeque(
            listOf(
                GuardianResponseCountResult.Count(0), // initial fetch (notified only / rejected stays 0)
                GuardianResponseCountResult.Count(0), // rejected/ignored -> still 0
                GuardianResponseCountResult.Count(1), // first Guardian accepts
                GuardianResponseCountResult.Count(2), // second Guardian accepts
                GuardianResponseCountResult.Count(1), // one Guardian withdraws
            ),
        )
        val scheduler = ManualResponseScheduler()
        var latest = GuardianResponseUiState()
        val tracker = CitizenGuardianResponseTracker(
            fetcher = { responses.removeFirst() },
            scheduler = scheduler,
            onStateChanged = { latest = it },
        )

        tracker.updateContext(
            hasSession = true,
            incidentId = "inc-1",
            incidentStatus = "active",
            isForeground = true,
            isScreenActive = true,
        )
        assertTrue(latest.isLoading)

        assertTrue(scheduler.runNextAsync())
        assertEquals(0, latest.acceptedCount)
        assertEquals("Waiting for a nearby Guardian to respond.", latest.primaryStatusMessage())
        assertEquals(1, scheduler.scheduledDelays.size)
        assertEquals(CitizenGuardianResponseTracker.DEFAULT_POLL_INTERVAL_MS, scheduler.scheduledDelays.single().first)

        // Poll 1: still 0 (rejection / notified without accept)
        assertTrue(scheduler.runNextScheduledPoll())
        assertTrue(scheduler.runNextAsync())
        assertEquals(0, latest.acceptedCount)

        // Poll 2: 1 Guardian accepts
        assertTrue(scheduler.runNextScheduledPoll())
        assertTrue(scheduler.runNextAsync())
        assertEquals(1, latest.acceptedCount)
        assertEquals("1 Guardian is responding to your emergency.", latest.primaryStatusMessage())

        // Poll 3: 2 Guardians respond
        assertTrue(scheduler.runNextScheduledPoll())
        assertTrue(scheduler.runNextAsync())
        assertEquals(2, latest.acceptedCount)
        assertEquals("2 Guardians are responding to your emergency.", latest.primaryStatusMessage())

        // Poll 4: 1 Guardian withdraws -> count drops back to 1
        assertTrue(scheduler.runNextScheduledPoll())
        assertTrue(scheduler.runNextAsync())
        assertEquals(1, latest.acceptedCount)
    }

    @Test
    fun `tracker prevents overlapping requests and refreshes on foreground resume`() {
        var fetchCalls = 0
        val scheduler = ManualResponseScheduler()
        var latest = GuardianResponseUiState()
        val tracker = CitizenGuardianResponseTracker(
            fetcher = {
                fetchCalls += 1
                GuardianResponseCountResult.Count(fetchCalls)
            },
            scheduler = scheduler,
            onStateChanged = { latest = it },
        )

        tracker.updateContext(
            hasSession = true,
            incidentId = "inc-1",
            incidentStatus = "active",
            isForeground = true,
            isScreenActive = true,
        )
        assertEquals(1, scheduler.pendingAsync.size)

        // Refresh while initial request is in flight must not queue a second request.
        tracker.refreshNow()
        tracker.onForegroundResumed()
        assertEquals(1, scheduler.pendingAsync.size)

        assertTrue(scheduler.runNextAsync())
        assertEquals(1, fetchCalls)
        assertEquals(1, latest.acceptedCount)

        // Background stops scheduled polling; returning to foreground fetches immediately.
        tracker.updateContext(
            hasSession = true,
            incidentId = "inc-1",
            incidentStatus = "active",
            isForeground = false,
            isScreenActive = true,
        )
        assertEquals(0, scheduler.scheduledDelays.size)

        tracker.onForegroundResumed()
        assertEquals(1, scheduler.pendingAsync.size)
        assertTrue(scheduler.runNextAsync())
        assertEquals(2, fetchCalls)
        assertEquals(2, latest.acceptedCount)
    }

    @Test
    fun `network errors retain last known count without hiding it`() {
        val responses = ArrayDeque<GuardianResponseCountResult>(
            listOf(
                GuardianResponseCountResult.Count(2),
                GuardianResponseCountResult.Failed("Temporary network timeout"),
                GuardianResponseCountResult.Count(3),
            ),
        )
        val scheduler = ManualResponseScheduler()
        var latest = GuardianResponseUiState()
        val tracker = CitizenGuardianResponseTracker(
            fetcher = { responses.removeFirst() },
            scheduler = scheduler,
            onStateChanged = { latest = it },
        )

        tracker.updateContext(true, "inc-1", "active", isForeground = true, isScreenActive = true)
        scheduler.runNextAsync()
        assertEquals(2, latest.acceptedCount)
        assertFalse(latest.hasError)

        // Transient error preserves count = 2
        scheduler.runNextScheduledPoll()
        scheduler.runNextAsync()
        assertEquals(2, latest.acceptedCount)
        assertTrue(latest.hasError)
        assertEquals("2 Guardians are responding to your emergency.", latest.primaryStatusMessage())

        // Subsequent poll recovers cleanly
        scheduler.runNextScheduledPoll()
        scheduler.runNextAsync()
        assertEquals(3, latest.acceptedCount)
        assertFalse(latest.hasError)
    }

    @Test
    fun `stopping and switching active incidents resets count and ignores stale responses`() {
        val scheduler = ManualResponseScheduler()
        var latest = GuardianResponseUiState()
        val tracker = CitizenGuardianResponseTracker(
            fetcher = { incidentId ->
                if (incidentId == "inc-1") {
                    GuardianResponseCountResult.Count(5)
                } else {
                    GuardianResponseCountResult.Count(1)
                }
            },
            scheduler = scheduler,
            onStateChanged = { latest = it },
        )

        // Start fetch for inc-1 without running async callback yet.
        tracker.updateContext(true, "inc-1", "active", isForeground = true, isScreenActive = true)
        assertEquals(1, scheduler.pendingAsync.size)

        // Switch immediately to inc-2 before inc-1's async response lands.
        tracker.updateContext(true, "inc-2", "active", isForeground = true, isScreenActive = true)
        assertNull(latest.acceptedCount)
        assertEquals("inc-2", latest.incidentId)
        assertEquals(2, scheduler.pendingAsync.size)

        // Complete stale inc-1 response -> ignored!
        assertTrue(scheduler.runNextAsync())
        assertNull(latest.acceptedCount)
        assertEquals("inc-2", latest.incidentId)

        // Complete inc-2 response -> applies 1
        assertTrue(scheduler.runNextAsync())
        assertEquals(1, latest.acceptedCount)

        // Cancel/resolve incident -> stops scheduled polling and marks inactive
        tracker.updateContext(true, "inc-2", "cancelled", isForeground = true, isScreenActive = true)
        assertTrue(latest.isInactive)
        assertEquals(0, scheduler.scheduledDelays.size)

        // Sign-out clears state cleanly
        tracker.updateContext(false, null, null, isForeground = true, isScreenActive = false)
        assertNull(latest.incidentId)
        assertNull(latest.acceptedCount)
        assertFalse(latest.isLoading)
    }

    @Test
    fun `unauthorized RPC error stops automatic retry loop`() {
        val scheduler = ManualResponseScheduler()
        var latest = GuardianResponseUiState()
        val tracker = CitizenGuardianResponseTracker(
            fetcher = { GuardianResponseCountResult.Failed("Not authorized", isUnauthorized = true) },
            scheduler = scheduler,
            onStateChanged = { latest = it },
        )

        tracker.updateContext(true, "inc-unauthorized", "active", isForeground = true, isScreenActive = true)
        assertTrue(scheduler.runNextAsync())

        assertTrue(latest.hasError)
        assertNull(latest.acceptedCount)
        assertEquals("Guardian response status temporarily unavailable.", latest.primaryStatusMessage())
        assertEquals(0, scheduler.scheduledDelays.size)
    }
}
