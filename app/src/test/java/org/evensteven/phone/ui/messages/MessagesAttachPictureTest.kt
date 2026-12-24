package org.evensteven.phone.ui.messages

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #974: a picked picture waits in the composer and leaves only on Send. */
class MessagesAttachPictureTest {
    private fun reduce(state: ThreadUiState, vararg events: ThreadUiEvent) =
        events.fold(state, ::reduceThreadUiState)

    private val picked = reduce(
        ThreadUiState(isOnline = true, draft = "look "),
        ThreadUiEvent.PictureAttached("content://pic/1")
    )

    @Test
    fun attaching_keeps_the_words_and_enables_send_without_words() {
        assertEquals("look ", picked.draft)
        assertTrue(picked.hasPicture)
        assertTrue(reduce(picked, ThreadUiEvent.DraftChanged("")).canSend)
        assertFalse(reduce(picked, ThreadUiEvent.IsOnlineChanged(false)).canSend)
    }

    @Test
    fun removing_takes_the_picture_off() {
        val removed = reduce(picked, ThreadUiEvent.PictureChanged(false))
        assertNull(removed.attachedPicture)
        assertFalse(removed.hasPicture)
        assertFalse(reduce(removed, ThreadUiEvent.DraftChanged("")).canSend)
    }

    @Test
    fun send_cannot_be_tapped_twice_and_success_clears_both() {
        val sending = reduce(picked, ThreadUiEvent.PictureSendStarted)
        assertFalse(sending.canSend)
        val sent = reduce(sending, ThreadUiEvent.PictureSendSettled("look", SendOutcome.Dispatched()))
        assertNull(sent.attachedPicture)
        assertEquals("", sent.draft)
        assertFalse(sent.canSend)
    }

    @Test
    fun words_typed_while_sending_stay() {
        val sent = reduce(
            picked,
            ThreadUiEvent.PictureSendStarted,
            ThreadUiEvent.DraftChanged("next"),
            ThreadUiEvent.PictureSendSettled("look", SendOutcome.Dispatched())
        )
        assertEquals("next", sent.draft)
    }

    @Test
    fun failure_keeps_picture_and_words_and_says_why() {
        val failed = reduce(
            picked,
            ThreadUiEvent.PictureSendStarted,
            ThreadUiEvent.PictureSendSettled("look", SendOutcome.Failed("not sent"))
        )
        assertEquals("content://pic/1", failed.attachedPicture)
        assertEquals("look ", failed.draft)
        assertEquals("not sent", failed.sendError)
        assertTrue(failed.canSend)
    }
}
