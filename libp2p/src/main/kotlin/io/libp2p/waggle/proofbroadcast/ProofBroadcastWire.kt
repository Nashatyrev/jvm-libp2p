package io.libp2p.waggle.proofbroadcast

import io.libp2p.etc.types.WBytes
import io.libp2p.etc.types.toWBytes
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.proofbroadcast.ProofChunks.HASH_SIZE
import io.libp2p.waggle.proofbroadcast.ProofChunks.MAX_PROOF_CHUNK_SIZE
import io.libp2p.waggle.proofbroadcast.ProofChunks.PROOF_CHUNK_INCLUSION_PROOF_DEPTH
import io.netty.buffer.Unpooled
import io.netty.handler.codec.compression.Snappy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.BitSet

/** A message on the topic that cannot be decoded or breaks a size limit. */
class MalformedMessageException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Identifies an aggregate on the network (spec container `AggregateID`, 48 bytes): the slot of
 * its attestation data, its aggregator, and the root of its header.
 */
data class AggregateId(val slot: Long, val aggregatorIndex: Long, val headerRoot: WBytes) {
    init {
        require(headerRoot.array.size == HASH_SIZE)
    }

    fun encode(): ByteArray = le(SIZE).putLong(slot).putLong(aggregatorIndex).put(headerRoot.array).array()

    override fun toString() = "AggregateId(slot=$slot, aggregator=$aggregatorIndex, root=${headerRoot.toString().take(8)})"

    companion object {
        const val SIZE = 48

        fun decode(bytes: ByteArray): AggregateId {
            if (bytes.size != SIZE) throw MalformedMessageException("AggregateID of ${bytes.size} bytes")
            val buf = le(bytes)
            return AggregateId(buf.long, buf.long, bytes.copyOfRange(16, SIZE).toWBytes())
        }
    }
}

/**
 * What a node tells a peer about the chunks of an aggregate (spec container
 * `ProofChunkMetadata`): the chunks it holds, and the ones it asks the peer to send. Bit `i` of
 * each bitmap stands for chunk `i`, as in an SSZ `Bitvector[64]`.
 */
data class ProofChunkMetadata(val have: Long, val request: Long = 0) {

    fun encode(): ByteArray = le(SIZE).putLong(have).putLong(request).array()

    override fun toString() = "ProofChunkMetadata(have=${have.toULong().toString(2)}, request=${request.toULong().toString(2)})"

    companion object {
        const val SIZE = 16

        fun decode(bytes: ByteArray): ProofChunkMetadata {
            if (bytes.size != SIZE) throw MalformedMessageException("ProofChunkMetadata of ${bytes.size} bytes")
            val buf = le(bytes)
            return ProofChunkMetadata(buf.long, buf.long)
        }
    }
}

/**
 * The message an aggregator signs (spec container `AggregateHeader`): the aggregate with
 * `proof_chunks_root` in place of the proof.
 *
 * A stand-in for the PQ fork container: [attestationData] is the opaque 128-byte
 * `AttestationData`, [aggregationBits] the attesters among the [committeeSize] members of the
 * committee, and [root] is SHA-256 of the encoding rather than the SSZ `hash_tree_root`. The
 * encoding has the same layout and size as the SSZ one.
 */
class AggregateHeader(
    val aggregatorIndex: Long,
    val slot: Long,
    val committeeIndex: Long,
    val attestationData: ByteArray,
    val committeeSize: Int,
    val aggregationBits: BitSet,
    val proofChunksRoot: ByteArray
) {
    init {
        require(attestationData.size == ATTESTATION_DATA_SIZE)
        require(proofChunksRoot.size == HASH_SIZE)
        require(aggregationBits.length() <= committeeSize)
    }

    val encoded: ByteArray by lazy {
        val bits = ByteArray(committeeSize / 8 + 1)
        aggregationBits.stream().forEach { setBit(bits, it) }
        setBit(bits, committeeSize) // the SSZ bitlist delimiter
        le(FIXED_SIZE + bits.size)
            .putLong(aggregatorIndex).putLong(slot).putLong(committeeIndex)
            .put(attestationData).putInt(FIXED_SIZE).put(proofChunksRoot).put(bits)
            .array()
    }

    val root: WBytes by lazy { ProofChunks.sha256(encoded).toWBytes() }

    val id: AggregateId get() = AggregateId(slot, aggregatorIndex, root)

    /** Whether this aggregate makes [other] of no use: same data and committee, and all its attesters. */
    fun covers(other: AggregateHeader): Boolean {
        if (slot != other.slot || committeeIndex != other.committeeIndex || committeeSize != other.committeeSize) return false
        if (!attestationData.contentEquals(other.attestationData)) return false
        val missing = other.aggregationBits.clone() as BitSet
        missing.andNot(aggregationBits)
        return missing.isEmpty
    }

    override fun toString() = "AggregateHeader(slot=$slot, aggregator=$aggregatorIndex, committee=$committeeIndex, " +
        "attesters=${aggregationBits.cardinality()}/$committeeSize)"

    companion object {
        const val ATTESTATION_DATA_SIZE = 128
        private const val FIXED_SIZE = 8 + 8 + 8 + ATTESTATION_DATA_SIZE + 4 + HASH_SIZE

        fun decode(bytes: ByteArray): AggregateHeader {
            if (bytes.size <= FIXED_SIZE) throw MalformedMessageException("AggregateHeader of ${bytes.size} bytes")
            val buf = le(bytes)
            val aggregatorIndex = buf.long
            val slot = buf.long
            val committeeIndex = buf.long
            val data = ByteArray(ATTESTATION_DATA_SIZE).also { buf.get(it) }
            if (buf.int != FIXED_SIZE) throw MalformedMessageException("Bad aggregation bits offset")
            val root = ByteArray(HASH_SIZE).also { buf.get(it) }
            val bits = bytes.copyOfRange(FIXED_SIZE, bytes.size)
            val last = bits.last().toInt() and 0xFF
            if (last == 0) throw MalformedMessageException("Aggregation bits without delimiter")
            val size = (bits.size - 1) * 8 + (31 - Integer.numberOfLeadingZeros(last))
            val set = BitSet.valueOf(bits).also { it.clear(size) }
            return AggregateHeader(aggregatorIndex, slot, committeeIndex, data, size, set, root)
        }

        private fun setBit(bytes: ByteArray, i: Int) {
            bytes[i / 8] = (bytes[i / 8].toInt() or (1 shl (i % 8))).toByte()
        }
    }
}

