package org.evensteven.phone.sip

/** Never retry a tone or include keypad input or native error text in logs. */
internal fun VoipEngineListener.sendDtmfOnce(digit: Char, send: (Char) -> Boolean) {
    val tone = when (digit) {
        in '0'..'9', '*', '#', in 'A'..'D' -> digit
        in 'a'..'d' -> digit.uppercaseChar()
        else -> {
            onSipLog("SIP: invalid DTMF digit")
            return
        }
    }
    val accepted = try {
        send(tone)
    } catch (_: Exception) {
        false
    }
    if (!accepted) onSipLog("DTMF send failed")
}
