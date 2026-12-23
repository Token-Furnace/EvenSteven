package org.evensteven.phone.ui

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #833 slice b: JVM source pins mirroring InCallStrictErrorSurfaceTest.kt style.
 *
 * These pins read the PRODUCTION source files as text and assert the #833
 * failure-dialog wiring stays honest and non-duplicative:
 *
 *  - MainActivity collects app.callCoordinator.lastCallFailure.collectAsState()
 *    inside setContent before the gated dialog block;
 *  - the block is gated on shellPlan.showCallFailure with callFailure?.let,
 *    renders CallFailureDialog(verdict = chainToFailureVerdict(chain)...),
 *    onDismiss = consumeLastCallFailure() (svc-e landed slot: teardown paths
 *    never consume it, C4 deferred consume so MainActivity still shows it);
 *  - UnifiedCallCoordinator exposes lastCallFailure StateFlow<CauseChain?>
 *    and consumeLastCallFailure() nulls _lastCallFailure.value = null;
 *  - MainShellPlan.showCallFailure wired from failurePresent;
 *  - MainActivity openDialogs adds call_failure_dialog when failurePresent (failure-class only, never any-chain);
 *  - InCallActivity is NOT wired to lastCallFailure/consumeLastCallFailure
 *    (teardown cannot eat the failure slot before MainActivity shows it).
 *
 * No Android Framework or emulator required: pure file reads + string asserts.
 */
class CallFailureSurfaceWiringTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            val parent = dir.parentFile ?: break
            dir = parent
        }
        dir
    }

    private fun repoFile(rel: String): File {
        val f = File(repoRoot, rel)
        assertTrue("missing source file: $f", f.isFile)
        return f
    }

    private fun read(rel: String): String = repoFile(rel).readText()

    @Test
    fun contract_definesVerdictEnumsNeverEmptyFields() {
        val contract = read(
            "feature-api/src/main/kotlin/org/evensteven/phone/calls/CallFailureContract.kt"
        )
        assertTrue("contract package", contract.contains("package org.evensteven.phone.calls"))
        assertTrue("FailureVerdict", contract.contains("data class FailureVerdict("))
        assertTrue("plainMessage field", Regex("""val plainMessage: String""").containsMatchIn(contract))
        assertTrue("exactCode field", Regex("""val exactCode: String""").containsMatchIn(contract))
        assertTrue("retryAdvice field", contract.contains("val retryAdvice: RetryAdvice"))
        assertTrue("blame field", contract.contains("val blame: FailureBlame"))
        assertTrue("rawChainEcho field", contract.contains("val rawChainEcho: String"))
        assertTrue("RetryAdvice enum retryNow", contract.contains("retryNow"))
        assertTrue("RetryAdvice enum retryLater", contract.contains("retryLater"))
        assertTrue("RetryAdvice enum doNotRetry", contract.contains("doNotRetry"))
        assertTrue("RetryAdvice enum unknown", contract.contains("unknown"))
        assertTrue("FailureBlame enum farEnd", contract.contains("farEnd"))
    }

    @Test
    fun composable_signature_and_layout() {
        val stub = read(
            "app/src/main/java/org/evensteven/phone/ui/components/CallFailureDialog.kt"
        )
        assertTrue("exact signature",
            stub.contains("fun CallFailureDialog(") &&
                stub.contains("verdict: FailureVerdict") &&
                stub.contains("onDismiss: () -> Unit"))
        assertTrue("main line plainMessage", stub.contains("verdict.plainMessage"))
        assertTrue("code small line exactCode when notBlank", stub.contains("verdict.exactCode.isNotBlank()"))
        assertTrue("close always present", stub.contains("R.string.close"))
        assertTrue("Shri NO Retry first fix: Retry affordance absent",
            !stub.contains("retry_button"))
        assertTrue("b-fix3: every auto-dismiss path killed (no delay in the dialog)",
            !stub.contains("delay("))
        assertTrue("one neutral title for every blame (#750, #816)",
            stub.contains("R.string.call_fail_title_failed") && !stub.contains("FailureBlame"))
    }

    @Test
    fun coordinator_exposesLastCallFailureCauseChainAndConsumeNullsIt() {
        val coord = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue("lastCallFailure StateFlow CauseChain?",
            Regex("""val lastCallFailure: StateFlow<CauseChain\?>""").containsMatchIn(coord))
        assertTrue("private _lastCallFailure slot CauseChain?",
            Regex("""_lastCallFailure = MutableStateFlow<CauseChain\?>\(null\)""").containsMatchIn(coord))
        assertTrue("consumeLastCallFailure nulls the slot",
            Regex("""fun consumeLastCallFailure\(\) \{[\s\S]*?_lastCallFailure\.value = null""")
                .containsMatchIn(coord))
        assertTrue("imports CauseChain", coord.contains("import org.evensteven.phone.sip.CauseChain"))
    }

    @Test
    fun shellPlan_hasShowCallFailure_field_and_plan_wiring() {
        val plan = read("ui/src/main/java/org/evensteven/phone/ui/MainShellFeatureBoundaries.kt")
        assertTrue("MainShellPlan.showCallFailure field",
            Regex("""val showCallFailure: Boolean""").containsMatchIn(plan))
        assertTrue("plan() takes failurePresent",
            Regex("""failurePresent: Boolean""").containsMatchIn(plan))
        assertTrue("plan wires showCallFailure = failurePresent",
            Regex("""showCallFailure = failurePresent""").containsMatchIn(plan))
    }

    @Test
    fun mainActivity_collectsLastCallFailure_beforeGatedBlock() {
        val main = read("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        val collectIdx = main.indexOf("lastCallFailure.collectAsState()")
        val dialogIdx = main.indexOf("CallFailureDialog(")
        assertTrue("MainActivity collects lastCallFailure", collectIdx >= 0)
        assertTrue("MainActivity renders CallFailureDialog", dialogIdx >= 0)
        assertTrue("collection precedes the gated dialog block", collectIdx < dialogIdx)
        assertTrue("block gated on showCallFailure",
            Regex("""shellPlan\.showCallFailure""").containsMatchIn(main))
        assertTrue("block callFailure?.let chain",
            Regex("""callFailure\?\.let \{ chain ->""").containsMatchIn(main))
        assertTrue("verdict interim composition wired",
            main.contains("chainToFailureVerdict(chain)"))
        assertTrue("dismiss consumes svc-e slot once",
            main.contains("consumeLastCallFailure()"))
    }

    @Test
    fun openDialogs_registersCallFailureDialogOnlyWhenFailureClass() {
        val main = read("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        assertTrue("openDialogs adds call_failure_dialog when failurePresent (failure-class)",
            Regex("""if \(failurePresent\) add\("call_failure_dialog"\)""").containsMatchIn(main))
        assertTrue("openDialogs no longer registers on any non-null callFailure",
            !Regex("""if \(callFailure != null\) add\("call_failure_dialog"\)""").containsMatchIn(main))
    }

    @Test
    fun bfix3_uccSuppressesOldStrictDialogForOutgoingSipFinalRejections() {
        val ucc = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val start = ucc.indexOf("shouldSurfaceOutgoingRejection(info, reason, locallyEnded)")
        assertTrue("shouldSurfaceOutgoingRejection branch present", start >= 0)
        val window = ucc.substring(start, start + 1600)
        assertTrue("rejection still logged codes-only",
            window.contains("onSipLog(\"sip_invite_rejected code="))
        assertTrue("no call notice may be set for outgoing SIP final rejections",
            !window.contains("_lastCallError.value = StrictErrorState("))
    }

    @Test
    fun incallActivity_wiresFailureSlotNextToNoticeBannerOutsideGuard() {
        val incall = read("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
        val setContent = incall.substringAfter("setContent {").substringBefore("override fun onNewIntent")
        assertTrue(
            "InCallActivity must collect lastCallFailure inside setContent",
            setContent.contains("app.callCoordinator.lastCallFailure.collectAsState()")
        )
        assertTrue(
            "InCallActivity must render CallFailureDialog",
            incall.contains("CallFailureDialog(")
        )
        assertTrue(
            "dialog dismiss must consume the failure slot like the notice",
            incall.contains("onDismiss = { app.callCoordinator.consumeLastCallFailure() }")
        )
        assertTrue(
            "failure dialog gated failure-class only",
            incall.contains("isFailureClass(callFailure)")
        )
        assertTrue(
            "verdict composition reused",
            incall.contains("chainToFailureVerdict(chain)")
        )
        val afterStrict = incall.substringAfter("InCallNoticeBanner(", "")
        assertTrue(
            "failure dialog block sits after the call notice banner",
            afterStrict.contains("CallFailureDialog(")
        )
    }
}
