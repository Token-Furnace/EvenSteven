package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the backup manager's RestoreSummary, carried across the seam
 * with identical field names so the screen's rendering reads unchanged.
 */
data class SeamRestoreSummary(
    val lines: Int,
    val tailscaleSettings: Boolean,
    val tailscaleSignIn: Boolean,
    val preferences: Int,
    val credentialsIncluded: Boolean,
    val tailscaleNodeStateIncluded: Boolean = false,
    val spamLists: SeamSpamRestoreResult? = null,
)
