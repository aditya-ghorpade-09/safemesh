package com.safemesh.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import com.safemesh.app.call.AndroidEmergencyCallGateway
import com.safemesh.app.call.AutoEmergencyCallCoordinator
import com.safemesh.app.call.SharedPrefsAutoCallStore
import com.safemesh.app.data.ActiveIncidentSyncCoordinator
import com.safemesh.app.data.AuthResult
import com.safemesh.app.data.AuthSession
import com.safemesh.app.data.CitizenGuardianResponseTracker
import com.safemesh.app.data.CitizenProfile
import com.safemesh.app.data.ContactMutationResult
import com.safemesh.app.data.ContactsLoadResult
import com.safemesh.app.data.DeviceSyncStatus
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.GuardianResponseScheduler
import com.safemesh.app.data.GuardianResponseUiState
import com.safemesh.app.data.PinStatusFetchResult
import com.safemesh.app.data.PinUpdateResult
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.ProfileLoadResult
import com.safemesh.app.data.ProfileSaveResult
import com.safemesh.app.data.SafeTimerRepository
import com.safemesh.app.data.SafetyPinRepository
import com.safemesh.app.data.SafetyPinStatus
import com.safemesh.app.data.SharedPrefsDeviceStateStore
import com.safemesh.app.data.SharedPrefsSafeTimerStateStore
import com.safemesh.app.data.SosCancelResult
import com.safemesh.app.data.SosDispatchResult
import com.safemesh.app.data.SosIncident
import com.safemesh.app.data.SosRepository
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.UiCallbackSessionFence
import com.safemesh.app.data.newBoundedDaemonExecutor
import com.safemesh.app.fcm.SafeMeshNotificationManager
import com.safemesh.app.guardian.AcceptedIncidentLocationResult
import com.safemesh.app.guardian.AndroidGuardianLocationController
import com.safemesh.app.guardian.GuardianAssignmentActionResult
import com.safemesh.app.guardian.GuardianAssignmentStatus
import com.safemesh.app.guardian.GuardianAssignmentsLoadResult
import com.safemesh.app.guardian.GuardianLocationSample
import com.safemesh.app.guardian.GuardianLocationUploadResult
import com.safemesh.app.guardian.GuardianModeUiState
import com.safemesh.app.guardian.GuardianProfileUpdateResult
import com.safemesh.app.guardian.GuardianRepository
import com.safemesh.app.guardian.GuardianSharingStopReason
import com.safemesh.app.location.AndroidSosLocationProvider
import com.safemesh.app.location.CancellableScheduledTask
import com.safemesh.app.location.CapturedSosLocation
import com.safemesh.app.location.SosLiveLocationService
import com.safemesh.app.location.SosLiveTrackingStartPolicy
import com.safemesh.app.motion.MotionDetectionService
import com.safemesh.app.motion.MotionDetectionServiceState
import com.safemesh.app.motion.MotionFeaturePreferences
import com.safemesh.app.onboarding.OnboardingPolicy
import com.safemesh.app.onboarding.OnboardingStep
import com.safemesh.app.onboarding.OnboardingUiState
import com.safemesh.app.onboarding.OnboardingValidator
import com.safemesh.app.onboarding.PersonalDetailsValidationResult
import com.safemesh.app.onboarding.PostAuthDestination
import com.safemesh.app.safetimer.AndroidSafeTimerNotifier
import com.safemesh.app.safetimer.SafeTimerAlarmScheduler
import com.safemesh.app.safetimer.SafeTimerController
import com.safemesh.app.safetimer.SafeTimerCoordinator
import com.safemesh.app.safetimer.SafeTimerDeepLinkParser
import com.safemesh.app.safetimer.SafeTimerRuntime
import com.safemesh.app.safetimer.SafeTimerUiState
import com.safemesh.app.saferoute.NearbySafetyPlacesResult
import com.safemesh.app.saferoute.SafeRouteCoordinate
import com.safemesh.app.saferoute.SafeRoutePlace
import com.safemesh.app.saferoute.SafeRoutePlanResult
import com.safemesh.app.saferoute.SafeRouteRepository
import com.safemesh.app.saferoute.SafeRouteSearchResult
import com.safemesh.app.saferoute.SafeRouteUiState
import com.safemesh.app.safetytoolkit.LocationShareMessageResult
import com.safemesh.app.safetytoolkit.SafetyToolkitContent
import com.safemesh.app.safetytoolkit.SafetyToolkitUiState
import com.safemesh.app.safetytoolkit.SafetyToolkitShareFormatter
import com.safemesh.app.settings.SettingsPermissionEvaluator
import com.safemesh.app.settings.SettingsPermissionItem
import com.safemesh.app.settings.SettingsPermissionKind
import com.safemesh.app.settings.SettingsPermissionSnapshot
import com.safemesh.app.sms.AndroidSmsSenderGateway
import com.safemesh.app.sms.SharedPrefsSmsDispatchHistoryStore
import com.safemesh.app.sms.SmsDeliveryStatusReceiver
import com.safemesh.app.sms.SmsFallbackCoordinator
import com.safemesh.app.sms.SmsFallbackRepository
import com.safemesh.app.sms.SmsFallbackSummary
import com.safemesh.app.sms.SmsSyncStatus
import com.safemesh.app.ui.screens.EmergencyContactsScreen
import com.safemesh.app.ui.screens.FeaturePlaceholderScreen
import com.safemesh.app.ui.screens.GuardianModeScreen
import com.safemesh.app.ui.screens.HomeScreen
import com.safemesh.app.ui.screens.OnboardingScreen
import com.safemesh.app.ui.screens.PersonalInformationScreen
import com.safemesh.app.ui.screens.SafeMeshFeature
import com.safemesh.app.ui.screens.SafeRouteScreen
import com.safemesh.app.ui.screens.SafetyToolkitScreen
import com.safemesh.app.ui.screens.SafeTimerScreen
import com.safemesh.app.ui.screens.SafetyPinScreen
import com.safemesh.app.ui.screens.SettingsScreen
import com.safemesh.app.ui.screens.SnatchCountdownScreen
import com.safemesh.app.ui.screens.SosActiveScreen
import com.safemesh.app.ui.screens.SosConfirmationScreen
import com.safemesh.app.ui.components.SafeMeshBrandLogo
import com.safemesh.app.ui.components.SafeMeshCard
import com.safemesh.app.ui.components.SafeMeshFeedbackBanner
import com.safemesh.app.ui.components.SafeMeshStaggeredSection
import com.safemesh.app.ui.components.SafeMeshStatusTone
import com.safemesh.app.ui.components.rememberReducedMotionEnabled
import com.safemesh.app.ui.theme.SafeMeshColors
import com.safemesh.app.ui.theme.SafeMeshShapes
import com.safemesh.app.ui.theme.SafeMeshSpacing
import com.safemesh.app.ui.theme.SafeMeshTheme
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

private sealed interface SafeMeshRoute {
    data object Home : SafeMeshRoute
    data object Onboarding : SafeMeshRoute
    data class Feature(val feature: SafeMeshFeature) : SafeMeshRoute
    data object SafeTimer : SafeMeshRoute
    data object SafeRoute : SafeMeshRoute
    data object SafetyToolkit : SafeMeshRoute
    data object GuardianMode : SafeMeshRoute
    data object ProfileSettings : SafeMeshRoute
    data object PersonalInfo : SafeMeshRoute
    data object EmergencyContacts : SafeMeshRoute
    data object SafetyPin : SafeMeshRoute
    data object SosConfirmation : SafeMeshRoute
    data object SnatchCountdown : SafeMeshRoute
    data object SosActive : SafeMeshRoute
}

