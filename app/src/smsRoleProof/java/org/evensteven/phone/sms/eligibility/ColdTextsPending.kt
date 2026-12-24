package org.evensteven.phone.sms.eligibility

import android.content.Context

/**
 * ES-SMS23 cold-arrival convergence (WIP): a first text that arrives while the
 * spam-list load is still running delivers to the inbox immediately; its full
 * screening decision (protections/OTP/allow/list - identical to the warm path)
 * is deferred. On load completion the pending arrival converges exactly once:
 * Warn posts exactly one notice and records the banner row; Move stays silent
 * (relocation itself is an explicit owed marker, never a silent claim);
 * deletion before convergence cancels that message's pending entry only;
 * latest settings govern. Logs carry counts/booleans only - no sender or
 * thread identifiers.
 */
internal object ColdTextsPending {

    internal data class Pending(
        val id: String,
        val complete: org.evensteven.phone.sms.eligibility.IntakeOutcome.Complete,
        val enqueuedAtMs: Long = android.os.SystemClock.elapsedRealtime(),
    )

    @Volatile
    private var queue: List<Pending> = emptyList()

    @Synchronized
    fun enqueue(p: Pending) {
        if (queue.any { it.id == p.id } || claimedInFlight.contains(p.id) || inDeliveryIds.contains(p.id)) return
        queue = queue + p
        inDeliveryIds.add(p.id)
        scheduleWake(p.id)
    }

    private val wakeTokens = java.util.concurrent.ConcurrentHashMap<String, Runnable>()
    private var wakeHandler: android.os.Handler? = null

    private fun scheduleWake(id: String) {
        val appContext = org.evensteven.phone.EvenStevenApp.instance.applicationContext
        if (wakeHandler == null) wakeHandler = android.os.Handler(appContext.mainLooper)
        val token = Runnable {
            kotlin.concurrent.thread(name = "cold-wake") {
                processEntry(appContext, id)
            }
        }
        wakeTokens.put(id, token)
        wakeHandler?.postDelayed(token, COLD_BOUND_MS)
    }

    private fun cancelWake(id: String) {
        val token = wakeTokens.remove(id) ?: return
        wakeHandler?.removeCallbacks(token)
    }

    @Synchronized
    fun hasPendingFor(wireIdentity: String): Boolean =
        queue.any { it.id == wireIdentity } || claimedInFlight.contains(wireIdentity)

    @Synchronized
    fun removeInflight(id: String, token: Long?) {
        if (token == null) return
        if (claimTokens[id] != token) return
        claimedInFlight = claimedInFlight - id
        inDeliveryIds.remove(id)
        claimTokens.remove(id)
    }

    @Synchronized
    fun clearMarkers(id: String, token: Long? = null) {
        if (token != null && claimTokens[id] != token) return
        cancelWake(id)
        queue = queue.filterNot { it.id == id }
        claimedInFlight = claimedInFlight - id
        inDeliveryIds.remove(id)
        claimTokens.remove(id)
    }

    @Synchronized
    fun cancelWhere(match: (String) -> Boolean) {
        val ids = queue.filter { match(it.id) }.map { it.id }
        ids.forEach { clearMarkers(it) }
    }

    @Synchronized
    fun cancelForThread(threadKey: String) {
        val ids = queue.filter { p ->
            val key = org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(
                p.complete.message.key.subscriptionId,
                p.complete.message.key.sender,
            )
            key == threadKey
        }.map { it.id }
        ids.forEach { clearMarkers(it) }
    }

    @Volatile
    private var claimedInFlight: Set<String> = emptySet()

    private val claimTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private var tokenSeq = 0L

    /** Ownership claim: registers a per-claim generation token; single-winner per id. */
    @Synchronized
    fun claimEntry(id: String): Long? {
        val present = queue.any { it.id == id }
        val already = claimedInFlight.contains(id)
        if (present && !already) {
            claimedInFlight = claimedInFlight + id
            inDeliveryIds.add(id)
            tokenSeq++
            claimTokens[id] = tokenSeq
            return tokenSeq
        }
        return null
    }

