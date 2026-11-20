package io.libp2p.example.dc.seacast

import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.program.NodeProgramFactory
import io.libp2p.quicsim.runner.BandwidthQueueDiscipline
import io.libp2p.quicsim.runner.DatagramTrafficAggregate
import io.libp2p.quicsim.runner.SimulatedQuicScenarioRunner
import io.libp2p.quicsim.scenario.QuicScenario
import io.libp2p.quicsim.scenario.RegionalNetworkDescriptor
import io.libp2p.quicsim.scenario.RegionalNetworkTopologyBuilder
import io.libp2p.quicsim.sim.SimNodeId
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** The five regions of the SEACAST posts' latency model, with their weights. */
enum class LadderRegion(val weight: Double) { EU(0.35), NA_EAST(0.20), NA_WEST(0.10), ASIA(0.25), REST(0.10) }

/** Which of the posts' three networks. */
enum class LadderNetworkKind {
    /** Every node at 50 Mbps up / 100 down, builder included. */
    ALL_HOME,

    /** 20 % of nodes at 1 Gbps, the builder a home node. */
    MIXED_HOME_BUILDER,

    /** 20 % of nodes at 1 Gbps, the builder among them. */
    MIXED_DC_BUILDER
}

data class LadderNetworkConfig(
    val kind: LadderNetworkKind = LadderNetworkKind.ALL_HOME,
    val nodeCount: Int = 500,
    /** Connections per node: a random regular graph. */
    val degree: Int = 70,
    val homeUpBytesPerSecond: Long = 50_000_000L / 8,
    val homeDownBytesPerSecond: Long = 100_000_000L / 8,
    val fastBytesPerSecond: Long = 1_000_000_000L / 8,
    val fastShare: Double = 0.2,
    val payloads: Int = 6,
    val payloadInterval: Duration = 12.seconds,
    /** Time for every connection and stream to come up before the first payload. */
    val startDelay: Duration = 5.seconds,
    val seed: Long = 1
) {
    val publishTimes: List<Duration> get() = List(payloads) { startDelay + payloadInterval * it }
    val completeAt: Duration get() = publishTimes.last() + payloadInterval
}

/**
 * The network of the posts: nodes over five regions (one-way latency matrix in ms, mean one-way
 * ~56 ms), a random [LadderNetworkConfig.degree]-regular connection graph, and a static gossipsub
 * mesh of D peers chosen among the connections. Differences from the posts' simnet: no per-pair
 * latency factor (their 0.8-1.2 jitter), and the simulator routes via one router per region, so a
 * pair's latency is access + router + access.
 */
class LadderNetwork(val config: LadderNetworkConfig, meshDegree: Int) {
    private val random = Random(config.seed)
    val nodeCount = config.nodeCount
    val regions: List<LadderRegion> = run {
        // largest remainder over the weights, then shuffled
        val raw = LadderRegion.values().map { it to it.weight * nodeCount }
        val counts = raw.associate { (r, x) -> r to x.toInt() }.toMutableMap()
        raw.sortedByDescending { (_, x) -> x - x.toInt() }.take(nodeCount - counts.values.sum())
            .forEach { (r, _) -> counts[r] = counts.getValue(r) + 1 }
        counts.flatMap { (r, c) -> List(c) { r } }.shuffled(random)
    }

    /** Nodes at the fast rate. */
    val fast: Set<SimNodeId> = when (config.kind) {
        LadderNetworkKind.ALL_HOME -> emptySet()
        else -> (0 until nodeCount).shuffled(random).take((nodeCount * config.fastShare).toInt()).toSet()
    }

    val builder: SimNodeId = when (config.kind) {
        LadderNetworkKind.MIXED_DC_BUILDER -> fast.minOrNull()!!
        else -> (0 until nodeCount).first { it !in fast }
    }

    fun uplink(id: SimNodeId) = if (id in fast) config.fastBytesPerSecond else config.homeUpBytesPerSecond
    fun downlink(id: SimNodeId) = if (id in fast) config.fastBytesPerSecond else config.homeDownBytesPerSecond

