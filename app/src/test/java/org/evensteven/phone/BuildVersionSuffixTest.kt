package org.evensteven.phone

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fresh-1 build identity pins: the generated [BuildConfig.GIT_SHA] is
 * either empty (tree without .git and no -PbuildSha override) or a
 * full 40-hex commit; [BuildConfig.GIT_COMMIT_TIME] is empty or epoch
 * seconds. The versionName suffix itself is composed in
 * app/build.gradle.kts from these values as
 * `+g<9-hex>.<commit UTC as YYYYMMDDTHHMMZ>[-dirty]` (flavour suffixes
 * such as -smsproof stay behind it).
 */
class BuildVersionSuffixTest {

    @Test
    fun gitShaEmptyOrFullHex() {
        val sha = BuildConfig.GIT_SHA
        assertTrue(sha.isEmpty() || sha.matches(Regex("[0-9a-f]{40}")))
    }

    @Test
    fun gitCommitTimeEmptyOrEpochSeconds() {
        val t = BuildConfig.GIT_COMMIT_TIME
        assertTrue(t.isEmpty() || t.matches(Regex("[0-9]+")))
    }
}
