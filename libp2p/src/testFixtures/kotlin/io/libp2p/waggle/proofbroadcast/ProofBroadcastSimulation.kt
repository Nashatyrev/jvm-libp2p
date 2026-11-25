package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.WaggleScheduler
import io.libp2p.waggle.WaggleTopicChannel
import io.libp2p.waggle.WaggleTopicHandler
import java.util.Random
import java.util.concurrent.TimeUnit

/** How a simulated node behaves. */
enum class SimBehaviour {
    HONEST,

    /** Receives but never sends anything. */
    SILENT,

    /** Runs the protocol, but corrupts the data of every chunk it sends. */
    CORRUPTING,

    /** Announces every chunk of every aggregate it hears of, and serves nothing. */
    LYING
}

/**
 * A network of [ProofBroadcast] nodes on one virtual clock. Each node sends through a single
 * uplink of [uplinkBitsPerSecond], shared round-robin by its links, a message at a time; a
 * message reaches its peer [latencyMillis] after it was sent out, plus a random jitter of up to
 * [jitterMillis]. Downlinks are not limited. Each message costs [framingBytes] on the wire on
 * top of its fields, for the Waggle and transport framing.
 */
class ProofBroadcastSimulation(
    val nodeCount: Int,
    val degree: Int,
    val uplinkBitsPerSecond: Long = 100_000_000,
    val latencyMillis: Long = 25,
    val jitterMillis: Long = 25,
    val framingBytes: Int = 50,
    val config: ProofBroadcastConfig = ProofBroadcastConfig(),
    val behaviour: (Int) -> SimBehaviour = { SimBehaviour.HONEST },
    /** Nodes left out of the initial links, to [connect] later. */
    val unlinked: Set<Int> = emptySet(),
    seed: Long = 1
) {
    val scheduler = VirtualScheduler()
    private val random = Random(seed)

    val nodes: List<Node>
    private val byPeer: Map<PeerId, Node>

    init {
        nodes = (0 until nodeCount).map { Node(it, PeerId.random(), behaviour(it)) }
        byPeer = nodes.associateBy { it.peerId }
        // a ring for connectivity, then random links up to the degree
        val links = mutableSetOf<Pair<Int, Int>>()
        val linked = (0 until nodeCount).filter { it !in unlinked }
        fun link(a: Int, b: Int) {
            if (a != b) links += minOf(a, b) to maxOf(a, b)
        }
        linked.indices.forEach { link(linked[it], linked[(it + 1) % linked.size]) }
        var attempts = 0
        while (links.size < linked.size * degree / 2 && attempts++ < nodeCount * degree * 10) {
            link(linked[random.nextInt(linked.size)], linked[random.nextInt(linked.size)])
        }
        links.forEach { (a, b) -> connect(nodes[a], nodes[b]) }
    }

    /** Links two nodes, as a mutual subscription to the topic would. */
    fun connect(a: Node, b: Node) {
        a.addLink(b)
        b.addLink(a)
    }

    inner class Node(val index: Int, val peerId: PeerId, val behaviour: SimBehaviour) {
        val app = TestProofBroadcastApp().also { it.clock = { scheduler.now } }
        val engine = ProofBroadcast(app, config, Random(random.nextLong()))
        val channel = SimChannel(this)
        val links = mutableMapOf<PeerId, Link>()
        private var attached = false

        /** Bytes received on the wire, framing included. */
        var bytesReceived = 0L
        var bytesSent = 0L
        var messagesReceived = 0L

        private var uplinkBusyUntil = 0L
        private var transmitting = false
        private var nextLink = 0

        val handler: WaggleTopicHandler = when (behaviour) {
            SimBehaviour.LYING -> LyingHandler(this)
            else -> engine
        }

        val neighbours get() = links.keys.map { byPeer.getValue(it) }

        fun addLink(other: Node) {
            if (other.peerId in links) return
            links[other.peerId] = Link(other)
            if (attached) {
                handler.onPeerSubscribed(other.peerId)
                handler.onReceiveStreamOpened(other.peerId)
            }
        }

        fun start() {
            links.keys.forEach { handler.onReceiveStreamOpened(it) }
            if (behaviour != SimBehaviour.LYING) engine.attach(channel)
            attached = true
        }

        fun send(to: PeerId, message: WaggleMessage): Boolean {
            if (behaviour == SimBehaviour.SILENT) return true
            val link = links[to] ?: return false
            val wire = if (behaviour == SimBehaviour.CORRUPTING) corrupt(message) else message
            link.queue += wire
            pump()
            return true
        }

        /** Sends the next queued message, taking the links in turn. */
        private fun pump() {
            if (transmitting) return
            val all = links.values.toList()
            val link = (all.indices).asSequence().map { all[(nextLink + it) % all.size] }.firstOrNull { it.queue.isNotEmpty() } ?: return
            nextLink = (all.indexOf(link) + 1) % all.size
            val message = link.queue.removeFirst()
            val size = message.size + framingBytes
            val duration = size * 8L * 1_000_000_000L / uplinkBitsPerSecond
            transmitting = true
            uplinkBusyUntil = scheduler.now + duration
            bytesSent += size
            scheduler.schedule(duration) {
                transmitting = false
                val jitter = if (jitterMillis > 0) (random.nextDouble() * jitterMillis * 1_000_000).toLong() else 0L
                // keep the stream in order: never arrive before the previous message on the link
                val arrival = maxOf(scheduler.now + TimeUnit.MILLISECONDS.toNanos(latencyMillis) + jitter, link.lastArrival)
                link.lastArrival = arrival
                scheduler.scheduleAt(arrival) { link.to.receive(peerId, message, size) }
                pump()
            }
        }

        fun receive(from: PeerId, message: WaggleMessage, size: Int) {
            bytesReceived += size
            messagesReceived++
            handler.onMessage(from, message)
        }

        fun queued(to: PeerId) = links[to]?.queue?.size ?: 0

        /** Publishes [aggregate] as its aggregator. */
        fun publish(aggregate: TestAggregate) {
            app.completedAt[aggregate.id] = scheduler.now
            engine.publish(aggregate.header, aggregate.chunks)
        }

        fun completedAt(id: AggregateId): Long? = app.completedAt[id]

        override fun toString() = "node-$index($behaviour)"
    }

    inner class Link(val to: Node) {
        val queue = ArrayDeque<WaggleMessage>()
        var lastArrival = 0L
    }

    inner class SimChannel(private val node: Node) : WaggleTopicChannel {
        override val topic: WBytes = Waggle.topicOf("beacon_aggregate_and_proof")
        override val scheduler: WaggleScheduler get() = this@ProofBroadcastSimulation.scheduler
        override fun send(peerId: PeerId, message: WaggleMessage) = node.send(peerId, message)
        override fun queued(peerId: PeerId) = node.queued(peerId)
        override fun subscribedPeers() = node.links.keys.toList()
        override fun unsubscribe() {}
    }

    /** Announces having every chunk of whatever it hears of, and never serves. */
    private inner class LyingHandler(private val node: Node) : WaggleTopicHandler {
        private val announced = mutableSetOf<WBytes>()

        override fun onMessage(peerId: PeerId, message: WaggleMessage) {
            val id = WBytes(message.objectId)
            if (!announced.add(id)) return
            val lie = WaggleMessage(message.objectId, ProofChunkMetadata(have = ProofChunks.ALL_CHUNKS).encode(), null)
            node.links.keys.forEach { node.send(it, lie) }
        }
    }

    private fun corrupt(message: WaggleMessage): WaggleMessage {
        val pieces = message.pieces ?: return message
        val piece = ProofBroadcastWire.decodePiece(pieces)
        val data = piece.chunk.chunk.clone()
        if (data.isNotEmpty()) data[0] = (data[0] + 1).toByte()
        val bad = AggregatePiece(piece.signedHeader, ProofChunk(piece.chunk.index, data, piece.chunk.inclusionProof))
        return WaggleMessage(message.objectId, message.metadata, ProofBroadcastWire.encodePiece(bad))
    }

    fun start() {
        nodes.forEach { it.start() }
        scheduler.runDue()
    }

    val honest get() = nodes.filter { it.behaviour == SimBehaviour.HONEST && it.links.isNotEmpty() }

    /** Runs until every node in [nodes] completed [ids], or [limitMillis] passed. */
    fun runUntilComplete(ids: Collection<AggregateId>, nodes: List<Node> = honest, limitMillis: Long = 30_000): Boolean =
        scheduler.runUntil(TimeUnit.MILLISECONDS.toNanos(limitMillis)) {
            nodes.all { n -> ids.all { n.completedAt(it) != null } }
        }

    /** Runs for [millis] of virtual time. */
    fun runFor(millis: Long) = scheduler.advanceByMillis(millis)

    /** How long after [since] each of [nodes] completed [id], in milliseconds, sorted. */
    fun completionMillis(id: AggregateId, since: Long, nodes: List<Node> = honest): List<Double> =
        nodes.mapNotNull { n -> n.completedAt(id)?.let { (it - since) / 1e6 } }.sorted()
}

fun List<Double>.percentile(p: Double): Double = if (isEmpty()) Double.NaN else this[minOf(size - 1, (p / 100 * size).toInt())]
