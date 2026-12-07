# Post-quantum attestations: concatenated signatures, no aggregates

Follow-up to [pq-gasper.md](pq-gasper.md). With no aggregates, the proposer packs every vote's
leanXMSS signature into the block instead of a STARK proof, and every node subscribes to all 16
vote subnets and verifies votes itself. Does gossipsub still carry the block and the votes to all
node tiers in time?

**Result:**

- **Split the block into 16 KiB messages.** As one 2000 KiB gossip message, the block reaches the
  50/25 Mbit home tier at 5.52 s p99, with about 13 copies per node. As 125 pieces it arrives by
  2.91 s with 3.7 copies.
- **32k and 64k validators fit with a 2000 KiB block.** Every tier gets every vote. Votes reach the
  50/25 tier by 4.64 s p99 at 32k validators and 6.22 s at 64k (1,000 and 2,000 votes per slot).
- **A 4000 KiB block breaks the 50/25 tier.** 2,000 concatenated signatures make the block about
  4000 KiB. The 50/25 downlink stays full from 0.5 s to 7.5 s and the whole block lands at 9.17 s
  p99. 100/50 Mbit and faster are fine.

## Setup

- 1,000 nodes: 100 pools (10 Gbit), 600 VPS (500/500 Mbit), and 100 each of upper home (200/100),
  mid home (100/50) and home (50/25). Pools keep 200 peers, the rest 100.
- 32,000 or 64,000 validators spread evenly (32 or 64 per node). One in 32 votes each slot: 1,000
  or 2,000 votes of 2,000 B at 3 s on 16 subnets. Every node is subscribed to all 16 subnets.
- Block at 0 s from one pool node: 2000 KiB as one message or as 125 × 16 KiB; 4000 KiB as
  250 × 16 KiB. All pieces come from the same publisher.
- Payload 500 KiB as 64 chunks and 21 blobs (128 columns of 42 KiB) at 1 s. Pools custody all
  columns, VPS 16, home tiers 8.
- No aggregates.
- Gossip D = 4 (DLow 3, DHigh 6, DLazy 6), heartbeat 700 ms, disciplined IWANT, IDONTWANT for
  messages of 16 KiB and up, batch publish. The gossip message size limit is raised above the
  block size for the single-message run.
- Two slots per run; the first warms up connections and only the second is measured.

## Arrival times

Seconds from slot start, p99 (max). "Block" is the whole block: when its last piece arrives. Every
message reached every node in all four runs.

| Tier | 32k, 1 × 2000 KiB: block / votes | 32k, 125 × 16 KiB: block / votes | 64k, 125 × 16 KiB: block / votes | 64k, 250 × 16 KiB: block / votes |
|---|---|---|---|---|
| Pools | 1.85 (1.85) / 3.67 (4.33) | 1.14 (1.14) / 3.63 (3.89) | 1.13 (1.13) / 3.67 (3.96) | 1.14 (1.14) / 3.68 (4.00) |
| VPS | 2.00 (2.31) / 3.74 (4.47) | 1.20 (1.76) / 3.69 (4.25) | 1.21 (1.42) / 3.75 (4.65) | 1.50 (1.72) / 3.75 (4.55) |
| Upper home (200/100) | 1.93 (1.96) / 3.80 (4.51) | 1.20 (1.20) / 3.77 (4.32) | 1.27 (1.27) / 3.90 (4.35) | 1.88 (1.88) / 3.91 (4.47) |
| Mid home (100/50) | 2.48 (2.54) / 4.06 (4.67) | 1.36 (1.36) / 3.88 (4.48) | 1.51 (1.51) / 4.50 (5.27) | 2.38 (2.38) / 4.53 (5.45) |
| Home (50/25) | **5.52** (5.63) / 5.85 (7.56) | 2.91 (2.91) / 4.64 (5.21) | 2.85 (2.85) / 6.22 (7.37) | **9.17** (9.17) / **7.38** (9.47) |

## Traffic

UDP per node in the measured slot, MB in / out, and copies of the block received per node.

