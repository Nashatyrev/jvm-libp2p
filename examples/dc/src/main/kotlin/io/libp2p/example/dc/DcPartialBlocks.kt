package io.libp2p.example.dc

import com.google.protobuf.ByteString
import io.libp2p.core.PeerId
import io.libp2p.pubsub.Topic
import io.libp2p.pubsub.gossip.Gossip
import io.libp2p.pubsub.gossip.GossipRouter
import io.libp2p.pubsub.gossip.PartialMessagesHandler
import io.libp2p.pubsub.gossip.PublishAction
import io.libp2p.pubsub.gossip.PublishActionsFn
import io.libp2p.quicsim.sim.SimNodeId
import pubsub.pb.Rpc
import java.nio.ByteBuffer
import java.util.BitSet
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * A block whose attestations travel as parts of a gossipsub partial message.
 *
 * The *skeleton* is the block with every attestation replaced by its hash tree root: it hashes to
 * the same block root, so the proposer's signature covers it, and it verifies every part.
 */
data class DcPartialBlockConfig(
    val attestations: Int,
    val attestationBytes: Int,
    /** Everything in the block but the attestations, the proposer's signature included. */
    val baseBytes: Int = 6 * 1024,
    /**
     * Every node already holds every attestation of the block, from the attestation topic: it
     * completes the block from the skeleton alone and announces all parts as available.
     */
    val attestationsKnown: Boolean = false,
    /**
     * Parts a node may have asked of the peer that sent it the skeleton first, whether or not that
     * peer holds them yet; the peer sends each on arrival. Such requests follow the skeleton's own
     * path, so they form a tree and cannot wait on each other in a circle.
     */
    val openWindow: Int = Int.MAX_VALUE,
    /**
     * The first so many peers a skeleton came from are all asked for every missing part, held or not,
     * and a part's requests are withdrawn once it arrives from one of them. 1: every part is asked of
     * one peer. More: up to that many copies of a part, but no single slow path holds the block up.
     */
    val sources: Int = 1,
    /** Parts a node may have asked of any other peer, only out of those the peer announced. */
    val peerWindow: Int = 64,
    /** A peer that delivers nothing for this long loses its requests to peers announcing the parts. */
    val requestTimeout: Duration = 500.milliseconds,
    /** Newly received parts are announced at most this often. */
    val announceDelay: Duration = 20.milliseconds
) {
    init {
        require(attestations in 1 until MAX_PARTS) { "attestations must be in 1 until $MAX_PARTS, got $attestations" }
        require(openWindow > 0 && peerWindow > 0 && sources > 0) { "windows and sources must be > 0" }
    }

    val skeletonBytes: Int get() = baseBytes + attestations * ROOT_BYTES
    val fullBlockBytes: Int get() = baseBytes + attestations * attestationBytes

    companion object {
        const val ROOT_BYTES: Int = 32
        const val MAX_PARTS: Int = 4096
    }
}

/** What the nodes of a run share: the config, the published skeletons and the counters. */
class DcPartialBlocks(val config: DcPartialBlockConfig, nodeCount: Int, private val warmupSlots: Int) {
    private val skeletons = ConcurrentHashMap<Int, ByteArray>()
    val part = Random(1).nextBytes(config.attestationBytes)

    /** Counted over measured slots only, per node. */
    val skeletonsReceived = AtomicLongArray(nodeCount)
    val partsReceived = AtomicLongArray(nodeCount)
    val duplicateParts = AtomicLongArray(nodeCount)
    val metadataReceived = AtomicLongArray(nodeCount)
    val metadataBytesReceived = AtomicLongArray(nodeCount)
    val requestsMoved = AtomicLongArray(nodeCount)

    /** Arrival of a skeleton: node, then time after publication. Measured slots only. */
    val skeletonArrivals = ConcurrentLinkedQueue<Pair<SimNodeId, Duration>>()

    fun isMeasured(slotIndex: Int): Boolean = slotIndex >= warmupSlots

    fun storeSkeleton(messageId: Int, bytes: ByteArray) {
        require(bytes.size == config.skeletonBytes)
        skeletons[messageId] = bytes
    }

    fun skeletonOf(messageId: Int): ByteArray = skeletons.getValue(messageId)
}

/**
 * Wire format:
 *  - group id: `[version 0][block root, 32 B]`, the root starting with the message id;
 *  - `partialMessage`: `[i32 skeleton length][skeleton][bitlist of the parts present][parts]`;
 *  - `partsMetadata`: `[available bitlist][requests bitlist]`, a later one replacing an earlier one,
 *    as in the Fulu partial data columns.
 */
object DcPartialBlockCodec {
    private const val GROUP_ID_BYTES = 33

    fun groupId(messageId: Int): ByteArray =
        ByteBuffer.allocate(GROUP_ID_BYTES).put(0).putInt(messageId).array()

