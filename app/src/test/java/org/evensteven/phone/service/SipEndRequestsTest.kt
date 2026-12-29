package org.evensteven.phone.service

import org.junit.Assert.*
import org.junit.Test

class SipEndRequestsTest {
    private val checks = mutableListOf<() -> Unit>()
    private var live = true
    private var reads = 0
    private val requests = SipEndRequests { checks.add(it) }
    private var owner = true
    private var tracked = true
    private var sends = 0
    private var finishes = 0

    private fun end(send: () -> Boolean) {
        request(send)
    }

    private fun request(accepted: Boolean): Boolean = request { accepted }

    private fun request(send: () -> Boolean): Boolean = requests.request(
        "a", 7, { owner }, { tracked }, { sends++; send() }, { finishes++ }, { reads++; live }
    )

    @Test fun failureKeepsControlsAndDoesNotLabelLaterRemoteEnd() {
        assertFalse(request(false))
        assertEquals(1, sends)
        assertEquals(0, finishes)
        assertNull(requests.ended("a"))
    }

    @Test fun successfulSendIsReportedEvenWhenEndCallbackRunsInline() {
        tracked = true
        assertTrue(request {
            tracked = false
            assertEquals(7, requests.ended("a")?.cause)
            true
        })
        assertEquals(1, sends)
    }

    @Test fun delayedCallbackCompletesOnceAndRepeatedTapDoesNotResend() {
        end { true }
        end { true }
        assertEquals(1, sends)
        assertEquals(0, finishes)
        assertNull(requests.ended("b"))
        assertEquals(7, requests.ended("a")?.cause)
        assertNull(requests.ended("a"))
    }

    @Test fun inlineEndWinsEvenWhenNativeReturnsAnError() {
        for (accepted in listOf(false, true)) {
            tracked = true
            end {
                tracked = false
                assertEquals(7, requests.ended("a")?.cause)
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

    @Test fun stillLiveAfterMissingCallbackAllowsOnlyANewExplicitTap() {
        end { true }
        end { true }
        assertEquals(1, sends)
        assertEquals(1, checks.size)
        checks.single().invoke()
        assertEquals(1, sends)
        assertEquals(0, finishes)
        end { false }
        assertEquals(2, sends)
        assertNull(requests.ended("a"))
    }

    @Test fun oldCheckCannotReleaseANewerRequest() {
        end { true }
        requests.ended("a")
        end { true }
        checks.first().invoke()
        end { true }
        assertEquals(0, reads)
        assertEquals(2, sends)
    }

    @Test fun reasonTextIsReturnedWithTheCauseOnce() {
        requests.request("a", 8, { owner }, { tracked }, { sends++; true }, { finishes++ }, { reads++; live },
            reasonText = "Connection lost")
        assertEquals(SipEndRequests.Ended(8, "Connection lost"), requests.ended("a"))
        assertNull(requests.ended("a"))
    }

    @Test fun unknownOrReplacedCallDoesNotRearm() {
        end { true }
        live = false
        checks.first().invoke()
        end { true }
        assertEquals(1, sends)
        assertEquals(1, reads)
        assertEquals(7, requests.ended("a")?.cause)
        end { true }
        owner = false
        checks.last().invoke()
        assertEquals(1, reads)
        assertEquals(7, requests.ended("a")?.cause)
    }
}
