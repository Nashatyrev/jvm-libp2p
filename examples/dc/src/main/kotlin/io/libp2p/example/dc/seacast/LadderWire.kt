package io.libp2p.example.dc.seacast

import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator

/**
 * The frames of the ladder protocol. Every frame names one group (one payload) and is written as
 * one length-prefixed record on the sender's outbound stream to a peer.
 *
 * Only what the protocol logic reads is encoded (kind, group, indices); every frame is padded to the
 * size the modelled wire format would have ([LadderWireSizes]), so bytes on the simulated links
 * match what the real encoding would cost without building it.
 */
sealed class LadderFrame {
    abstract val group: Int

    /** A chunk of the group. [solicited]: an answer to an ask, not a push. */
    data class Chunk(
        override val group: Int,
        val index: Int,
        val dataBytes: Int,
        val solicited: Boolean
    ) : LadderFrame()

    /**
     * IDONTWANT carrying holdings: "I hold these". Per-id (one id per index) before card 7, the
     * sender's whole bitmap for the group after it.
     */
    data class Have(override val group: Int, val indices: IntArray, val bitmap: Boolean) : LadderFrame()

    /** IHAVE: "I can send you these". */
    data class IHave(override val group: Int, val indices: IntArray, val bitmap: Boolean) : LadderFrame()

    /** IWANT: "send me these". */
    data class IWant(override val group: Int, val indices: IntArray) : LadderFrame()

    /** First frame on a stream: who the writer is (the simulator's node id). Not a group frame. */
    data class Hello(val nodeId: Int) : LadderFrame() {
        override val group: Int get() = -1
    }

    val isChunk: Boolean get() = this is Chunk
}

/**
 * Modelled sizes of the wire format, after the measured research implementation (spec §2, §9): a
 * 101-byte structured message id, per-id control before bitmaps, a chunk header carrying the id,
 * the descriptor and a Merkle proof.
 */
data class LadderWireSizes(
    /** Message id as the measured implementation sent it in IHAVE/IWANT/IDONTWANT. */
    val messageIdBytes: Int = 101,
    /** Per-chunk header: id, descriptor, proof, protobuf framing. Whole-message gossip has no proof. */
    val chunkHeaderBytes: Int = 101 + 40 + 7 * 32 + 16,
    /** Header of a whole gossipsub message (topic, id, framing). */
    val wholeMessageHeaderBytes: Int = 101 + 40,
    /** A HAVE/IHAVE bitmap string: magic, version, group key, plus the bitmap. */
    val bitmapHeaderBytes: Int = 4 + 1 + 32,
    /** An ask by index (WantIndex). */
    val wantIndexBytes: Int = 4 + 1 + 32 + 4,
    /** Protobuf RPC + control framing per frame. */
    val frameOverheadBytes: Int = 8
) {
    fun sizeOf(frame: LadderFrame, segmented: Boolean, groupChunks: Int): Int = frameOverheadBytes + when (frame) {
        is LadderFrame.Chunk -> frame.dataBytes + if (segmented) chunkHeaderBytes else wholeMessageHeaderBytes
        is LadderFrame.Have ->
            if (frame.bitmap) bitmapHeaderBytes + (groupChunks + 7) / 8 else frame.indices.size * (messageIdBytes + 2)
        is LadderFrame.IHave ->
            if (frame.bitmap) bitmapHeaderBytes + (groupChunks + 7) / 8 else frame.indices.size * (messageIdBytes + 2)
        is LadderFrame.IWant ->
            if (segmented) frame.indices.size * (wantIndexBytes + 2) else frame.indices.size * (messageIdBytes + 2)
        is LadderFrame.Hello -> 4
    }
}

object LadderCodec {
    private const val CHUNK: Int = 1
    private const val HAVE: Int = 2
    private const val IHAVE: Int = 3
    private const val IWANT: Int = 4
    private const val HELLO: Int = 5

    /** Kind, group, flags, index count (or chunk index and data size), indices; then padding. */
    private fun encodedCoreSize(frame: LadderFrame): Int = 1 + 4 + 1 + when (frame) {
        is LadderFrame.Chunk -> 8
        is LadderFrame.Have -> indicesSize(frame.indices, frame.bitmap)
        is LadderFrame.IHave -> indicesSize(frame.indices, frame.bitmap)
        is LadderFrame.IWant -> indicesSize(frame.indices, false)
        is LadderFrame.Hello -> 0
    }

