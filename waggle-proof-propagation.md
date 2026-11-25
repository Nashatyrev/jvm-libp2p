# Committee proofs on Waggle vs gossip: a jvm-libp2p check of Kamil's numbers

Kamil Salakhiev's leansim report "Propagating committee proofs: four strategies compared"
(kamilsa/leansim, `leansim-html/reports/proof-propagation-report.html`, 23 Nov 2026) compares four
ways of spreading 200 kB leanVM proofs to every host. This branch reruns two of them in the dc
simulator, to see whether our numbers come out more or less the same:

- **whole proof on gossip**: each proof is one message on a global gossip topic, mesh 4/8/12
- **pieces on Waggle**: the "Fast leanVM Proof Broadcast" EIP draft, 64 Merkle pieces, the root
  signature only while a peer may lack it, push to 2 peers for 250 ms, announcements coalesced
  over 50 ms, rarest-first requests from 100 ms with one open per peer and a 550 ms timeout

The Waggle side is `io.libp2p.waggle.proofbroadcast.ProofBroadcast` (branch `waggle-proof-broadcast`),
a port of the Lighthouse implementation (kamilsa/lighthouse `leanvm-proof-broadcast`) on top of an
application-driven Waggle topic. The runner is `DcProofPropagationRunnerTest`.

## Setup

| | Kamil (Shadow) | here (dc simulator) |
|---|---|---|
| hosts | 3,713 | 1,000 (all cases) and 3,713 (one proof per committee) |
| classes | 671 supernodes 1,000/1,000 Mbps, 3,042 regular 50 up / 100 down | the same shares: 18.1% supernodes |
| connections | ~33 per host | ~34 per host |
| latency | country-to-country, no jitter | the simulator's 6-continent matrix |
| proofs | 16 committees x 1/2/4 producers, 200,000 B each, released at once | the same; producers distinct hosts, 85% supernodes (54/64 in the report) |
| transport | rust-libp2p QUIC | jvm-libp2p QUIC (quiche) |
| ready | a complete proof of every committee | the same |
| bytes | written to QUIC streams | `app`: gossip bytes, or Waggle metadata and pieces; `udp`: raw datagrams |

The 3,713-host runs with two and four proofs per committee did not fit the Mac Studio's 512 GB,
so the full matrix is at 1,000 hosts with every class scaled by the same share.

## Results

Seconds from the release until a host is ready; MB sent per host and its multiple of one copy of
every proof. Kamil's figures are the same seed (42 / 43) at 3,713 hosts. All runs delivered every
proof to every host.

### Whole proof on gossip, mesh 4/8/12

| proofs / committee | seed | p50 | p95 | p99 | last | app MB (x) | Kamil p50 | p95 | p99 | last | MB (x) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 42 | 2.35 | 3.07 | 3.47 | 3.77 | 17.5 (5.5) | 2.31 | 3.16 | 3.46 | 4.53 | 22.9 (7.2) |
| 1 | 43 | 2.37 | 3.17 | 3.50 | 3.64 | 18.3 (5.7) | 2.30 | 3.05 | 3.44 | 4.08 | 22.6 (7.1) |
| 2 | 42 | 2.39 | 3.52 | 3.99 | 4.40 | 31.9 (5.0) | 2.32 | 3.40 | 3.89 | 5.53 | 45.8 (7.2) |
| 2 | 43 | 2.45 | 3.65 | 4.03 | 4.78 | 33.1 (5.2) | 2.40 | 3.59 | 4.21 | 6.06 | 45.8 (7.2) |
| 4 | 42 | 2.31 | 3.57 | 4.18 | 5.38 | 56.3 (4.4) | 2.31 | 3.73 | 4.65 | 8.13 | 92.2 (7.2) |
| 4 | 43 | 2.48 | 3.91 | 4.72 | 5.36 | 57.2 (4.5) | 2.38 | 3.83 | 5.02 | 7.88 | 90.6 (7.1) |
| 1 (3,713 hosts) | 42 | 2.65 | 3.34 | 3.62 | 4.22 | 17.9 (5.6) | 2.31 | 3.16 | 3.46 | 4.53 | 22.9 (7.2) |

### Pieces on Waggle

