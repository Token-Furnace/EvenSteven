package org.evensteven.phone.sms.eligibility

/**
 * Pure decision logic for flash (class 0) texts, with no Android types, so a
 * plain JVM unit test reaches it without Robolectric (repo precedent: no
 * Robolectric dependency anywhere). [FlashSms] is the Android glue that
 * feeds decoded message classes, sender addresses and bodies in here.
 *
 * 3GPP TS 23.038 section 4: a class 0 message is displayed immediately and
 * shall not be automatically stored. That only holds when it can actually
 * be shown; otherwise the normal store-and-alert path must keep the text,
 * because losing a text is worse than storing a flash text.
 */
internal object FlashSmsLogic {

    /** What to do with one decoded delivery. */
    enum class Decision {
        /** Show it at once and do not store it. */
        SHOW_AND_DO_NOT_STORE,

        /** Keep it through the normal store-and-alert path. */
        STORE_NORMALLY,
    }

    /**
     * True only when every decoded PDU is clearly class 0. [classes] are
     * `SmsMessage.MessageClass` names ("CLASS_0", "CLASS_1", ...), or null
     * when the platform gave no class. Empty or unclear is not flash.
     */
    fun isFlash(classes: List<String?>): Boolean =
        classes.isNotEmpty() && classes.all { it == "CLASS_0" }

    /** Show only when flash and showing is actually possible; else keep it. */
    fun decide(classes: List<String?>, canShow: Boolean): Decision =
        if (isFlash(classes) && canShow) Decision.SHOW_AND_DO_NOT_STORE else Decision.STORE_NORMALLY

    /** Joined body from per-part display/message bodies (null parts skipped). */
    fun bodyOf(parts: List<String?>): String = parts.filterNotNull().joinToString("")

    /** First non-blank sender address, or "" when none was decoded. */
    fun senderOf(addresses: List<String?>): String =
        addresses.firstOrNull { !it.isNullOrBlank() } ?: ""

    /** Something worth showing: a sender, a body, or both. */
    fun isShowable(sender: String, body: String): Boolean =
        sender.isNotBlank() || body.isNotBlank()
}
