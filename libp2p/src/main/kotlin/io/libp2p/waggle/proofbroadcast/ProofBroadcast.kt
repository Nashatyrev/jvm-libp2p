package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.WaggleTopicChannel
import io.libp2p.waggle.WaggleTopicHandler
import io.libp2p.waggle.proofbroadcast.ProofChunks.TOTAL_PROOF_CHUNKS
import org.slf4j.LoggerFactory
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledFuture

private val logger = LoggerFactory.getLogger(ProofBroadcast::class.java)

private fun bit(index: Int) = 1L shl index
private fun Long.has(index: Int) = (this shr index) and 1L == 1L

/**
 * Disseminates the leanVM proofs of PQ aggregates over a Waggle topic, as specified by the
 * "Fast leanVM Proof Broadcast" EIP draft. A port of `AggregateDisseminationService` of the
 * Lighthouse implementation (kamilsa/lighthouse, branch leanvm-proof-broadcast).
 *
 * An aggregate is tracked from the first message about it. Its header arrives with the first
 * chunk, is checked by the application, and is then sent to each peer once, with the first
 * chunk it gets. Valid chunks are pushed to [ProofBroadcastConfig.pushPeers] peers not known to
 * have them, announced in coalesced [ProofChunkMetadata], requested from peers that announced
 * them, and served on request.
 *
 * All methods run on the event thread of the topic's [WaggleTopicChannel.scheduler], which also
 * runs the [WaggleTopicHandler] callbacks.
 */