    val adjacency: List<Set<SimNodeId>> = randomRegularGraph(nodeCount, config.degree, random)

    /** Each edge dialled once, from a random end. */
    val dialTargets: Map<SimNodeId, List<SimNodeId>> = run {
        val t = (0 until nodeCount).associateWith { mutableListOf<SimNodeId>() }
        adjacency.forEachIndexed { a, ps -> ps.filter { it > a }.forEach { b -> if (random.nextBoolean()) t.getValue(a) += b else t.getValue(b) += a } }
        t
    }

    val mesh: List<Set<SimNodeId>> = randomSubgraph(adjacency, meshDegree, random)

    val topology = RegionalNetworkTopologyBuilder(DESCRIPTOR).also { b ->
        (0 until nodeCount).forEach { b.addHost("node-$it", regions[it], downlink(it), uplink(it)) }
    }.build()

    override fun toString(): String {
        val meshSizes = mesh.map { it.size }
        return "LadderNetwork(${config.kind}, $nodeCount nodes, degree ${config.degree}, fast ${fast.size}, " +
            "builder $builder (${if (builder in fast) "fast" else "home"}), mesh avg %.2f min %d max %d, regions %s)".format(
                meshSizes.average(), meshSizes.minOrNull(), meshSizes.maxOrNull(), regions.groupingBy { it }.eachCount()
            )
    }

    companion object {
        /** One-way ms between regions (EU, NA_EAST, NA_WEST, ASIA, REST); the diagonal is within a region. */
        private val ONE_WAY_MS = arrayOf(
            intArrayOf(8, 40, 70, 90, 110),
            intArrayOf(40, 8, 30, 80, 60),
            intArrayOf(70, 30, 8, 60, 70),
            intArrayOf(90, 80, 60, 10, 70),
            intArrayOf(110, 60, 70, 70, 15)
        )

        val DESCRIPTOR: RegionalNetworkDescriptor<LadderRegion> = run {
            fun access(r: LadderRegion) = ONE_WAY_MS[r.ordinal][r.ordinal].toDouble() / 2
            RegionalNetworkDescriptor(
                regions = LadderRegion.values().toList(),
                routerId = { "router-${it.name.lowercase()}" },
                routerLatency = { a, b ->
                    if (a == b) 0.milliseconds
                    else (ONE_WAY_MS[a.ordinal][b.ordinal] - access(a) - access(b)).milliseconds
                },
                accessLatency = { access(it).milliseconds }
            )
        }

        /** A random regular graph: a circulant on a shuffled ring, mixed by double-edge swaps. */
        fun randomRegularGraph(n: Int, d: Int, random: Random): List<Set<SimNodeId>> {
            require(d < n && d % 2 == 0) { "degree $d must be even and below $n" }
            val order = (0 until n).shuffled(random)
            val adj = List(n) { HashSet<SimNodeId>() }
            for (i in 0 until n) for (s in 1..d / 2) {
                val a = order[i]
                val b = order[(i + s) % n]
                adj[a] += b; adj[b] += a
            }
            val edges = adj.flatMapIndexed { a, ps -> ps.filter { it > a }.map { intArrayOf(a, it) } }.toMutableList()
            repeat(edges.size * 10) {
                val e1 = edges[random.nextInt(edges.size)]
                val e2 = edges[random.nextInt(edges.size)]
                val (a, b) = e1[0] to e1[1]
                val (c, dd) = if (random.nextBoolean()) e2[0] to e2[1] else e2[1] to e2[0]
                if (setOf(a, b, c, dd).size < 4 || c in adj[a] || dd in adj[b]) return@repeat
                adj[a] -= b; adj[b] -= a; adj[c] -= dd; adj[dd] -= c
                adj[a] += c; adj[c] += a; adj[b] += dd; adj[dd] += b
                e1[0] = a; e1[1] = c; e2[0] = b; e2[1] = dd
            }
            return adj
        }

        /** A symmetric subgraph of [adjacency] with at most [d] edges per node, as full as greedy gets it. */
        fun randomSubgraph(adjacency: List<Set<SimNodeId>>, d: Int, random: Random): List<Set<SimNodeId>> {
            val sub = List(adjacency.size) { HashSet<SimNodeId>() }
            val edges = adjacency.flatMapIndexed { a, ps -> ps.filter { it > a }.map { a to it } }.shuffled(random)
            for ((a, b) in edges) if (sub[a].size < d && sub[b].size < d) { sub[a] += b; sub[b] += a }
            return sub
        }
    }
}

