package com.safemesh.app

import com.safemesh.app.data.ContactMutationResult
import com.safemesh.app.data.ContactsLoadResult
import com.safemesh.app.data.EmergencyContact
import com.safemesh.app.data.PhoneNormalizer
import com.safemesh.app.data.ProfileContactsRepository
import com.safemesh.app.data.ProfileLoadResult
import com.safemesh.app.data.ProfileSaveResult
import com.safemesh.app.data.RestResponse
import com.safemesh.app.data.SupabaseRestTransport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private class FakeProfileContactsTransport : SupabaseRestTransport {
    val requests = mutableListOf<Triple<String, String, String?>>()
    val extraHeadersList = mutableListOf<Map<String, String>>()
    val queue = ArrayDeque<(method: String, path: String, token: String, body: String?) -> RestResponse>()

    override fun request(
        method: String,
        pathWithQuery: String,
        accessToken: String,
        jsonBody: String?,
        extraHeaders: Map<String, String>,
    ): RestResponse {
        requests.add(Triple(method, pathWithQuery, jsonBody))
        extraHeadersList.add(extraHeaders)
        val handler = queue.removeFirstOrNull()
            ?: error("No handler queued for $method $pathWithQuery")
        return handler(method, pathWithQuery, accessToken, jsonBody)
    }
}

class ProfileContactsRepositoryTest {

    private fun contactJson(
        id: String,
        name: String,
        phone: String,
        priority: Int,
        relationship: String? = null,
        notifySms: Boolean = true,
        notifyPush: Boolean = false,
        linkedProfileId: String? = null,
    ): JSONObject = JSONObject().apply {
        put("id", id)
        put("user_id", "user-1")
        put("name", name)
        put("phone_number", phone)
        put("relationship", relationship ?: JSONObject.NULL)
        put("priority_order", priority)
        put("notify_via_sms", notifySms)
        put("notify_via_push", notifyPush)
        put("linked_profile_id", linkedProfileId ?: JSONObject.NULL)
    }

