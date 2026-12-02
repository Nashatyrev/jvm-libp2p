package io.libp2p.example.dc.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.example.dc.DcNodeProgram
import io.libp2p.example.dc.DcSlotMessage
import io.libp2p.example.dc.DcSlotMessageDelivery
import io.libp2p.example.dc.DcSlotMessageSchedule
import io.libp2p.example.dc.DcSlotMessageType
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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO
import kotlin.time.Duration.Companion.seconds

/**
 * Slot messages of [types] (votes, aggregates) carried by announce and pull over Waggle topics
 * instead of gossip, on every node next to its gossip program: the protocol of [DcAnnouncePull]
 * with `WAGGLE` transport, for many small messages on subnets rather than a few whole proofs.
 *
 * - A node that holds a message (its publisher at the scheduled time, anyone else once it arrived)
 *   announces it to every peer interested in it: subscribed to its subnet, or every peer for a
 *   global message. A node only fetches the messages it is interested in.
 * - A node that lacks a message fetches it from one announcer at a time, the first one first;
 *   later announcers wait as fallbacks, tried when a fetch is answered "missing" or times out
 *   ([fetchTimeout]). A node serves every fetch it gets.
 * - Announcements, fetches and "missing" answers to one peer that fall due in the same event-loop
 *   task go out as one message listing every id, as a node publishes its validators' votes at once.
 *   With a non-zero [announceInterval], announcements wait for the node's next tick of that clock
 *   (Woof's `ANNOUNCE_INTERVAL` is 50 ms). A node does not announce a message to the peers that
 *   announced it to this node.
 *
 * Publications and deliveries go into the gossip program's recorders, and the bytes into its
 * [io.libp2p.example.dc.GossipByteCounter]'s slot profile (control as control), so the run's
 * report covers these types as if gossip had carried them. Run it with the types in
 * [io.libp2p.example.dc.DcRunConfig.externalTypes] and [programOf] as
 * [io.libp2p.example.dc.DcRunConfig.companionOf].
 */
