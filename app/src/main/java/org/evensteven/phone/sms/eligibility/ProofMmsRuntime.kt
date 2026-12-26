package org.evensteven.phone.sms.eligibility

import org.evensteven.smsprovider.FakeMmsContentFetcher
import org.evensteven.smsprovider.FakeMmsProviderAdapter
import org.evensteven.smsprovider.InboundMmsDescriptor
import org.evensteven.smsprovider.MmsFetchResult
import org.evensteven.smsprovider.MmsThreadRegistry
import org.evensteven.smsprovider.MmsTransferController

/**
 * Proof-flavor MMS runtime holder (issue #42 Slice B).
 *
 * Owns the app-process [MmsTransferController] the eligibility
 * receiver delivers into, so registration/thread state survives
 * across broadcasts within the process. The fetcher is fail-closed
 * (`Failed`): a bare WAP-push intent carries no parts to fetch, and
 * until a real content fetcher lands any download attempt must fail
 * categorically rather than fabricate bytes. Byte caps are proof
 * placeholders — the platform adapter owns the real carrier/device
 * limits when it exists (see `MmsLimits` KDoc in feature-api).
 *
 * Messages rendering of `MmsThreadSummary`/`displayStateOf` consumes
 * [registry] through the proof [CarrierSmsHistorySupport] seam only:
 * stub conversations from [registry.threads] and card records from
 * [registry.thread] per thread key. Still in-memory/proof-only: no
 * persistence, no provider rows feed the cards, and a process death
 * loses every record (residual, see FINDINGS #42 wiring).
 */
internal object ProofMmsRuntime {

    val controller: MmsTransferController by lazy {
        MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = PROOF_MAX_PART_BYTES,
            maxMessageBytes = PROOF_MAX_MESSAGE_BYTES,
            log = smsRoleLogger,
        )
    }

    val adapter: FakeMmsProviderAdapter by lazy { FakeMmsProviderAdapter(controller) }

    val registry: MmsThreadRegistry by lazy { MmsThreadRegistry(controller) }

    private val version = java.util.concurrent.atomic.AtomicInteger(0)

    /** Bump the registry/content version; surfaces re-read state on it. */
    internal fun bumpVersion() {
        version.incrementAndGet()
    }

    /** Current version; zero until the first registered delivery. */
    val versionValue: Int get() = version.get()

    /**
     * Attempt one parsed delivery. Returns true when a record was
     * registered (descriptor carried sender + subscription); false
     * for legacy descriptors, which register nothing. A registration
     * (including a duplicate delivery returning the existing record)
     * bumps [versionValue] so open card hosts re-sync.
     */
    fun deliver(descriptor: InboundMmsDescriptor): Boolean {
        val registered = adapter.onDescriptor(descriptor) != null
        if (registered) bumpVersion()
        return registered
    }

    /** Drops every record of one card thread (issue #1014). False when the thread is unknown or a record stayed. */
    fun forgetThread(threadKey: String): Boolean {
        val thread = registry.thread(threadKey) ?: return false
        thread.messages.forEach { controller.forget(it.message.subscriptionId, it.message.transactionId) }
        bumpVersion()
        return registry.thread(threadKey) == null
    }

    /** Drops the cards of these (subscription, transaction id) pairs; most have none. False when one stayed. */
    fun forgetMessages(messages: Set<Pair<Int, String>>): Boolean {
        val dropped = messages.count { (sub, transaction) -> controller.forget(sub, transaction) }
        if (dropped > 0) bumpVersion()
        return messages.none { (sub, transaction) -> controller.record(sub, transaction) != null }
    }

    private const val PROOF_MAX_PART_BYTES = 1_000_000L
    private const val PROOF_MAX_MESSAGE_BYTES = 5_000_000L
}
