package org.evensteven.phone.model

import androidx.compose.runtime.Immutable

/**
 * Strongly-typed identifier for an outgoing/incoming calling line.
 * Never conflates a cellular SIM with a SIP account.
 */
@Immutable
sealed class CallLineId {
    abstract val storageKey: String

    /**
     * Full Telecom account identity for a cellular SIM: package + class (the
     * [android.telecom.PhoneAccountHandle] component), handle id, and user id.
     * Canonical identity is this full quadruple; subscriptionId, slot, and all
     * labels are secondary/display-only and are never part of [Sim].
     * [storageKey] is the versioned `sim2:` length-prefixed encoding, so
     * adversarial field values (`|`, `:`, `/`, newlines, a leading `sim2:`,
     * unicode) round-trip exactly.
     */
    data class Sim(
        val packageName: String,
        val componentClassName: String,
        val handleId: String,
        val userId: Int
    ) : CallLineId() {
        override val storageKey: String
            get() = buildString {
                append(SIM2_PREFIX)
                for (field in listOf(packageName, componentClassName, handleId, userId.toString())) {
                    append(field.length)
                    append(':')
                    append(field)
                }
            }
    }

    /**
     * Pre-v2 persisted SIM identity (`sim:<class>|<id>`), kept distinct from
     * [Sim]: it has no package or user and must never be silently upgraded or
     * matched against inventory by equality. Resolve it only via the
     * unique-only [resolveLegacy] rule; its [storageKey] re-emits the legacy
     * form unchanged.
     */
    data class LegacySim(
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
        private const val SIM2_PREFIX = "sim2:"
        private const val SIP_PREFIX = "sip:"
        private const val SEP = "|"

        fun fromStorageKey(raw: String?): CallLineId? {
            if (raw.isNullOrBlank()) return null
            return when {
                raw.startsWith(SIM2_PREFIX) -> parseSim2(raw)
                raw.startsWith(SIM_PREFIX) -> {
                    val body = raw.removePrefix(SIM_PREFIX)
                    val idx = body.indexOf(SEP)
                    if (idx <= 0 || idx >= body.length - 1) return null
                    val comp = body.substring(0, idx)
                    val id = body.substring(idx + 1)
                    LegacySim(componentClassName = comp, handleId = id)
                }
                raw.startsWith(SIP_PREFIX) -> {
                    val id = raw.removePrefix(SIP_PREFIX)
                    if (id.isBlank()) null else Sip(accountId = id)
                }
                else -> null
            }
        }

        /** Strict v2 parse: exactly four `<len>:<field>` components, canonical
         *  lengths (digit-only, no leading zeros, no overflow/truncation/
         *  trailing data) and a canonical non-negative decimal userId. */
        private fun parseSim2(raw: String): Sim? {
            var pos = SIM2_PREFIX.length
            val fields = ArrayList<String>(4)
            repeat(4) {
                val colon = raw.indexOf(':', pos)
                if (colon < 0) return null
                val lenToken = raw.substring(pos, colon)
                if (lenToken.isEmpty() || !lenToken.all { it in '0'..'9' }) return null
                if (lenToken.length > 1 && lenToken[0] == '0') return null
                val len = lenToken.toIntOrNull() ?: return null
                val start = colon + 1
                if (start + len > raw.length) return null
                fields += raw.substring(start, start + len)
                pos = start + len
            }
            if (pos != raw.length) return null
            val userToken = fields[3]
            if (userToken.isEmpty() || !userToken.all { it in '0'..'9' }) return null
            if (userToken.length > 1 && userToken[0] == '0') return null
            val userId = userToken.toIntOrNull() ?: return null
            return Sim(
                packageName = fields[0],
                componentClassName = fields[1],
                handleId = fields[2],
                userId = userId
            )
        }
    }
}

/**
 * Unique-only resolution of a pre-v2 (`sim:<class>|<id>`) identity against the
 * current full-identity candidates: returns the sole candidate sharing
 * class+id, or null when there are zero or at least two such candidates.
 * Never takes a first match, so [CallLineId.LegacySim] values are migrated
 * only when unambiguous and are otherwise left unavailable (their stored
 * form is untouched by this pure resolver).
 */
fun resolveLegacy(
    className: String,
    handleId: String,
    candidates: List<CallLineId.Sim>
): CallLineId.Sim? =
    candidates.singleOrNull { it.componentClassName == className && it.handleId == handleId }

fun resolveLegacy(
    legacy: CallLineId.LegacySim,
    candidates: List<CallLineId.Sim>
): CallLineId.Sim? = resolveLegacy(legacy.componentClassName, legacy.handleId, candidates)

/**
 * Extracts the numeric user id from the [android.os.UserHandle.toString]
 * form ("UserHandle{0}"). UserHandle exposes no public identifier getter
 * in the SDK (the field is hidden), so Android adapters pass
 * `userHandle.toString()` here. Unparseable input yields -1, distinct
 * from the primary user (0), so mismatches fail closed.
 */
fun userIdFromHandleString(handle: String): Int =
    handle.trim().removePrefix("UserHandle{").removeSuffix("}").toIntOrNull() ?: -1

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
        // Display-only: a legacy pin labels via the same unique-only rule;
        // the stored legacy key itself is not rewritten here.
        is CallLineId.LegacySim -> resolveLegacy(id, sims.map { it.id })?.let { findSim(it)?.effectiveLabel }
        is CallLineId.Sip -> findSip(id)?.effectiveLabel
        null -> null
    }
}