/** An [AggregateHeader] with the aggregator's leanXMSS signature (spec `SignedAggregateHeader`). */
class SignedAggregateHeader(val message: AggregateHeader, val signature: ByteArray) {
    init {
        require(signature.size == XMSS_SIGNATURE_SIZE)
    }

    val encoded: ByteArray by lazy {
        le(4 + XMSS_SIGNATURE_SIZE + message.encoded.size)
            .putInt(4 + XMSS_SIGNATURE_SIZE).put(signature).put(message.encoded)
            .array()
    }

    override fun toString() = "Signed$message"

    companion object {
        const val XMSS_SIGNATURE_SIZE = 2404

        /** Spec `MAX_SIGNED_AGGREGATE_HEADER_SIZE`. */
        const val MAX_SIZE = 6683

        fun decode(bytes: ByteArray): SignedAggregateHeader {
            if (bytes.size > MAX_SIZE) throw MalformedMessageException("SignedAggregateHeader of ${bytes.size} bytes")
            if (bytes.size < 4 + XMSS_SIGNATURE_SIZE) throw MalformedMessageException("SignedAggregateHeader of ${bytes.size} bytes")
            if (le(bytes).int != 4 + XMSS_SIGNATURE_SIZE) throw MalformedMessageException("Bad header offset")
            val signature = bytes.copyOfRange(4, 4 + XMSS_SIGNATURE_SIZE)
            return SignedAggregateHeader(AggregateHeader.decode(bytes.copyOfRange(4 + XMSS_SIGNATURE_SIZE, bytes.size)), signature)
        }
    }
}

/**
 * One chunk of the proof of an aggregate, with the header when the receiver may lack it (spec
 * container `AggregatePiece`).
 */
class AggregatePiece(val signedHeader: SignedAggregateHeader?, val chunk: ProofChunk) {

    /** SSZ: the offsets of the header list and of the chunk, the list, then the chunk. */
    fun encode(): ByteArray {
        val header = signedHeader?.encoded
        val list = if (header == null) ByteArray(0) else le(4 + header.size).putInt(4).put(header).array()
        val chunkBytes = encodeChunk(chunk)
        return le(8 + list.size + chunkBytes.size).putInt(8).putInt(8 + list.size).put(list).put(chunkBytes).array()
    }

