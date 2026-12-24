package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult.Dispatched
import org.evensteven.phone.messaging.VoipMessageSendResult.Failed
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #747: the answer to the plain-characters question lives as long as the text can come back to the composer. */
class CounterJoinOfferOutcomeTest {
    @Test
    fun `only a failure that stored nothing gives the text back`() {
        assertTrue(Failed("no line").returnsText())
        assertFalse(Failed("refused", storedInThread = true).returnsText())
        assertFalse(Failed("no answer", mayHaveLeft = true).returnsText())
        assertFalse(Dispatched("id").returnsText())
    }
}
