package org.evensteven.phone.ui.seam

/** Pure mirror of the backup manager's restore inspection. */
data class SeamBackupInspection(
    val tailscaleNodeState: Boolean,
    /** The file carries a lines part at all (issue #1518 subsets). */
    val linesInFile: Boolean = false,
)
