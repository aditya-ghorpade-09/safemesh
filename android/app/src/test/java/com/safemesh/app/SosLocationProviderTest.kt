package com.safemesh.app

import android.location.LocationManager
import com.safemesh.app.data.newBoundedDaemonExecutor
import com.safemesh.app.location.CancellableLocationRequest
import com.safemesh.app.location.LocationCaptureIssue
import com.safemesh.app.location.LocationFixSample
import com.safemesh.app.location.LocationPermissionState
import com.safemesh.app.location.MultiProviderSosLocationProvider
import com.safemesh.app.location.SosLocationBackend
import java.util.concurrent.ConcurrentHashMap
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

private class FakeSosLocationBackend(
    var perms: LocationPermissionState = LocationPermissionState(fineGranted = true, coarseGranted = true),
    var serviceAvailable: Boolean = true,
    var locationEnabled: Boolean = true,
    var providers: List<String> = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER),
) : SosLocationBackend {
    val scheduledExecutor = Executors.newScheduledThreadPool(4)
    val cancelCounts = ConcurrentHashMap<String, AtomicInteger>()
    val requestHandlers = ConcurrentHashMap<String, (onResult: (LocationFixSample?) -> Unit, cancelFlag: java.util.concurrent.atomic.AtomicBoolean) -> Unit>()
    val lastKnownByProvider = ConcurrentHashMap<String, LocationFixSample?>()
    val shutdownCount = AtomicInteger(0)
    val isShutDown = AtomicBoolean(false)

    override fun permissionState(): LocationPermissionState = perms
    override fun isLocationServiceAvailable(): Boolean = serviceAvailable
    override fun isLocationEnabled(): Boolean = locationEnabled
    override fun enabledProviders(permissionState: LocationPermissionState): List<String> = providers

    override fun requestSingleFix(
        provider: String,
        onResult: (LocationFixSample?) -> Unit,
    ): CancellableLocationRequest {
        val cancelCounter = cancelCounts.computeIfAbsent(provider) { AtomicInteger(0) }
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val handler = requestHandlers[provider]
        if (handler != null) {
            scheduledExecutor.execute {
                handler(onResult, cancelled)
            }
        }
        return object : CancellableLocationRequest {
            override fun cancel() {
                cancelled.set(true)
                cancelCounter.incrementAndGet()
            }
        }
    }

    override fun getLastKnownFix(provider: String): LocationFixSample? = lastKnownByProvider[provider]

    override fun shutdown() {
        isShutDown.set(true)
        shutdownCount.incrementAndGet()
        scheduledExecutor.shutdownNow()
    }
}

class SosLocationProviderTest {

