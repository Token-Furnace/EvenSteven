package org.evensteven.phone.sip

import org.evensteven.phone.model.AudioRoute

/**
 * Pure selection policy that maps a user-facing [AudioRoute] onto a playback device kind
 * AND a matching capture device kind.
 *
 * liblinphone exposes Bluetooth / wired headsets as two separate device entries of the
 * same type (one with CapabilityPlay, one with CapabilityRecord). Selecting only the playback
 * device moves the Android communication output (e.g. bt_sco) but leaves the SIP AudioRecord on
 * the built-in microphone. Both must be selected explicitly, output first.
 *
 * Kept free of Core/Call and SDK types so it can be unit-tested without a running SDK.
 */
object SipAudioDevicePolicy {

    data class Selection<D>(
        /** Playback device for the route, or null when the route has no playback device at all. */
        val output: D?,
        /** Capture device to apply, or null when nothing record-capable exists. */
        val input: D?,
        /** True when [input] is the paired capture device of the requested route (not a fallback). */
        val inputMatchesRoute: Boolean
    )

    fun outputTypes(route: AudioRoute): Set<AudioDeviceKind> = when (route) {
        AudioRoute.EARPIECE -> setOf(AudioDeviceKind.EARPIECE)
        AudioRoute.SPEAKER -> setOf(AudioDeviceKind.SPEAKER)
        AudioRoute.BLUETOOTH -> setOf(AudioDeviceKind.BLUETOOTH)
        AudioRoute.WIRED_HEADSET -> setOf(AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES)
    }

    /** Capture device types that belong to the route (SCO microphone, wired headset microphone). */
    fun inputTypes(route: AudioRoute): Set<AudioDeviceKind> = when (route) {
        AudioRoute.EARPIECE, AudioRoute.SPEAKER -> setOf(AudioDeviceKind.MICROPHONE)
        AudioRoute.BLUETOOTH -> setOf(AudioDeviceKind.BLUETOOTH)
        AudioRoute.WIRED_HEADSET -> setOf(AudioDeviceKind.WIRED_HEADSET)
    }

    /**
     * Picks playback + capture devices for [route] from [devices].
     *
     * Preserve the current output when it is still available on the requested route.
     * Use a full-duplex device directly, or match separate headset endpoints by their
     * SDK driver and product name only when that pairing is unambiguous.
     */
    fun <D> select(
        route: AudioRoute,
        devices: List<D>,
        typeOf: (D) -> AudioDeviceKind,
        canPlay: (D) -> Boolean,
        canRecord: (D) -> Boolean,
        idOf: (D) -> String,
        headsetKey: (D) -> Pair<String, String>,
        currentOutputId: String? = null
    ): Selection<D> {
        val outTypes = outputTypes(route)
        val outputs = devices.filter { typeOf(it) in outTypes && canPlay(it) }
        val output = outputs.firstOrNull { idOf(it) == currentOutputId } ?: outputs.firstOrNull()
            ?: return Selection(null, null, inputMatchesRoute = false)
        val inTypes = inputTypes(route)
        val inputs = devices.filter { typeOf(it) in inTypes && canRecord(it) }
        val pairedInput = when (route) {
            AudioRoute.EARPIECE, AudioRoute.SPEAKER -> inputs.firstOrNull()
            AudioRoute.BLUETOOTH, AudioRoute.WIRED_HEADSET -> when {
                typeOf(output) in inTypes && canRecord(output) -> output
                typeOf(output) !in inTypes -> null
                else -> {
                    val key = headsetKey(output)
                    // Two missing identifiers do not establish that the endpoints belong together.
                    if (key.first.isBlank() || key.second.isBlank() ||
                        outputs.count { headsetKey(it) == key } != 1
                    ) {
                        null
                    } else {
                        inputs.singleOrNull { typeOf(it) == typeOf(output) && headsetKey(it) == key }
                    }
                }
            }
        }
        if (pairedInput != null) {
            return Selection(output, pairedInput, inputMatchesRoute = true)
        }
        val fallbackInput = devices.firstOrNull {
            typeOf(it) == AudioDeviceKind.MICROPHONE && canRecord(it)
        }
        return Selection(output, fallbackInput, inputMatchesRoute = false)
    }

