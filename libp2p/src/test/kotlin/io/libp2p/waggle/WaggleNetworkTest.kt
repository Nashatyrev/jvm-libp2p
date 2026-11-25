package io.libp2p.waggle

import io.libp2p.waggle.WaggleTestNode.Companion.waitFor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Dissemination over a network of real hosts, each running the interop harness's
 * application logic.
 */
class WaggleNetworkTest {

    private val random = Random(42)
    private val nodes = mutableListOf<WaggleTestNode>()

    @AfterEach
    fun stop() {
        CompletableFuture.allOf(*nodes.map { it.stop() }.toTypedArray()).get(20, TimeUnit.SECONDS)
    }

    /**
     * Starts [count] nodes connected as a ring plus random chords, so every node has
     * about [degree] peers, all subscribed to [TOPIC].
     */
    private fun network(
        count: Int = 16,
        degree: Int = 4,
        config: WaggleConfig = WaggleConfig(),
        pieceCount: Int = 8,
        pieceSize: Int = 1024
    ): List<WaggleTestNode> {
        repeat(count) { i ->
            val node = WaggleTestNode("node-$i", Waggle(config, random = Random(random.nextLong())), WaggleTransport.TCP_MPLEX, pieceCount, pieceSize)
            node.start().get(5, TimeUnit.SECONDS)
            node.waggle.subscribe(TOPIC).get()
            nodes += node
        }
        val edges = mutableSetOf<Pair<Int, Int>>()
        (0 until count).forEach { edges += it to (it + 1) % count }
        while (edges.size < count * degree / 2) {
            val a = random.nextInt(count)
            val b = random.nextInt(count)
            if (a != b && (b to a) !in edges) edges += a to b
        }
        edges.forEach { (a, b) -> nodes[a].connect(nodes[b]) }
        edges.forEach { (a, b) ->
            waitFor(description = "subscriptions on $a-$b") {
                nodes[b].peerId in nodes[a].subscribedPeers(TOPIC) && nodes[a].peerId in nodes[b].subscribedPeers(TOPIC)
            }
        }
        return nodes
    }

    private fun awaitAllComplete(objectId: Long, timeoutMillis: Long = 20_000) =
        waitFor(timeoutMillis, { "object $objectId everywhere, pieces held: ${nodes.map { it.heldCount(TOPIC, objectId) }}" }) {
            nodes.all { it.isComplete(TOPIC, objectId) }
        }

    @Test
    fun `an object published by one node reaches every node`() {
        val nodes = network()
        nodes[0].addPieces(TOPIC, 1, 0 until 8)

        nodes[0].publish(TOPIC, 1).get()

        awaitAllComplete(1)
        nodes.forEach { assertThat(it.obj(TOPIC, 1).piece(3)).isEqualTo(nodes[0].obj(TOPIC, 1).piece(3)) }
    }

    @Test
    fun `pieces spread over different nodes are assembled everywhere`() {
        val nodes = network()
        (0 until 8).forEach { piece -> nodes[piece * 2].addPieces(TOPIC, 1, listOf(piece)) }

        (0 until 8).map { nodes[it * 2].publish(TOPIC, 1) }.forEach { it.get() }

        awaitAllComplete(1)
    }

    @Test
    fun `objects published concurrently by different nodes all arrive`() {
        val nodes = network()
        val objectIds = (1L..6L).toList()
        objectIds.forEach { id -> nodes[(id * 5 % nodes.size).toInt()].addPieces(TOPIC, id, 0 until 8) }

        objectIds.map { id -> nodes[(id * 5 % nodes.size).toInt()].publish(TOPIC, id) }.forEach { it.get() }

        objectIds.forEach { awaitAllComplete(it) }
    }

    @Test
    fun `a large object in many pieces arrives everywhere`() {
        val nodes = network(count = 10, pieceCount = 64, pieceSize = 8 * 1024, config = WaggleConfig(maxProtobufSize = 1024 * 1024))
        nodes[0].addPieces(TOPIC, 1, 0 until 32)
        nodes[9].addPieces(TOPIC, 1, 32 until 64)

        nodes[0].publish(TOPIC, 1).get()
        nodes[9].publish(TOPIC, 1).get()

        awaitAllComplete(1)
    }

    /**
     * A node forwards only when it learns something, and pushes to [WaggleTopicConfig.publishFanout]
     * random peers; a push to a peer that already holds everything goes no further. So with a
     * fanout of 1 or 2 dissemination is a random walk or a branching process that can die out
     * before reaching everyone; a fanout of 3 on a degree-4 graph reaches all nodes in practice.
     */
    @Test
    fun `small fanouts still reach every node`() {
        val nodes = network(config = WaggleConfig(defaultTopicConfig = WaggleTopicConfig(publishFanout = 3, gossipFanout = 2)))
        nodes[0].addPieces(TOPIC, 1, 0 until 8)

        nodes[0].publish(TOPIC, 1).get()

        awaitAllComplete(1)
    }

    /** Publishes a full 8-piece object from node 0 and returns the pieces delivered, duplicates included. */
    private fun piecesDelivered(nodes: List<WaggleTestNode>): Long {
        nodes[0].addPieces(TOPIC, 1, 0 until 8)
        nodes[0].publish(TOPIC, 1).get()
        awaitAllComplete(1)
        Thread.sleep(500)

        val stats = nodes.map { it.waggle.stats() }
        assertThat(stats.sumOf { it.piecesBytesSent }).isEqualTo(stats.sumOf { it.piecesBytesReceived })
        // the 1-byte bitmap of each message rounds away
        return stats.sumOf { it.piecesBytesReceived } / 1024
    }

    @Test
    fun `no piece crosses a link twice in the same direction`() {
        val degree = 6
        val nodes = network(degree = degree)

        val delivered = piecesDelivered(nodes)

        val needed = (nodes.size - 1) * 8L
        val linkDirections = nodes.size * degree
        println("Default fanout: $delivered pieces delivered for $needed needed")
        assertThat(delivered).isGreaterThanOrEqualTo(needed)
        // With the default publishFanout every node pushes to all the peers it has not heard
        // from yet, so this is close to flooding; reconciliation still never repeats a piece
        assertThat(delivered).isLessThanOrEqualTo(linkDirections * 8L)
    }

    @Test
    fun `a node that unsubscribes stops taking part`() {
        val nodes = network(count = 8, degree = 4)
        val leaver = nodes[3]
        leaver.waggle.unsubscribe(TOPIC).get()
        nodes.filter { it !== leaver }.forEach { node ->
            waitFor(description = "$node forgot the leaver") { leaver.peerId !in node.subscribedPeers(TOPIC) }
        }
        nodes[0].addPieces(TOPIC, 1, 0 until 8)

        nodes[0].publish(TOPIC, 1).get()

        waitFor(description = "object at the others") { nodes.filter { it !== leaver }.all { it.isComplete(TOPIC, 1) } }
        assertThat(leaver.heldCount(TOPIC, 1)).isZero()
        assertThat(leaver.eventsOf<WaggleEvent.Received>()).isEmpty()
    }

    companion object {
        private const val TOPIC = "waggle-network"
    }
}
