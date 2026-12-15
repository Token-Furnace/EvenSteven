package org.evensteven.phone.model

import androidx.compose.runtime.Immutable

/**
 * Strongly-typed identifier for an outgoing/incoming calling line.
 * Never conflates a cellular SIM with a SIP account.
 */
@Immutable
sealed class CallLineId {
    abstract val storageKey: String

    data class Sim(
        val componentClassName: String,
        val handleId: String
    ) : CallLineId() {
        override val storageKey: String
            get() = "$SIM_PREFIX$componentClassName$SEP$handleId"
    }

    data class Sip(
        val accountId: String
    ) : CallLineId() {
        override val storageKey: String
            get() = "$SIP_PREFIX$accountId"
    }

    companion object {
        private const val SIM_PREFIX = "sim:"
        private const val SIP_PREFIX = "sip:"
        private const val SEP = "|"

        fun fromStorageKey(raw: String?): CallLineId? {
            if (raw.isNullOrBlank()) return null
            return when {
                raw.startsWith(SIM_PREFIX) -> {
                    val body = raw.removePrefix(SIM_PREFIX)
                    val idx = body.indexOf(SEP)
                    if (idx <= 0 || idx >= body.length - 1) return null
                    val comp = body.substring(0, idx)
                    val id = body.substring(idx + 1)
                    Sim(componentClassName = comp, handleId = id)
                }
                raw.startsWith(SIP_PREFIX) -> {
                    val id = raw.removePrefix(SIP_PREFIX)
                    if (id.isBlank()) null else Sip(accountId = id)
                }
                else -> null
            }
        }
    }
}

enum class ListTapBehavior {
    SMART_REMEMBER,
    ALWAYS_SELECTED_LINE,
    ALWAYS_ASK
}

/**
 * How the dialpad presents its call action.
 * - [SELECTED_LINE]: one Call button bound to the line chosen in the top pill (or a picker when
 *   [ListTapBehavior.ALWAYS_ASK] is active).
 * - [SIM_AND_SIP]: two explicit buttons, "Call via SIM" and "Call via SIP". Each button only ever
 *   targets lines of its own transport — never a silent cross-transport fallback.
 */
enum class DialpadCallButtonMode {
    SELECTED_LINE,
    SIM_AND_SIP
}

/** Visual skin for the numeric dialpad. */
enum class DialpadSkin {
    MATERIAL_PILLS,
    MINIMAL_FLAT,
    CLASSIC_CIRCLES,
    OUTLINE_OLED
}

/** Transport family of a line; used by the dual SIM/SIP dialpad buttons. */
enum class LineTransportKind {
    SIM,
    SIP
}

enum class ThemeMode {
    SYSTEM,
    LIGHT,
    DARK,
    OLED_BLACK
}

/**
 * Pure JVM-safe descriptor of a cellular SIM line (used by strict CallRouter and UI).
 */
@Immutable
data class SimLineDescriptor(
    val id: CallLineId.Sim,
    val slotIndex: Int,
    val systemLabel: String,
    val customName: String = "",
    val phoneNumber: String = "",
    val highlightColor: Int = 0
) {
    val effectiveLabel: String
        get() = customName.trim().ifBlank {
            systemLabel.trim().ifBlank { if (slotIndex >= 0) "SIM ${slotIndex + 1}" else "SIM" }
        }
}

/**
 * Pure JVM-safe descriptor of a SIP line (used by strict CallRouter and UI).
 */
@Immutable
data class SipLineDescriptor(
    val accountId: String,
    val displayName: String,
    val username: String,
    val domain: String,
    val enabled: Boolean,
    val registrationState: RegistrationState,
    val registrationDetail: String = ""
) {
    val id: CallLineId.Sip get() = CallLineId.Sip(accountId)

    val effectiveLabel: String
        get() = displayName.trim().ifBlank {
            domain.trim().ifBlank { username.trim().ifBlank { "SIP" } }
        }
}

@Immutable
data class AvailableLinesSnapshot(
    val sims: List<SimLineDescriptor>,
    val sips: List<SipLineDescriptor>
) {
    val enabledSips: List<SipLineDescriptor>
        get() = sips.filter { it.enabled }

    fun findSim(id: CallLineId.Sim): SimLineDescriptor? =
        sims.firstOrNull { it.id == id }

    fun findSip(id: CallLineId.Sip): SipLineDescriptor? =
        sips.firstOrNull { it.accountId == id.accountId }

    fun labelFor(id: CallLineId?): String? = when (id) {
        is CallLineId.Sim -> findSim(id)?.effectiveLabel
        is CallLineId.Sip -> findSip(id)?.effectiveLabel
        null -> null
    }
}
