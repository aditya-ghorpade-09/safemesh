package com.safemesh.app.motion

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.safemesh.app.MainActivity
import com.safemesh.app.call.AndroidEmergencyCallGateway
import com.safemesh.app.call.AutoCallResult
import com.safemesh.app.call.AutoEmergencyCallCoordinator
import com.safemesh.app.call.SharedPrefsAutoCallStore
import com.safemesh.app.data.ContactsLoadResult
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.ProfileLoadResult
import com.safemesh.app.data.SharedPrefsDeviceStateStore
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.newBoundedDaemonExecutor
import com.safemesh.app.fcm.SafeMeshNotificationManager
import com.safemesh.app.location.AndroidSosLocationProvider
import com.safemesh.app.location.SosLiveLocationService
import com.safemesh.app.sms.AndroidSmsSenderGateway
import com.safemesh.app.sms.SharedPrefsSmsDispatchHistoryStore
import com.safemesh.app.sms.SmsFallbackCoordinator
import com.safemesh.app.sms.SmsFallbackRepository
import com.safemesh.app.sms.SmsFallbackSummary
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

sealed class MotionDetectionServiceState {
    data object Stopped : MotionDetectionServiceState()
    data object Monitoring : MotionDetectionServiceState()
    data class Countdown(val secondsRemaining: Int) : MotionDetectionServiceState()
    data object DispatchingSos : MotionDetectionServiceState()
    data class SensorUnavailable(val message: String) : MotionDetectionServiceState()
    data class Dispatched(
        val dispatchResult: SosDispatchResult.Active,
        val smsSummary: SmsFallbackSummary?,
        val autoCallResult: AutoCallResult?,
    ) : MotionDetectionServiceState()
    data class DispatchFailed(val message: String) : MotionDetectionServiceState()
}

/**
 * Foreground service monitoring the device accelerometer for suspected phone snatching
 * when explicitly enabled by the user. Continues running when the app is backgrounded or
 * screen-locked, runs the 5-second PIN-free cancelable countdown, and dispatches the
 * standard SafeMesh SOS flow (`trigger_source = "motion_detection"`) if uncancelled.
 */
