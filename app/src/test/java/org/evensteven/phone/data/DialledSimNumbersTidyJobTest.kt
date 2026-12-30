package org.evensteven.phone.data

import android.content.SharedPreferences
import android.content.pm.PackageManager
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Focused test for the daily scheduled tidy of `dialled_sim_numbers`. */
class DialledSimNumbersTidyJobTest {
    private val context = object : FakeAppContext() {
        // No call log access: that is when the numbers are kept at all.
        override fun checkSelfPermission(permission: String): Int = PackageManager.PERMISSION_DENIED
    }
    private val oneDayMs = 24 * 60 * 60 * 1000L

    @Test
    fun tidyRemovesStaleKeepsCurrent() {
        val now = 1_700_000_000_000L
        val stored: SharedPreferences = context.getSharedPreferences("dialled_sim_numbers", 0)
        stored.edit()
            .putLong("5550101", now - 8 * oneDayMs) // older than the 7-day window
            .putLong("5550102", now - 3_600_000) // dialled an hour ago
            .apply()

        DialledSimNumbers.tidy(context, now, phoneRoleHeld = true)

        // Inspect the stored preferences directly: recent() filtering is not proof of deletion.
        assertFalse("stale entry must be physically removed", stored.contains("5550101"))
        assertTrue("current entry must remain", stored.contains("5550102"))
        assertEquals(mapOf("5550102" to now - 3_600_000L), stored.all)
    }

    @Test
    fun tidyClearsWithoutThePhoneRoleEvenAfterAnAgree() {
        RoleConsentStore.setAnswer(context, RoleConsent.CALLS, true)
        val now = 1_700_000_000_000L
        val stored: SharedPreferences = context.getSharedPreferences("dialled_sim_numbers", 0)
        stored.edit().putLong("5550101", now).apply()

        DialledSimNumbers.tidy(context, now)

        assertTrue("prefs must be cleared without the phone role", stored.all.isEmpty())
    }

    @Test
    fun jobIdDoesNotCollideAndIntervalIsDaily() {
        // Distinct from the existing SpamListRefreshJob (JOB_ID 958) and the
        // voicemail sync job (0x766d = 30317, feature-gated source set).
        assertNotEquals(958, DialledSimNumbersTidyJob.JOB_ID)
        assertNotEquals(0x766d, DialledSimNumbersTidyJob.JOB_ID)
        // Once a day.
        assertEquals(TimeUnit.DAYS.toMillis(1), DialledSimNumbersTidyJob.JOB_INTERVAL_MS)
        assertEquals(oneDayMs, DialledSimNumbersTidyJob.JOB_INTERVAL_MS)
    }
}
