package org.evensteven.phone.model

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import org.evensteven.phone.R

enum class CallTransportType {
    CELLULAR,
    SIP
}

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED
}

enum class CallPhase(@StringRes val labelRes: Int) {
    IDLE(R.string.phase_ended),
    DIALING(R.string.phase_dialing),
    RINGING(R.string.phase_ringing),
    INCOMING(R.string.phase_incoming),
    CONNECTING(R.string.phase_connecting),
    ACTIVE(R.string.phase_active),
    ON_HOLD(R.string.phase_on_hold),
    DISCONNECTING(R.string.phase_disconnecting),
    ENDED(R.string.phase_ended)
}

enum class AudioRoute(@StringRes val labelRes: Int) {
    EARPIECE(R.string.audio_earpiece),
    SPEAKER(R.string.audio_speaker),
    BLUETOOTH(R.string.audio_bluetooth),
    WIRED_HEADSET(R.string.audio_headset)
}

@Immutable
data class UnifiedCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val contactPhotoUri: String? = null,
    val isIncoming: Boolean,
    val phase: CallPhase = CallPhase.IDLE,
    val connectedAtMs: Long = 0L,
    val isMuted: Boolean = false,
    val isOnHold: Boolean = false,
    val canHold: Boolean = true,
    val canMerge: Boolean = false,
    val isConference: Boolean = false,
    val conferenceCount: Int = 0,
    val audioRoute: AudioRoute = AudioRoute.EARPIECE,
    val availableRoutes: Set<AudioRoute> = setOf(AudioRoute.EARPIECE, AudioRoute.SPEAKER),
    val detailBadge: String = "",
    val mediaEncryption: SipMediaEncryption = SipMediaEncryption.NONE,
    val encryptionVerified: Boolean = false,
    val zrtpSasToken: String = "",
    val isVideoCall: Boolean = false,
    val localVideoEnabled: Boolean = false,
    val remoteVideoEnabled: Boolean = false,
    val incomingVideoOffer: Boolean = false,
    val canSwitchCamera: Boolean = false
)

@Immutable
data class SecondaryCallInfo(
    val callId: String,
    val transportType: CallTransportType,
    val remoteName: String,
    val remoteNumber: String,
    val phase: CallPhase,
    val lineLabel: String
)

@Immutable
data class UnifiedCallState(
    val primaryCall: UnifiedCallInfo? = null,
    val secondaryCall: SecondaryCallInfo? = null
) {
    val hasActiveCall: Boolean get() = primaryCall != null
}

@Immutable
data class UnifiedCallRecord(
    val uniqueKey: String,
    val localDbId: Long? = null,
    val systemCallLogId: Long? = null,
    val transportType: CallTransportType,
    val lineId: CallLineId?,
    val lineLabel: String,
    val remoteNumber: String,
    val remoteName: String,
    val direction: CallDirection,
    val timestampMs: Long,
    val durationSec: Long
) {
    val initialChar: String = remoteName.ifBlank { remoteNumber }
        .firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
}

@Immutable
data class FavoriteContact(
    val id: Long = 0,
    val name: String,
    val number: String,
    val pinnedLineKey: String = ""
) {
    val pinnedLineId: CallLineId?
        get() = CallLineId.fromStorageKey(pinnedLineKey)
}

@Immutable
data class DeviceContact(
    val id: String,
    val name: String,
    val number: String,
    val photoUri: String? = null,
    val contactId: Long? = null,
    val digitsOnly: String = number.filter { it.isDigit() },
    val t9Name: String = toT9Key(name)
) {
    val initialChar: String = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "?"

    companion object {
        fun toT9Key(text: String): String = buildString(text.length) {
            for (ch in text.lowercase()) {
                val d = when (ch) {
                    'a', 'b', 'c', 'а', 'б', 'в', 'г', 'ґ', 'ä', 'á', 'à', 'â', 'ą', 'ā', 'č', 'ć' -> '2'
                    'd', 'e', 'f', 'д', 'е', 'ё', 'є', 'ж', 'з', 'é', 'è', 'ê', 'ę', 'ē', 'ė', 'ž', 'ź' -> '3'
                    'g', 'h', 'i', 'и', 'і', 'ї', 'й', 'к', 'л', 'í', 'ì', 'î', 'į', 'ī', 'ģ', 'ķ', 'ļ' -> '4'
                    'j', 'k', 'l', 'м', 'н', 'о', 'п', 'ń', 'ņ', 'ñ', 'ö', 'ó', 'ò', 'ô', 'õ' -> '5'
                    'm', 'n', 'o', 'р', 'с', 'т', 'у', 'ў', 'š', 'ś', 'ü', 'ú', 'ù', 'û', 'ū', 'ų' -> '6'
                    'p', 'q', 'r', 's', 'ф', 'х', 'ц', 'ч' -> '7'
                    't', 'u', 'v', 'ш', 'щ', 'ъ', 'ы', 'ь' -> '8'
                    'w', 'x', 'y', 'z', 'э', 'ю', 'я' -> '9'
                    in '0'..'9' -> ch
                    else -> null
                }
                if (d != null) append(d)
            }
        }
    }
}
