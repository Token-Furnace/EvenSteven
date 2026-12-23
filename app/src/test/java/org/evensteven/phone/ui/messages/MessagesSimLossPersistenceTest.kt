package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.smsprovider.SmsEligibility
import org.evensteven.smsprovider.SmsSubscriptionCandidate
import org.evensteven.smsprovider.SmsSubscriptionEligibility
import org.evensteven.smsprovider.SmsSubscriptionEligibilityDecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Persistence-leg tests for the SIM-loss composer state (issue #41 AC2 user
 * leg): the draft and the block state survive rotation (saver round-trip at
 * the state-holder level) and a simulated process restart (persisted state
 * reloaded through the store seam, block re-derived from the persisted choice
 * plus current subscription state, never stale flags, never an auto-send).
 *
 * Pure JVM: no Android, no Compose; the store seam is the in-memory fake.
 */
class MessagesSimLossPersistenceTest {

    // ------------------------------------------------------------ fixtures (mirror MessagesSimLossTest)

    private fun candidate(
        subscriptionId: Int,
        smsCapable: Boolean = true,
        enabled: Boolean = true,
        slotIndex: Int = subscriptionId,
    ) = SmsSubscriptionCandidate(
        subscriptionId = subscriptionId,
        slotIndex = slotIndex,
        smsCapable = smsCapable,
        enabled = enabled,
    )

    private fun unique(candidate: SmsSubscriptionCandidate) =
        SmsSubscriptionEligibilityDecision.UniqueEligible(candidate)

    private fun stale(selectedSubscriptionId: Int) =
        SmsSubscriptionEligibilityDecision.SelectionStale(selectedSubscriptionId)

    private fun decide(
        candidates: List<SmsSubscriptionCandidate>,
        selectedSubscriptionId: Int?,
        eligibility: SmsEligibility = SmsEligibility.READY,
    ) = SmsSubscriptionEligibility.decide(candidates, selectedSubscriptionId, eligibility)

    /** Gate verdict for the chosen subscription against live candidates, exactly like the wiring. */
    private fun gateFor(chosenSubId: Int, candidates: List<SmsSubscriptionCandidate>): SimLossGate {
        val decision = decide(candidates, chosenSubId)
        return simLossBlock(decision, chosenSubId, "SIM $chosenSubId")
    }

    // ------------------------------------------------------------ (1) saver round-trip at state-holder level

    @Test
    fun latchCodecRoundTripsEveryField() {
        val reason = Blocked(SimLossReasonKind.SelectionStale, 7, "SIM 1")
        val latch = SimLossLatch(blocked = true, reason = reason, chosenLineId = "carrier:9", sendableAfterChoice = true)
        val decoded = decodeSimLossLatchSaveable(latch.encodeSaveable())
        assertNotNull(decoded)
        assertEquals(latch, decoded)
    }

    @Test
    fun latchCodecRoundTripsNotReadyReasonAndDefaults() {
        val reason = Blocked(SimLossReasonKind.NotReady("REVOKED"), lineLabel = "SIM 2")
        val latch = SimLossLatch(blocked = true, reason = reason)
        assertEquals(latch, decodeSimLossLatchSaveable(latch.encodeSaveable()))

        val clean = SimLossLatch()
        assertEquals(clean, decodeSimLossLatchSaveable(clean.encodeSaveable()))
    }

    @Test
    fun latchCodecRejectsWrongShapeAndUnknownReasonKind() {
        assertNull(decodeSimLossLatchSaveable(null))
        assertNull(decodeSimLossLatchSaveable(emptyList()))
        assertNull(decodeSimLossLatchSaveable(listOf("a", "b")))
        // Unknown kind tag must drop the whole latch (fall back to re-derivation).
        val saved = SimLossLatch(blocked = true, reason = Blocked(SimLossReasonKind.SelectionStale, 1, "L"))
            .encodeSaveable().toMutableList()
        saved[2] = "RenamedKind"
        assertNull("unknown reason kind must not resurrect a block", decodeSimLossLatchSaveable(saved))
        // Bad boolean slot.
        val bad = SimLossLatch().encodeSaveable().toMutableList()
        bad[1] = "maybe"
        assertNull(decodeSimLossLatchSaveable(bad))
    }

