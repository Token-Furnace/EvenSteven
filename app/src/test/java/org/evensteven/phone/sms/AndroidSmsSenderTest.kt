package org.evensteven.phone.sms

import android.app.Activity
import org.evensteven.smsprovider.OutgoingSmsPartId
import org.evensteven.smsprovider.SmsSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Pure mapping/format pins for the proof sender (no radio required). */
class AndroidSmsSenderTest {

    @Test fun sentResultCodeMapsToSent() {
        assertEquals(SmsSendResult.Sent, smsSentResultForCode(Activity.RESULT_OK))
    }

    @Test fun nonOkResultCodesMapToFailed() {
        assertEquals(SmsSendResult.Failed, smsSentResultForCode(Activity.RESULT_CANCELED))
        assertEquals(SmsSendResult.Failed, smsSentResultForCode(1))
        assertEquals(SmsSendResult.Failed, smsSentResultForCode(4))
    }

    @Test fun partKeyRoundTrips() {
        val id = OutgoingSmsPartId("msg-123", 2)
        assertEquals(id, AndroidSmsSender.parsePartKey(AndroidSmsSender.partKey(id)))
    }

    @Test fun malformedPartKeysAreRejected() {
        assertNull(AndroidSmsSender.parsePartKey("no-separator"))
        assertNull(AndroidSmsSender.parsePartKey("|3"))
        assertNull(AndroidSmsSender.parsePartKey("msg|notanint"))
        assertNull(AndroidSmsSender.parsePartKey("msg|-1"))
    }
}