class LadderNodeProgramFactory(
    val network: LadderNetwork,
    val config: LadderConfig,
    val recorder: LadderRecorder
) : NodeProgramFactory {
    override fun createNode(id: SimNodeId): NodeProgram = LadderNodeProgram(
        simNodeId = id,
        connectToNodeIds = network.dialTargets.getValue(id),
        meshPeers = network.mesh[id],
        config = config,
        uplinkBytesPerSecond = network.uplink(id),
        publishes = if (id == network.builder) network.config.publishTimes.withIndex().associate { it.index to it.value } else emptyMap(),
        recorder = recorder,
        completeAt = network.config.completeAt,
        randomSeed = network.config.seed * 1_000_003 + id
    )
}

/** One rung on one network: p99 and copies per warm payload, and their medians. */
data class LadderResult(
    val rung: Int,
    val kind: LadderNetworkKind,
    val p99: List<Duration>,
    val p50: List<Duration>,
    /** Copies of the payload received per node, data + control, until the last node completes. */
    val copies: List<Double>,
    val dataCopies: List<Double>,
    /** UDP bytes received per node (QUIC headers, ACKs, retransmissions) in the same window, in copies. */
    val udpCopies: List<Double>,
    val completeShare: List<Double>,
    val duplicateShare: List<Double>,
    val asksPerNode: List<Double>,
    val wallSeconds: Long,
    /**
     * Copies counted as go-gossipsub counts RPCs: data and control frames received whole by the
     * time the last node completes. [copies] also counts frames still arriving then.
     */
    val frameCopies: List<Double> = copies
) {
    private fun med(xs: List<Double>) = xs.sorted().let { if (it.isEmpty()) Double.NaN else it[(it.size - 1) / 2] }
    private fun medD(xs: List<Duration>) = xs.sorted().let { it[(it.size - 1) / 2] }
    val p99Ms get() = medD(p99).inWholeMicroseconds / 1000.0
    val p50Ms get() = medD(p50).inWholeMicroseconds / 1000.0
    val copiesMedian get() = med(copies)
    val udpCopiesMedian get() = med(udpCopies)

    fun csv(): String = listOf(
        rung, kind.name.lowercase(), "%.1f".format(p99Ms), "%.1f".format(p50Ms), "%.3f".format(copiesMedian),
        "%.3f".format(med(dataCopies)), "%.3f".format(udpCopiesMedian), "%.4f".format(completeShare.minOrNull()),
        "%.3f".format(med(duplicateShare)), "%.1f".format(med(asksPerNode)), wallSeconds,
        p99.joinToString(";") { "%.0f".format(it.inWholeMicroseconds / 1000.0) },
        copies.joinToString(";") { "%.3f".format(it) },
        "%.3f".format(med(frameCopies))
    ).joinToString(",")

    override fun toString(): String =
        "rung %2d %-20s p99 %7.1f ms  p50 %7.1f ms  copies %.2f (frames %.2f, data %.2f, udp %.2f)  complete>=%.4f  dup %.2f  asks/node %.1f  [%ds]".format(
            rung, kind.name.lowercase(), p99Ms, p50Ms, copiesMedian, med(frameCopies), med(dataCopies), udpCopiesMedian,
            completeShare.minOrNull(), med(duplicateShare), med(asksPerNode), wallSeconds
        ) + "\n         per payload p99 ms: " + p99.joinToString(" ") { "%.0f".format(it.inWholeMicroseconds / 1000.0) } +
            "  copies: " + copies.joinToString(" ") { "%.2f".format(it) }

    companion object {
        const val CSV_HEADER =
            "rung,network,p99_ms,p50_ms,copies,data_copies,udp_copies,min_complete_share,dup_share,asks_per_node,wall_s,p99_per_payload,copies_per_payload,frame_copies"
    }
}

