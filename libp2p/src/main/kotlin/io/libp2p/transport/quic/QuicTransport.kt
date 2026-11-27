package io.libp2p.transport.quic

import io.libp2p.core.*
import io.libp2p.core.crypto.PrivKey
import io.libp2p.core.crypto.unmarshalPublicKey
import io.libp2p.core.multiformats.Multiaddr
import io.libp2p.core.multiformats.MultiaddrDns
import io.libp2p.core.multiformats.Multihash
import io.libp2p.core.multiformats.Protocol.*
import io.libp2p.core.multistream.MultistreamProtocol
import io.libp2p.core.multistream.MultistreamProtocolV1
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.mux.StreamMuxer
import io.libp2p.core.security.SecureChannel
import io.libp2p.crypto.keys.generateEcdsaKeyPair
import io.libp2p.crypto.keys.generateEd25519KeyPair
import io.libp2p.etc.CONNECTION
import io.libp2p.etc.STREAM
import io.libp2p.etc.types.*
import io.libp2p.etc.util.MultiaddrUtils
import io.libp2p.etc.util.netty.nettyInitializer
import io.libp2p.security.InvalidRemotePubKey
import io.libp2p.security.tls.Libp2pTrustManager
import io.libp2p.security.tls.buildCert
import io.libp2p.security.tls.getJavaKey
import io.libp2p.security.tls.getPublicKeyFromCert
import io.libp2p.security.tls.verifyAndExtractPeerId
import io.libp2p.transport.implementation.ConnectionOverNetty
import io.libp2p.transport.implementation.NettyTransport
import io.netty.buffer.AdaptiveByteBufAllocator
import io.netty.buffer.ByteBuf
import io.netty.buffer.ByteBufAllocator
import io.netty.channel.*
import io.netty.handler.ssl.ClientAuth
import io.netty.incubator.codec.quic.*
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.net.SocketAddress
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.time.Duration
import java.util.*
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory

