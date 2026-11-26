package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import java.time.Duration
import java.util.concurrent.CompletableFuture

/**
 * Dissemination parameters of the EIP draft, with the values recommended there and used by the
 * Lighthouse implementation. They are not part of consensus.
 *
 * @param pushPeers the number of peers each valid chunk is pushed to (`PUSH_PEERS`)
 * @param pushPhase how long after the first chunk of an aggregate arrived its chunks are pushed
 *   (`PUSH_PHASE`); later ones are only announced and served. Does not apply to the aggregator
 * @param maxPushShare how many times its even share of the pushes of an aggregate a peer gets at
 *   most, so that publishing does not push every chunk to the same few peers (Lighthouse)
 * @param announceInterval the longest a valid chunk waits to be announced, so that one
 *   announcement covers several chunks (`ANNOUNCE_INTERVAL`)
 * @param maxRequestsPerPeer the requests outstanding with a peer per aggregate (`MAX_REQUESTS_PER_PEER`)
 * @param requestDelay how long after tracking starts chunks are first requested (`REQUEST_DELAY`)
 * @param requestTimeout when a requested chunk is requested again (`REQUEST_TIMEOUT`), plus
 *   [requestTimeoutPerByte] for every byte of a chunk (`REQUEST_TIMEOUT_PER_BYTE`)
 * @param requestRetryDelay when to try again to request from a peer whose queue was full (Lighthouse)
 * @param maxPendingPieces the pieces of an aggregate kept while its header is checked (Lighthouse)
 * @param headerVerificationTimeout when to give up on a header that was not checked (Lighthouse)
 * @param cleanUpInterval how often aggregates out of their tracking window are dropped
 * @param cacheEncodedPieces keep each chunk's encoded pieces, with and without the header, for
 *   the next peer it is sent to (Lighthouse does); `false` encodes on every send, which a
 *   simulator of thousands of nodes needs to keep its memory in check
 * @param alignAnnouncements announce every aggregate on one shared [announceInterval] clock
 *   rather than one per aggregate, so that the announcements of several aggregates leave together
 * @param requestLeastBusyPeer among the peers a chunk can be requested from, prefer those with the
 *   fewest requests outstanding over all aggregates, so that peers that serve fast get more of them
 * @param maxQueuedForChunks when set, a chunk is served or pushed to a peer only while fewer
 *   messages than this wait in the send queue to that peer: a request that cannot be served
 *   right away is ignored, as the requester will ask another peer once it times out
 * @param maxQueuedForAnnouncements when set, chunks are announced to a peer only while fewer
 *   messages than this wait in the send queue to that peer; held back announcements are tried
 *   again at the next [announceInterval]. A node whose uplink is busy thus stops drawing requests
 */
data class ProofBroadcastConfig(
    val pushPeers: Int = 2,
    val pushPhase: Duration = Duration.ofMillis(250),
    val maxPushShare: Int = 2,
    val announceInterval: Duration = Duration.ofMillis(50),
    val maxRequestsPerPeer: Int = 1,
    val requestDelay: Duration = Duration.ofMillis(100),
    val requestTimeout: Duration = Duration.ofMillis(500),
    val requestTimeoutPerByte: Duration = Duration.ofNanos(16_000),
    val requestRetryDelay: Duration = Duration.ofMillis(100),
    val maxPendingPieces: Int = ProofChunks.TOTAL_PROOF_CHUNKS,
    val headerVerificationTimeout: Duration = Duration.ofSeconds(2),
    val cleanUpInterval: Duration = Duration.ofSeconds(1),
    val cacheEncodedPieces: Boolean = true,
    val alignAnnouncements: Boolean = false,
    val requestLeastBusyPeer: Boolean = false,
    val maxQueuedForChunks: Int? = null,
    val maxQueuedForAnnouncements: Int? = null
)

/** The outcome of the checks of a header. */
enum class HeaderVerdict {
    /** The header passed: its chunks are kept and disseminated. */
    VALID,

    /** The header failed a check: its sender is penalized. */
    INVALID,

    /** The header could not be checked or is not to be considered: its sender is not penalized. */
    IGNORED
}

/** The outcome of the checks of a complete aggregate. */
enum class AggregateOutcome {
    /** The aggregate passed every check. */
    VALID,

    /** The proof is invalid: its chunks are no longer disseminated. Peers are not penalized. */
    INVALID
}

/**
 * What the dissemination needs from the consensus client. Called on the event thread; the
 * futures may complete on any thread.
 */
interface ProofBroadcastApplication {

    /** Whether aggregates of [slot] are in their tracking window: not from the future, nor too old. */
    fun isTrackedSlot(slot: Long): Boolean

    /**
     * Whether [aggregatorIndex] is an aggregator of a committee of [slot].
     *
     * @return `null` when this cannot be told, as when syncing: the message is ignored
     */
    fun isAggregator(slot: Long, aggregatorIndex: Long): Boolean?

    /**
     * The checks of the `beacon_aggregate_and_proof` gossip validation that need no proof:
     * the committee, the aggregator and its signature over the header.
     */
    fun verifyHeader(header: SignedAggregateHeader): CompletableFuture<HeaderVerdict>

    /** Checks and imports a complete aggregate, as gossip validation did with the proof. */
    fun onAggregate(header: SignedAggregateHeader, proof: ByteArray): CompletableFuture<AggregateOutcome>

    /** Whether the valid aggregate of [valid] makes the one of [other] of no use. */
    fun covers(valid: AggregateHeader, other: AggregateHeader): Boolean = valid.covers(other)

    /** [peerId] misbehaved; the reason is the Lighthouse metric label without the `waggle_` prefix. */
    fun onPeerPenalized(peerId: PeerId, reason: String) {}
}
