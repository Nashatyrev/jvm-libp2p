"""SEACAST ladder: this prototype (jvm-libp2p quic-simulator) against the paper's Figure 3.

usage: work.dir/.venv/bin/python work.dir/seacast/plot_ladder.py OUT.png CSV [CSV ...] [--y COLUMN] [--gossipsub CSV]

--y picks the copies column: frame_copies (default when present; whole frames received by the time the
last node completes, as go-gossipsub counts RPCs) or copies (stream bytes as they arrive).
--gossipsub adds jvm-libp2p's real gossipsub with the whole message (its UDP copies).

CSV rows come from SeacastLadderRunnerTest (seed,rung,network,p99_ms,...,copies,...). Several seeds of
one (network, rung) are folded into their median, with min-max whiskers.
"""
import csv
import statistics
import sys
from collections import defaultdict

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt  # noqa: E402
from matplotlib.ticker import FixedLocator, NullFormatter, NullLocator  # noqa: E402

OURS = "#2a78d6"   # categorical slot 1
PAPER = "#eb6834"  # categorical slot 2
GOSSIP = "#1baf7a"  # categorical slot 3
INK, MUTED, GRID = "#22211f", "#6b6a63", "#e6e5e0"

CARDS = ["whole message", "segmentation", "batch (tier 1)", "announce, not push", "the phase",
         "discipline (tier 2)", "RS code (tier 3)", "bitmaps", "cancel", "rarest at pop", "decode claim",
         "push budget of two", "projection", "striped publishing", "static window", "paced gossip",
         "furthest behind first (tier 4)", "push by uplink"]
TIERS = {0, 2, 5, 6, 16, 17}

# Paper, all-home: Table 1 of "Informed Diffusion, measured" for tier rungs (exact), the rest read off
# fbp_ladder.png (about +-15 ms, +-0.05 copies; rungs 7-9 and 11-13 overlap on the chart).
PAPER_REF = {
    "all_home": {0: (6300, 4.4), 1: (1975, 7.3), 2: (1260, 6.5), 3: (1100, 4.9), 4: (1060, 3.8),
                 5: (870, 2.0), 6: (710, 2.5), 7: (690, 2.45), 8: (677, 2.40), 9: (665, 2.37),
                 10: (675, 2.25), 11: (720, 1.73), 12: (710, 1.70), 13: (720, 1.69), 14: (660, 1.75),
                 15: (680, 1.75), 16: (630, 1.7)},
    "mixed_home_builder": {0: (4200, 3.4), 2: (1030, 6.2), 5: (830, 2.0), 6: (660, 2.6), 17: (580, 2.1)},
    "mixed_dc_builder": {0: (1800, 3.4), 2: (870, 5.7), 5: (730, 2.0), 6: (550, 2.8), 17: (410, 2.1)},
}
PAPER_EXACT = {0, 2, 5, 6, 16, 17}
TITLES = {
    "all_home": "all-home: every node 50 Mbps up / 100 down",
    "mixed_home_builder": "mixed, home builder: 20 % at 1 Gbps, builder at 50 Mbps",
    "mixed_dc_builder": "mixed, datacenter builder: 20 % at 1 Gbps, builder among them",
}


def load(paths, ycol):
    rows = defaultdict(list)
    for path in paths:
        with open(path) as f:
            for r in csv.DictReader(f):
                y = r.get(ycol) or r["copies"]
                rows[(r["network"], int(r["rung"]))].append((float(r["p99_ms"]), float(y)))
    out = defaultdict(dict)
    for (net, rung), vals in rows.items():
        xs = [v[0] for v in vals]
        ys = [v[1] for v in vals]
        out[net][rung] = (statistics.median(xs), statistics.median(ys), min(xs), max(xs), min(ys), max(ys), len(vals))
    return out


def path(ax, pts, color, alpha, lw, ls="-"):
    for a, b in zip(pts, pts[1:]):
        ax.annotate("", xy=b, xytext=a,
                    arrowprops=dict(arrowstyle="-|>", color=color, alpha=alpha, lw=lw, ls=ls,
                                    shrinkA=6, shrinkB=6, mutation_scale=10))


