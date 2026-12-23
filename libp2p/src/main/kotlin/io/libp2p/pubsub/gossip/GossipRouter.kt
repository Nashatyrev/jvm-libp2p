package io.libp2p.pubsub.gossip

import io.libp2p.core.InternalErrorException
import io.libp2p.core.PeerId
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.pubsub.ValidationResult
import io.libp2p.etc.types.*
import io.libp2p.etc.util.MAIN_LANE
import io.libp2p.etc.util.P2PService
import io.libp2p.pubsub.*
import org.slf4j.LoggerFactory
import pubsub.pb.Rpc
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.collections.Collection
import kotlin.collections.List
import kotlin.collections.MutableMap
import kotlin.collections.MutableSet
import kotlin.collections.any
import kotlin.collections.component1
import kotlin.collections.component2
import kotlin.collections.count
import kotlin.collections.drop
import kotlin.collections.filter
import kotlin.collections.filterNot
import kotlin.collections.flatMap
import kotlin.collections.flatten
import kotlin.collections.forEach
import kotlin.collections.getOrPut
import kotlin.collections.isNotEmpty
import kotlin.collections.linkedMapOf
import kotlin.collections.map
import kotlin.collections.mapNotNull
import kotlin.collections.minus
import kotlin.collections.minusAssign
import kotlin.collections.mutableMapOf
import kotlin.collections.mutableSetOf
import kotlin.collections.none
import kotlin.collections.plus
import kotlin.collections.plusAssign
import kotlin.collections.set
import kotlin.collections.shuffled
import kotlin.collections.sortedBy
import kotlin.collections.take
import kotlin.collections.toMutableSet
import kotlin.math.absoluteValue
import kotlin.math.max
import kotlin.math.min

const val MaxBackoffEntries = 10 * 1024
const val MaxIAskedEntries = 256
const val MaxPeerIHaveEntries = 256
const val MaxIWantRequestsEntries = 10 * 1024
const val MaxPeerIDontWantEntries = 256

typealias CurrentTimeSupplier = () -> Long

fun P2PService.PeerHandler.getRemoteAddress(): Multiaddr = streamHandler.stream.connection.remoteAddress()
fun P2PService.PeerHandler.isOutbound() = streamHandler.stream.connection.isInitiator

fun P2PService.PeerHandler.getPeerProtocol(): PubsubProtocol {
    fun P2PService.StreamHandler.getProtocol(): String? = stream.getProtocol().getNow(null)
    val proto =
        getOutboundHandler()?.getProtocol()
            ?: getInboundHandler()?.getProtocol()
            ?: throw InternalErrorException("Couldn't get peer gossip protocol")
    return PubsubProtocol.fromProtocol(proto)
}

private val logger = LoggerFactory.getLogger(GossipRouter::class.java)

/**
 * Router implementing this protocol: https://github.com/libp2p/specs/tree/master/pubsub/gossipsub
 */
/**
 * Process-wide counters of how messages were forwarded, summed over every router in the process;
 * meant for simulations, which run many routers in one process.
 */
object GossipForwardStats {
    /** Messages queued for mesh and direct peers on receipt. */
    val forwards = AtomicLong()

    /** Such forwards skipped because the peer had sent IDONTWANT for the message. */
    val suppressedByIDontWant = AtomicLong()

    /** Forwards still queued, and dropped, when the peer's IDONTWANT came. */
    val queuedDropped = AtomicLong()

    /** Messages sent in answer to IWANT. */
    val iwantServed = AtomicLong()

    /** Messages received that were already seen. */
    val duplicatesReceived = AtomicLong()

    fun snapshot() = listOf(forwards, suppressedByIDontWant, queuedDropped, iwantServed, duplicatesReceived).map { it.get() }
}

