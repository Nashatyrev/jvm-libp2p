package io.libp2p.waggle.proofbroadcast

import io.libp2p.waggle.WaggleMessage
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import java.util.BitSet

class ProofBroadcastWireTest {

    private val aggregate = TestAggregates.create(slot = 12, aggregatorIndex = 7)

    @Test
    fun `aggregate ids are 48 bytes and round trip`() {
        val id = aggregate.id
        val encoded = id.encode()

        assertThat(encoded).hasSize(48)
        assertThat(AggregateId.decode(encoded)).isEqualTo(id)
        // SSZ: little-endian slot first
        assertThat(encoded[0]).isEqualTo(12.toByte())
        assertThat(encoded[8]).isEqualTo(7.toByte())
    }

    @Test
    fun `metadata uses the ssz bitvector bit order`() {
        val metadata = ProofChunkMetadata(have = 0b1011L or (1L shl 63), request = 1L shl 8)
        val encoded = metadata.encode()

        assertThat(encoded).hasSize(16)
        assertThat(encoded[0]).isEqualTo(0b1011.toByte())
        assertThat(encoded[7]).isEqualTo(0x80.toByte())
        assertThat(encoded[9]).isEqualTo(1.toByte())
        assertThat(ProofChunkMetadata.decode(encoded)).isEqualTo(metadata)
    }

    @Test
    fun `headers have the size the eip gives for a committee of 2048`() {
        val header = aggregate.header

        // 2,843 bytes in the EIP, of which 2,404 are the signature; the stand-in header differs by a few bytes
        assertThat(header.encoded.size).isBetween(2830, 2870)
        assertThat(header.encoded.size).isLessThanOrEqualTo(SignedAggregateHeader.MAX_SIZE)
    }

    @Test
    fun `headers round trip`() {
        val decoded = SignedAggregateHeader.decode(aggregate.header.encoded)

        assertThat(decoded.encoded).isEqualTo(aggregate.header.encoded)
        assertThat(decoded.message.root).isEqualTo(aggregate.header.message.root)
        assertThat(decoded.message.aggregationBits).isEqualTo(aggregate.header.message.aggregationBits)
        assertThat(decoded.message.committeeSize).isEqualTo(TestAggregates.COMMITTEE_SIZE)
        assertThat(TestAggregates.verifySignature(decoded)).isTrue()
    }

    @Test
    fun `aggregation bits of any committee size round trip`() {
        listOf(0, 1, 7, 8, 9, 2047, 2048).forEach { size ->
            val bits = BitSet().also { b -> (0 until size step 3).forEach { b.set(it) } }
            val header = AggregateHeader(1, 2, 3, ByteArray(128), size, bits, ByteArray(32))
            val decoded = AggregateHeader.decode(header.encoded)
            assertThat(decoded.committeeSize).describedAs("size $size").isEqualTo(size)
            assertThat(decoded.aggregationBits).isEqualTo(bits)
        }
    }

    @Test
    fun `the header root changes with any field`() {
        val other = TestAggregates.create(slot = 12, aggregatorIndex = 7, attesters = 0 until 100)
        assertThat(other.id.headerRoot).isNotEqualTo(aggregate.id.headerRoot)
        assertThat(other.id.copy(headerRoot = aggregate.id.headerRoot)).isEqualTo(aggregate.id)
    }

    @Test
    fun `pieces round trip with and without the header`() {
        val chunk = aggregate.chunks[5]

        val bare = ProofBroadcastWire.decodePiece(ProofBroadcastWire.encodePiece(AggregatePiece(null, chunk)))
        assertThat(bare.signedHeader).isNull()
        assertThat(bare.chunk).isEqualTo(chunk)

        val full = ProofBroadcastWire.decodePiece(ProofBroadcastWire.encodePiece(AggregatePiece(aggregate.header, chunk)))
        assertThat(full.signedHeader!!.encoded).isEqualTo(aggregate.header.encoded)
        assertThat(full.chunk).isEqualTo(chunk)
    }

    @Test
    fun `a piece without the header is about the chunk size`() {
        val chunk = aggregate.chunks[0]
        val piece = AggregatePiece(null, chunk).encode()
        val withHeader = AggregatePiece(aggregate.header, chunk).encode()

        assertThat(piece.size).isEqualTo(8 + 1 + 4 + 6 * 32 + 3125)
        assertThat(withHeader.size - piece.size).isEqualTo(4 + aggregate.header.encoded.size)
    }

