package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the backup manager's RestoreSummary, carried across the seam
 * with identical field names so the screen's rendering reads unchanged.
 */
data class SeamRestoreSummary(
    /** Restored phone lines; null when the backup carried no lines part at all (issue #1518). */
    val lines: Int? = null,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int? = null,
    val credentialsIncluded: Boolean,
    val tailscaleNodeStateIncluded: Boolean = false,
    /** Null when there is nothing to say about spam lists. */
    val spamLists: SeamSpamRestoreResult? = null,
    /** Restored texts, null when the file carries none (issue #987). */
    val texts: Int? = null,
    /** Restored pictures, null when the file carries none (issue #987). */
    val pictures: Int? = null,
    /** True when the file carries texts or pictures but they could not be written back. */
    val historyFailed: Boolean = false,
    /** True only when the file actually carried a non-empty SIP line password. */
    val linePasswordsInFile: Boolean = false,
) {
    /** Counts are shown only when they really came back; a failure hides them (repair D3). */
    val textsShown: Int? get() = if (historyFailed) null else texts
    val picturesShown: Int? get() = if (historyFailed) null else pictures
}
