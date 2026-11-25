package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import io.libp2p.etc.types.toWBytes
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test

class WaggleStateTest {

    private val topic = "topic".toByteArray().toWBytes()
    private val otherTopic = "other".toByteArray().toWBytes()
    private val peer = PeerId.random()
    private val conn1 = ConnectionId(1)
    private val conn2 = ConnectionId(2)

    private var now = 1_000L
    private val lifetime = 60_000L
    private val state = WaggleState(maxCachedObjects = 3, objectLifetimeMillis = lifetime) { now }

    private fun obj(id: Long, vararg pieces: Int) =
        BitmapObject(BitmapObject.objectIdOf(id)).also { it.fill(pieces.toList()) }

    private fun oid(id: Long): WBytes = BitmapObject.objectIdOf(id)

    private fun received(id: Long, metadata: Int?, pieces: ByteArray? = null, t: WBytes = topic) =
        ReceivedPieces(t, oid(id), metadata?.let { byteArrayOf(it.toByte()) }, pieces)

    private fun piecesOf(source: BitmapObject, peerHas: Int) =
        source.shard().actionFromMetadata(peer, byteArrayOf(peerHas.toByte())).send!!.pieces

    @Test
    fun `store reports whether the shard adds anything`() {
        val o = obj(1, 0)
        assertThat(state.store(topic, o.shard())).isTrue()
        assertThat(state.store(topic, o.shard())).isFalse()
        o.fill(listOf(1))
        assertThat(state.store(topic, o.shard())).isTrue()
        // a shard that holds less than the cached one adds nothing
        assertThat(state.store(topic, obj(1, 0).shard())).isFalse()
    }

    @Test
    fun `store of a shard the cached one cannot read fails and keeps the cache`() {
        state.store(topic, obj(1, 0).shard())
        val wide = BitmapObject(oid(1), pieceCount = 16).also { it.fill(listOf(0, 9)) }

        assertThatThrownBy { state.store(topic, wide.shard()) }.isInstanceOf(InvalidShardDataException::class.java)
        assertThat(state.reconcile(topic, conn1, peer, oid(1))!!.metadata).containsExactly(0b1)
    }

    @Test
    fun `store replaces the cached shard`() {
        state.store(topic, obj(1, 0, 1).shard())
        state.store(topic, obj(1, 0).shard())

        val action = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(action.metadata).containsExactly(0b01)
    }

    @Test
    fun `first reconcile sends everything and the metadata, then nothing`() {
        state.store(topic, obj(1, 0, 2).shard())

        val first = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(first.pieces!![0]).isEqualTo(0b101.toByte())
        assertThat(first.metadata).containsExactly(0b101)

        assertThat(state.reconcile(topic, conn1, peer, oid(1))).isNull()
    }

    @Test
    fun `reconcile sends only the pieces and metadata the peer has not seen`() {
        val o = obj(1, 0)
        state.store(topic, o.shard())
        state.reconcile(topic, conn1, peer, oid(1))

        o.fill(listOf(3))
        state.store(topic, o.shard())
        val second = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(second.pieces!![0]).isEqualTo(0b1000.toByte())
        assertThat(second.pieces).hasSize(1 + 1024)
        assertThat(second.metadata).containsExactly(0b1001)
    }

    @Test
    fun `reconcile uses the peer metadata received before the object was published`() {
        state.received(conn1, peer, received(1, 0b011))
        state.store(topic, obj(1, 0, 1, 2).shard())

        val action = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(action.pieces!![0]).isEqualTo(0b100.toByte())
    }

    @Test
    fun `reconcile of an object that is not cached does nothing`() {
        assertThat(state.reconcile(topic, conn1, peer, oid(1))).isNull()
        state.store(topic, obj(1, 0).shard())
        assertThat(state.reconcile(otherTopic, conn1, peer, oid(1))).isNull()
    }

    @Test
    fun `metadata is re-sent once the peer view of it is stale even with no pieces to send`() {
        state.store(topic, obj(1, 0).shard())
        state.received(conn1, peer, received(1, 0b11))
        val first = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(first.pieces).isNull()
        assertThat(first.metadata).containsExactly(0b01)
        assertThat(state.reconcile(topic, conn1, peer, oid(1))).isNull()
    }

