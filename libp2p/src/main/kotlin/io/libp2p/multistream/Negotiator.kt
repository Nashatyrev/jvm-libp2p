package io.libp2p.multistream

import io.libp2p.core.multistream.ProtocolMatcher
import io.libp2p.etc.events.ProtocolNegotiationFailed
import io.libp2p.etc.events.ProtocolNegotiationSucceeded
import io.libp2p.etc.util.netty.NettyInit
import io.libp2p.etc.util.netty.StringSuffixCodec
import io.libp2p.etc.util.netty.TotalTimeoutHandler
import io.libp2p.etc.util.netty.nettyInitializer
import io.libp2p.etc.util.netty.protobuf.LimitedProtobufVarint32FrameDecoder
import io.netty.buffer.ByteBuf
import io.netty.buffer.CompositeByteBuf
import io.netty.channel.Channel
import io.netty.channel.ChannelHandlerContext
import io.netty.channel.ChannelInboundHandlerAdapter
import io.netty.channel.ChannelInitializer
import io.netty.channel.SimpleChannelInboundHandler
import io.netty.handler.codec.protobuf.ProtobufVarint32LengthFieldPrepender
import io.netty.handler.codec.string.StringDecoder
import io.netty.handler.codec.string.StringEncoder
import java.time.Duration

/**
 * This exception signals that protocol negotiation errored unexpectedly.
 */
class ProtocolNegotiationException(message: String) : RuntimeException(message)

/**
 * Negotiator offers routines to perform protocol negotiation as an initiator or as a responder.
 *
 * As an initiator, we send the `/multistream/1.0.0` announcement immediately followed by our first proposal. The
 * responder then echoes the protocol to accept, or returns `na` to reject. In the latter case, we propose the
 * next option.
 *
 * As a responder, we also send the `/multistream/1.0.0` announcement immediately, but we await proposals and
 * respond to them based on our known protocols.
 *
 * In all cases, if protocol negotiation succeeds with mutual agreement, we emit the [ProtocolNegotiationSucceeded]
 * user event on the context. If we exhaust all our options without agreement, we emit the [ProtocolNegotiationFailed]
 * event.
 *
 * The negotiation is expected to complete within specified time limit else the connection is closed
 */
object Negotiator {
    private const val MULTISTREAM_PROTO = "/multistream/1.0.0"

    private val MESSAGE_SUFFIX = '\n'
    private val NA = "na"
    private val LS = "ls"

    val MAX_MULTISTREAM_MESSAGE_LENGTH = 1024
    val MESSAGE_SUFFIX_LENGTH = MESSAGE_SUFFIX.toString().toByteArray(Charsets.UTF_8).size
    val MAX_PROTOCOL_ID_LENGTH = MAX_MULTISTREAM_MESSAGE_LENGTH - MESSAGE_SUFFIX_LENGTH

    /**
     * `-Dlibp2p.multistream.lazy=true`: an initiator proposing a single protocol settles on it
     * without waiting for the responder's answer, as rust-libp2p's `V1Lazy` does, so that its first
     * data goes out with the proposal (0-RTT); see [LazyRequesterHandler]. Off by default.
     */
    val LAZY_BY_DEFAULT = System.getProperty("libp2p.multistream.lazy") == "true"

    fun createRequesterInitializer(negotiationTimeLimit: Duration, vararg protocols: String): ChannelInitializer<Channel> =
        createRequesterInitializer(negotiationTimeLimit, LAZY_BY_DEFAULT, *protocols)

    fun createRequesterInitializer(negotiationTimeLimit: Duration, lazy: Boolean, vararg protocols: String): ChannelInitializer<Channel> {
        return nettyInitializer {
            initNegotiator(
                it,
                if (lazy && protocols.size == 1) {
                    LazyRequesterHandler(protocols[0], negotiationTimeLimit)
                } else {
                    RequesterHandler(listOf(*protocols), negotiationTimeLimit)
                }
            )
        }
    }

    fun createResponderInitializer(negotiationTimeLimit: Duration, protocols: List<ProtocolMatcher>): ChannelInitializer<Channel> {
        return nettyInitializer {
            initNegotiator(
                it,
                ResponderHandler(protocols, negotiationTimeLimit)
            )
        }
    }

    fun initNegotiator(ch: NettyInit, handler: GenericHandler) {
        handler.prehandlers.forEach { ch.addLastLocal(it) }
        ch.addLastLocal(handler)
    }

    abstract class GenericHandler(val negotiationTimeLimit: Duration) : SimpleChannelInboundHandler<String>() {
        open val initialProtocolAnnounce: String? = null

        val prehandlers = listOf(
            TotalTimeoutHandler(negotiationTimeLimit),
            LimitedProtobufVarint32FrameDecoder(MAX_MULTISTREAM_MESSAGE_LENGTH),
            ProtobufVarint32LengthFieldPrepender(),
            StringDecoder(Charsets.UTF_8),
            StringEncoder(Charsets.UTF_8),
            StringSuffixCodec(MESSAGE_SUFFIX)
        )

        var headerRead = false

        override fun channelActive(ctx: ChannelHandlerContext) {
            ctx.write(MULTISTREAM_PROTO)
            initialProtocolAnnounce?.also { ctx.write(it) }
            ctx.flush()
        }

