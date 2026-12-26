package org.evensteven.phone.ui.seam

/** Pure mirror of the push runtime state (active/connected/endpoint/status/wake fields). */
data class SeamPushRuntimeState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val endpointUrl: String = "",
    val statusDetail: String = "",
    val lastWakeAtMs: Long = 0L,
    val lastWakeOk: Boolean = true,
    val lastWakeError: String = "",
)
