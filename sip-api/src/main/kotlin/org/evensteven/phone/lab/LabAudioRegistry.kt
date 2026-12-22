package org.evensteven.phone.lab

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * #845: process-wide lab audio settings, written only by the debug
 * [LabAudioReceiver] and read by the Linphone engine at call start/end.
 *
 * Deliberately a plain singleton instead of coordinator state: the setting
 * is a per-account engine concern, so the SIP engine consults it directly
 * and the unified call coordinator stays untouched. Everything is
 * debug-gated at the edges ([LabAudioGate] refuses non-DEBUG) and the
 * registry is only registered in the debug manifest; user builds can never
 * populate it.
 */
object LabAudioRegistry {

    /**
     * What the in-call UI should show while the engine is actually feeding a
     * call from a file: the account, the source file's display name and
     * whether the downlink is being recorded. Only engine-confirmed state is
     * published (never the mere adb configuration).
     */
    data class Active(
        val accountId: String,
        val sourceName: String,
        val recording: Boolean,
    )

    private val lock = Any()
    private val configs = LinkedHashMap<String, LabAudioConfig>()
    private val _active = MutableStateFlow<Active?>(null)
    val active: StateFlow<Active?> = _active.asStateFlow()

    /**
     * Validates and stores one session for [accountSelector]. Returns the
     * gate's verdict; nothing is stored on refusal. A stored session applies
     * to that account's NEXT call (an already-applied call keeps its file).
     */
    fun configure(
        debugBuild: Boolean,
        filesDir: File,
        accounts: List<LabAccountRef>,
        accountSelector: String,
        sourcePath: String,
        loop: Boolean,
        recordPath: String?,
    ): LabAudioCommandResult {
        val result = LabAudioGate.validate(
            debugBuild = debugBuild,
            filesDir = filesDir,
            accounts = accounts,
            accountSelector = accountSelector,
            sourcePath = sourcePath,
            loop = loop,
            recordPath = recordPath,
        )
        if (result is LabAudioCommandResult.Accepted) {
            synchronized(lock) { configs[result.config.accountId] = result.config }
        }
        return result
    }

    /**
     * Removes one account's session (resolved like configure), or every
     * session when [accountSelector] is null/blank. Does not disturb a call
     * already running with lab audio; that ends with its call.
     */
    fun clear(accountSelector: String?, accounts: List<LabAccountRef>) {
        synchronized(lock) {
            if (accountSelector.isNullOrBlank()) {
                configs.clear()
            } else {
                LabAudioGate.resolveAccountId(accountSelector, accounts)?.let { configs.remove(it) }
            }
        }
    }

    /** The session configured for exactly [accountId], if any. */
    fun configFor(accountId: String): LabAudioConfig? = synchronized(lock) { configs[accountId] }

    /**
     * True while [accountId] has a lab session configured or a lab-fed call
     * active. This is the "lab mode armed for this account" state that must
     * silence its ringing; the badge state [active] is engine-confirmed only.
     */
    fun isArmedFor(accountId: String): Boolean =
        configFor(accountId) != null || _active.value?.accountId == accountId

    /** Engine hook: a call is now fed from [config]'s files. */
    fun markActive(config: LabAudioConfig) {
        _active.value = Active(
            accountId = config.accountId,
            sourceName = File(config.sourcePath).name,
            recording = config.recordPath != null,
        )
    }

    /** Engine hook: the lab-fed call is over. */
    fun markInactive() {
        _active.value = null
    }
}
