package org.evensteven.phone.ui.messages

import org.evensteven.phone.messaging.VoipMessageSendResult
import org.evensteven.phone.model.AccountStatus
import org.evensteven.phone.model.RegistrationState
import org.evensteven.phone.model.SipAccount
import org.evensteven.phone.model.VoipConversation
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageDirection
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import java.util.TimeZone

/**
 * regression tests for the pure Messages UI logic extracted from
 * MessagesTab.kt into MessagesState.kt (pure state/events/reducers) and
 * MessagesMapping.kt (model -> UI mapping).
 *
 * Semantics pinned here are the original inline ones: lists are never sorted
 * (input order verbatim, equal timestamps and duplicates kept), draft send
 * trims and preserves the draft on failure, status indicators / retry /
 * error detail are outgoing-only, missing account status is UNREGISTERED,
 * and a missing account label falls back to "SIP".
 *
 * Note: this UI has no Android permission APIs; "offline/denied" states are
 * purely account == null / disabled / not REGISTERED.
 */
class MessagesRegressionTest {

    // ------------------------------------------------------------ fixtures

    private fun account(
        id: String = "acc-1",
        enabled: Boolean = true,
        displayName: String = "Office",
        username: String = "alice",
        domain: String = "pbx.local",
    ) = SipAccount(
        id = id,
        displayName = displayName,
        username = username,
        password = "secret",
        domain = domain,
        enabled = enabled,
    )

    private fun status(accountId: String, state: RegistrationState) = AccountStatus(accountId, state)

    private fun statuses(vararg entries: AccountStatus): Map<String, AccountStatus> =
        entries.associateBy { it.accountId }

    private fun registeredStatus(accountId: String = "acc-1") =
        status(accountId, RegistrationState.REGISTERED)

    private fun conversation(
        threadKey: String = "acc-1|alice@pbx.local",
        accountId: String = "acc-1",
        displayName: String = "Alice",
        lastTimestampMs: Long = 1_000L,
        unreadCount: Int = 0,
    ) = VoipConversation(
        threadKey = threadKey,
        accountId = accountId,
        remoteAddress = "alice@pbx.local",
        remoteDisplayName = displayName,
        lastMessagePreview = "preview-$threadKey",
        lastTimestampMs = lastTimestampMs,
        unreadCount = unreadCount,
        transport = VoipMessageTransport.SIP_SIMPLE,
    )

    private fun message(
        id: String = "msg-1",
        body: String = "hello",
        timestampMs: Long = 1_000L,
        direction: VoipMessageDirection = VoipMessageDirection.INCOMING,
        msgStatus: VoipMessageStatus = VoipMessageStatus.RECEIVED,
        errorDetail: String = "",
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    ) = VoipMessage(
        id = id,
        threadKey = "acc-1|alice@pbx.local",
        accountId = "acc-1",
        remoteAddress = "alice@pbx.local",
        remoteDisplayName = "Alice",
        body = body,
        direction = direction,
        status = msgStatus,
        transport = transport,
        timestampMs = timestampMs,
        errorDetail = errorDetail,
    )

    private fun outgoing(
        id: String = "out-1",
        body: String = "hello",
        timestampMs: Long = 1_000L,
        msgStatus: VoipMessageStatus = VoipMessageStatus.SENT,
        errorDetail: String = "",
        transport: VoipMessageTransport = VoipMessageTransport.SIP_SIMPLE,
    ) = message(id, body, timestampMs, VoipMessageDirection.OUTGOING, msgStatus, errorDetail, transport)

    private fun incoming(
        id: String = "in-1",
        body: String = "hello",
        timestampMs: Long = 1_000L,
        msgStatus: VoipMessageStatus = VoipMessageStatus.RECEIVED,
        errorDetail: String = "",
    ) = message(id, body, timestampMs, VoipMessageDirection.INCOMING, msgStatus, errorDetail)

    private fun onlineThreadState(draft: String = "", sendError: String? = null) =
        ThreadUiState(draft = draft, sendError = sendError, isOnline = true)

    private fun newMessageState(
        selectedAccountId: String = "acc-1",
        target: String = "bob@pbx.local",
        body: String = "hi there",
        errorText: String? = null,
        selectedRegistration: RegistrationKind = RegistrationKind.REGISTERED,
    ) = NewMessageUiState(selectedAccountId, target, body, errorText, selectedRegistration)

    // ------------------------------------------------------------ stable ordering

    @Test
    fun threadListItemsPreserveInputOrderWithoutSortingByTimestamp() {
        val input = listOf(
            conversation(threadKey = "k-mid", lastTimestampMs = 300L),
            conversation(threadKey = "k-old", lastTimestampMs = 100L),
            conversation(threadKey = "k-new", lastTimestampMs = 200L),
        )
        val items = input.toThreadListItems(emptyList(), emptyMap())
        assertEquals(listOf("k-mid", "k-old", "k-new"), items.map { it.threadKey })
        // Raw timestamps ride along untouched.
        assertEquals(listOf(300L, 100L, 200L), items.map { it.timestampMs })
    }

    @Test
    fun messageItemsPreserveInputOrderWithoutSortingByTimestamp() {
        val input = listOf(
            message(id = "m2", body = "second", timestampMs = 200L),
            message(id = "m1", body = "first", timestampMs = 100L),
            message(id = "m3", body = "third", timestampMs = 300L),
        )
        val items = input.toMessageItems()
        assertEquals(listOf("m2", "m1", "m3"), items.map { it.id })
        assertEquals(listOf("second", "first", "third"), items.map { it.body })
    }

    @Test
    fun equalTimestampConversationsBothPreservedInOriginalRelativeOrder() {
        val input = listOf(
            conversation(threadKey = "k-a", lastTimestampMs = 500L),
            conversation(threadKey = "k-b", lastTimestampMs = 500L),
            conversation(threadKey = "k-c", lastTimestampMs = 500L),
        )
        val items = input.toThreadListItems(emptyList(), emptyMap())
        assertEquals(3, items.size)
        assertEquals(listOf("k-a", "k-b", "k-c"), items.map { it.threadKey })
    }

