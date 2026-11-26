package io.libp2p.example.dc.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.quicsim.core.schedule.impl.toCurrentTimeSupplier
import io.libp2p.quicsim.core.schedule.impl.toScheduledExecutorService
import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.sim.NetworkContext
import io.libp2p.quicsim.sim.SimContext
import io.libp2p.quicsim.sim.SimNodeId
import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleConfig
import io.libp2p.waggle.proofbroadcast.AggregateHeader
import io.libp2p.waggle.proofbroadcast.AggregateOutcome
import io.libp2p.waggle.proofbroadcast.HeaderVerdict
import io.libp2p.waggle.proofbroadcast.ProofBroadcast
import io.libp2p.waggle.proofbroadcast.ProofBroadcastApplication
import io.libp2p.waggle.proofbroadcast.ProofBroadcastConfig
import io.libp2p.waggle.proofbroadcast.ProofBroadcastWire
import io.libp2p.waggle.proofbroadcast.ProofChunk
import io.libp2p.waggle.proofbroadcast.ProofChunks
import io.libp2p.waggle.proofbroadcast.SignedAggregateHeader
import java.util.BitSet
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.nanoseconds

/**
 * One aggregate of a committee, as its producer publishes it.
 *
 * @param index the aggregate's position in [DcProofBroadcast.aggregates]
 * @param copy which of its committee's producers made it
 */
class DcProofAggregate(
    val index: Int,
    val committee: Int,
    val copy: Int,
    val producer: SimNodeId,
    val publishAt: Duration,
    val header: SignedAggregateHeader,
    val chunks: List<ProofChunk>
) {
    val proofBytes get() = chunks.sumOf { it.chunk.size }

    companion object {
        private const val COMMITTEE_SIZE = 2048

        /**
         * A random, incompressible proof of [proofBytes] and its header. The copies of a committee
         * have disjoint attesters, so that none covers another: like the proofs of Kamil
         * Salakhiev's leansim runs, every one of them is meant to reach every host.
         */
        fun create(
            index: Int,
            committee: Int,
            copy: Int,
            copies: Int,
            producer: SimNodeId,
            publishAt: Duration,
            slot: Long,
            proofBytes: Int,
            seed: Long
        ): DcProofAggregate {
            val proof = ByteArray(proofBytes).also { Random(seed * 1_000_003 + index).nextBytes(it) }
            val (chunks, root) = ProofChunks.build(proof)
            val share = COMMITTEE_SIZE / copies
            val attesters = BitSet().also { it.set(copy * share, (copy + 1) * share) }
            val data = ByteArray(AggregateHeader.ATTESTATION_DATA_SIZE) { (committee * 31 + it).toByte() }
            val message = AggregateHeader(index.toLong(), slot, committee.toLong(), data, COMMITTEE_SIZE, attesters, root)
            val signature = ByteArray(SignedAggregateHeader.XMSS_SIGNATURE_SIZE).also { Random(index.toLong()).nextBytes(it) }
            return DcProofAggregate(index, committee, copy, producer, publishAt, SignedAggregateHeader(message, signature), chunks)
        }
    }
}

/**
 * Aggregates disseminated with the leanVM proof broadcast EIP draft ([ProofBroadcast]) over an
 * application-driven Waggle topic, on every node next to its gossip program and over the same
 * QUIC connections. Pass [programOf] as the dc run's companion program.
 *
 * Signatures are not checked: [headerVerification] stands for their cost. Every aggregate is
 * valid. What a node received and sent is kept in thread-safe arrays, as nodes run on several
 * simulator threads: what it did from [measureFrom] until [completeAt], so that warm-up rounds
 * before [measureFrom] are left out.
 */
