package com.safemesh.app.call

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import androidx.core.content.ContextCompat
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.PhoneNormalizer
import java.util.concurrent.ConcurrentHashMap

data class CallableEmergencyContact(
    val contact: EmergencyContact,
    val normalizedPhone: String,
)

sealed class AutoCallResult(val statusMessage: String) {
    data class Initiated(
        val contactName: String,
        val message: String,
    ) : AutoCallResult(message)

    data class Disabled(val message: String) : AutoCallResult(message)
    data class AlreadyAttempted(val message: String) : AutoCallResult(message)
    data class PermissionMissing(val message: String) : AutoCallResult(message)
    data class NoValidContact(val message: String) : AutoCallResult(message)
    data class UnsupportedDevice(val message: String) : AutoCallResult(message)
    data class RejectedBySystem(val message: String) : AutoCallResult(message)
}

interface EmergencyCallGateway {
    fun hasTelephonyHardware(): Boolean
    fun hasCallPhonePermission(): Boolean
    fun placeOutgoingCall(normalizedPhone: String): Result<Unit>
}

interface AttemptedAutoCallStore {
    fun hasAttempted(incidentId: String): Boolean
    fun markAttempted(incidentId: String)
    fun clear()
}

class AndroidEmergencyCallGateway(
    context: Context,
) : EmergencyCallGateway {
    private val appContext = context.applicationContext

    override fun hasTelephonyHardware(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)

    override fun hasCallPhonePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.CALL_PHONE,
        ) == PackageManager.PERMISSION_GRANTED

    override fun placeOutgoingCall(normalizedPhone: String): Result<Unit> = runCatching {
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:$normalizedPhone")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
    }
}

class SharedPrefsAutoCallStore(
    context: Context,
) : AttemptedAutoCallStore {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val memorySet = ConcurrentHashMap.newKeySet<String>()

    override fun hasAttempted(incidentId: String): Boolean {
        if (memorySet.contains(incidentId)) return true
        val saved = prefs.getStringSet(KEY_INCIDENT_IDS, emptySet()).orEmpty()
        return saved.contains(incidentId)
    }

    override fun markAttempted(incidentId: String) {
        memorySet.add(incidentId)
        synchronized(prefs) {
            val current = prefs.getStringSet(KEY_INCIDENT_IDS, emptySet()).orEmpty().toMutableSet()
            current.add(incidentId)
            val bounded = if (current.size > 30) {
                current.toList().takeLast(30).toSet()
            } else {
                current
            }
            prefs.edit().putStringSet(KEY_INCIDENT_IDS, bounded).apply()
        }
    }

    override fun clear() {
        memorySet.clear()
        prefs.edit().remove(KEY_INCIDENT_IDS).apply()
    }

    companion object {
        private const val PREFS_NAME = "safemesh_auto_call_prefs"
        private const val KEY_INCIDENT_IDS = "attempted_incident_ids"
    }
}

object AutoCallContactSelector {
    /**
     * Selects the highest-priority emergency contact (lowest `priorityOrder`) and validates
     * its saved normalized phone number.
     */
    fun selectFirstCallableContact(contacts: List<EmergencyContact>): CallableEmergencyContact? {
        val first = contacts.minByOrNull { it.priorityOrder } ?: return null
        val normalized = PhoneNormalizer.normalizeOrNull(first.phoneNumber) ?: return null
        return CallableEmergencyContact(contact = first, normalizedPhone = normalized)
    }
}

/**
 * Places at most one `ACTION_CALL` outgoing emergency call per newly created SOS incident
 * when explicitly enabled by the user and granted `CALL_PHONE`.
 */
class AutoEmergencyCallCoordinator(
    private val callGateway: EmergencyCallGateway,
    private val attemptedStore: AttemptedAutoCallStore,
) {
    @Synchronized
    fun attemptAutoCallForNewIncident(
        incidentId: String,
        isNewIncidentActivation: Boolean,
        isFeatureEnabled: Boolean,
        contacts: List<EmergencyContact>,
    ): AutoCallResult {
        val trimmedIncidentId = incidentId.trim()
        if (trimmedIncidentId.isEmpty() || !isNewIncidentActivation) {
            return AutoCallResult.AlreadyAttempted(
                "Auto-call skipped: incident was already active.",
            )
        }
        if (attemptedStore.hasAttempted(trimmedIncidentId)) {
            return AutoCallResult.AlreadyAttempted(
                "Auto-call already evaluated for incident $trimmedIncidentId.",
            )
        }
        if (!isFeatureEnabled) {
            return AutoCallResult.Disabled(
                "Auto-call unavailable: Auto-call first emergency contact is disabled in Settings.",
            )
        }
        if (!callGateway.hasTelephonyHardware()) {
            attemptedStore.markAttempted(trimmedIncidentId)
            return AutoCallResult.UnsupportedDevice(
                "Auto-call unavailable: device cannot place cellular phone calls.",
            )
        }
        if (!callGateway.hasCallPhonePermission()) {
            attemptedStore.markAttempted(trimmedIncidentId)
            return AutoCallResult.PermissionMissing(
                "Auto-call unavailable: Phone Call (CALL_PHONE) permission is not granted.",
            )
        }

        val firstContact = AutoCallContactSelector.selectFirstCallableContact(contacts)
        if (firstContact == null) {
            attemptedStore.markAttempted(trimmedIncidentId)
            return AutoCallResult.NoValidContact(
                "Auto-call unavailable: no valid #1 emergency contact phone number is configured.",
            )
        }

        // Mark before invoking system Activity launch so rotation/recomposition cannot re-enter.
        attemptedStore.markAttempted(trimmedIncidentId)
        val launchRes = callGateway.placeOutgoingCall(firstContact.normalizedPhone)
        return if (launchRes.isSuccess) {
            AutoCallResult.Initiated(
                contactName = firstContact.contact.name,
                message = "Outgoing emergency call initiated to #1 contact (${firstContact.contact.name}).",
            )
        } else {
            val err = launchRes.exceptionOrNull()
            val detail = err?.javaClass?.simpleName ?: "system restriction"
            AutoCallResult.RejectedBySystem(
                "Auto-call could not be started by Android ($detail). Place call manually if needed.",
            )
        }
    }
}
