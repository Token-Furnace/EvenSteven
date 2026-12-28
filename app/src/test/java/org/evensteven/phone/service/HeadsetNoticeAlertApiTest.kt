package org.evensteven.phone.service

import android.os.Build
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetNoticeAlertApiTest {
    @Test
    fun vibratorManagerIsSelectedOnlyOnApi31AndNewer() {
        assertFalse(usesVibratorManager(Build.VERSION_CODES.R))
        assertTrue(usesVibratorManager(Build.VERSION_CODES.S))
    }
}