    @Test
    fun blockedCodecRoundTripsAndDropsUnknownKind() {
        val reason = Blocked(SimLossReasonKind.AmbiguousRequiresChoice, 3, "SIM 3")
        assertEquals(reason, decodeBlockedSaveable(reason.encodeSaveable()))
        assertNull(decodeBlockedSaveable(null))
        assertNull(decodeBlockedSaveable(listOf("Unknown", "", "")))
        assertNull(decodeBlockedSaveable(listOf("NoneEligible")))
    }

    @Test
    fun reasonKindTagsRoundTripKnownAndDropUnknown() {
        assertEquals(SimLossReasonKind.SelectionStale, decodeSimLossReasonKind("SelectionStale"))
        assertEquals(SimLossReasonKind.NoneEligible, decodeSimLossReasonKind("NoneEligible"))
        assertEquals(SimLossReasonKind.AmbiguousRequiresChoice, decodeSimLossReasonKind("AmbiguousRequiresChoice"))
        assertEquals(SimLossReasonKind.NotReady("NOT_HELD"), decodeSimLossReasonKind("NotReady:NOT_HELD"))
        assertNull(decodeSimLossReasonKind(null))
        assertNull(decodeSimLossReasonKind(""))
        assertNull(decodeSimLossReasonKind("Renamed"))
        assertNull(decodeSimLossReasonKind("NotReady:SOMETHING_ELSE"))
        // Tag encoding is stable and lossless for every kind.
        for (kind in listOf<SimLossReasonKind>(
                SimLossReasonKind.SelectionStale,
                SimLossReasonKind.NoneEligible,
                SimLossReasonKind.AmbiguousRequiresChoice,
                SimLossReasonKind.NotReady("UNAVAILABLE"),
        )) {
            assertEquals(kind, decodeSimLossReasonKind(kind.encodeTag()))
        }
    }

    @Test
    fun threadUiStateCodecRoundTripsTextFieldsAndDropsIsOnline() {
        val state = ThreadUiState(draft = "hi", sendError = "boom", actionMessageId = "m1", actionMessageKey = "m1#1", isOnline = true)
        val decoded = decodeThreadUiStateSaveable(state.encodeThreadSaveable())
        assertNotNull(decoded)
        assertEquals("hi", decoded?.draft)
        assertEquals("boom", decoded?.sendError)
        assertEquals("m1", decoded?.actionMessageId)
        assertEquals("m1#1", decoded?.actionMessageKey)
        assertFalse("availability must re-derive, never restore stale", decoded?.isOnline == true)
        assertNull(decodeThreadUiStateSaveable(null))
        assertNull(decodeThreadUiStateSaveable(listOf("a")))
    }

    @Test
    fun newMessageUiCodecRoundTripsAndFallsBackUnknownEnum() {
        val state = NewMessageUiState(
            selectedAccountId = "carrier:4", target = "+1555", body = "hello",
            errorText = "nope", selectedRegistration = RegistrationKind.REGISTERED, draftStarted = true,
        )
        val decoded = decodeNewMessageUiSaveable(state.encodeNewMessageUiSaveable())
        assertNotNull(decoded)
        assertEquals(state.selectedAccountId, decoded?.selectedAccountId)
        assertEquals(state.target, decoded?.target)
        assertEquals(state.body, decoded?.body)
        assertEquals(state.errorText, decoded?.errorText)
        assertEquals("a started draft keeps its sender after recreation (#820)", true, decoded?.draftStarted)
        assertEquals(RegistrationKind.REGISTERED, decoded?.selectedRegistration)
        assertNull(decodeNewMessageUiSaveable(null))
        assertNull(decodeNewMessageUiSaveable(listOf("a", "b")))
        val renamed = state.encodeNewMessageUiSaveable().toMutableList()
        renamed[4] = "SOME_RENAMED_KIND"
        assertEquals(RegistrationKind.UNREGISTERED, decodeNewMessageUiSaveable(renamed)?.selectedRegistration)
    }

    // The dialog's draft and #929's last-used sender: a started draft never changes line by itself.