class DcSlotAnnouncePull(
    nodeCount: Int,
    private val types: Set<DcSlotMessageType>,
    schedules: List<DcSlotMessageSchedule>,
    /** Whether node [node] wants [message]: subscribed to its subnet, or any node for a global one. */
    private val interested: (SimNodeId, DcSlotMessage) -> Boolean,
    private val completeAt: Duration,
    private val fetchTimeout: Duration = 10.seconds,
    private val announceInterval: Duration = ZERO,
    private val seed: Long = 1
) {
    private class Item(val index: Int, val message: DcSlotMessage, val schedule: DcSlotMessageSchedule) {
        val publishAt get() = schedule.timeOf(message)
        val size get() = schedule.config.sizeBytes
    }

    private val items: List<Item> = schedules.filter { it.config.type in types }
        .flatMap { schedule -> schedule.messages.map { schedule to it } }
        .mapIndexed { i, (schedule, message) -> Item(i, message, schedule) }
    private val byPublisher = items.groupBy { it.message.publisherNodeId }
    private val maxSize = items.maxOfOrNull { it.size } ?: 0

    /** One shared zero-filled body per size: the content of a message does not matter, only its length. */
    private val bodies = items.map { it.size }.distinct().associateWith { ByteArray(it) }

    /** Which node each peer id belongs to; every node registers itself when it starts. */
    private val nodeOfPeer = ConcurrentHashMap<PeerId, SimNodeId>()

    val announcementsSent = AtomicLongArray(nodeCount)
    val fetchesSent = AtomicLongArray(nodeCount)
    val fetchesFailed = AtomicLongArray(nodeCount)
    val served = AtomicLongArray(nodeCount)
    val missingSent = AtomicLongArray(nodeCount)
    val duplicates = AtomicLongArray(nodeCount)
    val controlBytesSent = AtomicLongArray(nodeCount)
    val sendErrors = AtomicLongArray(nodeCount)

    fun describe() = "${items.size} messages of ${items.map { it.message.type }.distinct()} by announce and pull over Waggle topics " +
        "(fetch timeout $fetchTimeout, announcements " +
        (if (announceInterval == ZERO) "batched per event-loop task" else "every $announceInterval") + ")"

    fun programOf(dc: DcNodeProgram): NodeProgram = Program(dc)

    private class Pull {
        var active: PeerId? = null
        var attempt = 0
        val untried = ArrayDeque<PeerId>()

        /** Every peer that announced it: they hold it, so they are not told about it again. */
        val announcers = ArrayList<PeerId>(4)
    }

    private inner class Program(private val dc: DcNodeProgram) : NodeProgram {
        override val simNodeId: SimNodeId get() = dc.simNodeId
        override val completeFuture = CompletableFuture<Unit>()
        private lateinit var context: SimContext
        private lateinit var waggle: Waggle
        private var control: WaggleTopicChannel? = null
        private var data: WaggleTopicChannel? = null
        private val peers = LinkedHashSet<PeerId>()
        private val held = BitSet()
        private val pulls = HashMap<Int, Pull>()
        private val pendingAnnounce = HashMap<PeerId, MutableList<Int>>()
        private val pendingFetch = HashMap<PeerId, MutableList<Int>>()
        private val pendingMissing = HashMap<PeerId, MutableList<Int>>()
        private var flushScheduled = false
        private var nextObjectId = 0

        private fun now(): Duration = context.timer.elapsedTime()
        private fun interested(peer: PeerId, item: Item): Boolean =
            nodeOfPeer[peer]?.let { interested(it, item.message) } == true

        override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> {
            this.context = context
            waggle = Waggle(
                WaggleConfig(maxConnectionQueueLimit = 1_000_000, maxProtobufSize = maxOf(maxSize, MAX_IDS * 4) + 1024),
                context.scheduler.toScheduledExecutorService(),
                Random(seed * 7919 + simNodeId),
                context.timer.toCurrentTimeSupplier(),
                { context.timer.elapsedTime().inWholeNanoseconds }
            )
            return listOf(waggle)
        }

        override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> {
            nodeOfPeer[networkContext.myHost.peerId] = simNodeId
            waggle.subscribe(CONTROL_TOPIC, Control()).thenAccept { control = it }
            waggle.subscribe(DATA_TOPIC, Data()).thenAccept { data = it }
            byPublisher[simNodeId].orEmpty().groupBy { it.publishAt }.forEach { (at, mine) ->
                after(at) {
                    mine.forEach { item ->
                        dc.messageRecorders.getValue(item.message.type).recordPublished(item.message, now())
                        hold(item)
                    }
                }
            }
            if (announceInterval > ZERO) tick()
            after(completeAt) { completeFuture.complete(Unit) }
            return CompletableFuture.completedFuture(Unit)
        }

        private fun tick() {
            after(now() + announceInterval) {
                flushAnnouncements()
                tick()
            }
        }

        private fun after(at: Duration, task: () -> Unit) {
            context.scheduler.executeAfterDelay((at - now()).coerceAtLeast(ZERO)) { waggle.scheduler.execute { guarded(task) } }
        }

        private fun guarded(task: () -> Unit) {
            try {
                task()
            } catch (e: Exception) {
                System.err.println("slot announce-pull node $simNodeId: $e")
                e.printStackTrace()
            }
        }

        // ------------------------------------------------------------ the protocol

        private fun hold(item: Item) {
            if (held[item.index]) return
            held.set(item.index)
            val announcers = pulls.remove(item.index)?.announcers.orEmpty()
            peers.forEach { if (it !in announcers && interested(it, item)) queue(pendingAnnounce, it, item.index) }
        }

        private fun next(index: Int) {
            val pull = pulls[index] ?: return
            if (held[index] || pull.active != null) return
            val peer = pull.untried.poll() ?: return
            pull.active = peer
            val attempt = ++pull.attempt
            fetchesSent.incrementAndGet(simNodeId)
            queue(pendingFetch, peer, index)
            after(now() + fetchTimeout) {
                if (pulls[index]?.attempt == attempt) failed(index, peer)
            }
        }

        private fun failed(index: Int, peer: PeerId) {
            val pull = pulls[index] ?: return
            if (pull.active != peer) return
            fetchesFailed.incrementAndGet(simNodeId)
            pull.active = null
            next(index)
        }

        private fun onAnnounce(peer: PeerId, index: Int) {
            if (held[index]) return
            val item = items[index]
            if (!interested(simNodeId, item.message)) return
            pulls.getOrPut(index) { Pull() }.also {
                it.untried.add(peer)
                it.announcers.add(peer)
            }
            next(index)
        }

        private fun onFetch(peer: PeerId, index: Int) {
            val item = items[index]
            if (held[index] && data?.send(peer, WaggleMessage(idOf(index), null, bodies.getValue(item.size))) == true) {
                served.incrementAndGet(simNodeId)
                dc.gossipByteCounter.countExternalWritten(item.message.type, (item.size + DATA_OVERHEAD).toLong())
            } else {
                queue(pendingMissing, peer, index)
            }
        }

        private fun onData(peer: PeerId, index: Int, size: Int) {
            val item = items[index]
            if (size != item.size) return
            val first = !held[index]
            dc.gossipByteCounter.countExternalRead(item.message.type, (size + DATA_OVERHEAD).toLong(), first)
            if (!first) {
                duplicates.incrementAndGet(simNodeId)
                return
            }
            if (interested(simNodeId, item.message) && item.message.publisherNodeId != simNodeId) {
                dc.messageRecorders.getValue(item.message.type).recordDelivered(
                    DcSlotMessageDelivery(item.message.id, item.message.slotIndex, simNodeId, now() - item.publishAt)
                )
            }
            hold(item)
        }

        // ------------------------------------------------------------ batching

        private fun queue(pending: HashMap<PeerId, MutableList<Int>>, peer: PeerId, index: Int) {
            pending.getOrPut(peer) { ArrayList() } += index
            if (pending === pendingAnnounce && announceInterval > ZERO) return
            if (!flushScheduled) {
                flushScheduled = true
                waggle.scheduler.execute { guarded { flush() } }
            }
        }

        private fun flush() {
            flushScheduled = false
            if (announceInterval == ZERO) flushAnnouncements()
            drain(pendingFetch, FETCH)
            drain(pendingMissing, MISSING)
        }

        private fun flushAnnouncements() = drain(pendingAnnounce, ANNOUNCE)

        private fun drain(pending: HashMap<PeerId, MutableList<Int>>, kind: Byte) {
            if (pending.isEmpty()) return
            val batches = pending.toList()
            pending.clear()
            for ((peer, ids) in batches) ids.chunked(MAX_IDS).forEach { send(peer, kind, it) }
        }

        private fun send(peer: PeerId, kind: Byte, ids: List<Int>) {
            val body = ByteBuffer.allocate(ids.size * 4).also { b -> ids.forEach { b.putInt(it) } }.array()
            val message = WaggleMessage(ByteBuffer.allocate(4).putInt(nextObjectId++).array(), byteArrayOf(kind), body)
            val counter = when (kind) {
                ANNOUNCE -> announcementsSent
                MISSING -> missingSent
                else -> null
            }
            counter?.addAndGet(simNodeId, ids.size.toLong())
            if (control?.send(peer, message) == true) {
                controlBytesSent.addAndGet(simNodeId, message.size + CONTROL_OVERHEAD)
                dc.gossipByteCounter.countExternalWritten(null, message.size + CONTROL_OVERHEAD)
            } else {
                sendErrors.incrementAndGet(simNodeId)
                if (kind == FETCH) ids.forEach { failed(it, peer) }
            }
        }

        private inner class Control : WaggleTopicHandler {
            override fun onPeerSubscribed(peerId: PeerId) {
                if (!peers.add(peerId)) return
                held.stream().forEach { if (interested(peerId, items[it])) queue(pendingAnnounce, peerId, it) }
            }

            override fun onPeerUnsubscribed(peerId: PeerId) {
                peers.remove(peerId)
                pulls.filterValues { it.active == peerId }.keys.toList().forEach { failed(it, peerId) }
            }

            override fun onMessage(peerId: PeerId, message: WaggleMessage) = guarded {
                dc.gossipByteCounter.countExternalRead(null, message.size + CONTROL_OVERHEAD, false)
                val kind = message.metadata?.singleOrNull() ?: return@guarded
                val body = ByteBuffer.wrap(message.pieces ?: return@guarded)
                while (body.remaining() >= 4) {
                    val index = body.int.takeIf { it in items.indices } ?: continue
                    when (kind) {
                        ANNOUNCE -> onAnnounce(peerId, index)
                        FETCH -> onFetch(peerId, index)
                        MISSING -> failed(index, peerId)
                    }
                }
            }
        }

        private inner class Data : WaggleTopicHandler {
            override fun onMessage(peerId: PeerId, message: WaggleMessage) = guarded {
                if (message.objectId.size != 4) return@guarded
                val index = ByteBuffer.wrap(message.objectId).int.takeIf { it in items.indices } ?: return@guarded
                onData(peerId, index, message.pieces?.size ?: -1)
            }
        }
    }

    companion object {
        const val CONTROL_TOPIC = "/dc/slot-pull/control"
        const val DATA_TOPIC = "/dc/slot-pull/data"

        /** Ids per announcement, fetch or "missing" message. */
        private const val MAX_IDS = 4096

        /** Rough protobuf framing of a Waggle message on top of its fields. */
        private const val CONTROL_OVERHEAD = 8L
        private const val DATA_OVERHEAD = 12

        private const val ANNOUNCE: Byte = 1
        private const val FETCH: Byte = 2
        private const val MISSING: Byte = 3

        private fun idOf(index: Int): ByteArray = ByteBuffer.allocate(4).putInt(index).array()
    }
}
