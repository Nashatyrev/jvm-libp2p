# Decoupled consensus: post-quantum votes and aggregates by announce and pull

Follow-up to [pq-gasper-32-aggregates.md](pq-gasper-32-aggregates.md). Same network and sizes, but votes and
aggregates are both published at 6 s and travel by announce and pull instead of gossip.

**Result:** every vote and aggregate reaches every node that should get it, with no duplicate copies. Every tier
except 50/25 has both at p99 by 8.5 s; the 50/25 tier by 10.3–10.9 s. The 50/25 tier can subscribe to a vote
subnet at little cost.

## Setup

- 1,000 nodes, 800 validators each: 100 pools, 600 VPS, and 100 each of upper home (200/100 Mbit), mid home
  (100/50) and home (50/25).
- Block (300 KiB) at 0 s, payload (64 × 16 KiB) and blobs (128 × 42 KiB) at 1 s, over gossip
  (D = 4, disciplined IWANT, batch publish).
- At 6 s: 25,000 votes of 2,548 B on 16 subnets and 32 aggregates of 210 KiB (2 per subnet, each from a random
  pool). Pools subscribe to all 16 subnets, VPS to 2, upper and mid home to 1. The 50/25 tier is run both ways:
  subscribed to none and to one.
- Announce and pull over Waggle topics: a node announces what it holds to every interested peer, except those that
  announced it to the node. Each node sends its announcements on a 50 ms clock, the interval the Woof draft uses.
  A node fetches each message from the first announcer and tries the next one after a 10 s timeout.
- Two slots per run; the second is measured.

## Arrival times

Seconds from slot start, p50 / **p99** / max.

| Tier | Votes | Aggregates |
|---|---|---|
| Upper home (200/100) | 6.71 / **7.83** / 12.05 | 6.69 / **8.01** / 11.97 |
| Mid home (100/50) | 6.89 / **8.31** / 11.34 | 6.89 / **8.44** / 12.10 |
| Home (50/25), subscribed | 7.33 / **10.28** / 13.03 | 7.59 / **10.54** / 12.70 |
| Home (50/25), not subscribed | not subscribed | 7.15 / **10.85** / 14.78 |

The first three rows are from the run in which the 50/25 tier is subscribed. The run without it is within 0.3 s
for the other tiers.

The tail past 12 s on the subscribed 50/25 tier comes from fetches that hit the 10 s timeout: about 1.6 per
node per slot.

## Traffic

UDP received / sent per node over both slots, MB. The gossip column is the run in
[pq-gasper-32-aggregates.md](pq-gasper-32-aggregates.md), with votes at 3 s and the 50/25 tier not subscribed.

| Tier | Gossip | Announce and pull, 50/25 not subscribed | Announce and pull, 50/25 subscribed |
|---|---|---|---|
| Upper home | 108 / 92 | 39 / 23 | 39 / 23 |
| Mid home | 126 / 76 | 41 / 22 | 41 / 22 |
| Home 50/25 | 124 / 33 | 34 / 16 | 43 / 21 |

With gossip, duplicates of the previous slot's aggregates kept the 50/25 downlink busy until about 6 s. With
announce and pull that time is free, and the block reaches the 50/25 tier at p99 1.2–1.3 s instead of 2.7 s.

## Charts

Warm slot, inbound up and outbound down, per node of the group. Dotted lines: p99 arrival for that group.

![Home 50/25, subscribed to one vote subnet](docs/dc-pq-announce-pull/home-subscribed.png)

![Home 50/25, not subscribed](docs/dc-pq-announce-pull/home-not-subscribed.png)

![Mid home 100/50](docs/dc-pq-announce-pull/mid-home.png)

![Upper home 200/100](docs/dc-pq-announce-pull/upper-home.png)

## Reproduce

```bash
./gradlew :examples:dc:simulation --tests "*DcPqAttestationRunnerTest*" -Ddc.slots=2 -Ddc.warmupSlots=1 -Ddc.validators=800000 -Ddc.pq.d=4 -Ddc.pq.aggregateKiB=210 -Ddc.pq.aggregatesPerSubnet=2 -Ddc.pq.attestAtMs=6000 -Ddc.pq.aggregateAtMs=6000 -Ddc.pq.voteProtocol=pull -Ddc.pq.aggregateProtocol=pull -Ddc.pq.pullAnnounceIntervalMs=50 -Ddc.pq.weakHomeSubnets=1
```

`-Ddc.pq.weakHomeSubnets=0` leaves the 50/25 tier without a vote subnet.
