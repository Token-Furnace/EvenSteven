package org.evensteven.phone.ui.seam

/** Pure mirror of the restore summary's spam-list part. */
data class SeamSpamRestoreResult(val lists: Int, val blocking: Int, val addedWithoutBlocking: Boolean)