    @Test
    fun equalTimestampMessagesBothPreservedInOriginalRelativeOrder() {
        val input = listOf(
            message(id = "m-a", body = "alpha", timestampMs = 700L),
            message(id = "m-b", body = "beta", timestampMs = 700L),
        )
        val items = input.toMessageItems()
        assertEquals(2, items.size)
        assertEquals(listOf("alpha", "beta"), items.map { it.body })
    }

    // ------------------------------------------------------------ duplicates

    @Test
    fun duplicateMessagesWithIdenticalContentAreBothPreserved() {
        val items = listOf(
            outgoing(id = "dup-1", body = "same", timestampMs = 900L),
            outgoing(id = "dup-2", body = "same", timestampMs = 900L),
        ).toMessageItems()
        assertEquals(2, items.size)
        assertEquals(listOf("same", "same"), items.map { it.body })
        assertNotEquals(items[0].stableKey, items[1].stableKey)
    }

    @Test
    fun duplicateMessageIdsBothPresentWithDistinctDeterministicStableKeys() {
        val dup = message(id = "same-id", body = "twice", timestampMs = 900L)
        val items = listOf(dup, dup).toMessageItems()
        assertEquals(2, items.size)
        // Raw id stays raw (delete/copy act on it); keys are disambiguated.
        assertEquals(listOf("same-id", "same-id"), items.map { it.id })
        assertEquals("same-id", items[0].stableKey)
        assertEquals("same-id#1", items[1].stableKey)
        assertNotEquals(items[0].stableKey, items[1].stableKey)
        // Stable: re-mapping the same input yields the same keys in the same order.
        assertEquals(items.map { it.stableKey }, listOf(dup, dup).toMessageItems().map { it.stableKey })
    }

    @Test
    fun stableMessageKeysKeepBareIdFirstAndSuffixLaterOccurrences() {
        assertEquals(
            listOf("a", "b", "a#1", "a#2"),
            stableMessageKeys(listOf("a", "b", "a", "a")),
        )
        assertEquals("x", stableMessageKey("x", 0))
        assertEquals("x#1", stableMessageKey("x", 1))
        assertEquals("x#2", stableMessageKey("x", 2))
    }

    @Test
    fun stableMessageKeysSurviveAdversarialIdsCollidingWithGeneratedKeys() {
        // A genuine id equal to a generated "<id>#1" key must not collide.
        val keys = stableMessageKeys(listOf("a", "a#1", "a"))
        assertEquals(3, keys.size)
        assertEquals(3, keys.toSet().size)
        assertEquals("a", keys[0])
        assertEquals("a#1", keys[1])
    }

    @Test
    fun stableMessageKeyRejectsNegativeOccurrenceIndex() {
        assertThrows(IllegalArgumentException::class.java) { stableMessageKey("x", -1) }
    }

    @Test
    fun duplicateConversationThreadKeysBothPreservedWithOriginalKeys() {
        // Original LazyColumn keyed rows on threadKey verbatim; mapping keeps
        // both rows and does not invent disambiguation for conversations.
        val conv = conversation(threadKey = "k-dup")
        val items = listOf(conv, conv).toThreadListItems(emptyList(), emptyMap())
        assertEquals(2, items.size)
        assertEquals(listOf("k-dup", "k-dup"), items.map { it.key })
    }

    @Test
    fun longPressResolvesDuplicateIdMessagesByStableKeyIndividually() {
        val items = listOf(
            message(id = "x", body = "first copy"),
            message(id = "x", body = "second copy"),
        ).toMessageItems()

        var state = ThreadUiState()
        state = reduceThreadUiState(
            state,
            ThreadUiEvent.MessageLongPressed(messageId = "x", stableKey = items[1].stableKey),
        )
        assertEquals("second copy", resolveActionMessage(items, state)?.body)

        state = reduceThreadUiState(state, ThreadUiEvent.ActionDismissed)
        assertFalse(state.hasActionMessage)
        assertNull(resolveActionMessage(items, state))
    }

    // ------------------------------------------------------------ drafts / thread composer

    @Test
    fun blankDraftCannotSend() {
        for (draft in listOf("", "   ", "\t\n ")) {
            assertFalse("draft='$draft' must not be sendable", onlineThreadState(draft = draft).canSend)
            assertNull(onlineThreadState(draft = draft).draftForSendOrNull())
        }
    }

    @Test
    fun nonBlankDraftCanSendWhenOnlineAndIsTrimmedForSending() {
        val state = onlineThreadState(draft = "  hi  ")
        assertTrue(state.canSend)
        assertEquals("hi", state.trimmedDraft)
        assertEquals("hi", state.draftForSendOrNull())
        assertEquals("hi", trimForSend("  hi  "))
    }

    @Test
    fun whitespaceOnlyDraftTrimsToEmptyAndCannotSend() {
        val state = onlineThreadState(draft = "  \t\n ")
        assertEquals("", state.trimmedDraft)
        assertFalse(state.canSend)
        assertNull(state.draftForSendOrNull())
    }

    @Test
    fun draftChangedUpdatesDraftAndClearsSendError() {
        val failed = onlineThreadState(draft = "old", sendError = "boom")
        val changed = reduceThreadUiState(failed, ThreadUiEvent.DraftChanged("new text"))
        assertEquals("new text", changed.draft)
        assertNull(changed.sendError)
    }

    @Test
    fun successfulComposerSendClearsDraftAndError() {
        val sending = onlineThreadState(draft = "  hi  ", sendError = "previous")
        val sent = reduceThreadUiState(sending, ThreadUiEvent.SendSucceeded())
        assertEquals("", sent.draft)
        assertNull(sent.sendError)
    }

    @Test
    fun successfulRetryKeepsDraftAndClearsError() {
        // Original retry path only cleared/set sendError; the draft survived.
        val sending = onlineThreadState(draft = "draft in progress", sendError = "previous")
        val sent = reduceThreadUiState(
            sending,
            ThreadUiEvent.SendSucceeded(clearDraftOnSuccess = false),
        )
        assertEquals("draft in progress", sent.draft)
        assertNull(sent.sendError)
    }

