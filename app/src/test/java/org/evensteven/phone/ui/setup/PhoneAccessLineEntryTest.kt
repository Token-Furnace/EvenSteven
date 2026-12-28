package org.evensteven.phone.ui.setup

import org.evensteven.phone.R
import org.evensteven.phone.model.AvailableLinesSnapshot
import org.evensteven.phone.model.LineTransportKind
import org.evensteven.phone.ui.components.linePickerContent
import org.evensteven.phone.ui.dialpad.DialpadLineMenuEmptyMessage
import org.evensteven.phone.ui.dialpad.dialpadLineMenuModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1507: without Phone access the line menu and picker offer it instead of saying there is no SIM. */
class PhoneAccessLineEntryTest {

    private val none = AvailableLinesSnapshot(emptyList(), emptyList())

    @Test
    fun menuOffersPhoneAccessInsteadOfNoLines() {
        val model = dialpadLineMenuModel(sipOnly = false, lines = none, phoneAccessMissing = true)
        assertTrue(model.offerPhoneAccess)
        assertNull(model.emptyMessage)
    }

    @Test
    fun sipAddressKeepsItsOwnMessage() {
        val menu = dialpadLineMenuModel(sipOnly = true, lines = none, phoneAccessMissing = true)
        assertFalse(menu.offerPhoneAccess)
        assertEquals(DialpadLineMenuEmptyMessage.SIP_URI_NEEDS_SIP_LINE, menu.emptyMessage)
        val picker = linePickerContent(none, LineTransportKind.SIP, phoneAccessMissing = true)
        assertFalse(picker.offerPhoneAccess)
        assertEquals(R.string.sip_uri_needs_sip_line, picker.emptyMessageRes)
    }

    @Test
    fun pickerOffersPhoneAccessInsteadOfNoLines() {
        val picker = linePickerContent(none, phoneAccessMissing = true)
        assertTrue(picker.offerPhoneAccess)
        assertNull(picker.emptyMessageRes)
    }

    @Test
    fun withPhoneAccessNothingChanges() {
        assertFalse(dialpadLineMenuModel(sipOnly = false, lines = none).offerPhoneAccess)
        assertEquals(
            DialpadLineMenuEmptyMessage.NO_LINES_AVAILABLE,
            dialpadLineMenuModel(sipOnly = false, lines = none).emptyMessage,
        )
        assertEquals(R.string.no_lines_available, linePickerContent(none).emptyMessageRes)
    }
}
