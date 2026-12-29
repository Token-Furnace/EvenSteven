package org.evensteven.phone.ui

import androidx.compose.runtime.mutableStateOf
import org.evensteven.phone.data.RoleConsent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element

/** Unheld roles need an explicit request; held roles authorize only their active role paths. */
class RoleConsentTest {

    private val shown = mutableStateOf<RoleConsent?>(null)
    private val launched = mutableListOf<RoleConsent>()
    private val saved = mutableMapOf<RoleConsent, Boolean>()
    private val gate = RoleConsentGate(shown, save = { c, agreed -> saved[c] = agreed }) { launched += it }

    @Test
    fun inlineSetupDisclosureUsesTheSameGateWithoutOpeningAnotherDialog() {
        gate.answerSetupCalls(false)
        assertEquals(false, saved[RoleConsent.CALLS])
        assertTrue(launched.isEmpty())
        assertNull(shown.value)

        gate.answerSetupCalls(true)
        assertEquals(true, saved[RoleConsent.CALLS])
        assertEquals(listOf(RoleConsent.CALLS), launched)
        assertNull(shown.value)
    }

    @Test
    fun setupCannotAnswerAPendingTextsDialog() {
        gate.request(RoleConsent.TEXTS)
        gate.answerSetupCalls(true)
        assertEquals(RoleConsent.TEXTS, shown.value)
        assertTrue(saved.isEmpty())
        assertTrue(launched.isEmpty())
    }

    @Test
    fun aRequestOnlyShowsTheExplanation() {
        RoleConsent.entries.forEach {
            gate.request(it)
            assertEquals(it, shown.value)
        }
        assertTrue(launched.isEmpty())
    }

    @Test
    fun agreeRequestsThatRoleOnce() {
        RoleConsent.entries.forEach {
            gate.request(it)
            gate.agree()
            gate.agree()
            assertNull(shown.value)
        }
        assertEquals(RoleConsent.entries.toList(), launched)
        assertEquals(RoleConsent.entries.associateWith { true }, saved)
    }

    @Test
    fun notNowRequestsNothingAndTheNextTapAsksAgain() {
        gate.request(RoleConsent.TEXTS)
        gate.notNow()
        gate.agree()
        assertNull(shown.value)
        assertTrue(launched.isEmpty())
        gate.request(RoleConsent.TEXTS)
        assertEquals(RoleConsent.TEXTS, shown.value)
    }

    @Test
    fun roleChoiceControlsContactAccessAndIsRemovedWithTheRole() {
        val store = source("src/main/java/org/evensteven/phone/data/RoleConsentStore.kt").readText()
        val access = store.substringAfter("fun contactsAccess(").substringBefore("\n    }")
        assertTrue(access.contains("contactsAccessForRoles("))
        assertTrue(access.contains("phoneRoleHeld = isRoleHeld(context, RoleConsent.CALLS)"))
        assertTrue(access.contains("smsRoleHeld = isRoleHeld(context, RoleConsent.TEXTS)"))
        // The saved answer only decides on the pop-up.
        assertFalse(access.contains("_contacts"))
        assertFalse(access.contains("agreedOnScreen"))
    }

    @Test
    fun consentBodiesHaveOneBulletPerUse() {
        val strings = source("src/main/res/values/strings.xml").readLines()
        for ((role, count) in listOf("calls" to 2, "texts" to 3)) {
            val body = strings.single { it.contains("name=\"role_consent_${role}_body\"") }
            assertEquals(count, body.split("\\n").count { it.startsWith("• ") })
            assertFalse(body.contains("REAL bullets"))
        }
    }

    private fun source(path: String) = listOf(File(path), File("app/$path")).first { it.exists() }