    @Test
    fun gpsProviderValidFixCompletesImmediatelyAndCancelsOtherRequests() {
        val backend = FakeSosLocationBackend()
        try {
            val now = System.currentTimeMillis()
            backend.requestHandlers[LocationManager.GPS_PROVIDER] = { onResult, _ ->
                onResult(LocationFixSample(12.9716, 77.5946, 5.0, now - 1_000L, isMock = false))
            }
            // Fused & Network never respond -> must be cancelled cleanly
            val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 80L)
            val result = provider.captureFreshOrFallbackLocation(timeoutMs = 300L)

            assertEquals("live_gps", result.locationStatus)
            assertEquals(12.9716, result.latitude!!, 0.0001)
            assertEquals(77.5946, result.longitude!!, 0.0001)
            assertTrue((backend.cancelCounts[LocationManager.FUSED_PROVIDER]?.get() ?: 0) >= 1)
            assertTrue((backend.cancelCounts[LocationManager.NETWORK_PROVIDER]?.get() ?: 0) >= 1)
        } finally {
            backend.shutdown()
        }
    }

    @Test
    fun networkProviderUsedWithinGraceWhenGpsStalls() {
        val backend = FakeSosLocationBackend(
            providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER),
        )
        try {
            val now = System.currentTimeMillis()
            backend.requestHandlers[LocationManager.NETWORK_PROVIDER] = { onResult, _ ->
                backend.scheduledExecutor.schedule({
                    onResult(LocationFixSample(12.9720, 77.5950, 45.0, now - 1_000L, isMock = false))
                }, 15, TimeUnit.MILLISECONDS)
            }
            // GPS never finishes within timeout -> grace window should complete cleanly well before timeoutMs
            val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 60L)
            val start = System.currentTimeMillis()
            val result = provider.captureFreshOrFallbackLocation(timeoutMs = 800L)
            val elapsed = System.currentTimeMillis() - start

            assertEquals("live_gps", result.locationStatus)
            assertEquals(12.9720, result.latitude!!, 0.0001)
            assertTrue("Expected capture ($elapsed ms) to finish via grace window before full 800ms timeout", elapsed < 600L)
            assertTrue((backend.cancelCounts[LocationManager.GPS_PROVIDER]?.get() ?: 0) >= 1)
        } finally {
            backend.shutdown()
        }
    }

    @Test
    fun gpsPreferredOverEarlierCoarserNetworkFixWithinGraceWindow() {
        val backend = FakeSosLocationBackend(
            providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER),
        )
        try {
            val now = System.currentTimeMillis()
            backend.requestHandlers[LocationManager.NETWORK_PROVIDER] = { onResult, _ ->
                onResult(LocationFixSample(12.9700, 77.5900, 60.0, now - 1_000L, isMock = false))
            }
            backend.requestHandlers[LocationManager.GPS_PROVIDER] = { onResult, cancelled ->
                backend.scheduledExecutor.schedule({
                    if (!cancelled.get()) {
                        onResult(LocationFixSample(12.9716, 77.5946, 4.0, now - 500L, isMock = false))
                    }
                }, 30, TimeUnit.MILLISECONDS)
            }
            val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 150L)
            val result = provider.captureFreshOrFallbackLocation(timeoutMs = 600L)

            assertEquals("live_gps", result.locationStatus)
            assertEquals(12.9716, result.latitude!!, 0.0001)
            assertEquals(4.0, result.accuracyMeters!!, 0.01)
        } finally {
            backend.shutdown()
        }
    }

    @Test
    fun unavailableWhenLocationDisabledOrNoProvidersEnabled() {
        val disabledBackend = FakeSosLocationBackend(locationEnabled = false)
        val noProvidersBackend = FakeSosLocationBackend(providers = emptyList())
        try {
            val res1 = MultiProviderSosLocationProvider(disabledBackend).captureFreshOrFallbackLocation(100L)
            assertEquals("unavailable", res1.locationStatus)
            assertEquals(LocationCaptureIssue.GPS_DISABLED, res1.issue)
            assertNull(res1.latitude)

            val res2 = MultiProviderSosLocationProvider(noProvidersBackend).captureFreshOrFallbackLocation(100L)
            assertEquals("unavailable", res2.locationStatus)
            assertEquals(LocationCaptureIssue.GPS_DISABLED, res2.issue)
            assertNull(res2.latitude)
        } finally {
            disabledBackend.shutdown()
            noProvidersBackend.shutdown()
        }
    }

    @Test
    fun timeoutCancelsOutstandingRequestsAndFallsBackSafely() {
        val backend = FakeSosLocationBackend(
            providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER),
        )
        try {
            val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 40L)
            val result = provider.captureFreshOrFallbackLocation(timeoutMs = 80L)

            assertEquals("unavailable", result.locationStatus)
            assertEquals(LocationCaptureIssue.TIMEOUT, result.issue)
            assertNull(result.latitude)
            assertTrue((backend.cancelCounts[LocationManager.GPS_PROVIDER]?.get() ?: 0) >= 1)
            assertTrue((backend.cancelCounts[LocationManager.FUSED_PROVIDER]?.get() ?: 0) >= 1)
        } finally {
            backend.shutdown()
        }
    }

    @Test
    fun mockAndInvalidFixesAreRejectedWhileOnlyOneValidResultCompletes() {
        val backend = FakeSosLocationBackend(
            providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.FUSED_PROVIDER, LocationManager.NETWORK_PROVIDER),
        )
        try {
            val now = System.currentTimeMillis()
            // Network sends mock fix; Fused sends invalid lat=120; GPS sends two callbacks -> only first valid GPS accepted
            backend.requestHandlers[LocationManager.NETWORK_PROVIDER] = { onResult, _ ->
                onResult(LocationFixSample(10.0, 10.0, 3.0, now, isMock = true))
            }
            backend.requestHandlers[LocationManager.FUSED_PROVIDER] = { onResult, _ ->
                onResult(LocationFixSample(120.0, 10.0, 3.0, now, isMock = false))
            }
            backend.requestHandlers[LocationManager.GPS_PROVIDER] = { onResult, _ ->
                backend.scheduledExecutor.schedule({
                    onResult(LocationFixSample(12.9716, 77.5946, 6.0, now - 500L, isMock = false))
                    onResult(LocationFixSample(99.0, 99.0, 1.0, now - 100L, isMock = false))
                }, 20, TimeUnit.MILLISECONDS)
            }
            backend.lastKnownByProvider[LocationManager.NETWORK_PROVIDER] =
                LocationFixSample(1.0, 1.0, 10.0, now - 10_000L, isMock = true)

            val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 80L)
            val result = provider.captureFreshOrFallbackLocation(timeoutMs = 300L)

            assertEquals("live_gps", result.locationStatus)
            assertEquals(12.9716, result.latitude!!, 0.0001)
            assertEquals(77.5946, result.longitude!!, 0.0001)
        } finally {
            backend.shutdown()
        }
    }

    @Test
    fun providerShutdownDelegatesToBackendAndIgnoresLateCallbacksSafely() {
        val backend = FakeSosLocationBackend(
            providers = listOf(LocationManager.GPS_PROVIDER),
        )
        var capturedLateCallback: ((LocationFixSample?) -> Unit)? = null
        backend.requestHandlers[LocationManager.GPS_PROVIDER] = { onResult, _ ->
            capturedLateCallback = onResult
        }

        val provider = MultiProviderSosLocationProvider(backend, highAccuracyGraceMs = 20L)
        val initialResult = provider.captureFreshOrFallbackLocation(timeoutMs = 50L)
        assertEquals(LocationCaptureIssue.TIMEOUT, initialResult.issue)

        provider.shutdown()
        assertEquals(1, backend.shutdownCount.get())
        assertTrue(backend.isShutDown.get())

        // Invoking a late callback after shutdown must not throw or mutate completed result
        val now = System.currentTimeMillis()
        capturedLateCallback?.invoke(LocationFixSample(12.97, 77.59, 4.0, now, isMock = false))
    }

    @Test
    fun locationCallbackExecutorBoundsQueueAtSixAndHandlesShutdownCleanly() {
        val exec = newBoundedDaemonExecutor("safemesh-loc-cb-test", 3, 6) as ThreadPoolExecutor
        val workersStarted = CountDownLatch(3)
        val releaseWorkers = CountDownLatch(1)
        val completed = AtomicInteger(0)

        try {
            repeat(3) {
                exec.execute {
                    workersStarted.countDown()
                    releaseWorkers.await(2, TimeUnit.SECONDS)
                    completed.incrementAndGet()
                }
            }
            assertTrue(workersStarted.await(1, TimeUnit.SECONDS))

            repeat(6) {
                exec.execute { completed.incrementAndGet() }
            }

            var saturated = false
            try {
                exec.execute { completed.incrementAndGet() }
            } catch (_: RejectedExecutionException) {
                saturated = true
            }
            assertTrue(saturated)

            exec.shutdown()
            releaseWorkers.countDown()
            assertTrue(exec.awaitTermination(2, TimeUnit.SECONDS))
            assertEquals(9, completed.get())

            // Late submission after shutdown rejects cleanly instead of running
            var lateRejected = false
            try {
                exec.execute { completed.incrementAndGet() }
            } catch (_: RejectedExecutionException) {
                lateRejected = true
            }
            assertTrue(lateRejected)
        } finally {
            releaseWorkers.countDown()
            exec.shutdownNow()
        }
    }
}
