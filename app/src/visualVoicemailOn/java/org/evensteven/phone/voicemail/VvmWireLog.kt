package org.evensteven.phone.voicemail

import android.os.SystemClock
import android.util.Log

/**
 * Protocol log of debug builds, by allow list: anything not recognised is logged as a length only,
 * so no login, number or audio can appear. The same log against scripts/vvm_fake_telus.py and the
 * real service must match (see scripts/vvm_wire_diff.py).
 */
internal object VvmWireLog {
    private const val TAG = "EsVoicemail"
    private val COMMAND = Regex(
        "^C: (\\[REDACTED\\]|A\\d+ (CAPABILITY|STARTTLS|AUTHENTICATE DIGEST-MD5|NAMESPACE|LOGOUT|EXPUNGE|" +
            "(SELECT|EXAMINE|GETQUOTAROOT) INBOX|UID [A-Z]+ [0-9:*A-Z]+.{0,90}))$",
    )
    private val PLAIN = Regex(
        "^S: \\* (CAPABILITY|QUOTA|QUOTAROOT|FLAGS|LIST|NAMESPACE|NO|BAD|BYE|\\d+ (EXISTS|RECENT|EXPUNGE)|" +
            "OK \\[(PERMANENTFLAGS|UIDVALIDITY|CAPABILITY|MYRIGHTS|UIDNEXT|UNSEEN)).*",
    )
    private val UID = Regex("UID (\\d+)")
    private val FLAGS = Regex("FLAGS \\(([^)]*)\\)")
    private var last = 0L

    fun wire(line: String) {
        val now = SystemClock.elapsedRealtime()
        val gap = if (last == 0L) 0 else now - last
        last = now
        Log.i(TAG, "wire +${gap}ms ${clean(line)}")
    }

    fun clean(line: String): String = when {
        COMMAND.matches(line) -> line
        line.startsWith("S: +") -> "S: + [hidden]"
        line.contains(" FETCH (") -> "S: FETCH uid=${UID.find(line)?.groupValues?.get(1)} " +
            "flags=${FLAGS.find(line)?.groupValues?.get(1)} chars=${line.length}"
        line.startsWith("S: * SEARCH") -> "S: * SEARCH count=${line.trim().split(' ').size - 3}"
        PLAIN.matches(line) || line.matches(Regex("^S: A\\d+ (OK|NO|BAD).*")) -> mask(line)
        else -> "[${line.take(3)} ${line.length} chars hidden]"
    }

    // UIDVALIDITY has up to 10 digits and may look like a number: hidden too.
    private fun mask(s: String) =
        s.replace(Regex("\\S+@\\S+"), "<addr>").replace(Regex("\\+?\\d{7,}"), "#").take(300)

    private val SAFE = setOf(
        "st", "rc", "srv", "ipt", "spt", "ev", "c", "t", "l", "lang", "g_len", "vs_len", "pw_len", "pm", "gm", "vtc", "vt",
    )

    /** Values only for keys that cannot identify anybody or open the mailbox. */
    fun fields(f: Map<String, String>): String =
        f.entries.joinToString(" ") { (k, v) -> if (k in SAFE) "$k=${mask(v)}" else "$k:${v.length}ch" }
}
