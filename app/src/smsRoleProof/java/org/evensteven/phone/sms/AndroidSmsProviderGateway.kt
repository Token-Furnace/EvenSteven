package org.evensteven.phone.sms

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.provider.Telephony
import android.provider.Telephony.Sms
import android.telephony.SubscriptionManager
import org.evensteven.phone.sms.eligibility.AndroidSmsRoleSnapshotProducer
import org.evensteven.phone.sms.eligibility.SnapshotSmsRoleGate
import org.evensteven.smsprovider.ProviderIdentityException
import org.evensteven.smsprovider.ProviderInsert
import org.evensteven.smsprovider.SmsProviderGateway
import org.evensteven.smsprovider.SmsRoleGate
import org.evensteven.smspersistence.StoredMessage

/**
 * Android adapter for the role-gated SMS provider boundary.
 *
 * No permission or component is declared in the manifest: the platform grants
 * SMS provider access to the default SMS app, which is exactly what
 * [AndroidSmsRoleGate] checks. Compiled by the :app module.
 */
class AndroidSmsRoleGate(private val context: Context) : SmsRoleGate {

    // API 29+: answer from a RoleManager snapshot, fail-closed on a failed
    // observation. Below API 29 there is no RoleManager, so the existing
    // default-SMS-package check is kept unchanged.
    override fun isSmsRoleHeld(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            SnapshotSmsRoleGate(AndroidSmsRoleSnapshotProducer(context)).isSmsRoleHeld()
        } else {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        }
}

/** Which kind of insert failure happened, for the retry-once decision. */
internal enum class InsertFailureKind {
    NULL_OR_INVALID_URI,
    PROVIDER_EXCEPTION,
    VERIFY_MISMATCH,
    DETERMINISTIC,
}

/** Pure retry-once decision: only after an empty lookup, only for null-URI/exception failures. */
internal object InsertRetryLogic {
    enum class Lookup { EMPTY, FOUND, UNAVAILABLE }

    fun shouldRetry(kind: InsertFailureKind, lookup: Lookup): Boolean =
        lookup == Lookup.EMPTY &&
            (kind == InsertFailureKind.NULL_OR_INVALID_URI || kind == InsertFailureKind.PROVIDER_EXCEPTION)
}

