# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

"""The FILTER-CELL yardstick figures of the strict record: RIP, RIPX, F3, CAR, DC, PH, IMG,
STOP, ALI, ALIT of each strict yardstick at each pair, read by the harness's own readers -- metrics.run_pair (tone series, impulse responses, DC) and
metrics.figs (chain.analyse_h / ir_metrics) -- on the native libsoxr driver through soxr_driver.StrictChain. A metric not applicable to a pair (IMG/STOP on a
down-conversion, ALI/ALIT on an up-conversion) is null. One cached job per (pair, yardstick) under <work>/out_paired_filter. libsoxr stays a yardstick."""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

FILTER_METRICS = ["RIP", "RIPX", "F3", "CAR", "DC", "PH", "IMG", "STOP", "ALI", "ALIT"]


def filter_key(paths):
    """SHA-256 over the native driver binary and the Python sources the job reads (chain, metrics, pairs, config, soxr_driver, this file): a cached job of another driver or reader is stale"""
    import hashlib
    h = hashlib.sha256()
    h.update(open(paths.driver("soxr_probe"), "rb").read())
    for f in ("chain.py", "metrics.py", "pairs.py", "config.py", "soxr_driver.py", "paired_filter.py"):
        h.update(f.encode() + b"\x00" + open(os.path.join(paths.bench_dir, f), "rb").read().replace(b"\r\n", b"\n"))
    return h.hexdigest()


def _job(args):
    repo_root, work_dir, out_dir, S, R, name, key = args
    import traceback
    from config import Paths
    from metrics import figs, run_pair
    from pairs import cell
    from soxr_driver import StrictChain, YardstickUnavailable
    fn = os.path.join(out_dir, f"filter_{S}_{R}_{name}.json")
    if os.path.exists(fn) and json.load(open(fn)).get("key") == key:
        return (S, R, name), "skip"
    t = time.time()
    try:
        cl = cell(S, R)
        try:
            res = run_pair(StrictChain(Paths(repo_root, work_dir)), cl, [name])
            f = figs(res["contestants"][name], cl)
            doc = {"figs": {m: (None if f.get(m) is None else float(f[m])) for m in FILTER_METRICS}}
        except YardstickUnavailable as e:
            doc = {"unavailable": str(e)}
        doc["key"] = key
        with open(fn + ".part", "w") as fh:
            json.dump(doc, fh)
        os.replace(fn + ".part", fn)
        return (S, R, name), f"ok {time.time() - t:.0f}s"
    except Exception:
        return (S, R, name), "FAIL " + traceback.format_exc()


def run_filter_jobs(paths, pairs, names, workers, out_dir):
    from concurrent.futures import ProcessPoolExecutor
    os.makedirs(out_dir, exist_ok=True)
    key = filter_key(paths)
    jobs = [(paths.repo_root, paths.work_dir, out_dir, S, R, nm, key) for (S, R) in pairs for nm in names]
    jobs.sort(key=lambda j: -(j[4] + 0.5 * j[3]))
    fails, t0 = 0, time.time()
    with ProcessPoolExecutor(workers) as ex:
        for key, st in ex.map(_job, jobs, chunksize=1):
            print(key, st[:300], flush=True)
            fails += st.startswith("FAIL")
    print(f"[filter] {len(pairs)} pairs, {len(jobs)} jobs, {fails} failed, wall {time.time() - t0:.0f} s", flush=True)
    return fails == 0


def load_filter(out_dir, S, R, name):
    """{metric: value|None}, or None where libsoxr was unavailable"""
    return json.load(open(os.path.join(out_dir, f"filter_{S}_{R}_{name}.json"))).get("figs")


def parity_vs_python(paths, out_dir, pairs):
    """native VHQ_LIN filter figures against python-soxr VHQ float64 (the committed baseline/quality.json VHQ column, same readers) ->
    {metric: max |native - python|} over the pairs, and the pair of the worst"""
    q = json.load(open(paths.quality_json, encoding="utf8"))
    rows = {(r["src"], r["tgt"]): r for r in q["pairs"]}
    worst = {m: (0.0, None) for m in FILTER_METRICS}
    for (S, R) in pairs:
        nat, py = load_filter(out_dir, S, R, "VHQ_LIN"), rows[(S, R)]["figs"]["VHQ"]
        for m in FILTER_METRICS:
            a, b = nat.get(m), py.get(m)
            if a is None or b is None:
                if (a is None) != (b is None):
                    worst[m] = (float("inf"), (S, R))
                continue
            if abs(a - b) > worst[m][0]:
                worst[m] = (abs(a - b), (S, R))
    return worst
