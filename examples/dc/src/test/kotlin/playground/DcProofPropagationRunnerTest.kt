package playground

import io.libp2p.etc.types.millis
import io.libp2p.example.dc.Bandwidths
import io.libp2p.example.dc.Bandwidths.mbitPerSecond
import io.libp2p.example.dc.DcDatagramSizes
import io.libp2p.example.dc.DcLeansimCountries
import io.libp2p.example.dc.DcLink
import io.libp2p.example.dc.DcNetwork
import io.libp2p.example.dc.DcNetworkBuilder
import io.libp2p.example.dc.DcRunConfig
import io.libp2p.example.dc.DcScenario
import io.libp2p.example.dc.DcSlotMessage
import io.libp2p.example.dc.DcSlotMessageConfig
import io.libp2p.example.dc.DcSlotMessageSchedule
import io.libp2p.example.dc.DcSlotMessageTopics
import io.libp2p.example.dc.DcSlotMessageType
import io.libp2p.example.dc.peerGraph
import io.libp2p.example.dc.proofbroadcast.DcAnnouncePull
import io.libp2p.example.dc.proofbroadcast.DcProofAggregate
import io.libp2p.example.dc.proofbroadcast.DcProofBroadcast
import io.libp2p.example.dc.proofbroadcast.DcPullProof
import io.libp2p.example.dc.proofbroadcast.DcPullTransport
import io.libp2p.pubsub.gossip.GossipForwardStats
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.quicsim.runner.DatagramTrafficAggregate
import io.libp2p.waggle.proofbroadcast.ProofBroadcastConfig
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Committee proofs spread over the whole network, as in Kamil Salakhiev's leansim report
 * "Propagating committee proofs: four strategies compared" (kamilsa/leansim, 23 Nov 2026), to
 * check that this simulator reproduces its numbers for two of the strategies:
 *  - `gossip`: the whole proof as one message on a global gossip topic
 *  - `waggle`: 64 Merkle pieces on Waggle, the root signature only while a peer may lack it,
 *    as specified by the leanVM proof broadcast EIP draft ([DcProofBroadcast])
 *
 * The network follows the report's: about 18% supernodes at 1 Gbit/s both ways and the rest at
 * 50 Mbit/s up and 100 down, ~34 connections per host. Latency is this simulator's continent
 * matrix, not the report's country one. `committees x copies` producers, distinct hosts, 85% of
 * them supernodes (54 of 64 in the report), each release a different random proof at the same
 * instant; nothing else is sent.
 *
 * Metrics, as in the report: a host is *ready* once it holds a complete proof of every committee
 * (its own counts); p50/p95/p99/last over all hosts, in seconds from the release, and hosts ready
 * by 4 s. *MB sent per host* is UDP bytes here (the report counts bytes written to QUIC streams),
 * and *x one copy* divides it by one transfer of every proof to every other host.
 *
 * ```
 * ./gradlew :examples:dc:simulation --tests "*DcProofPropagationRunnerTest*" -Ddc.proof.mode=waggle -Ddc.proof.copies=4
 * ```
 *
 * Switches (all `-Ddc.proof.*`): `mode` (gossip | waggle | pull, announce and pull of whole proofs; `pullTransport` waggle | streams, `pullSequential` false), `nodes` (3713), `superFraction` (0.181),
 * `peers` (34), `committees` (16), `copies` (4), `proofBytes` (200000), `releaseMs` (1000, into
 * the slot), `d`/`dLow`/`dHigh` (8/4/12, the report's mesh-8 setting), `heartbeatMs` (700),
 * `headerCheckMs` (0), `pushPeers` (2), `announceMs` (50), `requestTimeoutMs` (500, plus 16 us per chunk
 * byte), `alignAnnounce` (false), `queueLimit` (5000 messages per connection), `warmup` (0 rounds of
 * the same load before the measured one), `roundMs` (12000, between rounds),
 * `superProducers` (0.85, the share of producers that are supernodes), `latency` (world | leansim, see
 * [DcLeansimCountries]), `sameProducers` (false: warm-up rounds have producers of their own), `idontwantBytes` (16384, the
 * IDONTWANT size threshold; 0 sends it for every message, a huge value never), `dLazy` (D) and
 * `gossipFactor` (0.25), the heartbeat IHAVE fan-out (0 and 0 send no IHAVE), `seed` (42),
 * `out` (CSV of per-host ready times). `-Ddc.quicStatsAtMs=-50,1500` (gossip mode) snapshots every
 * connection's QUIC cwnd, RTT and loss at these offsets from the start of the measured round's slot.
 */
@Tag("simulation")
class DcProofPropagationRunnerTest {

    private fun prop(name: String): String? = System.getProperty("dc.proof.$name")

    @Test
    fun `proof propagation`() {
        val mode = prop("mode") ?: "waggle"
        require(mode in listOf("gossip", "waggle", "pull")) { "mode must be gossip, waggle or pull, got $mode" }
        val nodeCount = prop("nodes")?.toInt() ?: 3713
        val superCount = Math.round(nodeCount * (prop("superFraction")?.toDouble() ?: 0.181)).toInt()
        val peers = prop("peers")?.toInt() ?: 34
        val committees = prop("committees")?.toInt() ?: 16
        val copies = prop("copies")?.toInt() ?: 4
        val proofBytes = prop("proofBytes")?.toInt() ?: 200_000
        val release = (prop("releaseMs")?.toLong() ?: 1000).milliseconds
        val d = prop("d")?.toInt() ?: 8
        val dLow = prop("dLow")?.toInt() ?: 4
        val dHigh = prop("dHigh")?.toInt() ?: 12
        val heartbeat = prop("heartbeatMs")?.toLong() ?: 700
        val idontwantBytes = prop("idontwantBytes")?.toInt() ?: GossipParams().iDontWantMinMessageSizeThreshold
        val dLazy = prop("dLazy")?.toInt() ?: d
        val gossipFactor = prop("gossipFactor")?.toDouble() ?: GossipParams().gossipFactor
        val headerCheck = (prop("headerCheckMs")?.toLong() ?: 0).milliseconds
        val seed = prop("seed")?.toLong() ?: 42
        // Rounds of the same load before the measured one, a slot apart, so that QUIC congestion
        // windows and gossip meshes are warm; each has producers of its own
        val warmup = prop("warmup")?.toInt() ?: 0
        val roundInterval = (prop("roundMs")?.toLong() ?: 12_000).milliseconds

        val gossipParams = GossipParams.builder().D(d).DLow(dLow).DHigh(dHigh).heartbeatInterval(heartbeat.millis)
            // a whole proof must fit one message
            .maxGossipMessageSize(proofBytes + 64 * 1024)
            .iDontWantMinMessageSizeThreshold(idontwantBytes)
            .DLazy(dLazy)
            .gossipFactor(gossipFactor)
            .build()

        // Regions: the six-continent world, or leansim's countries placed by its host weights
        fun <R> build(builder: DcNetworkBuilder<R>, weights: Map<R, Double>?) = builder
            .defaults {
                this.gossipParams = gossipParams
                this.peers = peers
            }
            .addGroup(count = superCount) {
                name = "supernodes"
                if (weights == null) spreadOverRegions() else regionWeights = weights
                bandwidth = Bandwidths.DATACENTER
            }
            .addGroup(count = nodeCount - superCount) {
                name = "regular"
                if (weights == null) spreadOverRegions() else regionWeights = weights
                bandwidth = DcLink(download = mbitPerSecond(100), upload = mbitPerSecond(50))
            }
            .build()
        val latencyModel = prop("latency") ?: "world"
        require(latencyModel == "world" || latencyModel == "leansim") { "latency must be world or leansim, got $latencyModel" }
        // regions only shape the topology, built by now: one region type for the rest of the run
        @Suppress("UNCHECKED_CAST")
        val network = if (latencyModel == "leansim") {
            build(DcNetworkBuilder.leansimCountries(randomSeed = seed), DcLeansimCountries.WEIGHTS) as DcNetwork<Any>
        } else {
            build(DcNetworkBuilder.world(randomSeed = seed), null) as DcNetwork<Any>
        }
        val graph = network.peerGraph(minPeersPerSubnet = 1, randomSeed = seed)

        // Producers: distinct hosts, superProducers of them supernodes (85%, as in the report)
        val random = Random(seed)
        val supers = network.nodes.filter { it.groupName == "supernodes" }.map { it.simNodeId }.shuffled(random)
        val regular = network.nodes.filter { it.groupName == "regular" }.map { it.simNodeId }.shuffled(random)
        val proofCount = committees * copies
        val fromSupers = minOf(supers.size, Math.round(proofCount * (prop("superProducers")?.toDouble() ?: 0.85)).toInt())
        val producers = (supers.take(fromSupers) + regular.take(proofCount - fromSupers)).shuffled(random)
        // Warm-up rounds draw producers of their own, unless sameProducers (as leansim's --rounds)
        val sameProducers = prop("sameProducers")?.toBoolean() ?: false
        val producersOf: (Int) -> List<Int> = { round ->
            if (round == warmup || sameProducers) {
                producers
            } else {
                val r = Random(seed * 31 + round)
                (supers.shuffled(r).take(fromSupers) + regular.shuffled(r).take(proofCount - fromSupers)).shuffled(r)
            }
        }

        val aggregateConfig = DcSlotMessageConfig(
            type = DcSlotMessageType.AGGREGATES,
            sizeBytes = proofBytes,
            publishOffset = release,
            messagesPerSlot = proofCount,
            topics = DcSlotMessageTopics.Global
        )
        // The dc runner needs a gossip message to schedule the run around: one tiny one at the
        // release, in both modes, so that both run the same length
        val marker = DcSlotMessageConfig(
            type = DcSlotMessageType.BLOCK,
            sizeBytes = 256,
            publishOffset = release,
            topics = DcSlotMessageTopics.Global
        )
        val runConfig = DcRunConfig(
            slotCount = warmup + 1,
            warmupSlots = warmup,
            slotInterval = roundInterval,
            messages = if (mode == "gossip") listOf(marker, aggregateConfig) else listOf(marker),
            settle = (System.getProperty("dc.settleSeconds")?.toInt() ?: 15).seconds
        )
        val measuredFrom = runConfig.slotTimes[warmup]
        val releaseAt = measuredFrom + release
        // aggregate round * proofCount + i: committee i % committees, copy i / committees
        val markerSchedule = DcSlotMessageSchedule(
            runConfig.slotTimes,
            marker,
            listOf(DcSlotMessage(id = 0, slotIndex = 0, indexInSlot = 0, publisherNodeId = producers[0], type = DcSlotMessageType.BLOCK))
        )
        val schedules = listOf(markerSchedule) + if (mode == "gossip") {
            val messages = (0..warmup).flatMap { round ->
                val publishers = producersOf(round)
                (0 until proofCount).map { i ->
                    DcSlotMessage(id = round * proofCount + i, slotIndex = round, indexInSlot = i, publisherNodeId = publishers[i], type = DcSlotMessageType.AGGREGATES)
                }
            }
            listOf(DcSlotMessageSchedule(runConfig.slotTimes, aggregateConfig, messages))
        } else {
            emptyList()
        }
        val waggle = if (mode != "waggle") {
            null
        } else {
            DcProofBroadcast(
                nodeCount = network.nodeCount,
                aggregates = (0..warmup).flatMap { round ->
                    val publishers = producersOf(round)
                    (0 until proofCount).map { i ->
                        DcProofAggregate.create(
                            round * proofCount + i, i % committees, i / committees, copies, publishers[i],
                            runConfig.slotTimes[round] + release, round.toLong(), proofBytes, seed
                        )
                    }
                },
                completeAt = runConfig.completeAt,
                // encoded pieces are not cached: 64 proofs x 3 copies x 3713 nodes would be ~140 GB
                config = ProofBroadcastConfig(
                    pushPeers = prop("pushPeers")?.toInt() ?: 2,
                    announceInterval = java.time.Duration.ofMillis(prop("announceMs")?.toLong() ?: 50),
                    requestTimeout = java.time.Duration.ofMillis(prop("requestTimeoutMs")?.toLong() ?: 500),
                    cacheEncodedPieces = false,
                    alignAnnouncements = prop("alignAnnounce")?.toBoolean() ?: false
                ),
                headerVerification = headerCheck,
                seed = seed,
                queueLimit = prop("queueLimit")?.toInt() ?: 5000,
                measureFrom = measuredFrom
            )
        }

        val pull = if (mode != "pull") {
            null
        } else {
            DcAnnouncePull(
                nodeCount = network.nodeCount,
                proofs = (0..warmup).flatMap { round ->
                    val publishers = producersOf(round)
                    (0 until proofCount).map { i ->
                        DcPullProof.create(round * proofCount + i, publishers[i], runConfig.slotTimes[round] + release, proofBytes, seed)
                    }
                },
                completeAt = runConfig.completeAt,
                transport = DcPullTransport.valueOf((prop("pullTransport") ?: "waggle").uppercase()),
                sequentialServing = prop("pullSequential")?.toBoolean() ?: false,
                controlUrgency = prop("pullControlUrgency")?.toInt(),
                seed = seed,
                measureFrom = measuredFrom
            )
        }

        println(
            "Proof propagation [$mode]: ${network.nodeCount} hosts ($superCount supernodes), ~$peers peers, $latencyModel latencies, " +
                "$committees committees x $copies proofs of $proofBytes B released at $release into the slot; " +
                (if (mode == "gossip") "gossip D=$d/$dLow/$dHigh heartbeat=${heartbeat}ms IDONTWANT from $idontwantBytes B, IHAVE to max($dLazy, $gossipFactor of the rest)" else waggle?.describe() ?: pull!!.describe()) +
                (if (warmup > 0) "; measured after $warmup warm-up rounds ${roundInterval.inWholeMilliseconds} ms apart" else "")
        )
        val sentSizes = DcDatagramSizes(network.nodeCount, from = releaseAt, until = runConfig.completeAt)
        var trace: DatagramTrafficAggregate? = null
        val report = DcScenario.run(
            network = network,
            graph = graph,
            config = DcScenarioRunnerTest.withQuicStats(
                runConfig.copy(companionProgram = waggle?.let { it::programOf } ?: pull?.let { it::programOf })
            ),
            messageSchedules = schedules,
            extraDatagramRecorder = sentSizes,
            onComplete = { _, datagrams -> trace = datagrams }
        )

        // What was sent from the measured round on, warm-up rounds left out
        fun measured(ids: Set<Int>? = null) = trace!!.totals(nodeIds = ids, from = measuredFrom, until = runConfig.completeAt)

        // When each host held each proof, in seconds from the release
        val arrival: (Int, Int) -> Double? = if (waggle != null) {
            { node, i -> waggle.completedAt(node, warmup * proofCount + i)?.let { (it - releaseAt).inWholeMicroseconds / 1e6 } }
        } else if (pull != null) {
            { node, i -> pull.completedAt(node, warmup * proofCount + i)?.let { (it - releaseAt).inWholeMicroseconds / 1e6 } }
        } else {
            val (allPublished, deliveries) = report.rawMessages.getValue(DcSlotMessageType.AGGREGATES)
            val published = allPublished.filter { it.message.slotIndex == warmup }
            val publishedAt = published.associate { it.message.id to it.publishedAt }
            val first = warmup * proofCount
            val table = HashMap<Long, Double>()
            published.forEach { table[it.message.publisherNodeId.toLong() * proofCount + it.message.id - first] = (it.publishedAt - releaseAt).inWholeMicroseconds / 1e6 }
            deliveries.forEach { dl ->
                val sentAt = publishedAt[dl.messageId] ?: return@forEach
                val at = sentAt + dl.latency - releaseAt
                table.merge(dl.receiverNodeId.toLong() * proofCount + dl.messageId - first, at.inWholeMicroseconds / 1e6, ::minOf)
            }
            ({ node, i -> table[node.toLong() * proofCount + i] })
        }

        val readyByNode = network.nodes.map { node ->
            (0 until committees).map { c -> (0 until copies).mapNotNull { k -> arrival(node.simNodeId, k * committees + c) }.minOrNull() }
                .let { perCommittee -> if (perCommittee.any { it == null }) null else perCommittee.maxOf { it!! } }
        }
        val deliveries = network.nodes.sumOf { node -> (0 until proofCount).count { i -> producers[i] != node.simNodeId && arrival(node.simNodeId, i) != null } }
        val possible = network.nodeCount * proofCount - proofCount
        val oneCopyMb = proofCount * proofBytes.toDouble() * (network.nodeCount - 1) / network.nodeCount / 1e6
        val sentMb = measured().bytesSent.toDouble() / network.nodeCount / 1e6

        fun summary(label: String, ready: List<Double?>, sent: Double): String {
            val sorted = ready.filterNotNull().sorted()
            fun pct(q: Double) = if (sorted.isEmpty()) Double.NaN else sorted[minOf(sorted.size - 1, (q * sorted.size).toInt())]
            return "%-10s ready %d/%d  p50=%.3f p95=%.3f p99=%.3f last=%.3f s  by4=%d  MB sent/host=%.2f (x%.2f one copy)".format(
                label, sorted.size, ready.size, pct(0.5), pct(0.95), pct(0.99), sorted.lastOrNull() ?: Double.NaN,
                sorted.count { it <= 4.0 }, sent, sent / oneCopyMb
            )
        }
        println("=== Proof propagation [$mode] copies=$copies seed=$seed: deliveries $deliveries/$possible, one copy = %.2f MB/host".format(oneCopyMb))
        println(summary("all", readyByNode, sentMb))
        listOf("supernodes", "regular").forEach { group ->
            val ids = network.nodes.filter { it.groupName == group }.map { it.simNodeId }
            val groupSent = measured(ids.toSet()).bytesSent.toDouble() / ids.size / 1e6
            println(summary(group, ids.map { readyByNode[it] }, groupSent))
        }
        if (waggle != null) {
            fun avg(a: java.util.concurrent.atomic.AtomicLongArray) = (0 until a.length()).sumOf { a.get(it) }.toDouble() / a.length()
            println(
                "waggle: app bytes sent/host=%.2f MB, headers sent/host=%.1f received/host=%.1f, pushed/host=%.0f served/host=%.0f requests/host=%.0f (retried %.0f) announcements/host=%.0f send errors/host=%.1f, chunks valid/host=%.0f duplicate/host=%.1f, penalties=%d".format(
                    avg(waggle.bytesSent) / 1e6, avg(waggle.headersSent), avg(waggle.headersReceived), avg(waggle.chunksPushed),
                    avg(waggle.chunksServed), avg(waggle.requestsSent), avg(waggle.requestsRetried), avg(waggle.announcementsSent),
                    avg(waggle.sendErrors), avg(waggle.validChunks), avg(waggle.duplicateChunks),
                    (0 until waggle.penalties.length()).sumOf { waggle.penalties.get(it) }
                )
            )
            println("udp packets sent/host=%.0f".format(measured().packetsSent.toDouble() / network.nodeCount))
        } else if (pull != null) {
            fun avg(a: java.util.concurrent.atomic.AtomicLongArray) = (0 until a.length()).sumOf { a.get(it) }.toDouble() / a.length()
            println(
                "pull: app bytes sent/host=%.2f MB, announcements/host=%.0f fetches/host=%.1f (failed %.2f) served/host=%.1f missing/host=%.2f duplicate proofs/host=%.2f send errors/host=%.2f".format(
                    avg(pull.bytesSent) / 1e6,
                    avg(pull.announcementsSent),
                    avg(pull.fetchesSent),
                    avg(pull.fetchesFailed),
                    avg(pull.proofsServed),
                    avg(pull.missingSent),
                    avg(pull.duplicateProofs),
                    avg(pull.sendErrors)
                )
            )
            println("udp packets sent/host=%.0f".format(measured().packetsSent.toDouble() / network.nodeCount))
            printHops(pull, network)
            listOf(false to "announce", true to "fetch").forEach { (isFetch, label) ->
                val timings = pull.requestTimings.filter { it.isFetch == isFetch }
                fun ms(values: List<Long>, q: Double) = values.sorted().let { if (it.isEmpty()) Double.NaN else it[minOf(it.size - 1, (q * it.size).toInt())] / 1e6 }
                val negotiation = timings.map { it.negotiationNanos }
                val answer = timings.map { it.answerNanos }
                if (timings.isNotEmpty()) {
                    println(
                        "stream timing $label (%d): negotiation p10/p50/p90 %.0f/%.0f/%.0f ms, answer p10/p50/p90 %.0f/%.0f/%.0f ms".format(
                            timings.size,
                            ms(negotiation, 0.1),
                            ms(negotiation, 0.5),
                            ms(negotiation, 0.9),
                            ms(answer, 0.1),
                            ms(answer, 0.5),
                            ms(answer, 0.9)
                        )
                    )
                }
            }
        } else {
            println("gossip (all rounds): publish bytes sent/host=%.2f MB, all gossip bytes sent/host=%.2f MB; measured round: udp packets sent/host=%.0f".format(report.gossipPublishBytesSent / 1e6 / network.nodeCount, report.gossipBytesSent / 1e6 / network.nodeCount, measured().packetsSent.toDouble() / network.nodeCount))
            // Every round alike: per host and proof, averaged over all rounds
            val (forwards, suppressed, dropped, iwantServed, duplicates) = GossipForwardStats.snapshot()
                .map { it.toDouble() / network.nodeCount / ((warmup + 1) * proofCount) }
            println(
                "gossip per host per proof (all rounds): forwards %.2f iwant_served %.2f suppressed %.2f dropped %.2f dup_recv %.2f".format(
                    forwards,
                    iwantServed,
                    suppressed,
                    dropped,
                    duplicates
                )
            )
            print(report.mesh)
        }
        // Sent datagrams by size from the release on: ACK-only packets are the smallest, a
        // metadata-only Waggle message fits under 200 B, chunks fill packets
        val buckets = listOf(0 until 80, 80 until 200, 200 until 600, 600 until 1200, 1200 until 4096)
        listOf("supernodes", "regular").forEach { group ->
            val ids = network.nodes.filter { it.groupName == group }.map { it.simNodeId }
            val bySize = ids.map { sentSizes.sentSizes(it) }
            println(
                "datagrams/host $group: " + buckets.joinToString("  ") { b ->
                    val count = bySize.sumOf { m -> m.filterKeys { it in b }.values.sum() }.toDouble() / ids.size
                    val bytes = bySize.sumOf { m -> m.filter { it.key in b }.entries.sumOf { (k, v) -> k.toLong() * v } }.toDouble() / ids.size
                    "[${b.first}-${b.last}] %.0f pkts %.2f MB".format(count, bytes / 1e6)
                }
            )
        }
        prop("out")?.let { path ->
            File(path).also { it.parentFile?.mkdirs() }.printWriter().use { w ->
                w.println("node,group,ready_s")
                network.nodes.forEach { w.println("${it.simNodeId},${it.groupName},${readyByNode[it.simNodeId] ?: ""}") }
            }
            println("Per-host ready times written to $path")
        }
    }

    /**
     * Each hop of announce and pull split into its legs, by the server's group: from the server
     * holding the proof until the requester heard its announcement, until the requester sent the
     * fetch (non-zero while a fetch to another announcer was open), until the server read the
     * fetch, until the whole proof arrived. Also how many hops a proof took to reach a host.
     */
    private fun printHops(pull: DcAnnouncePull, network: DcNetwork<*>) {
        val hops = pull.hops.toList()
        if (hops.isEmpty()) {
            println("hops: none")
            return
        }
        val groupOf = network.nodes.associate { it.simNodeId to it.groupName }
        val depth = HashMap<Pair<Int, Int>, Int>()
        hops.sortedBy { it.receivedAt }.forEach { h -> depth[h.node to h.proof] = (depth[h.server to h.proof] ?: 0) + 1 }
        println(
            "hops: %d, depth mean %.2f p90 %d max %d".format(
                hops.size,
                depth.values.average(),
                depth.values.sorted().let { it[(0.9 * it.size).toInt()] },
                depth.values.maxOrNull() ?: 0
            )
        )
        fun line(label: String, values: List<Long>) {
            val ms = values.map { it / 1e6 }.sorted()
            if (ms.isEmpty()) return
            fun pct(q: Double) = ms[minOf(ms.size - 1, (q * ms.size).toInt())]
            println("  %-9s mean %6.1f  p10 %6.1f  p50 %6.1f  p90 %6.1f  p99 %6.1f ms".format(label, ms.average(), pct(0.1), pct(0.5), pct(0.9), pct(0.99)))
        }
        listOf("supernodes", "regular").forEach { group ->
            val mine = hops.filter { groupOf[it.server] == group && it.announcedAt >= 0 && it.fetchReadAt >= 0 }
            val heldAt = mine.map { h -> pull.completedAt(h.server, h.proof)!!.inWholeNanoseconds }
            println("hops from $group servers (${mine.size}):")
            line("announce", mine.indices.map { mine[it].announcedAt - heldAt[it] })
            line("wait", mine.map { it.fetchSentAt - it.announcedAt })
            line("request", mine.map { it.fetchReadAt - it.fetchSentAt })
            line("answer", mine.map { it.receivedAt - it.fetchReadAt })
            line("hop", mine.indices.map { mine[it].receivedAt - heldAt[it] })
        }
    }
}
