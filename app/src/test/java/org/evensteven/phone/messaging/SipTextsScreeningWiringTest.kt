package org.evensteven.phone.messaging

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ES-SMS23 residual repair F production-seam pins for the SIP incoming-texts
 * screening wiring (host JVM cannot drive the receiver path; repo precedent:
 * TextsListWiringSourcePinTest).
 */
class SipTextsScreeningWiringTest {

    private fun source(vararg rels: String): String = rels.map { File(it) }
        .firstOrNull { it.exists() }?.readText().orEmpty()

    private fun engineSource(): String = source(
        "engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt",
        "src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt",
        "../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt",
        "../../engine-linphone/src/main/kotlin/org/evensteven/phone/sip/LinphoneEngine.kt",
    )

    private fun ucc(): String = source(
        "src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
        "app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt",
    )

    private fun helper(): String = source(
        "src/main/java/org/evensteven/phone/messaging/SipTextsScreening.kt",
        "app/src/main/java/org/evensteven/phone/messaging/SipTextsScreening.kt",
    )

    private fun repo(): String = source(
        "src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt",
        "app/src/main/java/org/evensteven/phone/messaging/VoipMessageRepository.kt",
    )

    @Test
    fun blockedBranchBlockedFolderSilentZeroNotification() {
        val source = ucc()
        val blocked = source.substringAfter("verdict.decision.blockedForSipTexts")
            .substringBefore("repository.receiveSipText(incoming)")
        assertTrue("blocked SIP text must reach the blocked folder", blocked.contains("storeBlockedSipText(incoming"))
        assertTrue("blocked decision must be audited line-attributed", blocked.contains("recordSipBlockedAudit("))
        assertTrue("blocked branch must stay silent", !blocked.contains("announceIncomingMessage"))
        assertTrue("blocked branch logs category-only reason", blocked.contains("reason?.name"))
    }

    @Test
    fun blockedStoreIdempotentReadRowZeroUnread() {
        val source = repo()
        val store = source.substringAfter("fun storeBlockedSipText(")
            .substringBefore("\n    /**\n     * Ties")
        assertTrue(store.contains("SIP_BLOCKED_THREAD_KEY"))
        assertTrue("blocked row is read: zero notification by construction", store.contains("isRead = true"))
        assertTrue(store.contains("externalId = rowId"))
    }

    @Test
    fun warnNoticeExactlyOnePerLineSenderStableId() {
        val source = helper()
        val notice = source.substringAfter("fun postSipTextsWarnNotice(")
            .substringBefore("private const val SIP_TEXTS_WARN_NOTIF_ID")
        assertTrue(notice.contains("setOnlyAlertOnce(true)"))
        assertTrue(notice.contains("\"sms-texts-warn:sip:\$accountId:\$sender\""))
        assertTrue(notice.contains("R.string.spam_warning, listName"))
        assertTrue("single chosen name, never per-list duplicates", notice.contains("listName)"))
        assertFalse("notice content never carries the message body", notice.contains(".body") || notice.contains("getContentText(body"))
    }

    @Test
    fun warnNoticeOnlyOnWarnAllowSingleListName() {
        val source = helper()
        val wiring = source.substringAfter("val warnListName = when {")
            .substringBefore("SipTextsVerdict(decision, warnListName)")
        assertTrue(wiring.contains("TextsListAction.Warn"))
        assertTrue(wiring.contains("AllowWarn"))
        assertTrue(wiring.contains("scan.warnListName"))
    }

    @Test
    fun warnNoticeFiresAfterNormalDeliveryExactlyOnce() {
        val source = ucc()
        val wiring = source.substringAfter("if (verdict.warnListName != null) {")
            .substringBefore("override fun onSipMessageStateChanged")
        assertTrue(wiring.contains("postSipTextsWarnNotice("))
        assertTrue(wiring.contains("verdict.warnListName"))
    }

    @Test
    fun sharedResolverOneNoLocalKeys() {
        val source = helper()
        val scan = source.substringAfter("internal fun sipTextsScan(")
            .substringBefore("internal fun screenIncomingSipText(")
        assertTrue(scan.contains("effectiveTextsChoiceFor(null, list.id)"))
        assertFalse(scan.contains("sms_texts_sim_"))
        assertFalse(scan.contains("sms_texts_choice_"))
        assertFalse(scan.contains("sms_texts_all_default"))
    }

    @Test
    fun manualExplicitSharedPerBoss958E() {
        val source = helper()
        val screen = source.substringAfter("internal fun screenIncomingSipText(")
            .substringBefore("internal fun senderDigitsOf(")
        assertTrue(screen.contains("withSharedCallScreeningLists(settings.screeningConfig)"))
        assertTrue(screen.contains("smsScreeningConfig"))
        assertTrue(screen.contains("decideSms(sms, config, scan.action)"))
    }

    @Test
    fun masterOffGateBeforeListRule() {
        val source = helper()
        assertTrue(source.contains("ScreeningRules.decideSms"))
        // master-off parity lives in the shared core: decideSms returns before
        // the list rule when !config.enabled; the SIP wiring threads config.enabled
        // exactly like the carrier configProvider.
        assertTrue(source.contains("settings.smsScreeningConfig"))
    }

