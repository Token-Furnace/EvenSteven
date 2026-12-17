package org.evensteven.phone.data

/**
 * Pure consent gate for local call recording.
 *
 * Recording is allowed only when the user has both opted in persistently
 * ([persistedConsent]) and explicitly agreed for the current call
 * ([explicitTapConsent]). A persisted opt-in alone never starts recording.
 *
 * [explicitTapConsent] is deliberately not persisted: callers keep it in
 * memory for the current call only, so it cannot leak into a later call.
 */
fun recordingConsentGiven(persistedConsent: Boolean, explicitTapConsent: Boolean): Boolean =
    persistedConsent && explicitTapConsent
