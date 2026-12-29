package org.evensteven.phone.sip

import org.evensteven.phone.model.SipMediaEncryption

/**
 * Decides when the encryption of early media may be reported (issue #1566).
 *
 * RFC 3960 section 1: "Early media refers to media (e.g., audio and video)
 * that is exchanged before a particular session is accepted by the called
 * user."
 *
 * liblinphone announces early media before it has started the streams. The
 * call then still reads as [SipMediaEncryption.NONE], also when SRTP was
 * agreed, and nothing announces the change to SRTP. One read at that moment
 * showed the red "UNENCRYPTED CALL" for as long as an encrypted call rang.
 *
 * - Encrypted: reported at once.
 * - Not encrypted: read again every [STEP_MS]; reported once it has stayed so
 *   for [PLAIN_AFTER_MS]. The steps are counted, not the clock, so a slow phone
 *   gets more time to start the streams. Until then the call has no verdict on
 *   screen, which is not the same as shown as protected.
 * - Not encrypted after an earlier report for the same call: reported at once,
 *   so plain sound never keeps an older "protected".
 *
 * Pure JVM: [later] runs a task after a delay, on the thread that calls [start].
 */
internal class EarlyMediaEncryptionCheck(
    private val later: (delayMs: Long, task: () -> Unit) -> Unit,
) {
    private val runs = HashMap<String, Int>()
    private val reported = HashSet<String>()

    /**
     * [read] gives the current encryption, or null when the call is answered
     * or over; the check then ends without a report.
     */
    fun start(key: String, read: () -> SipMediaEncryption?, report: (SipMediaEncryption) -> Unit) {
        val run = (runs[key] ?: 0) + 1
        runs[key] = run
        step(key, run, 0L, read, report)
    }

    /** The call is over: nothing more is read or reported for it. */
    fun forget(key: String) {
        runs.remove(key)
        reported.remove(key)
    }

    private fun step(
        key: String,
        run: Int,
        waitedMs: Long,
        read: () -> SipMediaEncryption?,
        report: (SipMediaEncryption) -> Unit,
    ) {
        if (runs[key] != run) return
        val encryption = read() ?: return
        val plain = encryption == SipMediaEncryption.NONE
        val firstLook = waitedMs == 0L
        if (!plain || waitedMs >= PLAIN_AFTER_MS || (firstLook && key in reported)) {
            reported += key
            report(encryption)
        }
        if (plain && waitedMs < PLAIN_AFTER_MS) {
            later(STEP_MS) { step(key, run, waitedMs + STEP_MS, read, report) }
        }
    }

    companion object {
        const val STEP_MS = 100L
        const val PLAIN_AFTER_MS = 1_000L
    }
}
