package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #750 Part A: in-call coordinator errors must surface WITHOUT any modal
 * dialog. The old StrictRouteErrorDialog reuse was removed; InCallActivity
 * collects the shared lastCallError flow and renders the non-modal
 * InCallNoticeBanner outside the primary == null guard, dismiss goes through
 * the same consumeCallError() that nulls the shared StateFlow.
 */
class InCallStrictErrorSurfaceTest {

    private val incall: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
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
    fun incallActivity_collectsLastCallErrorFlowInsideSetContent() {
        val setContent = incall.substringAfter("setContent {").substringBefore("override fun onNewIntent")
        assertTrue(
            "InCallActivity must collect lastCallError inside setContent",
            setContent.contains("app.callCoordinator.lastCallError.collectAsState()")
        )
        assertBefore(
            setContent,
            "app.callCoordinator.lastCallError.collectAsState()",
            "callNotice?.let",
            "in-call notice must read the collected flow"
        )
    }

    @Test
    fun incallNotice_isNonModalBannerWithConsumeDismiss() {
        assertFalse(
            "no modal dialog composable",
            incall.contains("StrictRouteErrorDialog")
        )
        assertTrue(
            "notice must render the non-modal InCallNoticeBanner(message, onDismiss)",
            incall.contains("InCallNoticeBanner(")
        )
        assertTrue(
            "notice message must be the collected error state",
            incall.contains("message = err.message")
        )
        assertTrue(
            "dismiss must consume the shared coordinator flow once",
            incall.contains("onDismiss = { app.callCoordinator.consumeCallError() }")
        )
    }

    @Test
    fun dismissSemantics_singleSharedConsume() {
        val consume = coordinator.substringAfter("fun consumeCallError()")
            .substringBefore("\n    fun ")
        assertTrue(
            "consumeCallError must clear the shared error state",
            consume.contains("_lastCallError.value = null")
        )
    }

    @Test
    fun noticeBlock_sitsOutsidePrimaryRenderGuard_andDerivesFromFlowOnly() {
        val guardClose = "presentationAllowsName = primary.callerNameAllowsName,\n" +
            "                        captions = liveCaptions?.takeIf { it.callKey == primary.callId },\n" +
            "                        eventsSink = eventsSink\n" +
            "                    )\n                }"
        assertTrue(
            "InCallActivity must still render the in-call screen",
            incall.contains(guardClose)
        )
        val afterScreen = incall.substringAfter(guardClose).substringBefore("if (showRecordingConsent) {")
        assertTrue(
            "notice must render after the primary==null render guard",
            afterScreen.contains("callNotice?.let { err ->")
        )
        assertTrue(
            "notice wiring must sit between screen render and consent flow",
            afterScreen.contains("InCallNoticeBanner(")
        )
        assertTrue(
            "notice visibility must not come from saved local state",
            !afterScreen.contains("rememberSaveable")
        )
        assertTrue(
            "notice must not introduce a modal dialog system",
            !afterScreen.contains("AlertDialog(")
        )
    }

    @Test
    fun callEndWhileNoticeUp_tearsDownWithExistingFinishPath() {
        val finishPath = incall.substringAfter("LaunchedEffect(primary) {").substringBefore("\n            LaunchedEffect(")
        assertTrue(
            "primary==null must keep finishing InCallActivity (notice rides teardown)",
            finishPath.contains("finish()")
        )
    }
}
