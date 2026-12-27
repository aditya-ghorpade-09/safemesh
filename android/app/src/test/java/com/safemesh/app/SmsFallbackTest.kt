package com.safemesh.app

import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseRestTransport
import com.safemesh.app.sms.SmsContactFilter
import com.safemesh.app.sms.SmsDeliveryReportItem
import com.safemesh.app.sms.SmsDeliverySyncGateway
import com.safemesh.app.sms.SmsDispatchHistoryStore
import com.safemesh.app.sms.SmsFallbackCoordinator
import com.safemesh.app.sms.SmsFallbackRepository
import com.safemesh.app.sms.SmsPartTracker
import com.safemesh.app.sms.SmsSendSubmissionResult
import com.safemesh.app.sms.SmsSenderGateway
import com.safemesh.app.sms.SmsStatusMapper
import com.safemesh.app.sms.SmsSyncResult
import com.safemesh.app.sms.SmsSyncStatus
import com.safemesh.app.sms.SosSmsMessageBuilder
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class InMemorySmsHistoryStore : SmsDispatchHistoryStore {
    private val claimed = LinkedHashSet<String>()

    override fun tryClaim(incidentId: String, contactId: String): Boolean =
        claimed.add("$incidentId:$contactId")

    override fun isClaimed(incidentId: String, contactId: String): Boolean =
        claimed.contains("$incidentId:$contactId")

    override fun clearAll() {
        claimed.clear()
    }
}

private class FakeSmsSenderGateway(
    var permissionGranted: Boolean = true,
    var simReady: Boolean = true,
    var sendHandler: (incidentId: String, contactId: String, phone: String, message: String) -> SmsSendSubmissionResult =
        { _, _, _, _ -> SmsSendSubmissionResult.Submitted },
) : SmsSenderGateway {
    val sentCalls = mutableListOf<Triple<String, String, String>>() // contactId, phone, message

    override fun hasSmsPermission(): Boolean = permissionGranted

    override fun isSimReady(): Boolean = simReady

    override fun sendSms(
        incidentId: String,
        contactId: String,
        destinationPhone: String,
        message: String,
    ): SmsSendSubmissionResult {
        sentCalls.add(Triple(contactId, destinationPhone, message))
        return sendHandler(incidentId, contactId, destinationPhone, message)
    }
}

private class FakeSmsSyncGateway(
    var existingContactIds: Set<String> = emptySet(),
) : SmsDeliverySyncGateway {
    val syncedBatches = mutableListOf<List<SmsDeliveryReportItem>>()

    override fun syncDeliveries(deliveries: List<SmsDeliveryReportItem>): SmsSyncResult {
        syncedBatches.add(deliveries)
        return SmsSyncResult.Synced(deliveries.size)
    }

    override fun fetchExistingSmsContactIds(incidentId: String): Set<String> = existingContactIds
}

class SmsFallbackTest {

    private fun contact(
        id: String,
        name: String,
        phone: String,
        priority: Int,
        notifySms: Boolean = true,
        notifyPush: Boolean = false,
    ) = EmergencyContact(
        id = id,
        userId = "user-1",
        name = name,
        phoneNumber = phone,
        relationship = "Family",
        priorityOrder = priority,
        notifyViaSms = notifySms,
        notifyViaPush = notifyPush,
    )

    @Test
    fun contactFilterSelectsOnlySmsEnabledContactsSortedAndSeparatesInvalidNumbers() {
        val selection = SmsContactFilter.selectSmsContacts(
            listOf(
                contact("c-push-only", "Push Only", "+919876543210", priority = 1, notifySms = false, notifyPush = true),
                contact("c-valid-2", "Second", "+91 98765-43211", priority = 3, notifySms = true),
                contact("c-invalid", "Bad Phone", "123", priority = 2, notifySms = true),
                contact("c-valid-1", "First", "+919876543212", priority = 1, notifySms = true),
                contact("c-valid-1", "Duplicate ID", "+919876543212", priority = 4, notifySms = true),
            ),
        )

        assertEquals(3, selection.totalSmsEnabledCount)
        assertEquals(listOf("c-valid-1", "c-valid-2"), selection.eligible.map { it.contact.id })
        assertEquals("+919876543211", selection.eligible[1].normalizedPhone)
        assertEquals(listOf("c-invalid"), selection.invalid.map { it.contact.id })
    }

