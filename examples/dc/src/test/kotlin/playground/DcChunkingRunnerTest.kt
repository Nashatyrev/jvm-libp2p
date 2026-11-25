package playground

import io.libp2p.etc.types.millis
import io.libp2p.example.dc.Bandwidths
import io.libp2p.example.dc.Bandwidths.mbitPerSecond
import io.libp2p.example.dc.DcLink
import io.libp2p.example.dc.DcNetworkBuilder
import io.libp2p.example.dc.DcPublisherSelection
import io.libp2p.example.dc.DcRunConfig
import io.libp2p.example.dc.DcScenario
import io.libp2p.example.dc.DcSlotMessageConfig
import io.libp2p.example.dc.DcSlotMessageTopics
import io.libp2p.example.dc.DcSlotMessageType
import io.libp2p.example.dc.peerGraph
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.pubsub.gossip.IWantPolicy
import io.libp2p.quicsim.runner.SimulatedQuicScenarioRunner
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * One object broadcast by one publisher, sent either as a single gossip message or split into
 * chunks: does chunking get the whole object to everyone sooner?
 *
 * The `large network` population scaled down 10x: 10 pools (10 Gbit/s), 60 VPS (500 Mbit/s) and
 * 10 each of upper (200/100), mid (100/50) and low (50/25) home nodes, 30 peers each, eth gossip
 * D=8/6/12/6 with a 700 ms heartbeat, disciplined IWANT. Each slot one pool node publishes the
 * object on a global topic; the first slot runs on cold QUIC windows and is not counted. A node
 * holds the object once its last chunk has arrived.
 *
 * Variants (`dc.chunk.variants`, default all three):
 *  - `single`: one message of the whole size (IDONTWANT applies: it is above the 16 KiB threshold)
 *  - `chunked`: `dc.chunk.count` messages, published as one batch (no IDONTWANT: below threshold)
 *  - `chunked-idw`: as `chunked`, with the IDONTWANT size threshold at 0
 *
 * ```
 * ./gradlew :examples:dc:simulation --tests "*DcChunkingRunnerTest*" -Ddc.heap=24g -Ddc.directMemory=8g
 * ```
 *  - `dc.chunk.totalKiB` (300), `dc.chunk.count` (60), `dc.peers` (30), `dc.slots` (4)
 *  - `dc.chunk.seenTtlSec` (600): gossip seen-cache TTL
 *  - `dc.chunk.population` (mix): `mix` is the tiered population above, `vps` is 100 VPS nodes
 *  - `dc.chunk.objects` (1): objects per slot, a comma-separated list to sweep; each object comes
 *    from its own publisher, distinct within a slot; `dc.chunk.samePublisher` (false) makes one node
 *    publish all of a slot's objects;
 *    `dc.chunk.publishers` (1-pools): the groups publishers are drawn from
 */
@Tag("simulation")
class DcChunkingRunnerTest {

    private fun prop(name: String, default: String) = System.getProperty(name) ?: default

