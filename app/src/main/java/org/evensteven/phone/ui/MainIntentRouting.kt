package org.evensteven.phone.ui

internal data class IncomingIntentEvent(
    val id: Long = System.nanoTime(),
    val dialNumber: String = "",
    val openLinePicker: Boolean = false,
    val openMessageThreadKey: String = ""
)

internal data class MainIntentSnapshot(
    val openMessageThreadKey: String? = null,
    val initialNumber: String? = null,
    val openLinePicker: Boolean = false,
    val dataScheme: String? = null,
    val dataSchemeSpecificPart: String? = null
)

internal sealed interface MainIntentRoute {
    data object None : MainIntentRoute

    data class OpenMessageThread(val key: String) : MainIntentRoute

    data class Dial(val number: String, val openLinePicker: Boolean) : MainIntentRoute
}

internal object MainIntentRouter {
    fun route(
        snapshot: MainIntentSnapshot,
        decodeTel: (String) -> String
    ): MainIntentRoute {
        val threadKey = snapshot.openMessageThreadKey.orEmpty()
        if (threadKey.isNotBlank()) {
            return MainIntentRoute.OpenMessageThread(threadKey)
        }

        val extraNumber = snapshot.initialNumber.orEmpty()
        if (extraNumber.isNotBlank()) {
            return MainIntentRoute.Dial(extraNumber, snapshot.openLinePicker)
        }

        val scheme = snapshot.dataScheme?.lowercase().orEmpty()
        if (scheme != "tel" && scheme != "sip" && scheme != "sips") {
            return MainIntentRoute.None
        }

        val ssp = snapshot.dataSchemeSpecificPart.orEmpty().trim()
        // Never decode a SIP scheme-specific part: decoding can change user/host parsing.
        val raw = when (scheme) {
            "sip", "sips" ->
                if (ssp.startsWith("sip:", ignoreCase = true) ||
                    ssp.startsWith("sips:", ignoreCase = true)
                ) {
                    ssp
                } else {
                    "$scheme:$ssp"
                }
            else -> decodeTel(ssp)
        }
        return if (raw.isNotBlank()) {
            MainIntentRoute.Dial(raw, openLinePicker = false)
        } else {
            MainIntentRoute.None
        }
    }

    fun routeNullable(
        snapshot: MainIntentSnapshot?,
        decodeTel: (String) -> String
    ): MainIntentRoute {
        if (snapshot == null) return MainIntentRoute.None
        return route(snapshot, decodeTel)
    }

    fun toEvent(route: MainIntentRoute): IncomingIntentEvent? = when (route) {
        MainIntentRoute.None -> null
        is MainIntentRoute.OpenMessageThread ->
            IncomingIntentEvent(openMessageThreadKey = route.key)
        is MainIntentRoute.Dial ->
            IncomingIntentEvent(dialNumber = route.number, openLinePicker = route.openLinePicker)
    }
}
