package org.evensteven.phone.sip

/**
 * Issue #750 Part B: compatibility alias for the single audio-only-provider
 * classifier, which moved to :core-model ([org.evensteven.phone.model.AudioOnlyProviderPolicy])
 * so :data's `SipAccountRecords` legacy default and :sip-api share one rule
 * without a :data -> :sip-api dependency edge. No logic lives here.
 */
typealias AudioOnlyProviderPolicy = org.evensteven.phone.model.AudioOnlyProviderPolicy