    @Test
    fun messageBuilderFormatsRequiredFieldsWithAndWithoutCoordinatesOrName() {
        val withLocation = SosSmsMessageBuilder.build(
            incidentId = "inc-123",
            citizenName = "Aarav Sharma",
            latitude = 12.971599,
            longitude = 77.594563,
        )
        assertTrue(withLocation.contains("SafeMesh SOS Alert"))
        assertTrue(withLocation.contains("Aarav Sharma"))
        assertTrue(withLocation.contains("inc-123"))
        assertTrue(withLocation.contains("12.971599,77.594563"))
        assertTrue(withLocation.contains("https://maps.google.com/?q=12.971599,77.594563"))
        assertTrue(withLocation.contains("emergency services"))

        val withoutLocationOrName = SosSmsMessageBuilder.build(
            incidentId = "inc-456",
            citizenName = "   ",
            latitude = null,
            longitude = null,
        )
        assertTrue(withoutLocationOrName.contains("SafeMesh SOS Alert"))
        assertTrue(withoutLocationOrName.contains("inc-456"))
        assertTrue(withoutLocationOrName.contains("Location: unavailable."))
        assertFalse(withoutLocationOrName.contains("maps.google.com"))
    }

    @Test
    fun coordinatorDispatchesOncePerIncidentAndContactPreventingDuplicates() {
        val sender = FakeSmsSenderGateway()
        val sync = FakeSmsSyncGateway(existingContactIds = setOf("c-already-remote"))
        val history = InMemorySmsHistoryStore()
        val coordinator = SmsFallbackCoordinator(
            senderGateway = sender,
            syncGateway = sync,
            historyStore = history,
            nowIsoProvider = { "2026-12-25T11:40:00Z" },
        )

        val contacts = listOf(
            contact("c-already-remote", "Already Sent", "+919876543210", priority = 1, notifySms = true),
            contact("c-1", "Contact One", "+919876543211", priority = 2, notifySms = true),
            contact("c-push", "Push Only", "+919876543212", priority = 3, notifySms = false, notifyPush = true),
        )

        val first = coordinator.dispatchForActiveIncident(
            incidentId = "inc-1",
            citizenName = "Riya",
            latitude = 12.97,
            longitude = 77.59,
            contacts = contacts,
        )
        assertEquals(1, sender.sentCalls.size)
        assertEquals("c-1", sender.sentCalls[0].first)
        assertEquals(SmsSyncStatus.ATTEMPTED, first.contactStatuses.single().status)
        assertEquals(1, sync.syncedBatches.size)
        assertEquals(SmsSyncStatus.ATTEMPTED, sync.syncedBatches[0].single().status)

        // Second run for same incident must not resend or sync duplicate SMS
        val second = coordinator.dispatchForActiveIncident(
            incidentId = "inc-1",
            citizenName = "Riya",
            latitude = 12.97,
            longitude = 77.59,
            contacts = contacts,
        )
        assertEquals(1, sender.sentCalls.size)
        assertTrue(second.contactStatuses.isEmpty())
    }

    @Test
    fun deniedPermissionAndMissingSimFailGracefullyWithoutSendingSms() {
        val deniedSender = FakeSmsSenderGateway(permissionGranted = false, simReady = true)
        val deniedSync = FakeSmsSyncGateway()
        val deniedCoordinator = SmsFallbackCoordinator(
            senderGateway = deniedSender,
            syncGateway = deniedSync,
            historyStore = InMemorySmsHistoryStore(),
            nowIsoProvider = { "2026-12-25T11:40:00Z" },
        )

        val deniedRes = deniedCoordinator.dispatchForActiveIncident(
            incidentId = "inc-denied",
            citizenName = "Riya",
            latitude = null,
            longitude = null,
            contacts = listOf(contact("c-1", "Mom", "+919876543211", priority = 1)),
        )
        assertEquals(0, deniedSender.sentCalls.size)
        assertEquals("SMS fallback unavailable: SMS permission denied.", deniedRes.availabilityNote)
        assertEquals(SmsSyncStatus.FAILED, deniedRes.contactStatuses.single().status)
        assertEquals(SmsSyncStatus.FAILED, deniedSync.syncedBatches.single().single().status)

        val noSimSender = FakeSmsSenderGateway(permissionGranted = true, simReady = false)
        val noSimSync = FakeSmsSyncGateway()
        val noSimCoordinator = SmsFallbackCoordinator(
            senderGateway = noSimSender,
            syncGateway = noSimSync,
            historyStore = InMemorySmsHistoryStore(),
            nowIsoProvider = { "2026-12-25T11:40:00Z" },
        )
        val noSimRes = noSimCoordinator.dispatchForActiveIncident(
            incidentId = "inc-nosim",
            citizenName = "Riya",
            latitude = null,
            longitude = null,
            contacts = listOf(contact("c-2", "Dad", "+919876543212", priority = 1)),
        )
        assertEquals(0, noSimSender.sentCalls.size)
        assertEquals("SMS fallback unavailable: no active SIM card detected.", noSimRes.availabilityNote)
        assertEquals(SmsSyncStatus.FAILED, noSimRes.contactStatuses.single().status)
    }