class MainActivity : ComponentActivity() {
    private val backgroundExecutor = Executors.newSingleThreadExecutor()
    private val guardedBackgroundExecutor = Executor { task ->
        executeOnBackgroundExecutor { task.run() }
    }
    private val sosExecutor = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-sos",
        workerCount = 2,
        queueCapacity = SOS_EXECUTOR_QUEUE_CAPACITY,
    )
    private val smsExecutor = newBoundedDaemonExecutor(
        threadNamePrefix = "safemesh-sms",
        workerCount = 1,
        queueCapacity = 8,
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val activeIncidentCoordinator = ActiveIncidentSyncCoordinator()
    private val uiSessionFence = UiCallbackSessionFence()
    private lateinit var authRepository: SupabaseAuthRepository
    private lateinit var locationProvider: AndroidSosLocationProvider
    private lateinit var sosRepository: SosRepository
    private lateinit var guardianResponseTracker: CitizenGuardianResponseTracker
    private lateinit var guardianRepository: GuardianRepository
    private lateinit var guardianLocationController: AndroidGuardianLocationController
    private lateinit var smsFallbackRepository: SmsFallbackRepository
    private lateinit var smsDispatchHistoryStore: SharedPrefsSmsDispatchHistoryStore
    private lateinit var smsFallbackCoordinator: SmsFallbackCoordinator
    private lateinit var autoEmergencyCallCoordinator: AutoEmergencyCallCoordinator
    private lateinit var safetyPinRepository: SafetyPinRepository
    private lateinit var profileContactsRepository: ProfileContactsRepository
    private lateinit var safeTimerAlarmScheduler: SafeTimerAlarmScheduler
    private lateinit var safeTimerNotifier: AndroidSafeTimerNotifier
    private lateinit var safeTimerController: SafeTimerController

    private var lastTappedIncidentId by mutableStateOf<String?>(null)
    private var lastTappedTriggerSource by mutableStateOf<String?>(null)
    private var hasNotificationPermission by mutableStateOf(false)
    private var hasLocationPermission by mutableStateOf(false)
    private var hasSmsPermission by mutableStateOf(false)
    private var smsPermissionDenied by mutableStateOf(false)
    private var hasCallPhonePermission by mutableStateOf(false)
    private var isAwaitingSosLocationPermission by mutableStateOf(false)
    private var sosLocationPermissionDenied by mutableStateOf(false)
    private var isActivityForegroundPermitted by mutableStateOf(false)

    private val smsStatusListener = object : SmsDeliveryStatusReceiver.StatusListener {
        override fun onSmsStatusUpdated(
            incidentId: String,
            contactId: String,
            status: SmsSyncStatus,
            errorMessage: String?,
        ) {
            mainHandler.post {
                if (isDestroyed) return@post
                val current = smsFallbackSummary ?: return@post
                if (current.incidentId != incidentId) return@post
                val updatedContacts = current.contactStatuses.map { item ->
                    if (item.contactId == contactId) {
                        item.copy(status = status, errorMessage = errorMessage ?: item.errorMessage)
                    } else {
                        item
                    }
                }
                smsFallbackSummary = current.copy(contactStatuses = updatedContacts)
            }
        }
    }

    private val liveTrackingStateListener = object : SosLiveLocationService.TrackingStateListener {
        override fun onTrackingStateChanged(activeIncidentId: String?) = Unit

        override fun onIncidentClosedRemotely() {
            mainHandler.post {
                if (!isDestroyed && activeSession != null) {
                    refreshActiveIncidentOnResume()
                }
            }
        }
    }

    private val motionStateListener: (MotionDetectionServiceState) -> Unit = { motionState ->
        mainHandler.post {
            if (isDestroyed) return@post
            when (motionState) {
                MotionDetectionServiceState.Stopped -> {
                    isMotionMonitoringActive = false
                    isMotionSosDispatching = false
                    isMotionDetectionEnabled = MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext)
                    if (currentRoute == SafeMeshRoute.SnatchCountdown) {
                        currentRoute = SafeMeshRoute.Home
                    }
                }
                MotionDetectionServiceState.Monitoring -> {
                    isMotionMonitoringActive = true
                    isMotionSosDispatching = false
                    motionStatusMessage = null
                    if (currentRoute == SafeMeshRoute.SnatchCountdown) {
                        currentRoute = SafeMeshRoute.Home
                    }
                }
                is MotionDetectionServiceState.Countdown -> {
                    isMotionMonitoringActive = true
                    isMotionSosDispatching = false
                    snatchCountdownSeconds = motionState.secondsRemaining
                    if (activeSession != null && activeIncident?.status != "active") {
                        currentRoute = SafeMeshRoute.SnatchCountdown
                    }
                }
                MotionDetectionServiceState.DispatchingSos -> {
                    isMotionSosDispatching = true
                    if (activeSession != null) {
                        currentRoute = SafeMeshRoute.SnatchCountdown
                    }
                }
                is MotionDetectionServiceState.SensorUnavailable -> {
                    isMotionMonitoringActive = false
                    isMotionDetectionEnabled = false
                    isMotionSosDispatching = false
                    motionStatusMessage = motionState.message
                }
                is MotionDetectionServiceState.Dispatched -> {
                    isMotionSosDispatching = false
                    val dispatchRes = motionState.dispatchResult
                    activeIncidentCoordinator.endMutationSuccess(dispatchRes.incident, dispatchRes)
                    activeIncident = dispatchRes.incident
                    activeDispatchResult = dispatchRes
                    MotionDetectionService.setActiveSosInApp(dispatchRes.incident)
                    if (motionState.smsSummary != null) {
                        smsFallbackSummary = motionState.smsSummary
                    }
                    if (motionState.autoCallResult != null) {
                        autoCallStatusMessage = motionState.autoCallResult.statusMessage
                    }
                    syncLiveLocationTracking(dispatchRes.incident)
                    if (activeSession != null) {
                        currentRoute = SafeMeshRoute.SosActive
                    }
                }
                is MotionDetectionServiceState.DispatchFailed -> {
                    isMotionSosDispatching = false
                    sosDispatchError = motionState.message
                    if (activeSession != null && currentRoute == SafeMeshRoute.SnatchCountdown) {
                        currentRoute = SafeMeshRoute.SosActive
                    }
                }
            }
        }
    }

    private var activeSession by mutableStateOf<AuthSession?>(null)
    private var deviceSyncStatus by mutableStateOf<DeviceSyncStatus?>(null)
    private var isSignUpMode by mutableStateOf(false)
    private var emailInput by mutableStateOf("")
    private var passwordInput by mutableStateOf("")
    private var confirmPasswordInput by mutableStateOf("")
    private var isBusy by mutableStateOf(false)
    private var errorMessage by mutableStateOf<String?>(null)
    private var infoMessage by mutableStateOf<String?>(null)
    private var currentRoute by mutableStateOf<SafeMeshRoute>(SafeMeshRoute.Home)

    // Manual SOS UI state
    private var activeIncident by mutableStateOf<SosIncident?>(null)
    private var activeDispatchResult by mutableStateOf<SosDispatchResult.Active?>(null)
    private var isSosDispatching by mutableStateOf(false)
    private var sosDispatchError by mutableStateOf<String?>(null)
    private var sosLocationNotice by mutableStateOf<String?>(null)
    private var guardianResponseUiState by mutableStateOf(GuardianResponseUiState())
    private var isSosCancelling by mutableStateOf(false)
    private var sosCancelPinError by mutableStateOf<String?>(null)
    private var sosCancelledMessage by mutableStateOf<String?>(null)
    private var smsFallbackSummary by mutableStateOf<SmsFallbackSummary?>(null)
    private var autoCallStatusMessage by mutableStateOf<String?>(null)
    private var isMotionDetectionEnabled by mutableStateOf(false)
    private var isMotionMonitoringActive by mutableStateOf(false)
    private var motionStatusMessage by mutableStateOf<String?>(null)
    private var snatchCountdownSeconds by mutableStateOf(5)
    private var isMotionSosDispatching by mutableStateOf(false)
    private var isAutoCallEnabled by mutableStateOf(false)
    private var autoCallSettingNote by mutableStateOf<String?>(null)

    // Safety PIN UI state (never stores PIN values)
    private var safetyPinStatus by mutableStateOf<SafetyPinStatus?>(null)
    private var safetyPinStatusError by mutableStateOf<String?>(null)
    private var isLoadingPinStatus by mutableStateOf(false)
    private var isUpdatingSafetyPin by mutableStateOf(false)
    private var safetyPinSubmitError by mutableStateOf<String?>(null)
    private var safetyPinSuccessMessage by mutableStateOf<String?>(null)
    private var safetyPinReturnRoute by mutableStateOf<SafeMeshRoute>(SafeMeshRoute.ProfileSettings)
    private var emergencyContactsReturnRoute by mutableStateOf<SafeMeshRoute>(SafeMeshRoute.ProfileSettings)
    private var guardianModeReturnRoute by mutableStateOf<SafeMeshRoute>(SafeMeshRoute.Home)
    private var safetyToolkitReturnRoute by mutableStateOf<SafeMeshRoute>(SafeMeshRoute.Home)
    private var settingsPermissionItems by mutableStateOf<List<SettingsPermissionItem>>(emptyList())

    // Safe Timer UI state & notification deep-link target
    private var safeTimerUiState by mutableStateOf(SafeTimerUiState())
    private var pendingSafeTimerDeepLink by mutableStateOf(false)
    private var pendingGuardianDeepLink by mutableStateOf(false)
    private var pendingGuardianIncidentId by mutableStateOf<String?>(null)
    private var guardianModeUiState by mutableStateOf(GuardianModeUiState())
    private val safeRouteRepository = SafeRouteRepository()
    private var safeRouteUiState by mutableStateOf(SafeRouteUiState())
    private var safetyToolkitUiState by mutableStateOf(SafetyToolkitUiState())
    private var onboardingUiState by mutableStateOf(OnboardingUiState())

    // Citizen Profile & Emergency Contacts UI state
    private var citizenProfile by mutableStateOf<CitizenProfile?>(null)
    private var isLoadingProfile by mutableStateOf(false)
    private var isSavingProfile by mutableStateOf(false)
    private var profileErrorMessage by mutableStateOf<String?>(null)
    private var profileSuccessMessage by mutableStateOf<String?>(null)
    private var emergencyContacts by mutableStateOf<List<EmergencyContact>>(emptyList())
    private var emergencyContactsLoaded by mutableStateOf(false)
    private var isLoadingContacts by mutableStateOf(false)
    private var isMutatingContacts by mutableStateOf(false)
    private var contactsErrorMessage by mutableStateOf<String?>(null)
    private var contactsSuccessMessage by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        val redBarColor = AndroidColor.parseColor("#F00016")
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(redBarColor),
            navigationBarStyle = SystemBarStyle.dark(redBarColor),
        )
        super.onCreate(savedInstanceState)

        val stateStore = SharedPrefsDeviceStateStore(applicationContext)
        authRepository = SupabaseAuthRepository.create(applicationContext)
        locationProvider = AndroidSosLocationProvider(applicationContext)
        sosRepository = SosRepository.create(authRepository, stateStore)
        guardianResponseTracker = CitizenGuardianResponseTracker(
            fetcher = { incidentId -> sosRepository.fetchAcceptedGuardianCount(incidentId) },
            scheduler = object : GuardianResponseScheduler {
                override fun tryExecuteAsync(task: () -> Unit): Boolean =
                    executeOnBackgroundExecutor(task = task)

                override fun scheduleDelayed(delayMs: Long, task: () -> Unit): CancellableScheduledTask {
                    val runnable = Runnable { task() }
                    mainHandler.postDelayed(runnable, delayMs.coerceAtLeast(0L))
                    return object : CancellableScheduledTask {
                        override fun cancel() {
                            mainHandler.removeCallbacks(runnable)
                        }
                    }
                }

                override fun dispatchToMain(task: () -> Unit) {
                    mainHandler.post(task)
                }
            },
            onStateChanged = { next ->
                guardianResponseUiState = next
            },
        )
        guardianRepository = GuardianRepository.create(authRepository, stateStore)
        guardianLocationController = AndroidGuardianLocationController(
            context = applicationContext,
            authRepository = authRepository,
            stateStore = stateStore,
            guardianRepository = guardianRepository,
            onUploadSuccess = { recordedAtIso, accuracyMeters ->
                mainHandler.post {
                    if (isDestroyed) return@post
                    guardianModeUiState = guardianModeUiState.copy(
                        isUploadingLocation = false,
                        isGpsEnabled = true,
                        lastUploadedAtIso = recordedAtIso,
                        lastAccuracyMeters = accuracyMeters,
                        statusMessage = "Guardian discovery location updated.",
                        errorMessage = null,
                    )
                }
            },
            onTransientError = { message ->
                mainHandler.post {
                    if (isDestroyed) return@post
                    guardianModeUiState = guardianModeUiState.copy(
                        isUploadingLocation = false,
                        errorMessage = message,
                    )
                }
            },
            onStopped = { reason, message ->
                mainHandler.post {
                    if (isDestroyed) return@post
                    val gpsDisabled = reason == GuardianSharingStopReason.GPS_DISABLED
                    val permissionLost = reason == GuardianSharingStopReason.PERMISSION_REVOKED
                    val shouldDisplayError = reason != GuardianSharingStopReason.EXPLICIT_STOP &&
                        reason != GuardianSharingStopReason.SIGNED_OUT &&
                        reason != GuardianSharingStopReason.GUARDIAN_MODE_DISABLED
                    guardianModeUiState = guardianModeUiState.copy(
                        isSharingActive = false,
                        isUploadingLocation = false,
                        guardianAvailability = if (reason == GuardianSharingStopReason.NOT_AVAILABLE_ON_SERVER ||
                            reason == GuardianSharingStopReason.GUARDIAN_MODE_DISABLED ||
                            reason == GuardianSharingStopReason.SIGNED_OUT
                        ) {
                            GuardianModeUiState.AVAILABILITY_UNAVAILABLE
                        } else {
                            guardianModeUiState.guardianAvailability
                        },
                        isGpsEnabled = !gpsDisabled && locationProvider.isLocationEnabled(),
                        hasLocationPermission = !permissionLost && locationProvider.hasAnyLocationPermission(),
                        locationPermissionDenied = permissionLost || guardianModeUiState.locationPermissionDenied,
                        statusMessage = null,
                        errorMessage = if (shouldDisplayError) message else guardianModeUiState.errorMessage,
                    )
                    if ((gpsDisabled || permissionLost) && activeSession != null) {
                        clearGuardianAvailabilityOnServer()
                    }
                }
            },
        )
        smsFallbackRepository = SmsFallbackRepository.create(authRepository, stateStore)
        smsDispatchHistoryStore = SharedPrefsSmsDispatchHistoryStore(applicationContext)
        smsFallbackCoordinator = SmsFallbackCoordinator(
            senderGateway = AndroidSmsSenderGateway(applicationContext),
            syncGateway = smsFallbackRepository,
            historyStore = smsDispatchHistoryStore,
        )
        autoEmergencyCallCoordinator = AutoEmergencyCallCoordinator(
            callGateway = AndroidEmergencyCallGateway(applicationContext),
            attemptedStore = SharedPrefsAutoCallStore(applicationContext),
        )
        isMotionDetectionEnabled = MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext)
        isAutoCallEnabled = MotionFeaturePreferences.isAutoCallEnabled(applicationContext)
        safetyPinRepository = SafetyPinRepository.create(authRepository, stateStore)
        profileContactsRepository = ProfileContactsRepository.create(authRepository, stateStore)

        val timerStateStore = SharedPrefsSafeTimerStateStore(applicationContext)
        val timerRepository = SafeTimerRepository.create(authRepository, safetyPinRepository, timerStateStore)
        val timerCoordinator = SafeTimerRuntime.createCoordinator(applicationContext)
        safeTimerAlarmScheduler = SafeTimerAlarmScheduler(applicationContext)
        safeTimerNotifier = AndroidSafeTimerNotifier(applicationContext)
        safeTimerController = SafeTimerController(
            repository = timerRepository,
            coordinator = timerCoordinator,
            stateStore = timerStateStore,
            exactAlarmChecker = { safeTimerAlarmScheduler.canScheduleExactAlarms() },
            optionalLocationProvider = {
                if (locationProvider.hasAnyLocationPermission()) {
                    locationProvider.captureFreshOrFallbackLocation(timeoutMs = 3_000L)
                } else {
                    null
                }
            },
            backgroundExecutor = guardedBackgroundExecutor,
            mainDispatcher = { block -> mainHandler.post(block) },
            onStateChanged = { next -> safeTimerUiState = next },
            onActiveIncidentObserved = { inc ->
                activeIncidentCoordinator.setFromSessionRestoreOrTimer(inc)
                val (coordInc, coordRes) = activeIncidentCoordinator.snapshot()
                activeIncident = coordInc
                activeDispatchResult = coordRes
                syncLiveLocationTracking(coordInc)
            },
        )

        SosLiveLocationService.addStateListener(liveTrackingStateListener)
        SmsDeliveryStatusReceiver.addStatusListener(smsStatusListener)
        MotionDetectionService.addStateListener(motionStateListener)
        handleNotificationTapIntent(intent)
        refreshPermissionStatus()
        restoreExistingSession()

        setContent {
            SafeMeshTheme {
                SafeMeshRootContainer(
                    activeSession = activeSession,
                    currentRoute = currentRoute,
                    deviceSyncStatus = deviceSyncStatus,
                    hasNotificationPermission = hasNotificationPermission,
                    hasLocationPermission = hasLocationPermission,
                    hasSmsPermission = hasSmsPermission,
                    smsPermissionDenied = smsPermissionDenied,
                    hasCallPhonePermission = hasCallPhonePermission,
                    isAwaitingSosLocationPermission = isAwaitingSosLocationPermission,
                    sosLocationPermissionDenied = sosLocationPermissionDenied,
                    hasFcmToken = stateStore.getPendingFcmToken() != null,
                    isSignUpMode = isSignUpMode,
                    email = emailInput,
                    password = passwordInput,
                    confirmPassword = confirmPasswordInput,
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    infoMessage = infoMessage,
                    lastTappedIncidentId = lastTappedIncidentId,
                    lastTappedTriggerSource = lastTappedTriggerSource,
                    activeIncident = activeIncident,
                    activeDispatchResult = activeDispatchResult,
                    isSosDispatching = isSosDispatching,
                    sosDispatchError = sosDispatchError,
                    sosLocationNotice = sosLocationNotice,
                    guardianResponseUiState = guardianResponseUiState,
                    isSosCancelling = isSosCancelling,
                    sosCancelPinError = sosCancelPinError,
                    sosCancelledMessage = sosCancelledMessage,
                    smsFallbackSummary = smsFallbackSummary,
                    autoCallStatusMessage = autoCallStatusMessage,
                    safetyPinStatus = safetyPinStatus,
                    safetyPinStatusError = safetyPinStatusError,
                    isLoadingPinStatus = isLoadingPinStatus,
                    isUpdatingSafetyPin = isUpdatingSafetyPin,
                    safetyPinSubmitError = safetyPinSubmitError,
                    safetyPinSuccessMessage = safetyPinSuccessMessage,
                    safetyPinReturnRoute = safetyPinReturnRoute,
                    emergencyContactsReturnRoute = emergencyContactsReturnRoute,
                    guardianModeReturnRoute = guardianModeReturnRoute,
                    safetyToolkitReturnRoute = safetyToolkitReturnRoute,
                    safeTimerUiState = safeTimerUiState,
                    guardianModeUiState = guardianModeUiState,
                    safeRouteUiState = safeRouteUiState,
                    safetyToolkitUiState = safetyToolkitUiState,
                    onboardingUiState = onboardingUiState,
                    settingsPermissionItems = settingsPermissionItems,
                    isMotionDetectionEnabled = isMotionDetectionEnabled,
                    isMotionMonitoringActive = isMotionMonitoringActive,
                    motionStatusMessage = motionStatusMessage,
                    isAutoCallEnabled = isAutoCallEnabled,
                    autoCallSettingNote = autoCallSettingNote,
                    pendingAutoCallPermissionPrompt = pendingAutoCallPermissionPrompt,
                    onConsumeAutoCallPermissionPrompt = { pendingAutoCallPermissionPrompt = false },
                    snatchCountdownSeconds = snatchCountdownSeconds,
                    isMotionSosDispatching = isMotionSosDispatching,
                    citizenProfile = citizenProfile,
                    isLoadingProfile = isLoadingProfile,
                    isSavingProfile = isSavingProfile,
                    profileErrorMessage = profileErrorMessage,
                    profileSuccessMessage = profileSuccessMessage,
                    emergencyContacts = emergencyContacts,
                    emergencyContactsLoaded = emergencyContactsLoaded,
                    isLoadingContacts = isLoadingContacts,
                    isMutatingContacts = isMutatingContacts,
                    contactsErrorMessage = contactsErrorMessage,
                    contactsSuccessMessage = contactsSuccessMessage,
                    onEmailChange = { emailInput = it },
                    onPasswordChange = { passwordInput = it },
                    onConfirmPasswordChange = { confirmPasswordInput = it },
                    onToggleAuthMode = {
                        isSignUpMode = !isSignUpMode
                        confirmPasswordInput = ""
                        errorMessage = null
                        infoMessage = null
                    },
                    onSubmitAuth = ::submitAuth,
                    onSignOut = ::performSignOut,
                    onOnboardingFullNameChange = { name ->
                        onboardingUiState = onboardingUiState.copy(
                            fullNameInput = name,
                            personalDetailsError = null,
                        )
                    },
                    onOnboardingPhoneChange = { phone ->
                        onboardingUiState = onboardingUiState.copy(
                            phoneNumberInput = phone,
                            personalDetailsError = null,
                        )
                    },
                    onSaveOnboardingPersonalDetails = ::saveOnboardingPersonalDetails,
                    onAddOnboardingContact = { name, phone, rel, sms ->
                        onboardingUiState = onboardingUiState.copy(
                            contactsError = null,
                            contactsSuccessMessage = null,
                        )
                        createEmergencyContact(
                            name = name,
                            phoneNumber = phone,
                            relationship = rel,
                            notifyViaSms = sms,
                            notifyViaPush = false,
                        )
                    },
                    onDeleteOnboardingContact = { contactId ->
                        onboardingUiState = onboardingUiState.copy(
                            contactsError = null,
                            contactsSuccessMessage = null,
                        )
                        deleteEmergencyContact(contactId)
                    },
                    onFinishOnboarding = ::completeOnboarding,
                    onRetryDeviceSync = ::retryDeviceSync,
                    onNavigate = { route ->
                        if (route == SafeMeshRoute.SafeTimer) {
                            openSafeTimerScreen()
                        } else {
                            currentRoute = route
                        }
                    },
                    onOpenProfileSettings = ::openProfileSettings,
                    onRefreshProfile = ::refreshProfileAndContacts,
                    onSaveProfile = ::saveOwnProfile,
                    onOpenEmergencyContacts = { openEmergencyContactsScreen(returnTo = SafeMeshRoute.ProfileSettings) },
                    onRefreshEmergencyContacts = ::refreshEmergencyContactsOnly,
                    onCreateEmergencyContact = ::createEmergencyContact,
                    onUpdateEmergencyContact = ::updateEmergencyContact,
                    onDeleteEmergencyContact = ::deleteEmergencyContact,
                    onReorderEmergencyContacts = ::reorderEmergencyContacts,
                    onOpenSafetyPinSetup = { openSafetyPinScreen(returnTo = SafeMeshRoute.ProfileSettings) },
                    onOpenSafetyPinFromTimer = { openSafetyPinScreen(returnTo = SafeMeshRoute.SafeTimer) },
                    onOpenPersonalInfo = {
                        profileErrorMessage = null
                        profileSuccessMessage = null
                        currentRoute = SafeMeshRoute.PersonalInfo
                        if (citizenProfile == null && !isLoadingProfile) {
                            refreshProfileAndContacts()
                        }
                    },
                    onOpenGuardianModeFromSettings = {
                        openGuardianModeScreen(returnTo = SafeMeshRoute.ProfileSettings)
                    },
                    onToggleMotionDetection = ::toggleMotionDetection,
                    onToggleAutoCall = ::toggleAutoCallSetting,
                    onCancelSnatchCountdown = {
                        MotionDetectionService.cancelCountdown(applicationContext)
                        if (currentRoute == SafeMeshRoute.SnatchCountdown) {
                            currentRoute = SafeMeshRoute.Home
                        }
                    },
                    onOpenSafetyToolkitFromSettings = {
                        openSafetyToolkitScreen(returnTo = SafeMeshRoute.ProfileSettings)
                    },
                    onPermissionPromptInitiated = ::markPermissionPrompted,
                    onRefreshSafetyPinStatus = ::refreshSafetyPinStatus,
                    onSubmitSafetyPin = ::submitSafetyPin,
                    onRefreshSafeTimer = { safeTimerController.onScreenOpened() },
                    onStartSafeTimer = { seconds -> safeTimerController.startTimer(seconds) },
                    onExtendSafeTimer = { extraSeconds -> safeTimerController.extendTimer(extraSeconds) },
                    onOpenSafeTimerCancelPin = { safeTimerController.openCancelPinEntry() },
                    onDismissSafeTimerCancelPin = { safeTimerController.dismissCancelPinEntry() },
                    onSubmitSafeTimerCancelPin = { pin -> safeTimerController.submitCancelWithPin(pin) },
                    onSafeTimerCountdownZero = { safeTimerController.onLocalCountdownReachedZero() },
                    onOpenExactAlarmSettings = ::openExactAlarmSettings,
                    onPermissionUpdated = { granted ->
                        markPermissionPrompted(SettingsPermissionKind.NOTIFICATIONS)
                        hasNotificationPermission = granted
                        refreshPermissionStatus()
                    },
                    onSmsPermissionUpdated = { granted ->
                        markPermissionPrompted(SettingsPermissionKind.SMS)
                        hasSmsPermission = granted
                        smsPermissionDenied = !granted
                        refreshPermissionStatus()
                    },
                    onCallPhonePermissionUpdated = { granted ->
                        markPermissionPrompted(SettingsPermissionKind.CALL_PHONE)
                        hasCallPhonePermission = granted
                        if (granted) {
                            autoCallSettingNote = null
                        } else if (isAutoCallEnabled) {
                            autoCallSettingNote = "Phone Call permission not granted; SOS will proceed without automatic calling."
                        }
                        refreshPermissionStatus()
                    },
                    onLocationPermissionRequested = {
                        markPermissionPrompted(SettingsPermissionKind.LOCATION)
                        isAwaitingSosLocationPermission = true
                        sosLocationPermissionDenied = false
                    },
                    onLocationPermissionUpdated = { granted ->
                        markPermissionPrompted(SettingsPermissionKind.LOCATION)
                        val wasSosPrompt = isAwaitingSosLocationPermission
                        hasLocationPermission = granted
                        isAwaitingSosLocationPermission = false
                        if (wasSosPrompt) {
                            sosLocationPermissionDenied = !granted
                        }
                        val gpsEnabled = locationProvider.isLocationEnabled()
                        guardianModeUiState = guardianModeUiState.copy(
                            hasLocationPermission = granted,
                            locationPermissionDenied = !granted,
                            isGpsEnabled = gpsEnabled,
                            errorMessage = if (granted) null else guardianModeUiState.errorMessage,
                        )
                        if (granted) {
                            syncLiveLocationTracking(activeIncident)
                            if (guardianModeUiState.isAvailable && gpsEnabled && !guardianLocationController.isSharingRunning()) {
                                startGuardianLocationSharing()
                            }
                            if (currentRoute == SafeMeshRoute.SafeRoute) {
                                refreshSafeRouteOriginAndPlaces()
                            }
                        } else if (guardianLocationController.isSharingRunning()) {
                            stopGuardianLocationSharing(clearServerMode = false)
                        }
                        safeRouteUiState = safeRouteUiState.copy(
                            hasLocationPermission = granted,
                            locationPermissionDenied = !granted,
                            isGpsEnabled = gpsEnabled,
                        )
                        safetyToolkitUiState = safetyToolkitUiState.copy(
                            hasLocationPermission = granted,
                            locationPermissionDenied = !granted,
                            locationErrorMessage = if (granted) null else safetyToolkitUiState.locationErrorMessage,
                        )
                        refreshPermissionStatus()
                    },
                    onOpenSafetyToolkit = { openSafetyToolkitScreen(returnTo = SafeMeshRoute.Home) },
                    onShareSafetyToolkitLocation = ::shareCurrentSafetyToolkitLocation,
                    onSafetyToolkitShareSheetLaunched = {
                        safetyToolkitUiState = safetyToolkitUiState.copy(
                            pendingShareMessage = null,
                            locationStatusMessage = "Location sharesheet opened.",
                            locationErrorMessage = null,
                            actionErrorMessage = null,
                        )
                    },
                    onSafetyToolkitActionError = { msg ->
                        safetyToolkitUiState = safetyToolkitUiState.copy(
                            pendingShareMessage = null,
                            actionErrorMessage = msg,
                        )
                    },
                    onToggleSafetyChecklistItem = { itemId ->
                        safetyToolkitUiState = safetyToolkitUiState.copy(
                            checklist = SafetyToolkitContent.toggleChecklistItem(
                                safetyToolkitUiState.checklist,
                                itemId,
                            ),
                        )
                    },
                    onOpenEmergencyContactsFromToolkit = {
                        openEmergencyContactsScreen(returnTo = SafeMeshRoute.SafetyToolkit)
                    },
                    onSafeRouteQueryChange = { query ->
                        safeRouteUiState = safeRouteUiState.copy(
                            searchQuery = query,
                            searchError = null,
                            searchNotice = null,
                        )
                    },
                    onSearchSafeRouteDestination = ::searchSafeRouteDestinations,
                    onSelectSafeRouteDestination = ::selectSafeRouteDestination,
                    onClearSafeRouteSelection = {
                        safeRouteUiState = safeRouteUiState.copy(
                            searchQuery = "",
                            searchResults = emptyList(),
                            searchNotice = null,
                            searchError = null,
                            selectedDestination = null,
                            activeRoute = null,
                            routeErrorMessage = null,
                            navigationErrorMessage = null,
                        )
                    },
                    onRefreshSafeRouteLocation = ::refreshSafeRouteOriginAndPlaces,
                    onOpenSafeRoute = ::openSafeRouteScreen,
                    onRetrySafeRoute = ::retrySafeRouteCalculation,
                    onRefreshSafeRouteNearbyPlaces = ::refreshSafeRouteNearbyPlaces,
                    onSafeRouteNavigationError = { msg ->
                        safeRouteUiState = safeRouteUiState.copy(navigationErrorMessage = msg)
                    },
                    onToggleGuardianMode = ::toggleGuardianMode,
                    onStartGuardianSharing = ::startGuardianLocationSharing,
                    onStopGuardianSharing = { stopGuardianLocationSharing(clearServerMode = false) },
                    onRefreshGuardianLocationNow = ::sendImmediateGuardianUpdate,
                    onOpenGuardianMode = { openGuardianModeScreen(returnTo = SafeMeshRoute.Home) },
                    onRefreshGuardianAssignments = ::refreshGuardianAssignments,
                    onAcceptGuardianAssignment = { incidentId ->
                        respondToGuardianAssignment(
                            incidentId = incidentId,
                            decision = "accepted",
                            reason = null,
                            acknowledgeConcurrent = false,
                        )
                    },
                    onConfirmConcurrentGuardianAccept = {
                        val pendingId = guardianModeUiState.pendingConcurrentAcceptIncidentId
                        if (pendingId != null) {
                            respondToGuardianAssignment(
                                incidentId = pendingId,
                                decision = "accepted",
                                reason = null,
                                acknowledgeConcurrent = true,
                            )
                        }
                    },
                    onDismissConcurrentGuardianWarning = {
                        guardianModeUiState = guardianModeUiState.copy(
                            pendingConcurrentAcceptIncidentId = null,
                            pendingConcurrentCount = 0,
                        )
                    },
                    onRejectGuardianAssignment = { incidentId, reason ->
                        respondToGuardianAssignment(
                            incidentId = incidentId,
                            decision = "rejected",
                            reason = reason,
                            acknowledgeConcurrent = false,
                        )
                    },
                    onWithdrawGuardianAssignment = ::withdrawFromGuardianAssignment,
                    onRefreshAcceptedIncidentLocation = ::refreshAcceptedIncidentLocation,
                    onStartSosConfirmation = ::openSosConfirmation,
                    onDispatchSos = ::triggerManualSos,
                    onCancelSosConfirmation = { currentRoute = SafeMeshRoute.Home },
                    onOpenActiveSos = ::openActiveSosScreen,
                    onSubmitCancelSosPin = ::submitCancelSosPin,
                    onReturnHomeFromSos = {
                        sosCancelledMessage = null
                        sosCancelPinError = null
                        sosDispatchError = null
                        currentRoute = SafeMeshRoute.Home
                    },
                    onSyncGuardianResponsePolling = ::syncGuardianResponsePolling,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationTapIntent(intent)
    }

    override fun onStart() {
        super.onStart()
        isActivityForegroundPermitted = true
        MotionDetectionService.setAppForegroundState(true)
        syncLiveLocationTracking(activeIncident)
        syncGuardianResponsePolling()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionStatus()
        if (activeSession != null) {
            safeTimerController.refreshOnResumeOrSignIn()
            refreshActiveIncidentOnResume()
            syncLiveLocationTracking(activeIncident)
            syncGuardianSharingOnResume()
            syncGuardianResponsePolling()
            guardianResponseTracker.onForegroundResumed()
            val motionState = MotionDetectionService.currentState()
            if (motionState is MotionDetectionServiceState.Countdown) {
                snatchCountdownSeconds = motionState.secondsRemaining
                currentRoute = SafeMeshRoute.SnatchCountdown
            }
        }
    }

    override fun onStop() {
        isActivityForegroundPermitted = false
        MotionDetectionService.setAppForegroundState(false)
        syncGuardianResponsePolling()
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        guardianResponseTracker.stopAndClear()
        SosLiveLocationService.removeStateListener(liveTrackingStateListener)
        SmsDeliveryStatusReceiver.removeStatusListener(smsStatusListener)
        MotionDetectionService.removeStateListener(motionStateListener)
        guardianLocationController.shutdown()
        backgroundExecutor.shutdown()
        sosExecutor.shutdown()
        smsExecutor.shutdown()
        locationProvider.shutdown()
    }

    private fun syncLiveLocationTracking(incident: SosIncident?) {
        MotionDetectionService.setActiveSosInApp(incident)
        val hasSession = activeSession != null
        val decision = SosLiveTrackingStartPolicy.evaluateStart(
            activeIncident = incident,
            hasValidSession = hasSession,
            hasLocationPermission = locationProvider.hasAnyLocationPermission(),
            isForegroundPermitted = isActivityForegroundPermitted && !isDestroyed && !isFinishing,
            currentlyTrackingIncidentId = SosLiveLocationService.currentTrackingIncidentId(),
        )
        when (decision) {
            SosLiveTrackingStartPolicy.Decision.START_SERVICE -> {
                if (incident != null) {
                    SosLiveLocationService.start(applicationContext, incident.id)
                }
            }
            SosLiveTrackingStartPolicy.Decision.NO_ACTIVE_INCIDENT -> {
                if (SosLiveLocationService.currentTrackingIncidentId() != null) {
                    SosLiveLocationService.stop(applicationContext)
                }
            }
            SosLiveTrackingStartPolicy.Decision.ALREADY_ACTIVE,
            SosLiveTrackingStartPolicy.Decision.DEFER_UNTIL_FOREGROUND,
            SosLiveTrackingStartPolicy.Decision.MISSING_PERMISSION, -> Unit
        }
    }

    private fun executeOnBackgroundExecutor(task: () -> Unit): Boolean {
        if (isDestroyed || isFinishing || backgroundExecutor.isShutdown) return false
        return try {
            backgroundExecutor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "Background executor queue full or shut down")
            false
        }
    }

    private fun executeOnSosExecutor(
        onRejected: ((String) -> Unit)? = null,
        task: () -> Unit,
    ): Boolean {
        if (isDestroyed || isFinishing || sosExecutor.isShutdown) {
            onRejected?.invoke("Unable to process SOS action while screen is closing.")
            return false
        }
        return try {
            sosExecutor.execute(task)
            true
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "SOS executor queue saturated")
            onRejected?.invoke("SOS service queue is busy; please retry.")
            false
        }
    }

    private fun refreshPermissionStatus() {
        hasNotificationPermission = SafeMeshNotificationManager.hasNotificationPermission(this)
        hasLocationPermission = locationProvider.hasAnyLocationPermission()
        if (hasLocationPermission) {
            sosLocationPermissionDenied = false
        }
        hasSmsPermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.SEND_SMS,
        ) == PackageManager.PERMISSION_GRANTED
        if (hasSmsPermission) {
            smsPermissionDenied = false
        }
        hasCallPhonePermission = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED
        val gpsEnabled = locationProvider.isLocationEnabled()
        guardianModeUiState = guardianModeUiState.copy(
            hasLocationPermission = hasLocationPermission,
            locationPermissionDenied = if (hasLocationPermission) false else guardianModeUiState.locationPermissionDenied,
            isGpsEnabled = gpsEnabled,
        )
        safeRouteUiState = safeRouteUiState.copy(
            hasLocationPermission = hasLocationPermission,
            locationPermissionDenied = if (hasLocationPermission) false else safeRouteUiState.locationPermissionDenied,
            isGpsEnabled = gpsEnabled,
        )
        safetyToolkitUiState = safetyToolkitUiState.copy(
            hasLocationPermission = hasLocationPermission,
            locationPermissionDenied = if (hasLocationPermission) false else safetyToolkitUiState.locationPermissionDenied,
        )
        val uiPrefs = getSharedPreferences(PERMISSION_PREFS_NAME, MODE_PRIVATE)
        val hasTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        val locationPermDeniedForever = SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
            granted = hasLocationPermission,
            promptedBefore = uiPrefs.getBoolean(KEY_PROMPTED_LOCATION, false),
            shouldShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) || ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
        )
        val smsPermDeniedForever = SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
            granted = hasSmsPermission,
            promptedBefore = uiPrefs.getBoolean(KEY_PROMPTED_SMS, false),
            shouldShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.SEND_SMS,
            ),
        )
        val callPermDeniedForever = SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
            granted = hasCallPhonePermission,
            promptedBefore = uiPrefs.getBoolean(KEY_PROMPTED_CALL_PHONE, false),
            shouldShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                this,
                Manifest.permission.CALL_PHONE,
            ),
        )
        val notifPermDeniedForever = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            SettingsPermissionEvaluator.isPermanentlyDeniedAfterPrompt(
                granted = hasNotificationPermission,
                promptedBefore = uiPrefs.getBoolean(KEY_PROMPTED_NOTIFICATIONS, false),
                shouldShowRationale = ActivityCompat.shouldShowRequestPermissionRationale(
                    this,
                    Manifest.permission.POST_NOTIFICATIONS,
                ),
            )
        } else {
            false
        }
        settingsPermissionItems = SettingsPermissionEvaluator.buildPermissionItems(
            SettingsPermissionSnapshot(
                apiLevel = Build.VERSION.SDK_INT,
                hasLocationPermission = hasLocationPermission,
                locationPermanentlyDenied = locationPermDeniedForever,
                hasSmsPermission = hasSmsPermission,
                hasTelephonyHardware = hasTelephony,
                smsPermanentlyDenied = smsPermDeniedForever,
                hasCallPhonePermission = hasCallPhonePermission,
                callPhonePermanentlyDenied = callPermDeniedForever,
                hasNotificationPermission = hasNotificationPermission,
                notificationPermanentlyDenied = notifPermDeniedForever,
                isBackgroundLocationDeclared = false,
            ),
        )
    }

    private fun markPermissionPrompted(kind: SettingsPermissionKind) {
        val key = when (kind) {
            SettingsPermissionKind.LOCATION -> KEY_PROMPTED_LOCATION
            SettingsPermissionKind.SMS -> KEY_PROMPTED_SMS
            SettingsPermissionKind.CALL_PHONE -> KEY_PROMPTED_CALL_PHONE
            SettingsPermissionKind.NOTIFICATIONS -> KEY_PROMPTED_NOTIFICATIONS
            SettingsPermissionKind.BACKGROUND_LOCATION -> return
        }
        getSharedPreferences(PERMISSION_PREFS_NAME, MODE_PRIVATE)
            .edit()
            .putBoolean(key, true)
            .apply()
    }

    private fun handleNotificationTapIntent(intent: Intent?) {
        if (SafeMeshNotificationManager.shouldOpenSnatchCountdown(intent)) {
            if (activeSession != null && MotionDetectionService.currentState() is MotionDetectionServiceState.Countdown) {
                currentRoute = SafeMeshRoute.SnatchCountdown
                return
            }
        }
        val target = SafeTimerDeepLinkParser.parse(intent)
        val sosTarget = SafeMeshNotificationManager.parseSosNotificationTap(intent)
        val tappedIncidentId = target.incidentId ?: sosTarget.incidentId
        val tappedTriggerSource = target.triggerSource ?: sosTarget.triggerSource
        if (!tappedIncidentId.isNullOrBlank()) {
            lastTappedIncidentId = tappedIncidentId
            lastTappedTriggerSource = tappedTriggerSource
        }
        if (target.openSafeTimer) {
            if (activeSession != null) {
                openSafeTimerScreen()
            } else {
                pendingSafeTimerDeepLink = true
            }
            return
        }
        if (sosTarget.openGuardianAssignments) {
            val targetIncidentId = sosTarget.incidentId
            if (activeSession != null) {
                openGuardianModeScreen(focusedIncidentId = targetIncidentId)
            } else {
                pendingGuardianDeepLink = true
                pendingGuardianIncidentId = targetIncidentId
            }
        }
    }

    private fun restoreExistingSession() {
        val (reqEpoch, _) = uiSessionFence.capture()
        isBusy = true
        val enqueued = executeOnBackgroundExecutor {
            val result = authRepository.restoreSession()
            val existingIncident = if (result is AuthResult.SignedIn) {
                sosRepository.fetchActiveIncident()
            } else {
                null
            }
            val pinStatusRes = if (result is AuthResult.SignedIn) {
                safetyPinRepository.fetchOwnPinStatus()
            } else {
                null
            }
            val profileRes = if (result is AuthResult.SignedIn) {
                profileContactsRepository.fetchOwnProfile()
            } else {
                null
            }
            val contactsRes = if (result is AuthResult.SignedIn) {
                profileContactsRepository.listEmergencyContacts()
            } else {
                null
            }
            mainHandler.post {
                if (!uiSessionFence.isValidPreAuthRequest(reqEpoch, isDestroyed)) {
                    return@post
                }
                isBusy = false
                if (pinStatusRes is PinStatusFetchResult.Loaded) {
                    safetyPinStatus = pinStatusRes.status
                }
                if (profileRes is ProfileLoadResult.Loaded) {
                    citizenProfile = profileRes.profile
                }
                if (contactsRes is ContactsLoadResult.Loaded) {
                    emergencyContacts = contactsRes.contacts
                    emergencyContactsLoaded = true
                }
                applyAuthResult(
                    result = result,
                    clearPasswordOnSuccess = false,
                    restoredIncident = existingIncident,
                    isNewSignUp = false,
                    profileLoadFailed = profileRes is ProfileLoadResult.Failed,
                )
            }
        }
        if (!enqueued) {
            isBusy = false
        }
    }

    private fun submitAuth() {
        val (reqEpoch, _) = uiSessionFence.capture()
        val currentEmail = emailInput
        val currentPassword = passwordInput
        val currentConfirm = confirmPasswordInput
        val signUp = isSignUpMode
        errorMessage = null
        infoMessage = null

        if (signUp) {
            val confirmErr = OnboardingValidator.validateSignUpConfirmation(currentPassword, currentConfirm)
            if (confirmErr != null) {
                errorMessage = confirmErr
                return
            }
        }

        isBusy = true

        val enqueued = executeOnBackgroundExecutor {
            val result = if (signUp) {
                authRepository.signUp(currentEmail, currentPassword)
            } else {
                authRepository.signIn(currentEmail, currentPassword)
            }
            val existingIncident = if (result is AuthResult.SignedIn) {
                sosRepository.fetchActiveIncident()
            } else {
                null
            }
            val pinStatusRes = if (result is AuthResult.SignedIn) {
                safetyPinRepository.fetchOwnPinStatus()
            } else {
                null
            }
            val profileRes = if (result is AuthResult.SignedIn) {
                profileContactsRepository.fetchOwnProfile()
            } else {
                null
            }
            val contactsRes = if (result is AuthResult.SignedIn) {
                profileContactsRepository.listEmergencyContacts()
            } else {
                null
            }
            mainHandler.post {
                if (!uiSessionFence.isValidPreAuthRequest(reqEpoch, isDestroyed)) {
                    return@post
                }
                isBusy = false
                if (pinStatusRes is PinStatusFetchResult.Loaded) {
                    safetyPinStatus = pinStatusRes.status
                }
                if (profileRes is ProfileLoadResult.Loaded) {
                    citizenProfile = profileRes.profile
                }
                if (contactsRes is ContactsLoadResult.Loaded) {
                    emergencyContacts = contactsRes.contacts
                    emergencyContactsLoaded = true
                }
                applyAuthResult(
                    result = result,
                    clearPasswordOnSuccess = true,
                    restoredIncident = existingIncident,
                    isNewSignUp = signUp,
                    profileLoadFailed = profileRes is ProfileLoadResult.Failed,
                )
            }
        }
        if (!enqueued) {
            isBusy = false
        }
    }

    private fun retryDeviceSync() {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        errorMessage = null
        isBusy = true
        val enqueued = executeOnBackgroundExecutor {
            val sync = authRepository.retryDeviceRegistration()
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isBusy = false
                deviceSyncStatus = sync
            }
        }
        if (!enqueued) {
            isBusy = false
        }
    }

    private fun performSignOut() {
        errorMessage = null
        infoMessage = null
        isBusy = true
        pendingGuardianDeepLink = false
        pendingGuardianIncidentId = null
        SosLiveLocationService.stop(applicationContext)
        MotionDetectionService.stop(applicationContext)
        guardianLocationController.stopSharing(GuardianSharingStopReason.SIGNED_OUT)
        guardianResponseTracker.stopAndClear()
        val shouldClearGuardianServer = activeSession != null &&
            (guardianModeUiState.isGuardianModeEnabled ||
                guardianModeUiState.guardianAvailability == GuardianModeUiState.AVAILABILITY_AVAILABLE)
        activeIncidentCoordinator.clearOnSignOut()
        val signOutEpoch = uiSessionFence.onSessionCleared()
        val enqueued = executeOnBackgroundExecutor {
            // Wait for any already in-flight Guardian location upload before clearing profile availability.
            guardianLocationController.awaitInFlightUploads(timeoutMs = 5_000L)
            if (shouldClearGuardianServer) {
                runCatching {
                    guardianRepository.updateGuardianProfileStatus(
                        enabled = false,
                        availability = GuardianModeUiState.AVAILABILITY_UNAVAILABLE,
                    )
                }
            }
            val result = authRepository.signOut()
            mainHandler.post {
                if (!uiSessionFence.isValidPreAuthRequest(signOutEpoch, isDestroyed)) {
                    return@post
                }
                isBusy = false
                safeTimerController.clearOnSignOut(safeTimerAlarmScheduler, safeTimerNotifier)
                safeRouteUiState = SafeRouteUiState(
                    hasLocationPermission = hasLocationPermission,
                    isGpsEnabled = locationProvider.isLocationEnabled(),
                )
                safetyToolkitUiState = SafetyToolkitUiState(
                    hasLocationPermission = hasLocationPermission,
                )
                applyAuthResult(
                    result = result,
                    clearPasswordOnSuccess = true,
                    restoredIncident = null,
                    isNewSignUp = false,
                    profileLoadFailed = false,
                )
            }
        }
        if (!enqueued) {
            isBusy = false
        }
    }

    private fun openGuardianModeScreen(
        focusedIncidentId: String? = null,
        returnTo: SafeMeshRoute = SafeMeshRoute.Home,
    ) {
        guardianModeReturnRoute = returnTo
        refreshPermissionStatus()
        guardianModeUiState = guardianModeUiState.copy(
            errorMessage = null,
            focusedIncidentId = focusedIncidentId,
            assignmentStatusMessage = null,
            assignmentErrorMessage = null,
            isGpsEnabled = locationProvider.isLocationEnabled(),
        )
        currentRoute = SafeMeshRoute.GuardianMode
        if (citizenProfile == null) {
            refreshProfileAndContacts()
        }
        refreshGuardianAssignments()
    }

    private fun refreshGuardianAssignments() {
        if (guardianModeUiState.isLoadingAssignments) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        guardianModeUiState = guardianModeUiState.copy(
            isLoadingAssignments = true,
            assignmentErrorMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            val res = guardianRepository.fetchOwnAssignments()
            val locationMap = mutableMapOf<String, com.safemesh.app.guardian.AcceptedIncidentLocation>()
            if (res is GuardianAssignmentsLoadResult.Loaded) {
                for (item in res.assignments) {
                    if (item.status == GuardianAssignmentStatus.ACCEPTED) {
                        val locRes = guardianRepository.fetchAcceptedIncidentLocation(item.incidentId)
                        if (locRes is AcceptedIncidentLocationResult.Found) {
                            locationMap[item.incidentId] = locRes.location
                        }
                    }
                }
            }

            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                when (res) {
                    is GuardianAssignmentsLoadResult.Loaded -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            isLoadingAssignments = false,
                            assignments = res.assignments,
                            acceptedIncidentLocations = locationMap,
                            assignmentErrorMessage = null,
                        )
                    }
                    is GuardianAssignmentsLoadResult.Failed -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            isLoadingAssignments = false,
                            assignmentErrorMessage = res.message,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(isLoadingAssignments = false)
        }
    }

    private fun respondToGuardianAssignment(
        incidentId: String,
        decision: String,
        reason: String?,
        acknowledgeConcurrent: Boolean,
    ) {
        if (guardianModeUiState.respondingIncidentId != null) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        guardianModeUiState = guardianModeUiState.copy(
            respondingIncidentId = incidentId,
            pendingConcurrentAcceptIncidentId = null,
            pendingConcurrentCount = 0,
            assignmentStatusMessage = null,
            assignmentErrorMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            val res = guardianRepository.respondToAssignment(
                incidentId = incidentId,
                decision = decision,
                rejectionReason = reason,
                acknowledgeConcurrent = acknowledgeConcurrent,
            )
            val refreshed = if (res is GuardianAssignmentActionResult.Accepted || res is GuardianAssignmentActionResult.Rejected) {
                guardianRepository.fetchOwnAssignments()
            } else {
                null
            }
            val acceptedLoc = if (res is GuardianAssignmentActionResult.Accepted) {
                guardianRepository.fetchAcceptedIncidentLocation(incidentId)
            } else {
                null
            }

            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                val updatedAssignments = (refreshed as? GuardianAssignmentsLoadResult.Loaded)?.assignments
                    ?: guardianModeUiState.assignments
                val updatedLocations = guardianModeUiState.acceptedIncidentLocations.toMutableMap()
                if (acceptedLoc is AcceptedIncidentLocationResult.Found) {
                    updatedLocations[incidentId] = acceptedLoc.location
                }

                guardianModeUiState = when (res) {
                    is GuardianAssignmentActionResult.ConcurrentWarningRequired -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        pendingConcurrentAcceptIncidentId = incidentId,
                        pendingConcurrentCount = res.concurrentActiveCount,
                    )
                    is GuardianAssignmentActionResult.Accepted -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignments = updatedAssignments,
                        acceptedIncidentLocations = updatedLocations,
                        assignmentStatusMessage = "Assignment accepted. Active SOS location unlocked below.",
                    )
                    GuardianAssignmentActionResult.Rejected -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignments = updatedAssignments,
                        assignmentStatusMessage = "SOS assignment declined.",
                    )
                    GuardianAssignmentActionResult.Withdrawn -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignments = updatedAssignments,
                    )
                    is GuardianAssignmentActionResult.Failed -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignmentErrorMessage = res.message,
                    )
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(respondingIncidentId = null)
        }
    }

    private fun withdrawFromGuardianAssignment(incidentId: String, reason: String?) {
        if (guardianModeUiState.respondingIncidentId != null) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        guardianModeUiState = guardianModeUiState.copy(
            respondingIncidentId = incidentId,
            assignmentStatusMessage = null,
            assignmentErrorMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            val res = guardianRepository.withdrawFromAssignment(incidentId, reason)
            val refreshed = if (res is GuardianAssignmentActionResult.Withdrawn) {
                guardianRepository.fetchOwnAssignments()
            } else {
                null
            }

            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                val updatedLocations = guardianModeUiState.acceptedIncidentLocations.toMutableMap()
                if (res is GuardianAssignmentActionResult.Withdrawn) {
                    updatedLocations.remove(incidentId)
                }
                guardianModeUiState = when (res) {
                    GuardianAssignmentActionResult.Withdrawn -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignments = (refreshed as? GuardianAssignmentsLoadResult.Loaded)?.assignments
                            ?: guardianModeUiState.assignments,
                        acceptedIncidentLocations = updatedLocations,
                        assignmentStatusMessage = "Withdrawn from SOS assignment.",
                    )
                    is GuardianAssignmentActionResult.Failed -> guardianModeUiState.copy(
                        respondingIncidentId = null,
                        assignmentErrorMessage = res.message,
                    )
                    else -> guardianModeUiState.copy(respondingIncidentId = null)
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(respondingIncidentId = null)
        }
    }

    private fun refreshAcceptedIncidentLocation(incidentId: String) {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        val enqueued = executeOnBackgroundExecutor {
            val locRes = guardianRepository.fetchAcceptedIncidentLocation(incidentId)
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                val updated = guardianModeUiState.acceptedIncidentLocations.toMutableMap()
                when (locRes) {
                    is AcceptedIncidentLocationResult.Found -> {
                        updated[incidentId] = locRes.location
                        guardianModeUiState = guardianModeUiState.copy(
                            acceptedIncidentLocations = updated,
                            assignmentErrorMessage = null,
                        )
                    }
                    AcceptedIncidentLocationResult.UnavailableOrClosed -> {
                        updated.remove(incidentId)
                        guardianModeUiState = guardianModeUiState.copy(
                            acceptedIncidentLocations = updated,
                            assignmentStatusMessage = "SOS incident is no longer active.",
                        )
                        refreshGuardianAssignments()
                    }
                    is AcceptedIncidentLocationResult.Failed -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            assignmentErrorMessage = locRes.message,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(
                assignmentErrorMessage = "Unable to refresh SOS location right now.",
            )
        }
    }

    private fun syncGuardianStateFromProfile(profile: CitizenProfile?) {
        if (profile == null) return
        val enabled = profile.isGuardianModeEnabled
        val availability = profile.guardianAvailability
        guardianModeUiState = guardianModeUiState.copy(
            isGuardianModeEnabled = enabled,
            guardianAvailability = availability,
            isSharingActive = enabled &&
                availability == GuardianModeUiState.AVAILABILITY_AVAILABLE &&
                guardianLocationController.isSharingRunning(),
        )
    }

    private fun syncGuardianSharingOnResume() {
        val gpsEnabled = locationProvider.isLocationEnabled()
        if (guardianModeUiState.isAvailable) {
            if (!hasLocationPermission) {
                guardianLocationController.stopSharing(
                    GuardianSharingStopReason.PERMISSION_REVOKED,
                    "Location permission is required for Guardian Mode.",
                )
                clearGuardianAvailabilityOnServer()
                return
            }
            if (!gpsEnabled) {
                guardianLocationController.stopSharing(
                    GuardianSharingStopReason.GPS_DISABLED,
                    "Device location / GPS is turned off.",
                )
                clearGuardianAvailabilityOnServer()
                return
            }
            if (!guardianLocationController.isSharingRunning()) {
                guardianLocationController.startSharing()
                guardianModeUiState = guardianModeUiState.copy(
                    isSharingActive = guardianLocationController.isSharingRunning(),
                    isGpsEnabled = true,
                )
            }
        }
    }

    private fun toggleGuardianMode(enabled: Boolean) {
        if (guardianModeUiState.isUpdatingProfile) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        if (!enabled) {
            guardianLocationController.stopSharing(GuardianSharingStopReason.GUARDIAN_MODE_DISABLED)
        }
        val targetAvailability = if (enabled) {
            guardianModeUiState.guardianAvailability
        } else {
            GuardianModeUiState.AVAILABILITY_UNAVAILABLE
        }
        guardianModeUiState = guardianModeUiState.copy(
            isUpdatingProfile = true,
            errorMessage = null,
            statusMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            if (!enabled) {
                guardianLocationController.awaitInFlightUploads(timeoutMs = 8_000L)
            }
            val res = guardianRepository.updateGuardianProfileStatus(
                enabled = enabled,
                availability = targetAvailability,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                when (res) {
                    is GuardianProfileUpdateResult.Updated -> {
                        citizenProfile = res.profile
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            isGuardianModeEnabled = res.profile.isGuardianModeEnabled,
                            guardianAvailability = res.profile.guardianAvailability,
                            isSharingActive = res.profile.isGuardianModeEnabled &&
                                res.profile.guardianAvailability == GuardianModeUiState.AVAILABILITY_AVAILABLE &&
                                guardianLocationController.isSharingRunning(),
                            statusMessage = if (res.profile.isGuardianModeEnabled) {
                                "Guardian Mode enabled. Start sharing when ready."
                            } else {
                                "Guardian Mode turned off."
                            },
                            errorMessage = null,
                        )
                    }
                    is GuardianProfileUpdateResult.Failed -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            errorMessage = res.message,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(isUpdatingProfile = false)
        }
    }

    private fun startGuardianLocationSharing() {
        if (guardianModeUiState.isUpdatingProfile) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        refreshPermissionStatus()
        if (!hasLocationPermission) {
            guardianModeUiState = guardianModeUiState.copy(
                hasLocationPermission = false,
                errorMessage = "Location permission is required to share Guardian availability.",
            )
            return
        }
        val gpsEnabled = locationProvider.isLocationEnabled()
        if (!gpsEnabled) {
            guardianModeUiState = guardianModeUiState.copy(
                isGpsEnabled = false,
                errorMessage = "Device location / GPS is turned off. Please enable location services.",
            )
            return
        }

        guardianModeUiState = guardianModeUiState.copy(
            isUpdatingProfile = true,
            errorMessage = null,
            statusMessage = "Starting Guardian location sharing...",
        )

        val enqueued = executeOnBackgroundExecutor {
            val res = guardianRepository.updateGuardianProfileStatus(
                enabled = true,
                availability = GuardianModeUiState.AVAILABILITY_AVAILABLE,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                when (res) {
                    is GuardianProfileUpdateResult.Updated -> {
                        citizenProfile = res.profile
                        guardianLocationController.startSharing()
                        val sharingActive = guardianLocationController.isSharingRunning()
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            isGuardianModeEnabled = res.profile.isGuardianModeEnabled,
                            guardianAvailability = res.profile.guardianAvailability,
                            isSharingActive = sharingActive,
                            isGpsEnabled = locationProvider.isLocationEnabled(),
                            statusMessage = if (sharingActive) {
                                "Guardian location sharing active."
                            } else {
                                null
                            },
                        )
                        if (sharingActive && guardianModeUiState.lastUploadedAtIso == null) {
                            sendImmediateGuardianUpdate()
                        }
                    }
                    is GuardianProfileUpdateResult.Failed -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            errorMessage = res.message,
                            statusMessage = null,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(isUpdatingProfile = false)
        }
    }

    private fun stopGuardianLocationSharing(clearServerMode: Boolean) {
        if (guardianModeUiState.isUpdatingProfile) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        guardianLocationController.stopSharing(GuardianSharingStopReason.EXPLICIT_STOP)
        val targetEnabled = if (clearServerMode) false else true
        guardianModeUiState = guardianModeUiState.copy(
            isUpdatingProfile = true,
            isSharingActive = false,
            errorMessage = null,
            statusMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            guardianLocationController.awaitInFlightUploads(timeoutMs = 8_000L)
            val res = guardianRepository.updateGuardianProfileStatus(
                enabled = targetEnabled,
                availability = GuardianModeUiState.AVAILABILITY_UNAVAILABLE,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                when (res) {
                    is GuardianProfileUpdateResult.Updated -> {
                        citizenProfile = res.profile
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            isGuardianModeEnabled = res.profile.isGuardianModeEnabled,
                            guardianAvailability = res.profile.guardianAvailability,
                            isSharingActive = false,
                            statusMessage = "Guardian location sharing stopped.",
                            errorMessage = null,
                        )
                    }
                    is GuardianProfileUpdateResult.Failed -> {
                        guardianModeUiState = guardianModeUiState.copy(
                            isUpdatingProfile = false,
                            errorMessage = res.message,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(isUpdatingProfile = false)
        }
    }

    private fun clearGuardianAvailabilityOnServer() {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        val keepEnabled = guardianModeUiState.isGuardianModeEnabled
        executeOnBackgroundExecutor {
            guardianLocationController.awaitInFlightUploads(timeoutMs = 5_000L)
            val res = guardianRepository.updateGuardianProfileStatus(
                enabled = keepEnabled,
                availability = GuardianModeUiState.AVAILABILITY_UNAVAILABLE,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                if (res is GuardianProfileUpdateResult.Updated) {
                    citizenProfile = res.profile
                    guardianModeUiState = guardianModeUiState.copy(
                        isGuardianModeEnabled = res.profile.isGuardianModeEnabled,
                        guardianAvailability = res.profile.guardianAvailability,
                        isSharingActive = false,
                    )
                }
            }
        }
    }

    private fun sendImmediateGuardianUpdate() {
        if (guardianModeUiState.isUploadingLocation || !guardianModeUiState.isAvailable) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        val startGen = guardianLocationController.currentGeneration()
        if (startGen == 0L || !guardianLocationController.isSharingRunning()) return

        guardianModeUiState = guardianModeUiState.copy(
            isUploadingLocation = true,
            errorMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            val captured = locationProvider.captureFreshOrFallbackLocation(timeoutMs = 5_000L)
            val lat = captured.latitude
            val lng = captured.longitude
            val submitted = if (captured.locationStatus != "unavailable" && lat != null && lng != null) {
                val epochMs = runCatching {
                    java.time.Instant.parse(captured.recordedAtIso).toEpochMilli()
                }.getOrElse { System.currentTimeMillis() }
                guardianLocationController.submitManualFix(
                    expectedGeneration = startGen,
                    sample = GuardianLocationSample(
                        latitude = lat,
                        longitude = lng,
                        accuracyMeters = captured.accuracyMeters,
                        recordedAtEpochMs = epochMs,
                        isMock = false,
                    ),
                )
            } else {
                false
            }

            if (!submitted) {
                mainHandler.post {
                    if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                        return@post
                    }
                    guardianModeUiState = guardianModeUiState.copy(
                        isUploadingLocation = false,
                        isGpsEnabled = captured.issue != com.safemesh.app.location.LocationCaptureIssue.GPS_DISABLED,
                        errorMessage = if (captured.locationStatus == "unavailable") {
                            captured.statusMessage
                        } else {
                            guardianModeUiState.errorMessage
                        },
                    )
                }
            }
        }
        if (!enqueued) {
            guardianModeUiState = guardianModeUiState.copy(isUploadingLocation = false)
        }
    }

    private fun saveOnboardingPersonalDetails() {
        if (onboardingUiState.isSavingPersonalDetails) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        val validation = OnboardingValidator.validatePersonalDetails(
            fullName = onboardingUiState.fullNameInput,
            phoneNumber = onboardingUiState.phoneNumberInput,
        )
        if (validation is PersonalDetailsValidationResult.Invalid) {
            onboardingUiState = onboardingUiState.copy(personalDetailsError = validation.message)
            return
        }
        val valid = validation as PersonalDetailsValidationResult.Valid

        onboardingUiState = onboardingUiState.copy(
            isSavingPersonalDetails = true,
            personalDetailsError = null,
            contactsError = null,
            contactsSuccessMessage = null,
        )
        val existingNotes = citizenProfile?.emergencyNotes.orEmpty()
        val enqueued = executeOnBackgroundExecutor {
            val saveRes = profileContactsRepository.updateOwnProfile(
                fullName = valid.fullName,
                phoneNumber = valid.normalizedPhone,
                emergencyNotes = existingNotes,
            )
            val contactsRes = if (saveRes is ProfileSaveResult.Saved && !emergencyContactsLoaded) {
                profileContactsRepository.listEmergencyContacts()
            } else {
                null
            }
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                when (saveRes) {
                    is ProfileSaveResult.Saved -> {
                        citizenProfile = saveRes.profile
                        if (contactsRes is ContactsLoadResult.Loaded) {
                            emergencyContacts = contactsRes.contacts
                            emergencyContactsLoaded = true
                        }
                        onboardingUiState = onboardingUiState.copy(
                            isSavingPersonalDetails = false,
                            personalDetailsError = null,
                            fullNameInput = saveRes.profile.fullName,
                            phoneNumberInput = saveRes.profile.phoneNumber ?: valid.normalizedPhone,
                            step = OnboardingStep.EMERGENCY_CONTACTS,
                        )
                    }
                    is ProfileSaveResult.Failed -> {
                        onboardingUiState = onboardingUiState.copy(
                            isSavingPersonalDetails = false,
                            personalDetailsError = saveRes.message,
                        )
                    }
                }
            }
        }
        if (!enqueued) {
            onboardingUiState = onboardingUiState.copy(
                isSavingPersonalDetails = false,
                personalDetailsError = "Unable to save profile right now. Please try again.",
            )
        }
    }

    private fun completeOnboarding() {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        if (!OnboardingPolicy.isProfileComplete(citizenProfile)) {
            onboardingUiState = onboardingUiState.copy(
                step = OnboardingStep.PERSONAL_DETAILS,
                personalDetailsError = "Please save your full name and phone number before continuing.",
            )
            return
        }
        onboardingUiState = OnboardingUiState()
        when {
            pendingSafeTimerDeepLink -> {
                pendingSafeTimerDeepLink = false
                currentRoute = SafeMeshRoute.SafeTimer
            }
            pendingGuardianDeepLink -> {
                val targetId = pendingGuardianIncidentId
                pendingGuardianDeepLink = false
                pendingGuardianIncidentId = null
                guardianModeUiState = guardianModeUiState.copy(focusedIncidentId = targetId)
                currentRoute = SafeMeshRoute.GuardianMode
                refreshGuardianAssignments()
            }
            else -> currentRoute = SafeMeshRoute.Home
        }
    }

    private fun toggleMotionDetection(enabled: Boolean) {
        motionStatusMessage = null
        if (!enabled) {
            MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
            isMotionDetectionEnabled = false
            MotionDetectionService.stop(applicationContext)
            return
        }

        val sensorManager = getSystemService(SENSOR_SERVICE) as? SensorManager
        val accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (sensorManager == null || accelerometer == null) {
            MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
            isMotionDetectionEnabled = false
            motionStatusMessage = "Accelerometer sensor is not available on this device."
            return
        }

        MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, true)
        isMotionDetectionEnabled = true
        val started = MotionDetectionService.start(applicationContext)
        if (!started) {
            MotionFeaturePreferences.setMotionDetectionEnabled(applicationContext, false)
            isMotionDetectionEnabled = false
            motionStatusMessage = "Unable to start background motion detection service."
        }
    }

    private fun toggleAutoCallSetting(enabled: Boolean) {
        autoCallSettingNote = null
        if (!enabled) {
            MotionFeaturePreferences.setAutoCallEnabled(applicationContext, false)
            isAutoCallEnabled = false
            return
        }

        val hasTelephony = packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)
        if (!hasTelephony) {
            MotionFeaturePreferences.setAutoCallEnabled(applicationContext, false)
            isAutoCallEnabled = false
            autoCallSettingNote = "This device cannot place cellular phone calls."
            return
        }

        MotionFeaturePreferences.setAutoCallEnabled(applicationContext, true)
        isAutoCallEnabled = true
        if (!hasCallPhonePermission) {
            pendingAutoCallPermissionPrompt = true
        }
    }

    private var pendingAutoCallPermissionPrompt by mutableStateOf(false)

    private fun openProfileSettings() {
        refreshPermissionStatus()
        profileErrorMessage = null
        profileSuccessMessage = null
        currentRoute = SafeMeshRoute.ProfileSettings
        if (safetyPinStatus == null) {
            refreshSafetyPinStatus()
        }
        refreshProfileAndContacts()
    }

    private fun refreshProfileAndContacts() {
        if (isLoadingProfile) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isLoadingProfile = true
        profileErrorMessage = null

        val enqueued = executeOnBackgroundExecutor {
            val profileRes = profileContactsRepository.fetchOwnProfile()
            val contactsRes = profileContactsRepository.listEmergencyContacts()
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isLoadingProfile = false
                when (profileRes) {
                    is ProfileLoadResult.Loaded -> {
                        citizenProfile = profileRes.profile
                        safetyPinStatus = SafetyPinStatus(
                            hasSafetyPin = profileRes.profile.hasSafetyPin,
                            pinUpdatedAt = profileRes.profile.pinUpdatedAt,
                        )
                        syncGuardianStateFromProfile(profileRes.profile)
                        syncGuardianSharingOnResume()
                    }
                    is ProfileLoadResult.Failed -> {
                        profileErrorMessage = profileRes.message
                    }
                }
                when (contactsRes) {
                    is ContactsLoadResult.Loaded -> {
                        emergencyContacts = contactsRes.contacts
                        emergencyContactsLoaded = true
                    }
                    is ContactsLoadResult.Failed -> Unit
                }
            }
        }
        if (!enqueued) {
            isLoadingProfile = false
        }
    }

    private fun saveOwnProfile(fullName: String, phoneNumber: String, emergencyNotes: String) {
        if (isSavingProfile) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isSavingProfile = true
        profileErrorMessage = null
        profileSuccessMessage = null

        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.updateOwnProfile(
                fullName = fullName,
                phoneNumber = phoneNumber,
                emergencyNotes = emergencyNotes,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isSavingProfile = false
                when (res) {
                    is ProfileSaveResult.Saved -> {
                        citizenProfile = res.profile
                        profileSuccessMessage = res.message
                    }
                    is ProfileSaveResult.Failed -> {
                        profileErrorMessage = res.message
                    }
                }
            }
        }
        if (!enqueued) {
            isSavingProfile = false
        }
    }

    private fun openEmergencyContactsScreen(returnTo: SafeMeshRoute = SafeMeshRoute.ProfileSettings) {
        emergencyContactsReturnRoute = returnTo
        contactsErrorMessage = null
        contactsSuccessMessage = null
        currentRoute = SafeMeshRoute.EmergencyContacts
        refreshEmergencyContactsOnly()
    }

    private fun refreshEmergencyContactsOnly() {
        if (isLoadingContacts) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isLoadingContacts = true
        contactsErrorMessage = null

        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.listEmergencyContacts()
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isLoadingContacts = false
                when (res) {
                    is ContactsLoadResult.Loaded -> {
                        emergencyContacts = res.contacts
                        emergencyContactsLoaded = true
                    }
                    is ContactsLoadResult.Failed -> {
                        contactsErrorMessage = res.message
                    }
                }
            }
        }
        if (!enqueued) {
            isLoadingContacts = false
        }
    }

    private fun createEmergencyContact(
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
        notifyViaPush: Boolean,
    ) {
        if (isMutatingContacts) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isMutatingContacts = true
        contactsErrorMessage = null
        contactsSuccessMessage = null

        val snapshot = emergencyContacts
        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.createEmergencyContact(
                name = name,
                phoneNumber = phoneNumber,
                relationship = relationship,
                notifyViaSms = notifyViaSms,
                notifyViaPush = notifyViaPush,
                existingContacts = snapshot,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isMutatingContacts = false
                applyContactMutationResult(res)
            }
        }
        if (!enqueued) {
            isMutatingContacts = false
        }
    }

    private fun updateEmergencyContact(
        contactId: String,
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
        notifyViaPush: Boolean,
    ) {
        if (isMutatingContacts) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isMutatingContacts = true
        contactsErrorMessage = null
        contactsSuccessMessage = null

        val snapshot = emergencyContacts
        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.updateEmergencyContact(
                contactId = contactId,
                name = name,
                phoneNumber = phoneNumber,
                relationship = relationship,
                notifyViaSms = notifyViaSms,
                notifyViaPush = notifyViaPush,
                existingContacts = snapshot,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isMutatingContacts = false
                applyContactMutationResult(res)
            }
        }
        if (!enqueued) {
            isMutatingContacts = false
        }
    }

    private fun deleteEmergencyContact(contactId: String) {
        if (isMutatingContacts) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isMutatingContacts = true
        contactsErrorMessage = null
        contactsSuccessMessage = null

        val snapshot = emergencyContacts
        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.deleteEmergencyContact(
                contactId = contactId,
                currentOrderedContacts = snapshot,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isMutatingContacts = false
                applyContactMutationResult(res)
            }
        }
        if (!enqueued) {
            isMutatingContacts = false
        }
    }

    private fun reorderEmergencyContacts(orderedIds: List<String>) {
        if (isMutatingContacts) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isMutatingContacts = true
        contactsErrorMessage = null
        contactsSuccessMessage = null

        val enqueued = executeOnBackgroundExecutor {
            val res = profileContactsRepository.reorderEmergencyContacts(orderedIds)
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isMutatingContacts = false
                applyContactMutationResult(res)
            }
        }
        if (!enqueued) {
            isMutatingContacts = false
        }
    }

    private fun applyContactMutationResult(res: ContactMutationResult) {
        when (res) {
            is ContactMutationResult.Saved -> {
                emergencyContacts = res.contacts
                emergencyContactsLoaded = true
                contactsSuccessMessage = res.message
                if (currentRoute == SafeMeshRoute.Onboarding) {
                    onboardingUiState = onboardingUiState.copy(
                        contactsError = null,
                        contactsSuccessMessage = res.message,
                    )
                }
            }
            is ContactMutationResult.Deleted -> {
                emergencyContacts = res.contacts
                emergencyContactsLoaded = true
                contactsSuccessMessage = res.message
                if (currentRoute == SafeMeshRoute.Onboarding) {
                    onboardingUiState = onboardingUiState.copy(
                        contactsError = null,
                        contactsSuccessMessage = res.message,
                    )
                }
            }
            is ContactMutationResult.Reordered -> {
                emergencyContacts = res.contacts
                emergencyContactsLoaded = true
                contactsSuccessMessage = res.message
            }
            is ContactMutationResult.Failed -> {
                contactsErrorMessage = res.message
                if (currentRoute == SafeMeshRoute.Onboarding) {
                    onboardingUiState = onboardingUiState.copy(
                        contactsError = res.message,
                        contactsSuccessMessage = null,
                    )
                }
            }
        }
    }

    private fun openSafeTimerScreen() {
        currentRoute = SafeMeshRoute.SafeTimer
        safeTimerController.onScreenOpened()
    }

    private fun openSafeRouteScreen() {
        refreshPermissionStatus()
        currentRoute = SafeMeshRoute.SafeRoute
        if (hasLocationPermission && safeRouteUiState.origin == null && !safeRouteUiState.isLoadingOrigin) {
            refreshSafeRouteOriginAndPlaces()
        }
    }

    private fun openSafetyToolkitScreen(returnTo: SafeMeshRoute = SafeMeshRoute.Home) {
        safetyToolkitReturnRoute = returnTo
        refreshPermissionStatus()
        safetyToolkitUiState = safetyToolkitUiState.copy(
            locationErrorMessage = null,
            locationStatusMessage = null,
            pendingShareMessage = null,
            actionErrorMessage = null,
        )
        currentRoute = SafeMeshRoute.SafetyToolkit
        if (!emergencyContactsLoaded && !isLoadingContacts) {
            refreshEmergencyContactsOnly()
        }
    }

    private fun shareCurrentSafetyToolkitLocation() {
        if (safetyToolkitUiState.isCapturingLocation) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        refreshPermissionStatus()
        if (!hasLocationPermission) {
            safetyToolkitUiState = safetyToolkitUiState.copy(
                locationPermissionDenied = true,
                locationErrorMessage = "Location permission is required to share your coordinates.",
                locationStatusMessage = null,
            )
            return
        }

        safetyToolkitUiState = safetyToolkitUiState.copy(
            isCapturingLocation = true,
            locationErrorMessage = null,
            locationStatusMessage = null,
            pendingShareMessage = null,
            actionErrorMessage = null,
        )
        val senderName = citizenProfile?.fullName
        val enqueued = executeOnBackgroundExecutor {
            val captured = locationProvider.captureFreshOrFallbackLocation(timeoutMs = 8_000L)
            val result = SafetyToolkitShareFormatter.buildLocationShareMessage(
                captured = captured,
                senderName = senderName,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                safetyToolkitUiState = when (result) {
                    is LocationShareMessageResult.Ready -> safetyToolkitUiState.copy(
                        isCapturingLocation = false,
                        pendingShareMessage = result.message,
                        locationErrorMessage = null,
                        locationStatusMessage = null,
                    )
                    is LocationShareMessageResult.Unavailable -> safetyToolkitUiState.copy(
                        isCapturingLocation = false,
                        pendingShareMessage = null,
                        locationErrorMessage = result.errorMessage,
                        locationStatusMessage = null,
                    )
                }
            }
        }
        if (!enqueued) {
            safetyToolkitUiState = safetyToolkitUiState.copy(
                isCapturingLocation = false,
                locationErrorMessage = "Unable to capture location right now.",
            )
        }
    }

    private fun refreshSafeRouteOriginAndPlaces() {
        if (safeRouteUiState.isLoadingOrigin) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        refreshPermissionStatus()
        val selectedDestBefore = safeRouteUiState.selectedDestination
        safeRouteUiState = safeRouteUiState.copy(
            isLoadingOrigin = true,
            originErrorMessage = null,
            navigationErrorMessage = null,
        )

        val enqueued = executeOnBackgroundExecutor {
            val captured = locationProvider.captureFreshOrFallbackLocation(timeoutMs = 8_000L)
            val origin = SafeRouteRepository.mapCapturedLocationToOrigin(captured)
            val nearbyRes = if (origin != null) {
                safeRouteRepository.fetchNearbyPoliceAndHospitals(origin.coordinate)
            } else {
                null
            }
            val routeRes = if (origin != null && selectedDestBefore != null) {
                safeRouteRepository.fetchWalkingRoute(origin.coordinate, selectedDestBefore)
            } else {
                null
            }

            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                val gpsEnabledNow = locationProvider.isLocationEnabled()
                if (origin == null) {
                    safeRouteUiState = safeRouteUiState.copy(
                        isLoadingOrigin = false,
                        origin = null,
                        originIssue = captured.issue,
                        isGpsEnabled = gpsEnabledNow,
                        originErrorMessage = SafeRouteRepository.resolveOriginErrorMessage(
                            captured.issue,
                            captured.statusMessage,
                        ),
                    )
                    return@post
                }

                safeRouteUiState = safeRouteUiState.copy(
                    isLoadingOrigin = false,
                    origin = origin,
                    originIssue = captured.issue,
                    isGpsEnabled = gpsEnabledNow,
                    originErrorMessage = null,
                    nearbyPlaces = (nearbyRes as? NearbySafetyPlacesResult.Loaded)?.places
                        ?: safeRouteUiState.nearbyPlaces,
                    nearbyPlacesStatusMessage = when (nearbyRes) {
                        is NearbySafetyPlacesResult.Loaded -> null
                        NearbySafetyPlacesResult.Empty ->
                            "No police stations or hospitals found in OpenStreetMap within 3 km."
                        is NearbySafetyPlacesResult.Failed -> null
                        null -> safeRouteUiState.nearbyPlacesStatusMessage
                    },
                    nearbyPlacesErrorMessage = (nearbyRes as? NearbySafetyPlacesResult.Failed)?.message,
                    activeRoute = when (routeRes) {
                        is SafeRoutePlanResult.Success -> routeRes.route
                        is SafeRoutePlanResult.Unavailable, is SafeRoutePlanResult.Failed -> null
                        null -> safeRouteUiState.activeRoute
                    },
                    routeErrorMessage = when (routeRes) {
                        is SafeRoutePlanResult.Unavailable -> routeRes.message
                        is SafeRoutePlanResult.Failed -> routeRes.message
                        else -> null
                    },
                )
            }
        }
        if (!enqueued) {
            safeRouteUiState = safeRouteUiState.copy(
                isLoadingOrigin = false,
                originErrorMessage = "Unable to capture location right now.",
            )
        }
    }

    private fun searchSafeRouteDestinations() {
        val query = safeRouteUiState.searchQuery.trim()
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        safeRouteUiState = safeRouteUiState.copy(
            isSearchingDestinations = true,
            searchError = null,
            searchNotice = null,
        )
        val biasOrigin = safeRouteUiState.origin?.coordinate
        val enqueued = executeOnBackgroundExecutor {
            val res = safeRouteRepository.searchDestinations(query, biasOrigin)
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                safeRouteUiState = when (res) {
                    is SafeRouteSearchResult.Success -> safeRouteUiState.copy(
                        isSearchingDestinations = false,
                        searchResults = res.places,
                        searchError = null,
                        searchNotice = "Select a destination below to calculate the walking route.",
                    )
                    SafeRouteSearchResult.Empty -> safeRouteUiState.copy(
                        isSearchingDestinations = false,
                        searchResults = emptyList(),
                        searchError = null,
                        searchNotice = "No matching destinations found in OpenStreetMap.",
                    )
                    is SafeRouteSearchResult.Failed -> safeRouteUiState.copy(
                        isSearchingDestinations = false,
                        searchError = res.message,
                    )
                }
            }
        }
        if (!enqueued) {
            safeRouteUiState = safeRouteUiState.copy(
                isSearchingDestinations = false,
                searchError = "Unable to run destination search right now.",
            )
        }
    }

    private fun selectSafeRouteDestination(place: SafeRoutePlace) {
        val originCoord = safeRouteUiState.origin?.coordinate
        safeRouteUiState = safeRouteUiState.copy(
            selectedDestination = place,
            activeRoute = null,
            routeErrorMessage = null,
            navigationErrorMessage = null,
        )
        if (originCoord != null) {
            calculateSafeRoute(originCoord, place)
        } else if (hasLocationPermission && !safeRouteUiState.isLoadingOrigin) {
            refreshSafeRouteOriginAndPlaces()
        }
    }

    private fun retrySafeRouteCalculation() {
        val originCoord = safeRouteUiState.origin?.coordinate
        val dest = safeRouteUiState.selectedDestination ?: return
        if (originCoord != null) {
            calculateSafeRoute(originCoord, dest)
        } else {
            refreshSafeRouteOriginAndPlaces()
        }
    }

    private fun calculateSafeRoute(
        origin: SafeRouteCoordinate,
        destination: SafeRoutePlace,
    ) {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        safeRouteUiState = safeRouteUiState.copy(
            isLoadingRoute = true,
            routeErrorMessage = null,
            navigationErrorMessage = null,
        )
        val enqueued = executeOnBackgroundExecutor {
            val res = safeRouteRepository.fetchWalkingRoute(origin, destination)
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                if (safeRouteUiState.selectedDestination?.id != destination.id) return@post
                safeRouteUiState = when (res) {
                    is SafeRoutePlanResult.Success -> safeRouteUiState.copy(
                        isLoadingRoute = false,
                        activeRoute = res.route,
                        routeErrorMessage = null,
                    )
                    is SafeRoutePlanResult.Unavailable -> safeRouteUiState.copy(
                        isLoadingRoute = false,
                        activeRoute = null,
                        routeErrorMessage = res.message,
                    )
                    is SafeRoutePlanResult.Failed -> safeRouteUiState.copy(
                        isLoadingRoute = false,
                        activeRoute = null,
                        routeErrorMessage = res.message,
                    )
                }
            }
        }
        if (!enqueued) {
            safeRouteUiState = safeRouteUiState.copy(
                isLoadingRoute = false,
                routeErrorMessage = "Unable to calculate walking route right now.",
            )
        }
    }

    private fun refreshSafeRouteNearbyPlaces() {
        val origin = safeRouteUiState.origin?.coordinate ?: return
        if (safeRouteUiState.isLoadingNearbyPlaces) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return

        safeRouteUiState = safeRouteUiState.copy(
            isLoadingNearbyPlaces = true,
            nearbyPlacesErrorMessage = null,
            nearbyPlacesStatusMessage = null,
        )
        val enqueued = executeOnBackgroundExecutor {
            val res = safeRouteRepository.fetchNearbyPoliceAndHospitals(origin)
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                safeRouteUiState = when (res) {
                    is NearbySafetyPlacesResult.Loaded -> safeRouteUiState.copy(
                        isLoadingNearbyPlaces = false,
                        nearbyPlaces = res.places,
                        nearbyPlacesErrorMessage = null,
                        nearbyPlacesStatusMessage = null,
                    )
                    NearbySafetyPlacesResult.Empty -> safeRouteUiState.copy(
                        isLoadingNearbyPlaces = false,
                        nearbyPlaces = emptyList(),
                        nearbyPlacesErrorMessage = null,
                        nearbyPlacesStatusMessage = "No police stations or hospitals found in OpenStreetMap within 3 km.",
                    )
                    is NearbySafetyPlacesResult.Failed -> safeRouteUiState.copy(
                        isLoadingNearbyPlaces = false,
                        nearbyPlacesErrorMessage = res.message,
                    )
                }
            }
        }
        if (!enqueued) {
            safeRouteUiState = safeRouteUiState.copy(
                isLoadingNearbyPlaces = false,
                nearbyPlacesErrorMessage = "Unable to check nearby places right now.",
            )
        }
    }

    private fun openExactAlarmSettings() {
        val intent = SafeTimerAlarmScheduler.createExactAlarmSettingsIntent(this) ?: return
        runCatching { startActivity(intent) }
    }

    private fun openSafetyPinScreen(returnTo: SafeMeshRoute = SafeMeshRoute.ProfileSettings) {
        safetyPinReturnRoute = returnTo
        safetyPinSubmitError = null
        safetyPinSuccessMessage = null
        currentRoute = SafeMeshRoute.SafetyPin
        refreshSafetyPinStatus()
    }

    private fun refreshSafetyPinStatus() {
        if (isLoadingPinStatus) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isLoadingPinStatus = true
        safetyPinStatusError = null

        val enqueued = executeOnBackgroundExecutor {
            val res = safetyPinRepository.fetchOwnPinStatus()
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isLoadingPinStatus = false
                when (res) {
                    is PinStatusFetchResult.Loaded -> {
                        safetyPinStatus = res.status
                    }
                    is PinStatusFetchResult.Failed -> {
                        safetyPinStatusError = res.message
                    }
                }
            }
        }
        if (!enqueued) {
            isLoadingPinStatus = false
        }
    }

    private fun submitSafetyPin(
        hasExistingPin: Boolean,
        currentPin: String,
        newPin: String,
        confirmNewPin: String,
    ) {
        if (isUpdatingSafetyPin) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (reqUserId == null) return
        isUpdatingSafetyPin = true
        safetyPinSubmitError = null
        safetyPinSuccessMessage = null

        val enqueued = executeOnBackgroundExecutor {
            val res = safetyPinRepository.setOrUpdateSafetyPin(
                hasExistingPin = hasExistingPin,
                currentPin = currentPin,
                newPin = newPin,
                confirmNewPin = confirmNewPin,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isUpdatingSafetyPin = false
                when (res) {
                    is PinUpdateResult.Success -> {
                        safetyPinStatus = SafetyPinStatus(hasSafetyPin = res.hasSafetyPin)
                        safetyPinSuccessMessage = res.message
                    }
                    is PinUpdateResult.IncorrectCurrentPin -> {
                        safetyPinSubmitError =
                            "${res.message} (Remaining attempts: ${res.remainingAttempts})"
                    }
                    is PinUpdateResult.RateLimited -> {
                        safetyPinSubmitError = res.message
                    }
                    is PinUpdateResult.Failed -> {
                        safetyPinSubmitError = res.message
                    }
                }
            }
        }
        if (!enqueued) {
            isUpdatingSafetyPin = false
        }
    }

    private fun openSosConfirmation() {
        if (activeIncident != null && activeIncident?.status == "active") {
            openActiveSosScreen()
            return
        }
        sosDispatchError = null
        sosLocationNotice = null
        sosCancelPinError = null
        sosCancelledMessage = null
        isAwaitingSosLocationPermission = false
        sosLocationPermissionDenied = false
        refreshPermissionStatus()
        currentRoute = SafeMeshRoute.SosConfirmation
    }

    private fun openActiveSosScreen() {
        val current = activeIncident ?: return
        if (activeDispatchResult == null || activeDispatchResult?.incident?.id != current.id) {
            activeDispatchResult = SosDispatchResult.Active(
                incident = current,
                created = false,
                duplicatePrevented = true,
                notifiedGuardianCount = 0,
                queuedPushCount = 0,
                partialFailure = false,
                warnings = emptyList(),
                locationStatusMessage = null,
            )
        }
        sosCancelledMessage = null
        sosCancelPinError = null
        currentRoute = SafeMeshRoute.SosActive
    }

    private fun refreshActiveIncidentOnResume() {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return
        if (isSosDispatching || isSosCancelling) return

        activeIncidentCoordinator.refreshIfIdle(
            hasSession = true,
            runInBackground = { task -> executeOnSosExecutor(task = task) },
            fetcher = { sosRepository.fetchActiveIncidentResult() },
            onApplied = { refreshedIncident, refreshedResult, clearedStale ->
                mainHandler.post {
                    if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                        return@post
                    }
                    activeIncident = refreshedIncident
                    activeDispatchResult = refreshedResult
                    syncLiveLocationTracking(refreshedIncident)
                    syncGuardianResponsePolling()
                    if (clearedStale && currentRoute == SafeMeshRoute.SosActive && !isSosDispatching) {
                        sosDispatchError = null
                    }
                }
            },
        )
    }

    private fun syncGuardianResponsePolling() {
        val current = activeIncident ?: activeDispatchResult?.incident
        guardianResponseTracker.updateContext(
            hasSession = activeSession != null,
            incidentId = current?.id,
            incidentStatus = current?.status,
            isForeground = isActivityForegroundPermitted,
            isScreenActive = currentRoute == SafeMeshRoute.SosActive,
        )
    }

    private fun triggerManualSos() {
        if (isSosDispatching) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return
        isSosDispatching = true
        sosDispatchError = null
        sosLocationNotice = null
        sosCancelPinError = null
        sosCancelledMessage = null
        autoCallStatusMessage = null
        currentRoute = SafeMeshRoute.SosActive
        activeIncidentCoordinator.beginMutation()
        val knownActive = activeIncidentCoordinator.snapshot().first
        val alreadyHadActive = knownActive != null && knownActive.status == "active"

        executeOnSosExecutor(
            onRejected = { rejectMsg ->
                mainHandler.post {
                    if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                        return@post
                    }
                    isSosDispatching = false
                    activeIncidentCoordinator.endMutationFailure()
                    sosDispatchError = rejectMsg
                }
            },
        ) {
            val result = runCatching {
                val capturedLocation = locationProvider.captureFreshOrFallbackLocation()
                capturedLocation to sosRepository.dispatchManualSos(
                    capturedLocation = capturedLocation,
                    knownActiveIncident = knownActive,
                )
            }.getOrElse {
                null to SosDispatchResult.Failed("Unable to dispatch SOS due to an internal error.")
            }

            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                val (capturedLocation, dispatchRes) = result
                isSosDispatching = false
                if (capturedLocation != null) {
                    sosLocationNotice = capturedLocation.statusMessage
                }
                when (dispatchRes) {
                    is SosDispatchResult.Active -> {
                        activeIncidentCoordinator.endMutationSuccess(dispatchRes.incident, dispatchRes)
                        activeIncident = dispatchRes.incident
                        activeDispatchResult = dispatchRes
                        syncLiveLocationTracking(dispatchRes.incident)
                        if (!alreadyHadActive) {
                            triggerSmsFallbackForIncident(
                                incident = dispatchRes.incident,
                                capturedLocation = capturedLocation,
                            )
                            triggerAutoCallForNewIncident(
                                incident = dispatchRes.incident,
                                isNewActivation = dispatchRes.created,
                            )
                        }
                    }
                    is SosDispatchResult.Failed -> {
                        activeIncidentCoordinator.endMutationFailure()
                        sosDispatchError = dispatchRes.message
                    }
                }
            }
        }
    }

    private fun triggerSmsFallbackForIncident(
        incident: SosIncident,
        capturedLocation: CapturedSosLocation?,
    ) {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return
        if (isDestroyed || isFinishing || smsExecutor.isShutdown) return

        val profileSnapshot = citizenProfile
        val contactsSnapshot = if (emergencyContactsLoaded) emergencyContacts else null
        val lat = capturedLocation?.latitude ?: incident.initialLatitude
        val lng = capturedLocation?.longitude ?: incident.initialLongitude

        try {
            smsExecutor.execute {
                val resolvedContacts = contactsSnapshot ?: when (val loaded = profileContactsRepository.listEmergencyContacts()) {
                    is ContactsLoadResult.Loaded -> loaded.contacts
                    is ContactsLoadResult.Failed -> emptyList()
                }
                val resolvedName = profileSnapshot?.fullName?.takeIf { it.isNotBlank() }
                    ?: (profileContactsRepository.fetchOwnProfile() as? ProfileLoadResult.Loaded)?.profile?.fullName

                val summary = smsFallbackCoordinator.dispatchForActiveIncident(
                    incidentId = incident.id,
                    citizenName = resolvedName,
                    latitude = lat,
                    longitude = lng,
                    contacts = resolvedContacts,
                )
                mainHandler.post {
                    if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                        return@post
                    }
                    smsFallbackSummary = summary
                }
            }
        } catch (_: RejectedExecutionException) {
            Log.w(TAG, "SMS fallback executor queue saturated for incident=${incident.id}")
        }
    }

    private fun triggerAutoCallForNewIncident(
        incident: SosIncident,
        isNewActivation: Boolean,
    ) {
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return
        val contactsSnapshot = if (emergencyContactsLoaded) emergencyContacts else null
        val featureEnabled = MotionFeaturePreferences.isAutoCallEnabled(applicationContext)

        val enqueued = executeOnBackgroundExecutor {
            val resolvedContacts = contactsSnapshot ?: when (val loaded = profileContactsRepository.listEmergencyContacts()) {
                is ContactsLoadResult.Loaded -> loaded.contacts
                is ContactsLoadResult.Failed -> emptyList()
            }
            val callRes = autoEmergencyCallCoordinator.attemptAutoCallForNewIncident(
                incidentId = incident.id,
                isNewIncidentActivation = isNewActivation,
                isFeatureEnabled = featureEnabled,
                contacts = resolvedContacts,
            )
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return@post
                autoCallStatusMessage = callRes.statusMessage
            }
        }
        if (!enqueued) {
            autoCallStatusMessage = "Auto-call unavailable: background executor busy."
        }
    }

    private fun submitCancelSosPin(pin: String) {
        val incidentId = activeIncident?.id ?: activeDispatchResult?.incident?.id ?: return
        if (isSosCancelling) return
        val (reqEpoch, reqUserId) = uiSessionFence.capture()
        if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) return
        isSosCancelling = true
        sosCancelPinError = null
        activeIncidentCoordinator.beginMutation()

        executeOnSosExecutor(
            onRejected = { rejectMsg ->
                mainHandler.post {
                    if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                        return@post
                    }
                    isSosCancelling = false
                    activeIncidentCoordinator.endMutationFailure()
                    sosCancelPinError = rejectMsg
                }
            },
        ) {
            val result = runCatching {
                sosRepository.cancelActiveSos(incidentId = incidentId, pin = pin)
            }.getOrElse {
                SosCancelResult.Failed("Unable to cancel SOS due to an internal error.")
            }
            mainHandler.post {
                if (!uiSessionFence.isValidFor(reqEpoch, reqUserId, isDestroyed)) {
                    return@post
                }
                isSosCancelling = false
                when (result) {
                    is SosCancelResult.Cancelled -> {
                        SosLiveLocationService.stop(applicationContext)
                        activeIncidentCoordinator.endMutationSuccess(null, null)
                        activeIncident = null
                        activeDispatchResult = null
                        smsFallbackSummary = null
                        autoCallStatusMessage = null
                        sosCancelledMessage =
                            "Your emergency alert has been cancelled and live location sharing has stopped."
                        syncGuardianResponsePolling()
                    }
                    is SosCancelResult.PinNotConfigured -> {
                        activeIncidentCoordinator.endMutationFailure()
                        sosCancelPinError = result.message
                    }
                    is SosCancelResult.IncorrectPin -> {
                        activeIncidentCoordinator.endMutationFailure()
                        sosCancelPinError =
                            "${result.message} (Remaining attempts: ${result.remainingAttempts})"
                    }
                    is SosCancelResult.RateLimited -> {
                        activeIncidentCoordinator.endMutationFailure()
                        sosCancelPinError = result.message
                    }
                    is SosCancelResult.Failed -> {
                        activeIncidentCoordinator.endMutationFailure()
                        sosCancelPinError = result.message
                    }
                }
            }
        }
    }

    private fun applyAuthResult(
        result: AuthResult,
        clearPasswordOnSuccess: Boolean,
        restoredIncident: SosIncident?,
        isNewSignUp: Boolean,
        profileLoadFailed: Boolean,
    ) {
        when (result) {
            is AuthResult.SignedIn -> {
                uiSessionFence.onSessionSignedIn(result.session.userId)
                activeSession = result.session
                deviceSyncStatus = result.deviceSync
                activeIncidentCoordinator.setFromSessionRestoreOrTimer(restoredIncident)
                val (coordInc, coordRes) = activeIncidentCoordinator.snapshot()
                activeIncident = coordInc
                activeDispatchResult = coordRes
                val destination = OnboardingPolicy.resolvePostAuthDestination(
                    isNewSignUp = isNewSignUp,
                    profile = citizenProfile,
                    profileLoadFailed = profileLoadFailed,
                    hasSafeTimerDeepLink = pendingSafeTimerDeepLink,
                    hasGuardianDeepLink = pendingGuardianDeepLink,
                )
                var shouldRefreshAssignments = false
                val targetGuardianIncidentId = pendingGuardianIncidentId
                currentRoute = when (destination) {
                    PostAuthDestination.ONBOARDING_PERSONAL_DETAILS -> {
                        onboardingUiState = OnboardingUiState(
                            step = OnboardingStep.PERSONAL_DETAILS,
                            fullNameInput = citizenProfile?.fullName.orEmpty(),
                            phoneNumberInput = citizenProfile?.phoneNumber.orEmpty(),
                            personalDetailsError = if (isNewSignUp && profileLoadFailed) {
                                "Account created. Verify connection if needed and enter your details."
                            } else {
                                null
                            },
                        )
                        SafeMeshRoute.Onboarding
                    }
                    PostAuthDestination.SAFE_TIMER_DEEP_LINK -> {
                        pendingSafeTimerDeepLink = false
                        onboardingUiState = OnboardingUiState()
                        SafeMeshRoute.SafeTimer
                    }
                    PostAuthDestination.GUARDIAN_DEEP_LINK -> {
                        pendingGuardianDeepLink = false
                        pendingGuardianIncidentId = null
                        shouldRefreshAssignments = true
                        onboardingUiState = OnboardingUiState()
                        SafeMeshRoute.GuardianMode
                    }
                    PostAuthDestination.HOME -> {
                        onboardingUiState = OnboardingUiState()
                        SafeMeshRoute.Home
                    }
                }
                safeTimerController.refreshOnResumeOrSignIn()
                syncLiveLocationTracking(coordInc)
                syncGuardianStateFromProfile(citizenProfile)
                syncGuardianSharingOnResume()
                if (currentRoute != SafeMeshRoute.Onboarding &&
                    MotionFeaturePreferences.isMotionDetectionEnabled(applicationContext)
                ) {
                    MotionDetectionService.start(applicationContext)
                }
                if (shouldRefreshAssignments) {
                    guardianModeUiState = guardianModeUiState.copy(
                        focusedIncidentId = targetGuardianIncidentId,
                    )
                    refreshGuardianAssignments()
                }
                if (clearPasswordOnSuccess) {
                    passwordInput = ""
                    confirmPasswordInput = ""
                    isSignUpMode = false
                }
            }
            is AuthResult.ConfirmationRequired -> {
                pendingGuardianDeepLink = false
                pendingGuardianIncidentId = null
                uiSessionFence.onSessionCleared()
                SosLiveLocationService.stop(applicationContext)
                MotionDetectionService.stop(applicationContext)
                guardianLocationController.stopSharing(GuardianSharingStopReason.SIGNED_OUT)
                guardianModeUiState = GuardianModeUiState(
                    hasLocationPermission = hasLocationPermission,
                    isGpsEnabled = locationProvider.isLocationEnabled(),
                )
                safeRouteUiState = SafeRouteUiState(
                    hasLocationPermission = hasLocationPermission,
                    isGpsEnabled = locationProvider.isLocationEnabled(),
                )
                safetyToolkitUiState = SafetyToolkitUiState(
                    hasLocationPermission = hasLocationPermission,
                )
                onboardingUiState = OnboardingUiState()
                activeIncidentCoordinator.clearOnSignOut()
                activeSession = null
                deviceSyncStatus = null
                activeIncident = null
                activeDispatchResult = null
                safetyPinStatus = null
                safetyPinStatusError = null
                safetyPinSubmitError = null
                safetyPinSuccessMessage = null
                citizenProfile = null
                profileErrorMessage = null
                profileSuccessMessage = null
                emergencyContacts = emptyList()
                emergencyContactsLoaded = false
                contactsErrorMessage = null
                contactsSuccessMessage = null
                pendingSafeTimerDeepLink = false
                currentRoute = SafeMeshRoute.Home
                infoMessage = result.message
                isSignUpMode = false
                if (clearPasswordOnSuccess) {
                    passwordInput = ""
                    confirmPasswordInput = ""
                }
            }
            is AuthResult.SignedOut -> {
                pendingGuardianDeepLink = false
                pendingGuardianIncidentId = null
                uiSessionFence.onSessionCleared()
                SosLiveLocationService.stop(applicationContext)
                MotionDetectionService.stop(applicationContext)
                guardianLocationController.stopSharing(GuardianSharingStopReason.SIGNED_OUT)
                guardianModeUiState = GuardianModeUiState(
                    hasLocationPermission = hasLocationPermission,
                    isGpsEnabled = locationProvider.isLocationEnabled(),
                )
                safeRouteUiState = SafeRouteUiState(
                    hasLocationPermission = hasLocationPermission,
                    isGpsEnabled = locationProvider.isLocationEnabled(),
                )
                safetyToolkitUiState = SafetyToolkitUiState(
                    hasLocationPermission = hasLocationPermission,
                )
                onboardingUiState = OnboardingUiState()
                activeIncidentCoordinator.clearOnSignOut()
                activeSession = null
                deviceSyncStatus = null
                activeIncident = null
                activeDispatchResult = null
                safetyPinStatus = null
                safetyPinStatusError = null
                safetyPinSubmitError = null
                safetyPinSuccessMessage = null
                citizenProfile = null
                profileErrorMessage = null
                profileSuccessMessage = null
                emergencyContacts = emptyList()
                emergencyContactsLoaded = false
                contactsErrorMessage = null
                contactsSuccessMessage = null
                sosDispatchError = null
                sosCancelPinError = null
                sosCancelledMessage = null
                smsFallbackSummary = null
                autoCallStatusMessage = null
                currentRoute = SafeMeshRoute.Home
                infoMessage = result.message
                if (clearPasswordOnSuccess) {
                    passwordInput = ""
                    confirmPasswordInput = ""
                }
            }
            is AuthResult.Error -> {
                errorMessage = result.message
            }
        }
    }

    private companion object {
        const val TAG = "MainActivity"
        const val SOS_EXECUTOR_QUEUE_CAPACITY = 16
        const val PERMISSION_PREFS_NAME = "safemesh_ui_prefs"
        const val KEY_PROMPTED_LOCATION = "perm_prompted_location"
        const val KEY_PROMPTED_SMS = "perm_prompted_sms"
        const val KEY_PROMPTED_CALL_PHONE = "perm_prompted_call_phone"
        const val KEY_PROMPTED_NOTIFICATIONS = "perm_prompted_notifications"
    }
}

