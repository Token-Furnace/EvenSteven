package org.evensteven.phone.data.backup

/** One selectable part of a backup file, for the choose-what-goes popups (issue #1518). */
enum class BackupPart {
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
