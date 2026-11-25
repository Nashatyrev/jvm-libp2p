package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes

/**
 * What a [Waggle] instance reports to the application. Events are delivered on the
 * Waggle event thread, in order; a listener may call back into [Waggle] directly.
 */
sealed class WaggleEvent {

    /**
     * A peer sent data on a topic the local node is subscribed to, and it may be of
     * use: either the local node holds nothing of the object yet, or the peer holds
     * something the local node lacks.
     *
     * The application validates [pieces], integrates them, and publishes its updated
     * [Shard] with [Waggle.publish], which is what forwards them further.
     */
    class Received(
        val topic: WBytes,
        val peerId: PeerId,
        val objectId: WBytes,
        val metadata: ByteArray?,
        val pieces: ByteArray?
    ) : WaggleEvent() {
        override fun toString() =
            "Received(topic=$topic, peer=$peerId, object=$objectId, " +
                "metadata=${metadata?.size}B, pieces=${pieces?.size}B)"
    }

    /** A peer subscribed to a topic on one of its connections. */
    data class Subscribed(val peerId: PeerId, val topic: WBytes) : WaggleEvent()

    /** A peer's subscription stream for a topic was closed. */
    data class Unsubscribed(val peerId: PeerId, val topic: WBytes) : WaggleEvent()

    /**
     * Data failed to reconcile against what Waggle tracks for a peer. The data may
     * come from the peer or from the local node's own shard, so this is not
     * necessarily misbehaviour: the application decides how to treat the peer.
     */
    data class InvalidData(
        val peerId: PeerId,
        val topic: WBytes,
        val objectId: WBytes,
        val reason: InvalidShardDataException
    ) : WaggleEvent()

    /** A message to a peer was dropped because its connection's send queue is full. */
    data class FullQueue(val peerId: PeerId) : WaggleEvent()
}

/**
 * Traffic counters of a [Waggle] instance.
 *
 * @param messagesSent [waggle.pb.Waggle.ObjectPieces] messages queued for sending
 * @param piecesBytesSent bytes of `pieces` in them
 * @param messagesReceived messages received, useful or not
 * @param piecesBytesReceived bytes of `pieces` in them, duplicates included
 * @param messagesDropped messages not sent because a connection's queue was full
 */
data class WaggleStats(
    val messagesSent: Long,
    val piecesBytesSent: Long,
    val messagesReceived: Long,
    val piecesBytesReceived: Long,
    val messagesDropped: Long
)