    @Test
    fun `the largest piece is within the limits`() {
        val largest = TestAggregates.create(slot = 1, aggregatorIndex = 1, proofSize = ProofChunks.MAX_STARK_PROOF_SIZE)
        val encoded = AggregatePiece(largest.header, largest.chunks[0]).encode()

        assertThat(AggregatePiece.MAX_SIZE).isEqualTo(23_276)
        assertThat(encoded.size).isLessThanOrEqualTo(AggregatePiece.MAX_SIZE)
        assertThat(ProofBroadcastWire.MAX_MESSAGE_SIZE).isLessThan(64 * 1024)
        val message = ProofBroadcastWire.encode(largest.id, ProofChunkMetadata(-1L), ProofBroadcastWire.encodePiece(AggregatePiece(largest.header, largest.chunks[0])))
        assertThat(ProofBroadcastWire.decode(message).piece!!.chunk).isEqualTo(largest.chunks[0])
    }

    @Test
    fun `messages round trip`() {
        val piece = ProofBroadcastWire.encodePiece(AggregatePiece(aggregate.header, aggregate.chunks[9]))
        val message = ProofBroadcastWire.decode(ProofBroadcastWire.encode(aggregate.id, ProofChunkMetadata(0b11, 0b100), piece))

        assertThat(message.id).isEqualTo(aggregate.id)
        assertThat(message.metadata).isEqualTo(ProofChunkMetadata(0b11, 0b100))
        assertThat(message.piece!!.chunk).isEqualTo(aggregate.chunks[9])

        val metadataOnly = ProofBroadcastWire.decode(ProofBroadcastWire.encode(aggregate.id, ProofChunkMetadata(1), null))
        assertThat(metadataOnly.piece).isNull()
    }

    @Test
    fun `malformed messages do not decode`() {
        val id = aggregate.id.encode()
        val piece = ProofBroadcastWire.encodePiece(AggregatePiece(null, aggregate.chunks[0]))
        listOf(
            WaggleMessage(id.copyOf(47)),
            WaggleMessage(id + byteArrayOf(0)),
            WaggleMessage(id, ByteArray(15)),
            WaggleMessage(id, null, byteArrayOf(1, 2, 3)),
            WaggleMessage(id, null, piece.copyOf(piece.size / 2)),
            WaggleMessage(id, null, ProofBroadcastWire.compress(byteArrayOf(1, 2, 3))),
            WaggleMessage(id, null, ByteArray(ProofBroadcastWire.MAX_MESSAGE_SIZE))
        ).forEach { message ->
            assertThatThrownBy { ProofBroadcastWire.decode(message) }.describedAs("$message").isInstanceOf(MalformedMessageException::class.java)
        }
    }

    @Test
    fun `a piece that decompresses beyond the largest piece is refused before decompressing`() {
        val huge = ProofBroadcastWire.compress(ByteArray(AggregatePiece.MAX_SIZE + 1))

        assertThatThrownBy { ProofBroadcastWire.decodePiece(huge) }
            .isInstanceOf(MalformedMessageException::class.java)
            .hasMessageContaining("decompresses")
    }

    @Test
    fun `a piece longer than its worst case compression is refused`() {
        val piece = ProofBroadcastWire.encodePiece(AggregatePiece(null, aggregate.chunks[0]))
        val length = ProofBroadcastWire.uncompressedLength(piece)
        val padded = piece + ByteArray(ProofBroadcastWire.maxCompressedLength(length) - piece.size + 1)

        assertThatThrownBy { ProofBroadcastWire.decodePiece(padded) }
            .isInstanceOf(MalformedMessageException::class.java)
            .hasMessageContaining("Compressed")
    }

    @Test
    fun `snappy round trips raw blocks`() {
        listOf(ByteArray(0), byteArrayOf(1), testProof(100_000), ByteArray(70_000)).forEach { data ->
            val compressed = ProofBroadcastWire.compress(data)
            assertThat(ProofBroadcastWire.uncompressedLength(compressed)).isEqualTo(data.size)
            assertThat(compressed.size).isLessThanOrEqualTo(ProofBroadcastWire.maxCompressedLength(data.size))
        }
        // zeros compress
        assertThat(ProofBroadcastWire.compress(ByteArray(70_000)).size).isLessThan(5_000)
    }
}
