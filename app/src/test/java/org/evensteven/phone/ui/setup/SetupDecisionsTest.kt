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

    @Test
    fun knownTextingPackageSurvivesMissingOrBlankLabel() {
        val pkg = "example.sms"
        for (label in listOf(null, "", "   ")) {
            val state = snapshot(textingApp = SetupDecisions.textingAppLabel(pkg, label))
            assertEquals(pkg, state.textingAppLabel)
            assertTrue(state.showSmsRow)
            assertTrue(SetupDecisions.needsStep(SetupStep.TEXTS, state))
            assertFalse(SetupDecisions.needsStep(SetupStep.TEXTS, state.copy(noSim = true)))
        }
        assertEquals("Example", SetupDecisions.textingAppLabel(pkg, "Example"))
        assertNull(SetupDecisions.textingAppLabel(null, null))
    }

    @Test
    fun textsStepNeedsAnotherAppAndSkipsOnlyConfirmedAbsence() {
        fun shows(state: SetupSnapshot) = SetupDecisions.needsStep(SetupStep.TEXTS, state)
        assertTrue(shows(snapshot()))
        assertFalse(shows(snapshot(textingApp = null)))
        assertFalse(shows(snapshot().copy(noSim = true)))
        val heldWithoutLabel = snapshot(smsHeld = true, textingApp = null)
        assertFalse(shows(heldWithoutLabel))
        assertTrue(heldWithoutLabel.showSmsRow)
        assertFalse(snapshot(textingApp = null).showSmsRow)
        assertFalse(shows(snapshot(smsHeld = true)))
    }

    @Test
    fun unknownLockedAirplaneAndActiveEsimAreNotAbsence() {
        val absent = android.telephony.TelephonyManager.SIM_STATE_ABSENT
        fun absentOnly(states: List<Int>, count: Int? = 0, airplane: Boolean = false) =
            SetupDecisions.confirmedNoSim(airplane, count, states)
        assertTrue(absentOnly(listOf(absent, absent)))
        assertFalse(absentOnly(emptyList()))
        assertFalse(absentOnly(listOf(absent), count = null))
        assertFalse(absentOnly(listOf(absent), count = 1))
        assertFalse(absentOnly(listOf(absent), airplane = true))
        assertFalse(absentOnly(listOf(absent, android.telephony.TelephonyManager.SIM_STATE_PIN_REQUIRED)))
        val unknown = absentOnly(listOf(android.telephony.TelephonyManager.SIM_STATE_UNKNOWN))
        assertFalse(unknown)
        assertTrue(SetupDecisions.needsStep(SetupStep.TEXTS, snapshot().copy(noSim = unknown)))
    }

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
    fun freshInstallStartsAtWelcomeEvenWithRolesAndPermissions() {
        val done = snapshot(roleHeld = true, granted = all, smsHeld = true)
        val step = SetupDecisions.initialWizardStep(false, true, false, null)
        assertEquals(SetupStep.WELCOME, SetupDecisions.shownStep(requireNotNull(step), done))
    }

    @Test
    fun updatesNeverShowAndOnlyUnseenFreshInstallsResume() {
        val fresh = SetupDecisions.isFreshInstall(1000L, 1000L)
        val updated = SetupDecisions.isFreshInstall(1000L, 2000L)
        for (saved in SetupStep.entries + null) {
            assertNull(SetupDecisions.initialWizardStep(false, updated, false, saved))
            assertNull(SetupDecisions.initialWizardStep(true, fresh, false, saved))
            assertNull(SetupDecisions.initialWizardStep(false, fresh, true, saved))
            assertEquals(saved ?: SetupStep.WELCOME, SetupDecisions.initialWizardStep(false, fresh, false, saved))
        }
    }

    @Test
    fun dialerResultRequestsOnlyMissingHistoryUntilContinueAndNeverContactsOnSkip() {
        val history = listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        val contacts = Manifest.permission.READ_CONTACTS
        val state = snapshot(roleHeld = true, granted = all).copy(contactsAgreed = true)
        for (grants in listOf(history, history.take(1), history.takeLast(1), emptyList())) {
            for (allow in listOf(true, false)) {
                val requests = mutableListOf<List<String>>()
                SetupDecisions.requestAfterDialer(
                    fromWizard = true, isDefaultDialer = true, hasPermission = { it in grants },
                    contactsPermissionMissing = { true }, stillDefault = { true },
                    launch = { requests.add(it.toList()) },
                )
                val before = listOf(history - grants.toSet()).filter { it.isNotEmpty() }
                assertEquals(before, requests)
                var next: SetupStep? = null
                SetupDecisions.answerPermissions(allow, state, { requests.add(it) }, { next = it })
                if (allow) {
                    assertEquals(before + listOf(listOf(contacts)), requests)
                    assertNull(next)
                } else {
                    assertEquals(before, requests)
                    assertEquals(SetupStep.TEXTS, next)
                }
            }
        }
    }

    @Test
    fun ordinaryRoleResultStillRequestsContactsAndRechecksTheRole() {
        val history = listOf(Manifest.permission.READ_CALL_LOG, Manifest.permission.WRITE_CALL_LOG)
        fun capture(granted: List<String>, held: Boolean = true, stillHeld: Boolean = true): List<List<String>> {
            val requests = mutableListOf<List<String>>()
            SetupDecisions.requestAfterDialer(
                fromWizard = false, isDefaultDialer = held, hasPermission = { it in granted },
                contactsPermissionMissing = { true }, stillDefault = { stillHeld },
                launch = { requests.add(it.toList()) },
            )
            return requests
        }
        assertEquals(listOf(history + Manifest.permission.READ_CONTACTS), capture(emptyList()))
        assertEquals(listOf(listOf(Manifest.permission.READ_CONTACTS)), capture(history))
        assertTrue(capture(emptyList(), held = false).isEmpty())
        assertTrue(capture(emptyList(), stillHeld = false).isEmpty())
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
