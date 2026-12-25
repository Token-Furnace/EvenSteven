package org.evensteven.phone.service

/**
 * Whether this phone can run live captions (#834): only phones with a
 * supported NPU, a chip made for speech and AI work. main has no NPU engine
 * yet, so no phone is supported today; a later PR supplies the real check
 * here and nowhere else.
 */
object LiveCaptionsSupport {
    fun supported(): Boolean = false
}
