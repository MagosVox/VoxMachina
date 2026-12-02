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

"""The Sovereign Decimator's CANDIDATE SHAPES, benched on the committed harness.

No production source is edited: a candidate is a PLAN FILE (stage ratios and taps) designed here from first principles (tools/dsd_filter_design.py,
the cascade section: the noble identity, the image-band argument, Kaiser's rule; no peer's stage plan, filter or coefficient is read or imitated)
and run by the prototype kernels of src/dsd_candidates.cpp inside the two committed drivers (dsd_probe: quality, DOUBLE face; dsd_time: cost,
shipping float32 face = a cast of the double result of the same loop). The cells are read on the candidate's double output through dsd_metrics.py's own
readers, against the SAME quality peer (VHQ) and the SAME bands; the cost is dsd_cost.py's protocol (`--cand` swaps the ENG slot).

A SPEC names a shape: "A" = the direct byte-LUT FIR sized to the cells (one stage); "4+2" = stage 1 a byte-LUT FIR by 4 into multibit samples, then a
multibit FIR by 2; "2+2+2" = three stages. Stage 1 is always the byte-LUT stage; the last stage is the sharp one (it runs at r_last x fo).
A suffix selects the sharp stage's design method: none = Kaiser window, ":r" = Parks-McClellan equiripple.

    python tools/resampler_bench/bench.py dsd-candidates --rates DSD64,DSD256 --specs A,4+2 --do design,info,quality,cost
"""
import json
import math
import os
import subprocess
import sys
import time
import traceback

import numpy as np

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), ".."))          # tools/
import dsd_filter_design as fd  # noqa: E402

from chain import DsdChain, bits_pm1, spectrum  # noqa: E402
from config import DSD_REFILL_BYTES, Paths  # noqa: E402
from pairs import DSD_SET, dsd_cell  # noqa: E402
import dsd_metrics as dm  # noqa: E402

RIP_DESIGN = 0.006            # dB: the design target for the 0..20 kHz deviation (the band is +-0.01 dB re VHQ)
MARGIN_DB = 0.5               # dB of design margin on STOP and ALI (the bands are +-3 dB)
MARGIN_HZ = 200.0             # Hz of design margin on the -3 dB point
SECOND_SPECS_NOTE = "Kaiser = windowed sinc (the Engine's method); :r = Parks-McClellan equiripple (textbook)"


def cand_dir(paths):
    d = os.path.join(paths.work_dir, "cand2")          # versioned: a design change starts a fresh directory
    os.makedirs(os.path.join(d, "plans"), exist_ok=True)
    return d


def parse_spec(name, spec):
    """-> (ratios list, method)"""
    cell = dsd_cell(name)
    body, _, method = spec.partition(":")
    ratios = [cell["ratio"]] if body == "A" else [int(x) for x in body.split("+")]
    if math.prod(ratios) != cell["ratio"]:
        raise ValueError(f"{spec}: stage ratios multiply to {math.prod(ratios)}, not {cell['ratio']}")
    if body != "A" and ratios[-1] < 2:
        raise ValueError("the last stage must decimate by >= 2")
    return ratios, (method or "k")


def targets(paths, name):
    """the design targets of a rate: the PARITY FLOORS (VHQ's figure + the band; dsd_metrics.floor) of the filter cells the cascade design meets"""
    q = json.load(open(paths.dsd_quality_json, encoding="utf8"))
    v = q["figs"][name][q["peer"]]
    fo = dsd_cell(name)["fo"]
    fl = lambda k: dm.floor(k, v[k], fo)
    return {"rip": RIP_DESIGN, "f3": fl("F3"), "stop": fl("STOP"), "ali": fl("ALI"), "vhq": v}


_FINAL_CACHE = {}


