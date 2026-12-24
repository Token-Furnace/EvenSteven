package org.evensteven.phone.screening

/**
 * SMS screening coordinator with role and deadline gates.
 * Fail-open contract mirrors ScreeningCoordinator for calls.
 *  - unsupported OS (< SDK 29)          -> respond ALLOW
 *  - stale role snapshot               -> respond ALLOW
 *  - role revoked mid-lookup           -> respond NO RESPONSE (never reject)
 *  - deadline reached (inclusive)      -> respond ALLOW
 *
 * SMS-specific: uses SMS role check independent from call screening.
 * [textsListAction] optional (default null = legacy no-list behaviour):
 * the texts spam-list action applied when screening passes with AllowRing.
 */
class SmsScreeningCoordinator(
    private val snapshots: RoleSnapshotSource,
    private val configProvider: () -> SmsScreeningConfig,
    private val clockMs: () -> Long,
    private val snapshotTtlMs: Long = DEFAULT_SNAPSHOT_TTL_MS,
    private val budgetMs: Long = ScreeningEvaluator.DEFAULT_BUDGET_MS,
) {

    fun onIncomingSms(sms: IncomingSms, textsListAction: TextsListAction? = null): ScreeningOutcome {
        val start = clockMs()
        val before = snapshots.snapshot(start)

        // Unsupported OS: fail open.
        if (before.sdkInt < ScreeningRoleOptIn.MIN_SDK) return ScreeningOutcome.Allow

        // SMS role not held -> fail open (SMS screening independent from call)
        if (!before.isSmsRoleHeld() || !before.ownComponentEligible) {
            return ScreeningOutcome.NoResponse
        }

        // Stale snapshot: fail open.
        if (start - before.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        val decision = ScreeningRules.decideSms(sms, configProvider(), textsListAction)

        // Revalidate role mid-lookup: fail open NO RESPONSE if lost.
        val afterNow = clockMs()
        val after = snapshots.snapshot(afterNow)

        if (!after.isSmsRoleHeld() || !after.ownComponentEligible) {
            return ScreeningOutcome.NoResponse
        }

        // Stale check after re-fetch.
        if (afterNow - after.takenAtMs > snapshotTtlMs) return ScreeningOutcome.Allow

        // Deadline check.
        if (afterNow - start >= budgetMs) return ScreeningOutcome.Allow

        return when (decision) {
            // Actions such as a tone are for calls; the SMS rules never give one.
            ScreeningDecision.AllowRing, is ScreeningDecision.Apply -> ScreeningOutcome.Allow
            is ScreeningDecision.SilentReject -> ScreeningOutcome.SilentReject(decision.reason)
            is ScreeningDecision.Reject -> ScreeningOutcome.Reject(decision.reason)
            is ScreeningDecision.AllowWarn -> ScreeningOutcome.AllowWithWarn(decision.listName)
            ScreeningDecision.Abandon -> ScreeningOutcome.NoResponse
        }
    }

    companion object {
        const val DEFAULT_SNAPSHOT_TTL_MS: Long = 5_000L
    }
}