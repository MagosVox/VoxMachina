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

"""--emit / --check-tables: the acceptance home. From the committed baseline (baseline/quality.json,
baseline/cost.json, baseline/cost_device.json) the harness EMITS
  (a) test/resampler_floors.generated.h   the floor constants per pair and mode the gtests read (I1, I11), the
                                          held-metric mask per mode (L1 as amended), and
                                          every pair's measurement frequencies (the cells);
  (b) baseline/cells.json                 the per-pair cells, human-readable (duplicates the header's cells deliberately);
  (b2) baseline/carried_cells.json        the 28 carried cells: VHQ's figure and the Engine's, double domain, the margin now;
  (c) app/src/androidTest/assets/resampler_goldens/host_scalar_goldens.json
                                          host-scalar goldens for the NEON androidTest: ONE vector per pair of S per mode (272 x 4), seeded
                                          full-band noise through the production 5-argument create on the float32 wire, with the measured
                                          tolerance basis and the named witnesses; derived by re-running rs_probe;
  (d) baseline/quality_baseline.csv, baseline/cost_baseline.csv, baseline/verdicts.txt
                                          the as-built figures as a baseline, not as green tests;
  (e) test/resampler_cost_waiver.generated.h
                                          the L2 cost residue waived by name: derived from the FROZEN device
                                          cost snapshot baseline/frozen_cost_device.json (SHA-256 pinned), never from the live baseline.
--check-tables guards EVERYTHING emitted: it re-derives (a)-(e) in memory from the baseline files (and, for (c), by running the
built drivers; for (e), from the frozen snapshot) and diffs them with the files on disk byte for byte (exit status 1 on a difference), the --emit/--check-tables
pattern of tools/dsd_filter_design.py. Nothing here emits a ratchet (per-mode clean-pair sets).
Cost: cost_device.json (the G8, silicon) carries the I11 verdict and the header's costRatioDevice; cost.json (the host proxy,
libsoxr WITH_CR64S=OFF) is informational and the header's costRatioHostProxy."""
import base64
import csv
import hashlib
import json
import math
import os

import numpy as np

from config import CARRIED_CELLS, DOMAIN, IDEAL, MODES, MODE_NAMES, PEER, PEER_COMMIT, PEER_OF
from metrics import METRICS, band_of, floor_of, held, verdict, verdict_keys
from pairs import PAIRS, all_cells

# THE GOLDENS: ONE vector per pair of S per mode (272 x 4 = 1088), each a GOLDEN_FRAMES-frame stretch of seeded
# full-band noise (amplitude GOLDEN_AMPLITUDE, the worst case for summation-order differences, and the only stimulus that exercises every
# coefficient AND the accumulation order -- an impulse reads each coefficient once, alone) through the production 5-argument create on the
# float32 wire. The length is the size lever: the output is exactly ceil(frames * tgt / src) (I2), so the asset grows with the sum of the
# ratios over S (8 kHz -> 768 kHz is x96); 448 frames keeps the asset under 20 MB (512 measured 21.6 MB for the four modes, 1024 would be near 43 MB; --emit prints the size of the
# file it wrote).
GOLDEN_FRAMES = 448
GOLDEN_SEED_TAG = 20261031
GOLDEN_AMPLITUDE = 0.25


# ---------------------------------------------------------------- baseline I/O
def load_baseline(paths):
    """-> (quality, host cost, device cost); each None when its file is absent"""
    def ld(p):
        return json.load(open(p, encoding="utf8")) if os.path.exists(p) else None
    return ld(paths.quality_json), ld(paths.cost_json), ld(paths.cost_device_json)


def baseline_digest(paths):
    h = hashlib.sha256()
    for p in (paths.quality_json, paths.cost_json, paths.cost_device_json):
        if os.path.exists(p):
            h.update(open(p, "rb").read())
    return h.hexdigest()[:16]


def fmt(v):
    if v is None or (isinstance(v, float) and math.isnan(v)):
        return "kNA"
    return repr(float(v))


# ---------------------------------------------------------------- (a) the header
def _cost_ratio(rows, S, R, mode):
    r = rows.get((S, R))
    return r["modes"][mode]["ratio"] if r and mode in r["modes"] else None


