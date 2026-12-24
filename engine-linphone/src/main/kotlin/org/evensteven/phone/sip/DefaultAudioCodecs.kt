package org.evensteven.phone.sip

/**
 * Speech codecs that are on in a fresh install although liblinphone registers
 * them as off (`linphone_core_register_payload_type(..., FALSE)` in linphonecore.c).
 *
 * RFC 3261 section 13.3.1.3: a callee that finds no usable format in the offer
 * answers 488 (Not Acceptable Here). A provider line that allows only one of
 * these codecs refused every call until the user found the codec setting (#1202).
 *
 * The order stays liblinphone's: these come after Opus, Speex and G.711, so a
 * far end that takes our order keeps the codec it used before. A saved choice in
 * SIP Audio Codecs still wins (applyAudioCodecPreferences runs later).
 */
internal object DefaultAudioCodecs {

    private val EXTRA_ON = setOf(
        // AMR needs its plugin; without it liblinphone does not list the codec.
        "AMR", "AMR-WB",
        // Wideband at the G.711 bit rate.
        "G722",
        // Low bit rate: 13.2 and 8 kbit/s. voip.ms offers both and nothing better.
        // G.729 comes from libmsbcg729.so (linphone-patch/README.md).
        "GSM", "G729",
    )

    fun turnOn(mimeType: String): Boolean = mimeType.uppercase() in EXTRA_ON
}