    @Test
    fun `views are kept per connection`() {
        state.store(topic, obj(1, 0).shard())
        assertThat(state.reconcile(topic, conn1, peer, oid(1))).isNotNull()
        assertThat(state.reconcile(topic, conn2, peer, oid(1))).isNotNull()
        assertThat(state.reconcile(topic, conn1, peer, oid(1))).isNull()
        assertThat(state.reconcile(topic, conn2, peer, oid(1))).isNull()
    }

    @Test
    fun `received for an uncached object is emitted while it carries news`() {
        assertThat(state.received(conn1, peer, received(1, 0b1))!!.emit).isTrue()
        // same metadata, no pieces: nothing new
        assertThat(state.received(conn1, peer, received(1, 0b1))).isNull()
        assertThat(state.received(conn1, peer, received(1, 0b11))!!.emit).isTrue()
        assertThat(state.received(conn1, peer, received(1, null, piecesOf(obj(1, 0), 0)))!!.emit).isTrue()
    }

    @Test
    fun `received with nothing at all is ignored`() {
        assertThat(state.received(conn1, peer, received(1, null))).isNull()
    }

    @Test
    fun `received from a peer holding missing pieces is emitted and answered`() {
        state.store(topic, obj(1, 0, 1).shard())

        val action = state.received(conn1, peer, received(1, 0b100, piecesOf(obj(1, 2), 0)))!!
        assertThat(action.emit).isTrue()
        assertThat(action.replyPieces!![0]).isEqualTo(0b011.toByte())
        assertThat(action.replyMetadata).containsExactly(0b011)
        // the answer is recorded: the peer is not sent those pieces again
        assertThat(state.reconcile(topic, conn1, peer, oid(1))!!.pieces).isNull()
    }

    @Test
    fun `received from a peer with nothing new is not emitted`() {
        state.store(topic, obj(1, 0, 1).shard())

        val action = state.received(conn1, peer, received(1, 0b01))!!
        assertThat(action.emit).isFalse()
        assertThat(action.replyPieces!![0]).isEqualTo(0b10.toByte())
    }

    @Test
    fun `received metadata merges into a view the local node produced`() {
        state.store(topic, obj(1, 0).shard())
        state.reconcile(topic, conn1, peer, oid(1)) // peer view is now Local(0b01)

        val action = state.received(conn1, peer, received(1, 0b10))!!
        assertThat(action.emit).isTrue()
        assertThat(action.replyPieces).isNull()
        // merged with what was sent: the peer holds both pieces
        assertThat(state.received(conn1, peer, received(1, 0b11))).isNull()
    }

    @Test
    fun `invalid peer metadata is reported`() {
        state.store(topic, obj(1, 0).shard())
        val bad = ReceivedPieces(topic, oid(1), byteArrayOf(1, 2), null)
        assertThatThrownBy { state.received(conn1, peer, bad) }.isInstanceOf(InvalidShardDataException::class.java)
        assertThatThrownBy { state.reconcile(topic, conn1, peer, oid(1)) }.isInstanceOf(InvalidShardDataException::class.java)
    }

    @Test
    fun `advertise sends the metadata without recording pieces as sent`() {
        state.store(topic, obj(1, 0, 1).shard())

        assertThat(state.advertise(topic, conn1, oid(1))).containsExactly(0b11)
        assertThat(state.advertise(topic, conn1, oid(1))).isNull()
        // the peer was not sent any pieces, so reconciling still offers them
        val action = state.reconcile(topic, conn1, peer, oid(1))!!
        assertThat(action.pieces!![0]).isEqualTo(0b11.toByte())
        assertThat(action.metadata).isNull()
    }

    @Test
    fun `advertise does nothing for an object that is not cached`() {
        assertThat(state.advertise(topic, conn1, oid(1))).isNull()
    }

