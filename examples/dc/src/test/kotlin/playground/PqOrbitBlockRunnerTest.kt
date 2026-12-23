package playground

import io.libp2p.etc.types.millis
import io.libp2p.example.dc.Bandwidths
import io.libp2p.example.dc.Bandwidths.mbitPerSecond
import io.libp2p.example.dc.DcLink
import io.libp2p.example.dc.DcNetwork
import io.libp2p.example.dc.DcNetworkBuilder
import io.libp2p.example.dc.DcPartialBlockConfig
import io.libp2p.example.dc.DcPartialBlocks
import io.libp2p.example.dc.DcPublisherSelection
import io.libp2p.example.dc.DcRunConfig
import io.libp2p.example.dc.DcRunReport
import io.libp2p.example.dc.DcScenario
import io.libp2p.example.dc.DcSlotMessageConfig
import io.libp2p.example.dc.DcSlotMessageTopics
import io.libp2p.example.dc.DcSlotMessageType
import io.libp2p.example.dc.peerGraph
import io.libp2p.pubsub.gossip.GossipForwardStats
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.pubsub.gossip.IWantPolicy
import io.libp2p.quicsim.scenario.RegionalNetworkDescriptor.Companion.ContinentRegion
import org.assertj.core.api.Assertions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Post-quantum Orbit slot: a committee of 256 attests per slot, nothing is aggregated, and the block
 * carries the attestations of one slot, or of several when the slots before it were missed. How should
 * such a block travel?
 *
 * ```
 * ./gradlew :examples:dc:simulation --tests "*PqOrbitBlockRunnerTest*" -Ddc.orbit.block=partial -Ddc.orbit.blockSlots=3
 * ```
 *
 * Switches (all `-Ddc.orbit.*`):
 *  - `block`: `full` (one gossip message), `partial` (partial messages: the skeleton is pushed, every
 *    attestation is a part, and what a node saw on the attestation topic is ignored), `known` (as
 *    `partial`, but every node holds every attestation already)
 *  - `blockSlots` (1): slots' worth of attestations in every block
 *  - `committee` (256), `attestationBytes` (2048), `attestAtMs` (3000), `baseBytes` (6144: the block
 *    without attestations)
 *  - `sources` (1), `openWindow` (unlimited), `peerWindow` (64), `requestTimeoutMs` (500), `announceDelayMs` (20):
 *    see [DcPartialBlockConfig]
 *  - `improvements` (on): `off` runs plain gossipsub: every announcer is asked for a missing message, no
 *    batch publishing, IDONTWANT leaves the send queue alone, IHAVE repeats on every heartbeat
 *  - `background` (true: 1 MiB payload in 64 chunks and 21 blobs at 1 s), `nodes` (1000), `d` (8),
 *    `seed` (0: draws the publishers)
 */
@Tag("simulation")
class PqOrbitBlockRunnerTest {

    private fun prop(name: String): String? = System.getProperty("dc.orbit.$name")
    private fun int(name: String, default: Int) = prop(name)?.toInt() ?: default

    private val improvements = when (val v = prop("improvements") ?: "on") {
        "on" -> true
        "off" -> false
        else -> error("improvements must be on or off, got $v")
    }

