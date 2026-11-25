package io.libp2p.waggle

import io.libp2p.core.PeerId
import io.libp2p.waggle.WaggleTestNode.Companion.waitFor
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Topics subscribed in application-driven mode, as `dknopik/waggle` provides them. */
class WaggleRawTopicTest {

    private val nodes = mutableListOf<WaggleTestNode>()

    private class RecordingHandler : WaggleTopicHandler {
        val events = CopyOnWriteArrayList<String>()
        val messages = CopyOnWriteArrayList<Pair<PeerId, WaggleMessage>>()
        val threads = CopyOnWriteArrayList<String>()

        override fun onPeerSubscribed(peerId: PeerId) = record("subscribed $peerId")
        override fun onPeerUnsubscribed(peerId: PeerId) = record("unsubscribed $peerId")
        override fun onReceiveStreamOpened(peerId: PeerId) = record("opened $peerId")
        override fun onReceiveStreamClosed(peerId: PeerId) = record("closed $peerId")
        override fun onMessage(peerId: PeerId, message: WaggleMessage) {
            threads += Thread.currentThread().name
            messages += peerId to message
        }

        private fun record(event: String) {
            threads += Thread.currentThread().name
            events += event
        }
    }

    private fun node(transport: WaggleTransport = WaggleTransport.TCP_MPLEX) =
        WaggleTestNode("node-${nodes.size}", Waggle(), transport).also {
            nodes += it
            it.start().get(5, TimeUnit.SECONDS)
        }

    @AfterEach
    fun stop() {
        CompletableFuture.allOf(*nodes.map { it.stop() }.toTypedArray()).get(10, TimeUnit.SECONDS)
    }

    private fun rawPair(transport: WaggleTransport = WaggleTransport.TCP_MPLEX): RawPair {
        val a = node(transport)
        val b = node(transport)
        val handlerA = RecordingHandler()
        val handlerB = RecordingHandler()
        val channelA = a.waggle.subscribe(TOPIC, handlerA).get()!!
        val channelB = b.waggle.subscribe(TOPIC, handlerB).get()!!
        a.connect(b)
        waitFor(description = "mutual subscription") {
            handlerA.events.containsAll(listOf("subscribed ${b.peerId}", "opened ${b.peerId}")) &&
                handlerB.events.containsAll(listOf("subscribed ${a.peerId}", "opened ${a.peerId}"))
        }
        return RawPair(a, b, handlerA, handlerB, channelA, channelB)
    }

    private class RawPair(
        val a: WaggleTestNode,
        val b: WaggleTestNode,
        val handlerA: RecordingHandler,
        val handlerB: RecordingHandler,
        val channelA: WaggleTopicChannel,
        val channelB: WaggleTopicChannel
    )

    private fun <T> onEventThread(node: WaggleTestNode, task: () -> T): T {
        val result = CompletableFuture<T>()
        node.waggle.scheduler.execute { result.complete(task()) }
        return result.get(5, TimeUnit.SECONDS)
    }

    @ParameterizedTest
    @EnumSource(WaggleTransport::class)
    fun `messages go to the peer as they are and arrive in order`(transport: WaggleTransport) {
        val p = rawPair(transport)
        val sent = (0 until 20).map { WaggleMessage(byteArrayOf(it.toByte()), byteArrayOf(1, 2), ByteArray(it * 100) { 7 }) }

        val queued = onEventThread(p.a) { sent.map { p.channelA.send(p.b.peerId, it) } }

        assertThat(queued).allMatch { it }
        waitFor(description = "messages at b") { p.handlerB.messages.size == sent.size }
        p.handlerB.messages.forEachIndexed { i, (from, message) ->
            assertThat(from).isEqualTo(p.a.peerId)
            assertThat(message.objectId).isEqualTo(sent[i].objectId)
            assertThat(message.metadata).isEqualTo(sent[i].metadata)
            assertThat(message.pieces).isEqualTo(sent[i].pieces)
        }
    }