class AndroidSmsProviderGateway(
    private val resolver: ContentResolver,
    private val role: SmsRoleGate,
) : SmsProviderGateway {

    private sealed interface InsertAttempt {
        data class Inserted(val providerId: Long) : InsertAttempt
        data class Failed(val reason: String) : InsertAttempt
        data class Retryable(val kind: InsertFailureKind, val reason: String) : InsertAttempt
    }

    private sealed interface PostFailureLookup {
        data class Found(val providerId: Long) : PostFailureLookup
        data object Empty : PostFailureLookup
        data object Unavailable : PostFailureLookup
    }

    override fun insert(message: StoredMessage): ProviderInsert =
        when (val first = attemptInsert(message)) {
            is InsertAttempt.Inserted -> ProviderInsert.Inserted(first.providerId)
            is InsertAttempt.Failed -> ProviderInsert.Failed(first.reason)
            is InsertAttempt.Retryable -> when (val lookup = lookupAfterFailure(message)) {
                is PostFailureLookup.Found -> ProviderInsert.Inserted(lookup.providerId)
                PostFailureLookup.Unavailable -> ProviderInsert.Failed(first.reason)
                PostFailureLookup.Empty ->
                    if (!InsertRetryLogic.shouldRetry(first.kind, InsertRetryLogic.Lookup.EMPTY)) {
                        ProviderInsert.Failed(first.reason)
                    } else when (val second = attemptInsert(message)) {
                        is InsertAttempt.Inserted -> ProviderInsert.Inserted(second.providerId)
                        is InsertAttempt.Failed -> ProviderInsert.Failed(second.reason)
                        is InsertAttempt.Retryable -> ProviderInsert.Failed(second.reason)
                    }
            }
        }

    /** Look the row up after a retryable failure: found means the insert had in fact committed. */
    private fun lookupAfterFailure(message: StoredMessage): PostFailureLookup = try {
        val found = queryInbox(message)
        if (found == null) PostFailureLookup.Empty else PostFailureLookup.Found(found)
    } catch (security: SecurityException) {
        throw security
    } catch (_: ProviderIdentityException) {
        PostFailureLookup.Unavailable
    } catch (_: RuntimeException) {
        PostFailureLookup.Unavailable
    }

    private fun attemptInsert(message: StoredMessage): InsertAttempt = try {
        requireSubscription(message)
        requireRole()
        val values = ContentValues().apply {
            put(Sms.ADDRESS, message.sender)
            put(Sms.BODY, message.body)
            put(Sms.DATE, message.receivedAt)
            put(Sms.SUBSCRIPTION_ID, message.subscriptionId)
            put(Sms.READ, 0)
        }
        val uri = resolver.insert(Sms.Inbox.CONTENT_URI, values)
            ?: return InsertAttempt.Retryable(
                InsertFailureKind.NULL_OR_INVALID_URI, "provider returned no row URI",
            )
        val id = uri.lastPathSegment?.toLongOrNull()
        if (id == null || id <= 0L ||
            (uri != ContentUris.withAppendedId(Sms.CONTENT_URI, id) &&
                uri != ContentUris.withAppendedId(Sms.Inbox.CONTENT_URI, id))
        ) {
            return InsertAttempt.Retryable(
                InsertFailureKind.NULL_OR_INVALID_URI, "provider returned an invalid inbox row URI",
            )
        }
        // Verify step: a mismatch or ambiguous/inconsistent row is never
        // retried — the row's identity is in doubt and a blind retry could
        // duplicate it.
        val verified = try {
            queryInbox(message, id)
        } catch (security: SecurityException) {
            throw security
        } catch (unverified: ProviderIdentityException) {
            return InsertAttempt.Failed(unverified.message.orEmpty())
        } catch (e: RuntimeException) {
            return InsertAttempt.Failed(e.javaClass.simpleName + ": verify " + (e.message?.take(120) ?: "no message"))
        }
        if (verified != id) {
            InsertAttempt.Failed("inserted inbox row could not be verified")
        } else {
            InsertAttempt.Inserted(id)
        }
    } catch (security: SecurityException) {
        throw security
    } catch (unverified: ProviderIdentityException) {
        // Deterministic preconditions (e.g. missing subscription): no retry.
        InsertAttempt.Failed(unverified.message.orEmpty())
    } catch (e: RuntimeException) {
        // Capture the real exception class and its cleaned message: a generic
        // label would hide why the write failed (emulator repro: locked DB,
        // thread allocation, provider disabled). Never the row address.
        InsertAttempt.Retryable(
            InsertFailureKind.PROVIDER_EXCEPTION,
            e.javaClass.simpleName + ": " + (e.message?.take(120) ?: "no message"),
        )
    }

    override fun findProviderId(message: StoredMessage): Long? = queryInbox(message)

    /**
     * A successful empty inbox query is the only evidence that this row is
     * absent. Unavailable, ambiguous or inconsistent results forbid insertion.
     */
    private fun queryInbox(message: StoredMessage, expectedId: Long? = null): Long? {
        requireSubscription(message)
        requireRole()
        val exactMatch = "${Sms.SUBSCRIPTION_ID} = ? AND ${Sms.ADDRESS} = ? AND " +
            "${Sms.BODY} = ? AND ${Sms.DATE} = ?"
        val args = arrayOf(message.subscriptionId.toString(), message.sender,
            message.body, message.receivedAt.toString())
        val projection = arrayOf(Sms._ID, Sms.SUBSCRIPTION_ID, Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE)
        try {
            val cursor = if (expectedId == null) {
                resolver.query(Sms.Inbox.CONTENT_URI, projection, exactMatch, args, null)
            } else {
                resolver.query(Sms.Inbox.CONTENT_URI, projection, "$exactMatch AND ${Sms._ID} = ?",
                    args + expectedId.toString(), null)
            } ?: throw ProviderIdentityException("provider inbox lookup unavailable")
            return cursor.use {
                if (!it.moveToFirst()) return@use null
                val id = it.getString(0)?.toLongOrNull()
                if (id == null || id <= 0L || (expectedId != null && id != expectedId) ||
                    it.getString(1) != args[0] ||
                    it.getString(2) != message.sender || it.getString(3) != message.body ||
                    it.getString(4) != args[3] || it.getString(5) != Sms.MESSAGE_TYPE_INBOX.toString() ||
                    it.moveToNext()
                ) {
                    throw ProviderIdentityException("provider inbox identity mismatched or ambiguous")
                }
                id
            }
        } catch (security: SecurityException) {
            throw security
        } catch (unverified: ProviderIdentityException) {
            throw unverified
        } catch (e: RuntimeException) {
            throw ProviderIdentityException(e.javaClass.simpleName + ": lookup " + (e.message?.take(120) ?: "no message"))
        }
    }

    private fun requireSubscription(message: StoredMessage) {
        if (message.subscriptionId < 0 || message.subscriptionId == SubscriptionManager.DEFAULT_SUBSCRIPTION_ID) {
            throw ProviderIdentityException("missing concrete subscription ID")
        }
    }

    private fun requireRole() {
        if (!role.isSmsRoleHeld()) throw SecurityException("SMS role not held")
    }

    override fun markRead(providerId: Long): Boolean {
        if (providerId <= 0L) return false
        requireRole()
        return resolver.update(
            ContentUris.withAppendedId(Sms.CONTENT_URI, providerId),
            ContentValues().apply { put(Sms.READ, 1) },
            null, null,
        ) > 0
    }
}
