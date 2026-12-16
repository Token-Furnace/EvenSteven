package org.evensteven.smsprovider

import org.evensteven.smspersistence.StoredMessage

/** Outcome of one insert into the platform SMS provider. */
sealed interface ProviderInsert {
    data class Inserted(val providerId: Long) : ProviderInsert
    data object Duplicate : ProviderInsert
    data class Failed(val reason: String) : ProviderInsert
}

/** The SMS provider surface, implemented by the Android adapter. */
interface SmsProviderGateway {
    fun insert(message: StoredMessage): ProviderInsert
    fun findProviderId(message: StoredMessage): Long?
    fun markRead(providerId: Long): Boolean
}

/** Whether this app currently holds the SMS role. */
fun interface SmsRoleGate {
    fun isSmsRoleHeld(): Boolean
}

/**
 * Durable local ACK state. A process death after the provider commit but
 * before the local ACK must not duplicate an inbox row or an alert, so the
 * provider id and the alert decision are recorded here before they are acted
 * on. The platform layer supplies a durable implementation;
 * `InMemoryAckJournal` only lives for one process.
 */
interface AckJournal {
    fun providerId(message: StoredMessage): Long?
    fun recordProvider(message: StoredMessage, providerId: Long)
    fun alertDecided(message: StoredMessage): Boolean
    fun recordAlertDecision(message: StoredMessage)
}