    /** Current live claim token for [id], null when unclaimed. */
    @Synchronized
    fun currentClaimToken(id: String): Long? = claimTokens[id]

    @Synchronized
    fun cancel(id: String) {
        clearMarkers(id, null)
    }

    @Synchronized
    fun snapshot(): List<Pending> = queue

    @Synchronized
    fun clear() {
        queue = emptyList()
        claimedInFlight = emptySet()
        inDeliveryIds.clear()
        claimTokens.clear()
    }

    private val inDeliveryIds: MutableSet<String> = java.util.Collections.synchronizedSet(mutableSetOf())

    fun setInDelivery(wire: String, inDelivery: Boolean) {
        if (inDelivery) inDeliveryIds.add(wire) else inDeliveryIds.remove(wire)
    }

    fun isInDelivery(wire: String): Boolean = inDeliveryIds.contains(wire)

    fun processEntry(context: Context, entryId: String) {
        val pending = snapshot().filter { it.id == entryId }
        if (pending.isEmpty()) return
        resolvePending(context, pending)
    }

    private const val COLD_BOUND_MS = 30000L

    internal fun targetSimReadyPublic(context: Context, subscriptionId: Int): Boolean {
        val activeOk = runCatching {
            context.getSystemService(android.telephony.SubscriptionManager::class.java)?.activeSubscriptionInfoList.orEmpty()
                .map { it.subscriptionId }.contains(subscriptionId)
        }.getOrDefault(false)
        val bindingOk = runCatching {
            org.evensteven.phone.EvenStevenApp.instance.simRepository.inventory.value.bindings
                .any { it.subscriptionId == subscriptionId }
        }.getOrDefault(false)
        return activeOk && bindingOk
    }

    private fun boundedExpiryPassed(entry: Pending): Boolean =
        android.os.SystemClock.elapsedRealtime() - entry.enqueuedAtMs >= COLD_BOUND_MS

    private fun normalPolicyFallback(context: Context, complete: org.evensteven.phone.sms.eligibility.IntakeOutcome.Complete) {
        val posted = runCatching {
            postCarrierSmsAlertPublic(context, complete)
        }.getOrDefault(false)
        smsRoleLogger.logSafely(
            "COLD_CONVERGE category=bounded_expiry_normal_fallback posted=$posted"
        )
    }

    private fun preConvergeGate(context: Context, entry: Pending, token: Long?): Boolean {
        val targetReady = targetSimReadyPublic(context, entry.complete.message.key.subscriptionId)
        if (!targetReady) {
            smsRoleLogger.logSafely("COLD_CONVERGE category=target_sim_not_ready_defer")
            if (boundedExpiryPassed(entry)) {
                normalPolicyFallback(context, entry.complete)
                clearMarkers(entry.id, token)
            } else {
                releaseClaim(entry.id, token)
            }
            return true
        }
        val copiesReadyAny = org.evensteven.phone.EvenStevenApp.instance.spamLists.lists.value
            .any { org.evensteven.phone.EvenStevenApp.instance.spamLists.listCopyReady(it.id) }
        if (org.evensteven.phone.EvenStevenApp.instance.spamLists.lists.value.isEmpty()) {
            val health = org.evensteven.phone.EvenStevenApp.instance.spamLists.health()
            if (health == org.evensteven.phone.spamlist.SpamListStore.Health.READY) {
                smsRoleLogger.logSafely("COLD_CONVERGE category=ready_empty_immediate_normal")
                normalPolicyFallback(context, entry.complete)
                clearMarkers(entry.id, token)
                return true
            }
            smsRoleLogger.logSafely("COLD_CONVERGE category=stored_not_ready_defer")
            if (boundedExpiryPassed(entry)) {
                normalPolicyFallback(context, entry.complete)
                clearMarkers(entry.id, token)
            } else {
                releaseClaim(entry.id, token)
            }
            return true
        }
        if (!copiesReadyAny) {
            smsRoleLogger.logSafely("COLD_CONVERGE category=all_bound_degraded_bounded_fallback")
            normalPolicyFallback(context, entry.complete)
            clearMarkers(entry.id, token)
            return true
        }
        return false
    }