    companion object {
        private const val CHUNK_FIXED_SIZE = 1 + 4 + PROOF_CHUNK_INCLUSION_PROOF_DEPTH * HASH_SIZE

        /** Spec `max_piece_length`: a piece with the largest header and the largest chunk. */
        const val MAX_SIZE = 3 * 4 + SignedAggregateHeader.MAX_SIZE + CHUNK_FIXED_SIZE + MAX_PROOF_CHUNK_SIZE

        private fun encodeChunk(chunk: ProofChunk): ByteArray {
            val buf = le(CHUNK_FIXED_SIZE + chunk.chunk.size).put(chunk.index.toByte()).putInt(CHUNK_FIXED_SIZE)
            chunk.inclusionProof.forEach { buf.put(it) }
            return buf.put(chunk.chunk).array()
        }

        private fun decodeChunk(bytes: ByteArray): ProofChunk {
            if (bytes.size < CHUNK_FIXED_SIZE) throw MalformedMessageException("ProofChunk of ${bytes.size} bytes")
            if (bytes.size > CHUNK_FIXED_SIZE + MAX_PROOF_CHUNK_SIZE) throw MalformedMessageException("Chunk too long")
            val buf = le(bytes)
            val index = buf.get().toInt() and 0xFF
            if (buf.int != CHUNK_FIXED_SIZE) throw MalformedMessageException("Bad chunk offset")
            val branch = (0 until PROOF_CHUNK_INCLUSION_PROOF_DEPTH).map { ByteArray(HASH_SIZE).also { b -> buf.get(b) } }
            return ProofChunk(index, bytes.copyOfRange(CHUNK_FIXED_SIZE, bytes.size), branch)
        }

        fun decode(bytes: ByteArray): AggregatePiece {
            if (bytes.size < 8) throw MalformedMessageException("AggregatePiece of ${bytes.size} bytes")
            val buf = le(bytes)
            val listOffset = buf.int
            val chunkOffset = buf.int
            if (listOffset != 8 || chunkOffset < 8 || chunkOffset > bytes.size) throw MalformedMessageException("Bad piece offsets")
            val list = bytes.copyOfRange(8, chunkOffset)
            val header = when {
                list.isEmpty() -> null
                list.size < 4 || le(list).int != 4 -> throw MalformedMessageException("Bad header list")
                else -> SignedAggregateHeader.decode(list.copyOfRange(4, list.size))
            }
            return AggregatePiece(header, decodeChunk(bytes.copyOfRange(chunkOffset, bytes.size)))
        }
    }
}

/** A decoded message about an aggregate. */
class ProofBroadcastMessage(
    val id: AggregateId,
    val metadata: ProofChunkMetadata?,
    val piece: AggregatePiece?
)

/** Encoding of the messages on the topic, and their size limits. */
object ProofBroadcastWire {

    /** Snappy's worst case compressed length of [length] bytes, as `snap::raw::max_compress_len`. */
    fun maxCompressedLength(length: Int) = 32 + length + length / 6

    /** The largest Waggle message on the topic, which Waggle's maximum message size must allow. */
    val MAX_MESSAGE_SIZE = maxCompressedLength(AggregatePiece.MAX_SIZE) + 1024

    /** Snappy block compression of an encoded piece. */
    fun encodePiece(piece: AggregatePiece): ByteArray = compress(piece.encode())

    /**
     * Decodes a piece, checking the size limits before decompressing so that a peer cannot make
     * the node allocate more than the largest valid piece takes.
     */
    fun decodePiece(data: ByteArray): AggregatePiece {
        val length = uncompressedLength(data)
        if (length > AggregatePiece.MAX_SIZE) throw MalformedMessageException("Piece decompresses to $length bytes")
        if (data.size > maxCompressedLength(length)) throw MalformedMessageException("Compressed piece of ${data.size} bytes")
        return AggregatePiece.decode(decompress(data, length))
    }

    fun encode(id: AggregateId, metadata: ProofChunkMetadata?, encodedPiece: ByteArray?) =
        WaggleMessage(id.encode(), metadata?.encode(), encodedPiece)

    fun decode(message: WaggleMessage): ProofBroadcastMessage {
        if (message.size > MAX_MESSAGE_SIZE) throw MalformedMessageException("Message of ${message.size} bytes")
        return ProofBroadcastMessage(
            AggregateId.decode(message.objectId),
            message.metadata?.let { ProofChunkMetadata.decode(it) },
            message.pieces?.let { decodePiece(it) }
        )
    }

    fun compress(data: ByteArray): ByteArray {
        val out = Unpooled.buffer(maxCompressedLength(data.size))
        try {
            Snappy().encode(Unpooled.wrappedBuffer(data), out, data.size)
            return ByteArray(out.readableBytes()).also { out.readBytes(it) }
        } finally {
            out.release()
        }
    }

    /** The length in the preamble of a Snappy block. */
    fun uncompressedLength(data: ByteArray): Int {
        var length = 0L
        for (i in 0 until minOf(data.size, 5)) {
            val b = data[i].toInt() and 0xFF
            length = length or ((b and 0x7F).toLong() shl (7 * i))
            if (b and 0x80 == 0) {
                if (length > Int.MAX_VALUE) break
                return length.toInt()
            }
        }
        throw MalformedMessageException("Bad Snappy preamble")
    }

    private fun decompress(data: ByteArray, length: Int): ByteArray {
        val out = Unpooled.buffer(length, length)
        try {
            Snappy().decode(Unpooled.wrappedBuffer(data), out)
            if (out.readableBytes() != length) throw MalformedMessageException("Snappy block shorter than its preamble")
            return ByteArray(length).also { out.readBytes(it) }
        } catch (e: MalformedMessageException) {
            throw e
        } catch (e: Exception) {
            throw MalformedMessageException("Bad Snappy block", e)
        } finally {
            out.release()
        }
    }
}

private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

private fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
