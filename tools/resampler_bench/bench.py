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

"""resampler_bench -- benches the Engine's PCM resampler, all four modes, LIVE
against libsoxr VHQ on one analysis chain over all 272 ordered pairs of S, for QUALITY (its metrics and
bands; ALL FOUR modes in the DOUBLE domain against VHQ at float64 -- config.DOMAIN) and for COST (ratio of medians
over N interleaved runs on a pinned core against libsoxr VHQ built natively at a pinned commit; a ratio above 1.0 is a miss; no
tolerance band; the DEVICE leg is the verdict, the host leg informational).

THE RULER: the Engine and the peer are WARMED ALIKE and the
RING DRAIN IS COUNTED AS PRODUCED -- one measuring function for both sides in src/rs_time.cpp (measure()); the rule, its reasons and
the bias it removes are declared in cost.py. Ratio of medians, no band. A cost document carries "ruler"; one without it
was taken under an earlier, unamended rule. The pair's untimed warm-up
spin streams memory (16 MB, strided, 300 ms; rs_time.cpp warm_spin()) instead of computing, the same for both sides, and N is 9
rounds; the miss rule is a ratio above 1.0.

THE SOVEREIGN DECIMATOR: the same harness benches the DSD -> PCM decimator (the contestants ENG / FFM / VHQ / IDEAL
over the rate set D, config.DSD_*, pairs.DSD_SET). Commands (each its own, none touches a Furnace file or baseline):
  dsd-build           the drivers dsd_probe + dsd_time over the PRODUCTION decimator and modulator, the pinned libsoxr and FFmpeg n7.1's dsd.c
  dsd-quality         the held cells (dsd_metrics.py) for every rate and unit on a process pool -> baseline/dsd_quality.json
  dsd-cost            ns per output sample, ENG vs native VHQ vs FFmpeg (dsd_cost.py), serial on one pinned core -> baseline/dsd_cost.json
  dsd-cost-live RATE [--channels N] [--rounds K] [--pattern random|idle]
                      ONE rate (e.g. DSD64) read LIVE at the production chunking (config.DSD_REFILL_BYTES = 4096 bytes per channel per call), ENG
                      as one planar N-channel call; prints exactly one line "ENG_NS=<x> VHQ_NS=<y> FFM_NS=<z> ENG_VHQ=<r1> ENG_FFM=<r2>" (ns per
                      output sample per channel; ratios of medians) and writes nothing
  dsd-build-device    dsd_time_arm64: dsd_time cross-compiled (NDK clang, android-29, libc++ static) over the PRODUCTION dsd_decimator.cpp at a mirror of its shipped Release
                      flags, against the arm64 libsoxr; builds only, touches no phone
  dsd-device-cost --serial S [--core N] [--channels N] [--rounds K] [--input-mb M] [--device-do cost,latency] [--rate DSD64] [--out PATH]
                      the DEVICE leg: builds, pushes dsd_time_arm64 to /data/local/tmp/rsbench, runs ENG vs native VHQ (ns per output sample per channel,
                      interleaved rounds, one pinned core, random AND idle input, every rate) and the construction / first-frame latencies (us, median and
                      worst) -> a JSON document under build/out/ (default dsd_device_cost.json); never baseline/dsd_cost.json
  dsd-feasibility     the single-direct-FIR bound (dsd_feasibility.py) -> baseline/dsd_feasibility.json
  dsd-emit            test/dsd_decimator_floors.generated.h from the two baselines       dsd-check-tables [--remeasure]   re-derive and diff it
  dsd-d10 [R BYTES [CHUNK]]   the witness of the whole frames the core emits for a byte count that is not a multiple of R/8
  dsd-all             build, quality, cost, feasibility, emit
  dsd-candidates [--rates DSD64,..] [--specs A,4+2,..] [--do design,info,quality,cost] [--results PATH] [--channels N] [--rounds K]
                      CANDIDATE shapes (dsd_candidates.py: plan files designed from first principles, run by src/dsd_candidates.cpp inside
                      dsd_probe / dsd_time) on this harness, cells on the candidate's double output against VHQ, cost by the dsd-cost-live protocol;
                      no production source is touched. The record goes to --results (default build/cand/results.json)
Flags --emit / --check-tables with --dsd select the decimator's emit / check.

THE METHOD: a cure is ITERATED on the 24-pair ITERATION_SUBSET (config.py; each pair named with the ratio class it
stands for) -- `bench.py all --subset`: build, quality (the 24 pairs, all four modes + VHQ, plus the carried cells' 15 further pairs for
E0 / E3 / VHQ), host cost, the carried cells -> baseline/carried_cells.json; a few minutes. The FULL 272-pair S remains the WITNESS
(`bench.py all --emit`), run once when the work is done.

    python tools/resampler_bench/bench.py peer-build [--which host|device|both]
                                                                    fetch libsoxr at the pinned commit (verified, FULL sha) and build it
                                                                    twice, static: host (WITH_CR64S=OFF) and arm64 (NDK)
    python tools/resampler_bench/bench.py build                      compile the drivers against the production resampler
    python tools/resampler_bench/bench.py all --subset [--workers N] ITERATION: build, 24-pair quality + host cost + carried cells; the
                                                                    raw results and aggregates live under <work>/out_iter, <work>/iter
                                                                    (never the committed baseline, except carried_cells.json)
    python tools/resampler_bench/bench.py quality [--workers N] [--fresh]
                                                                    every pair x every contestant -> <work>/out/pair_*.json
                                                                    (--fresh wipes <work>/out first; `all` always does)
    python tools/resampler_bench/bench.py aggregate                  fold the raw results -> baseline/quality.json
    python tools/resampler_bench/bench.py cost [--runs N] [--core K] HOST cost, informational -> baseline/cost.json
    python tools/resampler_bench/bench.py device-cost --serial S --core 7 [--modes 0123] [--out PATH]
                                                                    DEVICE cost (the verdict): cross-compile, push, run on the
                                                                    phone's pinned core, pull -> baseline/cost_device.json, then emit;
                                                                    with --out: a MEASUREMENT only (the document to PATH, nothing
                                                                    emitted, the baseline untouched -- the BEFORE / AFTER runs);
                                                                    with --paired-root R --paired-work-dir W --paired-out P: the
                                                                    tree R measured in the SAME sitting, interleaved with this one
                                                                    by pair batch (--batch, alternating order), its document to P
    python tools/resampler_bench/bench.py carried                    the 28 carried cells alone (15 pairs, E0 / E3 / VHQ) -> baseline/carried_cells.json
    python tools/resampler_bench/bench.py --emit                     header + cells + carried cells + goldens + csv + verdict table
    python tools/resampler_bench/bench.py --check-tables             re-derive EVERYTHING emitted; diff byte for byte
    Order: `bench.py ... --emit` first (it writes the floors header), THEN `python tools/resampler_filter_design.py --emit`
    (its rows header reads one line of the floors header at generation); a stale rows header turns --check-tables red, loudly.
    python tools/resampler_bench/bench.py verdicts                   print the S / P / I table and the headline counts
    python tools/resampler_bench/bench.py all                        the WITNESS: build, quality (fresh), aggregate, cost (host), emit

Paths: --repo-root (or RSBENCH_REPO_ROOT; default three levels up), --work-dir (or RSBENCH_WORK_DIR; default
tools/resampler_bench/build, untracked), RSBENCH_PEER_BUILD (the libsoxr build trees, a short path). --pairs limits any sweep:
"44100:48000,96000:44100". Dependencies: requirements.txt (soxr, scipy, numpy); cmake + ninja + the NDK from the Android SDK."""
import argparse
import json
import os
import shutil
import subprocess
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

