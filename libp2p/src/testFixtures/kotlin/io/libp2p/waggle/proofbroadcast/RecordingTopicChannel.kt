package io.libp2p.waggle.proofbroadcast

import io.libp2p.core.PeerId
import io.libp2p.etc.types.WBytes
import io.libp2p.waggle.Waggle
import io.libp2p.waggle.WaggleMessage
import io.libp2p.waggle.WaggleScheduler
import io.libp2p.waggle.WaggleTopicChannel

/** A [WaggleTopicChannel] that records what is sent, for unit tests of one engine. */
class RecordingTopicChannel(override val scheduler: WaggleScheduler) : WaggleTopicChannel {
    override val topic: WBytes = Waggle.topicOf("test")

    val subscribed = mutableSetOf<PeerId>()

    /** Peers whose send queue is full: sending to them fails. */
    val full = mutableSetOf<PeerId>()

    /** The queue length reported for each peer. */
    val queuedOf = mutableMapOf<PeerId, Int>()

    /** Everything sent, in order. */
    val sent = mutableListOf<Pair<PeerId, WaggleMessage>>()

    var unsubscribed = false

    override fun send(peerId: PeerId, message: WaggleMessage): Boolean {
        if (peerId !in subscribed || peerId in full) return false
        sent += peerId to message
        return true
    }

    override fun queued(peerId: PeerId) = queuedOf[peerId] ?: 0

    override fun subscribedPeers() = subscribed.toList()

    override fun unsubscribe() {
        unsubscribed = true
    }

    /** The messages sent to [peerId], decoded, and forgets them. */
    fun take(peerId: PeerId): List<ProofBroadcastMessage> {
        val taken = sent.filter { it.first == peerId }
        sent.removeAll(taken)
        return taken.map { ProofBroadcastWire.decode(it.second) }
    }

    fun takeAll(): List<Pair<PeerId, ProofBroadcastMessage>> {
        val taken = sent.toList()
        sent.clear()
        return taken.map { (peer, message) -> peer to ProofBroadcastWire.decode(message) }
    }
}
