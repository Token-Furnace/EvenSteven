package org.evensteven.feature;

/**
 * Discovers the bundled embedded-networking bridge when the optional
 * gomobile AAR is built in (#23). No dependency on the Android or Go
 * runtime: the single implementation lives in the app's tailscale-gated
 * source set. Builds without the AAR register no provider, and callers
 * must treat a missing provider as feature-absent (fail closed).
 */
public interface TailnetBridgeProvider {
    TailnetBridge create();
}