def render_header(paths, quality, cost, device=None):
    from peer_build import HOST_FLAGS
    cells = {(c["src"], c["tgt"]): c for c in all_cells()}
    qrows = {(r["src"], r["tgt"]): r for r in (quality["pairs"] if quality else [])}
    hrows = {(r["src"], r["tgt"]): r for r in (cost["pairs"] if cost else [])}
    drows = {(r["src"], r["tgt"]): r for r in (device["pairs"] if device else [])}
    tones = []
    o = []
    o.append("// GENERATED by tools/resampler_bench/bench.py --emit -- do not edit by hand.")
    o.append("// The floors per pair of S and per mode that the resampler gtests read (I1, I11), the")
    o.append("// peer's (libsoxr VHQ) figures they derive from, the as-built figures of the kernel at the baseline, and every pair's")
    o.append("// measurement cell. Derived from tools/resampler_bench/baseline/{quality,cost,cost_device}.json;")
    o.append("// regenerate: python tools/resampler_bench/bench.py --emit; check: python tools/resampler_bench/bench.py --check-tables.")
    o.append("// Baseline digest: " + baseline_digest(paths))
    o.append("// Bands: images/stopband/alias +-3 dB; passband gain +-0.01 dB; -3 dB point +-250/22050 x the lower")
    o.append("// Nyquist; noise floors/THD+N +-0.5 dB; lines +-1 dB; DC +-0.001 dB; phase +-1 deg; COST none (I11: a ratio > 1.0 is a miss).")
    o.append("//")
    o.append("// QUALITY DOMAIN (tools/resampler_bench/config.py DOMAIN): ALL FOUR modes are")
    o.append("// judged on the resampler's DOUBLE output (before the float32 cast) from an EXACT float64 source (no float32 rounding before the metrics),")
    o.append("// against libsoxr VHQ run with float64 I/O (SOXR_FLOAT64_I, python-soxr ResampleStream dtype float64) from the same exact source: the")
    o.append("// members vhq, floor, i2LineVhqDbfs. There is no float32 world in this header.")
    o.append("//")
    o.append("// COST (I11), the native peer leg: the peer is libsoxr VHQ at commit " + PEER_COMMIT + " (dofuuz/soxr,")
    o.append("// the commit python-soxr's wheel was built from) through its C API in the SAME process as the Engine, python-soxr's call")
    o.append("// shape (soxr_quality_spec(SOXR_VHQ, 0), SOXR_FLOAT32_I both ways, one soxr_process per 1024-frame chunk); no Python in either")
    o.append("// loop, no call-overhead correction. Two static builds (tools/resampler_bench/peer_build.py), no LSR bindings, no OpenMP, tests off:")
    o.append("//   DEVICE: arm64-v8a, NDK toolchain file, android-29, Release (-O3 -DNDEBUG, the toolchain's defaults): the peer as it ships;")
    o.append("//           the Engine is the production NDK build (its cascade, fft, minphase and trig TUs at -O3 -ffp-contract=off -fno-fast-math,")
    o.append("//           CMake RESAMPLER_CASCADE_COMPILE_OPTIONS read by the harness; the kernels' fused multiply-adds spelled std::fma),")
    o.append("//           run on the G8's pinned prime core.")
    o.append("//   HOST:   Visual Studio LLVM clang, " + HOST_FLAGS + ", WITH_CR64S=OFF (libsoxr's AVX cr64s engine off:")
    o.append("//           the scalar-C cr64 engine, the like-for-like proxy of arm64; python-soxr's x86 VHQ is the 4-lane AVX engine).")
    o.append("//           The Engine's host build is the cascade's own flags (-O3) plus FMA3; the peer is not rebuilt to follow,")
    o.append("//           so the host ratio is informational only.")
    o.append("// Protocol: ratio of medians, %s interleaved rounds (every mode once, the peer once after each), mono float32, 1024-frame chunks,"
             % (device["runs"] if device else "N"))
    o.append("// one pinned core; the output rule (tools/resampler_bench/cost.py): both sides warmed")
    o.append("// alike (>= 16 chunks and their first output, untimed, then drained), input fed until at least 500000 output samples are")
    o.append("// delivered in the timed region and each side's queued output drained inside it and COUNTED AS PRODUCED; the Engine's create")
    o.append("// and the peer's first call excluded; before a pair's first timed run a 300 ms memory-streaming warm-up spin, untimed, the same")
    o.append("// for both sides. Device ruler: %s. The DEVICE leg carries the"
             % (device.get("ruler", "the earlier rule") if device else "-"))
    o.append("// verdict (verdict_domain \"silicon\"): costRatioDevice, and asBuilt[..][kCost] / verdict[..][kCost] are derived from it; the")
    o.append("// HOST leg is informational: costRatioHostProxy, no verdict.")
    o.append("#pragma once")
    o.append("")
    o.append("#include <cstddef>")
    o.append("#include <limits>")
    o.append("")
    o.append("namespace voxmachina::resampler_floors {")
    o.append("")
    o.append("constexpr double kNA = std::numeric_limits<double>::quiet_NaN();   // metric not applicable to the pair")
    o.append("")
    o.append("enum Metric : int { " + ", ".join(f"k{m.title().replace('_', '')}" for m in METRICS) + ", kMetricCount };")
    o.append("constexpr const char* kMetricName[kMetricCount] = {" + ", ".join('"' + m + '"' for m in METRICS) + "};")
    o.append("// 'closeness' = |value| within the band of |vhq|; 'lower' = value <= vhq + band; 'higher' = value >= vhq - band;")
    o.append("// 'ratio' = value <= 1.0, no band.")
    kinds = []
    for m in METRICS:
        kinds.append('"closeness"' if m in ("RIP", "RIPX", "CAR", "DC") else '"higher"' if m == "F3" else '"ratio"' if m == "COST" else '"lower"')
    o.append("constexpr const char* kMetricKind[kMetricCount] = {" + ", ".join(kinds) + "};")
    o.append("constexpr int kModeCount = 4;   // 0 MATHEMATICAL, 1 MINIMUM_PHASE, 2 APODIZING, 3 BRICKWALL")
    o.append("constexpr int kPairCount = %d;" % len(PAIRS))
    o.append("// The HELD-METRIC MASK: MATHEMATICAL")
    o.append("// and BRICKWALL are held to every metric, passband and phase included; MINIMUM_PHASE and APODIZING are exempt ONLY from")
    o.append("// the passband cells (kRip, kRipx, kF3, kCar, kDc) and phase (kPh), which they DECLARE, and are held to stopband, images,")
    o.append("// alias and the whole distortion-and-noise family (kThdn64, kThdn24, kLine, kFloor, kLow90): a declared mode may shape its")
    o.append("// passband and phase; it may not be noisier or dirtier than VHQ. kCost is I11's, held for every mode. The verdict")
    o.append("// letters below are the full picture for every metric; this mask governs what a cure must meet.")
    o.append("// Source: tools/resampler_bench/metrics.py HELD.")
    o.append("constexpr bool kHeld[kModeCount][kMetricCount] = {")
    for mode in MODES:
        o.append("    {" + ", ".join("true" if held(mode, m) else "false" for m in METRICS) + "},   // " + MODE_NAMES[mode])
    o.append("};")
    o.append("")
    o.append("struct PairFloor {")
    o.append("    int src;")
    o.append("    int tgt;")
    o.append("    double nyquistLowHz;            // the lower of the two Nyquists; every band edge below scales with it")
    o.append("    double audioEdgeHz;             // 20000/22050 x nyquistLowHz: RIP, THD+N, LINE, FLOOR, ALI are read to here")
    o.append("    double extEdgeHz;               // 21768/22050 x nyquistLowHz: RIPX")
    o.append("    double carriageHz;              // 21500/22050 x nyquistLowHz: CAR")
    o.append("    double i2ToneHz;                // 0.45 x the lower rate: I2's tone")
    o.append("    double i2LineVhqDbfs;           // dBFS, DOUBLE domain (every mode): libsoxr VHQ's strongest line (3-bin sum, 20 Hz to audioEdgeHz,")
    o.append("                                    // the tone's bins excluded) for the i2ToneHz tone at 0.5 amplitude read at tgt, VHQ run with float64 I/O from an exact")
    o.append("                                    // float64 source; the harness's I2_LINE figure, quality.json VHQ.I2_LINE; NO band applied (I2_LINE carries no verdict")
    o.append("                                    // in the harness): the Engine's line (its double output) is compared to this raw figure; the pair's noise floor")
    o.append("                                    // (floor[kFloor]) is not the reference of a line when VHQ's tone is exactly periodic")
    o.append("    double idealLineDbfs;           // dBFS: the I2 metric read on the IDEAL output -- the same tone, exactly reduced (chain.sine), generated directly at tgt,")
    o.append("                                    // no resampler -- through the same 3-bin strongest-line reading (harness figure IDEAL.I2_LINE): the measurement floor of the")
    o.append("                                    // metric (the window's own skirt just outside the +-16-bin exclusion). An Engine line is a miss only above max(i2LineVhqDbfs, idealLineDbfs)")
    o.append("                                    // plus the test's slack")
    o.append("    double band[kMetricCount];      // the parity band per metric (Hz for kF3, dB or deg otherwise, 0 for kCost)")
    o.append("    double vhq[kMetricCount];       // the peer's figure, DOUBLE domain (kCost: 1.0 by definition)")
    o.append("    double floor[kMetricCount];     // the worst Engine figure that is still PARITY (I1) against vhq, DOUBLE domain; 1.0 for kCost (I11)")
    o.append("    double asBuilt[kModeCount][kMetricCount];   // the cascade at the baseline, in the DOUBLE domain (kCost: the DEVICE ratio, = costRatioDevice)")
    o.append("    double costRatioDevice[kModeCount];         // I11 ON SILICON: Engine median ns per output sample / libsoxr VHQ median, native, same process, the G8's")
    o.append("                                                // pinned prime core, arm64 peer (NDK Release -O3) -- THE VERDICT: a ratio > 1.0 is a miss, no band;")
    o.append("                                                // kNA where the device pass did not run the mode (baseline/cost_device.json, verdict_domain \"silicon\")")
    o.append("    double costRatioHostProxy[kModeCount];      // the same ratio on the build host against libsoxr built WITH_CR64S=OFF (scalar cr64, " + HOST_FLAGS + "):")
    o.append("                                                // INFORMATIONAL, recorded and never a verdict (baseline/cost.json)")
    o.append("    char verdict[kModeCount][kMetricCount + 1]; // S superior / P parity / I inferior / - not applicable, per mode (kCost letter from the device ratio)")
    o.append("    int toneOffset;                 // the pair's passband tones: kTonesHz[toneOffset .. toneOffset + toneCount)")
    o.append("    int toneCount;")
    o.append("    int sweepOffset;                // the pair's alias sweep tones (downward conversions only; else 0)")
    o.append("    int sweepCount;")
    o.append("};")
    o.append("")
    o.append("constexpr PairFloor kPairs[kPairCount] = {")
    for (S, R) in PAIRS:
        cell = cells[(S, R)]
        nl = cell["nyquist_low_hz"]
        up = R > S
        q = qrows.get((S, R))
        F = q["figs"] if q else {}
        V = F.get(PEER, {}) if q else {}
        keys = set(verdict_keys(up))

        def triple(Vx):
            bands, vhq, floors = [], [], []
            for m in METRICS:
                if m == "COST":
                    bands.append("0.0")
                    vhq.append("1.0")
                    floors.append("1.0")
                elif m not in keys:
                    bands.append("kNA")
                    vhq.append("kNA")
                    floors.append("kNA")
                else:
                    v = Vx.get(m)
                    bands.append(repr(float(band_of(m, nl))))
                    vhq.append(fmt(v))
                    floors.append(fmt(floor_of(m, v, nl)))
            return bands, vhq, floors
        bands, vhq, floors = triple(V)
        asb, ver = [], []
        for mode in MODES:
            E = F.get(mode, {})
            Vp = F.get(PEER_OF[mode], {}) if q else {}
            vals, vs = [], ""
            for m in METRICS:
                if m == "COST":
                    r = _cost_ratio(drows, S, R, mode)
                    vals.append(fmt(r))
                    vs += verdict("COST", r, 1.0, nl) if r is not None else "-"
                elif m not in keys:
                    vals.append("kNA")
                    vs += "-"
                else:
                    vals.append(fmt(E.get(m)))
                    vs += verdict(m, E.get(m), Vp.get(m), nl)
            asb.append("{" + ", ".join(vals) + "}")
            ver.append('"' + vs + '"')
        cdev = "{" + ", ".join(fmt(_cost_ratio(drows, S, R, m)) for m in MODES) + "}"
        chost = "{" + ", ".join(fmt(_cost_ratio(hrows, S, R, m)) for m in MODES) + "}"
        t_off = len(tones)
        tones.extend(cell["curve_tones_hz"])
        s_off = len(tones)
        tones.extend(cell["sweep_tones_hz"])
        o.append("    {%d, %d, %r, %r, %r, %r, %r, %s, %s," % (S, R, float(nl), float(cell["audio_edge_hz"]), float(cell["ext_edge_hz"]),
                                                          float(cell["carriage_hz"]), float(cell["i2_tone_hz"]), fmt(V.get("I2_LINE")), fmt(F.get(IDEAL, {}).get("I2_LINE"))))
        o.append("     {" + ", ".join(bands) + "},")
        o.append("     {" + ", ".join(vhq) + "},")
        o.append("     {" + ", ".join(floors) + "},")
        o.append("     {" + ",\n      ".join(asb) + "},")
        o.append("     " + cdev + ",")
        o.append("     " + chost + ",")
        o.append("     {" + ", ".join(ver) + "},")
        o.append("     %d, %d, %d, %d}," % (t_off, len(cell["curve_tones_hz"]), s_off, len(cell["sweep_tones_hz"])))
    o.append("};")
    o.append("")
    o.append("constexpr double kTonesHz[%d] = {" % len(tones))
    for i in range(0, len(tones), 8):
        o.append("    " + ", ".join(repr(float(t)) for t in tones[i:i + 8]) + ",")
    o.append("};")
    o.append("")
    o.append("}  // namespace voxmachina::resampler_floors")
    o.append("")
    return "\n".join(o)


