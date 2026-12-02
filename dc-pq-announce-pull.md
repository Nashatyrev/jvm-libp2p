# Decoupled consensus: post-quantum votes and aggregates by announce and pull

Votes and aggregates are both published at 6 s and travel by announce and pull instead of gossip; AC votes go
out at 3 s over gossip. Network and sizes as in the [earlier PQ gossip write-up](pq-gasper-32-aggregates.md).

**Result:** every tier down to 100/50 has its votes at p99 by 9.3 s and its aggregates by 11.3 s. The 50/25 tier
does not keep up: its votes arrive at p99 13.5 s and its aggregates at 15.2 s, after the slot ends. The 512 AC
votes over gossip are the largest single load on the 50/25 tier: about 19 MB in and 15 MB out per slot.

## Setup

- 1,000 nodes: 100 pools, 600 VPS, and 100 each of upper home (200/100 Mbit), mid home (100/50) and home
  (50/25).
- 800,000 validators. Per node: pools 7,393, VPS 100, upper home 4, mid home 2, home 1. Each node publishes
  the votes of its own validators, so the pools publish most of them.
- Block (300 KiB) at 0 s, payload (64 × 16 KiB) and blobs (128 × 42 KiB) at 1 s, over gossip (D = 8, DLow 6,
  DHigh 12, disciplined IWANT, batch publish).
- **AC votes** (available chain votes, also called goldfish votes): 512 per slot of 3 KiB each, published at 3 s
  by random validators on one global topic, over gossip. Publishing at 3 s is the pessimistic case: no block
  has come, so the whole committee votes at the timeout.
- At 6 s: 25,000 votes of 2,548 B on 16 subnets and 64 aggregates of 210 KiB (4 per subnet, each from a random
  pool). Pools subscribe to all 16 subnets, VPS to 2, each home tier to 1.
- Announce and pull over Waggle topics: a node announces what it holds to every interested peer, except those that
  announced it to the node. Each node sends its announcements on a 50 ms clock, the interval the Woof draft uses.
  A node fetches each message from the first announcer and tries the next one after a 10 s timeout.
- Two slots per run; the second is measured. One run.

## Arrival times

Seconds from slot start, p50 / **p99** / max.

| Tier | AC votes | Votes | Aggregates |
|---|---|---|---|
| Pools | 3.23 / **3.41** / 3.57 | 6.31 / **6.80** / 9.41 | 6.50 / **7.05** / 9.41 |
| VPS | 3.26 / **3.47** / 3.67 | 6.53 / **7.30** / 14.17 | 6.68 / **8.82** / 14.67 |
| Upper home (200/100) | 3.27 / **3.57** / 3.73 | 6.57 / **7.48** / 10.18 | 6.84 / **8.97** / 14.14 |
| Mid home (100/50) | 3.29 / **3.97** / 4.30 | 6.89 / **9.32** / 16.53 | 7.38 / **11.26** / 15.32 |
| Home (50/25) | 3.83 / **5.42** / 6.46 | 8.25 / **13.45** / 18.05 | 9.13 / **15.21** / 18.05 |

Everything is delivered by the end of the run, but the 50/25 tier's downlink is full from about 7.5 to 10 s,
and the tier ends up with 25 fetches per node per slot that hit the 10 s timeout and are retried from another
announcer. Some of those copies then arrive twice, the only duplicates announce and pull produces in this run.

## Traffic

UDP received / sent per node over both slots, MB:

| Tier | Received | Sent |
|---|---|---|
| Pools | 302 | 602 |
| VPS | 107 | 81 |
| Upper home | 100 | 70 |
| Mid home | 104 | 63 |
| Home 50/25 | 115 | 60 |

**AC votes over gossip.** 512 × 3 KiB is 1.5 MiB of AC votes per slot. With D = 8, a node receives each one many
times over and forwards it to its mesh: per slot, a 50/25 node receives 19.4 MB of AC votes (2.0 MB first
copies, 17.4 MB duplicates) and sends 14.9 MB. That takes most of its 25 Mbit/s uplink from 3 s to the end of
the slot (see the chart), and more of its downlink than the 64 aggregates do (16.4 MB). Upper and mid home see
15–16 MB in and 14–15 MB out. AC votes reach every tier by p99 5.4 s.

Bytes received per 50/25 node per slot, from the slot profile: 59.5 MB of UDP, of which AC votes 19.4 MB,
aggregates 16.4 MB and votes 4.3 MB; the rest is block, payload, blobs, control and framing.

## Charts

Warm slot, inbound up and outbound down, per node of the group. Dotted lines: p99 arrival for that group.

![Home 50/25](docs/dc-pq-announce-pull/home.png)

![Mid home 100/50](docs/dc-pq-announce-pull/mid-home.png)

![Upper home 200/100](docs/dc-pq-announce-pull/upper-home.png)

## Reproduce

```bash
./gradlew :examples:dc:simulation --tests "*DcPqAttestationRunnerTest*" -Ddc.slots=2 -Ddc.warmupSlots=1 -Ddc.validators=800000 -Ddc.pq.d=8 -Ddc.pq.aggregateKiB=210 -Ddc.pq.aggregatesPerSubnet=4 -Ddc.pq.acVotes=512 -Ddc.pq.attestAtMs=6000 -Ddc.pq.aggregateAtMs=6000 -Ddc.pq.voteProtocol=pull -Ddc.pq.aggregateProtocol=pull -Ddc.pq.pullAnnounceIntervalMs=50 -Ddc.pq.weakHomeSubnets=1
```

3 KiB is the default AC vote size and 3 s its default time. The validator split above is the runner's default;
`-Ddc.pq.tierValidators=even` spreads the validators evenly instead.