    @Test
    fun failedSendPreservesDraftAndSetsError() {
        val sending = onlineThreadState(draft = "  hi  ")
        val failed = reduceThreadUiState(sending, ThreadUiEvent.SendFailed("network down"))
        assertEquals("  hi  ", failed.draft)
        assertEquals("network down", failed.sendError)
        assertEquals("network down", failed.visibleSendError)
    }

    @Test
    fun sendOutcomeReceivedAppliesDispatchedAndFailedLikeOriginalHandlers() {
        val sending = onlineThreadState(draft = "  hi  ", sendError = "previous")

        val dispatched = applyThreadSendOutcome(sending, SendOutcome.Dispatched(), clearDraftOnSuccess = true)
        assertEquals("", dispatched.draft)
        assertNull(dispatched.sendError)

        val dispatchedRetry = applyThreadSendOutcome(sending, SendOutcome.Dispatched(), clearDraftOnSuccess = false)
        assertEquals("  hi  ", dispatchedRetry.draft)
        assertNull(dispatchedRetry.sendError)

        val failed = applyThreadSendOutcome(sending, SendOutcome.Failed("boom"), clearDraftOnSuccess = true)
        assertEquals("  hi  ", failed.draft)
        assertEquals("boom", failed.sendError)
    }

    @Test
    fun threadCanSendAndCanCallRequireOnlineState() {
        assertTrue(onlineThreadState(draft = "hi").canSend)
        assertTrue(onlineThreadState(draft = "hi").canCall)

        val offline = ThreadUiState(draft = "hi", isOnline = false)
        assertFalse(offline.canSend)
        assertFalse(offline.canCall)

        // Going offline/online via the event flips both together.
        val flipped = reduceThreadUiState(offline, ThreadUiEvent.IsOnlineChanged(true))
        assertTrue(flipped.canSend)
        assertTrue(flipped.canCall)
    }

    // ------------------------------------------------------------ empty states

    @Test
    fun carrierInitialReadMovesFromPendingToLoadingToSuccessfulEmpty() {
        val initialPending = initialCarrierReadIsPending(
            messagesSelected = true,
            readGeneration = 0,
            providerAvailable = true,
        )
        assertTrue(initialPending)
        assertEquals(
            EmptyThreadListPresentation.LOADING,
            emptyThreadListPresentation(null, carrierLoading = initialPending, carrierReadCompleted = false),
        )

        // MainActivity starts the read and stamps its generation before exposing completion.
        assertFalse(initialCarrierReadIsPending(true, readGeneration = 1, providerAvailable = true))
        assertEquals(
            EmptyThreadListPresentation.LOADING,
            emptyThreadListPresentation(null, carrierLoading = true, carrierReadCompleted = false),
        )
        assertEquals(
            EmptyThreadListPresentation.EMPTY,
            emptyThreadListPresentation(null, carrierLoading = false, carrierReadCompleted = true),
        )
    }

    @Test
    fun carrierFailureAndKnownStatesNeverBecomeFalseEmpty() {
        assertEquals(
            EmptyThreadListPresentation.STATE_CARD,
            emptyThreadListPresentation(CarrierListState.Failed("read failed"), false, false),
        )
        assertEquals(
            EmptyThreadListPresentation.STATE_CARD,
            emptyThreadListPresentation(CarrierListState.NotDefault("Other app"), true, false),
        )
        assertEquals(
            EmptyThreadListPresentation.LOADING,
            emptyThreadListPresentation(null, false, false),
        )
    }

    @Test
    fun hasEnabledSipAccountTrueWhenAnyEnabledAccountExists() {
        assertTrue(hasEnabledSipAccount(listOf(account(enabled = false), account(id = "acc-2", enabled = true))))
        assertTrue(hasEnabledSipAccount(listOf(account(enabled = true))))
    }

    @Test
    fun hasEnabledSipAccountFalseWhenAllDisabledOrNone() {
        assertFalse(
            hasEnabledSipAccount(
                listOf(account(id = "acc-1", enabled = false), account(id = "acc-2", enabled = false))
            )
        )
        assertFalse(hasEnabledSipAccount(emptyList()))
    }

    @Test
    fun emptyConversationsAndMessagesMapToEmptyLists() {
        assertTrue(emptyList<VoipConversation>().toThreadListItems(listOf(account()), emptyMap()).isEmpty())
        assertTrue(emptyList<VoipMessage>().toMessageItems().isEmpty())
        // Default thread state: no draft, no error, offline, nothing sendable.
        val state = ThreadUiState()
        assertEquals("", state.draft)
        assertNull(state.sendError)
        assertFalse(state.isOnline)
        assertFalse(state.canSend)
        assertFalse(state.canCall)
    }

    // ------------------------------------------------------------ new message dialog logic

    @Test
    fun defaultAccountIdIsFirstRegisteredEnabledAccount() {
        val accounts = listOf(
            account(id = "acc-unreg"),
            account(id = "acc-reg"),
            account(id = "acc-reg-2"),
        )
        val accountStatuses = statuses(
            status("acc-unreg", RegistrationState.UNREGISTERED),
            status("acc-reg", RegistrationState.REGISTERED),
            status("acc-reg-2", RegistrationState.REGISTERED),
        )
        assertEquals("acc-reg", defaultAccountId(accounts, accountStatuses))
    }

    @Test
    fun defaultAccountIdFallsBackToFirstEnabledWhenNoneRegistered() {
        val accounts = listOf(account(id = "acc-a"), account(id = "acc-b"))
        val accountStatuses = statuses(
            status("acc-a", RegistrationState.REGISTERING),
            status("acc-b", RegistrationState.ERROR),
        )
        assertEquals("acc-a", defaultAccountId(accounts, accountStatuses))
    }

    @Test
    fun defaultAccountIdIsEmptyWhenNoEnabledAccounts() {
        assertEquals("", defaultAccountId(emptyList<SipAccount>(), emptyMap<String, AccountStatus>()))
        val disabledRegistered = listOf(account(id = "acc-off", enabled = false))
        assertEquals(
            "",
            defaultAccountId(disabledRegistered, statuses(registeredStatus("acc-off"))),
        )
    }