    /**
     * Applies [defaultOutput] as playback when [selection] matched no output for the
     * requested route. Capture is preserved exactly: a null-output selection carries no
     * capture decision, so [Selection.input] and [Selection.inputMatchesRoute] stay as-is
     * for the caller to leave unchanged.
     */
    fun <D> withFallbackOutput(selection: Selection<D>, defaultOutput: D?): Selection<D> =
        if (selection.output != null || defaultOutput == null) {
            selection
        } else {
            selection.copy(output = defaultOutput)
        }

    /** Whether a selected playback/capture pair was actually applied as requested. */
    enum class ReportedState { CONFIRMED, MIXED, UNAVAILABLE }

    /**
     * Reported playback/capture routes for a [Selection]: [playback] is null when no
     * device for the requested route exists, and [capture] is the route of the actual
     * capture device when it does not match the requested route.
     */
    data class Reported(
        val playback: AudioRoute?,
        val capture: AudioRoute?,
        val state: ReportedState
    )

    /**
     * Model-facing route classes published to call state for a route:
     * [playback]/[capture] are null when that side could not be confirmed.
     * Category only - never device names, products or ids.
     */
    data class RouteClasses(
        val requested: AudioRoute,
        val playback: AudioRoute?,
        val capture: AudioRoute?
    )

    /** Maps a [classify] result onto the model-facing [RouteClasses] shape. */
    fun <D> routeClasses(
        route: AudioRoute,
        selection: Selection<D>,
        typeOf: (D) -> AudioDeviceKind
    ): RouteClasses {
        val reported = classify(route, selection, typeOf)
        return RouteClasses(route, reported.playback, reported.capture)
    }

    /** The honest shape when a route is unavailable: requested, nothing confirmed. */
    fun unavailableRouteClasses(route: AudioRoute): RouteClasses =
        RouteClasses(route, playback = null, capture = null)

    /**
     * Bluetooth-SCO silent-call guard (device defect, claude-s20 11:00Z): a
     * paired BT device that refuses SCO leaves Android's communication
     * device on BT while the SDK happily falls back to the earpiece —
     * mic/player then target a dead link (silence both ways) although the
     * selection classifies CONFIRMED. A non-Bluetooth request must release
     * the BT communication device before applying its own devices.
     */
    fun shouldReleaseBluetoothCommDevice(
        requested: AudioRoute,
        commDeviceIsBluetooth: Boolean
    ): Boolean = requested != AudioRoute.BLUETOOTH && commDeviceIsBluetooth

    /**
     * Honest reporting: if the Android communication device is STILL
     * Bluetooth after a non-Bluetooth request (release failed/stuck), no
     * side is confirmed — report unavailable instead of the selection's
     * classes, so call state/UI never claim a live earpiece/speaker route.
     */
    fun effectiveRouteClasses(classes: RouteClasses, commDeviceStillBluetooth: Boolean): RouteClasses =
        if (commDeviceStillBluetooth) unavailableRouteClasses(classes.requested) else classes

    /**
     * Classifies [selection] for [route]. [typeOf] mirrors the extractor used by
     * [select] and is only consulted for a non-matching capture device.
     */
    fun <D> classify(
        route: AudioRoute,
        selection: Selection<D>,
        typeOf: (D) -> AudioDeviceKind
    ): Reported {
        val input = selection.input
        return when (
            reportedState(
                outputPresent = selection.output != null,
                inputPresent = input != null,
                inputMatchesRoute = selection.inputMatchesRoute
            )
        ) {
            ReportedState.UNAVAILABLE -> Reported(null, null, ReportedState.UNAVAILABLE)
            ReportedState.CONFIRMED -> Reported(route, route, ReportedState.CONFIRMED)
            ReportedState.MIXED ->
                Reported(route, input?.let { routeForType(typeOf(it)) }, ReportedState.MIXED)
        }
    }

