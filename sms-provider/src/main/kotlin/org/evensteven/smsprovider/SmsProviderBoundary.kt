package org.evensteven.smsprovider

import org.evensteven.smspersistence.StoredMessage

/**
 * Role-gated boundary between SMS assembly and the Android SMS provider.
 *
 * Manifest-free by design: nothing here declares a permission or component.
 * The caller supplies the role gate and the platform gateway; the Android
 * adapter lives in the app module. No provider read happens after role loss,
 * a failed provider insert keeps the message in the outbox, and a failed
 * notification keeps both the saved message and its unsent notification.
 */

/** Outcome of one insert into the platform SMS provider. */
sealed interface ProviderInsert {
    data class Inserted(val providerId: Long) : ProviderInsert
    data object Duplicate : ProviderInsert
    data class Failed(val reason: String) : ProviderInsert
}

/** The gateway could not prove row identity or absence. Do not treat this as a miss. */
class ProviderIdentityException(message: String) : RuntimeException(message)

/** The SMS provider surface, implemented by the Android adapter. */
interface SmsProviderGateway {
    fun insert(message: StoredMessage): ProviderInsert
    /** Returns null only for a successful lookup with no row. */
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
 * [InMemoryAckJournal] only lives for one process.
 */
interface AckJournal {
    fun providerId(message: StoredMessage): Long?
    fun recordProvider(message: StoredMessage, providerId: Long)
    fun alertDecided(message: StoredMessage): Boolean
    fun recordAlertDecision(message: StoredMessage)
}

class InMemoryAckJournal : AckJournal {
    private val providerIds = mutableMapOf<StoredMessage, Long>()
    private val decidedAlerts = mutableSetOf<StoredMessage>()

    override fun providerId(message: StoredMessage): Long? = providerIds[message]

    override fun recordProvider(message: StoredMessage, providerId: Long) {
        providerIds[message] = providerId
    }

    override fun alertDecided(message: StoredMessage): Boolean =
        message in decidedAlerts