    @Test
    fun storedDialogDraftStaysOnItsLostSimWhateverSenderWasUsedLast() {
        val typed = reduceNewMessageUiState(
            NewMessageUiState(selectedAccountId = "carrier:7", target = "+1555"), NewMessageUiEvent.BodyChanged("keep me")
        )
        val store = MemoryComposerSimLossStore()
        store.saveDialogRecord(typed.draftRecordOrNull())

        // Restart: SIM 7 is gone, the sender rule now says "home".
        val reopened = seedNewMessageUiState(NewMessageUiState(selectedAccountId = "home"), store.dialogRecord())
        assertEquals("carrier:7", withComposerSender(reopened, "home").selectedAccountId)
        assertEquals("+1555", reopened.target)
        assertEquals("keep me", reopened.body)
        assertTrue(gateFor(chosenSubId = 7, candidates = listOf(candidate(1))) is Blocked)

        // Only the user's own choice moves it.
        val chosen = reduceNewMessageUiState(
            reopened, NewMessageUiEvent.AccountSelected("carrier:1", RegistrationKind.REGISTERED)
        )
        assertEquals("carrier:1", chosen.selectedAccountId)
        assertEquals("keep me", chosen.body)
    }

    @Test
    fun untouchedOrSendingDialogStoresNoDraft() {
        val fresh = NewMessageUiState(selectedAccountId = "home")
        assertNull(fresh.draftRecordOrNull())
        assertEquals(fresh, seedNewMessageUiState(fresh, null))
        assertEquals(fresh, seedNewMessageUiState(fresh, DialogDraftRecord()))
        // A restart during the send must not offer the text a second time; a failure brings it back.
        val draft = fresh.copy(target = "600", body = "once", draftStarted = true)
        val sending = reduceNewMessageUiState(draft, NewMessageUiEvent.SendStarted)
        assertNull(sending.draftRecordOrNull())
        assertEquals(
            DialogDraftRecord("600", "once", "home"),
            reduceNewMessageUiState(sending, NewMessageUiEvent.SendFailed("no")).draftRecordOrNull()
        )
    }

    @Test
    fun simLossWordsNeverClaimNotSentWhenTheTextMayHaveLeft() {
        val lost = VoipMessageSendResult.Failed("carrier_send_subscription_lost")
        assertEquals("SIM 2", simLossFailure(lost, "SIM 2")?.lineLabel)
        assertNull(simLossFailure(lost.copy(mayHaveLeft = true), "SIM 2"))
        assertNull(simLossFailure(VoipMessageSendResult.Failed("no_sms_manager"), "SIM 2"))
    }

    // ------------------------------------------------------------ (2) restore re-derivation (process restart)

    @Test
    fun restoreWithChosenSimGoneStillBlocksNoSend() {
        // Before the restart: chosen subscription 7, it disappears.
        val latch = SimLossLatch(chosenLineId = "carrier:7")
        val gate = gateFor(chosenSubId = 7, candidates = listOf(candidate(1)))
        assertTrue("gate must block for the gone chosen SIM", gate is Blocked)

        val restored = simLossLatchRestored(latch.chosenLineId, gate)
        assertTrue("block latch must still be active after restart", restored.blocked)
        assertNotNull(restored.reason)
        assertEquals(SimLossReasonKind.SelectionStale, restored.reason?.reasonKind)
        assertEquals("carrier:7", restored.chosenLineId)
        assertFalse("no send while blocked", restored.sendable)
        assertFalse("restore must never arm an auto-send", restored.sendableAfterChoice)
    }

    @Test
    fun restoreKeepsPersistedLineChoiceAndRedDerivesReasonFromCurrentState() {
        val gone = gateFor(chosenSubId = 7, candidates = emptyList())
        val restored = simLossLatchRestored("carrier:7", gone)
        assertEquals("carrier:7", restored.chosenLineId)
        assertEquals(7, restored.reason?.selectedSubscriptionId)
        assertFalse(restored.sendable)
    }

