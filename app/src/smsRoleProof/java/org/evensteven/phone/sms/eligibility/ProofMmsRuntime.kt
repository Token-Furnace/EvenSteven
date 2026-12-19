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
 * No UI surface consumes [registry] yet; Messages rendering of
 * `MmsThreadSummary`/`displayStateOf` is the following slice, gated
 * on the #471 proof packaging and device-sim coordination.
 */
internal object ProofMmsRuntime {

    val controller: MmsTransferController by lazy {
        MmsTransferController(
            fetcher = FakeMmsContentFetcher(fallback = MmsFetchResult.Failed),
            maxPartBytes = PROOF_MAX_PART_BYTES,
            maxMessageBytes = PROOF_MAX_MESSAGE_BYTES,
        )
    }

    val adapter: FakeMmsProviderAdapter by lazy { FakeMmsProviderAdapter(controller) }

    val registry: MmsThreadRegistry by lazy { MmsThreadRegistry(controller) }

    /**
     * Attempt one parsed delivery. Returns true when a record was
     * registered (descriptor carried sender + subscription); false
     * for legacy descriptors, which register nothing.
     */
    fun deliver(descriptor: InboundMmsDescriptor): Boolean =
        adapter.onDescriptor(descriptor) != null

    private const val PROOF_MAX_PART_BYTES = 1_000_000L
    private const val PROOF_MAX_MESSAGE_BYTES = 5_000_000L
}
