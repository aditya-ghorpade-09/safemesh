package com.safemesh.app.location

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.location.LocationCompat
import com.safemesh.app.data.ActiveIncidentFetchResult
import com.safemesh.app.data.LocationUploadResult
import com.safemesh.app.data.LocationUploadSample
import com.safemesh.app.data.SharedPrefsDeviceStateStore
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.newBoundedDaemonExecutor
import com.safemesh.app.fcm.SafeMeshNotificationManager
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicReference

/**
 * Foreground location service streaming verified citizen coordinates to `public.location_updates`
 * strictly while an SOS incident is active and owned by the signed-in citizen.
 */
class SosLiveLocationService : Service() {
    private val uploadExecutor = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-live-loc",
        workerCount = 1,
        queueCapacity = UPLOAD_QUEUE_CAPACITY,
    )
    private var locationThread: HandlerThread? = null
    private var locationHandler: Handler? = null
    private val listenerRegistry = LocationListenerRegistry<LocationListener>()
    private var engine: SosLiveLocationEngine? = null

    private lateinit var authRepository: SupabaseAuthRepository
    private lateinit var stateStore: SharedPrefsDeviceStateStore
    private lateinit var sosRepository: SosRepository

    override fun onCreate() {
        super.onCreate()
        stateStore = SharedPrefsDeviceStateStore(applicationContext)
        authRepository = SupabaseAuthRepository.create(applicationContext)
        sosRepository = SosRepository.create(authRepository, stateStore)
        locationThread = HandlerThread("safemesh-loc-updates").apply { start() }
        locationHandler = Handler(locationThread!!.looper)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopEngineAndService()
            return START_NOT_STICKY
        }

        val notification = SafeMeshNotificationManager.buildSosLiveTrackingNotification(applicationContext)
        val startedForeground = runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                SafeMeshNotificationManager.SOS_LIVE_TRACKING_NOTIFICATION_ID,
                notification,
                fgsType,
            )
        }.isSuccess

        if (!startedForeground) {
            stopSelf()
            return START_NOT_STICKY
        }

        val expectedIncidentId = intent.getStringExtra(EXTRA_INCIDENT_ID)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val currentEngine = engine
        if (currentEngine != null && currentEngine.isRunning()) {
            val activeId = currentEngine.currentVerifiedIncidentId()
            if (activeId == null || expectedIncidentId == null || activeId == expectedIncidentId) {
                return START_NOT_STICKY
            }
            currentEngine.stop(StopTrackingReason.INCIDENT_MISMATCH)
        }

        val newEngine = createEngine()
        engine = newEngine
        activeTrackingIncidentRef.set(expectedIncidentId)
        notifyStateListeners()
        newEngine.start(expectedIncidentId)

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        val dyingEngine = engine
        engine = null
        dyingEngine?.stop(StopTrackingReason.EXPLICIT_STOP)
        closeAndRemoveAllLocationListeners()
        activeTrackingIncidentRef.set(null)
        notifyStateListeners()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        SafeMeshNotificationManager.dismissSosLiveTrackingNotification(applicationContext)
        locationThread?.quitSafely()
        locationThread = null
        locationHandler = null
        uploadExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun stopEngineAndService() {
        val currentEngine = engine
        engine = null
        currentEngine?.stop(StopTrackingReason.EXPLICIT_STOP)
        activeTrackingIncidentRef.set(null)
        notifyStateListeners()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        SafeMeshNotificationManager.dismissSosLiveTrackingNotification(applicationContext)
        stopSelf()
    }

    private fun createEngine(): SosLiveLocationEngine {
        var selfEngine: SosLiveLocationEngine? = null
        val gateway = object : LiveLocationGateway {
            override fun hasValidSession(): Boolean =
                !authRepository.getFreshAccessToken().isNullOrBlank() &&
                    !stateStore.getAuthSession()?.userId.isNullOrBlank()

            override fun currentUserId(): String? = stateStore.getAuthSession()?.userId

            override fun hasLocationPermission(): Boolean {
                val fine = ContextCompat.checkSelfPermission(
                    applicationContext,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
                val coarse = ContextCompat.checkSelfPermission(
                    applicationContext,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ) == PackageManager.PERMISSION_GRANTED
                return fine || coarse
            }

            override fun fetchVerifiedActiveIncident(): ActiveIncidentFetchResult =
                sosRepository.fetchActiveIncidentResult()

            override fun uploadLocation(sample: LocationUploadSample): LocationUploadResult =
                sosRepository.uploadLocationUpdate(sample)

            override fun currentLastKnownFix(): LiveLocationTelemetry? =
                readAuthenticLastKnownTelemetry()

            override fun startLocationUpdates(onFix: (LiveLocationTelemetry) -> Unit): Boolean =
                registerAndroidLocationListeners(onFix)

            override fun stopLocationUpdates() {
                stopLocationCallbacksOnly()
            }

            override fun onStopRequested(reason: StopTrackingReason) {
                val activeRef = selfEngine
                if (engine != null && engine !== activeRef) {
                    return
                }
                activeTrackingIncidentRef.set(null)
                if (reason == StopTrackingReason.INACTIVE_INCIDENT) {
                    listeners.forEach { listener -> runCatching { listener.onIncidentClosedRemotely() } }
                }
                notifyStateListeners()
                val handler = locationHandler
                if (handler != null) {
                    handler.post {
                        if (engine != null && engine !== activeRef) {
                            return@post
                        }
                        ServiceCompat.stopForeground(
                            this@SosLiveLocationService,
                            ServiceCompat.STOP_FOREGROUND_REMOVE,
                        )
                        SafeMeshNotificationManager.dismissSosLiveTrackingNotification(applicationContext)
                        stopSelf()
                    }
                } else {
                    stopSelf()
                }
            }
        }

        val scheduler = object : LiveTrackingScheduler {
            override fun executeAsync(task: () -> Unit) {
                tryExecuteAsync(task)
            }

            override fun tryExecuteAsync(task: () -> Unit): Boolean {
                if (uploadExecutor.isShutdown) return false
                return try {
                    uploadExecutor.execute(task)
                    true
                } catch (_: RejectedExecutionException) {
                    Log.w(TAG, "Live location upload executor queue full or shut down")
                    false
                }
            }

            override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
                val handler = locationHandler ?: return object : CancellableScheduledTask {
                    override fun cancel() = Unit
                }
                val runnable = Runnable { task() }
                handler.postDelayed(runnable, delayMs.coerceAtLeast(1L))
                return object : CancellableScheduledTask {
                    override fun cancel() {
                        handler.removeCallbacks(runnable)
                    }
                }
            }
        }

        return SosLiveLocationEngine(
            gateway = gateway,
            scheduler = scheduler,
        ).also { created ->
            selfEngine = created
        }
    }

    @SuppressLint("MissingPermission")
    private fun registerAndroidLocationListeners(
        onFix: (LiveLocationTelemetry) -> Unit,
    ): Boolean {
        stopLocationCallbacksOnly()
        if (listenerRegistry.isClosed()) return false

        val fineGranted = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) return false

        val lm = getSystemService(LocationManager::class.java) ?: return false
        val looper = locationThread?.looper ?: return false

        val providers = buildList {
            if (fineGranted && runCatching { lm.isProviderEnabled(LocationManager.GPS_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.GPS_PROVIDER)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                runCatching { lm.isProviderEnabled(LocationManager.FUSED_PROVIDER) }.getOrDefault(false)
            ) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (runCatching { lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER) }.getOrDefault(false)) {
                add(LocationManager.NETWORK_PROVIDER)
            }
        }
        if (providers.isEmpty()) return false

        var registeredAny = false
        for (provider in providers) {
            if (listenerRegistry.isClosed()) break
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    onFix(location.toLiveTelemetry())
                }

                @Deprecated("Deprecated in Android SDK")
                override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit

                override fun onProviderEnabled(provider: String) = Unit

                override fun onProviderDisabled(provider: String) = Unit
            }
            val requested = runCatching {
                lm.requestLocationUpdates(
                    provider,
                    SosLiveLocationEngine.LOCATION_UPDATE_INTERVAL_MS,
                    0f,
                    listener,
                    looper,
                )
                true
            }.getOrDefault(false)

            if (requested) {
                if (listenerRegistry.addIfOpen(listener)) {
                    registeredAny = true
                } else {
                    // Service began shutting down while requestLocationUpdates was in flight; remove immediately.
                    runCatching { lm.removeUpdates(listener) }
                }
            }
        }
        return registeredAny
    }

    private fun stopLocationCallbacksOnly() {
        val lm = runCatching { getSystemService(LocationManager::class.java) }.getOrNull()
        val removed = listenerRegistry.drainActive()
        if (lm != null) {
            for (listener in removed) {
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    private fun closeAndRemoveAllLocationListeners() {
        val lm = runCatching { getSystemService(LocationManager::class.java) }.getOrNull()
        val removed = listenerRegistry.closeAndDrain()
        if (lm != null) {
            for (listener in removed) {
                runCatching { lm.removeUpdates(listener) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun readAuthenticLastKnownTelemetry(): LiveLocationTelemetry? {
        val fineGranted = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        val coarseGranted = ContextCompat.checkSelfPermission(
            applicationContext,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED
        if (!fineGranted && !coarseGranted) return null

        val lm = getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            if (fineGranted) add(LocationManager.GPS_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.NETWORK_PROVIDER)
        }
        val nowMs = System.currentTimeMillis()
        var newest: LiveLocationTelemetry? = null
        for (provider in providers) {
            val loc = runCatching { lm.getLastKnownLocation(provider) }.getOrNull() ?: continue
            val telemetry = loc.toLiveTelemetry()
            val valid = SosLocationClassifier.isValidFix(
                LocationFixSample(
                    latitude = telemetry.latitude,
                    longitude = telemetry.longitude,
                    accuracyMeters = telemetry.accuracyMeters,
                    recordedAtEpochMs = telemetry.recordedAtEpochMs,
                    isMock = telemetry.isMock,
                ),
                nowMs,
            )
            if (valid && (newest == null || telemetry.recordedAtEpochMs > newest.recordedAtEpochMs)) {
                newest = telemetry
            }
        }
        return newest
    }

    private fun Location.toLiveTelemetry(): LiveLocationTelemetry {
        val battery = runCatching {
            getSystemService(BatteryManager::class.java)
                ?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                ?.takeIf { it in 0..100 }
        }.getOrNull()
        return LiveLocationTelemetry(
            latitude = latitude,
            longitude = longitude,
            accuracyMeters = if (hasAccuracy()) accuracy.toDouble() else null,
            recordedAtEpochMs = time,
            isMock = LocationCompat.isMock(this),
            speedMps = if (hasSpeed() && speed >= 0f) speed.toDouble() else null,
            headingDegrees = if (hasBearing() && bearing in 0f..360f) bearing.toDouble() else null,
            batteryLevel = battery,
        )
    }

    interface TrackingStateListener {
        fun onTrackingStateChanged(activeIncidentId: String?)
        fun onIncidentClosedRemotely() {}
    }

    companion object {
        private const val TAG = "SosLiveLocationService"
        private const val UPLOAD_QUEUE_CAPACITY = 8
        private const val ACTION_START = "com.safemesh.app.location.action.START_LIVE_SOS"
        private const val ACTION_STOP = "com.safemesh.app.location.action.STOP_LIVE_SOS"
        private const val EXTRA_INCIDENT_ID = "extra_incident_id"

        private val activeTrackingIncidentRef = AtomicReference<String?>(null)
        private val listeners = CopyOnWriteArraySet<TrackingStateListener>()

        fun currentTrackingIncidentId(): String? = activeTrackingIncidentRef.get()

        fun isRunningForIncident(incidentId: String?): Boolean {
            val id = incidentId?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            return activeTrackingIncidentRef.get() == id
        }

        fun addStateListener(listener: TrackingStateListener) {
            listeners.add(listener)
        }

        fun removeStateListener(listener: TrackingStateListener) {
            listeners.remove(listener)
        }

        private fun notifyStateListeners() {
            val current = activeTrackingIncidentRef.get()
            listeners.forEach { listener ->
                runCatching { listener.onTrackingStateChanged(current) }
            }
        }

        /**
         * Starts [SosLiveLocationService] only when foreground execution allows it.
         * Never includes coordinates, JWTs, or secrets in Intent extras.
         */
        fun start(context: Context, incidentId: String): Boolean {
            val trimmed = incidentId.trim()
            if (trimmed.isEmpty()) return false
            val intent = Intent(context.applicationContext, SosLiveLocationService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_INCIDENT_ID, trimmed)
            }
            return runCatching {
                ContextCompat.startForegroundService(context.applicationContext, intent)
                true
            }.getOrDefault(false)
        }

        fun stop(context: Context) {
            activeTrackingIncidentRef.set(null)
            notifyStateListeners()
            val intent = Intent(context.applicationContext, SosLiveLocationService::class.java)
            runCatching { context.applicationContext.stopService(intent) }
            SafeMeshNotificationManager.dismissSosLiveTrackingNotification(context.applicationContext)
        }
    }
}
