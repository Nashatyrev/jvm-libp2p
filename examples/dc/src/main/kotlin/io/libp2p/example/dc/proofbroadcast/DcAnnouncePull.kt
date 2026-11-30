package io.libp2p.example.dc.proofbroadcast

import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.StrictProtocolBinding
import io.libp2p.protocol.ProtocolHandler
import io.libp2p.protocol.ProtocolMessageHandler
import io.libp2p.quicsim.core.schedule.impl.toCurrentTimeSupplier
import io.libp2p.quicsim.core.schedule.impl.toScheduledExecutorService
import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.sim.NetworkContext
import io.libp2p.quicsim.sim.SimContext
import io.libp2p.quicsim.sim.SimNodeId
import io.libp2p.transport.quic.QuicStream
import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleConfig
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.WaggleTopicChannel
import io.libp2p.waggle.WaggleTopicConfig
import io.libp2p.waggle.WaggleTopicHandler
import io.netty.buffer.ByteBuf
import io.netty.buffer.Unpooled
import io.netty.handler.codec.LengthFieldBasedFrameDecoder
import io.netty.handler.codec.LengthFieldPrepender
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.BitSet
import java.util.Random
import java.util.concurrent.CompletableFuture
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

/** How [DcAnnouncePull] carries its messages. */
enum class DcPullTransport {
    /**
     * Two application-driven Waggle topics: announcements, fetches and "missing" answers on one,
     * proofs on the other, each a long-lived stream per connection and direction.
     */
    WAGGLE,

    /**
     * One libp2p stream per request, as leansim's rust-libp2p `request_response`: the requester
     * opens a stream, negotiates the protocol, writes an announcement or a fetch and reads one
     * answer (an acknowledgement, the proof or "missing"). Answers to several fetches on one
     * connection go out side by side, each on its own stream.
     */
    STREAMS,

    /** Announcements on a Waggle topic, fetches and their answers each on a stream of their own. */
    WAGGLE_ANNOUNCE,

    /** Announcements each on a stream of their own, fetches and proofs on Waggle topics. */
    STREAM_ANNOUNCE,

    /**
     * Announcements, fetches and "missing" answers on a Waggle topic; the server pushes each proof
     * it serves on a stream of its own.
     */
    WAGGLE_CONTROL
}

/**
 * Whole proofs disseminated by announce and pull, as in Kamil Salakhiev's leansim
 * (`announce_pull` in `src/node/subnet_proof_run.rs`), on every node next to its gossip program
 * and over the same QUIC connections:
 *
 * - a host that holds a proof (its producer at the release, anyone else once the whole proof
 *   arrived) announces it to every peer, and to every peer that connects later;
 * - a host that lacks it fetches it from one announcer at a time, the first one first; the
 *   others wait as fallbacks, tried when a fetch is answered "missing", fails, times out
 *   ([requestTimeout], 10 s as in leansim) or the peer leaves;
 * - a host serves every fetch it gets, without limit.
 *
 * [transport] picks how the messages travel; see [DcPullTransport]. With
 * [DcPullTransport.STREAMS], [sequentialServing] makes quiche send the proofs a host serves on one
 * connection one after another (non-incremental stream priority) rather than in turns.
 *
 * What a node did is kept in thread-safe arrays, counting only what happened from
 * [measureFrom] on, so that warm-up rounds are left out.
 */