from config import CARRIED_CELLS, CONTESTANTS, IDEAL, MODES, PEER, Paths, subset_pairs  # noqa: E402
from pairs import PAIRS, cell  # noqa: E402


def parse_pairs(text):
    if not text:
        return list(PAIRS)
    out = []
    for item in text.split(","):
        s, r = item.split(":")
        out.append((int(s), int(r)))
    return out


def carried_pairs():
    """the distinct pairs of the 28 carried cells, in S order"""
    seen = {(c[0], c[1]) for c in CARRIED_CELLS}
    return [p for p in PAIRS if p in seen]


# The job is one (pair, contestant): the long pairs (8 -> 768 kHz: the segment is 2^19 samples, every tone a megasample run) dominate the
# wall clock, and a pair-sized job would put four contestants' worth of them on one worker.
def _quality_job(args):
    repo_root, work_dir, out_dir, S, R, name = args
    import traceback
    from chain import Chain
    from metrics import run_pair
    paths = Paths(repo_root, work_dir)
    fn = os.path.join(out_dir, f"pair_{S}_{R}_{name}.json")
    if os.path.exists(fn):
        return (S, R, name), "skip"
    t = time.time()
    try:
        r = run_pair(Chain(paths), cell(S, R), [name])
        tmp = fn + ".part"
        with open(tmp, "w", encoding="utf8") as fh:
            json.dump(r, fh, indent=1)
        os.replace(tmp, fn)
        return (S, R, name), f"ok {time.time() - t:.0f}s"
    except Exception:
        return (S, R, name), "FAIL " + traceback.format_exc()


