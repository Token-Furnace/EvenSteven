package org.evensteven.phone.ui.seam

/**
 * Pure mirror of the held validated snapshot the choice dialog shows
 * (name/counts). [ref] is an opaque identity reference the app-side impl uses
 * to forward the very instance the store holds; screens never touch it.
 */
data class SeamPendingAdd(
    val name: String,
    val validCount: Int,
    val rejectedCount: Int,
    val duplicateCount: Int,
    val ref: Any? = null,
)
