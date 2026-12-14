package org.evensteven.phone.service

import org.junit.Assert.*
import org.junit.Test

class SipEndRequestsTest {
    private val requests = SipEndRequests()
    private var owner = true
    private var tracked = true
    private var sends = 0
    private var finishes = 0

    private fun end(send: () -> Boolean) {
        requests.request("a", 7, { owner }, { tracked }, { sends++; send() }, { finishes++ })
    }

    @Test fun failureKeepsControlsAndDoesNotLabelLaterRemoteEnd() {
        end { false }
        assertEquals(1, sends)
        assertEquals(0, finishes)
        assertNull(requests.ended("a"))
    }

    @Test fun delayedCallbackCompletesOnceAndRepeatedTapDoesNotResend() {
        end { true }
        end { true }
        assertEquals(1, sends)
        assertEquals(0, finishes)
        assertNull(requests.ended("b"))
        assertEquals(7, requests.ended("a"))
        assertNull(requests.ended("a"))
    }

    @Test fun inlineEndWinsEvenWhenNativeReturnsAnError() {
        for (accepted in listOf(false, true)) {
            tracked = true
            end {
                tracked = false
                assertEquals(7, requests.ended("a"))
                accepted
            }
            assertNull(requests.ended("a"))
            assertEquals(0, finishes)
        }
    }

    @Test fun confirmedRemovalWithoutCallbackFinishesOnce() {
        end { tracked = false; true }
        end { true }
        assertEquals(1, sends)
        assertEquals(1, finishes)
        assertNull(requests.ended("a"))
    }

    @Test fun replacementDuringSendKeepsItsControls() {
        end { owner = false; tracked = false; true }
        end { true }
        assertEquals(1, sends)
        assertEquals(0, finishes)
        assertNull(requests.ended("a"))
    }
}
