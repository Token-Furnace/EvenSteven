package org.evensteven.phone.telecom

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.telecom.PhoneAccount
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager

/**
 * Registers EvenSteven's Self-Managed VoIP PhoneAccount (strictly isolated from cellular SIMs).
 */
class SipTelecomHelper(private val context: Context) {

    private val telecomManager = context.getSystemService(Context.TELECOM_SERVICE) as TelecomManager

    val phoneAccountHandle: PhoneAccountHandle by lazy {
        PhoneAccountHandle(
            ComponentName(context, VoipConnectionService::class.java),
            ACCOUNT_ID
        )
    }

    fun registerPhoneAccount() {
        val account = PhoneAccount.builder(phoneAccountHandle, "EvenSteven SIP")
            .setCapabilities(PhoneAccount.CAPABILITY_SELF_MANAGED)
            .addSupportedUriScheme(PhoneAccount.SCHEME_SIP)
            .build()
        runCatching {
            telecomManager.registerPhoneAccount(account)
        }
    }

    @SuppressLint("MissingPermission")
    fun placeOutgoingSipCall(
        requestId: String,
        number: String,
        accountId: String,
        displayName: String
    ): Boolean {
        return try {
            registerPhoneAccount()
            val uri = sipAddressOf(number)
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, phoneAccountHandle)
                putBoolean(TelecomManager.EXTRA_START_CALL_WITH_SPEAKERPHONE, false)
                putBundle(
                    TelecomManager.EXTRA_OUTGOING_CALL_EXTRAS,
                    Bundle().apply {
                        putString(EXTRA_REQUEST_ID, requestId)
                        putString(EXTRA_SIP_ACCOUNT_ID, accountId)
                        putString(EXTRA_REMOTE_NUMBER, number)
                        putString(EXTRA_REMOTE_NAME, displayName)
                    }
                )
            }
            telecomManager.placeCall(uri, extras)
            true
        } catch (_: Exception) {
            false
        }
    }

    fun reportIncomingSipCall(
        callId: String,
        number: String,
        accountId: String,
        displayName: String
    ): Boolean {
        return try {
            registerPhoneAccount()
            val uri = sipAddressOf(number)
            val extras = Bundle().apply {
                putParcelable(TelecomManager.EXTRA_INCOMING_CALL_ADDRESS, uri)
                putString(EXTRA_SIP_CALL_ID, callId)
                putString(EXTRA_SIP_ACCOUNT_ID, accountId)
                putString(EXTRA_REMOTE_NUMBER, number)
                putString(EXTRA_REMOTE_NAME, displayName)
            }
            telecomManager.addNewIncomingCall(phoneAccountHandle, extras)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Builds a well-formed Telecom address. Never calls fromParts with a value that already
     * has a scheme (which would produce sip:sip:...). The self-managed PhoneAccount only
     * advertises "sip", so a sips: target is wrapped as sip: for Telecom; the true target is
     * carried in EXTRA_REMOTE_NUMBER and used by the engine, so it is not downgraded.
     */
    private fun sipAddressOf(number: String): Uri {
        val trimmed = number.trim()
        return when {
            trimmed.startsWith("sip:", ignoreCase = true) -> Uri.parse(trimmed)
            trimmed.startsWith("sips:", ignoreCase = true) ->
                Uri.parse("sip:" + trimmed.substring("sips:".length))
            else -> Uri.fromParts(PhoneAccount.SCHEME_SIP, trimmed, null)
        }
    }

    companion object {
        const val ACCOUNT_ID = "evensteven_self_managed_voip"
        const val EXTRA_REQUEST_ID = "extra_request_id"
        const val EXTRA_SIP_CALL_ID = "extra_sip_call_id"
        const val EXTRA_SIP_ACCOUNT_ID = "extra_sip_account_id"
        const val EXTRA_REMOTE_NUMBER = "extra_remote_number"
        const val EXTRA_REMOTE_NAME = "extra_remote_name"
    }
}
