package org.evensteven.phone.messaging

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.evensteven.phone.model.VoipMessage
import org.evensteven.phone.model.VoipMessageStatus
import org.evensteven.phone.model.VoipMessageTransport
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Keeps the lines that have a [ProviderMessagePort] in step with it and sends
 * their long texts and pictures. Independent of the SIP engine, of the line's
 * registration and of what is behind the port. All network work runs on one thread, so a line
 * never has two passes at once.
 *
 * It asks when there is a reason (app opened, network back, push wake, message
 * sent) and every [IDLE_SECONDS] while the process runs. It holds no wake
 * lock: in deep sleep a message waits until the phone wakes or a push arrives.
 */
class ProviderMessageService(
    private val repository: VoipMessageRepository,
    private val media: ProviderMediaStore,
    private val accounts: () -> Set<String>,
    /** Where this line's messages come from, or null when it has no such source. The only place that knows the source. */
    private val portOf: (accountId: String) -> ProviderMessagePort?,
    /** The line's relay, when it has one: long texts without a picture go there before the direct port refuses them. */
    private val relayOf: (accountId: String) -> ProviderMessagePort? = { null },
    /** A mailbox that is read in addition to [portOf]; it never sends. */
    private val mailboxOf: (accountId: String) -> ProviderMessagePort? = { null },
    private val domainOf: (accountId: String) -> String,
    /** This phone's own push address, empty without push. The sources are told again whenever it changes. */
    private val wakeEndpoint: () -> String,
    /** Sender name and text shown for a message that arrived but can never be read. */
    private val unreadableNotice: () -> Pair<String, String>,
    private val onIncoming: (VoipMessage) -> Unit,
    private val log: (String) -> Unit,
) {
    private val worker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "provider-messages").apply { isDaemon = true } }

    private val sendAttemptLog = VoipMessageSendAttemptLog(repository)

    private val toldWake = HashMap<String, String>() // worker thread only

    private val attempts = ProviderSendAttempts(
        status = { repository.getMessage(it)?.status },
        setStatus = repository::updateStatus,
    )

    private val portCache = HashMap<String, ProviderMessagePort?>()
    private val relayCache = HashMap<String, ProviderMessagePort?>()
    private val mailboxCache = HashMap<String, ProviderMessagePort?>()

    private val _pictureRevision = MutableStateFlow(0)

    /** Changes when a picture arrives: the message row itself stays the same, so a screen must watch this. */
    val pictureRevision: StateFlow<Int> = _pictureRevision.asStateFlow()

    private val _mailboxRevision = MutableStateFlow(0)

    /** Changes when a line's source or [mailboxSawOtherNumber] changes. */
    val mailboxRevision: StateFlow<Int> = _mailboxRevision.asStateFlow()

    /** Texts for another number were passed over since the line has its mailbox and number. */
    fun mailboxSawOtherNumber(accountId: String): Boolean = repository.mailboxPlace(accountId).passedOverFor != null

    /** The mailbox was silent longer than its retention once (#1142): texts may be missing. */
    fun mailboxGap(accountId: String): Boolean = repository.mailboxPlace(accountId).gapAtMs > 0

    fun start() {
        worker.scheduleWithFixedDelay(::syncAll, 2, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    /** The line can send through its provider source; a mailbox alone only receives. */
    fun isReady(accountId: String): Boolean = cachedPortOf(accountId)?.canSend == true

    /** What this line can send with, for the composer's length hint; null without a provider source. */
    fun lineOf(accountId: String): LineMessaging? = when (cachedPortOf(accountId)?.takeIf { it.canSend }) {
        null -> null
        is VoipMsDualPort -> LineMessaging(token = true, relay = true)
        is VoipMsDirectPort, is MailboxCompositePort -> LineMessaging(token = true, relay = false)
        else -> LineMessaging(token = false, relay = true)
    }

    /** The line has a new source, or none: forget what the old one was told. */
    fun sourceChanged(accountId: String) = sourcesChanged(listOf(accountId))

    fun sourcesChanged(accountIds: Collection<String>) = worker.execute {
        for (accountId in accountIds) {
            toldWake.remove(accountId)
            invalidatePort(accountId)
        }
        _mailboxRevision.update { it + 1 }
        syncAll()
    }

    /**
     * Clear the cached port/relay entries for [accountId].
     *
     * Called from UI threads when the account's voip.ms token or relay changes.
     * The next pass through syncAll will rebuild the port from the current
     * EvenStevenApp.lambda, so the line continues with the correct configuration.
     *
     * Process-death limit unchanged: after an app restart the same reference may
     * again leave (the cache is always per-process). This is documented in the
     * KDoc for VoipMsDirectPort (54-61).
     */
    fun invalidatePort(accountId: String) {
        synchronized(portCache) { portCache.remove(accountId) }
        synchronized(relayCache) { relayCache.remove(accountId) }
        synchronized(mailboxCache) { mailboxCache.remove(accountId) }
    }

    /** Private cached version of portOf: one port instance per account for the process (clientRef dedupe lives in the port). */
    private fun cachedPortOf(id: String): ProviderMessagePort? =
        synchronized(portCache) { portCache.getOrPut(id) { portOf(id) } }

    /** Private cached version of relayOf: one relay port instance per account for the process. */
    private fun cachedRelayOf(id: String): ProviderMessagePort? =
        synchronized(relayCache) { relayCache.getOrPut(id) { relayOf(id) } }

    private fun cachedMailboxOf(id: String): ProviderMessagePort? =
        synchronized(mailboxCache) { mailboxCache.getOrPut(id) { mailboxOf(id) } }

    fun requestSync() {
        worker.execute(::syncAll)
    }

    /**
     * Stores the message as SENDING and returns at once; its status follows from the port's answer.
     * Null: it could not be stored (full disk), so it is not sent.
     */
    fun send(accountId: String, canonicalRemote: String, displayName: String, text: String, pictures: List<ProviderMedia>): VoipMessage? {
        val id = OUTGOING + UUID.randomUUID()
        attempts.queued(id)
        val stored = runCatching {
            media.addOutgoing(id, accountId, pictures)
            repository.recordBeforeSending(
                accountId = accountId,
                remoteAddress = canonicalRemote,
                remoteDisplayName = displayName,
                body = text,
                transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
                externalId = id,
            )
        }.onFailure { log("provider send refused category=${it.javaClass.simpleName}") }.getOrNull()
        if (stored == null) {
            attempts.dropped(id)
            media.delete(id)
            return null
        }
        worker.execute {
            attempts.run(id) { handOver -> deliver(stored, handOver) }
                .onFailure { log("provider send failed category=${it.javaClass.simpleName}") }
        }
        return stored
    }

    /** Same message, same reference: it goes out again only if the provider refused it. */
    fun retry(messageId: String) {
        onWorker {
            val message = repository.getMessage(messageId) ?: return@onWorker
            if (!isOutgoing(messageId) || (message.status != VoipMessageStatus.FAILED && message.status != VoipMessageStatus.REJECTED)) return@onWorker
            // A user resend is a fresh attempt: drop any durable mark first.
            sendAttemptLog.finished(messageId)
            // A cached port answers a repeat clientRef from its outcomes cache
            // without a second request, which would suppress this fresh attempt;
            // rebuild so the re-send actually leaves (ES738 F1).
            invalidatePort(message.accountId)
            repository.updateStatus(messageId, VoipMessageStatus.SENDING)
            attempts.run(messageId) { handOver -> deliver(message, handOver) }
                .onFailure { log("provider send retry failed category=${it.javaClass.simpleName}") }
        }
    }

    /** A full disk must end the task, not the app. */
    private fun onWorker(task: () -> Unit) {
        worker.execute {
            runCatching(task).onFailure { log("provider task failed category=${it.javaClass.simpleName}") }
        }
    }

    /** Deleted messages take their pictures with them. */
    fun forget(messageIds: List<String>) = messageIds.filter(::hasMedia).forEach(media::delete)

    fun pictures(messageId: String): List<ProviderMediaStore.Item> = if (hasMedia(messageId)) media.items(messageId) else emptyList()

    /** "Tap to retry" on a picture, whatever its age. */
    fun retryPictures(messageId: String) {
        onWorker {
            val message = repository.getMessage(messageId) ?: return@onWorker
            val ports = listOfNotNull(cachedPortOf(message.accountId), cachedMailboxOf(message.accountId))
            media.items(messageId).filterNot { it.isReady }.forEach { item ->
                ports.firstNotNullOfOrNull { port -> port.media(item.ref)?.takeIf { it.isNotEmpty() } }?.let { savePicture(message.accountId, item.ref, it) }
            }
        }
    }

    private fun savePicture(accountId: String, ref: String, bytes: ByteArray) {
        media.save(accountId, ref, bytes)
        _pictureRevision.update { it + 1 }
    }

    /** [handOver] is called right before the port is asked: from then on the message may have left. */
    private fun deliver(message: VoipMessage, handOver: () -> Unit) {
        // #864 offline case: with no device network at send time the text never
        // left, so surface the exact offline verdict instead of the provider's.
        // Fail-closed: an unreadable connectivity state (unknown) must NOT claim
        // offline - only a confirmed no-network verdict stops the send.
        val offlineConfirmed = runCatching {
            val cm = repository.appContext().getSystemService(android.net.ConnectivityManager::class.java)
            val network = cm?.activeNetwork
            if (network == null) true else {
                val caps = cm.getNetworkCapabilities(network)
                caps == null || !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }.getOrNull() ?: false
        if (offlineConfirmed) {
            repository.updateStatus(message.id, VoipMessageStatus.FAILED, ProviderSendAttempts.OFFLINE)
            log("provider send failed category=offline")
            return
        }
        val initialPort = cachedPortOf(message.accountId)?.takeIf { it.canSend }
        if (initialPort == null) {
            // The line's source (relay/direct token) was removed while this
            // message was queued: surface an explicit, retryable failure
            // instead of leaving the row silently SENDING forever.
            repository.updateStatus(message.id, VoipMessageStatus.FAILED, ProviderSendAttempts.NO_SOURCE)
            log("provider send failed category=no_source")
            return
        }
        // #13: a queued picture that still cannot be read must never let
        // the text leave alone silently — refuse visibly (retryable FAILED)
        // until the picture is readable.
        if (media.items(message.id).any { !it.isReady }) {
            repository.updateStatus(message.id, VoipMessageStatus.FAILED, ProviderSendAttempts.PICTURE_NOT_READY)
            log("provider send failed category=picture_not_ready")
            return
        }
        var port: ProviderMessagePort = initialPort
        // voip.ms' direct address takes 160 characters without a picture only;
        // a longer text goes to the line's relay when there is one.
        val pictures = media.outgoing(message.id)
        if ((port is VoipMsDirectPort || port is MailboxCompositePort) && message.body.length > 160 && pictures.isEmpty()) {
            cachedRelayOf(message.accountId)?.let { port = it }
        }
        // Read before the hand-over: an unreadable picture means nothing left.
        val request = outgoing(message)
        ProviderMessageSync(port, Store(message.accountId, port.cursorScope), sendAttemptLog).deliver(request, handOver)
    }

    private fun outgoing(message: VoipMessage) = ProviderOutgoing(
        clientRef = message.id,
        peer = NanpNumber.digits(message.remoteAddress).orEmpty(),
        text = message.body,
        media = media.outgoing(message.id),
        // retry() hands over the row as it was read: still failed.
        retry = message.status == VoipMessageStatus.FAILED || message.status == VoipMessageStatus.REJECTED,
    )

    /**
     * Rows still SENDING on a line that has no source any more (removed, or the
     * line disabled, after the app died or while an answer was open): no pass
     * will ever ask about them. An earlier attempt may have left, so UNKNOWN.
     */
    private fun endSendsWithoutSource() {
        val ended = repository.getMessagesByStatus(VoipMessageStatus.SENDING)
            .filter { isOutgoing(it.id) && !attempts.isWaiting(it.id) }
            .groupBy { it.accountId }
            .filterKeys { portOf(it)?.canSend != true }
            .values.flatten()
            .count { attempts.breakOff(it.id, mayHaveLeft = true, ProviderSendAttempts.NO_SOURCE) }
        if (ended > 0) log("provider sends not confirmed category=no_source count=$ended")
    }

    private fun syncAll() {
        repository.awaitFirstImport()
        // Nothing can be kept: leave the texts and the cursor at the server until it can.
        if (!repository.isWritable) return
        runCatching { endSendsWithoutSource() }
            .onFailure { log("provider send check failed: ${it.javaClass.simpleName}") }
        for (accountId in accounts()) {
            // An exception would end the schedule; the next pass starts from stored state.
            runCatching {
                val port = cachedPortOf(accountId) ?: return@runCatching
                val endpoint = wakeEndpoint()
                if (toldWake[accountId] != endpoint && port.wakeAt(endpoint)) toldWake[accountId] = endpoint
                sync(accountId, port)
            }.onFailure { log("provider messages sync failed: ${it.javaClass.simpleName}") }
            // On its own: a relay that does not answer must not keep the mailbox unread.
            runCatching { cachedMailboxOf(accountId)?.let { sync(accountId, it) } }
                .onFailure { log("mailbox sync failed: ${it.javaClass.simpleName}") }
        }
    }

    private fun sync(accountId: String, port: ProviderMessagePort) {
        // Here and not where the source is set: a mailbox or number changes in several places, also by a restored backup.
        port.mailbox?.let { mailbox ->
            val before = repository.mailboxPlace(accountId)
            val place = before.openedAs(mailbox)
            if (place != before) {
                repository.saveMailboxPlace(accountId, place)
                _mailboxRevision.update { it + 1 }
            }
        }
        val result = ProviderMessageSync(port, Store(accountId, port.cursorScope, port.mailbox), sendAttemptLog).run()
        result.unavailable?.let { log("provider messages unavailable: $it") }
        // #1142: remember when this mailbox last answered, and warn (once,
        // persistently) when the silence passes the server's retention —
        // entries that expired meanwhile are gone and must be said. Read
        // the place again here: its cursor has moved during the pass, and
        // saving the pre-pass place would rewind it.
        if (port.mailbox != null) {
            val now = System.currentTimeMillis()
            val fresh = repository.mailboxPlace(accountId)
            val updated = if (result.unavailable != null) fresh.pollFailed(now) else fresh.polledOk(now)
            if (updated != fresh) {
                repository.saveMailboxPlace(accountId, updated)
                _mailboxRevision.update { it + 1 }
            }
        }
    }

    private inner class Store(
        private val accountId: String,
        private val scope: String,
        private val mailbox: MailboxIdentity? = null,
    ) : ProviderMessageStore {
        override fun cursor() = repository.providerCursor(accountId, scope)
        override fun saveCursor(cursor: String) = repository.saveProviderCursor(accountId, scope, cursor)

        /** A mailbox is made empty for this line, so nothing in it is old: a first text must not be stored as read. */
        override fun historyDone() = scope == NtfyMailboxPort.CURSOR_SCOPE || repository.providerHistoryDone(accountId)
        override fun markHistoryDone() = repository.markProviderHistoryDone(accountId)

        override fun hasIncoming(providerId: String) = repository.isStored(accountId, incomingId(accountId, providerId))

        override fun announce(message: ProviderIncoming) {
            repository.getMessage(incomingId(accountId, message.providerId))?.let(onIncoming)
        }

        override fun otherNumberSeen() {
            log("mailbox message for another number passed over")
            val before = repository.mailboxPlace(accountId)
            val place = before.passedOver(mailbox?.number)
            if (place == before) return
            repository.saveMailboxPlace(accountId, place)
            _mailboxRevision.update { it + 1 }
        }

        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean = repository.oneCopyAtATime {
            val id = incomingId(accountId, message.providerId)
            if (repository.isStored(accountId, id)) return@oneCopyAtATime false
            if (message.maybeAlsoBySip && repository.isSecondCopy(accountId, SmsCopies.Way.MAILBOX, id, message.peer, message.text, message.timestampMs)) {
                return@oneCopyAtATime false
            }
            val bare = VoipMessageRepository.canonicalizeRemoteAddress(message.peer, domainOf(accountId))
            val notice = if (message.unreadable) unreadableNotice() else null
            // The index first: a message must never show without its pending picture.
            media.add(id, accountId, message.media)
            repository.recordIncoming(
                accountId = accountId,
                remoteAddress = NanpNumber.sameContact(bare, repository.remoteAddresses(accountId)),
                remoteDisplayName = notice?.first ?: message.peer,
                body = notice?.second ?: message.text,
                transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
                externalId = id,
                timestampMs = message.timestampMs,
                isRead = firstSync && !message.unreadable,
            )
            // A dropped write must end the pass before the cursor moves past this text.
            check(repository.getMessage(id) != null) { "incoming message was not stored" }
            if (message.maybeAlsoBySip) repository.expectSipCopy(id)
            true
        }

        override fun status(clientRef: String) =
            repository.getMessage(clientRef)?.takeIf { it.accountId == accountId && isOutgoing(it.id) }?.status

        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) =
            repository.updateStatus(clientRef, status, errorDetail)

        override fun unanswered() =
            repository.getMessagesByStatus(accountId, VoipMessageStatus.SENDING)
                .filter { isOutgoing(it.id) && !attempts.isWaiting(it.id) }
                .mapNotNull { row ->
                    // One unreadable picture must not end the pass for every other message.
                    runCatching { outgoing(row) }.onFailure {
                        attempts.breakOff(row.id, mayHaveLeft = true, ProviderSendAttempts.SEND_ERROR)
                        log("provider send failed category=${it.javaClass.simpleName}")
                    }.getOrNull()
                }

        override fun missingMedia() = media.missing(accountId, AUTOMATIC_PICTURE_AGE_MS)

        override fun saveMedia(ref: String, bytes: ByteArray) {
            savePicture(accountId, ref, bytes)
        }
    }

    companion object {
        private const val IDLE_SECONDS = 60L
        private const val AUTOMATIC_PICTURE_AGE_MS = 24 * 3_600_000L
        private const val OUTGOING = "relay-out:"
        private const val INCOMING = "relay-in:"

        fun isOutgoing(messageId: String) = messageId.startsWith(OUTGOING)
        fun hasMedia(messageId: String) = isOutgoing(messageId) || messageId.startsWith(INCOMING)
        private fun incomingId(accountId: String, providerId: String) = "$INCOMING$accountId:$providerId"
    }
}
