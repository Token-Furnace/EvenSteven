package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the backup manager's part selection (issue #1518: the backup popup asks WHAT
 * goes in the backup). Unchecked parts are left out of the file; favourites and call history are
 * includable but left out of backups today (issue #1520).
 */
data class SeamBackupSelection(
    val favourites: Boolean = false,
    val callHistory: Boolean = false,
    val settings: Boolean = true,
    val accounts: Boolean = true,
    val secrets: Boolean = true,
    val texts: Boolean = true,
    val pictures: Boolean = true,
    val ring: Boolean = true,
    val spamLists: Boolean = true,
    val simNames: Boolean = true,
    val tailscaleSignIn: Boolean = true,
)