    override fun recordAlertDecision(message: StoredMessage) {
        decidedAlerts += message
    }
}

data class DeliveryOutcome(
    val message: StoredMessage,
    val providerId: Long? = null,
    val stored: Boolean = false,
    val notified: Boolean = false,
    val error: String? = null,
)

/**
 * Role-gated provider boundary. Every operation is synchronized and refused
 * once the role is lost; the gateway is never touched after that.
 */
class RoleGatedSmsProvider(
    private val contacts: ContactLookup,
    private val gateway: SmsProviderGateway,
    private val role: SmsRoleGate,
    private val notify: (StoredMessage) -> Boolean,
    private val journal: AckJournal = InMemoryAckJournal(),
) {
    private val saved = mutableListOf<StoredMessage>()
    private val outbox = mutableListOf<StoredMessage>()
    private val unsentNotifications = mutableListOf<StoredMessage>()
    private var roleLost = false

    @Synchronized
    fun onRoleLost() {
        roleLost = true
    }

    /** Clears the loss latch only when the live gate reports the role again. */
    @Synchronized
    fun onRoleRegained(): Boolean {
        roleLost = !role.isSmsRoleHeld()
        return !roleLost
    }

    @Synchronized
    fun saved(): List<StoredMessage> = saved.toList()

    /** Messages whose provider insert failed; they are never dropped. */
    @Synchronized
    fun outbox(): List<StoredMessage> = outbox.toList()

    /** Saved messages whose notification posting failed. */
    @Synchronized
    fun unsentNotifications(): List<StoredMessage> = unsentNotifications.toList()

    @Synchronized
    fun deliver(message: StoredMessage): DeliveryOutcome {
        if (!roleHeld()) {
            // Only retry messages accepted while we held the role.
            return DeliveryOutcome(message, error = "role not held")
        }
        return persist(message)
    }

    @Synchronized
    fun retryOutbox(): List<DeliveryOutcome> {
        val outcomes = mutableListOf<DeliveryOutcome>()
        val queued = outbox.toList()
        outbox.clear()
        for ((index, message) in queued.withIndex()) {
            if (!roleHeld()) {
                // Role lost during replay: keep this and the rest queued.
                queued.drop(index).forEach { queueOutbox(it) }
                outcomes += DeliveryOutcome(message, error = "role not held")
                break
            }
            outcomes += persist(message)
        }
        return outcomes
    }

    @Synchronized
    fun retryNotifications(): List<DeliveryOutcome> {
        val outcomes = mutableListOf<DeliveryOutcome>()
        val queued = unsentNotifications.toList()
        unsentNotifications.clear()
        for ((index, message) in queued.withIndex()) {
            if (!roleHeld()) {
                queued.drop(index).forEach { queueNotification(it) }
                outcomes += DeliveryOutcome(message, stored = true,
                    error = "role not held")
                break
            }
            if (!contacts.isSavedContact(message.sender)) {
                outcomes += DeliveryOutcome(message, stored = true)
                continue
            }
            val notified = try {
                if (!roleHeld()) throw SecurityException("role lost during lookup")
                post(message)
            } catch (security: SecurityException) {
                loseRole()
                false
            }
            if (!notified) queueNotification(message)
            outcomes += DeliveryOutcome(message, stored = true,
                notified = notified,
                error = if (notified) null else "notification failed")
        }
        return outcomes
    }

    /** Provider read; refused after role loss, including mid-call loss. */
    @Synchronized
    fun markRead(message: StoredMessage): Boolean {
        if (!roleHeld()) return false
        val providerId = try {
            gateway.findProviderId(message)
        } catch (security: SecurityException) {
            loseRole()
            return false
        } catch (_: ProviderIdentityException) {
            return false
        } ?: return false
        if (providerId <= 0L) return false
        // The role can be revoked between the lookup and the write.
        if (!roleHeld()) return false
        return try {
            gateway.markRead(providerId)
        } catch (security: SecurityException) {
            loseRole()
            false
        }
    }

    private fun roleHeld(): Boolean = !roleLost && role.isSmsRoleHeld()

    private fun loseRole() {
        roleLost = true
    }

    private fun queueOutbox(message: StoredMessage) {
        if (message !in outbox) outbox += message
    }

    private fun queueNotification(message: StoredMessage) {
        if (message !in unsentNotifications) unsentNotifications += message
    }

    private fun persist(message: StoredMessage): DeliveryOutcome = try {
        persistVerified(message)
    } catch (unverified: ProviderIdentityException) {
        queueOutbox(message)
        DeliveryOutcome(message, error = unverified.message)
    }

    private fun persistVerified(message: StoredMessage): DeliveryOutcome {
        val known = journal.providerId(message)?.let(::requirePositiveId)
        val providerId: Long
        if (known != null) {
            // The provider commit already happened in an earlier process.
            providerId = known
        } else {
            if (!roleHeld()) {
                queueOutbox(message)
                return DeliveryOutcome(message, error = "role not held")
            }
            // Reconcile first: never assume the provider lacks the row (an
            // insert may have committed before a crash) and never assume an
            // insert is idempotent.
            val existing = try {
                gateway.findProviderId(message)
            } catch (security: SecurityException) {
                loseRole()
                queueOutbox(message)
                return DeliveryOutcome(message,
                    error = "role lost during reconciliation")
            }
            if (existing != null) {
                providerId = existing
            } else {
                if (!roleHeld()) {
                    queueOutbox(message)
                    return DeliveryOutcome(message, error = "role not held")
                }
                val result = try {
                    gateway.insert(message)
                } catch (security: SecurityException) {
                    // The role was revoked inside the call: stop and keep it.
                    loseRole()
                    queueOutbox(message)
                    return DeliveryOutcome(message,
                        error = "role lost during insert")
                }
                providerId = when (result) {
                    is ProviderInsert.Failed -> {
                        queueOutbox(message)
                        return DeliveryOutcome(message, error = result.reason)
                    }
                    is ProviderInsert.Inserted -> result.providerId
                    ProviderInsert.Duplicate -> {
                        // Never assume Duplicate means stored: ask again.
                        if (!roleHeld()) {
                            queueOutbox(message)
                            return DeliveryOutcome(message, error = "role not held")
                        }
                        val found = try {
                            gateway.findProviderId(message)
                        } catch (security: SecurityException) {
                            loseRole()
                            queueOutbox(message)
                            return DeliveryOutcome(message,
                                error = "role lost during lookup")
                        }
                        if (found == null) {
                            queueOutbox(message)
                            return DeliveryOutcome(message,
                                error = "duplicate without a provider row")
                        }
                        found
                    }
                }
            }
            // Local ACK, recorded before the alert: a process death after the
            // provider commit cannot duplicate the inbox row on redelivery.
            journal.recordProvider(message, requirePositiveId(providerId))
        }
        if (message !in saved) saved += message
        val alreadyDecided = journal.alertDecided(message)
        var notified = false
        if (!alreadyDecided) {
            // At-most-once decision: recorded before posting, so a process
            // death can lose the notification but never duplicate the alert.
            journal.recordAlertDecision(message)
            if (!roleHeld()) {
                queueNotification(message)
                return DeliveryOutcome(message, providerId = providerId, stored = true,
                    error = "role not held")
            }
            if (!contacts.isSavedContact(message.sender)) {
                return DeliveryOutcome(message, providerId = providerId, stored = true)
            }
            notified = if (roleHeld()) {
                try {
                    post(message)
                } catch (security: SecurityException) {
                    loseRole()
                    false
                }
            } else {
                false
            }
            if (!notified) queueNotification(message)
        }
        return DeliveryOutcome(message, providerId = providerId, stored = true,
            notified = notified,
            error = when {
                alreadyDecided || notified -> null
                else -> "notification failed"
            })
    }

    private fun requirePositiveId(id: Long): Long {
        if (id <= 0L) throw ProviderIdentityException("provider returned a nonpositive row ID")
        return id
    }

    private fun post(message: StoredMessage): Boolean {
        return try {
            notify(message)
        } catch (denied: SecurityException) {
            throw denied
        } catch (_: RuntimeException) {
            false
        }
    }
}
