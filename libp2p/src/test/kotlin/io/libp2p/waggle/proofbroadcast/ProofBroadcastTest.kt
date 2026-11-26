package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.proofbroadcast.ProofChunks.ALL_CHUNKS
import io.libp2p.waggle.proofbroadcast.ProofChunks.TOTAL_PROOF_CHUNKS
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.util.Random

/**
 * The dissemination rules of the EIP draft, one engine on a recording channel and a virtual
 * clock. Most tests mirror those of `waggle_handlers/aggregate.rs` in the Lighthouse branch.
 */
class ProofBroadcastTest {

    private val scheduler = VirtualScheduler()
    private val channel = RecordingTopicChannel(scheduler)
    private val app = TestProofBroadcastApp().also { it.clock = { scheduler.now } }
    private val config = ProofBroadcastConfig()
    private val engine = ProofBroadcast(app, config, Random(1)).also {
        it.attach(channel)
        scheduler.runDue()
    }
    private val agg = TestAggregates.create(slot = 10, aggregatorIndex = 3)

    private fun addPeer(): PeerId {
        val peer = PeerId.random()
        channel.subscribed += peer
        engine.onPeerSubscribed(peer)
        engine.onReceiveStreamOpened(peer)
        scheduler.runDue()
        channel.sent.removeIf { it.first == peer }
        return peer
    }

    private fun receive(
        from: PeerId,
        metadata: ProofChunkMetadata? = null,
        chunk: Int? = null,
        withHeader: Boolean = false,
        aggregate: TestAggregate = agg,
        header: SignedAggregateHeader = aggregate.header,
        proofChunk: ProofChunk? = chunk?.let { aggregate.chunks[it] },
        id: AggregateId = aggregate.id
    ) {
        val piece = proofChunk?.let { ProofBroadcastWire.encodePiece(AggregatePiece(if (withHeader) header else null, it)) }
        engine.onMessage(from, ProofBroadcastWire.encode(id, metadata, piece))
        scheduler.runDue()
    }

    private fun bits(vararg indices: Int) = indices.fold(0L) { b, i -> b or (1L shl i) }
    private fun bits(indices: IntRange) = indices.fold(0L) { b, i -> b or (1L shl i) }
    private fun indices(bitmap: Long) = (0 until TOTAL_PROOF_CHUNKS).filter { (bitmap shr it) and 1L == 1L }

    /** The chunks sent to [peer], with whether each carried the header, and forgets them. */
    private fun chunksSent(peer: PeerId) = channel.take(peer).mapNotNull { m -> m.piece?.let { it.chunk.index to (it.signedHeader != null) } }

    private fun requestsSent(peer: PeerId) = channel.take(peer).mapNotNull { it.metadata?.request?.takeIf { r -> r != 0L } }.flatMap { indices(it) }

    private fun state(aggregate: TestAggregate = agg) = engine.aggregateState(aggregate.id)

    private fun publish(aggregate: TestAggregate = agg) {
        engine.publish(aggregate.header, aggregate.chunks)
        scheduler.runDue()
    }

    private fun millis(ms: Long) = scheduler.advanceByMillis(ms)

    // ----------------------------------------------------------------- push

    @Test
    fun `a published chunk is pushed to two peers`() {
        val peers = (1..3).map { addPeer() }

        publish()

        val pushed = peers.associateWith { chunksSent(it).map { c -> c.first } }
        (0 until TOTAL_PROOF_CHUNKS).forEach { index ->
            assertThat(pushed.values.count { index in it }).describedAs("pushes of chunk $index").isEqualTo(config.pushPeers)
        }
        assertThat(engine.stats.chunksPushed).isEqualTo(TOTAL_PROOF_CHUNKS * 2L)
    }

    @Test
    fun `a chunk is not pushed to a peer known to have it`() {
        val a = addPeer()
        val b = addPeer()
        val c = addPeer()
        receive(a, ProofChunkMetadata(have = bits(0 until 32)))

        publish()

        assertThat(chunksSent(a).map { it.first }).allMatch { it >= 32 }
        assertThat(chunksSent(b).size + chunksSent(c).size).isGreaterThanOrEqualTo(32 * 2)
    }

