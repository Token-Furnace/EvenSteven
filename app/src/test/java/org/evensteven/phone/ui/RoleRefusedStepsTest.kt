package org.evensteven.phone.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1507: a Google Play user is never told about restricted settings. */
class RoleRefusedStepsTest {

    @Test
    fun fileInstallOnAndroid13AndUpGetsTheSteps() {
        assertTrue(restrictedSettingsStepsApply(33, "com.google.android.packageinstaller"))
        assertTrue(restrictedSettingsStepsApply(35, "com.google.android.documentsui"))
    }

    @Test
    fun unknownInstallerCountsAsNotPlay() {
        assertTrue(restrictedSettingsStepsApply(33, null))
    }

    @Test
    fun playInstallNeverGetsTheSteps() {
        assertFalse(restrictedSettingsStepsApply(33, "com.android.vending"))
        assertFalse(restrictedSettingsStepsApply(36, "com.android.vending"))
    }

    @Test
    fun beforeAndroid13ThereAreNoSteps() {
        assertFalse(restrictedSettingsStepsApply(30, null))
        assertFalse(restrictedSettingsStepsApply(32, "com.google.android.packageinstaller"))
    }
}