    @Test
    fun disabledAccountsAreExcludedFromEnabledAccountsOptionsAndDefault() {
        val accounts = listOf(
            account(id = "acc-disabled-reg", enabled = false),
            account(id = "acc-enabled-unreg"),
        )
        val accountStatuses = statuses(
            status("acc-disabled-reg", RegistrationState.REGISTERED),
            status("acc-enabled-unreg", RegistrationState.UNREGISTERED),
        )
        assertEquals(listOf("acc-enabled-unreg"), enabledSipAccounts(accounts).map { it.id })
        assertEquals("acc-enabled-unreg", defaultAccountId(accounts, accountStatuses))

        val options = accounts.toEnabledAccountOptions(accountStatuses, selectedAccountId = "acc-enabled-unreg")
        assertEquals(listOf("acc-enabled-unreg"), options.map { it.id })
        assertTrue(options.single().isSelected)
        assertEquals(RegistrationKind.UNREGISTERED, options.single().registrationKind)
    }

    @Test
    fun pureDefaultAccountIdOverEnabledIdsMatchesMappingRule() {
        val kinds = mapOf(
            "a" to RegistrationKind.UNREGISTERED,
            "b" to RegistrationKind.REGISTERED,
            "c" to RegistrationKind.REGISTERED,
        )
        assertEquals("b", defaultAccountId(listOf("a", "b", "c"), kinds))
        assertEquals("a", defaultAccountId(listOf("a"), kinds))
        assertEquals("", defaultAccountId(emptyList(), kinds))
        // Enabled id absent from the kinds map counts as not registered.
        assertEquals("z", defaultAccountId(listOf("z"), kinds))
    }

    @Test
    fun initialNewMessageStateSelectsDefaultAndKeepsRawInitialTarget() {
        val accounts = listOf(account(id = "acc-a"), account(id = "acc-b"))
        val accountStatuses = statuses(
            status("acc-a", RegistrationState.UNREGISTERED),
            status("acc-b", RegistrationState.REGISTERED),
        )
        val state = initialNewMessageUiState(accounts, accountStatuses, initialTarget = "  Carol@PBX  ")
        assertEquals("acc-b", state.selectedAccountId)
        assertEquals(RegistrationKind.REGISTERED, state.selectedRegistration)
        assertEquals("  Carol@PBX  ", state.target)
    }

    // ------------------------------------------------------------ composer sender (#820)

    private fun option(id: String, kind: RegistrationKind = RegistrationKind.REGISTERED) =
        AccountOptionUi(id = id, label = id, registrationKind = kind)

    @Test
    fun composerOpensWithLastUsedSenderNotFirstRegisteredLine() {
        val options = listOf(option("business"), option("home"), option("carrier:2"))
        assertEquals("home", composerSenderId("home", options, defaultId = "business"))
        assertEquals("carrier:2", composerSenderId("carrier:2", options, defaultId = "business"))
    }

    @Test
    fun composerUsesDefaultBeforeAnySelectionAndWhenLastUsedCannotSend() {
        val options = listOf(option("business"), option("home", RegistrationKind.ERROR))
        assertEquals("business", composerSenderId(null, options, defaultId = "business"))
        assertEquals("business", composerSenderId("removed", options, defaultId = "business"))
        assertEquals("business", composerSenderId("home", options, defaultId = "business"))
    }

    @Test
    fun composerKeepsLastUsedSenderWhenNoLineCanSend() {
        val options = listOf(
            option("business", RegistrationKind.REGISTERING),
            option("home", RegistrationKind.REGISTERING),
        )
        assertEquals("home", composerSenderId("home", options, defaultId = "business"))
    }

    // ------------------------------------------------------------ #1572 SIM default, no SIP line online

    @Test
    fun composerDefaultIsSimWhenNoSipLineOnlineAndSimChoosable() {
        val accounts = listOf(account(id = "sip-offline"))
        val statuses = statuses(status("sip-offline", RegistrationState.ERROR))
        val options = listOf(
            option("sip-offline", RegistrationKind.ERROR),
            option("carrier:2"),
        )
        assertEquals("carrier:2", composerDefaultSenderId(accounts, statuses, options))
    }

    @Test
    fun composerDefaultStaysSipWhenSipLineOnline() {
        val accounts = listOf(account(id = "sip-on"), account(id = "sip-off"))
        val statuses = statuses(
            status("sip-on", RegistrationState.REGISTERED),
            status("sip-off", RegistrationState.UNREGISTERED),
        )
        val options = listOf(
            option("sip-off", RegistrationKind.UNREGISTERED),
            option("sip-on"),
            option("carrier:2"),
        )
        assertEquals("sip-on", composerDefaultSenderId(accounts, statuses, options))
    }

    @Test
    fun composerDefaultPrefersEnabledRegisteringSipOverOfflineSipAndSim() {
        val accounts = listOf(
            account(id = "sip-offline"),
            account(id = "sip-connecting"),
        )
        val statuses = statuses(
            status("sip-offline", RegistrationState.ERROR),
            status("sip-connecting", RegistrationState.REGISTERING),
        )
        val options = listOf(
            option("sip-offline", RegistrationKind.ERROR),
            option("sip-connecting", RegistrationKind.REGISTERING),
            option("carrier:2"),
        )
        assertEquals("sip-connecting", composerDefaultSenderId(accounts, statuses, options))
    }

    @Test
    fun composerDefaultUsesFirstEnabledRegisteringSipAndIgnoresDisabledAndMissingStatus() {
        val accounts = listOf(
            account(id = "sip-missing"),
            account(id = "sip-connecting-first"),
            account(id = "sip-connecting-next"),
            account(id = "sip-disabled", enabled = false),
        )
        val statuses = statuses(
            status("sip-connecting-first", RegistrationState.REGISTERING),
            status("sip-connecting-next", RegistrationState.REGISTERING),
            status("sip-disabled", RegistrationState.REGISTERING),
        )
        val options = listOf(
            option("sip-missing", RegistrationKind.UNREGISTERED),
            option("sip-connecting-first", RegistrationKind.REGISTERING),
            option("sip-connecting-next", RegistrationKind.REGISTERING),
            option("carrier:2"),
        )
        assertEquals("sip-connecting-first", composerDefaultSenderId(accounts, statuses, options))
    }