    @Test
    fun `pq orbit block`() {
        val mode = prop("block") ?: "full"
        require(mode in setOf("full", "partial", "known")) { "block must be full, partial or known, got $mode" }
        val committee = int("committee", 256)
        val blockConfig = DcPartialBlockConfig(
            attestations = committee * int("blockSlots", 1),
            attestationBytes = int("attestationBytes", 2048),
            baseBytes = int("baseBytes", 6 * 1024),
            attestationsKnown = mode == "known",
            openWindow = int("openWindow", Int.MAX_VALUE),
            peerWindow = int("peerWindow", 64),
            sources = int("sources", 1),
            requestTimeout = int("requestTimeoutMs", 500).milliseconds,
            announceDelay = int("announceDelayMs", 20).milliseconds
        )
        val attestAt = int("attestAtMs", 3000).milliseconds
        val slotCount = System.getProperty("dc.slots")?.toInt() ?: 2
        val warmupSlots = System.getProperty("dc.warmupSlots")?.toInt() ?: (slotCount - 1)
        println("PQ Orbit: block=$mode, $blockConfig, full ${blockConfig.fullBlockBytes} B, skeleton ${blockConfig.skeletonBytes} B")

        val network = network(int("nodes", 1000), int("d", 8), blockConfig.fullBlockBytes)
        val graph = network.peerGraph(minPeersPerSubnet = 8)
        Assertions.assertThat(graph.subnetDeficiencies()).isEmpty()

        val strong = setOf("validator-pools", "vps")
        fun global(type: DcSlotMessageType, bytes: Int, count: Int, at: kotlin.time.Duration, selection: DcPublisherSelection) =
            DcSlotMessageConfig(
                type = type,
                sizeBytes = bytes,
                publishOffset = at,
                publisherGroups = strong,
                publisherSelection = selection,
                messagesPerSlot = count,
                topics = DcSlotMessageTopics.Global,
                batchPublish = improvements
            )
        fun split(type: DcSlotMessageType, bytes: Int, count: Int) = DcSlotMessageConfig(
            type = type,
            sizeBytes = bytes,
            publishOffset = 1.seconds,
            publisherGroups = strong,
            publisherSelection = DcPublisherSelection.VALIDATOR_WEIGHTED,
            messagesPerSlot = count,
            topics = DcSlotMessageTopics.Subnets(count),
            batchPublish = improvements
        )
        val background = if (prop("background") == "false") {
            emptyList()
        } else {
            listOf(
                split(DcSlotMessageType.PAYLOAD_CHUNK, 16 * 1024, 64),
                split(DcSlotMessageType.BLOB_COLUMN, 128 * 1024 * 2 * 21 / 128, 128)
            )
        }
        val runConfig = DcRunConfig(
            slotCount = slotCount,
            warmupSlots = warmupSlots,
            messages = listOf(
                global(DcSlotMessageType.BLOCK, blockConfig.fullBlockBytes, 1, 0.seconds, DcPublisherSelection.VALIDATOR_WEIGHTED),
                global(DcSlotMessageType.FFG_ATTESTATION, blockConfig.attestationBytes, committee, attestAt, DcPublisherSelection.RANDOM_VALIDATORS)
            ) + background,
            settle = 9.seconds,
            randomSeed = int("seed", 0).toLong()
        )
        val partial = if (mode == "full") null else DcPartialBlocks(blockConfig, network.nodeCount, warmupSlots)
        val config = DcScenarioRunnerTest.withQuicStats(runConfig).copy(partialBlocks = partial)
        val schedules = DcScenario.defaultMessageSchedules(network, config)
        schedules.first { it.config.type == DcSlotMessageType.BLOCK }.messages.forEach {
            println("PQ Orbit: slot ${it.slotIndex} proposer is node ${it.publisherNodeId} (${network.node(it.publisherNodeId).groupName})")
        }
        val voters = schedules.first { it.config.type == DcSlotMessageType.FFG_ATTESTATION }.messages.filter { it.slotIndex >= warmupSlots }
        println("PQ Orbit: attesters by group: ${voters.groupingBy { network.node(it.publisherNodeId).groupName }.eachCount()}")

        val report = DcScenario.run(network = network, graph = graph, config = config, messageSchedules = schedules)
        println(report)
        val (forwards, suppressed, dropped, served) = GossipForwardStats.snapshot()
        println("PQ Orbit: improvements=${if (improvements) "on" else "off"} forwards=$forwards suppressedByIDontWant=$suppressed queuedDropped=$dropped iwantServed=$served")
        printAttestationsHeld(network, report, config)
        partial?.let { printPartial(network, it, slotCount - warmupSlots) }
        val blocks = report.rawMessages.getValue(DcSlotMessageType.BLOCK).second.count { it.slotIndex >= warmupSlots }
        Assertions.assertThat(blocks).isEqualTo((network.nodeCount - 1) * (slotCount - warmupSlots))
    }

    /** Checks the premise of `known`: did each node have the previous slot's attestations when the block came out? */
    private fun <R> printAttestationsHeld(network: DcNetwork<R>, report: DcRunReport, config: DcRunConfig) {
        val (published, deliveries) = report.rawMessages.getValue(DcSlotMessageType.FFG_ATTESTATION)
        val byId = published.associateBy { it.message.id }
        println("attestations of slot N-1 a node lacks when block N is published:")
        network.nodes.groupBy { it.groupName }.forEach { (group, nodes) ->
            val ids = nodes.map { it.simNodeId }.toSet()
            var expected = 0
            var held = 0
            val own = published.filter { it.message.slotIndex < config.slotCount - 1 }
            own.forEach { pub -> expected += ids.count { it != pub.message.publisherNodeId } }
            deliveries.forEach { d ->
                val pub = byId.getValue(d.messageId)
                val slot = pub.message.slotIndex
                if (d.receiverNodeId in ids && slot < config.slotCount - 1 && pub.publishedAt + d.latency <= config.slotTimes[slot + 1]) held++
            }
            println("  %-16s %d of %d (%.3f%%)".format(group, expected - held, expected, 100.0 * (expected - held) / maxOf(1, expected)))
        }
    }

