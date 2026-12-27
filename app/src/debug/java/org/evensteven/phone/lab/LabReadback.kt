package org.evensteven.phone.lab

/**
 * #1321 readback binding: successful and failed aggregate runs both bind
 * their readback file to the caller-provided non-sensitive run id, and a
 * reader must require exact matching success (`run_id=<runId> success=true `
 * prefix) before counting anything - a failed or stale same-token readback
 * carries `success=false` and never matches. Pure, so it runs under JVM tests.
 */
object LabReadback {

    /** File-safe token for a caller-provided run id; empty ids bind to unset. */
    fun token(runId: String): String =
        runId.ifEmpty { "unset" }.map { c -> if (c.isLetterOrDigit() || c == '.' || c == '-' || c == '_') c else '_' }
            .joinToString("")

    fun fileName(runId: String): String = "lab_recents_agg_${token(runId)}.txt"

    fun successLine(runId: String, payload: String): String =
        "run_id=$runId success=true $payload"

    fun failureLine(runId: String): String =
        "run_id=$runId success=false reason=error"

    /** Exact matching success: the bound file's line must start with the run id and success=true. */
    fun exactSuccess(content: String?, runId: String): Boolean =
        content?.lineSequence()?.firstOrNull()?.startsWith("run_id=$runId success=true ") == true

    /** Exact matching failure marker for the same run id. */
    fun exactFailure(content: String?, runId: String): Boolean =
        content?.lineSequence()?.firstOrNull()?.startsWith("run_id=$runId success=false") == true
}