package com.safemesh.app.sms

import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.PhoneNormalizer
import java.util.Locale

enum class SmsSyncStatus(val wireValue: String) {
    ATTEMPTED("attempted"),
    SENT("sent"),
    DELIVERED("delivered"),
    FAILED("failed"),
    ;

    companion object {
        fun fromWireValue(raw: String?): SmsSyncStatus? =
            entries.firstOrNull { it.wireValue == raw?.trim()?.lowercase(Locale.US) }
    }
}

data class SmsDeliveryReportItem(
    val incidentId: String,
    val emergencyContactId: String,
    val status: SmsSyncStatus,
    val attemptedAt: String? = null,
    val sentAt: String? = null,
    val deliveredAt: String? = null,
    val errorMessage: String? = null,
)

data class SmsFallbackContactStatus(
    val contactId: String,
    val contactName: String,
    val status: SmsSyncStatus,
    val errorMessage: String? = null,
)

data class SmsFallbackSummary(
    val incidentId: String,
    val availabilityNote: String? = null,
    val contactStatuses: List<SmsFallbackContactStatus> = emptyList(),
)

data class EligibleSmsContact(
    val contact: EmergencyContact,
    val normalizedPhone: String,
)

data class InvalidSmsContact(
    val contact: EmergencyContact,
    val reason: String,
)

data class SmsContactSelection(
    val eligible: List<EligibleSmsContact>,
    val invalid: List<InvalidSmsContact>,
    val totalSmsEnabledCount: Int,
)

object SmsContactFilter {
    fun selectSmsContacts(contacts: List<EmergencyContact>): SmsContactSelection {
        val smsEnabled = contacts
            .filter { it.notifyViaSms }
            .sortedBy { it.priorityOrder }
        val eligible = mutableListOf<EligibleSmsContact>()
        val invalid = mutableListOf<InvalidSmsContact>()
        val seenContactIds = HashSet<String>()

        for (contact in smsEnabled) {
            if (!seenContactIds.add(contact.id)) continue
            val normalized = PhoneNormalizer.normalizeOrNull(contact.phoneNumber)
            if (normalized != null) {
                eligible.add(EligibleSmsContact(contact = contact, normalizedPhone = normalized))
            } else {
                invalid.add(
                    InvalidSmsContact(
                        contact = contact,
                        reason = "Invalid emergency contact phone number.",
                    ),
                )
            }
        }
        return SmsContactSelection(
            eligible = eligible,
            invalid = invalid,
            totalSmsEnabledCount = seenContactIds.size,
        )
    }
}

object SosSmsMessageBuilder {
    private const val MAX_NAME_LENGTH = 40

    fun build(
        incidentId: String,
        citizenName: String?,
        latitude: Double?,
        longitude: Double?,
    ): String {
        val trimmedIncidentId = incidentId.trim()
        val safeName = citizenName
            ?.trim()
            ?.replace(Regex("\\s+"), " ")
            ?.takeIf { it.isNotEmpty() }
            ?.take(MAX_NAME_LENGTH)

        val header = if (safeName != null) {
            "SafeMesh SOS Alert! $safeName needs urgent help."
        } else {
            "SafeMesh SOS Alert! Urgent help needed."
        }

        val hasValidCoords = latitude != null &&
            longitude != null &&
            latitude.isFinite() &&
            longitude.isFinite() &&
            latitude in -90.0..90.0 &&
            longitude in -180.0..180.0

        val locationPart = if (hasValidCoords) {
            val latStr = String.format(Locale.US, "%.6f", latitude)
            val lngStr = String.format(Locale.US, "%.6f", longitude)
            "Location: $latStr,$lngStr https://maps.google.com/?q=$latStr,$lngStr"
        } else {
            "Location: unavailable."
        }

        return "$header Ref: $trimmedIncidentId. $locationPart Please contact them or emergency services immediately."
    }
}

