package org.evensteven.phone.ui.setup

import android.Manifest
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** #1507: the decisions of the first-run setup wizard. */
class SetupDecisionsTest {

    private fun snapshot(
        sdk: Int = 34,
        roleAvailable: Boolean = true,
        roleHeld: Boolean = false,
        granted: Set<String> = emptySet(),
        notificationsOn: Boolean = true,
        smsHeld: Boolean = false,
        textingApp: String? = "Texting",
    ) = SetupSnapshot(sdk, roleAvailable, roleHeld, granted, notificationsOn, smsHeld, textingApp)

    private val all = SetupDecisions.wizardPermissions(34).toSet()

    private fun autoShow(
        seen: Boolean = false,
        unfinished: Boolean = false,
        fresh: Boolean = true,
        lab: Boolean = false,
        state: SetupSnapshot = snapshot(),
    ) = SetupDecisions.shouldAutoShow(seen, unfinished, fresh, lab, state)

    @Test
    fun rowsFollowTheAndroidVersion() {
        // #1596: READ_CONTACTS is not a startup ask any more (no contacts
        // question before any consent), so the contacts row appears only after
        // the calls or texts explanation was agreed to.
        assertEquals(
            listOf(SetupPermissionRow.PHONE, SetupPermissionRow.MICROPHONE),
            SetupDecisions.rows(snapshot(sdk = 30)),
        )
        assertEquals(
            listOf(
                SetupPermissionRow.PHONE,
                SetupPermissionRow.MICROPHONE,
                SetupPermissionRow.NEARBY,
            ),
            SetupDecisions.rows(snapshot(sdk = 31)),
        )
        assertEquals(
            listOf(
                SetupPermissionRow.PHONE,
                SetupPermissionRow.NOTIFICATIONS,
                SetupPermissionRow.MICROPHONE,
                SetupPermissionRow.NEARBY,
            ),
            SetupDecisions.rows(snapshot(sdk = 33)),
        )
    }

    @Test
    fun rowsCoverExactlyTheWizardPermissions() {
        for (sdk in listOf(30, 31, 33, 36)) {
            assertEquals(
                SetupDecisions.wizardPermissions(sdk).toSet(),
                SetupDecisions.rows(snapshot(sdk = sdk)).flatMap { it.permissionsFor(sdk) }.toSet(),
            )
        }
    }

    @Test
    fun contactsAreOfferedOnlyAfterTheExplanationWasAgreedTo() {
        val before = snapshot(granted = all)
        assertFalse(SetupPermissionRow.CONTACTS in SetupDecisions.rows(before))
        assertEquals(emptyList<String>(), SetupDecisions.missingPermissions(before))

        val agreed = before.copy(contactsAgreed = true)
        assertTrue(SetupPermissionRow.CONTACTS in SetupDecisions.rows(agreed))
        assertEquals(listOf(Manifest.permission.READ_CONTACTS), SetupDecisions.missingPermissions(agreed))
        assertFalse(SetupDecisions.rowOn(SetupPermissionRow.CONTACTS, agreed))

        val given = agreed.copy(granted = all + Manifest.permission.READ_CONTACTS)
        assertTrue(SetupDecisions.rowOn(SetupPermissionRow.CONTACTS, given))
        assertEquals(emptyList<String>(), SetupDecisions.missingPermissions(given))
    }

    @Test
    fun onlyMissingPermissionsAreRequested() {
        val state = snapshot(granted = all - Manifest.permission.RECORD_AUDIO)
        assertEquals(listOf(Manifest.permission.RECORD_AUDIO), SetupDecisions.missingPermissions(state))
        assertEquals(
            listOf(Manifest.permission.RECORD_AUDIO),
            SetupDecisions.missingInRow(SetupPermissionRow.MICROPHONE, state),
        )
        assertEquals(emptyList<String>(), SetupDecisions.missingInRow(SetupPermissionRow.PHONE, state))
    }

    @Test
    fun rowStateTellsTheTruth() {
        val partPhone = snapshot(granted = all - Manifest.permission.CALL_PHONE)
        assertFalse(SetupDecisions.rowOn(SetupPermissionRow.PHONE, partPhone))
        val muted = snapshot(granted = all, notificationsOn = false)
        assertFalse(SetupDecisions.rowOn(SetupPermissionRow.NOTIFICATIONS, muted))
        assertTrue(SetupDecisions.rowOn(SetupPermissionRow.MICROPHONE, muted))
    }

    @Test
    fun internetHintOnlyWithoutASipAccount() {
        assertTrue(SetupDecisions.showInternetHint(snapshot()))
        assertFalse(SetupDecisions.showInternetHint(snapshot().copy(hasSipAccount = true)))
    }

    @Test
    fun handOpenedPageCoversOnlyWhatWasAlreadyWaiting() {
        val call = "call:1"
        assertTrue(SetupDecisions.pageStaysOpen(emptyList(), emptySet()))
        assertTrue(SetupDecisions.pageStaysOpen(listOf(call), setOf(call)))
        assertTrue(SetupDecisions.pageStaysOpen(listOf(call), emptySet()))
        assertFalse(SetupDecisions.pageStaysOpen(emptyList(), setOf(call)))
        // Something new while a call is already pending.
        assertFalse(SetupDecisions.pageStaysOpen(listOf(call), setOf(call, "call:2")))
        assertFalse(SetupDecisions.pageStaysOpen(listOf(call), setOf(call, "event:7")))
        assertFalse(SetupDecisions.pageStaysOpen(listOf(call), setOf("call:2")))
    }