    private fun <R> printPartial(network: DcNetwork<R>, partial: DcPartialBlocks, slots: Int) {
        println("partial block, per node per measured slot; skeleton arrival in ms after publication:")
        val arrivals = partial.skeletonArrivals.groupBy({ it.first }, { it.second.inWholeMicroseconds / 1000.0 })
        network.nodes.groupBy { it.groupName }.forEach { (group, nodes) ->
            fun avg(a: AtomicLongArray) = nodes.sumOf { a.get(it.simNodeId) }.toDouble() / nodes.size / slots
            val times = nodes.flatMap { arrivals[it.simNodeId].orEmpty() }.sorted()
            fun pct(q: Double) = times[minOf(times.size - 1, (q * times.size).toInt())]
            println(
                "  %-16s skeleton p50=%.0f p99=%.0f max=%.0f copies=%.2f | parts=%.1f duplicate=%.1f requests moved=%.1f | metadata messages=%.1f bytes=%.0f".format(
                    group, pct(0.5), pct(0.99), times.last(), avg(partial.skeletonsReceived), avg(partial.partsReceived),
                    avg(partial.duplicateParts), avg(partial.requestsMoved), avg(partial.metadataReceived), avg(partial.metadataBytesReceived)
                )
            )
        }
    }

    /** The population of `DcPqAttestationRunnerTest` with 800k validators, scaled to [nodes]. */
    private fun network(nodes: Int, d: Int, blockBytes: Int): DcNetwork<ContinentRegion> {
        require(nodes % 10 == 0) { "dc.orbit.nodes must be a multiple of 10, got $nodes" }
        val tier = nodes / 10
        val gossipParams = GossipParams.builder()
            .D(d).DLow((d * 3 + 2) / 4).DHigh(d * 3 / 2).DLazy(6).heartbeatInterval(700.millis)
            // Room for a block above gossip's 1 MiB default, plus framing.
            .also { b -> if (blockBytes > 960 * 1024) b.maxGossipMessageSize(blockBytes + 128 * 1024) }
            .build()
            .copy(
                iWantPolicy = if (improvements) IWantPolicy.DISCIPLINED else IWantPolicy.ALL_ANNOUNCERS,
                iDontWantDropsQueued = improvements,
                iHaveOncePerPeer = improvements
            )
        val builder = DcNetworkBuilder
            .world(subnetCounts = mapOf(DcSlotMessageType.PAYLOAD_CHUNK to 64, DcSlotMessageType.BLOB_COLUMN to 128))
            .defaults {
                allMessageSubnets(DcSlotMessageType.PAYLOAD_CHUNK)
                this.gossipParams = gossipParams
            }
            .addGroup(count = tier) {
                name = "validator-pools"
                regionWeights = mapOf(
                    ContinentRegion.EUROPE to 0.4,
                    ContinentRegion.US_EAST to 0.4,
                    ContinentRegion.US_WEST to 0.2,
                )
                bandwidth = Bandwidths.FAST_DATACENTER
                validators = 7393
                peers = minOf(200, nodes / 2)
                allMessageSubnets(DcSlotMessageType.BLOB_COLUMN)
            }
        fun add(count: Int, group: String, link: DcLink, perNode: Int, columns: Int) = builder.addGroup(count = count) {
            name = group
            spreadOverRegions()
            bandwidth = link
            validators = perNode
            peers = minOf(100, nodes / 2)
            randomMessageSubnets(DcSlotMessageType.BLOB_COLUMN, count = columns)
        }
        add(tier * 6, "vps", Bandwidths.VPS, 100, 16)
        add(tier, "upper-home", DcLink(mbitPerSecond(200), mbitPerSecond(100)), 4, 8)
        add(tier, "mid-home", DcLink(mbitPerSecond(100), mbitPerSecond(50)), 2, 8)
        add(tier, "home", DcLink(mbitPerSecond(50), mbitPerSecond(25)), 1, 8)
        return builder.build()
    }
}
