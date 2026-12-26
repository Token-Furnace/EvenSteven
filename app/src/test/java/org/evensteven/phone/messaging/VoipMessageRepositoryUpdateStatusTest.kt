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
 * `VoipMessageRepository` is an Android adapter with no host-JVM harness in
 * this module.
 */
class VoipMessageRepositoryUpdateStatusTest {

    private val source: String = listOf(
        File("src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt"),
        File("app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt")
    ).first { it.exists() }.readText()

    /** The body of one function, bounded by the next top-level member. */
    private fun functionWindow(signature: String, until: String): String {
        val start = source.indexOf(signature)
        assertTrue("missing $signature", start >= 0)
        val end = source.indexOf(until, start + signature.length)
        assertTrue("missing $until after $signature", end > start)
        return source.substring(start + signature.length, end)
    }

    @Test
    fun lateMessageStateCallbackForUnknownIdIsHeldForTheInsert() {
        val window = functionWindow("override fun updateStatus(", "override fun markThreadRead")
        assertTrue(
            "a status for an untracked id must be held for the row insert",
            window.contains("pendingStatusUpdates.putIfAbsent(messageId, status to errorDetail)")
        )
        assertTrue(
            "the held update must log the unknown-message category",
            window.contains("category=unknown_message")
        )
        val insert = functionWindow("private fun insertOrReplace(", "companion object")
        assertTrue(
            "the row insert must consume the held status",
            insert.contains("pendingStatusUpdates.remove(msg.id)")
        )
        assertTrue(
            "the held status must be applied after the insert",
            insert.contains("updateStatus(msg.id, held.first, held.second)")
        )
    }

    @Test
    fun aRefusalWithoutWordsKeepsTheStoredWords() {
        val window = functionWindow("private fun applyStatus(", "private fun nextStatusUpdate(")
        assertTrue(window.contains("detailToStore(next.first, next.second, row.errorDetail)"))
    }
}