    @Test
    fun registeringDefaultKeepsLastUsedConnectingLineButNotOfflineSip() {
        val options = listOf(
            option("sip-connecting-first", RegistrationKind.REGISTERING),
            option("sip-connecting-last", RegistrationKind.REGISTERING),
            option("sip-offline", RegistrationKind.ERROR),
            option("carrier:2"),
        )
        assertEquals("sip-connecting-last", composerSenderId("sip-connecting-last", options, "sip-connecting-first"))
        assertEquals("sip-connecting-first", composerSenderId("sip-offline", options, "sip-connecting-first"))
    }

    @Test
    fun simDefaultStillWinsWhenEnabledSipLinesAreOfflineOrMissing() {
        val unavailableStates = listOf(RegistrationState.UNREGISTERED, RegistrationState.ERROR)
        unavailableStates.forEach { state ->
            val accountId = "sip-${state.name.lowercase()}"
            val accounts = listOf(account(id = accountId))
            val options = listOf(option(accountId, state.toRegistrationKind()), option("carrier:2"))
            assertEquals("carrier:2", composerDefaultSenderId(accounts, statuses(status(accountId, state)), options))
        }
        val missingOptions = listOf(option("sip-missing", RegistrationKind.UNREGISTERED), option("carrier:2"))
        assertEquals("carrier:2", composerDefaultSenderId(listOf(account(id = "sip-missing")), emptyMap(), missingOptions))
    }

    @Test
    fun composerDefaultStaysSipWithoutSimOption() {
        val accounts = listOf(account(id = "sip-offline"))
        val statuses = statuses(status("sip-offline", RegistrationState.UNREGISTERED))
        val options = listOf(option("sip-offline", RegistrationKind.UNREGISTERED))
        assertEquals("sip-offline", composerDefaultSenderId(accounts, statuses, options))
    }

    @Test
    fun composerDefaultSimWinsOverOfflineLastUsedSender() {
        val accounts = listOf(account(id = "sip-offline"))
        val statuses = statuses(status("sip-offline", RegistrationState.UNREGISTERED))
        val options = listOf(
            option("sip-offline", RegistrationKind.UNREGISTERED),
            option("carrier:2"),
        )
        assertEquals("carrier:2", composerSenderId("sip-offline", options, composerDefaultSenderId(accounts, statuses, options)))
    }

    @Test
    fun untouchedComposerFollowsSenderRuleButStartedDraftKeepsItsLine() {
        val opened = NewMessageUiState(selectedAccountId = "business")
        assertEquals("home", withComposerSender(opened, "home").selectedAccountId)

        listOf(
            NewMessageUiEvent.TargetChanged("bob@pbx.local"),
            NewMessageUiEvent.BodyChanged("hi"),
            NewMessageUiEvent.AccountSelected("business", RegistrationKind.REGISTERED),
        ).forEach { event ->
            val draft = reduceNewMessageUiState(opened, event)
            assertEquals("$event", "business", withComposerSender(draft, "home").selectedAccountId)
        }
    }

    @Test
    fun startedDraftOnRemovedLineCannotSend() {
        val draft = NewMessageUiState(
            selectedAccountId = "carrier:2", target = "bob@pbx.local", body = "hi", draftStarted = true,
        )
        fun withOptions(options: List<AccountOptionUi>) =
            draft.copy(selectedRegistration = senderRegistrationKind(options, draft.selectedAccountId))
        assertTrue(withOptions(listOf(option("business"), option("carrier:2"))).canSend)
        assertNull(withOptions(listOf(option("business"))).sendPayloadOrNull())
    }

    /** Source pin: MainActivity and the dialog have no host-JVM harness. */
    @Test
    fun composerIsWiredToThePersistedSender() {
        fun source(name: String) = listOf("src", "app/src")
            .map { java.io.File("$it/main/java/org/evensteven/phone/ui/$name") }
            .first { it.exists() }.readText()
        val call = source("MainActivity.kt").substringAfter("        NewSipMessageDialog(").substringBefore("onDismiss =")
        assertTrue(call.contains("lastUsedSenderId = settings.lastMessageSenderId"))
        assertTrue(call.contains("onSenderUsed = app.settingsRepository::setLastMessageSender"))
        val dialog = source("messages/MessagesTab.kt").substringAfter("fun NewSipMessageDialog(")
        assertTrue(dialog.contains("is NewMessageUiEvent.AccountSelected) onSenderUsed(event.accountId)"))
        val remembered = dialog.indexOf("if (res is VoipMessageSendResult.Dispatched) onSenderUsed(payload.accountId)")
        assertTrue(remembered >= 0)
        assertTrue("also when the dialog closed before the outcome", remembered < dialog.indexOf("NewMessageSends.shared.settle(token, res)"))
    }

    @Test
    fun newMessageMissingStatusIsTreatedAsUnregistered() {
        // Enabled account with no status entry at all.
        val state = initialNewMessageUiState(listOf(account()), emptyMap())
        assertEquals("acc-1", state.selectedAccountId)
        assertEquals(RegistrationKind.UNREGISTERED, state.selectedRegistration)
        assertTrue(state.showOfflineWarning)

        val filled = reduceNewMessageUiState(
            reduceNewMessageUiState(state, NewMessageUiEvent.TargetChanged("bob@pbx.local")),
            NewMessageUiEvent.BodyChanged("hi"),
        )
        assertFalse(filled.canSend)
        assertNull(filled.sendPayloadOrNull())
    }

    @Test
    fun newMessageCanSendOnlyWhenSelectedAccountIsRegistered() {
        assertTrue(newMessageState().canSend)
        assertFalse(newMessageState().showOfflineWarning)

        for (kind in RegistrationKind.entries.filter { it != RegistrationKind.REGISTERED }) {
            val state = newMessageState(selectedRegistration = kind)
            assertFalse("selected=$kind must not send", state.canSend)
            assertTrue("selected=$kind shows offline warning", state.showOfflineWarning)
        }
    }