def minimal_final(fo, f_in, tgt, method="k", log=print, cache_dir=None):
    """the sharp stage at rate f_in: the smallest odd N whose own response meets the cells. -> (taps, info). Cached in memory and, with
    cache_dir, on disk (the search is minutes)."""
    key = (fo, f_in, round(tgt["f3"]), round(tgt["stop"], 3), round(tgt["ali"], 3), method)
    if key in _FINAL_CACHE:
        return _FINAL_CACHE[key]
    disk = None
    if cache_dir:
        disk = os.path.join(cache_dir, "final_%d_%d_%d_%s_%s.npz" % (fo, f_in, round(tgt["f3"]), method, ("%.2f_%.2f" % (tgt["stop"], tgt["ali"])).replace("-", "m")))
        if os.path.exists(disk):
            z = np.load(disk, allow_pickle=False)
            _FINAL_CACHE[key] = (z["h"], json.loads(str(z["info"])))
            return _FINAL_CACHE[key]
    span = fo / 2.0 - tgt["f3"]
    a_db = -tgt["stop"] + MARGIN_DB
    n_est = fd.kaiser_order(a_db, 2.0 * span / f_in)
    t = tgt
    if method == "k":
        betas = np.arange(max(12.0, fd.kaiser_beta(a_db) - 5), fd.kaiser_beta(a_db) + 4.5, 1.0)
        att = lambda n: fd.design_final_kaiser(fo, f_in, t, [n], betas=betas, margin_db=MARGIN_DB, margin_hz=MARGIN_HZ)
    else:
        att = lambda n: _remez_final(fo, f_in, t, n)
    n = max(101, int(0.55 * n_est) | 1)
    r = None
    while r is None:
        r = att(n)
        if r is None:
            n += 20
    best, m = r, n - 2
    misses = 0
    while m > 51 and misses < 3:                  # the feasible set is not exactly monotone in N: look three odd lengths past a miss
        r2 = att(m)
        if r2 is None:
            misses += 1
        else:
            best, misses = r2, 0
        m -= 2
    log(f"[design] final stage f_in={f_in:.0f} N={best[1]['n']} {method} " + " ".join(f"{k}={v:.4g}" for k, v in best[1].items() if k != 'n'))
    _FINAL_CACHE[key] = best
    if disk:
        np.savez(disk, h=best[0], info=json.dumps(best[1]))
    return best