@Composable
private fun SafeMeshRootContainer(
    activeSession: AuthSession?,
    currentRoute: SafeMeshRoute,
    deviceSyncStatus: DeviceSyncStatus?,
    hasNotificationPermission: Boolean,
    hasLocationPermission: Boolean,
    hasSmsPermission: Boolean,
    smsPermissionDenied: Boolean,
    hasCallPhonePermission: Boolean,
    isAwaitingSosLocationPermission: Boolean,
    sosLocationPermissionDenied: Boolean,
    hasFcmToken: Boolean,
    isSignUpMode: Boolean,
    email: String,
    password: String,
    confirmPassword: String,
    isBusy: Boolean,
    errorMessage: String?,
    infoMessage: String?,
    lastTappedIncidentId: String?,
    lastTappedTriggerSource: String?,
    activeIncident: SosIncident?,
    activeDispatchResult: SosDispatchResult.Active?,
    isSosDispatching: Boolean,
    sosDispatchError: String?,
    sosLocationNotice: String?,
    guardianResponseUiState: GuardianResponseUiState,
    isSosCancelling: Boolean,
    sosCancelPinError: String?,
    sosCancelledMessage: String?,
    smsFallbackSummary: SmsFallbackSummary?,
    autoCallStatusMessage: String?,
    safetyPinStatus: SafetyPinStatus?,
    safetyPinStatusError: String?,
    isLoadingPinStatus: Boolean,
    isUpdatingSafetyPin: Boolean,
    safetyPinSubmitError: String?,
    safetyPinSuccessMessage: String?,
    safetyPinReturnRoute: SafeMeshRoute,
    emergencyContactsReturnRoute: SafeMeshRoute,
    guardianModeReturnRoute: SafeMeshRoute,
    safetyToolkitReturnRoute: SafeMeshRoute,
    safeTimerUiState: SafeTimerUiState,
    guardianModeUiState: GuardianModeUiState,
    safeRouteUiState: SafeRouteUiState,
    safetyToolkitUiState: SafetyToolkitUiState,
    onboardingUiState: OnboardingUiState,
    settingsPermissionItems: List<SettingsPermissionItem>,
    isMotionDetectionEnabled: Boolean,
    isMotionMonitoringActive: Boolean,
    motionStatusMessage: String?,
    isAutoCallEnabled: Boolean,
    autoCallSettingNote: String?,
    snatchCountdownSeconds: Int,
    isMotionSosDispatching: Boolean,
    pendingAutoCallPermissionPrompt: Boolean,
    onConsumeAutoCallPermissionPrompt: () -> Unit,
    citizenProfile: CitizenProfile?,
    isLoadingProfile: Boolean,
    isSavingProfile: Boolean,
    profileErrorMessage: String?,
    profileSuccessMessage: String?,
    emergencyContacts: List<EmergencyContact>,
    emergencyContactsLoaded: Boolean,
    isLoadingContacts: Boolean,
    isMutatingContacts: Boolean,
    contactsErrorMessage: String?,
    contactsSuccessMessage: String?,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirmPasswordChange: (String) -> Unit,
    onToggleAuthMode: () -> Unit,
    onSubmitAuth: () -> Unit,
    onSignOut: () -> Unit,
    onOnboardingFullNameChange: (String) -> Unit,
    onOnboardingPhoneChange: (String) -> Unit,
    onSaveOnboardingPersonalDetails: () -> Unit,
    onAddOnboardingContact: (String, String, String, Boolean) -> Unit,
    onDeleteOnboardingContact: (String) -> Unit,
    onFinishOnboarding: () -> Unit,
    onRetryDeviceSync: () -> Unit,
    onNavigate: (SafeMeshRoute) -> Unit,
    onOpenProfileSettings: () -> Unit,
    onRefreshProfile: () -> Unit,
    onSaveProfile: (String, String, String) -> Unit,
    onOpenEmergencyContacts: () -> Unit,
    onRefreshEmergencyContacts: () -> Unit,
    onCreateEmergencyContact: (String, String, String, Boolean, Boolean) -> Unit,
    onUpdateEmergencyContact: (String, String, String, String, Boolean, Boolean) -> Unit,
    onDeleteEmergencyContact: (String) -> Unit,
    onReorderEmergencyContacts: (List<String>) -> Unit,
    onOpenSafetyPinSetup: () -> Unit,
    onOpenSafetyPinFromTimer: () -> Unit,
    onOpenPersonalInfo: () -> Unit,
    onOpenGuardianModeFromSettings: () -> Unit,
    onToggleMotionDetection: (Boolean) -> Unit,
    onToggleAutoCall: (Boolean) -> Unit,
    onCancelSnatchCountdown: () -> Unit,
    onOpenSafetyToolkitFromSettings: () -> Unit,
    onPermissionPromptInitiated: (SettingsPermissionKind) -> Unit,
    onRefreshSafetyPinStatus: () -> Unit,
    onSubmitSafetyPin: (Boolean, String, String, String) -> Unit,
    onRefreshSafeTimer: () -> Unit,
    onStartSafeTimer: (Int) -> Unit,
    onExtendSafeTimer: (Int) -> Unit,
    onOpenSafeTimerCancelPin: () -> Unit,
    onDismissSafeTimerCancelPin: () -> Unit,
    onSubmitSafeTimerCancelPin: (String) -> Unit,
    onSafeTimerCountdownZero: () -> Unit,
    onOpenExactAlarmSettings: () -> Unit,
    onPermissionUpdated: (Boolean) -> Unit,
    onSmsPermissionUpdated: (Boolean) -> Unit,
    onCallPhonePermissionUpdated: (Boolean) -> Unit,
    onLocationPermissionRequested: () -> Unit,
    onLocationPermissionUpdated: (Boolean) -> Unit,
    onSafeRouteQueryChange: (String) -> Unit,
    onSearchSafeRouteDestination: () -> Unit,
    onSelectSafeRouteDestination: (SafeRoutePlace) -> Unit,
    onClearSafeRouteSelection: () -> Unit,
    onRefreshSafeRouteLocation: () -> Unit,
    onOpenSafeRoute: () -> Unit,
    onRetrySafeRoute: () -> Unit,
    onRefreshSafeRouteNearbyPlaces: () -> Unit,
    onSafeRouteNavigationError: (String) -> Unit,
    onOpenSafetyToolkit: () -> Unit,
    onShareSafetyToolkitLocation: () -> Unit,
    onSafetyToolkitShareSheetLaunched: () -> Unit,
    onSafetyToolkitActionError: (String) -> Unit,
    onToggleSafetyChecklistItem: (String) -> Unit,
    onOpenEmergencyContactsFromToolkit: () -> Unit,
    onToggleGuardianMode: (Boolean) -> Unit,
    onStartGuardianSharing: () -> Unit,
    onStopGuardianSharing: () -> Unit,
    onRefreshGuardianLocationNow: () -> Unit,
    onOpenGuardianMode: () -> Unit,
    onRefreshGuardianAssignments: () -> Unit,
    onAcceptGuardianAssignment: (String) -> Unit,
    onConfirmConcurrentGuardianAccept: () -> Unit,
    onDismissConcurrentGuardianWarning: () -> Unit,
    onRejectGuardianAssignment: (String, String?) -> Unit,
    onWithdrawGuardianAssignment: (String, String?) -> Unit,
    onRefreshAcceptedIncidentLocation: (String) -> Unit,
    onStartSosConfirmation: () -> Unit,
    onDispatchSos: () -> Unit,
    onCancelSosConfirmation: () -> Unit,
    onOpenActiveSos: () -> Unit,
    onSubmitCancelSosPin: (String) -> Unit,
    onReturnHomeFromSos: () -> Unit,
    onSyncGuardianResponsePolling: () -> Unit,
) {
    LaunchedEffect(
        activeSession?.userId,
        activeIncident?.id,
        activeIncident?.status,
        activeDispatchResult?.incident?.id,
        activeDispatchResult?.incident?.status,
        currentRoute,
    ) {
        onSyncGuardianResponsePolling()
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onPermissionUpdated(granted)
    }

    val smsPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onSmsPermissionUpdated(granted)
    }

    val launchSmsPermissionPrompt = {
        runCatching {
            smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)
        }.onFailure {
            onSmsPermissionUpdated(hasSmsPermission)
        }
        Unit
    }

    val callPhonePermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        onCallPhonePermissionUpdated(granted)
    }

    val launchCallPhonePermissionPrompt = {
        runCatching {
            callPhonePermissionLauncher.launch(Manifest.permission.CALL_PHONE)
        }.onFailure {
            onCallPhonePermissionUpdated(hasCallPhonePermission)
        }
        Unit
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = (grants[Manifest.permission.ACCESS_FINE_LOCATION] == true) ||
            (grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true)
        onLocationPermissionUpdated(granted)
    }

    LaunchedEffect(activeSession?.userId) {
        if (activeSession != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    LaunchedEffect(pendingAutoCallPermissionPrompt) {
        if (pendingAutoCallPermissionPrompt) {
            onConsumeAutoCallPermissionPrompt()
            onPermissionPromptInitiated(SettingsPermissionKind.CALL_PHONE)
            launchCallPhonePermissionPrompt()
        }
    }

    BackHandler(
        enabled = activeSession != null &&
            currentRoute != SafeMeshRoute.Home &&
            currentRoute != SafeMeshRoute.Onboarding &&
            currentRoute != SafeMeshRoute.SnatchCountdown &&
            currentRoute != SafeMeshRoute.SosConfirmation &&
            !(currentRoute == SafeMeshRoute.SosActive && isSosDispatching),
    ) {
        if (currentRoute == SafeMeshRoute.SafetyPin) {
            onNavigate(safetyPinReturnRoute)
        } else if (currentRoute == SafeMeshRoute.EmergencyContacts) {
            onNavigate(emergencyContactsReturnRoute)
        } else if (currentRoute == SafeMeshRoute.PersonalInfo) {
            onNavigate(SafeMeshRoute.ProfileSettings)
        } else if (currentRoute == SafeMeshRoute.GuardianMode) {
            onNavigate(guardianModeReturnRoute)
        } else if (currentRoute == SafeMeshRoute.SafetyToolkit) {
            onNavigate(safetyToolkitReturnRoute)
        } else {
            onNavigate(SafeMeshRoute.Home)
        }
    }

    val reducedMotion = rememberReducedMotionEnabled()
    val launchAlpha = remember { Animatable(if (reducedMotion) 1f else 0.72f) }
    val launchScale = remember { Animatable(if (reducedMotion) 1f else 0.98f) }

    LaunchedEffect(reducedMotion) {
        if (reducedMotion) {
            launchAlpha.snapTo(1f)
            launchScale.snapTo(1f)
        } else {
            launch {
                launchAlpha.animateTo(1f, animationSpec = tween(220, easing = FastOutSlowInEasing))
            }
            launch {
                launchScale.animateTo(1f, animationSpec = tween(240, easing = FastOutSlowInEasing))
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground)
            .alpha(launchAlpha.value)
            .scale(launchScale.value),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsTopHeight(WindowInsets.statusBars)
                .background(SafeMeshColors.EmergencyRed),
        )

        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
        ) {
            if (activeSession == null) {
                AuthScreen(
                    isSignUpMode = isSignUpMode,
                    email = email,
                    password = password,
                    confirmPassword = confirmPassword,
                    isBusy = isBusy,
                    errorMessage = errorMessage,
                    infoMessage = infoMessage,
                    onEmailChange = onEmailChange,
                    onPasswordChange = onPasswordChange,
                    onConfirmPasswordChange = onConfirmPasswordChange,
                    onToggleAuthMode = onToggleAuthMode,
                    onSubmitAuth = onSubmitAuth,
                )
            } else {
                val reducedMotion = rememberReducedMotionEnabled()
                AnimatedContent(
                    targetState = currentRoute,
                    transitionSpec = {
                        if (reducedMotion) {
                            fadeIn(animationSpec = snap()) togetherWith fadeOut(animationSpec = snap())
                        } else {
                            (fadeIn(animationSpec = tween(200)) + slideInHorizontally(animationSpec = tween(200)) { it / 16 }) togetherWith
                                (fadeOut(animationSpec = tween(150)) + slideOutHorizontally(animationSpec = tween(150)) { -it / 24 })
                        }
                    },
                    label = "safeMeshRouteTransition",
                ) { targetRoute ->
                    when (targetRoute) {
                    SafeMeshRoute.Onboarding -> OnboardingScreen(
                        email = activeSession.email,
                        uiState = onboardingUiState,
                        emergencyContacts = emergencyContacts,
                        isLoadingContacts = isLoadingContacts,
                        isMutatingContacts = isMutatingContacts,
                        onFullNameChange = onOnboardingFullNameChange,
                        onPhoneNumberChange = onOnboardingPhoneChange,
                        onSavePersonalDetails = onSaveOnboardingPersonalDetails,
                        onAddEmergencyContact = onAddOnboardingContact,
                        onDeleteEmergencyContact = onDeleteOnboardingContact,
                        onFinishOnboarding = onFinishOnboarding,
                        onSignOut = onSignOut,
                    )
                    SafeMeshRoute.Home -> HomeScreen(
                        activeIncident = activeIncident,
                        openSafeTimer = safeTimerUiState.openTimer,
                        lastTappedIncidentId = lastTappedIncidentId,
                        lastTappedTriggerSource = lastTappedTriggerSource,
                        onOpenFeature = { feature ->
                            when (feature) {
                                SafeMeshFeature.SAFE_ROUTE -> onOpenSafeRoute()
                                SafeMeshFeature.SAFE_TIMER -> onNavigate(SafeMeshRoute.SafeTimer)
                                SafeMeshFeature.NEARBY_GUARDIAN -> onOpenGuardianMode()
                                SafeMeshFeature.SAFETY_TOOLKIT -> onOpenSafetyToolkit()
                            }
                        },
                        onOpenProfileSettings = onOpenProfileSettings,
                        onSosHoldCompleted = onStartSosConfirmation,
                        onOpenActiveSos = onOpenActiveSos,
                        onOpenSafeTimer = { onNavigate(SafeMeshRoute.SafeTimer) },
                    )
                    SafeMeshRoute.SafeRoute -> SafeRouteScreen(
                        uiState = safeRouteUiState,
                        onBack = { onNavigate(SafeMeshRoute.Home) },
                        onQueryChange = onSafeRouteQueryChange,
                        onSearchDestination = onSearchSafeRouteDestination,
                        onSelectDestination = onSelectSafeRouteDestination,
                        onClearDestination = onClearSafeRouteSelection,
                        onRequestLocationPermission = {
                            runCatching {
                                locationPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ),
                                )
                            }.onFailure {
                                onLocationPermissionUpdated(hasLocationPermission)
                            }
                        },
                        onRefreshLocation = onRefreshSafeRouteLocation,
                        onRetryRoute = onRetrySafeRoute,
                        onRefreshNearbyPlaces = onRefreshSafeRouteNearbyPlaces,
                        onNavigationError = onSafeRouteNavigationError,
                    )
                    SafeMeshRoute.SafetyToolkit -> SafetyToolkitScreen(
                        uiState = safetyToolkitUiState,
                        emergencyContacts = emergencyContacts,
                        isLoadingContacts = isLoadingContacts,
                        onBack = { onNavigate(safetyToolkitReturnRoute) },
                        onRequestLocationPermission = {
                            onPermissionPromptInitiated(SettingsPermissionKind.LOCATION)
                            runCatching {
                                locationPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ),
                                )
                            }.onFailure {
                                onLocationPermissionUpdated(hasLocationPermission)
                            }
                        },
                        onShareLocationClick = onShareSafetyToolkitLocation,
                        onShareSheetLaunched = onSafetyToolkitShareSheetLaunched,
                        onActionError = onSafetyToolkitActionError,
                        onToggleChecklistItem = onToggleSafetyChecklistItem,
                        onManageContacts = onOpenEmergencyContactsFromToolkit,
                    )
                    SafeMeshRoute.GuardianMode -> GuardianModeScreen(
                        uiState = guardianModeUiState,
                        onBack = { onNavigate(guardianModeReturnRoute) },
                        onRequestLocationPermission = {
                            runCatching {
                                locationPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ),
                                )
                            }.onFailure {
                                onLocationPermissionUpdated(hasLocationPermission)
                            }
                        },
                        onToggleGuardianMode = onToggleGuardianMode,
                        onStartLocationSharing = onStartGuardianSharing,
                        onStopLocationSharing = onStopGuardianSharing,
                        onSendImmediateUpdate = onRefreshGuardianLocationNow,
                        onRefreshAssignments = onRefreshGuardianAssignments,
                        onAcceptAssignment = onAcceptGuardianAssignment,
                        onConfirmConcurrentAccept = onConfirmConcurrentGuardianAccept,
                        onDismissConcurrentWarning = onDismissConcurrentGuardianWarning,
                        onRejectAssignment = onRejectGuardianAssignment,
                        onWithdrawAssignment = onWithdrawGuardianAssignment,
                        onRefreshAcceptedLocation = onRefreshAcceptedIncidentLocation,
                    )
                    is SafeMeshRoute.Feature -> FeaturePlaceholderScreen(
                        feature = targetRoute.feature,
                        onBack = { onNavigate(SafeMeshRoute.Home) },
                    )
                    SafeMeshRoute.SafeTimer -> SafeTimerScreen(
                        uiState = safeTimerUiState,
                        onBack = { onNavigate(SafeMeshRoute.Home) },
                        onRefresh = onRefreshSafeTimer,
                        onStartTimer = onStartSafeTimer,
                        onExtendTimer = onExtendSafeTimer,
                        onOpenCancelPin = onOpenSafeTimerCancelPin,
                        onDismissCancelPin = onDismissSafeTimerCancelPin,
                        onSubmitCancelPin = onSubmitSafeTimerCancelPin,
                        onCountdownReachedZero = onSafeTimerCountdownZero,
                        onOpenSafetyPinSetup = onOpenSafetyPinFromTimer,
                        onOpenExactAlarmSettings = onOpenExactAlarmSettings,
                        onOpenActiveSos = onOpenActiveSos,
                    )
                    SafeMeshRoute.ProfileSettings -> SettingsScreen(
                        session = activeSession,
                        citizenProfile = citizenProfile,
                        emergencyContactsCount = if (emergencyContactsLoaded) emergencyContacts.size else null,
                        safetyPinStatus = safetyPinStatus,
                        guardianModeUiState = guardianModeUiState,
                        permissionItems = settingsPermissionItems,
                        isMotionDetectionEnabled = isMotionDetectionEnabled,
                        isMotionMonitoringActive = isMotionMonitoringActive,
                        motionStatusMessage = motionStatusMessage,
                        isAutoCallEnabled = isAutoCallEnabled,
                        hasCallPhonePermission = hasCallPhonePermission,
                        autoCallStatusNote = autoCallSettingNote,
                        deviceSyncStatus = deviceSyncStatus,
                        hasFcmToken = hasFcmToken,
                        appVersionName = BuildConfig.VERSION_NAME,
                        appVersionCode = BuildConfig.VERSION_CODE,
                        isBusy = isBusy,
                        onBack = { onNavigate(SafeMeshRoute.Home) },
                        onOpenPersonalInformation = onOpenPersonalInfo,
                        onOpenEmergencyContacts = onOpenEmergencyContacts,
                        onRequestPermission = { kind ->
                            when (kind) {
                                SettingsPermissionKind.LOCATION -> {
                                    onPermissionPromptInitiated(SettingsPermissionKind.LOCATION)
                                    runCatching {
                                        locationPermissionLauncher.launch(
                                            arrayOf(
                                                Manifest.permission.ACCESS_FINE_LOCATION,
                                                Manifest.permission.ACCESS_COARSE_LOCATION,
                                            ),
                                        )
                                    }.onFailure {
                                        onLocationPermissionUpdated(hasLocationPermission)
                                    }
                                }
                                SettingsPermissionKind.SMS -> {
                                    onPermissionPromptInitiated(SettingsPermissionKind.SMS)
                                    launchSmsPermissionPrompt()
                                }
                                SettingsPermissionKind.CALL_PHONE -> {
                                    onPermissionPromptInitiated(SettingsPermissionKind.CALL_PHONE)
                                    launchCallPhonePermissionPrompt()
                                }
                                SettingsPermissionKind.NOTIFICATIONS -> {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        onPermissionPromptInitiated(SettingsPermissionKind.NOTIFICATIONS)
                                        runCatching {
                                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                        }.onFailure {
                                            onPermissionUpdated(hasNotificationPermission)
                                        }
                                    }
                                }
                                SettingsPermissionKind.BACKGROUND_LOCATION -> Unit
                            }
                        },
                        onRetryDeviceSync = onRetryDeviceSync,
                        onOpenSafetyPin = onOpenSafetyPinSetup,
                        onOpenGuardianMode = onOpenGuardianModeFromSettings,
                        onToggleMotionDetection = onToggleMotionDetection,
                        onToggleAutoCall = onToggleAutoCall,
                        onOpenSafetyHelp = onOpenSafetyToolkitFromSettings,
                        onSignOutConfirmed = onSignOut,
                    )
                    SafeMeshRoute.PersonalInfo -> PersonalInformationScreen(
                        session = activeSession,
                        citizenProfile = citizenProfile,
                        isLoadingProfile = isLoadingProfile,
                        isSavingProfile = isSavingProfile,
                        profileErrorMessage = profileErrorMessage,
                        profileSuccessMessage = profileSuccessMessage,
                        onBack = { onNavigate(SafeMeshRoute.ProfileSettings) },
                        onRefreshProfile = onRefreshProfile,
                        onSaveProfile = onSaveProfile,
                    )
                    SafeMeshRoute.EmergencyContacts -> EmergencyContactsScreen(
                        contacts = emergencyContacts,
                        isLoading = isLoadingContacts,
                        isSubmitting = isMutatingContacts,
                        errorMessage = contactsErrorMessage,
                        successMessage = contactsSuccessMessage,
                        hasSmsPermission = hasSmsPermission,
                        smsPermissionDenied = smsPermissionDenied,
                        onRequestSmsPermission = launchSmsPermissionPrompt,
                        onBack = { onNavigate(emergencyContactsReturnRoute) },
                        onRefresh = onRefreshEmergencyContacts,
                        onCreateContact = onCreateEmergencyContact,
                        onUpdateContact = onUpdateEmergencyContact,
                        onDeleteContact = onDeleteEmergencyContact,
                        onReorderContacts = onReorderEmergencyContacts,
                    )
                    SafeMeshRoute.SafetyPin -> SafetyPinScreen(
                        pinStatus = safetyPinStatus,
                        statusError = safetyPinStatusError,
                        isLoadingStatus = isLoadingPinStatus,
                        isSubmitting = isUpdatingSafetyPin,
                        submitError = safetyPinSubmitError,
                        submitSuccessMessage = safetyPinSuccessMessage,
                        onBack = {
                            if (safetyPinReturnRoute == SafeMeshRoute.SafeTimer) {
                                onNavigate(SafeMeshRoute.SafeTimer)
                            } else {
                                onNavigate(SafeMeshRoute.ProfileSettings)
                            }
                        },
                        onRefreshStatus = onRefreshSafetyPinStatus,
                        onSubmitPin = onSubmitSafetyPin,
                    )
                    SafeMeshRoute.SosConfirmation -> SosConfirmationScreen(
                        hasLocationPermission = hasLocationPermission,
                        isAwaitingLocationPermission = isAwaitingSosLocationPermission,
                        locationPermissionDenied = sosLocationPermissionDenied,
                        hasSmsPermission = hasSmsPermission,
                        smsPermissionDenied = smsPermissionDenied,
                        isDispatching = isSosDispatching,
                        onRequestLocationPermission = {
                            onLocationPermissionRequested()
                            runCatching {
                                locationPermissionLauncher.launch(
                                    arrayOf(
                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                    ),
                                )
                            }.onFailure {
                                onLocationPermissionUpdated(hasLocationPermission)
                            }
                        },
                        onRequestSmsPermission = launchSmsPermissionPrompt,
                        onConfirmDispatchNow = onDispatchSos,
                        onCancelBeforeDispatch = onCancelSosConfirmation,
                    )
                    SafeMeshRoute.SnatchCountdown -> SnatchCountdownScreen(
                        secondsRemaining = snatchCountdownSeconds,
                        isDispatching = isMotionSosDispatching,
                        onCancelWithoutPin = onCancelSnatchCountdown,
                        onBackHome = { onNavigate(SafeMeshRoute.Home) },
                    )
                    SafeMeshRoute.SosActive -> SosActiveScreen(
                        isLoading = isSosDispatching,
                        dispatchResult = activeDispatchResult,
                        dispatchError = sosDispatchError,
                        locationStatusNotice = sosLocationNotice,
                        cancelPinError = sosCancelPinError,
                        isCancelling = isSosCancelling,
                        wasCancelledMessage = sosCancelledMessage,
                        guardianResponseState = guardianResponseUiState,
                        hasSmsPermission = hasSmsPermission,
                        smsPermissionDenied = smsPermissionDenied,
                        smsFallbackSummary = smsFallbackSummary,
                        autoCallStatusMessage = autoCallStatusMessage,
                        onRequestSmsPermission = launchSmsPermissionPrompt,
                        onRetryDispatch = onDispatchSos,
                        onSubmitCancelPin = onSubmitCancelSosPin,
                        onBackToHome = onReturnHomeFromSos,
                    )
                    }
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsBottomHeight(WindowInsets.navigationBars)
                .background(SafeMeshColors.EmergencyRed),
        )
    }
}