def _job_weight(S, R, name):
    """a rough relative cost, to start the longest jobs first: the analysis segment follows the target rate; an engine run also follows the source's
    stretch of samples and the impulse-response FFTs"""
    return R + 0.5 * S + (0 if name == PEER else 0.25 * R)


def run_quality_jobs(paths, jobs, workers, out_dir):
    """jobs: [(S, R, contestant names)] -> one process-pool job per (pair, contestant), the heaviest first"""
    from multiprocessing import Pool
    paths.ensure_work()
    os.makedirs(out_dir, exist_ok=True)
    work = [(paths.repo_root, paths.work_dir, out_dir, S, R, nm) for (S, R, names) in jobs for nm in names]
    work.sort(key=lambda j: -_job_weight(j[3], j[4], j[5]))
    t0 = time.time()
    fails = 0
    with Pool(workers) as p:
        for pr, st in p.imap_unordered(_quality_job, work, chunksize=1):
            print(pr, st, flush=True)
            fails += st.startswith("FAIL")
    print(f"[quality] {len(jobs)} pairs, {len(work)} pair-contestant jobs, {fails} failed, wall {time.time() - t0:.0f} s", flush=True)
    return fails == 0


def cmd_quality(paths, pairs, workers, names, fresh=False):
    if fresh:
        shutil.rmtree(paths.out_dir, ignore_errors=True)
    return run_quality_jobs(paths, [(S, R, names) for (S, R) in pairs], workers, paths.out_dir)


def aggregate_rows(out_dir, pairs, names=None):
    """fold the per-contestant raw results of each pair (merged in CONTESTANTS order) -> aggregate rows; a pair missing any of `names` is missing"""
    from metrics import aggregate_pair
    names = [n for n in CONTESTANTS if n in (names or CONTESTANTS)]
    rows, missing = [], []
    for (S, R) in pairs:
        parts = [os.path.join(out_dir, f"pair_{S}_{R}_{nm}.json") for nm in names]
        if not all(os.path.exists(f) for f in parts):
            missing.append((S, R))
            continue
        raw = None
        for nm, f in zip(names, parts):
            d = json.load(open(f, encoding="utf8"))
            if raw is None:
                raw = {"src": d["src"], "tgt": d["tgt"], "cell": d["cell"], "contestants": {}}
            raw["contestants"][nm] = d["contestants"][nm]
        rows.append(aggregate_pair(raw))
    return rows, missing


def quality_doc(rows, missing, extra=None):
    from config import DOMAIN, PEER_OF
    doc = {"bench": "resampler_bench quality (bench of 2026-10-23, cells scaled per pair)", "pairs": rows,
           "missing": missing, "contestants": CONTESTANTS,
           "domain": dict(DOMAIN), "peer_of": dict(PEER_OF),
           "domain_note": "Ruled 2026-10-31: ALL FOUR modes are read on the resampler's DOUBLE output (before the float32 "
                          "cast) from an exact float64 source against VHQ run with float64 I/O (python-soxr ResampleStream dtype float64 = SOXR_FLOAT64_I "
                          "both ways). Contestant " + PEER + " is the one peer."}
    doc.update(extra or {})
    return doc


def cmd_aggregate(paths, pairs, names=None):
    rows, missing = aggregate_rows(paths.out_dir, pairs, names)
    _write_json(paths.quality_json, quality_doc(rows, missing))
    print(f"[aggregate] {len(rows)} pairs -> {paths.quality_json}; missing {len(missing)}")
    return not missing


def _write_json(path, doc):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", encoding="utf8", newline="\n") as fh:
        json.dump(doc, fh, indent=1)
        fh.write("\n")


def cmd_cost(paths, pairs, runs, core, out_samples, modes, dest=None):
    from cost import default_core, run_cost
    core = default_core() if core is None else core
    doc = run_cost(paths, pairs, runs, out_samples, core, modes)
    dest = dest or paths.cost_json
    _write_json(dest, doc)
    print(f"[cost] host proxy (informational): {len(pairs)} pairs, wall {doc['wall_seconds']:.0f} s -> {dest}")
    print(json.dumps(doc["per_mode"], indent=1))
    return doc


