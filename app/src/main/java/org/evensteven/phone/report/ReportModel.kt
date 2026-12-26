package org.evensteven.phone.report

/**
 * Issue #828: the sanitized crash record kept in app-private
 * storage after an uncaught exception. Allowlist-only: nothing here is
 * copied from exception messages or raw traces beyond the fields below.
 */
data class CrashRecord(
    val buildVersion: String,
    val buildCode: Int,
    val apiLevel: Int,
    val errorClassSimpleName: String,
    val errorClassPackage: String,
    /** Stack lines without any message text, see [StackLines]. */
    val frames: List<String>,
    val timestampMs: Long,
    /** Crash-loop counter: crashes seen in the last hour, including this one. */
    val crashLoopCounter: Int,
)

/** A problem report saved on this phone. It is not sent from here. */
data class ReportDraft(
    val id: String,
    val createdAtMs: Long,
    val description: String = "",
    val steps: String = "",
    val expected: String = "",
)

/**
 * #851 Telemetry 2: one call that was stopped during a call, for the report's
 * stopped-calls section. The number is masked before it is printed; only the
 * stored end reason travels with it.
 */
data class StoppedCall(val number: String, val reason: String)
