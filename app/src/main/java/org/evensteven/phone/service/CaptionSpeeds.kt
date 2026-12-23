package org.evensteven.phone.service

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import org.evensteven.phone.model.CaptionSpeed
import org.evensteven.phone.model.CaptionSpeedRecord
import org.evensteven.phone.model.CaptionsEngine

/**
 * Whether this phone captions both sides live (#834): the stored result of the
 * speed check, corrected when captions fall behind in a real call.
 */
class CaptionSpeeds(
    /** Null in a build without a caption engine that can be checked. */
    private val check: CaptionSpeedCheck?,
    private val stored: (engineKey: String) -> CaptionSpeedRecord,
    private val store: (CaptionSpeedRecord, engineKey: String) -> Unit,
    /** In a call, also while it only rings, or other work that would make the phone look slow. */
    private val busy: () -> Boolean,
    private val background: (() -> Unit) -> Unit,
    private val pause: suspend (ms: Long) -> Unit = ::delay,
) {
    /** Null until [loadKey] ran in the background; the speed is unknown until then. */
    @Volatile
    private var engineKey: String? = null

    /** Loads the native library: only for users of captions, never on the main thread. */
    private fun loadKey(): String? = engineKey ?: check?.cacheKey?.also { engineKey = it }

    private val _checking = MutableStateFlow(false)
    val checking: StateFlow<Boolean> = _checking.asStateFlow()

    val canCheck: Boolean get() = check != null

    /** Any thread; loads nothing. */
    fun speed(): CaptionSpeed = engineKey?.let(stored)?.speed ?: CaptionSpeed.UNKNOWN

    /**
     * Both sides at once were too slow in a real call; once per call. One slow
     * moment (heat, another app) says little about the phone, so it is only
     * checked again. [CALLS_BEHIND_FOR_SLOW] such calls outweigh the check.
     */
    fun fellBehind() = record {
        val calls = it.callsBehind + 1
        when {
            it.speed == CaptionSpeed.SLOW -> it
            calls >= CALLS_BEHIND_FOR_SLOW ->
                CaptionSpeedRecord(CaptionSpeed.SLOW, calls, it.oneSideTooSlow)
            else -> CaptionSpeedRecord(CaptionSpeed.UNKNOWN, calls, it.oneSideTooSlow)
        }
    }

    /** A real call had both sides live to its end: earlier slow calls no longer count. */
    fun keptUp() = record { it.copy(callsBehind = 0) }

    private fun record(new: (CaptionSpeedRecord) -> CaptionSpeedRecord) {
        if (engineKey != null) {
            change(new)
        } else if (check != null) {
            background {
                loadKey()
                change(new)
            }
        }
    }

    @Synchronized
    private fun change(new: (CaptionSpeedRecord) -> CaptionSpeedRecord) {
        val key = engineKey ?: return
        val old = stored(key)
        new(old).let { if (it != old) store(it, key) }
    }

    /**
     * Finds out by itself while [wanted] (captions are on, with the engine this
     * check is about): at app start, when captions are switched on, when the
     * model becomes ready and after each call. Collect it in the background.
     */
    suspend fun checkByItself(wanted: Flow<Boolean>, modelReady: Flow<Boolean>, inCall: Flow<Boolean>) {
        if (check == null) return
        var appStart = true
        combine(wanted, modelReady, inCall, ::Triple).distinctUntilChanged().collectLatest { (on, _, calling) ->
            val firstWaitMs = if (appStart) APP_START_WAIT_MS else FIRST_WAIT_MS
            appStart = false
            // Also in a call: it asks for the stored speed again when it connects.
            if (on) loadKey()
            // The end of the call starts this again.
            if (on && !calling) checkUntilKnown(firstWaitMs)
        }
    }

    /** A hot phone or one without the model gives no result, so a few tries, each later than the one before. */
    private suspend fun checkUntilKnown(firstWaitMs: Long) {
        for (waitMs in listOf(firstWaitMs) + RETRY_WAITS_MS) {
            if (speed() != CaptionSpeed.UNKNOWN) return
            pause(waitMs)
            if (_checking.compareAndSet(expect = false, update = true)) {
                // An engine that fails is one try less, not the end of the app.
                runCatching { check(onlyIfUnknown = true) }
            }
        }
    }

    fun checkAgain() {
        if (check == null || !_checking.compareAndSet(expect = false, update = true)) return
        background { check(onlyIfUnknown = false) }
    }

    /** The caller has set [checking]. */
    private fun check(onlyIfUnknown: Boolean) {
        try {
            if (loadKey() == null || busy() || (onlyIfUnknown && speed() != CaptionSpeed.UNKNOWN)) return
            val result = check?.run(busy) ?: return
            // UNKNOWN is no result: a call, heat or an error ended the check.
            if (result == CaptionSpeed.UNKNOWN) return
            val oneSideTooSlow = check?.oneSideTooSlow == true
            // Only a user's own check forgets the slow calls: a phone that passes
            // every check but not its calls must end as SLOW.
            change {
                val forget = !onlyIfUnknown && result == CaptionSpeed.FAST
                CaptionSpeedRecord(result, if (forget) 0 else it.callsBehind, oneSideTooSlow)
            }
        } finally {
            _checking.value = false
        }
    }

    companion object {
        /** The settings this check is about; ML Kit is never judged by it. */
        val ENGINES = setOf(CaptionsEngine.AUTO, CaptionsEngine.MOONSHINE, CaptionsEngine.NEMOTRON)

        /**
         * Calls that fell behind, with no good one between them, until the phone
         * itself is taken as slow. Two can be one bad day; more would ask too often.
         */
        const val CALLS_BEHIND_FOR_SLOW = 3

        /** The app often starts because a call comes in. */
        const val APP_START_WAIT_MS = 30_000L
        const val FIRST_WAIT_MS = 2_000L
        val RETRY_WAITS_MS = listOf(1L, 5L, 15L, 60L).map { it * 60_000L }
    }
}
