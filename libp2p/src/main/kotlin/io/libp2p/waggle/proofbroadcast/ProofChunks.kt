package io.libp2p.waggle.proofbroadcast

import java.security.MessageDigest

/**
 * Chunking of a leanVM `AttestationProof` and the Merkle commitment to its chunks, as in the
 * "Fast leanVM Proof Broadcast" EIP draft (Kamil Salakhiev).
 *
 * The serialized proof is split into [TOTAL_PROOF_CHUNKS] chunks of
 * `ceil(len / TOTAL_PROOF_CHUNKS)` bytes, without padding. The chunks' SHA-256 hashes are the
 * leaves of a Merkle tree of depth [PROOF_CHUNK_INCLUSION_PROOF_DEPTH], whose root,
 * `proof_chunks_root`, the aggregator signs in its header. Each chunk travels with its Merkle
 * branch, so it can be verified on its own against the signed root.
 */
object ProofChunks {
    const val TOTAL_PROOF_CHUNKS = 64
    const val PROOF_CHUNK_INCLUSION_PROOF_DEPTH = 6
    const val MAX_PROOF_CHUNK_SIZE = 16_384
    const val MAX_STARK_PROOF_SIZE = TOTAL_PROOF_CHUNKS * MAX_PROOF_CHUNK_SIZE
    const val HASH_SIZE = 32

    /** A bitmap with every chunk set. */
    const val ALL_CHUNKS = -1L

    fun sha256(vararg parts: ByteArray): ByteArray {
        val digest = MessageDigest.getInstance("SHA-256")
        parts.forEach { digest.update(it) }
        return digest.digest()
    }

    /**
     * Spec function `compute_proof_chunks`.
     *
     * @throws IllegalArgumentException when the proof is longer than [MAX_STARK_PROOF_SIZE]
     */
    fun split(proof: ByteArray): List<ByteArray> {
        require(proof.size <= MAX_STARK_PROOF_SIZE) { "Proof of ${proof.size} bytes is larger than $MAX_STARK_PROOF_SIZE" }
        val chunkSize = (proof.size + TOTAL_PROOF_CHUNKS - 1) / TOTAL_PROOF_CHUNKS
        return (0 until TOTAL_PROOF_CHUNKS).map { i ->
            val start = minOf(i * chunkSize, proof.size)
            proof.copyOfRange(start, minOf(start + chunkSize, proof.size))
        }
    }

    /**
     * Concatenates all the chunks of a proof, in order, if they are split the way [split] splits
     * the proof. Valid inclusion proofs alone do not tell: an aggregator could commit to another
     * split of the same proof, which must not be accepted, so that a proof has one valid set of
     * chunks.
     *
     * @return `null` when the chunks are not the canonical split of their concatenation
     */
    fun reassemble(chunks: List<ByteArray>): ByteArray? {
        if (chunks.size != TOTAL_PROOF_CHUNKS) return null
        val length = chunks.sumOf { it.size }
        val chunkSize = (length + TOTAL_PROOF_CHUNKS - 1) / TOTAL_PROOF_CHUNKS
        val proof = ByteArray(length)
        var offset = 0
        for (chunk in chunks) {
            if (chunk.size != minOf(chunkSize, length - offset)) return null
            chunk.copyInto(proof, offset)
            offset += chunk.size
        }
        return proof
    }

    /** Spec function `compute_proof_chunks_root`. */
    fun root(proof: ByteArray): ByteArray = MerkleTree(split(proof)).root

    /** Builds the [ProofChunk]s of [proof] and the root their inclusion proofs verify against. */
    fun build(proof: ByteArray): Pair<List<ProofChunk>, ByteArray> {
        val chunks = split(proof)
        val tree = MerkleTree(chunks)
        return chunks.mapIndexed { i, chunk -> ProofChunk(i, chunk, tree.branch(i)) } to tree.root
    }

    /** Spec function `is_valid_merkle_branch` for a leaf at [index] of a tree of [depth]. */
    fun isValidMerkleBranch(leaf: ByteArray, branch: List<ByteArray>, depth: Int, index: Int, root: ByteArray): Boolean {
        if (branch.size != depth) return false
        var value = leaf
        for (i in 0 until depth) {
            value = if ((index shr i) and 1 == 1) sha256(branch[i], value) else sha256(value, branch[i])
        }
        return value.contentEquals(root)
    }

    /** The Merkle tree over the hashes of the [TOTAL_PROOF_CHUNKS] chunks of a proof. */
    class MerkleTree(chunks: List<ByteArray>) {
        /** Levels from the leaves (0) up to the root ([PROOF_CHUNK_INCLUSION_PROOF_DEPTH]). */
        private val levels: List<List<ByteArray>>

        init {
            require(chunks.size == TOTAL_PROOF_CHUNKS)
            val levels = mutableListOf(chunks.map { sha256(it) })
            while (levels.last().size > 1) {
                levels += levels.last().chunked(2) { (left, right) -> sha256(left, right) }
            }
            this.levels = levels
        }

        val root: ByteArray get() = levels.last().single()

        /** The sibling hashes from the leaf at [index] up to the root. */
        fun branch(index: Int): List<ByteArray> =
            (0 until PROOF_CHUNK_INCLUSION_PROOF_DEPTH).map { level -> levels[level][(index shr level) xor 1] }
    }
}

/**
 * A chunk of a proof with its index and Merkle branch (spec container `ProofChunk`).
 *
 * @param index `0` through [ProofChunks.TOTAL_PROOF_CHUNKS] `- 1` for a valid chunk; a decoded
 *   chunk may carry any `uint8`
 */
class ProofChunk(
    val index: Int,
    val chunk: ByteArray,
    val inclusionProof: List<ByteArray>
) {
    /**
     * Spec function `verify_proof_chunk_inclusion_proof`. Only the low bits of [index] are
     * covered by the branch, so the index bound is checked here too.
     */
    fun verifyInclusionProof(proofChunksRoot: ByteArray): Boolean =
        index in 0 until ProofChunks.TOTAL_PROOF_CHUNKS &&
            ProofChunks.isValidMerkleBranch(
                ProofChunks.sha256(chunk),
                inclusionProof,
                ProofChunks.PROOF_CHUNK_INCLUSION_PROOF_DEPTH,
                index,
                proofChunksRoot
            )

    override fun equals(other: Any?) =
        other is ProofChunk && index == other.index && chunk.contentEquals(other.chunk) &&
            inclusionProof.size == other.inclusionProof.size &&
            inclusionProof.zip(other.inclusionProof).all { (a, b) -> a.contentEquals(b) }

    override fun hashCode() = 31 * index + chunk.contentHashCode()

    override fun toString() = "ProofChunk(#$index, ${chunk.size}B)"
}
