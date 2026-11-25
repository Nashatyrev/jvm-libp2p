package io.libp2p.example.dc

import io.libp2p.core.dsl.BuilderJ
import io.libp2p.core.multistream.ProtocolBinding
import io.libp2p.quicsim.program.NodeProgram
import io.libp2p.quicsim.sim.NetworkContext
import io.libp2p.quicsim.sim.SimContext
import io.libp2p.quicsim.sim.SimNodeId
import java.util.concurrent.CompletableFuture

/**
 * Two programs on one node: [primary] (the gossip program) and [companion], sharing the host, its
 * protocols and its connections. The node is complete when both are.
 */
class DcCompositeNodeProgram(
    val primary: NodeProgram,
    val companion: NodeProgram
) : NodeProgram {
    init {
        require(primary.simNodeId == companion.simNodeId) { "programs of different nodes" }
    }

    override val simNodeId: SimNodeId get() = primary.simNodeId

    override fun createProtocols(context: SimContext): List<ProtocolBinding<*>> =
        primary.createProtocols(context) + companion.createProtocols(context)

    override fun modifyBuilder(context: SimContext, builder: BuilderJ) {
        primary.modifyBuilder(context, builder)
        companion.modifyBuilder(context, builder)
    }

    override fun start(simContext: SimContext, networkContext: NetworkContext): CompletableFuture<Unit> =
        primary.start(simContext, networkContext)
            .thenCompose { companion.start(simContext, networkContext) }

    override val completeFuture: CompletableFuture<Unit> by lazy {
        CompletableFuture.allOf(primary.completeFuture, companion.completeFuture).thenApply { }
    }
}
