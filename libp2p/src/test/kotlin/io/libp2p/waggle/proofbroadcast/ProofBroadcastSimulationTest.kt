package io.libp2p.waggle.proofbroadcast

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test

/**
 * Dissemination of aggregates over simulated networks: bandwidth-limited uplinks, latency, and
 * nodes that misbehave. Deterministic, as everything runs on one virtual clock.
 */
class ProofBroadcastSimulationTest {

    private fun ProofBroadcastSimulation.report(label: String, aggregate: TestAggregate, publishedAt: Long, nodes: List<ProofBroadcastSimulation.Node> = honest): Report {
        val times = completionMillis(aggregate.id, publishedAt, nodes.filter { it.completedAt(aggregate.id) != publishedAt })
        val receivers = nodes.size - 1
        val chunkBytes = nodes.sumOf { it.engine.stats.bytesReceived }
        val headers = nodes.sumOf { it.engine.stats.headersReceived }
        val report = Report(
            completed = times.size,
            p50 = times.percentile(50.0),
            p99 = times.percentile(99.0),
            max = times.lastOrNull() ?: Double.NaN,
            duplication = chunkBytes.toDouble() / receivers / aggregate.proof.size,
            headersPerNode = headers.toDouble() / receivers,
            wireBytesPerNode = nodes.sumOf { it.bytesReceived }.toDouble() / receivers
        )
        println("$label: $report")
        return report
    }

    data class Report(
        val completed: Int,
        val p50: Double,
        val p99: Double,
        val max: Double,
        /** Bytes of metadata and pieces received per receiving node, over the proof size. */
        val duplication: Double,
        val headersPerNode: Double,
        val wireBytesPerNode: Double
    ) {
        override fun toString() = "completed=$completed p50=%.1fms p99=%.1fms max=%.1fms received=%.2fx proof, headers/node=%.2f, wire/node=%.0fKiB"
            .format(p50, p99, max, duplication, headersPerNode, wireBytesPerNode / 1024)
    }

    private fun publishOne(sim: ProofBroadcastSimulation, publisher: Int = 0, aggregate: TestAggregate = TestAggregates.create(slot = 1, aggregatorIndex = 7)): Pair<TestAggregate, Long> {
        sim.start()
        val at = sim.scheduler.now
        sim.nodes[publisher].publish(aggregate)
        return aggregate to at
    }

    @Test
    fun `one aggregate reaches every node of a large network`() {
        val sim = ProofBroadcastSimulation(nodeCount = 200, degree = 8)
        val (aggregate, at) = publishOne(sim)

        assertThat(sim.runUntilComplete(listOf(aggregate.id))).isTrue()

        val report = sim.report("200 nodes, 100 Mbit/s", aggregate, at)
        assertThat(report.completed).isEqualTo(199)
        assertThat(sim.nodes.flatMap { it.app.aggregates }.map { it.second }).allMatch { it.contentEquals(aggregate.proof) }
        // a proof of 200 kB at 100 Mbit/s is 16 ms a hop; chunks are forwarded as they arrive
        assertThat(report.p99).isLessThan(1000.0)
        // each node pushes every chunk it gets to PUSH_PEERS = 2 peers, so ~2 copies arrive per node
        assertThat(report.duplication).isLessThan(3.0)
        // the EIP's open question: a node gets the header from every peer that pushes it a first
        // chunk before its announcement arrives there
        assertThat(report.headersPerNode).isLessThan(8.0)
        assertThat(sim.nodes.flatMap { it.app.penalties }).isEmpty()
    }

    @Test
    fun `the same seed gives the same run`() {
        fun run(): List<Long?> {
            val sim = ProofBroadcastSimulation(nodeCount = 50, degree = 6, seed = 7)
            val (aggregate, _) = publishOne(sim)
            sim.runUntilComplete(listOf(aggregate.id))
            return sim.nodes.map { it.completedAt(aggregate.id) }
        }
        assertThat(run()).isEqualTo(run())
    }

    @Test
    fun `the aggregates of a slot from many aggregators all arrive`() {
        // sized to the 512 MB test heap: every node holds every chunk
        val sim = ProofBroadcastSimulation(nodeCount = 50, degree = 8, uplinkBitsPerSecond = 50_000_000)
        sim.start()
        val at = sim.scheduler.now
        val aggregates = (0 until 8).map { TestAggregates.create(slot = 1, aggregatorIndex = it.toLong(), committeeIndex = it.toLong(), proofSize = 100_000) }
        aggregates.forEachIndexed { i, a -> sim.nodes[i * 6].publish(a) }

        val done = sim.runUntilComplete(aggregates.map { it.id }, limitMillis = 60_000)
        if (!done) {
            sim.honest.forEach { n ->
                aggregates.filter { n.completedAt(it.id) == null }.forEach { a ->
                    println("MISSING $n agg=${a.id.aggregatorIndex} state=${n.engine.aggregateState(a.id)} links=${n.links.size} stats=${n.engine.stats}")
                }
            }
        }
        assertThat(done).isTrue()

        val last = sim.honest.maxOf { n -> aggregates.maxOf { n.completedAt(it.id)!! } }
        println("8 aggregates over 50 nodes at 50 Mbit/s: all everywhere after %.0f ms".format((last - at) / 1e6))
        assertThat(sim.honest).allMatch { n -> n.app.aggregates.size + 1 >= aggregates.size }
    }

