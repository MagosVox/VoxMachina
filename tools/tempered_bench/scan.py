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

"""Tempered Foundation bench: the library scan and its controls.

Run from the repository root:

  python tools/tempered_bench/scan.py controls            the measurement controls 2-5 (+ control 1's export)
  python tools/tempered_bench/scan.py sample N            timed scan of N varied PCM files -> out/sample.csv
  python tools/tempered_bench/scan.py scan                the full library -> out/scan.csv + out/summary.json
  python tools/tempered_bench/scan.py export-golden DIR   control 1: decode the five golden files to raw float32 in DIR
  python tools/tempered_bench/scan.py check-golden FILE   control 1: compare the JVM driver's figures to the harness

Options: --library D:\\Music (read-only, never written), --workers 8 (<= 8).
"""
from __future__ import annotations

import argparse
import csv
import ctypes
import json
import math
import os
import re
import sys
import time
from collections import Counter, defaultdict
from multiprocessing import Pool

import numpy as np
import soundfile as sf

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from measure import BAND_NOMINAL, CORNERS_HZ, TrackMeter  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
LIBRARY = r"D:\Music"
CHUNK = 1 << 17
MAX_WORKERS = 8

DECODED = {".flac": True, ".mp3": False, ".opus": False}  # ext -> lossless
REFUSED = {
    ".dsf": "DSD excluded from this scan",
    ".dff": "DSD excluded from this scan",
    ".m4a": "M4A: no host decoder without FFmpeg",
    ".wv": "WavPack: no host decoder",
}
SECTION4_COUNT = 982 + 37 + 1 + 43 + 46 + 12 + 16  # FLAC + MP3 + Opus + DSF + DFF + M4A + WavPack

FIELDS = (["path", "ext", "lossless", "status", "refusal", "fs", "channels", "subtype", "frames", "duration_s",
           "artist", "title", "album", "genre", "year", "lufs", "tp_dbtp", "sample_peak_dbfs"]
          + [f"p_low{f}_dbfs" for f in CORNERS_HZ] + [f"bt{f}_db" for f in CORNERS_HZ]
          + [f"band{n}_db" for n in BAND_NOMINAL]
          + ["src80_160_db", "punch_ldr_db", "punch_onsets", "punch_crest_db", "n_blocks", "n_gated",
             "dup_of", "decode_s", "worker_peak_mb"])


class _PMC(ctypes.Structure):
    _fields_ = [("cb", ctypes.c_ulong), ("PageFaultCount", ctypes.c_ulong), ("PeakWorkingSetSize", ctypes.c_size_t),
                ("WorkingSetSize", ctypes.c_size_t), ("QuotaPeakPagedPoolUsage", ctypes.c_size_t),
                ("QuotaPagedPoolUsage", ctypes.c_size_t), ("QuotaPeakNonPagedPoolUsage", ctypes.c_size_t),
                ("QuotaNonPagedPoolUsage", ctypes.c_size_t), ("PagefileUsage", ctypes.c_size_t),
                ("PeakPagefileUsage", ctypes.c_size_t)]


def peak_mb() -> float:
    if os.name != "nt":
        import resource
        return resource.getrusage(resource.RUSAGE_SELF).ru_maxrss / 1024
    c = _PMC()
    c.cb = ctypes.sizeof(c)
    k32 = ctypes.WinDLL("kernel32")
    k32.GetCurrentProcess.restype = ctypes.c_void_p
    ctypes.WinDLL("psapi").GetProcessMemoryInfo(ctypes.c_void_p(k32.GetCurrentProcess()), ctypes.byref(c), c.cb)
    return c.PeakWorkingSetSize / 2 ** 20


def walk(library: str):
    """Every audio file (decoded + refused), sorted by path. Non-audio is ignored."""
    files = []
    for root, _, names in os.walk(library):
        for n in names:
            ext = os.path.splitext(n)[1].lower()
            if ext in DECODED or ext in REFUSED:
                files.append(os.path.join(root, n))
    return sorted(files, key=str.lower)