@Composable
private fun AuthScreen(
    isSignUpMode: Boolean,
    email: String,
    password: String,
    confirmPassword: String,
    isBusy: Boolean,
    errorMessage: String?,
    infoMessage: String?,
    onEmailChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onConfirmPasswordChange: (String) -> Unit,
    onToggleAuthMode: () -> Unit,
    onSubmitAuth: () -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(SafeMeshColors.MainBackground),
        contentAlignment = Alignment.TopCenter,
    ) {
        val maxContentWidth = if (maxWidth > 600.dp) 480.dp else maxWidth
        val isCompactLayout = maxWidth < 380.dp
        Column(
            modifier = Modifier
                .widthIn(max = maxContentWidth)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = SafeMeshSpacing.Xl, vertical = SafeMeshSpacing.Section),
            verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Xl),
        ) {
            if (isCompactLayout) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Md),
                ) {
                    SafeMeshBrandLogo(
                        size = 44.dp,
                        useFullVariant = false,
                    )

                    Column {
                        Text(
                            text = "SafeMesh",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        )
                        Text(
                            text = "Personal Safety Network",
                            style = MaterialTheme.typography.bodySmall,
                            color = SafeMeshColors.TextSecondary,
                        )
                    }
                }
            } else {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(SafeMeshSpacing.Sm),
                ) {
                    SafeMeshBrandLogo(
                        size = 96.dp,
                        useFullVariant = true,
                    )
                    Text(
                        text = "SafeMesh",
                        style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                        color = SafeMeshColors.TextPrimary,
                        textAlign = TextAlign.Center,
                    )
                    Text(
                        text = "Personal Safety Network",
                        style = MaterialTheme.typography.bodyMedium,
                        color = SafeMeshColors.TextSecondary,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            SafeMeshStaggeredSection(index = 0) {
                SafeMeshCard(elevation = 4.dp) {
                    Text(
                        text = if (isSignUpMode) "Create SafeMesh Account" else "Sign In",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                    )
                    Text(
                        text = if (isSignUpMode) {
                            "Step 1 of 3 · Register with your email and password."
                        } else {
                            "Sign in to access your personal safety network and alert delivery."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = SafeMeshColors.TextSecondary,
                    )

                    OutlinedTextField(
                        value = email,
                        onValueChange = onEmailChange,
                        label = { Text("Email") },
                        singleLine = true,
                        enabled = !isBusy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email),
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = password,
                        onValueChange = onPasswordChange,
                        label = { Text(if (isSignUpMode) "Password (min 6 characters)" else "Password") },
                        singleLine = true,
                        enabled = !isBusy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        shape = SafeMeshShapes.ButtonShape,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (isSignUpMode) {
                        OutlinedTextField(
                            value = confirmPassword,
                            onValueChange = onConfirmPasswordChange,
                            label = { Text("Confirm Password") },
                            singleLine = true,
                            enabled = !isBusy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            shape = SafeMeshShapes.ButtonShape,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    SafeMeshFeedbackBanner(
                        message = errorMessage,
                        tone = SafeMeshStatusTone.DANGER,
                    )

                    SafeMeshFeedbackBanner(
                        message = infoMessage,
                        tone = SafeMeshStatusTone.SUCCESS,
                    )

                    Spacer(modifier = Modifier.height(SafeMeshSpacing.Xs))

                    Button(
                        onClick = onSubmitAuth,
                        enabled = !isBusy,
                        shape = SafeMeshShapes.ButtonShape,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = SafeMeshColors.PrimaryBlue,
                            contentColor = SafeMeshColors.White,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp),
                    ) {
                        if (isBusy) {
                            CircularProgressIndicator(
                                color = SafeMeshColors.White,
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Text(
                                text = if (isSignUpMode) "Sign Up" else "Sign In",
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                    }

                    TextButton(
                        onClick = onToggleAuthMode,
                        enabled = !isBusy,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = if (isSignUpMode) {
                                "Already have an account? Sign In"
                            } else {
                                "Need an account? Sign Up"
                            },
                            color = SafeMeshColors.PrimaryBlue,
                        )
                    }
                }
            }
        }
    }
}