class DcAnnouncePull(
    nodeCount: Int,
    val proofs: List<DcPullProof>,
    private val completeAt: Duration,
    private val transport: DcPullTransport = DcPullTransport.WAGGLE,
    private val sequentialServing: Boolean = false,
    /**
     * With streams, the RFC 9218 urgency of announcement and fetch streams (both ends), so that
     * they can go ahead of proofs on the same connection; `null` leaves quiche's default (3).
     */
    private val controlUrgency: Int? = null,
    private val requestTimeout: Duration = 10.seconds,
    private val seed: Long = 1,
    private val measureFrom: Duration = ZERO
) {
    /** When each node first held each proof, in nanoseconds of simulated time; -1 if never. */
    private val completedAt = AtomicLongArray(nodeCount * proofs.size).also { a -> (0 until a.length()).forEach { a.set(it, -1) } }

    /** Message bytes each node sent: proofs plus control messages, framing aside. */
    val bytesSent = AtomicLongArray(nodeCount)
    val announcementsSent = AtomicLongArray(nodeCount)
    val fetchesSent = AtomicLongArray(nodeCount)
    val fetchesFailed = AtomicLongArray(nodeCount)
    val proofsServed = AtomicLongArray(nodeCount)
    val missingSent = AtomicLongArray(nodeCount)
    val duplicateProofs = AtomicLongArray(nodeCount)
    val sendErrors = AtomicLongArray(nodeCount)

    /**
     * With [DcPullTransport.STREAMS], per answered request: its kind ([isFetch]), nanoseconds from
     * opening the stream until negotiation was over and the request could be written, and from
     * then until the answer was read.
     */
    class RequestTiming(val isFetch: Boolean, val negotiationNanos: Long, val answerNanos: Long)

    val requestTimings = java.util.concurrent.ConcurrentLinkedQueue<RequestTiming>()

    /**
     * One hop of a proof, measured: [node] got [proof] from [server]. All in nanoseconds of
     * simulated time: when [node] first heard [server] announce it, sent the fetch that succeeded,
     * when [server] read that fetch, and when the whole proof had arrived. When [server] itself got
     * the proof is [completedAt].
     */
    class Hop(
        val node: SimNodeId,
        val proof: Int,
        val server: SimNodeId,
        val announcedAt: Long,
        val fetchSentAt: Long,
        val fetchReadAt: Long,
        val receivedAt: Long
    )

    /** Every hop from [measureFrom] on. */
    val hops = java.util.concurrent.ConcurrentLinkedQueue<Hop>()

    /** Which node each peer id belongs to. */
    private val nodeOfPeer = java.util.concurrent.ConcurrentHashMap<PeerId, SimNodeId>()

    /** When a server read a fetch: key (server, requester, proof). */
    private val fetchReadAt = java.util.concurrent.ConcurrentHashMap<Triple<Int, Int, Int>, Long>()

    private val byProducer = proofs.groupBy { it.producer }
    private val proofBytes = proofs.maxOf { it.data.size }

    fun completedAt(node: SimNodeId, proof: Int): Duration? =
        completedAt.get(node * proofs.size + proof).takeIf { it >= 0 }?.nanoseconds

    fun programOf(id: SimNodeId): NodeProgram = Program(id)

    fun describe() = "${proofs.size} whole proofs of $proofBytes B from ${proofs.map { it.producer }.distinct().size} producers, " +
        "announced to every peer and pulled from one announcer at a time (fetch timeout $requestTimeout), " +
        when (transport) {
            DcPullTransport.WAGGLE -> "over Waggle topics"
            DcPullTransport.STREAMS -> "one libp2p stream per request" + if (sequentialServing) ", proofs served one after another" else ""
            DcPullTransport.WAGGLE_ANNOUNCE -> "announcements on a Waggle topic, a stream per fetch" + if (sequentialServing) ", proofs served one after another" else ""
            DcPullTransport.STREAM_ANNOUNCE -> "a stream per announcement, fetches and proofs on Waggle topics"
            DcPullTransport.WAGGLE_CONTROL ->
                "announcements and fetches on a Waggle topic, each proof pushed on a stream of its own" +
                    if (sequentialServing) ", one after another" else ""
        } + when (controlUrgency) {
            null -> ""
            else -> ", control at urgency $controlUrgency"
        }

    private class Pull {
        var active: PeerId? = null
        var activeSince = 0L
        val announcedAt = HashMap<PeerId, Long>()
        var attempt = 0
        val untried = ArrayDeque<PeerId>()
        val seen = HashSet<PeerId>()
    }

    private inner class Program(override val simNodeId: SimNodeId) : NodeProgram {
        override val completeFuture = CompletableFuture<Unit>()
        private lateinit var context: SimContext
        private lateinit var wire: Wire
        private val held = BitSet()
        private val pulls = HashMap<Int, Pull>()

        private fun now(): Long = context.timer.elapsedTime().inWholeNanoseconds
        private fun measuring() = context.timer.elapsedTime() >= measureFrom
        private fun count(array: AtomicLongArray, delta: Long = 1) {
            if (measuring()) array.addAndGet(simNodeId, delta)
        }

        override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> {
            this.context = context
            wire = when (transport) {
                DcPullTransport.WAGGLE -> WaggleWire()
                DcPullTransport.STREAMS -> StreamWire()
                DcPullTransport.WAGGLE_ANNOUNCE -> SplitWire(announceVia = WaggleWire(), fetchVia = StreamWire())
                DcPullTransport.STREAM_ANNOUNCE -> SplitWire(announceVia = StreamWire(), fetchVia = WaggleWire())
                DcPullTransport.WAGGLE_CONTROL -> WaggleWire(pushVia = StreamWire().also { it.reportsPeers = false })
            }
            return wire.bindings
        }

        override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> {
            nodeOfPeer[networkContext.myHost.peerId] = simNodeId
            wire.start(networkContext)
            byProducer[simNodeId].orEmpty().forEach { proof -> after(proof.publishAt) { hold(proof.index) } }
            after(completeAt) { completeFuture.complete(Unit) }
            return CompletableFuture.completedFuture(Unit)
        }

        private fun after(at: Duration, task: () -> Unit) {
            context.scheduler.executeAfterDelay((at - context.timer.elapsedTime()).coerceAtLeast(ZERO)) { wire.execute { guarded(task) } }
        }

        private fun guarded(task: () -> Unit) {
            try {
                task()
            } catch (e: Exception) {
                System.err.println("announce-pull node $simNodeId: $e")
                e.printStackTrace()
            }
        }

        // ------------------------------------------------------------ the protocol

        private fun hold(proof: Int) {
            if (held[proof]) return
            held.set(proof)
            completedAt.compareAndSet(simNodeId * proofs.size + proof, -1, now())
            pulls.remove(proof)
            wire.peers().forEach { announce(it, proof) }
        }

        private fun announce(peer: PeerId, proof: Int) {
            count(announcementsSent)
            count(bytesSent, CONTROL_BYTES)
            wire.announce(peer, proof)
        }

        private fun next(proof: Int) {
            val pull = pulls[proof] ?: return
            if (held[proof] || pull.active != null) return
            val peer = pull.untried.poll() ?: return
            pull.active = peer
            pull.activeSince = now()
            val attempt = ++pull.attempt
            count(fetchesSent)
            count(bytesSent, CONTROL_BYTES)
            wire.fetch(peer, proof)
            after(context.timer.elapsedTime() + requestTimeout) {
                if (pulls[proof]?.attempt == attempt) failed(proof, peer)
            }
        }

        fun failed(proof: Int, peer: PeerId) {
            val pull = pulls[proof] ?: return
            if (pull.active != peer) return
            count(fetchesFailed)
            pull.active = null
            next(proof)
        }

        fun onPeerConnected(peer: PeerId) {
            held.stream().forEach { announce(peer, it) }
        }

        fun onPeerGone(peer: PeerId) {
            pulls.filterValues { it.active == peer }.keys.toList().forEach { failed(it, peer) }
        }

        fun onAnnounce(peer: PeerId, proof: Int) {
            if (held[proof]) return
            val pull = pulls.getOrPut(proof) { Pull() }
            if (pull.seen.add(peer)) {
                pull.untried.add(peer)
                pull.announcedAt[peer] = now()
            }
            next(proof)
        }

        /** The proof to answer a fetch from [peer] with, or `null` for "missing". */
        fun onFetch(peer: PeerId, proof: Int): ByteArray? =
            if (held[proof]) {
                nodeOfPeer[peer]?.let { if (measuring()) fetchReadAt[Triple(simNodeId, it, proof)] = now() }
                count(proofsServed)
                count(bytesSent, proofs[proof].data.size + CONTROL_BYTES)
                proofs[proof].data
            } else {
                count(missingSent)
                count(bytesSent, CONTROL_BYTES)
                null
            }

        fun onProof(peer: PeerId, proof: Int, size: Int) {
            if (size != proofs[proof].data.size) return
            if (held[proof]) {
                count(duplicateProofs)
                return
            }
            val pull = pulls[proof]
            val server = nodeOfPeer[peer]
            if (measuring() && pull != null && pull.active == peer && server != null) {
                hops += Hop(
                    simNodeId,
                    proof,
                    server,
                    pull.announcedAt[peer] ?: -1,
                    pull.activeSince,
                    fetchReadAt.remove(Triple(server, simNodeId, proof)) ?: -1,
                    now()
                )
            }
            hold(proof)
        }

        fun proofOf(id: Int): Int? = id.takeIf { it in proofs.indices }

        // ------------------------------------------------------------ transports

        private abstract inner class Wire {
            abstract val binding: ProtocolBinding<*>
            open val bindings: List<ProtocolBinding<*>> get() = listOf(binding)
            abstract fun start(networkContext: NetworkContext)
            abstract fun peers(): List<PeerId>
            abstract fun announce(peer: PeerId, proof: Int)
            abstract fun fetch(peer: PeerId, proof: Int)

            /** Whether peers arriving and leaving on this wire are passed on; one wire of a [SplitWire] keeps quiet. */
            var reportsPeers = true

            /** Runs [task] where the transport may be called from. */
            open fun execute(task: () -> Unit) = task()

            fun peerConnected(peer: PeerId) {
                if (reportsPeers) onPeerConnected(peer)
            }

            fun peerGone(peer: PeerId) {
                if (reportsPeers) onPeerGone(peer)
            }
        }

        /** Announcements over one wire, fetches over the other; each answers what it receives. */
        private inner class SplitWire(private val announceVia: Wire, private val fetchVia: Wire) : Wire() {
            override val binding get() = announceVia.binding
            override val bindings get() = announceVia.bindings + fetchVia.bindings

            init {
                fetchVia.reportsPeers = false
            }

            override fun start(networkContext: NetworkContext) {
                announceVia.start(networkContext)
                fetchVia.start(networkContext)
            }

            override fun peers() = announceVia.peers()
            override fun announce(peer: PeerId, proof: Int) = announceVia.announce(peer, proof)
            override fun fetch(peer: PeerId, proof: Int) = fetchVia.fetch(peer, proof)
            override fun execute(task: () -> Unit) = (if (announceVia is WaggleWire) announceVia else fetchVia).execute(task)
        }

        /** Waggle topics; with [pushVia], the proofs it serves go out over that wire's streams instead of the data topic. */
        private inner class WaggleWire(private val pushVia: StreamWire? = null) : Wire() {
            private val waggle = Waggle(
                WaggleConfig(
                    maxConnectionQueueLimit = 1_000_000,
                    maxProtobufSize = proofBytes + 1024,
                    topicConfigs = controlUrgency?.let { mapOf(Waggle.topicOf(CONTROL_TOPIC) to WaggleTopicConfig(sendUrgency = it)) }.orEmpty()
                ),
                context.scheduler.toScheduledExecutorService(),
                Random(seed * 7919 + simNodeId),
                context.timer.toCurrentTimeSupplier(),
                ::now
            )
            private var control: WaggleTopicChannel? = null
            private var data: WaggleTopicChannel? = null
            override val binding = waggle
            override val bindings get() = listOf(waggle) + pushVia?.bindings.orEmpty()

            override fun start(networkContext: NetworkContext) {
                waggle.subscribe(CONTROL_TOPIC, Control()).thenAccept { control = it }
                waggle.subscribe(DATA_TOPIC, Data()).thenAccept { data = it }
                pushVia?.start(networkContext)
            }

            private fun sendProof(peer: PeerId, proof: Int): Boolean =
                pushVia?.push(peer, proof) ?: (data?.send(peer, WaggleMessage(idOf(proof), byteArrayOf(PROOF), proofs[proof].data)) == true)

            override fun execute(task: () -> Unit) = waggle.scheduler.execute(task)
            override fun peers() = control?.subscribedPeers().orEmpty()
            override fun announce(peer: PeerId, proof: Int) = sendControl(peer, ANNOUNCE, proof)
            override fun fetch(peer: PeerId, proof: Int) = sendControl(peer, FETCH, proof)

            private fun sendControl(peer: PeerId, kind: Byte, proof: Int) {
                if (control?.send(peer, WaggleMessage(idOf(proof), byteArrayOf(kind))) != true) count(sendErrors)
            }

            private fun proofOf(id: ByteArray): Int? = if (id.size == 4) proofOf(ByteBuffer.wrap(id).int) else null

            private inner class Control : WaggleTopicHandler {
                override fun onPeerSubscribed(peerId: PeerId) = peerConnected(peerId)
                override fun onPeerUnsubscribed(peerId: PeerId) = peerGone(peerId)

                override fun onMessage(peerId: PeerId, message: WaggleMessage) {
                    val proof = proofOf(message.objectId) ?: return
                    when (message.metadata?.singleOrNull()) {
                        ANNOUNCE -> onAnnounce(peerId, proof)
                        FETCH -> {
                            // answered "missing" unless the proof can go out
                            if (held[proof] && sendProof(peerId, proof)) {
                                onFetch(peerId, proof)
                            } else {
                                count(missingSent)
                                count(bytesSent, CONTROL_BYTES)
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
                    onProof(peerId, proof, message.pieces?.size ?: -1)
                }
            }
        }

        private inner class StreamWire : Wire() {
            /** The connection to each peer the requests go over. */
            private val connections = LinkedHashMap<PeerId, Connection>()
            private val protocol = RequestProtocol()
            override val binding = object : StrictProtocolBinding<Requester>(STREAM_PROTOCOL, protocol) {}

            override fun start(networkContext: NetworkContext) {
                val host = networkContext.myHost
                host.addConnectionHandler(ConnectionHandler { connection -> guarded { connected(connection) } })
                host.network.connections.forEach { connected(it) }
            }

            private fun connected(connection: Connection) {
                val peer = connection.secureSession().remoteId
                if (connections.putIfAbsent(peer, connection) != null) return
                connection.closeFuture().thenAccept {
                    guarded {
                        if (connections[peer] === connection) {
                            connections.remove(peer)
                            peerGone(peer)
                        }
                    }
                }
                peerConnected(peer)
            }

            override fun peers() = connections.keys.toList()

            override fun announce(peer: PeerId, proof: Int) = request(peer, ANNOUNCE, proof)

            override fun fetch(peer: PeerId, proof: Int) = request(peer, FETCH, proof)

            private fun request(peer: PeerId, kind: Byte, proof: Int) {
                val connection = connections[peer]
                if (connection == null) {
                    requestFailed(peer, kind, proof)
                    return
                }
                val openedAt = now()
                connection.muxerSession().createStream(binding).controller
                    .thenAccept { requester -> guarded { requester.send(kind, proof, openedAt) { requestFailed(peer, kind, proof) } } }
                    .exceptionally {
                        guarded { requestFailed(peer, kind, proof) }
                        null
                    }
            }

            /** Opens a stream to [peer] and writes [proof] on it, unasked; `false` if there is no connection. */
            fun push(peer: PeerId, proof: Int): Boolean {
                val connection = connections[peer] ?: return false
                connection.muxerSession().createStream(binding).controller
                    .thenAccept { requester -> guarded { requester.push(proof) } }
                    .exceptionally {
                        guarded { count(sendErrors) }
                        null
                    }
                return true
            }

            private fun requestFailed(peer: PeerId, kind: Byte, proof: Int) {
                count(sendErrors)
                if (kind == FETCH) failed(proof, peer)
            }

            fun frame(kind: Byte, proof: Int, data: ByteArray? = null): ByteBuf {
                val header = Unpooled.buffer(5).writeByte(kind.toInt()).writeInt(proof)
                return if (data == null) header else Unpooled.wrappedBuffer(header, Unpooled.wrappedBuffer(data))
            }

            /** The requesting end of a stream: one request, one answer. */
            inner class Requester(private val stream: Stream) : ProtocolMessageHandler<ByteBuf> {
                /** Completes once negotiation is over and a write reaches the peer's handler. */
                val active = CompletableFuture<Requester>()
                private var onFailure: (() -> Unit)? = null
                private var answered = false
                private var kind: Byte = 0
                private var openedAt = 0L
                private var sentAt = 0L

                override fun onActivated(stream: Stream) {
                    active.complete(this)
                }

                fun send(kind: Byte, proof: Int, openedAt: Long, onFailure: () -> Unit) {
                    this.onFailure = onFailure
                    this.kind = kind
                    this.openedAt = openedAt
                    sentAt = now()
                    controlUrgency?.let { (stream as? QuicStream)?.setPriority(it, incremental = true) }
                    stream.writeAndFlush(frame(kind, proof))
                }

                /**
                 * Writes [proof]; the receiver closes the stream once it has read it. Ending the
                 * stream here would drop what QUIC had not yet taken of the proof.
                 */
                fun push(proof: Int) {
                    answered = true
                    if (sequentialServing) (stream as? QuicStream)?.setPriority(DEFAULT_URGENCY, incremental = false)
                    stream.writeAndFlush(frame(PROOF, proof, proofs[proof].data))
                }

                override fun onMessage(stream: Stream, msg: ByteBuf) = guarded {
                    answered = true
                    if (measuring()) requestTimings += RequestTiming(this.kind == FETCH, sentAt - openedAt, now() - sentAt)
                    val kind = msg.readByte()
                    val proof = proofOf(msg.readInt())
                    stream.close()
                    if (proof == null) return@guarded
                    when (kind) {
                        PROOF -> onProof(stream.remotePeerId(), proof, msg.readableBytes())
                        MISSING -> failed(proof, stream.remotePeerId())
                    }
                }

                override fun onClosed(stream: Stream) = guarded {
                    active.completeExceptionally(IllegalStateException("stream closed before it was active"))
                    if (!answered) onFailure?.invoke()
                }
            }

            /** The answering end of a stream. */
            inner class Responder : ProtocolMessageHandler<ByteBuf> {
                override fun onMessage(stream: Stream, msg: ByteBuf) = guarded {
                    val kind = msg.readByte()
                    val proof = proofOf(msg.readInt()) ?: return@guarded
                    val answer = when (kind) {
                        // pushed after a fetch on another wire: nothing to answer
                        PROOF -> {
                            onProof(stream.remotePeerId(), proof, msg.readableBytes())
                            stream.close()
                            return@guarded
                        }
                        ANNOUNCE -> {
                            controlUrgency?.let { (stream as? QuicStream)?.setPriority(it, incremental = true) }
                            onAnnounce(stream.remotePeerId(), proof)
                            count(bytesSent, CONTROL_BYTES)
                            frame(ACK, proof)
                        }
                        FETCH -> onFetch(stream.remotePeerId(), proof)?.let {
                            if (sequentialServing) (stream as? QuicStream)?.setPriority(DEFAULT_URGENCY, incremental = false)
                            frame(PROOF, proof, it)
                        } ?: run {
                            controlUrgency?.let { (stream as? QuicStream)?.setPriority(it, incremental = true) }
                            frame(MISSING, proof)
                        }
                        else -> return@guarded
                    }
                    // the requester closes the stream once it has read the answer
                    stream.writeAndFlush(answer)
                }
            }

            inner class RequestProtocol : ProtocolHandler<Requester>(Long.MAX_VALUE, Long.MAX_VALUE) {
                override fun initProtocolStream(stream: Stream) {
                    stream.pushHandler(LengthFieldBasedFrameDecoder(proofBytes + 1024, 0, 4, 0, 4))
                    stream.pushHandler(LengthFieldPrepender(4))
                }

                override fun onStartInitiator(stream: Stream): CompletableFuture<Requester> {
                    val requester = Requester(stream)
                    stream.pushHandler(requester)
                    return requester.active
                }

                override fun onStartResponder(stream: Stream): CompletableFuture<Requester> {
                    stream.pushHandler(Responder())
                    return CompletableFuture.completedFuture(Requester(stream))
                }
            }
        }
    }

    companion object {
        const val CONTROL_TOPIC = "/leanvm/proof-pull/control"
        const val DATA_TOPIC = "/leanvm/proof-pull/data"
        const val STREAM_PROTOCOL = "/leanvm/proof-pull/1"

        /** An announcement, a fetch or an answer without a proof: kind and proof index. */
        private const val CONTROL_BYTES = 5L
        private const val ANNOUNCE: Byte = 1
        private const val FETCH: Byte = 2
        private const val MISSING: Byte = 3
        private const val PROOF: Byte = 4
        private const val ACK: Byte = 5

        /** RFC 9218's default urgency. */
        private const val DEFAULT_URGENCY = 3

        private fun idOf(proof: Int): ByteArray = ByteBuffer.allocate(4).putInt(proof).array()
    }
}