    @Test
    fun newMessageCanSendRequiresNonBlankTargetBodyAndSelectedId() {
        assertFalse(newMessageState(target = "").canSend)
        assertFalse(newMessageState(target = "   ").canSend)
        assertFalse(newMessageState(body = "").canSend)
        assertFalse(newMessageState(body = "  \t").canSend)
        assertFalse(newMessageState(selectedAccountId = "").canSend)
        assertFalse(newMessageState(selectedAccountId = "   ").canSend)
        // Padded but non-blank values are sendable (trimming happens on send).
        assertTrue(newMessageState(target = "  bob@pbx.local  ", body = "  hi  ").canSend)
    }

    @Test
    fun newMessageSendPayloadTrimsTargetAndBody() {
        val payload = newMessageState(target = "  bob@pbx.local ", body = "  hi there  ").sendPayloadOrNull()
        assertEquals(NewMessageSendPayload("acc-1", "bob@pbx.local", "hi there"), payload)
        assertNull(newMessageState(target = "   ").sendPayloadOrNull())
    }

    @Test
    fun newMessageTargetAndBodyChangesClearError() {
        var state = reduceNewMessageUiState(newMessageState(), NewMessageUiEvent.SendFailed("no route"))
        assertEquals("no route", state.errorText)

        state = reduceNewMessageUiState(state, NewMessageUiEvent.TargetChanged("carol@pbx.local"))
        assertNull(state.errorText)

        state = reduceNewMessageUiState(state, NewMessageUiEvent.SendFailed("still bad"))
        state = reduceNewMessageUiState(state, NewMessageUiEvent.BodyChanged("edited"))
        assertNull(state.errorText)
    }

    @Test
    fun newMessageAccountSelectionClearsErrorAndUpdatesRegistration() {
        var state = reduceNewMessageUiState(newMessageState(), NewMessageUiEvent.SendFailed("boom"))
        state = reduceNewMessageUiState(
            state,
            NewMessageUiEvent.AccountSelected("acc-2", RegistrationKind.UNREGISTERED),
        )
        assertEquals("acc-2", state.selectedAccountId)
        assertEquals(RegistrationKind.UNREGISTERED, state.selectedRegistration)
        assertNull(state.errorText)
        assertFalse(state.canSend)
    }

    @Test
    fun newMessageRegistrationChangedPreservesErrorAndTogglesCanSend() {
        var state = reduceNewMessageUiState(newMessageState(), NewMessageUiEvent.SendFailed("boom"))
        state = reduceNewMessageUiState(state, NewMessageUiEvent.RegistrationChanged(RegistrationKind.ERROR))
        assertEquals("boom", state.errorText)
        assertFalse(state.canSend)

        state = reduceNewMessageUiState(state, NewMessageUiEvent.RegistrationChanged(RegistrationKind.REGISTERED))
        assertTrue(state.canSend)
    }

    @Test
    fun newMessageSendOutcomeReceivedClearsErrorOnDispatchedAndSetsItOnFailed() {
        var state = reduceNewMessageUiState(newMessageState(), NewMessageUiEvent.SendFailed("old"))
        state = reduceNewMessageUiState(state, NewMessageUiEvent.SendOutcomeReceived(SendOutcome.Dispatched()))
        assertNull(state.errorText)

        state = reduceNewMessageUiState(
            state,
            NewMessageUiEvent.SendOutcomeReceived(SendOutcome.Failed("no route")),
        )
        assertEquals("no route", state.errorText)
        assertEquals("no route", state.visibleErrorText)
    }

    // ------------------------------------------------------------ online / offline mapping

    @Test
    fun isOnlineMappingRequiresPresentEnabledRegisteredAccount() {
        assertTrue(isOnline(account(), registeredStatus()))
        assertFalse(isOnline(null, null))
        assertFalse(isOnline(null, registeredStatus()))
        assertFalse(isOnline(account(enabled = false), registeredStatus()))
        // Missing status entry (null status) = UNREGISTERED = offline.
        assertFalse(isOnline(account(), null))
        for (state in RegistrationState.entries.filter { it != RegistrationState.REGISTERED }) {
            assertFalse("state=$state must be offline", isOnline(account(), status("acc-1", state)))
        }
    }

    @Test
    fun isOnlinePurePrimitiveRequiresEnabledAndRegisteredKind() {
        assertTrue(isOnline(accountEnabled = true, registrationKind = RegistrationKind.REGISTERED))
        assertFalse(isOnline(accountEnabled = false, registrationKind = RegistrationKind.REGISTERED))
        assertFalse(isOnline(accountEnabled = true, registrationKind = RegistrationKind.UNREGISTERED))
        assertFalse(isOnline(accountPresent = false, accountEnabled = true, registrationKind = RegistrationKind.REGISTERED))
    }

    @Test
    fun registrationKindMappingIsOneToOneAndMissingStatusIsUnregistered() {
        for (state in RegistrationState.entries) {
            assertEquals(state.name, state.toRegistrationKind().name)
        }
        assertEquals(RegistrationKind.UNREGISTERED, accountRegistrationKind(emptyMap(), "acc-1"))
        assertEquals(
            RegistrationKind.REGISTERED,
            accountRegistrationKind(statuses(registeredStatus()), "acc-1"),
        )
        assertEquals(
            RegistrationKind.ERROR,
            accountRegistrationKind(statuses(status("acc-1", RegistrationState.ERROR)), "acc-1"),
        )
    }

    @Test
    fun threadListItemRegistrationKindReflectsStatusWithMissingFallback() {
        val conv = conversation()
        val registered = listOf(conv).toThreadListItems(listOf(account()), statuses(registeredStatus()))
        assertEquals(RegistrationKind.REGISTERED, registered.single().registrationKind)
        assertTrue(registered.single().isRegistered)

        val missing = listOf(conv).toThreadListItems(listOf(account()), emptyMap())
        assertEquals(RegistrationKind.UNREGISTERED, missing.single().registrationKind)
        assertFalse(missing.single().isRegistered)
    }

