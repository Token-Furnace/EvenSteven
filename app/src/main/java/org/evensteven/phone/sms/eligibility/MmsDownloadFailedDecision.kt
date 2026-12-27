package org.evensteven.phone.sms.eligibility

import org.evensteven.phone.R

/**
 * Row-type answer for the pending-download failure decision, read before the
 * cursor is closed (production reads it inside [android.database.Cursor.use]).
 */
internal data class DownloadFailedRowType(val movedToFirst: Boolean, val mType: Int)

/**
 * Provider/UI answers the download-failure decision needs. Production
 * ([MmsLive.notifyDownloadFailed]) builds it from the real [android.content.Context];
 * tests inject fakes here so the decision runs on the host JVM.
 */
internal interface DownloadFailedEnv {
    /** m_type answer for the pending row; null when the query has no cursor; throws to simulate a resolver crash. */
    fun queryRowType(row: Long): DownloadFailedRowType?
    /** Persist the failure mark on the row; returns the provider update count; throws to simulate a failed store. */
    fun markFailed(row: Long, permanent: Boolean): Int
    /** Rows whose failure is not news for the owner (our own silent retries). */
    fun quietRows(): Set<Long>
    /** The conversation sender of the row; null when unknown. */
    fun sender(row: Long): String?
    /** Owner-visible failure wording for [resId]. */
    fun failureText(resId: Int): String
    /** Post the owner-visible failure alert. */
    fun alert(sub: Int, from: String, body: String)
}

/**
 * The production decision behind [MmsLive.notifyDownloadFailed]: only a valid,
 * persisted pending row alerts exactly once; an invalid row, a missing row, a
 * resolver crash or a store that returns 0 / throws stays quiet and never alerts.
 * Returns true when the alert was posted, false when the row is invalid/missing.
 */
internal fun notifyDownloadFailedDecision(row: Long, sub: Int, permanent: Boolean = false, env: DownloadFailedEnv): Boolean {
    // Only process if the row is a valid pending row (row >= 0 and m_type=130)
    if (row < 0) return false
    val isValid = runCatching {
        val q = env.queryRowType(row)
        if (q == null) false
        else if (!q.movedToFirst || q.mType != 130) false
        else env.markFailed(row, permanent) > 0
    }.getOrDefault(false)
    if (!isValid) return false
    if (row in env.quietRows()) return false
    val from = env.sender(row) ?: MmsRules.UNKNOWN_SENDER
    val body = env.failureText(if (permanent) R.string.messages_mms_picture_unavailable else R.string.messages_mms_download_failed)
    env.alert(sub, from, body)
    return true
}