# ---------------------------------------------------------------- (b) the cells
def render_cells():
    return json.dumps({"pairs": all_cells(), "note": "frequencies in Hz, scaled to each pair's lower Nyquist; see pairs.py"},
                      indent=1) + "\n"


# ---------------------------------------------------------------- (b2) the carried cells
def carried_row(qrows, S, R, mode, metric, ruled):
    """one carried cell: VHQ's figure and the Engine's, in the double domain, with the margin NOW. LINE (I1): the harness figure is the
    strongest other line at 1 kHz in dBc, band +1 dB over VHQ's (floor = vhq + 1.0); I2 spur: the Engine's strongest in-band line in dBFS against
    VHQ's own line, no band (floor = vhq). margin_db = floor - ours: >= 0 meets the bar, < 0 is the miss."""
    key = "LINE" if metric == "LINE" else "I2_LINE"
    row = qrows.get((S, R))
    out = {"src": S, "tgt": R, "mode": mode, "mode_name": MODE_NAMES[mode], "metric": metric,
           "unit": "dBc re the 1 kHz tone (I1 LINE, band 1.0 dB)" if metric == "LINE" else "dBFS (I2 strongest line, no band)",
           "ruled_dbfs": ruled}
    ours = row["figs"].get(mode, {}).get(key) if row else None
    vhq = row["figs"].get(PEER, {}).get(key) if row else None
    if ours is None or vhq is None:
        out.update({"vhq": None, "floor": None, "ours": None, "margin_db": None, "delta_vs_ruled_db": None, "status": "NOT_MEASURED"})
        return out
    band = 1.0 if metric == "LINE" else 0.0
    floor = vhq + band
    if metric != "LINE":
        ideal = row["figs"].get(IDEAL, {}).get("I2_LINE")      # the measurement floor: a line at or below the ideal output's is not a miss
        out["ideal"] = ideal
        if ideal is not None:
            floor = max(vhq, ideal)
    out.update({"vhq": vhq, "band": band, "floor": floor, "ours": ours, "margin_db": floor - ours, "delta_vs_ruled_db": ours - ruled,
                "status": "OPEN" if ours > floor else "CURED"})
    return out