    @Test
    fun everyRoleRequestInTheAppGoesThroughTheGate() {
        val callers = source("src/main/java").walk().filter { it.extension == "kt" }
            .associateWith { it.readText() }
        fun uses(text: String) = callers.entries.sumOf { it.value.split(text).size - 1 }
        val main = callers.entries.single { it.key.name == "MainActivity.kt" }.value

        // Defined once, called once: from the gate.
        assertEquals(2, uses("launchDefaultDialerRequest"))
        assertEquals(2, uses("launchSmsRoleRequest"))
        val gateBody = main.substringAfter("RoleConsentGate(\n").substringBefore("val requestDefaultDialer")
        assertTrue(gateBody.contains("RoleConsent.CALLS -> launchDefaultDialerRequest()"))
        assertTrue(gateBody.contains("RoleConsent.TEXTS -> launchSmsRoleRequest()"))
        // Nothing else creates or launches a request: the setup wizard only
        // probes whether the dialer-role request can be created at all
        // (SetupWizard.kt readSnapshot) and never launches one.
        assertEquals(2, uses("DefaultDialerHelper.createRequestDefaultDialerIntent("))
        val wizard = callers.entries.single { it.key.name == "SetupWizard.kt" }.value
        assertTrue(wizard.contains("createRequestDefaultDialerIntent(context) != null"))
        assertFalse(wizard.contains("defaultDialerLauncher.launch("))
        assertEquals(1, uses("SmsRoleSupportHolder.requestIntent("))
        assertEquals(1, uses("defaultDialerLauncher.launch("))
        assertEquals(2, uses("smsRoleLauncher.launch("))
        val dialer = main.substringAfter("val launchDefaultDialerRequest").substringBefore("val requestScreeningRole")
        val sms = main.substringAfter("val launchSmsRoleRequest").substringBefore("val shownRoleConsent")
        assertTrue(dialer.contains("defaultDialerLauncher.launch("))
        assertEquals(3, sms.split("smsRoleLauncher.launch(").size)
    }

    private fun function(path: String, name: String) =
        source("src/main/java/org/evensteven/phone/$path").readText()
            .substringAfter("fun $name(").substringBefore("\n    }")

    @Test
    fun callHistoryNeedsThePhoneRoleAndCallLogPermission() {
        val access = function("telecom/DefaultDialerHelper.kt", "hasCallLogAccess").substringBefore("\n\n")
        assertTrue(access.contains("phoneRoleHeld = isDefaultDialer(context)"))
        assertTrue(access.contains("readPermissionGranted = context.checkSelfPermission(Manifest.permission.READ_CALL_LOG)"))
        assertFalse(access.contains("RoleConsentStore.isAgreed"))
        // Both readers of Android's call log ask that one question, not the permission alone.
        val repository = "data/UnifiedCallLogRepository.kt"
        assertTrue(function(repository, "wasRecentlyDialled").contains("simHistoryAllowed = DefaultDialerHelper.hasCallLogAccess(appContext)"))
        assertTrue(function(repository, "readSystemCellularLogs").contains("if (!DefaultDialerHelper.hasCallLogAccess(appContext)) return emptyList()"))
        assertFalse(source("src/main/java/org/evensteven/phone/$repository").readText().contains("permission.READ_CALL_LOG"))
    }

    @Test
    fun simTextHistoryNeedsTheTextingRoleAndRoleChoice() {
        val history = "sms/ProofCarrierSmsHistorySupport.kt"
        listOf("loadHistory", "blockedMessages", "conversations").forEach {
            assertTrue(it, function(history, it).contains("isSmsRoleHeld() || !textsAgreed(context)"))
        }
    }

