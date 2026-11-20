package io.libp2p.example.dc.seacast

import java.util.concurrent.atomic.AtomicLongArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.nanoseconds

/**
 * What the ladder measures, per payload (group) and node. Shared by every node program; each node
 * writes only its own slots, from its own simulator thread.
 */
class LadderRecorder(
    val nodeCount: Int,
    val groupCount: Int,
    /** Resolution of the per-group timeline of received bytes, from each group's publish. */
    val bucket: Duration = Duration.parse("10ms"),
    val horizon: Duration = Duration.parse("12s")
) {
    private val bucketCount = (horizon / bucket).toInt() + 1

    /** Bytes received by all nodes together, per group and time bucket after the group's publish. */
    private val chunkTimeline = AtomicLongArray(groupCount * bucketCount)
    private val controlTimeline = AtomicLongArray(groupCount * bucketCount)

    /** Stream bytes received by all nodes, as they arrive (frames still in flight included), per bucket of the run. */
    private val rawTimeline = AtomicLongArray(((horizon * (groupCount + 2)) / bucket).toInt() + 1)

    fun rawReceived(bytes: Long, at: Duration) {
        val b = (at.inWholeNanoseconds / bucket.inWholeNanoseconds).toInt().coerceIn(0, rawTimeline.length() - 1)
        rawTimeline.addAndGet(b, bytes)
    }

    /** Stream bytes received by all nodes in [from, until). */
    fun rawReceived(from: Duration, until: Duration): Long {
        val first = (from.inWholeNanoseconds / bucket.inWholeNanoseconds).toInt().coerceIn(0, rawTimeline.length() - 1)
        val last = (until.inWholeNanoseconds / bucket.inWholeNanoseconds).toInt().coerceIn(0, rawTimeline.length() - 1)
        return (first..last).sumOf { rawTimeline[it] }
    }

    private fun slots() = AtomicLongArray(nodeCount * groupCount)
    private fun at(group: Int, node: Int) = group * nodeCount + node

    /** When the node first held enough chunks to rebuild the payload (ns), or -1. */
    private val completedAtNs = AtomicLongArray(nodeCount * groupCount).also { a -> (0 until a.length()).forEach { a[it] = -1 } }
    private val publishedAtNs = AtomicLongArray(groupCount).also { a -> (0 until a.length()).forEach { a[it] = -1 } }
    private val publisher = AtomicLongArray(groupCount)

    /** Bytes of chunk frames (data + chunk header) received, per group and node. */
    val chunkBytesIn = slots()

    /** Bytes of control frames received, per group and node. */
    val controlBytesIn = slots()
    val chunkBytesOut = slots()
    val controlBytesOut = slots()

    /** Chunk frames received: all, and those whose index the node already held. */
    val chunksIn = slots()
    val duplicateChunksIn = slots()
    val pushedChunksIn = slots()

    /** IWANT indices sent. */
    val asksOut = slots()

    fun published(group: Int, node: Int, at: Duration) {
        publishedAtNs[group] = at.inWholeNanoseconds
        publisher[group] = node.toLong()
    }

    fun completed(group: Int, node: Int, at: Duration) {
        completedAtNs.compareAndSet(at(group, node), -1, at.inWholeNanoseconds)
    }

    fun add(counter: AtomicLongArray, group: Int, node: Int, value: Long) {
        if (group in 0 until groupCount) counter.addAndGet(at(group, node), value)
    }

    fun received(group: Int, node: Int, bytes: Long, chunk: Boolean, at: Duration) {
        if (group !in 0 until groupCount) return
        add(if (chunk) chunkBytesIn else controlBytesIn, group, node, bytes)
        val pub = publishedAtNs[group]
        if (pub < 0) return
        val b = ((at.inWholeNanoseconds - pub) / bucket.inWholeNanoseconds).toInt().coerceIn(0, bucketCount - 1)
        (if (chunk) chunkTimeline else controlTimeline).addAndGet(group * bucketCount + b, bytes)
    }

    /** Chunk and control bytes received by all nodes for [group] until [until] after its publish. */
    fun receivedUntil(group: Int, until: Duration): Pair<Long, Long> {
        val last = (until.inWholeNanoseconds / bucket.inWholeNanoseconds).toInt().coerceIn(0, bucketCount - 1)
        var c = 0L
        var k = 0L
        for (b in 0..last) {
            c += chunkTimeline[group * bucketCount + b]
            k += controlTimeline[group * bucketCount + b]
        }
        return c to k
    }

    fun publisherOf(group: Int): Int = publisher[group].toInt()

    fun publishedAt(group: Int): Duration? = publishedAtNs[group].takeIf { it >= 0 }?.nanoseconds

    /** Completion delay after publish for each receiver of [group]; null for a node that never completed. */
    fun delays(group: Int, nodes: Collection<Int> = (0 until nodeCount).toList()): List<Duration?> {
        val pub = publishedAtNs[group]
        return nodes.filter { it != publisherOf(group) }.map { node ->
            val c = completedAtNs[at(group, node)]
            if (c < 0 || pub < 0) null else (c - pub).nanoseconds
        }
    }

    fun get(counter: AtomicLongArray, group: Int, node: Int): Long = counter[at(group, node)]
}