def render_carried(qrows):
    """baseline/carried_cells.json: the 28 carried cells (config.CARRIED_CELLS), each with VHQ's figure and ours in the DOUBLE
    domain and the margin now, so a cure shows per iteration. qrows: (src, tgt) -> aggregate_pair row."""
    cells = [carried_row(qrows, *c) for c in CARRIED_CELLS]
    measured = [c for c in cells if c["margin_db"] is not None]
    doc = {"note": "The 28 open double-domain cells, MATHEMATICAL (E0) and BRICKWALL (E3). "
                   "margin_db = floor - ours (>= 0 meets the bar); delta_vs_ruled_db = ours - the cell's figure when the list was fixed (negative = improved). "
                   "The list does not shrink when a cure lands.",
           "count": len(cells), "measured": len(measured), "open": sum(1 for c in measured if c["status"] == "OPEN"),
           "cured": sum(1 for c in measured if c["status"] == "CURED"),
           "worst_margin_db": min((c["margin_db"] for c in measured), default=None), "cells": cells}
    return json.dumps(doc, indent=1) + "\n"


def carried_from_quality(quality):
    return render_carried({(r["src"], r["tgt"]): r for r in (quality["pairs"] if quality else [])})


# ---------------------------------------------------------------- (d) csv + verdict table
def _csv_text(header, rows):
    import io
    buf = io.StringIO()
    w = csv.writer(buf, lineterminator="\n")
    w.writerow(header)
    for r in rows:
        w.writerow(r)
    return buf.getvalue()


