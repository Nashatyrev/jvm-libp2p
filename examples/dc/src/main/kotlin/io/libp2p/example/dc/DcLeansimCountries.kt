package io.libp2p.example.dc

import io.libp2p.quicsim.scenario.RegionalNetworkDescriptor
import kotlin.time.Duration.Companion.microseconds

/**
 * The latencies of Kamil Salakhiev's leansim Shadow runs, on our regional topology: the 16
 * countries leansim places hosts in, with its host weights ([WEIGHTS], `data/weights.json`), as
 * regions.
 *
 * leansim gives every Shadow link the one-way latency of its two hosts' countries
 * (`data/country_latencies.json`), but in the report's 3,713-host runs a host links to only ~50
 * random others (`topology_degree = 50`) and Shadow routes over the shortest path. [ONE_WAY_MS]
 * is therefore the mean shortest-path one-way latency between hosts of two countries, measured on
 * two such graphs built by leansim's own code (seeds 42 and 43, 600 sources); it is above the
 * country table, most within a country (United States 53 ms against 23 ms), as two hosts of one
 * country are rarely linked directly. Mean over host pairs: 70 ms (59.6 ms in the country table).
 *
 * Our topology joins hosts through one router per region, so a host's access latency is half
 * its country's own latency and a router link the rest; the two pairs for which that comes out
 * below zero (by at most 1.25 ms) get 0.1 ms.
 */
object DcLeansimCountries {
    val COUNTRIES: List<String> = listOf(
        "australia",
        "austria",
        "canada",
        "china",
        "finland",
        "france",
        "germany",
        "hong kong",
        "ireland",
        "japan",
        "netherlands",
        "singapore",
        "south korea",
        "switzerland",
        "united kingdom",
        "united states"
    )

    /** Host weights by country, as leansim draws a host's country. */
    val WEIGHTS: Map<String, Double> = linkedMapOf(
        "australia" to 287.0,
        "austria" to 301.0,
        "canada" to 767.0,
        "china" to 208.0,
        "finland" to 962.0,
        "france" to 1032.0,
        "germany" to 2241.0,
        "hong kong" to 239.0,
        "ireland" to 222.0,
        "japan" to 523.0,
        "netherlands" to 517.0,
        "singapore" to 675.0,
        "south korea" to 314.0,
        "switzerland" to 287.0,
        "united kingdom" to 637.0,
        "united states" to 5031.0
    )

    /** Mean one-way latency in ms between hosts of [COUNTRIES] i and j. */
    val ONE_WAY_MS: Array<DoubleArray> = arrayOf(
        doubleArrayOf(118.9, 160.3, 147.2, 126.2, 144.1, 157.7, 150.4, 81.7, 153.7, 95.2, 151.8, 66.5, 116.4, 146.6, 150.6, 144.8),
        doubleArrayOf(160.3, 32.1, 79.9, 133.6, 20.1, 31.3, 27.9, 114.2, 31.3, 133.1, 24.8, 98.2, 149.0, 30.1, 27.9, 77.2),
        doubleArrayOf(147.2, 79.9, 56.9, 145.7, 73.2, 73.3, 73.4, 113.1, 69.5, 94.6, 67.2, 115.4, 99.5, 75.3, 68.3, 56.0),
        doubleArrayOf(126.2, 133.6, 145.7, 97.1, 118.2, 133.2, 130.1, 62.5, 131.8, 73.2, 126.8, 65.3, 97.4, 130.8, 129.2, 144.5),
        doubleArrayOf(144.1, 20.1, 73.2, 118.2, 3.1, 25.8, 21.6, 111.1, 26.3, 116.1, 18.1, 94.8, 135.1, 22.1, 21.1, 70.1),
        doubleArrayOf(157.7, 31.3, 73.3, 133.2, 25.8, 24.9, 24.8, 113.0, 23.4, 135.2, 20.1, 96.9, 143.2, 26.5, 21.3, 70.3),
        doubleArrayOf(150.4, 27.9, 73.4, 130.1, 21.6, 24.8, 22.1, 103.4, 24.2, 127.4, 18.4, 87.5, 140.4, 25.0, 21.3, 70.4),
        doubleArrayOf(81.7, 114.2, 113.1, 62.5, 111.1, 113.0, 103.4, 30.4, 112.7, 39.4, 110.7, 19.2, 65.6, 99.6, 104.4, 112.4),
        doubleArrayOf(153.7, 31.3, 69.5, 131.8, 26.3, 23.4, 24.2, 112.7, 18.4, 129.7, 17.6, 96.4, 142.4, 25.9, 17.5, 66.5),
        doubleArrayOf(95.2, 133.1, 94.6, 73.2, 116.1, 135.2, 127.4, 39.4, 129.7, 24.0, 128.8, 43.4, 40.2, 123.8, 127.7, 94.5),
        doubleArrayOf(151.8, 24.8, 67.2, 126.8, 18.1, 20.1, 18.4, 110.7, 17.6, 128.8, 12.6, 94.5, 142.1, 21.2, 14.8, 64.1),
        doubleArrayOf(66.5, 98.2, 115.4, 65.3, 94.8, 96.9, 87.5, 19.2, 96.4, 43.4, 94.5, 3.4, 56.1, 83.7, 88.4, 117.8),
        doubleArrayOf(116.4, 149.0, 99.5, 97.4, 135.1, 143.2, 140.4, 65.6, 142.4, 40.2, 142.1, 56.1, 16.1, 136.6, 137.2, 98.9),
        doubleArrayOf(146.6, 30.1, 75.3, 130.8, 22.1, 26.5, 25.0, 99.6, 25.9, 123.8, 21.2, 83.7, 136.6, 26.3, 23.2, 72.4),
        doubleArrayOf(150.6, 27.9, 68.3, 129.2, 21.1, 21.3, 21.3, 104.4, 17.5, 127.7, 14.8, 88.4, 137.2, 23.2, 16.2, 65.2),
        doubleArrayOf(144.8, 77.2, 56.0, 144.5, 70.1, 70.3, 70.4, 112.4, 66.5, 94.5, 64.1, 117.8, 98.9, 72.4, 65.2, 53.3)
    )

    private fun ms(country: String, other: String) =
        ONE_WAY_MS[COUNTRIES.indexOf(country)][COUNTRIES.indexOf(other)]

    /** A link's least latency: the two pairs whose router link would come out below zero get this. */
    private const val MIN_LATENCY_MICROS = 100L

    private fun latency(ms: Double) = (ms * 1000).toLong().coerceAtLeast(MIN_LATENCY_MICROS).microseconds

    val DESCRIPTOR: RegionalNetworkDescriptor<String> = RegionalNetworkDescriptor(
        regions = COUNTRIES,
        routerId = { "router-" + it.replace(' ', '-') },
        routerLatency = { from, to -> latency(ms(from, to) - ms(from, from) / 2 - ms(to, to) / 2) },
        accessLatency = { latency(ms(it, it) / 2) }
    )
}