def panel(ax, net, ours, gossip, zoom=False):
    ref = PAPER_REF.get(net, {})
    lo = 5 if zoom else 0
    rungs = [r for r in sorted(ref) if r >= lo]
    pp = [ref[r] for r in rungs]
    path(ax, pp, PAPER, 0.45, 1.2, "--")
    for r, (x, y) in ref.items():
        if r < lo:
            continue
        exact = r in PAPER_EXACT
        ax.plot(x, y, "D" if r == 0 else "o", ms=7 if exact else 5, mfc=PAPER if exact else "white",
                mec=PAPER, mew=1.5, alpha=0.85, zorder=3)
        if exact or zoom:
            ax.annotate(str(r), (x, y), xytext=(-4, -12), textcoords="offset points", color=PAPER,
                        fontsize=8.5, ha="right")
    o = ours.get(net, {})
    rs = [r for r in sorted(o) if r >= lo]
    op = [(o[r][0], o[r][1]) for r in rs]
    path(ax, op, OURS, 0.9, 1.6)
    for r in rs:
        x, y, x0, x1, y0, y1, n = o[r]
        if n > 1:
            ax.plot([x0, x1], [y, y], color=OURS, lw=1, alpha=0.4, zorder=2)
            ax.plot([x, x], [y0, y1], color=OURS, lw=1, alpha=0.4, zorder=2)
        tier = r in TIERS
        ax.plot(x, y, "D" if r == 0 else "o", ms=9 if tier else 6, mfc=OURS, mec="white", mew=1.5, zorder=4)
        ax.annotate(str(r), (x, y), xytext=(5, 5), textcoords="offset points", color=INK,
                    fontsize=10 if tier else 8.5, fontweight="bold" if tier else "normal", zorder=5)
    for (x, y, *_rest) in [gossip[net][0]] if net in gossip and 0 in gossip[net] and not zoom else []:
        ax.plot(x, y, "X", ms=10, mfc=GOSSIP, mec="white", mew=1.2, zorder=4)
        ax.annotate("0 (jvm gossipsub)", (x, y), xytext=(6, -14), textcoords="offset points", color=INK, fontsize=8.5)
    ax.set_xscale("log")
    ax.set_yscale("log")
    xt = [450, 500, 550, 600, 650, 700, 800, 900, 1000, 1100] if zoom else [400, 500, 700, 1000, 1500, 2000, 3000, 5000, 7000]
    ax.xaxis.set_major_locator(FixedLocator(xt))
    ax.xaxis.set_minor_locator(NullLocator())
    ax.set_xticklabels([str(t) for t in xt])
    yt = [1.6, 1.8, 2, 2.2, 2.5, 2.8] if zoom else [1.5, 2, 3, 4, 5, 7, 10, 12]
    ax.yaxis.set_major_locator(FixedLocator(yt))
    ax.yaxis.set_minor_formatter(NullFormatter())
    ax.yaxis.set_minor_locator(NullLocator())
    ax.set_yticklabels([str(t) for t in yt])
    if zoom:
        ax.set_xlim(390, 1150)
        ax.set_ylim(1.55, 2.95)
    else:
        ax.set_xlim(350, 8000)
        ax.set_ylim(1.3, 12.5)
    ax.grid(True, color=GRID, lw=0.8)
    for s in ("top", "right"):
        ax.spines[s].set_visible(False)
    for s in ("left", "bottom"):
        ax.spines[s].set_color(MUTED)
    ax.tick_params(colors=MUTED, labelsize=9)
    ax.set_title(("zoom on rungs 5-17: " if zoom else "") + TITLES.get(net, net), fontsize=11, color=INK, loc="left")
    ax.set_xlabel("receiver p99, warm payloads (ms, log)", color=INK, fontsize=10)
    ax.set_ylabel("bytes received per node\n(copies of the compressed payload, log)", color=INK, fontsize=10)


def main():
    args = sys.argv[1:]
    ycol, gpaths = "frame_copies", []
    if "--y" in args:
        i = args.index("--y"); ycol = args[i + 1]; del args[i:i + 2]
    while "--gossipsub" in args:
        i = args.index("--gossipsub"); gpaths.append(args[i + 1]); del args[i:i + 2]
    out, paths = args[0], args[1:]
    ours = load(paths, ycol)
    gossip = load(gpaths, "udp_copies") if gpaths else {}
    nets = [n for n in ("all_home", "mixed_home_builder", "mixed_dc_builder") if n in ours]
    fig, axes = plt.subplots(2, len(nets), figsize=(9.5 * len(nets), 15), squeeze=False)
    for ax, net in zip(axes[0], nets):
        panel(ax, net, ours, gossip)
    for ax, net in zip(axes[1], nets):
        panel(ax, net, ours, gossip, zoom=True)
    ax0 = axes[0][0]
    ax0.plot([], [], "o-", color=OURS, ms=8, mfc=OURS, mec="white", label="this prototype (jvm-libp2p, quic-simulator)")
    ax0.plot([], [], "o--", color=PAPER, ms=7, mfc=PAPER, mec=PAPER, alpha=0.85,
             label="SEACAST paper, Fig. 3: tiers (Table 1)")
    ax0.plot([], [], "o", color=PAPER, ms=5, mfc="white", mec=PAPER, label="SEACAST paper, Fig. 3: other rungs (read off the image)")
    if gossip:
        ax0.plot([], [], "X", ms=9, mfc=GOSSIP, mec="white", label="jvm-libp2p gossipsub v1.2, whole message (UDP copies)")
    ax0.legend(loc="upper left", fontsize=9, frameon=False, labelcolor=INK)
    used = sorted({r for net in nets for r in ours[net]})
    legend = "\n".join(f"{r:>2}: {CARDS[r]}" for r in used)
    axes[1][0].text(0.015, 0.985, "rung: the card it adds to the one before\n" + legend, transform=axes[1][0].transAxes,
                    fontsize=8, color=MUTED, va="top", ha="left", family="monospace")
    fig.suptitle("SEACAST built up card by card: 500 nodes, ~70 connections, 1 MiB payload (746 KB compressed)",
                 fontsize=13, color=INK, x=0.01, ha="left")
    fig.tight_layout(rect=(0, 0, 1, 0.975))
    fig.savefig(out, dpi=150, facecolor="white")
    print("wrote", out)


if __name__ == "__main__":
    main()
