package org.evensteven.phone.messaging

import org.evensteven.phone.eventlog.messages.VoipMessageRow
import org.evensteven.phone.messaging.VoipMessageRecordMapper as Mapper
import org.evensteven.phone.model.VoipMessage

/**
 * Pure bridge between the domain [VoipMessage] and its encrypted-storage row.
 *
 * It deliberately delegates every interpretation to the existing
 * [VoipMessageRecordMapper] instead of duplicating its fail-closed policy:
 * toRow goes through `toRecord`, fromRow goes back through `fromRecord`. An
 * unknown transport still drops the row (null), an unknown status still maps
 * to UNKNOWN, and `is_read` still accepts both the INTEGER 0/1 shape and a
 * Boolean.
 */
object VoipMessageRowMapper {

    fun toRow(message: VoipMessage): VoipMessageRow {
        val record = Mapper.toRecord(message)
        return VoipMessageRow(
            id = record.getValue(Mapper.COL_ID) as String,
            threadKey = record.getValue(Mapper.COL_THREAD_KEY) as String,
            accountId = record.getValue(Mapper.COL_ACCOUNT_ID) as String,
            remoteAddress = record.getValue(Mapper.COL_REMOTE_ADDRESS) as String,
            remoteDisplayName = record.getValue(Mapper.COL_REMOTE_DISPLAY_NAME) as String,
            body = record.getValue(Mapper.COL_BODY) as String,
            direction = record.getValue(Mapper.COL_DIRECTION) as String,
            status = record.getValue(Mapper.COL_STATUS) as String,
            transport = record.getValue(Mapper.COL_TRANSPORT) as String,
            timestampMs = record.getValue(Mapper.COL_TIMESTAMP_MS) as Long,
            isRead = (record[Mapper.COL_IS_READ] as? Number)?.toInt() ?: 0,
            errorDetail = (record[Mapper.COL_ERROR_DETAIL] as? String).orEmpty(),
        )
    }

    fun fromRow(row: VoipMessageRow): VoipMessage? = Mapper.fromRecord(
        linkedMapOf(
            Mapper.COL_ID to row.id,
            Mapper.COL_THREAD_KEY to row.threadKey,
            Mapper.COL_ACCOUNT_ID to row.accountId,
            Mapper.COL_REMOTE_ADDRESS to row.remoteAddress,
            Mapper.COL_REMOTE_DISPLAY_NAME to row.remoteDisplayName,
            Mapper.COL_BODY to row.body,
            Mapper.COL_DIRECTION to row.direction,
            Mapper.COL_STATUS to row.status,
            Mapper.COL_TRANSPORT to row.transport,
            Mapper.COL_TIMESTAMP_MS to row.timestampMs,
            Mapper.COL_IS_READ to row.isRead,
            Mapper.COL_ERROR_DETAIL to row.errorDetail,
        )
    )
}
