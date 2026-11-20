package playground

import io.libp2p.example.dc.seacast.LadderGossipsub
import io.libp2p.example.dc.seacast.LadderNetworkConfig
import io.libp2p.example.dc.seacast.LadderNetworkKind
import io.libp2p.example.dc.seacast.LadderResult
import io.libp2p.example.dc.seacast.LadderScenario
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import java.io.File

/**
 * The SEACAST ladder (Figure 3 of ethresear.ch/t/26167): the broadcast built up one mechanism at a
 * time, from whole-message gossipsub (rung 0) to the fourth tier (16, and 17 with fast nodes),
 * measured as receiver p99 against bytes received per node, in copies of the compressed payload.
 *
 * ```
 * ./gradlew :examples:dc:simulation --tests "*SeacastLadderRunnerTest*" -Ddc.heap=40g -Ddc.directMemory=8g \
 *   -Ddc.seacast.rungs=0-16 -Ddc.seacast.nodes=500 -Ddc.seacast.networks=all_home
 * ```
 *
 * Switches (`-Ddc.seacast.*`): `rungs` (0-16; a list or ranges), `networks` (all_home,
 * mixed_home_builder, mixed_dc_builder), `nodes` (500), `degree` (70), `payloads` (6, the first is
 * cold and not counted), `seeds` (1; several networks per point), `out` (CSV file, appended).
 */
@Tag("simulation")
class SeacastLadderRunnerTest {

    private fun prop(name: String) = System.getProperty("dc.seacast.$name")

    private fun ints(spec: String): List<Int> = spec.split(",").flatMap { part ->
        val p = part.trim()
        if ("-" in p) p.split("-").let { (a, b) -> (a.toInt()..b.toInt()).toList() } else listOf(p.toInt())
    }

    @Test
    fun `seacast ladder`() {
        val rungs = ints(prop("rungs") ?: "0-16")
        val kinds = (prop("networks") ?: "all_home").split(",").map { LadderNetworkKind.valueOf(it.trim().uppercase()) }
        val seeds = ints(prop("seeds") ?: "1")
        val out = File(prop("out") ?: "../../work.dir/seacast/results/ladder.csv").also { it.parentFile.mkdirs() }
        if (!out.exists()) out.writeText("seed,${LadderResult.CSV_HEADER}\n")
        val results = mutableListOf<String>()
        for (kind in kinds) for (seed in seeds) for (rung in rungs) {
            if (rung == 17 && kind == LadderNetworkKind.ALL_HOME) continue // no fast nodes: same as 16
            val net = LadderNetworkConfig(
                kind = kind,
                nodeCount = prop("nodes")?.toInt() ?: 500,
                degree = prop("degree")?.toInt() ?: 70,
                payloads = prop("payloads")?.toInt() ?: 6,
                seed = seed.toLong()
            )
            val r = LadderScenario.run(rung, net)
            println(r)
            val line = "$seed,${r.csv()}"
            out.appendText(line + "\n")
            results += line
        }
        println("\nSUMMARY -> $out\nseed,${LadderResult.CSV_HEADER}")
        results.forEach(::println)
    }

    /** Rung 0 cross-check: jvm-libp2p's real gossipsub with the whole payload, same networks. */
    @Test
    fun `gossipsub whole message`() {
        val kinds = (prop("networks") ?: "all_home").split(",").map { LadderNetworkKind.valueOf(it.trim().uppercase()) }
        val seeds = ints(prop("seeds") ?: "1")
        val out = File(prop("gossipsubOut") ?: "../../work.dir/seacast/results/gossipsub.csv").also { it.parentFile.mkdirs() }
        if (!out.exists()) out.writeText("seed,${LadderResult.CSV_HEADER}\n")
        for (kind in kinds) for (seed in seeds) {
            val net = LadderNetworkConfig(
                kind = kind,
                nodeCount = prop("nodes")?.toInt() ?: 500,
                degree = prop("degree")?.toInt() ?: 70,
                payloads = prop("payloads")?.toInt() ?: 6,
                seed = seed.toLong()
            )
            val r = LadderGossipsub.run(net)
            println("gossipsub: $r")
            out.appendText("$seed,${r.csv()}\n")
        }
    }
}