def cmd_device_cost(paths, pairs, serial, core, runs, out_samples, modes, dest=None, paired=None, paired_out=None, batch=17):
    from cost import run_device_cost, run_device_cost_paired
    if not serial:
        print("device-cost needs --serial <adb serial>")
        return False
    core = 7 if core is None else core
    if paired:
        if not paired_out:
            print("--paired-root needs --paired-out (the paired tree's document is a measurement, never the baseline)")
            return False
        doc, pdoc = run_device_cost_paired(paths, paired, pairs, serial, core, runs, out_samples, modes, batch=batch)
        _write_json(paired_out, pdoc)
        print(f"[device-cost] paired tree {paired.repo_root}: wall {pdoc['wall_seconds']:.0f} s -> {paired_out}")
        print(json.dumps({"per_mode": pdoc["per_mode"], "freq": pdoc["freq"]}, indent=1))
    else:
        doc = run_device_cost(paths, pairs, serial, core, runs, out_samples, modes)
    _write_json(dest or paths.cost_device_json, doc)
    print(f"[device-cost] {len(pairs)} pairs, wall {doc['wall_seconds']:.0f} s -> {dest or paths.cost_device_json}")
    print(json.dumps({"per_mode": doc["per_mode"], "freq": doc["freq"]}, indent=1))
    print_family_ge16(doc)
    if dest:                                            # a measurement: nothing emitted
        return True
    return cmd_emit(paths, goldens=False)               # the header, csv and verdict table carry the device figure


def print_family_ge16(doc):
    """the >= 16x upsampling family (the kDftUpN rows) highlighted: the device ratio per mode, min / median / max / count > 1.0"""
    import statistics
    rows = [r for r in doc["pairs"] if r["tgt"] >= 16 * r["src"]]
    print(f"[device-cost] >= 16x UPSAMPLING FAMILY: {len(rows)} pairs")
    for m in MODES:
        rs = [r["modes"][m]["ratio"] for r in rows if m in r["modes"]]
        if rs:
            print(f"   {m}: min {min(rs):.3f}  median {statistics.median(rs):.3f}  max {max(rs):.3f}  count > 1.0: {sum(1 for x in rs if x > 1.0)}/{len(rs)}")


def cmd_emit(paths, goldens=True):
    from emit import emit, emit_goldens, load_baseline, summary
    q, c, d = load_baseline(paths)
    emit(paths, q, c, d)
    if goldens:
        count = emit_goldens(paths)
        size = os.path.getsize(paths.goldens_json)
        print(f"[emit] {paths.goldens_json}: {size / 1e6:.2f} MB, {count} vectors")
    print(json.dumps(summary(q, c, d), indent=1))
    return True


def cmd_check(paths, goldens=True):
    from emit import check_tables, load_baseline
    q, c, d = load_baseline(paths)
    return check_tables(paths, q, c, d, goldens=goldens)


def cmd_verdicts(paths):
    from emit import load_baseline, summary, verdict_table
    q, c, d = load_baseline(paths)
    print(verdict_table(q, c, d))
    print(json.dumps(summary(q, c, d), indent=1))
    return True


def cmd_carried(paths, workers, fresh=True):
    """the 28 carried cells alone: their 15 pairs through E0 / E3 / VHQ -> baseline/carried_cells.json"""
    from emit import render_carried
    out = paths.iter_out_dir
    if fresh:
        shutil.rmtree(out, ignore_errors=True)
    pairs = carried_pairs()
    ok = run_quality_jobs(paths, [(S, R, ["E0", "E3", PEER, IDEAL]) for (S, R) in pairs], workers, out)
    rows, missing = aggregate_rows(out, pairs, ["E0", "E3", PEER, IDEAL])
    text = render_carried({(r["src"], r["tgt"]): r for r in rows})
    with open(paths.carried_json, "w", encoding="utf8", newline="\n") as fh:
        fh.write(text)
    print_carried(json.loads(text), paths.carried_json)
    return ok and not missing


def print_carried(doc, where):
    print(f"[carried] {doc['open']} open, {doc['cured']} cured of {doc['count']} (measured {doc['measured']}); worst margin "
          f"{doc['worst_margin_db'] if doc['worst_margin_db'] is None else round(doc['worst_margin_db'], 3)} dB -> {where}")