    /**
     * One privacy-safe log line for a route application: the requested route, the
     * playback/capture device *types* only, and the matched/mixed/unavailable state.
     * Device/product names, ids and addresses are never accepted here.
     */
    fun describe(
        route: AudioRoute,
        outputType: AudioDeviceKind?,
        inputType: AudioDeviceKind?,
        inputMatchesRoute: Boolean,
        outputPresent: Boolean
    ): String {
        val playback = outputType?.let(::kindDisplayName) ?: "null"
        val capture = inputType?.let(::kindDisplayName) ?: "null"
        return when (
            reportedState(
                outputPresent = outputPresent,
                inputPresent = inputType != null,
                inputMatchesRoute = inputMatchesRoute
            )
        ) {
            ReportedState.CONFIRMED ->
                "Audio route ${route.name}: matched; playback=$playback, capture=$capture, " +
                    "state=${ReportedState.CONFIRMED.name}"
            ReportedState.MIXED -> when (inputType) {
                AudioDeviceKind.MICROPHONE ->
                    "Audio route ${route.name}: mixed (no matching microphone, using the built-in microphone); " +
                        "playback=$playback, capture=$capture, state=${ReportedState.MIXED.name}"
                null ->
                    "Audio route ${route.name}: mixed (no matching microphone; " +
                        "no capture device found, input unchanged); playback=$playback, capture=$capture, " +
                        "state=${ReportedState.MIXED.name}"
                else ->
                    "Audio route ${route.name}: mixed (no matching microphone); " +
                        "playback=$playback, capture=$capture, state=${ReportedState.MIXED.name}"
            }
            ReportedState.UNAVAILABLE -> when (outputType) {
                null ->
                    "Audio route ${route.name}: unavailable (is not available); " +
                        "no playback device available, route unchanged; playback=$playback, capture=$capture, " +
                        "state=${ReportedState.UNAVAILABLE.name}"
                else ->
                    "Audio route ${route.name}: unavailable (is not available); " +
                        "no playback device available, playback fell back to the core default output ($playback); " +
                        "playback=$playback, capture=$capture, state=${ReportedState.UNAVAILABLE.name}"
            }
        }
    }

    /**
     * Log rendering for a device kind, preserving the pre-decoupling
     * SDK type names in describe() output (pinned by policy tests).
     */
    private fun kindDisplayName(kind: AudioDeviceKind): String = when (kind) {
        AudioDeviceKind.EARPIECE -> "Earpiece"
        AudioDeviceKind.SPEAKER -> "Speaker"
        AudioDeviceKind.BLUETOOTH -> "Bluetooth"
        AudioDeviceKind.BLUETOOTH_A2DP -> "BluetoothA2dp"
        AudioDeviceKind.BLUETOOTH_SCO -> "BluetoothSco"
        AudioDeviceKind.WIRED_HEADSET -> "Headset"
        AudioDeviceKind.WIRED_HEADPHONES -> "Headphones"
        AudioDeviceKind.MICROPHONE -> "Microphone"
        AudioDeviceKind.USB -> "Usb"
        AudioDeviceKind.UNKNOWN -> "Unknown"
    }

    private fun reportedState(
        outputPresent: Boolean,
        inputPresent: Boolean,
        inputMatchesRoute: Boolean
    ): ReportedState = when {
        !outputPresent -> ReportedState.UNAVAILABLE
        inputPresent && inputMatchesRoute -> ReportedState.CONFIRMED
        else -> ReportedState.MIXED
    }

    /** The request stays Bluetooth. Only confirm the devices actually read back after release. */
    fun afterBluetoothRefusal(
        output: AudioDeviceKind?, input: AudioDeviceKind?, commDeviceStillBluetooth: Boolean
    ): RouteClasses {
        fun recovered(kind: AudioDeviceKind?) = kind?.let(::routeForType)?.takeUnless { it == AudioRoute.BLUETOOTH }
        return effectiveRouteClasses(
            RouteClasses(AudioRoute.BLUETOOTH, recovered(output), recovered(input)), commDeviceStillBluetooth
        )
    }

    /**
     * Route of a capture device type. There is no microphone [AudioRoute]: the built-in
     * [AudioDeviceKind.MICROPHONE] is the capture device paired with [AudioRoute.EARPIECE]
     * in [inputTypes], so it classifies as EARPIECE. Unknown types classify as null.
     */
    private fun routeForType(type: AudioDeviceKind): AudioRoute? = when (type) {
        AudioDeviceKind.EARPIECE, AudioDeviceKind.MICROPHONE -> AudioRoute.EARPIECE
        AudioDeviceKind.SPEAKER -> AudioRoute.SPEAKER
        AudioDeviceKind.BLUETOOTH, AudioDeviceKind.BLUETOOTH_A2DP, AudioDeviceKind.BLUETOOTH_SCO -> AudioRoute.BLUETOOTH
        AudioDeviceKind.WIRED_HEADSET, AudioDeviceKind.WIRED_HEADPHONES -> AudioRoute.WIRED_HEADSET
        AudioDeviceKind.USB, AudioDeviceKind.UNKNOWN -> null
    }
}