object LadderScenario {

    fun run(
        rung: Int,
        networkConfig: LadderNetworkConfig,
        configure: (LadderConfig) -> LadderConfig = { it }
    ): LadderResult {
        val config = configure(LadderConfig(rung))
        val network = LadderNetwork(networkConfig, config.meshDegree)
        println("ladder rung $rung (${LadderConfig.CARD_NAMES[rung]}): $network")
        val recorder = LadderRecorder(network.nodeCount, networkConfig.payloads, horizon = networkConfig.payloadInterval)
        val traffic = DatagramTrafficAggregate(
            bucketDuration = 10.milliseconds,
            nodeCount = network.nodeCount,
            runDuration = networkConfig.completeAt + 10.seconds
        )
        val started = System.currentTimeMillis()
        SimulatedQuicScenarioRunner(
            latencyWindowParallelism = Runtime.getRuntime().availableProcessors(),
            bandwidthQueueDiscipline = BandwidthQueueDiscipline.FQ_CODEL,
            datagramPacketTraceRecorder = traffic
        ).run(
            QuicScenario(
                name = "seacast-ladder-rung$rung-${networkConfig.kind.name.lowercase()}-${network.nodeCount}n",
                network = network.topology,
                maxRunDuration = networkConfig.completeAt + 10.seconds,
                createNodeProgramFactory = { LadderNodeProgramFactory(network, config, recorder) }
            )
        )
        val wall = (System.currentTimeMillis() - started) / 1000

        val warm = 1 until networkConfig.payloads // the first payload runs on cold QUIC windows
        val p99 = ArrayList<Duration>()
        val p50 = ArrayList<Duration>()
        val copies = ArrayList<Double>()
        val dataCopies = ArrayList<Double>()
        val frameCopies = ArrayList<Double>()
        val udpCopies = ArrayList<Double>()
        val completeShare = ArrayList<Double>()
        val dupShare = ArrayList<Double>()
        val asks = ArrayList<Double>()
        val nodes = network.nodeCount
        for (g in warm) {
            val delays = recorder.delays(g)
            val done = delays.filterNotNull().sorted()
            completeShare += done.size.toDouble() / delays.size
            // nearest rank over all receivers; a receiver that never completed counts as infinite
            fun pct(q: Double): Duration {
                val rank = kotlin.math.ceil(q * delays.size).toInt().coerceAtLeast(1)
                return if (rank <= done.size) done[rank - 1] else Duration.INFINITE
            }
            p99 += pct(0.99)
            p50 += pct(0.50)
            val last = done.lastOrNull() ?: networkConfig.payloadInterval
            val (chunkBytes, controlBytes) = recorder.receivedUntil(g, last)
            val pub0 = recorder.publishedAt(g)!!
            copies += recorder.rawReceived(pub0, pub0 + last).toDouble() / nodes / config.payloadBytes
            frameCopies += (chunkBytes + controlBytes).toDouble() / nodes / config.payloadBytes
            dataCopies += chunkBytes.toDouble() / nodes / config.payloadBytes
            val pub = recorder.publishedAt(g)!!
            udpCopies += traffic.totals(from = pub, until = pub + last + 10.milliseconds).bytesReceived.toDouble() / nodes / config.payloadBytes
            val chunksIn = (0 until nodes).sumOf { recorder.get(recorder.chunksIn, g, it) }
            dupShare += (0 until nodes).sumOf { recorder.get(recorder.duplicateChunksIn, g, it) }.toDouble() / maxOf(1, chunksIn)
            asks += (0 until nodes).sumOf { recorder.get(recorder.asksOut, g, it) }.toDouble() / nodes
        }
        return LadderResult(rung, networkConfig.kind, p99, p50, copies, dataCopies, udpCopies, completeShare, dupShare, asks, wall, frameCopies)
    }
}