    @Test
    fun `without the cache the same messages are sent`() {
        fun sentBy(cache: Boolean): List<ByteArray> {
            val scheduler = VirtualScheduler()
            val channel = RecordingTopicChannel(scheduler)
            val engine = ProofBroadcast(TestProofBroadcastApp(), ProofBroadcastConfig(cacheEncodedPieces = cache), Random(1))
            engine.attach(channel)
            val peers = (1..3).map { PeerId(ByteArray(32) { b -> (it + b).toByte() }) }
            peers.forEach {
                channel.subscribed += it
                engine.onPeerSubscribed(it)
                engine.onReceiveStreamOpened(it)
            }
            engine.publish(agg.header, agg.chunks)
            scheduler.runDue()
            return channel.sent.map { it.second.pieces ?: ByteArray(0) }
        }

        val cached = sentBy(true)
        val uncached = sentBy(false)
        assertThat(uncached).hasSameSizeAs(cached)
        cached.zip(uncached).forEach { (a, b) -> assertThat(b).isEqualTo(a) }
    }

    @Test
    fun `the header is sent with the first chunk to each peer only`() {
        val peers = (1..3).map { addPeer() }

        publish()

        peers.forEach { peer ->
            val sent = chunksSent(peer)
            assertThat(sent).isNotEmpty()
            assertThat(sent.first().second).isTrue()
            assertThat(sent.drop(1)).allMatch { !it.second }
        }
        assertThat(engine.stats.headersSent).isEqualTo(3)
    }

    @Test
    fun `every chunk is pushed once before any is pushed twice`() {
        (1..4).forEach { addPeer() }

        publish()

        val order = channel.takeAll().mapNotNull { it.second.piece?.chunk?.index }
        assertThat(order.take(TOTAL_PROOF_CHUNKS).toSet()).hasSize(TOTAL_PROOF_CHUNKS)
    }

    @Test
    fun `pushes of a published aggregate are spread over the peers`() {
        val peers = (1..8).map { addPeer() }

        publish()

        // 64 chunks x 2 pushes over 8 peers is 16 each; a peer gets twice its share at most
        val counts = peers.map { chunksSent(it).size }
        assertThat(counts).allMatch { it <= 32 }
        assertThat(counts.sum()).isEqualTo(128)
    }

    @Test
    fun `peers with shorter send queues are pushed to first`() {
        val busy = addPeer()
        val idle1 = addPeer()
        val idle2 = addPeer()
        channel.queuedOf[busy] = 1000
        receive(idle1, chunk = 0, withHeader = true)

        // chunk 0 was pushed to the idle peer that does not have it, and to the busy one
        assertThat(chunksSent(idle2).map { it.first }).containsExactly(0)
        assertThat(chunksSent(busy).map { it.first }).containsExactly(0)
    }

    @Test
    fun `a received chunk is pushed on with the header to peers that lack it`() {
        val a = addPeer()
        val b = addPeer()
        val c = addPeer()

        receive(a, chunk = 7, withHeader = true)

        assertThat(state()!!.chunks).isEqualTo(1)
        assertThat(chunksSent(a)).isEmpty()
        assertThat(chunksSent(b)).containsExactly(7 to true)
        assertThat(chunksSent(c)).containsExactly(7 to true)
    }

    @Test
    fun `a full queue pushes the chunk to another peer instead`() {
        val a = addPeer()
        val b = addPeer()
        val c = addPeer()
        channel.full += a

        publish()

        assertThat(chunksSent(a)).isEmpty()
        assertThat(chunksSent(b)).hasSize(TOTAL_PROOF_CHUNKS)
        assertThat(chunksSent(c)).hasSize(TOTAL_PROOF_CHUNKS)
    }

    @Test
    fun `chunks are not pushed after the push phase`() {
        val a = addPeer()
        val b = addPeer()
        receive(a, chunk = 0, withHeader = true)
        assertThat(chunksSent(b).map { it.first }).containsExactly(0)

        millis(config.pushPhase.toMillis())
        receive(a, chunk = 1)
        millis(config.announceInterval.toMillis())

        assertThat(state()!!.chunks).isEqualTo(2)
        val toB = channel.take(b)
        assertThat(toB).allMatch { it.piece == null }
        assertThat(toB.mapNotNull { it.metadata?.have }).contains(bits(0, 1))
    }

