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
 *  - the SIP account card renders SipSignInLines for the sign-in message.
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
    }
}
