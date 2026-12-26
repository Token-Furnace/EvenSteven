package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.ProviderSendAttempts
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * #1145 signature 4: internal provider failure categories are shown as
 * plain localized sentences by the bubble; stored plain sentences (the
 * token port's refusal reasons) pass through untouched.
 */
class ProviderDetailKindTest {

    @Test
    fun internalCodesMapToPlainKinds() {
        assertEquals(ProviderDetailKind.SEND_ERROR, providerDetailKind(ProviderSendAttempts.SEND_ERROR))
        assertEquals(ProviderDetailKind.NO_SOURCE, providerDetailKind(ProviderSendAttempts.NO_SOURCE))
        assertEquals(ProviderDetailKind.RELAY_REFUSED, providerDetailKind(ProviderSendAttempts.RELAY_REFUSED))
        assertEquals(ProviderDetailKind.RELAY_AUTH_REFUSED, providerDetailKind(ProviderSendAttempts.RELAY_AUTH_REFUSED))
        assertEquals(ProviderDetailKind.PICTURE_NOT_READY, providerDetailKind(ProviderSendAttempts.PICTURE_NOT_READY))
    }

    @Test
    fun storedSentencesAndUnknownCodesStayRaw() {
        assertEquals(ProviderDetailKind.RAW, providerDetailKind("Too many pictures for this message"))
        assertEquals(ProviderDetailKind.RAW, providerDetailKind("some_future_code"))
        assertEquals(ProviderDetailKind.RAW, providerDetailKind(""))
        assertEquals(ProviderDetailKind.RAW, providerDetailKind(null))
    }
}