class QuicTransport @JvmOverloads constructor(
    private val localKey: PrivKey,
    private val certAlgorithm: String,
    private val protocols: List<ProtocolBinding<*>>,
    private val datagramChannelFactory: DatagramChannelFactory = DefaultDatagramChannelFactory(),
    private val allocator: ByteBufAllocator = AdaptiveByteBufAllocator(true),
    private val maxIdleTimeout: Duration = DEFAULT_QUIC_IDLE_TIMEOUT,
    private val clientQuicheConfig: QuicheConfig = createDefaultQuicheClientConfig(maxIdleTimeout)
) : NettyTransport {

    private val deterministicRandom = SecureRandom(localKey.publicKey().bytes())
    private val logger = LoggerFactory.getLogger(QuicTransport::class.java)

    private var closed = false

    private val connectTimeout = Duration.ofSeconds(15)

    private val listeners = mutableMapOf<Multiaddr, Channel>()
    private val channels = mutableListOf<Channel>()
    private var clientParentChannel: CompletableFuture<Channel>? = null

    private var multistreamProtocol: MultistreamProtocol = MultistreamProtocolV1
    private var incomingMultistreamProtocol: MultistreamProtocol by lazyVar { multistreamProtocol }

    // Reuse local TLS identity and key manager across all contexts created by this transport.
    // Building key manager repeatedly is expensive and dominates connection setup for large simulations.
    private val localConnectionKeyPair by lazy {
        if (certAlgorithm == "ECDSA") generateEcdsaKeyPair() else generateEd25519KeyPair()
    }
    private val localJavaPrivateKey by lazy {
        getJavaKey(localConnectionKeyPair.first)
    }
    private val localCertificate by lazy {
        buildCert(localKey, localConnectionKeyPair.first)
    }
    private val localKeyManagerFactory by lazy {
        createKeyManagerFactory(localJavaPrivateKey, localCertificate)
    }

    companion object {
        @JvmStatic
        fun Ed25519(k: PrivKey, p: List<ProtocolBinding<*>>): QuicTransport {
            return QuicTransport(k, "Ed25519", p)
        }

        @JvmStatic
        fun ECDSA(k: PrivKey, p: List<ProtocolBinding<*>>): QuicTransport {
            return QuicTransport(k, "ECDSA", p)
        }

        private fun createStream(channel: QuicStreamChannel, connection: Connection, initiator: Boolean): Stream {
            val stream = QuicStream(channel, connection, initiator)
            channel.attr(STREAM).set(stream)
            return stream
        }

        val DEFAULT_QUIC_IDLE_TIMEOUT: Duration = Duration.ofSeconds(60)

        fun createDefaultQuicheClientConfig(maxIdleTimeout: Duration = DEFAULT_QUIC_IDLE_TIMEOUT) = QuicClientCodecBuilder()
            .maxIdleTimeout(maxIdleTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .initialMaxData(1 shl 20)
            .initialMaxStreamsBidirectional(64)
            .initialMaxStreamDataBidirectionalRemote(1 shl 18)
            .initialMaxStreamDataBidirectionalLocal(1 shl 18)
            .withDiagnosticCongestionOptions()
            .createConfig()

        /**
         * Simulation knob: `-Dlibp2p.quic.initialCwndPackets=N` overrides quiche's initial congestion
         * window (10 packets by default). Unset leaves quiche's defaults alone.
         */
        fun <B : QuicCodecBuilder<B>> B.withDiagnosticCongestionOptions(): B {
            System.getProperty("libp2p.quic.initialCwndPackets")?.toInt()?.let { initialCongestionWindowPackets(it) }
            // `-Dlibp2p.quic.initialMaxStreamData=N` / `-Dlibp2p.quic.initialMaxData=N`: initial flow-control
            // credit per stream and per connection. quiche grows a window only as it carries traffic, so
            // credit that outlasts a run takes flow control out of a comparison.
            System.getProperty("libp2p.quic.initialMaxStreamData")?.toLong()?.let {
                initialMaxStreamDataBidirectionalLocal(it).initialMaxStreamDataBidirectionalRemote(it)
            }
            System.getProperty("libp2p.quic.initialMaxData")?.toLong()?.let { initialMaxData(it) }
            // `-Dlibp2p.quic.initialMaxStreams=N`: concurrent bidirectional streams a peer may open (64 by default)
            System.getProperty("libp2p.quic.initialMaxStreams")?.toLong()?.let { initialMaxStreamsBidirectional(it) }
            // `-Dlibp2p.quic.maxSendUdpPayloadSize=N`: largest datagram quiche sends (1200 by default).
            System.getProperty("libp2p.quic.maxSendUdpPayloadSize")?.toLong()?.let { maxSendUdpPayloadSize(it) }
            // `-Dlibp2p.quic.hystart=false`: leave slow start only on loss, not on HyStart++'s RTT signal.
            System.getProperty("libp2p.quic.hystart")?.toBoolean()?.let { hystart(it) }
            // `-Dlibp2p.quic.cc=CUBIC|RENO|BBR` (CUBIC by default). BBR is quiche's BBR2 (gcongestion), the
            // only controller whose SendInfo.at actually paces; RENO and CUBIC always return "now".
            System.getProperty("libp2p.quic.cc")?.let { congestionControlAlgorithm(QuicCongestionControlAlgorithm.valueOf(it)) }
            return withDiagnosticConnectionIdLength()
        }

        /**
         * Simulation knob: `-Dlibp2p.quic.localConnectionIdLength=N` sets the connection ids this side
         * issues (20 bytes by default), which every short-header packet carries. A codec option rather
         * than a quiche one, so the client sets it on its codec builder too.
         */
        fun <B : QuicCodecBuilder<B>> B.withDiagnosticConnectionIdLength(): B =
            localConnectionIdLength(localConnectionIdLength())

        /** The dialler's own connection address must have the same length as the ids it issues. */
        fun localConnectionIdLength(): Int =
            System.getProperty("libp2p.quic.localConnectionIdLength")?.toInt() ?: DEFAULT_CONNECTION_ID_LENGTH

        /** Netty's and quiche's maximum, and what this transport has always used. */
        private const val DEFAULT_CONNECTION_ID_LENGTH = 20
    }

    override val activeListeners: Int
        get() = listeners.size
    override val activeConnections: Int
        get() = channels.size

    override fun listenAddresses(): List<Multiaddr> {
        return listeners.values.map {
            toMultiaddr(it.localAddress() as InetSocketAddress)
        }
    }

    override fun initialize() {
    }

    override fun close(): CompletableFuture<Unit> {
        closed = true

        val unbindsCompleted = listeners
            .map { (_, ch) -> ch }
            .map { it.close().toVoidCompletableFuture() }

        val clientParentClosed = clientParentChannel
            ?.thenCompose { it.close().toVoidCompletableFuture() }

        val channelsClosed = channels
            .toMutableList() // need a copy to avoid potential co-modification problems
            .map { it.close().toVoidCompletableFuture() }

        val everythingThatNeedsToClose = unbindsCompleted
            .union(channelsClosed)
            .let { if (clientParentClosed == null) it else it + clientParentClosed }
        val allClosed = CompletableFuture.allOf(*everythingThatNeedsToClose.toTypedArray())

        return allClosed.thenCompose {
            datagramChannelFactory.shutdown()
        }
    }

    override fun listen(
        addr: Multiaddr,
        connHandler: ConnectionHandler,
        preHandler: ChannelVisitor<P2PChannel>?
    ): CompletableFuture<Unit> {
        if (closed) throw Libp2pException("Transport is closed")

        val channelHandler = serverTransportBuilder(connHandler, preHandler)

        return datagramChannelFactory.createServerChannel(
            bindAddress = fromMultiaddr(addr),
            handler = nettyInitializer {
                registerChannel(it.channel)
                it.addLastLocal(channelHandler)
            }
        ).thenApply { listenerChannel ->
            synchronized(this@QuicTransport) {
                listeners += addr to listenerChannel
                listenerChannel.closeFuture().addListener {
                    synchronized(this@QuicTransport) {
                        listeners -= addr
                    }
                }
            }
            logger.info("Quic server listening on {}", addr)
        }
    }

    override fun unlisten(addr: Multiaddr): CompletableFuture<Unit> {
        return listeners[addr]?.close()?.toVoidCompletableFuture()
            ?: throw Libp2pException("No listeners on address $addr")
    }

    override fun dial(
        addr: Multiaddr,
        connHandler: ConnectionHandler,
        preHandler: ChannelVisitor<P2PChannel>?
    ): CompletableFuture<Connection> {
        if (closed) throw Libp2pException("Transport is closed")

        val expectedPeerId = addr.getPeerId()
            ?: throw Libp2pException("Missing peer id in QUIC dial address $addr")

        return clientParentChannel()
            .thenCompose {
                QuicChannel.newBootstrap(it)
                    .streamOption(ChannelOption.ALLOCATOR, allocator)
                    .option(ChannelOption.AUTO_READ, true)
                    .option(ChannelOption.ALLOCATOR, allocator)
                    .remoteAddress(fromMultiaddr(addr))
                    .localConnectionAddress(QuicConnectionAddress(deterministicRandom.generateSeed(localConnectionIdLength())))
                    .streamHandler(InboundStreamHandler(multistreamProtocol, protocols))
                    .connect()
                    .toCompletableFuture()
            }
            .thenApply { quicChannel ->
                registerChannel(quicChannel)
                val connection = ConnectionOverNetty(quicChannel, this@QuicTransport, true)

                connection.setMuxerSession(QuicMuxerSession(quicChannel, connection, allocator))

                val peerCertificates = (
                    quicChannel.sslEngine()
                        ?: throw IllegalStateException("Missing QUIC SSL engine for client channel")
                    )
                    .session.peerCertificates
                val remotePeerId = verifyAndExtractPeerId(peerCertificates)
                if (remotePeerId != expectedPeerId) {
                    quicChannel.close()
                    throw InvalidRemotePubKey()
                }

                val pubHash = Multihash.of(expectedPeerId.bytes.toByteBuf())
                val remotePubKey = if (pubHash.desc.digest == Multihash.Digest.Identity) {
                    unmarshalPublicKey(pubHash.bytes.toByteArray())
                } else {
                    getPublicKeyFromCert(peerCertificates)
                }
                connection.setSecureSession(
                    SecureChannel.Session(
                        PeerId.fromPubKey(localKey.publicKey()),
                        expectedPeerId,
                        remotePubKey,
                        null
                    )
                )

                preHandler?.also { visitor -> visitor.visit(connection) }
                connHandler.handleConnection(connection)

                quicChannel.attr(CONNECTION).set(connection)

                connection
            }
    }

    private fun clientParentChannel(): CompletableFuture<Channel> {
        val existing = synchronized(this@QuicTransport) {
            clientParentChannel?.takeUnless { it.isCompletedExceptionally }
        }
        if (existing != null) {
            return existing
        }

        val created = datagramChannelFactory.createClientChannel(clientTransportBuilder())
        synchronized(this@QuicTransport) {
            val current = clientParentChannel
            if (current != null && !current.isCompletedExceptionally) {
                created.thenAccept { it.close() }
                return current
            }

            clientParentChannel = created
            created.thenAccept { parent ->
                parent.closeFuture().addListener {
                    synchronized(this@QuicTransport) {
                        if (clientParentChannel === created) {
                            clientParentChannel = null
                        }
                    }
                }
            }
            return created
        }
    }

    private fun clientTransportBuilder(): ChannelHandler {
        val trustManager = Libp2pTrustManager(Optional.empty())
        val sslContext = quicSslContext(true, trustManager)
        return QuicClientCodecBuilder()
            .sslEngineProvider { q -> sslContext.newEngine(q.alloc()) }
            .sslTaskExecutor(null) // IMMEDIATE Executor
            .quicheConfig(clientQuicheConfig)
            .withDiagnosticConnectionIdLength()
            .build()
    }

    private fun registerChannel(ch: Channel) {
        if (closed) {
            ch.close()
            return
        }

        synchronized(this@QuicTransport) {
            channels += ch
            ch.closeFuture().addListener {
                synchronized(this@QuicTransport) {
                    channels -= ch
                }
            }
        }
    }

    private fun handlesHost(addr: Multiaddr) =
        addr.hasAny(IP4, IP6, DNS4, DNS6, DNSADDR)

    private fun hostFromMultiaddr(addr: Multiaddr): String {
        val resolvedAddresses = MultiaddrDns.resolve(addr)
        if (resolvedAddresses.isEmpty()) {
            throw Libp2pException("Could not resolve $addr to an IP address")
        }

        return resolvedAddresses[0].components.find {
            it.protocol in arrayOf(IP4, IP6)
        }?.stringValue ?: throw Libp2pException("Missing IP4/IP6 in multiaddress $addr")
    }

    override fun handles(addr: Multiaddr) =
        handlesHost(addr) &&
            addr.has(UDP) &&
            addr.has(QUICV1) &&
            !addr.has(WS)

    fun quicSslContext(isClient: Boolean, trustManager: Libp2pTrustManager): QuicSslContext {
        logger.trace("Building QUIC TLS context for peer id {}", PeerId.fromPubKey(localKey.publicKey()))
        return (
            if (isClient) {
                QuicSslContextBuilder.forClient().keyManager(localKeyManagerFactory, null)
            } else {
                QuicSslContextBuilder.forServer(localKeyManagerFactory, null).clientAuth(ClientAuth.REQUIRE)
            }
            )
            .trustManager(trustManager)
            .applicationProtocols("libp2p")
            .build()
    }

    private fun createKeyManagerFactory(
        privateKey: PrivateKey,
        certificate: X509Certificate
    ): KeyManagerFactory {
        val password = CharArray(0)
        val keyStore = KeyStore.getInstance(KeyStore.getDefaultType())
        keyStore.load(null, null)
        keyStore.setKeyEntry("quic-transport-key", privateKey, password, arrayOf(certificate))
        return KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(keyStore, password)
        }
    }

    fun serverTransportBuilder(
        connHandler: ConnectionHandler,
        preHandler: ChannelVisitor<P2PChannel>?
    ): ChannelHandler {
        val trustManager = Libp2pTrustManager(Optional.empty())
        val sslContext = quicSslContext(false, trustManager)
        return QuicServerCodecBuilder()
            .sslEngineProvider { q -> sslContext.newEngine(q.alloc()) }
            .maxIdleTimeout(maxIdleTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .sslTaskExecutor(null) // IMMEDIATE Executor
            .tokenHandler(NoTokenHandler())
            .handler(
                nettyInitializer {
                    val connection = ConnectionOverNetty(it.channel, this@QuicTransport, false)

                    connection.setMuxerSession(QuicMuxerSession(it.channel as QuicChannel, connection, allocator))
                    it.channel.attr(CONNECTION).set(connection)

                    // Add a handler to wait for channel activation (handshake completion)
                    it.channel.pipeline().addFirst(
                        "quic-handshake-waiter",
                        object : ChannelInboundHandlerAdapter() {
                            override fun channelActive(ctx: ChannelHandlerContext) {
                                val quicChannel = connection.nettyChannel as QuicChannel
                                val peerCertificates = (
                                    quicChannel.sslEngine()
                                        ?: throw IllegalStateException("Missing QUIC SSL engine for server channel")
                                    )
                                    .session.peerCertificates
                                val remotePeerId = verifyAndExtractPeerId(peerCertificates)
                                val remotePublicKey = getPublicKeyFromCert(peerCertificates)

                                logger.info("Handshake completed with remote peer id: {}", remotePeerId)

                                connection.setSecureSession(
                                    SecureChannel.Session(
                                        PeerId.fromPubKey(localKey.publicKey()),
                                        remotePeerId,
                                        remotePublicKey,
                                        null
                                    )
                                )

                                // Remove this handler as it's no longer needed
                                ctx.pipeline().remove(this)

                                // Now it's safe to call the connection handler
                                preHandler?.also { visitor -> visitor.visit(connection) }
                                connHandler.handleConnection(connection)

                                super.channelActive(ctx)
                            }

                            @Deprecated("Deprecated in Java")
                            override fun exceptionCaught(ctx: ChannelHandlerContext, cause: Throwable) {
                                logger.error("An error during handshake", cause)
                                ctx.close()
                            }
                        }
                    )
                }
            )
            .streamOption(ChannelOption.ALLOCATOR, allocator)
            .option(ChannelOption.AUTO_READ, true)
            .option(ChannelOption.ALLOCATOR, allocator)
            .initialMaxData(1 shl 20)
            .initialMaxStreamsBidirectional(64)
            .initialMaxStreamDataBidirectionalRemote(1 shl 18)
            .initialMaxStreamDataBidirectionalLocal(1 shl 18)
            .withDiagnosticCongestionOptions()
            .streamHandler(InboundStreamHandler(incomingMultistreamProtocol, protocols))
            .build()
    }

    class QuicMuxerSession(
        val ch: QuicChannel,
        val connection: ConnectionOverNetty,
        val allocator: ByteBufAllocator
    ) : StreamMuxer.Session {

        override fun <T> createStream(protocols: List<ProtocolBinding<T>>): StreamPromise<T> {
            val multistreamProtocol: MultistreamProtocol = MultistreamProtocolV1
            val streamMultistreamProtocol: MultistreamProtocol by lazyVar { multistreamProtocol }
            val multi = streamMultistreamProtocol.createMultistream(protocols)

            val controller = CompletableFuture<T>()

            val stream = ch.newStreamBootstrap()
                .type(QuicStreamType.BIDIRECTIONAL)
                .option(ChannelOption.ALLOCATOR, allocator)
                .handler(
                    nettyInitializer {
                        val stream = createStream(it.channel as QuicStreamChannel, connection, true)
                        val streamHandler = multi.toStreamHandler()
                        streamHandler.handleStream(stream).forward(controller)
                    }
                )
                .create()
                .toCompletableFuture()
                .thenApply {
                    it.attr(STREAM).get()
                }
                .forwardException(controller)

            return StreamPromise(stream, controller)
        }
    }

    class InboundStreamHandler(
        val handler: MultistreamProtocol,
        val protocols: List<ProtocolBinding<*>>
    ) : ChannelInitializer<QuicStreamChannel>() {
        override fun initChannel(ch: QuicStreamChannel) {
            val connection = ch.parent().attr(CONNECTION).get()
            val stream = createStream(ch, connection, false)
            val streamHandler = handler.createMultistream(protocols).toStreamHandler()
            streamHandler.handleStream(stream)
        }
    }

    class NoTokenHandler : QuicTokenHandler {
        override fun writeToken(out: ByteBuf?, dcid: ByteBuf?, address: InetSocketAddress?): Boolean {
            return false
        }

        override fun validateToken(token: ByteBuf?, address: InetSocketAddress?): Int {
            return -1
        }

        override fun maxTokenLength(): Int {
            return 0
        }
    }

    fun udpPortFromMultiaddr(addr: Multiaddr) =
        addr.components.find { p -> p.protocol == UDP }
            ?.stringValue?.toInt() ?: throw Libp2pException("Missing UDP in multiaddress $addr")

    fun fromMultiaddr(addr: Multiaddr): SocketAddress {
        val host = hostFromMultiaddr(addr)
        val port = udpPortFromMultiaddr(addr)
        return InetSocketAddress(host, port)
    }

    override fun localAddress(nettyChannel: Channel): Multiaddr =
        toMultiaddr((nettyChannel as QuicChannel).localSocketAddress()!!)

    override fun remoteAddress(nettyChannel: Channel): Multiaddr =
        toMultiaddr((nettyChannel as QuicChannel).remoteSocketAddress()!!)

    fun toMultiaddr(addr: SocketAddress): Multiaddr =
        MultiaddrUtils.inetSocketAddressToUdpMultiaddr(addr as InetSocketAddress)
            .withComponent(QUICV1)
}
