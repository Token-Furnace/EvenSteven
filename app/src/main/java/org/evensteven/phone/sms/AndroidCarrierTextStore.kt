package org.evensteven.phone.sms

import android.app.NotificationManager
import android.content.Context
import android.net.Uri
import android.provider.Telephony
import org.evensteven.phone.data.CarrierSmsHistoryMapper
import org.evensteven.phone.sms.eligibility.MmsScreeningStore
import org.evensteven.phone.sms.eligibility.MmsLive
import org.evensteven.phone.sms.eligibility.ProofMmsRuntime
import org.evensteven.phone.sms.eligibility.deletePrivateBlockedCopies
import org.evensteven.phone.sms.eligibility.deletePrivateInboundCopies
import org.evensteven.phone.sms.eligibility.smsRoleLogger
import org.evensteven.phone.telecom.carrierCountries

/** Android's SMS and MMS store plus the app's private copies. Blocking. */
internal class AndroidCarrierTextStore(private val context: Context) : CarrierTextStore {

    override fun roleHeld(): Boolean = AndroidSmsRoleGate(context).isSmsRoleHeld()

    override fun rows(mms: Boolean): Map<Long, String>? = runCatching {
        if (mms) MmsLive.threadKeys(context) else smsThreadKeys()
    }.onFailure { smsRoleLogger("SMS_DELETE category=read_failed error=${it.javaClass.simpleName}") }.getOrNull()

    private fun smsThreadKeys(): Map<Long, String>? = context.contentResolver.query(
        Telephony.Sms.CONTENT_URI,
        arrayOf(Telephony.Sms._ID, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.ADDRESS),
        null, null, null,
    )?.use { cursor ->
        val regions = carrierCountries(context)
        buildMap {
            while (cursor.moveToNext()) {
                val sub = cursor.getInt(1)
                put(cursor.getLong(0), CarrierSmsHistoryMapper.carrierThreadKey(sub, cursor.getString(2).orEmpty(), regions[sub]))
            }
        }
    }

    override fun delete(mms: Boolean, ids: Collection<Long>) {
        val uri: Uri = if (mms) MmsLive.MMS else Telephony.Sms.CONTENT_URI
        ids.chunked(CHUNK).forEach { chunk ->
            runCatching {
                val deleted = context.contentResolver.delete(uri, "_id IN (${chunk.joinToString(",")})", null)
                if (mms && deleted == chunk.size) MmsScreeningStore.forget(context, chunk)
            }.onFailure { smsRoleLogger("SMS_DELETE category=delete_failed error=${it.javaClass.simpleName}") }
        }
    }

    override fun forgetPrivate(threadKey: String?, smsIds: Set<Long>): Boolean = runCatching {
        deletePrivateInboundCopies(context, threadKey, smsIds, inboxTexts(smsIds))
    }.onFailure { smsRoleLogger("SMS_DELETE category=copy_failed error=${it.javaClass.simpleName}") }
        .getOrDefault(false)
        .also { if (!it) smsRoleLogger("SMS_DELETE category=copy_left") }

    private fun inboxTexts(ids: Set<Long>): Map<Long, InboxText> = buildMap {
        ids.chunked(CHUNK).forEach { chunk ->
            val cursor = context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.SUBSCRIPTION_ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                "_id IN (${chunk.joinToString(",")})", null, null,
            ) ?: error("inbox unreadable")
            cursor.use {
                while (it.moveToNext()) {
                    put(it.getLong(0), InboxText(it.getInt(1), it.getString(2).orEmpty(), it.getString(3).orEmpty(), it.getLong(4)))
                }
            }
        }
    }

    override fun forgetMmsCards(mmsIds: Set<Long>): Boolean = runCatching {
        ProofMmsRuntime.forgetMessages(MmsLive.transactions(context, mmsIds) ?: error("mms unreadable"))
    }.onFailure { smsRoleLogger("SMS_DELETE category=card_failed error=${it.javaClass.simpleName}") }.getOrDefault(false)

    override fun cleared(threads: Set<String>, smsIds: Set<Long>): Boolean = runCatching {
        // The alert in the shade is a copy of the text too.
        val shade = context.getSystemService(NotificationManager::class.java)
        threads.forEach { shade?.cancel(it, it.hashCode()) }
        smsIds.forEach { SmsReports.of(context).forget(it) }
    }.onFailure { smsRoleLogger("SMS_DELETE category=cleanup_failed error=${it.javaClass.simpleName}") }.isSuccess

    override fun deleteMmsCards(threadKey: String): Boolean = ProofMmsRuntime.forgetThread(threadKey)

    override fun deleteBlocked(id: Long?): Boolean = runCatching {
        if (id == null) {
            val pictures = rows(mms = true)?.filterValues { it == CarrierSmsHistoryMapper.BLOCKED_THREAD_KEY }?.keys
                ?: error("mms unreadable")
            if (pictures.isNotEmpty()) {
                check(forgetMmsCards(pictures))
                delete(mms = true, pictures)
                val remaining = rows(mms = true) ?: error("mms unreadable")
                check(pictures.none { it in remaining })
            }
        }
        deletePrivateBlockedCopies(context, id)
    }
        .onFailure { smsRoleLogger("SMS_DELETE category=blocked_failed error=${it.javaClass.simpleName}") }.isSuccess

    private companion object {
        const val CHUNK = 500
    }
}
