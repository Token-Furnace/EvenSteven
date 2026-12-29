package org.evensteven.phone.voicemail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The protocol log hides logins and people. */
class VvmWireLogTest {
    @Test fun loginAndPeopleAreHidden() {
        for (secret in listOf(
            "S: + cmVhbG09", "S: something unexpected 6135550100", "C: A9 LOGIN me secret",
            "S: * 3 FETCH (UID 7 FLAGS (\\UNHEARD) INTERNALDATE \"x\" BODY[HEADER.FIELDS (FROM)] {30})6135550100",
            "S: A3 OK welcome 6135550100@example.invalid", "S: * QUOTA \"6135550100\" (MESSAGE 3 25)",
        )) {
            val out = VvmWireLog.clean(secret)
            for (bad in listOf("cmVhbG09", "6135550100", "secret")) assertFalse("$out", out.contains(bad))
        }
        assertEquals("C: A2 AUTHENTICATE DIGEST-MD5", VvmWireLog.clean("C: A2 AUTHENTICATE DIGEST-MD5"))
    }

    @Test fun textValuesAreHiddenUnlessKnownSafe() {
        val out = VvmWireLog.fields(mapOf("st" to "R", "u" to "6135550100", "pw" to "hunter22", "s" to "6135550199"))
        assertEquals("st=R u:10ch pw:8ch s:10ch", out)
    }
}