object SmsStatusMapper {
    // Standard Android Activity / SmsManager result codes mirrored as constants so mapping is JVM-testable.
    const val RESULT_OK = -1
    const val RESULT_ERROR_GENERIC_FAILURE = 1
    const val RESULT_ERROR_RADIO_OFF = 2
    const val RESULT_ERROR_NULL_PDU = 3
    const val RESULT_ERROR_NO_SERVICE = 4
    const val RESULT_ERROR_LIMIT_EXCEEDED = 5
    const val RESULT_ERROR_FDN_CHECK_FAILURE = 6
    const val RESULT_ERROR_SHORT_CODE_NOT_ALLOWED = 7
    const val RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED = 8

    fun mapSentResult(resultCode: Int): Pair<SmsSyncStatus, String?> =
        if (resultCode == RESULT_OK) {
            SmsSyncStatus.SENT to null
        } else {
            SmsSyncStatus.FAILED to describeSentFailure(resultCode)
        }

    fun mapDeliveryResult(resultCode: Int): SmsSyncStatus? =
        if (resultCode == RESULT_OK) SmsSyncStatus.DELIVERED else null

    fun describeSentFailure(resultCode: Int): String = when (resultCode) {
        RESULT_ERROR_RADIO_OFF -> "SMS failed: cellular radio is turned off."
        RESULT_ERROR_NO_SERVICE -> "SMS failed: no cellular service."
        RESULT_ERROR_NULL_PDU -> "SMS failed: invalid message PDU."
        RESULT_ERROR_LIMIT_EXCEEDED -> "SMS failed: carrier sending limit exceeded."
        RESULT_ERROR_FDN_CHECK_FAILURE -> "SMS failed: fixed dialing number restriction."
        RESULT_ERROR_SHORT_CODE_NOT_ALLOWED,
        RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED, -> "SMS failed: recipient blocked by carrier policy."
        RESULT_ERROR_GENERIC_FAILURE -> "SMS failed: carrier or SIM send error."
        else -> "SMS failed (error code $resultCode)."
    }
}

/**
 * Aggregates multi-part SMS callbacks per `(incidentId, contactId, phase)` so multipart SMS
 * only transitions to SENT or DELIVERED once all parts succeed, and fails immediately on any
 * sent-part failure.
 */
class SmsPartTracker {
    private val lock = Any()
    private val sentParts = HashMap<String, MutableMap<Int, Int>>()
    private val deliveredParts = HashMap<String, MutableSet<Int>>()

    fun recordSentPart(
        incidentId: String,
        contactId: String,
        partIndex: Int,
        partCount: Int,
        resultCode: Int,
    ): Pair<SmsSyncStatus, String?>? = synchronized(lock) {
        val total = partCount.coerceAtLeast(1)
        if (total == 1) {
            return SmsStatusMapper.mapSentResult(resultCode)
        }
        val key = "$incidentId:$contactId"
        val map = sentParts.getOrPut(key) { HashMap() }
        map[partIndex] = resultCode
        if (resultCode != SmsStatusMapper.RESULT_OK) {
            sentParts.remove(key)
            return SmsStatusMapper.mapSentResult(resultCode)
        }
        if (map.size >= total && map.values.all { it == SmsStatusMapper.RESULT_OK }) {
            sentParts.remove(key)
            return SmsSyncStatus.SENT to null
        }
        return null
    }

    fun recordDeliveredPart(
        incidentId: String,
        contactId: String,
        partIndex: Int,
        partCount: Int,
        resultCode: Int,
    ): SmsSyncStatus? = synchronized(lock) {
        if (resultCode != SmsStatusMapper.RESULT_OK) return null
        val total = partCount.coerceAtLeast(1)
        if (total == 1) return SmsSyncStatus.DELIVERED
        val key = "$incidentId:$contactId"
        val set = deliveredParts.getOrPut(key) { HashSet() }
        set.add(partIndex)
        if (set.size >= total) {
            deliveredParts.remove(key)
            return SmsSyncStatus.DELIVERED
        }
        return null
    }
}
