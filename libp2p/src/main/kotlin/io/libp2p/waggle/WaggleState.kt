package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes

/** Identifies one connection to a peer; a peer may have several. */
internal data class ConnectionId(val value: Long) {
    override fun toString() = "conn#$value"
}

/** Object data received on a topic stream. */
internal class ReceivedPieces(
    val topic: WBytes,
    val objectId: WBytes,
    val metadata: ByteArray?,
    val pieces: ByteArray?
)

/**
 * What to send to a peer after reconciling an object with it. When [pieces] is `null`
 * nothing but metadata is sent; when [metadata] is `null` the peer already knows it.
 */
internal class ReconcileAction(val pieces: ByteArray?, val metadata: ByteArray?)

/**
 * What to do with a received message.
 *
 * @param emit `true` to hand the message to the application
 * @param replyPieces data to send back to the peer, along with [replyMetadata]
 * @param replyMetadata the local metadata to send with [replyPieces]
 */
internal class ReceivedAction(
    val emit: Boolean,
    val replyPieces: ByteArray? = null,
    val replyMetadata: ByteArray? = null
)

/**
 * Piece-dissemination state for all topics: a bounded cache of the objects the local
 * node has published, and, per connection, what the local node knows about the peer's
 * view of each object and the peer's view of the local node.
 *
 * The logic follows `shard::State` in the Rust reference implementation, with two
 * additions: the per-connection views are bounded and expire, and [advertise] sends
 * metadata without recording pieces as sent (see its documentation).
 *
 * NOT thread safe: used from the [Waggle] event thread only.
 */
