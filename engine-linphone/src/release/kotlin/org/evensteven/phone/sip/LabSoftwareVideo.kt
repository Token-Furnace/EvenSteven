package org.evensteven.phone.sip

/** Release builds never run video in software. See the debug twin. */
internal object LabSoftwareVideo {
    fun codecs(): Set<String> = emptySet()
}