| proofs / committee | seed | p50 | p95 | p99 | last | app MB (x) | Kamil p50 | p95 | p99 | last | MB (x) |
|---|---|---|---|---|---|---|---|---|---|---|---|
| 1 | 42 | 1.87 | 2.05 | 2.12 | 2.23 | 5.9 (1.83) | 1.46 | 1.84 | 2.13 | 2.33 | 5.5 (1.72) |
| 1 | 43 | 1.88 | 2.05 | 2.15 | 2.26 | 5.8 (1.82) | 1.44 | 1.85 | 2.10 | 2.56 | 5.5 (1.72) |
| 2 | 42 | 2.93 | 3.22 | 3.39 | 3.56 | 12.8 (1.99) | 1.80 | 2.09 | 2.40 | 2.67 | 10.8 (1.68) |
| 2 | 43 | 2.94 | 3.27 | 3.40 | 3.56 | 12.7 (1.99) | 1.79 | 2.10 | 2.38 | 2.75 | 10.7 (1.67) |
| 4 | 42 | 4.93 | 5.70 | 6.13 | 6.80 | 30.6 (2.40) | 2.66 | 3.10 | 3.33 | 3.75 | 23.2 (1.81) |
| 4 | 43 | 4.96 | 5.72 | 6.19 | 6.80 | 30.7 (2.40) | 2.66 | 3.10 | 3.32 | 3.66 | 23.1 (1.81) |
| 1 (3,713 hosts) | 42 | 1.95 | 2.15 | 2.23 | 2.32 | 5.8 (1.82) | 1.46 | 1.84 | 2.13 | 2.33 | 5.5 (1.72) |

All rows with per-host UDP bytes: `docs/waggle-proof-propagation/summary.csv`. The two seeds agree
within 0.1 s, and the 3,713-host runs land within 0.3 s of the 1,000-host ones.

## What matches and what does not

**Gossip matches.** p50, p95 and p99 are within 0.1-0.2 s of Kamil's at every load. Our last host
is earlier (5.4 against 8.0 s with four proofs per committee), and we send less: 4.4-5.7 times one
copy against his 7.1-7.2. Not investigated; the mesh, IDONTWANT and the byte basis all differ in
detail.

**Waggle matches with one proof per committee and falls behind as load grows.** With one proof
per committee, p95 is 0.2 s behind his and the bytes are 1.82 against 1.72 times one copy. With
two, p50 is 1.1 s behind; with four, 2.3 s, and only 17% of hosts are ready by 4 s against all of
his. Our Waggle gets slower with load much faster than his: from one to four proofs per committee
its p95 grows 3.7 s, his 1.25 s. Gossip and Waggle therefore swap places at four proofs here,
where in his runs Waggle wins at every load.

## Why Waggle falls behind here

Counters at 200 hosts, four proofs per committee (the same shape as at 1,000):

- **Request retries.** 63% of chunk requests time out (550 ms) and go to another peer: 9,800
  requests per host for 4,080 chunks needed, and 4,270 duplicate chunks received per host. With a
  2 s timeout, duplicates fall to 1,040 and the bytes to 1.56 times one copy, below Kamil's, but
  p50 stays at 4.6 s. The retries cost bytes, not the latency.
- **Announcements.** 104,000 per host: every aggregate announces to its ~34 peers every 50 ms while
  its chunks arrive, each in its own QUIC packet (213,000 UDP packets per host). The 64 aggregates
  keep separate 50 ms clocks, so their announcements do not leave together, and quiche sends each
  stream write right away where quinn packs nearby writes into one packet. Announcing every 250 ms
  cuts them to 41,000 and brings p50 forward by 0.8 s, still far from 2.66 s.
- **Regular uplinks.** A regular host sends 42 MB of UDP with four proofs per committee, 6.7 s of a
  50 Mbit/s uplink. Requests go to whichever peer that has the chunk has the fewest outstanding
  requests, and 82% of peers are regular hosts, so most chunks are served from the slowest uplinks.

Kamil's Waggle strategy is leansim's own (`src/node/subnet_proof_waggle.rs`), with the same
parameters; the report says the piece formats were not committed yet, so its code could not be
compared. Ours follows the Lighthouse code.

## Reproduce

```
./gradlew :examples:dc:simulation --tests "*DcProofPropagationRunnerTest*" \
  -Ddc.proof.nodes=1000 -Ddc.proof.mode=waggle -Ddc.proof.copies=4 -Ddc.proof.seed=42 \
  -Ddc.heap=240g -Ddc.directMemory=260g
```

`-Ddc.proof.mode=gossip` for the gossip side; the other switches are in the runner's KDoc. A
1,000-host run takes 2-13 minutes on the Mac Studio and peaks near 320 GB.
