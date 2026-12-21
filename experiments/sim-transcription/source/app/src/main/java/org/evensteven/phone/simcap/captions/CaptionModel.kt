package org.evensteven.phone.simcap.captions

import org.evensteven.phone.simcap.helper.Side
import org.evensteven.phone.sip.PcmTapDirection

/** Caption speaker label. FAR = the other party, NEAR = this phone's user, BOTH = unseparated mix. */
enum class Speaker { FAR, NEAR, BOTH }

data class CaptionLine(val speaker: Speaker, val text: String, val final: Boolean, val atMs: Long)

/**
 * The spike's PcmTapDirection only has NEAR and FAR. A mixed VOICE_CALL stream
 * rides the FAR lane and [CaptionStore.markMixed] relabels it [Speaker.BOTH],
 * so the existing contract needs no change.
 */
fun Side.toTapDirection() = if (this == Side.NEAR) PcmTapDirection.NEAR else PcmTapDirection.FAR

/** Bounded in-memory caption list (nothing is written to disk). */
class CaptionStore(private val capacity: Int = 200, private val clock: () -> Long = System::currentTimeMillis) {
    private val lines = ArrayDeque<CaptionLine>()
    private var mixed = false
    private var listener: (List<CaptionLine>) -> Unit = {}

    @Synchronized fun markMixed(m: Boolean) { mixed = m }
    @Synchronized fun setListener(l: (List<CaptionLine>) -> Unit) { listener = l }
    @Synchronized fun snapshot(): List<CaptionLine> = lines.toList()

    @Synchronized fun add(direction: PcmTapDirection, text: String, final: Boolean) {
        val sp = if (mixed) Speaker.BOTH else if (direction == PcmTapDirection.NEAR) Speaker.NEAR else Speaker.FAR
        val last = lines.lastOrNull()
        if (last != null && !last.final && last.speaker == sp) lines.removeLast()
        lines.addLast(CaptionLine(sp, text, final, clock()))
        while (lines.size > capacity) lines.removeFirst()
        listener(lines.toList())
    }

    @Synchronized fun clear() { lines.clear(); listener(emptyList()) }
}
