package org.evensteven.phone.ui.incall

import java.io.File
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * #834 D3: the call UI must never appear in the Android Recents overview.
 *
 * `excludeFromRecents` only excludes the task an activity belongs to. With the
 * app's default taskAffinity, InCallActivity was launched into MainActivity's
 * task, so the whole task (call card + captions) showed up in Recents. The fix:
 * a distinct taskAffinity so InCallActivity is the root of its own excluded
 * task, a screenshot backstop, and FLAG_ACTIVITY_NEW_TASK on every launch site.
 *
 * JVM source/manifest pin (precedent: InCallRotationLockTest) - the runtime
 * behaviour is verified on an emulator with `dumpsys activity recents`.
 */
class InCallRecentsExclusionTest {

    private val manifest: String = listOf(
        File("src/main/AndroidManifest.xml"),
        File("app/src/main/AndroidManifest.xml")
    ).first { it.exists() }.readText()

    private val incallSrc: String = listOf(
        File("src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt"),
        File("app/src/main/java/org/evensteven/phone/ui/incall/InCallActivity.kt")
    ).first { it.exists() }.readText()

    private val incallActivityBlock: String =
        manifest.substringAfter("android:name=\".ui.incall.InCallActivity\"")
            .substringBefore("<!-- Default Phone App InCallService")

    @Test
    fun incallActivity_isRootOfItsOwnExcludedTask() {
        assertTrue(
            "InCallActivity must stay excluded from Recents",
            incallActivityBlock.contains("android:excludeFromRecents=\"true\"")
        )
        val affinity = Regex("android:taskAffinity=\"([^\"]+)\"")
            .find(incallActivityBlock)?.groupValues?.get(1)
        assertNotNull(
            "InCallActivity needs its own taskAffinity, else it joins MainActivity's task " +
                "and Recents shows the call UI",
            affinity
        )
        assertTrue(
            "taskAffinity must differ from the app package: $affinity",
            affinity != "org.evensteven.phone"
        )
        assertTrue(
            "singleTask keeps exactly one in-call task",
            incallActivityBlock.contains("android:launchMode=\"singleTask\"")
        )
    }

    @Test
    fun incallActivity_blanksTheRecentsScreenshotAsBackstop() {
        val line = incallSrc.lines().firstOrNull { it.contains("setRecentsScreenshotEnabled(false)") }
        assertNotNull("InCallActivity must blank the Recents thumbnail", line)
        // Floor 33 (#851): setRecentsScreenshotEnabled is API 33, so the call
        // is unconditional and no version guard may remain.
        assertTrue(
            "setRecentsScreenshotEnabled must not be version-guarded at the 33 floor",
            !line!!.contains("SDK_INT")
        )
        assertTrue(
            "FLAG_SECURE is the backstop for the live card the screenshot switch misses",
            incallSrc.contains("FLAG_SECURE")
        )
    }

    @Test
    fun debugBuilds_skipBothCaptureBlocks_releaseKeepsThem() {
        // Steve 2026-12-23: debug builds must allow screenshots, recording and
        // casting of every screen, calls included; release keeps FLAG_SECURE
        // and the Recents screenshot backstop.
        val secureIdx = incallSrc.indexOf("window.addFlags")
        assertTrue("FLAG_SECURE call must stay for release", secureIdx >= 0)
        val guardIdx = incallSrc.lastIndexOf("!org.evensteven.phone.BuildConfig.DEBUG", secureIdx)
        assertTrue(
            "FLAG_SECURE must sit inside the !BuildConfig.DEBUG guard",
            guardIdx >= 0 && secureIdx - guardIdx < 400
        )
        val recentsIdx = incallSrc.indexOf("setRecentsScreenshotEnabled(false)")
        assertTrue("Recents backstop must stay for release", recentsIdx >= 0)
        val recentsGuardIdx = incallSrc.lastIndexOf("!org.evensteven.phone.BuildConfig.DEBUG", recentsIdx)
        assertTrue(
            "setRecentsScreenshotEnabled must sit inside the same !BuildConfig.DEBUG guard",
            recentsGuardIdx >= 0 && recentsIdx - recentsGuardIdx < 400
        )
    }

    @Test
    fun everyLaunchSite_requestsItsOwnTask() {
        val sources = listOf(
            File("src/main/java/org/evensteven/phone/telecom/CellularCallManager.kt"),
            File("src/main/java/org/evensteven/phone/ui/MainActivity.kt"),
            File("src/main/java/org/evensteven/phone/service/SipForegroundService.kt"),
            File("src/main/java/org/evensteven/phone/service/UnifiedCallCoordinator.kt"),
        ).map { app: File ->
            if (app.exists()) app else File("app/${app.path}")
        }.filter { it.exists() }
        var seen = 0
        for (src in sources) {
            val text = src.readText()
            var idx = text.indexOf("InCallActivity::class.java")
            while (idx >= 0) {
                val window = text.substring(idx, minOf(text.length, idx + 600))
                assertTrue(
                    "${src.path}: InCallActivity launch at $idx must use FLAG_ACTIVITY_NEW_TASK " +
                        "so it routes to its own task",
                    window.contains("FLAG_ACTIVITY_NEW_TASK")
                )
                seen++
                idx = text.indexOf("InCallActivity::class.java", idx + 1)
            }
        }
        assertTrue("expected every launch site in the tree, saw $seen", seen >= 7)
    }
}
