package org.evensteven.phone.telecom

import android.Manifest
import android.content.ContentResolver
import android.content.pm.PackageManager
import org.evensteven.phone.data.FakeAppContext
import org.evensteven.phone.data.RoleConsentStore
import org.evensteven.phone.screening.CallerIdentity
import org.junit.Assert.assertEquals
import org.junit.Test

/** #1458: screeningIdentity keeps only a contact answer that is the same number. */
class ContactLookupTest {
    private class ContactsContext : FakeAppContext() {
        override fun checkSelfPermission(permission: String): Int {
            check(permission == Manifest.permission.READ_CONTACTS)
            return PackageManager.PERMISSION_GRANTED
        }

        override fun getContentResolver(): ContentResolver = error("No contacts provider in this test")
    }

    private fun consented(): ContactsContext = ContactsContext().also { RoleConsentStore.agreeToContacts(it) }

    private fun answers(vararg saved: Pair<String, String>): () -> List<ContactAnswer> = {
        saved.map { (name, number) -> ContactAnswer(name = name, photoUri = null, number = number) }
    }

    @Test
    fun foreignAnswersAreNotTakenThroughScreeningIdentity() {
        val different = listOf(
            "+919025550112" to "19025550112",
            "+12079460126" to "442079460126",
            "+494165550174" to "4165550174",
            "+614165550172" to "14165550172",
        )
        for (region in listOf(null, "GB", "US")) {
            for ((saved, caller) in different) {
                assertEquals(
                    "$saved <- $caller ($region)",
                    CallerIdentity.Unsaved,
                    screeningIdentity(consented(), caller, region, answers("Foreign" to saved)),
                )
            }
        }
    }

    @Test
    fun genuineSavedAnswersStaySavedThroughScreeningIdentity() {
        val same = listOf(
            "+442079460123" to "442079460123",
            "+19025550113" to "19025550113",
            "(416) 555-0177" to "14165550177",
            "+14165550178" to "4165550178",
            "6010" to "6010",
        )
        for ((saved, caller) in same) {
            assertEquals(
                saved,
                CallerIdentity.Saved("Alice"),
                screeningIdentity(consented(), caller, null, answers("Alice" to saved)),
            )
        }
    }

    @Test
    fun secondAnswerIsChosenWhenTheFirstIsAnotherNumber() {
        assertEquals(
            CallerIdentity.Saved("Right"),
            screeningIdentity(
                consented(),
                "442079460123",
                null,
                answers("Wrong" to "+12079460126", "Right" to "+442079460123"),
            ),
        )
    }

    @Test
    fun unclearNationalFormIsKeptAndLookupFailureStaysAFailure() {
        assertEquals(
            CallerIdentity.Saved("Local"),
            screeningIdentity(consented(), "442079460125", null, answers("Local" to "020 7946 0125")),
        )
        assertEquals(
            CallerIdentity.LookupError,
            screeningIdentity(consented(), "+442079460123", null) { error("provider failed") },
        )
    }
}
