package org.evensteven.phone.ui.seam

/** Pure mirror of the backup manager's restore inspection (node-state flag only). */
data class SeamBackupInspection(val tailscaleNodeState: Boolean)
