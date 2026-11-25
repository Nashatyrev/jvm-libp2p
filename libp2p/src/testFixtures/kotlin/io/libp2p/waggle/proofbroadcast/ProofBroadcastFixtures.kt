package io.libp2p.waggle.proofbroadcast

import io.libp2p.waggle.proofbroadcast.SignedAggregateHeader.Companion.XMSS_SIGNATURE_SIZE
import java.util.BitSet

/**
 * A proof of [length] pseudo-random bytes: like a real STARK proof, it does not compress, and no
 * two chunks are equal.
 */
fun testProof(length: Int, seed: Int = 0): ByteArray = ByteArray(length).also { java.util.Random(seed.toLong()).nextBytes(it) }

/**
 * A stand-in leanXMSS signature of [message] by [aggregatorIndex]: SHA-256 of both, repeated
 * to the size of a real one. [TestAggregates.verifySignature] checks it.
 */
fun fakeSignature(aggregatorIndex: Long, message: ByteArray): ByteArray {
    val digest = ProofChunks.sha256(longBytes(aggregatorIndex), message)
    return ByteArray(XMSS_SIGNATURE_SIZE) { digest[it % digest.size] }
}

private fun longBytes(v: Long) = ByteArray(8) { (v shr (8 * it)).toByte() }

/** An aggregate as its aggregator publishes it. */
class TestAggregate(
    val header: SignedAggregateHeader,
    val chunks: List<ProofChunk>,
    val proof: ByteArray
) {
    val id get() = header.message.id
    val chunkSize get() = chunks.maxOf { it.chunk.size }
    override fun toString() = "TestAggregate(${header.message}, ${proof.size}B)"
}

object TestAggregates {
    const val COMMITTEE_SIZE = 2048

    fun create(
        slot: Long,
        aggregatorIndex: Long,
        proofSize: Int = 200_000,
        committeeIndex: Long = 0,
        attesters: Iterable<Int> = 0 until COMMITTEE_SIZE / 2,
        seed: Int = aggregatorIndex.toInt(),
        validSignature: Boolean = true,
        proof: ByteArray = testProof(proofSize, seed)
    ): TestAggregate {
        val (chunks, root) = ProofChunks.build(proof)
        val bits = BitSet().also { b -> attesters.forEach { b.set(it) } }
        val data = ByteArray(AggregateHeader.ATTESTATION_DATA_SIZE) { (slot + committeeIndex + it).toByte() }
        val message = AggregateHeader(aggregatorIndex, slot, committeeIndex, data, COMMITTEE_SIZE, bits, root)
        val signature = if (validSignature) fakeSignature(aggregatorIndex, message.encoded) else ByteArray(XMSS_SIGNATURE_SIZE)
        return TestAggregate(SignedAggregateHeader(message, signature), chunks, proof)
    }

    fun verifySignature(header: SignedAggregateHeader) =
        header.signature.contentEquals(fakeSignature(header.message.aggregatorIndex, header.message.encoded))
}