    @Test
    fun `the push phase does not apply to the aggregator`() {
        addPeer()
        millis(10_000)
        val late = addPeer()

        publish()

        assertThat(chunksSent(late)).hasSize(TOTAL_PROOF_CHUNKS)
    }

    // ----------------------------------------------------------------- announce

    @Test
    fun `what we have is announced once it changed`() {
        // b learns what we have from the chunks pushed to it; a, which sends them, from announcements
        val a = addPeer()
        addPeer()
        receive(a, chunk = 0, withHeader = true)
        assertThat(channel.take(a).mapNotNull { it.metadata?.have }).containsExactly(bits(0))

        // a burst of chunks within the announce interval is announced once, when it is over
        (1..5).forEach { receive(a, chunk = it) }
        val immediate = channel.take(a)
        millis(config.announceInterval.toMillis())
        val later = channel.take(a).mapNotNull { it.metadata?.have }

        assertThat(immediate).isEmpty()
        assertThat(later).containsExactly(bits(0..5))
        // nothing new, nothing announced
        millis(1000)
        assertThat(channel.take(a)).isEmpty()
    }

    @Test
    fun `aligned announcements of several aggregates leave together`() {
        val scheduler = VirtualScheduler()
        val channel = RecordingTopicChannel(scheduler)
        val app = TestProofBroadcastApp().also { it.clock = { scheduler.now } }
        val engine = ProofBroadcast(app, config.copy(alignAnnouncements = true), Random(1)).also {
            it.attach(channel)
            scheduler.runDue()
        }
        val a = PeerId.random()
        channel.subscribed += a
        engine.onPeerSubscribed(a)
        engine.onReceiveStreamOpened(a)
        val other = TestAggregates.create(slot = 10, aggregatorIndex = 4)
        fun receive(aggregate: TestAggregate, chunk: Int) {
            val piece = ProofBroadcastWire.encodePiece(AggregatePiece(if (chunk == 0) aggregate.header else null, aggregate.chunks[chunk]))
            engine.onMessage(a, ProofBroadcastWire.encode(aggregate.id, null, piece))
            scheduler.runDue()
        }
        fun announced() = channel.take(a).mapNotNull { m -> m.metadata?.have?.let { m.id to it } }

        receive(agg, 0)
        // the first announcement leaves at once and starts the shared clock
        assertThat(announced()).containsExactly(agg.id to bits(0))
        scheduler.advanceByMillis(20)
        receive(other, 0)
        scheduler.advanceByMillis(10)
        receive(agg, 1)
        // the other aggregate waits for the shared clock, though it never announced before
        assertThat(announced()).isEmpty()

        scheduler.advanceByMillis(config.announceInterval.toMillis() - 30)
        assertThat(announced()).containsExactlyInAnyOrder(agg.id to bits(0, 1), other.id to bits(0))
    }

    @Test
    fun `a chunk carries our metadata if it is news to the peer`() {
        val a = addPeer()
        val b = addPeer()

        receive(a, chunk = 4, withHeader = true)

        val toB = channel.take(b)
        assertThat(toB.first().piece!!.chunk.index).isEqualTo(4)
        assertThat(toB.first().metadata).isEqualTo(ProofChunkMetadata(have = bits(4)))
    }

    @Test
    fun `nothing is announced about an aggregate of which we hold nothing`() {
        val a = addPeer()
        val b = addPeer()

        receive(a, ProofChunkMetadata(have = ALL_CHUNKS))

        assertThat(channel.take(b)).isEmpty()
        assertThat(channel.take(a)).isEmpty()
    }

    @Test
    fun `a new peer is told what we have`() {
        addPeer()
        publish()

        val late = PeerId.random()
        channel.subscribed += late
        engine.onPeerSubscribed(late)
        engine.onReceiveStreamOpened(late)
        scheduler.runDue()

        assertThat(channel.take(late).mapNotNull { it.metadata?.have }).contains(ALL_CHUNKS)
    }

    @Test
    fun `nothing is sent to a peer until the subscriptions are mutual`() {
        val half = PeerId.random()
        channel.subscribed += half
        engine.onPeerSubscribed(half)
        scheduler.runDue()

        publish()

        assertThat(channel.take(half)).isEmpty()
    }

    // ----------------------------------------------------------------- request

