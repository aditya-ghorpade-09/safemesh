package com.safemesh.app.sms

import android.content.Context
import android.content.SharedPreferences
import com.safemesh.app.BuildConfig
import com.safemesh.app.data.DeviceStateStore
import com.safemesh.app.data.HttpSupabaseRestTransport
import com.safemesh.app.data.SupabaseAuthRepository
import com.safemesh.app.data.SupabaseRestTransport
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

sealed class SmsSyncResult {
    data class Synced(val syncedCount: Int) : SmsSyncResult()
    data class Failed(val message: String) : SmsSyncResult()
}

interface SmsDeliverySyncGateway {
    fun syncDeliveries(deliveries: List<SmsDeliveryReportItem>): SmsSyncResult
    fun fetchExistingSmsContactIds(incidentId: String): Set<String>
}

interface SmsDispatchHistoryStore {
    fun tryClaim(incidentId: String, contactId: String): Boolean
    fun isClaimed(incidentId: String, contactId: String): Boolean
    fun clearAll()
}

/**
 * Persists claimed `(incidentId, emergencyContactId)` pairs locally so duplicate SOS retries,
 * Activity recreations, or screen resumes never dispatch duplicate SIM SMS for the same contact.
 * Stores only UUID pairs (never phone numbers, PINs, or tokens).
 */
class SharedPrefsSmsDispatchHistoryStore(
    context: Context,
) : SmsDispatchHistoryStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()

    override fun tryClaim(incidentId: String, contactId: String): Boolean = synchronized(lock) {
        val key = "${incidentId.trim()}:${contactId.trim()}"
        if (key == ":") return false
        val current = prefs.getStringSet(KEY_CLAIMED_PAIRS, emptySet())?.toMutableSet() ?: mutableSetOf()
        if (!current.add(key)) {
            return false
        }
        // Bound stored history so SharedPreferences never grows without limit.
        val trimmed = if (current.size > MAX_STORED_ENTRIES) {
            current.toList().takeLast(MAX_STORED_ENTRIES).toSet()
        } else {
            current
        }
        prefs.edit().putStringSet(KEY_CLAIMED_PAIRS, trimmed).apply()
        true
    }

    override fun isClaimed(incidentId: String, contactId: String): Boolean = synchronized(lock) {
        val key = "${incidentId.trim()}:${contactId.trim()}"
        prefs.getStringSet(KEY_CLAIMED_PAIRS, emptySet())?.contains(key) == true
    }

    override fun clearAll() = synchronized(lock) {
        prefs.edit().remove(KEY_CLAIMED_PAIRS).apply()
    }

    private companion object {
        const val PREFS_NAME = "safemesh_sms_dispatch_history"
        const val KEY_CLAIMED_PAIRS = "claimed_incident_contact_pairs"
        const val MAX_STORED_ENTRIES = 100
    }
}

/**
 * Client for SafeMesh's `sync-sms-delivery` Edge Function (`POST /functions/v1/sync-sms-delivery`)
 * and owner-scoped `notification_deliveries` deduplication reads.
 */
class SmsFallbackRepository(
    private val supabaseUrl: String,
    private val supabaseAnonKey: String,
    private val transport: SupabaseRestTransport = HttpSupabaseRestTransport(supabaseUrl, supabaseAnonKey),
    private val accessTokenProvider: () -> String?,
) : SmsDeliverySyncGateway {

    override fun syncDeliveries(deliveries: List<SmsDeliveryReportItem>): SmsSyncResult {
        if (deliveries.isEmpty()) return SmsSyncResult.Synced(0)
        if (supabaseUrl.isBlank() || supabaseAnonKey.isBlank()) {
            return SmsSyncResult.Failed("Supabase configuration missing.")
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) {
            return SmsSyncResult.Failed("Authentication required to sync SMS delivery status.")
        }

        val itemsArray = JSONArray()
        for (item in deliveries) {
            val incId = item.incidentId.trim()
            val contactId = item.emergencyContactId.trim()
            if (incId.isEmpty() || contactId.isEmpty()) continue

            val obj = JSONObject().apply {
                put("incident_id", incId)
                put("emergency_contact_id", contactId)
                put("status", item.status.wireValue)
                if (!item.attemptedAt.isNullOrBlank()) {
                    put("attempted_at", item.attemptedAt)
                }
                if (!item.sentAt.isNullOrBlank()) {
                    put("sent_at", item.sentAt)
                }
                if (!item.deliveredAt.isNullOrBlank()) {
                    put("delivered_at", item.deliveredAt)
                }
                if (item.errorMessage != null) {
                    put("error_message", item.errorMessage)
                }
            }
            itemsArray.put(obj)
        }

        if (itemsArray.length() == 0) {
            return SmsSyncResult.Synced(0)
        }

        val payload = JSONObject().apply {
            put("deliveries", itemsArray)
        }

        val res = runCatching {
            transport.request(
                method = "POST",
                pathWithQuery = "/functions/v1/sync-sms-delivery",
                accessToken = token,
                jsonBody = payload.toString(),
            )
        }.getOrElse {
            return SmsSyncResult.Failed("Network error while syncing SMS delivery status.")
        }

        if (res.statusCode !in 200..299) {
            val parsedErr = runCatching { JSONObject(res.body).optString("error", "") }
                .getOrNull()
                ?.trim()
                .orEmpty()
            return SmsSyncResult.Failed(
                parsedErr.ifEmpty { "SMS delivery sync failed (HTTP ${res.statusCode})." },
            )
        }

        val syncedCount = runCatching {
            JSONObject(res.body).optJSONArray("synced")?.length() ?: itemsArray.length()
        }.getOrDefault(itemsArray.length())

        return SmsSyncResult.Synced(syncedCount)
    }

    override fun fetchExistingSmsContactIds(incidentId: String): Set<String> {
        val trimmedId = incidentId.trim()
        if (trimmedId.isEmpty() || supabaseUrl.isBlank() || supabaseAnonKey.isBlank()) {
            return emptySet()
        }
        val token = accessTokenProvider()?.trim().orEmpty()
        if (token.isEmpty()) return emptySet()

        val encodedId = URLEncoder.encode(trimmedId, StandardCharsets.UTF_8.name())
        val res = runCatching {
            transport.request(
                method = "GET",
                pathWithQuery = "/rest/v1/notification_deliveries?select=emergency_contact_id,status&incident_id=eq.$encodedId&channel=eq.sms",
                accessToken = token,
            )
        }.getOrNull() ?: return emptySet()

        if (res.statusCode !in 200..299) return emptySet()
        val arr = runCatching { JSONArray(res.body) }.getOrNull() ?: return emptySet()
        return buildSet {
            for (i in 0 until arr.length()) {
                val id = arr.optJSONObject(i)
                    ?.optString("emergency_contact_id", "")
                    ?.trim()
                    .orEmpty()
                if (id.isNotEmpty()) add(id)
            }
        }
    }

    companion object {
        fun create(authRepository: SupabaseAuthRepository, stateStore: DeviceStateStore): SmsFallbackRepository =
            SmsFallbackRepository(
                supabaseUrl = BuildConfig.SUPABASE_URL,
                supabaseAnonKey = BuildConfig.SUPABASE_ANON_KEY,
                accessTokenProvider = { authRepository.getFreshAccessToken() },
            )
    }
}
