"""Mean one-way latency between leansim hosts by country pair, as Shadow routes them over the
3,713-host, degree-50 graph of the report's runs (country table on every link, shortest path)."""
import random, heapq, runpy, sys, json
from collections import defaultdict
S = runpy.run_path("shadow-sim.py")
n, degree, seeds, sources = 3713, 50, [42, 43], 300
sums, counts = defaultdict(float), defaultdict(int)
direct = {}
for seed in seeds:
    countries, lat = S["assign_countries"](n, seed)
    cl = S["country_latency"]
    adj = [[] for _ in range(n)]
    for s, t in S["gml_edges"](n, degree, random.Random(seed + 2)):
        v = float(f"{cl(lat, countries[s], countries[t]):.0f}")
        adj[s].append((t, v)); adj[t].append((s, v))
    for a in random.Random(seed).sample(range(n), sources):
        d = [float("inf")] * n; d[a] = 0; h = [(0, a)]
        while h:
            x, u = heapq.heappop(h)
            if x > d[u]: continue
            for w, c in adj[u]:
                if x + c < d[w]: d[w] = x + c; heapq.heappush(h, (x + c, w))
        for b in range(n):
            if b == a: continue
            key = tuple(sorted((countries[a], countries[b])))
            sums[key] += d[b]; counts[key] += 1
    for a in set(countries):
        for b in set(countries):
            direct[tuple(sorted((a, b)))] = float(f"{cl(lat, a, b):.0f}")
cs = sorted({c for k in counts for c in k})
out = {"countries": cs, "weights": dict(S["load_geo_data"]()[1]),
       "effective": [[round(sums[tuple(sorted((a, b)))] / counts[tuple(sorted((a, b)))], 1) for b in cs] for a in cs],
       "direct": [[direct[tuple(sorted((a, b)))] for b in cs] for a in cs]}
json.dump(out, sys.stdout, indent=1)
