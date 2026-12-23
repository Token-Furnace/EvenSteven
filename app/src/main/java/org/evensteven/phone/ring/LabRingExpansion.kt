package org.evensteven.phone.ring

import org.evensteven.phone.ui.ring.RingAccountKeys

/**
 * #844 lab broadcast expansion (`LabRingModeReceiver`): maps an `account_key`
 * selector to the concrete ring account keys it addresses.
 *
 * Safety rule: [ALL_LAB] is a lab convenience and may only ever address SIP
 * accounts, never a SIM line - a wrong expansion would silence the owner's
 * personal phone line. There is no explicit "this account is lab" flag in the
 * account data (provider presets are UI conveniences, and the lab fixture
 * accounts are imported without one), so all-lab means every SIP account and
 * the receiver logs the loud warning `lab_ring_all_lab_sip_only`. Scope a
 * device with explicit `sip:<uuid>` / `sim:<subId>` keys when that matters.
 *
 * [ALL] stays "everything" as an explicit operator choice (and is logged
 * distinctly by the receiver).
 */
object LabRingExpansion {
    const val ALL = "all"
    const val ALL_LAB = "all-lab"

    /** What a selector addressed, for the receiver's one greppable log line. */
    enum class Scope(val token: String) {
        EVERYTHING("everything"),
        SIP_ONLY("sip-only"),
        EXPLICIT("explicit"),
    }

    data class Result(
        val requested: String,
        val scope: Scope,
        val sipKeys: List<String>,
        val simKeys: List<String>,
        /**
         * Explicit selector that is neither a SIP nor a SIM key, passed through
         * unchanged (operator choice). Always empty for [ALL] / [ALL_LAB].
         */
        val otherKeys: List<String> = emptyList(),
        /** True when [ALL_LAB] had to fall back to plain SIP-only semantics. */
        val sipOnlyWarning: Boolean = false,
    ) {
        val keys: List<String> get() = sipKeys + simKeys + otherKeys
    }

    /**
     * Expands [requested]. [sipKeys] / [simKeys] are the currently known
     * account keys; [storedKeys] are keys that already have stored settings
     * (kept addressable so a removed line can still be reset). Stored keys are
     * classified by prefix: a stored key can never smuggle a SIM into
     * [ALL_LAB].
     */
    fun expand(
        requested: String,
        sipKeys: Collection<String>,
        simKeys: Collection<String>,
        storedKeys: Collection<String> = emptyList(),
    ): Result {
        val storedSip = storedKeys.filter { RingAccountKeys.isSip(it) }
        val storedSim = storedKeys.filter { RingAccountKeys.isSim(it) }
        return when (requested) {
            ALL -> Result(
                requested = requested,
                scope = Scope.EVERYTHING,
                sipKeys = (sipKeys + storedSip).distinct().sorted(),
                simKeys = (simKeys + storedSim).distinct().sorted(),
            )
            ALL_LAB -> Result(
                requested = requested,
                scope = Scope.SIP_ONLY,
                sipKeys = (sipKeys + storedSip).distinct().sorted(),
                simKeys = emptyList(),
                sipOnlyWarning = true,
            )
            else -> when {
                RingAccountKeys.isSip(requested) ->
                    Result(requested, Scope.EXPLICIT, listOf(requested), emptyList())
                RingAccountKeys.isSim(requested) ->
                    Result(requested, Scope.EXPLICIT, emptyList(), listOf(requested))
                else ->
                    Result(requested, Scope.EXPLICIT, emptyList(), emptyList(), otherKeys = listOf(requested))
            }
        }
    }
}
