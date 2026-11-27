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
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.WaggleTopicChannel
import io.libp2p.waggle.WaggleTopicHandler
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.BitSet
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.nanoseconds
import kotlin.time.Duration.Companion.seconds

/** One whole proof, as its producer releases it. */
class DcPullProof(val index: Int, val producer: SimNodeId, val publishAt: Duration, val data: ByteArray) {
    companion object {
        fun create(index: Int, producer: SimNodeId, publishAt: Duration, proofBytes: Int, seed: Long) =
            DcPullProof(index, producer, publishAt, ByteArray(proofBytes).also { Random(seed * 1_000_003 + index).nextBytes(it) })
    }
}

/**
 * Whole proofs disseminated by announce and pull, as in Kamil Salakhiev's leansim
 * (`announce_pull` in `src/node/subnet_proof_run.rs`), over two application-driven Waggle
 * topics on every node, next to its gossip program and over the same QUIC connections:
 *
 * - a host that holds a proof (its producer at the release, anyone else once the whole proof
 *   arrived) announces it to every peer, and to every peer that subscribes later;
 * - a host that lacks it fetches it from one announcer at a time, the first one first; the
 *   others wait as fallbacks, tried when a fetch is answered "missing", times out
 *   ([requestTimeout], 10 s as in leansim) or the peer leaves;
 * - a host serves every fetch it gets, without limit.
 *
 * Announcements, fetches and "missing" answers travel on a control topic and proofs on a data
 * topic, so that each is its own QUIC stream and control messages need not wait behind proofs
 * already queued on a connection, as leansim's request-response streams need not either.
 *
 * What a node did is kept in thread-safe arrays, counting only what happened from
 * [measureFrom] on, so that warm-up rounds are left out.
 */
