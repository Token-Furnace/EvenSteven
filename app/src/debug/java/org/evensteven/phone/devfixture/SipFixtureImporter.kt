package org.evensteven.phone.devfixture

import org.evensteven.phone.model.SipAccount

/** Result of planning a fixture import against the accounts that are already provisioned. */
internal data class SipFixtureImportPlan(
    /** New accounts to persist, in fixture order. */
    val accountsToImport: List<SipFixtureAccount>,
    /** Entries skipped because the same identity is already provisioned. */
    val skippedExistingCount: Int
)

/**
 * Pure planning step of the debug-only fixture import: it never mutates storage. The debug
 * glue in [DebugSipFixtureProvider] applies the plan through the app's existing
 * SipAccountRepository, so no second credential store exists.
 */
internal object SipFixtureImporter {

    /**
     * Plans a deterministic, idempotent import: an entry whose (username, domain) identity
     * is already provisioned is skipped and never overwritten, so re-running a fixture on a
     * prepared device is a safe no-op that also preserves any account the user created.
     */
    fun plan(
        fixtureAccounts: List<SipFixtureAccount>,
        existingAccounts: List<SipAccount>
    ): SipFixtureImportPlan {
        val existingIdentities = existingAccounts.mapTo(HashSet()) { sipIdentityKey(it.username, it.domain) }
        val toImport = ArrayList<SipFixtureAccount>(fixtureAccounts.size)
        var skipped = 0
        for (entry in fixtureAccounts) {
            if (sipIdentityKey(entry.username, entry.domain) in existingIdentities) {
                skipped++
            } else {
                toImport.add(entry)
            }
        }
        return SipFixtureImportPlan(toImport, skipped)
    }
}