def render_quality_csv(quality):
    rows = []
    for r in (quality["pairs"] if quality else []):
        for nm, F in r["figs"].items():
            rows.append([r["src"], r["tgt"], "UP" if r["up"] else "DOWN", nm] +
                        ["" if F.get(m) is None else f"{F[m]:.4f}" for m in METRICS if m != "COST"] + [r["verdicts"].get(nm, "")])
    return _csv_text(["src", "tgt", "direction", "contestant"] + [m for m in METRICS if m != "COST"] + ["verdicts"], rows)


def render_cost_csv(cost, device):
    """one row per pair: the host proxy (informational) beside the device (the verdict), per mode ns / ratio"""
    hrows = {(r["src"], r["tgt"]): r for r in (cost["pairs"] if cost else [])}
    drows = {(r["src"], r["tgt"]): r for r in (device["pairs"] if device else [])}

    def cells(row, mode, key, f):
        return f.format(row["modes"][mode][key]) if row and mode in row["modes"] else ""
    head = ["src", "tgt", "host_peer_ns_median"] + [f"host_{m}_ns_median" for m in MODES] + [f"host_{m}_ratio" for m in MODES] + \
           [f"host_{m}_create_ms" for m in MODES] + ["device_peer_ns_median"] + [f"device_{m}_ns_median" for m in MODES] + \
           [f"device_{m}_ratio" for m in MODES] + [f"device_{m}_create_ms" for m in MODES] + ["device_fkhz_before", "device_fkhz_after"]
    rows = []
    for (S, R) in PAIRS:
        h, d = hrows.get((S, R)), drows.get((S, R))
        if not h and not d:
            continue
        rows.append([S, R, f"{h['peer']['ns_median']:.2f}" if h else ""] + [cells(h, m, "ns_median", "{:.2f}") for m in MODES] +
                    [cells(h, m, "ratio", "{:.3f}") for m in MODES] + [cells(h, m, "create_ms_median", "{:.2f}") for m in MODES] +
                    [f"{d['peer']['ns_median']:.2f}" if d else ""] + [cells(d, m, "ns_median", "{:.2f}") for m in MODES] +
                    [cells(d, m, "ratio", "{:.3f}") for m in MODES] + [cells(d, m, "create_ms_median", "{:.2f}") for m in MODES] +
                    [d["fkhz_before"] if d else "", d["fkhz_after"] if d else ""])
    return _csv_text(head, rows)


def write_tables(paths, quality, cost, device):
    os.makedirs(paths.baseline_dir, exist_ok=True)
    tabs = derived_tables(quality, cost, device)
    for path, key in ((paths.quality_csv, "quality_csv"), (paths.cost_csv, "cost_csv"), (paths.verdicts_txt, "verdicts_txt")):
        with open(path, "w", encoding="utf8", newline="\n") as fh:
            fh.write(tabs[key])


def derived_tables(quality, cost, device):
    return {"quality_csv": render_quality_csv(quality), "cost_csv": render_cost_csv(cost, device),
            "verdicts_txt": verdict_table(quality, cost, device)}


def verdict_table(quality, cost, device=None):
    o = []
    o.append("Engine modes vs libsoxr VHQ, every ordered pair of S. Letters per metric, S / P / I = SUPERIOR / PARITY / INFERIOR,")
    o.append("'-' = not applicable. Order: " + " ".join(f"{i + 1}={m}" for i, m in enumerate(verdict_keys(True))) +
             " (slots 5/6 are IMG/STOP on upward, ALI/ALIT on downward conversions); then the I11 cost ratio per mode ON THE DEVICE")
    o.append("(verdict_domain silicon; 'host' beside it is the WITH_CR64S=OFF proxy, informational). Domains: " +
             ", ".join(f"{m}={DOMAIN[m]}" for m in MODES) + ".")
    hrows = {(r["src"], r["tgt"]): r for r in (cost["pairs"] if cost else [])}
    drows = {(r["src"], r["tgt"]): r for r in (device["pairs"] if device else [])}
    rows = sorted((quality["pairs"] if quality else []), key=lambda r: (0 if r["up"] else 1, r["src"], r["tgt"]))
    for r in rows:
        d, h = drows.get((r["src"], r["tgt"])), hrows.get((r["src"], r["tgt"]))
        cs = "  dev " + " ".join(f"{m}:{d['modes'][m]['ratio']:.2f}" if m in d["modes"] else f"{m}:-" for m in MODES) if d else ""
        cs += "  host " + " ".join(f"{m}:{h['modes'][m]['ratio']:.2f}" if m in h["modes"] else f"{m}:-" for m in MODES) if h else ""
        o.append(f"{r['src'] / 1000:g}->{r['tgt'] / 1000:g}".rjust(14) + (" UP   " if r["up"] else " DOWN ") +
                 "  ".join(f"{m}:{r['verdicts'].get(m, '')}" for m in MODES) + cs)
    return "\n".join(o) + "\n"