    @Test
    fun restoreWithSimBackRequiresExplicitSendTapNoAutoSend() {
        // Chosen SIM 7 is back and uniquely eligible: gate Sendable.
        val gate = gateFor(chosenSubId = 7, candidates = listOf(candidate(7)))
        assertTrue(gate is Sendable)

        val restored = simLossLatchRestored("carrier:7", gate)
        assertFalse("restore must not leave a block", restored.blocked)
        assertNull(restored.reason)
        assertFalse(
            "restart with the SIM back must still require an explicit send tap",
            restored.sendableAfterChoice,
        )
        assertFalse(restored.sendable)

        // Only the explicit send action arms it.
        val afterTap = reduceSimLossLatch(restored, SimLossLatchEvent.OnSendDispatched(success = true))
        assertTrue(afterTap.sendableAfterChoice)
        assertTrue(afterTap.sendable)
    }

    @Test
    fun restoreWithoutAnyChoiceStaysFailClosedUnblockedButNeverArmed() {
        val gate = unique(candidate(5)).let { simLossBlock(it, chosenSubscriptionId = null, lineLabel = "SIM 5") }
        assertTrue(gate is Blocked)
        val restored = simLossLatchRestored(null, gate)
        assertTrue(restored.blocked)
        assertFalse(restored.sendableAfterChoice)

        val sendableGate = unique(candidate(5)).let { simLossBlock(it, chosenSubscriptionId = 5, lineLabel = "SIM 5") }
        assertTrue(sendableGate is Sendable)
        val clean = simLossLatchRestored(null, sendableGate)
        assertFalse(clean.blocked)
        assertFalse(clean.sendableAfterChoice)
        assertNull(clean.chosenLineId)
    }