    @Test
    fun `missing chunks are requested from the peers that announced them`() {
        val a = addPeer()
        val b = addPeer()
        receive(a, chunk = 0, withHeader = true)
        channel.takeAll()
        receive(a, ProofChunkMetadata(have = bits(0, 1, 2)))
        receive(b, ProofChunkMetadata(have = bits(0, 3)))

        millis(config.requestDelay.toMillis())

        // one request per peer at a time, each for a chunk it has
        val fromA = requestsSent(a)
        val fromB = requestsSent(b)
        assertThat(fromA).hasSize(1).allMatch { it in listOf(1, 2) }
        assertThat(fromB).containsExactly(3)
    }

    @Test
    fun `no chunk is requested before the request delay`() {
        val a = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, ProofChunkMetadata(have = ALL_CHUNKS))
        channel.takeAll()

        millis(config.requestDelay.toMillis() - 1)
        assertThat(requestsSent(a)).isEmpty()
        millis(1)
        assertThat(requestsSent(a)).hasSize(1)
    }

    @Test
    fun `a request tells the peer what we have`() {
        val a = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, ProofChunkMetadata(have = ALL_CHUNKS))
        channel.takeAll()

        millis(config.requestDelay.toMillis())

        val request = channel.take(a).single { it.metadata?.request != 0L }.metadata!!
        assertThat(request.have).isEqualTo(bits(0))
    }

    @Test
    fun `the rarest chunks are requested first`() {
        val a = addPeer()
        val b = addPeer()
        val c = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, ProofChunkMetadata(have = bits(0, 1, 2)))
        receive(b, ProofChunkMetadata(have = bits(0, 1, 2)))
        receive(c, ProofChunkMetadata(have = bits(0, 1)))
        channel.takeAll()

        millis(config.requestDelay.toMillis())

        // chunk 2, which two of the three have, goes first, to a or b
        assertThat(requestsSent(a) + requestsSent(b)).contains(2)
    }

    @Test
    fun `a single chunk is requested while we hold no header`() {
        val a = addPeer()
        val b = addPeer()
        receive(a, ProofChunkMetadata(have = ALL_CHUNKS))
        receive(b, ProofChunkMetadata(have = ALL_CHUNKS))

        millis(config.requestDelay.toMillis())

        val requests = (channel.take(a) + channel.take(b)).mapNotNull { it.metadata }
        assertThat(requests).hasSize(1)
        assertThat(java.lang.Long.bitCount(requests.single().request)).isEqualTo(1)
        // an empty have: the peer does not take us to hold the header, so the chunk brings it
        assertThat(requests.single().have).isZero()
    }

    @Test
    fun `a chunk not received in time is requested again from another peer`() {
        val a = addPeer()
        val b = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, ProofChunkMetadata(have = bits(0, 1)))
        receive(b, ProofChunkMetadata(have = bits(0, 1)))
        channel.takeAll()
        millis(config.requestDelay.toMillis())
        val first = if (requestsSent(a).contains(1)) a else b
        channel.takeAll()

        // the chunks we have are 3,125 bytes long: the timeout is 500 ms + 16 us per byte
        millis(500 + 50)

        val second = if (first == a) b else a
        assertThat(requestsSent(second)).containsExactly(1)
        assertThat(engine.stats.requestsRetried).isEqualTo(1)
    }

    @Test
    fun `a request that cannot be queued is retried`() {
        val a = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, ProofChunkMetadata(have = bits(0, 1)))
        channel.full += a

        millis(config.requestDelay.toMillis())
        channel.full -= a
        assertThat(requestsSent(a)).isEmpty()

        millis(config.requestRetryDelay.toMillis())
        assertThat(requestsSent(a)).containsExactly(1)
    }

    @Test
    fun `chunks of an aggregate covered by a valid one are not requested`() {
        val a = addPeer()
        val full = TestAggregates.create(slot = 10, aggregatorIndex = 4, attesters = 0 until 2048)
        val part = TestAggregates.create(slot = 10, aggregatorIndex = 5, attesters = 0 until 100)
        publish(full)
        channel.takeAll()

        receive(a, chunk = 0, withHeader = true, aggregate = part)
        receive(a, ProofChunkMetadata(have = ALL_CHUNKS), aggregate = part)
        millis(config.requestDelay.toMillis() * 3)

        assertThat(state(part)!!.covered).isTrue()
        assertThat(requestsSent(a)).isEmpty()
    }

    // ----------------------------------------------------------------- serve

    @Test
    fun `requested chunks are served once with the header`() {
        // two peers take both pushes of every chunk, so the requester gets none pushed
        val b = addPeer()
        addPeer()
        publish()
        channel.takeAll()
        val requester = addPeer()

        receive(requester, ProofChunkMetadata(have = 0, request = bits(9)))
        assertThat(chunksSent(requester)).containsExactly(9 to true)

        receive(requester, ProofChunkMetadata(have = bits(9), request = bits(10)))
        assertThat(chunksSent(requester)).containsExactly(10 to false)
        assertThat(b).isNotNull()
    }

    @Test
    fun `a chunk sent before is not served again`() {
        val a = addPeer()
        publish()
        val pushedToA = chunksSent(a).map { it.first }
        assertThat(pushedToA).isNotEmpty()

        // a never told us it has them: requesting one of them is not served twice
        receive(a, ProofChunkMetadata(have = 0, request = bits(pushedToA.first())))
        assertThat(chunksSent(a)).isEmpty()
    }

    @Test
    fun `requests for held chunks are penalized`() {
        val a = addPeer()
        publish()
        channel.takeAll()

        receive(a, ProofChunkMetadata(have = bits(5), request = bits(5)))

        assertThat(app.penalties).containsExactly(a to "request_for_held_chunk")
        assertThat(chunksSent(a)).isEmpty()
    }

    // ----------------------------------------------------------------- validation

    @Test
    fun `chunks without a header are dropped while we hold none`() {
        val a = addPeer()

        receive(a, chunk = 0)

        assertThat(state()!!.chunks).isZero()
        assertThat(app.penalties).isEmpty()
        assertThat(engine.stats.chunksReceived["no_header"]).isEqualTo(1)
        // the peer may send it again with the header
        receive(a, chunk = 0, withHeader = true)
        assertThat(state()!!.chunks).isEqualTo(1)
    }

    @Test
    fun `a header is checked before its chunks are kept`() {
        app.verifyHeadersAtOnce = false
        val a = addPeer()
        val b = addPeer()

        receive(a, chunk = 0, withHeader = true)
        receive(b, chunk = 1)
        receive(a, chunk = 2)
        assertThat(state()!!.chunks).isZero()
        assertThat(app.pendingHeaders).hasSize(1)

        app.completePendingHeaders()
        scheduler.runDue()

        assertThat(state()!!.chunks).isEqualTo(3)
        assertThat(state()!!.holdsHeader).isTrue()
    }

    @Test
    fun `the next header is checked if one is invalid`() {
        app.verifyHeadersAtOnce = false
        val a = addPeer()
        val b = addPeer()
        val forged = SignedAggregateHeader(agg.header.message, ByteArray(SignedAggregateHeader.XMSS_SIGNATURE_SIZE))

        receive(a, chunk = 0, withHeader = true, header = forged)
        receive(b, chunk = 1, withHeader = true)
        app.completePendingHeaders()
        scheduler.runDue()

        assertThat(app.penalties).containsExactly(a to "invalid_header")
        assertThat(app.pendingHeaders).hasSize(1)
        app.completePendingHeaders()
        scheduler.runDue()
        // a's chunk went with its header; b's is kept
        assertThat(state()!!.chunks).isEqualTo(1)
        assertThat(state()!!.holdsHeader).isTrue()
    }

    @Test
    fun `a header not checked in time is given up on without penalty`() {
        app.verifyHeadersAtOnce = false
        val a = addPeer()
        val b = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(b, chunk = 1, withHeader = true)

        millis(config.headerVerificationTimeout.toMillis())

        assertThat(app.pendingHeaders).hasSize(2)
        assertThat(app.penalties).isEmpty()
        // the late verdict on a's header is of no use anymore
        app.pendingHeaders.first().second.complete(HeaderVerdict.VALID)
        scheduler.runDue()
        assertThat(state()!!.holdsHeader).isFalse()
        app.pendingHeaders.last().second.complete(HeaderVerdict.VALID)
        scheduler.runDue()
        assertThat(state()!!.holdsHeader).isTrue()
        assertThat(state()!!.chunks).isEqualTo(1)
    }

    @Test
    fun `a header of another aggregate is rejected`() {
        val a = addPeer()
        val other = TestAggregates.create(slot = 10, aggregatorIndex = 3, attesters = 0 until 10)

        receive(a, chunk = 0, withHeader = true, header = other.header)

        assertThat(app.penalties).containsExactly(a to "header_mismatch")
        assertThat(app.verifiedHeaders).isEmpty()
    }

    @Test
    fun `a header is not checked if its chunk is invalid`() {
        val a = addPeer()
        val bad = ProofChunk(0, agg.chunks[1].chunk, agg.chunks[0].inclusionProof)

        receive(a, withHeader = true, proofChunk = bad)

        assertThat(app.verifiedHeaders).isEmpty()
        assertThat(app.penalties).containsExactly(a to "invalid_chunk")
    }

    @Test
    fun `invalid chunks are penalized and their sender ignored`() {
        val a = addPeer()
        receive(a, chunk = 0, withHeader = true)

        receive(a, proofChunk = ProofChunk(1, agg.chunks[2].chunk, agg.chunks[1].inclusionProof))
        receive(a, chunk = 3)

        assertThat(app.penalties).containsExactly(a to "invalid_chunk")
        assertThat(state()!!.chunks).isEqualTo(1)
    }

    @Test
    fun `a chunk sent twice is penalized`() {
        val a = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(a, chunk = 0)

        assertThat(app.penalties).containsExactly(a to "duplicate_chunk")
    }

    @Test
    fun `the same chunk from two peers is a duplicate, not an offence`() {
        val a = addPeer()
        val b = addPeer()
        receive(a, chunk = 0, withHeader = true)
        receive(b, chunk = 0)

        assertThat(app.penalties).isEmpty()
        assertThat(engine.stats.chunksReceived["duplicate"]).isEqualTo(1)
    }

    @Test
    fun `a chunk index out of bounds is penalized`() {
        val a = addPeer()

        receive(a, withHeader = true, proofChunk = ProofChunk(TOTAL_PROOF_CHUNKS, agg.chunks[0].chunk, agg.chunks[0].inclusionProof))

        assertThat(app.penalties).containsExactly(a to "chunk_index_out_of_bounds")
    }

    @Test
    fun `a peer that lost a chunk is penalized`() {
        val a = addPeer()
        receive(a, ProofChunkMetadata(have = bits(0, 1)))
        receive(a, ProofChunkMetadata(have = bits(0)))

        assertThat(app.penalties).containsExactly(a to "lost_chunk")
    }

    @Test
    fun `malformed messages are penalized`() {
        val a = addPeer()

        engine.onMessage(a, WaggleMessage(ByteArray(47)))
        scheduler.runDue()

        assertThat(app.penalties).containsExactly(a to "malformed_message")
    }

    @Test
    fun `messages about an ineligible aggregator are rejected`() {
        val a = addPeer()
        app.aggregators = { _, index -> index != 3L }

        receive(a, chunk = 0, withHeader = true)

        assertThat(app.penalties).containsExactly(a to "ineligible_aggregator")
        assertThat(engine.trackedAggregates()).isEmpty()
    }

    @Test
    fun `messages that cannot be checked yet are ignored without penalty`() {
        val a = addPeer()
        app.aggregators = { _, _ -> null }
        receive(a, chunk = 0, withHeader = true)
        app.aggregators = { _, _ -> true }
        app.trackedSlots = 11L..12L
        receive(a, chunk = 0, withHeader = true)

        assertThat(app.penalties).isEmpty()
        assertThat(engine.trackedAggregates()).isEmpty()
    }

    // ----------------------------------------------------------------- completion

    @Test
    fun `the aggregate is handed over once every chunk is valid`() {
        val a = addPeer()

        (0 until TOTAL_PROOF_CHUNKS).forEach { receive(a, chunk = it, withHeader = it == 0) }

        assertThat(app.aggregates).hasSize(1)
        assertThat(app.aggregates.single().second).isEqualTo(agg.proof)
        assertThat(state()!!.complete).isTrue()
        assertThat(state()!!.valid).isTrue()
    }

    @Test
    fun `a complete aggregate is announced at once`() {
        val a = addPeer()
        val b = addPeer()
        (0 until TOTAL_PROOF_CHUNKS - 1).forEach { receive(a, chunk = it, withHeader = it == 0) }
        channel.takeAll()

        receive(a, chunk = TOTAL_PROOF_CHUNKS - 1)

        assertThat(channel.take(b).mapNotNull { it.metadata?.have }).contains(ALL_CHUNKS)
    }

    @Test
    fun `an invalid aggregate is no longer disseminated`() {
        app.aggregateOutcome = { _, _ -> AggregateOutcome.INVALID }
        val a = addPeer()
        val b = addPeer()
        (0 until TOTAL_PROOF_CHUNKS).forEach { receive(a, chunk = it, withHeader = it == 0) }
        channel.takeAll()

        receive(b, ProofChunkMetadata(have = 0, request = bits(5)))
        millis(1000)

        assertThat(state()!!.invalid).isTrue()
        assertThat(channel.take(b)).isEmpty()
        assertThat(app.penalties).isEmpty()
    }

    @Test
    fun `chunks that split the proof non-canonically make the aggregate invalid`() {
        val proof = testProof(1000)
        val canonical = ProofChunks.split(proof)
        val chunks = canonical.toMutableList()
        chunks[0] = canonical[0].copyOf(canonical[0].size - 1)
        chunks[1] = byteArrayOf(canonical[0].last()) + canonical[1]
        val tree = ProofChunks.MerkleTree(chunks)
        val base = TestAggregates.create(slot = 10, aggregatorIndex = 3)
        val message = AggregateHeader(3, 10, 0, base.header.message.attestationData, 2048, base.header.message.aggregationBits, tree.root)
        val header = SignedAggregateHeader(message, fakeSignature(3, message.encoded))
        val bad = TestAggregate(header, chunks.mapIndexed { i, c -> ProofChunk(i, c, tree.branch(i)) }, proof)
        val a = addPeer()

        (0 until TOTAL_PROOF_CHUNKS).forEach { receive(a, chunk = it, withHeader = it == 0, aggregate = bad) }

        assertThat(app.aggregates).isEmpty()
        assertThat(state(bad)!!.invalid).isTrue()
    }

    // ----------------------------------------------------------------- tracking

    @Test
    fun `the first valid header of a slot and aggregator is the only one held`() {
        val a = addPeer()
        val b = addPeer()
        val other = TestAggregates.create(slot = 10, aggregatorIndex = 3, attesters = 0 until 10)
        receive(a, chunk = 0, withHeader = true)

        receive(b, chunk = 0, withHeader = true, aggregate = other)

        assertThat(engine.trackedAggregates()).containsExactly(agg.id)
        assertThat(app.penalties).isEmpty()
        // nor is the other one published locally
        publish(other)
        assertThat(engine.trackedAggregates()).containsExactly(agg.id)
    }

    @Test
    fun `aggregates without a header are bounded to the last one each peer announced`() {
        val a = addPeer()
        val others = (1..5).map { TestAggregates.create(slot = 10, aggregatorIndex = 3, attesters = 0 until it) }

        others.forEach { receive(a, ProofChunkMetadata(have = ALL_CHUNKS), aggregate = it) }

        assertThat(engine.trackedAggregates()).containsExactly(others.last().id)
    }

    @Test
    fun `aggregates are dropped once their tracking window is over`() {
        val a = addPeer()
        app.trackedSlots = 10L..12L
        receive(a, chunk = 0, withHeader = true)

        app.trackedSlots = 11L..13L
        millis(config.cleanUpInterval.toMillis())

        assertThat(engine.trackedAggregates()).isEmpty()
        assertThat(engine.stats.aggregatesIncomplete).isEqualTo(1)
        // and its slot and aggregator are free again
        app.trackedSlots = 10L..13L
        receive(a, chunk = 1, withHeader = true)
        assertThat(engine.trackedAggregates()).containsExactly(agg.id)
    }

    @Test
    fun `a reconnected peer is told again what we have`() {
        val a = addPeer()
        publish()
        channel.takeAll()

        engine.onReceiveStreamClosed(a)
        engine.onPeerUnsubscribed(a)
        engine.onPeerSubscribed(a)
        engine.onReceiveStreamOpened(a)
        scheduler.runDue()

        assertThat(channel.take(a).mapNotNull { it.metadata?.have }).contains(ALL_CHUNKS)
    }
}
