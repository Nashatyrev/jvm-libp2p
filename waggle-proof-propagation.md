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

## In short

- **Gossip** run cold (proofs in the first slot) matches Kamil within 0.1-0.2 s. One warm-up round
  of the same load makes it 0.6-0.8 s faster than his.
- **Waggle** at first matched only with one proof per committee and fell 2.3 s behind with four.
  The cause was ours, not the protocol's: each small message left in a packet of its own, and
  deep send queues behind 50 Mbit/s uplinks served chunks after the requester had given up.
  Packing the writes, one announcement clock per node and a 4-message send queue per connection
  bring it to within 0.0-0.3 s of Kamil at every load, with fewer bytes than his. Warm-up changes
  it by at most 0.15 s.
- With both sides warm, gossip is faster at the median (1.7 against 2.7 s with four proofs per
  committee), Waggle has the tighter tail with one or two proofs per committee, and it sends a
  third of the bytes. Kamil has
  Waggle ahead at every load; whether his gossip is as warm as ours is the open question.
- **Announce and pull** of whole proofs, which leads Kamil's updated report, runs on our Waggle at
  1.75 / 2.45 s warm with four proofs per committee and one copy per host: the best p95 we have.
  Kamil's version opens a stream per request; ours done that way is 0.6-0.9 s slower, all of it
  round trips. Both sides negotiate every stream in one round trip (multistream-select `V1`);
  with a 0-RTT negotiation (`-Dlibp2p.multistream.lazy=true`, as rust-libp2p's `V1Lazy`) the
  stream version gets two thirds of the way back to Waggle. The last third is quiche sending
  several proofs to one peer in turns, one stream each; sent one after another, a stream per
  request matches Waggle (1.74 / 2.56 against 1.74 / 2.53 s). Its twice as many small packets cost
  nothing. Putting announcements and requests ahead of proofs (QUIC stream priority) gains at most
  0.1 s, within the spread of repeated runs.
- **Latency**: our six-continent model averages 146 ms one way, the paths of Kamil's Shadow
  network 70 ms. On leansim's own country latencies our numbers sit at or below his, except his
  own protocol warm: cold it matches him, warm it gains 0.15 s where his gains 0.7 s, which we
  cannot yet explain.
- **Gossip duplicates**: Kamil's gossip sends ~7 copies at every load, ours 4-6. Running his code
  on our network shape shows why: rust-libp2p hands every forward to quinn at once, so IDONTWANT
  never cancels one, while ours waits for the QUIC stream to be writable and drops queued forwards
  when IDONTWANT comes. Without that wait ours sends his 7.
- **His gossip's tail**: the same back-pressure patched into his rust gossipsub cuts his copies
  from 6.1 to 2.9 and his p95 by 1.0 s (1,008 hosts). The rest of the gap is mesh size: rust
  grafts a new subscriber only below D_low, so his meshes average 6.7 peers against our 8.6.
  With both changed his gossip matches ours (1.36 / 2.38 against 1.33 / 2.15 s).

## All strategies side by side

Four proofs per committee, 1,000 hosts, seed 42, warm unless marked; seconds from the release to
ready, p50 / p95. Where a cell has two values, they are repeated runs of the same configuration,
about 0.1 s apart at p95. "Copies" is bytes written by the protocol over one copy of every proof to
every host (UDP bytes are 1.13-1.27 times one copy for announce and pull). Kamil's column is his
report: Shadow, 3,713 hosts, his country latencies. Pieces on Waggle is the leanVM proof broadcast
EIP draft, since renamed Woof.

| | our six continents (146 ms) | leansim countries (70 ms) | Kamil | copies |
|---|---|---|---|---|
| gossip, mesh 8, cold | 2.31 / 3.57 | 1.78 / 2.85 | 2.31 / 3.73 | |
| gossip, mesh 8 | 1.74 / 2.99 | 1.33 / 2.30 | 1.67 / 3.17 | ours 4.1-4.2, his 6.7 |
| gossip, mesh 4 | 2.05 / 3.39 | 1.73 / 2.83 | 1.77 / 3.14 | ours 3.8 |
| his gossip with back-pressure and graft to D (his code, 1,008 hosts) | | 1.36 / 2.38 | | 3.0 |
| pieces on Waggle (Woof), tuned, cold | 2.84 / 3.24 | 2.28 / 2.72 | | 1.26 |
| pieces on Waggle (Woof), tuned | 2.69 / 3.19 | 2.17 / 2.70 | 2.43 / 2.87 | ours 1.27, his 1.68-1.81 |
| announce and pull, stream per request (V1), cold | 2.96 / 4.21 | 2.10 / 3.16 | 2.12 / 3.28 | |
| announce and pull, stream per request (V1) | 2.44 / 3.40; 2.39 / 3.38 | 1.95 / 2.89 | 1.43 / 2.03 | 1.00 |
| same, 0-RTT negotiation | 1.88 / 2.89; 1.92 / 2.84 | 1.42 / 2.34; 1.44 / 2.30 | | 1.00 |
| same, 0-RTT, proofs one after another | 1.74 / 2.56; 1.78 / 2.65 | 1.37 / 2.17 | | 1.00 |
| announce and pull, Waggle topics, cold | 2.10 / 2.91 | 1.60 / 2.22 | | 1.00 |
| announce and pull, Waggle topics | 1.74 / 2.53; 1.75 / 2.45 | 1.32 / 1.99; 1.30 / 1.87 | | 1.00 |
| same, control at urgency 2 | 1.72 / 2.43 | 1.29 / 1.94 | | 1.00 |

- Announce and pull on long-lived Waggle streams has the best p95 on both latency models, with
  one copy per host; cold it beats every other cold variant, and warm gossip, at p95. Warm gossip
  matches its median.
- Of the 0.7 s at the median and 0.9-1.0 s at p95 by which a stream per request (Kamil's design) trails
  it on our model, 0-RTT negotiation recovers 0.56 / 0.51 s and sending the proofs for one peer
  one after another 0.14 / 0.33 s. On leansim's latencies 0-RTT is worth less, as it saves round
  trips, and the stream variant stays 0.2-0.3 s behind at p95.
- Pieces on Waggle has the slowest median and changes little with warm-up.
- In our runs Kamil's own stream per request is slower than in his report when warm; cold they
  agree. Why his gains 0.7 s from warm-up and ours 0.15 s, we cannot explain yet.

## Setup

| | Kamil (Shadow) | here (dc simulator) |
|---|---|---|
| hosts | 3,713 | 1,000 (all cases) and 3,713 (one proof per committee) |
| classes | 671 supernodes 1,000/1,000 Mbps, 3,042 regular 50 up / 100 down | the same shares: 18.1% supernodes |
| connections | ~33 per host | ~34 per host |
| latency | country-to-country, no jitter | the simulator's 6-continent matrix |
| proofs | 16 committees x 1/2/4 producers, 200,000 B each, released at once | the same; producers distinct hosts, 85% supernodes (54/64 in the report) |
| transport | rust-libp2p QUIC | jvm-libp2p QUIC (quiche) |
| warm-up | rounds before the measured one | none ("cold"), or one round of the same load 12 s earlier ("warm") |
| ready | a complete proof of every committee | the same |
| bytes | written to QUIC streams | `app`: gossip bytes, or Waggle metadata and pieces; `udp`: raw datagrams |

The 3,713-host runs with two and four proofs per committee did not fit the Mac Studio's 512 GB,
so the full matrix is at 1,000 hosts with every class scaled by the same share.

## Results

Seconds from the release until a host is ready; app MB sent per host and its multiple of one copy
of every proof. Kamil's figures are the same seed at 3,713 hosts. All runs delivered every proof to
every host. Every row, with seed 43 and per-host UDP bytes: `docs/waggle-proof-propagation/summary.csv`.
The two seeds agree within 0.1 s; the 3,713-host runs land within 0.3 s of the 1,000-host ones.

### Four proofs per committee, seed 42

| | p50 | p95 | p99 | last | app MB (x) |
|---|---|---|---|---|---|
| Kamil, gossip | 2.31 | 3.73 | 4.65 | 8.13 | 92.2 (7.2) |
| gossip, cold | 2.31 | 3.57 | 4.18 | 5.38 | 56.3 (4.4) |
| gossip, warm | 1.74 | 2.99 | 3.49 | 4.41 | 53.2 (4.2) |
| Kamil, Waggle | 2.66 | 3.10 | 3.33 | 3.75 | 23.2 (1.81) |
| Waggle as first run, cold | 4.93 | 5.70 | 6.13 | 6.80 | 30.6 (2.40) |
| Waggle as first run, warm | 4.94 | 5.54 | 5.74 | 6.28 | 30.6 (2.39) |
| Waggle tuned, cold | 2.84 | 3.24 | 3.40 | 3.92 | 16.1 (1.26) |
| Waggle tuned, warm | 2.69 | 3.19 | 3.32 | 3.60 | 16.2 (1.27) |

### By load, seed 42: p50 / p95

| proofs / committee | Kamil gossip | gossip cold | gossip warm | Kamil Waggle | Waggle first run | Waggle tuned cold | Waggle tuned warm |
|---|---|---|---|---|---|---|---|
| 1 | 2.31 / 3.16 | 2.35 / 3.07 | 1.52 / 2.24 | 1.46 / 1.84 | 1.87 / 2.05 | 1.66 / 2.07 | 1.66 / 2.00 |
| 2 | 2.32 / 3.40 | 2.39 / 3.52 | 1.64 / 2.65 | 1.80 / 2.09 | 2.93 / 3.22 | 2.10 / 2.41 | 2.10 / 2.45 |
| 4 | 2.31 / 3.73 | 2.31 / 3.57 | 1.74 / 2.99 | 2.66 / 3.10 | 4.93 / 5.70 | 2.84 / 3.24 | 2.69 / 3.19 |

Bytes, as multiples of one copy: gossip 4.2-5.7 (Kamil 7.1-7.2), tuned Waggle 1.26-1.51 (Kamil
1.68-1.81). We count Waggle metadata as its 16 bytes, not the 48-byte object id and framing around
it, which is under 0.7 MB per host here.

## Why Waggle fell behind, and what closed the gap

All on 200 hosts, four proofs per committee, cold, seed 42: the same shape as at 1,000 hosts, in
two minutes on the Mac Studio. Each row adds to the one marked above it.

| change | p50 | p95 | UDP (x) | duplicate chunks / host | UDP packets / host |
|---|---|---|---|---|---|
| as first run | 4.80 | 5.52 | 3.60 | 4,317 | 214,000 |
| one announcement clock per node | 4.57 | 5.19 | 3.38 | 4,070 | 191,000 |
| one write per stream per event-loop task | 4.80 | 5.48 | 3.56 | 4,292 | 204,000 |
| both | 4.27 | 4.73 | 3.06 | 3,854 | 99,000 |
| both, send queue 256 messages per connection | 3.96 | 4.46 | 2.56 | 2,679 | 83,000 |
| both, queue 64 | 3.66 | 4.23 | 2.10 | 1,479 | 70,000 |
| both, queue 32 | 3.42 | 4.00 | 1.90 | 1,031 | 66,000 |
| both, queue 16 | 3.12 | 3.60 | 1.72 | 730 | 59,000 |
| both, queue 8 | 2.92 | 3.35 | 1.57 | 476 | 54,000 |
| **both, queue 4 ("tuned")** | **2.78** | **3.14** | **1.49** | **324** | **51,000** |
| both, queue 2 | 2.74 | 3.05 | 1.44 | 233 | 50,000 |

**Small messages in packets of their own.** jvm-libp2p's QUIC stream hands every write to quiche
and sends packets right away; flushing does nothing. Every announcement (one per aggregate and peer
every 50 ms) and every request left in a packet of its own and drew an ACK: a regular host sent
139,000 ACK-only packets and 31,000 other small ones against 28,000 of 600 bytes or more. Quinn, which
rust-libp2p uses, packs whatever is pending into each packet. Waggle now frames its messages itself
and writes those queued for a stream in one event-loop task as one buffer. That alone changes
nothing while each aggregate announces on its own 50 ms clock; with one clock per node
(`ProofBroadcastConfig.alignAnnouncements`, within the EIP's "MAY wait up to `ANNOUNCE_INTERVAL`"),
the announcements to a peer leave together and the packets halve.

**Deep send queues.** Waggle's connection queue allowed 5,000 messages. A regular host's 50 Mbit/s
uplink fell seconds behind, so 59-63% of requests timed out after 550 ms and went to another peer,
while the first peer still sent the chunk: as many duplicate chunks arrived as were needed. A small
queue does three things: a host whose queue to a peer is full drops the chunks it cannot send in
time, stops announcing to that peer so it stops drawing requests, and a requester cannot push more
requests into a link that is already full. Duplicates fall from 3,854 to 324 per host. How deep
the send queues are in Kamil's implementation, we do not know.

What did not help:

| change | p50 | p95 | UDP (x) | duplicate chunks / host |
|---|---|---|---|---|
| first run, requesting from the peer with the fewest requests open over all aggregates | 4.75 | 5.46 | 3.57 | 4,232 |
| first run, a 2 s request timeout | 4.62 | 5.70 | 2.56 | 1,036 |
| both, serving and pushing only while fewer than 4-32 messages are queued to the peer | 3.93-4.01 | 4.35-4.61 | 2.06-2.21 | 438-943 |
| both, announcing only while fewer than 16 are queued | 3.29 | 3.74 | 2.12 | 2,203 |
| both, the two at 16 | 3.36 | 3.89 | 1.76 | 831 |

Holding back serves alone leaves the requests coming, and each one ignored costs the requester a
timeout; the announcements are what steer requests away from a busy host. The engine-level versions
were removed again; the Waggle queue limit does all three things at once.

## Warm-up

Kamil runs warm-up rounds before the measured one. Here, `-Ddc.proof.warmup=N` runs the same load
N times before it, 12 s apart and with producers of their own; ready times, counters and bytes
cover the measured round only.

| 200 hosts, four proofs per committee | no warm-up | one round | two rounds |
|---|---|---|---|
| Waggle tuned, p50 / p95 | 2.77 / 3.19 | 2.64 / 3.03 | 2.59 / 2.99 |
| gossip, p50 / p95 | 2.00 / 3.28 | 1.40 / 2.44 | 1.31 / 2.63 |

One round does most of it. Gossip gains 0.6-0.8 s at every load, as it sends 200 kB messages down
each mesh link, which cold congestion windows hold back; Waggle sends 3 kB pieces to many peers and
gains at most 0.15 s. Warm-up does not close the first run's gap: the untuned Waggle runs as slowly
warm as cold.

So our cold gossip is what matches Kamil's numbers. Either his gossip does not warm up the way ours
does (what his warm-up rounds send, how many, how long before the measured one, and whether quinn
keeps the congestion windows over the gap), or his gossip is slower for another reason, such as
rust-libp2p's gossipsub or the country latencies. That decides which side is faster at the
median, and is worth asking him.

## Gossip with mesh 4, and every producer a supernode

Kamil also ran gossip with mesh 3/4/6, with four proofs per committee only. Seed 42, warm unless
marked; app bytes as multiples of one copy:

| proofs / committee | mesh 4 p50 / p95 | (x) | mesh 8 p50 / p95 | (x) | Waggle tuned p50 / p95 |
|---|---|---|---|---|---|
| 1 | 1.73 / 2.28 | 3.9 | 1.52 / 2.24 | 5.1 | 1.66 / 2.00 |
| 2 | 1.85 / 2.76 | 4.0 | 1.64 / 2.65 | 4.6 | 2.10 / 2.45 |
| 4 | 2.05 / 3.39 | 3.8 | 1.74 / 2.99 | 4.2 | 2.69 / 3.19 |
| 4, cold | 2.66 / 3.79 | 4.0 | 2.31 / 3.57 | 4.4 | 2.84 / 3.24 |

Mesh 4 is 0.2-0.3 s slower than mesh 8 and sends a little less. Cold, it again lands where Kamil's
mesh-4 run does (2.58 / 4.19 s, 5.6x).

With every producer a supernode instead of 85% (four proofs per committee, warm):

| | 85% supernodes p50 / p95 | all supernodes p50 / p95 |
|---|---|---|
| Waggle tuned | 2.69 / 3.19 | 2.68 / 3.18 |
| gossip, mesh 8 | 1.74 / 2.99 | 1.61 / 2.79 |
| gossip, mesh 4 | 2.05 / 3.39 | 1.97 / 3.22 |

Waggle does not notice; gossip gains 0.1-0.2 s, as the first hop of each whole proof leaves on a
1 Gbit/s uplink rather than a 50 Mbit/s one.

## Where gossip's duplicates come from

Kamil's whole-proof gossip sends 7.1-7.2 copies at every load; ours sends 5.5 with one proof per
committee and fewer as the load grows (4.4 with four). Is his IDONTWANT off? His code says no: the
patched rust gossipsub in leansim sends IDONTWANT for messages over 1,000 bytes, as the report
states, and even drops forwards still queued for a peer when its IDONTWANT arrives. What does
differ is the heartbeat: his gossip configs use 300 ms, ours 700 ms, and rust gossips to 6 peers
per heartbeat (D_lazy) where jvm uses D, 8.

One proof per committee, cold, mesh 8, seed 42; app bytes as multiples of one copy:

| variant | p50 / p95 | (x) |
|---|---|---|
| ours: heartbeat 700 ms, IHAVE to 8, IDONTWANT on | 2.39 / 3.11 | 5.5 |
| IDONTWANT off | 2.55 / 3.47 | 9.6 |
| heartbeat 300 ms | 2.30 / 3.02 | 6.3 |
| heartbeat 300 ms, IHAVE to 6 (Kamil's settings) | 2.27 / 3.01 | 6.0 |
| no IHAVE at all | 2.39 / 3.04 | 3.6 |
| Kamil | 2.31 / 3.16 | 7.2 |
| four proofs, heartbeat 300 ms, IHAVE to 6 | 2.12 / 3.31 | 3.9 |
| four proofs, Kamil | 2.31 / 3.73 | 7.2 |

Without IDONTWANT we would send 9.6 copies, more than Kamil, so "off" does not fit. Pulls after
IHAVE cost us about 1.9 copies; his 300 ms heartbeat adds a few tenths of a copy to that. Neither
explains why his count stays at 7.2 as the load grows while ours falls.

### The cause: our gossip waits for the transport, his does not

To find out, we ran Kamil's own code (leansim branch `feature/seacast-proofs`, commit 80b5dbb,
Shadow 3.3 in Docker on the Mac Studio) on a network matched to ours: 400 hosts, 18.1%
supernodes at 1000/1000 Mbit/s, the rest at 50 up / 100 down, about 34 connections each, 85% of
producers supernodes, cold. Both sides got the same counters, per host and proof: mesh forwards
queued, forwards skipped because the peer had sent IDONTWANT, forwards already queued and dropped
when IDONTWANT came, and IWANT answers. The leansim side is
[leansim-diag.patch](docs/waggle-proof-propagation/leansim-diag.patch), summed by
[leansim-gossipstats.py](docs/waggle-proof-propagation/leansim-gossipstats.py).

| 400 hosts, cold | copies | forwards | skipped (IDONTWANT) | dropped from queue | IWANT answers |
|---|---|---|---|---|---|
| Kamil, one proof per committee | 7.2 | 5.9 | 0.00 | 0.00 | 1.3 |
| Kamil, four | 7.1 | 5.9 | 0.00 | 0.01 | 1.2 |
| ours with his heartbeat and IHAVE fan-out, one | 6.0 | 6.7 | 1.3 | 2.5 | 2.3 |
| ours, four | 3.9 | 6.3 | 1.6 | 4.2 | 1.8 |
| ours writing every forward at once, one | 7.5 | 7.0 | 1.2 | 1.4 | 2.4 |
| ours writing every forward at once, four | 6.6 | 7.0 | 0.8 | 2.2 | 1.8 |

In Kamil's runs IDONTWANT never stops anything: his hosts receive one from nearly every mesh peer,
but always after the forward has left the gossipsub layer. rust-libp2p hands every forward
straight to quinn, which takes it into a send buffer of up to ~10 MB per connection however full
the congestion window is; from there IDONTWANT cannot reach it. Our gossip takes the next message
off its queue only while the stream is writable, and quiche reports a stream writable only while
the congestion window has room. Behind a busy 50 Mbit/s uplink our forwards wait in gossip's own
queue, where an IDONTWANT drops them: 2.5 forwards per host and proof with one proof per
committee, 4.2 with four, and more as the load grows. That is why our count falls with load and his
does not.

With `-Dlibp2p.p2pservice.ignoreWritability=true` our gossip writes every forward at once, as
rust-libp2p does, and sends 7.5 and 6.6 copies instead of 6.0 and 3.9: Kamil's 7.2 and 7.1, to
within the heartbeat and IHAVE details. The back-pressure costs no speed (four proofs per
committee: 2.10 / 3.63 s with it, 2.17 / 3.41 s without). The last-in, first-out send queue in his
gossipsub handler plays no part: the queue is always empty, because quinn takes everything.

One more effect of quinn's buffers on his byte counts: "MB written to QUIC streams" includes
copies still waiting in a send buffer. With four proofs per committee his hosts receive 2.8
duplicates per proof by the end of a 12 s run while their peers wrote 6.1 more copies than one.

## Announce and pull on Waggle

In Kamil's updated report, measured in the second slot, plain announce and pull of whole proofs
beats every other strategy: with four proofs per committee 1.43 / 1.48 s at the median and 2.03 /
2.07 s at p95 (two seeds), at 1.02 copies. His protocol, from `announce_pull` in
`src/node/subnet_proof_run.rs`:

- a host that holds a proof (its producer at the release, anyone else once it has the whole
  proof) announces it to every connected peer, and to peers that connect later;
- a host that lacks it fetches the whole proof from one announcer at a time, the first one first;
  later announcers wait as fallbacks, tried when a fetch fails or times out (10 s);
- a host serves every fetch it gets, without limit.

Kamil's version does not use Waggle: it runs on rust-libp2p's `request_response` (CBOR, protocol
`/leansim/subnet-proof-bench/1`), so every announcement and every fetch opens a QUIC stream of
its own, negotiates the protocol with multistream-select (one round trip) and reads one answer.

`-Ddc.proof.mode=pull` runs the same protocol in
[DcAnnouncePull](examples/dc/src/main/kotlin/io/libp2p/example/dc/proofbroadcast/DcAnnouncePull.kt),
over either of two transports (`-Ddc.proof.pullTransport`):

- `waggle` (default): announcements, fetches and "missing" answers on one application-driven
  Waggle topic, proofs on another, each a long-lived stream per connection; a host serves the
  fetches on one connection in order;
- `streams`: as Kamil, one libp2p stream per request (`/leanvm/proof-pull/1`), negotiated the
  same way, answered and closed; answers to several fetches go out side by side.

Waggle topics, first:

1,000 hosts, seed 42 unless marked; app bytes as multiples of one copy:

| proofs / committee | warm p50 / p95 | (x) | cold p50 / p95 | Kamil warm | Kamil cold |
|---|---|---|---|---|---|
| 1 | 2.45 / 4.21 | 1.00 | | | 2.99 / 3.84 |
| 2 | 2.05 / 3.13 | 1.00 | | | 2.45 / 3.33 |
| 4 | 1.75 / 2.45 | 1.00 | 2.10 / 2.91 | 1.43 / 2.03 | 2.12 / 3.28 |
| 4, seed 43 | 1.83 / 2.66 | 1.00 | | 1.48 / 2.07 | 2.15 / 3.29 |

Every host fetches each proof exactly once (64 fetches per host with four proofs per committee, a
failed fetch every 25 hosts, 0.02-0.11 duplicates per host). More producers make it faster, not
slower: a host needs one proof per committee and takes the first that reaches it. With four
proofs per committee and both networks warm it beats our gossip at p95 (2.45 against 2.99 s) for
a quarter of the bytes, and our tuned Waggle by 0.9 s. Cold it matches Kamil; warm it is 0.3-0.4 s
behind him, as is our gossip behind his at p50. One proof per committee has a long tail: a regular
producer serves its 34 peers one after another at 50 Mbit/s, 32 ms each.

One stream per request, as Kamil's, is slower, and further from him:

| 1,000 hosts, seed 42 | Waggle topics | stream per request | Kamil |
|---|---|---|---|
| warm, four proofs per committee | 1.75 / 2.45 | 2.39 / 3.38 | 1.43 / 2.03 |
| warm, four, seed 43 | 1.83 / 2.66 | 2.62 / 3.61 | 1.48 / 2.07 |
| warm, two | 2.05 / 3.13 | 2.87 / 3.97 | |
| warm, one | 2.45 / 4.21 | 3.38 / 4.64 | |
| cold, four | 2.10 / 2.91 | 2.96 / 4.21 | 2.12 / 3.28 |

Both fetch each proof once; the streams send 1.7 times the UDP packets, most of them under 80
bytes (negotiation, acknowledgements, stream ends). Serving proofs one after another rather than
in turns (`-Ddc.proof.pullSequential=true`: 2.39 / 3.29 s) and Kamil's flow-control windows of 15
MB per connection and 10 MB per stream (`-Dlibp2p.quic.initialMaxData=15000000
-Dlibp2p.quic.initialMaxStreamData=10000000`: 2.42 / 3.35 s, Waggle topics 1.73 / 2.48 s) change
nothing. What a stream per request costs is round trips: a host's announcement reaches a peer
1.5 round trips after it got the proof rather than half of one, and a fetch waits 2 round trips
for its first byte rather than 1. That is 2 more round trips per hop, and Kamil pays them too.

Neither side has 0-RTT negotiation. Kamil's build (libp2p-swarm 0.45.1, multistream-select
0.13.0) negotiates every outbound stream with multistream-select `V1`, the default: the dialer
sends the header and its protocol in one go and waits for the echo before writing the request.
rust-libp2p's 0-RTT variant, `V1Lazy`, is opt-in (`with_substream_upgrade_protocol_override`), and
leansim does not opt in. jvm-libp2p does the same as `V1`, measured per request at 200 hosts, one
proof per committee, cold (mean round trip about 290 ms): opening a stream until the request can
be written takes 50 / 295 / 545 ms (p10 / p50 / p90), exactly what a tiny acknowledgement takes
afterwards (50 / 295 / 495 ms). A `V1Lazy`-style negotiation would remove the 2 extra round trips
per hop, which is what keeps Waggle's long-lived streams ahead.

`-Dlibp2p.multistream.lazy=true` gives jvm-libp2p that negotiation: an initiator proposing a
single protocol settles on it at once and its first write follows the proposal, while a small
handler checks and drops the responder's echo (`Negotiator.LazyRequesterHandler`; the responder
side and the wire are unchanged). Negotiation then takes 0 ms, and a stream per request comes
most of the way back:

| 1,000 hosts, seed 42 | Waggle topics | stream, V1 | stream, 0-RTT | Kamil (V1) |
|---|---|---|---|---|
| warm, four proofs per committee | 1.75 / 2.45 | 2.39 / 3.38 | 1.92 / 2.84 | 1.43 / 2.03 |
| warm, four, seed 43 | 1.83 / 2.66 | 2.62 / 3.61 | 2.06 / 3.18 | 1.48 / 2.07 |
| warm, two | 2.05 / 3.13 | 2.87 / 3.97 | 2.16 / 3.58 | |
| warm, one | 2.45 / 4.21 | 3.38 / 4.64 | 2.41 / 4.82 | |
| cold, four | 2.10 / 2.91 | 2.96 / 4.21 | 2.42 / 3.48 | 2.12 / 3.28 |
| warm, four, latencies x 0.42 | 1.18 / 1.77 | 1.59 / 2.42 | 1.30 / 2.21 | 1.43 / 2.03 |

Kamil's runs pay the round trips too: with `V1Lazy` his announce and pull would be faster still.

### Where a stream per request loses the rest

With 0-RTT negotiation a stream per request is still 0.15 s behind Waggle topics at the median
and 0.35 s at p95, and it sends almost twice the UDP packets (53,800 per host against 28,900,
nearly all the extra ones under 80 bytes). To see where the time goes, the runner splits every
hop of the measured round (a host fetching a proof from one announcer) into three legs:

- **announcement**: from the server holding the proof until the host hears it announce;
- **request**: from the host sending its fetch until the server reads it;
- **transfer**: from then until the whole proof has arrived.

A host fetches from the first announcer at once, so there is no wait between the announcement
and the request. Proofs take 3.1 hops on average, 4 at p90. With
`-Ddc.proof.pullTransport=waggle_announce` announcements go on a Waggle topic and fetches on a
stream each; `-Ddc.proof.pullControlUrgency=2` puts announcement and fetch streams ahead of
proofs on the same connection.

1,000 hosts, four proofs per committee, warm, seed 42, 0-RTT on every stream variant except V1.
Legs are for hops from regular servers (50 Mbit/s up), mean / p90 in ms:

| | p50 / p95 s | UDP packets / host | announcement | request | transfer | whole hop |
|---|---|---|---|---|---|---|
| Waggle topics | 1.74 / 2.53 | 28,900 | 157 / 263 | 233 / 465 | 1,361 / 2,611 | 1,751 / 3,105 |
| stream per request, V1 | 2.44 / 3.40 | 48,500 | 455 / 747 | 535 / 868 | 1,157 / 2,416 | 2,150 / 3,732 |
| stream per request | 1.88 / 2.89 | 53,800 | 158 / 264 | 229 / 441 | 1,703 / 3,430 | 2,092 / 3,893 |
| announcements on Waggle, fetches on streams | 1.92 / 2.92 | 30,200 | 167 / 273 | 237 / 492 | 1,621 / 3,327 | 2,025 / 3,807 |
| stream per request, proofs one after another | 1.74 / 2.56 | 48,400 | 154 / 252 | 435 / 1,187 | 1,197 / 2,347 | 1,787 / 3,223 |
| same, announcements on Waggle | 1.79 / 2.61 | 29,000 | 164 / 272 | 430 / 1,189 | 1,171 / 2,319 | 1,768 / 3,218 |
| proofs one after another, control urgency 2 | 1.78 / 2.61 | 53,300 | 158 / 264 | 216 / 380 | 1,468 / 2,840 | 1,842 / 3,310 |
| same, announcements on Waggle | 1.77 / 2.55 | 28,800 | 166 / 273 | 228 / 436 | 1,327 / 2,543 | 1,721 / 3,030 |

- **V1 costs a round trip on two legs.** Announcements and requests each arrive about 300 ms
  later than with 0-RTT, one round trip in our model.
- **With 0-RTT, announcements and requests arrive as fast as on Waggle.** Only the transfer is
  slower: 340 ms on average and 0.8 s at p90 from regular servers, 30 ms from supernodes.
- **The extra packets cost nothing.** They come from the announcement streams (a stream opened,
  echoed, answered and closed per announcement, 2,177 per host). With announcements on Waggle the
  packets are back at Waggle's count, but the time stays where it was (1.92 / 2.92 s).
- **The cause is how quiche schedules streams.** Each answer is a stream of its own, and quiche
  sends streams of the same urgency on a connection in turns. When a host fetches several proofs
  from the same server, they interleave, and each arrives when nearly all of them have. A host
  passes a proof on only once it holds all of it, so every hop pays. Waggle sends the proofs for
  a peer one after another on the data topic's stream.
- **Serving proofs one after another closes the gap.** Non-incremental proof streams
  (`-Ddc.proof.pullSequential=true`) bring a stream per request to 1.74 / 2.56 s, level with
  Waggle. quiche then sends every non-incremental stream before any incremental one, so fetches
  wait behind proofs (request p90 1.19 s instead of 0.47). Raising the control streams' urgency
  only moves that wait from the request leg to the transfer: the hop takes the same time, and the
  server's uplink is the queue either way.
- **What is left is noise.** Waggle topics on the same configuration gave 1.75 / 2.45 s in an
  earlier run and 1.74 / 2.53 s here; all variants that send proofs one after another land within
  that spread.

So on our latency model a stream per request is as fast as long-lived Waggle streams once it
negotiates in 0-RTT and serves the proofs for one peer one after another. On leansim's country
latencies it is not quite (next section): 1.37 / 2.17 s against 1.30-1.32 / 1.87-1.99 s.
Whether quinn, which Kamil's runs use, also sends same-priority streams in turns, we have not
checked; if it does, his stream per request pays the same cost. Announcements on a stream each
and fetches on Waggle topics (`stream_announce`) failed fetches and received duplicates (p50
3.16 s); we left that variant out.

### Announcements and requests ahead of proofs

The opposite layout keeps announcements and requests on one long-lived stream above proofs.
`WaggleTopicConfig.sendUrgency` sets the QUIC urgency a node sends a Waggle topic's messages with;
`-Ddc.proof.pullControlUrgency=2` applies it to the control topic, so announcements, fetches and
"missing" answers go before proofs (urgency 3) on every connection. With
`-Ddc.proof.pullTransport=waggle_control` the control stays on that topic and a server pushes
each proof it serves on a stream of its own, one after another with `pullSequential`.

Same setup as above, seed 42 unless marked. Legs from regular servers, mean / p90 in ms:

| | p50 / p95 s | request | transfer | whole hop |
|---|---|---|---|---|
| Waggle topics | 1.74 / 2.53 (earlier 1.75 / 2.45) | 233 / 465 | 1,361 / 2,611 | 1,751 / 3,105 |
| Waggle topics, control at urgency 2 | 1.72 / 2.43 | 221 / 406 | 1,377 / 2,658 | 1,756 / 3,136 |
| Waggle topics, seed 43 | 1.85 / 2.59 (earlier 1.83 / 2.66) | 235 / 466 | 1,362 / 2,643 | 1,761 / 3,167 |
| Waggle topics, control at urgency 2, seed 43 | 1.82 / 2.53 | 224 / 404 | 1,367 / 2,649 | 1,752 / 3,150 |
| control on Waggle, each proof pushed on a stream, one after another | 1.80 / 2.62 | 445 / 1,248 | 1,157 / 2,307 | 1,769 / 3,227 |
| same, control at urgency 2 | 1.75 / 2.53 | 224 / 422 | 1,367 / 2,644 | 1,758 / 3,119 |

Priority helps little. On Waggle topics the control stream already takes turns with a single data
stream, so it had half the connection to itself; priority trims the request tail (p90 465 to
406 ms) and the ready times by at most 0.05-0.1 s, on both seeds within the spread of repeated
runs. With proofs pushed one after another, priority saves the requests from waiting behind
proofs, and the result is level with Waggle topics.

Whatever the layout, a hop from a regular server takes about 1.75 s on average. Priority decides
where a request waits, on its own connection or in the server's queue, not how long the hop
takes: the server's 50 Mbit/s uplink is shared by its ~34 connections, and stream priority orders
only the streams within one of them. Our guess is that requests which arrive sooner put more
proofs in flight at a server at once, so each takes longer; we have not measured that.

### Latency explains the rest

Our six-continent model has a mean one-way latency between peers of 146 ms (round trip about
290 ms); the country-based latencies of Kamil's Shadow runs, measured on a 400-host network his
code generated, came out at first at 61 ms (p90 121 ms), from a sample of its paths. Measured
over all paths of two 3,713-host graphs (next section), they are 70 ms, so the scale of 0.42
used here makes his network somewhat faster than it is (70 ms would be 0.48); the next section,
on his latencies by country, supersedes these runs. With every latency scaled by 0.42
(`-Ddc.latencyScale=0.42`), four proofs per committee, seed 42:

| | warm | cold | Kamil warm | Kamil cold |
|---|---|---|---|---|
| announce and pull, Waggle topics | 1.18 / 1.77 | | 1.43 / 2.03 | 2.12 / 3.28 |
| announce and pull, stream per request | 1.59 / 2.42 | 1.88 / 2.73 | 1.43 / 2.03 | 2.12 / 3.28 |
| gossip, mesh 8 | 1.51 / 2.66 | | 1.67 / 3.17 | 2.31 / 3.73 |

Scaled this way, our implementation of his protocol lands within 0.15 s of him at the median
(0.4 s at p95, on 1,000 hosts against his 3,713), and on Waggle topics it is 0.25 s faster than
his. Latency mattered more for announce and pull than for gossip because it pays more round trips
per hop; this is also why our gossip looked relatively better against it under the default model.

## On leansim's latencies by country

`-Ddc.proof.latency=leansim` replaces the six continents with leansim's 16 countries, hosts placed
by its weights ([DcLeansimCountries](examples/dc/src/main/kotlin/io/libp2p/example/dc/DcLeansimCountries.kt)).
The topology stays ours (one router per region). A country pair's latency is what leansim's Shadow
setup gives on average: its report runs link every host to ~50 random others with the country
table's latency and route over the shortest path, so latencies are those of paths, not of the
table. Measured with leansim's own code on two 3,713-host graphs
([leansim-country-latency.py](docs/waggle-proof-propagation/leansim-country-latency.py)): 70 ms
one way on average (the table alone 60 ms; our six continents 146 ms); within a country more
than the table, as two hosts of one country are rarely linked directly (United States 53 ms
against 23 ms).

Four proofs per committee, 1,000 hosts, seed 42, warm unless marked:

| | ours | Kamil, 3,713 hosts |
|---|---|---|
| gossip, mesh 8 | 1.33 / 2.30 (4.1x) | 1.67 / 3.17 (6.7x) |
| gossip, mesh 8, cold | 1.78 / 2.85 | 2.31 / 3.73 |
| gossip, mesh 4 | 1.73 / 2.83 | 1.77 / 3.14 |
| pieces on Waggle (tuned) | 2.17 / 2.70 | 2.43 / 2.87 |
| same, cold | 2.28 / 2.72 | |
| announce and pull, Waggle topics | 1.30 / 1.87 (rerun 1.32 / 1.99) | |
| same, cold | 1.60 / 2.22 | |
| same, control at urgency 2 | 1.29 / 1.94 | |
| announce and pull, stream per request | 1.95 / 2.89 (seed 43: 1.98 / 2.80) | 1.43 / 2.03 |
| same, cold | 2.10 / 3.16 | 2.12 / 3.28 |
| same, 0-RTT negotiation | 1.44 / 2.30 (rerun 1.42 / 2.34) | |
| same, 0-RTT, proofs one after another | 1.37 / 2.17 | |

On his latencies our numbers sit at or below his, the network being a quarter of his size,
except his own protocol warm: cold it matches him, warm it gains 0.15 s where his gains 0.7 s.
Sending proofs one after another helps a stream per request less here than on our latency model
and leaves it 0.2-0.3 s behind Waggle topics at p95; our guess is that its fetches waiting behind
proofs weigh more when round trips are short, which we have not run. Control priority on Waggle
topics makes no difference beyond the 0.1 s between repeated runs.
His warm-up rounds reuse the producers (`--rounds`); ours draw new ones, but reusing them
(`-Ddc.proof.sameProducers=true`) changes little (1.86 / 2.86 s).

### Kamil's gossip at 1,000 hosts, in Shadow

His code (`subnet-proof-campaign.py --modes gossipsub --rounds 2`, leansim at 80b5dbb plus
[a patch](docs/waggle-proof-propagation/leansim-diag.patch) for counters and these network
options) on a synthetic network shaped like the report's: 1,008 hosts, 183 supernodes at
1000/1000 Mbit/s, the rest 50 up / 100 down, 33.6 connections per host, countries by his weights,
a degree-50 Shadow graph, mesh 4/8/12, heartbeat 300 ms, IDONTWANT above 1,000 bytes, 85% of
producers supernodes. One run, 42 minutes of Shadow on the Mac Studio. Four proofs per committee,
p50 / p95 / p99 / last:

| | all | supernodes | regular | copies |
|---|---|---|---|---|
| Kamil's code, 1,008 hosts, warm | 1.51 / 4.25 / 6.38 / 7.44 | 0.84 / 3.44 | 1.60 / 4.32 | 6.1 |
| Kamil's code, 1,008 hosts, cold | 2.29 / 3.96 / 5.75 / 7.49 | 1.73 / 3.27 | 2.46 / 4.10 | 7.1 |
| Kamil's report, 3,713 hosts, warm | 1.67 / 3.17 | | | 6.7 |
| ours, his latencies and gossip settings, warm | 1.33 / 2.15 / 2.65 / 3.21 | 0.78 / 1.49 | 1.42 / 2.25 | 3.8 |
| same, every forward written at once | 1.53 / 2.60 / 2.96 / 4.62 | 0.88 / 1.60 | 1.66 / 2.63 | 6.8 |

"Copies" are bytes written to QUIC streams (ours: app bytes) over one copy. Ours with his gossip
settings: heartbeat 300 ms, IHAVE to 6, IDONTWANT above 1,000 bytes, the warm-up with the same
producers.

At the median the two implementations agree once ours, like rust-libp2p, hands every forward to
the transport at once: 1.53 against 1.51 s, 6.8 against 6.1 copies. The tails do not: his p95 is
4.25 s against our 2.60, his p99 6.4 against 3.0, and even supernodes wait up to 3.4 s at p95 in
his run against 1.6 s in ours. In his runs each host has, by the end of the 8 s after the release,
received only half the copies its peers wrote (3.5 duplicates per proof against 7.4 written): the
rest is still queued in quinn's buffers behind 50 Mbit/s uplinks, and so, it seems, are some
first copies. Five of his 1,008 hosts were not ready 8 s after the release. His 1,000-host tail is
longer than his 3,713-host one (3.17 s), which uses his node map rather than this synthetic network;
we have one seed.

### Back-pressure in his gossipsub

The vendored gossipsub in leansim already keeps forwards in a per-peer queue with their message
ids, and drops them from it when the peer's IDONTWANT arrives. It never gets the chance because
quinn accepts every write: the stream window is 10 MB and the connection window 15 MB.
[leansim-backpressure.patch](docs/waggle-proof-propagation/leansim-backpressure.patch) (on top of
the diag patch; leansim branch `backpressure` on the Mac Studio) gates quinn the way quiche gates
us. Before each write, the libp2p-quic stream sets its connection's send window to the congestion
window plus a headroom (`quic_send_window_headroom_bytes`, `--quic-headroom` in the campaign
script). quinn counts sent-but-unacknowledged and written-but-unsent bytes against that window, so a
write that would overfill the congestion window waits. The gossipsub handler keeps the next forward
in its queue until then. The patch also replaces the handler's last-in, first-out queue with two
first-in, first-out ones: everything that is not a forward first, then forwards. That mirrors ours,
where control parts ride on the next write.

Same 1,008-host network and settings as above, warm, four proofs per committee, p50 / p95 / p99 /
last:

| | all | supernodes | regular | copies | ready |
|---|---|---|---|---|---|
| Kamil's code | 1.51 / 4.25 / 6.38 / 7.44 | 0.84 / 3.44 | 1.60 / 4.32 | 6.1 | 1,003 |
| with back-pressure, headroom 64 KB | 1.65 / 3.24 / 4.19 / 5.43 | 0.85 / 3.19 | 1.72 / 3.25 | 2.9 | 1,008 |
| ours, his latencies and gossip settings | 1.33 / 2.15 / 2.65 / 3.21 | 0.78 / 1.49 | 1.42 / 2.25 | 3.8 | |

Per host and proof, with back-pressure: 1.5 forwards skipped because IDONTWANT came before they
were queued, 2.9 dropped from the queue (0.00 and 0.14 before), 1.9 duplicates received (3.5).
Regular hosts write 25 MB each instead of 68, supernodes 90 instead of 123. The p95 falls by 1.0 s
and the p99 by 2.2 s, and every host is ready. The median rises by 0.14 s, all of it on regular
hosts. A bigger mesh recovers it, as the next section shows.

400 hosts, otherwise the same, varying only what the patch changes:

| 400 hosts, warm | p50 / p95 / last | copies | skipped | dropped from queue |
|---|---|---|---|---|
| Kamil's code | 1.53 / 4.30 / 7.56 (396 of 400 ready) | 5.9 | 0.00 | 0.11 |
| first-in, first-out queue only | 1.43 / 4.38 / 6.08 (395) | 6.0 | 0.05 | 0.10 |
| back-pressure, headroom 0 | 1.37 / 2.65 / 5.41 | 2.8 | 1.61 | 2.48 |
| headroom 64 KB | 1.39 / 2.88 / 5.11 | 2.8 | 1.46 | 2.58 |
| headroom 256 KB | 1.42 / 2.85 / 4.83 | 3.1 | 1.08 | 2.76 |

At 400 hosts the median improves too. The queue order alone changes nothing, since the queue stays
empty. The headroom matters little between 0 and 256 KB. With back-pressure his gossip sends fewer
copies than ours (2.8-2.9 against 3.8), but his p95 is still about 1 s longer. Every number here
comes from one seed.

### What is left of the gap: mesh size

The rest of the gap is mesh size. His hosts average 6.2 mesh peers per topic (6.7 at 1,008 hosts),
while ours average 8.6. leansim subscribes each node to its topics before it dials anyone. When a
peer's subscription arrives, rust-libp2p grafts that peer only while the mesh has fewer than D_low
(4) peers. The heartbeat also tops the mesh up only below D_low. A mesh that starts empty therefore
fills to D_low, and grows beyond it only when peers graft into it. Ours subscribes after it has
connected, and joining a topic grafts D (8) peers.

The patch adds a `subscription_graft_to_mesh_n` switch (`--graft-to-d` in the campaign script). With
it, a new subscriber is grafted while the mesh has fewer than D peers, and his mesh averages 9.2-9.3.

| warm, p50 / p95 | all | supernodes | regular | copies | mesh |
|---|---|---|---|---|---|
| 1,008 hosts: Kamil's code | 1.51 / 4.25 | 0.84 / 3.44 | 1.60 / 4.47 | 6.1 | 6.7 |
| back-pressure | 1.65 / 3.24 | 0.85 / 3.19 | 1.72 / 3.25 | 2.9 | 6.7 |
| graft to D | 1.56 / 3.05 | 0.62 / 1.86 | 1.68 / 4.13 | 6.7 | 9.2 |
| back-pressure and graft to D | 1.36 / 2.38 | 0.55 / 1.51 | 1.46 / 2.40 | 3.0 | 9.2 |
| ours | 1.33 / 2.15-2.22 | 0.78 / 1.47-1.49 | 1.42 / 2.25-2.26 | 3.8-4.2 | 8.6 |
| 400 hosts: back-pressure | 1.39 / 2.88 | 0.86 / 2.35 | 1.49 / 2.72 | 2.8 | 6.2 |
| back-pressure and graft to D | 1.27 / 2.36 | 0.54 / 1.41 | 1.39 / 2.42 | 3.0 | 9.3 |
| ours, two runs | 1.38-1.46 / 2.24-2.42 | | | | 8.6 |

The regular hosts' column comes from his `receivers-round1.csv`, and its tail differs slightly from
the table above. The ranges for ours come from two runs of the same configuration, which differ by
up to 0.2 s at p95.

With both changes his gossip matches ours within that spread, and still writes fewer copies (3.0
against 3.8-4.2). Neither change is enough alone:

* With only the bigger mesh, supernodes get their proofs as fast as ours, but regular hosts drown
  in the extra forwards (6.7 copies) and their p95 stays at 4.1 s.
* With only back-pressure, there are too few push paths. A proof that misses a host's mesh waits
  for an IHAVE and an IWANT round trip.

The bigger mesh also brings back the median that back-pressure alone had cost.

We ruled out the following explanations, all at 400 hosts with back-pressure. The patch also has the
switches and counters these runs use: `--quic-initial-window`, `--iwant-all`, and per-round quinn
totals and congestion-window samples in each host's log.

* **Loss.** His connections are not losing more than ours. Shadow blocks a sender's socket instead
  of dropping at the uplink. His regular hosts lose 0.3% of packets in the measured round (about 80
  congestion events each), while ours lose about 5.5% at the 100 ms uplink tail drop of our
  simulator.
* **The initial window.** quinn's CUBIC starts at 12 KB, and half of his connections still had that
  window at the end of the round, because most connections carry little. Starting at 41 KB, as
  ours does (32 packets of 1,280 bytes), gives 1.32 / 2.56 s against 1.39 / 2.88 s. That helps the
  tail, but by much less than the mesh does. With our window at 10 packets, ours gave 1.28 / 2.07 s.
* **IWANT policy.** rust-libp2p sends at most one IWANT per message per heartbeat, and ours asks
  every announcer. Asking every announcer in his code made it worse: 1.43 / 3.05 s, 3.4 copies.

## Reproduce

```
./gradlew :examples:dc:simulation --tests "*DcProofPropagationRunnerTest*" \
  -Ddc.proof.nodes=1000 -Ddc.proof.mode=waggle -Ddc.proof.copies=4 -Ddc.proof.seed=42 \
  -Ddc.proof.alignAnnounce=true -Ddc.proof.queueLimit=4 -Ddc.proof.warmup=1 \
  -Ddc.heap=240g -Ddc.directMemory=260g
```

`-Ddc.proof.mode=gossip` for the gossip side; leave out `alignAnnounce` and `queueLimit` for the
first run's Waggle and `warmup` for a cold network; `-Ddc.proof.d=4 -Ddc.proof.dLow=3 -Ddc.proof.dHigh=6` for mesh 4 and
`-Ddc.proof.superProducers=1.0` for supernode producers only, `-Ddc.proof.mode=pull` for announce and pull
(`-Ddc.proof.pullTransport=streams -Dlibp2p.quic.initialMaxStreams=256` for a stream per request,
`waggle_announce` or `stream_announce` to split announcements and fetches between the two,
`waggle_control` for control on Waggle and each proof pushed on a stream,
`-Ddc.proof.pullSequential=true` to serve proofs one after another, `-Ddc.proof.pullControlUrgency=2`
to put control streams, or the Waggle control topic, ahead of proofs; pull mode always prints the
per-hop legs),
`-Ddc.latencyScale=0.42` or `-Ddc.proof.latency=leansim` for leansim's latencies, `-Dlibp2p.multistream.lazy=true` for 0-RTT negotiation,
`-Dlibp2p.p2pservice.ignoreWritability=true` for gossip that writes every forward at once. The other switches are in the runner's KDoc.
A 1,000-host run takes 1-13 minutes on the Mac Studio, the first run's Waggle up to 26, and peaks
near 320 GB.
