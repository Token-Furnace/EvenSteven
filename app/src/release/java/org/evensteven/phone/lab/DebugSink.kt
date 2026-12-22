package org.evensteven.phone.lab

import androidx.compose.runtime.Composable

/** Release stub: the debug sink exists in `src/debug` only and is never offered here. */
object DebugSink {
    fun offered(callId: String): Boolean = false

    fun leave(callId: String) = Unit

    @Composable
    fun Row(callId: String, active: Boolean, onDone: () -> Unit) = Unit
}
