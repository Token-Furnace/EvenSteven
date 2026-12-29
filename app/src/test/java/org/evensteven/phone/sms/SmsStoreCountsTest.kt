package org.evensteven.phone.sms

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsStoreCountsTest {

    @Test
    fun currentRolePermissionAndConsentPermitBothFakeCountQueries() {
        var smsQueries = 0
        var mmsQueries = 0
        val result = SmsStoreCounts.storeCounts(
            isSmsRoleHeld = { true },
            hasReadSmsPermission = { true },
            textsConsentAgreed = { true },
            querySms = { smsQueries++; "2 rows" },
            queryMms = { mmsQueries++; "3 rows" },
        )

        assertEquals("Store: SMS 2 rows, MMS 3 rows", result)
        assertEquals(1, smsQueries)
        assertEquals(1, mmsQueries)
    }

    @Test
    fun missingOrRevokedGateNeverQueriesEitherFakeStore() {
        for (gate in listOf("role", "READ_SMS", "TEXTS consent")) {
            var queries = 0
            val result = SmsStoreCounts.storeCounts(
                isSmsRoleHeld = { gate != "role" },
                hasReadSmsPermission = { gate != "READ_SMS" },
                textsConsentAgreed = { gate != "TEXTS consent" },
                querySms = { queries++; "should not query" },
                queryMms = { queries++; "should not query" },
            )
            assertEquals(gate, "Store: not answered", result)
            assertEquals("$gate must prevent provider access", 0, queries)
        }
    }

    @Test
    fun unreadableGateNeverQueriesEitherFakeStore() {
        for (unreadable in listOf("role", "READ_SMS", "TEXTS consent")) {
            var queries = 0
            val fail: () -> Boolean = { error("unreadable $unreadable") }
            val result = SmsStoreCounts.storeCounts(
                isSmsRoleHeld = if (unreadable == "role") fail else ({ true }),
                hasReadSmsPermission = if (unreadable == "READ_SMS") fail else ({ true }),
                textsConsentAgreed = if (unreadable == "TEXTS consent") fail else ({ true }),
                querySms = { queries++; "should not query" },
                queryMms = { queries++; "should not query" },
            )
            assertEquals("Store: not answered", result)
            assertEquals("$unreadable read failure must prevent provider access", 0, queries)
        }
    }
}
