package com.safemesh.app.data

import com.safemesh.app.BuildConfig
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

data class CitizenProfile(
    val id: String,
    val fullName: String,
    val phoneNumber: String? = null,
    val avatarUrl: String? = null,
    val emergencyNotes: String? = null,
    val isGuardianModeEnabled: Boolean = false,
    val guardianAvailability: String = "unavailable",
    val hasSafetyPin: Boolean = false,
    val pinUpdatedAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

data class EmergencyContact(
    val id: String,
    val userId: String,
    val name: String,
    val phoneNumber: String,
    val relationship: String? = null,
    val priorityOrder: Int,
    val notifyViaSms: Boolean = true,
    val notifyViaPush: Boolean = false,
    val linkedProfileId: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

sealed class ProfileLoadResult {
    data class Loaded(val profile: CitizenProfile) : ProfileLoadResult()
    data class Failed(val message: String) : ProfileLoadResult()
}

sealed class ProfileSaveResult {
    data class Saved(val profile: CitizenProfile, val message: String) : ProfileSaveResult()
    data class Failed(val message: String) : ProfileSaveResult()
}

sealed class ContactsLoadResult {
    data class Loaded(val contacts: List<EmergencyContact>) : ContactsLoadResult()
    data class Failed(val message: String) : ContactsLoadResult()
}

sealed class ContactMutationResult {
    data class Saved(
        val contact: EmergencyContact,
        val contacts: List<EmergencyContact>,
        val message: String,
    ) : ContactMutationResult()

    data class Deleted(
        val contacts: List<EmergencyContact>,
        val message: String,
    ) : ContactMutationResult()

    data class Reordered(
        val contacts: List<EmergencyContact>,
        val message: String,
    ) : ContactMutationResult()

    data class Failed(val message: String) : ContactMutationResult()
}

object PhoneNormalizer {
    private val CANONICAL_PHONE_REGEX = Regex("^\\+?[0-9]{7,15}$")
    private val STRIP_FORMATTING_REGEX = Regex("[\\s\\-()]+")

    /**
     * Strips whitespace, hyphens, and parentheses while retaining an optional leading `+`.
     * Returns null when the phone string is not a valid 7..15 digit canonical number.
     */
    fun normalizeOrNull(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val stripped = trimmed.replace(STRIP_FORMATTING_REGEX, "")
        return if (CANONICAL_PHONE_REGEX.matches(stripped)) stripped else null
    }
}

/**
 * Authenticated repository for own `safe_profiles` reads, citizen-editable `profiles` updates,
 * and `emergency_contacts` CRUD + atomic `reorder_emergency_contacts` RPCs under RLS.
 */
class ProfileContactsRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
    private val userIdProvider: () -> String?,
) {
    fun fetchOwnProfile(): ProfileLoadResult {
        if (isConfigMissing()) {
            return ProfileLoadResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ProfileLoadResult.Failed("Session unavailable. Please sign in again.")
        }

        val encodedId = urlEncode(userId)
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/safe_profiles?select=$SAFE_PROFILE_SELECT&id=eq.$encodedId&limit=1",
                accessToken = token,
            )
        }.getOrElse {
            return ProfileLoadResult.Failed("Network error while loading profile.")
        }

        if (res.statusCode == 401) {
            return ProfileLoadResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return ProfileLoadResult.Failed(parseRestError(res, "Unable to load profile."))
        }

        val rows = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return ProfileLoadResult.Failed("Invalid profile response from server.")
        if (rows.length() == 0) {
            return ProfileLoadResult.Failed("Profile not found for current user.")
        }

        val parsed = parseProfile(rows.optJSONObject(0))
            ?: return ProfileLoadResult.Failed("Profile record missing required fields.")
        return ProfileLoadResult.Loaded(parsed)
    }

    fun updateOwnProfile(
        fullName: String,
        phoneNumber: String,
        emergencyNotes: String,
    ): ProfileSaveResult {
        val trimmedName = fullName.trim()
        if (trimmedName.isEmpty()) {
            return ProfileSaveResult.Failed("Full name is required.")
        }

        val trimmedPhone = phoneNumber.trim()
        val normalizedPhone: String? = if (trimmedPhone.isEmpty()) {
            null
        } else {
            PhoneNormalizer.normalizeOrNull(trimmedPhone)
                ?: return ProfileSaveResult.Failed(
                    "Enter a valid phone number (7 to 15 digits, optional leading +).",
                )
        }

        val trimmedNotes = emergencyNotes.trim().takeIf { it.isNotEmpty() }

        if (isConfigMissing()) {
            return ProfileSaveResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ProfileSaveResult.Failed("Session expired. Please sign in again.")
        }

        val payload = JSONObject().apply {
            put("full_name", trimmedName)
            put("phone_number", normalizedPhone ?: JSONObject.NULL)
            put("emergency_notes", trimmedNotes ?: JSONObject.NULL)
        }

        val encodedId = urlEncode(userId)
        val res = runCatching {
            transport.request(
                method = "PATCH",
                pathWithQuery = "/rest/v1/profiles?id=eq.$encodedId&select=$SAFE_PROFILE_SELECT",
                accessToken = token,
                jsonBody = payload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )
        }.getOrElse {
            return ProfileSaveResult.Failed("Network error while updating profile.")
        }

        if (res.statusCode == 401) {
            return ProfileSaveResult.Failed("Session expired. Please sign in again.")
        }
        if (isUniqueConflict(res)) {
            return ProfileSaveResult.Failed("That phone number is already registered to another account.")
        }
        if (res.statusCode !in 200..299) {
            return ProfileSaveResult.Failed(parseRestError(res, "Unable to update profile."))
        }

        val rows = runCatching { JSONArray(res.body) }.getOrNull()
        val updated = rows?.takeIf { it.length() > 0 }?.let { parseProfile(it.optJSONObject(0)) }
            ?: return ProfileSaveResult.Failed("Profile updated, but response could not be parsed.")
        return ProfileSaveResult.Saved(updated, "Profile updated successfully.")
    }

    fun listEmergencyContacts(): ContactsLoadResult {
        if (isConfigMissing()) {
            return ContactsLoadResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ContactsLoadResult.Failed("Session unavailable. Please sign in again.")
        }

        val encodedId = urlEncode(userId)
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/emergency_contacts?select=$CONTACT_SELECT&user_id=eq.$encodedId&order=priority_order.asc,created_at.asc",
                accessToken = token,
            )
        }.getOrElse {
            return ContactsLoadResult.Failed("Network error while loading emergency contacts.")
        }

        if (res.statusCode == 401) {
            return ContactsLoadResult.Failed("Session expired. Please sign in again.")
        }
        if (res.statusCode !in 200..299) {
            return ContactsLoadResult.Failed(parseRestError(res, "Unable to load emergency contacts."))
        }

        val arr = runCatching { JSONArray(res.body) }.getOrNull()
            ?: return ContactsLoadResult.Failed("Invalid emergency contacts response.")

        val list = buildList {
            for (i in 0 until arr.length()) {
                parseContact(arr.optJSONObject(i))?.let { add(it) }
            }
        }
        return ContactsLoadResult.Loaded(list)
    }

    fun createEmergencyContact(
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean = true,
        notifyViaPush: Boolean = false,
        existingContacts: List<EmergencyContact>,
    ): ContactMutationResult {
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            return ContactMutationResult.Failed("Contact name is required.")
        }
        val normalizedPhone = PhoneNormalizer.normalizeOrNull(phoneNumber)
            ?: return ContactMutationResult.Failed(
                "Enter a valid phone number (7 to 15 digits, optional leading +).",
            )

        if (existingContacts.size >= MAX_CONTACTS) {
            return ContactMutationResult.Failed("Maximum of 5 emergency contacts reached.")
        }

        if (hasDuplicatePhone(existingContacts, normalizedPhone, excludeContactId = null)) {
            return ContactMutationResult.Failed(
                "An emergency contact with this phone number already exists.",
            )
        }

        val nextPriority = (1..MAX_CONTACTS).firstOrNull { slot ->
            existingContacts.none { it.priorityOrder == slot }
        } ?: return ContactMutationResult.Failed("Maximum of 5 emergency contacts reached.")

        if (isConfigMissing()) {
            return ContactMutationResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }

        val trimmedRel = relationship.trim().takeIf { it.isNotEmpty() }
        val payload = JSONObject().apply {
            put("user_id", userId)
            put("name", trimmedName)
            put("phone_number", normalizedPhone)
            put("relationship", trimmedRel ?: JSONObject.NULL)
            put("priority_order", nextPriority)
            put("notify_via_sms", notifyViaSms)
            put("notify_via_push", notifyViaPush)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/emergency_contacts",
                accessToken = token,
                jsonBody = payload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )
        }.getOrElse {
            return ContactMutationResult.Failed("Network error while adding emergency contact.")
        }

        if (res.statusCode == 401) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }
        if (isUniqueConflict(res)) {
            return ContactMutationResult.Failed(
                "This phone number or priority slot is already used in your emergency contacts.",
            )
        }
        if (res.statusCode == 400 && isMaxContactsError(res)) {
            return ContactMutationResult.Failed("Maximum of 5 emergency contacts allowed per account.")
        }
        if (res.statusCode !in 200..299) {
            return ContactMutationResult.Failed(parseRestError(res, "Unable to add emergency contact."))
        }

        val created = runCatching { JSONArray(res.body) }.getOrNull()
            ?.takeIf { it.length() > 0 }
            ?.let { parseContact(it.optJSONObject(0)) }
            ?: return ContactMutationResult.Failed("Contact added, but server returned an invalid record.")

        return when (val refreshed = listEmergencyContacts()) {
            is ContactsLoadResult.Loaded -> ContactMutationResult.Saved(
                contact = created,
                contacts = refreshed.contacts,
                message = "Emergency contact added.",
            )
            is ContactsLoadResult.Failed -> ContactMutationResult.Saved(
                contact = created,
                contacts = (existingContacts + created).sortedBy { it.priorityOrder },
                message = "Emergency contact added.",
            )
        }
    }

    fun updateEmergencyContact(
        contactId: String,
        name: String,
        phoneNumber: String,
        relationship: String,
        notifyViaSms: Boolean,
        notifyViaPush: Boolean,
        existingContacts: List<EmergencyContact>,
    ): ContactMutationResult {
        val trimmedId = contactId.trim()
        if (trimmedId.isEmpty()) {
            return ContactMutationResult.Failed("Valid contact ID is required.")
        }
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            return ContactMutationResult.Failed("Contact name is required.")
        }
        val normalizedPhone = PhoneNormalizer.normalizeOrNull(phoneNumber)
            ?: return ContactMutationResult.Failed(
                "Enter a valid phone number (7 to 15 digits, optional leading +).",
            )

        if (hasDuplicatePhone(existingContacts, normalizedPhone, excludeContactId = trimmedId)) {
            return ContactMutationResult.Failed(
                "Another emergency contact already uses this phone number.",
            )
        }

        if (isConfigMissing()) {
            return ContactMutationResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }

        val trimmedRel = relationship.trim().takeIf { it.isNotEmpty() }
        // Omit user_id and linked_profile_id to preserve ownership and any server-linked profile.
        val payload = JSONObject().apply {
            put("name", trimmedName)
            put("phone_number", normalizedPhone)
            put("relationship", trimmedRel ?: JSONObject.NULL)
            put("notify_via_sms", notifyViaSms)
            put("notify_via_push", notifyViaPush)
        }

        val res = runCatching {
            transport.request(
                method = "PATCH",
                pathWithQuery = "/rest/v1/emergency_contacts?id=eq.${urlEncode(trimmedId)}&user_id=eq.${urlEncode(userId)}",
                accessToken = token,
                jsonBody = payload.toString(),
                extraHeaders = mapOf("Prefer" to "return=representation"),
            )
        }.getOrElse {
            return ContactMutationResult.Failed("Network error while updating emergency contact.")
        }

        if (res.statusCode == 401) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }
        if (isUniqueConflict(res)) {
            return ContactMutationResult.Failed("Another emergency contact already uses this phone number.")
        }
        if (res.statusCode !in 200..299) {
            return ContactMutationResult.Failed(parseRestError(res, "Unable to update emergency contact."))
        }

        val updated = runCatching { JSONArray(res.body) }.getOrNull()
            ?.takeIf { it.length() > 0 }
            ?.let { parseContact(it.optJSONObject(0)) }
            ?: return ContactMutationResult.Failed("Contact not found or could not be updated.")

        return when (val refreshed = listEmergencyContacts()) {
            is ContactsLoadResult.Loaded -> ContactMutationResult.Saved(
                contact = updated,
                contacts = refreshed.contacts,
                message = "Emergency contact updated.",
            )
            is ContactsLoadResult.Failed -> ContactMutationResult.Saved(
                contact = updated,
                contacts = existingContacts.map { if (it.id == updated.id) updated else it },
                message = "Emergency contact updated.",
            )
        }
    }

    fun deleteEmergencyContact(
        contactId: String,
        currentOrderedContacts: List<EmergencyContact>,
    ): ContactMutationResult {
        val trimmedId = contactId.trim()
        if (trimmedId.isEmpty()) {
            return ContactMutationResult.Failed("Valid contact ID is required.")
        }
        if (isConfigMissing()) {
            return ContactMutationResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        val userId = userIdProvider()?.trim().orEmpty()
        if (token.isEmpty() || userId.isEmpty()) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }

        val deleteRes = runCatching {
            transport.request(
                method = "DELETE",
                pathWithQuery = "/rest/v1/emergency_contacts?id=eq.${urlEncode(trimmedId)}&user_id=eq.${urlEncode(userId)}",
                accessToken = token,
            )
        }.getOrElse {
            return ContactMutationResult.Failed("Network error while deleting emergency contact.")
        }

        if (deleteRes.statusCode == 401) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }
        if (deleteRes.statusCode !in 200..299) {
            return ContactMutationResult.Failed(parseRestError(deleteRes, "Unable to delete emergency contact."))
        }

        // Fetch authoritative remaining contacts before deciding whether priority compaction is needed.
        val afterDelete = when (val loaded = listEmergencyContacts()) {
            is ContactsLoadResult.Loaded -> loaded.contacts
            is ContactsLoadResult.Failed -> currentOrderedContacts.filter { it.id != trimmedId }
        }

        val remainingIds = afterDelete.map { it.id }
        if (remainingIds.isEmpty()) {
            // Never call reorder_emergency_contacts with an empty array.
            return ContactMutationResult.Deleted(
                contacts = emptyList(),
                message = "Emergency contact deleted.",
            )
        }

        val needsCompaction = afterDelete.withIndex().any { (idx, contact) ->
            contact.priorityOrder != idx + 1
        }
        if (!needsCompaction) {
            return ContactMutationResult.Deleted(
                contacts = afterDelete,
                message = "Emergency contact deleted.",
            )
        }

        val reorderRes = callReorderRpc(remainingIds, token)
        if (reorderRes != null) {
            return ContactMutationResult.Failed(
                "Contact deleted, but priority compaction failed: $reorderRes",
            )
        }

        return when (val refreshed = listEmergencyContacts()) {
            is ContactsLoadResult.Loaded -> ContactMutationResult.Deleted(
                contacts = refreshed.contacts,
                message = "Emergency contact deleted.",
            )
            is ContactsLoadResult.Failed -> ContactMutationResult.Failed(
                "Contact deleted, but failed refreshing contact list: ${refreshed.message}",
            )
        }
    }

    fun reorderEmergencyContacts(orderedContactIds: List<String>): ContactMutationResult {
        val cleanedIds = orderedContactIds.map { it.trim() }.filter { it.isNotEmpty() }
        if (cleanedIds.isEmpty()) {
            return ContactMutationResult.Failed("At least one contact is required to reorder.")
        }
        if (cleanedIds.toSet().size != cleanedIds.size) {
            return ContactMutationResult.Failed("Duplicate contact IDs cannot be reordered.")
        }
        if (isConfigMissing()) {
            return ContactMutationResult.Failed("Supabase configuration missing in android/local.properties.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return ContactMutationResult.Failed("Session expired. Please sign in again.")
        }

        val rpcError = callReorderRpc(cleanedIds, token)
        if (rpcError != null) {
            return ContactMutationResult.Failed(rpcError)
        }

        return when (val refreshed = listEmergencyContacts()) {
            is ContactsLoadResult.Loaded -> ContactMutationResult.Reordered(
                contacts = refreshed.contacts,
                message = "Contact priorities updated.",
            )
            is ContactsLoadResult.Failed -> ContactMutationResult.Failed(
                "Priority order saved, but failed refreshing contact list: ${refreshed.message}",
            )
        }
    }

    private fun callReorderRpc(orderedIds: List<String>, token: String): String? {
        val payload = JSONObject().apply {
            put("p_ordered_contact_ids", JSONArray(orderedIds))
        }
        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/rest/v1/rpc/reorder_emergency_contacts",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return "Network error while reordering emergency contacts."
        }

        if (res.statusCode == 401) {
            return "Session expired. Please sign in again."
        }
        if (res.statusCode !in 200..299) {
            return parseRestError(res, "Unable to reorder emergency contacts.")
        }
        return null
    }

    private fun hasDuplicatePhone(
        contacts: List<EmergencyContact>,
        normalizedPhone: String,
        excludeContactId: String?,
    ): Boolean = contacts.any { existing ->
        existing.id != excludeContactId &&
            (PhoneNormalizer.normalizeOrNull(existing.phoneNumber) ?: existing.phoneNumber.trim()) == normalizedPhone
    }

    private fun parseProfile(obj: JSONObject?): CitizenProfile? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        if (id.isEmpty()) return null
        return CitizenProfile(
            id = id,
            fullName = obj.optString("full_name", "").trim(),
            phoneNumber = obj.optStringOrNull("phone_number"),
            avatarUrl = obj.optStringOrNull("avatar_url"),
            emergencyNotes = obj.optStringOrNull("emergency_notes"),
            isGuardianModeEnabled = obj.optBoolean("is_guardian_mode_enabled", false),
            guardianAvailability = obj.optString("guardian_availability", "unavailable").trim()
                .ifEmpty { "unavailable" },
            hasSafetyPin = obj.optBoolean("has_safety_pin", false),
            pinUpdatedAt = obj.optStringOrNull("pin_updated_at"),
            createdAt = obj.optStringOrNull("created_at"),
            updatedAt = obj.optStringOrNull("updated_at"),
        )
    }

    private fun parseContact(obj: JSONObject?): EmergencyContact? {
        if (obj == null) return null
        val id = obj.optString("id", "").trim()
        val userId = obj.optString("user_id", "").trim()
        val name = obj.optString("name", "").trim()
        val phone = obj.optString("phone_number", "").trim()
        val priority = obj.optInt("priority_order", 0)
        if (id.isEmpty() || userId.isEmpty() || name.isEmpty() || phone.isEmpty() || priority !in 1..MAX_CONTACTS) {
            return null
        }
        return EmergencyContact(
            id = id,
            userId = userId,
            name = name,
            phoneNumber = phone,
            relationship = obj.optStringOrNull("relationship"),
            priorityOrder = priority,
            notifyViaSms = obj.optBoolean("notify_via_sms", true),
            notifyViaPush = obj.optBoolean("notify_via_push", false),
            linkedProfileId = obj.optStringOrNull("linked_profile_id"),
            createdAt = obj.optStringOrNull("created_at"),
            updatedAt = obj.optStringOrNull("updated_at"),
        )
    }

    private fun JSONObject.optStringOrNull(key: String): String? =
        if (!has(key) || isNull(key)) null else optString(key, "").trim().takeIf { it.isNotEmpty() }

    private fun isUniqueConflict(res: RestResponse): Boolean =
        res.statusCode == 409 || res.body.contains("23505")

    private fun isMaxContactsError(res: RestResponse): Boolean =
        res.body.contains("Maximum of 5", ignoreCase = true)

    private fun parseRestError(res: RestResponse, fallback: String): String {
        val parsed = runCatching { JSONObject(res.body) }.getOrNull()
        val msg = listOf("message", "error", "hint", "details")
            .firstNotNullOfOrNull { k ->
                parsed?.optString(k, "")?.trim()?.takeIf { it.isNotEmpty() }
            }
        return msg ?: "$fallback (HTTP ${res.statusCode})"
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8.name())

    private fun isConfigMissing(): Boolean =
        supabaseUrl.isBlank() || supabaseAnonKey.isBlank()

    companion object {
        const val MAX_CONTACTS = 5
        const val SAFE_PROFILE_SELECT =
            "id,full_name,phone_number,avatar_url,emergency_notes,is_guardian_mode_enabled,guardian_availability,has_safety_pin,pin_updated_at,created_at,updated_at"
        const val CONTACT_SELECT =
            "id,user_id,name,phone_number,relationship,priority_order,notify_via_sms,notify_via_push,linked_profile_id,created_at,updated_at"

        fun create(
            authRepository: SupabaseAuthRepository,
            stateStore: DeviceStateStore,
        ): ProfileContactsRepository = ProfileContactsRepository(
            supabaseUrl = BuildConfig.SUPABASE_URL,
            supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
            accessTokenProvider = { authRepository.getFreshAccessToken() },
            userIdProvider = { stateStore.getAuthSession()?.userId },
        )
    }
}