def tags(path: str) -> dict:
    out = {"artist": "", "title": "", "album": "", "genre": "", "year": ""}
    try:
        import mutagen
        m = mutagen.File(path, easy=True)
        t = m.tags if m is not None else None
        if t:
            def first(*keys):
                for k in keys:
                    v = t.get(k)
                    if v:
                        return str(v[0]).strip()
                return ""
            out["artist"] = first("artist", "albumartist")
            out["title"] = first("title")
            out["album"] = first("album")
            out["genre"] = first("genre")
            yr = re.search(r"(1[89]\d\d|20\d\d)", first("date", "originaldate", "year"))
            out["year"] = yr.group(1) if yr else ""
    except Exception:
        pass
    return out


def measure_file(path: str, plant_shelf=None) -> dict:
    ext = os.path.splitext(path)[1].lower()
    row = {k: "" for k in FIELDS}
    row.update(path=path, ext=ext.lstrip("."))
    if ext in REFUSED:
        row.update(status="refused", refusal=REFUSED[ext])
        return row
    row["lossless"] = int(DECODED[ext])
    t0 = time.perf_counter()
    try:
        with sf.SoundFile(path) as f:  # opened read-only
            row.update(fs=f.samplerate, channels=f.channels, subtype=f.subtype)
            meter = TrackMeter(f.samplerate, f.channels, plant_shelf=plant_shelf)
            while True:
                chunk = f.read(CHUNK, dtype="float32", always_2d=True)
                if chunk.shape[0] == 0:
                    break
                meter.feed(chunk)
        res = meter.finish()
    except Exception as e:  # a decoder that refuses the file is a stated refusal, never a silent drop
        row.update(status="refused", refusal=f"decode failed: {type(e).__name__}: {str(e)[:120]}")
        return row
    row.update(tags(path))
    row.update({k: v for k, v in res.items() if k in row})
    row["duration_s"] = res["frames"] / row["fs"]
    row["status"] = "ok" if res.get("lufs") is not None else "no_loudness"
    row["decode_s"] = time.perf_counter() - t0
    row["worker_peak_mb"] = peak_mb()
    return row


def _fmt(v):
    if isinstance(v, float):
        return "" if math.isnan(v) else f"{v:.4f}"
    return v


def write_csv(rows, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "w", newline="", encoding="utf-8") as fh:
        w = csv.DictWriter(fh, fieldnames=FIELDS)
        w.writeheader()
        for r in rows:
            w.writerow({k: _fmt(r.get(k, "")) for k in FIELDS})


def run_pool(paths, workers):
    workers = max(1, min(int(workers), MAX_WORKERS))
    # biggest first so the pool drains evenly
    order = sorted(paths, key=lambda p: -os.path.getsize(p))
    rows = []
    with Pool(workers) as pool:
        for i, r in enumerate(pool.imap_unordered(measure_file, order, chunksize=1), 1):
            rows.append(r)
            if i % 25 == 0 or i == len(order):
                print(f"  {i}/{len(order)}", flush=True)
    return sorted(rows, key=lambda r: r["path"].lower())


def dedup(rows):
    """(artist, title, duration ± 1 s) count once; the first path wins. Statistics only."""
    groups = defaultdict(list)
    for r in rows:
        if r["status"] == "ok" and r["artist"] and r["title"]:
            groups[(r["artist"].casefold(), r["title"].casefold())].append(r)
    for g in groups.values():
        kept = []
        for r in g:  # rows are path-sorted, so the first path wins
            twin = next((k for k in kept if abs(k["duration_s"] - r["duration_s"]) <= 1.0), None)
            if twin is None:
                kept.append(r)
            else:
                r["dup_of"] = twin["path"]


def pct(vals, q):
    return float(np.percentile(vals, q)) if len(vals) else None