| Tier | 32k, 1 × 2000 KiB | 32k, 125 × 16 KiB | 64k, 125 × 16 KiB | 64k, 250 × 16 KiB |
|---|---|---|---|---|
| Pools | 43 / 63, 3.9 copies | 41 / 54, 2.9 | 53 / 67, 2.9 | 60 / 83, 2.8 |
| VPS | 26 / 27, 4.7 | 23 / 23, 3.2 | 33 / 34, 3.2 | 39 / 42, 2.9 |
| Upper home | 26 / 27, 5.1 | 23 / 22, 3.5 | 35 / 33, 3.3 | 42 / 36, 3.2 |
| Mid home | 30 / 25, 6.7 | 24 / 20, 3.5 | 37 / 30, 3.3 | 45 / 32, 3.5 |
| Home (50/25) | 43 / 21, **13.2** | 25 / 18, 3.7 | 37 / 29, 3.6 | 50 / 31, 4.4 |

Each vote is received about 4 times by pools and 5 to 5.5 times by home nodes. Votes are under
16 KiB, so they never trigger IDONTWANT.

Why one big message hurts slow nodes: a 2000 KiB message takes about 0.33 s to download at
50 Mbit/s. Several mesh peers start sending it at once, and IDONTWANT goes out only after the whole
message has arrived, so every copy already in flight lands. In 16 KiB pieces, each piece is relayed
as soon as it arrives and IDONTWANT works per piece.

## Charts

Average per node, inbound up and outbound down; dark shades are first copies, light shades
duplicates, grey is raw UDP. Dotted lines are p99 arrivals for the tier (for a split block, per
piece).

### 32k validators, block as one 2000 KiB message

The 50/25 tier's downlink stays full with duplicate block copies until the end of the slot.

![Mid home, 32k, block as one message](docs/pq-gasper/concat-32k-mid-home.png)
![Home 50/25, 32k, block as one message](docs/pq-gasper/concat-32k-home.png)

### 32k validators, block as 125 × 16 KiB

Duplicates collapse: the 50/25 tier has the whole block by 2.9 s and is idle from about 6 s.

![Mid home, 32k, block in pieces](docs/pq-gasper/concat-32k-block125-mid-home.png)
![Home 50/25, 32k, block in pieces](docs/pq-gasper/concat-32k-block125-home.png)

### 64k validators, block 2000 KiB as 125 × 16 KiB

Twice the votes: the 50/25 downlink is full from about 4.5 s to 6.5 s and votes finish by 7.4 s.

![Mid home, 64k, 2000 KiB block in pieces](docs/pq-gasper/concat-64k-block2000x125-mid-home.png)
![Home 50/25, 64k, 2000 KiB block in pieces](docs/pq-gasper/concat-64k-block2000x125-home.png)

### 64k validators, block 4000 KiB as 250 × 16 KiB

The block is still arriving at 3 s, so it competes with the votes; the 50/25 downlink stays full
until about 7.5 s.

![Mid home, 64k, 4000 KiB block in pieces](docs/pq-gasper/concat-64k-block4000x250-mid-home.png)
![Home 50/25, 64k, 4000 KiB block in pieces](docs/pq-gasper/concat-64k-block4000x250-home.png)

## Caveats

- All votes go out at 3 s, the worst case: the block has not been seen and every validator votes at
  the timeout.
- Signature verification and block processing take no time; only the network is simulated.
- Outbound curves count bytes when they enter the uplink queue, so 100 ms peaks can exceed the
  uplink. Inbound and arrival times are unaffected.
- One run per configuration; differences of a few tenths of a second are within run-to-run noise.

Runner: `DcPqAttestationRunnerTest` with `-Ddc.validators=32000 -Ddc.pq.tierValidators=even
-Ddc.pq.aggregatesPerSubnet=0 -Ddc.pq.vpsSubnets=16 -Ddc.pq.homeSubnets=16
-Ddc.pq.weakHomeSubnets=16 -Ddc.pq.d=4 -Ddc.pq.blockKiB=2000 -Ddc.pq.blockParts=125
-Ddc.pq.payloadKiB=500 -Ddc.pq.sigBytes=1856 -Ddc.slots=2 -Ddc.warmupSlots=1`.