def _remez_final(fo, f_in, tgt, n):
    """the sharp stage by Parks-McClellan (equiripple, textbook): bands [0, 20 kHz] (tight), [20 kHz + 4 kHz, fp] (loose: it only has to keep the -3 dB
    point), stop fo/2 .. f_in/2; searches the passband edge fp (step fo/1400) and the loose band's weight. -> (taps, info) or None"""
    n |= 1
    f = np.arange((1 << 17) // 2 + 1) * f_in / (1 << 17)
    step = fo / 1400.0
    for fp in np.arange(tgt["f3"] - 0.017 * fo, fo / 2.0 - 0.0085 * fo, step):
        for wmid in (1e-9, 1e-8, 1e-7, 1e-6, 1e-5):
            try:
                h = fd.remez_lowpass_taps(n, f_in, [0, 20000.0, 24000.0, fp, fo / 2.0, f_in / 2.0], [1, 1, 0], [1e-5, wmid, 1.0])
            except Exception:
                continue
            if not np.all(np.isfinite(h)):
                continue
            c = fd._cells_of_gain(np.abs(np.fft.rfft(h, 1 << 17)), f, fo)
            if c["STOP"] <= tgt["stop"] - MARGIN_DB and c["ALI"] <= tgt["ali"] - MARGIN_DB and c["RIP"] <= tgt["rip"] and c["F3"] >= tgt["f3"] + MARGIN_HZ:
                return h, {"n": n, "fp": float(fp), "wmid": wmid, **c}
    return None


def design(paths, name, spec, log=print):
    """-> {plan path, stages [(kind, r, taps)], info}. The design is cached on disk by (rate, spec)."""
    cell = dsd_cell(name)
    fo, R = cell["fo"], cell["ratio"]
    ratios, method = parse_spec(name, spec)
    tgt = targets(paths, name)
    tag = f"{name}__{spec.replace(':', '_').replace('+', '-')}"
    plan_path = os.path.join(cand_dir(paths), "plans", tag + ".plan")
    info_path = os.path.join(cand_dir(paths), "plans", tag + ".json")
    if os.path.exists(plan_path) and os.path.exists(info_path):
        return {"plan": plan_path, "info": json.load(open(info_path, encoding="utf8"))}
    a_int = -tgt["ali"] + MARGIN_DB
    stages = []
    f_in = R * fo
    if len(ratios) == 1:                                       # A: the direct byte-LUT FIR: the 2 fo sharp design, scaled to the bit rate
        h2, i2 = minimal_final(fo, 2.0 * fo, tgt, method, log, os.path.join(cand_dir(paths), "plans"))
        scale = R // 2
        n = (i2["n"] - 1) * scale + 1
        fc = i2.get("fc", 0.0)
        if method != "k":
            raise ValueError("A is sized by the Kaiser design only")
        h = fd.kaiser_lowpass_taps(n, fc / f_in, i2["beta"])
        stages.append(("lut", R, h))
        sharp = i2
    else:
        for k, r in enumerate(ratios[:-1]):
            h = fd.design_intermediate(fo, f_in, r, a_int)
            stages.append(("lut" if k == 0 else "fir", r, h))
            f_in /= r
        h, sharp = minimal_final(fo, f_in, tgt, method, log, os.path.join(cand_dir(paths), "plans"))
        stages.append(("lut" if len(ratios) == 1 else "fir", ratios[-1], h))
    # verify and, if the composite misses, grow the intermediate stages (their A) until the cells are met
    for attempt in range(8):
        f, H = fd.cascade_response([(s[2], s[1]) for s in stages], fo, R, exp=13)
        cells = fd.cascade_cells(f, H, fo)
        ok = fd.meets(cells, tgt, 0.0, 0.0)
        if ok or len(ratios) == 1:
            break
        a_int += 2.0
        f_in = R * fo
        for k, r in enumerate(ratios[:-1]):
            stages[k] = (stages[k][0], r, fd.design_intermediate(fo, f_in, r, a_int))
            f_in /= r
    info = {"name": name, "spec": spec, "ratios": ratios, "method": method, "taps": [len(s[2]) for s in stages], "kinds": [s[0] for s in stages],
            "sharp": sharp, "a_int": a_int, "design_cells": cells, "design_meets": bool(ok if len(ratios) > 1 else fd.meets(cells, tgt)),
            "targets": {k: v for k, v in tgt.items() if k != "vhq"}}
    fd.write_plan(plan_path, R, stages, f"{name} {spec}: {SECOND_SPECS_NOTE}")
    json.dump(info, open(info_path, "w", encoding="utf8"), indent=1)
    return {"plan": plan_path, "info": info}


class CandChain(DsdChain):
    """the harness's DsdChain with the ENG slot replaced by a plan's cascade (double face through dsd_probe `cand` / `imp cand`)"""

    def __init__(self, paths, plan):
        super().__init__(paths)
        self.plan = plan

    def run(self, name, raw, fs, fo):
        i, o = self._tmp(".dsd"), self._tmp(".f64")
        try:
            with open(i, "wb") as fh:
                fh.write(raw)
            self._drv("cand", self.plan, i, o)
            return np.fromfile(o)
        finally:
            for q in (i, o):
                if os.path.exists(q):
                    os.remove(q)

    def impulse(self, name, fs, fo, p0=None, p1=None):
        o = self._tmp(".f64")
        try:
            extra = [] if p0 is None else [p0, p1]
            self._drv("imp", "cand", fs // fo, o, self.plan, *extra)
            return np.fromfile(o)
        finally:
            if os.path.exists(o):
                os.remove(o)


def info_of(paths, plan, channels=1):
    r = subprocess.run([paths.driver("dsd_probe"), "cand-info", plan, str(channels)], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"cand-info rc={r.returncode} {r.stderr}")
    return json.loads(r.stdout.strip().splitlines()[-1])


def impulse_block(args):
    """one block of input phases of the bit-flip impulse extraction -> the partial response (blocks add up to the whole)"""
    repo_root, work_dir, plan, name, p0, p1 = args
    paths = Paths(repo_root, work_dir)
    cell = dsd_cell(name)
    return plan, name, CandChain(paths, plan).impulse("CAND", cell["fs"], cell["fo"], p0, p1)


def filter_job(args):
    """the filter cells from the summed partial responses -> (plan, name, cells | error)"""
    repo_root, work_dir, plan, name, parts = args
    cell = dsd_cell(name)
    try:
        h = parts[0].copy()
        for q in parts[1:]:
            h += q
        return plan, "filter", name, dm.filter_cells(h, cell["fs"], cell["fo"])
    except Exception:
        return plan, "filter", name, {"error": traceback.format_exc()}


def signal_job(args):
    repo_root, work_dir, plan, name = args
    paths = Paths(repo_root, work_dir)
    cell = dsd_cell(name)
    try:
        raw = open(dm.vector_path(paths, name), "rb").read()
        p, bw, _ = spectrum(CandChain(paths, plan).run("CAND", raw, cell["fs"], cell["fo"]), cell["fo"], dm.NSEG)
        return plan, "signal", name, dm.signal_cells(p, bw, cell["fo"])
    except Exception:
        return plan, "signal", name, {"error": traceback.format_exc()}


def job(args):
    """one (plan, family, rate) in one process (used by the precision study) -> (plan, family, rate, cells | error)"""
    repo_root, work_dir, plan, family, name = args
    paths = Paths(repo_root, work_dir)
    cell = dsd_cell(name)
    try:
        if family == "filter":
            res = dm.filter_cells(CandChain(paths, plan).impulse("CAND", cell["fs"], cell["fo"]), cell["fs"], cell["fo"])
        else:
            return signal_job((repo_root, work_dir, plan, name))
        return plan, family, name, res
    except Exception:
        return plan, family, name, {"error": traceback.format_exc()}


PHASE_BLOCK_JOBS = 32            # the impulse extraction of a plan is split into up to this many phase blocks (R phases: each an independent run)


def quality(paths, items, workers, log=print):
    """items: [(name, spec, plan path)] -> {(name, spec): {cell: figure}}. ONE pool of `workers` processes takes everything at once, in three waves that
    each fill the pool: (1) every plan's SIGNAL job and every plan's impulse PHASE BLOCKS together; (2) the filter-cell read of each plan once its
    blocks are in (the DSD1024 / DSD2048 reads, ~3 GB each, are held to 3 at a time)."""
    from concurrent.futures import ProcessPoolExecutor
    paths.ensure_work()
    names = sorted({n for n, _, _ in items})
    key_of = {plan: (n, spec) for n, spec, plan in items}
    submitted = {"vectors": 0, "signal": 0, "phase_blocks": 0, "filter": 0}
    with ProcessPoolExecutor(max_workers=workers) as ex:
        list(ex.map(dm.make_vector, [(paths.repo_root, paths.work_dir, nm) for nm in names]))
        submitted["vectors"] = len(names)
        sig = [ex.submit(signal_job, (paths.repo_root, paths.work_dir, plan, n)) for n, _, plan in items]
        submitted["signal"] = len(sig)
        blocks = {}
        for n, spec, plan in sorted(items, key=lambda t: -dsd_cell(t[0])["ratio"]):
            R = dsd_cell(n)["ratio"]
            nb = min(R, PHASE_BLOCK_JOBS)
            edges = [R * i // nb for i in range(nb + 1)]
            blocks[plan] = [ex.submit(impulse_block, (paths.repo_root, paths.work_dir, plan, n, edges[i], edges[i + 1])) for i in range(nb)]
            submitted["phase_blocks"] += nb
        out = {}
        flt = []
        heavy_gate = []
        for n, spec, plan in sorted(items, key=lambda t: -dsd_cell(t[0])["ratio"]):
            parts = [f.result()[2] for f in blocks[plan]]
            flt.append(ex.submit(filter_job, (paths.repo_root, paths.work_dir, plan, n, parts)))
            submitted["filter"] += 1
            if dsd_cell(n)["ratio"] >= 64 and len(flt) % 3 == 0:        # memory: let the heavy reads drain three at a time
                for f in flt[-3:]:
                    f.result()
        for f in sig + flt:
            plan, fam, n, res = f.result()
            if "error" in res:
                raise RuntimeError(f"{n} {key_of[plan][1]} {fam}" + chr(10) + res["error"])
            out.setdefault(key_of[plan], {}).update(res)
            log(f"[cand] {fam:6s} {n:8s} {key_of[plan][1]:12s} ok")
    log(f"[cand] jobs submitted to ONE pool of {workers} workers: {submitted}")
    return out


def verdicts(paths, name, figs):
    q = json.load(open(paths.dsd_quality_json, encoding="utf8"))
    v = q["figs"][name][q["peer"]]
    fo = dsd_cell(name)["fo"]
    return "".join(dm.verdict_of(k, figs.get(k), v[k], fo) for k in dm.CELL_KEYS)


PREC_LUT = [24, 28, 32, 36, 40, 46, 58]       # stage-1 table fractional bits tried (the integer tables, exact sums)
PREC_FIR = [-1, 24, 30, 36, 42, 48, 0]        # the multibit stages' coefficients: -1 = float32, n = n fractional bits, 0 = double


def precision(paths, name, spec, workers, log=print):
    """the coefficient precision the DOUBLE face needs: the plan re-run with its stage-1 tables at fewer fractional bits (qlut), and with its
    multibit stages' coefficients rounded to a fixed-point grid or to float32 (qfir); the filter cells on the double output through the harness's own
    reader. -> {label: {RIP, F3, DC, ALI, STOP}}"""
    from multiprocessing import Pool
    plan = design(paths, name, spec, log)["plan"]
    text = open(plan, encoding="utf8").read()
    pdir = os.path.join(cand_dir(paths), "plans", "prec")
    os.makedirs(pdir, exist_ok=True)
    variants = {}
    for q in PREC_LUT:
        variants[f"qlut={q}"] = f"qlut {q}\n"
    for q in PREC_FIR:
        variants[f"qfir={'f32' if q < 0 else ('double' if q == 0 else q)}"] = f"qfir {q}\n"
    jobs = []
    for label, hdr in variants.items():
        p = os.path.join(pdir, f"{name}__{spec.replace(':', '_').replace('+', '-')}__{label.replace('=', '')}.plan")
        with open(p, "w", newline="\n") as fh:
            fh.write(hdr + text)
        jobs.append((paths.repo_root, paths.work_dir, p, "filter", name))
    lab = {j[2]: l for j, l in zip(jobs, variants)}
    out = {}
    with Pool(min(workers, len(jobs))) as pool:
        for p, fam, n, res in pool.imap_unordered(job, jobs, chunksize=1):
            if "error" in res:
                raise RuntimeError(res["error"])
            out[lab[p]] = {k: res[k] for k in ("RIP", "F3", "DC", "ALI", "STOP")}
    return out


def cost(paths, name, plan, channels=1, rounds=5, core=None, log=lambda s: None):
    import dsd_cost
    return dsd_cost.live_line(paths, name, channels, rounds, core, log=log, cand=plan)


def _design_job(args):
    repo_root, work_dir, n, s = args
    design(Paths(repo_root, work_dir), n, s, lambda m: None)
    return n, s


def cmd_candidates(paths, rates, specs, do, workers, core, rounds, channels, out_path=None, log=print):
    """design / info / quality / cost for each (rate, spec); a JSON record of what ran -> out_path"""
    doc = {"note": "candidate shapes on the committed harness; cells on the candidate's DOUBLE output against VHQ; cost = dsd-cost-live "
                   "protocol with --cand (host proxy, mono unless stated)", "rows": {}}
    if out_path and os.path.exists(out_path):
        doc = json.load(open(out_path, encoding="utf8"))
    from concurrent.futures import ProcessPoolExecutor
    combos = [(n, s) for n in rates for s in specs if s.partition(":")[0] == "A" or math.prod(int(x) for x in s.partition(":")[0].split("+")) == dsd_cell(n)["ratio"]]
    with ProcessPoolExecutor(max_workers=max(1, min(workers, len(combos)))) as ex:          # the designs (Remez searches) in parallel, cached on disk
        list(ex.map(_design_job, [(paths.repo_root, paths.work_dir, n, s) for n, s in combos]))
    items = []
    for n in rates:
        for s in [s for (nn, s) in combos if nn == n]:
            d = design(paths, n, s, log)
            row = doc["rows"].setdefault(f"{n}|{s}", {})
            row["design"] = d["info"]
            row["plan"] = d["plan"]
            items.append((n, s, d["plan"]))
            if "info" in do:
                row["info1"] = info_of(paths, d["plan"], 1)
                row["info6"] = info_of(paths, d["plan"], 6)
    if "quality" in do:
        res = quality(paths, items, workers, log)
        for (n, s), figs in res.items():
            row = doc["rows"][f"{n}|{s}"]
            row["figs"] = figs
            row["verdict"] = verdicts(paths, n, figs)
            row["cells"] = dm.CELL_KEYS
    if "precision" in do:
        for n, s, _ in items:
            doc["rows"][f"{n}|{s}"]["precision"] = precision(paths, n, s, workers, log)
    if "cost" in do:
        for n, s, plan in items:
            line, r = cost(paths, n, plan, channels, rounds, core)
            doc["rows"][f"{n}|{s}"]["cost" + ("" if channels == 1 else f"_ch{channels}")] = {
                "line": line, "ENG_NS": r["ENG"]["ns_median"], "VHQ_NS": r["VHQ"]["ns_median"], "ENG_VHQ": r["ratio_ENG_VHQ"], "rounds": rounds}
            log(f"[cost] {n} {s}: {line}")
    if out_path:
        os.makedirs(os.path.dirname(out_path), exist_ok=True)
        with open(out_path, "w", encoding="utf8", newline="\n") as fh:
            json.dump(doc, fh, indent=1)
            fh.write("\n")
    return doc


def table(doc, rates=None, specs=None):
    out = []
    for key, row in doc["rows"].items():
        n, s = key.split("|")
        if (rates and n not in rates) or (specs and s not in specs):
            continue
        d = row["design"]
        line = f"{n:8s} {s:10s} taps {d['taps']}"
        if "info1" in row:
            i = row["info1"]
            line += f"  lookups/fr {i['lookups_per_frame']:.1f} macs/fr {i['macs_per_frame']:.0f} delay {i['delay_frames']:.2f} fr tables {i['tables'] / 1024:.0f} KiB state/ch {i['state_per_channel'] / 1024:.1f} KiB"
        if "verdict" in row:
            line += "  verdict " + row["verdict"]
        for ck in ("cost", "cost_ch6"):
            if ck in row:
                line += f"  {ck} ENG {row[ck]['ENG_NS']:.1f} ns VHQ {row[ck]['VHQ_NS']:.1f} ENG_VHQ {row[ck]['ENG_VHQ']:.3f}"
        out.append(line)
    return "\n".join(out)