    fun messageIdOf(groupId: ByteString): Int? =
        if (groupId.size() != GROUP_ID_BYTES) null else groupId.substring(1, 5).asReadOnlyByteBuffer().int

    private fun bitBytes(parts: Int) = (parts + 7) / 8

    private fun ByteBuffer.putBits(bits: BitSet, parts: Int): ByteBuffer = put(bits.toByteArray().copyOf(bitBytes(parts)))

    fun encodeMessage(skeleton: ByteArray?, present: BitSet, part: ByteArray, parts: Int): ByteArray {
        val skeletonLength = skeleton?.size ?: 0
        val count = present.cardinality()
        val buffer = ByteBuffer.allocate(4 + skeletonLength + bitBytes(parts) + count * part.size)
        buffer.putInt(skeletonLength)
        skeleton?.let { buffer.put(it) }
        buffer.putBits(present, parts)
        repeat(count) { buffer.put(part) }
        return buffer.array()
    }

    /** The skeleton (or null) and which parts are present; the parts themselves are filler. */
    fun decodeMessage(data: ByteString, parts: Int): Pair<ByteString?, BitSet> {
        val skeletonLength = data.substring(0, 4).asReadOnlyByteBuffer().int
        val bitsAt = 4 + skeletonLength
        val skeleton = if (skeletonLength == 0) null else data.substring(4, bitsAt)
        return skeleton to BitSet.valueOf(data.substring(bitsAt, bitsAt + bitBytes(parts)).toByteArray())
    }

    fun encodeMetadata(available: BitSet, requests: BitSet, parts: Int): ByteArray =
        ByteBuffer.allocate(2 * bitBytes(parts)).putBits(available, parts).putBits(requests, parts).array()

    fun decodeMetadata(data: ByteString, parts: Int): Pair<BitSet, BitSet> {
        val bytes = data.toByteArray()
        val n = bitBytes(parts)
        return BitSet.valueOf(bytes.copyOfRange(0, n)) to BitSet.valueOf(bytes.copyOfRange(n, 2 * n))
    }
}

/**
 * One node's side of block dissemination over the partial-messages extension.
 *
 *  1. The skeleton is pushed to every mesh peer that has not sent this node anything about the block
 *     yet, and relayed at once, before any attestation is there. Attestations are never pushed.
 *  2. A node asks each missing part of a peer that announced it, or else of the peer the skeleton came
 *     from first, which sends the part as soon as it has it itself; and, with
 *     [DcPartialBlockConfig.sources] above 1, of the next peers the skeleton came from too.
 *  3. A node announces the parts it holds to the mesh peers still missing some.
 *
 * All state lives on the router's event thread: callbacks run there, and so do the lambdas given to
 * [Gossip.publishPartial].
 */
