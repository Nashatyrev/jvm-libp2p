package io.libp2p.waggle

import io.libp2p.core.Host
import io.libp2p.core.PeerId
import io.libp2p.core.crypto.KeyType
import io.libp2p.core.crypto.PrivKey
import io.libp2p.core.dsl.HostBuilder
import io.libp2p.core.dsl.host
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.mux.StreamMuxerProtocol
import io.libp2p.core.transport.Transport
import io.libp2p.etc.types.WBytes
import io.libp2p.security.noise.NoiseXXSecureChannel
import io.libp2p.transport.quic.QuicTransport
import io.libp2p.transport.tcp.TcpTransport
import java.net.DatagramSocket
import java.net.ServerSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.function.BiFunction

enum class WaggleTransport { TCP_MPLEX, TCP_YAMUX, QUIC }

/**
 * A host running [Waggle] with the application logic of the interop harness: on
 * [WaggleEvent.Received] it adds the pieces to its [BitmapObject] and republishes
 * when it learnt something or the sender's metadata differs from its own.
 */
class WaggleTestNode(
    val name: String,
    val waggle: Waggle,
    transport: WaggleTransport,
    private val pieceCount: Int = 8,
    private val pieceSize: Int = 1024
) {
    val address: Multiaddr
    val host: Host
    val peerId: PeerId get() = host.peerId

    val events = CopyOnWriteArrayList<WaggleEvent>()

    /** Failed publishes, from the republish logic. */
    val publishFailures = CopyOnWriteArrayList<Throwable>()

    /** Received pieces the application could not read. */
    val invalidPieces = CopyOnWriteArrayList<InvalidShardDataException>()

    /** Republish on [WaggleEvent.Received], as the interop harness does. */
    @Volatile
    var republish = true

    private val objects = mutableMapOf<Pair<WBytes, WBytes>, BitmapObject>()

    init {
        when (transport) {
            WaggleTransport.QUIC -> {
                address = Multiaddr("/ip4/127.0.0.1/udp/${freeUdpPort()}/quic-v1")
                val quic = BiFunction<PrivKey, List<ProtocolBinding<*>>, Transport> { key, protocols -> QuicTransport.ECDSA(key, protocols) }
                host = HostBuilder()
                    .keyType(KeyType.ED25519)
                    .secureTransport(quic)
                    .protocol(waggle)
                    .listen(address.toString())
                    .build()
            }
            else -> {
                address = Multiaddr("/ip4/127.0.0.1/tcp/${freeTcpPort()}")
                host = host {
                    identity { random() }
                    transports { add(::TcpTransport) }
                    secureChannels { add(::NoiseXXSecureChannel) }
                    muxers {
                        if (transport == WaggleTransport.TCP_MPLEX) +StreamMuxerProtocol.Mplex else +StreamMuxerProtocol.getYamux()
                    }
                    network { listen(address.toString()) }
                    protocols { +waggle }
                }
            }
        }
        waggle.addEventListener(::onEvent)
    }

    fun start(): CompletableFuture<Void> = host.start()

    fun stop(): CompletableFuture<Void> = host.stop()

    fun connect(other: WaggleTestNode) {
        host.network.connect(other.peerId, other.address).get(10, TimeUnit.SECONDS)
    }

    fun disconnect(other: WaggleTestNode) {
        host.network.connections
            .filter { it.secureSession().remoteId == other.peerId }
            .forEach { host.network.disconnect(it).get(10, TimeUnit.SECONDS) }
    }

    private fun onEvent(event: WaggleEvent) {
        events += event
        if (event is WaggleEvent.Received && republish) onReceived(event)
    }

    private fun onReceived(event: WaggleEvent.Received) {
        val obj = synchronized(objects) {
            objects.getOrPut(event.topic to event.objectId) { BitmapObject(event.objectId, pieceCount, pieceSize) }
        }
        val shard = synchronized(obj) {
            val before = obj.metadataBytes()
            try {
                event.pieces?.let { obj.extend(it) }
            } catch (e: InvalidShardDataException) {
                invalidPieces += e
                return
            }
            val after = obj.metadataBytes()
            val republish = !before.contentEquals(after) || event.metadata?.contentEquals(after) == false
            if (republish) obj.shard() else null
        } ?: return
        waggle.publish(event.topic, shard).exceptionally {
            publishFailures += it
            null
        }
    }

    fun obj(topic: String, objectId: Long): BitmapObject = synchronized(objects) {
        objects.getOrPut(Waggle.topicOf(topic) to BitmapObject.objectIdOf(objectId)) {
            BitmapObject(BitmapObject.objectIdOf(objectId), pieceCount, pieceSize)
        }
    }

    /** Adds the pieces [indices] of an object locally, without publishing. */
    fun addPieces(topic: String, objectId: Long, indices: Iterable<Int>) {
        val obj = obj(topic, objectId)
        synchronized(obj) { obj.fill(indices) }
    }

    fun publish(topic: String, objectId: Long): CompletableFuture<Unit> {
        val obj = obj(topic, objectId)
        return waggle.publish(topic, synchronized(obj) { obj.shard() })
    }

    fun isComplete(topic: String, objectId: Long): Boolean {
        val obj = obj(topic, objectId)
        return synchronized(obj) { obj.isComplete() }
    }

    fun heldCount(topic: String, objectId: Long): Int {
        val obj = obj(topic, objectId)
        return synchronized(obj) { obj.heldCount() }
    }

    fun subscribedPeers(topic: String): List<PeerId> = waggle.getSubscribedPeers(Waggle.topicOf(topic)).get(5, TimeUnit.SECONDS)

    fun publishingPeers(topic: String): List<PeerId> = waggle.getPublishingPeers(Waggle.topicOf(topic)).get(5, TimeUnit.SECONDS)

    inline fun <reified T : WaggleEvent> eventsOf(): List<T> = events.filterIsInstance<T>()

    override fun toString() = name

    companion object {
        fun freeTcpPort() = ServerSocket(0).use { it.localPort }

        fun freeUdpPort() = DatagramSocket(0).use { it.localPort }

        fun waitFor(timeoutMillis: Long = 10_000, description: String = "condition", predicate: () -> Boolean) =
            waitFor(timeoutMillis, { description }, predicate)

        /** Waits for [predicate]; [description] is evaluated on timeout, so it can report the final state. */
        fun waitFor(timeoutMillis: Long, description: () -> String, predicate: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMillis
            while (System.currentTimeMillis() < deadline) {
                if (predicate()) return
                Thread.sleep(20)
            }
            if (!predicate()) throw TimeoutException("Timeout waiting for ${description()}")
        }
    }
}
