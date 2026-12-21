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

    private val toldWake = HashMap<String, String>() // worker thread only

    private val _pictureRevision = MutableStateFlow(0)

    /** Changes when a picture arrives: the message row itself stays the same, so a screen must watch this. */
    val pictureRevision: StateFlow<Int> = _pictureRevision.asStateFlow()

    fun start() {
        worker.scheduleWithFixedDelay(::syncAll, 2, IDLE_SECONDS, TimeUnit.SECONDS)
    }

    fun isReady(accountId: String): Boolean = portOf(accountId) != null

    /** The line has a new source, or none: forget what the old one was told. */
    fun sourceChanged(accountId: String) = worker.execute {
        toldWake.remove(accountId)
        syncAll()
    }

    fun requestSync() {
        worker.execute(::syncAll)
    }

    /** Stores the message as SENDING and returns at once; its status follows from the port's answer. */
    fun send(accountId: String, canonicalRemote: String, displayName: String, text: String, pictures: List<ProviderMedia>): VoipMessage {
        val id = OUTGOING + UUID.randomUUID()
        media.addOutgoing(id, accountId, pictures)
        val stored = repository.recordOutgoing(
            accountId = accountId,
            remoteAddress = canonicalRemote,
            remoteDisplayName = displayName,
            body = text,
            status = VoipMessageStatus.SENDING,
            transport = VoipMessageTransport.VOIP_SMS_GATEWAY,
            externalId = id,
        )
        worker.execute { runCatching { deliver(stored) } }
        return stored
    }

    /** Same message, same reference: it goes out again only if the provider refused it. */
    fun retry(messageId: String) {
        worker.execute {
            val message = repository.getMessage(messageId) ?: return@execute
            if (!isOutgoing(messageId) || (message.status != VoipMessageStatus.FAILED && message.status != VoipMessageStatus.REJECTED)) return@execute
            repository.updateStatus(messageId, VoipMessageStatus.SENDING)
            runCatching { deliver(message) }
        }
    }

    /** Deleted messages take their pictures with them. */
    fun forget(messageIds: List<String>) = messageIds.filter(::hasMedia).forEach(media::delete)

    fun pictures(messageId: String): List<ProviderMediaStore.Item> = if (hasMedia(messageId)) media.items(messageId) else emptyList()

    /** "Tap to retry" on a picture, whatever its age. */
    fun retryPictures(messageId: String) {
        worker.execute {
            val message = repository.getMessage(messageId) ?: return@execute
            val port = portOf(message.accountId) ?: return@execute
            media.items(messageId).filterNot { it.isReady }.forEach { item ->
                port.media(item.ref)?.takeIf { it.isNotEmpty() }?.let { savePicture(message.accountId, item.ref, it) }
            }
        }
    }

    private fun savePicture(accountId: String, ref: String, bytes: ByteArray) {
        media.save(accountId, ref, bytes)
        _pictureRevision.update { it + 1 }
    }

    private fun deliver(message: VoipMessage) {
        var port = portOf(message.accountId) ?: return
        // voip.ms' direct address takes 160 characters without a picture only;
        // a longer text goes to the line's relay when there is one.
        val pictures = media.outgoing(message.id)
        if (port is VoipMsDirectPort && message.body.length > 160 && pictures.isEmpty()) {
            relayOf(message.accountId)?.let { port = it }
        }
        ProviderMessageSync(port, Store(message.accountId, port)).deliver(outgoing(message))
    }

    private fun outgoing(message: VoipMessage) = ProviderOutgoing(
        clientRef = message.id,
        peer = NanpNumber.digits(message.remoteAddress).orEmpty(),
        text = message.body,
        media = media.outgoing(message.id),
    )

    private fun syncAll() {
        for (accountId in accounts()) {
            // An exception would end the schedule; the next pass starts from stored state.
            runCatching {
                val port = portOf(accountId) ?: return@runCatching
                val endpoint = wakeEndpoint()
                if (toldWake[accountId] != endpoint && port.wakeAt(endpoint)) toldWake[accountId] = endpoint
                val result = ProviderMessageSync(port, Store(accountId, port)).run()
                result.unavailable?.let { log("provider messages unavailable: $it") }
                result.added.forEach { added -> repository.getMessage(incomingId(accountId, added.providerId))?.let(onIncoming) }
            }.onFailure { log("provider messages sync failed: ${it.javaClass.simpleName}") }
        }
    }

    private inner class Store(private val accountId: String, private val port: ProviderMessagePort?) : ProviderMessageStore {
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
            return true
        }

        override fun status(clientRef: String) =
            repository.getMessage(clientRef)?.takeIf { it.accountId == accountId && isOutgoing(it.id) }?.status

        override fun setStatus(clientRef: String, status: VoipMessageStatus, errorDetail: String) =
            repository.updateStatus(clientRef, status, refusalWording(status, errorDetail))

        /**
         * INTERIM wording until product-lead lands (token-route-switch-note items 3-5,
         * limit160-app item 3): the direct port refuses without any reason from voip.ms.
         */
        private fun refusalWording(status: VoipMessageStatus, errorDetail: String): String =
            if (status == VoipMessageStatus.REJECTED && errorDetail.isBlank() && port is VoipMsDirectPort) {
                WORDING_REFUSED_NO_REASON_INTERIM
            } else errorDetail

        override fun unanswered() =
            repository.getMessagesByStatus(accountId, VoipMessageStatus.SENDING).filter { isOutgoing(it.id) }.map(::outgoing)

        override fun missingMedia() = media.missing(accountId, AUTOMATIC_PICTURE_AGE_MS)

        override fun saveMedia(ref: String, bytes: ByteArray) {
            savePicture(accountId, ref, bytes)
        }
    }

    companion object {
        /** INTERIM (limit160-app item 3; token-route-switch-note items 3-5) until product-lead lands. */
        private const val WORDING_REFUSED_NO_REASON_INTERIM =
            "voip.ms refused this message and gives no reason. Check the token and that 'SMS/MMS Webhook URL (3CX)' is on for this number."

        private const val IDLE_SECONDS = 60L
        private const val AUTOMATIC_PICTURE_AGE_MS = 24 * 3_600_000L
        private const val OUTGOING = "relay-out:"
        private const val INCOMING = "relay-in:"

        fun isOutgoing(messageId: String) = messageId.startsWith(OUTGOING)
        fun hasMedia(messageId: String) = isOutgoing(messageId) || messageId.startsWith(INCOMING)
        private fun incomingId(accountId: String, providerId: String) = "$INCOMING$accountId:$providerId"
    }
}
