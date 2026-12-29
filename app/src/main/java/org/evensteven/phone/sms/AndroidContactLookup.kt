package org.evensteven.phone.sms

import android.content.ContentResolver
import android.net.Uri
import android.provider.ContactsContract
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import android.os.CancellationSignal
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import org.evensteven.phone.screening.PhoneNumberMatch
import org.evensteven.smsprovider.ContactLookup
import org.evensteven.smsprovider.ContactResult

/** The caller owns the bounded executor. Use a separate thread for delivery. */
class AndroidContactLookup(
    private val resolver: ContentResolver,
    private val worker: ExecutorService,
    private val timeoutMillis: Long = 500,
    private val consent: () -> Boolean,
    private val homeCountry: String? = null,
) : ContactLookup {
    init { require(timeoutMillis > 0) }

    override fun lookup(sender: String): ContactResult {
        // Play submission: consent-gated reads nothing; the distinct outcome
        // keeps saved-senders-only alerts working (InboundAlertPolicy).
        if (!consent()) return ContactResult.ConsentGated
        val signal = CancellationSignal()
        val future = worker.submit<ContactResult> {
            if (consent()) query(sender, signal) else ContactResult.ConsentGated
        }
        return try {
            future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (timeout: TimeoutException) {
            future.cancel(true)
            signal.cancel()
            ContactResult.TimedOut
        } catch (error: ExecutionException) {
            if (error.cause is SecurityException) {
                ContactResult.AccessRevoked
            } else {
                ContactResult.Missing
            }
        } catch (interrupted: InterruptedException) {
            future.cancel(true)
            signal.cancel()
            Thread.currentThread().interrupt()
            ContactResult.TimedOut
        }
    }

    private fun query(sender: String, signal: CancellationSignal): ContactResult = try {
        val uri = Uri.withAppendedPath(
            ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(sender))
        resolver.query(
            uri,
            arrayOf(ContactsContract.PhoneLookup._ID, ContactsContract.PhoneLookup.NUMBER),
            null, null, null, signal,
        )?.use { cursor ->
            val answers = buildList {
                if (cursor.moveToFirst()) {
                    val numberColumn = cursor.getColumnIndexOrThrow(ContactsContract.PhoneLookup.NUMBER)
                    do {
                        add(cursor.getString(numberColumn))
                    } while (cursor.moveToNext())
                }
            }
            if (PhoneNumberMatch.chooseAnswer(sender, homeCountry, answers) == null) {
                ContactResult.Missing
            } else {
                ContactResult.Found
            }
        } ?: ContactResult.Missing
    } catch (security: SecurityException) {
        ContactResult.AccessRevoked
    }
}
