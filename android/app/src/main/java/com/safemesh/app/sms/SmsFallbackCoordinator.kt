package com.safemesh.app.sms

import com.safemesh.app.data.EmergencyContact
import java.time.Instant

sealed class SmsSendSubmissionResult {
    data object Submitted : SmsSendSubmissionResult()
    data class Failed(val reason: String) : SmsSendSubmissionResult()
}

interface SmsSenderGateway {
    fun hasSmsPermission(): Boolean
    fun isSimReady(): Boolean
    fun sendSms(
        incidentId: String,
        contactId: String,
        destinationPhone: String,
        message: String,
    ): SmsSendSubmissionResult
}

/**
 * Coordinates SIM-based SMS fallback after an SOS incident is created:
 * - Filters emergency contacts with `notify_via_sms = true`.
 * - Prevents duplicate sends for the same `(incidentId, contactId)`.
 * - Handles missing permission, unavailable SIM, invalid numbers, and send exceptions safely.
 * - Reports `attempted` or `failed` immediately and relies on explicit SmsManager callbacks
 *   for `sent` and `delivered` transitions (never marking `delivered` on submission).
 */
class SmsFallbackCoordinator(
    private val senderGateway: SmsSenderGateway,
    private val syncGateway: SmsDeliverySyncGateway,
    private val historyStore: SmsDispatchHistoryStore,
    private val nowIsoProvider: () -> String = { Instant.now().toString() },
) {
    fun dispatchForActiveIncident(
        incidentId: String,
        citizenName: String?,
        latitude: Double?,
        longitude: Double?,
        contacts: List<EmergencyContact>,
    ): SmsFallbackSummary {
        val trimmedIncidentId = incidentId.trim()
        if (trimmedIncidentId.isEmpty()) {
            return SmsFallbackSummary(
                incidentId = incidentId,
                availabilityNote = "SMS fallback skipped: missing incident ID.",
            )
        }

        val selection = SmsContactFilter.selectSmsContacts(contacts)
        if (selection.totalSmsEnabledCount == 0) {
            return SmsFallbackSummary(
                incidentId = trimmedIncidentId,
                availabilityNote = "No emergency contacts have SMS fallback enabled.",
            )
        }

        val remoteAlreadySynced = runCatching {
            syncGateway.fetchExistingSmsContactIds(trimmedIncidentId)
        }.getOrDefault(emptySet())

        val hasPermission = runCatching { senderGateway.hasSmsPermission() }.getOrDefault(false)
        val simReady = if (hasPermission) {
            runCatching { senderGateway.isSimReady() }.getOrDefault(false)
        } else {
            false
        }

        val nowIso = nowIsoProvider()
        val statusList = mutableListOf<SmsFallbackContactStatus>()
        val syncReports = mutableListOf<SmsDeliveryReportItem>()

        // Always record invalid phone numbers safely if not previously synced/claimed.
        for (invalidItem in selection.invalid) {
            val contact = invalidItem.contact
            if (remoteAlreadySynced.contains(contact.id) || !historyStore.tryClaim(trimmedIncidentId, contact.id)) {
                continue
            }
            statusList.add(
                SmsFallbackContactStatus(
                    contactId = contact.id,
                    contactName = contact.name,
                    status = SmsSyncStatus.FAILED,
                    errorMessage = invalidItem.reason,
                ),
            )
            syncReports.add(
                SmsDeliveryReportItem(
                    incidentId = trimmedIncidentId,
                    emergencyContactId = contact.id,
                    status = SmsSyncStatus.FAILED,
                    attemptedAt = nowIso,
                    errorMessage = invalidItem.reason,
                ),
            )
        }

        if (!hasPermission) {
            for (item in selection.eligible) {
                val contact = item.contact
                if (remoteAlreadySynced.contains(contact.id) || !historyStore.tryClaim(trimmedIncidentId, contact.id)) {
                    continue
                }
                val err = "SMS permission denied; SIM SMS fallback unavailable."
                statusList.add(
                    SmsFallbackContactStatus(
                        contactId = contact.id,
                        contactName = contact.name,
                        status = SmsSyncStatus.FAILED,
                        errorMessage = err,
                    ),
                )
                syncReports.add(
                    SmsDeliveryReportItem(
                        incidentId = trimmedIncidentId,
                        emergencyContactId = contact.id,
                        status = SmsSyncStatus.FAILED,
                        attemptedAt = nowIso,
                        errorMessage = err,
                    ),
                )
            }
            if (syncReports.isNotEmpty()) {
                runCatching { syncGateway.syncDeliveries(syncReports) }
            }
            return SmsFallbackSummary(
                incidentId = trimmedIncidentId,
                availabilityNote = "SMS fallback unavailable: SMS permission denied.",
                contactStatuses = statusList,
            )
        }

        if (!simReady) {
            for (item in selection.eligible) {
                val contact = item.contact
                if (remoteAlreadySynced.contains(contact.id) || !historyStore.tryClaim(trimmedIncidentId, contact.id)) {
                    continue
                }
                val err = "No active SIM card available for SMS fallback."
                statusList.add(
                    SmsFallbackContactStatus(
                        contactId = contact.id,
                        contactName = contact.name,
                        status = SmsSyncStatus.FAILED,
                        errorMessage = err,
                    ),
                )
                syncReports.add(
                    SmsDeliveryReportItem(
                        incidentId = trimmedIncidentId,
                        emergencyContactId = contact.id,
                        status = SmsSyncStatus.FAILED,
                        attemptedAt = nowIso,
                        errorMessage = err,
                    ),
                )
            }
            if (syncReports.isNotEmpty()) {
                runCatching { syncGateway.syncDeliveries(syncReports) }
            }
            return SmsFallbackSummary(
                incidentId = trimmedIncidentId,
                availabilityNote = "SMS fallback unavailable: no active SIM card detected.",
                contactStatuses = statusList,
            )
        }

        val message = SosSmsMessageBuilder.build(
            incidentId = trimmedIncidentId,
            citizenName = citizenName,
            latitude = latitude,
            longitude = longitude,
        )

        for (item in selection.eligible) {
            val contact = item.contact
            if (remoteAlreadySynced.contains(contact.id) || !historyStore.tryClaim(trimmedIncidentId, contact.id)) {
                continue
            }

            val sendResult = runCatching {
                senderGateway.sendSms(
                    incidentId = trimmedIncidentId,
                    contactId = contact.id,
                    destinationPhone = item.normalizedPhone,
                    message = message,
                )
            }.getOrElse { err ->
                SmsSendSubmissionResult.Failed(
                    err.message?.takeIf { it.isNotBlank() } ?: "Unable to submit SMS via SmsManager.",
                )
            }

            when (sendResult) {
                SmsSendSubmissionResult.Submitted -> {
                    statusList.add(
                        SmsFallbackContactStatus(
                            contactId = contact.id,
                            contactName = contact.name,
                            status = SmsSyncStatus.ATTEMPTED,
                        ),
                    )
                    syncReports.add(
                        SmsDeliveryReportItem(
                            incidentId = trimmedIncidentId,
                            emergencyContactId = contact.id,
                            status = SmsSyncStatus.ATTEMPTED,
                            attemptedAt = nowIso,
                        ),
                    )
                }
                is SmsSendSubmissionResult.Failed -> {
                    statusList.add(
                        SmsFallbackContactStatus(
                            contactId = contact.id,
                            contactName = contact.name,
                            status = SmsSyncStatus.FAILED,
                            errorMessage = sendResult.reason,
                        ),
                    )
                    syncReports.add(
                        SmsDeliveryReportItem(
                            incidentId = trimmedIncidentId,
                            emergencyContactId = contact.id,
                            status = SmsSyncStatus.FAILED,
                            attemptedAt = nowIso,
                            errorMessage = sendResult.reason,
                        ),
                    )
                }
            }
        }

        if (syncReports.isNotEmpty()) {
            runCatching { syncGateway.syncDeliveries(syncReports) }
        }

        return SmsFallbackSummary(
            incidentId = trimmedIncidentId,
            availabilityNote = if (statusList.isEmpty()) {
                "SMS alerts already dispatched for this SOS incident."
            } else {
                null
            },
            contactStatuses = statusList,
        )
    }
}