class DcAnnouncePull(
    nodeCount: Int,
    val proofs: List<DcPullProof>,
    private val completeAt: Duration,
    private val requestTimeout: Duration = 10.seconds,
    private val seed: Long = 1,
    private val measureFrom: Duration = ZERO
) {
    /** When each node first held each proof, in nanoseconds of simulated time; -1 if never. */
    private val completedAt = AtomicLongArray(nodeCount * proofs.size).also { a -> (0 until a.length()).forEach { a.set(it, -1) } }

    /** Message bytes each node queued for sending: proofs plus control messages, framing aside. */
    val bytesSent = AtomicLongArray(nodeCount)
    val announcementsSent = AtomicLongArray(nodeCount)
    val fetchesSent = AtomicLongArray(nodeCount)
    val fetchesFailed = AtomicLongArray(nodeCount)
    val proofsServed = AtomicLongArray(nodeCount)
    val missingSent = AtomicLongArray(nodeCount)
    val duplicateProofs = AtomicLongArray(nodeCount)
    val sendErrors = AtomicLongArray(nodeCount)

    private val byProducer = proofs.groupBy { it.producer }
    private val proofBytes = proofs.maxOf { it.data.size }

    fun completedAt(node: SimNodeId, proof: Int): Duration? =
        completedAt.get(node * proofs.size + proof).takeIf { it >= 0 }?.nanoseconds

    fun programOf(id: SimNodeId): NodeProgram = Program(id)

    fun describe() = "${proofs.size} whole proofs of $proofBytes B from ${proofs.map { it.producer }.distinct().size} producers, " +
        "announced to every peer and pulled from one announcer at a time (fetch timeout $requestTimeout)"

    private class Pull {
        var active: PeerId? = null
        var timeout: ScheduledFuture<*>? = null
        val untried = ArrayDeque<PeerId>()
        val seen = HashSet<PeerId>()
    }

    private inner class Program(override val simNodeId: SimNodeId) : NodeProgram {
        override val completeFuture = CompletableFuture<Unit>()
        private lateinit var context: SimContext
        private lateinit var waggle: Waggle
        private var control: WaggleTopicChannel? = null
        private var data: WaggleTopicChannel? = null
        private val held = BitSet()
        private val pulls = HashMap<Int, Pull>()

        private fun now(): Long = context.timer.elapsedTime().inWholeNanoseconds
        private fun measuring() = context.timer.elapsedTime() >= measureFrom
        private fun count(array: AtomicLongArray, delta: Long = 1) {
            if (measuring()) array.addAndGet(simNodeId, delta)
        }

        override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> {
            this.context = context
            waggle = Waggle(
                WaggleConfig(maxConnectionQueueLimit = 1_000_000, maxProtobufSize = proofBytes + 1024),
                context.scheduler.toScheduledExecutorService(),
                Random(seed * 7919 + simNodeId),
                context.timer.toCurrentTimeSupplier(),
                ::now
            )
            return listOf(waggle)
        }

        override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> {
            waggle.subscribe(CONTROL_TOPIC, Control()).thenAccept { control = it }
            waggle.subscribe(DATA_TOPIC, Data()).thenAccept { data = it }
            byProducer[simNodeId].orEmpty().forEach { proof ->
                after(proof.publishAt) { waggle.scheduler.execute { hold(proof.index) } }
            }
            after(completeAt) { completeFuture.complete(Unit) }
            return CompletableFuture.completedFuture(Unit)
        }

        private fun after(at: Duration, task: () -> Unit) {
            context.scheduler.executeAfterDelay((at - context.timer.elapsedTime()).coerceAtLeast(ZERO)) {
                try {
                    task()
                } catch (e: Exception) {
                    System.err.println("announce-pull node $simNodeId: $e")
                    e.printStackTrace()
                }
            }
        }

        private fun sendControl(peer: PeerId, kind: Byte, proof: Int) {
            val message = WaggleMessage(idOf(proof), byteArrayOf(kind))
            if (control?.send(peer, message) == true) count(bytesSent, message.size.toLong()) else count(sendErrors)
        }

        private fun hold(proof: Int) {
            if (held[proof]) return
            held.set(proof)
            completedAt.compareAndSet(simNodeId * proofs.size + proof, -1, now())
            pulls.remove(proof)?.timeout?.cancel(false)
            control?.subscribedPeers()?.forEach { peer ->
                sendControl(peer, ANNOUNCE, proof)
                count(announcementsSent)
            }
        }

        private fun next(proof: Int) {
            val pull = pulls[proof] ?: return
            if (held[proof] || pull.active != null) return
            val peer = pull.untried.poll() ?: return
            pull.active = peer
            count(fetchesSent)
            sendControl(peer, FETCH, proof)
            pull.timeout = waggle.scheduler.schedule(requestTimeout.inWholeNanoseconds) { failed(proof, peer) }
        }

        private fun failed(proof: Int, peer: PeerId) {
            val pull = pulls[proof] ?: return
            if (pull.active != peer) return
            count(fetchesFailed)
            pull.active = null
            pull.timeout?.cancel(false)
            next(proof)
        }

        private inner class Control : WaggleTopicHandler {
            override fun onPeerSubscribed(peerId: PeerId) {
                held.stream().forEach { sendControl(peerId, ANNOUNCE, it) }
            }

            override fun onPeerUnsubscribed(peerId: PeerId) {
                pulls.filterValues { it.active == peerId }.keys.toList().forEach { failed(it, peerId) }
            }

            override fun onMessage(peerId: PeerId, message: WaggleMessage) {
                val proof = proofOf(message.objectId) ?: return
                when (message.metadata?.singleOrNull()) {
                    ANNOUNCE -> if (!held[proof]) {
                        val pull = pulls.getOrPut(proof) { Pull() }
                        if (pull.seen.add(peerId)) pull.untried.add(peerId)
                        next(proof)
                    }
                    FETCH -> {
                        val sent = held[proof] && data?.send(peerId, WaggleMessage(idOf(proof), byteArrayOf(PROOF), proofs[proof].data)) == true
                        if (sent) {
                            count(proofsServed)
                            count(bytesSent, proofs[proof].data.size + 5L)
                        } else {
                            count(missingSent)
                            sendControl(peerId, MISSING, proof)
                        }
                    }
                    MISSING -> failed(proof, peerId)
                }
            }
        }

        private inner class Data : WaggleTopicHandler {
            override fun onMessage(peerId: PeerId, message: WaggleMessage) {
                val proof = proofOf(message.objectId) ?: return
                if (message.pieces?.size != proofs[proof].data.size) return
                if (held[proof]) count(duplicateProofs) else hold(proof)
            }
        }

        private fun proofOf(id: ByteArray): Int? =
            if (id.size == 4) ByteBuffer.wrap(id).int.takeIf { it in proofs.indices } else null
    }

    companion object {
        const val CONTROL_TOPIC = "/leanvm/proof-pull/control"
        const val DATA_TOPIC = "/leanvm/proof-pull/data"
        private const val ANNOUNCE: Byte = 1
        private const val FETCH: Byte = 2
        private const val MISSING: Byte = 3
        private const val PROOF: Byte = 4

        private fun idOf(proof: Int): ByteArray = ByteBuffer.allocate(4).putInt(proof).array()
    }
}
