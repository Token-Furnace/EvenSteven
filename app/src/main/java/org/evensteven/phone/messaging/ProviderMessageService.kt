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
    private val domainOf: (accountId: String) -> String,
    /** This phone's own push address, empty without push. The sources are told again whenever it changes. */
    private val wakeEndpoint: () -> String,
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

    private val _pictureRevision = MutableStateFlow(0)

    /** Changes when a picture arrives: the message row itself stays the same, so a screen must watch this. */
    val pictureRevision: StateFlow<Int> = _pictureRevision.asStateFlow()

    fun start() {
        worker.scheduleWithFixedDelay(::syncAll, 2, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    fun isReady(accountId: String): Boolean = cachedPortOf(accountId) != null

    /** What this line can send with, for the composer's length hint; null without a provider source. */
    fun lineOf(accountId: String): LineMessaging? = when (cachedPortOf(accountId)) {
        null -> null
        is VoipMsDualPort -> LineMessaging(token = true, relay = true)
        is VoipMsDirectPort -> LineMessaging(token = true, relay = false)
        else -> LineMessaging(token = false, relay = true)
    }

    /** The line has a new source, or none: forget what the old one was told. */
    fun sourceChanged(accountId: String) = worker.execute {
        toldWake.remove(accountId)
        invalidatePort(accountId)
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
    }

    /** Private cached version of portOf: one port instance per account for the process (clientRef dedupe lives in the port). */
    private fun cachedPortOf(id: String): ProviderMessagePort? =
        synchronized(portCache) { portCache.getOrPut(id) { portOf(id) } }

    /** Private cached version of relayOf: one relay port instance per account for the process. */
    private fun cachedRelayOf(id: String): ProviderMessagePort? =
        synchronized(relayCache) { relayCache.getOrPut(id) { relayOf(id) } }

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
            if (!isOutgoing(messageId) || message.status != VoipMessageStatus.FAILED) return@onWorker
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
            val port = cachedPortOf(message.accountId) ?: return@onWorker
            media.items(messageId).filterNot { it.isReady }.forEach { item ->
                port.media(item.ref)?.takeIf { it.isNotEmpty() }?.let { savePicture(message.accountId, item.ref, it) }
            }
        }
    }

    private fun savePicture(accountId: String, ref: String, bytes: ByteArray) {
        media.save(accountId, ref, bytes)
        _pictureRevision.update { it + 1 }
    }

    /** [handOver] is called right before the port is asked: from then on the message may have left. */
    private fun deliver(message: VoipMessage, handOver: () -> Unit) {
        val initialPort = cachedPortOf(message.accountId)
        if (initialPort == null) {
            // The line's source (relay/direct token) was removed while this
            // message was queued: surface an explicit, retryable failure
            // instead of leaving the row silently SENDING forever.
            repository.updateStatus(message.id, VoipMessageStatus.FAILED, ProviderSendAttempts.NO_SOURCE)
            log("provider send failed category=no_source")
            return
        }
        var port: ProviderMessagePort = initialPort
        // voip.ms' direct address takes 160 characters without a picture only;
        // a longer text goes to the line's relay when there is one.
        val pictures = media.outgoing(message.id)
        if (port is VoipMsDirectPort && message.body.length > 160 && pictures.isEmpty()) {
            cachedRelayOf(message.accountId)?.let { port = it }
        }
        // Read before the hand-over: an unreadable picture means nothing left.
        val request = outgoing(message)
        ProviderMessageSync(port, Store(message.accountId), sendAttemptLog).deliver(request, handOver)
    }

    private fun outgoing(message: VoipMessage) = ProviderOutgoing(
        clientRef = message.id,
        peer = NanpNumber.digits(message.remoteAddress).orEmpty(),
        text = message.body,
        media = media.outgoing(message.id),
        // retry() hands over the row as it was read: still failed.
        retry = message.status == VoipMessageStatus.FAILED,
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
            .filterKeys { portOf(it) == null }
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
                val result = ProviderMessageSync(port, Store(accountId), sendAttemptLog).run()
                result.unavailable?.let { log("provider messages unavailable: $it") }
                result.added.forEach { added -> repository.getMessage(incomingId(accountId, added.providerId))?.let(onIncoming) }
            }.onFailure { log("provider messages sync failed: ${it.javaClass.simpleName}") }
        }
    }

    private inner class Store(private val accountId: String) : ProviderMessageStore {
        override fun cursor() = repository.providerCursor(accountId)
        override fun saveCursor(cursor: String) = repository.saveProviderCursor(accountId, cursor)
        override fun historyDone() = repository.providerHistoryDone(accountId)
        override fun markHistoryDone() = repository.markProviderHistoryDone(accountId)

        override fun addIncoming(message: ProviderIncoming, firstSync: Boolean): Boolean {
            val id = incomingId(accountId, message.providerId)
            if (repository.getMessage(id) != null) return false
            val bare = VoipMessageRepository.canonicalizeRemoteAddress(message.peer, domainOf(accountId))
            // The index first: a message must never show without its pending picture.
            media.add(id, accountId, message.media)
            repository.recordIncoming(
                accountId = accountId,
                remoteAddress = NanpNumber.sameContact(bare, repository.remoteAddresses(accountId)),
                remoteDisplayName = message.peer,
                body = message.text,
                transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
                externalId = id,
                timestampMs = message.timestampMs,
                isRead = firstSync,
            )
            // A dropped write must end the pass before the cursor moves past this text.
            check(repository.getMessage(id) != null) { "incoming message was not stored" }
            return true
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