    @Test
    fun heldTextsStayQueuedWithoutTheTextingRole() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        listOf("surfaceHeldQueue", "notifyHeldTexts").forEach {
            // First statement: before the queue is opened, so nothing is shown or marked.
            assertTrue(it, runtime.substringAfter("fun $it(context: Context) {\n").trimStart().startsWith("if (!mayShowHeldTexts(context)) return"))
        }
        val may = runtime.substringAfter("fun mayShowHeldTexts(").substringBefore("\n\n")
        assertTrue(may.contains("AndroidSmsRoleGate(context).isSmsRoleHeld() &&"))
        assertTrue(may.contains("RoleConsentStore.isAgreed(context, RoleConsent.TEXTS)"))
    }

    @Test
    fun heldSmsRoleDoesNotHideSenderOrBodyBeforeFirstAppOpen() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        val start = runtime.indexOf("internal fun postCarrierAlert(")
        val end = runtime.indexOf("\ninternal fun postRefusedSmsAlert(", start)
        assertTrue("carrier alert function delimiters", start >= 0 && end > start)
        val alert = runtime.substring(start, end)
        assertFalse(alert.contains("RoleConsentStore.isAgreed"))
        assertTrue(alert.contains("if (!AndroidSmsRoleGate(context).isSmsRoleHeld()) return false"))
        assertTrue(alert.contains("setContentTitle(from)"))
        assertTrue(alert.contains("setContentText(if (warning != null) warning else body.take(120))"))
    }

    @Test
    fun classZeroFlashTextIsShownForHeldSmsRole() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        val flash = runtime.indexOf("if (flashText) {")
        assertTrue(flash in 0 until runtime.indexOf("FlashSms.showText("))
        assertTrue(runtime.indexOf("DurableSmsDelivery(") > flash)
        // #1513: the same while the app's own database is down.
        val databaseDown = runtime.substringAfter("private fun deliverWithoutPrivateDatabase(").substringBefore("\n}\n")
        assertTrue(databaseDown.contains("if (flashText && !blocked && FlashSms.showText("))
    }

    @Test
    fun aTextThatCouldNotBeSavedIsStillShown() {
        val runtime = source("src/main/java/org/evensteven/phone/sms/eligibility/AndroidSmsDeliveryRuntime.kt").readText()
        // That notice may be the only copy, so it never waits on role consent.
        val failure = runtime.substringAfter("internal fun postCarrierStorageFailureAlert(").substringBefore("private fun queueHeldText(")
        val refused = runtime.substringAfter("internal fun postRefusedSmsAlert(").substringBefore("internal fun postCarrierSendResult(")
        assertFalse(failure.contains("RoleConsentStore"))
        assertFalse(refused.contains("RoleConsentStore"))
    }

    @Test
    fun aPictureFinishedAfterTheSwitchIsNotParsedReadOrAcknowledged() {
        val fetched = source("src/main/java/org/evensteven/phone/sms/eligibility/MmsLive.kt").readText()
            .substringAfter("\"org.evensteven.phone.MMS_FETCHED\" ->").substringBefore("else -> log(\"ACK")
        val gate = fetched.indexOf("if (!AndroidSmsRoleGate(c).isSmsRoleHeld()) {\n                    log(\"FETCH category=role_lost\")")
        assertTrue(gate >= 0)
        // Not silent (the user is told), but without the sender or any content.
        val lost = fetched.substring(gate).substringBefore("                }\n")
        assertTrue(lost.contains("postNoticeWithoutContent(c, c.getString(R.string.messages_mms_picture_not_downloaded))"))
        assertTrue(lost.trimEnd().endsWith("return"))
        listOf("readBoundedFile", "notifyDownloadFailed", "contentResolver", "sendMultimediaMessage").forEach {
            assertTrue(it, fetched.indexOf(it) > gate)
        }
    }

    @Test
    fun settingsHasNoRecordingSwitch() {
        val settings = source("src/main/java/org/evensteven/phone/ui/settings/SettingsAppearanceSections.kt").readText()
        assertFalse(settings.contains("R.string.recording_title"))
        assertFalse(settings.contains("settings_recording_switch"))
        assertTrue(source("src/main/res/raw/privacy_notice.txt").readText().contains("This version cannot record calls."))
    }

    @Test
    fun thePrivacyTextsMatchScreeningAndRecording() {
        val kept = source("src/main/java/org/evensteven/phone/data/UnifiedCallLogRepository.kt").readText()
            .substringAfter("MAX_SCREENED_CALLS = ").substringBefore("\n")
        val policy = listOf(File("../PRIVACY.md"), File("PRIVACY.md")).first { it.exists() }
        listOf(source("src/main/res/raw/privacy_notice.txt"), policy).forEach {
            val text = it.readText()
            assertTrue(it.name, text.contains("This version cannot record calls."))
            assertTrue(it.name, text.contains("For the newest $kept calls it blocked or silenced, it keeps the time, the reason"))
            assertFalse(it.name, text.contains("no screening history"))
        }
    }
}
