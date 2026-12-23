package org.evensteven.phone.eventlog

/** What the key material on this device allows. */
enum class EventLogKeyState {
    /** No wrapped key and no database: genuinely the first launch. */
    FIRST_RUN,

    /** Wrapped key exists and unwraps: open the database normally. */
    READY,

    /** Key material is gone/corrupt but data (or a wrapped blob) exists. */
    QUARANTINED,
}

/**
 * Pure key-loss decision, kept Android-free so it is unit-tested.
 *
 * The rule (Steve's #851 decision): never a silent reset. A blob that does
 * not unwrap, or a database with no wrapped key, is QUARANTINED - the caller
 * sets the old files aside and refuses writes until an explicit
 * `resetQuarantined()`. Only "nothing wrapped AND nothing stored" is a first
 * run.
 *
 * [quarantineMarked] is the durable marker a previous launch recorded. It
 * wins over every other input: after an open failure the key can still
 * unwrap, so without the marker the next launch would look READY and start
 * fresh beside the set-aside files (#865 review finding; the messages store
 * uses the same rule).
 */
object KeyDecision {
    fun decide(
        blobExists: Boolean,
        unwrapSucceeded: Boolean,
        databaseExists: Boolean,
        quarantineMarked: Boolean = false,
    ): EventLogKeyState = when {
        quarantineMarked -> EventLogKeyState.QUARANTINED
        blobExists && unwrapSucceeded -> EventLogKeyState.READY
        blobExists -> EventLogKeyState.QUARANTINED
        databaseExists -> EventLogKeyState.QUARANTINED
        else -> EventLogKeyState.FIRST_RUN
    }
}