    @Synchronized
    private fun releaseClaim(id: String, token: Long?) {
        if (token == null || claimTokens[id] != token) return
        claimedInFlight = claimedInFlight - id
        inDeliveryIds.remove(id)
        claimTokens.remove(id)
    }

    fun process(context: Context) {
        resolvePending(context, snapshot())
    }

    private fun resolvePending(context: Context, pending: List<Pending>) {
        if (pending.isEmpty()) return
        var claimedSkipped = 0
        var handledSkipped = 0
        var skippedInDelivery = 0
        var warnPosted = 0
        var normalPostedCount = 0
        var normalOwed = 0
        var relocatedCount = 0
        var moveOwed = 0
        var other = 0
        var terminalCleaned = 0
        for (p in pending) {
            if (isInDelivery(p.id)) {
                skippedInDelivery++
                continue
            }
            val token = claimEntry(p.id)
            if (token == null) {
                claimedSkipped++
                continue
            }
            if (queue.none { it.id == p.id }) {
                terminalCleaned++
                clearMarkers(p.id, token)
                continue
            }
            if (preConvergeGate(context, p, token)) {
                handledSkipped++
                continue
            }
            if (queue.none { it.id == p.id }) {
                terminalCleaned++
                clearMarkers(p.id, token)
                continue
            }
            runCatching {
                val result = coldScreenComplete(context, p.complete)
                if (queue.none { it.id == p.id }) {
                    terminalCleaned++
                    return@runCatching
                }
                val warnListName = result.warnListName
                val blocked = result.outcome is org.evensteven.phone.screening.ScreeningOutcome.Reject ||
                    result.outcome is org.evensteven.phone.screening.ScreeningOutcome.SilentReject
                if (warnListName != null) {
                    val key = org.evensteven.phone.data.CarrierSmsHistoryMapper.carrierThreadKey(
                        p.complete.message.key.subscriptionId,
                        p.complete.message.key.sender,
                    )
                    convergeWarnNotice(
                        context,
                        p.complete.message.key.subscriptionId,
                        p.complete.message.key.sender,
                        warnListName,
                    )
                    org.evensteven.phone.sms.TextsWarnBannerStore.record(
                        context, key, warnListName,
                        org.evensteven.phone.EvenStevenApp.instance.settingsRepository.warnVersion.value,
                    )
                    warnPosted++
                } else if (blocked) {
                    val relocated = runCatching {
                        safeRelocateBlocked(
                            context,
                            p.complete,
                            screeningAuditDecision(result.outcome),
                            screeningAuditReasonName(result.outcome),
                        )
                    }.getOrDefault(false)
                    if (relocated) relocatedCount++ else moveOwed++
                } else {
                    val normalPosted = runCatching {
                        postCarrierSmsAlertPublic(context, p.complete)
                    }.getOrDefault(false)
                    if (normalPosted) normalPostedCount++ else normalOwed++
                    other++
                }
            }.onFailure { failure ->
                smsRoleLogger.logSafely("COLD_CONVERGE category=failed error=${failure.javaClass.simpleName}")
            }
            clearMarkers(p.id, token)
        }
        smsRoleLogger.logSafely(
            "COLD_CONVERGE category=summary warn_posted=$warnPosted normal_posted=$normalPostedCount normal_owed=$normalOwed claimed_skipped=$claimedSkipped skipped_in_delivery=$skippedInDelivery relocated=$relocatedCount move_relocation_owed=$moveOwed other=$other terminal_cleaned=$terminalCleaned"
        )
    }
}
