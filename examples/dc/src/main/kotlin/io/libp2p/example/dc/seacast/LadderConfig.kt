package io.libp2p.example.dc.seacast

import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One rung of the SEACAST ladder: which of its mechanisms ("cards") are on. Rung n has cards 1..n
 * (Figure 3 of "SEACAST: fast, lean broadcast for Ethereum", ethresear.ch/t/26167; card numbers as
 * in the spec, github.com/cskiraly/seacast-spec `protocol.md`).
 *
 * Rung 0 is whole-message gossipsub: the compressed payload as one message, eager push to the mesh,
 * IDONTWANT, heartbeat IHAVE gossip, and an IWANT to every announcer.
 */
data class LadderConfig(
    val rung: Int,
    /** Compressed payload size on the wire. 1 MiB of SSZ compresses to about 746 KB (the posts' number). */
    val payloadBytes: Int = 746_000,
    /** Data chunks K once segmented (card 1): 1 MiB at the default 16 KiB UNIT. */
    val dataChunks: Int = 64,
    /** Gossipsub mesh: D, and stock lazy gossip. */
    val meshDegree: Int = 8,
    val dLazy: Int = 6,
    val gossipFactor: Double = 0.25,
    val heartbeat: Duration = 700.milliseconds,
    /** Heartbeats an id stays announceable in gossip (stock mcache gossip window). */
    val gossipHistory: Int = 3,
    val gossipRetransmission: Int = 3,
    /** Card 3: push budget without the code; card 11 lowers it to [pushBudgetCoded]. */
    val pushBudget: Int = 3,
    val pushBudgetCoded: Int = 2,
    /** Card 17: push budget of nodes whose uplink is at least [fastUplinkBytesPerSecond]. */
    val pushBudgetFast: Int = 6,
    val fastUplinkBytesPerSecond: Long = 500_000_000L / 8,
    /** Card 13: a source at or above this uplink stripes over all its connected peers. */
    val stripeUplinkBytesPerSecond: Long = 1_000_000_000L / 8,
    /** The plotted ladder (Figure 3) stripes at a home builder too. */
    val stripeAtAnyUplink: Boolean = true,
    /** Card 5. */
    val iwantWindow: Duration = 200.milliseconds,
    val retrySlack: Duration = 5.milliseconds,
    val promise: Duration = 400.milliseconds,
    val parkTtl: Duration = 30_000.milliseconds,
    /** Card 12: one other pusher assumed as fast as us. */
    val fanIn: Int = 2,
    /** Card 14: RTT_REF + TARGET, and the chunk size the window counts in. */
    val windowRtt: Duration = 132.milliseconds,
    val windowTimeout: Duration = 500.milliseconds,
    /** Card 16. */
    val guardGrace: Duration = 200.milliseconds,
    val wire: LadderWireSizes = LadderWireSizes()
) {
    fun card(n: Int): Boolean = rung >= n

    val segmented get() = card(1)
    val batch get() = card(2)
    val announce get() = card(3)
    val phase get() = card(4)
    val disciplined get() = card(5)
    val coded get() = card(6)
    val bitmaps get() = card(7)
    val cancel get() = card(8)
    val rarest get() = card(9)
    val decodeClaim get() = card(10)
    val budgetOfTwo get() = card(11)
    val projection get() = card(12)
    val striped get() = card(13)
    val window get() = card(14)
    val paced get() = card(15)
    val furthestBehind get() = card(16)
    val pushByUplink get() = card(17)

    /** Chunks a node needs to rebuild the payload. */
    val k: Int get() = if (segmented) dataChunks else 1

    /** Chunks in the group: twice K with the Reed-Solomon code (card 6). */
    val n: Int get() = if (coded) 2 * k else k

    val chunkDataBytes: Int get() = (payloadBytes + k - 1) / k

    fun pushBudgetOf(uplinkBytesPerSecond: Long): Int = when {
        pushByUplink && uplinkBytesPerSecond >= fastUplinkBytesPerSecond -> pushBudgetFast
        budgetOfTwo -> pushBudgetCoded
        else -> pushBudget
    }

    companion object {
        val CARD_NAMES = listOf(
            "whole message", "segmentation", "batch (tier 1)", "announce, not push", "the phase",
            "discipline (tier 2)", "RS code (tier 3)", "bitmaps", "cancel", "rarest at pop",
            "decode claim", "push budget of two", "projection", "striped publishing", "static window",
            "paced gossip", "furthest behind first (tier 4)", "push by uplink"
        )
    }
}
