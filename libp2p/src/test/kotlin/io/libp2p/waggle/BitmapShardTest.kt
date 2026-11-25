package io.libp2p.waggle

import io.libp2p.core.PeerId
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer

/** Ports the tests of the interop harness's Rust `Bitmap` (libp2p/test-plans#866). */
class BitmapShardTest {

    private val peer = PeerId.random()

    private fun obj(id: Long, vararg pieces: Int) =
        BitmapObject(BitmapObject.objectIdOf(id)).also { it.fill(pieces.toList()) }

    @Test
    fun `fill generates the interop piece content`() {
        val o = BitmapObject(BitmapObject.objectIdOf(0))
        assertThat(o.metadataBytes()).containsExactly(0)
        assertThat(o.isComplete()).isFalse()

        o.fillAll()
        assertThat(o.metadataBytes()).containsExactly(0xFF.toByte())
        assertThat(o.isComplete()).isTrue()
        assertThat(ByteBuffer.wrap(o.piece(0)!!).long).isEqualTo(0)
        assertThat(ByteBuffer.wrap(o.piece(7)!!, 1016, 8).long).isEqualTo(128L * 8 - 1)
    }

    @Test
    fun `peer without metadata gets every held piece`() {
        val action = obj(1, 0, 2).shard().actionFromMetadata(peer, null)

        assertThat(action.need).isFalse()
        val send = action.send!!
        assertThat(send.pieces[0]).isEqualTo(0b0101.toByte())
        assertThat(send.pieces).hasSize(1 + 2 * 1024)
        assertThat(send.peerMetadata.toBytes()).containsExactly(0b0101)
    }

    @Test
    fun `partial overlap sends only the missing pieces and reports need`() {
        val ours = obj(1, 0, 2)
        val theirs = obj(1, 0, 1)

        val action = ours.shard().actionFromMetadata(peer, theirs.metadataBytes())

        assertThat(action.need).isTrue()
        val send = action.send!!
        assertThat(send.pieces[0]).isEqualTo(0b0100.toByte())
        assertThat(send.pieces).hasSize(1 + 1024)
        assertThat(send.peerMetadata.toBytes()).containsExactly(0b0111)
    }

    @Test
    fun `nothing to send when the peer holds everything we do`() {
        val action = obj(1, 0).shard().actionFromMetadata(peer, byteArrayOf(0b11))

        assertThat(action.need).isTrue()
        assertThat(action.send).isNull()
    }

    @Test
    fun `extend adds the pieces of a payload`() {
        val o = obj(2, 0)
        val other = obj(2, 1, 3)
        val payload = other.shard().actionFromMetadata(peer, o.metadataBytes()).send!!.pieces

        assertThat(o.extend(payload)).isTrue()
        assertThat(o.metadataBytes()).containsExactly(0b1011)
        assertThat(o.piece(3)).isEqualTo(other.piece(3))
        assertThat(o.extend(payload)).isFalse()
    }

    @Test
    fun `extend skips pieces already held`() {
        val o = obj(3).also { it.fillAll() }
        val payload = obj(3).also { it.fillAll() }.shard().actionFromMetadata(peer, null).send!!.pieces

        assertThat(o.extend(payload)).isFalse()
        assertThat(o.metadataBytes()).containsExactly(0xFF.toByte())
    }

    @Test
    fun `extend rejects malformed payloads`() {
        val o = obj(4)
        assertThatThrownBy { o.extend(byteArrayOf(0b1, 0, 1, 2)) }.isInstanceOf(InvalidShardDataException::class.java)
        assertThatThrownBy { o.extend(byteArrayOf()) }.isInstanceOf(InvalidShardDataException::class.java)
        // bitmap claims two pieces, payload carries one
        assertThatThrownBy { o.extend(byteArrayOf(0b11) + ByteArray(1024)) }.isInstanceOf(InvalidShardDataException::class.java)
    }

    @Test
    fun `wrong sized metadata is rejected`() {
        val shard = obj(5, 0).shard()
        assertThatThrownBy { shard.actionFromMetadata(peer, byteArrayOf(0, 0)) }
            .isInstanceOf(InvalidShardDataException::class.java)
        assertThatThrownBy { shard.metadata().update(byteArrayOf()) }
            .isInstanceOf(InvalidShardDataException::class.java)
    }

    @Test
    fun `more than eight pieces use a wider bitmap`() {
        val o = BitmapObject(BitmapObject.objectIdOf(6), pieceCount = 12, pieceSize = 64).also { it.fill(listOf(0, 9, 11)) }
        assertThat(o.metadataBytes()).containsExactly(0b1, 0b1010)

        val peerHas = byteArrayOf(0b1, 0)
        val send = o.shard().actionFromMetadata(peer, peerHas).send!!
        assertThat(send.pieces).hasSize(2 + 2 * 64)
        assertThat(send.peerMetadata.toBytes()).containsExactly(0b1, 0b1010)

        val copy = BitmapObject(o.objectId, pieceCount = 12, pieceSize = 64).also { it.fill(listOf(0)) }
        assertThat(copy.extend(send.pieces)).isTrue()
        assertThat(copy.metadataBytes()).isEqualTo(o.metadataBytes())
    }

    @Test
    fun `published shard is a snapshot`() {
        val o = obj(7, 0)
        val shard = o.shard()
        o.fill(listOf(1))

        assertThat(shard.metadata().toBytes()).containsExactly(0b1)
    }
}
