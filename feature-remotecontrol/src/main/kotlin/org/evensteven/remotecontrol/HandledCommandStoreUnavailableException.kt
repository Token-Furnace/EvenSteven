package org.evensteven.remotecontrol

/**
 * Thrown by a [HandledCommandStore] when the persisted handled-command ledger is
 * corrupt or unreadable (#854 fail-closed seam).
 *
 * Contract: `loadRecords` throws this (or a subtype) instead of returning a
 * degraded/empty ledger whenever it cannot prove the persisted ledger is intact:
 * parse failure, IO error other than a missing file (ENOENT raced deletion), or
 * any unexpected read failure. A missing or truly empty (0-byte) ledger file is
 * a legitimate boot state and returns an empty list instead. The guard catches
 * this type at seed time and refuses accepts until the store is repaired and the
 * process restarts; it never treats an unreadable ledger as "empty, proceed".
 */
class HandledCommandStoreUnavailableException(
    message: String? = null,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