class DcPartialBlockNode(
    private val shared: DcPartialBlocks,
    private val simNodeId: SimNodeId,
    private val topic: Topic,
    private val router: () -> GossipRouter,
    private val gossip: () -> Gossip,
    private val now: () -> Duration,
    private val random: Random,
    private val schedule: (Duration, () -> Unit) -> Unit,
    /** Called when the block is complete: skeleton and every attestation. */
    private val onDelivered: (DcMessageHeader) -> Unit
) : PartialMessagesHandler<Unit> {
    private val config = shared.config
    private val parts = config.attestations

    private class PeerView {
        /** It sent us something about the block, or we sent it the skeleton. */
        var hasSkeleton = false
        var available = BitSet()

        /** Parts it asked for and has not been sent. */
        var wants = BitSet()
        val sent = BitSet()

        /** Parts this node currently asks of it, and when that last made progress. */
        val asked = BitSet()
        var progressAt = Duration.ZERO
        var lastMetadata: Pair<BitSet, BitSet>? = null

        /** One of the further peers asked for everything; see [DcPartialBlockConfig.sources]. */
        var extraSource = false
        var askedAll = false
    }

    private inner class Group(val messageId: Int, val header: DcMessageHeader, val source: PeerId?) {
        val have = BitSet(parts)
        val peers = HashMap<PeerId, PeerView>()
        val measured = shared.isMeasured(header.slotIndex)
        var announceScheduled = false
        var extraSources = 0
        val complete get() = have.cardinality() == parts
        fun peer(id: PeerId) = peers.getOrPut(id) { PeerView() }
    }

    private val groups = HashMap<Int, Group>()

    /** Publishes this node's own block; its skeleton must already be in [shared]. */
    fun publish(messageId: Int, header: DcMessageHeader) {
        act(messageId) {
            val group = Group(messageId, header, null).also { groups[messageId] = it }
            group.have.set(0, parts)
            pushSkeleton(group)
        }
    }

    override fun onIncomingRpc(from: PeerId, peerStates: Map<PeerId, Unit>, rpc: Rpc.PartialMessagesExtension) {
        if (rpc.topicID != topic) return
        val messageId = DcPartialBlockCodec.messageIdOf(rpc.groupID) ?: return
        val message = if (rpc.hasPartialMessage()) DcPartialBlockCodec.decodeMessage(rpc.partialMessage, parts) else null
        val skeleton = message?.first
        val isNew = messageId !in groups
        if (isNew) {
            // Without the skeleton nothing else about the block can be checked.
            val header = skeleton?.let { DcMessagePayload.decode(it.substring(0, DcMessagePayload.HEADER_BYTES).toByteArray()) } ?: return
            val group = Group(messageId, header, from).also { groups[messageId] = it }
            if (group.measured) shared.skeletonArrivals += simNodeId to now() - header.publishedAt
            if (config.attestationsKnown) group.have.set(0, parts)
        }
        val group = groups.getValue(messageId)
        val peer = group.peer(from)
        peer.hasSkeleton = true
        val wasComplete = group.complete && !isNew
        if (skeleton != null) group.count(shared.skeletonsReceived, 1)

        val fresh = BitSet(parts)
        message?.second?.takeIf { !it.isEmpty }?.let { present ->
            peer.available.or(present)
            peer.progressAt = now()
            fresh.or(present)
            fresh.andNot(group.have)
            group.count(shared.partsReceived, present.cardinality())
            group.count(shared.duplicateParts, present.cardinality() - fresh.cardinality())
            group.have.or(fresh)
            group.peers.values.forEach { it.asked.andNot(present) }
        }
        if (rpc.hasPartsMetadata()) {
            val (available, requests) = DcPartialBlockCodec.decodeMetadata(rpc.partsMetadata, parts)
            peer.available.or(available)
            peer.wants = requests.apply { andNot(peer.sent) }
            group.count(shared.metadataReceived, 1)
            group.count(shared.metadataBytesReceived, rpc.partsMetadata.size())
        }
        if (group.complete && !wasComplete) onDelivered(group.header)
        if (skeleton != null && from != group.source && group.source != null && !group.complete &&
            group.extraSources < config.sources - 1 && !peer.extraSource
        ) {
            group.extraSources++
            peer.extraSource = true
        }

        act(messageId) {
            val asked = assign(group) + askExtraSource(group, from)
            val actions = ArrayList<Pair<PeerId, PublishAction<Unit>>>()
            if (isNew) {
                actions += pushSkeleton(group)
                actions += metadataTo(group, setOf(from) + asked)
                watchRequests(group)
            } else {
                actions += metadataTo(group, asked)
            }
            actions += serve(group)
            if (!fresh.isEmpty) scheduleAnnouncement(group)
            actions
        }
    }

    /** Every mesh peer gets the skeleton on arrival, so there is nothing left to gossip about. */
    override fun onEmitGossip(topic: Topic, groupId: ByteArray, gossipPeers: Collection<PeerId>, peerStates: Map<PeerId, Unit>) = Unit

    private fun Group.count(counter: AtomicLongArray, n: Int) {
        if (measured) counter.addAndGet(simNodeId, n.toLong())
    }

    private fun act(messageId: Int, decide: () -> List<Pair<PeerId, PublishAction<Unit>>>) {
        gossip().publishPartial(
            topic,
            DcPartialBlockCodec.groupId(messageId),
            PublishActionsFn<Unit> { _, _ -> decide().asSequence() }
        ).whenComplete { _, error -> error?.let { System.err.println("partial block, node $simNodeId: $it") } }
    }

    private fun meshPeers(): List<PeerId> = router().mesh[topic].orEmpty().map { it.peerId }

    private fun pushSkeleton(group: Group): List<Pair<PeerId, PublishAction<Unit>>> =
        meshPeers().filter { !group.peer(it).hasSkeleton }.map { id ->
            val peer = group.peer(id)
            peer.hasSkeleton = true
            id to PublishAction(
                partialMessage = DcPartialBlockCodec.encodeMessage(shared.skeletonOf(group.messageId), BitSet(), shared.part, parts),
                partsMetadata = metadata(group, peer)
            )
        }

    /** Asks for every missing part nobody was asked for, as far as the windows allow; returns the peers asked. */
    private fun assign(group: Group): Set<PeerId> {
        val missing = BitSet(parts).apply { set(0, parts) }
        missing.andNot(group.have)
        group.peers.values.forEach { missing.andNot(it.asked) }
        if (missing.isEmpty) return emptySet()
        val changed = HashSet<PeerId>()
        val candidates = group.peers.entries.toList()
        val load = candidates.associateTo(HashMap()) { it.key to it.value.asked.cardinality() }
        val source = group.source
        missing.fromRandomBit().forEach { part ->
            val holder = candidates
                .filter { (id, peer) -> peer.available[part] && load.getValue(id) < windowOf(group, id) }
                .minByOrNull { load.getValue(it.key) }?.key
                ?: source?.takeIf { load.getOrDefault(it, 0) < config.openWindow }
                ?: return@forEach
            val peer = group.peer(holder)
            if (peer.asked.isEmpty) peer.progressAt = now()
            peer.asked.set(part)
            load.merge(holder, 1, Int::plus)
            changed += holder
        }
        return changed
    }

    /** Asks a further skeleton sender for all that is missing, on top of the requests already out. */
    private fun askExtraSource(group: Group, from: PeerId): Set<PeerId> {
        val peer = group.peer(from)
        if (!peer.extraSource || !peer.asked.isEmpty || peer.askedAll || group.complete) return emptySet()
        peer.askedAll = true
        peer.asked.set(0, parts)
        peer.asked.andNot(group.have)
        peer.progressAt = now()
        return setOf(from)
    }

    private fun windowOf(group: Group, peer: PeerId) = if (peer == group.source) config.openWindow else config.peerWindow

    /** Moves requests away from peers that stopped delivering, but only to peers holding the parts. */
    private fun watchRequests(group: Group) {
        if (group.complete) return
        schedule(config.requestTimeout / 2) {
            act(group.messageId) {
                val changed = HashSet<PeerId>()
                group.peers.filterValues { !it.asked.isEmpty && now() - it.progressAt >= config.requestTimeout }
                    .forEach { (stalledId, stalled) ->
                        stalled.asked.stream().toArray().forEach { part ->
                            val other = group.peers.entries
                                .filter { it.key != stalledId && it.value.available[part] && it.value.asked.cardinality() < config.peerWindow }
                                .minByOrNull { it.value.asked.cardinality() } ?: return@forEach
                            stalled.asked.clear(part)
                            if (other.value.asked.isEmpty) other.value.progressAt = now()
                            other.value.asked.set(part)
                            group.count(shared.requestsMoved, 1)
                            changed += stalledId
                            changed += other.key
                        }
                    }
                metadataTo(group, changed)
            }
            watchRequests(group)
        }
    }

    private fun scheduleAnnouncement(group: Group) {
        if (group.announceScheduled) return
        group.announceScheduled = true
        schedule(config.announceDelay) {
            act(group.messageId) {
                group.announceScheduled = false
                val lacking = meshPeers().filter { group.peer(it).available.cardinality() < parts }
                val withdrawn = group.peers.filterValues { it.lastMetadata?.second?.equals(it.asked) == false }.keys
                metadataTo(group, (lacking + withdrawn).distinct())
            }
        }
    }

    private fun metadataTo(group: Group, peers: Collection<PeerId>): List<Pair<PeerId, PublishAction<Unit>>> =
        peers.mapNotNull { id ->
            val peer = group.peer(id)
            if (!peer.hasSkeleton || peer.lastMetadata == (group.have to peer.asked)) return@mapNotNull null
            id to PublishAction(partsMetadata = metadata(group, peer))
        }

    private fun metadata(group: Group, peer: PeerView): ByteArray {
        peer.lastMetadata = (group.have.clone() as BitSet) to (peer.asked.clone() as BitSet)
        return DcPartialBlockCodec.encodeMetadata(group.have, peer.asked, parts)
    }

    /** Sends every held part a peer asked for, in small RPCs so that the peer can relay as they arrive. */
    private fun serve(group: Group): List<Pair<PeerId, PublishAction<Unit>>> {
        val actions = ArrayList<Pair<PeerId, PublishAction<Unit>>>()
        group.peers.forEach { (id, peer) ->
            val toSend = (peer.wants.clone() as BitSet).apply { and(group.have) }
            if (toSend.isEmpty) return@forEach
            peer.wants.andNot(toSend)
            peer.sent.or(toSend)
            toSend.fromRandomBit().chunked(PARTS_PER_RPC).forEach { chunk ->
                val present = BitSet(parts).apply { chunk.forEach { set(it) } }
                actions += id to PublishAction(partialMessage = DcPartialBlockCodec.encodeMessage(null, present, shared.part, parts))
            }
        }
        // round-robin over the peers, so that none waits for another's whole share
        return actions.groupBy { it.first }.values.flatMap { it.withIndex() }.sortedBy { it.index }.map { it.value }
    }

    /** Set bits in order from a random one on, wrapping around: peers then get different parts first. */
    private fun BitSet.fromRandomBit(): List<Int> {
        val bits = stream().toArray().toList()
        if (bits.isEmpty()) return bits
        val start = random.nextInt(bits.size)
        return bits.drop(start) + bits.take(start)
    }

    private companion object {
        /** 16 KiB of 2 KiB attestations. */
        const val PARTS_PER_RPC = 8
    }
}
