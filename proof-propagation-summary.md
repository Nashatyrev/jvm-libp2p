# leanVM proof propagation: gossip, Woof, announce and pull

Short summary. Details, other loads and the six-continent latency model are in
[waggle-proof-propagation.md](waggle-proof-propagation.md).

## Setup

| | our simulator                                                                                  | Kamil's simulator                                                            |
|---|------------------------------------------------------------------------------------------------|------------------------------------------------------------------------------|
| engine | jvm-libp2p dc simulator, QUIC via quiche                                                       | leansim on Shadow, rust-libp2p, QUIC via quinn                               |
| hosts | 1,000                                                                                          | 3,713                                                                        |
| classes | 18.1% supernodes at 1 Gbit/s; regular 50 up / 100 down Mbit/s                                  | 671 supernodes at 1 Gbit/s; 3,042 regular 50 up / 100 down Mbit/s            |
| connections | ~34 per host                                                                                   | ~33 per host                                                                 |
| latency | leansim's 16 countries, 70 ms one way on average (the path latencies of Kamil's Shadow graphs) | Almost the same. (country to country, routed over ~50 random links per host) |
| load | 16 committees x 4 proofs of 200,000 B, released at once                                        | the same                                                                     |
| warm-up | one round of the same load 12 s before                                                         | rounds before the measured one                                               |

Every row is a warmed-up run. Times are seconds from the release until a host holds a complete
proof of every committee, p50 / p95. (xN) is the bytes written per host as a multiple of one copy
of every proof. Our runs use seed 42; repeated runs of one configuration differ by about 0.1 s at
p95.

| | our simulator | Kamil's simulator            |
|---|---|------------------------------|
| **Gossip** | |                              |
| D = 8 | 1.33 / **2.30 (x4.1-4.2)** | 1.67 / 3.17 (x6.7)           |
| D = 4 | 1.73 / 2.83 (x3.8) | 1.77 / 3.14                  |
| Rust GossipSub tuned, D = 8 | | 1.36 / 2.38 (x3.0)           |
| **Woof** | |                              |
| tuned | 2.17 / 2.70 (x1.27) | 2.43 / **2.87 (x1.68-1.81)** |
| **Announce and pull** | |                              |
| stream per request (V1) | 1.95 / 2.89 (x1.00) | 1.43 / **2.03 (x1.00)**      |
| same, 0-RTT negotiation | 1.42 / 2.34 (x1.00) |                              |
| same, 0-RTT, proofs one after another | 1.37 / 2.17 (x1.00) |                              |
| Waggle topics | **1.32 / 1.99 (x1.00)** |                              |
| same, control at urgency 2 | 1.29 / 1.94 (x1.00) |                              |

## Rust GossipSub tuned

Kamil's own code in Shadow, on his network shape scaled to 1,008 hosts, with two patches to rust-libp2p gossipsub
([leansim-backpressure.patch](docs/waggle-proof-propagation/leansim-backpressure.patch)):

- **Back-pressure.** A forward waits until the QUIC stream is writable, and queued forwards are
  dropped when the peer's IDONTWANT arrives. Unpatched, every forward goes to quinn at once, so
  IDONTWANT never cancels one.
- **Graft to D.** A new subscriber is grafted while the mesh has fewer than D (8) peers, not
  D_low (4). leansim subscribes before it dials, so unpatched meshes stop at about D_low and
  average 6.7 peers; patched they average 9.2.

Unpatched at 1,008 hosts his gossip gives 1.51 / 4.25 (x6.1). Neither patch is enough alone; with
both his gossip matches ours and writes fewer copies (x3.0 against x3.8-4.2).

## Woof tuned

Woof (pieces on Waggle, the leanVM proof broadcast EIP draft) as first implemented ran at
4.93 / 5.70 on our six-continent model. Three changes in our implementation brought it to
2.69 / 3.19 there:

- **One announcement clock per node.** Announcements to a peer leave together, not on a 50 ms
  clock per aggregate.
- **One write per stream per event-loop task.** quiche sends every write right away, so each small
  message went out in a packet of its own and drew an ACK. Batching both halves the packets.
- **Send queue of 4 messages per connection, down from 5,000.** A deep queue put a regular host's
  uplink seconds behind; requests timed out and were sent again elsewhere while the first peer
  still answered. With a short queue a host drops chunks it cannot send in time and stops
  announcing to that peer. Duplicate chunks per host fall from 3,854 to 324.

We do not know how deep Kamil's send queues are.

## Announce and pull ladder

A host with a proof announces it to every peer; a host without it fetches the whole proof from
one announcer at a time. Each step adds to the one above it:

- **Stream per request (V1)**: Kamil's design. Every announcement and every fetch opens a QUIC
  stream and negotiates the protocol with multistream-select V1, one round trip each. Cold we
  match him (2.10 / 3.16 against 2.12 / 3.28); warm-up gains him 0.7 s and us 0.15 s, which we
  cannot explain yet.
- **0-RTT negotiation** (`-Dlibp2p.multistream.lazy=true`, like rust-libp2p `V1Lazy`): the
  protocol id goes with the first data. Saves 0.5 s at p50 and 0.55 s at p95.
- **Proofs one after another**: quiche round-robins streams of equal urgency, so several proofs
  answered to one peer interleave and all finish late. Non-incremental streams go out in order.
  Saves another 0.05 / 0.17 s.
- **Waggle topics**: announcements and fetches on one long-lived stream per connection, proofs on
  another, served in order. Another 0.05 / 0.18 s on these latencies. On the six-continent model
  sending in order already matched Waggle topics (1.74 / 2.56 against 1.74 / 2.53).
- **Control at urgency 2**: announcements and fetches ahead of proofs on the wire. Within run-to-run
  noise: the waiting moves from the request to the answer, and a hop from a regular host stays
  about 1.75 s on the six-continent model, set by its shared uplink.

Announce and pull on Waggle topics has the best p95 of all strategies, with one copy per host.
