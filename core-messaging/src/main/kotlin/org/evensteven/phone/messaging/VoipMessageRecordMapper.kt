package org.evensteven.phone.messaging

import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport

/**
 * Pure mapping between persisted voip_messages rows and [VoipMessage] domain values.
 * Android-free: operates only on plain maps and model types so storage policy can be
 * tested without a device or SQLite/ContentValues/Cursor types.
 *
 * Fail-closed policy for row values that cannot be interpreted:
 * - transport: an absent or unknown transport name makes [fromRecord] return
 *   null (the same failure channel as a missing required field). Guessing
 *   [VoipMessageTransport.SIP_SIMPLE] could route a later resend through the
 *   wrong transport, so the row is dropped instead.
 * - status: an absent or unknown status name maps to
 *   [VoipMessageStatus.UNKNOWN], never [VoipMessageStatus.RECEIVED]. Status
 *   uncertainty has an explicit safe representation: the message stays
 *   readable, while UNKNOWN never enables a verbatim retry (the Messages UI
 *   offers retry for FAILED and REJECTED).
 * - direction: unchanged legacy default INCOMING (incoming messages never
 *   show retry), kept as-is by this slice.
 */
object VoipMessageRecordMapper {

    const val COL_ID = "id"
    const val COL_THREAD_KEY = "thread_key"
    const val COL_ACCOUNT_ID = "account_id"
    const val COL_REMOTE_ADDRESS = "remote_address"
    const val COL_REMOTE_DISPLAY_NAME = "remote_display_name"
    const val COL_BODY = "body"
    const val COL_DIRECTION = "direction"
    const val COL_STATUS = "status"
    const val COL_TRANSPORT = "transport"
    const val COL_TIMESTAMP_MS = "timestamp_ms"
    const val COL_IS_READ = "is_read"
    const val COL_ERROR_DETAIL = "error_detail"

    fun toRecord(message: VoipMessage): Map<String, Any?> = linkedMapOf(
        COL_ID to message.id,
        COL_THREAD_KEY to message.threadKey,
        COL_ACCOUNT_ID to message.accountId,
        COL_REMOTE_ADDRESS to message.remoteAddress,
        COL_REMOTE_DISPLAY_NAME to message.remoteDisplayName,
        COL_BODY to message.body,
        COL_DIRECTION to message.direction.name,
        COL_STATUS to message.status.name,
        COL_TRANSPORT to message.transport.name,
        COL_TIMESTAMP_MS to message.timestampMs,
        COL_IS_READ to if (message.isRead) 1 else 0,
        COL_ERROR_DETAIL to message.errorDetail
    )

    fun fromRecord(values: Map<String, Any?>): VoipMessage? {
        return try {
            val id = values[COL_ID] as? String ?: return null
            val threadKey = values[COL_THREAD_KEY] as? String ?: return null
            val accountId = values[COL_ACCOUNT_ID] as? String ?: return null
            val remoteAddress = values[COL_REMOTE_ADDRESS] as? String ?: return null
            val remoteDisplayName = values[COL_REMOTE_DISPLAY_NAME] as? String ?: return null
            val body = values[COL_BODY] as? String ?: return null
            val timestampMs = (values[COL_TIMESTAMP_MS] as? Number)?.toLong() ?: return null

            val direction = (values[COL_DIRECTION] as? String)?.let {
                runCatching { VoipMessageDirection.valueOf(it) }.getOrNull()
            } ?: VoipMessageDirection.INCOMING

            val status = (values[COL_STATUS] as? String)?.let {
                runCatching { VoipMessageStatus.valueOf(it) }.getOrNull()
            } ?: VoipMessageStatus.UNKNOWN

            val transport = (values[COL_TRANSPORT] as? String)?.let {
                runCatching { VoipMessageTransport.valueOf(it) }.getOrNull()
            } ?: return null

            val isRead = when (val raw = values[COL_IS_READ]) {
                is Boolean -> raw
                is Number -> raw.toInt() != 0
                else -> false
            }

            val errorDetail = (values[COL_ERROR_DETAIL] as? String).orEmpty()

            VoipMessage(
                id = id,
                threadKey = threadKey,
                accountId = accountId,
                remoteAddress = remoteAddress,
                remoteDisplayName = remoteDisplayName,
                body = body,
                direction = direction,
                status = status,
                transport = transport,
                timestampMs = timestampMs,
                isRead = isRead,
                errorDetail = errorDetail
            )
        } catch (_: Throwable) {
            null
        }
    }
}