    @Test
    fun `a slow network still completes, pipelining chunks over hops`() {
        val sim = ProofBroadcastSimulation(nodeCount = 100, degree = 8, uplinkBitsPerSecond = 10_000_000, latencyMillis = 50)
        val (aggregate, at) = publishOne(sim)

        assertThat(sim.runUntilComplete(listOf(aggregate.id), limitMillis = 60_000)).isTrue()

        val report = sim.report("100 nodes, 10 Mbit/s, 50 ms", aggregate, at)
        // one full 200 kB transfer takes 160 ms at 10 Mbit/s; store-and-forward over ~4 hops would take > 640 ms
        assertThat(report.p50).isLessThan(2000.0)
    }

    @Test
    fun `silent nodes do not stop dissemination`() {
        val sim = ProofBroadcastSimulation(nodeCount = 100, degree = 10, behaviour = { if (it % 10 in 1..3) SimBehaviour.SILENT else SimBehaviour.HONEST })
        val (aggregate, at) = publishOne(sim)

        assertThat(sim.runUntilComplete(listOf(aggregate.id))).isTrue()

        sim.report("30% silent", aggregate, at)
        assertThat(sim.honest.flatMap { it.app.penalties }).isEmpty()
    }

    @Test
    fun `corrupting nodes are penalized and the honest ones complete`() {
        val corrupting = setOf(3, 17, 29, 41, 55, 68, 72, 86, 91)
        val sim = ProofBroadcastSimulation(nodeCount = 100, degree = 10, behaviour = { if (it in corrupting) SimBehaviour.CORRUPTING else SimBehaviour.HONEST })
        val (aggregate, at) = publishOne(sim)

        assertThat(sim.runUntilComplete(listOf(aggregate.id))).isTrue()

        sim.report("9% corrupting", aggregate, at)
        val penalized = sim.honest.flatMap { n -> n.app.penalties.map { it.first } }.toSet()
        assertThat(penalized).isNotEmpty()
        assertThat(penalized).allMatch { peer -> sim.nodes.single { it.peerId == peer }.behaviour == SimBehaviour.CORRUPTING }
        assertThat(sim.honest.flatMap { it.app.penalties }.map { it.second }.toSet()).isSubsetOf("invalid_chunk", "duplicate_chunk")
        assertThat(sim.honest.flatMap { it.app.aggregates }.map { it.second }).allMatch { it.contentEquals(aggregate.proof) }
    }

    @Test
    fun `nodes announcing chunks they do not have only slow requests down`() {
        val sim = ProofBroadcastSimulation(
            nodeCount = 100,
            degree = 10,
            config = ProofBroadcastConfig(pushPeers = 1),
            behaviour = { if (it % 5 == 1) SimBehaviour.LYING else SimBehaviour.HONEST }
        )
        val (aggregate, at) = publishOne(sim)

        assertThat(sim.runUntilComplete(listOf(aggregate.id), limitMillis = 60_000)).isTrue()

        sim.report("20% lying, one push per chunk", aggregate, at)
        assertThat(sim.honest.sumOf { it.engine.stats.requestsRetried }).isPositive()
    }

    @Test
    fun `an invalid proof spreads before it is found invalid, then stops`() {
        val sim = ProofBroadcastSimulation(nodeCount = 60, degree = 8)
        sim.nodes.forEach { it.app.aggregateOutcome = { _, _ -> AggregateOutcome.INVALID } }
        val (aggregate, _) = publishOne(sim)

        sim.runFor(5_000)

        // The EIP's security consideration: every chunk is committed to, so the proof is forwarded
        // before anyone can tell it is invalid, and reaches most nodes. Nodes that find it invalid
        // stop serving it, so the last ones may not complete.
        val reached = sim.honest.drop(1).count { it.app.aggregates.size == 1 }
        println("Invalid proof reached $reached of ${sim.honest.size - 1} nodes")
        assertThat(reached).isGreaterThan((sim.honest.size - 1) / 2)
        assertThat(sim.honest.drop(1).filter { it.app.aggregates.isNotEmpty() }).allMatch { it.engine.aggregateState(aggregate.id)!!.invalid }
        assertThat(sim.nodes.flatMap { it.app.penalties }).isEmpty()
        // the nodes that found it invalid send no more of its chunks; the others, which cannot
        // tell yet, still exchange what they have
        val invalidAt = sim.honest.filter { it.engine.aggregateState(aggregate.id)?.invalid == true }
        val chunksSent = invalidAt.associateWith { it.engine.stats.chunksPushed + it.engine.stats.chunksServed }
        sim.runFor(5_000)
        assertThat(invalidAt).allMatch { it.engine.stats.chunksPushed + it.engine.stats.chunksServed == chunksSent[it] }
    }