open class GossipRouter(
    val params: GossipParams,
    val scoreParams: GossipScoreParams,
    val currentTimeSupplier: CurrentTimeSupplier,
    val random: Random,
    val name: String,
    val mCache: MCache,
    val score: GossipScore,
    val gossipExtensionsConfig: GossipExtensionsConfig = GossipExtensionsConfig(),
    partialMessagesHandler: PartialMessagesHandler<*>? = null,
    /** Splits the outbound traffic to every peer across prioritized streams; a single stream when null */
    val streamLanes: GossipStreamLanes? = null,

    subscriptionTopicSubscriptionFilter: TopicSubscriptionFilter,
    protocol: PubsubProtocol,
    executor: ScheduledExecutorService,
    messageFactory: PubsubMessageFactory,
    seenMessages: SeenCache<Optional<ValidationResult>>,
    messageValidator: PubsubRouterMessageValidator,
) : AbstractRouter(
    executor,
    protocol,
    subscriptionTopicSubscriptionFilter,
    params.maxGossipMessageSize,
    messageFactory,
    seenMessages,
    messageValidator
),
    PartialMessagesPeerFeedback {

    // The idea behind choosing these specific default values for acceptRequestsWhitelist was
    // - from one side are pretty small and safe: peer unlikely be able to drop its score to `graylist`
    //   with 128 messages. But even if so then it's not critical to accept some extra messages before
    //   blocking - not too much space for DoS here
    // - from the other side param values are pretty high to yield good performance gain
    val acceptRequestsWhitelistThresholdScore = 0
    val acceptRequestsWhitelistMaxMessages = 128
    val acceptRequestsWhitelistDuration = 1.seconds

    val fanout: MutableMap<Topic, MutableSet<PeerHandler>> = linkedMapOf()
    val mesh: MutableMap<Topic, MutableSet<PeerHandler>> = linkedMapOf()
    val eventBroadcaster = GossipRouterEventBroadcaster()

    open val heartbeatInitialDelay: Duration = /*params.heartbeatInterval*/
        (random.nextLong().absoluteValue % params.heartbeatInterval.toMillis()).millis

    private val lastPublished = linkedMapOf<Topic, Long>()
    private var heartbeatsCount = 0
    private val backoffExpireTimes = createLRUMap<Pair<PeerId, Topic>, Long>(MaxBackoffEntries)
    private val iAsked = createLRUMap<PeerHandler, AtomicInteger>(MaxIAskedEntries)
    private val peerIHave = createLRUMap<PeerHandler, AtomicInteger>(MaxPeerIHaveEntries)
    private val iWantRequests = createLRUMap<Pair<PeerHandler, MessageId>, Long>(MaxIWantRequestsEntries)
    private val peerIDontWant = createLRUMap<PeerHandler, IDontWantCacheEntry>(MaxPeerIDontWantEntries)

    /**
     * [IWantPolicy.DISCIPLINED] state for one message we have been told about but have not received:
     * who has offered it and whom we have asked, so we ask one announcer at a time instead of all.
     */
    private class PullState(val createdAt: Long) {
        /** Announcers not yet asked, in the order they offered. */
        val offers = linkedSetOf<PeerHandler>()

        /** Peer -> time we sent it an IWANT. Entries leave when the peer breaks its promise. */
        val asked = linkedMapOf<PeerHandler, Long>()

        /** When the outstanding request is given up on and the next offer is asked. */
        var retryAt: Long = Long.MAX_VALUE
    }

    private val pulls = createLRUMap<MessageId, PullState>(MaxIWantRequestsEntries)

    /** Peers that broke a pull promise, with the time they may be asked again. */
    private val parkedPeers = createLRUMap<PeerHandler, Long>(MaxPeerIHaveEntries)

    /** The one pending [pullSweep], or null. Timeouts are all equal, so requests expire in order. */
    private var pullSweepTask: ScheduledFuture<*>? = null
    private val heartbeatTask by lazy {
        executor.scheduleWithFixedDelay(
            ::catchingHeartbeat,
            heartbeatInitialDelay.toMillis(),
            params.heartbeatInterval.toMillis(),
            TimeUnit.MILLISECONDS
        )
    }
    private val acceptRequestsWhitelist = mutableMapOf<PeerHandler, AcceptRequestsWhitelistEntry>()
    override val pendingRpcParts = PendingRpcPartsMap<GossipRpcPartsQueue> {
        streamLanes?.let { LanedGossipRpcPartsQueue(params, it) } ?: DefaultGossipRpcPartsQueue(params)
    }

    val gossipExtensionsState = GossipExtensionsState(gossipExtensionsConfig)

    @Suppress("UNCHECKED_CAST")
    private val partialMessagesHandler = partialMessagesHandler as PartialMessagesHandler<Any?>?
    private val partialTopicOptions = mutableMapOf<Topic, PartialTopicOptions>()
    private val partialPeerTopicOptions = mutableMapOf<Topic, MutableMap<PeerId, PartialTopicOptions>>()
    private val partialGroups = linkedMapOf<PartialGroupKey, PartialGroupState>()

    private data class PartialGroupKey(val topic: Topic, val groupId: WBytes)
    private data class PartialGroupState(
        var ttlInHeartbeats: Int = PARTIAL_GROUP_TTL_HEARTBEATS,
        val peerInitiated: Boolean,
        val originPeers: MutableSet<PeerId> = mutableSetOf(),
        val participantPeers: MutableSet<PeerId> = mutableSetOf(),
        val peerStates: MutableMap<PeerId, Any?> = mutableMapOf()
    )

    /** Must be called before subscribing to [topic]. */
    fun enablePartialMessagesForTopic(topic: Topic, options: PartialTopicOptions = PartialTopicOptions()): CompletableFuture<Unit> =
        submitOnEventThread {
            require(gossipExtensionsState.partialMessagesEnabled()) {
                "PARTIAL_MESSAGES must be enabled on GossipRouterBuilder"
            }
            require(partialMessagesHandler != null) {
                "partialMessagesHandler is required to enable partial messages for a topic"
            }
            require(topic !in subscribedTopics) {
                "Partial-message options for $topic must be configured before subscribing"
            }
            partialTopicOptions[topic] = options
            Unit
        }

    fun <PeerState> publishPartial(
        topic: Topic,
        groupId: ByteArray,
        actions: PublishActionsFn<PeerState>
    ): CompletableFuture<Unit> = submitAsyncOnEventThread {
        if (!gossipExtensionsState.partialMessagesEnabled() || partialMessagesHandler == null) {
            return@submitAsyncOnEventThread completedExceptionally(
                IllegalStateException("Partial messages are not enabled")
            )
        }
        if (topic !in partialTopicOptions) {
            return@submitAsyncOnEventThread completedExceptionally(
                IllegalStateException("Partial messages are not enabled for topic $topic")
            )
        }

        val key = PartialGroupKey(topic, groupId.toWBytes())
        val group = partialGroups.getOrPut(key) { PartialGroupState(peerInitiated = false) }
        group.ttlInHeartbeats = PARTIAL_GROUP_TTL_HEARTBEATS
        @Suppress("UNCHECKED_CAST")
        val states = group.peerStates.toMap() as Map<PeerId, PeerState>
        val byId = peers.associateBy { it.peerId }

        try {
            actions.decide(states) { peerId -> peerRequestsPartial(peerId, topic) }
                .forEach { (peerId, action) ->
                    action.error?.let { throw it }
                    val peer = byId[peerId] ?: return@forEach
                    if (!peerSupportsPartialMessages(peerId, topic)) return@forEach

                    val rpc = Rpc.PartialMessagesExtension.newBuilder()
                        .setTopicID(topic)
                        .setGroupID(groupId.toProtobuf())
                        .apply {
                            // A supports-only peer may receive metadata, but never eager partial data.
                            if (peerRequestsPartial(peerId, topic) && action.partialMessage != null) {
                                setPartialMessage(action.partialMessage.toProtobuf())
                            }
                            action.partsMetadata?.let { setPartsMetadata(it.toProtobuf()) }
                        }
                        .build()
                    if (!rpc.hasPartialMessage() && !rpc.hasPartsMetadata()) return@forEach

                    pendingRpcParts.getQueue(peer).addPartialMessage(rpc)
                    group.participantPeers += peerId
                    action.nextPeerState?.let { group.peerStates[peerId] = it }
                }
            flushAllPending()
            CompletableFuture.completedFuture(Unit)
        } catch (t: Throwable) {
            completedExceptionally(t)
        }
    }

    override fun reportFeedback(topic: Topic, peer: PeerId, kind: PartialMessagesFeedbackKind) {
        runOnEventThread {
            if (topic !in partialTopicOptions) return@runOnEventThread
            if (kind == PartialMessagesFeedbackKind.INVALID) {
                peers.firstOrNull { it.peerId == peer }?.let { notifyRouterMisbehavior(it, 1) }
            }
        }
    }

    private fun setBackOff(peer: PeerHandler, topic: Topic) = setBackOff(peer, topic, params.pruneBackoff.toMillis())
    private fun setBackOff(peer: PeerHandler, topic: Topic, delay: Long) {
        backoffExpireTimes[peer.peerId to topic] = currentTimeSupplier() + delay
    }

    private fun isBackOff(peer: PeerHandler, topic: Topic) =
        currentTimeSupplier() < (backoffExpireTimes[peer.peerId to topic] ?: 0)

    private fun isBackOffFlood(peer: PeerHandler, topic: Topic): Boolean {
        val expire = backoffExpireTimes[peer.peerId to topic] ?: return false
        return currentTimeSupplier() < expire - (params.pruneBackoff + params.graftFloodThreshold).toMillis()
    }

    private fun getDirectPeers(topic: Topic): List<PeerHandler> {
        return getTopicPeers(topic).filter(::isDirect)
    }

    override fun subscriptionOptionsFor(topic: Topic): SubscriptionOptions =
        partialTopicOptions[topic]?.let {
            SubscriptionOptions(it.requestsPartial, it.supportsSendingPartial)
        } ?: SubscriptionOptions()

    override fun onPeerSubscription(peer: PeerHandler, subscription: Rpc.RPC.SubOpts) {
        if (!gossipExtensionsState.partialMessagesEnabled()) return
        if (!subscription.subscribe) {
            partialPeerTopicOptions[subscription.topicid]?.remove(peer.peerId)
            return
        }
        val options = PartialTopicOptions(
            requestsPartial = subscription.requestsPartial,
            supportsSendingPartial = subscription.requestsPartial || subscription.supportsSendingPartial
        )
        partialPeerTopicOptions.getOrPut(subscription.topicid) { mutableMapOf() }[peer.peerId] = options
    }

    private fun peerSupportsPartialMessages(peerId: PeerId, topic: Topic): Boolean =
        gossipExtensionsState.peerSupportsPartialMessages(peerId) &&
            partialPeerTopicOptions[topic]?.get(peerId)?.supportsSendingPartial == true

    private fun peerRequestsPartial(peerId: PeerId, topic: Topic): Boolean =
        peerSupportsPartialMessages(peerId, topic) &&
            partialPeerTopicOptions[topic]?.get(peerId)?.requestsPartial == true

    private fun peerRequestsPartial(peerId: PeerId, topics: List<Topic>): Boolean =
        topics.isNotEmpty() && topics.all { peerRequestsPartial(peerId, it) }

    private fun canCreatePeerInitiatedGroup(topic: Topic, peerId: PeerId): Boolean {
        val peerInitiated = partialGroups.filterValues { it.peerInitiated }
        if (peerInitiated.keys.count { it.topic == topic } >= MAX_PEER_INITIATED_GROUPS_PER_TOPIC) return false
        return peerInitiated
            .filterKeys { it.topic == topic }
            .count { (_, group) -> peerId in group.originPeers } < MAX_PEER_INITIATED_GROUPS_PER_TOPIC_PER_PEER
    }
    private fun isDirect(peer: PeerHandler) = scoreParams.peerScoreParams.isDirect(peer.peerId)
    private fun isConnected(peerId: PeerId) = peers.any { it.peerId == peerId }

    override fun onPeerDisconnected(peer: PeerHandler) {
        eventBroadcaster.notifyDisconnected(peer.peerId)
        mesh.values.forEach { it.remove(peer) }
        fanout.values.forEach { it.remove(peer) }
        acceptRequestsWhitelist -= peer
        pendingRpcParts.popQueue(peer) // discard them
        gossipExtensionsState.onPeerDisconnected(peer.peerId)
        partialPeerTopicOptions.values.forEach { it.remove(peer.peerId) }
        partialGroups.entries.removeIf { (_, group) ->
            group.participantPeers.remove(peer.peerId)
            group.originPeers.remove(peer.peerId)
            group.peerStates.remove(peer.peerId)
            group.peerInitiated && group.participantPeers.isEmpty()
        }
        super.onPeerDisconnected(peer)
    }

    override fun onPeerActive(peer: PeerHandler) {
        super.onPeerActive(peer)
        eventBroadcaster.notifyConnected(peer.peerId, peer.getRemoteAddress())
        heartbeatTask.hashCode() // force lazy initialization
        sendControlExtensions(peer)
        flushPending(peer)
    }

    override fun notifyUnseenMessage(peer: PeerHandler, msg: PubsubMessage) {
        iDontWant(msg, peer)
        eventBroadcaster.notifyUnseenMessage(peer.peerId, msg)
        notifyAnyMessage(peer, msg)
    }

    override fun notifySeenMessage(
        peer: PeerHandler,
        msg: PubsubMessage,
        validationResult: Optional<ValidationResult>
    ) {
        GossipForwardStats.duplicatesReceived.incrementAndGet()
        eventBroadcaster.notifySeenMessage(peer.peerId, msg, validationResult)
        notifyAnyMessage(peer, msg)
        if (validationResult.isPresent && validationResult.get() != ValidationResult.Invalid) {
            notifyAnyValidMessage(peer, msg)
        }
    }

    override fun notifyUnseenInvalidMessage(peer: PeerHandler, msg: PubsubMessage) {
        eventBroadcaster.notifyUnseenInvalidMessage(peer.peerId, msg)
    }

    override fun notifyUnseenValidMessage(peer: PeerHandler, msg: PubsubMessage) {
        eventBroadcaster.notifyUnseenValidMessage(peer.peerId, msg)
        notifyAnyValidMessage(peer, msg)
    }

    override fun notifyMalformedMessage(peer: PeerHandler) {
        notifyRouterMisbehavior(peer, 1)
    }

    protected open fun notifyAnyMessage(peer: PeerHandler, msg: PubsubMessage) {
        if (iWantRequests.remove(peer to msg.messageId) != null) {
            notifyIWantComplete(peer, msg)
        }
        // Whoever delivered it, the pull is over: no retry, and a late answer is simply taken.
        pulls.remove(msg.messageId)
    }

    protected open fun notifyAnyValidMessage(peer: PeerHandler, msg: PubsubMessage) {
    }

    protected open fun notifyIWantComplete(peer: PeerHandler, msg: PubsubMessage) {
    }

    protected open fun notifyIWantTimeout(peer: PeerHandler, msgId: MessageId) {
        notifyRouterMisbehavior(peer, 1)
    }

    protected open fun notifyMeshed(peer: PeerHandler, topic: Topic) {
        eventBroadcaster.notifyMeshed(peer.peerId, topic)
    }

    fun notifyPruned(peer: PeerHandler, topic: Topic) {
        eventBroadcaster.notifyPruned(peer.peerId, topic)
    }

    fun notifyRouterMisbehavior(peer: PeerHandler, penalty: Int) {
        eventBroadcaster.notifyRouterMisbehavior(peer.peerId, penalty)
    }

    override fun acceptRequestsFrom(peer: PeerHandler): Boolean {
        if (isDirect(peer)) {
            return true
        }

        val curTime = currentTimeSupplier()
        val whitelistEntry = acceptRequestsWhitelist[peer]
        if (whitelistEntry != null &&
            curTime <= whitelistEntry.whitelistedTill &&
            whitelistEntry.messagesAccepted < acceptRequestsWhitelistMaxMessages
        ) {
            acceptRequestsWhitelist[peer] = whitelistEntry.incrementMessageCount()
            return true
        }

        val peerScore = score.score(peer.peerId)
        if (peerScore >= acceptRequestsWhitelistThresholdScore) {
            acceptRequestsWhitelist[peer] =
                AcceptRequestsWhitelistEntry(curTime + acceptRequestsWhitelistDuration.toMillis())
        } else {
            acceptRequestsWhitelist -= peer
        }

        return peerScore >= scoreParams.graylistThreshold
    }

    override fun validateMessageListLimits(msg: Rpc.RPCOrBuilder): Boolean {
        val iWantMessageIdCount = msg.control?.iwantList?.sumOf { w -> w.messageIDsCount } ?: 0
        val iHaveMessageIdCount = msg.control?.ihaveList?.sumOf { w -> w.messageIDsCount } ?: 0

        return params.maxPublishedMessages?.let { msg.publishCount <= it } ?: true &&
            params.maxTopicsPerPublishedMessage?.let { msg.publishList.none { m -> m.topicIDsCount > it } } ?: true &&
            params.maxSubscriptions?.let { msg.subscriptionsCount <= it } ?: true &&
            params.maxIHaveLength.let { iHaveMessageIdCount <= it } &&
            params.maxIWantMessageIds?.let { iWantMessageIdCount <= it } ?: true &&
            params.maxGraftMessages?.let { (msg.control?.graftCount ?: 0) <= it } ?: true &&
            params.maxPruneMessages?.let { (msg.control?.pruneCount ?: 0) <= it } ?: true &&
            params.maxPeersAcceptedInPruneMsg.let { msg.control?.pruneList?.none { p -> p.peersCount > it } } ?: true
    }

    private fun processControlMessage(controlMsg: Any, receivedFrom: PeerHandler) {
        when (controlMsg) {
            is Rpc.ControlGraft -> handleGraft(controlMsg, receivedFrom)
            is Rpc.ControlPrune -> handlePrune(controlMsg, receivedFrom)
            is Rpc.ControlIHave -> handleIHave(controlMsg, receivedFrom)
            is Rpc.ControlIWant -> handleIWant(controlMsg, receivedFrom)
            is Rpc.ControlIDontWant -> handleIDontWant(controlMsg, receivedFrom)
        }
    }

    private fun handleGraft(msg: Rpc.ControlGraft, peer: PeerHandler) {
        val topic = msg.topicID
        // ignore GRAFT for unknown topics
        val meshPeers = mesh[topic] ?: return
        when {
            isDirect(peer) ->
                prune(peer, topic)

            isBackOff(peer, topic) -> {
                notifyRouterMisbehavior(peer, 1)
                if (isBackOffFlood(peer, topic)) {
                    notifyRouterMisbehavior(peer, 1)
                }
                prune(peer, topic)
            }

            score.score(peer.peerId) < 0 ->
                prune(peer, topic)

            meshPeers.size >= params.DHigh && !peer.isOutbound() ->
                prune(peer, topic)

            peer !in meshPeers ->
                graft(peer, topic)
        }
    }

    private fun handlePrune(msg: Rpc.ControlPrune, peer: PeerHandler) {
        val topic = msg.topicID
        mesh[topic]?.remove(peer)?.also {
            notifyPruned(peer, topic)
        }
        if (this.protocol.supportsBackoffAndPX()) {
            if (msg.hasBackoff()) {
                setBackOff(peer, topic, msg.backoff.seconds.toMillis())
            } else {
                setBackOff(peer, topic)
            }
            if (score.score(peer.peerId) >= scoreParams.acceptPXThreshold) {
                processPrunePeers(msg.peersList)
            }
        } else {
            if (msg.hasBackoff() || msg.peersCount > 0) {
                notifyRouterMisbehavior(peer, 1)
            }
        }
    }

    private fun handleIHave(msg: Rpc.ControlIHave, peer: PeerHandler) {
        // nothing to do with an advertisement we are not going to follow up on
        if (params.iWantPolicy == IWantPolicy.NONE) return
        // we ignore IHAVE gossip for unknown topics
        if (msg.hasTopicID() && !mesh.containsKey(msg.topicID)) {
            return
        }
        val peerScore = score.score(peer.peerId)
        // we ignore IHAVE gossip from any peer whose score is below the gossip threshold
        if (peerScore < scoreParams.gossipThreshold) return
        if (peerIHave.computeIfAbsent(peer) { AtomicInteger() }.incrementAndGet() > params.maxIHaveMessages) {
            // peer has advertised too many times within this heartbeat interval, ignoring
            return
        }
        val asked = iAsked.computeIfAbsent(peer) { AtomicInteger() }
        if (asked.get() >= params.maxIHaveLength) {
            // peer has already advertised too many messages, ignoring
            return
        }

        val unseen = msg.messageIDsList
            .map { it.toWBytes() }
            .filterNot { seenMessages.isSeen(it) }
        val budget = params.maxIHaveLength - asked.get()
        when (params.iWantPolicy) {
            IWantPolicy.ALL_ANNOUNCERS -> {
                val maxToAsk = min(unseen.size, budget)
                asked.addAndGet(maxToAsk)
                iWant(peer, unseen.shuffled(random).subList(0, maxToAsk))
            }
            IWantPolicy.DISCIPLINED -> asked.addAndGet(offerDisciplined(peer, unseen.distinct(), budget))
            IWantPolicy.NONE -> Unit
        }
    }

    /**
     * [IWantPolicy.DISCIPLINED]: records [peer] as an announcer of each id, and asks it only for
     * the ids nobody is currently being asked for -- or whose outstanding request has already run
     * past [GossipParams.pullRetryTimeout], in which case a fresh announcer is exactly what we were
     * waiting for. Everything else waits in the offer table for [pullSweep]. Returns how many ids
     * [peer] was asked for, so the caller can charge its IHAVE budget.
     */
    private fun offerDisciplined(peer: PeerHandler, ids: List<MessageId>, budget: Int): Int {
        val now = currentTimeSupplier()
        // A parked peer is not someone we would ask, so there is no point remembering its offers.
        if (isParked(peer, now)) return 0
        val askNow = mutableListOf<MessageId>()
        ids.forEach { id ->
            val state = pulls.getOrPut(id) { PullState(now) }
            if (peer in state.asked) return@forEach
            val outstanding = state.asked.values.count { now - it < params.pullBrokenPromiseTimeout.toMillis() }
            val wantMore = outstanding < params.pullRequestsPerMessage || now >= state.retryAt
            if (wantMore && askNow.size < budget) {
                state.offers -= peer
                state.asked[peer] = now
                state.retryAt = now + params.pullRetryTimeout.toMillis()
                askNow += id
            } else {
                state.offers += peer
            }
        }
        iWant(peer, askNow)
        schedulePullSweep()
        return askNow.size
    }

    /**
     * Expires outstanding pull requests: a request past [GossipParams.pullRetryTimeout] moves the
     * pull on to the next announcer in the offer table, and one past
     * [GossipParams.pullBrokenPromiseTimeout] parks the peer that made it. A pull with nothing in
     * flight and nobody left to ask is dropped -- the message may still arrive by the mesh, and a
     * later IHAVE simply starts it again.
     */
    private fun pullSweep() {
        val now = currentTimeSupplier()
        val retry = params.pullRetryTimeout.toMillis()
        val broken = params.pullBrokenPromiseTimeout.toMillis()
        val staleAfter = params.iWantFollowupTime.toMillis()
        // Unlike an inbound RPC, a timer has no flush at the end of its handling: do it ourselves.
        val askedPeers = mutableSetOf<PeerHandler>()
        val pending = pulls.entries.iterator()
        while (pending.hasNext()) {
            val (id, state) = pending.next()
            if (seenMessages.isSeen(id) || now - state.createdAt > staleAfter) {
                pending.remove()
                continue
            }
            state.asked.entries.removeIf { (peer, askedAt) ->
                val brokenPromise = now - askedAt >= broken
                if (brokenPromise) park(peer, now)
                brokenPromise
            }
            if (now >= state.retryAt) {
                state.offers.removeIf { offer -> isParked(offer, now) || offer in state.asked }
                val next = state.offers.firstOrNull()
                if (next != null) {
                    state.offers -= next
                    state.asked[next] = now
                    state.retryAt = now + retry
                    iWant(next, listOf(id))
                    askedPeers += next
                } else {
                    state.retryAt = Long.MAX_VALUE
                }
            }
            if (state.asked.isEmpty() && state.offers.isEmpty()) pending.remove()
        }
        askedPeers.forEach { flushPending(it) }
        pullSweepTask = null
        schedulePullSweep()
    }

    /** Arms the single sweep timer for the earliest thing that can expire, if anything is pending. */
    private fun schedulePullSweep() {
        if (pullSweepTask != null || pulls.isEmpty()) return
        val now = currentTimeSupplier()
        val broken = params.pullBrokenPromiseTimeout.toMillis()
        val next = pulls.values.minOf { state ->
            min(state.retryAt, state.asked.values.minOfOrNull { it + broken } ?: Long.MAX_VALUE)
        }
        val delay = (next - now).coerceIn(0L, params.iWantFollowupTime.toMillis())
        pullSweepTask = executor.schedule(
            {
                try {
                    pullSweep()
                } catch (e: Exception) {
                    pullSweepTask = null
                    onServiceException(null, null, e)
                }
            },
            delay,
            TimeUnit.MILLISECONDS
        )
    }

    private fun park(peer: PeerHandler, now: Long) {
        parkedPeers[peer] = now + params.pullParkDuration.toMillis()
    }

    private fun isParked(peer: PeerHandler, now: Long): Boolean {
        val until = parkedPeers[peer] ?: return false
        if (until > now) return true
        parkedPeers -= peer
        return false
    }

    private fun handleIWant(msg: Rpc.ControlIWant, peer: PeerHandler) {
        val peerScore = score.score(peer.peerId)
        if (peerScore < scoreParams.gossipThreshold) return
        msg.messageIDsList
            .mapNotNull { mCache.getMessageForPeer(peer.peerId, it.toWBytes()) }
            .filter { it.sentCount < params.gossipRetransmission }
            .forEach {
                GossipForwardStats.iwantServed.incrementAndGet()
                submitPublishMessageNoPromise(peer, it.msg)
            }
    }

    private fun handleIDontWant(msg: Rpc.ControlIDontWant, peer: PeerHandler) {
        if (!this.protocol.supportsIDontWant()) return
        val peerScore = score.score(peer.peerId)
        if (peerScore < scoreParams.gossipThreshold) return
        val iDontWantCacheEntry = peerIDontWant.computeIfAbsent(peer) { IDontWantCacheEntry() }
        iDontWantCacheEntry.heartbeatMessageIdsCount += msg.messageIDsCount
        if (iDontWantCacheEntry.heartbeatMessageIdsCount > params.maxIDontWantMessageIds) {
            return
        }
        val timeReceived = currentTimeSupplier()
        val messageIds = msg.messageIDsList.map { it.toWBytes() }
        messageIds.associateWithTo(iDontWantCacheEntry.messageIdsAndTimeReceived) { timeReceived }
        if (params.iDontWantDropsQueued) {
            pendingRpcParts.getQueueOrNull(peer)?.removePublishes(messageIds.toSet())
                ?.let { GossipForwardStats.queuedDropped.addAndGet(it.toLong()) }
        }
    }

    private fun processPrunePeers(peersList: List<Rpc.PeerInfo>) {
        peersList.shuffled(random).take(params.maxPeersAcceptedInPruneMsg)
            .map { PeerId(it.peerID.toByteArray()) to it.signedPeerRecord.toByteArray() }
            .filter { (id, _) -> !isConnected(id) }
            .forEach { (id, record) -> params.connectCallback(id, record) }
    }

    override fun processControl(ctrl: Rpc.ControlMessage, receivedFrom: PeerHandler) {
        ctrl.run {
            (graftList + pruneList + ihaveList + iwantList + idontwantList)
        }.forEach { processControlMessage(it, receivedFrom) }

        if (protocol.supportsExtensions() && ctrl.hasExtensions()) {
            processControlExtensions(ctrl.extensions, receivedFrom)
        }
    }

    private fun processControlExtensions(
        ctrlExtensions: Rpc.ControlExtensions,
        receivedFrom: PeerHandler
    ) {
        logger.trace("Received control extension {}", ctrlExtensions.toString())

        if (gossipExtensionsState.hasReceivedControlExtensionsFrom(receivedFrom.peerId)) {
            logger.trace(
                "Received another control extension message from peer {}",
                receivedFrom.peerId
            )
            notifyRouterMisbehavior(receivedFrom, 10)
            return
        } else {
            gossipExtensionsState.onControlExtensionsMessage(ctrlExtensions, receivedFrom.peerId)
        }
    }

    override fun processExtensions(msg: Rpc.RPC, receivedFrom: PeerHandler) {
        when {
            msg.hasTestExtension() -> {
                if (!gossipExtensionsState.testExtensionsEnabled()) {
                    logger.trace(
                        "Ignoring test extension message from peer {} - test extension disabled",
                        msg
                    )
                    return
                }

                if (!gossipExtensionsState.peerSupportsTestExtensions(receivedFrom.peerId)) {
                    logger.trace(
                        "Ignoring test extension message from peer {} - did peer send ControlExtensions prior?",
                        msg
                    )
                    return
                }

                processTestExtensionMessage(msg.testExtension, receivedFrom)
            }

            msg.hasPartial() -> {
                if (!gossipExtensionsState.partialMessagesEnabled()) {
                    logger.trace(
                        "Ignoring partial messages message from peer {} - partial messages extension disabled",
                        msg
                    )
                    return
                }

                if (!gossipExtensionsState.peerSupportsPartialMessages(receivedFrom.peerId)) {
                    logger.trace(
                        "Ignoring partial messages message from peer {} - did peer send ControlExtensions prior?",
                        msg
                    )
                    return
                }

                processPartialMessageExtension(msg.partial, receivedFrom)
            }
        }
    }

    private fun processTestExtensionMessage(
        testExtensionMessage: Rpc.TestExtension,
        receivedFrom: PeerHandler
    ) {
        logger.trace(
            "Processing test extension message {} from {}",
            testExtensionMessage.toByteArray(),
            receivedFrom.peerId
        )

        val response =
            Rpc.RPC.newBuilder().setTestExtension(Rpc.TestExtension.newBuilder().build()).build()

        send(receivedFrom, response)
    }

    private fun processPartialMessageExtension(
        partialMessagesExtension: Rpc.PartialMessagesExtension,
        receivedFrom: PeerHandler
    ) {
        if (!partialMessagesExtension.hasTopicID() || !partialMessagesExtension.hasGroupID()) {
            logger.debug("Ignoring malformed partial message from {}", receivedFrom.peerId)
            return
        }
        val topic = partialMessagesExtension.topicID
        if (topic !in partialTopicOptions || !peerSupportsPartialMessages(receivedFrom.peerId, topic)) {
            logger.trace("Ignoring partial message for unsupported topic {} from {}", topic, receivedFrom.peerId)
            return
        }

        val key = PartialGroupKey(topic, partialMessagesExtension.groupID.toWBytes())
        val group = partialGroups[key] ?: run {
            if (!canCreatePeerInitiatedGroup(topic, receivedFrom.peerId)) {
                logger.debug("Dropping partial group for {} from {} due to configured limits", topic, receivedFrom.peerId)
                return
            }
            PartialGroupState(peerInitiated = true).also {
                it.originPeers += receivedFrom.peerId
                partialGroups[key] = it
            }
        }
        group.ttlInHeartbeats = PARTIAL_GROUP_TTL_HEARTBEATS
        group.participantPeers += receivedFrom.peerId
        partialMessagesHandler?.onIncomingRpc(
            receivedFrom.peerId,
            group.peerStates.toMap(),
            partialMessagesExtension
        )
    }

    override fun broadcastInbound(msgs: List<PubsubMessage>, receivedFrom: PeerHandler) {
        msgs.forEach { pubMsg ->
            val topics = pubMsg.topics
                .asSequence()

            val peersFromMesh = topics
                .mapNotNull { mesh[it] }
                .flatten()

            val peersFromDirectPeers = topics.flatMap { getDirectPeers(it) }

            peersFromDirectPeers
                .plus(peersFromMesh)
                .distinct()
                .minus(receivedFrom)
                .filterNot {
                    peerDoesNotWantMessage(it, pubMsg.messageId)
                        .also { suppressed -> if (suppressed) GossipForwardStats.suppressedByIDontWant.incrementAndGet() }
                }
                .filterNot { peerRequestsPartial(it.peerId, pubMsg.topics) }
                .forEach {
                    GossipForwardStats.forwards.incrementAndGet()
                    submitPublishMessageNoPromise(it, pubMsg)
                }
            mCache += pubMsg
        }
        flushAllPending()
    }

    override fun broadcastOutbound(msg: PubsubMessage): CompletableFuture<Unit> {
        return broadcastOutboundBatch(listOf(msg))
    }

    override fun broadcastOutboundBatch(msgs: List<PubsubMessage>): CompletableFuture<Unit> {
        val publishFutures = MutableList(msgs.size) { mutableListOf<CompletableFuture<Unit>>() }
        val peersByMessage = List(msgs.size) { mutableListOf<PeerHandler>() }

        msgs.forEachIndexed { messageIndex, msg ->
            msg.topics.forEach { lastPublished[it] = currentTimeSupplier() }

            val floodPublish = msg.size <= params.floodPublishMaxMessageSizeThreshold

            val peers =
                if (floodPublish) {
                    selectPeersForOutboundBroadcastingInFloodPublish(msg)
                } else {
                    selectPeersForOutboundBroadcasting(msg)
                }

            mCache += msg
            if (peers.isNotEmpty()) {
                iDontWant(msg)
                peers
                    .filterNot { peerDoesNotWantMessage(it, msg.messageId) }
                    .filterNot { peerRequestsPartial(it.peerId, msg.topics) }
                    .forEach { peersByMessage[messageIndex] += it }
            }
        }

        // Round-robin over the messages, as go-libp2p-pubsub's RoundRobinMessageIDScheduler: every
        // message's first copy is queued before any message's second, so each peer's queue leads with
        // the messages it is the first target of and every message gets one copy out early
        val peerOrders = peersByMessage.map { it.shuffled(random) }
        val rounds = peerOrders.maxOfOrNull { it.size } ?: 0
        for (round in 0 until rounds) {
            msgs.indices.shuffled(random).forEach { messageIndex ->
                peerOrders[messageIndex].getOrNull(round)?.let { peer ->
                    publishFutures[messageIndex] += submitPublishMessage(peer, msgs[messageIndex])
                }
            }
        }

        if (rounds > 0) flushAllPending()

        return publishFutures.mapIndexed { messageIndex, futures ->
            if (futures.isEmpty()) {
                completedExceptionally(
                    NoPeersForOutboundMessageException("No peers for message topics ${msgs[messageIndex].topics} found")
                )
            } else {
                anyComplete(futures)
            }
        }.thenApplyAll { Unit }
    }

    private fun selectPeersForOutboundBroadcastingInFloodPublish(msg: PubsubMessage): List<PeerHandler> {
        return msg.topics
            .flatMap { getTopicPeers(it) }
            .filter { isDirect(it) || score.score(it.peerId) >= scoreParams.publishThreshold }
    }

    private fun selectPeersForOutboundBroadcasting(msg: PubsubMessage): List<PeerHandler> {
        val fromMesh = msg.topics
            .map { topic ->
                val topicMeshPeers = mesh[topic]
                if (topicMeshPeers != null) {
                    // we are subscribed to the topic
                    if (topicMeshPeers.size < params.D) {
                        // we need extra non-mesh peers for more reliable publishing
                        val nonMeshTopicPeers = getTopicPeers(topic) - topicMeshPeers
                        val (nonMeshTopicPeersAbovePublishThreshold, nonMeshTopicPeersBelowPublishThreshold) =
                            nonMeshTopicPeers.partition { score.score(it.peerId) >= scoreParams.publishThreshold }
                        // this deviates from the original spec but we want at least D peers for publishing
                        // prioritizing mesh peers, then non-mesh peers with acceptable score,
                        // and then underscored non-mesh peers as a last resort
                        listOf(
                            topicMeshPeers,
                            nonMeshTopicPeersAbovePublishThreshold.shuffled(random),
                            nonMeshTopicPeersBelowPublishThreshold.shuffled(random)
                        )
                            .flatten()
                            .take(params.D)
                    } else {
                        topicMeshPeers
                    }
                } else {
                    // we are not subscribed to the topic
                    fanout[topic] ?: getTopicPeers(topic).shuffled(random).take(params.D)
                        .also {
                            if (it.isNotEmpty()) fanout[topic] = it.toMutableSet()
                        }
                }
            }
            .flatten()

        val fromDirectPeers = msg.topics.flatMap { getDirectPeers(it) }

        return fromMesh
            .plus(fromDirectPeers)
            .distinct()
    }

    override fun subscribe(topic: Topic) {
        super.subscribe(topic)
        val fanoutPeers = (fanout[topic] ?: mutableSetOf())
            .filter { score.score(it.peerId) >= 0 && !isDirect(it) }
        val meshPeers = mesh.getOrPut(topic) { mutableSetOf() }
        val otherPeers = (getTopicPeers(topic) - meshPeers - fanoutPeers)
            .filter { score.score(it.peerId) >= 0 && !isDirect(it) }

        if (meshPeers.size < params.D) {
            val addFromFanout = fanoutPeers.shuffled(random)
                .take(params.D - meshPeers.size)
            val addFromOthers = otherPeers.shuffled(random)
                .take(params.D - meshPeers.size - addFromFanout.size)

            (addFromFanout + addFromOthers).forEach {
                graft(it, topic)
            }
            fanout -= topic
            lastPublished -= topic
        }

        activePeers.forEach { sendControlExtensions(it) }
    }

    override fun unsubscribe(topic: Topic) {
        super.unsubscribe(topic)
        mesh[topic]?.copy()?.forEach { prune(it, topic) }
        mesh -= topic
        partialTopicOptions -= topic
        partialPeerTopicOptions -= topic
        partialGroups.entries.removeIf { it.key.topic == topic }
    }

    private fun catchingHeartbeat() {
        try {
            heartbeat()
        } catch (e: Exception) {
            onServiceException(null, null, e)
        }
    }

    private fun heartbeat() {
        heartbeatsCount++
        partialGroups.entries.removeIf { (_, group) ->
            group.ttlInHeartbeats--
            group.ttlInHeartbeats <= 0 || (group.peerInitiated && group.participantPeers.isEmpty())
        }
        iAsked.clear()
        peerIHave.clear()

        val staleIWantTime = this.currentTimeSupplier() - params.iWantFollowupTime.toMillis()
        iWantRequests.entries.removeIf { (key, time) ->
            (time < staleIWantTime)
                .whenTrue { notifyIWantTimeout(key.first, key.second) }
        }

        val staleIDontWantTime = this.currentTimeSupplier() - params.iDontWantTTL.toMillis()
        peerIDontWant.entries.removeIf { (_, cacheEntry) ->
            // reset on heartbeat
            cacheEntry.heartbeatMessageIdsCount = 0
            cacheEntry.messageIdsAndTimeReceived.values.removeIf { timeReceived -> timeReceived < staleIDontWantTime }
            // remove entry for peer if no IDONTWANT message ids are left in the cache
            cacheEntry.messageIdsAndTimeReceived.isEmpty()
        }

        try {
            mesh.entries.forEach { (topic, peers) ->

                // drop underscored peers from mesh
                peers.filter { score.score(it.peerId) < 0 }
                    .forEach { prune(it, topic) }

                if (peers.size < params.DLow) {
                    // need more mesh peers
                    (getTopicPeers(topic) - peers)
                        .filter { score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOff(it, topic) }
                        .shuffled(random)
                        .take(params.D - peers.size)
                        .forEach { graft(it, topic) }
                } else if (peers.size > params.DHigh) {
                    // too many mesh peers
                    val sortedPeers = peers
                        .shuffled(random)
                        .sortedBy { score.score(it.peerId) }
                        .asReversed()

                    val bestDPeers = sortedPeers.take(params.DScore)
                    val restPeers = sortedPeers.drop(params.DScore).shuffled(random)
                    val outboundCount = (bestDPeers + restPeers).take(params.D).count { it.isOutbound() }
                    val outPeers = restPeers
                        .filter { it.isOutbound() }
                        .take(max(0, params.DOut - outboundCount))

                    val toDropPeers = (outPeers + bestDPeers + restPeers).drop(params.D)
                    toDropPeers.forEach { prune(it, topic) }
                }

                // keep outbound peers > DOut
                val outboundCount = peers.count { it.isOutbound() }
                (getTopicPeers(topic) - peers)
                    .filter { it.isOutbound() && score.score(it.peerId) >= 0 && !isDirect(it) && !isBackOff(it, topic) }
                    .shuffled(random)
                    .take(max(0, params.DOut - outboundCount))
                    .forEach { graft(it, topic) }

                // opportunistic grafting
                if (heartbeatsCount % params.opportunisticGraftTicks == 0 && peers.size > 1) {
                    val scoreMedian = peers.map { score.score(it.peerId) }.median()
                    if (scoreMedian < scoreParams.opportunisticGraftThreshold) {
                        (getTopicPeers(topic) - peers)
                            .filter { score.score(it.peerId) > scoreMedian && !isDirect(it) && !isBackOff(it, topic) }
                            .take(params.opportunisticGraftPeers)
                            .forEach { graft(it, topic) }
                    }
                }

                emitGossip(topic, peers)
            }
            fanout.entries.forEach { (topic, peers) ->
                peers.removeIf {
                    it !in getTopicPeers(topic) || score.score(it.peerId) < scoreParams.publishThreshold
                }
                val needMore = params.D - peers.size
                if (needMore > 0) {
                    peers += (getTopicPeers(topic) - peers)
                        .filter { score.score(it.peerId) >= scoreParams.publishThreshold && !isDirect(it) }
                        .shuffled(random)
                        .take(needMore)
                }
                emitGossip(topic, peers)
            }
            lastPublished.entries.removeIf { (topic, lastPub) ->
                (currentTimeSupplier() - lastPub > params.fanoutTTL.toMillis())
                    .whenTrue { fanout.remove(topic) }
            }

            mCache.shift()

            flushAllPending()
        } catch (t: Exception) {
            logger.warn("Exception in gossipsub heartbeat", t)
        }
    }

    private fun emitGossip(topic: Topic, excludePeers: Collection<PeerHandler>) {
        val ids = mCache.getMessageIds(topic)
        val localPartialGroups = partialGroups
            .filterKeys { it.topic == topic }
            .filterValues { !it.peerInitiated }
        if (ids.isEmpty() && localPartialGroups.isEmpty()) return

        val shuffledMessageIds = ids.shuffled(random)
        val peers = (getTopicPeers(topic) - excludePeers)
            .filter { score.score(it.peerId) >= scoreParams.gossipThreshold && !isDirect(it) }

        val selectedPeers = peers.shuffled(random)
            .take(max((params.gossipFactor * peers.size).toInt(), params.DLazy))
        val (partialPeers, fullPeers) = selectedPeers.partition { peerRequestsPartial(it.peerId, topic) }
        if (shuffledMessageIds.isNotEmpty()) {
            fullPeers.forEach { peer ->
                // a message stays in the gossip window for several heartbeats and a peer may be
                // selected on any of them: advertise only what this peer hasn't been told about yet
                val peerMessageIds = shuffledMessageIds
                    .filterNot { params.iHaveOncePerPeer && mCache.wasGossipedTo(peer.peerId, it) }
                    .take(params.maxIHaveLength)
                if (peerMessageIds.isNotEmpty()) {
                    mCache.markGossipedTo(peer.peerId, peerMessageIds)
                    enqueueIhave(peer, peerMessageIds, topic)
                }
            }
        }
        if (partialPeers.isNotEmpty()) {
            localPartialGroups.forEach { (key, group) ->
                partialMessagesHandler?.onEmitGossip(
                    topic,
                    key.groupId.array.copyOf(),
                    partialPeers.map { it.peerId },
                    group.peerStates.toMap()
                )
            }
        }
    }

    private fun graft(peer: PeerHandler, topic: Topic) {
        mesh.getOrPut(topic) { mutableSetOf() }.add(peer)
        enqueueGraft(peer, topic)
        notifyMeshed(peer, topic)
    }

    private fun prune(peer: PeerHandler, topic: Topic) {
        setBackOff(peer, topic)
        enqueuePrune(peer, topic)
        if (mesh[topic]?.remove(peer) == true) {
            notifyPruned(peer, topic)
        }
    }

    private fun peerDoesNotWantMessage(peer: PeerHandler, messageId: MessageId): Boolean {
        return peerIDontWant[peer]?.messageIdsAndTimeReceived?.contains(messageId) == true
    }

    private fun iWant(peer: PeerHandler, messageIds: List<MessageId>) {
        if (messageIds.isEmpty()) return
        messageIds[random.nextInt(messageIds.size)]
            .also { iWantRequests[peer to it] = currentTimeSupplier() }
        enqueueIwant(peer, messageIds)
    }

    private fun iDontWant(msg: PubsubMessage, receivedFrom: PeerHandler? = null) {
        if (!this.protocol.supportsIDontWant()) return
        if (msg.size < params.iDontWantMinMessageSizeThreshold) return
        // we need to send IDONTWANT messages to mesh peers immediately in order for them to have an effect
        msg.topics
            .mapNotNull { mesh[it] }
            .flatten()
            .distinct()
            .minus(setOfNotNull(receivedFrom))
            .filterNot { peer -> peerRequestsPartial(peer.peerId, msg.topics) }
            .forEach { sendIdontwant(it, msg.messageId) }
    }

    private fun enqueuePrune(peer: PeerHandler, topic: Topic) {
        val peerQueue = pendingRpcParts.getQueue(peer)
        if (peer.getPeerProtocol().supportsBackoffAndPX() && this.protocol.supportsBackoffAndPX()) {
            val backoffPeers = (getTopicPeers(topic) - peer)
                .take(params.maxPeersSentInPruneMsg)
                .filter { score.score(it.peerId) >= 0 }
                .map { it.peerId }
            peerQueue.addPrune(topic, params.pruneBackoff.seconds, backoffPeers)
        } else {
            peerQueue.addPrune(topic)
        }
    }

    private fun enqueueGraft(peer: PeerHandler, topic: Topic) =
        pendingRpcParts.getQueue(peer).addGraft(topic)

    private fun enqueueIwant(peer: PeerHandler, messageIds: List<MessageId>) =
        pendingRpcParts.getQueue(peer).addIWants(messageIds)

    private fun enqueueIhave(peer: PeerHandler, messageIds: List<MessageId>, topic: Topic) =
        pendingRpcParts.getQueue(peer).addIHaves(messageIds, topic)

    private fun sendIdontwant(peer: PeerHandler, messageId: MessageId) {
        if (!peer.getPeerProtocol().supportsIDontWant()) {
            return
        }
        val iDontWant = Rpc.RPC.newBuilder().setControl(
            Rpc.ControlMessage.newBuilder().addIdontwant(
                Rpc.ControlIDontWant.newBuilder()
                    .addMessageIDs(messageId.toProtobuf())
            )
        ).build()
        send(peer, iDontWant, streamLanes?.controlLane ?: MAIN_LANE)
    }

    private fun sendControlExtensions(peer: PeerHandler) {
        if (!this.protocol.supportsExtensions()) {
            logger.trace(
                "Protocol does not support extensions. Won't send control extensions message."
            )
            return
        }

        if (gossipExtensionsState.hasSentControlExtensionsTo(peer.peerId)) {
            logger.trace(
                "Already sent control extensions msg to peer {}. Won't send another one.",
                peer.peerId
            )
            return
        }

        logger.trace("Sending control extensions message to peer {}", peer.peerId)

        pendingRpcParts.getQueue(peer)
            .addControlExtensions(gossipExtensionsState.localExtensionSupport)
        gossipExtensionsState.registerControlExtensionMessageSentToPeers(peer.peerId)
    }

    data class AcceptRequestsWhitelistEntry(val whitelistedTill: Long, val messagesAccepted: Int = 0) {
        fun incrementMessageCount() = AcceptRequestsWhitelistEntry(whitelistedTill, messagesAccepted + 1)
    }

    data class IDontWantCacheEntry(
        var heartbeatMessageIdsCount: Int = 0,
        val messageIdsAndTimeReceived: MutableMap<MessageId, Long> = mutableMapOf()
    )

    private companion object {
        const val PARTIAL_GROUP_TTL_HEARTBEATS = 5
        const val MAX_PEER_INITIATED_GROUPS_PER_TOPIC = 255
        const val MAX_PEER_INITIATED_GROUPS_PER_TOPIC_PER_PEER = 8
    }
}
