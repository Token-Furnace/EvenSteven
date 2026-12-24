package org.evensteven.phone.messaging

/** Durable [SendAttemptLog] backed by the voip_messages row (one store). */
class VoipMessageSendAttemptLog(private val repository: VoipMessageRepository) : SendAttemptLog {
    override fun started(clientRef: String): Boolean = repository.isSendAttemptStarted(clientRef)

    override fun startedOnRetrySafeRoute(clientRef: String): Boolean =
        repository.sendAttemptStartedOnRetrySafeRoute(clientRef)

    override fun markStarted(clientRef: String) = repository.markSendAttemptStarted(clientRef)

    override fun markStarted(clientRef: String, retriesNoAnswer: Boolean) =
        repository.markSendAttemptStarted(clientRef, retriesNoAnswer)

    override fun finished(clientRef: String) = repository.clearSendAttemptStarted(clientRef)
}