    @Test
    fun `an equivocating aggregator splits the network without penalties`() {
        val sim = ProofBroadcastSimulation(nodeCount = 80, degree = 8)
        sim.start()
        val first = TestAggregates.create(slot = 1, aggregatorIndex = 7, attesters = 0 until 1000)
        val second = TestAggregates.create(slot = 1, aggregatorIndex = 7, attesters = 0 until 900)
        val other = TestAggregates.create(slot = 1, aggregatorIndex = 8)
        sim.nodes[0].publish(first)
        sim.nodes[40].publish(second)
        sim.nodes[20].publish(other)

        sim.runFor(5_000)

        val holders = sim.nodes.map { n -> listOf(first, second).count { n.engine.aggregateState(it.id)?.holdsHeader == true } }
        assertThat(holders).allMatch { it == 1 }
        assertThat(sim.nodes).allMatch { it.completedAt(other.id) != null }
        assertThat(sim.nodes.flatMap { it.app.penalties }).isEmpty()
        println(
            "Equivocation: ${sim.nodes.count { it.engine.aggregateState(first.id)?.holdsHeader == true }} nodes hold the first, " +
                "${sim.nodes.count { it.engine.aggregateState(second.id)?.holdsHeader == true }} the second"
        )
    }

    @Test
    fun `an aggregate covered by a complete one is not fetched further`() {
        val sim = ProofBroadcastSimulation(nodeCount = 60, degree = 8)
        sim.start()
        val full = TestAggregates.create(slot = 1, aggregatorIndex = 1, attesters = 0 until 2048)
        val part = TestAggregates.create(slot = 1, aggregatorIndex = 2, attesters = 0 until 1024)
        sim.nodes[0].publish(full)
        sim.runUntilComplete(listOf(full.id))
        val bytesBefore = sim.nodes.sumOf { it.bytesSent }
        val requestsBefore = sim.honest.sumOf { it.engine.stats.requestsSent }

        sim.nodes[30].publish(part)
        sim.runFor(5_000)

        // nodes stop requesting it: it is pushed, but only a part of the network completes it
        val completed = sim.honest.count { it.completedAt(part.id) != null }
        val covered = sim.honest.count { it.engine.aggregateState(part.id)?.covered == true }
        println("Covered aggregate: completed at $completed nodes, covered at $covered, %.0f KiB sent per node".format((sim.nodes.sumOf { it.bytesSent } - bytesBefore) / 1024.0 / sim.nodes.size))
        assertThat(covered).isPositive()
        // pushes still bring it to some nodes, but the others stop short of it
        assertThat(completed).isLessThan(sim.honest.size / 2)
        assertThat(sim.honest.sumOf { it.engine.stats.requestsSent } - requestsBefore).isLessThan(sim.honest.size.toLong())
    }

    @Test
    fun `a node that connects late gets the aggregate from its peers`() {
        val sim = ProofBroadcastSimulation(nodeCount = 40, degree = 6, unlinked = setOf(39))
        val (aggregate, _) = publishOne(sim)
        assertThat(sim.runUntilComplete(listOf(aggregate.id))).isTrue()
        sim.runFor(2_000)
        val newcomer = sim.nodes.last()
        assertThat(newcomer.completedAt(aggregate.id)).isNull()

        // long after the push phase: what its new peers announce is all it can go by
        val joinedAt = sim.scheduler.now
        sim.nodes.take(3).forEach { sim.connect(newcomer, it) }
        sim.runFor(3_000)

        assertThat(newcomer.completedAt(aggregate.id)).isNotNull()
        println("Late node completed %.0f ms after joining".format((newcomer.completedAt(aggregate.id)!! - joinedAt) / 1e6))
    }

    @Test
    fun `the header reaches a node a few times at most`() {
        val sim = ProofBroadcastSimulation(nodeCount = 150, degree = 12)
        val (aggregate, at) = publishOne(sim)
        sim.runUntilComplete(listOf(aggregate.id))

        val report = sim.report("150 nodes, degree 12", aggregate, at)
        // EIP open question: a peer gets the header from each node that pushes it a first chunk
        // before its announcement arrives there
        val maxHeaders = sim.nodes.maxOf { it.engine.stats.headersReceived }
        println("Headers per node: avg %.2f, max %d".format(report.headersPerNode, maxHeaders))
        assertThat(maxHeaders).isLessThanOrEqualTo(12)
    }
}
