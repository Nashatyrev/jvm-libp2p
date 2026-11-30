package io.libp2p.waggle

import io.libp2p.etc.types.WBytes
import java.time.Duration

/**
 * Dissemination parameters for one topic.
 *
 * @param publishFanout the number of subscribed peers, chosen at random, that a
 *   [Waggle.publish] call sends to
 * @param gossipFanout the number of other subscribed peers, chosen at random, that a
 *   node advertises its updated metadata to after receiving data
 * @param sendUrgency over QUIC, the RFC 9218 urgency (0-7, lower first) this node sends the
 *   topic's messages to a subscriber with; `null` leaves the transport's default
 * @param sendIncremental over QUIC, whether streams of the same urgency take turns with this one
 */
data class WaggleTopicConfig(
    val publishFanout: Int = 50,
    val gossipFanout: Int = 50,
    val sendUrgency: Int? = null,
    val sendIncremental: Boolean = true
) {
    init {
        require(publishFanout > 0) { "publishFanout must be positive" }
        require(gossipFanout > 0) { "gossipFanout must be positive" }
        require(sendUrgency == null || sendUrgency in 0..7) { "sendUrgency must be between 0 and 7" }
    }
}

/**
 * Configuration of a [Waggle] instance. Defaults match the Rust reference
 * implementation (sigp/waggle).
 *
 * @param maxConnectionQueueLimit the maximum number of messages queued for sending on
 *   one connection. When it is reached, further messages to that connection are
 *   dropped and [WaggleEvent.FullQueue] is reported
 * @param maxTopicSubscriptions the maximum number of topics a remote peer may subscribe
 *   to on one connection
 * @param maxProtobufSize the maximum size of a single message on the wire
 * @param maxCachedObjects the maximum number of published objects per topic kept for
 *   reconciliation with peers. The least recently published object is evicted first
 * @param objectLifetime how long a published object, and what is known about the
 *   peers' views of it, is kept after it was last published or heard about
 * @param topicWhitelist when set, remote subscriptions to any other topic are refused
 * @param topicConfigs dissemination parameters per topic
 * @param defaultTopicConfig dissemination parameters for topics not in [topicConfigs]
 */
data class WaggleConfig(
    val maxConnectionQueueLimit: Int = 5000,
    val maxTopicSubscriptions: Int = 50,
    val maxProtobufSize: Int = 64 * 1024,
    val maxCachedObjects: Int = 100,
    val objectLifetime: Duration = Duration.ofSeconds(60),
    val topicWhitelist: Set<WBytes>? = null,
    val topicConfigs: Map<WBytes, WaggleTopicConfig> = emptyMap(),
    val defaultTopicConfig: WaggleTopicConfig = WaggleTopicConfig()
) {
    init {
        require(maxConnectionQueueLimit > 0) { "maxConnectionQueueLimit must be positive" }
        require(maxTopicSubscriptions > 0) { "maxTopicSubscriptions must be positive" }
        require(maxProtobufSize > 0) { "maxProtobufSize must be positive" }
        require(maxCachedObjects > 0) { "maxCachedObjects must be positive" }
        require(!objectLifetime.isNegative && !objectLifetime.isZero) { "objectLifetime must be positive" }
    }

    fun topicConfig(topic: WBytes): WaggleTopicConfig = topicConfigs[topic] ?: defaultTopicConfig
}
