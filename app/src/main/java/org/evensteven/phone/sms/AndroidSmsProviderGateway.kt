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
 * No provider-surface permission is needed: the platform grants SMS provider
 * access to the default SMS app, which is exactly what [AndroidSmsRoleGate]
 * checks. Compiled by the :app module in every build.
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

class AndroidSmsProviderGateway(
    private val resolver: ContentResolver,
    private val role: SmsRoleGate,
) : SmsProviderGateway {
    override fun insert(message: StoredMessage): ProviderInsert = try {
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
            ?: throw ProviderIdentityException("provider returned no row URI")
        val id = uri.lastPathSegment?.toLongOrNull()
        if (id == null || id <= 0L ||
            (uri != ContentUris.withAppendedId(Sms.CONTENT_URI, id) &&
                uri != ContentUris.withAppendedId(Sms.Inbox.CONTENT_URI, id))
        ) {
            throw ProviderIdentityException("provider returned an invalid inbox row URI")
        }
        if (queryInbox(message, id) != id) {
            throw ProviderIdentityException("inserted inbox row could not be verified")
        }
        ProviderInsert.Inserted(id)
    } catch (security: SecurityException) {
        throw security
    } catch (unverified: ProviderIdentityException) {
        ProviderInsert.Failed(unverified.message.orEmpty())
    } catch (_: RuntimeException) {
        ProviderInsert.Failed("provider insert failed")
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
        } catch (_: RuntimeException) {
            throw ProviderIdentityException("provider inbox lookup failed")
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
