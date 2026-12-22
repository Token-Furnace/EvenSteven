package org.evensteven.phone.service

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #56 slice 7 Bluetooth-denial guard wiring pins (source order, per the
 * AudioRouteResampleWiringTest style used by slice 5; that class does not
 * exist on this base, so this is the smallest same-style pin set):
 *  - the permission guard precedes the request-state transition
 *    (audioRouteRequested) and both engine-dispatch forms in
 *    selectSipAudioRoute, and refuses before them;
 *  - the Telecom connection site wraps only the Bluetooth apply in runCatching
 *    mirroring CellularCallManager, category-only log, plain apply kept for
 *    non-BT routes;
 *  - the refusal surfaces through the existing strict-error channel plus the
 *    SIP log, with no exception text.
 *
 * The wiring is the risk here, not the predicate (decision table covered by
 * BluetoothRoutePermissionTest); these pins fail loudly if the guard moves
 * after a dispatch or the wraps disappear.
 */
class BluetoothRouteDenialWiringTest {

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private val voipConnection: String = listOf(
        File("src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt"),
        File("app/src/main/java/org/evensteven/phone/telecom/VoipConnectionService.kt")
    ).first { it.exists() }.readText()

    private fun body(source: String, start: String, end: String): String {
        val from = source.indexOf(start)
        assertTrue("missing declaration: $start", from >= 0)
        val to = source.indexOf(end, from + start.length)
        assertTrue("missing end marker: $end", to > from)
        return source.substring(from, to)
    }

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    @Test
    fun guard_precedesRequestTransitionAndEngineDispatchInSelectSipAudioRoute() {
        val fn = body(
            coordinator,
            "private fun selectSipAudioRoute(route: AudioRoute) {",
            "\n    /** #56 slice 7: BLUETOOTH_CONNECT re-checked at tap time"
        )
        assertTrue(
            "guard must consult the policy before anything dispatches",
            fn.contains("bluetoothRoutePermitted(route, sdkAtLeast31, granted)")
        )
        assertTrue(
            "non-BT routes must short-circuit before any permission read",
            fn.contains("route != AudioRoute.BLUETOOTH || bluetoothConnectGranted()")
        )
        assertBefore(
            fn,
            "bluetoothRoutePermitted(route,",
            "SipCallTransitions.audioRouteRequested(fresh, route)",
            "permission guard must precede the request-state transition"
        )
        assertBefore(
            fn,
            "bluetoothRoutePermitted(route,",
            "eng?.setAudioRoute(info.callId, route)",
            "permission guard must precede the engine dispatch"
        )
        assertBefore(
            fn,
            "refuseBluetoothRoute(BluetoothRouteRefusal.PERMISSION_DENIED)",
            "SipCallTransitions.audioRouteRequested(fresh, route)",
            "refusal must return before the request-state transition is recorded"
        )
        assertBefore(
            fn,
            "refuseBluetoothRoute(BluetoothRouteRefusal.PERMISSION_DENIED)",
            "eng?.setAudioRoute(info.callId, route)",
            "refusal must return before any engine dispatch"
        )
    }

    @Test
    fun telecomApplyFailure_refusesBeforeRequestTransition() {
        val fn = body(
            coordinator,
            "private fun selectSipAudioRoute(route: AudioRoute) {",
            "\n    /** #56 slice 7: BLUETOOTH_CONNECT re-checked at tap time"
        )
        assertTrue(
            "Telecom apply result must be captured",
            fn.contains("sipConnections[info.callId]?.switchAudioRoute(route) ?: true")
        )
        assertBefore(
            fn,
            "switchAudioRoute(route) ?: true",
            "SipCallTransitions.audioRouteRequested(fresh, route)",
            "a failed Telecom apply must refuse before the request transition"
        )
        assertTrue(
            "Telecom failure must take the refusal path",
            fn.contains("if (route == AudioRoute.BLUETOOTH && !telecomApplied)")
        )
        assertTrue(
            "Telecom failure must pass its own cause, not the permission claim",
            fn.contains("refuseBluetoothRoute(BluetoothRouteRefusal.TELECOM_NOT_APPLIED)")
        )
    }

    @Test
    fun engineApply_wrappedOnlyForBluetooth_categoryOnlyLog() {
        val fn = body(
            coordinator,
            "private fun selectSipAudioRoute(route: AudioRoute) {",
            "\n    /** #56 slice 7: BLUETOOTH_CONNECT re-checked at tap time"
        )
        assertTrue(
            "Bluetooth engine apply must be wrapped in runCatching",
            fn.contains("runCatching { eng?.setAudioRoute(info.callId, route) }")
        )
        assertTrue(
            "wrap failure must log category only",
            fn.contains("bluetooth engine route refused category=")
        )
        assertTrue(
            "non-BT engine apply must stay unwrapped",
            fn.contains("\n            eng?.setAudioRoute(info.callId, route)\n        }")
        )
        assertTrue(
            "wrap failure must take the refusal path with the exception category",
            fn.substringAfter("runCatching { eng?.setAudioRoute")
                .contains("refuseBluetoothRoute(BluetoothRouteRefusal.ENGINE_FAILED, e.javaClass.simpleName)")
        )
    }

    @Test
    fun telecomConnectionSite_bluetoothApplyWrappedPlainApplyKept() {
        val fn = body(
            voipConnection,
            "fun switchAudioRoute(route: AudioRoute): Boolean {",
            "\n    /**"
        )
        assertTrue(
            "Bluetooth Telecom apply must be wrapped mirroring CellularCallManager",
            fn.contains("runCatching { setAudioRoute(telecomRoute) }")
        )
        assertBefore(
            fn,
            "if (route == AudioRoute.BLUETOOTH) {",
            "runCatching { setAudioRoute(telecomRoute) }",
            "the wrap must sit inside the Bluetooth branch"
        )
        assertTrue(
            "wrap failure must log category only",
            fn.contains("switchAudioRoute refused category=")
        )
        assertTrue(
            "plain apply must remain for non-BT routes",
            fn.contains("\n        setAudioRoute(telecomRoute)\n        return true")
        )
        assertTrue(
            "failure must be reported to the coordinator as not applied",
            fn.contains("return false")
        )
    }

    @Test
    fun refusal_perCauseReasonsNeutralTitleCategoryOnlyLog() {
        val fn = body(
            coordinator,
            "private fun refuseBluetoothRoute(refusal: BluetoothRouteRefusal,",
            "\n    /**"
        )
        assertTrue(
            "refusal must surface through the strict-error channel under the neutral Bluetooth title",
            fn.contains("_lastStrictError.value = StrictErrorState(") &&
                fn.contains("titleRes = R.string.route_error_title_bluetooth")
        )
        assertTrue(
            "only the permission path may claim permission denied",
            fn.contains("R.string.route_err_bluetooth_permission") &&
                fn.contains("BluetoothRouteRefusal.PERMISSION_DENIED")
        )
        assertTrue(
            "other failures must use the not-connected message with the raw value",
            fn.contains("R.string.route_err_bluetooth_not_connected") &&
                fn.contains("BluetoothRouteRefusal.TELECOM_NOT_APPLIED") &&
                fn.contains("BluetoothRouteRefusal.ENGINE_FAILED")
        )
        assertTrue(
            "refusal must log its per-cause reason through the SIP log UI",
            fn.contains("onSipLog(") && fn.contains("audio_route_bluetooth_refused reason=")
        )
        assertTrue(
            "refusal log must stay category only (no exception text)",
            !fn.contains("exceptionOrNull")
        )
    }
}
