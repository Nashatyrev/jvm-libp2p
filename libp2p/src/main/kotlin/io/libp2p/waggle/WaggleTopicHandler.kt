package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import java.util.concurrent.ScheduledFuture

/** One message on a Waggle topic stream, as it is on the wire. */
class WaggleMessage(
    val objectId: ByteArray,
    val metadata: ByteArray? = null,
    val pieces: ByteArray? = null
) {
    /** The bytes of the message fields, not counting the protobuf framing. */
    val size get() = objectId.size + (metadata?.size ?: 0) + (pieces?.size ?: 0)

    override fun toString() = "WaggleMessage(object=${objectId.size}B, metadata=${metadata?.size}B, pieces=${pieces?.size}B)"
}

/**
 * The application side of a topic subscribed with [Waggle.subscribe] in application-driven
 * mode, as in the `dknopik/waggle` Rust implementation: Waggle only manages the subscription
 * streams, hands over every message received on the topic, and sends the messages the
 * application queues for a peer. It keeps no object state and forwards nothing itself.
 *
 * All callbacks run on the Waggle event thread, where the application may call back into
 * the [WaggleTopicChannel] directly.
 */
interface WaggleTopicHandler {

    /** [peerId] subscribed to the topic: messages can be sent to it from now on. */
    fun onPeerSubscribed(peerId: PeerId) {}

    /** [peerId]'s subscription to the topic ended: nothing can be sent to it anymore. */
    fun onPeerUnsubscribed(peerId: PeerId) {}

    /** The local node's subscription stream to [peerId] is open: it can receive from it. */
    fun onReceiveStreamOpened(peerId: PeerId) {}

    /** The local node's subscription stream to [peerId] closed: no more messages arrive from it. */
    fun onReceiveStreamClosed(peerId: PeerId) {}

    /** [peerId] sent [message] on the topic. */
    fun onMessage(peerId: PeerId, message: WaggleMessage)
}

/** Runs tasks on an event loop, with its clock. */
interface WaggleScheduler {

    /** Monotonic time in nanoseconds. */
    fun nanoTime(): Long

    /** Runs [task] on the event loop once [delayNanos] passed. */
    fun schedule(delayNanos: Long, task: () -> Unit): ScheduledFuture<*>

    /** Runs [task] on the event loop after the tasks already queued. */
    fun execute(task: () -> Unit)
}

/**
 * What the application can do on a topic subscribed in application-driven mode. To be used
 * from the Waggle event thread only, as the [WaggleTopicHandler] callbacks and the tasks of
 * [scheduler] are.
 */
interface WaggleTopicChannel {

    val topic: WBytes

    /** The event loop the topic's callbacks run on. */
    val scheduler: WaggleScheduler

    /**
     * Queues [message] for [peerId].
     *
     * @return `false` when the peer is not subscribed or its connection's send queue is full
     */
    fun send(peerId: PeerId, message: WaggleMessage): Boolean

    /** The number of messages queued for [peerId] and not yet written out. */
    fun queued(peerId: PeerId): Int

    /** The peers subscribed to the topic, that is the ones messages can be sent to. */
    fun subscribedPeers(): List<PeerId>

    /** Unsubscribes from the topic: its streams close and the handler gets no more calls. */
    fun unsubscribe()
}