    /**
     * Shared zero padding. A frame's padding is a read-only slice of it, so a payload's bytes cost no
     * memory while they wait in a queue; only the transport's own copy does.
     */
    private val ZEROS: ByteBuf = io.netty.buffer.Unpooled.unreleasableBuffer(
        io.netty.buffer.Unpooled.directBuffer(4 * 1024 * 1024).writeZero(4 * 1024 * 1024).asReadOnly()
    )

    fun encode(alloc: ByteBufAllocator, frame: LadderFrame, modelledSize: Int): ByteBuf {
        val size = maxOf(modelledSize, encodedCoreSize(frame))
        val core = encodedCoreSize(frame)
        val pad = size - core
        if (pad <= 1024) return encodeFlat(alloc, frame, size)
        require(pad <= ZEROS.capacity()) { "frame of $size bytes is larger than the padding buffer" }
        val head = encodeFlat(alloc, frame, core)
        return io.netty.buffer.Unpooled.wrappedBuffer(head, ZEROS.slice(0, pad))
    }

    private fun encodeFlat(alloc: ByteBufAllocator, frame: LadderFrame, size: Int): ByteBuf {
        val buf = alloc.buffer(size, size)
        buf.writeByte(
            when (frame) {
                is LadderFrame.Chunk -> CHUNK
                is LadderFrame.Have -> HAVE
                is LadderFrame.IHave -> IHAVE
                is LadderFrame.IWant -> IWANT
                is LadderFrame.Hello -> HELLO
            }
        )
        buf.writeInt(if (frame is LadderFrame.Hello) frame.nodeId else frame.group)
        when (frame) {
            is LadderFrame.Chunk -> {
                buf.writeByte(if (frame.solicited) 1 else 0)
                buf.writeInt(frame.index)
                buf.writeInt(frame.dataBytes)
            }
            is LadderFrame.Have -> writeIndices(buf, frame.indices, frame.bitmap)
            is LadderFrame.IHave -> writeIndices(buf, frame.indices, frame.bitmap)
            is LadderFrame.IWant -> writeIndices(buf, frame.indices, false)
            is LadderFrame.Hello -> Unit
        }
        buf.writeZero(size - buf.writerIndex())
        return buf
    }

    private fun indicesSize(indices: IntArray, bitmap: Boolean): Int =
        2 + if (bitmap) ((indices.maxOrNull() ?: -1) + 8) / 8 else 2 * indices.size

    /** As a bitmap (bit i = index i) when [bitmap], else as a list of 16-bit indices. */
    private fun writeIndices(buf: ByteBuf, indices: IntArray, bitmap: Boolean) {
        buf.writeByte(if (bitmap) 1 else 0)
        if (bitmap) {
            val bits = java.util.BitSet().also { b -> indices.forEach { b.set(it) } }.toByteArray()
            buf.writeShort(bits.size)
            buf.writeBytes(bits)
        } else {
            buf.writeShort(indices.size)
            indices.forEach { buf.writeShort(it) }
        }
    }

    private fun readIndices(buf: ByteBuf): Pair<Boolean, IntArray> {
        val bitmap = buf.readByte().toInt() == 1
        val n = buf.readUnsignedShort()
        return if (bitmap) {
            val bytes = ByteArray(n).also { buf.readBytes(it) }
            true to java.util.BitSet.valueOf(bytes).stream().toArray()
        } else {
            false to IntArray(n) { buf.readUnsignedShort() }
        }
    }

    fun decode(buf: ByteBuf): LadderFrame {
        val kind = buf.readByte().toInt()
        val group = buf.readInt()
        return when (kind) {
            CHUNK -> {
                val solicited = buf.readByte().toInt() == 1
                val index = buf.readInt()
                val dataBytes = buf.readInt()
                LadderFrame.Chunk(group, index, dataBytes, solicited)
            }
            HAVE -> readIndices(buf).let { (bm, idx) -> LadderFrame.Have(group, idx, bm) }
            IHAVE -> readIndices(buf).let { (bm, idx) -> LadderFrame.IHave(group, idx, bm) }
            IWANT -> readIndices(buf).let { (_, idx) -> LadderFrame.IWant(group, idx) }
            HELLO -> LadderFrame.Hello(group)
            else -> throw IllegalArgumentException("Unknown ladder frame kind $kind")
        }
    }
}