    @Test
    fun `the least recently used object is evicted beyond capacity`() {
        (1L..3L).forEach { state.store(topic, obj(it, 0).shard()) }
        state.reconcile(topic, conn1, peer, oid(1)) // touches object 1
        state.store(topic, obj(4, 0).shard())

        assertThat(state.cachedObjectCount(topic)).isEqualTo(3)
        assertThat(state.hasObject(topic, oid(1))).isTrue()
        assertThat(state.hasObject(topic, oid(2))).isFalse()
        assertThat(state.reconcile(topic, conn1, peer, oid(2))).isNull()
    }

    @Test
    fun `capacity is per topic`() {
        (1L..3L).forEach { state.store(topic, obj(it, 0).shard()) }
        (1L..3L).forEach { state.store(otherTopic, obj(it, 0).shard()) }
        assertThat(state.cachedObjectCount(topic)).isEqualTo(3)
        assertThat(state.cachedObjectCount(otherTopic)).isEqualTo(3)
    }

    @Test
    fun `peer views are bounded per connection`() {
        (1L..10L).forEach { state.received(conn1, peer, received(it, 0b1)) }
        assertThat(state.trackedViewCount()).isEqualTo(3)
    }

    @Test
    fun `objects and views expire after the lifetime`() {
        state.store(topic, obj(1, 0).shard())
        state.received(conn1, peer, received(1, 0b10))
        now += lifetime / 2
        state.store(topic, obj(2, 0).shard())
        state.received(conn1, peer, received(2, 0b10))

        now += lifetime / 2
        state.expire()
        assertThat(state.hasObject(topic, oid(1))).isFalse()
        assertThat(state.hasObject(topic, oid(2))).isTrue()
        assertThat(state.trackedViewCount()).isEqualTo(1)

        now += lifetime
        state.expire()
        assertThat(state.cachedObjectCount(topic)).isZero()
        assertThat(state.trackedViewCount()).isZero()
    }

    @Test
    fun `republishing keeps an object alive`() {
        state.store(topic, obj(1, 0).shard())
        now += lifetime - 1
        state.store(topic, obj(1, 0).shard())
        now += lifetime - 1
        state.expire()
        assertThat(state.hasObject(topic, oid(1))).isTrue()
    }

    @Test
    fun `closing a connection forgets what the peer was sent`() {
        state.store(topic, obj(1, 0).shard())
        state.reconcile(topic, conn1, peer, oid(1))
        state.reconcile(topic, conn2, peer, oid(1))

        state.connectionClosed(conn1)
        assertThat(state.trackedViewCount()).isEqualTo(1)
        assertThat(state.reconcile(topic, conn1, peer, oid(1))!!.pieces).isNotNull()
        assertThat(state.reconcile(topic, conn2, peer, oid(1))).isNull()
    }

    @Test
    fun `removing a topic drops its objects and views`() {
        state.store(topic, obj(1, 0).shard())
        state.store(otherTopic, obj(1, 0).shard())
        state.reconcile(topic, conn1, peer, oid(1))

        state.removeTopic(topic)
        assertThat(state.cachedObjectCount(topic)).isZero()
        assertThat(state.hasObject(otherTopic, oid(1))).isTrue()
        assertThat(state.trackedViewCount()).isZero()
    }

    @Test
    fun `two nodes converge by exchanging what reconcile and received produce`() {
        val a = obj(9, 0, 1, 2, 3)
        val b = obj(9, 4, 5, 6, 7)
        val stateB = WaggleState(3, lifetime) { now }
        state.store(topic, a.shard())
        stateB.store(topic, b.shard())

        // A publishes to B
        val fromA = state.reconcile(topic, conn1, peer, oid(9))!!
        val atB = stateB.received(conn1, peer, ReceivedPieces(topic, oid(9), fromA.metadata, fromA.pieces))!!
        assertThat(atB.emit).isTrue()
        b.extend(fromA.pieces!!)
        assertThat(b.isComplete()).isTrue()

        // B answers with what A lacks
        val atA = state.received(conn1, peer, ReceivedPieces(topic, oid(9), atB.replyMetadata, atB.replyPieces))!!
        assertThat(atA.emit).isTrue()
        assertThat(atA.replyPieces).isNull()
        a.extend(atB.replyPieces!!)
        assertThat(a.isComplete()).isTrue()
    }
}
