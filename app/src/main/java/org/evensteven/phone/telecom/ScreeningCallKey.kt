package org.evensteven.phone.telecom

import android.telecom.Call

/**
 * Stable identity of one Telecom call for the exactly-once respond gate.
 *
 * The public `Call.Details` surface exposes no stable call id, so identity is
 * the handle plus the call's creation time: simultaneous calls from the same
 * number differ in creation time, and a duplicate delivery of the same call
 * repeats both fields. A missing handle is named "unknown" rather than left
 * empty so the key is never blank.
 */
internal fun screeningCallKey(handle: String?, creationTimeMillis: Long): String =
    "${handle ?: "unknown"}@$creationTimeMillis"

internal fun Call.Details.screeningCallKey(): String =
    screeningCallKey(handle = handle?.toString(), creationTimeMillis = creationTimeMillis)
