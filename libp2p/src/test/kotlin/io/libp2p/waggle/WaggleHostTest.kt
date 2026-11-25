package io.libp2p.waggle

import io.libp2p.waggle.WaggleTestNode.Companion.waitFor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit

class WaggleHostTest {

    private val nodes = mutableListOf<WaggleTestNode>()

    private fun node(
        config: WaggleConfig = WaggleConfig(),
        transport: WaggleTransport = WaggleTransport.TCP_MPLEX,
        pieceCount: Int = 8,
        pieceSize: Int = 1024
    ): WaggleTestNode =
        WaggleTestNode("node-${nodes.size}", Waggle(config), transport, pieceCount, pieceSize)
            .also { nodes += it }
            .also { it.start().get(5, TimeUnit.SECONDS) }

    @AfterEach
    fun stop() {
        CompletableFuture.allOf(*nodes.map { it.stop() }.toTypedArray()).get(10, TimeUnit.SECONDS)
    }

    private fun subscribe(vararg nodes: WaggleTestNode, topic: String = TOPIC) =
        nodes.forEach { assertThat(it.waggle.subscribe(topic).get()).isTrue() }

    private fun awaitSubscribed(node: WaggleTestNode, peer: WaggleTestNode, topic: String = TOPIC) =
        waitFor(description = "$peer subscribed to $topic at $node") { peer.peerId in node.subscribedPeers(topic) }

    private fun connectedPair(
        config: WaggleConfig = WaggleConfig(),
        transport: WaggleTransport = WaggleTransport.TCP_MPLEX
    ): Pair<WaggleTestNode, WaggleTestNode> {
        val a = node(config, transport)
        val b = node(config, transport)
        subscribe(a, b)
        a.connect(b)
        awaitSubscribed(a, b)
        awaitSubscribed(b, a)
        return a to b
    }

    private fun Throwable.rootCause(): Throwable = if (this is ExecutionException) cause!!.rootCause() else this

    private inline fun <reified T : Throwable> assertPublishFails(publish: CompletableFuture<Unit>): T {
        val cause = runCatching { publish.get(5, TimeUnit.SECONDS) }.exceptionOrNull()?.rootCause()
        assertThat(cause).isInstanceOf(T::class.java)
        return cause as T
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `subscriptions are exchanged on connect`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)

