package org.evensteven.phone.network

import org.evensteven.feature.TailnetBridge
import org.evensteven.feature.TailnetBridgeProvider

/**
 * ServiceLoader provider for the bundled gomobile bridge (#23). Present
 * only in builds that include the tailscale source set and AAR; absent
 * builds register no provider and the manager fails closed unavailable.
 */
class BundledTailnetBridgeProvider : TailnetBridgeProvider {
    override fun create(): TailnetBridge = BundledTailnetBridge()
}
