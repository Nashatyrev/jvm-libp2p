package io.libp2p.example.dc.seacast

import io.libp2p.etc.types.millis
import io.libp2p.example.dc.DcNetwork
import io.libp2p.example.dc.DcNode
import io.libp2p.example.dc.DcPeerGraph
import io.libp2p.example.dc.DcPublisherSelection
import io.libp2p.example.dc.DcRunConfig
import io.libp2p.example.dc.DcScenario
import io.libp2p.example.dc.DcSlotMessageConfig
import io.libp2p.example.dc.DcSlotMessageTopics
import io.libp2p.example.dc.DcSlotMessageType
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.pubsub.gossip.IWantPolicy
import io.libp2p.quicsim.runner.BandwidthQueueDiscipline
import io.libp2p.quicsim.runner.DatagramTrafficAggregate
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Rung 0 cross-check: jvm-libp2p's own gossipsub (v1.2, the dc [io.libp2p.example.dc.DcNodeProgram])
 * carrying the whole compressed payload as one message, on the ladder's network, graph and links.
 * Its mesh is gossipsub's own (D = 8/6/12, grafted at run time), not the ladder's static one.
 */
object LadderGossipsub {

    fun run(networkConfig: LadderNetworkConfig, payloadBytes: Int = LadderConfig(0).payloadBytes): LadderResult {
        val ladder = LadderNetwork(networkConfig, meshDegree = 8)
        val params = GossipParams.builder()
            .D(8).DLow(6).DHigh(12).DLazy(6).heartbeatInterval(700.millis)
            .maxGossipMessageSize(2 * payloadBytes)
            .iWantPolicy(IWantPolicy.ALL_ANNOUNCERS)
            .build()
            .copy(maxPublishedMessages = 1)
        val nodes = (0 until ladder.nodeCount).map { id ->
            DcNode(
                simNodeId = id,
                id = "node-$id",
                region = ladder.regions[id],
                bandwidthBytesPerSecond = ladder.downlink(id),
                uploadBandwidthBytesPerSecond = ladder.uplink(id),
                validatorCount = 1,
                peerCount = networkConfig.degree,
                groupName = if (id == ladder.builder) "builder" else if (id in ladder.fast) "fast" else "home",
                gossipParams = params
            )
        }
        val network = DcNetwork(nodes, ladder.topology)
        val graph = DcPeerGraph(network, ladder.adjacency, minPeersPerSubnet = 0)
        val config = DcRunConfig(
            slotCount = networkConfig.payloads,
            warmup = networkConfig.startDelay,
            slotInterval = networkConfig.payloadInterval,
            settle = networkConfig.payloadInterval,
            warmupSlots = 1,
            messages = listOf(
                DcSlotMessageConfig(
                    type = DcSlotMessageType.BLOCK,
                    sizeBytes = payloadBytes,
                    publishOffset = Duration.ZERO,
                    publisherGroups = setOf("builder"),
                    publisherSelection = DcPublisherSelection.RANDOM_NODE,
                    messagesPerSlot = 1,
                    topics = DcSlotMessageTopics.Global
                )
            ),
            randomSeed = networkConfig.seed
        )
        val traffic = DatagramTrafficAggregate(10.milliseconds, ladder.nodeCount, config.maxRunDuration)
        val started = System.currentTimeMillis()
        val report = DcScenario.run(
            network = network,
            graph = graph,
            config = config,
            bandwidthQueueDiscipline = BandwidthQueueDiscipline.FQ_CODEL,
            extraDatagramRecorder = traffic
        )
        val wall = (System.currentTimeMillis() - started) / 1000
        val (published, deliveries) = report.rawMessages.getValue(DcSlotMessageType.BLOCK)
        val receivers = ladder.nodeCount - 1
        val p99 = ArrayList<Duration>()
        val p50 = ArrayList<Duration>()
        val udp = ArrayList<Double>()
        val share = ArrayList<Double>()
        for (pub in published.filter { it.message.slotIndex in config.measuredSlots }.sortedBy { it.message.slotIndex }) {
            val lat = deliveries.filter { it.messageId == pub.message.id }.map { it.latency }.sorted()
            share += lat.size.toDouble() / receivers
            fun pct(q: Double): Duration {
                val rank = kotlin.math.ceil(q * receivers).toInt().coerceAtLeast(1)
                return if (rank <= lat.size) lat[rank - 1] else Duration.INFINITE
            }
            p99 += pct(0.99)
            p50 += pct(0.50)
            val last = lat.lastOrNull() ?: networkConfig.payloadInterval
            udp += traffic.totals(from = pub.publishedAt, until = pub.publishedAt + last + 10.milliseconds).bytesReceived.toDouble() /
                ladder.nodeCount / payloadBytes
        }
        // Only UDP bytes are windowed up to the last completion here, so copies are UDP copies.
        val none = p99.map { Double.NaN }
        return LadderResult(
            rung = 0, kind = networkConfig.kind, p99 = p99, p50 = p50,
            copies = udp, dataCopies = udp, udpCopies = udp,
            completeShare = share, duplicateShare = none, asksPerNode = none, wallSeconds = wall
        )
    }
}
