package io.libp2p.waggle.proofbroadcast

import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleConfig
import io.libp2p.waggle.WaggleTestNode
import io.libp2p.waggle.WaggleTestNode.Companion.waitFor
import io.libp2p.waggle.WaggleTransport
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** [ProofBroadcast] over real Waggle hosts. */
class ProofBroadcastHostTest {

    private val nodes = mutableListOf<Node>()

    private inner class Node(transport: WaggleTransport) {
        val waggle = Waggle(WaggleConfig(maxProtobufSize = ProofBroadcastWire.MAX_MESSAGE_SIZE))
        val host = WaggleTestNode("node-${nodes.size}", waggle, transport).also { it.start().get(5, TimeUnit.SECONDS) }
        val app = TestProofBroadcastApp().also { it.clock = { waggle.scheduler.nanoTime() } }
        val engine: ProofBroadcast = ProofBroadcast.subscribe(waggle, TOPIC, app, random = Random(nodes.size.toLong())).get(5, TimeUnit.SECONDS)

        fun <T> onEventThread(task: () -> T): T {
            val result = CompletableFuture<T>()
            waggle.scheduler.execute { result.complete(task()) }
            return result.get(5, TimeUnit.SECONDS)
        }

        fun proofs() = onEventThread { app.aggregates.map { it.second } }
        fun penalties() = onEventThread { app.penalties.toList() }
        fun stats() = onEventThread { engine.stats.toString() }
    }

    @AfterEach
    fun stop() {
        CompletableFuture.allOf(*nodes.map { it.host.stop() }.toTypedArray()).get(10, TimeUnit.SECONDS)
    }

    /** [count] hosts in a ring with a chord across, all subscribed to the topic. */
    private fun network(transport: WaggleTransport, count: Int): List<Node> {
        repeat(count) { nodes += Node(transport) }
        val links = (0 until count).map { it to (it + 1) % count } + listOf(0 to count / 2)
        links.forEach { (a, b) -> nodes[a].host.connect(nodes[b].host) }
        links.forEach { (a, b) ->
            waitFor(description = "subscriptions $a-$b") {
                nodes[b].host.peerId in nodes[a].host.subscribedPeers(TOPIC) && nodes[a].host.peerId in nodes[b].host.publishingPeers(TOPIC)
            }
        }
        return nodes
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `an aggregate reaches every host`(transport: WaggleTransport) {
        val nodes = network(transport, 6)
        val aggregate = TestAggregates.create(slot = 1, aggregatorIndex = 7)

        nodes[0].engine.publish(aggregate.header, aggregate.chunks)

        waitFor(15_000, { "proofs at ${nodes.map { it.proofs().size }}: ${nodes.map { it.stats() }}" }) {
            nodes.drop(1).all { it.proofs().size == 1 }
        }
        assertThat(nodes.drop(1).map { it.proofs().single() }).allMatch { it.contentEquals(aggregate.proof) }
        assertThat(nodes.flatMap { it.penalties() }).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `aggregates of several aggregators arrive together`(transport: WaggleTransport) {
        val nodes = network(transport, 5)
        val aggregates = (0 until 3).map { TestAggregates.create(slot = 1, aggregatorIndex = it.toLong(), committeeIndex = it.toLong()) }

        aggregates.forEachIndexed { i, a -> nodes[i * 2].engine.publish(a.header, a.chunks) }

        waitFor(15_000, { "proofs at ${nodes.map { it.proofs().size }}" }) {
            nodes.withIndex().all { (i, n) -> n.proofs().size == aggregates.size - (if (i % 2 == 0 && i / 2 < aggregates.size) 1 else 0) }
        }
        assertThat(nodes.flatMap { it.penalties() }).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `the largest proof fits the message limits`(transport: WaggleTransport) {
        val nodes = network(transport, 3)
        val aggregate = TestAggregates.create(slot = 1, aggregatorIndex = 7, proofSize = ProofChunks.MAX_STARK_PROOF_SIZE)

        nodes[0].engine.publish(aggregate.header, aggregate.chunks)

        waitFor(15_000, { "proofs at ${nodes.map { it.proofs().size }}" }) { nodes.drop(1).all { it.proofs().size == 1 } }
        assertThat(nodes.drop(1).map { it.proofs().single() }).allMatch { it.contentEquals(aggregate.proof) }
    }

    companion object {
        private const val TOPIC = "/eth2/00000000/beacon_aggregate_and_proof/ssz_snappy"
    }
}
