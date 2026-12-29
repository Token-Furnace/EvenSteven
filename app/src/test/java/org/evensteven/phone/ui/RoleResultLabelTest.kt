package org.evensteven.phone.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class RoleResultLabelTest {
    @Test fun canceledLabel() {
        assertEquals("RESULT_CANCELED (0)", roleResultLabel(android.app.Activity.RESULT_CANCELED))
    }
    @Test fun okLabel() {
        assertEquals("RESULT_OK (-1)", roleResultLabel(android.app.Activity.RESULT_OK))
    }
    @Test fun otherLabel() {
        assertEquals("resultCode 42", roleResultLabel(42))
    }
}
