package io.libp2p.example.dc.seacast

import io.libp2p.core.Connection
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.StrictProtocolBinding
import io.libp2p.protocol.ProtocolHandler
import io.libp2p.protocol.ProtocolMessageHandler
import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.sim.NetworkContext
import io.libp2p.quicsim.sim.SimContext
import io.libp2p.quicsim.sim.SimNodeId
import io.libp2p.transport.implementation.P2PChannelOverNetty
import io.netty.buffer.ByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.WriteBufferWaterMark
import io.netty.handler.codec.LengthFieldBasedFrameDecoder
import io.netty.handler.codec.LengthFieldPrepender
import java.util.ArrayDeque
import java.util.BitSet
import java.util.concurrent.CompletableFuture
import kotlin.math.ceil
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.ZERO

/**
 * One node of the SEACAST ladder: a gossipsub-shaped broadcast of one payload at a time, with the
 * mechanisms of [LadderConfig] switched on card by card. Rule numbers ([cN]) and function names
 * follow the SEACAST spec (`protocol.md`, §4 to §7), which is the reference for every rule here.
 *
 * Simplifications against the spec (none acts on the clean, honest networks measured):
 * no validation, blocks, expiry, repair or decode (completion is counted at K distinct chunks, as the
 * measured harness did, §9); no queue limits, so nothing is ever owed; no last resort for parked
 * announcers; a static mesh, chosen before the run.
 *
 * The transport rule of §7.3 is kept the way quic-go keeps it: a writer hands a frame to the QUIC
 * stream only while the stream is writable, with Netty's water mark at about one chunk, so the
 * backlog stays in this node's queues where cancel, rarest-first and projection can act on it.
 * Urgent control (HAVEs) is written at once.
 *
 * Single-threaded: every callback runs on the node's simulator thread.
 */