def dist(vals):
    v = [x for x in vals if isinstance(x, float) and not math.isnan(x)]
    if not v:
        return {"n": 0}
    return {"n": len(v), "p5": pct(v, 5), "p25": pct(v, 25), "p50": pct(v, 50), "p60": pct(v, 60), "p65": pct(v, 65),
            "p75": pct(v, 75), "p95": pct(v, 95), "iqr": pct(v, 75) - pct(v, 25), "span5_95": pct(v, 95) - pct(v, 5)}


NAMED = ("kokomo", "teenage dream", "you belong with me", "love story", "the game of love")


def summarise(rows, wall_s, workers):
    s = {"wall_s": wall_s, "workers": workers}
    s["files"] = len(rows)
    s["by_ext"] = dict(Counter(r["ext"] for r in rows))
    s["status"] = dict(Counter(r["status"] for r in rows))
    s["refusals"] = dict(Counter(r["refusal"] for r in rows if r["status"] == "refused"))
    s["coverage"] = {"rows_plus_refusals": len(rows), "section4_count": SECTION4_COUNT,
                     "equal": len(rows) == SECTION4_COUNT}
    ok = [r for r in rows if r["status"] == "ok"]
    base = [r for r in ok if r["lossless"] == 1 and not r["dup_of"]]
    s["dedup"] = {"ok_rows": len(ok), "duplicates": sum(1 for r in ok if r["dup_of"]),
                  "lossless_deduplicated": len(base)}
    s["bt_lossless_dedup"] = {f"bt{f}": dist([r[f"bt{f}_db"] for r in base]) for f in CORNERS_HZ}
    modern = [r for r in base if r["year"] and int(r["year"]) >= 2015]
    s["modern_cohort"] = {"rule": "year >= 2015, lossless, de-duplicated (F2)", "n": len(modern),
                          **{f"bt{f}": dist([r[f"bt{f}_db"] for r in modern]) for f in CORNERS_HZ}}
    s["missing_year"] = sum(1 for r in base if not r["year"])
    by_year = defaultdict(list)
    for r in base:
        if r["year"]:
            y = int(r["year"]) // 5 * 5
            by_year[f"{y}-{y + 4}"].append(r)
    s["by_year_report_only"] = {k: {f"bt{f}": dist([r[f"bt{f}_db"] for r in v]) for f in CORNERS_HZ}
                                for k, v in sorted(by_year.items())}
    by_genre = defaultdict(list)
    for r in base:
        by_genre[r["genre"].strip().casefold() or "(none)"].append(r)
    s["by_genre"] = {k: {"n": len(v), "bt100_p50": dist([r["bt100_db"] for r in v]).get("p50")}
                     for k, v in sorted(by_genre.items(), key=lambda kv: -len(kv[1]))}
    s["named"] = {n: [{"path": r["path"], "artist": r["artist"], "year": r["year"],
                       **{f"bt{f}": r[f"bt{f}_db"] for f in CORNERS_HZ}}
                      for r in ok if n in r["title"].casefold()] for n in NAMED}
    s["punch"] = {"ldr": dist([r["punch_ldr_db"] for r in base]), "crest": dist([r["punch_crest_db"] for r in base]),
                  "no_onset": sum(1 for r in base if isinstance(r["punch_ldr_db"], float) and math.isnan(r["punch_ldr_db"]))}
    per_rate = defaultdict(list)
    for r in ok:
        per_rate[r["fs"]].append(r["decode_s"] / r["duration_s"])
    s["seconds_per_audio_second_by_rate"] = {str(k): float(np.median(v)) for k, v in sorted(per_rate.items())}
    s["worker_peak_mb_max"] = max((r["worker_peak_mb"] for r in ok), default=None)
    return s


def _jsonable(o):
    if isinstance(o, float) and math.isnan(o):
        return None
    if isinstance(o, dict):
        return {k: _jsonable(v) for k, v in o.items()}
    if isinstance(o, list):
        return [_jsonable(v) for v in o]
    return o


