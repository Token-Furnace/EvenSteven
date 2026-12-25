package org.evensteven.phone.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * #864 part 1: JVM source pins mirroring CallFailureSurfaceWiringTest style.
 *
 *  - UnifiedCallCoordinator publishes lastSignInFailure for a SipAccountNotOnline
 *    refusal inside placeCallInternal's Rejected branch, and consumeLastSignInFailure
 *    nulls the slot;
 *  - MainActivity collects lastSignInFailure and renders CallFailureDialog for it
 *    with the sign-in verdict, dismissing consumes the slot, no Call again;
 *  - the SIP account card renders SipSignInLines for the sign-in message;
 *  - the card's More info button (testTag sip_signin_more_info) opens its own
 *    CallFailureDialog for the sign-in message, meaning line first in details.
 */
class SipSignInSurfaceWiringTest {

    private val repoRoot: File by lazy {
        var dir = File("").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) {
            val parent = dir.parentFile ?: break
            dir = parent
        }
        dir
    }

    private fun read(rel: String): String {
        val f = File(repoRoot, rel)
        assertTrue("missing source file: $f", f.isFile)
        return f.readText()
    }

    @Test
    fun coordinator_exposesLastSignInFailureAndConsumeNullsIt() {
        val coord = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        assertTrue("lastSignInFailure StateFlow SipSignInFailure?",
            Regex("""val lastSignInFailure: StateFlow<SipSignInFailure\?>""").containsMatchIn(coord))
        assertTrue("private _lastSignInFailure slot",
            Regex("""_lastSignInFailure = MutableStateFlow<SipSignInFailure\?>\(null\)""").containsMatchIn(coord))
        assertTrue("consumeLastSignInFailure nulls the slot",
            Regex("""fun consumeLastSignInFailure\(\) \{[\s\S]*?_lastSignInFailure\.value = null""").containsMatchIn(coord))
    }

    @Test
    fun rejectedBranch_publishesSignInFailureForNotOnline() {
        val coord = read("app/src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt")
        val rejected = coord.substringAfter("is RouteResult.Rejected -> {").substringBefore("is RouteResult.Proceed")
        assertTrue("not-online refusal publishes the sign-in failure",
            Regex("as\\? RouteError\\.SipAccountNotOnline\\)\\?\\.let \\{[\\s\\S]*?publishSignInFailure\\(").containsMatchIn(rejected))
    }

    @Test
    fun mainActivity_rendersSignInDialogAndConsumesOnDismissWithoutCallAgain() {
        val main = read("app/src/main/java/org/evensteven/phone/ui/MainActivity.kt")
        assertTrue("collects lastSignInFailure", main.contains("lastSignInFailure.collectAsState()"))
        val start = main.indexOf("signInFailure?.let { info ->")
        assertTrue("sign-in dialog block present", start >= 0)
        val window = main.substring(start, start + 1200)
        assertTrue("renders CallFailureDialog", window.contains("CallFailureDialog("))
        assertTrue("sign-in verdict composed", window.contains("failureVerdictForSignIn("))
        assertTrue("details from captured facts", window.contains("callFailureDetails(context, info.facts, info.atMs)"))
        assertTrue("dismiss consumes the slot", window.contains("consumeLastSignInFailure()"))
        assertFalse("no Call again on the sign-in dialog", window.contains("onCallAgain"))
    }

    @Test
    fun sipAccountCard_rendersSignInLines() {
        val card = read("app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt")
        assertTrue("card calls SipSignInLines", card.contains("SipSignInLines("))
        assertTrue("card builds the sign-in input", card.contains("SipSignInMessageFactory.messageFor("))
        assertTrue("card passes onMoreInfo when the sign-in message renders",
            card.contains("onMoreInfo = { showSignInDetails = true }"))
    }

    @Test
    fun sipSignInLines_moreInfoButtonAndCardDialogMeaningFirst() {
        val ui = read("app/src/main/java/org/evensteven/phone/ui/components/SipSignInMessageUi.kt")
        assertTrue("onMoreInfo optional callback param",
            Regex("""onMoreInfo: \(\(\) -> Unit\)\? = null""").containsMatchIn(ui))
        assertTrue("More info button testTag", ui.contains("sip_signin_more_info"))
        assertTrue("button uses the existing More info string", ui.contains("R.string.call_failure_more_info"))
        assertTrue("button renders below the small lines only when non-null", ui.contains("if (onMoreInfo != null)"))

        val card = read("app/src/main/java/org/evensteven/phone/ui/settings/SettingsLinesSections.kt")
        assertTrue("card owns the sign-in details state",
            Regex("""var showSignInDetails by remember \{ mutableStateOf\(false\) \}""").containsMatchIn(card))
        val start = card.indexOf("val meaningLine = sipSignInMeaningLine(context, msg)")
        assertTrue("card dialog threads the meaning line first", start >= 0)
        val window = card.substring(start, card.indexOf("CallFailureDialog(", start))
        assertTrue("meaning line threaded first, then the app's facts",
            window.indexOf("meaningLine = meaningLine") < window.indexOf("callFailureDetails("))
        assertTrue("facts from the account's own fields",
            window.contains("acc.effectiveLabel") && window.contains("\"\${acc.domain}:\${acc.port}\"") &&
                window.contains("internetTypeNow(context)") && window.contains("acc.transport.label"))
        assertTrue("time line only from the stamped failure time",
            window.contains("status?.failedAtMs ?: 0"))
        assertTrue("no credential in the card dialog facts", !window.contains("password"))
        assertTrue("dialog dismiss closes the card's own dialog",
            card.contains("onDismiss = { showSignInDetails = false }"))
    }
}
