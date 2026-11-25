# Post-quantum attestations: 16, 32 or 64 aggregates at 800k validators

Follow-up to [pq-gasper.md](pq-gasper.md). How many 210 KiB aggregates can gossip carry to every
node within the slot, if the validator set is 800,000?

**Result:** 32 fit, 64 do not. With 32, every node receives every aggregate. For the 50/25 Mbit
home tier, p99 is 11.17 s and the latest arrival is 12.88 s, just past the end of the slot. With 64,
that tier's downlink is full from 6 s onwards and it has received only 80% of the aggregates when the
run ends. 16 leave plenty of room: every tier has all aggregates by 9 s.

## Setup

- 1,000 nodes: 100 pools, 600 VPS, and 100 each of upper home (200/100 Mbit), mid home (100/50) and
  home (50/25). Each node has 800 validators.
- Block (300 KiB) at 0 s. Payload (64 × 16 KiB) and blobs (128 × 42 KiB) at 1 s.
- Votes at 3 s: 25,000 per slot, 2,548 B each (full signature), on 16 subnets. This is the worst
  case: the block has not arrived, so every validator votes at the 3 s timeout and all votes go out
  at once. Normally validators vote as soon as they see the block, which spreads the votes out.
  Pools subscribe to all 16 subnets, VPS to 2, upper and mid home to 1. The 50/25 home tier
  subscribes to none.
- Aggregates at 6 s: 16, 32 or 64 × 210 KiB (1, 2 or 4 per subnet) on one global topic, sent to every
  node. Each is published by a random pool. The 210 KiB size is an assumption for 800k validators.
- Gossip mesh D = 4 (DLow 3, DHigh 6), disciplined IWANT, batch publish.
- Two slots per run. The first warms up the network and only the second is measured, so the previous
  slot's aggregate tail overlaps the start of the measured slot.

## Arrival times

Seconds from slot start, p50 / **p99** / max. Aggregates:

| Tier | 16 aggregates | 32 aggregates | 64 aggregates |
|---|---|---|---|
| Pools | 6.45 / **6.91** / 7.15 | 6.44 / **6.88** / 7.19 | 6.44 / **6.96** / 7.27 |
| VPS | 6.51 / **7.02** / 7.52 | 6.54 / **7.14** / 7.78 | 6.61 / **7.38** / 7.97 |
| Upper home (200/100) | 6.55 / **7.09** / 7.37 | 6.61 / **7.33** / 7.65 | 6.87 / **8.01** / 8.90 |
| Mid home (100/50) | 6.64 / **7.42** / 7.91 | 6.90 / **8.18** / 8.93 | 7.60 / **10.81** / 14.47 |
| Home (50/25) | 6.94 / **8.48** / 8.98 | 7.77 / **11.17** / 12.88 | 80% received; 12.45 / **17.96** / 18.15 of those |

Votes, from the 32 run. The 16 and 64 runs are within about 0.1 s, except mid home with 64 aggregates
(3.70 / **5.09** / 7.21), where the votes share the downlink with the previous slot's aggregate tail:

| Tier | Votes |
|---|---|
| Pools | 3.25 / **3.53** / 3.84 |
| VPS | 3.30 / **3.73** / 4.07 |
| Upper home (200/100) | 3.33 / **3.89** / 4.16 |
| Mid home (100/50) | 3.48 / **4.64** / 5.45 |
| Home (50/25) | not subscribed |

All votes reach every subscriber in all runs. All aggregates reach every node with 16 and 32.

## Traffic

UDP per node in the measured slot, in / out MB, and the average inbound rate from 6 s to 12 s.

| Tier | 16 aggregates | 32 aggregates | 64 aggregates |
|---|---|---|---|
| Pools | 339 / 387, 24 Mbit/s | 351 / 414, 39 Mbit/s | 372 / 471, 60 Mbit/s |
| VPS | 59 / 57, 16 Mbit/s | 69 / 72, 30 Mbit/s | 90 / 99, 57 Mbit/s |
| Upper home (200/100) | 42 / 37, 18 Mbit/s (9%) | 54 / 46, 34 Mbit/s (17%) | 86 / 61, 73 Mbit/s (36%) |
| Mid home (100/50) | 47 / 34, 21 Mbit/s (21%) | 62 / 38, 42 Mbit/s (42%) | 118 / 48, 89 Mbit/s (89%) |
| Home (50/25) | 27 / 10, 23 Mbit/s (46%) | 60 / 16, 46 Mbit/s (92%) | 75 / 30, 50 Mbit/s (99%) |

Each node receives every aggregate about 3 times (pools, VPS) to 5–7 times (50/25 home) because of
duplicates. With 32 aggregates, 48 MB of the 50/25 node's 60 MB is aggregates; about 5 MB of that is
the previous slot's aggregates still arriving at the start of this slot.

The charts below are for 32 aggregates.

## Mid home (100/50)

Inbound upwards, outbound downwards. Dotted lines mark p99 arrival for this tier. The vote wave ends
at about 4.6 s. The aggregates take the downlink from 6 s, but use less than half of it.

![Mid home 100/50, in/out traffic, 32 aggregates](docs/pq-gasper/32-aggregates-mid-home.png)

## Home (50/25), not subscribed to votes

Same layout. The downlink is nearly full from 6 s to the end of the slot, and the aggregates finish
at the slot boundary.

![Home 50/25, in/out traffic, 32 aggregates](docs/pq-gasper/32-aggregates-home.png)