def compact_summary(quality, cost=None, device=None):
    """the iteration's screenful: per mode the pairs with a held INFERIOR cell, the held I counts per metric, the I2 line better / worse, the cost spread"""
    sm = summary(quality, cost, device)
    lines = []
    for m in MODES:
        pm = sm["per_mode"][m]
        if not pm["pairs"]:
            continue
        i2 = sm["i2_line_vs_peer"][m]
        c = sm["cost_device"].get(m) or sm["cost_host_proxy"].get(m)
        leg = "device" if sm["cost_device"].get(m) else "host"
        lines.append(f"{m} {MODE_NAMES[m]:<13} pairs {pm['pairs']:>3}  held-I pairs {pm['pairs_with_held_inferior']:>3}  held I by metric {pm['held_inferior_by_metric'] or '{}'}  "
                     f"I2 better/worse/equal {i2['better']}/{i2['worse']}/{i2['equal']}" +
                     (f"  cost({leg}) min {c['min']:.2f} med {c['median']:.2f} max {c['max']:.2f} >1: {c['count_gt_1']}/{c['pairs']}" if c else ""))
    return "\n".join(lines)


def summary(quality, cost, device=None):
    """headline counts: per metric, how many pair x mode cells are S / P / I; the I11 ratio spread (device = verdict, host = info)"""
    out = {"metrics": {}, "cost_device": {}, "cost_host_proxy": {}, "per_mode": {}, "i2_line_vs_peer": {}}
    for m in MODES:
        out["per_mode"][m] = {"domain": DOMAIN[m], "peer": PEER_OF[m], "pairs": 0, "pairs_with_held_inferior": 0,
                              "held_inferior_by_metric": {}, "inferior_by_metric": {}}
        out["i2_line_vs_peer"][m] = {"better": 0, "worse": 0, "equal": 0}
    for r in (quality["pairs"] if quality else []):
        keys = verdict_keys(r["up"])
        for m in MODES:
            if m not in r["verdicts"]:
                continue
            vs = r["verdicts"][m]
            pm = out["per_mode"][m]
            pm["pairs"] += 1
            any_held_i = False
            for k, v in zip(keys, vs):
                slot = out["metrics"].setdefault(k, {"S": 0, "P": 0, "I": 0, "-": 0})
                slot[v] += 1
                if v == "I":
                    pm["inferior_by_metric"][k] = pm["inferior_by_metric"].get(k, 0) + 1
                    if held(m, k):
                        pm["held_inferior_by_metric"][k] = pm["held_inferior_by_metric"].get(k, 0) + 1
                        any_held_i = True
            pm["pairs_with_held_inferior"] += any_held_i
            e, v = r["figs"].get(m, {}).get("I2_LINE"), r["figs"].get(PEER_OF[m], {}).get("I2_LINE")
            if e is not None and v is not None:
                out["i2_line_vs_peer"][m]["better" if e < v else "worse" if e > v else "equal"] += 1
    for name, doc in (("cost_device", device), ("cost_host_proxy", cost)):
        for m in MODES:
            ratios = [r["modes"][m]["ratio"] for r in (doc["pairs"] if doc else []) if m in r["modes"]]
            if ratios:
                out[name][m] = {"min": min(ratios), "median": float(np.median(ratios)), "max": max(ratios),
                                "count_gt_1": sum(1 for x in ratios if x > 1.0), "pairs": len(ratios)}
    return out


# ---------------------------------------------------------------- (c) the goldens
def _stimulus(S, R):
    """the pair's input: seeded full-band noise, identical for the four modes (the seed is the pair, not the mode)"""
    rng = np.random.default_rng([S, R, GOLDEN_SEED_TAG])
    return GOLDEN_AMPLITUDE * rng.standard_normal(GOLDEN_FRAMES)


def _b64(y):
    return base64.b64encode(np.asarray(y, dtype="<f4").tobytes()).decode("ascii")