    @Test
    fun unknownLineFailOpenNoMatch() {
        val source = helper()
        val scan = source.substringAfter("internal fun sipTextsScan(")
            .substringBefore("internal fun screenIncomingSipText(")
        assertTrue(scan.contains("line_unknown_fail_open"))
        assertTrue(scan.contains("SipTextsScan(null, null)"))
        assertTrue(scan.contains("invalid_line"))
    }

    @Test
    fun pendingFallbackParityCarrier() {
        val source = helper()
        val scan = source.substringAfter("internal fun sipTextsScan(")
            .substringBefore("internal fun screenIncomingSipText(")
        assertTrue(scan.contains("store_not_ready_normal_fallback"))
        assertTrue(scan.contains("all_bound_degraded_normal_fallback"))
        assertTrue(scan.contains("line_country_unknown"))
        assertTrue(scan.contains("sender_unattributable"))
        assertTrue(scan.contains("loadedNumbers[list.id] ?: continue"))
    }

    @Test
    fun savedAllowedEmergencyProtectionsWin() {
        val source = helper()
        val screen = source.substringAfter("internal fun screenIncomingSipText(")
            .substringBefore("internal fun senderDigitsOf(")
        assertTrue(screen.contains("screeningIdentity("))
        assertTrue(screen.contains("CallerIdentity.ContactsUnavailable"))
        assertTrue(screen.contains("homeCountry(context)"))
    }

    @Test
    fun carrierAllowPathByteUnchanged() {
        val source = ucc()
        val allow = source.substringAfter("repository.receiveSipText(incoming)")
            .substringBefore("// ES-SMS23 repair F WARN")
        assertTrue(allow.contains("SipTextKept.STORED -> {"))
        assertTrue(allow.contains("announceIncomingMessage(text)"))
        assertTrue(allow.contains("SipTextKept.HELD -> {"))
        assertTrue(allow.contains("SipTextKept.MEMORY_ONLY -> {"))
    }

    @Test
    fun categoryOnlyLogsNoDigitsOrBody() {
        val source = helper()
        assertTrue(source.contains("SIP_TEXTS category=scan matches="))
        val scanLog = source.substringAfter("SIP_TEXTS category=scan")
            .substringBefore("\n")
        assertFalse(scanLog.contains("sender"))
        assertFalse(scanLog.contains("body"))
    }

    @Test
    fun auditLineAttributedCategoryOnly() {
        val source = helper()
        val audit = source.substringAfter("fun recordSipBlockedAudit(")
        assertTrue(audit.contains("RingAccountKeys.sip(accountId)"))
        assertTrue(audit.contains("BLOCKED"))
        assertTrue(audit.contains("evensteven_sip_blocked_audit"))
        assertFalse(audit.contains(".body"))
    }

    @Test
    fun engineLogsRawReceiptOnlySingleDecision() {
        val source = engineSource()
        assertTrue("raw receipt logged", source.contains("log(\"<- SIP MESSAGE received\")"))
        assertTrue("pass-through unchanged", source.contains("listener.onSipMessageReceived("))
        assertFalse("no duplicate screening invoke in the engine", source.contains("sipTextsGateCategory"))
        assertFalse("engine never screens itself", source.contains("screenIncomingSipText"))
    }

    @Test
    fun singleDecisionPointEffectPathOnly() {
        val source = ucc()
        val calls = Regex("screenIncomingSipText\\(").findAll(source).count()
        assertEquals("the decision core is invoked exactly once, effect path only", 1, calls)
        assertFalse("no engine observer left in the app wiring", source.contains("sipTextsGateCategoryOf"))
    }

    @Test
    fun blockedFolderConsumersExtendedProviderOwnedPattern() {
        val main = source(
            "src/main/java/org/evensteven/phone/ui/MainActivity.kt",
            "app/src/main/java/org/evensteven/phone/ui/MainActivity.kt",
        )
        val tab = source(
            "src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt",
            "app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt",
        )
        val list = source(
            "src/main/java/org/evensteven/phone/ui/messages/MessagesThreadList.kt",
            "app/src/main/java/org/evensteven/phone/ui/messages/MessagesThreadList.kt",
        )
        assertTrue("merged list keeps the sip blocked folder row", main.contains("sipBlockedFolder"))
        assertTrue("close-only thread detection extended", tab.contains("sipBlockedKey"))
        assertTrue("thread list trash suppressed for blocked rows", list.contains("SIP_BLOCKED_THREAD_KEY"))
        assertTrue("blocked folder send refused", main.contains("sipBlockedThread"))
    }

    @Test
    fun blockedStoreFailedAuditedDistinctlyNeverFalseBlocked() {
        val source = ucc()
        val blocked = source.substringAfter("verdict.decision.blockedForSipTexts")
            .substringBefore("repository.receiveSipText(incoming)")
        assertTrue("store failure audited distinctly", blocked.contains("auditBlockedStoreFailed("))
        assertTrue("BLOCKED audit only the confirmed branch", blocked.contains("BlockedStoreResult.Confirmed ->"))
        val queued = blocked.substringAfter("QueuedForRetry -> {").substringBefore("}")
        assertFalse("queued branch never audits BLOCKED", queued.contains("recordSipBlockedAudit"))
        assertTrue("queued branch says why", queued.contains("onSipLog"))
    }
}
