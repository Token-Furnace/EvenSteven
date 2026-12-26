package org.evensteven.phone.eventlog.messages

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * #609 merged-order sequence for one conversation last-message identity
 * (`source` = transport family, `source_id` = last message id).
 *
 * Same shape as the legacy `merged_conv_seq` table: `seq` is
 * INTEGER PRIMARY KEY AUTOINCREMENT, so SQLite never reuses a value and
 * assignment order alone defines the merged order; a pruned key can never
 * resurrect an old seq for a different conversation. `UNIQUE(source,
 * source_id)` makes repeated publication idempotent.
 */
@Entity(
    tableName = "merged_conv_seq",
    indices = [Index(value = ["source", "source_id"], unique = true)],
)
data class ConversationSeqRow(
    @PrimaryKey(autoGenerate = true)
    @ColumnInfo(name = "seq")
    val seq: Long = 0,

    @ColumnInfo(name = "source")
    val source: String,

    @ColumnInfo(name = "source_id")
    val sourceId: String,
)
