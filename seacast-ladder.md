# SEACAST, built up card by card: a jvm-libp2p reproduction of the ladder

Csaba Kiraly's [SEACAST](https://ethresear.ch/t/26167) turns whole-message gossipsub into a fast,
lean broadcast for a 1 MiB payload by adding 17 mechanisms ("cards") one at a time. Its Figure 3
shows each step as receiver p99 latency against bytes received per node. This prototype adds the same
cards in the same order on jvm-libp2p's QUIC simulator and takes the same measurement at every rung.

**Result:** the ladder reproduces. Each card moves latency and copies the same way it does in the
paper, and the end points land close:

- All-home: tier 4 (rung 16) reaches **650 ms / 1.70 copies**, against the paper's 630 ms / 1.7.
- Datacenter builder: rung 17 reaches **456 ms / 2.10**, against 410 ms / 2.1.
- Home builder: rung 17 reaches **649 ms / 2.12**, against 580 ms / 2.1.

The two notable gaps are below: rungs 11–13 cost us 80–155 ms where the paper loses about 40, and from
rung 2 on our mixed networks run 30–240 ms slower at the tiers (most at rung 2, 50–130 ms at 5–17).

![SEACAST ladder: this prototype against the paper's Figure 3, three networks](docs/seacast-ladder/ladder.png)

Blue is this prototype (all-home: median of 3 seeds, whiskers min–max), orange the paper. The paper's
tier points are exact (its Table 1); its other rungs are read off the published image (about ±15 ms,
±0.05 copies). Green is jvm-libp2p's real gossipsub v1.2 with the whole message, as a rung 0 cross-check.
The second row zooms on rungs 5–17.

## Setup

Same as the paper's Figure 3 wherever it is stated:

- **Graph:** 500 nodes on a random 70-regular graph. A gossipsub mesh with D = 8 runs inside it,
  with DLazy 6, gossip factor 0.25, a 700 ms heartbeat and a 3-heartbeat gossip window.
- **Latency:** 5 regions (EU 35 %, NA east 20 %, NA west 10 %, Asia 25 %, rest 10 %), mean one-way
  about 56 ms.
- **Links:** home 50 Mbit/s up, 100 down, with FQ-CoDel queues. The mixed networks put 20 % of nodes
  on 1 Gbit/s; the builder is either a home node or one of the fast ones.
- **Payload:** 1 MiB compressed to 746 KB, 6 payloads 12 s apart. The first is cold and not counted.
- **Chunks:** K = 64 chunks of about 11.7 KB from rung 1. From rung 6 the code doubles them to
  N = 128, and a node completes at any K of them.
- **Metrics:**
  - p99 is the nearest-rank p99 over receivers, per warm payload, then the median of the 5 payloads.
  - Copies are bytes of whole frames received until the last node completes, divided by 746 KB. This
    is how go-gossipsub counts RPCs; frames still in flight are not counted.
- **Transport rule:** a chunk is handed to the transport only while less than about one chunk is
  unsent (§7.3). This uses Netty stream writability with a one-chunk write-buffer watermark.

## All-home: every rung

Ours: median of seeds 1–3 (p99 range in brackets). Paper: Table 1 for **tiers**, the image otherwise.

| Rung | Card added | Ours p99 (ms) | Ours copies | Paper p99 (ms) | Paper copies |
|---|---|---|---|---|---|
| **0** | whole message | 6747 (5567–7694) | 3.48 | **6300** | **4.4** |
| 1 | segmentation | 1926 (1906–2996) | 7.09 | ~1975 | ~7.3 |
| **2** | batch (tier 1) | 1285 (1275–1343) | 7.51 | **1260** | **6.5** |
| 3 | announce, not push | 975 (965–1033) | 4.69 | ~1100 | ~4.9 |
| 4 | the phase | 971 (959–990) | 3.51 | ~1060 | ~3.8 |
| **5** | discipline (tier 2) | 923 (922–981) | 2.24 | **870** | **2.0** |
| **6** | RS code (tier 3) | 682 (642–713) | 2.41 | **710** | **2.5** |
| 7 | bitmaps | 690 (678–762) | 2.31 | ~690 | ~2.45 |
| 8 | cancel | 697 (674–725) | 2.30 | ~677 | ~2.40 |
| 9 | rarest at pop | 726 (666–737) | 2.31 | ~665 | ~2.37 |
| 10 | decode claim | 707 (662–723) | 2.22 | ~675 | ~2.25 |
| 11 | push budget of two | 784 (767–814) | 1.67 | ~720 | ~1.73 |
| 12 | projection | 819 (811–874) | 1.70 | ~710 | ~1.70 |
| 13 | striped publishing | 862 (823–873) | 1.83 | ~720 | ~1.69 |
| 14 | static window | 671 (670–676) | 1.75 | ~660 | ~1.75 |
| 15 | paced gossip | 685 (681–689) | 1.73 | ~680 | ~1.75 |
| **16** | furthest behind first (tier 4) | 650 (650–657) | 1.70 | **630** | **1.7** |

## Mixed networks: the tiers

The paper reports only the tiers for these; we ran every rung (seed 1, see the chart).

| Rung | Home builder: ours | Home builder: paper | DC builder: ours | DC builder: paper |
|---|---|---|---|---|
| 0 | 3465 ms / 3.30 | 4200 / 3.4 | 2072 / 3.14 | 1800 / 3.4 |
| 2 | 1268 / 7.22 | 1030 / 6.2 | 1085 / 6.36 | 870 / 5.7 |
| 5 | 937 / 2.25 | 830 / 2.0 | 827 / 2.24 | 730 / 2.0 |
| 6 | 791 / 2.45 | 660 / 2.6 | 579 / 2.48 | 550 / 2.8 |
| 17 | 649 / 2.12 | 580 / 2.1 | 456 / 2.10 | 410 / 2.1 |

## Where we differ, and why

- **Rungs 11–13 are slower than in the paper.**
  - The paper's image puts 11–13 about 40 ms behind rung 10. Ours are 80–155 ms behind on all-home, and
    30–80 ms on the home-builder network. The DC-builder network shows almost none of it.
  - All three cards remove pushes: budget 3 → 2, then skip pushes the receiver will get anyway,
    then spread the source's pushes over all connections. Fewer pushes leave more chunks for the
    200 ms IWANT round.
  - Without the static window (card 14), a node pushes as fast as the transport accepts. So each
    push queues behind everything already sent, and the last chunks reach the slowest nodes late.
    The static window brings us back within 10 ms of the paper.
  - Our guess: our transport queues slightly more ahead of each chunk than the paper's model. That
    puts the cost of pulls before card 14 on us, not on SEACAST.
- **Rung 0 copies: 3.5 against 4.4.**
  - We count whole frames; gossipsub sends an IWANT answer as one 746 KB frame. Counting raw stream
    bytes instead (partial IWANT answers included) gives 7.8 (seed 1).
  - The paper's 4.4 lies between the two. Its accounting of partial answers is not stated.
  - The real-gossipsub cross-check (green) sees 6.4 s / 4.0 s / 2.2 s, close to the paper's latency
    on all three networks. Counted in UDP bytes, it sees 7–10 copies.
- **Rung 2 copies: 7.5 against 6.5** (and +0.7–1.0 on the mixed networks). The latency matches
  (1285 / 1260 ms). Our guess is that batch rounds push to all 8 mesh peers before IDONTWANT lands
  more often than in the paper's model; we have not checked this.
- **Mixed networks are slower from rung 2: by 215–240 ms at rung 2, 30–130 ms at rungs 5–17.**
  Copies match within 0.35 apart from rung 2. Rung 0 is faster than the paper on the home builder
  (3.5 s vs 4.2 s) and slower on the DC builder (2.1 s vs 1.8 s).
  - We model latency per region pair, with no per-pair jitter, and route through regional routers.
  - Fast nodes in our model are probably further from the slow ones than in the paper's.
- **Seed noise:**
  - Rung 0 varies by about 2 s across seeds (5.6–7.7 s).
  - From rung 6 the three seeds agree within about 50–70 ms, so the gaps above are not noise.

## Code and reproduction

- **Prototype:** `examples/dc/src/main/kotlin/io/libp2p/example/dc/seacast/`
  - `LadderConfig` (which cards are on), `LadderNodeProgram` (the protocol),
    `LadderWire` (frames and modelled sizes), `LadderScenario` (network and metrics).
  - `LadderGossipsub` is the real-gossipsub cross-check.
- **Runner:** `SeacastLadderRunnerTest`. One all-home rung takes 1–2 minutes and needs about 16 GB;
  run several JVMs on a large machine. Reproducing these results:

  ```bash
  ./gradlew :examples:dc:simulation --tests "*SeacastLadderRunnerTest.seacast ladder*" \
    -Ddc.heap=24g -Ddc.directMemory=24g -Ddc.seacast.rungs=0-16 -Ddc.seacast.seeds=1,2,3 \
    -Ddc.seacast.networks=all_home -Ddc.seacast.out=../../all-home.csv
  ```

  - For the mixed networks: `-Ddc.seacast.rungs=0-17 -Ddc.seacast.networks=mixed_home_builder,mixed_dc_builder`.
  - For the cross-check: `--tests "*gossipsub whole message*" -Ddc.seacast.gossipsubOut=...`.
- **Data and chart:** `docs/seacast-ladder/data/` has the CSVs and `plot_ladder.py`.

  ```bash
  python docs/seacast-ladder/data/plot_ladder.py ladder.png docs/seacast-ladder/data/{all-home,mixed-home-builder,mixed-dc-builder}.csv --gossipsub docs/seacast-ladder/data/gossipsub.csv
  ```