    @Test
    fun restoreThenDifferentLineChoiceClearsOnlyOnExplicitChoiceAndSend() {
        val gone = gateFor(chosenSubId = 7, candidates = listOf(candidate(1)))
        var latch = simLossLatchRestored("carrier:7", gone)
        assertTrue(latch.blocked)

        // A different line chosen after the restart clears the block...
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("carrier:2"))
        assertFalse(latch.blocked)
        assertNull(latch.reason)
        assertEquals("carrier:2", latch.chosenLineId)
        // ...but the latch clears for send only on the explicit choice PLUS send action.
        assertFalse(latch.sendableAfterChoice)
        assertFalse(latch.sendable)
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched(success = true))
        assertTrue(latch.sendableAfterChoice)
        assertTrue(latch.sendable)
        // A failed dispatch keeps it unarmed.
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnLineChosen("carrier:3"))
        latch = reduceSimLossLatch(latch, SimLossLatchEvent.OnSendDispatched(success = false))
        assertFalse(latch.sendableAfterChoice)
        assertFalse(latch.sendable)
    }

    // ------------------------------------------------------------ (3) store seam: simulated process restart

    @Test
    fun storeRoundTripKeepsDraftAndLineChoiceAcrossRestart() {
        val store = MemoryComposerSimLossStore()
        val threadKey = "carrier:7|+1555"
        store.saveDraft(threadKey, "hello draft")
        store.saveChosenLineId(threadKey, "carrier:9")

        // Simulated process restart: a fresh holder reads the persisted record.
        assertEquals("hello draft", store.draft(threadKey))
        assertEquals("carrier:9", store.chosenLineId(threadKey))

        // Blank draft and null line are absent, not empty-string entries.
        store.saveDraft(threadKey, "")
        assertTrue(store.draft(threadKey).isEmpty())
        store.saveChosenLineId(threadKey, null)
        assertNull(store.chosenLineId(threadKey))

        store.saveDraft(threadKey, "again")
        store.saveChosenLineId(threadKey, "carrier:1")
        store.clear(threadKey)
        assertTrue(store.draft(threadKey).isEmpty())
        assertNull(store.chosenLineId(threadKey))
        // Other threads are untouched.
        store.saveDraft("other", "kept")
        store.clear(threadKey)
        assertEquals("kept", store.draft("other"))
    }

    @Test
    fun persistedStateReloadedWithSubscriptionGoneStillBlockedNoSend() {
        val store = MemoryComposerSimLossStore()
        val threadKey = "carrier:7|+1555"
        // Draft composed, chosen SIM 7 disappears, block latched before death.
        store.saveDraft(threadKey, "survive me")
        store.saveChosenLineId(threadKey, "carrier:7")

        // Process restart: reload the persisted record; subscription 7 is gone.
        val draft = store.draft(threadKey)
        val chosen = store.chosenLineId(threadKey)
        assertEquals("survive me", draft)
        assertEquals("carrier:7", chosen)
        val gate = gateFor(chosenSubId = 7, candidates = listOf(candidate(1)))
        val restored = simLossLatchRestored(chosen, gate)

        assertTrue("still blocked after restart with the SIM gone", restored.blocked)
        assertNotNull("plain-words reason available after restart", restored.reason)
        assertFalse("no send on restore", restored.sendable)
        assertFalse(restored.sendableAfterChoice)
        // Draft present (the holder seeds from the store).
        assertEquals("survive me", draft)
    }

    @Test
    fun persistedStateReloadedWithSimBackStillRequiresExplicitSend() {
        val store = MemoryComposerSimLossStore()
        val threadKey = "carrier:5|+1555"
        store.saveDraft(threadKey, "draft back")
        store.saveChosenLineId(threadKey, "carrier:5")

        val chosen = store.chosenLineId(threadKey)
        assertEquals("carrier:5", chosen)
        val gate = gateFor(chosenSubId = 5, candidates = listOf(candidate(5))) // SIM back, unique
        assertTrue(gate is Sendable)
        val restored = simLossLatchRestored(chosen, gate)
        assertFalse(restored.blocked)
        assertFalse("no auto-send on restore even with the SIM back", restored.sendableAfterChoice)
        assertFalse(restored.sendable)
        assertEquals("draft back", store.draft(threadKey))
    }

    @Test
    fun staleBlockFlagsNeverPersistedOnlyLineChoiceSurvives() {
        // Whatever the latch looked like (blocked with reason, armed after a
        // send), the persisted record carries only draft + line choice.
        val store = MemoryComposerSimLossStore()
        store.saveChosenLineId("t", "carrier:2")
        assertEquals("carrier:2", store.chosenLineId("t"))
        // There is no API to persist blocked/reason/sendableAfterChoice at all.
        val latch = SimLossLatch(blocked = true, reason = Blocked(SimLossReasonKind.SelectionStale, 2, "L"), sendableAfterChoice = true)
        val gone = gateFor(2, emptyList())
        val restored = simLossLatchRestored(store.chosenLineId("t"), gone)
        assertTrue(restored.blocked) // re-derived, not restored
        assertFalse(restored.sendableAfterChoice) // never armed by restore
    }

    // ------------------------------------------------------------ (4) wiring pins (JVM source pins, precedent InCallPendingVideoRecreationPinTest)

    private val messagesTab: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/messages/MessagesTab.kt")
    ).first { it.exists() }.readText()

    private val mainActivity: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    @Test
    fun threadSheetDraftAndLatchAreSaveableAcrossRecreation() {
        assertTrue(
            "thread sheet draft state must survive recreation via rememberSaveable",
            messagesTab.contains("var threadState by rememberSaveable(")
        )
        assertTrue(
            "thread sheet sim-loss latch must survive recreation via rememberSaveable",
            messagesTab.contains("var simLossLatch by rememberSaveable(")
        )
        assertFalse(
            "plain remember drops the draft on recreation",
            messagesTab.contains("var threadState by remember {")
        )
    }

    @Test
    fun latchRestoreRedDerivesBlockFromPersistedChoice() {
        assertTrue(
            "restore must re-derive through simLossLatchRestored",
            messagesTab.contains("simLossLatchRestored(")
        )
        assertTrue(
            "block flags must never be restored from the bundle",
            !messagesTab.contains("decodeSimLossLatchSaveable(it) ?: SimLossLatch()")
        )
    }

    @Test
    fun draftAndLineChoicePersistWriteThroughToStore() {
        assertTrue(
            "draft changes must persist write-through",
            messagesTab.contains("store.saveDraft(conversation.threadKey, threadState.draft)")
        )
        assertTrue(
            "line choice must persist write-through",
            messagesTab.contains("store.saveChosenLineId(conversation.threadKey, simLossLatch.chosenLineId)")
        )
    }

    /** The raw category is only known where the carrier send ends; afterwards it is already user text. */
    @Test
    fun simLossAtSendTimeIsMappedBeforeTheReasonBecomesUserText() {
        assertTrue(mainActivity.contains("simLossFailure(it, lineLabel)?.plain(app) ?:"))
        assertFalse(messagesTab.contains("mapCategory("))
    }

    @Test
    fun blockedComposerAlwaysSaysWhy() {
        assertEquals("SIM gone", simLossSendError(null, "Not confirmed", "SIM gone", "hi"))
        assertEquals("SIM gone", simLossSendError("Failed (x)", "Not confirmed", "SIM gone", "hi"))
        assertEquals("Not confirmed (x)", simLossSendError("Not confirmed (x)", "Not confirmed", "SIM gone", "hi"))
        // Choosing the same blocked line again clears the latch, but not the gate: the reason must stay.
        val gone = gateFor(chosenSubId = 7, candidates = listOf(candidate(1))) as Blocked
        val latch = reduceSimLossLatch(simLossLatchRestored("carrier:7", gone), SimLossLatchEvent.OnLineChosen("carrier:7"))
        assertNull(latch.reason)
        assertTrue(messagesTab.contains("simLossSendError(threadState.sendError, notConfirmed, gate.plain(context), threadState.draft)"))
        // Nothing left to send: the last text may just have left, so no "not sent".
        assertNull(simLossSendError(null, "Not confirmed", "SIM gone", ""))
    }

    @Test
    fun textSentFromAnotherLineComesBackWhenItFailed() {
        val failed = VoipMessageSendResult.Failed("Failed", storedInThread = true)
        fun draftAfter(sentFrom: String, res: VoipMessageSendResult) = reduceThreadUiState(
            ThreadUiState(), ThreadUiEvent.SendSettled("hi", res.seenFromThread(sentFrom, "carrier:7").toSendOutcome())
        ).draft
        assertEquals("hi", draftAfter("carrier:2", failed))
        assertEquals("its failed row is in this thread", "", draftAfter("carrier:7", failed))
        assertEquals("may have left", "", draftAfter("carrier:2", failed.copy(mayHaveLeft = true)))
    }

    /** Beside the modal dialog a press on the button is a press outside: it would drop the draft. */
    @Test
    fun chooseLineButtonIsInsideTheNewMessageDialog() {
        val slot = messagesTab.substringAfter("NewMessageDialogUi(").substringAfter("belowError = {", "")
        assertTrue(slot.substringBefore("\n    )\n").contains("messages_choose_line_new_message"))
    }

    @Test
    fun blockedRetryLeavesTheFailedRow() {
        val retry = messagesTab.substringAfter("onRetryMessage = retry@").substringBefore("shown.get()")
        assertTrue(retry.indexOf("if (gate is Blocked)") in 0 until retry.indexOf(".takeFailed("))
    }

    @Test
    fun retryEndsAnEarlierNotSentReasonButKeepsTheDraft() {
        val blocked = reduceThreadUiState(ThreadUiState(draft = "next"), ThreadUiEvent.SendFailed("SIM gone. Not sent"))
        val started = reduceThreadUiState(blocked, ThreadUiEvent.SendSucceeded(clearDraftOnSuccess = false))
        val settled = reduceThreadUiState(started, ThreadUiEvent.SendSettled("old", SendOutcome.Dispatched()))
        assertNull(settled.sendError)
        assertEquals("next", settled.draft)
        val retry = messagesTab.substringAfter("onRetryMessage = retry@").substringBefore("shown.get()")
        assertTrue(
            retry.indexOf("SendSucceeded(clearDraftOnSuccess = false)") in
                retry.indexOf(".takeFailed(")..retry.indexOf("onSend(")
        )
    }

    @Test
    fun threadCloseClearsPersistedState() {
        assertTrue(
            "closing the thread sheet must clear the persisted composer state",
            mainActivity.contains("composerStore.clear(threadKey)")
        )
        assertTrue(
            "new-message dialog open state must survive recreation",
            mainActivity.contains("var showNewMessageDialog by rememberSaveable")
        )
    }
}
