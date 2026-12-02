package playground

import io.libp2p.etc.types.millis
import io.libp2p.example.dc.Bandwidths
import io.libp2p.example.dc.Bandwidths.mbitPerSecond
import io.libp2p.example.dc.DcAttackOutcome
import io.libp2p.example.dc.DcLink
import io.libp2p.example.dc.DcNetwork
import io.libp2p.example.dc.DcNetworkBuilder
import io.libp2p.example.dc.DcNodeProgramFactory
import io.libp2p.example.dc.DcPublisherSelection
import io.libp2p.example.dc.DcRunConfig
import io.libp2p.example.dc.DcScenario
import io.libp2p.example.dc.DcSlotMessageConfig
import io.libp2p.example.dc.DcSlotMessageTopics
import io.libp2p.example.dc.DcSlotMessageType
import io.libp2p.example.dc.DcWithholdingAttack
import io.libp2p.example.dc.peerGraph
import io.libp2p.example.dc.proofbroadcast.DcSlotAnnouncePull
import io.libp2p.example.dc.seacast.LadderConfig
import io.libp2p.pubsub.gossip.GossipParams
import io.libp2p.pubsub.gossip.IWantPolicy
import io.libp2p.quicsim.scenario.RegionalNetworkDescriptor.Companion.ContinentRegion
import org.assertj.core.api.Assertions
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Post-quantum attestations on the `large network` population: every vote carries a leanXMSS
 * signature instead of a BLS one, and an aggregate is a leanVM proof instead of a bitfield.
 *
 * The proving itself is not simulated. Aggregators are assumed to stop collecting at a cutoff and
 * publish a fixed time later, so an aggregate is a message of the measured proof size issued at
 * `cutoff + measured proving time` -- both taken from the leanVM benchmarks. What the run then
 * answers is the network half: how much of a subnet's votes reach the pool nodes (the aggregators)
 * before the cutoff, and whether the aggregates reach everyone before the slot ends.
 *
 * ```
 * ./gradlew :examples:dc:simulation --tests "*DcPqAttestationRunnerTest*" -Ddc.pq.aggregateAtMs=6500
 * ```
 *
 * Switches (all `-Ddc.pq.*`):
 *  - `subnets` (16), `aggregatesPerSubnet` (4; 1 models an ideal first-seen rule that lets only one
 *    aggregate per subnet travel)
 *  - `sigBytes` (2404; 1204 = bottom layer only, the top layer cached per validator)
 *  - `aggregateProtocol` (gossip; seacast sends the aggregates over a SEACAST broadcast instead, with
 *    `seacastRung` (17, the full ladder) and `seacastD` (8, its mesh degree); see [SeacastAggregates];
 *    pull sends them by announce and pull over Waggle topics, see [DcSlotAnnouncePull])
 *  - `voteProtocol` (gossip; pull: votes by announce and pull too), with `pullFetchTimeoutMs` (10000)
 *    and `pullAnnounceIntervalMs` (0: announcements batched per event-loop task only)
 *  - `attestAtMs` (3000), `aggregateAtMs` (6500), `aggregateKiB` (260), `aggregateParts` (1; N splits
 *    each aggregate into N gossip messages from one pool node, and prints when nodes hold all pieces)
 *  - `finalAtMs` (unset = the subnet aggregates are the end product; set = one merged proof of
 *    `finalKiB` (330) is published then by a pool node)
 *  - `background` (true: block, 1 MiB payload and 21 blobs as in `large network`)
 *  - `acVotes` (0), `acVoteBytes` (3072), `acVoteAtMs` (3000), `acVoteProtocol` (gossip | pull): available
 *    chain (goldfish) votes on one global topic, published by random validators
 *  - `blockKiB` (300: a block carrying PQ signatures and proofs, not today's 8 KiB)
 *  - `d` (8), `dLow` (3d/4 rounded), `dHigh` (3d/2), `dLazy` (6): gossip mesh degree
 *  - `attackFraction` (unset), `attackIHave` (heartbeat | eager), `attackSeed` (1): withholding attackers
 *  - `vpsSubnets` (2), `homeSubnets` (1), `weakHomeSubnets` (= homeSubnets; the 50/25 tier alone), `slotAttesters` (validators / 32)
 *  - `tierValidators`: validators per node for pools, vps, upper-home, mid-home and home, comma
 *    separated, e.g. `7393,100,4,2,1`; `even` spreads `dc.validators` evenly over all nodes. Unset:
 *    home 1, mid home 2, upper home 4, VPS 100, and the rest of `dc.validators` on the pools
 *    (7,393 each at 800k)
 */
@Tag("simulation")
class DcPqAttestationRunnerTest {

    private fun prop(name: String): String? = System.getProperty("dc.pq.$name")

    @Test
    fun `pq attestations`() {
        val subnets = prop("subnets")?.toInt() ?: 16
        val aggregatesPerSubnet = prop("aggregatesPerSubnet")?.toInt() ?: 4
        val sigBytes = prop("sigBytes")?.toInt() ?: 2404
        val attestAt = (prop("attestAtMs")?.toLong() ?: 3000).milliseconds
        val aggregateAt = (prop("aggregateAtMs")?.toLong() ?: 6500).milliseconds
        val aggregateBytes = (prop("aggregateKiB")?.toInt() ?: 260) * 1024
        val aggregateParts = prop("aggregateParts")?.toInt() ?: 1
        // "seacast": aggregates travel over a SEACAST broadcast next to gossip instead of over gossip.
        // Available chain (goldfish) votes: a committee voting at the 3 s timeout when no block came.
        val acVotes = prop("acVotes")?.toInt() ?: 0
        val acVoteBytes = prop("acVoteBytes")?.toInt() ?: 3072
        val acVoteAt = (prop("acVoteAtMs")?.toLong() ?: 3000).milliseconds
        val acVoteProtocol = prop("acVoteProtocol") ?: "gossip"
        require(acVoteProtocol in setOf("gossip", "pull")) { "acVoteProtocol must be gossip or pull, got $acVoteProtocol" }
        val aggregateProtocol = prop("aggregateProtocol") ?: "gossip"
        require(aggregateProtocol in setOf("gossip", "seacast", "pull")) { "aggregateProtocol must be gossip, seacast or pull, got $aggregateProtocol" }
        val seacast = aggregateProtocol == "seacast"
        val voteProtocol = prop("voteProtocol") ?: "gossip"
        require(voteProtocol in setOf("gossip", "pull")) { "voteProtocol must be gossip or pull, got $voteProtocol" }
        // Types announce and pull carries instead of gossip.
        val pullTypes = setOfNotNull(
            DcSlotMessageType.FFG_ATTESTATION.takeIf { voteProtocol == "pull" },
            DcSlotMessageType.AGGREGATES.takeIf { aggregateProtocol == "pull" },
            DcSlotMessageType.GOLDFISH_ATTESTATION.takeIf { acVoteProtocol == "pull" && acVotes > 0 }
        )
        val finalAt = prop("finalAtMs")?.toLong()?.milliseconds
        val finalBytes = (prop("finalKiB")?.toInt() ?: 330) * 1024
        val background = prop("background") != "false"
        // A PQ block is dominated by its signatures and proofs; `large network` uses 8 KiB.
        val blockBytes = (prop("blockKiB")?.toInt() ?: 300) * 1024
        val vpsSubnets = prop("vpsSubnets")?.toInt() ?: 2
        val homeSubnets = prop("homeSubnets")?.toInt() ?: 1
        // The 50/25 tier alone; defaults to what the other two home tiers do.
        val weakHomeSubnets = prop("weakHomeSubnets")?.toInt() ?: homeSubnets

        val validatorCount = System.getProperty("dc.validators")?.toInt() ?: 1_000_000
        val slotAttesters = prop("slotAttesters")?.toInt() ?: (validatorCount / 32)
        // Today's 240-byte attestation with its 96-byte BLS signature swapped for a leanXMSS one.
        val voteBytes = 240 - 96 + sigBytes
        val slotCount = System.getProperty("dc.slots")?.toInt() ?: 2
        val warmupSlots = System.getProperty("dc.warmupSlots")?.toInt() ?: (slotCount - 1)
        val iWantPolicy = IWantPolicy.valueOf((System.getProperty("dc.iwant") ?: "disciplined").uppercase())

        println(
            "PQ attestations: $slotAttesters votes/slot of $voteBytes B on $subnets subnets at $attestAt " +
                "(${slotAttesters / subnets} votes, ${slotAttesters / subnets * voteBytes / 1024} KiB per subnet); " +
                "${subnets * aggregatesPerSubnet} aggregates of ${aggregateBytes / 1024} KiB at $aggregateAt; " +
                "final proof: ${finalAt?.let { "${finalBytes / 1024} KiB at $it" } ?: "none"}; " +
                "background=$background" + (if (background) " (block ${blockBytes / 1024} KiB)" else "") +
                "; AC votes: " + if (acVotes > 0) "$acVotes of $acVoteBytes B at $acVoteAt by $acVoteProtocol" else "none"
        )

        // Mesh degree: eth defaults 8/6/12; a different `d` keeps the same proportions unless overridden.
        val d = prop("d")?.toInt() ?: 8
        val dLow = prop("dLow")?.toInt() ?: (d * 3 + 2) / 4
        val dHigh = prop("dHigh")?.toInt() ?: (d * 3 / 2)
        val dLazy = prop("dLazy")?.toInt() ?: 6
        println(
            "PQ attestations: gossip D=$d DLow=$dLow DHigh=$dHigh DLazy=$dLazy iwant=$iWantPolicy " +
                "maxPublishedMessages=${System.getProperty("dc.maxPublishedMessages") ?: "1 (dc default)"} " +
                "idontwant=${System.getProperty("dc.idontwant") != "false"}"
        )
        val gossipParams = GossipParams.builder()
            .D(d).DLow(dLow).DHigh(dHigh).DLazy(dLazy).heartbeatInterval(700.millis)
            // -Ddc.maxPublishedMessages=N: up to N messages per RPC (unset: the dc default of one).
            .also { b -> System.getProperty("dc.maxPublishedMessages")?.toInt()?.let { b.maxPublishedMessages(it) } }
            // -Ddc.idontwant=false: never send IDONTWANT (the size threshold is never reached).
            .also { b -> if (System.getProperty("dc.idontwant") == "false") b.iDontWantMinMessageSizeThreshold(Int.MAX_VALUE) }
            .build()
            .copy(iWantPolicy = iWantPolicy)

        val nodeCount = 1000
        val evenValidators = validatorCount / nodeCount
        val tierValidators = when (val spec = prop("tierValidators")) {
            "even" -> List(5) { evenValidators }
            null -> {
                // Pools hold whatever the 600 VPS (100 each) and the three home tiers (4, 2, 1) leave.
                val pools = (validatorCount - 600 * 100 - 100 * (4 + 2 + 1)) / 100
                require(pools > 0) { "dc.validators=$validatorCount leaves no validators for the pools" }
                listOf(pools, 100, 4, 2, 1)
            }
            else -> spec.split(',').map { it.trim().toInt() }
                .also { require(it.size == 5) { "tierValidators needs 5 values (pools,vps,upper,mid,home), got $it" } }
        }
        val (poolValidators, vpsValidators, upperValidators, midValidators, homeValidators) = tierValidators
        println(
            "PQ attestations: validators per node pools/vps/upper/mid/home = ${tierValidators.joinToString("/")}, " +
                "total ${poolValidators * 100 + vpsValidators * 600 + (upperValidators + midValidators + homeValidators) * 100}"
        )
        val network = DcNetworkBuilder
            .world(
                subnetCounts = mapOf(
                    DcSlotMessageType.PAYLOAD_CHUNK to 64,
                    DcSlotMessageType.BLOB_COLUMN to 128,
                    DcSlotMessageType.FFG_ATTESTATION to subnets
                )
            )
            .defaults {
                allMessageSubnets(DcSlotMessageType.PAYLOAD_CHUNK)
                this.gossipParams = gossipParams
            }
            .addGroup(count = 100) {
                name = "validator-pools"
                regionWeights = mapOf(
                    ContinentRegion.EUROPE to 0.4,
                    ContinentRegion.US_EAST to 0.4,
                    ContinentRegion.US_WEST to 0.2,
                )
                bandwidth = Bandwidths.FAST_DATACENTER
                validators = poolValidators
                peers = 200
                allMessageSubnets(DcSlotMessageType.BLOB_COLUMN)
                allMessageSubnets(DcSlotMessageType.FFG_ATTESTATION)
            }
            .addGroup(count = 600) {
                name = "vps"
                spreadOverRegions()
                bandwidth = Bandwidths.VPS
                validators = vpsValidators
                peers = 100
                randomMessageSubnets(DcSlotMessageType.BLOB_COLUMN, count = 16)
                randomMessageSubnets(DcSlotMessageType.FFG_ATTESTATION, count = vpsSubnets)
            }
            .addGroup(count = 100) {
                name = "upper-home"
                spreadOverRegions()
                bandwidth = DcLink(mbitPerSecond(200), mbitPerSecond(100))
                validators = upperValidators
                peers = 100
                randomMessageSubnets(DcSlotMessageType.BLOB_COLUMN, count = 8)
                randomMessageSubnets(DcSlotMessageType.FFG_ATTESTATION, count = homeSubnets)
            }
            .addGroup(count = 100) {
                name = "mid-home"
                spreadOverRegions()
                bandwidth = DcLink(mbitPerSecond(100), mbitPerSecond(50))
                validators = midValidators
                peers = 100
                randomMessageSubnets(DcSlotMessageType.BLOB_COLUMN, count = 8)
                randomMessageSubnets(DcSlotMessageType.FFG_ATTESTATION, count = homeSubnets)
            }
            .addGroup(count = 100) {
                name = "home"
                spreadOverRegions()
                bandwidth = DcLink(mbitPerSecond(50), mbitPerSecond(25))
                validators = homeValidators
                peers = 100
                randomMessageSubnets(DcSlotMessageType.BLOB_COLUMN, count = 8)
                randomMessageSubnets(DcSlotMessageType.FFG_ATTESTATION, count = weakHomeSubnets)
            }
            .build()

        val graph = network.peerGraph(minPeersPerSubnet = 8)
        Assertions.assertThat(graph.subnetDeficiencies()).isEmpty()

        val numberOfBlobs = 21
        val backgroundMessages = if (!background) {
            emptyList()
        } else {
            listOf(
                DcSlotMessageConfig(
                    type = DcSlotMessageType.BLOCK,
                    sizeBytes = blockBytes,
                    publishOffset = 0.seconds,
                    publisherGroups = setOf("validator-pools"),
                    publisherSelection = DcPublisherSelection.VALIDATOR_WEIGHTED,
                    topics = DcSlotMessageTopics.Global
                ),
                DcSlotMessageConfig(
                    type = DcSlotMessageType.PAYLOAD_CHUNK,
                    sizeBytes = 1024 * 1024 / 64,
                    publishOffset = 1.seconds,
                    publisherGroups = setOf("validator-pools"),
                    publisherSelection = DcPublisherSelection.VALIDATOR_WEIGHTED,
                    messagesPerSlot = 64,
                    topics = DcSlotMessageTopics.Subnets(64)
                ),
                DcSlotMessageConfig(
                    type = DcSlotMessageType.BLOB_COLUMN,
                    sizeBytes = 128 * 1024 * 2 * numberOfBlobs / 128,
                    publishOffset = 1.seconds,
                    publisherGroups = setOf("validator-pools"),
                    publisherSelection = DcPublisherSelection.VALIDATOR_WEIGHTED,
                    messagesPerSlot = 128,
                    topics = DcSlotMessageTopics.Subnets(128)
                )
            )
        }

        // Segmented aggregates: each aggregate is split into `aggregateParts` gossip messages, all
        // published by one pool node. One config per aggregate, so the pieces share a publisher;
        // the configs are 1 ms apart only because a type's waves need distinct offsets.
        val aggregateCount = subnets * aggregatesPerSubnet
        val segmentedAggregates = if (aggregateParts == 1 || seacast) {
            emptyList()
        } else {
            (0 until aggregateCount).map { i ->
                DcSlotMessageConfig(
                    type = DcSlotMessageType.AGGREGATES,
                    sizeBytes = (aggregateBytes + aggregateParts - 1) / aggregateParts,
                    publishOffset = aggregateAt + i.milliseconds,
                    publisherGroups = setOf("validator-pools"),
                    publisherSelection = DcPublisherSelection.VALIDATOR_WEIGHTED,
                    messagesPerSlot = aggregateParts,
                    topics = DcSlotMessageTopics.Global
                )
            }
        }

        val pqMessages = listOfNotNull(
            DcSlotMessageConfig(
                type = DcSlotMessageType.GOLDFISH_ATTESTATION,
                sizeBytes = acVoteBytes,
                publishOffset = acVoteAt,
                publisherSelection = DcPublisherSelection.RANDOM_VALIDATORS,
                messagesPerSlot = acVotes,
                topics = DcSlotMessageTopics.Global
            ).takeIf { acVotes > 0 },
            DcSlotMessageConfig(
                type = DcSlotMessageType.FFG_ATTESTATION,
                sizeBytes = voteBytes,
                publishOffset = attestAt,
                publisherSelection = DcPublisherSelection.RANDOM_VALIDATORS,
                messagesPerSlot = slotAttesters,
                topics = DcSlotMessageTopics.Subnets(subnets)
            ),
            // The aggregators are pool nodes: the only group subscribed to every subnet, and the
            // only one whose hardware the proving-time offset is measured for.
            DcSlotMessageConfig(
                type = DcSlotMessageType.AGGREGATES,
                sizeBytes = aggregateBytes,
                publishOffset = aggregateAt,
                publisherGroups = setOf("validator-pools"),
                publisherSelection = DcPublisherSelection.RANDOM_VALIDATORS,
                messagesPerSlot = subnets * aggregatesPerSubnet,
                topics = DcSlotMessageTopics.Global
            ).takeIf { aggregateParts == 1 && !seacast },
            finalAt?.let {
                DcSlotMessageConfig(
                    type = DcSlotMessageType.AGGREGATES,
                    sizeBytes = finalBytes,
                    publishOffset = it,
                    publisherGroups = setOf("validator-pools"),
                    publisherSelection = DcPublisherSelection.RANDOM_VALIDATORS,
                    messagesPerSlot = 1,
                    topics = DcSlotMessageTopics.Global
                )
            }
        ) + segmentedAggregates

        val runConfig = DcRunConfig(
            slotCount = slotCount,
            warmupSlots = warmupSlots,
            messages = backgroundMessages + pqMessages,
            settle = (System.getProperty("dc.settleSeconds")?.toInt() ?: 12).seconds
        )

        val config = DcScenarioRunnerTest.withStreamLanes(DcScenarioRunnerTest.withQuicStats(runConfig))
        val seacastAggregates = if (!seacast) {
            null
        } else {
            SeacastAggregates(
                network = network,
                graph = graph,
                slotTimes = config.slotTimes,
                publishOffset = aggregateAt,
                aggregatesPerSlot = aggregateCount,
                completeAt = config.completeAt,
                config = LadderConfig(
                    rung = prop("seacastRung")?.toInt() ?: 17,
                    payloadBytes = aggregateBytes,
                    meshDegree = prop("seacastD")?.toInt() ?: 8
                )
            )
        }
        seacastAggregates?.let { println("PQ attestations: aggregates over SEACAST: ${it.describe()}") }
        val schedules = DcScenario.defaultMessageSchedules(network, config)
        val slotPull = if (pullTypes.isEmpty()) {
            null
        } else {
            DcSlotAnnouncePull(
                nodeCount = network.nodeCount,
                types = pullTypes,
                schedules = schedules,
                interested = { node, message ->
                    message.subnetId?.let { network.node(node).slotMessageSubnetIds[message.type]?.contains(it) == true } ?: true
                },
                completeAt = config.completeAt,
                fetchTimeout = (prop("pullFetchTimeoutMs")?.toLong() ?: 10_000).milliseconds,
                announceInterval = (prop("pullAnnounceIntervalMs")?.toLong() ?: 0).milliseconds
            )
        }
        slotPull?.let { println("PQ attestations: ${it.describe()}") }
        // Withholding attackers: drawn from the whole network, except the aggregators of this run --
        // an aggregate whose only holder withholds it says nothing about the network.
        val attack = prop("attackFraction")?.toDouble()?.takeIf { it > 0 }?.let { fraction ->
            val aggregators = schedules.filter { it.config.type == DcSlotMessageType.AGGREGATES }
                .flatMap { it.messages }.map { it.publisherNodeId }.toSet()
            DcWithholdingAttack(
                attackerNodeIds = DcWithholdingAttack.pickAttackers(
                    network,
                    fraction,
                    aggregators,
                    prop("attackSeed")?.toLong() ?: 1
                ),
                startsAt = config.slotTimes[0],
                eagerIHave = prop("attackIHave") == "eager"
            )
        }
        attack?.let {
            println(
                "PQ attestations: ${it.attackerNodeIds.size} withholding attackers from ${it.startsAt}, eagerIHave=${it.eagerIHave}; by group: " +
                    it.attackerNodeIds.groupingBy { id -> network.node(id).groupName }.eachCount()
            )
        }

        val report = DcScenario.run(
            network = network,
            graph = graph,
            config = config.copy(
                attack = attack,
                companionProgram = seacastAggregates?.let { it::programOf },
                companionOf = slotPull?.let { it::programOf },
                externalTypes = pullTypes
            ),
            messageSchedules = schedules,
            onComplete = { factory, _ ->
                if (attack != null) {
                    printHonestOutcome(factory, network, attack, DcSlotMessageType.FFG_ATTESTATION, attestAt)
                    printHonestOutcome(factory, network, attack, DcSlotMessageType.AGGREGATES, aggregateAt)
                }
            }
        )
        println(report)
        slotPull?.let { printPullStats(network, it, config.slotCount) }
        seacastAggregates?.printArrival(config.warmupSlots, config.slotCount)
        if (aggregateParts > 1) printSegmentedAggregates(network, report, config.slotTimes, aggregateParts)
    }

    /**
     * When a node holds a whole segmented aggregate: the arrival of the last of its pieces, as time
     * in the slot, per group. A node missing any piece of an aggregate counts as not delivered.
     */
    private fun <R> printSegmentedAggregates(
        network: DcNetwork<R>,
        report: io.libp2p.example.dc.DcRunReport,
        slotTimes: List<kotlin.time.Duration>,
        parts: Int
    ) {
        val (published, deliveries) = report.rawMessages[DcSlotMessageType.AGGREGATES] ?: return
        val byId = published.associateBy { it.message.id }
        // (receiver, slot, wave) -> pieces received and the latest arrival, in ms into the slot
        val complete = HashMap<Triple<Int, Int, Int>, Pair<Int, Double>>()
        for (d in deliveries) {
            val pub = byId[d.messageId] ?: continue
            val msg = pub.message
            val at = (pub.publishedAt - slotTimes[msg.slotIndex] + d.latency).inWholeMicroseconds / 1000.0
            val key = Triple(d.receiverNodeId, msg.slotIndex, msg.waveIndex)
            val (n, last) = complete[key] ?: (0 to 0.0)
            complete[key] = (n + 1) to maxOf(last, at)
        }
        val aggregates = published.map { it.message.slotIndex to it.message.waveIndex }.distinct()
        val publisherOf = published.associate { (it.message.slotIndex to it.message.waveIndex) to it.message.publisherNodeId }
        println("segmented aggregates: ${aggregates.size} aggregates of $parts pieces; whole-aggregate arrival (last piece), s into slot:")
        network.nodes.groupBy { it.groupName }.forEach { (group, nodes) ->
            val times = ArrayList<Double>()
            var expected = 0
            for (node in nodes) for (agg in aggregates) {
                if (publisherOf[agg] == node.simNodeId) continue
                expected++
                val (n, last) = complete[Triple(node.simNodeId, agg.first, agg.second)] ?: continue
                if (n == parts) times += last
            }
            times.sort()
            fun pct(q: Double) = if (times.isEmpty()) Double.NaN else times[minOf(times.size - 1, (q * times.size).toInt())] / 1000
            println(
                "  %-16s complete=%d/%d (%.2f%%) p50=%.2f p90=%.2f p99=%.2f max=%.2f".format(
                    group,
                    times.size,
                    expected,
                    100.0 * times.size / expected,
                    pct(0.5),
                    pct(0.9),
                    pct(0.99),
                    times.lastOrNull()?.div(1000) ?: Double.NaN
                )
            )
        }
    }

    /** Announce-and-pull counts per node per slot, by group, over every slot of the run (warm-up included). */
    private fun <R> printPullStats(network: DcNetwork<R>, pull: DcSlotAnnouncePull, slots: Int) {
        println("slot announce-pull, per node per slot (all $slots slots):")
        network.nodes.groupBy { it.groupName }.forEach { (group, nodes) ->
            fun avg(a: java.util.concurrent.atomic.AtomicLongArray) = nodes.sumOf { a.get(it.simNodeId) }.toDouble() / nodes.size / slots
            println(
                "  %-16s announced ids=%.0f fetched=%.0f failed=%.1f served=%.0f missing=%.1f duplicates=%.1f control sent=%.2f MB send errors=%.1f".format(
                    group, avg(pull.announcementsSent), avg(pull.fetchesSent), avg(pull.fetchesFailed), avg(pull.served),
                    avg(pull.missingSent), avg(pull.duplicates), avg(pull.controlBytesSent) / 1e6, avg(pull.sendErrors)
                )
            )
        }
    }

    /**
     * Messages published by honest nodes, as received by honest subscribers: what an attacker
     * publishes never leaves it, and what it receives helps nobody.
     */
    private fun <R> printHonestOutcome(
        factory: DcNodeProgramFactory<R>,
        network: DcNetwork<R>,
        attack: DcWithholdingAttack,
        type: DcSlotMessageType,
        publishOffset: kotlin.time.Duration
    ) {
        val recorder = factory.messageRecorders.getValue(type)
        val messages = recorder.published().map { it.message }.filterNot { attack.isAttacker(it.publisherNodeId) }
        val honestIds = messages.map { it.id }.toSet()
        val latencies = recorder.deliveries()
            .filter { it.messageId in honestIds && !attack.isAttacker(it.receiverNodeId) }
            .groupBy({ network.node(it.receiverNodeId).groupName ?: "?" }, { it.latency })
        val expected = hashMapOf<String, Int>()
        messages.forEach { message ->
            factory.subscribersOf(message)
                .filter { it.simNodeId != message.publisherNodeId && !attack.isAttacker(it.simNodeId) }
                .forEach { expected.merge(it.groupName ?: "?", 1, Int::plus) }
        }
        val inSlot = 12.seconds - publishOffset
        println("HONEST ${type.name}: ${messages.size} messages from honest publishers, publishOffset=$publishOffset")
        (listOf("ALL") + expected.keys.sorted()).forEach { group ->
            val want = if (group == "ALL") expected.values.sum() else expected.getValue(group)
            val got = if (group == "ALL") latencies.values.flatten() else latencies[group].orEmpty()
            val stats = DcAttackOutcome.Percentiles.of(got)
            println(
                "HONEST ${type.name} $group: delivered ${got.size}/$want " +
                    "(${"%.2f".format(100.0 * got.size / maxOf(1, want))}%) " +
                    "inSlot=${"%.2f".format(100.0 * got.count { it <= inSlot } / maxOf(1, want))}% ${stats ?: "-"}"
            )
        }
    }
}
