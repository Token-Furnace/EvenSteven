package org.evensteven.phone.ui.seam

/**
 * Whether this build carries the real Moonshine captions engine (#20
 * service-package seam). Flavor impls live app-side; screens receive this as
 * an injected parameter.
 */
interface MoonshineBundledFlag {
    fun moonshineEngineBundled(): Boolean
}