class LadderNodeProgram(
    override val simNodeId: SimNodeId,
    private val connectToNodeIds: List<SimNodeId>,
    private val meshPeers: Set<SimNodeId>,
    private val config: LadderConfig,
    private val uplinkBytesPerSecond: Long,
    /** group -> publish time, for the payloads this node publishes. */
    private val publishes: Map<Int, Duration>,
    private val recorder: LadderRecorder,
    private val completeAt: Duration,
    randomSeed: Long
) : NodeProgram {

    override val completeFuture: CompletableFuture<Unit> = CompletableFuture()

    private val random = Random(randomSeed)
    private lateinit var simContext: SimContext
    private lateinit var binding: LadderBinding

    private val k = config.k
    private val n = config.n
    private val segmented = config.segmented
    private val chunkFrameBytes = config.wire.sizeOf(LadderFrame.Chunk(0, 0, config.chunkDataBytes, false), segmented, n)
    private val pushBudget = config.pushBudgetOf(uplinkBytesPerSecond)

    /** Card 17 raises forwarding at fast nodes only; the source keeps the ordinary budget. */
    private val sourcePushBudget = config.pushBudgetOf(0)

    private fun now(): Duration = simContext.timer.elapsedTime()
    private fun after(delay: Duration, task: () -> Unit) =
        simContext.scheduler.executeAfterDelay(delay.coerceAtLeast(ZERO)) { guarded(task) }

    /** Failures inside scheduler tasks and future callbacks would vanish; report them instead. */
    private fun guarded(task: () -> Unit) {
        try {
            task()
        } catch (t: Throwable) {
            System.err.println("ladder node $simNodeId failed: $t")
            t.printStackTrace()
            if (!completeFuture.isDone) completeFuture.completeExceptionally(t)
        }
    }

    // ---------------------------------------------------------------- peers and groups

    private class Entry(val frame: LadderFrame, val solicited: Boolean = false)

    private class PushState(val bits: BitSet = BitSet(), var firstPush: Duration = ZERO)

    private inner class Peer(val id: SimNodeId) {
        val mesh = id in meshPeers
        var writer: Stream? = null
        val urgent = ArrayDeque<LadderFrame>()
        val normal = ArrayList<Entry>()
        var slotHeld = false
        val has = HashMap<Int, BitSet>()
        val pushed = HashMap<Int, PushState>()
        val sentTo = HashMap<Int, BitSet>()
        val offered = HashMap<Int, BitSet>()
        val park = HashMap<Int, Duration>()
        val served = HashMap<Int, Int>()

        fun has(g: Int): BitSet = has.getOrPut(g) { BitSet() }
        fun pushed(g: Int): PushState = pushed.getOrPut(g) { PushState() }
        fun sentTo(g: Int): BitSet = sentTo.getOrPut(g) { BitSet() }
        fun offered(g: Int): BitSet = offered.getOrPut(g) { BitSet() }
        fun parked(g: Int): Boolean = now() < (park[g] ?: Duration.INFINITE.unaryMinus())
        fun hasChunksQueued(): Boolean = normal.any { it.frame is LadderFrame.Chunk }
    }

    private inner class Group(val id: Int) {
        val received = BitSet()
        val mine = BitSet()
        val holders = IntArray(n)
        var complete = false
        var stopPull = false
        var source = false

        /** [c3, P4] at the source: what is acknowledged, and whom each chunk was planned for. */
        val origin = BitSet()
        val planned = HashMap<Int, Set<SimNodeId>>()
    }

    private val peers = LinkedHashMap<SimNodeId, Peer>()
    private val groups = HashMap<Int, Group>()
    private fun group(g: Int) = groups.getOrPut(g) { Group(g) }
    private val mesh: List<Peer> get() = peers.values.filter { it.mesh && it.writer != null }

    private fun key(g: Int, i: Int) = g * 65536 + i
    private fun groupOf(key: Int) = key / 65536
    private fun indexOf(key: Int) = key % 65536

    // ---------------------------------------------------------------- lifecycle

    override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> {
        simContext = context
        binding = LadderBinding(LadderProtocol())
        return listOf(binding)
    }

    override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> {
        this.simContext = simContext
        connectToNodeIds.forEach { id ->
            val addr = networkContext.allNodes[id] ?: error("Node $id not found")
            networkContext.myHost.network.connect(addr)
                .thenAccept { conn -> guarded { openWriter(id, conn) } }
                .exceptionally { System.err.println("ladder node $simNodeId: connect to $id failed: $it"); null }
        }
        publishes.forEach { (g, at) -> after(at - now()) { publish(g) } }
        // Heartbeat with a random phase per node, as gossipsub's.
        val phase = config.heartbeat * random.nextDouble()
        simContext.scheduler.executeAtFixedRate(phase, config.heartbeat) { heartbeat() }
        if (config.paced) simContext.scheduler.executeAtFixedRate(phase, config.heartbeat / 16) { paceTick() }
        after(completeAt - now()) { completeFuture.complete(Unit) }
        return CompletableFuture.completedFuture(Unit)
    }

    private fun openWriter(remote: SimNodeId, connection: Connection) {
        val peer = peers.getOrPut(remote) { Peer(remote) }
        if (peer.writer != null) return
        connection.muxerSession().createStream(binding).controller
            .thenAccept { writer -> guarded { peer.writer = writer.stream; pump(peer) } }
            .exceptionally { System.err.println("ladder node $simNodeId: stream to $remote failed: $it"); null }
    }

    // ---------------------------------------------------------------- publishing [c1, c2, c3, c13]

    private fun publish(g: Int) {
        val grp = group(g)
        grp.source = true
        grp.complete = true
        grp.stopPull = true
        grp.received.set(0, n)
        grp.mine.set(0, n)
        recorder.published(g, simNodeId, now())
        if (DEBUG) println("ladder publish g=$g at ${now()} node=$simNodeId peers=${peers.size} writers=${peers.values.count { it.writer != null }} mesh=${mesh.size}")
        for (i in 0 until n) gossipHistory.last().add(key(g, i))

        // [c13] striping over every connected peer. The plotted ladder stripes at a home builder too;
        // the spec does it only from STRIPE_UPLINK.
        val stripe = config.striped && (config.stripeAtAnyUplink || uplinkBytesPerSecond >= config.stripeUplinkBytesPerSecond)
        val pool = if (stripe) peers.values.filter { it.writer != null } else mesh
        // Each chunk's targets; without card 3 every mesh peer, rotated per chunk so that card 2's
        // first copies go to different peers.
        val plan = (0 until n).map { i ->
            val cands = pool.filter { !it.has(g).get(i) }
            val targets = if (config.announce) {
                if (stripe && !config.furthestBehind) {
                    // fewest planned first
                    cands.shuffled(random).sortedBy { it.pushed(g).bits.cardinality() }.take(sourcePushBudget)
                } else {
                    choosePush(g, i, cands, sourcePushBudget, atSource = true)
                }
            } else {
                val r = i % maxOf(1, cands.size)
                cands.drop(r) + cands.take(r)
            }
            targets.forEach { notePush(it, g, i) }
            grp.planned[i] = targets.map { it.id }.toSet()
            i to targets
        }
        fun push(p: Peer, i: Int) = p.normal.add(Entry(chunkFrame(g, i, false)))
        if (config.batch) {
            // [c2] the first copy of every chunk before any second
            val maxCopies = plan.maxOf { it.second.size }
            for (copy in 0 until maxCopies) for ((i, targets) in plan) if (copy < targets.size) push(targets[copy], i)
        } else {
            for ((i, targets) in plan) targets.forEach { push(it, i) }
        }
        // [c3] SOURCE_OFFERS = PUBLISH, as measured: the mesh peers not chosen for a chunk are offered
        // it now, queued behind the pushes
        if (config.announce) {
            for ((i, targets) in plan) mesh.filter { it !in targets }.forEach { announce(it, g, intArrayOf(i)) }
        }
        peers.values.forEach { pump(it) }
    }

    /** [P4] at PUBLISH, a chunk we publish leaves for the first time: it joins our HAVE, which goes to the mesh. */
    private fun originWritten(f: LadderFrame.Chunk) {
        val grp = groups[f.group] ?: return
        if (!grp.source || !config.bitmaps || grp.origin.get(f.index)) return
        grp.origin.set(f.index)
        mesh.forEach { sendHave(it, grp) }
    }

    private fun chunkFrame(g: Int, i: Int, solicited: Boolean) = LadderFrame.Chunk(g, i, config.chunkDataBytes, solicited)

    // ---------------------------------------------------------------- receiving [§4]

    private fun onFrame(p: Peer, frame: LadderFrame) {
        val size = config.wire.sizeOf(frame, segmented, n)
        recorder.received(frame.group, simNodeId, size.toLong(), frame is LadderFrame.Chunk, now())
        when (frame) {
            is LadderFrame.Chunk -> onChunk(p, frame)
            is LadderFrame.Have -> onHave(p, frame)
            is LadderFrame.IHave -> onIHave(p, frame)
            is LadderFrame.IWant -> onIWant(p, frame)
            is LadderFrame.Hello -> Unit
        }
    }

    private fun onChunk(p: Peer, f: LadderFrame.Chunk) {
        val g = f.group
        val i = f.index
        val grp = group(g)
        recorder.add(recorder.chunksIn, g, simNodeId, 1)
        if (!f.solicited) recorder.add(recorder.pushedChunksIn, g, simNodeId, 1)
        if (grp.received.get(i)) {
            recorder.add(recorder.duplicateChunksIn, g, simNodeId, 1)
            if (config.window) sendHave(p, grp) // [c14] duplicates are acknowledged too
            return
        }
        grp.received.set(i)
        closePromises(g, i)
        val claim = !grp.mine.get(i)
        if (claim) grp.mine.set(i)
        if (config.bitmaps) {
            val to = if (claim) mesh.toMutableSet() else mutableSetOf()
            if (config.window) to += p // [c14] the sender's ack
            to.forEach { sendHave(it, grp) }
        } else if (claim) {
            // stock IDONTWANT: the new id, to the mesh
            mesh.forEach { it.urgent.add(LadderFrame.Have(g, intArrayOf(i), false)); pump(it) }
        }
        forward(grp, i, p)
        if (!grp.complete && grp.received.cardinality() >= k) {
            grp.complete = true
            recorder.completed(g, simNodeId, now())
            if (config.coded) grp.stopPull = true // [c6] stop-pull
            if (config.decodeClaim) {
                // [c10] the decode claim: all N bits, to the mesh
                grp.mine.set(0, n)
                mesh.forEach { sendHave(it, grp) }
                closePromisesOfGroup(g)
            }
        }
    }

    /** [c7] always the whole bitmap, as it is now; urgent. */
    private fun sendHave(p: Peer, grp: Group) {
        val bits = if (grp.source) grp.origin else grp.mine
        // an unsent HAVE for the group is replaced: it is always the whole bitmap
        p.urgent.removeIf { it is LadderFrame.Have && it.group == grp.id }
        p.urgent.add(LadderFrame.Have(grp.id, bits.stream().toArray(), true))
        pump(p)
    }

    private fun onHave(p: Peer, h: LadderFrame.Have) {
        val g = h.group
        val grp = group(g)
        val e = p.has(g)
        for (i in h.indices) {
            if (i >= n || e.get(i)) continue
            e.set(i)
            grp.holders[i]++ // [c9]
            windowRelease(p, g, i) // [c14]
        }
        pump(p)
    }

    private fun onIHave(p: Peer, ih: LadderFrame.IHave) {
        val g = ih.group
        val grp = group(g)
        val candidates = ArrayList<Int>()
        for (i in ih.indices) {
            if (i >= n || grp.mine.get(i)) continue
            addOffer(p, g, i) // [c5]
            if (grp.stopPull) continue // [c6]
            if (config.disciplined) {
                if (p.parked(g)) continue // [c5] park (no last resort here)
                if (outstanding(p, key(g, i))) continue
            }
            candidates += i
        }
        val asks = if (config.disciplined) {
            candidates.shuffled(random).filter { mayAsk(key(g, it), p) }
        } else {
            candidates // stock: every announcer is asked
        }
        if (asks.isNotEmpty()) {
            p.normal.add(Entry(LadderFrame.IWant(g, asks.toIntArray())))
            pump(p)
        }
    }

    private fun onIWant(p: Peer, iw: LadderFrame.IWant) {
        val g = iw.group
        val grp = group(g)
        for (i in iw.indices) {
            if (i >= n || p.has(g).get(i)) continue // it claimed it: dropped
            if (!grp.received.get(i)) continue // only what we received is served (§9)
            val c = (p.served[key(g, i)] ?: 0) + 1
            p.served[key(g, i)] = c
            if (c > config.gossipRetransmission) continue
            p.normal.add(Entry(chunkFrame(g, i, true), solicited = true))
        }
        pump(p)
    }

    // ---------------------------------------------------------------- forwarding [§5.2, §5.3]

    private fun forward(grp: Group, i: Int, from: Peer) {
        val g = grp.id
        val holding = mesh.filter { it.has(g).get(i) }
        val cands = mesh.filter { it !in holding && it !== from }
        if (!config.announce) {
            // whole-mesh push (stock gossipsub), less who sent IDONTWANT
            cands.forEach { p -> p.normal.add(Entry(chunkFrame(g, i, false))); notePush(p, g, i); pump(p) }
        } else {
            // [c3] push to at most R mesh peers not known to hold it; [c4] the phase: the holders,
            // the sender normally among them, count against the budget.
            val budget = if (config.phase) maxOf(0, pushBudget - holding.size) else pushBudget
            val targets = choosePush(g, i, cands, budget, atSource = false)
            targets.forEach { p -> p.normal.add(Entry(chunkFrame(g, i, false))); notePush(p, g, i); pump(p) }
            cands.filter { it !in targets }.forEach { announce(it, g, intArrayOf(i)) }
        }
        gossipHistory.last().add(key(g, i))
    }

    private fun announce(p: Peer, g: Int, indices: IntArray) {
        val pushed = p.pushed[g]?.bits
        val has = p.has[g]
        val b = indices.filter { (pushed == null || !pushed.get(it)) && (has == null || !has.get(it)) }
        if (b.isEmpty()) return
        p.normal.add(Entry(LadderFrame.IHave(g, b.toIntArray(), config.bitmaps)))
        pump(p)
    }

    private fun notePush(p: Peer, g: Int, i: Int) {
        val e = p.pushed(g)
        if (e.bits.isEmpty) e.firstPush = now() // the guard's clock (§5.3)
        e.bits.set(i)
    }

    private fun choosePush(g: Int, i: Int, cands: List<Peer>, budget: Int, atSource: Boolean): List<Peer> {
        if (budget <= 0) return emptyList()
        if (budget >= cands.size) return cands
        if (!config.furthestBehind) return cands.shuffled(random).take(budget)
        // [c16] furthest behind first, with the proof guard
        val known = cands.associateWith { p -> (p.has(g).clone() as BitSet).also { it.or(p.pushed(g).bits) }.cardinality() }
        val unproven = cands.associateWith { guardFails(it, g) }
        var order = cands.shuffled(random).sortedWith(compareBy({ unproven[it] }, { known[it] }))
        if (!atSource) {
            val ok = order.filter { unproven[it] == false }
            if (ok.isNotEmpty()) {
                val median = known.getValue(ok[(ok.size - 1) / 2])
                val pool = ok.filter { known.getValue(it) <= median }
                val drawn = pool.shuffled(random).take(minOf(budget, pool.size))
                order = drawn + order.filter { it !in drawn }
            }
        }
        return order.take(budget)
    }

    private fun guardFails(p: Peer, g: Int): Boolean {
        val e = p.pushed(g)
        return e.bits.cardinality() >= pushBudget && now() - e.firstPush > config.guardGrace && g !in p.has
    }

    // ---------------------------------------------------------------- asking [§6.1, c5]

    private val askedAt = HashMap<Int, Duration>()
    private val tried = HashMap<Int, HashMap<SimNodeId, Duration>>()
    private val offers = HashMap<Int, MutableList<SimNodeId>>()
    private val promises = HashMap<Long, Duration>()
    private fun promiseKey(k: Int, p: SimNodeId) = (k.toLong() shl 32) or p.toLong()

    private fun addOffer(p: Peer, g: Int, i: Int) {
        p.offered(g).set(i)
        val o = offers.getOrPut(key(g, i)) { ArrayList() }
        if (p.id !in o && o.size < 16) o += p.id
    }

    private fun mayAsk(k: Int, p: Peer): Boolean {
        val at = askedAt[k]
        if (at != null && now() - at < config.iwantWindow) return false
        askedAt[k] = now()
        tried.getOrPut(k) { HashMap() }[p.id] = now()
        after(config.iwantWindow + config.retrySlack) { retryOffer(k) }
        return true
    }

    private fun held(k: Int) = group(groupOf(k)).mine.get(indexOf(k))

    private fun retryOffer(k: Int) {
        val g = groupOf(k)
        if (held(k) || group(g).stopPull) return
        if (now() - (askedAt[k] ?: Duration.INFINITE.unaryMinus()) < config.iwantWindow) return
        val announcers = offers[k].orEmpty().mapNotNull { peers[it] } +
            peers.values.filter { it.id !in offers[k].orEmpty() && it.offered[g]?.get(indexOf(k)) == true }
        val cands = announcers.filter { !it.parked(g) }
        if (cands.isEmpty()) return
        val free = cands.filter { !outstanding(it, k) }
        if (free.isEmpty()) {
            after(config.iwantWindow + config.retrySlack) { retryOffer(k) }
            return
        }
        val t = tried[k].orEmpty()
        val pick = free.firstOrNull { it.id !in t } ?: free.minByOrNull { t.getValue(it.id) }!!
        if (mayAsk(k, pick)) {
            pick.normal.add(Entry(LadderFrame.IWant(g, intArrayOf(indexOf(k)))))
            pump(pick)
        }
    }

    private fun outstanding(q: Peer, k: Int): Boolean {
        if (promises.containsKey(promiseKey(k, q.id))) return true
        val g = groupOf(k)
        val i = indexOf(k)
        return q.normal.any { e -> e.frame is LadderFrame.IWant && e.frame.group == g && i in e.frame.indices }
    }

    private fun promiseDue(k: Int, p: SimNodeId, at: Duration) {
        if (promises[promiseKey(k, p)] != at) return
        promises.remove(promiseKey(k, p))
        peers[p]?.park?.put(groupOf(k), now() + config.parkTtl) // k = 1: one broken promise parks p for the group
    }

    private fun closePromises(g: Int, i: Int) {
        val k = key(g, i)
        peers.keys.forEach { promises.remove(promiseKey(k, it)) }
        offers.remove(k); tried.remove(k); askedAt.remove(k)
        peers.values.forEach { it.offered[g]?.clear(i) }
    }

    private fun closePromisesOfGroup(g: Int) {
        promises.keys.removeIf { groupOf((it shr 32).toInt()) == g }
    }

    // ---------------------------------------------------------------- heartbeat gossip [§6.4, c15]

    private val gossipHistory = ArrayDeque<MutableList<Int>>().also { it.add(ArrayList()) }
    private val paceQueue = ArrayDeque<Triple<Peer, List<Int>, Duration>>()

    private fun heartbeat() {
        val ids = gossipHistory.flatten().distinct()
        gossipHistory.add(ArrayList())
        while (gossipHistory.size > config.gossipHistory) gossipHistory.removeFirst()
        if (ids.isEmpty()) return
        val eligible = peers.values.filter { !it.mesh && it.writer != null }
        val count = minOf(eligible.size, maxOf(config.dLazy, (config.gossipFactor * eligible.size).toInt()))
        eligible.shuffled(random).take(count).forEach { q ->
            if (config.paced) paceQueue.add(Triple(q, ids, now())) else sendGossip(q, ids)
        }
    }

    private fun paceTick() {
        while (paceQueue.isNotEmpty()) {
            val (q, ids, at) = paceQueue.removeFirst()
            if (now() - at >= config.heartbeat) continue
            sendGossip(q, ids)
            return // one peer per tick
        }
    }

    private fun sendGossip(q: Peer, ids: List<Int>) {
        ids.groupBy { groupOf(it) }.forEach { (g, keys) -> announce(q, g, keys.map { indexOf(it) }.toIntArray()) }
    }

    // ---------------------------------------------------------------- the window [§7.1, c14]

    private val windowSlots = ceil(uplinkBytesPerSecond * config.windowRtt.inWholeMicroseconds / 1e6 / chunkFrameBytes).toInt().coerceAtLeast(1)
    private var inFlight = 0
    private val waiters = ArrayDeque<Peer>()
    private val sent = HashMap<Long, Duration>()
    private fun sentKey(p: SimNodeId, g: Int, i: Int) = (key(g, i).toLong() shl 32) or p.toLong()

    private fun acquireSlot(p: Peer): Boolean {
        if (inFlight < windowSlots && (waiters.isEmpty() || waiters.first() === p)) {
            if (waiters.isNotEmpty()) waiters.removeFirst()
            inFlight++
            if (waiters.isNotEmpty() && inFlight < windowSlots) wake(waiters.first())
            return true
        }
        if (p !in waiters) waiters.add(p)
        return false
    }

    private fun releaseUnusedSlot(p: Peer) {
        if (waiters.remove(p) && waiters.isNotEmpty() && inFlight < windowSlots) wake(waiters.first())
        if (p.slotHeld) {
            p.slotHeld = false
            freeSlot()
        }
    }

    private fun trackInFlight(p: Peer, f: LadderFrame.Chunk) {
        val key = sentKey(p.id, f.group, f.index)
        if (key in sent) return freeSlot() // a second copy still in flight: back at once
        val at = now()
        sent[key] = at
        after(config.windowTimeout) { windowTimeout(key, at, p.id, f.group, f.index) }
    }

    private fun windowRelease(p: Peer, g: Int, i: Int) {
        if (sent.remove(sentKey(p.id, g, i)) != null) freeSlot()
    }

    private fun windowTimeout(key: Long, at: Duration, p: SimNodeId, g: Int, i: Int) {
        if (sent[key] != at) return
        sent.remove(key)
        freeSlot()
    }

    private fun freeSlot() {
        inFlight--
        if (waiters.isNotEmpty()) wake(waiters.first())
    }

    private fun wake(p: Peer) = after(ZERO) { pump(p) }

    // ---------------------------------------------------------------- the writer [§7.2, §7.3]

    private fun pump(p: Peer) {
        val stream = p.writer ?: return
        val channel = (stream as P2PChannelOverNetty).nettyChannel
        while (true) {
            val urgent = p.urgent.pollFirst()
            if (urgent != null) {
                write(p, stream, urgent)
                continue
            }
            if (!channel.isWritable) return
            val out = nextToSend(p) ?: return
            write(p, stream, out)
        }
    }

    /** The next normal-lane frame for [p], or null when there is nothing to send or it waits for a slot. */
    private fun nextToSend(p: Peer): LadderFrame? {
        while (true) {
            if (p.normal.isEmpty()) {
                if (config.window) releaseUnusedSlot(p)
                return null
            }
            if (config.window && p.hasChunksQueued() && !p.slotHeld) {
                if (!acquireSlot(p)) return null // in line, FIFO over peers
                p.slotHeld = true
                continue
            }
            val entry = p.normal.removeAt(if (config.rarest) rarest(p) else 0)
            val out = filterEntry(p, entry)
            if (config.window && (out == null || out !is LadderFrame.Chunk)) {
                // no chunk leaves: the slot goes back (only a chunk uses it)
                if (out == null || p.hasChunksQueued().not()) releaseUnusedSlot(p)
            }
            if (out != null) {
                if (out is LadderFrame.Chunk) {
                    if (config.window) {
                        trackInFlight(p, out)
                        p.slotHeld = false
                    }
                    originWritten(out)
                }
                return out
            }
        }
    }

    private fun rarest(p: Peer): Int {
        var best = Int.MAX_VALUE
        var bestI = 0
        for ((idx, e) in p.normal.withIndex()) {
            val f = e.frame as? LadderFrame.Chunk ?: break // never overtake a control-only entry
            val h = group(f.group).holders[f.index]
            if (h < best) { best = h; bestI = idx }
        }
        return bestI
    }

    private fun filterEntry(p: Peer, entry: Entry): LadderFrame? {
        return when (val f = entry.frame) {
            is LadderFrame.Chunk -> {
                val g = f.group
                when {
                    config.cancel && p.has(g).get(f.index) -> null // [c8] it became a duplicate
                    config.projection && !entry.solicited && projected(p, g) -> { // [c12]
                        // as measured (§9): the skipped push is not offered in its place
                        p.pushed(g).bits.clear(f.index)
                        null
                    }
                    else -> { p.sentTo(g).set(f.index); f }
                }
            }
            is LadderFrame.IWant -> {
                val grp = group(f.group)
                val ids = f.indices.filter { !grp.mine.get(it) && !grp.stopPull }
                if (ids.isEmpty()) return null
                if (config.disciplined) ids.forEach { i ->
                    val k = key(f.group, i)
                    val pk = promiseKey(k, p.id)
                    if (pk !in promises) {
                        val at = now()
                        promises[pk] = at // [c5] the promise starts at the write
                        after(config.promise) { promiseDue(k, p.id, at) }
                    }
                }
                LadderFrame.IWant(f.group, ids.toIntArray())
            }
            is LadderFrame.IHave -> {
                val has = p.has[f.group]
                val ids = if (has == null) f.indices else f.indices.filter { !has.get(it) }.toIntArray()
                if (ids.isEmpty()) null else LadderFrame.IHave(f.group, ids, f.bitmap)
            }
            else -> f
        }
    }

    private fun projected(p: Peer, g: Int): Boolean {
        val has = p.has(g)
        val notConfirmed = (p.sentTo(g).clone() as BitSet).also { it.andNot(has) }
        return has.cardinality() + config.fanIn * notConfirmed.cardinality() >= k
    }

    private fun write(p: Peer, stream: Stream, frame: LadderFrame) {
        val size = config.wire.sizeOf(frame, segmented, n)
        if (frame !is LadderFrame.Hello) {
            val counter = if (frame is LadderFrame.Chunk) recorder.chunkBytesOut else recorder.controlBytesOut
            recorder.add(counter, frame.group, simNodeId, size.toLong())
            if (frame is LadderFrame.IWant) recorder.add(recorder.asksOut, frame.group, simNodeId, frame.indices.size.toLong())
        }
        val channel = (stream as P2PChannelOverNetty).nettyChannel
        val future = channel.writeAndFlush(LadderCodec.encode(channel.alloc(), frame, size))
        if (DEBUG && frame is LadderFrame.Hello) future.addListener { f ->
            if (!f.isSuccess) println("ladder node $simNodeId: hello write failed: ${f.cause()}")
            else if (simNodeId < 3) println("ladder node $simNodeId: hello written, active=${channel.isActive} pipeline=${channel.pipeline().names()}")
        }
    }

    // ---------------------------------------------------------------- the stream protocol

    private class LadderBinding(protocol: LadderProtocol) :
        StrictProtocolBinding<LadderController>(PROTOCOL_ID, protocol)

    private class LadderController(val stream: Stream)

    private inner class LadderProtocol : ProtocolHandler<LadderController>(Long.MAX_VALUE, Long.MAX_VALUE) {
        override fun initProtocolStream(stream: Stream) {
            if (!stream.isInitiator) {
                // every byte of a peer's stream as it arrives, before framing
                stream.pushHandler("ladder-byte-counter", object : ChannelInboundHandlerAdapter() {
                    override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
                        if (msg is ByteBuf) recorder.rawReceived(msg.readableBytes().toLong(), now())
                        ctx.fireChannelRead(msg)
                    }
                })
            }
            stream.pushHandler("ladder-frame-decoder", LengthFieldBasedFrameDecoder(MAX_FRAME, 0, 4, 0, 4))
            stream.pushHandler("ladder-frame-encoder", LengthFieldPrepender(4))
        }

        /** Our outbound stream to a peer: written only. */
        override fun onStartInitiator(stream: Stream): CompletableFuture<LadderController> {
            val channel = (stream as P2PChannelOverNetty).nettyChannel
            // §7.3: hand the transport about one chunk at a time
            channel.config().writeBufferWaterMark =
                WriteBufferWaterMark(minOf(1024, chunkFrameBytes / 2), maxOf(chunkFrameBytes, 2048))
            val ready = CompletableFuture<LadderController>()
            stream.pushHandler(object : ChannelInboundHandlerAdapter() {
                // fired once negotiation's handlers are gone: from here a write reaches the wire as is
                override fun channelActive(ctx: ChannelHandlerContext) {
                    ctx.fireChannelActive()
                    if (!ready.isDone) {
                        write(Peer(-1), stream, LadderFrame.Hello(simNodeId))
                        ready.complete(LadderController(stream))
                    }
                }

                override fun channelWritabilityChanged(ctx: ChannelHandlerContext) {
                    peers.values.firstOrNull { it.writer === stream }?.let { pump(it) }
                    ctx.fireChannelWritabilityChanged()
                }
            })
            return ready
        }

        /** A peer's outbound stream to us: read only. */
        override fun onStartResponder(stream: Stream): CompletableFuture<LadderController> {
            if (DEBUG && simNodeId == 0) println("ladder node 0: inbound stream at ${now()}")
            stream.pushHandler(object : ProtocolMessageHandler<ByteBuf> {
                var peer: Peer? = null
                override fun onMessage(stream: Stream, msg: ByteBuf) = guarded { read(stream, msg) }

                private fun read(stream: Stream, msg: ByteBuf) {
                    val frame = LadderCodec.decode(msg)
                    val known = peer
                    if (known == null) {
                        require(frame is LadderFrame.Hello) { "First ladder frame must be Hello, got $frame" }
                        if (DEBUG && simNodeId == 0) println("ladder node 0: hello from ${frame.nodeId}")
                        val remote = peers.getOrPut(frame.nodeId) { Peer(frame.nodeId) }
                        peer = remote
                        if (remote.writer == null) openWriter(frame.nodeId, stream.connection)
                        return
                    }
                    onFrame(known, frame)
                }
            })
            return CompletableFuture.completedFuture(LadderController(stream))
        }
    }

    companion object {
        const val PROTOCOL_ID = "/seacast-ladder/1.0.0"
        private const val MAX_FRAME = 16 * 1024 * 1024
        private val DEBUG = System.getProperty("dc.seacast.debug") == "true"
    }
}
