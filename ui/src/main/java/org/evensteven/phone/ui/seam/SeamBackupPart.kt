package org.evensteven.phone.ui.seam

/** Mirror of the manager's backup parts, for the restore popup (issue #1518). */
enum class SeamBackupPart {
    SETTINGS,
    LINES,
    SECRETS,
    TEXTS,
    PICTURES,
    RING,
    SPAM_LISTS,
    SIM_NAMES,
    TAILSCALE_SIGNIN,
    FAVOURITES,
    CALL_HISTORY,
}