def render_goldens(paths, chain_scalar):
    """host goldens through the production call pattern (one process call over GOLDEN_FRAMES input frames, then the flush loop) ON
    THE FLOAT32 WIRE (the production 5-argument create, doubleFace = false: input rounded to float32, float32 output), output as float32
    bit patterns (little-endian, base64) so the androidTest compares bits, not prose; one vector per pair of S per mode;
    -> (the JSON text, the tolerance basis)"""
    from chain import f32
    vectors = []
    for (S, R) in PAIRS:
        x = f32(_stimulus(S, R))
        for mode in MODES:
            ys = chain_scalar.run_f32(mode, x, S, R)
            vectors.append({"src": S, "tgt": R, "mode": int(mode[1]), "mode_name": MODE_NAMES[mode], "stimulus": "noise",
                            "channels": 1, "input_frames": GOLDEN_FRAMES, "amplitude": GOLDEN_AMPLITUDE,
                            "seed": [S, R, GOLDEN_SEED_TAG],
                            "input_float32_le_b64": _b64(x), "output_frames": int(ys.size), "output_float32_le_b64": _b64(ys)})
    doc = {
        "generated_by": "tools/resampler_bench/bench.py --emit (one vector per pair of S per mode)",
        "call_pattern": "Resampler::create(src, tgt, 1, mode, &status) (the production 5-argument form, doubleFace = false); one process call over "
                        "the %d input frames with maxOutputFrames = ceil(%d * tgt / src) + 64; then flush(4096) until it returns 0; the output is "
                        "the concatenation. The float32 wire." % (GOLDEN_FRAMES, GOLDEN_FRAMES),
        "vector_count": len(vectors),
        "stimulus": "seeded full-band Gaussian noise, amplitude %g, numpy default_rng([src, tgt, %d]), rounded to float32; the same input for the "
                    "four modes of a pair; the exact float32 input is carried in each vector" % (GOLDEN_AMPLITUDE, GOLDEN_SEED_TAG),
        "basis": "the production resampler on the build host at the cascade's own flags (RESAMPLER_CASCADE_COMPILE_OPTIONS, -ffp-contract=off "
                 "-fno-fast-math) with the FMA3 ISA: the kernels' fused multiply-adds are SPELLED std::fma (one rounding, the same operation as "
                 "arm64's fmadd / fmla), every other multiply-add unfused, double accumulation (host == device == "
                 "scalar == vector), so the golden-versus-device comparison is bit-exact where the contract holds.",
        "tolerance_basis": {
            "ruled_at_G0_under_delegation": "per mode, float32 ulp against these goldens: MATHEMATICAL 0, MINIMUM_PHASE 16, APODIZING 1, BRICKWALL 0 (ruled 2026-10-30); "
                                            "TIGHTENED to 0 / 0 / 0 / 0 by ruling, 2026-11-01 (RULED_MAX_ULP, observed 0 on the G8)",
            "witnesses": "scalar == vector: the CMake RESAMPLER_CASCADE_SCALAR twin (host gtest); NEON: the G8's ResamplerNeonGoldenTest "
                         "against these goldens",
        },
        "vectors": vectors,
    }
    return json.dumps(doc, indent=1) + "\n", len(vectors)


def _goldens_chain(paths):
    from build import require_fresh_driver
    from chain import Chain
    require_fresh_driver(paths, "rs_probe")      # the goldens are READ through rs_probe: a binary built from other sources is refused (rebuild)
    return Chain(paths)


# ---------------------------------------------------------------- (e) the cost waiver
# THE L2 COST RESIDUE WAIVED BY NAME: exactly the (pair, mode) cells above 1.0 in the frozen device cost
# snapshot. The header is derived from that FROZEN file (its raw bytes), never from the live baseline, and the file's
# SHA-256 is pinned here, so no later re-measurement or re-emit can move the waiver.
WAIVER_SOURCE = "tools/resampler_bench/baseline/frozen_cost_device.json"
WAIVER_SOURCE_SHA256 = "4c2d691378efda08cbd0c80af100c35f80c6714c2d09e54b4c08f2edbfe7e201"   # the snapshot file's raw bytes
WAIVER_COUNT_PER_MODE = (92, 173, 143, 182)
WAIVER_RULING = ("The L2 cost residue WAIVED BY NAME: exactly the (pair, mode) cells above 1.0 in the "
                 "measurement of record; not a band: a cell outside the list above 1.0, or a waived cell's figure leaving the "
                 "measurement of record, is NOT covered")


def _waiver_snapshot(paths):
    """the frozen device cost document of record: the snapshot file's raw bytes (binary read), verified against the pinned SHA-256; a missing file raises"""
    with open(os.path.join(paths.repo_root, *WAIVER_SOURCE.split("/")), "rb") as fh:
        raw = fh.read()
    sha = hashlib.sha256(raw).hexdigest()
    if sha != WAIVER_SOURCE_SHA256:
        raise RuntimeError(f"cost waiver: the SHA-256 of {WAIVER_SOURCE} is {sha}, the pin {WAIVER_SOURCE_SHA256}; refusing to emit")
    return json.loads(raw.decode("utf8"))