    @Test
    fun satisfiedStepsAreSkipped() {
        assertEquals(SetupStep.PHONE_APP, SetupDecisions.shownStep(SetupStep.PHONE_APP, snapshot()))
        assertEquals(
            SetupStep.PERMISSIONS,
            SetupDecisions.shownStep(SetupStep.PHONE_APP, snapshot(roleHeld = true)),
        )
        assertEquals(
            SetupStep.TEXTS,
            SetupDecisions.shownStep(SetupStep.PHONE_APP, snapshot(roleHeld = true, granted = all)),
        )
        assertEquals(
            SetupStep.SETUP,
            SetupDecisions.shownStep(SetupStep.PHONE_APP, snapshot(roleHeld = true, granted = all, smsHeld = true)),
        )
        assertFalse(SetupDecisions.needsStep(SetupStep.TEXTS, snapshot(textingApp = null)))
        assertFalse(SetupDecisions.needsStep(SetupStep.PHONE_APP, snapshot(roleAvailable = false)))
    }

    @Test
    fun skipAndBackMoveOneStep() {
        val nothing = snapshot()
        assertEquals(SetupStep.PERMISSIONS, SetupDecisions.nextStep(SetupStep.PHONE_APP, nothing))
        assertEquals(SetupStep.TEXTS, SetupDecisions.nextStep(SetupStep.PERMISSIONS, nothing))
        assertEquals(SetupStep.SETUP, SetupDecisions.nextStep(SetupStep.TEXTS, nothing))
        assertEquals(SetupStep.TEXTS, SetupDecisions.previousStep(SetupStep.SETUP, nothing))
        assertEquals(SetupStep.PHONE_APP, SetupDecisions.previousStep(SetupStep.PERMISSIONS, nothing))
        assertEquals(SetupStep.WELCOME, SetupDecisions.previousStep(SetupStep.PHONE_APP, nothing))
        assertEquals(SetupStep.WELCOME, SetupDecisions.previousStep(SetupStep.PERMISSIONS, snapshot(roleHeld = true)))
        assertNull(SetupDecisions.previousStep(SetupStep.WELCOME, nothing))
    }

    @Test
    fun welcomeComesFirstAndAStoredStepIsKept() {
        val nothing = snapshot()
        assertEquals(SetupStep.WELCOME, SetupStep.entries.first())
        assertEquals(SetupStep.WELCOME, SetupDecisions.shownStep(SetupStep.WELCOME, nothing))
        assertEquals(SetupStep.PHONE_APP, SetupDecisions.nextStep(SetupStep.WELCOME, nothing))
        assertEquals(SetupStep.TEXTS, SetupDecisions.shownStep(SetupStep.TEXTS, nothing))
    }

    @Test
    fun storedStepSurvivesAndUnknownNamesAreDropped() {
        for (step in SetupStep.entries) assertEquals(step, SetupDecisions.storedStep(step.name))
        assertNull(SetupDecisions.storedStep(null))
        assertNull(SetupDecisions.storedStep("GONE"))
    }

    @Test
    fun freshInstallWithSomethingOffShowsTheWizard() {
        assertTrue(autoShow())
        assertTrue(autoShow(state = snapshot(roleHeld = true)))
        assertTrue(autoShow(state = snapshot(granted = all)))
        assertFalse(autoShow(state = snapshot(roleHeld = true, granted = all)))
    }

    @Test
    fun updatersNeverGetTheWizardByItself() {
        assertTrue(SetupDecisions.isFreshInstall(1000L, 1000L))
        assertFalse(SetupDecisions.isFreshInstall(1000L, 2000L))
        assertFalse(autoShow(fresh = false))
        assertFalse(autoShow(fresh = false, state = snapshot(roleHeld = true)))
    }

    @Test
    fun unfinishedWizardComesBackEvenAfterAnUpdate() {
        assertTrue(autoShow(unfinished = true, fresh = false))
        assertTrue(autoShow(unfinished = true, state = snapshot(roleHeld = true, granted = all)))
    }

    @Test
    fun seenOrLabNeverShows() {
        assertFalse(autoShow(seen = true))
        assertFalse(autoShow(seen = true, unfinished = true))
        assertFalse(autoShow(lab = true))
        assertFalse(autoShow(lab = true, unfinished = true))
    }

    /** No Android question before a tap, for new and updating users alike. */
    @Test
    fun startupAsksNoPermission() {
        val main = listOf(
            File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
            File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        ).first { it.exists() }.readText()
        assertFalse(main.contains("startupPermissions"))
        val startBlock = main.substringAfter("LaunchedEffect(Unit) {").substringBefore("DisposableEffect(")
        assertFalse(startBlock.contains(".launch("))
        assertTrue(startBlock.contains("SipForegroundService.start(context)"))
    }
}
