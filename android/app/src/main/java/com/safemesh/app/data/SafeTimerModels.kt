package com.safemesh.app.data

import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField

enum class SafeTimerStatus(val wireValue: String) {
    ACTIVE("active"),
    EXPIRY_PENDING("expiry_pending"),
    CANCELLED("cancelled"),
    TRIGGERED("triggered");

    val isOpen: Boolean
        get() = this == ACTIVE || this == EXPIRY_PENDING

    companion object {
        fun fromWire(value: String?): SafeTimerStatus? {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

enum class SafeTimerPendingAction(val wireValue: String) {
    ENTER_EXPIRY_PENDING("enter_expiry_pending"),
    TRIGGER("trigger"),
    RECONCILE("reconcile");

    companion object {
        fun fromWire(value: String?): SafeTimerPendingAction? {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == normalized }
        }
    }
}

enum class SafeTimerErrorCode {
    UNAUTHENTICATED,
    MISSING_CONFIG,
    VALIDATION_ERROR,
    PIN_NOT_CONFIGURED,
    INCORRECT_PIN,
    RATE_LIMITED,
    NOT_FOUND,
    STATE_CONFLICT,
    NETWORK_ERROR,
    SERVER_ERROR,
}

data class SafeTimer(
    val id: String,
    val citizenId: String,
    val status: SafeTimerStatus,
    val durationSeconds: Int,
    val extensionCount: Int,
    val expiresAt: String,
    val pinWindowExpiresAt: String? = null,
    val lastKnownLatitude: Double? = null,
    val lastKnownLongitude: Double? = null,
    val lastKnownAccuracyMeters: Double? = null,
    val lastKnownRecordedAt: String? = null,
    val triggerReason: String? = null,
    val incidentId: String? = null,
    val conflictIncidentId: String? = null,
    val conflictRecordedAt: String? = null,
    val cancelledAt: String? = null,
    val triggeredAt: String? = null,
    val createdAt: String? = null,
    val updatedAt: String? = null,
)

data class SafeTimerIncidentConflict(
    val activeIncidentConflict: Boolean,
    val historicalIncidentConflict: Boolean,
    val conflictingIncidentId: String? = null,
    val conflictingIncidentStatus: String? = null,
    val conflictRecordedAt: String? = null,
) {
    val hasConflict: Boolean
        get() = activeIncidentConflict || historicalIncidentConflict
}

data class SafeTimerResponse(
    val action: String,
    val serverNow: String? = null,
    val serverClockOffsetMs: Long? = null,
    val timer: SafeTimer? = null,
    val incident: SosIncident? = null,
    val cancelled: Boolean = false,
    val triggered: Boolean = false,
    val enteredExpiryPending: Boolean = false,
    val pinValid: Boolean? = null,
    val duplicatePrevented: Boolean = false,
    val recovered: Boolean = false,
    val notifiedGuardianCount: Int = 0,
    val queuedPushCount: Int = 0,
    val conflict: SafeTimerIncidentConflict? = null,
) {
    val hasCreatedOrLinkedIncident: Boolean
        get() = incident != null
}

data class SafeTimerReconcileResult(
    val serverNow: String,
    val serverClockOffsetMs: Long,
    val recovered: Boolean,
    val conflict: SafeTimerIncidentConflict,
    val openTimer: SafeTimer? = null,
    val latestTimer: SafeTimer? = null,
    val activeIncident: SosIncident? = null,
)

data class SafeTimerError(
    val code: SafeTimerErrorCode,
    val message: String,
    val httpStatus: Int? = null,
    val remainingAttempts: Int? = null,
    val lockedUntil: String? = null,
    val serverNow: String? = null,
    val serverClockOffsetMs: Long? = null,
    val timer: SafeTimer? = null,
)

sealed class SafeTimerResult<out T> {
    data class Success<T>(val value: T) : SafeTimerResult<T>()
    data class Failure(val error: SafeTimerError) : SafeTimerResult<Nothing>()
}

sealed class SafeTimerPinPrerequisite {
    data object Ready : SafeTimerPinPrerequisite()
    data object PinNotConfigured : SafeTimerPinPrerequisite()
    data class CheckFailed(val message: String) : SafeTimerPinPrerequisite()
}

/**
 * Computes monotonic-friendly clock offsets between device wall clock and authoritative PostgreSQL `NOW()`.
 * Convention: `serverClockOffsetMs = serverNowEpochMs - localWallClockMs`.
 */
object SafeTimerClock {
    private val POSTGRES_SPACE_OFFSET_FORMATTER: DateTimeFormatter = DateTimeFormatterBuilder()
        .append(DateTimeFormatter.ISO_LOCAL_DATE)
        .appendLiteral(' ')
        .append(DateTimeFormatter.ISO_LOCAL_TIME)
        .appendOffset("+HH:MM", "+00")
        .toFormatter()

    fun parseIsoEpochMs(isoTimestamp: String?): Long? {
        val raw = isoTimestamp?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { OffsetDateTime.parse(raw).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
            ?: runCatching {
                val normalized = if (raw.matches(Regex("^\\d{4}-\\d{2}-\\d{2} .*[+-]\\d{2}$"))) {
                    "$raw:00"
                } else {
                    raw
                }
                OffsetDateTime.parse(normalized, POSTGRES_SPACE_OFFSET_FORMATTER).toInstant().toEpochMilli()
            }.getOrNull()
    }

    fun computeClockOffsetMs(serverNowIso: String?, localNowMs: Long): Long? {
        val serverMs = parseIsoEpochMs(serverNowIso) ?: return null
        return serverMs - localNowMs
    }

    fun estimatedServerNowMs(localNowMs: Long, serverClockOffsetMs: Long): Long =
        localNowMs + serverClockOffsetMs

    fun remainingMsUntilDeadline(
        deadlineIso: String?,
        localNowMs: Long,
        serverClockOffsetMs: Long,
    ): Long? {
        val deadlineMs = parseIsoEpochMs(deadlineIso) ?: return null
        val estimatedServerNow = estimatedServerNowMs(localNowMs, serverClockOffsetMs)
        return (deadlineMs - estimatedServerNow).coerceAtLeast(0L)
    }

    fun durationBetweenServerTimestampsMs(startIso: String?, endIso: String?): Long? {
        val startMs = parseIsoEpochMs(startIso) ?: return null
        val endMs = parseIsoEpochMs(endIso) ?: return null
        return (endMs - startMs).coerceAtLeast(0L)
    }
}
