package io.libp2p.multistream

import io.libp2p.core.P2PChannelHandler
import io.libp2p.core.multistream.MultistreamProtocol
import io.libp2p.core.multistream.MultistreamProtocolDebug
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.core.multistream.ProtocolMatcher
import io.libp2p.etc.types.seconds
import java.time.Duration

val DEFAULT_NEGOTIATION_TIME_LIMIT = 10.seconds

class MultistreamProtocolDebugV1(
    private val negotiationTimeLimit: Duration = DEFAULT_NEGOTIATION_TIME_LIMIT,
    private val preHandler: P2PChannelHandler<*>? = null,
    private val postHandler: P2PChannelHandler<*>? = null,
    private val streamCompression: ProtocolMatcher? = null,
    private val lazyInitiator: Boolean = Negotiator.LAZY_BY_DEFAULT
) : MultistreamProtocolDebug {

    override val version = "1.0.0"

    override fun <TController> createMultistream(bindings: List<ProtocolBinding<TController>>) =
        MultistreamImpl(bindings, preHandler, postHandler, negotiationTimeLimit, streamCompression, lazyInitiator)

    override fun copyWithHandlers(
        preHandler: P2PChannelHandler<*>?,
        postHandler: P2PChannelHandler<*>?
    ): MultistreamProtocol = MultistreamProtocolDebugV1(negotiationTimeLimit, preHandler, postHandler, streamCompression, lazyInitiator)

    /** Offers and accepts `/snappy-stream` compression for the protocols matching [matcher], see [MultistreamImpl.streamCompression]. */
    fun withStreamCompression(matcher: ProtocolMatcher?) =
        MultistreamProtocolDebugV1(negotiationTimeLimit, preHandler, postHandler, matcher, lazyInitiator)

    /** Settles on a single proposed protocol without a round trip, see [Negotiator.LazyRequesterHandler]. */
    fun withLazyInitiator(lazy: Boolean = true) =
        MultistreamProtocolDebugV1(negotiationTimeLimit, preHandler, postHandler, streamCompression, lazy)
}