def cmd_iterate(paths, workers, runs, core, out_samples, modes, cxx, names, build=True):
    """ITERATION (--subset): build, then the 24-pair subset through all four modes + VHQ and the carried cells' further pairs through
    E0 / E3 / VHQ in ONE pool, the subset's host cost, the carried cells. Prints the verdict table of the 24 and the headline counts."""
    from emit import compact_summary, render_carried, verdict_table
    t0 = time.time()
    if build:
        from build import build_all
        build_all(paths, cxx, log=lambda m: None)
        print(f"[iterate] drivers built, {time.time() - t0:.0f} s", flush=True)
    sub = subset_pairs()
    extra = [p for p in carried_pairs() if p not in sub]
    out = paths.iter_out_dir
    shutil.rmtree(out, ignore_errors=True)
    jobs = [(S, R, names) for (S, R) in sub] + [(S, R, ["E0", "E3", PEER, IDEAL]) for (S, R) in extra]
    ok = run_quality_jobs(paths, jobs, workers, out)
    rows, missing = aggregate_rows(out, sub, names)
    qdoc = quality_doc(rows, missing, {"subset": True})
    _write_json(os.path.join(paths.iter_dir, "quality.json"), qdoc)
    crow, cmiss = aggregate_rows(out, sorted(set(sub) | set(carried_pairs())), ["E0", "E3", PEER, IDEAL])
    ctext = render_carried({(r["src"], r["tgt"]): r for r in crow})
    with open(paths.carried_json, "w", encoding="utf8", newline="\n") as fh:
        fh.write(ctext)
    cdoc = cmd_cost(paths, sub, runs, core, out_samples, modes, dest=os.path.join(paths.iter_dir, "cost.json"))
    print(verdict_table(qdoc, cdoc, None))
    print(compact_summary(qdoc, cdoc, None))
    print_carried(json.loads(ctext), paths.carried_json)
    print(f"[iterate] 24-pair subset + {len(extra)} carried pairs, wall {time.time() - t0:.0f} s")
    return ok and not missing and not cmiss


def cmd_stage(paths, pairs, modes, only=None):
    """PER-STAGE figures (every stage passes its per-stage figure before the path-level floor is read): each stage of each pair under each
    mode, driven alone through rs_probe `stage K`; for a minimum-phase stage also the deviation from its linear twin."""
    from chain import Chain, stage_response
    ch = Chain(paths)
    for (S, R) in pairs:
        nl = cell(S, R)["nyquist_low_hz"]
        for m in modes:
            k = only if only is not None else 0
            while True:
                try:
                    taps, rec = ch.stage_taps(int(m), S, R, k)
                except RuntimeError as e:
                    print(f"{S}->{R} E{m} stage {k}: {e}")
                    break
                ref = ch.stage_taps(int(m), S, R, k, twin=True)[0] if int(m) in (1, 2) else None
                r = stage_response(taps, rec, nl, ref)
                print(f"{S}->{R} E{m} stage {k}/{rec['of']} {r['kind']} {rec['rateIn']}->{rec['rateOut']} (p/q {rec['p']}/{rec['q']}): taps {r['taps']}, "
                      f"pass ripple {r['pass_ripple_db']:.5f} dB, stop {r['stop_db'] if r['stop_db'] is None else round(r['stop_db'], 2)} dB"
                      + (f", dev from linear twin {r['mag_dev_db']:.4f} dB" if "mag_dev_db" in r else ""))
                if only is not None or k + 1 >= rec["of"]:
                    break
                k += 1
    return True


def _dsd_load(paths, which):
    p = {"quality": paths.dsd_quality_json, "cost": paths.dsd_cost_json}[which]
    if not os.path.exists(p):
        raise SystemExit(f"{p} missing: run bench.py dsd-{which} first")
    return json.load(open(p, encoding="utf8"))


def cmd_dsd_quality(paths, workers):
    import dsd_metrics
    doc = dsd_metrics.run_quality(paths, workers)
    _write_json(paths.dsd_quality_json, doc)
    print(dsd_metrics.table(doc))
    print(dsd_metrics.ultra_table(doc))
    return True


def cmd_dsd_cost(paths, runs, core, out_samples):
    import dsd_cost
    core = (os.cpu_count() or 2) - 1 if core is None else core
    doc = dsd_cost.run_cost(paths, runs, out_samples, core)
    _write_json(paths.dsd_cost_json, doc)
    return True


