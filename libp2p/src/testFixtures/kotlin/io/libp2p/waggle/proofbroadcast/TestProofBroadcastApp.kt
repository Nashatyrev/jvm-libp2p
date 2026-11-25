package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import java.util.concurrent.CompletableFuture

/**
 * A [ProofBroadcastApplication] for tests: headers are checked with
 * [TestAggregates.verifySignature], every aggregator is eligible and every slot tracked unless
 * set otherwise, and what the engine reports is recorded.
 */
open class TestProofBroadcastApp : ProofBroadcastApplication {

    var trackedSlots: LongRange = Long.MIN_VALUE..Long.MAX_VALUE
    var aggregators: ((Long, Long) -> Boolean?) = { _, _ -> true }

    /** When `false`, header checks wait in [pendingHeaders] until completed by the test. */
    var verifyHeadersAtOnce = true
    val pendingHeaders = mutableListOf<Pair<SignedAggregateHeader, CompletableFuture<HeaderVerdict>>>()
    val verifiedHeaders = mutableListOf<SignedAggregateHeader>()

    /** The outcome of the checks of complete aggregates. */
    var aggregateOutcome: (SignedAggregateHeader, ByteArray) -> AggregateOutcome = { _, _ -> AggregateOutcome.VALID }
    val aggregates = mutableListOf<Pair<SignedAggregateHeader, ByteArray>>()

    /** When each aggregate was handed over, by the clock of the engine's scheduler. */
    val completedAt = mutableMapOf<AggregateId, Long>()
    var clock: () -> Long = { 0L }

    val penalties = mutableListOf<Pair<PeerId, String>>()

    override fun isTrackedSlot(slot: Long) = slot in trackedSlots

    override fun isAggregator(slot: Long, aggregatorIndex: Long) = aggregators(slot, aggregatorIndex)

    override fun verifyHeader(header: SignedAggregateHeader): CompletableFuture<HeaderVerdict> {
        verifiedHeaders += header
        val verdict = CompletableFuture<HeaderVerdict>()
        if (verifyHeadersAtOnce) {
            verdict.complete(verdictOf(header))
        } else {
            pendingHeaders += header to verdict
        }
        return verdict
    }

    fun verdictOf(header: SignedAggregateHeader) =
        if (TestAggregates.verifySignature(header)) HeaderVerdict.VALID else HeaderVerdict.INVALID

    /** Completes the header checks the test held back, with their real verdicts. */
    fun completePendingHeaders() {
        val pending = pendingHeaders.toList()
        pendingHeaders.clear()
        pending.forEach { (header, verdict) -> verdict.complete(verdictOf(header)) }
    }

    override fun onAggregate(header: SignedAggregateHeader, proof: ByteArray): CompletableFuture<AggregateOutcome> {
        aggregates += header to proof
        completedAt[header.message.id] = clock()
        return CompletableFuture.completedFuture(aggregateOutcome(header, proof))
    }

    override fun onPeerPenalized(peerId: PeerId, reason: String) {
        penalties += peerId to reason
    }
}