def render_cost_waiver(paths):
    """test/resampler_cost_waiver.generated.h: every waived (pair, mode) cell with its ratio of record, from the frozen snapshot"""
    doc = _waiver_snapshot(paths)
    rows = {(r["src"], r["tgt"]): r for r in doc["pairs"]}
    cells = []
    for mode in MODES:
        for (S, R) in PAIRS:
            ratio = rows[(S, R)]["modes"][mode]["ratio"]
            if ratio > 1.0:
                cells.append((S, R, int(mode[1]), ratio))
    counts = tuple(sum(1 for c in cells if c[2] == m) for m in range(4))
    if counts != WAIVER_COUNT_PER_MODE:
        raise RuntimeError(f"cost waiver: {counts} cells above 1.0 per mode in the snapshot, the waiver names {WAIVER_COUNT_PER_MODE}")
    o = ["// GENERATED by tools/resampler_bench/bench.py --emit -- do not edit by hand. Check: bench.py --check-tables (byte-exact).",
         "// " + WAIVER_RULING + ".",
         "// SOURCE (FROZEN snapshot, never the live baseline): %s" % WAIVER_SOURCE,
         "//   SHA-256 of that file's raw bytes: %s (re-verified at every emit and check; a mismatch refuses)." % WAIVER_SOURCE_SHA256,
         "//   Its ruler: %s; %d rounds; the G8 %s, core %d." % (doc["ruler"], doc["runs"], doc["device_label"], doc["core"]),
         "// ratioOfRecord: the I11 device ratio of that document (median Engine ns per output sample / median libsoxr VHQ ns), exact",
         "// (printed %.17g: it round-trips to the same double). mode: 0 MATHEMATICAL, 1 MINIMUM_PHASE, 2 APODIZING, 3 BRICKWALL (the",
         "// harness's E0..E3). Order: mode, then the pairs of S in tools/resampler_bench/pairs.py order (src-major).",
         "#pragma once",
         "",
         "namespace voxmachina::resampler_cost_waiver {",
         "",
         "struct WaivedCell { int src; int tgt; int mode; double ratioOfRecord; };",
         "",
         "inline constexpr WaivedCell kWaived[] = {"]
    for (S, R, m, ratio) in cells:
        o.append("    {%d, %d, %d, %.17g}," % (S, R, m, ratio))
    o += ["};",
          "inline constexpr int kWaivedCount = %d;" % len(cells),
          "inline constexpr int kWaivedCountPerMode[4] = {%s};" % ", ".join(str(c) for c in counts),
          "static_assert(sizeof(kWaived) / sizeof(kWaived[0]) == kWaivedCount, \"the waiver list and its count disagree\");",
          "",
          "}  // namespace voxmachina::resampler_cost_waiver",
          ""]
    return "\n".join(o)


# ---------------------------------------------------------------- emit / check
def emit(paths, quality, cost, device, log=print):
    with open(paths.waiver_header, "w", encoding="utf8", newline="\n") as fh:
        fh.write(render_cost_waiver(paths))
    log(f"[emit] {paths.waiver_header}")
    os.makedirs(os.path.dirname(paths.floors_header), exist_ok=True)
    with open(paths.floors_header, "w", encoding="utf8", newline="\n") as fh:
        fh.write(render_header(paths, quality, cost, device))
    with open(paths.cells_json, "w", encoding="utf8", newline="\n") as fh:
        fh.write(render_cells())
    with open(paths.carried_json, "w", encoding="utf8", newline="\n") as fh:
        fh.write(carried_from_quality(quality))
    write_tables(paths, quality, cost, device)
    from strict_emit import emit_strict; emit_strict(paths, log)     # the strict gate's two NEW files (Surpassing Measure, C1)
    log(f"[emit] {paths.floors_header}")
    log(f"[emit] {paths.cells_json}")
    log(f"[emit] {paths.carried_json}")
    log(f"[emit] {paths.quality_csv}, {paths.cost_csv}, {paths.verdicts_txt}")


def emit_goldens(paths):
    text, count = render_goldens(paths, _goldens_chain(paths))
    os.makedirs(os.path.dirname(paths.goldens_json), exist_ok=True)
    with open(paths.goldens_json, "w", encoding="utf8", newline="\n") as fh:
        fh.write(text)
    return count


def _diff_one(path, text, log):
    if not os.path.exists(path):
        log(f"[check-tables] MISSING {path}")
        return False
    on_disk = open(path, "rb").read()
    if on_disk == text.encode("utf8"):
        log(f"[check-tables] OK {path}")
        return True
    a, b = on_disk.decode("utf8", "replace").splitlines(), text.splitlines()
    for i, (x, y) in enumerate(zip(a, b)):
        if x != y:
            log(f"[check-tables] DIFFERS {path} at line {i + 1}:\n  disk: {x[:160]}\n  derived: {y[:160]}")
            break
    else:
        log(f"[check-tables] DIFFERS {path}: length {len(a)} vs {len(b)} lines")
    return False


def check_tables(paths, quality, cost, device, goldens=True, log=print):
    """re-derives EVERYTHING emitted and diffs it with the disk, byte for byte: the header, the cells, the two csv files, the
    verdict table and (the drivers permitting) the goldens"""
    ok = True
    tabs = derived_tables(quality, cost, device)
    for path, text in ((paths.floors_header, render_header(paths, quality, cost, device)), (paths.cells_json, render_cells()),
                       (paths.carried_json, carried_from_quality(quality)),
                       (paths.quality_csv, tabs["quality_csv"]), (paths.cost_csv, tabs["cost_csv"]), (paths.verdicts_txt, tabs["verdicts_txt"]),
                       (paths.waiver_header, render_cost_waiver(paths))):
        ok = _diff_one(path, text, log) and ok
    from strict_emit import check_strict; ok = check_strict(paths, _diff_one, log) and ok     # the strict gate's two NEW files
    if goldens:
        from build import driver_stale
        if not os.path.exists(paths.driver("rs_probe")):
            log("[check-tables] MISSING the rs_probe driver: the goldens cannot be re-derived (bench.py build)")
            ok = False
        elif driver_stale(paths, "rs_probe"):
            log("[check-tables] " + driver_stale(paths, "rs_probe") + ": the goldens cannot be re-derived through it; REBUILD (bench.py build)")
            ok = False
        else:
            ok = _diff_one(paths.goldens_json, render_goldens(paths, _goldens_chain(paths))[0], log) and ok
    return ok
