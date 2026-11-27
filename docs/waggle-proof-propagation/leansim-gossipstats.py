#!/usr/bin/env python3
"""Per-run gossip summary: ready times, copies and the diagnostic counters, last round."""
import json, sys, glob, os
for d in sys.argv[1:]:
    for run in sorted(glob.glob(os.path.join(d, "copies*"))):
        if not os.path.exists(os.path.join(run, "summary.json")): continue
        s = json.load(open(os.path.join(run, "summary.json")))
        rnd = s["round"]
        tot, mesh, n = {}, [], 0
        for f in glob.glob(os.path.join(run, "shadow.data/hosts/node-*/*.stdout")):
            for line in open(f):
                if "\"proof_traffic\"" not in line: continue
                e = json.loads(line)
                if e.get("round", 0) != rnd: continue
                n += 1
                for k, v in (e.get("gossip") or {}).items():
                    if k == "mesh": mesh.append(v)
                    else: tot[k] = tot.get(k, 0) + v
        proofs = s["proofs"]
        per = lambda k: tot.get(k, 0) / n / proofs
        print("%-60s ready %d p50 %.2f p95 %.2f last %.2f  x%.2f | per host per proof: forwards %.2f iwant_served %.2f suppressed %.2f dropped %.2f dup_recv %.2f idw_recv %.2f | mesh %.1f" % (
            run.replace(os.path.expanduser("~/Documents/leansim-runs/"), ""), s["ready"], s["ready_p50_ms"]/1e3, s["ready_p95_ms"]/1e3, s["ready_last_ms"]/1e3,
            s["bytes_over_one_copy_per_delivery"], per("forwards_sent"), per("iwant_served"), per("forwards_suppressed"), per("queued_forwards_dropped"),
            per("duplicates_received"), per("idontwant_ids_received"), sum(mesh)/max(1,len(mesh))))
