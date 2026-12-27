package com.safemesh.app.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject

data class PersistedSafeTimerState(
    val timerId: String,
    val status: SafeTimerStatus,
    val expiresAt: String,
    val pinWindowExpiresAt: String? = null,
    val serverClockOffsetMs: Long = 0L,
    val pendingAction: SafeTimerPendingAction? = null,
)

/**
 * Persists only non-sensitive Safe Timer scheduling & reconciliation metadata.
 * Never persists PINs, passwords, JWTs, or user/incident PII.
 */
interface SafeTimerStateStore {
    fun saveTimerState(state: PersistedSafeTimerState)
    fun getTimerState(): PersistedSafeTimerState?
    fun updatePendingAction(pendingAction: SafeTimerPendingAction?)
    fun clearTimerState()
}

class SharedPrefsSafeTimerStateStore(
    context: Context,
) : SafeTimerStateStore {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun saveTimerState(state: PersistedSafeTimerState) {
        val timerId = state.timerId.trim()
        val expiresAt = state.expiresAt.trim()
        if (timerId.isEmpty() || expiresAt.isEmpty()) return

        val payload = JSONObject().apply {
            put(KEY_TIMER_ID, timerId)
            put(KEY_STATUS, state.status.wireValue)
            put(KEY_EXPIRES_AT, expiresAt)
            if (!state.pinWindowExpiresAt.isNullOrBlank()) {
                put(KEY_PIN_WINDOW_EXPIRES_AT, state.pinWindowExpiresAt.trim())
            }
            put(KEY_SERVER_CLOCK_OFFSET_MS, state.serverClockOffsetMs)
            if (state.pendingAction != null) {
                put(KEY_PENDING_ACTION, state.pendingAction.wireValue)
            }
        }.toString()

        prefs.edit().putString(KEY_TIMER_STATE_JSON, payload).apply()
    }

    override fun getTimerState(): PersistedSafeTimerState? {
        val raw = prefs.getString(KEY_TIMER_STATE_JSON, null)?.trim().orEmpty()
        if (raw.isEmpty()) return null

        return runCatching {
            val obj = JSONObject(raw)
            val timerId = obj.optString(KEY_TIMER_ID, "").trim()
            val status = SafeTimerStatus.fromWire(obj.optString(KEY_STATUS, ""))
            val expiresAt = obj.optString(KEY_EXPIRES_AT, "").trim()
            if (timerId.isEmpty() || status == null || expiresAt.isEmpty()) {
                null
            } else {
                PersistedSafeTimerState(
                    timerId = timerId,
                    status = status,
                    expiresAt = expiresAt,
                    pinWindowExpiresAt = obj.optString(KEY_PIN_WINDOW_EXPIRES_AT, "")
                        .trim()
                        .takeIf { it.isNotEmpty() },
                    serverClockOffsetMs = obj.optLong(KEY_SERVER_CLOCK_OFFSET_MS, 0L),
                    pendingAction = SafeTimerPendingAction.fromWire(
                        obj.optString(KEY_PENDING_ACTION, ""),
                    ),
                )
            }
        }.getOrNull()
    }

    override fun updatePendingAction(pendingAction: SafeTimerPendingAction?) {
        val current = getTimerState() ?: return
        saveTimerState(current.copy(pendingAction = pendingAction))
    }

    override fun clearTimerState() {
        prefs.edit().remove(KEY_TIMER_STATE_JSON).apply()
    }

    private companion object {
        const val PREFS_NAME = "safemesh_safe_timer_state"
        const val KEY_TIMER_STATE_JSON = "timer_state"
        const val KEY_TIMER_ID = "timer_id"
        const val KEY_STATUS = "status"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_PIN_WINDOW_EXPIRES_AT = "pin_window_expires_at"
        const val KEY_SERVER_CLOCK_OFFSET_MS = "server_clock_offset_ms"
        const val KEY_PENDING_ACTION = "pending_action"
    }
}
