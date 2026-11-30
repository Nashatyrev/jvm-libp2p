package io.libp2p.waggle

import com.google.protobuf.CodedOutputStream
import com.google.protobuf.MessageLite
import io.libp2p.core.Connection
import io.libp2p.core.ConnectionHandler
import io.libp2p.core.P2PChannel
import io.libp2p.core.PeerId
import io.libp2p.core.Stream
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolDescriptor
import io.libp2p.core.multistream.ProtocolId
import io.libp2p.etc.types.WBytes
import io.libp2p.etc.types.toProtobuf
import io.libp2p.etc.types.toWBytes
import io.libp2p.etc.util.netty.mux.RemoteWriteClosed
import io.libp2p.etc.util.netty.protobuf.LimitedProtobufVarint32FrameDecoder
import io.libp2p.transport.quic.QuicStream
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator
import io.netty.buffer.CompositeByteBuf
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.handler.codec.protobuf.ProtobufDecoder
import org.slf4j.LoggerFactory
import waggle.pb.Waggle.ObjectPieces
import waggle.pb.Waggle.TopicSubscription
import java.util.Random
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private val logger = LoggerFactory.getLogger(Waggle::class.java)

/**
 * Why [Waggle.publish] sent nothing.
 */
sealed class WagglePublishException(message: String) : Exception(message) {

    /** No connected peer is subscribed to the topic. The object was not cached. */
    class NoPeersSubscribed(val topic: WBytes) :
        WagglePublishException("No peers subscribed to topic $topic")

    /**
     * Nothing was queued on any of the peers tried: their send queues were full, or
     * they were not missing anything.
     */
    class NotSent(val full: List<PeerId>, val nothingToSend: List<PeerId>) :
        WagglePublishException("Not sent: ${full.size} peers with a full queue, ${nothingToSend.size} with nothing to send")
}

/**
 * Waggle: a pubsub protocol for disseminating objects that peers reconstruct
 * incrementally from pieces (draft spec: libp2p/specs#732, Rust reference:
 * sigp/waggle).
 *
 * Register it with the host as a protocol; it also handles new connections:
 * ```
 * val waggle = Waggle()
 * host { protocols { +waggle } }
 * waggle.addEventListener { event -> ... }
 * waggle.subscribe("topic")
 * waggle.publish("topic", shard)
 * ```
 *
 * The local node subscribes to a topic by opening a `/waggle/1.0` stream per
 * connection and writing a [TopicSubscription]; the peer then writes [ObjectPieces]
 * for that topic on it. So data on a stream flows only from the side that accepted
 * it, and two peers subscribed to the same topic hold one stream in each direction.
 *
 * Dissemination is driven by the application: on [WaggleEvent.Received] it
 * integrates the data and publishes its updated [Shard], which sends the pieces each
 * of [WaggleTopicConfig.publishFanout] random subscribed peers is missing. Waggle
 * itself answers the sender with what the sender is missing, and advertises its
 * metadata to [WaggleTopicConfig.gossipFanout] other subscribed peers.
 *
 * All state is confined to a single event thread. Public methods may be called
 * from any thread; called from a [WaggleEvent] listener they run immediately.
 */