def cmd_dsd_cost_live(paths, args, channels, rounds, core, pattern="random"):
    """exactly one stdout line (see dsd_cost.live_line); diagnostics to stderr; no file written; exit 0"""
    import dsd_cost
    from pairs import DSD_SET
    if len(args) != 1 or args[0] not in [n for n, _, _ in DSD_SET]:
        raise SystemExit("usage: bench.py dsd-cost-live <" + "|".join(n for n, _, _ in DSD_SET) + "> [--channels N] [--rounds K]")
    line, _ = dsd_cost.live_line(paths, args[0], channels, rounds or dsd_cost.LIVE_ROUNDS, core, log=lambda s: print(s, file=sys.stderr), pattern=pattern)
    print(line)
    return True


def cmd_dsd_build_device(paths):
    from build import build_dsd_device
    drv, recipe = build_dsd_device(paths)
    print(json.dumps({"driver": drv, **recipe}, indent=1))
    return True


def cmd_dsd_device_cost(paths, a):
    import dsd_cost
    if not a.serial:
        raise SystemExit("dsd-device-cost needs --serial <adb serial>")
    out = os.path.abspath(a.out or os.path.join(paths.out_dir, "dsd_device_cost.json"))
    if os.path.abspath(paths.dsd_cost_json) == out:
        raise SystemExit("dsd-device-cost never overwrites the host baseline " + paths.dsd_cost_json)
    paths.ensure_work()
    doc = dsd_cost.run_device(paths, a.serial, a.core, a.rounds or dsd_cost.DEVICE_ROUNDS, 2 if a.channels is None else a.channels,
                              int(a.input_mb * (1 << 20)), tuple(a.device_do.split(",")), only=a.rate, log=lambda s: print(s, file=sys.stderr))
    _write_json(out, doc)
    print(f"[dsd-device-cost] wall {doc['wall_seconds']:.0f} s -> {out}")
    return True


def cmd_dsd_feasibility(paths, core):
    import dsd_feasibility
    core = (os.cpu_count() or 2) - 1 if core is None else core
    doc = dsd_feasibility.run_feasibility(paths, _dsd_load(paths, "quality"), _dsd_load(paths, "cost"), core)
    _write_json(paths.dsd_feasibility_json, doc)
    print(dsd_feasibility.table(doc))
    return True


def cmd_dsd_emit(paths):
    import dsd_emit
    q, c = dsd_emit.load(paths)
    dsd_emit.emit(paths, q, c)
    return True


def cmd_dsd_check(paths, remeasure, workers):
    import dsd_emit
    q, c = dsd_emit.load(paths)
    ok = dsd_emit.check_tables(paths, q, c)
    if remeasure:
        ok = dsd_emit.remeasure_check(paths, q, workers) and ok
    return ok