        assertThat(a.subscribedPeers(TOPIC)).containsExactly(b.peerId)
        assertThat(a.publishingPeers(TOPIC)).containsExactly(b.peerId)
        assertThat(a.eventsOf<WaggleEvent.Subscribed>()).containsExactly(WaggleEvent.Subscribed(b.peerId, Waggle.topicOf(TOPIC)))
        assertThat(b.eventsOf<WaggleEvent.Subscribed>()).containsExactly(WaggleEvent.Subscribed(a.peerId, Waggle.topicOf(TOPIC)))
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `a published object reaches the peer`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)
        a.addPieces(TOPIC, 1, 0 until 8)

        a.publish(TOPIC, 1).get()

        waitFor(description = "object at b") { b.isComplete(TOPIC, 1) }
        assertThat(b.obj(TOPIC, 1).piece(5)).isEqualTo(a.obj(TOPIC, 1).piece(5))
        val received = b.eventsOf<WaggleEvent.Received>().first()
        assertThat(received.peerId).isEqualTo(a.peerId)
        assertThat(received.objectId).isEqualTo(BitmapObject.objectIdOf(1))
        assertThat(received.metadata).containsExactly(0xFF.toByte())
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `peers holding different halves both end with the whole object`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)
        a.addPieces(TOPIC, 1, 0 until 4)
        b.addPieces(TOPIC, 1, 4 until 8)

        a.publish(TOPIC, 1).get()

        waitFor(description = "both complete") { a.isComplete(TOPIC, 1) && b.isComplete(TOPIC, 1) }
        assertThat(a.obj(TOPIC, 1).piece(7)).isEqualTo(b.obj(TOPIC, 1).piece(7))
    }

    @Test
    fun `publishing with no subscribed peer fails`() {
        val a = node()
        val b = node()
        subscribe(a)
        a.connect(b)
        a.addPieces(TOPIC, 1, listOf(0))

        assertPublishFails<WagglePublishException.NoPeersSubscribed>(a.publish(TOPIC, 1))
    }

    @Test
    fun `publishing to a topic the local node is not subscribed to works`() {
        val a = node()
        val b = node()
        subscribe(b)
        a.connect(b)
        awaitSubscribed(a, b)
        a.addPieces(TOPIC, 1, 0 until 8)

        a.publish(TOPIC, 1).get()

        waitFor(description = "object at b") { b.isComplete(TOPIC, 1) }
        // a does not take data on a topic it is not subscribed to
        assertThat(a.eventsOf<WaggleEvent.Received>()).isEmpty()
    }

    @Test
    fun `republishing an unchanged shard sends nothing`() {
        val (a, b) = connectedPair()
        b.republish = false
        a.addPieces(TOPIC, 1, listOf(0))
        a.publish(TOPIC, 1).get()
        waitFor { b.eventsOf<WaggleEvent.Received>().size == 1 }

        a.publish(TOPIC, 1).get()
        a.addPieces(TOPIC, 1, listOf(1))
        a.publish(TOPIC, 1).get()

        waitFor { b.eventsOf<WaggleEvent.Received>().size == 2 }
        Thread.sleep(200)
        val received = b.eventsOf<WaggleEvent.Received>()
        assertThat(received).hasSize(2)
        // only the new piece is sent the second time
        assertThat(received[1].pieces!![0]).isEqualTo(0b10.toByte())
        assertThat(received[1].pieces).hasSize(1 + 1024)
    }

    @Test
    fun `subscribing after connecting opens the streams`() {
        val a = node()
        val b = node()
        a.connect(b)
        Thread.sleep(100)
        assertThat(a.subscribedPeers(TOPIC)).isEmpty()

        subscribe(b)
        awaitSubscribed(a, b)
        assertThat(b.subscribedPeers(TOPIC)).isEmpty()
        assertThat(a.waggle.subscribe(TOPIC).get()).isTrue()
        assertThat(a.waggle.subscribe(TOPIC).get()).isFalse()
        awaitSubscribed(b, a)
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `unsubscribing closes the stream and the peer stops sending`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)

        assertThat(a.waggle.unsubscribe(TOPIC).get()).isTrue()
        assertThat(a.waggle.unsubscribe(TOPIC).get()).isFalse()

        waitFor(description = "unsubscribed at b") { b.subscribedPeers(TOPIC).isEmpty() }
        assertThat(b.eventsOf<WaggleEvent.Unsubscribed>()).containsExactly(WaggleEvent.Unsubscribed(a.peerId, Waggle.topicOf(TOPIC)))
        waitFor(description = "stream closed at a") { a.publishingPeers(TOPIC).isEmpty() }
        // a is still subscribed to by b
        assertThat(a.subscribedPeers(TOPIC)).containsExactly(b.peerId)

        b.addPieces(TOPIC, 1, listOf(0))
        assertPublishFails<WagglePublishException.NoPeersSubscribed>(b.publish(TOPIC, 1))
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `resubscribing after unsubscribing works`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)
        a.waggle.unsubscribe(TOPIC).get()
        waitFor { b.subscribedPeers(TOPIC).isEmpty() }

        a.waggle.subscribe(TOPIC).get()

        awaitSubscribed(b, a)
        b.addPieces(TOPIC, 1, 0 until 8)
        b.publish(TOPIC, 1).get()
        waitFor(description = "object at a") { a.isComplete(TOPIC, 1) }
    }

    @Test
    fun `an immediate resubscribe leaves one subscription`() {
        val (a, b) = connectedPair()

        a.waggle.unsubscribe(TOPIC).get()
        a.waggle.subscribe(TOPIC).get()

        waitFor { a.publishingPeers(TOPIC) == listOf(b.peerId) }
        waitFor { b.subscribedPeers(TOPIC) == listOf(a.peerId) }
        b.addPieces(TOPIC, 1, 0 until 8)
        b.publish(TOPIC, 1).get()
        waitFor(description = "object at a") { a.isComplete(TOPIC, 1) }
    }

    @Test
    fun `subscriptions to topics outside the whitelist are refused`() {
        val a = node()
        val b = node(WaggleConfig(topicWhitelist = setOf(Waggle.topicOf("allowed"))))
        subscribe(a, topic = TOPIC)
        subscribe(a, topic = "allowed")
        a.connect(b)

        awaitSubscribed(b, a, "allowed")
        waitFor(description = "refused stream closed at a") { a.publishingPeers(TOPIC).isEmpty() }
        assertThat(b.subscribedPeers(TOPIC)).isEmpty()
        assertThat(a.publishingPeers("allowed")).containsExactly(b.peerId)
    }

    @Test
    fun `subscriptions beyond the per-connection limit are refused`() {
        val a = node()
        val b = node(WaggleConfig(maxTopicSubscriptions = 2))
        (1..4).forEach { subscribe(a, topic = "t$it") }
        a.connect(b)

        waitFor(description = "two subscriptions at b") { (1..4).count { a.peerId in b.subscribedPeers("t$it") } == 2 }
        waitFor(description = "refused streams closed at a") { (1..4).count { b.peerId in a.publishingPeers("t$it") } == 2 }
        Thread.sleep(200)
        assertThat(b.eventsOf<WaggleEvent.Subscribed>()).hasSize(2)
    }

    @Test
    fun `a message larger than the limit closes the subscription stream`() {
        val a = node()
        val b = node(WaggleConfig(maxProtobufSize = 2048))
        subscribe(a, b)
        a.connect(b)
        awaitSubscribed(a, b)
        a.addPieces(TOPIC, 1, 0 until 8)

        a.publish(TOPIC, 1).get()

        waitFor(description = "b dropped the oversized stream") { b.publishingPeers(TOPIC).isEmpty() }
        waitFor(description = "a saw b unsubscribe") { a.subscribedPeers(TOPIC).isEmpty() }
        assertThat(b.eventsOf<WaggleEvent.Received>()).isEmpty()
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `closing the connection drops the peer and reconnecting restores it`(transport: WaggleTransport) {
        val (a, b) = connectedPair(transport = transport)

        a.disconnect(b)

        waitFor(description = "a forgot b") { a.subscribedPeers(TOPIC).isEmpty() && a.publishingPeers(TOPIC).isEmpty() }
        waitFor(description = "b forgot a") { b.subscribedPeers(TOPIC).isEmpty() && b.publishingPeers(TOPIC).isEmpty() }
        assertThat(a.eventsOf<WaggleEvent.Unsubscribed>()).containsExactly(WaggleEvent.Unsubscribed(b.peerId, Waggle.topicOf(TOPIC)))

        a.connect(b)
        awaitSubscribed(a, b)
        awaitSubscribed(b, a)
        a.addPieces(TOPIC, 1, 0 until 8)
        a.publish(TOPIC, 1).get()
        waitFor(description = "object at b") { b.isComplete(TOPIC, 1) }
    }

    @Test
    fun `metadata that does not fit the local shard is reported as invalid data`() {
        val a = WaggleTestNode("wide", Waggle(), WaggleTransport.TCP_MPLEX, pieceCount = 16).also {
            nodes += it
            it.start().get()
        }
        val b = node()
        val c = node()
        subscribe(a, b, c)
        c.republish = false
        // b caches its 8-piece object by publishing it to c
        b.connect(c)
        awaitSubscribed(b, c)
        b.addPieces(TOPIC, 1, listOf(0))
        b.publish(TOPIC, 1).get()
        a.connect(b)
        awaitSubscribed(a, b)

        // a's 16-piece bitmap is two bytes: b's 8-piece shard cannot read it
        a.addPieces(TOPIC, 1, listOf(1, 9))
        a.publish(TOPIC, 1).get()

        waitFor(description = "invalid data at b") { b.eventsOf<WaggleEvent.InvalidData>().isNotEmpty() }
        val invalid = b.eventsOf<WaggleEvent.InvalidData>().first()
        assertThat(invalid.peerId).isEqualTo(a.peerId)
        assertThat(invalid.objectId).isEqualTo(BitmapObject.objectIdOf(1))
    }

    @Test
    fun `a full connection queue rejects further messages`() {
        val (a, b) = connectedPair(WaggleConfig(maxConnectionQueueLimit = 1))
        b.republish = false
        val objectCount = 300
        (1L..objectCount).forEach { a.addPieces(TOPIC, it, 0 until 8) }

        // queued back to back on the event thread: faster than the connection drains
        val futures = (1L..objectCount).map { a.publish(TOPIC, it).handle { _, err -> err?.rootCause() } }
        val results = futures.map { it.get(10, TimeUnit.SECONDS) }

        val full = results.filterIsInstance<WagglePublishException.NotSent>().filter { it.full == listOf(b.peerId) }
        assertThat(full).isNotEmpty()
        waitFor { b.eventsOf<WaggleEvent.Received>().size == objectCount - full.size }
    }

    @Test
    fun `listeners may call back into waggle`() {
        val (a, b) = connectedPair()
        b.republish = false
        val inline = CompletableFuture<Boolean>()
        b.waggle.addEventListener { event ->
            if (event is WaggleEvent.Received) b.waggle.getSubscribedTopics().thenApply { Waggle.topicOf(TOPIC) in it }.thenAccept { inline.complete(it) }
        }
        a.addPieces(TOPIC, 1, listOf(0))
        a.publish(TOPIC, 1).get()

        // completes inline on the event thread, so it is already done when the listener returns
        assertThat(inline.get(5, TimeUnit.SECONDS)).isTrue()
    }

    companion object {
        private const val TOPIC = "waggle-test"
    }
}
