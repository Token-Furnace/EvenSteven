package org.evensteven.phone.telecom

/** Title/body pair for the cellular call notification (issue #29/#30). */
internal data class CellularNotificationIdentity(
    val title: String,
    val body: String,
)

/**
 * Pure title/body for the cellular notification, over already-gated snapshot
 * values. Title is the remote name, falling back to the number and finally
 * to [unknownLabel] so a restricted/absent identity never renders blank.
 * Body keeps the legacy `SIM (<line>) • <number>` form only while a number
 * is actually shown; with no shown number the bullet and number are omitted
 * entirely, so a restricted number cannot leak through the body.
 */
internal fun cellularNotificationIdentity(
    remoteName: String,
    remoteNumber: String,
    lineLabel: String,
    unknownLabel: String,
): CellularNotificationIdentity {
    val title = remoteName.ifBlank { remoteNumber }.ifBlank { unknownLabel }
    val body = if (remoteNumber.isNotBlank()) {
        "SIM ($lineLabel) • $remoteNumber"
    } else {
        "SIM ($lineLabel)"
    }
    return CellularNotificationIdentity(title = title, body = body)
}
