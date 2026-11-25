package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes

/**
 * The application's view of one object, as the local node holds it now.
 *
 * Waggle treats object ids, piece metadata and piece payloads as opaque bytes. The
 * application gives them meaning through this interface: it says which object a
 * shard belongs to, describes what the local node holds as [Metadata], and works
 * out what to send to a peer given what that peer is known to hold.
 *
 * The application publishes a new [Shard] instance through [Waggle.publish] every time
 * its view of the object changes. Waggle keeps the latest instance to reconcile with
 * peers, so the instance must not change after it is published.
 */
interface Shard {

    /** The id shared by every shard of the same object. Sent as `objectID`. */
    val objectId: WBytes

    /**
     * A new [Metadata] instance describing what the local node holds of this object.
     * Sent as `piecesMetadata`. Waggle may mutate the returned instance, so each call
     * must return an independent copy.
     */
    fun metadata(): Metadata

    /**
     * Works out what to send to [peerId], given [peerMetadata], the metadata Waggle
     * tracks for that peer on one connection, or `null` when nothing is known yet.
     *
     * @throws InvalidShardDataException when [peerMetadata] cannot be interpreted
     */
    fun actionFromMetadata(peerId: PeerId, peerMetadata: ByteArray?): Action
}

/**
 * Application-defined description of the pieces of one object a node holds and,
 * optionally, the pieces it wants.
 */
interface Metadata {

    /** The wire form of this metadata. */
    fun toBytes(): ByteArray

    /**
     * Merges the metadata [data] into this instance, typically the remote side's
     * advertisement or a newer local one.
     *
     * @return `true` when this instance changed
     * @throws InvalidShardDataException when [data] cannot be interpreted
     */
    fun update(data: ByteArray): Boolean
}

/**
 * The outcome of reconciling a local [Shard] against a peer's metadata.
 *
 * @param need `true` when the peer holds something the local node lacks
 * @param send the data to send to the peer, or `null` when it is not missing anything
 *   the local node holds
 */
data class Action(
    val need: Boolean,
    val send: Send?
) {
    /**
     * @param pieces the bytes to send as `pieces`
     * @param peerMetadata what the peer holds once it has received [pieces]
     */
    class Send(
        val pieces: ByteArray,
        val peerMetadata: Metadata
    )
}

/**
 * Thrown by a [Shard] or [Metadata] when the data it is given cannot be interpreted.
 * Waggle reports it as [WaggleEvent.InvalidData] and leaves it to the application
 * to decide whether the peer misbehaved.
 */
open class InvalidShardDataException(message: String, cause: Throwable? = null) : Exception(message, cause)
