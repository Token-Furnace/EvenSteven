package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1106: a new conversation starts with a picture — attached first, sent once, on Send only. */
class NewMessagePictureTest {

    private fun state(
        accountId: String = "carrier:1",
        target: String = "600",
        body: String = "",
        picture: String? = null,
        sending: Boolean = false,
    ) = NewMessageUiState(
        selectedAccountId = accountId,
        target = target,
        body = body,
        selectedRegistration = RegistrationKind.REGISTERED,
        sending = sending,
        attachedPicture = picture,
    )

    private fun withPicture(s: NewMessageUiState) =
        reduceNewMessageUiState(s, NewMessageUiEvent.PictureAttached("content://pic/1"))

    @Test
    fun attachingAPictureChangesNothingSentAndKeepsWordsAndTarget() {
        val before = state(body = "look ")
        val attached = withPicture(before)
        assertEquals("content://pic/1", attached.attachedPicture)
        assertEquals("look ", attached.body)
        assertEquals("600", attached.target)
        assertTrue(attached.draftStarted)
        // The payload is built only on Send; attaching alone sends nothing.
        assertEquals("content://pic/1", attached.sendPayloadOrNull()?.pictureUri)
        assertEquals("look", attached.sendPayloadOrNull()?.body)
    }

    @Test
    fun aPictureAloneCanSendButBlankWithoutOneCannot() {
        assertTrue(withPicture(state()).canSend)
        assertFalse(state().canSend)
        assertNull(state().sendPayloadOrNull())
    }

    @Test
    fun removingThePictureTakesItOffAndKeepsTheWords() {
        val removed = reduceNewMessageUiState(withPicture(state(body = "hi")), NewMessageUiEvent.PictureRemoved)
        assertNull(removed.attachedPicture)
        assertEquals("hi", removed.body)
        assertTrue(removed.canSend)
        val removedBlank = reduceNewMessageUiState(withPicture(state()), NewMessageUiEvent.PictureRemoved)
        assertFalse(removedBlank.canSend)
    }

    @Test
    fun anOfflineLineCannotSendAPicture() {
        val offline = withPicture(state()).copy(selectedRegistration = RegistrationKind.UNREGISTERED)
        assertFalse(offline.canSend)
        assertNull(offline.sendPayloadOrNull())
    }

    @Test
    fun aSimPictureGoesToOneThroughTenDistinctPeople() {
        for (count in listOf(1, 3, 10)) {
            val target = (1..count).joinToString(";") { "600000000$it" }
            val s = withPicture(state(target = target))
            assertEquals(count, s.simPictureRecipientCount)
            assertTrue("count=$count", s.canSend)
            assertFalse(s.showTooManyPictureRecipientsWarning)
        }
        val eleven = (1..11).joinToString(";") { "600000000$it" }
        val tooMany = withPicture(state(target = eleven))
        assertEquals(11, tooMany.simPictureRecipientCount)
        assertFalse(tooMany.canSend)
        assertNull(tooMany.sendPayloadOrNull())
        assertTrue(tooMany.showTooManyPictureRecipientsWarning)
    }

    @Test
    fun duplicateAndFormattedRecipientsCountOnce() {
        // +1 variants and repeats canonicalize to the same person.
        val s = withPicture(state(target = "+1 (600) 000-0001; 6000000001, 6000000002;6000000002"))
        assertEquals(2, s.simPictureRecipientCount)
        assertTrue(s.canSend)
    }

    @Test
    fun aTextOnlyGroupIsNotLimitedByThePictureRule() {
        val eleven = (1..11).joinToString(";") { "600000000$it" }
        val s = state(target = eleven, body = "hi")
        assertNull(s.simPictureRecipientCount)
        assertTrue(s.canSend)
    }