    // ------------------------------------------------------------ message status mapping

    @Test
    fun messageStatusKindMappingIsOneToOne() {
        for (status in VoipMessageStatus.entries) {
            assertEquals(status.name, status.toMessageStatusKind().name)
        }
    }

    @Test
    fun outgoingPendingStatusesShowSendingIndicatorOnly() {
        for (msgStatus in listOf(VoipMessageStatus.QUEUED, VoipMessageStatus.SENDING)) {
            val item = listOf(outgoing(msgStatus = msgStatus)).toMessageItems().single()
            assertTrue("$msgStatus", item.showSendingIndicator)
            assertFalse("$msgStatus", item.showSentIndicator)
            assertFalse("$msgStatus", item.showFailedIndicator)
            assertFalse("$msgStatus", item.canRetry)
            assertNull(item.visibleErrorDetail)
        }
    }

    @Test
    fun outgoingSentAndDeliveredShowSentIndicatorOnly() {
        // NETLOSS-5: a SIP_SIMPLE SENT is presented as "Not confirmed"
        // (SipMessageStatusPresentationTest pins that). This generic
        // indicator gate is pinned on the carrier transport instead.
        for (msgStatus in listOf(VoipMessageStatus.SENT, VoipMessageStatus.DELIVERED)) {
            val item = listOf(
                outgoing(msgStatus = msgStatus, transport = VoipMessageTransport.CARRIER_SMS)
            ).toMessageItems().single()
            assertTrue("$msgStatus", item.showSentIndicator)
            assertFalse("$msgStatus", item.showSendingIndicator)
            assertFalse("$msgStatus", item.showFailedIndicator)
            assertFalse("$msgStatus", item.canRetry)
        }
    }

    @Test
    fun outgoingFailedShowsErrorDetailAndRetry() {
        val item = listOf(
            outgoing(msgStatus = VoipMessageStatus.FAILED, errorDetail = "timeout after 5s")
        ).toMessageItems().single()
        assertTrue(item.showFailedIndicator)
        assertTrue(item.isFailed)
        assertTrue(item.canRetry)
        // Raw detail is preserved on the item; visibility is gated separately.
        assertEquals("timeout after 5s", item.errorDetail)
        assertEquals("timeout after 5s", item.visibleErrorDetail)
    }

    @Test
    fun outgoingFailedWithBlankErrorDetailShowsRetryButNoErrorText() {
        for (detail in listOf("", "   ")) {
            val item = listOf(
                outgoing(msgStatus = VoipMessageStatus.FAILED, errorDetail = detail)
            ).toMessageItems().single()
            assertTrue(item.canRetry)
            assertTrue(item.showFailedIndicator)
            assertEquals(detail, item.errorDetail)
            assertNull("detail='$detail' must not be shown", item.visibleErrorDetail)
        }
    }

    @Test
    fun failedOutgoingRetryStaysVisibleWhileOfflineThreadDisablesActions() {
        // The item carries no online flag: canRetry is visibility (outgoing +
        // FAILED); the original retry button was enabled = isOnline, and the
        // composer/call buttons likewise. Pin both halves.
        val item = listOf(
            outgoing(msgStatus = VoipMessageStatus.FAILED, errorDetail = "timeout")
        ).toMessageItems().single()
        assertTrue(item.canRetry)

        val offlineThread = ThreadUiState(draft = "hi", isOnline = false)
        assertFalse(offlineThread.canSend)
        assertFalse(offlineThread.canCall)
        assertFalse(isOnline(account(), status("acc-1", RegistrationState.UNREGISTERED)))
    }

    @Test
    fun incomingMessagesNeverShowIndicatorsRetryOrVisibleErrorDetail() {
        // Original status block lives inside the outgoing branch only: even an
        // incoming FAILED keeps its raw detail but shows nothing.
        for (msgStatus in VoipMessageStatus.entries) {
            val item = listOf(
                incoming(msgStatus = msgStatus, errorDetail = "should not surface")
            ).toMessageItems().single()
            assertFalse("incoming $msgStatus", item.isOutgoing)
            assertFalse("incoming $msgStatus", item.showSendingIndicator)
            assertFalse("incoming $msgStatus", item.showSentIndicator)
            assertFalse("incoming $msgStatus", item.showFailedIndicator)
            assertFalse("incoming $msgStatus", item.canRetry)
            assertNull("incoming $msgStatus", item.visibleErrorDetail)
            assertEquals("should not surface", item.errorDetail)
        }
    }

    @Test
    fun outgoingReceivedShowsNoIndicatorAndNoRetry() {
        val item = listOf(outgoing(msgStatus = VoipMessageStatus.RECEIVED)).toMessageItems().single()
        assertFalse(item.showSendingIndicator)
        assertFalse(item.showSentIndicator)
        assertFalse(item.showFailedIndicator)
        assertFalse(item.canRetry)
    }

    @Test
    fun outgoingUnknownNeverOffersRetryButShowsRecordedFailureDetail() {
        // J4 (S23): UNKNOWN means the outcome is uncertain (it may already
        // have reached the peer), so the verbatim resend must stay
        // unavailable. But a recorded definitive-failure detail (e.g. a
        // carrier partial failure) is shown as error text under the
        // neutral not-confirmed icon — visible failure, still no retry,
        // and the status never becomes FAILED.
        val item = listOf(
            outgoing(msgStatus = VoipMessageStatus.UNKNOWN, errorDetail = "carrier_send_partial_failure")
        ).toMessageItems().single()
        assertEquals(MessageStatusKind.UNKNOWN, item.status)
        assertFalse(item.isFailed)
        assertFalse(item.showSendingIndicator)
        assertFalse(item.showSentIndicator)
        assertFalse(item.showFailedIndicator)
        assertFalse(item.canRetry)
        assertEquals("carrier_send_partial_failure", item.errorDetail)
        assertEquals("carrier_send_partial_failure", item.visibleErrorDetail)
    }