class Waggle @JvmOverloads constructor(
    val config: WaggleConfig = WaggleConfig(),
    private val executor: ScheduledExecutorService = defaultExecutor(),
    private val random: Random = Random(),
    currentTimeMillis: () -> Long = System::currentTimeMillis,
    /** The monotonic clock of [scheduler], in nanoseconds; a simulator passes its own. */
    private val nanoTime: () -> Long = System::nanoTime
) : ProtocolBinding<Unit>, ConnectionHandler {

    override val protocolDescriptor = ProtocolDescriptor(PROTOCOL_ID)

    private val state = WaggleState(config.maxCachedObjects, config.objectLifetime.toMillis(), currentTimeMillis)
    private val listeners = CopyOnWriteArrayList<(WaggleEvent) -> Unit>()
    private val pendingEvents = ArrayDeque<WaggleEvent>()
    private val inEventThread = ThreadLocal.withInitial { false }
    private var drainingEvents = false

    private val connectionIds = AtomicLong()
    private val connections = mutableMapOf<Connection, PeerConnection>()
    private val subscribedTopics = mutableSetOf<WBytes>()
    private val topicHandlers = mutableMapOf<WBytes, WaggleTopicHandler>()

    private val messagesSent = AtomicLong()
    private val piecesBytesSent = AtomicLong()
    private val messagesReceived = AtomicLong()
    private val piecesBytesReceived = AtomicLong()
    private val messagesDropped = AtomicLong()

    /** One connection to a peer, and the Waggle streams on it. */
    private inner class PeerConnection(val connection: Connection) {
        val id = ConnectionId(connectionIds.incrementAndGet())
        val peerId: PeerId = connection.secureSession().remoteId

        /** Messages handed to the stream but not yet written out. */
        val queued = AtomicInteger()

        /** Streams the peer opened to subscribe, by topic: the local node sends on these. */
        val sendStreams = mutableMapOf<WBytes, SendStream>()

        /** Streams the local node opened to subscribe, by topic: it receives on these. */
        val receiveStreams = mutableMapOf<WBytes, Stream>()

        /** Topics with a subscription stream being opened. */
        val openingStreams = mutableSetOf<WBytes>()

        var closed = false
    }

    init {
        val sweepPeriod = (config.objectLifetime.toMillis() / 10).coerceIn(MIN_SWEEP_PERIOD_MS, MAX_SWEEP_PERIOD_MS)
        executor.scheduleWithFixedDelay(
            { onEventThread { state.expire() } },
            sweepPeriod,
            sweepPeriod,
            TimeUnit.MILLISECONDS
        )
    }

    fun addEventListener(listener: (WaggleEvent) -> Unit) {
        listeners += listener
    }

    fun removeEventListener(listener: (WaggleEvent) -> Unit) {
        listeners -= listener
    }

    /**
     * Subscribes to [topic] on every current and future connection.
     *
     * @return `false` when already subscribed
     */
    fun subscribe(topic: WBytes): CompletableFuture<Boolean> = onEventThread {
        if (!subscribedTopics.add(topic)) return@onEventThread false
        connections.values.forEach { openReceiveStream(it, topic) }
        true
    }

    fun subscribe(topic: String) = subscribe(topicOf(topic))

    /**
     * Subscribes to [topic] in application-driven mode: every message received on it goes to
     * [handler] as it is, and the application sends through the returned channel. Waggle keeps
     * no object state for the topic and sends nothing on it by itself; see
     * [WaggleTopicHandler]. The peers already subscribed to the topic are reported to
     * [handler] right away.
     *
     * @return `null` when already subscribed
     */
    fun subscribe(topic: WBytes, handler: WaggleTopicHandler): CompletableFuture<WaggleTopicChannel?> = onEventThread {
        if (!subscribedTopics.add(topic)) return@onEventThread null
        topicHandlers[topic] = handler
        connections.values.map { it.peerId }.distinct()
            .filter { peerSubscribed(it, topic) }
            .forEach { peerId -> notify(handler) { onPeerSubscribed(peerId) } }
        connections.values.forEach { openReceiveStream(it, topic) }
        TopicChannel(topic)
    }

    fun subscribe(topic: String, handler: WaggleTopicHandler) = subscribe(topicOf(topic), handler)

    /** The scheduler of the Waggle event thread. */
    val scheduler: WaggleScheduler = object : WaggleScheduler {
        override fun nanoTime() = this@Waggle.nanoTime()
        override fun schedule(delayNanos: Long, task: () -> Unit): ScheduledFuture<*> =
            executor.schedule({ onEventThread(task) }, delayNanos, TimeUnit.NANOSECONDS)
        override fun execute(task: () -> Unit) {
            executor.execute { onEventThread(task) }
        }
    }

    private inner class TopicChannel(override val topic: WBytes) : WaggleTopicChannel {
        override val scheduler get() = this@Waggle.scheduler

        override fun send(peerId: PeerId, message: WaggleMessage): Boolean {
            val peer = connections.values.filter { it.peerId == peerId && topic in it.sendStreams }
                .maxByOrNull { it.id.value } ?: return false
            val pieces = ObjectPieces.newBuilder().setObjectID(message.objectId.toProtobuf()).also { b ->
                message.metadata?.let { b.setPiecesMetadata(it.toProtobuf()) }
                message.pieces?.let { b.setPieces(it.toProtobuf()) }
            }.build()
            return send(peer, topic, pieces) == SendResult.SENT
        }

        override fun queued(peerId: PeerId) =
            connections.values.filter { it.peerId == peerId }.sumOf { it.queued.get() }

        override fun subscribedPeers() =
            connections.values.filter { topic in it.sendStreams }.map { it.peerId }.distinct()

        override fun unsubscribe() {
            onEventThread { if (topicHandlers.containsKey(topic)) unsubscribe(topic) }
        }
    }

    private fun peerSubscribed(peerId: PeerId, topic: WBytes) =
        connections.values.any { it.peerId == peerId && topic in it.sendStreams }

    private fun peerPublishing(peerId: PeerId, topic: WBytes) =
        connections.values.any { it.peerId == peerId && topic in it.receiveStreams }

    private fun notify(handler: WaggleTopicHandler, call: WaggleTopicHandler.() -> Unit) {
        try {
            handler.call()
        } catch (e: Exception) {
            logger.warn("Waggle topic handler failed", e)
        }
    }

    private fun notifyTopic(topic: WBytes, call: WaggleTopicHandler.() -> Unit) {
        topicHandlers[topic]?.let { notify(it, call) }
    }

    /**
     * Unsubscribes from [topic], closing its subscription streams and dropping
     * everything cached and tracked for it.
     *
     * @return `false` when not subscribed
     */
    fun unsubscribe(topic: WBytes): CompletableFuture<Boolean> = onEventThread {
        if (!subscribedTopics.remove(topic)) return@onEventThread false
        topicHandlers.remove(topic)
        connections.values.forEach { conn -> conn.receiveStreams.remove(topic)?.closeWrite() }
        state.removeTopic(topic)
        true
    }

    fun unsubscribe(topic: String) = unsubscribe(topicOf(topic))

    /**
     * Publishes the local node's latest view of an object. When [shard] adds to what
     * was published before, sends each of up to [WaggleTopicConfig.publishFanout]
     * random subscribed peers what it is missing, and keeps [shard] to reconcile with
     * peers later. A shard that adds nothing is not sent anywhere.
     *
     * The local node need not be subscribed to [topic]. Completes once the data is
     * queued for sending, not when it is delivered; fails with
     * [WagglePublishException] when nothing was queued, and with
     * [InvalidShardDataException] when the previously published shard of the object
     * cannot read the metadata of [shard].
     */
    fun publish(topic: WBytes, shard: Shard): CompletableFuture<Unit> = onEventThread {
        doPublish(topic, shard)
    }

    fun publish(topic: String, shard: Shard) = publish(topicOf(topic), shard)

    /** Traffic counters since this instance was created. */
    fun stats() = WaggleStats(
        messagesSent.get(),
        piecesBytesSent.get(),
        messagesReceived.get(),
        piecesBytesReceived.get(),
        messagesDropped.get()
    )

    /** The topics the local node is subscribed to. */
    fun getSubscribedTopics(): CompletableFuture<Set<WBytes>> = onEventThread { subscribedTopics.toSet() }

    /** The peers subscribed to [topic], that is the ones the local node can publish to. */
    fun getSubscribedPeers(topic: WBytes): CompletableFuture<List<PeerId>> = onEventThread {
        connections.values.filter { topic in it.sendStreams }.map { it.peerId }.distinct()
    }

    /** The peers the local node receives [topic] from. */
    fun getPublishingPeers(topic: WBytes): CompletableFuture<List<PeerId>> = onEventThread {
        connections.values.filter { topic in it.receiveStreams }.map { it.peerId }.distinct()
    }

    // ---------------------------------------------------------------- libp2p hooks

    override fun handleConnection(conn: Connection) {
        onEventThread { peerConnection(conn) }
    }

    override fun initChannel(ch: P2PChannel, selectedProtocol: ProtocolId): CompletableFuture<out Unit> {
        val stream = ch as Stream
        // Locally opened streams are set up by their own binding (see openReceiveStream)
        check(!stream.isInitiator) { "Waggle streams are opened with a topic-bound binding" }
        initStreamCodec(stream, TopicSubscription.getDefaultInstance())
        stream.pushHandler(SendStreamHandler(stream))
        return CompletableFuture.completedFuture(Unit)
    }

    /**
     * Inbound messages are decoded by the pipeline. Outbound ones are framed by Waggle itself
     * (see [frame]), so that the messages queued for a stream in one event-thread task can be
     * written at once: a QUIC stream sends every write out right away, in packets of its own.
     */
    private fun initStreamCodec(stream: Stream, inboundPrototype: MessageLite) {
        stream.pushHandler(LimitedProtobufVarint32FrameDecoder(config.maxProtobufSize))
        stream.pushHandler(ProtobufDecoder(inboundPrototype))
    }

    // ---------------------------------------------------------------- connections

    private fun peerConnection(conn: Connection): PeerConnection? {
        connections[conn]?.let { return it }
        if (conn.closeFuture().isDone) return null
        val peer = PeerConnection(conn)
        connections[conn] = peer
        conn.closeFuture().thenRun { onEventThread { onConnectionClosed(peer) } }
        subscribedTopics.forEach { openReceiveStream(peer, it) }
        return peer
    }

    private fun onConnectionClosed(peer: PeerConnection) {
        if (peer.closed) return
        peer.closed = true
        connections.remove(peer.connection)
        state.connectionClosed(peer.id)
        peer.sendStreams.keys.forEach { emit(WaggleEvent.Unsubscribed(peer.peerId, it)) }
        val sendTopics = peer.sendStreams.keys.toList()
        val receiveTopics = peer.receiveStreams.keys.toList()
        peer.sendStreams.clear()
        peer.receiveStreams.clear()
        sendTopics.filter { !peerSubscribed(peer.peerId, it) }.forEach { notifyTopic(it) { onPeerUnsubscribed(peer.peerId) } }
        receiveTopics.filter { !peerPublishing(peer.peerId, it) }.forEach { notifyTopic(it) { onReceiveStreamClosed(peer.peerId) } }
    }

    // ---------------------------------------------------------------- receive streams

    /** Subscribes to [topic] on [peer] by opening a stream to it, unless one is open or opening. */
    private fun openReceiveStream(peer: PeerConnection, topic: WBytes) {
        if (topic in peer.receiveStreams || !peer.openingStreams.add(topic)) return
        val binding = object : ProtocolBinding<Unit> {
            override val protocolDescriptor = ProtocolDescriptor(PROTOCOL_ID)
            override fun initChannel(ch: P2PChannel, selectedProtocol: ProtocolId): CompletableFuture<out Unit> {
                val stream = ch as Stream
                initStreamCodec(stream, ObjectPieces.getDefaultInstance())
                stream.pushHandler(ReceiveStreamHandler(stream, peer, topic))
                return CompletableFuture.completedFuture(Unit)
            }
        }
        peer.connection.muxerSession().createStream(binding).controller.whenComplete { _, err ->
            if (err != null) {
                onEventThread { peer.openingStreams.remove(topic) }
                logger.debug("Could not subscribe to {} on {}: {}", topic, peer.peerId, err.toString())
            }
        }
    }

    private fun onReceiveStreamOpen(peer: PeerConnection, topic: WBytes, stream: Stream) {
        peer.openingStreams.remove(topic)
        // Unsubscribed while it was opening, or the connection is gone
        if (peer.closed || topic !in subscribedTopics || topic in peer.receiveStreams) {
            stream.closeWrite()
            return
        }
        val first = !peerPublishing(peer.peerId, topic)
        peer.receiveStreams[topic] = stream
        if (first) notifyTopic(topic) { onReceiveStreamOpened(peer.peerId) }
    }

    private fun onReceiveStreamClosed(peer: PeerConnection, topic: WBytes, stream: Stream) {
        if (peer.receiveStreams[topic] !== stream) return
        peer.receiveStreams.remove(topic)
        if (!peerPublishing(peer.peerId, topic)) notifyTopic(topic) { onReceiveStreamClosed(peer.peerId) }
    }

    private inner class ReceiveStreamHandler(
        private val stream: Stream,
        private val peer: PeerConnection,
        private val topic: WBytes
    ) : ChannelInboundHandlerAdapter() {

        // Fired once negotiation is over and its handlers are gone from the pipeline:
        // writing from initChannel would go through the multistream framing too
        override fun channelActive(ctx: ChannelHandlerContext) {
            ctx.writeAndFlush(frame(ctx.alloc(), TopicSubscription.newBuilder().setTopicID(topic.toProtobuf()).build()))
            onEventThread { onReceiveStreamOpen(peer, topic, stream) }
            super.channelActive(ctx)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            msg as ObjectPieces
            messagesReceived.incrementAndGet()
            piecesBytesReceived.addAndGet(msg.pieces.size().toLong())
            val received = ReceivedPieces(
                topic,
                msg.objectID.toByteArray().toWBytes(),
                if (msg.hasPiecesMetadata()) msg.piecesMetadata.toByteArray() else null,
                if (msg.hasPieces()) msg.pieces.toByteArray() else null
            )
            onEventThread { onReceived(peer, received) }
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            // The peer stopped sending: close our side too
            if (evt == RemoteWriteClosed) stream.close()
            super.userEventTriggered(ctx, evt)
        }

        override fun channelUnregistered(ctx: ChannelHandlerContext) {
            onEventThread { onReceiveStreamClosed(peer, topic, stream) }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            logger.debug("Closing {} stream from {}: {}", topic, peer.peerId, cause.toString())
            stream.close()
        }
    }

    // ---------------------------------------------------------------- send streams

    /** A stream on which a peer subscribed to a topic; the local node sends on it. */
    private inner class SendStream(val stream: Stream, val ctx: ChannelHandlerContext, val peer: PeerConnection) {
        /** Framed messages queued in the current event-thread task, written out at its end. */
        var pending: CompositeByteBuf? = null
        var pendingCount = 0

        fun queue(message: ByteBuf) {
            val buf = pending ?: ctx.alloc().compositeBuffer(Int.MAX_VALUE).also { pending = it }
            buf.addComponent(true, message)
            pendingCount++
        }

        fun flush() {
            val buf = pending ?: return
            val count = pendingCount
            pending = null
            pendingCount = 0
            ctx.writeAndFlush(buf).addListener { peer.queued.addAndGet(-count) }
        }
    }

    private inner class SendStreamHandler(private val stream: Stream) : ChannelInboundHandlerAdapter() {
        private var ctx: ChannelHandlerContext? = null

        @Volatile private var topic: WBytes? = null

        override fun handlerAdded(ctx: ChannelHandlerContext) {
            this.ctx = ctx
            executor.schedule({
                if (topic == null) {
                    logger.debug("No subscription on a stream from {} in time", stream.remotePeerId())
                    stream.close()
                }
            }, SUBSCRIPTION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (topic != null) {
                logger.debug("Unexpected message on a subscription stream from {}", stream.remotePeerId())
                stream.close()
                return
            }
            val subscribedTopic = (msg as TopicSubscription).topicID.toByteArray().toWBytes()
            topic = subscribedTopic
            onEventThread { onRemoteSubscribed(stream, subscribedTopic, ctx) }
        }

        override fun userEventTriggered(ctx: ChannelHandlerContext, evt: Any) {
            // The peer unsubscribed
            if (evt == RemoteWriteClosed) stream.close()
            super.userEventTriggered(ctx, evt)
        }

        override fun channelUnregistered(ctx: ChannelHandlerContext) {
            topic?.let { t -> onEventThread { onRemoteUnsubscribed(stream, t) } }
        }

        override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
            logger.debug("Closing subscription stream from {}: {}", stream.remotePeerId(), cause.toString())
            stream.close()
        }
    }

    private fun onRemoteSubscribed(stream: Stream, topic: WBytes, ctx: ChannelHandlerContext) {
        val peer = peerConnection(stream.connection)
        val refusal = when {
            peer == null || stream.closeFuture().isDone -> "stream closed"
            config.topicWhitelist?.contains(topic) == false -> "topic not whitelisted"
            topic !in peer.sendStreams && peer.sendStreams.size >= config.maxTopicSubscriptions -> "too many subscriptions"
            else -> null
        }
        if (refusal != null) {
            logger.debug("Refusing subscription of {} to {}: {}", stream.remotePeerId(), topic, refusal)
            stream.close()
            return
        }
        peer!!
        config.topicConfig(topic).let { topicConfig ->
            topicConfig.sendUrgency?.let { (stream as? QuicStream)?.setPriority(it, topicConfig.sendIncremental) }
        }
        // A peer that resubscribes before its old stream closed replaces it
        val first = !peerSubscribed(peer.peerId, topic)
        val replaced = peer.sendStreams.put(topic, SendStream(stream, ctx, peer))
        if (replaced != null) {
            replaced.stream.close()
        } else {
            emit(WaggleEvent.Subscribed(peer.peerId, topic))
        }
        if (first) notifyTopic(topic) { onPeerSubscribed(peer.peerId) }
    }

    private fun onRemoteUnsubscribed(stream: Stream, topic: WBytes) {
        val peer = connections[stream.connection] ?: return
        if (peer.sendStreams[topic]?.stream !== stream) return
        peer.sendStreams.remove(topic)
        emit(WaggleEvent.Unsubscribed(peer.peerId, topic))
        if (!peerSubscribed(peer.peerId, topic)) notifyTopic(topic) { onPeerUnsubscribed(peer.peerId) }
    }

    private enum class SendResult { SENT, FULL, NOT_SUBSCRIBED }

    private fun send(peer: PeerConnection, topic: WBytes, message: ObjectPieces): SendResult {
        val sendStream = peer.sendStreams[topic] ?: return SendResult.NOT_SUBSCRIBED
        if (peer.queued.incrementAndGet() > config.maxConnectionQueueLimit) {
            peer.queued.decrementAndGet()
            messagesDropped.incrementAndGet()
            return SendResult.FULL
        }
        messagesSent.incrementAndGet()
        piecesBytesSent.addAndGet(message.pieces.size().toLong())
        // Flushed once the event-thread task is done, so that the messages queued for a stream in one
        // go leave together: a flush per message would send each small one in a packet of its own
        sendStream.queue(frame(sendStream.ctx.alloc(), message))
        unflushed += sendStream
        return SendResult.SENT
    }

    private fun objectPieces(objectId: WBytes, metadata: ByteArray?, pieces: ByteArray?): ObjectPieces =
        ObjectPieces.newBuilder().setObjectID(objectId.toProtobuf()).also { b ->
            metadata?.let { b.setPiecesMetadata(it.toProtobuf()) }
            pieces?.let { b.setPieces(it.toProtobuf()) }
        }.build()

    // ---------------------------------------------------------------- dissemination

    private fun doPublish(topic: WBytes, shard: Shard) {
        val eligible = connections.values.filter { topic in it.sendStreams }.shuffled(random)
        if (eligible.isEmpty()) throw WagglePublishException.NoPeersSubscribed(topic)
        // Nothing new: nothing to send
        if (!state.store(topic, shard)) return

        val objectId = shard.objectId
        val fanout = config.topicConfig(topic).publishFanout
        val full = mutableListOf<PeerId>()
        val nothingToSend = mutableListOf<PeerId>()
        var published = 0
        for (peer in eligible) {
            if (published >= fanout) break
            val action = try {
                state.reconcile(topic, peer.id, peer.peerId, objectId)
            } catch (e: InvalidShardDataException) {
                emit(WaggleEvent.InvalidData(peer.peerId, topic, objectId, e))
                continue
            }
            if (action == null) {
                nothingToSend += peer.peerId
                continue
            }
            when (send(peer, topic, objectPieces(objectId, action.metadata, action.pieces))) {
                SendResult.SENT -> published++
                SendResult.FULL -> full += peer.peerId
                SendResult.NOT_SUBSCRIBED -> {}
            }
        }
        if (published == 0) throw WagglePublishException.NotSent(full, nothingToSend)
    }

    private fun onReceived(peer: PeerConnection, received: ReceivedPieces) {
        if (received.topic !in subscribedTopics || peer.closed) return
        topicHandlers[received.topic]?.let { handler ->
            val message = WaggleMessage(received.objectId.array, received.metadata, received.pieces)
            notify(handler) { onMessage(peer.peerId, message) }
            return
        }
        val outcome = try {
            state.received(peer.id, peer.peerId, received)
        } catch (e: InvalidShardDataException) {
            emit(WaggleEvent.InvalidData(peer.peerId, received.topic, received.objectId, e))
            return
        } ?: return

        if (outcome.emit) {
            emit(WaggleEvent.Received(received.topic, peer.peerId, received.objectId, received.metadata, received.pieces))
        }
        // Answer the sender with what it is missing
        if (outcome.replyPieces != null) {
            val reply = objectPieces(received.objectId, outcome.replyMetadata, outcome.replyPieces)
            if (send(peer, received.topic, reply) == SendResult.FULL) emit(WaggleEvent.FullQueue(peer.peerId))
        }
        // Advertise the local metadata to other subscribed peers that have not seen it
        val fanout = config.topicConfig(received.topic).gossipFanout
        var advertised = 0
        val others = connections.values.filter { it !== peer && received.topic in it.sendStreams }.shuffled(random)
        for (other in others) {
            if (advertised >= fanout) break
            val metadata = state.advertise(received.topic, other.id, received.objectId) ?: continue
            when (send(other, received.topic, objectPieces(received.objectId, metadata, null))) {
                SendResult.SENT -> advertised++
                SendResult.FULL -> emit(WaggleEvent.FullQueue(other.peerId))
                SendResult.NOT_SUBSCRIBED -> {}
            }
        }
    }

    // ---------------------------------------------------------------- event thread

    private fun emit(event: WaggleEvent) {
        pendingEvents += event
    }

    private fun drainEvents() {
        if (drainingEvents) return
        drainingEvents = true
        try {
            while (pendingEvents.isNotEmpty()) {
                val event = pendingEvents.removeFirst()
                listeners.forEach {
                    try {
                        it(event)
                    } catch (e: Exception) {
                        logger.warn("Waggle event listener failed on {}", event, e)
                    }
                }
            }
        } finally {
            drainingEvents = false
        }
    }

    private fun <T> onEventThread(task: () -> T): CompletableFuture<T> {
        if (inEventThread.get()) return runTask(task)
        val result = CompletableFuture<T>()
        executor.execute {
            inEventThread.set(true)
            try {
                runTask(task).forwardTo(result)
            } finally {
                inEventThread.set(false)
            }
        }
        return result
    }

    /** Streams written to in the current event-thread task, flushed at its end. */
    private val unflushed = LinkedHashSet<SendStream>()

    private fun flushWrites() {
        if (unflushed.isEmpty()) return
        val streams = unflushed.toList()
        unflushed.clear()
        streams.forEach { it.flush() }
    }

    /** [message] with its varint length prefix, as the peer's frame decoder reads it. */
    private fun frame(alloc: ByteBufAllocator, message: MessageLite): ByteBuf {
        val size = message.serializedSize
        val bytes = ByteArray(CodedOutputStream.computeUInt32SizeNoTag(size) + size)
        CodedOutputStream.newInstance(bytes).also {
            it.writeUInt32NoTag(size)
            message.writeTo(it)
            it.checkNoSpaceLeft()
        }
        return alloc.buffer(bytes.size).writeBytes(bytes)
    }

    private fun <T> runTask(task: () -> T): CompletableFuture<T> {
        val result = try {
            CompletableFuture.completedFuture(task())
        } catch (e: WagglePublishException) {
            CompletableFuture.failedFuture(e)
        } catch (e: InvalidShardDataException) {
            CompletableFuture.failedFuture(e)
        } catch (e: Exception) {
            logger.warn("Waggle task failed", e)
            CompletableFuture.failedFuture(e)
        }
        drainEvents()
        flushWrites()
        return result
    }

    private fun <T> CompletableFuture<T>.forwardTo(target: CompletableFuture<T>) {
        whenComplete { v, e -> if (e != null) target.completeExceptionally(e) else target.complete(v) }
    }

    companion object {
        const val PROTOCOL_ID: ProtocolId = "/waggle/1.0"

        private const val SUBSCRIPTION_TIMEOUT_MS = 10_000L
        private const val MIN_SWEEP_PERIOD_MS = 10L
        private const val MAX_SWEEP_PERIOD_MS = 5_000L

        fun topicOf(topic: String): WBytes = topic.toByteArray(Charsets.UTF_8).toWBytes()

        private fun defaultExecutor(): ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "waggle-event-thread").also { it.isDaemon = true } }
    }
}