    @Test
    fun `single message vs chunks`() {
        val totalBytes = prop("dc.chunk.totalKiB", "300").toInt() * 1024
        val chunks = prop("dc.chunk.count", "60").toInt()
        val peers = prop("dc.peers", "30").toInt()
        val slots = prop("dc.slots", "4").toInt()
        val variants = prop("dc.chunk.variants", "single,chunked,chunked-idw").split(",").map { it.trim() }
        val objectCounts = prop("dc.chunk.objects", "1").split(",").map { it.trim().toInt() }
        val population = prop("dc.chunk.population", "mix")
        val samePublisher = prop("dc.chunk.samePublisher", "false").toBoolean()
        val seenTtlSeconds = prop("dc.chunk.seenTtlSec", "600").toLong()
        val publisherGroups = prop("dc.chunk.publishers", if (population == "mix") "1-pools" else population).split(",").map { it.trim() }.toSet()
        println(
            "Chunking (samePublisher=$samePublisher): $objectCounts x ${totalBytes / 1024} KiB objects from $publisherGroups, single vs $chunks chunks of " +
                "${totalBytes / chunks} B; peers=$peers slots=$slots"
        )

        val summary = mutableListOf<String>()
        for (objects in objectCounts) for (variant in variants) {
            val parts = if (variant == "single") 1 else chunks
            val params = GossipParams.builder()
                .D(8).DLow(6).DHigh(12).DLazy(6).heartbeatInterval(700.millis)
                .maxGossipMessageSize(2 * totalBytes)
                .iWantPolicy(IWantPolicy.DISCIPLINED)
                // 2 min (the library default) is shorter than the send backlog of an overloaded home
                // node, and copies arriving after a node forgot the id loop back as new messages.
                .seenTTL(java.time.Duration.ofSeconds(seenTtlSeconds))
                .also { if (variant == "chunked-idw") it.iDontWantMinMessageSizeThreshold(0) }
                .build()
            // `home`: 100 nodes at 100/50 Mbit, SEACAST's all-home network.
            val tiers = if (population == "vps") listOf(Triple("vps", 100, Bandwidths.VPS)) else if (population == "home") listOf(
                Triple("home", 100, DcLink(mbitPerSecond(100), mbitPerSecond(50)))
            ) else listOf(
                Triple("1-pools", 10, Bandwidths.FAST_DATACENTER),
                Triple("2-vps", 60, Bandwidths.VPS),
                Triple("3-upper-home", 10, DcLink(mbitPerSecond(200), mbitPerSecond(100))),
                Triple("4-mid-home", 10, DcLink(mbitPerSecond(100), mbitPerSecond(50))),
                Triple("5-home", 10, DcLink(mbitPerSecond(50), mbitPerSecond(25)))
            )
            val network = tiers.fold(DcNetworkBuilder.world(randomSeed = 1)) { builder, (name, count, link) ->
                builder.addGroup(count = count) {
                    this.name = name
                    spreadOverRegions()
                    bandwidth = link
                    validators = 1
                    this.peers = peers
                    gossipParams = params
                }
            }.build()
            val graph = network.peerGraph(minPeersPerSubnet = 1, randomSeed = 1)
            val config = DcRunConfig(
                slotCount = slots,
                warmupSlots = 1,
                slotInterval = 30.seconds,
                settle = 30.seconds,
                // One config per object, so each object's chunks share a publisher; the objects are
                // 1 ms apart only because a type's waves need distinct offsets. Publishers are drawn
                // independently per object, so two objects can come from the same node.
                messages = (0 until objects).map { i ->
                    DcSlotMessageConfig(
                        type = DcSlotMessageType.BLOCK,
                        sizeBytes = totalBytes / parts,
                        publishOffset = i.milliseconds,
                        publisherGroups = publisherGroups,
                        publisherSelection = DcPublisherSelection.RANDOM_NODE,
                        messagesPerSlot = parts,
                        topics = DcSlotMessageTopics.Global
                    )
                },
                randomSeed = 1
            )
            // Distinct publishers within a slot: the per-object draws are independent and can pick the
            // same node twice, so each slot's objects are reassigned to a shuffled list of nodes.
            val eligible = network.nodes.filter { it.groupName in publisherGroups }.map { it.simNodeId }
            require(samePublisher || eligible.size >= objects) { "only ${eligible.size} publishers for $objects objects" }
            val publisherFor = (0 until slots).associateWith { slot -> eligible.shuffled(java.util.Random(1000L + slot)) }
            val schedules = DcScenario.defaultMessageSchedules(network, config).map { sched ->
                io.libp2p.example.dc.DcSlotMessageSchedule(
                    sched.slotTimes,
                    sched.config,
                    sched.messages.map { m -> m.copy(publisherNodeId = publisherFor.getValue(m.slotIndex)[if (samePublisher) 0 else m.waveIndex]) }
                )
            }
            val factory = SimulatedQuicScenarioRunner(
                latencyWindowParallelism = Runtime.getRuntime().availableProcessors()
            ).run(DcScenario.of(network, graph, config, schedules)).nodeProgramFactory

            val measured = config.measuredSlots.toSet()
            val recorder = factory.messageRecorders.getValue(DcSlotMessageType.BLOCK)
            val published = recorder.published()
            val messageById = published.associate { it.message.id to it.message }
            // (slot, object) -> publisher
            val publisherOf = published.associate { (it.message.slotIndex to it.message.waveIndex) to it.message.publisherNodeId }
            // (receiver, slot, object) -> chunks received, first and last arrival in ms after the slot's first publish
            // Counts distinct chunks: a delivery is recorded per arrival the router treats as new,
            // and a copy arriving after the seen TTL counts as new again.
            data class Got(val ids: HashSet<Int> = HashSet(), var first: Double = Double.MAX_VALUE, var last: Double = 0.0) {
                val n get() = ids.size
            }
            val got = HashMap<Triple<Int, Int, Int>, Got>()
            recorder.deliveries().filter { it.slotIndex in measured }.forEach { d ->
                val wave = messageById.getValue(d.messageId).waveIndex
                val ms = d.latency.inWholeMicroseconds / 1000.0 + wave
                val g = got.getOrPut(Triple(d.receiverNodeId, d.slotIndex, wave)) { Got() }
                g.first = minOf(g.first, ms)
                if (g.ids.add(d.messageId)) g.last = maxOf(g.last, ms)
            }

            println("=== $variant: $objects x $parts x ${totalBytes / parts} B")
            if (System.getProperty("dc.chunk.debug") == "true") {
                // Per object: how many receivers hold it whole, and how many of its chunks were delivered.
                val receivers = network.nodeCount - 1
                val all = recorder.deliveries()
                val pairs = all.map { it.receiverNodeId to it.messageId }
                println(
                    "  deliveries=${all.size} distinct(receiver,id)=${pairs.toSet().size} " +
                        "slotMismatch=${all.count { messageById[it.messageId]?.slotIndex != it.slotIndex }} " +
                        "unknownId=${all.count { it.messageId !in messageById }} published=${published.size} " +
                        "waves=${published.map { it.message.waveIndex }.toSet().size} ids=${messageById.size}"
                )
                measured.sorted().forEach { slot ->
                    println("  slot $slot per object: " + (0 until objects).joinToString(" ") { o ->
                        val gs = got.filterKeys { it.second == slot && it.third == o }.values
                        "%d:%d/%d(%.0f%%)".format(o, gs.count { it.n == parts }, receivers, 100.0 * gs.sumOf { it.n } / (receivers * parts))
                    })
                    println("  slot $slot whole p50/max per object: " + (0 until objects).joinToString(" ") { o ->
                        val ls = got.filterKeys { it.second == slot && it.third == o }.values.filter { it.n == parts }.map { it.last }.sorted()
                        "%d[pub %d]:%.0f/%.0f".format(o, publisherOf[slot to o], ls.getOrElse(ls.size / 2) { Double.NaN }, ls.lastOrNull() ?: Double.NaN)
                    })
                }
            }
            factory.programs.groupBy { network.node(it.simNodeId).groupName!! }.toSortedMap().forEach { (group, nodes) ->
                val pairs = nodes.flatMap { p ->
                    measured.flatMap { s -> (0 until objects).filter { publisherOf[s to it] != p.simNodeId }.map { Triple(p, s, it) } }
                }
                val whole = pairs.mapNotNull { (p, s, o) -> got[Triple(p.simNodeId, s, o)]?.takeIf { it.n == parts }?.last }.sorted()
                val first = pairs.mapNotNull { (p, s, o) -> got[Triple(p.simNodeId, s, o)]?.first }.sorted()
                val bytesRead = nodes.sumOf { p -> measured.sumOf { s -> p.gossipByteCounter.publishBytesReadBySlot[s] ?: 0L } }
                val copies = bytesRead.toDouble() / (pairs.size.toLong() * totalBytes)
                fun pct(v: List<Double>, q: Double) = if (v.isEmpty()) Double.NaN else v[minOf(v.size - 1, (q * v.size).toInt())]
                val line = "  %-14s whole p50=%5.0f p90=%5.0f p99=%5.0f max=%5.0f ms  first chunk p50=%5.0f ms  complete=%d/%d  copies=%.2f".format(
                    group, pct(whole, 0.5), pct(whole, 0.9), pct(whole, 0.99), whole.lastOrNull() ?: Double.NaN,
                    pct(first, 0.5), whole.size, pairs.size, copies
                )
                // Average link utilisation over each slot's dissemination window: gossip publish bytes
                // (duplicates included, control and QUIC framing not) over link rate x window, where
                // the window runs from the first publish to the last whole-object arrival anywhere.
                val windowMs = measured.associateWith { s ->
                    got.filterKeys { it.second == s }.values.filter { it.n == parts }.maxOfOrNull { it.last } ?: Double.NaN
                }
                fun util(pick: (io.libp2p.example.dc.DcNodeProgram, Int) -> Long, rate: (Int) -> Long) =
                    nodes.sumOf { p -> measured.sumOf { s -> pick(p, s).toDouble() } } /
                        nodes.sumOf { p -> measured.sumOf { s -> rate(p.simNodeId) * windowMs.getValue(s) / 1000 } }
                val down = util({ p, s -> p.gossipByteCounter.publishBytesReadBySlot[s] ?: 0L }) { network.node(it).bandwidthBytesPerSecond }
                val up = util({ p, s -> p.gossipByteCounter.publishBytesWrittenBySlot[s] ?: 0L }) { network.node(it).uploadBandwidthBytesPerSecond }
                val windowAvg = measured.map { windowMs.getValue(it) }.average()
                println(line + "  window=%.0f ms util down=%.0f%% up=%.0f%%".format(windowAvg, 100 * down, 100 * up))
                summary += "$objects,$variant,$group,%.0f,%.0f,%.0f,%.2f,%.0f,%.0f,%.0f".format(
                    pct(whole, 0.5), pct(whole, 0.99), whole.lastOrNull() ?: Double.NaN, copies, windowAvg, 100 * down, 100 * up
                )
            }
        }
        println("\nSUMMARY\nobjects,variant,group,whole_p50_ms,whole_p99_ms,whole_max_ms,copies,window_ms,util_down_pct,util_up_pct")
        summary.forEach(::println)
    }
}