        override fun channelRead0(ctx: ChannelHandlerContext, msg: String) {
            if (msg == MULTISTREAM_PROTO) {
                if (!headerRead) {
                    headerRead = true
                } else {
                    throw ProtocolNegotiationException("Received multistream header more than once")
                }
            } else {
                processMsg(ctx, msg)?.also { completeEvent ->
                    // first fire event to setup a handler for selected protocol
                    ctx.fireUserEventTriggered(completeEvent)
                    ctx.pipeline().remove(this@GenericHandler)
                    // DelimiterBasedFrameDecoder should be removed last since it
                    // propagates unhandled bytes on removal
                    prehandlers.asReversed().forEach { ctx.pipeline().remove(it) }
                    // activate a handler for selected protocol
                    ctx.fireChannelActive()
                }
            }
        }

        protected abstract fun processMsg(ctx: ChannelHandlerContext, msg: String): Any?
    }

    class RequesterHandler(val protocols: List<String>, negotiationTimeLimit: Duration) : GenericHandler(negotiationTimeLimit) {
        override val initialProtocolAnnounce = protocols[0]
        var i = 0

        init {
            protocols.forEach { require(it.length <= MAX_PROTOCOL_ID_LENGTH) { "Too long protocol ID: '$it'" } }
        }

        override fun processMsg(ctx: ChannelHandlerContext, msg: String): Any? {
            return when {
                msg == protocols[i] -> ProtocolNegotiationSucceeded(msg)
                i == protocols.lastIndex -> ProtocolNegotiationFailed(protocols.toList())
                else -> {
                    ctx.writeAndFlush(protocols[++i])
                    null
                }
            }
        }
    }

    /**
     * An initiator that proposes [protocol] and settles on it at once, as rust-libp2p's `V1Lazy`:
     * the protocol's handlers take over as soon as the proposal is written, so their first write
     * follows it without a round trip. The responder behaves as with any initiator; its echo of
     * the header and the protocol is checked and dropped by [LazyEchoHandler] before anything
     * else reaches the protocol. If the responder rejects the protocol, the stream fails then.
     */
    class LazyRequesterHandler(val protocol: String, negotiationTimeLimit: Duration) : GenericHandler(negotiationTimeLimit) {
        override val initialProtocolAnnounce = protocol

        init {
            require(protocol.length <= MAX_PROTOCOL_ID_LENGTH) { "Too long protocol ID: '$protocol'" }
        }

        override fun channelActive(ctx: ChannelHandlerContext) {
            super.channelActive(ctx)
            ctx.fireUserEventTriggered(ProtocolNegotiationSucceeded(protocol))
            ctx.pipeline().replace(this, "LazyMultistreamEcho", LazyEchoHandler(protocol))
            prehandlers.asReversed().forEach { ctx.pipeline().remove(it) }
            ctx.fireChannelActive()
        }

        override fun processMsg(ctx: ChannelHandlerContext, msg: String): Any? =
            throw IllegalStateException("A lazy initiator reads no negotiation messages")
    }

    /**
     * Reads the responder's answer to a [LazyRequesterHandler]'s proposal off the raw stream: the
     * multistream header, then the protocol echoed. Passes on whatever follows, then leaves.
     */
    class LazyEchoHandler(protocol: String) : ChannelInboundHandlerAdapter() {
        private val expected = ArrayDeque(listOf(MULTISTREAM_PROTO, protocol))
        private var cumulation: CompositeByteBuf? = null

        override fun channelRead(ctx: ChannelHandlerContext, msg: Any) {
            if (msg !is ByteBuf) {
                ctx.fireChannelRead(msg)
                return
            }
            val buf = cumulation ?: ctx.alloc().compositeBuffer(Int.MAX_VALUE).also { cumulation = it }
            buf.addComponent(true, msg)
            while (expected.isNotEmpty()) {
                val line = readFrame(buf) ?: return
                val want = expected.removeFirst()
                if (line != want + MESSAGE_SUFFIX) {
                    throw ProtocolNegotiationException("Lazy negotiation: expected '$want', got '${line.trim()}'")
                }
            }
            cumulation = null
            ctx.pipeline().remove(this)
            if (buf.isReadable) ctx.fireChannelRead(buf) else buf.release()
        }

        override fun handlerRemoved(ctx: ChannelHandlerContext) {
            if (expected.isNotEmpty()) cumulation?.release()
            cumulation = null
        }

        /** One varint-length-prefixed message, or `null` (nothing consumed) if not all of it is here. */
        private fun readFrame(buf: ByteBuf): String? {
            buf.markReaderIndex()
            var length = 0
            var shift = 0
            while (true) {
                if (!buf.isReadable) {
                    buf.resetReaderIndex()
                    return null
                }
                val b = buf.readByte().toInt()
                length = length or ((b and 0x7f) shl shift)
                if (b and 0x80 == 0) break
                shift += 7
                if (shift > 28 || length > MAX_MULTISTREAM_MESSAGE_LENGTH) throw ProtocolNegotiationException("Lazy negotiation: bad message length")
            }
            if (buf.readableBytes() < length) {
                buf.resetReaderIndex()
                return null
            }
            return buf.readCharSequence(length, Charsets.UTF_8).toString()
        }
    }

    class ResponderHandler(val protocols: List<ProtocolMatcher>, negotiationTimeLimit: Duration) : GenericHandler(negotiationTimeLimit) {
        override fun processMsg(ctx: ChannelHandlerContext, msg: String): Any? {
            return when {
                protocols.any { it.matches(msg) } -> {
                    ctx.writeAndFlush(msg)
                    ProtocolNegotiationSucceeded(msg)
                }
                else -> {
                    ctx.writeAndFlush(NA)
                    null
                }
            }
        }
    }
}