class DcProofBroadcast(
    private val nodeCount: Int,
    val aggregates: List<DcProofAggregate>,
    private val completeAt: Duration,
    private val config: ProofBroadcastConfig = ProofBroadcastConfig(),
    private val headerVerification: Duration = ZERO,
    private val seed: Long = 1,
    private val queueLimit: Int = WaggleConfig().maxConnectionQueueLimit,
    private val measureFrom: Duration = ZERO
) {
    /** When each node first held each aggregate, in nanoseconds of simulated time; -1 if never. */
    private val completedAt = AtomicLongArray(nodeCount * aggregates.size).also { a -> (0 until a.length()).forEach { a.set(it, -1) } }

    /** Bytes of metadata and pieces each node queued for sending, framing aside. */
    val bytesSent = AtomicLongArray(nodeCount)
    val headersSent = AtomicLongArray(nodeCount)
    val headersReceived = AtomicLongArray(nodeCount)
    val chunksPushed = AtomicLongArray(nodeCount)
    val chunksServed = AtomicLongArray(nodeCount)
    val requestsSent = AtomicLongArray(nodeCount)
    val requestsRetried = AtomicLongArray(nodeCount)
    val announcementsSent = AtomicLongArray(nodeCount)
    val sendErrors = AtomicLongArray(nodeCount)
    val validChunks = AtomicLongArray(nodeCount)
    val duplicateChunks = AtomicLongArray(nodeCount)
    val penalties = AtomicLongArray(nodeCount)

    /** Each recorded counter and how it is read off the engine's stats. */
    private val counters: List<Pair<AtomicLongArray, (ProofBroadcast.Stats) -> Long>> = listOf(
        bytesSent to { it.bytesSent },
        headersSent to { it.headersSent },
        headersReceived to { it.headersReceived },
        chunksPushed to { it.chunksPushed },
        chunksServed to { it.chunksServed },
        requestsSent to { it.requestsSent },
        requestsRetried to { it.requestsRetried },
        announcementsSent to { it.announcementsSent },
        sendErrors to { it.sendErrors },
        validChunks to { it.chunksReceived["valid"] ?: 0 },
        duplicateChunks to { it.chunksReceived["duplicate"] ?: 0 },
        penalties to { it.penalties.values.sum() }
    )

    private val byRoot = aggregates.associateBy { it.header.message.root }
    private val byProducer = aggregates.groupBy { it.producer }

    fun completedAt(node: SimNodeId, aggregate: Int): Duration? =
        completedAt.get(node * aggregates.size + aggregate).takeIf { it >= 0 }?.nanoseconds

    fun programOf(id: SimNodeId): NodeProgram = Program(id)

    private inner class Program(override val simNodeId: SimNodeId) : NodeProgram {
        override val completeFuture = CompletableFuture<Unit>()
        private lateinit var context: SimContext
        private lateinit var waggle: Waggle
        private var engine: ProofBroadcast? = null

        private fun now(): Long = context.timer.elapsedTime().inWholeNanoseconds

        override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> {
            this.context = context
            waggle = Waggle(
                WaggleConfig(maxConnectionQueueLimit = queueLimit, maxProtobufSize = ProofBroadcastWire.MAX_MESSAGE_SIZE),
                context.scheduler.toScheduledExecutorService(),
                Random(seed * 7919 + simNodeId),
                context.timer.toCurrentTimeSupplier(),
                ::now
            )
            return listOf(waggle)
        }

        override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> {
            ProofBroadcast.subscribe(waggle, TOPIC, App(), config, Random(seed * 104_729 + simNodeId))
                .thenAccept { engine = it }
                .exceptionally {
                    System.err.println("proof broadcast node $simNodeId: subscribe failed: $it")
                    null
                }
            byProducer[simNodeId].orEmpty().forEach { aggregate ->
                after(aggregate.publishAt) {
                    record(aggregate.index)
                    engine?.publish(aggregate.header, aggregate.chunks)
                        ?: System.err.println("proof broadcast node $simNodeId: not subscribed at publish time")
                }
            }
            var baseline = LongArray(counters.size)
            if (measureFrom > ZERO) {
                after(measureFrom) { engine?.stats?.let { s -> baseline = LongArray(counters.size) { counters[it].second(s) } } }
            }
            after(completeAt) {
                engine?.stats?.let { s ->
                    counters.forEachIndexed { k, (array, read) -> array.set(simNodeId, read(s) - baseline[k]) }
                }
                completeFuture.complete(Unit)
            }
            return CompletableFuture.completedFuture(Unit)
        }

        private fun after(at: Duration, task: () -> Unit) {
            context.scheduler.executeAfterDelay((at - context.timer.elapsedTime()).coerceAtLeast(ZERO)) {
                try {
                    task()
                } catch (e: Exception) {
                    System.err.println("proof broadcast node $simNodeId: $e")
                    e.printStackTrace()
                }
            }
        }

        private fun record(aggregate: Int) {
            completedAt.compareAndSet(simNodeId * aggregates.size + aggregate, -1, now())
        }

        private inner class App : ProofBroadcastApplication {
            override fun isTrackedSlot(slot: Long) = true
            override fun isAggregator(slot: Long, aggregatorIndex: Long) = true

            override fun verifyHeader(header: SignedAggregateHeader): CompletableFuture<HeaderVerdict> {
                if (headerVerification == ZERO) return CompletableFuture.completedFuture(HeaderVerdict.VALID)
                val verdict = CompletableFuture<HeaderVerdict>()
                waggle.scheduler.schedule(headerVerification.inWholeNanoseconds) { verdict.complete(HeaderVerdict.VALID) }
                return verdict
            }

            override fun onAggregate(header: SignedAggregateHeader, proof: ByteArray): CompletableFuture<AggregateOutcome> {
                byRoot[header.message.root]?.let { record(it.index) }
                return CompletableFuture.completedFuture(AggregateOutcome.VALID)
            }

            override fun onPeerPenalized(peerId: PeerId, reason: String) {
                System.err.println("proof broadcast node $simNodeId penalized $peerId: $reason")
            }
        }
    }

    fun describe() = "${aggregates.size} aggregates of ${aggregates.first().proofBytes} B in ${ProofChunks.TOTAL_PROOF_CHUNKS} chunks " +
        "from ${aggregates.map { it.producer }.distinct().size} producers; push ${config.pushPeers} peers for ${config.pushPhase.toMillis()} ms, " +
        "announce every ${config.announceInterval.toMillis()} ms, requests from ${config.requestDelay.toMillis()} ms, " +
        "header check $headerVerification" +
        (if (config.alignAnnouncements) ", aligned announcements" else "") +
        ", at most $queueLimit messages queued per connection"

    companion object {
        const val TOPIC = "/eth2/00000000/beacon_aggregate_and_proof/ssz_snappy"
    }
}