    @Test
    fun profileReadAndUpdateUseSafeColumnsNullClearedPhoneAndHandle409() {
        val transport = FakeProfileContactsTransport()
        val repo = ProfileContactsRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "user-1" },
        )

        // 1. Profile read requests only safe_profiles safe columns
        transport.queue.addLast { method, path, token, _ ->
            assertEquals("GET", method)
            assertEquals("jwt-1", token)
            assertTrue(path.startsWith("/rest/v1/safe_profiles"))
            assertFalse(path.contains("safety_pin_hash"))
            assertTrue(path.contains("select=${ProfileContactsRepository.SAFE_PROFILE_SELECT}"))
            RestResponse(
                200,
                """[{"id":"user-1","full_name":"Alice Citizen","phone_number":"+919876543210","emergency_notes":"Type O+","has_safety_pin":true}]""",
            )
        }
        val loaded = repo.fetchOwnProfile()
        assertTrue(loaded is ProfileLoadResult.Loaded)
        assertEquals("Alice Citizen", (loaded as ProfileLoadResult.Loaded).profile.fullName)

        // 2. Blank phone & notes send JSON null (not ""), only the 3 editable fields, Prefer: return=representation
        transport.queue.addLast { method, path, _, body ->
            assertEquals("PATCH", method)
            assertTrue(path.startsWith("/rest/v1/profiles?id=eq.user-1"))
            val json = JSONObject(body!!)
            assertEquals(setOf("full_name", "phone_number", "emergency_notes"), json.keys().asSequence().toSet())
            assertEquals("Alice Updated", json.getString("full_name"))
            assertTrue(json.isNull("phone_number"))
            assertTrue(json.isNull("emergency_notes"))
            RestResponse(
                200,
                """[{"id":"user-1","full_name":"Alice Updated","phone_number":null,"emergency_notes":null,"has_safety_pin":true}]""",
            )
        }
        val saved = repo.updateOwnProfile("  Alice Updated  ", "   ", "   ")
        assertTrue(saved is ProfileSaveResult.Saved)
        assertEquals("return=representation", transport.extraHeadersList.last()["Prefer"])
        assertNull((saved as ProfileSaveResult.Saved).profile.phoneNumber)

        // 3. HTTP 409 / 23505 phone conflict handled cleanly
        transport.queue.addLast { _, _, _, _ ->
            RestResponse(409, """{"code":"23505","message":"duplicate key value violates unique constraint"}""")
        }
        val conflict = repo.updateOwnProfile("Alice Updated", "+91 98765-43210", "")
        assertTrue(conflict is ProfileSaveResult.Failed)
        assertTrue((conflict as ProfileSaveResult.Failed).message.contains("already registered", ignoreCase = true))
    }

    @Test
    fun contactCreateFindsLowestFreePriorityNormalizesPhoneValidatesDuplicatesAndMax5() {
        assertEquals("+919876543210", PhoneNormalizer.normalizeOrNull(" +91 (987) 654-3210 "))
        assertNull(PhoneNormalizer.normalizeOrNull("12345"))
        assertNull(PhoneNormalizer.normalizeOrNull("abc9876543"))

        val transport = FakeProfileContactsTransport()
        val repo = ProfileContactsRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "user-1" },
        )

        val existingWithGap = listOf(
            EmergencyContact("c1", "user-1", "Mom", "+919111111111", "Mother", priorityOrder = 1),
            EmergencyContact("c3", "user-1", "Bob", "+919333333333", "Friend", priorityOrder = 3),
        )

        // 1. Local duplicate normalized phone rejected before network
        val dupPhone = repo.createEmergencyContact(
            name = "Duplicate Bob",
            phoneNumber = "+91 93333-33333",
            relationship = "Friend",
            existingContacts = existingWithGap,
        )
        assertTrue(dupPhone is ContactMutationResult.Failed)
        assertTrue(transport.requests.isEmpty())

        // 2. Create picks lowest free priority slot (2), defaults notify_via_sms=true & notify_via_push=false, omits linked_profile_id
        transport.queue.addLast { method, path, _, body ->
            assertEquals("POST", method)
            assertEquals("/rest/v1/emergency_contacts", path)
            val json = JSONObject(body!!)
            assertEquals(2, json.getInt("priority_order"))
            assertEquals("+919222222222", json.getString("phone_number"))
            assertTrue(json.getBoolean("notify_via_sms"))
            assertFalse(json.getBoolean("notify_via_push"))
            assertFalse(json.has("linked_profile_id"))
            RestResponse(201, JSONArray().put(contactJson("c2", "Sister", "+919222222222", 2, "Sibling")).toString())
        }
        transport.queue.addLast { method, _, _, _ ->
            assertEquals("GET", method)
            RestResponse(
                200,
                JSONArray()
                    .put(contactJson("c1", "Mom", "+919111111111", 1, "Mother"))
                    .put(contactJson("c2", "Sister", "+919222222222", 2, "Sibling"))
                    .put(contactJson("c3", "Bob", "+919333333333", 3, "Friend"))
                    .toString(),
            )
        }
        val created = repo.createEmergencyContact(
            name = "Sister",
            phoneNumber = "+91 92222-22222",
            relationship = "Sibling",
            existingContacts = existingWithGap,
        )
        assertTrue(created is ContactMutationResult.Saved)
        assertEquals(3, (created as ContactMutationResult.Saved).contacts.size)

        // 3. Max 5 contacts enforced locally and when server rejects concurrently with 400
        val fiveContacts = (1..5).map { idx ->
            EmergencyContact("c$idx", "user-1", "C$idx", "+91900000000$idx", priorityOrder = idx)
        }
        val blockedAt5 = repo.createEmergencyContact("Sixth", "+919000000006", "", existingContacts = fiveContacts)
        assertTrue(blockedAt5 is ContactMutationResult.Failed)

        transport.queue.addLast { _, _, _, _ ->
            RestResponse(400, """{"message":"Maximum of 5 emergency contacts allowed per citizen"}""")
        }
        val serverMaxErr = repo.createEmergencyContact(
            name = "Concurrent Fifth",
            phoneNumber = "+919000000099",
            relationship = "",
            existingContacts = existingWithGap,
        )
        assertTrue(serverMaxErr is ContactMutationResult.Failed)
        assertTrue((serverMaxErr as ContactMutationResult.Failed).message.contains("5"))
    }

    @Test
    fun updatePreservesLinkedProfileAndDeleteCompactsOrSkipsEmptyReorderRpc() {
        val transport = FakeProfileContactsTransport()
        val repo = ProfileContactsRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "user-1" },
        )

        val current = listOf(
            EmergencyContact("c1", "user-1", "Mom", "+919111111111", "Mother", 1, linkedProfileId = "linked-u2"),
            EmergencyContact("c2", "user-1", "Friend", "+919222222222", "Friend", 2),
        )

        // 1. Update does not include linked_profile_id or user_id
        transport.queue.addLast { method, path, _, body ->
            assertEquals("PATCH", method)
            assertTrue(path.contains("id=eq.c1&user_id=eq.user-1"))
            val json = JSONObject(body!!)
            assertFalse(json.has("linked_profile_id"))
            assertFalse(json.has("user_id"))
            assertEquals("+919111111112", json.getString("phone_number"))
            RestResponse(
                200,
                JSONArray().put(contactJson("c1", "Mom", "+919111111112", 1, "Mother", linkedProfileId = "linked-u2")).toString(),
            )
        }
        transport.queue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONArray()
                    .put(contactJson("c1", "Mom", "+919111111112", 1, "Mother", linkedProfileId = "linked-u2"))
                    .put(contactJson("c2", "Friend", "+919222222222", 2, "Friend"))
                    .toString(),
            )
        }
        val updated = repo.updateEmergencyContact(
            contactId = "c1",
            name = "Mom",
            phoneNumber = "+919111111112",
            relationship = "Mother",
            notifyViaSms = true,
            notifyViaPush = true,
            existingContacts = current,
        )
        assertTrue(updated is ContactMutationResult.Saved)
        assertEquals("linked-u2", (updated as ContactMutationResult.Saved).contact.linkedProfileId)

        // 2. Delete c1 leaves c2 at priority 2 -> calls reorder_emergency_contacts with ["c2"]
        transport.queue.addLast { method, path, _, _ ->
            assertEquals("DELETE", method)
            assertTrue(path.contains("id=eq.c1&user_id=eq.user-1"))
            RestResponse(204, "")
        }
        transport.queue.addLast { method, _, _, _ ->
            assertEquals("GET", method)
            RestResponse(200, JSONArray().put(contactJson("c2", "Friend", "+919222222222", 2, "Friend")).toString())
        }
        transport.queue.addLast { method, path, _, body ->
            assertEquals("POST", method)
            assertEquals("/rest/v1/rpc/reorder_emergency_contacts", path)
            val arr = JSONObject(body!!).getJSONArray("p_ordered_contact_ids")
            assertEquals(1, arr.length())
            assertEquals("c2", arr.getString(0))
            RestResponse(200, "true")
        }
        transport.queue.addLast { _, _, _, _ ->
            RestResponse(200, JSONArray().put(contactJson("c2", "Friend", "+919222222222", 1, "Friend")).toString())
        }
        val deletedFirst = repo.deleteEmergencyContact("c1", current)
        assertTrue(deletedFirst is ContactMutationResult.Deleted)
        assertEquals(1, (deletedFirst as ContactMutationResult.Deleted).contacts.single().priorityOrder)

        // 3. Delete last remaining contact c2 -> NEVER calls reorder_emergency_contacts with []
        val requestsBeforeLastDelete = transport.requests.size
        transport.queue.addLast { method, _, _, _ ->
            assertEquals("DELETE", method)
            RestResponse(204, "")
        }
        transport.queue.addLast { method, _, _, _ ->
            assertEquals("GET", method)
            RestResponse(200, "[]")
        }
        val deletedLast = repo.deleteEmergencyContact("c2", deletedFirst.contacts)
        assertTrue(deletedLast is ContactMutationResult.Deleted)
        assertTrue((deletedLast as ContactMutationResult.Deleted).contacts.isEmpty())
        val addedPaths = transport.requests.drop(requestsBeforeLastDelete).map { it.second }
        assertFalse(addedPaths.any { it.contains("reorder_emergency_contacts") })
    }

    @Test
    fun listAndExplicitReorderRpcRejectEmptyAndPropagateFailures() {
        val transport = FakeProfileContactsTransport()
        val repo = ProfileContactsRepository(
            supabaseUrl = "https://jpksbnhikcpyyqmrhbys.supabase.co",
            supabaseAnonKey = "anon",
            transport = transport,
            accessTokenProvider = { "jwt-1" },
            userIdProvider = { "user-1" },
        )

        // List preserves server priority ordering
        transport.queue.addLast { method, path, _, _ ->
            assertEquals("GET", method)
            assertTrue(path.contains("order=priority_order.asc,created_at.asc"))
            RestResponse(
                200,
                JSONArray()
                    .put(contactJson("c1", "First", "+919111111111", 1))
                    .put(contactJson("c2", "Second", "+919222222222", 2))
                    .toString(),
            )
        }
        val listed = repo.listEmergencyContacts()
        assertTrue(listed is ContactsLoadResult.Loaded)
        assertEquals(listOf("c1", "c2"), (listed as ContactsLoadResult.Loaded).contacts.map { it.id })

        // Reorder with empty list rejected locally (never calls RPC)
        val emptyReorder = repo.reorderEmergencyContacts(emptyList())
        assertTrue(emptyReorder is ContactMutationResult.Failed)
        assertEquals(1, transport.requests.size)

        // Reorder sends all IDs and returns Failed on HTTP 400
        transport.queue.addLast { _, path, _, body ->
            assertEquals("/rest/v1/rpc/reorder_emergency_contacts", path)
            val arr = JSONObject(body!!).getJSONArray("p_ordered_contact_ids")
            assertEquals(listOf("c2", "c1"), listOf(arr.getString(0), arr.getString(1)))
            RestResponse(400, """{"message":"Ordered ID list must include all existing emergency contacts"}""")
        }
        val rpcFail = repo.reorderEmergencyContacts(listOf("c2", "c1"))
        assertTrue(rpcFail is ContactMutationResult.Failed)
        assertTrue((rpcFail as ContactMutationResult.Failed).message.contains("all existing", ignoreCase = true))

        // Successful reorder refreshes ordered contacts
        transport.queue.addLast { _, _, _, _ -> RestResponse(200, "true") }
        transport.queue.addLast { _, _, _, _ ->
            RestResponse(
                200,
                JSONArray()
                    .put(contactJson("c2", "Second", "+919222222222", 1))
                    .put(contactJson("c1", "First", "+919111111111", 2))
                    .toString(),
            )
        }
        val reordered = repo.reorderEmergencyContacts(listOf("c2", "c1"))
        assertTrue(reordered is ContactMutationResult.Reordered)
        assertEquals(listOf("c2", "c1"), (reordered as ContactMutationResult.Reordered).contacts.map { it.id })
    }
}