def cmd_dsd_d10(paths, args):
    """a trailing partial frame (carried by the core, drained by flush; this prints the witness). Default: one call per (ratio, bytes) over a sweep; or the one (R, BYTES[, CHUNK]) asked for"""
    runs = [tuple(int(x) for x in args)] if args else [(r, b) for r in (8, 16, 64, 128) for b in (4096, 4097, 4096 + r // 8 - 1)]
    from pairs import DSD_SET
    fo_of = {fs // fo: fo for _, fs, fo in reversed(DSD_SET)}        # a representative output rate per ratio (ratio 8: DSD64's 352.8 kHz)
    for a in runs:
        r = subprocess.run([paths.driver("dsd_probe"), "d10", *map(str, a), "--out-hz", str(fo_of[int(a[0])])], capture_output=True, text=True)
        print(r.stdout.strip() or r.stderr.strip())
    return True


def main(argv=None):
    ap = argparse.ArgumentParser(prog="bench.py", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", nargs="?", choices=["peer-build", "build", "quality", "aggregate", "cost", "device-cost", "emit",
                                                   "check-tables", "verdicts", "carried", "stage", "all",
                                                   "dsd-build", "dsd-build-device", "dsd-device-cost", "dsd-quality", "dsd-cost", "dsd-cost-live", "dsd-feasibility", "dsd-emit", "dsd-check-tables",
                                                   "dsd-d10", "dsd-all", "dsd-candidates"])
    ap.add_argument("--dsd", action="store_true", help="with --emit / --check-tables: the Sovereign Decimator's header instead of the Furnace's")
    ap.add_argument("--remeasure", action="store_true", help="dsd-check-tables: also re-run the quality jobs and compare every figure with the baseline")
    ap.add_argument("args", nargs="*", help="dsd-d10: R BYTES [CHUNK]; dsd-cost-live: RATE (DSD64 .. DSD2048)")
    ap.add_argument("--channels", type=int, default=None, help="dsd-cost-live, dsd-candidates (default 1) and dsd-device-cost (default 2): ENG as ONE planar N-channel MultiStageDsdDecimator call (peers: the mono figure per channel)")
    ap.add_argument("--rounds", type=int, default=None, help="dsd-cost-live: interleaved rounds (default dsd_cost.LIVE_ROUNDS)")
    ap.add_argument("--pattern", choices=["random", "idle"], default="random", help="dsd-cost-live: the input bytes for ENG, VHQ and FFM alike: random, or idle (every byte 0x69, the DSD transport idle)")
    ap.add_argument("--input-mb", type=float, default=16.0, help="dsd-device-cost: DSD MiB per channel per timed run (outputs = this / (R/8)); the host live default is 16")
    ap.add_argument("--device-do", default="cost,latency", help="dsd-device-cost: any of cost,latency")
    ap.add_argument("--rate", default=None, help="dsd-device-cost: one rate only (DSD64 .. DSD2048; default all)")
    ap.add_argument("--rates", default=None, help="dsd-candidates: comma list of DSD64 .. DSD2048 (default all)")
    ap.add_argument("--specs", default="A", help="dsd-candidates: comma list of shapes: A (direct), 4+2, 2+2+2, 8+2:r (Parks-McClellan sharp stage) ...")
    ap.add_argument("--do", default="design,info,quality", help="dsd-candidates: any of design,info,quality,cost")
    ap.add_argument("--results", default=None, help="dsd-candidates: the JSON record (default <work>/cand2/results.json)")
    ap.add_argument("--stage", type=int, default=None, help="stage: only this stage index (default: every stage of the pair)")
    ap.add_argument("--emit", action="store_true", help="same as the emit command")
    ap.add_argument("--check-tables", action="store_true", help="same as the check-tables command (exit 1 on a difference)")
    ap.add_argument("--subset", action="store_true", help="with `all`: the ITERATION run on config.ITERATION_SUBSET (24 pairs) instead of the 272-pair witness")
    ap.add_argument("--fresh", action="store_true", help="quality: wipe the raw results first (the witness `all` always does)")
    ap.add_argument("--no-build", action="store_true", help="all --subset: skip the driver build")
    ap.add_argument("--repo-root", default=None)
    ap.add_argument("--work-dir", default=None)
    ap.add_argument("--cxx", default=None, help="C++ compiler for the drivers (default: clang++/g++ on PATH, else the VS clang)")
    ap.add_argument("--pairs", default=None, help='subset, e.g. "44100:48000,96000:44100" (default: all 272)')
    ap.add_argument("--workers", type=int, default=max(1, min(24, ((os.cpu_count() or 2) * 3) // 4)))
    ap.add_argument("--contestants", default=",".join(CONTESTANTS))
    ap.add_argument("--runs", type=int, default=9, help="I11: interleaved rounds per pair (the N of the ratio of medians)")
    ap.add_argument("--core", type=int, default=None, help="I11: the pinned core (host default: the last one; device-cost default: 7)")
    ap.add_argument("--serial", default=None, help="device-cost: the adb serial of the phone")
    ap.add_argument("--modes", default="0123", help="cost / device-cost: the Engine modes timed, a string of mode numbers (default 0123)")
    ap.add_argument("--which", default="both", choices=["host", "device", "both"], help="peer-build: which leg")
    ap.add_argument("--out-samples", type=int, default=500000, help="I11: output samples per run")
    ap.add_argument("--out", default=None, help="cost / device-cost: write the cost document here and emit nothing (a measurement run)")
    ap.add_argument("--paired-root", default=None, help="device-cost: a second tree measured in the SAME sitting, interleaved by pair batch")
    ap.add_argument("--paired-work-dir", default=None, help="device-cost: the second tree's work directory")
    ap.add_argument("--paired-out", default=None, help="device-cost: where the second tree's document goes (never the baseline)")
    ap.add_argument("--batch", type=int, default=17, help="device-cost --paired-root: pairs per interleaved batch")
    ap.add_argument("--no-goldens", action="store_true", help="emit / check without the golden vectors (they re-run the drivers)")
    a = ap.parse_args(argv)
    paths = Paths(a.repo_root, a.work_dir)
    cmd = a.command or ("emit" if a.emit else "check-tables" if a.check_tables else None)
    if a.dsd and cmd in ("emit", "check-tables"):
        cmd = "dsd-" + cmd
    if cmd and cmd.startswith("dsd-"):
        return 0 if main_dsd(cmd, a, paths) else 1
    if cmd is None:
        ap.print_help()
        return 2
    if a.subset and cmd != "all":
        print("--subset goes with `all`")
        return 2
    if a.subset:
        return 0 if cmd_iterate(paths, a.workers, a.runs, a.core, a.out_samples, a.modes, a.cxx, a.contestants.split(","), build=not a.no_build) else 1
    pairs = parse_pairs(a.pairs)
    names = a.contestants.split(",")
    ok = True
    if cmd == "peer-build":
        from peer_build import cmd_peer_build
        ok = cmd_peer_build(paths, a.which)
    if cmd in ("build", "all"):
        from build import build_all
        print(json.dumps(build_all(paths, a.cxx), indent=1))
    if cmd in ("quality", "all"):
        ok = cmd_quality(paths, pairs, a.workers, names, fresh=a.fresh or cmd == "all") and ok
    if cmd in ("aggregate", "all"):
        ok = cmd_aggregate(paths, pairs, names) and ok
    if cmd in ("cost", "all"):
        cmd_cost(paths, pairs, a.runs, a.core, a.out_samples, a.modes, dest=a.out if cmd == "cost" else None)
    if cmd == "device-cost":
        paired = Paths(a.paired_root, a.paired_work_dir) if a.paired_root else None
        ok = cmd_device_cost(paths, pairs, a.serial, a.core, a.runs, a.out_samples, a.modes, dest=a.out, paired=paired,
                             paired_out=a.paired_out, batch=a.batch)
    if cmd == "carried":
        ok = cmd_carried(paths, a.workers)
    if cmd == "stage":
        ok = cmd_stage(paths, pairs, a.modes, a.stage)
    if cmd in ("emit", "all"):
        ok = cmd_emit(paths, goldens=not a.no_goldens) and ok
    if cmd == "check-tables":
        ok = cmd_check(paths, goldens=not a.no_goldens)
    if cmd == "verdicts":
        ok = cmd_verdicts(paths)
    return 0 if ok else 1


def main_dsd(cmd, a, paths):
    workers = min(a.workers, 10)             # the DSD2048 jobs are memory-heavy (a 2^26-point FFT, a 450 MB stream): a bounded pool
    ok = True
    if cmd in ("dsd-build", "dsd-all"):
        from build import build_dsd
        print(json.dumps(build_dsd(paths, a.cxx), indent=1))
    if cmd in ("dsd-quality", "dsd-all"):
        ok = cmd_dsd_quality(paths, workers) and ok
    if cmd == "dsd-build-device":
        ok = cmd_dsd_build_device(paths)
    if cmd == "dsd-device-cost":
        ok = cmd_dsd_device_cost(paths, a)
    if cmd in ("dsd-cost", "dsd-all"):
        ok = cmd_dsd_cost(paths, a.runs, a.core, a.out_samples) and ok
    if cmd == "dsd-cost-live":
        ok = cmd_dsd_cost_live(paths, a.args, 1 if a.channels is None else a.channels, a.rounds, a.core, a.pattern)
    if cmd in ("dsd-feasibility", "dsd-all"):
        ok = cmd_dsd_feasibility(paths, a.core) and ok
    if cmd in ("dsd-emit", "dsd-all"):
        ok = cmd_dsd_emit(paths) and ok
    if cmd == "dsd-check-tables":
        ok = cmd_dsd_check(paths, a.remeasure, workers)
    if cmd == "dsd-d10":
        ok = cmd_dsd_d10(paths, a.args)
    if cmd == "dsd-candidates":
        import dsd_candidates
        from pairs import DSD_SET
        rates = a.rates.split(",") if a.rates else [n for n, _, _ in DSD_SET]
        specs = a.specs.split(",")
        out = a.results or os.path.join(paths.work_dir, "cand2", "results.json")
        core = (os.cpu_count() or 2) - 1 if a.core is None else a.core
        doc = dsd_candidates.cmd_candidates(paths, rates, specs, a.do.split(","), os.cpu_count() or 32, core, a.rounds or 5, 1 if a.channels is None else a.channels, out)
        print(dsd_candidates.table(doc, rates, specs))
    return ok


if __name__ == "__main__":
    sys.exit(main())