    @Test
    fun aSipPictureIsNotCountedAsCarrierRecipientsHere() {
        // The SIP/provider path validates its single target at send time (same rule as a conversation).
        val eleven = (1..11).joinToString(";") { "600000000$it" }
        val s = withPicture(state(accountId = "acct-1", target = eleven))
        assertNull(s.simPictureRecipientCount)
        assertTrue(s.canSend)
        assertEquals(eleven, s.sendPayloadOrNull()?.target)
    }

    @Test
    fun thePayloadCarriesOnePictureOneBodyAndAllRecipientsTogether() {
        val s = withPicture(state(target = "6000000001;6000000002", body = "  see this  "))
        assertEquals(
            NewMessageSendPayload("carrier:1", "6000000001;6000000002", "see this", "content://pic/1"),
            s.sendPayloadOrNull(),
        )
    }

    @Test
    fun aStartedSendCannotBePressedAgain() {
        val sending = reduceNewMessageUiState(withPicture(state(body = "hi")), NewMessageUiEvent.SendStarted)
        assertTrue(sending.sending)
        assertFalse(sending.canSend)
        assertNull(sending.sendPayloadOrNull())
        assertEquals("content://pic/1", sending.attachedPicture)
    }

    @Test
    fun aFailedSendKeepsPictureWordsAndTargetForRetry() {
        var s = withPicture(state(target = "6000000001;6000000002", body = "hi"))
        s = reduceNewMessageUiState(s, NewMessageUiEvent.SendStarted)
        s = reduceNewMessageUiState(s, NewMessageUiEvent.SendFailed("Picture could not be sent"))
        assertFalse(s.sending)
        assertEquals("content://pic/1", s.attachedPicture)
        assertEquals("hi", s.body)
        assertEquals("6000000001;6000000002", s.target)
        assertEquals("Picture could not be sent", s.visibleErrorText)
        assertTrue("Send is the retry", s.canSend)
    }

    @Test
    fun aDispatchedOutcomeClearsThePicture() {
        var s = withPicture(state(body = "hi"))
        s = reduceNewMessageUiState(s, NewMessageUiEvent.SendOutcomeReceived(SendOutcome.Dispatched()))
        assertNull(s.attachedPicture)
        assertFalse(s.sending)
    }

    @Test
    fun editingAfterAFailureClearsTheErrorButNotThePicture() {
        var s = reduceNewMessageUiState(withPicture(state(body = "hi")), NewMessageUiEvent.SendFailed("no"))
        s = reduceNewMessageUiState(s, NewMessageUiEvent.BodyChanged("hi again"))
        assertNull(s.errorText)
        assertEquals("content://pic/1", s.attachedPicture)
    }

    @Test
    fun thePictureSurvivesRecreationButNotAnOldTextOnlySave() {
        val s = withPicture(state(body = "hi"))
        val saved = s.encodeNewMessageUiSaveable()
        val restored = decodeNewMessageUiSaveable(saved)
        assertEquals("content://pic/1", restored?.attachedPicture)
        assertEquals("hi", restored?.body)
        // A save from before pictures existed still decodes, without one.
        val old = decodeNewMessageUiSaveable(saved.dropLast(1))
        assertNull(old?.attachedPicture)
        assertEquals("hi", old?.body)
        assertNull(decodeNewMessageUiSaveable(listOf("only", "three")))
    }

    /** Exactly one outcome reaches one listener for one picture send token. */
    @Test
    fun aPictureSendSettlesExactlyOnceThroughTheSharedTokenOwner() {
        val sends = NewMessageSends()
        val payload = NewMessageSendPayload("carrier:1", "6000000001;6000000002", "hi", "content://pic/1")
        val heard = mutableListOf<VoipMessageSendResult>()
        val token = sends.begin(payload) { p, r -> assertEquals(payload, p); heard.add(r); true }
        assertTrue(sends.settle(token, VoipMessageSendResult.Dispatched("carrier-mms", "carrier:1|6000000001;6000000002")))
        assertFalse(sends.settle(token, VoipMessageSendResult.Dispatched("carrier-mms", "carrier:1|6000000001;6000000002")))
        assertEquals(1, heard.size)
    }
}