class ProofBroadcast(
    private val app: ProofBroadcastApplication,
    private val config: ProofBroadcastConfig = ProofBroadcastConfig(),
    private val random: Random = Random()
) : WaggleTopicHandler {

    /** Counters of what was received and sent; read them on the event thread. */
    class Stats {
        /** Received chunks by what became of them, as the Lighthouse `chunks_received` metric. */
        val chunksReceived = mutableMapOf<String, Long>()
        var chunksPushed = 0L
        var chunksServed = 0L
        var headersSent = 0L
        var headersReceived = 0L
        var announcementsSent = 0L
        var requestsSent = 0L
        var requestsRetried = 0L
        var bytesSent = 0L
        var bytesReceived = 0L
        var sendErrors = 0L

        /** Requested chunks not served, and pushes not made, as the send queue to the peer was long. */
        var chunksHeldBack = 0L

        /** Announcements put off, as the send queue to the peer was long. */
        var announcementsHeldBack = 0L
        var aggregatesCompleted = 0L
        var aggregatesIncomplete = 0L
        val penalties = mutableMapOf<String, Long>()

        internal fun received(result: String) = chunksReceived.merge(result, 1, Long::plus)

        override fun toString() = "Stats(received=$chunksReceived, pushed=$chunksPushed, served=$chunksServed, " +
            "headersSent=$headersSent, headersReceived=$headersReceived, announcements=$announcementsSent, " +
            "requests=$requestsSent, retried=$requestsRetried, sent=${bytesSent}B, received=${bytesReceived}B, " +
            "completed=$aggregatesCompleted, penalties=$penalties)"
    }

    val stats = Stats()

    private lateinit var channel: WaggleTopicChannel
    private val scheduler get() = channel.scheduler
    private fun now() = scheduler.nanoTime()

    private val pushPhase = config.pushPhase.toNanos()
    private val announceInterval = config.announceInterval.toNanos()
    private val requestDelay = config.requestDelay.toNanos()
    private val requestRetryDelay = config.requestRetryDelay.toNanos()
    private val headerVerificationTimeout = config.headerVerificationTimeout.toNanos()

    /** A peer on the topic: whether it subscribed to us, and whether our stream to it is open. */
    private class Peer {
        var canSend = false
        var subscribed = false

        /** Messages go only to peers we are mutually subscribed with, who can answer. */
        val sender get() = canSend && subscribed
        val keep get() = canSend || subscribed
    }

    private val peers = mutableMapOf<PeerId, Peer>()
    private val aggregates = mutableMapOf<AggregateId, Aggregate>()

    /** The header root of the aggregate whose header we hold, by slot and aggregator. */
    private val held = mutableMapOf<Pair<Long, Long>, WBytes>()

    /** Whether a peer may have made chunks requestable since chunks were last requested. */
    private var requestsPending = false
    private var idleScheduled = false
    private var wake: ScheduledFuture<*>? = null
    private var wakeAt = Long.MAX_VALUE
    private var nextCleanUp = 0L

    /** When announcements were last flushed, with [ProofBroadcastConfig.alignAnnouncements]. */
    private var lastAnnouncementFlush: Long? = null

    /** Connects the engine to its topic; to be called once, before any other call. */
    fun attach(channel: WaggleTopicChannel) {
        check(!attached) { "Already attached" }
        this.channel = channel
        nextCleanUp = now() + config.cleanUpInterval.toNanos()
        channel.subscribedPeers().forEach { peers.getOrPut(it) { Peer() }.canSend = true }
        peers.keys.toList().forEach { tryInformNewPeer(it) }
        afterEvent()
    }

    private val attached get() = this::channel.isInitialized

    // ------------------------------------------------------------------ Waggle callbacks

    override fun onPeerSubscribed(peerId: PeerId) {
        peers.getOrPut(peerId) { Peer() }.canSend = true
        if (!attached) return
        tryInformNewPeer(peerId)
        afterEvent()
    }

    override fun onPeerUnsubscribed(peerId: PeerId) {
        val peer = peers[peerId] ?: return
        peer.canSend = false
        if (!peer.keep) peers.remove(peerId)
    }

    override fun onReceiveStreamOpened(peerId: PeerId) {
        peers.getOrPut(peerId) { Peer() }.subscribed = true
        if (!attached) return
        tryInformNewPeer(peerId)
        afterEvent()
    }

    override fun onReceiveStreamClosed(peerId: PeerId) {
        val peer = peers[peerId] ?: return
        peer.subscribed = false
        if (!peer.keep) peers.remove(peerId)
    }

    override fun onMessage(peerId: PeerId, message: WaggleMessage) {
        if (!attached) return
        stats.bytesReceived += (message.metadata?.size ?: 0) + (message.pieces?.size ?: 0)
        val decoded = try {
            ProofBroadcastWire.decode(message)
        } catch (e: MalformedMessageException) {
            logger.debug("Malformed message from {}: {}", peerId, e.message)
            penalize(peerId, null, "malformed_message")
            return
        }
        // Whatever the peer tells us may make chunks requestable
        requestsPending = true
        handleMessage(peerId, decoded)
        afterEvent()
    }

    // ------------------------------------------------------------------ application API

    /**
     * Disseminates an aggregate of a local aggregator, whose header and proof the application
     * checked: [chunks] are all the chunks of the proof, in order. Runs on the event thread.
     */
    fun publish(header: SignedAggregateHeader, chunks: List<ProofChunk>) {
        scheduler.execute {
            doPublish(header, chunks)
            afterEvent()
        }
    }

    /** What the engine knows of an aggregate, for tests and reports; call on the event thread. */
    fun aggregateState(id: AggregateId): AggregateState? = aggregates[id]?.let {
        AggregateState(it.header is HeaderState.Held, java.lang.Long.bitCount(it.have()), it.complete, it.valid, it.invalid, it.covered)
    }

    data class AggregateState(
        val holdsHeader: Boolean,
        val chunks: Int,
        val complete: Boolean,
        val valid: Boolean,
        val invalid: Boolean,
        val covered: Boolean
    )

    /** The aggregates tracked; call on the event thread. */
    fun trackedAggregates(): Set<AggregateId> = aggregates.keys.toSet()

    // ------------------------------------------------------------------ event loop

    /**
     * Runs once the events queued so far are handled: requests the chunks that became
     * requestable and flushes the announcements that are due, like the `biased` idle branch of
     * the Lighthouse service loop. Then arms the timer for what is due next.
     */
    private fun afterEvent() {
        if (!idleScheduled) {
            idleScheduled = true
            scheduler.execute {
                idleScheduled = false
                // Requests first: they carry our metadata, which saves announcing it to those peers
                if (requestsPending) {
                    requestsPending = false
                    requestMissingChunks()
                }
                flushAnnouncements()
                rearm()
            }
        }
        rearm()
    }

    private fun rearm() {
        val now = now()
        val at = nextWake(now)
        if (at == wakeAt && wake != null) return
        wake?.cancel(false)
        wakeAt = at
        wake = scheduler.schedule(maxOf(0L, at - now)) {
            wake = null
            wakeAt = Long.MAX_VALUE
            onWake()
            afterEvent()
        }
    }

    private fun nextWake(now: Long): Long =
        aggregates.values.mapNotNull { it.nextWake(now) }.fold(nextCleanUp) { a, b -> minOf(a, b) }

    private fun onWake() {
        val now = now()
        if (now >= nextCleanUp) {
            cleanUp()
            nextCleanUp = now + config.cleanUpInterval.toNanos()
        }
        giveUpOnUncheckedHeaders(now)
        requestMissingChunks()
    }

    private fun giveUpOnUncheckedHeaders(now: Long) {
        aggregates.values
            .mapNotNull { a -> (a.header as? HeaderState.Verifying)?.takeIf { now - it.since >= headerVerificationTimeout }?.let { a.id to it.from } }
            .forEach { (id, from) -> onHeaderVerified(id, from, null, HeaderVerdict.IGNORED) }
    }

    // ------------------------------------------------------------------ messages

    private enum class IdCheck { TRACK, IGNORE, REJECT }

    private fun checkAggregateId(id: AggregateId): IdCheck {
        if (!app.isTrackedSlot(id.slot)) return IdCheck.IGNORE
        when (app.isAggregator(id.slot, id.aggregatorIndex)) {
            null -> return IdCheck.IGNORE
            false -> return IdCheck.REJECT
            true -> {}
        }
        if (held.containsKey(id.slot to id.aggregatorIndex)) return IdCheck.IGNORE
        return IdCheck.TRACK
    }

    private fun handleMessage(peerId: PeerId, message: ProofBroadcastMessage) {
        val id = message.id
        if (id !in aggregates) {
            when (checkAggregateId(id)) {
                IdCheck.TRACK -> aggregates[id] = Aggregate(id)
                IdCheck.IGNORE -> {
                    if (message.piece != null) stats.received("untracked")
                    return
                }
                IdCheck.REJECT -> {
                    if (message.piece != null) stats.received("untracked")
                    penalize(peerId, null, "ineligible_aggregator")
                    return
                }
            }
        }
        boundHeaderlessAggregates(peerId, id)
        val aggregate = aggregates[id] ?: return
        if (aggregate.peer(peerId).banned) {
            if (message.piece != null) stats.received("ignored")
            return
        }
        val carriedChunk = message.piece != null
        if (message.piece != null && !handlePiece(peerId, id, message.piece)) return
        message.metadata?.let { handleMetadata(peerId, id, it, carriedChunk) }
    }

    /**
     * Of the aggregates with the slot and aggregator of [id] whose header we don't hold,
     * [peerId] only counts as a peer of [id], the one it sent a message about last. Aggregates
     * no peer is left of are dropped, which bounds what peers can make us track.
     */
    private fun boundHeaderlessAggregates(peerId: PeerId, id: AggregateId) {
        if (held.containsKey(id.slot to id.aggregatorIndex)) return
        val iterator = aggregates.entries.iterator()
        while (iterator.hasNext()) {
            val (otherId, other) = iterator.next()
            if (otherId == id || otherId.slot != id.slot || otherId.aggregatorIndex != id.aggregatorIndex) continue
            if (other.peers.remove(peerId) == null) continue
            other.forgetRequestsTo(peerId)
            if (other.peers.isEmpty() && other.header is HeaderState.Unknown) iterator.remove()
        }
    }

    /** Handles a piece of an aggregate we track; returns whether the rest of the message is handled. */
    private fun handlePiece(peerId: PeerId, id: AggregateId, piece: AggregatePiece): Boolean {
        val aggregate = aggregates[id] ?: return false
        val chunk = piece.chunk
        val index = chunk.index
        // The index bound is load-bearing: the inclusion proof only covers its low bits
        if (index >= TOTAL_PROOF_CHUNKS) {
            stats.received("invalid")
            penalize(peerId, id, "chunk_index_out_of_bounds")
            return false
        }
        val signedHeader = piece.signedHeader
        if (signedHeader != null) stats.headersReceived++
        when (val header = aggregate.header) {
            is HeaderState.Held -> return handleChunk(peerId, id, chunk, false)
            is HeaderState.Unknown -> {
                if (signedHeader == null) {
                    // The peer took us to hold the header; we get it from another peer
                    stats.received("no_header")
                    return false
                }
                if (aggregate.peer(peerId).receivedFrom.has(index)) {
                    stats.received("repeated")
                    penalize(peerId, id, "duplicate_chunk")
                    return false
                }
                if (!headerMatchesId(signedHeader, id)) {
                    penalize(peerId, id, "header_mismatch")
                    return false
                }
                // A header is only kept with a valid chunk: check the cheap chunk before the signature
                if (!chunk.verifyInclusionProof(signedHeader.message.proofChunksRoot)) {
                    stats.received("invalid")
                    penalize(peerId, id, "invalid_chunk")
                    return false
                }
                aggregate.peer(peerId).receivedFrom = aggregate.peer(peerId).receivedFrom or bit(index)
                aggregate.header = HeaderState.Verifying(peerId, now(), signedHeader, mutableListOf(PendingPiece(peerId, signedHeader, chunk)))
                verifyHeader(id, peerId, signedHeader)
                return true
            }
            is HeaderState.Verifying -> {
                val aggregatePeer = aggregate.peer(peerId)
                if (aggregatePeer.receivedFrom.has(index)) {
                    stats.received("repeated")
                    penalize(peerId, id, "duplicate_chunk")
                    return false
                }
                if (signedHeader != null && !headerMatchesId(signedHeader, id)) {
                    penalize(peerId, id, "header_mismatch")
                    return false
                }
                if (header.pending.size >= config.maxPendingPieces) {
                    stats.received("ignored")
                    return false
                }
                aggregatePeer.receivedFrom = aggregatePeer.receivedFrom or bit(index)
                header.pending += PendingPiece(peerId, signedHeader, chunk)
                return true
            }
        }
    }

    private fun verifyHeader(id: AggregateId, from: PeerId, signedHeader: SignedAggregateHeader) {
        val verdict = try {
            app.verifyHeader(signedHeader)
        } catch (e: Exception) {
            CompletableFuture.failedFuture(e)
        }
        verdict.whenComplete { result, error ->
            scheduler.execute {
                onHeaderVerified(id, from, signedHeader, if (error != null) HeaderVerdict.IGNORED else result)
                afterEvent()
            }
        }
    }

    /** Handles a chunk of an aggregate whose header we hold; returns whether the chunk is valid. */
    private fun handleChunk(peerId: PeerId, id: AggregateId, chunk: ProofChunk, noted: Boolean): Boolean {
        val aggregate = aggregates[id] ?: return false
        val header = aggregate.header as? HeaderState.Held ?: return false
        val index = chunk.index
        val aggregatePeer = aggregate.peer(peerId)
        if (aggregatePeer.banned) {
            stats.received("ignored")
            return false
        }
        if (!noted) {
            if (aggregatePeer.receivedFrom.has(index)) {
                stats.received("repeated")
                penalize(peerId, id, "duplicate_chunk")
                return false
            }
            aggregatePeer.receivedFrom = aggregatePeer.receivedFrom or bit(index)
        }
        val local = aggregate.chunks[index]
        val valid = when (local) {
            is Chunk.Valid -> local.chunk == chunk
            is Chunk.Unknown -> chunk.verifyInclusionProof(header.signedHeader.message.proofChunksRoot)
        }
        if (!valid) {
            stats.received("invalid")
            penalize(peerId, id, "invalid_chunk")
            return false
        }
        // A peer that holds a chunk verified it against the header
        aggregatePeer.knowsHeader = true
        if (local is Chunk.Unknown) {
            stats.received("valid")
            aggregate.chunks[index] = Chunk.Valid(chunk)
            aggregate.onChunkValid(index, peerId)
        } else {
            stats.received("duplicate")
        }
        return true
    }

    private fun handleMetadata(peerId: PeerId, id: AggregateId, metadata: ProofChunkMetadata, carriedChunk: Boolean) {
        val aggregate = aggregates[id] ?: return
        val aggregatePeer = aggregate.peer(peerId)
        if (aggregatePeer.banned) return
        val previous = aggregatePeer.has
        if (previous != null && previous and metadata.have.inv() != 0L) {
            penalize(peerId, id, "lost_chunk")
            return
        }
        aggregatePeer.has = metadata.have
        if (metadata.have != 0L) aggregatePeer.knowsHeader = true

        // Serve the requests right away
        val send = mutableListOf<Int>()
        for (index in 0 until TOTAL_PROOF_CHUNKS) {
            if (!metadata.request.has(index)) continue
            if (metadata.have.has(index) || aggregatePeer.receivedFrom.has(index)) {
                penalize(peerId, id, "request_for_held_chunk")
                return
            }
            if (aggregate.chunks[index] is Chunk.Valid && !aggregatePeer.sentTo.has(index)) send += index
        }
        if (aggregate.invalid) return
        if (send.isNotEmpty() && peers[peerId]?.sender == true) {
            val have = aggregate.have()
            for (index in send) {
                if (!roomForChunk(peerId)) {
                    stats.chunksHeldBack++
                    continue
                }
                if (!aggregate.send(peerId, have, null, index)) break
                stats.chunksServed++
            }
        }
        if (carriedChunk) {
            // The peer is pushing chunks: leave the answer to the next coalesced announcement
            aggregate.announcementPending = true
        } else if (peers[peerId]?.sender == true) {
            aggregate.announceTo(peerId, aggregate.have())
        }
    }

    /** Handles the verdict on the header [from] sent; [signedHeader] is `null` when giving up on it. */
    private fun onHeaderVerified(id: AggregateId, from: PeerId, signedHeader: SignedAggregateHeader?, verdict: HeaderVerdict) {
        val aggregate = aggregates[id] ?: return
        val state = aggregate.header as? HeaderState.Verifying ?: return
        // The verdict on a header we gave up on
        if (state.from != from || (signedHeader != null && signedHeader !== state.signedHeader)) return
        aggregate.header = HeaderState.Unknown
        val pending = state.pending

        if (verdict == HeaderVerdict.VALID) {
            if (held[id.slot to id.aggregatorIndex].let { it != null && it != id.headerRoot }) {
                // We hold the header of another aggregate of this slot and aggregator by now
                aggregates.remove(id)
                return
            }
            aggregate.header = HeaderState.Held(state.signedHeader)
            // The peers whose chunks waited hold the header: they sent it, or took us to hold it
            pending.forEach { aggregate.peer(it.peerId).knowsHeader = true }
            onHeaderHeld(id)
            pending.forEach { handleChunk(it.peerId, id, it.chunk, true) }
            markCovered(id)
            requestsPending = true
        } else {
            pending.removeIf { it.peerId == from }
            aggregate.peers[from]?.let { it.receivedFrom = 0L }
            if (verdict == HeaderVerdict.INVALID) penalize(from, id, "invalid_header")
            verifyNextPendingHeader(id, pending)
        }
    }

    /** Has the next header among [pending] checked; drops the pieces if none carries one. */
    private fun verifyNextPendingHeader(id: AggregateId, pending: MutableList<PendingPiece>) {
        while (true) {
            val aggregate = aggregates[id] ?: return
            val piece = pending.firstOrNull { it.signedHeader != null && aggregate.peers[it.peerId]?.banned != true }
            if (piece == null) {
                pending.forEach {
                    stats.received("no_header")
                    aggregate.peers[it.peerId]?.let { p -> p.receivedFrom = p.receivedFrom and bit(it.chunk.index).inv() }
                }
                return
            }
            val signedHeader = piece.signedHeader!!
            if (!piece.chunk.verifyInclusionProof(signedHeader.message.proofChunksRoot)) {
                stats.received("invalid")
                pending.removeIf { it.peerId == piece.peerId }
                penalize(piece.peerId, id, "invalid_chunk")
                continue
            }
            aggregate.header = HeaderState.Verifying(piece.peerId, now(), signedHeader, pending)
            verifyHeader(id, piece.peerId, signedHeader)
            return
        }
    }

    private fun onHeaderHeld(id: AggregateId) {
        held[id.slot to id.aggregatorIndex] = id.headerRoot
        aggregates.keys.removeIf { it != id && it.slot == id.slot && it.aggregatorIndex == id.aggregatorIndex }
    }

    private fun onAggregateVerified(id: AggregateId, outcome: AggregateOutcome) {
        val aggregate = aggregates[id] ?: return
        when (outcome) {
            AggregateOutcome.VALID -> {
                aggregate.valid = true
                markCoveredBy(id)
            }
            AggregateOutcome.INVALID -> {
                logger.debug("Aggregate {} is invalid, its chunks are no longer disseminated", id)
                aggregate.invalid = true
                aggregate.announcementPending = false
            }
        }
    }

    /** Stops requesting the chunks of the aggregates the valid aggregate [id] covers. */
    private fun markCoveredBy(id: AggregateId) {
        val valid = aggregates[id]?.takeIf { it.valid }?.heldHeader() ?: return
        aggregates.forEach { (otherId, other) ->
            val header = other.heldHeader()
            if (otherId != id && !other.complete && header != null && app.covers(valid.message, header.message)) other.covered = true
        }
    }

    private fun markCovered(id: AggregateId) {
        val aggregate = aggregates[id] ?: return
        val header = aggregate.heldHeader() ?: return
        val covered = aggregates.any { (otherId, other) ->
            val valid = other.heldHeader()
            otherId != id && other.valid && valid != null && app.covers(valid.message, header.message)
        }
        if (covered) aggregate.covered = !aggregate.complete
    }

    private fun cleanUp() {
        val iterator = aggregates.values.iterator()
        while (iterator.hasNext()) {
            val aggregate = iterator.next()
            if (app.isTrackedSlot(aggregate.id.slot)) continue
            if (!aggregate.complete) stats.aggregatesIncomplete++
            iterator.remove()
        }
        held.keys.removeIf { (slot, _) -> !app.isTrackedSlot(slot) }
        peers.values.removeIf { !it.keep }
        aggregates.values.forEach { a -> a.peers.keys.removeIf { it !in peers } }
    }

    private fun tryInformNewPeer(peerId: PeerId) {
        if (peers[peerId]?.sender != true) return
        for (aggregate in aggregates.values) {
            // The peer may have reconnected: what we queued for it before may not have arrived
            aggregate.peers[peerId]?.let { p ->
                p.announced = null
                p.knowsHeader = (p.has ?: 0L) != 0L || p.receivedFrom != 0L
            }
            aggregate.announceTo(peerId, aggregate.have())
            // The chunks not pushed to enough peers yet, as when we published with few peers
            aggregate.pushChunks((0 until TOTAL_PROOF_CHUNKS).toMutableList())
        }
        requestsPending = true
    }

    private fun flushAnnouncements() {
        val now = now()
        var flushed = false
        for (aggregate in aggregates.values) {
            if (aggregate.announcementPending && aggregate.announcementDue(now)) {
                aggregate.announcementPending = false
                aggregate.lastAnnounced = now
                // May set announcementPending again, for the peers it was held back from
                aggregate.announce()
                flushed = true
            }
        }
        if (flushed && config.alignAnnouncements) lastAnnouncementFlush = now
    }

    private fun requestMissingChunks() {
        val now = now()
        val busy = if (config.requestLeastBusyPeer) outstandingRequests(now) else null
        aggregates.values.forEach { it.requestMissingChunks(now, busy) }
    }

    /** The requests outstanding with each peer, over all aggregates. */
    private fun outstandingRequests(now: Long): MutableMap<PeerId, Int> {
        val outstanding = mutableMapOf<PeerId, Int>()
        for (aggregate in aggregates.values) {
            if (!aggregate.requestsChunks()) continue
            val timeout = aggregate.requestTimeout()
            for (chunk in aggregate.chunks) {
                val from = (chunk as? Chunk.Unknown)?.requestedFrom ?: continue
                if (now - chunk.requestedAt < timeout) outstanding.merge(from, 1, Int::plus)
            }
        }
        return outstanding
    }

    private fun roomForChunk(peerId: PeerId) = config.maxQueuedForChunks.let { it == null || channel.queued(peerId) < it }

    private fun roomForAnnouncement(peerId: PeerId) = config.maxQueuedForAnnouncements.let { it == null || channel.queued(peerId) < it }

    private fun penalize(peerId: PeerId, id: AggregateId?, reason: String) {
        if (id != null) {
            aggregates[id]?.let {
                it.peer(peerId).banned = true
                it.forgetRequestsTo(peerId)
            }
        }
        stats.penalties.merge(reason, 1, Long::plus)
        app.onPeerPenalized(peerId, reason)
    }

    private fun doPublish(header: SignedAggregateHeader, chunks: List<ProofChunk>) {
        val id = header.message.id
        if (!app.isTrackedSlot(id.slot)) return
        require(chunks.size == TOTAL_PROOF_CHUNKS) { "Expected $TOTAL_PROOF_CHUNKS chunks, got ${chunks.size}" }
        require(chunks.withIndex().all { (i, c) -> c.index == i }) { "Chunks out of order" }
        if (held[id.slot to id.aggregatorIndex].let { it != null && it != id.headerRoot }) {
            logger.warn("Not publishing {}, as we hold another aggregate of its aggregator", id)
            return
        }
        val aggregate = aggregates.getOrPut(id) { Aggregate(id) }
        aggregate.header = HeaderState.Held(header)
        val newChunks = mutableListOf<Int>()
        chunks.forEachIndexed { i, chunk ->
            if (aggregate.chunks[i] !is Chunk.Valid) {
                aggregate.chunks[i] = Chunk.Valid(chunk)
                newChunks += i
            }
        }
        aggregate.valid = true
        if (!aggregate.complete) {
            aggregate.complete = true
            stats.aggregatesCompleted++
        }
        aggregate.pushChunks(newChunks)
        // Tell our peers what we have right away, so that they request what we don't push
        aggregate.announce()
        onHeaderHeld(id)
        markCoveredBy(id)
    }

    private fun headerMatchesId(header: SignedAggregateHeader, id: AggregateId) =
        header.message.slot == id.slot && header.message.aggregatorIndex == id.aggregatorIndex && header.message.root == id.headerRoot

    // ------------------------------------------------------------------ aggregate state

    private sealed class HeaderState {
        object Unknown : HeaderState()

        class Verifying(
            val from: PeerId,
            val since: Long,
            val signedHeader: SignedAggregateHeader,
            val pending: MutableList<PendingPiece>
        ) : HeaderState()

        class Held(val signedHeader: SignedAggregateHeader) : HeaderState()
    }

    private class PendingPiece(val peerId: PeerId, val signedHeader: SignedAggregateHeader?, val chunk: ProofChunk)

    private sealed class Chunk {
        class Unknown(var requestedFrom: PeerId? = null, var requestedAt: Long = 0) : Chunk()

        class Valid(val chunk: ProofChunk) : Chunk() {
            var encoded: ByteArray? = null
            var encodedWithHeader: ByteArray? = null
            var pushes = 0
        }
    }

    /** What we know about a peer regarding an aggregate. */
    private class AggregatePeer {
        var has: Long? = null
        var sentTo = 0L
        var receivedFrom = 0L
        var announced: Long? = null
        var pushes = 0
        var banned = false
        var knowsHeader = false

        fun knownChunks() = sentTo or receivedFrom or (has ?: 0L)
        fun knows(index: Int) = knownChunks().has(index)
    }

    private class PushCandidate(val peerId: PeerId, var queued: Int, var remainingPushes: Int, var skip: Long)

    private class RequestCandidate(val peerId: PeerId, val has: Long, var outstanding: Int, var request: Long = 0L)

    private inner class Aggregate(val id: AggregateId) {
        val objectId = id.encode()
        var header: HeaderState = HeaderState.Unknown
        val chunks: Array<Chunk> = Array(TOTAL_PROOF_CHUNKS) { Chunk.Unknown() }
        val trackedSince = now()
        val peers = mutableMapOf<PeerId, AggregatePeer>()
        var complete = false
        var invalid = false
        var valid = false
        var covered = false
        var announcementPending = false
        var lastAnnounced: Long? = null
        var firstChunkAt: Long? = null
        var requestRetryAt: Long? = null

        fun peer(peerId: PeerId) = peers.getOrPut(peerId) { AggregatePeer() }

        fun heldHeader() = (header as? HeaderState.Held)?.signedHeader

        private val announcedAt get() = if (config.alignAnnouncements) lastAnnouncementFlush else lastAnnounced

        fun announcementDue(now: Long) = complete || announcedAt.let { it == null || now - it >= announceInterval }

        fun nextWake(now: Long): Long? {
            val announceAt = announcedAt?.takeIf { announcementPending && !announcementDue(now) }?.plus(announceInterval)
            val headerTimeoutAt = (header as? HeaderState.Verifying)?.let { it.since + headerVerificationTimeout }
            return listOfNotNull(announceAt, headerTimeoutAt, nextRequestAt(now)).minOrNull()
        }

        fun requestsChunks() = !complete && !invalid && !covered && header !is HeaderState.Verifying

        fun nextRequestAt(now: Long): Long? {
            if (!requestsChunks()) return null
            val requestAt = trackedSince + requestDelay
            if (now < requestAt) return requestAt
            val timeout = requestTimeout()
            return chunks.mapNotNull { (it as? Chunk.Unknown)?.takeIf { c -> c.requestedFrom != null }?.let { c -> c.requestedAt + timeout } }
                .plus(listOfNotNull(requestRetryAt))
                .filter { it > now }
                .minOrNull()
        }

        fun have(): Long {
            var have = 0L
            chunks.forEachIndexed { i, c -> if (c is Chunk.Valid) have = have or bit(i) }
            return have
        }

        fun forgetRequestsTo(peerId: PeerId) {
            chunks.forEach { if (it is Chunk.Unknown && it.requestedFrom == peerId) it.requestedFrom = null }
        }

        fun onChunkValid(index: Int, from: PeerId) {
            if (firstChunkAt == null) firstChunkAt = now()
            pushChunks(mutableListOf(index))
            announcementPending = !invalid
            val signedHeader = heldHeader() ?: return
            if (complete || chunks.any { it !is Chunk.Valid }) return
            complete = true
            stats.aggregatesCompleted++
            val proof = ProofChunks.reassemble(chunks.map { (it as Chunk.Valid).chunk.chunk })
            if (proof == null) {
                logger.debug("Aggregate {} from {} has non-canonical chunks", id, from)
                onAggregateVerified(id, AggregateOutcome.INVALID)
                return
            }
            val outcome = try {
                app.onAggregate(signedHeader, proof)
            } catch (e: Exception) {
                CompletableFuture.failedFuture(e)
            }
            outcome.whenComplete { result, error ->
                scheduler.execute {
                    onAggregateVerified(id, if (error != null) AggregateOutcome.INVALID else result)
                    afterEvent()
                }
            }
        }

        fun encodedChunk(index: Int, withHeader: Boolean): ByteArray? {
            val signedHeader = heldHeader() ?: return null
            val chunk = chunks[index] as? Chunk.Valid ?: return null
            if (!config.cacheEncodedPieces) {
                return ProofBroadcastWire.encodePiece(AggregatePiece(if (withHeader) signedHeader else null, chunk.chunk))
            }
            return if (withHeader) {
                chunk.encodedWithHeader ?: ProofBroadcastWire.encodePiece(AggregatePiece(signedHeader, chunk.chunk)).also { chunk.encodedWithHeader = it }
            } else {
                chunk.encoded ?: ProofBroadcastWire.encodePiece(AggregatePiece(null, chunk.chunk)).also { chunk.encoded = it }
            }
        }

        /**
         * Queues for [peerId] the valid chunk at [chunk], if any, and our metadata, that we have
         * [have] and request [request], if the peer doesn't know it. The chunk carries the header
         * unless the peer is known to hold it. Returns whether a message was queued.
         */
        fun send(peerId: PeerId, have: Long, request: Long?, chunk: Int?): Boolean {
            val withHeader = chunk != null && peers[peerId]?.knowsHeader != true
            val encodedChunk = chunk?.let { encodedChunk(it, withHeader) ?: return false }
            val aggregatePeer = peer(peerId)
            // A node that holds no chunk has nothing to announce, and only sends metadata to request
            val announce = request != null || (have != 0L && aggregatePeer.announced != have)
            val metadata = if (announce) ProofChunkMetadata(have, request ?: 0L) else null
            if (metadata == null && encodedChunk == null) return false
            if (!channel.send(peerId, ProofBroadcastWire.encode(id, metadata, encodedChunk))) {
                stats.sendErrors++
                return false
            }
            stats.bytesSent += (if (metadata != null) ProofChunkMetadata.SIZE else 0) + (encodedChunk?.size ?: 0)
            if (chunk != null) {
                aggregatePeer.sentTo = aggregatePeer.sentTo or bit(chunk)
                if (withHeader) {
                    // The stream delivers in order: the peer has the header before anything we send next
                    aggregatePeer.knowsHeader = true
                    stats.headersSent++
                }
            }
            if (announce) aggregatePeer.announced = have
            return true
        }

        /**
         * Pushes the valid chunks at [indices] to peers not known to have them, until each went
         * to [ProofBroadcastConfig.pushPeers] peers, one peer at a time: every chunk is pushed to
         * a first peer before any is pushed to a second, the least pushed chunks first. Peers
         * with the shortest send queues are preferred, and none gets more than its share.
         */
        fun pushChunks(indices: MutableList<Int>) {
            if (invalid) return
            firstChunkAt?.let { if (now() - it >= pushPhase) return }
            indices.retainAll { (chunks[it] as? Chunk.Valid)?.let { c -> c.pushes < config.pushPeers } == true }
            if (indices.isEmpty()) return

            val peerCount = this@ProofBroadcast.peers.values.count { it.sender }
            val maxPushes = maxPushesPerPeer(peerCount)
            val single = indices.singleOrNull()
            val unknown = AggregatePeer()
            val candidates = this@ProofBroadcast.peers.filter { it.value.sender }.mapNotNull { (peerId, _) ->
                val aggregatePeer = peers[peerId] ?: unknown
                val remaining = maxPushes - aggregatePeer.pushes
                when {
                    aggregatePeer.banned || remaining <= 0 -> null
                    single != null && aggregatePeer.knows(single) -> null
                    else -> PushCandidate(peerId, channel.queued(peerId), remaining, if (single != null) 0L else aggregatePeer.knownChunks())
                }
            }.toMutableList()
            if (candidates.isEmpty()) return
            // Ties between peers with equal queues are broken randomly
            candidates.shuffle(random)

            val have = have()
            repeat(config.pushPeers) {
                indices.shuffle(random)
                indices.sortBy { (chunks[it] as? Chunk.Valid)?.pushes ?: Int.MAX_VALUE }
                indices.retainAll { pushChunkToOne(it, candidates, have) }
                if (indices.isEmpty()) return
            }
        }

        private fun pushChunkToOne(index: Int, candidates: List<PushCandidate>, have: Long): Boolean {
            val chunk = chunks[index] as? Chunk.Valid ?: return false
            if (chunk.pushes >= config.pushPeers) return false
            while (true) {
                val candidate = candidates.filter { it.remainingPushes > 0 && !it.skip.has(index) }.minByOrNull { it.queued } ?: return false
                candidate.skip = candidate.skip or bit(index)
                if (!roomForChunk(candidate.peerId)) {
                    stats.chunksHeldBack++
                    candidate.remainingPushes = 0
                    continue
                }
                // If the chunk can't be sent to the peer, it is pushed to another one instead
                if (send(candidate.peerId, have, null, index)) {
                    stats.chunksPushed++
                    candidate.queued++
                    candidate.remainingPushes--
                    peers[candidate.peerId]?.let { it.pushes++ }
                    chunk.pushes++
                    return true
                }
            }
        }

        fun announce() {
            val have = have()
            this@ProofBroadcast.peers.filter { it.value.sender }.keys.forEach { announceTo(it, have) }
        }

        fun announceTo(peerId: PeerId, have: Long) {
            if (invalid || have == 0L) return
            val aggregatePeer = peers[peerId]
            if (aggregatePeer != null && (aggregatePeer.banned || aggregatePeer.announced == have)) return
            if (!roomForAnnouncement(peerId)) {
                stats.announcementsHeldBack++
                // Tried again at the next announcement
                announcementPending = true
                return
            }
            if (send(peerId, have, null, null)) stats.announcementsSent++
        }

        fun requestTimeout(): Long {
            val chunkLength = chunks.mapNotNull { (it as? Chunk.Valid)?.chunk?.chunk?.size }.maxOrNull() ?: 0
            return config.requestTimeout.toNanos() + config.requestTimeoutPerByte.toNanos() * chunkLength
        }

        /**
         * Requests the chunks we lack from peers that announced them, once [requestDelay] passed:
         * each from one peer, the rarest first, and again from another peer once the request
         * timed out. While we hold no header, a single chunk is requested: it brings the header.
         */
        fun requestMissingChunks(now: Long, busy: MutableMap<PeerId, Int>?) {
            if (!requestsChunks() || now - trackedSince < requestDelay) return
            requestRetryAt = null
            val holdsHeader = header is HeaderState.Held
            val timeout = requestTimeout()
            val missing = mutableListOf<Int>()
            val outstanding = mutableMapOf<PeerId, Int>()
            chunks.forEachIndexed { index, chunk ->
                if (chunk !is Chunk.Unknown) return@forEachIndexed
                val from = chunk.requestedFrom
                if (from != null && now - chunk.requestedAt < timeout) {
                    outstanding.merge(from, 1, Int::plus)
                } else {
                    missing += index
                }
            }
            if (missing.isEmpty() || (!holdsHeader && outstanding.isNotEmpty())) return
            var missingBits = 0L
            missing.forEach { missingBits = missingBits or bit(it) }

            val candidates = this@ProofBroadcast.peers.filter { it.value.sender }.mapNotNull { (peerId, _) ->
                val aggregatePeer = peers[peerId] ?: return@mapNotNull null
                val has = aggregatePeer.has ?: return@mapNotNull null
                if (aggregatePeer.banned || has and missingBits == 0L) null else RequestCandidate(peerId, has, outstanding[peerId] ?: 0)
            }.toMutableList()
            if (candidates.all { it.outstanding >= config.maxRequestsPerPeer }) return
            candidates.shuffle(random)
            missing.shuffle(random)
            // The chunks the fewest peers have first, so that their holders are not busy with others
            val holders = missing.associateWith { index -> candidates.count { it.has.has(index) } }
            missing.sortBy { holders[it] }

            var requests = 0
            for (index in missing) {
                if (!holdsHeader && requests >= 1) break
                val timedOut = (chunks[index] as? Chunk.Unknown)?.requestedFrom
                val chosen = candidates
                    .filter { it.outstanding < config.maxRequestsPerPeer && it.has.has(index) }
                    .minWithOrNull(compareBy<RequestCandidate>({ it.peerId == timedOut }, { it.outstanding }, { busy?.get(it.peerId) ?: 0 })) ?: continue
                chosen.outstanding++
                busy?.merge(chosen.peerId, 1, Int::plus)
                chosen.request = chosen.request or bit(index)
                requests++
            }

            val have = have()
            for (candidate in candidates) {
                if (candidate.request == 0L) continue
                if (!send(candidate.peerId, have, candidate.request, null)) {
                    // No peer tells us once the queue has room again: try again in a while
                    requestRetryAt = now + requestRetryDelay
                    continue
                }
                for (index in 0 until TOTAL_PROOF_CHUNKS) {
                    if (!candidate.request.has(index)) continue
                    val chunk = chunks[index] as? Chunk.Unknown ?: continue
                    stats.requestsSent++
                    if (chunk.requestedFrom != null) stats.requestsRetried++
                    chunk.requestedFrom = candidate.peerId
                    chunk.requestedAt = now
                }
            }
        }
    }

    /** The most chunks of an aggregate pushed to one peer: [ProofBroadcastConfig.maxPushShare] times its even share. */
    private fun maxPushesPerPeer(peerCount: Int): Int {
        val total = TOTAL_PROOF_CHUNKS * config.pushPeers * config.maxPushShare
        val count = maxOf(peerCount, 1)
        return (total + count - 1) / count
    }

    companion object {
        /**
         * Subscribes [waggle] to [topic] in application-driven mode and runs a [ProofBroadcast]
         * on it. Waggle's maximum message size must allow [ProofBroadcastWire.MAX_MESSAGE_SIZE].
         */
        fun subscribe(
            waggle: Waggle,
            topic: String,
            app: ProofBroadcastApplication,
            config: ProofBroadcastConfig = ProofBroadcastConfig(),
            random: Random = Random()
        ): CompletableFuture<ProofBroadcast> {
            require(waggle.config.maxProtobufSize >= ProofBroadcastWire.MAX_MESSAGE_SIZE) {
                "Waggle maxProtobufSize must be at least ${ProofBroadcastWire.MAX_MESSAGE_SIZE}"
            }
            val engine = ProofBroadcast(app, config, random)
            return waggle.subscribe(topic, engine).thenApply { channel ->
                checkNotNull(channel) { "Already subscribed to $topic" }
                waggle.scheduler.execute { engine.attach(channel) }
                engine
            }
        }
    }
}
