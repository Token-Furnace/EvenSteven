package org.evensteven.phone.ui.contacts

import android.provider.ContactsContract.CommonDataKinds.Phone
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneTypeLabelsTest {
    @Test
    fun standardTypesUseCanonicalLabels() {
        assertEquals("Mobile", PhoneTypeLabels.labelFor(Phone.TYPE_MOBILE, null))
        assertEquals("Home", PhoneTypeLabels.labelFor(Phone.TYPE_HOME, null))
        assertEquals("Work", PhoneTypeLabels.labelFor(Phone.TYPE_WORK, null))
        assertEquals("Other", PhoneTypeLabels.labelFor(Phone.TYPE_OTHER, null))
        assertEquals("Work fax", PhoneTypeLabels.labelFor(Phone.TYPE_FAX_WORK, null))
    }

    @Test
    fun customAndUnknownTypesUseTrimmedCustomLabel() {
        assertEquals("Cottage", PhoneTypeLabels.labelFor(Phone.TYPE_CUSTOM, " Cottage "))
        assertEquals(null, PhoneTypeLabels.labelFor(Phone.TYPE_CUSTOM, "  "))
        assertEquals(null, PhoneTypeLabels.labelFor(Phone.TYPE_CUSTOM, null))
        assertEquals("Label", PhoneTypeLabels.labelFor(999, " Label "))
        assertEquals(null, PhoneTypeLabels.labelFor(999, null))
    }
}
