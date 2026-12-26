package org.evensteven.phone.data.backup

import org.evensteven.phone.data.backupCredentials
import org.evensteven.phone.data.mailboxTopicsIn
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class MailboxTopicsBackupTest {
    private fun written(topics: Map<String, String>) =
        JSONObject(backupCredentials("", "", JSONObject(), JSONObject(), topics).toString())

    @Test
    fun `mailbox addresses come back from a backup, also none`() {
        val topics = mapOf("a" to "https://ntfy.example/one", "b" to "https://ntfy.example/two")
        assertEquals(topics, mailboxTopicsIn(written(topics)))
        assertEquals(emptyMap<String, String>(), mailboxTopicsIn(written(emptyMap())))
    }

    @Test
    fun `a file without credentials or from an older version leaves the stored ones alone`() {
        assertNull(mailboxTopicsIn(null))
        assertNull(mailboxTopicsIn(JSONObject().put("voipmsTokens", JSONObject())))
    }

    @Test
    fun `a damaged part is refused`() {
        assertThrows(JSONException::class.java) { mailboxTopicsIn(JSONObject().put("mailboxTopics", "x")) }
        assertThrows(JSONException::class.java) { mailboxTopicsIn(JSONObject().put("mailboxTopics", JSONObject().put("a", 1))) }
    }
}
