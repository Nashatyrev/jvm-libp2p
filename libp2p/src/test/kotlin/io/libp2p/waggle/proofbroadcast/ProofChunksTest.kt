package io.libp2p.waggle.proofbroadcast

import io.libp2p.waggle.proofbroadcast.ProofChunks.MAX_STARK_PROOF_SIZE
import io.libp2p.waggle.proofbroadcast.ProofChunks.TOTAL_PROOF_CHUNKS
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

/** Mirrors the tests of `proof_chunk.rs` in the Lighthouse branch. */
class ProofChunksTest {

    @Test
    fun `constants are consistent`() {
        assertThat(1 shl ProofChunks.PROOF_CHUNK_INCLUSION_PROOF_DEPTH).isEqualTo(TOTAL_PROOF_CHUNKS)
        assertThat(MAX_STARK_PROOF_SIZE / TOTAL_PROOF_CHUNKS).isEqualTo(ProofChunks.MAX_PROOF_CHUNK_SIZE)
        assertThat(MAX_STARK_PROOF_SIZE).isEqualTo(1_048_576)
    }

    @ParameterizedTest
    @ValueSource(ints = [0, 1, 63, 64, 65, 200_000, MAX_STARK_PROOF_SIZE])
    fun `chunks concatenate to the proof`(length: Int) {
        val proof = testProof(length)
        val chunks = ProofChunks.split(proof)
        val chunkSize = (length + TOTAL_PROOF_CHUNKS - 1) / TOTAL_PROOF_CHUNKS

        assertThat(chunks).hasSize(TOTAL_PROOF_CHUNKS)
        assertThat(chunks).allMatch { it.size <= chunkSize }
        assertThat(chunks.reduce { a, b -> a + b }).isEqualTo(proof)
        assertThat(ProofChunks.reassemble(chunks)).isEqualTo(proof)
    }

    @Test
    fun `chunks of the example proof are 3125 bytes`() {
        assertThat(ProofChunks.split(testProof(200_000))).allMatch { it.size == 3125 }
    }

    @Test
    fun `chunks are unpadded and trailing ones can be empty`() {
        // (length, chunk size, non-empty chunks)
        listOf(
            Triple(0, 0, 0),
            Triple(1, 1, 1),
            Triple(TOTAL_PROOF_CHUNKS - 1, 1, TOTAL_PROOF_CHUNKS - 1),
            Triple(TOTAL_PROOF_CHUNKS + 1, 2, TOTAL_PROOF_CHUNKS / 2 + 1),
            Triple(10 * TOTAL_PROOF_CHUNKS + 3, 11, (10 * TOTAL_PROOF_CHUNKS + 3 + 10) / 11)
        ).forEach { (length, chunkSize, nonEmpty) ->
            val chunks = ProofChunks.split(testProof(length))
            assertThat(chunks.count { it.isNotEmpty() }).describedAs("length $length").isEqualTo(nonEmpty)
            assertThat(chunks.filter { it.isNotEmpty() }.dropLast(1)).allMatch { it.size == chunkSize }
        }
    }

    @Test
    fun `a proof larger than the maximum is refused`() {
        assertThatThrownBy { ProofChunks.split(ByteArray(MAX_STARK_PROOF_SIZE + 1)) }.isInstanceOf(IllegalArgumentException::class.java)
    }

    @Test
    fun `non-canonical splits do not reassemble`() {
        val chunks = ProofChunks.split(testProof(1000)).toMutableList()
        assertThat(ProofChunks.reassemble(chunks.drop(1))).isNull()
        assertThat(ProofChunks.reassemble(chunks + listOf(ByteArray(0)))).isNull()

        // move a byte from one chunk to the next: same concatenation, another split
        val moved = chunks.toMutableList()
        moved[0] = chunks[0].copyOf(chunks[0].size - 1)
        moved[1] = byteArrayOf(chunks[0].last()) + chunks[1]
        assertThat(moved.reduce { a, b -> a + b }).isEqualTo(chunks.reduce { a, b -> a + b })
        assertThat(ProofChunks.reassemble(moved)).isNull()
    }

    @Test
    fun `the root is the merkle root of the chunk hashes`() {
        val proof = testProof(5000)
        var level = ProofChunks.split(proof).map { ProofChunks.sha256(it) }
        while (level.size > 1) level = level.chunked(2).map { (a, b) -> ProofChunks.sha256(a, b) }

        assertThat(ProofChunks.root(proof)).isEqualTo(level.single())
        assertThat(ProofChunks.build(proof).second).isEqualTo(level.single())
    }

    @Test
    fun `every chunk verifies against the root`() {
        val (chunks, root) = ProofChunks.build(testProof(200_000))

        assertThat(chunks.map { it.index }).isEqualTo((0 until TOTAL_PROOF_CHUNKS).toList())
        assertThat(chunks).allMatch { it.verifyInclusionProof(root) }
        assertThat(chunks).allMatch { it.inclusionProof.size == 6 }
    }

    @Test
    fun `tampered chunks do not verify`() {
        val (chunks, root) = ProofChunks.build(testProof(200_000))
        val chunk = chunks[17]

        val data = chunk.chunk.clone().also { it[5] = (it[5] + 1).toByte() }
        assertThat(ProofChunk(17, data, chunk.inclusionProof).verifyInclusionProof(root)).isFalse()
        assertThat(ProofChunk(18, chunk.chunk, chunk.inclusionProof).verifyInclusionProof(root)).isFalse()
        val branch = chunk.inclusionProof.toMutableList().also { it[3] = ByteArray(32) }
        assertThat(ProofChunk(17, chunk.chunk, branch).verifyInclusionProof(root)).isFalse()
        assertThat(ProofChunk(17, chunk.chunk, chunk.inclusionProof.dropLast(1)).verifyInclusionProof(root)).isFalse()
        assertThat(chunk.verifyInclusionProof(ProofChunks.root(testProof(200_000, seed = 1)))).isFalse()
    }

    @Test
    fun `an index beyond the chunk count does not verify even if its low bits do`() {
        val (chunks, root) = ProofChunks.build(testProof(1000))
        val chunk = chunks[3]

        assertThat(ProofChunk(3 + TOTAL_PROOF_CHUNKS, chunk.chunk, chunk.inclusionProof).verifyInclusionProof(root)).isFalse()
    }

    @Test
    fun `empty trailing chunks verify too`() {
        val (chunks, root) = ProofChunks.build(testProof(65))
        assertThat(chunks.last().chunk).isEmpty()
        assertThat(chunks.last().verifyInclusionProof(root)).isTrue()
    }
}