    @Test
    fun invalidPhoneAndSmsExceptionDoNotBlockOtherContacts() {
        val sender = FakeSmsSenderGateway(
            sendHandler = { _, contactId, _, _ ->
                if (contactId == "c-err") SmsSendSubmissionResult.Failed("Radio off") else SmsSendSubmissionResult.Submitted
            },
        )
        val sync = FakeSmsSyncGateway()
        val coordinator = SmsFallbackCoordinator(
            senderGateway = sender,
            syncGateway = sync,
            historyStore = InMemorySmsHistoryStore(),
            nowIsoProvider = { "2026-12-25T11:40:00Z" },
        )

        val summary = coordinator.dispatchForActiveIncident(
            incidentId = "inc-mix",
            citizenName = "Riya",
            latitude = 12.97,
            longitude = 77.59,
            contacts = listOf(
                contact("c-bad-num", "Bad", "not-a-phone", priority = 1),
                contact("c-err", "Err", "+919876543211", priority = 2),
                contact("c-ok", "Ok", "+919876543212", priority = 3),
            ),
        )

        assertEquals(2, sender.sentCalls.size)
        assertEquals(3, summary.contactStatuses.size)
        assertEquals(SmsSyncStatus.FAILED, summary.contactStatuses.first { it.contactId == "c-bad-num" }.status)
        assertEquals(SmsSyncStatus.FAILED, summary.contactStatuses.first { it.contactId == "c-err" }.status)
        assertEquals(SmsSyncStatus.ATTEMPTED, summary.contactStatuses.first { it.contactId == "c-ok" }.status)
    }

    @Test
    fun deliveryStatusMappingAndMultipartTrackerDistinguishSentFromDelivered() {
        val (sentStatus, sentErr) = SmsStatusMapper.mapSentResult(SmsStatusMapper.RESULT_OK)
        assertEquals(SmsSyncStatus.SENT, sentStatus)
        assertNull(sentErr)

        val (failedStatus, failedErr) = SmsStatusMapper.mapSentResult(SmsStatusMapper.RESULT_ERROR_NO_SERVICE)
        assertEquals(SmsSyncStatus.FAILED, failedStatus)
        assertNotNull(failedErr)

        assertEquals(SmsSyncStatus.DELIVERED, SmsStatusMapper.mapDeliveryResult(SmsStatusMapper.RESULT_OK))
        assertNull(SmsStatusMapper.mapDeliveryResult(SmsStatusMapper.RESULT_ERROR_GENERIC_FAILURE))

        val tracker = SmsPartTracker()
        assertNull(tracker.recordSentPart("inc-1", "c-1", partIndex = 0, partCount = 2, resultCode = SmsStatusMapper.RESULT_OK))
        val allSent = tracker.recordSentPart("inc-1", "c-1", partIndex = 1, partCount = 2, resultCode = SmsStatusMapper.RESULT_OK)
        assertEquals(SmsSyncStatus.SENT, allSent?.first)

        assertNull(tracker.recordDeliveredPart("inc-1", "c-1", partIndex = 0, partCount = 2, resultCode = SmsStatusMapper.RESULT_OK))
        assertEquals(
            SmsSyncStatus.DELIVERED,
            tracker.recordDeliveredPart("inc-1", "c-1", partIndex = 1, partCount = 2, resultCode = SmsStatusMapper.RESULT_OK),
        )
    }

    @Test
    fun repositorySyncsExactContractToSyncSmsDeliveryEdgeFunction() {
        var capturedPath: String? = null
        var capturedToken: String? = null
        var capturedBody: String? = null

        val transport = object : SupabaseRestTransport {
            override fun request(
                method: String,
                pathWithQuery: String,
                accessToken: String,
                jsonBody: String?,
                extraHeaders: Map<String, String>,
            ): RestResponse {
                capturedPath = pathWithQuery
                capturedToken = accessToken
                capturedBody = jsonBody
                return RestResponse(200, """{"synced":[{"idempotency_key":"sms:inc-1:c-1","status":"sent"}]}""")
            }
        }

        val repo = SmsFallbackRepository(
            supabaseUrl = "https://example.supabase.co",
            supabaseAnonKey = "anon-key",
            transport = transport,
            accessTokenProvider = { "user-jwt" },
        )

        val res = repo.syncDeliveries(
            listOf(
                SmsDeliveryReportItem(
                    incidentId = "inc-1",
                    emergencyContactId = "c-1",
                    status = SmsSyncStatus.SENT,
                    sentAt = "2026-12-25T11:40:05Z",
                ),
            ),
        )

        assertTrue(res is SmsSyncResult.Synced)
        assertEquals(1, (res as SmsSyncResult.Synced).syncedCount)
        assertEquals("/functions/v1/sync-sms-delivery", capturedPath)
        assertEquals("user-jwt", capturedToken)

        val json = JSONObject(capturedBody!!)
        val arr = json.getJSONArray("deliveries")
        assertEquals(1, arr.length())
        val item = arr.getJSONObject(0)
        assertEquals("inc-1", item.getString("incident_id"))
        assertEquals("c-1", item.getString("emergency_contact_id"))
        assertEquals("sent", item.getString("status"))
        assertEquals("2026-12-25T11:40:05Z", item.getString("sent_at"))
    }
}
