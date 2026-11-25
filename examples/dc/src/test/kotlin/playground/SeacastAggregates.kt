package playground

import io.libp2p.example.dc.DcNetwork
import io.libp2p.example.dc.DcPeerGraph
import io.libp2p.example.dc.seacast.LadderConfig
import io.libp2p.example.dc.seacast.LadderNetwork
import io.libp2p.example.dc.seacast.LadderNodeProgram
import io.libp2p.example.dc.seacast.LadderRecorder
import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.sim.SimNodeId
import kotlin.random.Random
import kotlin.time.Duration

/**
 * Aggregates carried by a SEACAST broadcast ([LadderNodeProgram]) that runs on every node next to
 * its gossip program, over the same peer graph and QUIC connections. Each aggregate is one SEACAST
 * payload (a group), published by a pool node drawn at random; group `slot * aggregatesPerSlot + i`
 * is the i-th aggregate of that slot. The SEACAST mesh is a random [LadderConfig.meshDegree]-regular
 * subgraph of the peer graph, as in the ladder prototype.
 */
class SeacastAggregates<R>(
    private val network: DcNetwork<R>,
    graph: DcPeerGraph<R>,
    private val slotTimes: List<Duration>,
    private val publishOffset: Duration,
    private val aggregatesPerSlot: Int,
    private val completeAt: Duration,
    private val config: LadderConfig,
    publisherGroup: String = "validator-pools",
    seed: Long = 7
) {
    private val groupCount = slotTimes.size * aggregatesPerSlot
    val recorder = LadderRecorder(network.nodeCount, groupCount, horizon = slotTimes.let { it.last() - it.first() } + publishOffset * 2)

    private val dialTargets = graph.dialTargets()
    private val mesh: List<Set<SimNodeId>> =
        LadderNetwork.randomSubgraph(List(network.nodeCount) { graph.peersOf(it) }, config.meshDegree, Random(seed))

    private val publishes: Map<SimNodeId, Map<Int, Duration>> = run {
        val pools = network.nodes.filter { it.groupName == publisherGroup }.map { it.simNodeId }
        require(pools.isNotEmpty()) { "no nodes in group $publisherGroup" }
        val random = Random(seed + 1)
        val res = HashMap<SimNodeId, MutableMap<Int, Duration>>()
        for (slot in slotTimes.indices) for (i in 0 until aggregatesPerSlot) {
            res.getOrPut(pools[random.nextInt(pools.size)]) { HashMap() }[slot * aggregatesPerSlot + i] =
                slotTimes[slot] + publishOffset
        }
        res
    }

    fun programOf(id: SimNodeId): NodeProgram = LadderNodeProgram(
        simNodeId = id,
        connectToNodeIds = dialTargets.getValue(id),
        meshPeers = mesh[id],
        config = config,
        uplinkBytesPerSecond = network.node(id).uploadBandwidthBytesPerSecond,
        publishes = publishes[id].orEmpty(),
        recorder = recorder,
        completeAt = completeAt,
        randomSeed = 1_000_003L * 7 + id
    )

    fun describe(): String =
        "rung ${config.rung} (${LadderConfig.CARD_NAMES[config.rung]}), payload ${config.payloadBytes} B in " +
            "K=${config.k} N=${config.n} chunks of ${config.chunkDataBytes} B, mesh D=${config.meshDegree} " +
            "(mean ${"%.1f".format(mesh.map { it.size }.average())}), $aggregatesPerSlot aggregates/slot at $publishOffset " +
            "from ${publishes.size} pool nodes"

    /** Whole-aggregate arrival (completion at K chunks) per group, as time in the slot, and bytes per node per slot. */
    fun printArrival(warmupSlots: Int, slotCount: Int) {
        val measured = warmupSlots until slotCount
        println("seacast aggregates (slots $measured): arrival as time in slot, s; bytes received per node per slot:")
        network.nodes.groupBy { it.groupName }.forEach { (group, nodes) ->
            val ids = nodes.map { it.simNodeId }
            val times = ArrayList<Double>()
            var expected = 0
            var chunkBytes = 0L
            var controlBytes = 0L
            for (slot in measured) for (i in 0 until aggregatesPerSlot) {
                val g = slot * aggregatesPerSlot + i
                val pub = recorder.publishedAt(g) ?: continue
                val delays = recorder.delays(g, ids)
                expected += delays.size
                delays.filterNotNull().forEach { times += (pub + it - slotTimes[slot]).inWholeMicroseconds / 1e6 }
                ids.forEach { n ->
                    chunkBytes += recorder.get(recorder.chunkBytesIn, g, n)
                    controlBytes += recorder.get(recorder.controlBytesIn, g, n)
                }
            }
            times.sort()
            fun pct(q: Double) = if (times.isEmpty()) Double.NaN else times[minOf(times.size - 1, (q * times.size).toInt())]
            val perNodeSlot = ids.size.toDouble() * measured.count()
            println(
                "  %-16s complete=%d/%d (%.2f%%) p50=%.2f p90=%.2f p99=%.2f max=%.2f; chunk %.1f MB + control %.2f MB per node per slot".format(
                    group, times.size, expected, 100.0 * times.size / maxOf(1, expected),
                    pct(0.5), pct(0.9), pct(0.99), times.lastOrNull() ?: Double.NaN,
                    chunkBytes / perNodeSlot / 1e6, controlBytes / perNodeSlot / 1e6
                )
            )
        }
    }
}