    @Test
    fun outgoingUnknownWithBlankDetailShowsNoErrorText() {
        for (detail in listOf("", "   ")) {
            val item = listOf(
                outgoing(msgStatus = VoipMessageStatus.UNKNOWN, errorDetail = detail)
            ).toMessageItems().single()
            assertEquals(MessageStatusKind.UNKNOWN, item.status)
            assertFalse(item.canRetry)
            assertFalse(item.showFailedIndicator)
            assertNull("detail='$detail' must not be shown", item.visibleErrorDetail)
            assertEquals(detail, item.errorDetail)
        }
    }

    // ------------------------------------------------------------ initial letter & account label

    @Test
    fun initialForIsQuestionMarkForEmptyOrNonLetterNames() {
        assertEquals("?", initialFor(""))
        assertEquals("?", initialFor("!!!"))
        assertEquals("?", initialFor("   "))
    }

    @Test
    fun initialForUppercasesFirstLetterAndSkipsLeadingNonLetters() {
        assertEquals("A", initialFor("alice"))
        assertEquals("A", initialFor("  alice"))
        assertEquals("B", initialFor("--bob"))
        assertEquals("É", initialFor("éclair"))
    }

    @Test
    fun initialForUsesFirstDigitWhenNameStartsWithDigits() {
        // Original uses firstOrNull { isLetterOrDigit() }.
        assertEquals("4", initialFor("42nd"))
        assertEquals("4", initialOfConversation("  42nd"))
    }

    private fun initialOfConversation(displayName: String): String =
        listOf(conversation(displayName = displayName).copy(remoteAddress = displayName))
            .toThreadListItems(emptyList(), emptyMap())
            .single()
            .initial

    @Test
    fun threadListItemInitialMatchesInitialFor() {
        assertEquals("A", initialOfConversation("alice"))
        assertEquals("?", initialOfConversation("!!!"))
    }

    @Test
    fun accountLabelFallbackIsSipOnlyForMissingLabel() {
        assertEquals("SIP", accountLabelOrFallback(null))
        assertEquals("Office Line", accountLabelOrFallback("Office Line"))
        // Present-but-blank stays blank, exactly like `labels[id] ?: "SIP"`.
        assertEquals("", accountLabelOrFallback(""))
        assertEquals("SIP • alice@pbx.local", threadHeaderSubtitle(null, "alice@pbx.local"))
    }

    @Test
    fun threadListItemAccountLabelFallsBackToSipWhenAccountMissing() {
        val missing = conversation(accountId = "no-such-account")
        val item = listOf(missing).toThreadListItems(listOf(account()), emptyMap()).single()
        assertEquals("SIP", item.accountLabel)

        val noAccounts = listOf(conversation()).toThreadListItems(emptyList(), emptyMap()).single()
        assertEquals("SIP", noAccounts.accountLabel)
    }

    @Test
    fun threadListItemAccountLabelUsesEffectiveLabelWhenAccountPresent() {
        val labelled = account(displayName = "Office Line")
        val item = listOf(conversation()).toThreadListItems(listOf(labelled), emptyMap()).single()
        assertEquals("Office Line", item.accountLabel)

        // effectiveLabel falls back to domain when displayName is blank.
        val blankName = account(displayName = "  ", domain = "pbx.local")
        val blankItem = listOf(conversation()).toThreadListItems(listOf(blankName), emptyMap()).single()
        assertEquals("pbx.local", blankItem.accountLabel)
    }

    @Test
    fun accountLabelsMapLetsLastDuplicateIdWin() {
        val first = account(id = "acc-1", displayName = "First")
        val second = account(id = "acc-1", displayName = "Second")
        assertEquals("Second", listOf(first, second).toAccountLabels()["acc-1"])
    }

    // ------------------------------------------------------------ send outcome & time formatting

    @Test
    fun sendResultMapsToPureSendOutcome() {
        assertEquals(
            SendOutcome.Dispatched("ext-1", "thread-1"),
            VoipMessageSendResult.Dispatched("ext-1", "thread-1").toSendOutcome(),
        )
        assertEquals(
            SendOutcome.Failed("nope"),
            VoipMessageSendResult.Failed("nope").toSendOutcome(),
        )
        assertNull(SendOutcome.Dispatched().failureReasonOrNull)
        assertEquals("nope", SendOutcome.Failed("nope").failureReasonOrNull)
    }

    @Test
    fun formatMessageTimeFormatsHHmmInPinnedTimeZone() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            assertEquals("00:00", formatMessageTime(0L, Locale.US))
            assertEquals("13:05", formatMessageTime((13 * 60 + 5) * 60_000L, Locale.US))
        } finally {
            TimeZone.setDefault(original)
        }
    }

    @Test
    fun formatMessageTimeFollowsPhoneSettingAtMidnightNoonAndLateNight() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
            // 24-hour setting (the old behaviour and the phone's own setting).
            assertEquals("00:00", formatMessageTime(0L, Locale.US, is24HourFormat = true))
            assertEquals("12:00", formatMessageTime((12 * 60) * 60_000L, Locale.US, is24HourFormat = true))
            assertEquals("13:05", formatMessageTime((13 * 60 + 5) * 60_000L, Locale.US, is24HourFormat = true))
            assertEquals("23:59", formatMessageTime((23 * 60 + 59) * 60_000L, Locale.US, is24HourFormat = true))
            // 12-hour setting: the same instants, AM/PM and no leading zero on the hour.
            assertEquals("12:00 AM", formatMessageTime(0L, Locale.US, is24HourFormat = false))
            assertEquals("12:00 PM", formatMessageTime((12 * 60) * 60_000L, Locale.US, is24HourFormat = false))
            assertEquals("1:05 PM", formatMessageTime((13 * 60 + 5) * 60_000L, Locale.US, is24HourFormat = false))
            assertEquals("11:59 PM", formatMessageTime((23 * 60 + 59) * 60_000L, Locale.US, is24HourFormat = false))
            // Existing two-argument callers keep the 24-hour default.
            assertEquals("13:05", formatMessageTime((13 * 60 + 5) * 60_000L, Locale.US))
        } finally {
            TimeZone.setDefault(original)
        }
    }
}