def cmd_scan(a):
    paths = walk(a.library)
    print(f"{len(paths)} audio files under {a.library}; workers {a.workers}")
    t0 = time.perf_counter()
    rows = run_pool(paths, a.workers)
    wall = time.perf_counter() - t0
    dedup(rows)
    write_csv(rows, os.path.join(OUT, "scan.csv"))
    summ = summarise(rows, wall, a.workers)
    with open(os.path.join(OUT, "summary.json"), "w", encoding="utf-8") as fh:
        json.dump(_jsonable(summ), fh, indent=1)
    print(f"done in {wall:.1f} s; coverage {summ['coverage']}")


def pick_sample(paths, n):
    """N FLACs of varied rate: one per (rate, bit depth) cohort, highest rate first, then fill."""
    by = defaultdict(list)
    for p in paths:
        if p.lower().endswith(".flac"):
            try:
                i = sf.info(p)
            except Exception:
                continue
            by[(i.samplerate, i.subtype)].append(p)
    keys = sorted(by, key=lambda k: -k[0])
    picks, round_ = [], 0
    while len(picks) < n and any(len(by[k]) > round_ for k in keys):
        for k in keys:
            if len(by[k]) > round_ and len(picks) < n:
                picks.append(by[k][len(by[k]) // 2 + round_])  # mid-list: away from the oddities at the ends
        round_ += 1
    return picks


def cmd_sample(a):
    paths = walk(a.library)
    picks = pick_sample(paths, a.n)
    print("sample:", *picks, sep="\n  ")
    t0 = time.perf_counter()
    rows = run_pool(picks, min(a.workers, len(picks)))
    wall = time.perf_counter() - t0
    write_csv(rows, os.path.join(OUT, "sample.csv"))
    # control 5 on the sample: every file a row or a stated refusal
    missing = set(picks) - {r["path"] for r in rows}
    unexplained = [r["path"] for r in rows if r["status"] != "ok" and not r["refusal"]]
    audio_s = sum(r["duration_s"] for r in rows if r["status"] == "ok")
    print(f"\nwall {wall:.1f} s at {min(a.workers, len(picks))} workers; audio {audio_s:.0f} s")
    print(f"{'fs':>7} {'sub':>7} {'dur s':>7} {'cpu s':>7} {'s/s':>7} {'peak MB':>8}  LUFS  dBTP  bt80 bt100 bt120  ldr  crest")
    for r in rows:
        if r["status"] == "ok":
            print(f"{r['fs']:>7} {r['subtype']:>7} {r['duration_s']:7.1f} {r['decode_s']:7.2f} "
                  f"{r['decode_s'] / r['duration_s']:7.4f} {r['worker_peak_mb']:8.0f}  {r['lufs']:.2f} {r['tp_dbtp']:.2f} "
                  f"{r['bt80_db']:.2f} {r['bt100_db']:.2f} {r['bt120_db']:.2f} {r['punch_ldr_db']:.1f} {r['punch_crest_db']:.1f}")
        else:
            print(f"  {r['status']}: {r['path']} ({r['refusal']})")
    print(f"control 5 (sample): {len(rows)} rows for {len(picks)} files; missing {len(missing)}; unexplained {len(unexplained)}")


def cmd_export_golden(a):
    """Control 1: five library FLACs of differing rate / depth, decoded by the harness to raw float32 interleaved."""
    paths = walk(a.library)
    picks = pick_sample(paths, 5)
    os.makedirs(a.dir, exist_ok=True)
    manifest = []
    for i, p in enumerate(picks):
        raw = os.path.join(a.dir, f"g{i}.f32")
        meter = None
        with sf.SoundFile(p) as f, open(raw, "wb") as out:
            meter = TrackMeter(f.samplerate, f.channels)
            fs, ch, sub = f.samplerate, f.channels, f.subtype
            while True:
                c = f.read(CHUNK, dtype="float32", always_2d=True)
                if c.shape[0] == 0:
                    break
                out.write(np.ascontiguousarray(c).astype("<f4").tobytes())
                meter.feed(c)
        r = meter.finish()
        manifest.append({"file": os.path.basename(raw), "source": os.path.relpath(p, a.library), "fs": fs, "channels": ch,
                         "subtype": sub, "frames": r["frames"], "harness_lufs": r["lufs"], "harness_tp_dbtp": r["tp_dbtp"]})
        print(f"g{i}: {fs} Hz {ch} ch {sub} {r['frames']} frames  LUFS {r['lufs']:.6f}  dBTP {r['tp_dbtp']:.6f}  {p}")
    with open(os.path.join(a.dir, "manifest.txt"), "w", encoding="utf-8") as fh:  # what the JVM driver reads
        for m in manifest:
            fh.write(f"{m['file']} {m['fs']} {m['channels']}\n")
    with open(os.path.join(a.dir, "manifest.json"), "w", encoding="utf-8") as fh:
        json.dump(manifest, fh, indent=1)


def cmd_check_golden(a):
    """Control 1: harness vs the Engine's LoudnessAccumulator (JVM driver output), ±0.05; freeze golden_vectors.json."""
    d = os.path.dirname(a.file)
    manifest = json.load(open(os.path.join(d, "manifest.json"), encoding="utf-8"))
    jvm = {}
    for line in open(a.file, encoding="utf-8"):
        f, lufs, tp = line.split()
        jvm[f] = (float(lufs), float(tp))
    ok = True
    vectors = []
    for m in manifest:
        jl, jt = jvm[m["file"]]
        dl, dt = m["harness_lufs"] - jl, m["harness_tp_dbtp"] - jt
        good = abs(dl) <= 0.05 and abs(dt) <= 0.05
        ok &= good
        print(f"{m['file']} {m['fs']} Hz {m['channels']} ch {m['subtype']}: LUFS harness {m['harness_lufs']:.6f} engine {jl:.6f} "
              f"(d {dl:+.2e}); dBTP harness {m['harness_tp_dbtp']:.6f} engine {jt:.6f} (d {dt:+.2e}) -> {'PASS' if good else 'FAIL'}")
        if m["source"].startswith("("):  # synthetic extras (mono, 3-channel): checked, not frozen
            continue
        vectors.append({"source": m["source"], "fs": m["fs"], "channels": m["channels"], "subtype": m["subtype"],
                        "frames": m["frames"], "integrated_lufs": jl, "true_peak_dbtp": jt,
                        "harness_integrated_lufs": m["harness_lufs"], "harness_true_peak_dbtp": m["harness_tp_dbtp"]})
    print("CONTROL 1:", "PASS" if ok else "FAIL")
    if ok and a.freeze:
        doc = {"what": "Tempered Foundation control 1 golden vectors: the Engine's LoudnessAccumulator "
                       "(JVM, production class) over the libsndfile float32 decode of five D:\\Music FLACs; the later Kotlin "
                       "scan must reproduce these to +-0.05.",
               "decoder": f"libsndfile {sf.__libsndfile_version__} via soundfile {sf.__version__}, float32",
               "vectors": vectors}
        with open(os.path.join(HERE, "golden_vectors.json"), "w", encoding="utf-8") as fh:
            json.dump(doc, fh, indent=1)
        print("frozen ->", os.path.join(HERE, "golden_vectors.json"))
    return 0 if ok else 1


def cmd_controls(a):
    import controls
    return controls.run(a)


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--library", default=LIBRARY)
    ap.add_argument("--workers", type=int, default=MAX_WORKERS)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("scan")
    p = sub.add_parser("controls")
    p.add_argument("--only", help="comma list of controls, e.g. 3,4")
    p = sub.add_parser("sample")
    p.add_argument("n", type=int)
    p = sub.add_parser("export-golden")
    p.add_argument("dir")
    p = sub.add_parser("check-golden")
    p.add_argument("file")
    p.add_argument("--freeze", action="store_true")
    a = ap.parse_args()
    if a.workers > MAX_WORKERS:
        ap.error(f"--workers is capped at {MAX_WORKERS}")
    return {"scan": cmd_scan, "sample": cmd_sample, "controls": cmd_controls,
            "export-golden": cmd_export_golden, "check-golden": cmd_check_golden}[a.cmd](a) or 0


if __name__ == "__main__":
    sys.exit(main())
