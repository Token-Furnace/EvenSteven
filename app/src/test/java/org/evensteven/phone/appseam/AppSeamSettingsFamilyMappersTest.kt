package org.evensteven.phone.appseam

import org.evensteven.phone.data.backup.RestoreSummary
import org.evensteven.phone.data.backup.SpamRestoreResult
import org.evensteven.phone.spamlist.SpamListOffer
import org.evensteven.phone.spamlist.SubscribedSpamList
import org.evensteven.phone.ui.seam.SeamSpamListOffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * #20 slice 6: the app-side seam mappers forward every field verbatim (both
 * branches: null vs set, empty vs non-empty), mutated-copy style so a dropped
 * or swapped field fails.
 */
class AppSeamSettingsFamilyMappersTest {

    @Test
    fun mirrorRestoreSummary_forwardsEveryField() {
        val spam = SpamRestoreResult(lists = 2, blocking = 1, addedWithoutBlocking = true)
        val s = RestoreSummary(
            lines = 3, tailscaleSettings = true, tailscaleSignIn = false, preferences = 4,
            credentialsIncluded = true, tailscaleNodeStateIncluded = true, spamLists = spam,
            texts = 4, pictures = 3, historyFailed = false,
        )
        val out = mirrorRestoreSummary(s)
        assertEquals(3, out.lines)
        assertEquals(true, out.tailscaleSettings)
        assertEquals(false, out.tailscaleSignIn)
        assertEquals(4, out.preferences)
        assertEquals(true, out.credentialsIncluded)
        assertEquals(true, out.tailscaleNodeStateIncluded)
        assertEquals(2, out.spamLists!!.lists)
        assertEquals(1, out.spamLists!!.blocking)
        assertEquals(true, out.spamLists!!.addedWithoutBlocking)
        assertEquals(4, out.texts)
        assertEquals(3, out.pictures)
        assertEquals(false, out.historyFailed)
        assertEquals(4, out.textsShown)
        assertEquals(3, out.picturesShown)
        val plain = mirrorRestoreSummary(RestoreSummary(0, false, false, 0, false))
        assertNull(plain.spamLists)
        assertEquals(false, plain.tailscaleNodeStateIncluded)
        assertNull(plain.textsShown)
        assertNull(plain.picturesShown)
        val failed = mirrorRestoreSummary(RestoreSummary(0, false, false, 0, false, texts = 4, pictures = 3, historyFailed = true))
        assertEquals(true, failed.historyFailed)
        assertNull(failed.textsShown)
        assertNull(failed.picturesShown)
    }

    @Test
    fun mirrorSpamRestoreResult_forwardsEveryField() {
        val out = mirrorSpamRestoreResult(SpamRestoreResult(5, 2, false))
        assertEquals(5, out.lists)
        assertEquals(2, out.blocking)
        assertEquals(false, out.addedWithoutBlocking)
    }

    @Test
    fun mirrorSpamListRow_forwardsEveryField() {
        val offer = SpamListOffer("n", "u", "t", "license")
        val l = SubscribedSpamList(
            id = "id-1", offer = offer, termsAcceptedMs = 7L,
            actions = mapOf("all" to org.evensteven.phone.screening.CallAction.REJECT),
            count = 9, updatedMs = 8L, etag = "e", lastModified = "lm",
            error = org.evensteven.phone.spamlist.SpamListError.NETWORK,
            scopeCountries = setOf("US"), skipped = 1, coveredCount = 11L, hasCopy = false,
        )
        val out = mirrorSpamListRow(l)
        assertEquals("id-1", out.id)
        assertEquals("n", out.name)
        assertEquals("u", out.url)
        assertEquals(false, out.hasCopy)
        assertEquals(true, out.block)
        assertEquals("REJECT", out.actionOnAllLines)
        assertEquals(11L, out.coveredCount)
        assertEquals(9, out.count)
        assertEquals(8L, out.updatedMs)
        assertEquals(1, out.skipped)
        assertEquals(7L, out.termsAcceptedMs)
        assertEquals(org.evensteven.phone.ui.seam.SeamSpamListError.NETWORK, out.error)
        assertEquals(mapOf("all" to "reject"), out.actions)
    }

    @Test
    fun offerFromSeam_forwardsEveryField() {
        val carrier = SeamSpamListOffer(
            name = "n", url = "u", termsUrl = "t", license = "l", covers = 1, canadianNumbers = 2,
            countryCode = "1", scopeCountries = setOf("CA"), verifiedUpdateMs = 3L, licenseSummary = 4,
        )
        val out = offerFromSeam(carrier)
        assertEquals("n", out.name)
        assertEquals("u", out.url)
        assertEquals("t", out.termsUrl)
        assertEquals("l", out.license)
        assertEquals(1, out.covers)
        assertEquals(2, out.canadianNumbers)
        assertEquals("1", out.countryCode)
        assertEquals(setOf("CA"), out.scopeCountries)
        assertEquals(3L, out.verifiedUpdateMs)
        assertEquals(4, out.licenseSummary)
    }

    @Test
    fun pendingAddFromStore_nullBranchStaysNull() {
        assertNull(pendingAddFromStore(null))
    }
}
