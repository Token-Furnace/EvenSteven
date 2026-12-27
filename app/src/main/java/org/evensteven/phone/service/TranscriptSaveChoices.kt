package org.evensteven.phone.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Calls whose transcript is kept only on request (#834, CPU route). A call
 * started with [begin] gets its transcript only after [ask]; a call that was
 * never started here keeps it, as on NPU phones. Any thread.
 */
class TranscriptSaveChoices {
    private val _choices = MutableStateFlow<Map<String, Boolean>>(emptyMap())

    /** Call key to whether the user asked; calls that need no asking are absent. */
    val choices: StateFlow<Map<String, Boolean>> = _choices.asStateFlow()

    fun begin(callKey: String) = _choices.update { it + (callKey to false) }

    fun ask(callKey: String) = _choices.update { if (callKey in it) it + (callKey to true) else it }

    /** The call's captions ended: [transcript] if it may be kept, else null. */
    fun <T> end(callKey: String, transcript: T?): T? {
        val asked = _choices.value[callKey]
        _choices.update { it - callKey }
        return transcript.takeIf { asked != false }
    }
}
