package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import io.libp2p.etc.types.toWBytes
import java.nio.ByteBuffer

/**
 * A test object made of [pieceCount] fixed-size pieces, tracked by a bitmap.
 *
 * With the defaults (8 pieces of 1024 bytes, 8-byte big-endian object ids) the wire
 * format matches the Waggle interop test spec (libp2p/test-plans#866):
 * - `piecesMetadata` is a bitmap in which bit `i` is set when the node holds piece `i`
 * - `pieces` is a bitmap of the pieces carried, followed by their payloads in
 *   ascending piece order
 *
 * Bitmaps are `ceil(pieceCount / 8)` bytes, bit `i` in byte `i / 8`.
 */
class BitmapObject(
    val objectId: WBytes,
    val pieceCount: Int = 8,
    val pieceSize: Int = 1024
) {
    init {
        require(pieceCount > 0)
        require(pieceSize > 0 && pieceSize % Long.SIZE_BYTES == 0)
    }

    private val pieces = arrayOfNulls<ByteArray>(pieceCount)

    val bitmapSize get() = bitmapSize(pieceCount)

    fun has(index: Int) = pieces[index] != null

    fun heldCount() = pieces.count { it != null }

    fun isComplete() = pieces.all { it != null }

    fun piece(index: Int): ByteArray? = pieces[index]?.clone()

    /**
     * Generates the pieces in [indices] deterministically from the object id, as the
     * interop harness does: piece `i` is a run of big-endian u64 counters starting at
     * `objectId + i * pieceSize / 8`.
     */
    fun fill(indices: Iterable<Int>) {
        val start = ByteBuffer.wrap(objectId.array.copyOf(Long.SIZE_BYTES)).long
        val countersPerPiece = pieceSize / Long.SIZE_BYTES
        indices.forEach { i ->
            val buf = ByteBuffer.allocate(pieceSize)
            var counter = start + i.toLong() * countersPerPiece
            repeat(countersPerPiece) { buf.putLong(counter++) }
            pieces[i] = buf.array()
        }
    }

    fun fillAll() = fill(0 until pieceCount)

    /**
     * Adds the pieces in a `pieces` payload, skipping the ones already held.
     *
     * @return `true` when at least one new piece was added
     * @throws InvalidShardDataException when the payload is malformed
     */
    fun extend(data: ByteArray): Boolean {
        if (data.size < bitmapSize) throw InvalidShardDataException("Pieces payload shorter than its bitmap")
        val payloadSize = data.size - bitmapSize
        if (payloadSize % pieceSize != 0) throw InvalidShardDataException("Pieces payload is not whole pieces")
        val carried = (0 until pieceCount).filter { isSet(data, it) }
        if (carried.size * pieceSize != payloadSize) throw InvalidShardDataException("Pieces payload does not match its bitmap")
        if ((pieceCount until bitmapSize * 8).any { isSet(data, it) }) throw InvalidShardDataException("Piece index out of range")
        var added = false
        carried.forEachIndexed { n, i ->
            if (pieces[i] == null) {
                val offset = bitmapSize + n * pieceSize
                pieces[i] = data.copyOfRange(offset, offset + pieceSize)
                added = true
            }
        }
        return added
    }

    fun metadataBytes(): ByteArray = bitmapOf((0 until pieceCount).filter { has(it) })

    /** An immutable snapshot of this object to publish. */
    fun shard() = BitmapShard(objectId, pieceCount, pieceSize, pieces.map { it?.clone() })

    companion object {
        fun bitmapSize(pieceCount: Int) = (pieceCount + 7) / 8

        fun isSet(bitmap: ByteArray, index: Int) =
            index / 8 < bitmap.size && (bitmap[index / 8].toInt() shr (index % 8)) and 1 == 1

        fun objectIdOf(id: Long): WBytes = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(id).array().toWBytes()
    }

    private fun bitmapOf(indices: Iterable<Int>): ByteArray {
        val bitmap = ByteArray(bitmapSize)
        indices.forEach { bitmap[it / 8] = (bitmap[it / 8].toInt() or (1 shl (it % 8))).toByte() }
        return bitmap
    }
}

/** A published, immutable snapshot of a [BitmapObject]. */
class BitmapShard(
    override val objectId: WBytes,
    private val pieceCount: Int,
    private val pieceSize: Int,
    private val pieces: List<ByteArray?>
) : Shard {

    private val bitmapSize = BitmapObject.bitmapSize(pieceCount)

    override fun metadata(): Metadata =
        BitmapMetadata(bitmapSize, ByteArray(bitmapSize).also { bitmap -> pieces.forEachIndexed { i, p -> if (p != null) setBit(bitmap, i) } })

    override fun actionFromMetadata(peerId: PeerId, peerMetadata: ByteArray?): Action {
        val theirs = peerMetadata ?: ByteArray(bitmapSize)
        if (theirs.size != bitmapSize) throw InvalidShardDataException("Bitmap of ${theirs.size} bytes, expected $bitmapSize")
        val need = (0 until pieceCount).any { BitmapObject.isSet(theirs, it) && pieces[it] == null }
        val toSend = (0 until pieceCount).filter { !BitmapObject.isSet(theirs, it) && pieces[it] != null }
        if (toSend.isEmpty()) return Action(need, null)

        val sentBitmap = ByteArray(bitmapSize).also { b -> toSend.forEach { setBit(b, it) } }
        val data = ByteBuffer.allocate(bitmapSize + toSend.size * pieceSize)
        data.put(sentBitmap)
        toSend.forEach { data.put(pieces[it]!!) }
        val after = BitmapMetadata(bitmapSize, theirs.clone()).also { it.update(sentBitmap) }
        return Action(need, Action.Send(data.array(), after))
    }

    override fun toString() = "BitmapShard($objectId, ${pieces.count { it != null }}/$pieceCount)"

    private fun setBit(bitmap: ByteArray, i: Int) {
        bitmap[i / 8] = (bitmap[i / 8].toInt() or (1 shl (i % 8))).toByte()
    }
}

/** A piece bitmap; [update] ORs another bitmap into it. */
class BitmapMetadata(private val size: Int, private val bitmap: ByteArray) : Metadata {

    override fun toBytes(): ByteArray = bitmap.clone()

    override fun update(data: ByteArray): Boolean {
        if (data.size != size) throw InvalidShardDataException("Bitmap of ${data.size} bytes, expected $size")
        var changed = false
        data.indices.forEach { i ->
            val merged = (bitmap[i].toInt() or data[i].toInt()).toByte()
            if (merged != bitmap[i]) {
                bitmap[i] = merged
                changed = true
            }
        }
        return changed
    }

    override fun toString() = "BitmapMetadata(${bitmap.joinToString("") { "%02x".format(it) }})"
}
