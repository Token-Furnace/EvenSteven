package org.evensteven.phone.data

/**
 * Issue #828: sanitized process-exit death record (allowlist).
 *
 * Pure JVM shape shared by the :app reader and the sip-core event-log
 * consumer; no Android types, so reason->category mapping is unit-testable
 * here. Only these fields ever leave the module; trace streams, the system
 * description string, process name, pss/rss, uid/user handle and
 * processStateSummary bytes are explicitly NOT part of the record (see the
 * issue #828 allowlist).
 */
enum class UnexpectedExitCategory {
    CRASH,
    CRASH_NATIVE,
    ANR,
    LOW_MEMORY,
    SIGNALLED,
    EXCESSIVE_RESOURCE,
    INITIALIZATION_FAILURE,
    FREEZER,
    /** Known-but-ignored death: never prompt-worthy (log-only at most). */
    IGNORED,
}

data class UnexpectedExitRecord(
    val category: UnexpectedExitCategory,
    val timestampMs: Long,
    /** Signal number for SIGNALLED/CRASH_NATIVE, else 0. */
    val status: Int,
    val importance: Int,
    /** Stamped at READ time (current build), not necessarily at death. */
    val buildVersion: String,
    /** Stamped at READ time (current build), not necessarily at death. */
    val buildCode: Int,
    /** Stamped at READ time (current device), not necessarily at death. */
    val apiLevel: Int,
    /** Main thread stack lines of a freeze (class, method, file, line only). */
    val frames: List<String> = emptyList(),
)

/**
 * Reason int -> sanitized record mapping, plus the pure prompt-policy helpers.
 *
 * Constants are the verified ApplicationExitInfo reason values (API 30+);
 * the mapping itself takes raw ints so unknown/future reasons (and ints from
 * older devices) degrade to null instead of prompting by default.
 */
object UnexpectedExitMapping {

    const val REASON_UNKNOWN = 0
    const val REASON_EXIT_SELF = 1
    const val REASON_SIGNALLED = 2
    const val REASON_LOW_MEMORY = 3
    const val REASON_CRASH = 4
    const val REASON_CRASH_NATIVE = 5
    const val REASON_ANR = 6
    const val REASON_INITIALIZATION_FAILURE = 7
    const val REASON_PERMISSION_CHANGE = 8
    const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    const val REASON_USER_REQUESTED = 10
    const val REASON_USER_STOPPED = 11
    const val REASON_DEPENDENCY_DIED = 12
    const val REASON_OTHER = 13
    const val REASON_FREEZER = 14
    const val REASON_PACKAGE_STATE_CHANGE = 15
    const val REASON_PACKAGE_UPDATED = 16

    /**
     * Map one exit reason to its sanitized record, or null when the death is
     * not prompt-worthy (EXIT_SELF, USER_REQUESTED, PACKAGE_* updates,
     * PERMISSION_CHANGE, OTHER, UNKNOWN and any unrecognized int).
     */
    fun fromReason(
        reason: Int,
        timestampMs: Long,
        status: Int,
        importance: Int,
        buildVersion: String,
        buildCode: Int,
        apiLevel: Int,
    ): UnexpectedExitRecord? {
        val category = categoryFor(reason) ?: return null
        return UnexpectedExitRecord(
            category = category,
            timestampMs = timestampMs,
            // Signal-bearing deaths keep the raw signal number (SIGNALLED,
            // and CRASH_NATIVE whose status() carries the signal number per
            // device verification); every other prompt-worthy death stores 0 —
            // exit codes of non-prompt reasons never reach the record anyway.
            status = if (category == UnexpectedExitCategory.SIGNALLED ||
                category == UnexpectedExitCategory.CRASH_NATIVE
            ) status else 0,
            importance = importance,
            buildVersion = buildVersion,
            buildCode = buildCode,
            apiLevel = apiLevel,
        )
    }

    private fun categoryFor(reason: Int): UnexpectedExitCategory? = when (reason) {
        REASON_CRASH -> UnexpectedExitCategory.CRASH
        REASON_CRASH_NATIVE -> UnexpectedExitCategory.CRASH_NATIVE
        REASON_ANR -> UnexpectedExitCategory.ANR
        REASON_LOW_MEMORY -> UnexpectedExitCategory.LOW_MEMORY
        REASON_SIGNALLED -> UnexpectedExitCategory.SIGNALLED
        REASON_EXCESSIVE_RESOURCE_USAGE -> UnexpectedExitCategory.EXCESSIVE_RESOURCE
        REASON_INITIALIZATION_FAILURE -> UnexpectedExitCategory.INITIALIZATION_FAILURE
        REASON_FREEZER -> UnexpectedExitCategory.FREEZER
        // Everything else (incl. unknown ints) is not prompt-worthy.
        else -> null
    }

    /** Always the app's own failure. */
    private val FAILURES = setOf(
        UnexpectedExitCategory.CRASH,
        UnexpectedExitCategory.CRASH_NATIVE,
        UnexpectedExitCategory.ANR,
        UnexpectedExitCategory.INITIALIZATION_FAILURE,
    )

    /** ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE. */
    private const val IMPORTANCE_FOREGROUND_SERVICE = 125

    /**
     * Android ends background apps all the time to free memory. That is worth a
     * prompt only when the app was on screen or holding its calling service.
     */
    fun promptWorthy(record: UnexpectedExitRecord): Boolean = when (record.category) {
        in FAILURES -> true
        UnexpectedExitCategory.IGNORED -> false
        else -> record.importance <= IMPORTANCE_FOREGROUND_SERVICE
    }

    /** Prompt-worthy only, strictly newer than [watermarkMs], ascending by time. */
    fun unseen(
        records: List<UnexpectedExitRecord>,
        watermarkMs: Long,
    ): List<UnexpectedExitRecord> = records
        .filter { promptWorthy(it) && it.timestampMs > watermarkMs }
        .sortedBy { it.timestampMs }

    /**
     * JVM crash record and process-exit death describe the same death when
     * their timestamps land within [windowMs] (default 1 minute).
     */
    fun isSameDeath(
        jvmTimestampMs: Long?,
        exitTimestampMs: Long,
        windowMs: Long = 60_000L,
    ): Boolean {
        val jvm = jvmTimestampMs ?: return false
        return kotlin.math.abs(jvm - exitTimestampMs) <= windowMs
    }
}