class MotionDetectionService : Service(), SensorEventListener {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val sosExecutor = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-motion-sos",
        workerCount = 1,
        queueCapacity = 4,
    )
    private val detector = MotionSnatchDetector()
    private val isCountdownTickerScheduled = AtomicBoolean(false)
    private val isDispatchingRef = AtomicBoolean(false)

    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var sensorRegistered = false

    private lateinit var stateStore: SharedPrefsDeviceStateStore
    private lateinit var authRepository: SupabaseAuthRepository
    private lateinit var sosRepository: SosRepository
    private lateinit var locationProvider: AndroidSosLocationProvider
    private lateinit var profileContactsRepository: ProfileContactsRepository
    private lateinit var smsFallbackCoordinator: SmsFallbackCoordinator
    private lateinit var autoCallCoordinator: AutoEmergencyCallCoordinator

    private val countdownTickRunnable = object : Runnable {
        override fun run() {
            if (!detector.isCountdownActive()) {
                isCountdownTickerScheduled.set(false)
                return
            }
            if (isSosCurrentlyActiveOnDevice()) {
                detector.cancelCountdown(System.currentTimeMillis())
                isCountdownTickerScheduled.set(false)
                SafeMeshNotificationManager.dismissSnatchCountdownNotification(applicationContext)
                publishState(MotionDetectionServiceState.Monitoring)
                return
            }

            val shouldTriggerSos = detector.tickCountdownSecond(hasActiveSos = false)
            if (shouldTriggerSos) {
                isCountdownTickerScheduled.set(false)
                SafeMeshNotificationManager.dismissSnatchCountdownNotification(applicationContext)
                triggerMotionSosDispatch()
            } else {
                val secs = detector.currentSecondsRemaining()
                SafeMeshNotificationManager.showSnatchCountdownNotification(
                    context = applicationContext,
                    secondsRemaining = secs,
                    cancelPendingIntent = buildCancelPendingIntent(),
                )
                publishState(MotionDetectionServiceState.Countdown(secs))
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        stateStore = SharedPrefsDeviceStateStore(applicationContext)
        authRepository = SupabaseAuthRepository.create(applicationContext)
        sosRepository = SosRepository.create(authRepository, stateStore)
        locationProvider = AndroidSosLocationProvider(applicationContext)
        profileContactsRepository = ProfileContactsRepository.create(authRepository, stateStore)
        smsFallbackCoordinator = SmsFallbackCoordinator(
            senderGateway = AndroidSmsSenderGateway(applicationContext),
            syncGateway = SmsFallbackRepository.create(authRepository, stateStore),
            historyStore = SharedPrefsSmsDispatchHistoryStore(applicationContext),
        )
        autoCallCoordinator = AutoEmergencyCallCoordinator(
            callGateway = AndroidEmergencyCallGateway(applicationContext),
            attemptedStore = SharedPrefsAutoCallStore(applicationContext),
        )
        sensorManager = getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceCleanly(MotionDetectionServiceState.Stopped)
                return START_NOT_STICKY
            }
            ACTION_CANCEL_COUNTDOWN -> {
                cancelPendingCountdown()
                return START_NOT_STICKY
            }
        }

        if (!MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext) ||
            stateStore.getAuthSession() == null
        ) {
            stopServiceCleanly(MotionDetectionServiceState.Stopped)
            return START_NOT_STICKY
        }

        val notification = SafeMeshNotificationManager.buildMotionDetectionActiveNotification(applicationContext)
        val startedForeground = runCatching {
            val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            } else {
                0
            }
            ServiceCompat.startForeground(
                this,
                SafeMeshNotificationManager.MOTION_DETECTION_NOTIFICATION_ID,
                notification,
                fgsType,
            )
        }.isSuccess

        if (!startedForeground) {
            Log.w(TAG, "Unable to enter foreground for MotionDetectionService")
            MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
            stopServiceCleanly(
                MotionDetectionServiceState.SensorUnavailable(
                    "Unable to start background motion monitoring service on this device.",
                ),
            )
            return START_NOT_STICKY
        }

        val sensor = accelerometer
        val manager = sensorManager
        if (sensor == null || manager == null) {
            MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
            stopServiceCleanly(
                MotionDetectionServiceState.SensorUnavailable(
                    "Accelerometer sensor is not available on this device.",
                ),
            )
            return START_NOT_STICKY
        }

        if (!sensorRegistered) {
            sensorRegistered = runCatching {
                manager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_UI)
            }.getOrDefault(false)
            if (!sensorRegistered) {
                MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
                stopServiceCleanly(
                    MotionDetectionServiceState.SensorUnavailable(
                        "Failed to attach accelerometer listener.",
                    ),
                )
                return START_NOT_STICKY
            }
        }

        if (!detector.isCountdownActive() && !isDispatchingRef.get()) {
            publishState(MotionDetectionServiceState.Monitoring)
        }
        return START_NOT_STICKY
    }

    override fun onSensorChanged(event: SensorEvent?) {
        val values = event?.values ?: return
        if (values.size < 3) return
        if (!MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext)) return
        if (stateStore.getAuthSession() == null) return
        if (isDispatchingRef.get()) return

        val nowMs = System.currentTimeMillis()
        val outcome = detector.onAccelerationSample(
            x = values[0].toDouble(),
            y = values[1].toDouble(),
            z = values[2].toDouble(),
            nowMs = nowMs,
            hasActiveSos = isSosCurrentlyActiveOnDevice(),
        )
        if (outcome == MotionSampleOutcome.TRIGGER_COUNTDOWN) {
            mainHandler.post { onCountdownTriggered() }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun onCountdownTriggered() {
        if (!detector.isCountdownActive() || isSosCurrentlyActiveOnDevice() || isDispatchingRef.get()) {
            return
        }
        val secs = detector.currentSecondsRemaining()
        publishState(MotionDetectionServiceState.Countdown(secs))
        SafeMeshNotificationManager.showSnatchCountdownNotification(
            context = applicationContext,
            secondsRemaining = secs,
            cancelPendingIntent = buildCancelPendingIntent(),
        )

        if (isAppForegroundRef.get()) {
            runCatching {
                val openIntent = Intent(applicationContext, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra(SafeMeshNotificationManager.EXTRA_OPEN_SNATCH_COUNTDOWN, true)
                }
                startActivity(openIntent)
            }
        }

        if (isCountdownTickerScheduled.compareAndSet(false, true)) {
            mainHandler.postDelayed(countdownTickRunnable, 1_000L)
        }
    }

    private fun cancelPendingCountdown() {
        mainHandler.removeCallbacks(countdownTickRunnable)
        isCountdownTickerScheduled.set(false)
        detector.cancelCountdown(System.currentTimeMillis())
        SafeMeshNotificationManager.dismissSnatchCountdownNotification(applicationContext)
        if (MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext) && sensorRegistered) {
            publishState(MotionDetectionServiceState.Monitoring)
        } else {
            publishState(MotionDetectionServiceState.Stopped)
        }
    }

    private fun triggerMotionSosDispatch() {
        if (!isDispatchingRef.compareAndSet(false, true)) return
        publishState(MotionDetectionServiceState.DispatchingSos)

        val submitted = runCatching {
            sosExecutor.execute {
                try {
                    val token = authRepository.getFreshAccessToken()
                    if (token.isNullOrBlank()) {
                        mainHandler.post {
                            publishState(
                                MotionDetectionServiceState.DispatchFailed(
                                    "Authentication expired; unable to dispatch motion SOS.",
                                ),
                            )
                        }
                        return@execute
                    }

                    val existingActive = sosRepository.fetchActiveIncident()
                    val alreadyHadActive = existingActive != null && existingActive.status == "active"
                    val capturedLocation = locationProvider.captureFreshOrFallbackLocation()
                    val dispatchRes = sosRepository.dispatchSos(
                        capturedLocation = capturedLocation,
                        triggerSource = "motion_detection",
                        knownActiveIncident = existingActive,
                    )

                    if (dispatchRes is SosDispatchResult.Active) {
                        val incident = dispatchRes.incident
                        val contacts = when (val cRes = profileContactsRepository.listEmergencyContacts()) {
                            is ContactsLoadResult.Loaded -> cRes.contacts
                            is ContactsLoadResult.Failed -> emptyList()
                        }
                        val profileName = (profileContactsRepository.fetchOwnProfile() as? ProfileLoadResult.Loaded)
                            ?.profile
                            ?.fullName
                            ?.takeIf { it.isNotBlank() }

                        val isNewActivation = !alreadyHadActive && dispatchRes.created
                        val smsSummary = if (isNewActivation) {
                            smsFallbackCoordinator.dispatchForActiveIncident(
                                incidentId = incident.id,
                                citizenName = profileName,
                                latitude = capturedLocation.latitude ?: incident.initialLatitude,
                                longitude = capturedLocation.longitude ?: incident.initialLongitude,
                                contacts = contacts,
                            )
                        } else {
                            null
                        }

                        val autoCallRes = autoCallCoordinator.attemptAutoCallForNewIncident(
                            incidentId = incident.id,
                            isNewIncidentActivation = isNewActivation,
                            isFeatureEnabled = MotionFeaturePreferences.isAutoCallEnabled(applicationContext),
                            contacts = contacts,
                        )

                        mainHandler.post {
                            if (isAppForegroundRef.get() && hasLocationPermissionForService()) {
                                SosLiveLocationService.start(applicationContext, incident.id)
                            }
                            publishState(
                                MotionDetectionServiceState.Dispatched(
                                    dispatchResult = dispatchRes,
                                    smsSummary = smsSummary,
                                    autoCallResult = autoCallRes,
                                ),
                            )
                        }
                    } else if (dispatchRes is SosDispatchResult.Failed) {
                        mainHandler.post {
                            publishState(MotionDetectionServiceState.DispatchFailed(dispatchRes.message))
                        }
                    }
                } catch (err: Exception) {
                    Log.w(TAG, "Motion SOS dispatch error: ${err.javaClass.simpleName}: ${err.message}")
                    mainHandler.post {
                        publishState(
                            MotionDetectionServiceState.DispatchFailed(
                                "Motion SOS dispatch failed (${err.javaClass.simpleName}).",
                            ),
                        )
                    }
                } finally {
                    isDispatchingRef.set(false)
                }
            }
            true
        }.getOrDefault(false)

        if (!submitted) {
            isDispatchingRef.set(false)
            publishState(MotionDetectionServiceState.DispatchFailed("Motion SOS dispatch queue busy."))
        }
    }

    private fun hasLocationPermissionForService(): Boolean {
        val fine = ContextCompat.checkSelfPermission(
            applicationContext,
            android.Manifest.permission.ACCESS_FINE_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(
            applicationContext,
            android.Manifest.permission.ACCESS_COARSE_LOCATION,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun isSosCurrentlyActiveOnDevice(): Boolean =
        hasActiveSosInAppRef.get() || SosLiveLocationService.currentTrackingIncidentId() != null

    private fun buildCancelPendingIntent(): PendingIntent {
        val cancelIntent = Intent(applicationContext, MotionDetectionService::class.java).apply {
            action = ACTION_CANCEL_COUNTDOWN
        }
        return PendingIntent.getService(
            applicationContext,
            SafeMeshNotificationManager.SNATCH_COUNTDOWN_NOTIFICATION_ID,
            cancelIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun stopServiceCleanly(finalState: MotionDetectionServiceState) {
        mainHandler.removeCallbacks(countdownTickRunnable)
        isCountdownTickerScheduled.set(false)
        detector.reset()
        if (sensorRegistered) {
            runCatching { sensorManager?.unregisterListener(this) }
            sensorRegistered = false
        }
        SafeMeshNotificationManager.dismissMotionNotifications(applicationContext)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        publishState(finalState)
        stopSelf()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(countdownTickRunnable)
        isCountdownTickerScheduled.set(false)
        if (sensorRegistered) {
            runCatching { sensorManager?.unregisterListener(this) }
            sensorRegistered = false
        }
        detector.reset()
        SafeMeshNotificationManager.dismissMotionNotifications(applicationContext)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        if (stateRef.get() !is MotionDetectionServiceState.SensorUnavailable) {
            publishState(MotionDetectionServiceState.Stopped)
        }
        locationProvider.shutdown()
        sosExecutor.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "MotionDetectionService"
        private const val ACTION_START = "com.safemesh.app.motion.ACTION_START"
        private const val ACTION_STOP = "com.safemesh.app.motion.ACTION_STOP"
        private const val ACTION_CANCEL_COUNTDOWN = "com.safemesh.app.motion.ACTION_CANCEL_COUNTDOWN"

        private val stateRef = AtomicReference<MotionDetectionServiceState>(MotionDetectionServiceState.Stopped)
        private val listeners = CopyOnWriteArraySet<(MotionDetectionServiceState) -> Unit>()
        private val isAppForegroundRef = AtomicBoolean(false)
        private val hasActiveSosInAppRef = AtomicBoolean(false)

        fun start(context: Context): Boolean {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MotionDetectionService::class.java).apply {
                action = ACTION_START
            }
            return runCatching {
                ContextCompat.startForegroundService(appCtx, intent)
                true
            }.getOrElse { err ->
                Log.w(TAG, "Failed starting MotionDetectionService: ${err.javaClass.simpleName}")
                false
            }
        }

        fun stop(context: Context) {
            val appCtx = context.applicationContext
            runCatching {
                appCtx.stopService(Intent(appCtx, MotionDetectionService::class.java))
            }
            SafeMeshNotificationManager.dismissMotionNotifications(appCtx)
            publishState(MotionDetectionServiceState.Stopped)
        }

        fun cancelCountdown(context: Context) {
            val appCtx = context.applicationContext
            val intent = Intent(appCtx, MotionDetectionService::class.java).apply {
                action = ACTION_CANCEL_COUNTDOWN
            }
            runCatching { appCtx.startService(intent) }
        }

        fun setAppForegroundState(isForeground: Boolean) {
            isAppForegroundRef.set(isForeground)
        }

        fun setActiveSosInApp(activeSos: SosIncident?) {
            hasActiveSosInAppRef.set(activeSos != null && activeSos.status == "active")
        }

        fun currentState(): MotionDetectionServiceState = stateRef.get()

        fun addStateListener(listener: (MotionDetectionServiceState) -> Unit) {
            listeners.add(listener)
            listener(stateRef.get())
        }

        fun removeStateListener(listener: (MotionDetectionServiceState) -> Unit) {
            listeners.remove(listener)
        }

        private fun publishState(state: MotionDetectionServiceState) {
            stateRef.set(state)
            for (listener in listeners) {
                runCatching { listener(state) }
            }
        }
    }
}
