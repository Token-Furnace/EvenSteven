package org.evensteven.phone.telecom

import org.evensteven.phone.data.callerLabelKey
import org.evensteven.phone.model.CallerNameSource
import org.evensteven.phone.model.PeerIdentity
import org.evensteven.phone.model.callPeer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** #37: the personal label while ringing and in a call: order beside the names, and hidden numbers. */
class PersonalLabelInCallTest {
    private val number = "+15555550123"
    private val labels = mapOf(callerLabelKey(number) to "Spam")

    private fun peer(
        contact: String? = null,
        name: String = "",
        number: String = this.number,
        source: CallerNameSource = CallerNameSource.UNKNOWN,
        labels: Map<String, String> = this.labels,
    ): PeerIdentity = callPeer(contact, name, "", number, source).withPersonalLabel(number, source, labels)

    @Test
    fun unsavedNumberStaysTheTitleAndTheLabelIsSeparate() =
        assertEquals(PeerIdentity(number, null, null, "Spam"), peer())

    @Test
    fun savedContactStaysTheTitleWithItsNumber() =
        assertEquals(PeerIdentity("Test Contact", null, number, "Spam"), peer(contact = "Test Contact"))

    @Test
    fun sentNameStaysTheSentNameAndNeverBecomesTheLabel() {
        for (source in listOf(CallerNameSource.SIP_FROM, CallerNameSource.NETWORK)) {
            assertEquals(PeerIdentity(number, "Bank", null, "Spam"), peer(name = "Bank", source = source))
            assertEquals(
                PeerIdentity(number, "Personal label: Friend", null, null),
                peer(name = "Personal label: Friend", source = source, labels = emptyMap())
            )
        }
    }

    @Test
    fun hiddenNumbersNeverShowALabel() {
        val hidden = listOf(
            "", " ", "-1", "-2", "-3", "anonymous", "Anonymous",
            "sip:anonymous@anonymous.invalid", "anonymous@192.0.2.1", "sips:x@anonymous.invalid:5061",
        )
        val everyKey = hidden.associate { callerLabelKey(it) to "Spam" } + (hidden.associateWith { "Spam" })
        for (value in hidden) assertNull(value, peer(number = value, labels = everyKey).personalLabel)
    }

    @Test
    fun conferenceHasNoLabel() =
        assertNull(peer(name = "Conference", source = CallerNameSource.CONFERENCE).personalLabel)

    @Test
    fun otherSpellingOfTheNumberFindsTheLabelAndRemovalClearsIt() {
        assertEquals("Spam", peer(number = "+1 (555) 555-0123").personalLabel)
        assertNull(peer(labels = emptyMap()).personalLabel)
    }
}
