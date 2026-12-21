package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * J4 no-silent-text-failure pin (proposed test 2 in the lead hunt): a late
 * FAILED/status callback for an untracked message id updates 0 rows in
 * `VoipMessageRepository.updateStatus`. That dropped update must leave a
 * category log instead of vanishing silently (the send failure it carried
 * is otherwise nowhere recorded).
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
    fun lateMessageStateCallbackForUnknownIdIsNotDroppedSilently() {
        val window = updateStatusWindow()
        assertTrue(
            "updateStatus must capture the affected-row count from the update",
            window.contains("val updated = dbHelper.writableDatabase.update(")
        )
        val zeroCheck = window.indexOf("updated == 0")
        assertTrue(
            "updateStatus must branch on a zero-row update (untracked id)",
            zeroCheck >= 0
        )
        val afterCheck = window.substring(zeroCheck)
        assertTrue(
            "a zero-row status update must log the dropped-update category",
            afterCheck.contains("Log.w(") &&
                afterCheck.contains("category=unknown_message")
        )
    }
}
