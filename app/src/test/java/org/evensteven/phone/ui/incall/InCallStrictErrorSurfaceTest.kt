package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #532 follow-up: the strict-route/rejection error must surface while the
 * user is in-call, not only back in MainActivity.
 *
 * A JVM source pin is used because `InCallActivity` needs an Android runtime
 * and this module only ships JUnit for host tests (precedent:
 * CrossTransportCoordinatorOrderingTest). The wiring itself mirrors
 * MainActivity's StrictRouteErrorDialog plumbing exactly (same flow, same
 * consume/dismiss), so these pins prove InCallActivity actually collects
 * `lastStrictError` through the existing dialog instead of a second surface:
 *  - InCallActivity collects `app.callCoordinator.lastStrictError` with
 *    collectAsState inside setContent, before it renders the dialog;
 *  - the dialog is the existing components.StrictRouteErrorDialog wired with
 *    message/onDismiss exactly like MainActivity, and dismiss goes through
 *    the same `consumeStrictError()` that nulls the shared StateFlow - one
 *    dismiss closes the surface everywhere and a consumed error cannot
 *    re-show after rotation (the flow reads null);
 *  - the dialog block sits outside the `primary == null` render guard, so a
 *    call ending while the dialog is up tears the dialog down with the
 *    activity's existing finish() path instead of leaking it;
 *  - the dialog visibility derives from the collected flow only (no saved
 *    local dialog state), so one error instance shows one dialog.
 */
class InCallStrictErrorSurfaceTest {

    private val incall: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val main: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
    ).first { it.exists() }.readText()

    private val coordinator: String = listOf(
        File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        File("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
    ).first { it.exists() }.readText()

    private fun assertBefore(container: String, first: String, second: String, label: String) {
        val firstAt = container.indexOf(first)
        val secondAt = container.indexOf(second)
        assertTrue("$label: missing '$first'", firstAt >= 0)
        assertTrue("$label: missing '$second'", secondAt >= 0)
        assertTrue("$label: '$first' must precede '$second'", firstAt < secondAt)
    }

    @Test
    fun incallActivity_collectsLastStrictErrorFlowInsideSetContent() {
        val setContent = incall.substringAfter("setContent {").substringBefore("override fun onNewIntent")
        assertTrue(
            "InCallActivity must collect lastStrictError inside setContent",
            setContent.contains("app.callCoordinator.lastStrictError.collectAsState()")
        )
        assertBefore(
            setContent,
            "app.callCoordinator.lastStrictError.collectAsState()",
            "strictError?.let",
            "in-call strict error dialog must read the collected flow"
        )
    }

    @Test
    fun incallDialog_isExistingStrictRouteErrorDialogWithConsumeDismiss() {
        assertTrue(
            "InCallActivity must reuse components.StrictRouteErrorDialog",
            incall.contains("import org.evensteven.phone.ui.components.StrictRouteErrorDialog")
        )
        assertTrue(
            "dialog must render StrictRouteErrorDialog(message, onDismiss)",
            incall.contains("StrictRouteErrorDialog(")
        )
        assertTrue(
            "dialog message must be the collected error state",
            incall.contains("message = err.message")
        )
        assertTrue(
            "dialog title must come from the collected error state (#856)",
            incall.contains("titleRes = err.titleRes")
        )
        assertTrue(
            "dialog dismiss must consume exactly like MainActivity",
            incall.contains("onDismiss = { app.callCoordinator.consumeStrictError() }")
        )
    }

    @Test
    fun dismissSemantics_matchMainActivitySingleSurface() {
        // Both surfaces dismiss through the same shared consume...
        assertTrue(
            "MainActivity dismiss must keep consuming the shared error",
            main.contains("onDismiss = { app.callCoordinator.consumeStrictError() }")
        )
        assertTrue(
            "InCallActivity dismiss must consume the same shared error",
            incall.contains("onDismiss = { app.callCoordinator.consumeStrictError() }")
        )
        // ...and that consume nulls the shared StateFlow: one dismiss closes
        // the dialog everywhere and a consumed error reads null after a
        // rotation/config change, so no surface re-shows it.
        val consume = coordinator.substringAfter("fun consumeStrictError()")
            .substringBefore("\n    fun ")
        assertTrue(
            "consumeStrictError must clear the shared error state",
            consume.contains("_lastStrictError.value = null")
        )
    }

    @Test
    fun dialogBlock_sitsOutsidePrimaryRenderGuard_andDerivesFromFlowOnly() {
        val guardClose = "presentationAllowsName = primary.callerNameAllowsName,\n" +
            "                        captions = liveCaptions?.takeIf { it.callKey == primary.callId }\n" +
            "                    )\n                }"
        assertTrue(
            "InCallActivity must still render the in-call screen",
            incall.contains(guardClose)
        )
        val afterScreen = incall.substringAfter(guardClose).substringBefore("if (showRecordingConsent) {")
        assertTrue(
            "strict error dialog must render after the primary==null render guard",
            afterScreen.contains("strictError?.let { err ->")
        )
        assertTrue(
            "dialog wiring must sit between screen render and consent flow",
            afterScreen.contains("StrictRouteErrorDialog(")
        )
        assertTrue(
            "dialog visibility must not come from saved local state",
            !afterScreen.contains("rememberSaveable")
        )
        assertTrue(
            "dialog must not introduce a second dialog system",
            !afterScreen.contains("AlertDialog(")
        )
    }

    @Test
    fun callEndWhileDialogUp_tearsDownWithExistingFinishPath() {
        val finishPath = incall.substringAfter("LaunchedEffect(primary) {").substringBefore("\n            LaunchedEffect(")
        assertTrue(
            "primary==null must keep finishing InCallActivity (dialog rides teardown)",
            finishPath.contains("finish()")
        )
    }
}