    @Test
    fun `absent fields stay absent and identical messages are all delivered`() {
        val p = rawPair()
        val message = WaggleMessage(byteArrayOf(9))

        onEventThread(p.a) { repeat(3) { p.channelA.send(p.b.peerId, message) } }

        waitFor { p.handlerB.messages.size == 3 }
        assertThat(p.handlerB.messages.map { it.second }).allMatch { it.metadata == null && it.pieces == null }
        // nothing is answered or advertised on a raw topic
        Thread.sleep(200)
        assertThat(p.handlerA.messages).isEmpty()
        assertThat(p.a.events.filterIsInstance<WaggleEvent.Received>()).isEmpty()
        assertThat(p.b.events.filterIsInstance<WaggleEvent.Received>()).isEmpty()
    }

    @Test
    fun `callbacks run on the waggle event thread`() {
        val p = rawPair()
        onEventThread(p.a) { p.channelA.send(p.b.peerId, WaggleMessage(byteArrayOf(1))) }
        waitFor { p.handlerB.messages.isNotEmpty() }

        assertThat(p.handlerA.threads + p.handlerB.threads).allMatch { it == "waggle-event-thread" }
    }

    @Test
    fun `sending to a peer that is not subscribed fails`() {
        val p = rawPair()
        val stranger = PeerId.random()

        assertThat(onEventThread(p.a) { p.channelA.send(stranger, WaggleMessage(byteArrayOf(1))) }).isFalse()
        assertThat(onEventThread(p.a) { p.channelA.subscribedPeers() }).containsExactly(p.b.peerId)
    }

    @Test
    fun `peers subscribed before the local subscription are reported to the handler`() {
        val a = node()
        val b = node()
        val handlerB = RecordingHandler()
        b.waggle.subscribe(TOPIC, handlerB).get()
        a.connect(b)
        val handlerA = RecordingHandler()
        waitFor { b.peerId in a.subscribedPeers(TOPIC) }

        a.waggle.subscribe(TOPIC, handlerA).get()

        assertThat(handlerA.events).contains("subscribed ${b.peerId}")
        waitFor { "opened ${b.peerId}" in handlerA.events }
    }

    @Test
    fun `unsubscribing through the channel closes the streams on both sides`() {
        val p = rawPair()

        onEventThread(p.a) { p.channelA.unsubscribe() }

        waitFor(description = "b saw a unsubscribe") { "unsubscribed ${p.a.peerId}" in p.handlerB.events }
        waitFor(description = "a's stream to b closed") { p.a.publishingPeers(TOPIC).isEmpty() }
        assertThat(p.a.waggle.getSubscribedTopics().get()).isEmpty()
        // a still has b's subscription, so it could send, but its handler gets no more calls
        onEventThread(p.b) { p.channelB.send(p.a.peerId, WaggleMessage(byteArrayOf(1))) }
        Thread.sleep(200)
        assertThat(p.handlerA.messages).isEmpty()
    }

    @Test
    fun `a closed connection is reported to the handler`() {
        val p = rawPair()

        p.a.disconnect(p.b)

        waitFor { p.handlerA.events.containsAll(listOf("unsubscribed ${p.b.peerId}", "closed ${p.b.peerId}")) }
        waitFor { p.handlerB.events.containsAll(listOf("unsubscribed ${p.a.peerId}", "closed ${p.a.peerId}")) }
    }

    @Test
    fun `the queue of a peer is counted until written out`() {
        val p = rawPair()
        val big = WaggleMessage(byteArrayOf(1), null, ByteArray(60_000))

        val queuedRightAfter = onEventThread(p.a) {
            repeat(50) { p.channelA.send(p.b.peerId, big) }
            p.channelA.queued(p.b.peerId)
        }

        assertThat(queuedRightAfter).isPositive()
        waitFor { onEventThread(p.a) { p.channelA.queued(p.b.peerId) } == 0 }
        waitFor { p.handlerB.messages.size == 50 }
    }

    @Test
    fun `scheduled tasks run on the event thread after the delay`() {
        val a = node()
        val ran = CompletableFuture<Pair<String, Long>>()
        val start = a.waggle.scheduler.nanoTime()

        a.waggle.scheduler.schedule(TimeUnit.MILLISECONDS.toNanos(50)) {
            ran.complete(Thread.currentThread().name to a.waggle.scheduler.nanoTime() - start)
        }

        val (thread, elapsed) = ran.get(5, TimeUnit.SECONDS)
        assertThat(thread).isEqualTo("waggle-event-thread")
        assertThat(elapsed).isGreaterThanOrEqualTo(TimeUnit.MILLISECONDS.toNanos(50))
    }

    companion object {
        private const val TOPIC = "raw-topic"
    }
}
