package org.evensteven.phone.ui.seam

/**
 * Pure mirror of one subscribed spam list row, carrying exactly the fields the
 * settings UI renders (id/name/url/hasCopy/block/action counts/error/choices).
 */
data class SeamSpamListRow(
    val id: String,
    val name: String,
    val url: String,
    val hasCopy: Boolean = true,
    val block: Boolean = false,
    val actionOnAllLines: String = "WARN",
    val coveredCount: Long = 0L,
    val count: Int = 0,
    val updatedMs: Long = 0L,
    val skipped: Int = 0,
    val termsAcceptedMs: Long = 0L,
    val error: SeamSpamListError? = null,
    val actions: Map<String, String> = emptyMap(),
    /** Effective Texts-channel choice for this list (per-list over all-lists default), enum name. */
    val textsChoice: String = "OFF",
)