internal class WaggleState(
    private val maxCachedObjects: Int,
    private val objectLifetimeMillis: Long,
    private val currentTimeMillis: () -> Long
) {

    private class LocalObject(val shard: Shard, val storedAt: Long)

    /** What the local node knows on one connection about one object. */
    private class RemoteView(var touchedAt: Long) {
        /** The local node's view of what the peer holds. */
        var peerMetadata: PeerView? = null

        /** The peer's view of what the local node holds: what was last advertised to it. */
        var ourMetadata: Metadata? = null
    }

    /** The peer's metadata as last heard from the peer, or as the local node last updated it. */
    private sealed class PeerView {
        abstract fun bytes(): ByteArray

        class Remote(val data: ByteArray) : PeerView() {
            override fun bytes() = data
        }

        class Local(val metadata: Metadata) : PeerView() {
            override fun bytes() = metadata.toBytes()
        }
    }

    private val local = mutableMapOf<WBytes, LinkedHashMap<WBytes, LocalObject>>()
    private val remote = mutableMapOf<WBytes, MutableMap<ConnectionId, LinkedHashMap<WBytes, RemoteView>>>()

    private fun <V> lruMap(): LinkedHashMap<WBytes, V> =
        object : LinkedHashMap<WBytes, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<WBytes, V>) = size > maxCachedObjects
        }

    private fun localObject(topic: WBytes, objectId: WBytes): LocalObject? = local[topic]?.get(objectId)

    private fun remoteView(topic: WBytes, connection: ConnectionId, objectId: WBytes): RemoteView {
        val now = currentTimeMillis()
        return remote.getOrPut(topic) { mutableMapOf() }
            .getOrPut(connection) { lruMap() }
            .getOrPut(objectId) { RemoteView(now) }
            .also { it.touchedAt = now }
    }

    /**
     * Stores [shard] as the local node's latest view of its object, replacing any
     * earlier one.
     *
     * @return `false` when the object was already cached and [shard] adds nothing to it
     */
    fun store(topic: WBytes, shard: Shard): Boolean {
        val objectId = shard.objectId
        val cache = local.getOrPut(topic) { lruMap() }
        val existing = cache[objectId]
        val updated = when (existing) {
            null -> true
            else -> try {
                existing.shard.metadata().update(shard.metadata().toBytes())
            } catch (e: InvalidShardDataException) {
                false
            }
        }
        cache[objectId] = LocalObject(shard, currentTimeMillis())
        return updated
    }

    fun hasObject(topic: WBytes, objectId: WBytes) = localObject(topic, objectId) != null

    /**
     * Works out what to send on [connection] for the cached object [objectId]: the
     * pieces the peer is missing, and the local metadata when the peer has not seen it.
     *
     * @return `null` when there is nothing to send or the object is not cached
     * @throws InvalidShardDataException when the tracked metadata is invalid
     */
    fun reconcile(topic: WBytes, connection: ConnectionId, peer: PeerId, objectId: WBytes): ReconcileAction? {
        val shard = localObject(topic, objectId)?.shard ?: return null
        val view = remoteView(topic, connection, objectId)
        val action = shard.actionFromMetadata(peer, view.peerMetadata?.bytes())
        val pieces = action.send?.let {
            view.peerMetadata = PeerView.Local(it.peerMetadata)
            it.pieces
        }
        val metadata = advertisedMetadata(view, shard)
        return if (pieces == null && metadata == null) null else ReconcileAction(pieces, metadata)
    }

    /**
     * Works out whether the local metadata for the cached object [objectId] is news to
     * the peer on [connection]. Unlike [reconcile], it does not touch what the peer is
     * known to hold, since no pieces are sent.
     *
     * The Rust reference calls `reconcile` here and drops the pieces, after recording
     * them as sent. The peer is then never offered those pieces on this connection.
     *
     * @return the local metadata to send, or `null` when the peer already knows it or
     *   the object is not cached
     */
    fun advertise(topic: WBytes, connection: ConnectionId, objectId: WBytes): ByteArray? {
        val shard = localObject(topic, objectId)?.shard ?: return null
        return advertisedMetadata(remoteView(topic, connection, objectId), shard)
    }

    /** Records that the peer is told the local metadata; returns it if the peer's view changed. */
    private fun advertisedMetadata(view: RemoteView, shard: Shard): ByteArray? {
        val ours = shard.metadata().toBytes()
        val seen = view.ourMetadata
        val changed = if (seen == null) {
            view.ourMetadata = shard.metadata()
            true
        } else {
            seen.update(ours)
        }
        return if (changed) ours else null
    }

    /**
     * Records what [received] says about the peer on [connection] and reconciles it
     * with any cached object.
     *
     * @return `null` when the message carries nothing new
     * @throws InvalidShardDataException when the metadata cannot be interpreted
     */
    fun received(connection: ConnectionId, peer: PeerId, received: ReceivedPieces): ReceivedAction? {
        val view = remoteView(received.topic, connection, received.objectId)
        val remoteMetadata = received.metadata
        val current = view.peerMetadata
        val updated = when {
            remoteMetadata == null -> false
            current == null -> {
                view.peerMetadata = PeerView.Remote(remoteMetadata)
                true
            }
            current is PeerView.Remote -> {
                val changed = !current.data.contentEquals(remoteMetadata)
                if (changed) view.peerMetadata = PeerView.Remote(remoteMetadata)
                changed
            }
            current is PeerView.Local -> current.metadata.update(remoteMetadata)
            else -> false
        }
        if (!updated && received.pieces == null) return null

        // Nothing cached: the application has not published this object, so it is all news
        val shard = localObject(received.topic, received.objectId)?.shard
            ?: return ReceivedAction(emit = true)

        val action = shard.actionFromMetadata(peer, view.peerMetadata?.bytes())
        val send = action.send ?: return ReceivedAction(emit = action.need)
        view.peerMetadata = PeerView.Local(send.peerMetadata)
        return ReceivedAction(action.need, send.pieces, shard.metadata().toBytes())
    }

    /** Drops everything tracked for a closed connection. */
    fun connectionClosed(connection: ConnectionId) {
        remote.values.forEach { it.remove(connection) }
        remote.values.removeIf { it.isEmpty() }
    }

    /** Drops everything tracked for a topic the local node unsubscribed from. */
    fun removeTopic(topic: WBytes) {
        local.remove(topic)
        remote.remove(topic)
    }

    /** Drops the objects and views not stored or touched for the object lifetime. */
    fun expire() {
        val deadline = currentTimeMillis() - objectLifetimeMillis
        local.values.forEach { cache -> cache.values.removeIf { it.storedAt <= deadline } }
        local.values.removeIf { it.isEmpty() }
        remote.values.forEach { connections ->
            connections.values.forEach { views -> views.values.removeIf { it.touchedAt <= deadline } }
            connections.values.removeIf { it.isEmpty() }
        }
        remote.values.removeIf { it.isEmpty() }
    }

    internal fun cachedObjectCount(topic: WBytes) = local[topic]?.size ?: 0

    internal fun trackedViewCount() = remote.values.sumOf { connections -> connections.values.sumOf { it.size } }
}
