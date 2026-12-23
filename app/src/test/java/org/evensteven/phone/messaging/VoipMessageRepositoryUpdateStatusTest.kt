package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4/NETLOSS-5 no-silent-text-failure pin: a late FAILED/status callback for a
 * message id whose row has not been inserted yet (the engine can beat the
 * coordinator's insert) must not vanish. It is held in memory and applied
 * when the row arrives, with a category log while held.
 *
 * Source pin (repo precedent: EngineSwitchSynchronizationTest) because
 * `VoipMessageRepository` is an Android SQLite adapter with no host-JVM
 * harness in this module.
 */
class VoipMessageRepositoryUpdateStatusTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt")
    ).first { it.exists() }.readText()

    private fun updateStatusWindow(): String {
        val start = source.indexOf("override fun updateStatus(")
        assertTrue("missing updateStatus override", start >= 0)
        val end = source.indexOf("override fun markThreadRead", start)
        assertTrue("missing markThreadRead after updateStatus", end > start)
        return source.substring(start, end)
    }

    @Test
    fun lateMessageStateCallbackForUnknownIdIsHeldForTheInsert() {
        val window = updateStatusWindow()
        assertTrue(
            "a status for an untracked id must be held for the row insert",
            window.contains("pendingStatusUpdates.putIfAbsent(messageId, status to errorDetail)")
        )
        assertTrue(
            "the held update must log the unknown-message category",
            window.contains("category=unknown_message")
        )
        val insert = source.substringAfter("private fun insertOrReplace(")
            .substringBefore("private fun toContentValues(")
        assertTrue(
            "the row insert must consume the held status",
            insert.contains("pendingStatusUpdates.remove(msg.id)")
        )
        assertTrue(
            "the held status must be applied after the insert",
            insert.contains("updateStatus(msg.id, held.first, held.second)")
        )
    }
}
