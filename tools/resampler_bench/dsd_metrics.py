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

"""Quality of the Sovereign Decimator, registered into this harness: the same chain.py analysis (spectrum / band_mask /
EXC / thd_n rules), the same metrics.py bands (metrics.verdict / floor_of / band_of), over the rate set D (pairs.DSD_SET) and the contestants
ENG / FFM / VHQ / IDEAL (config.DSD_*). VHQ is the quality peer that GATES; FFM and IDEAL are reported beside it.

TWO FAMILIES OF HELD CELLS (IMG does not exist for a pure decimator: declared N/A, not waived):
  FILTER  from each unit's equivalent INPUT-RATE impulse response h (chain.DsdChain.impulse: single-bit flips against a 0x55 background for
          ENG and FFM /8, float impulses per input phase through libsoxr for VHQ and the FFM -> VHQ chain), read by FFT with a bin <= 2 Hz:
            RIP   passband deviation re DC over 0 .. 20 kHz, max |dB|            (band +-0.01 dB)
            F3    the -3 dB point, Hz                                           (band +-250/22050 x fout/2: +-2.0 kHz at 352.8k, +-4.0 kHz at 705.6k)
            DC    |gain at DC|, dB                                              (band +-0.001 dB, closeness of |value| to |VHQ|)
            PH    phase non-linearity, max deviation from a linear fit of the unwrapped phase over 20 Hz .. 20 kHz, degrees   (band +-1 deg)
            ALI   max |H| re DC over the bands k*fout +- 20 kHz (what folds onto 0 .. 20 kHz), dB      (band +-3 dB)
            STOP  max |H| re DC at and above fout/2 (the spill: every input that folds into 0 .. fout/2), dB   (band +-3 dB)
          ALI and STOP are the filter's own response, not weighted by the DSD noise spectrum; the signal cells carry the weighting.
  SIGNAL  a 1 kHz tone, A = 0.5 (-12.04 dBFS at the 1-bit scale), through the production DSD modulator (44.1 kHz source), one vector per
          rate, through each unit, one analysis segment of 2^17 output samples (chain.spectrum, Kaiser beta 30, +-16-bin tone exclusion); IDEAL is
          the same stream's own spectrum below fout/2:
            THDN    in-band 20 Hz .. 20 kHz, everything but the tone, dBc                (band +-0.5 dB)
            FLOOR   in-band noise, the tone and its harmonics excluded, dBc              (band +-0.5 dB)
            LINE    the LINES metric: the strongest non-harmonic spur in-band (a 3-bin sum, the tone and every harmonic excluded), dBc   (band +-1 dB)
            FLOOR_U / LINE_U   the same two over 20 kHz .. 0.45 x fout (the bypass regime's band), dBc
          Declared: the vectors are the Engine's own modulator's (shaped noise, not neutral); the filter cells do not depend on them.
          DSD2048: the DSD modulator has no DSD2048 loop (dsd_modulator_tables.h kLoops ends at DSD1024), so the DSD2048 vector is the DSD1024
          modulator stream with every bit repeated (a zero-order-hold x2): a genuine 1-bit stream at the DSD2048 rate carrying the modulator's
          ultrasonic noise, with a ZOH image; declared, a proxy for the stimulus, not for the filter.
ENG is read through its DOUBLE face (processDouble, the loop the shipping float32 face casts): its figures are not floored by a float32 output.
FFM's figures near -150 dB are the float32 floor of its own output, not FFmpeg's design.
Bands, kinds and the verdict letters (S superior / P parity / I inferior) are metrics.py's: the verdict of a unit is its figure against VHQ's."""
import json
import math
import os
import time
import traceback

import numpy as np
from scipy import fft as sfft

from chain import EXC, DsdChain, band_mask, bits_pm1, spectrum
from config import DSD_CONTESTANTS, DSD_IDEAL, DSD_PEER, DSD_UNITS, Paths
from metrics import band_of, floor_of, verdict
from pairs import DSD_SET, dsd_cell

NSEG = 1 << 17                       # analysis segment, output samples (the scratch bench's)
TONE_HZ, TONE_A, SRC_HZ = 1000.0, 0.5, 44100
ZOH_BASE = {"DSD2048": ("DSD1024", 2)}   # rates the modulator has no loop for: (the rate it can make, the bit-repeat factor)
# (cell key, metrics.py key whose band and rule it takes, unit, family). The order is the order of the generated header's enum.
CELLS = [("RIP", "RIP", "dB", "filter"), ("F3", "F3", "Hz", "filter"), ("DC", "DC", "dB", "filter"), ("PH", "PH", "deg", "filter"),
         ("ALI", "ALI", "dB", "filter"), ("STOP", "STOP", "dB", "filter"),
         ("THDN", "THDN64", "dBc", "signal"), ("FLOOR", "FLOOR", "dBc", "signal"), ("LINE", "LINE", "dBc", "signal"),
         ("FLOOR_U", "FLOOR", "dBc", "signal"), ("LINE_U", "LINE", "dBc", "signal")]
CELL_KEYS = [c[0] for c in CELLS]
METRIC_OF = {c[0]: c[1] for c in CELLS}
FILTER_KEYS = [c[0] for c in CELLS if c[3] == "filter"]
SIGNAL_KEYS = [c[0] for c in CELLS if c[3] == "signal"]
UNIT_OF = {c[0]: c[2] for c in CELLS}


def kind_of(key):
    """CLOSE (|value| within the band of |peer|), LOWER (lower is better), HIGHER (higher is better): metrics.py's three rules"""
    m = METRIC_OF[key]
    return "HIGHER" if m == "F3" else ("CLOSE" if m in ("RIP", "DC") else "LOWER")


def verdict_of(key, e, v, fo):
    return verdict(METRIC_OF[key], e, v, fo / 2.0)


def band(key, fo):
    return band_of(METRIC_OF[key], fo / 2.0)


def floor(key, v, fo):
    return floor_of(METRIC_OF[key], v, fo / 2.0)


def filter_cells(h, fs, fo):
    nz = np.nonzero(h)[0]
    h = h[nz.min():nz.max() + 1]
    nf = 1 << int(math.ceil(math.log2(max(len(h) * 64, fs / 2.0))))          # bin <= 2 Hz
    Hc = sfft.rfft(h, nf)
    df = fs / nf
    dc = abs(Hc[0])
    k20 = int(20000.0 / df)
    ph = np.unwrap(np.angle(Hc[int(math.ceil(20.0 / df)):k20 + 1]))
    fr = (np.arange(ph.size) + int(math.ceil(20.0 / df))) * df
    c = np.polyfit(fr, ph, 1)
    PH = float(np.degrees(np.abs(ph - np.polyval(c, fr)).max()))
    H = np.abs(Hc)
    del Hc
    H /= H[0]
    d = lambda m: 20 * math.log10(max(float(m), 1e-30))
    pb = H[:k20 + 1]
    ali = 0.0
    k = 1
    while k * fo - 20000 < fs / 2:
        a, b = int(math.ceil((k * fo - 20000) / df)), min(int((k * fo + 20000) / df), H.size - 1)
        if b >= a:
            ali = max(ali, float(H[a:b + 1].max()))
        k += 1
    i3 = int(np.argmax(H < 10 ** (-3 / 20)))                                # the first bin below -3 dB
    f3 = (i3 - 1 + (d(H[i3 - 1]) + 3.0) / (d(H[i3 - 1]) - d(H[i3]))) * df      # linear interpolation in dB between the two bins
    ku0, ku1 = int(math.ceil(20000.0 / df)), min(int(0.45 * fo / df), H.size - 1)
    ult = H[ku0:ku1 + 1]                                                    # INFORMATIONAL (not a held cell): the ultrasonic band 20 kHz .. 0.45 fo
    return {"ULT_DEV": max(abs(d(ult.max())), abs(d(ult.min()))), "taps": int(len(h)), "RIP": max(abs(d(pb.max())), abs(d(pb.min()))), "F3": float(f3), "DC": abs(d(dc)),
            "PH": PH, "ALI": d(ali), "STOP": d(H[int(math.ceil(fo / 2 / df)):].max()), "STOP_0p6fo": d(H[int(math.ceil(0.6 * fo / df)):].max())}


def _db(P):
    return 10 * math.log10(max(P, 1e-300) / 0.5)


def _harm_mask(p, bw, f1, f2, f0):
    """every bin of f1 .. f2 outside the tone and its harmonics (+-EXC bins)"""
    m = band_mask(p, bw, f1, f2)
    for h in range(1, int(f2 / f0) + 2):
        k = int(round(h * f0 / bw))
        m[max(k - EXC, 0):k + EXC + 1] = False
    return m


def _strongest(p, mask):
    q = np.where(mask, p, 0.0)
    l3 = q[:-2] + q[1:-1] + q[2:]
    return float(l3.max())


def signal_cells(p, bw, fo):
    k0 = int(round(TONE_HZ / bw))
    tone = float(np.sum(p[max(k0 - EXC, 0):k0 + EXC + 1]))
    band_in = band_mask(p, bw, 20.0, 20000.0)
    thdn_m = band_in.copy()
    thdn_m[max(k0 - EXC, 0):k0 + EXC + 1] = False
    nz_in = _harm_mask(p, bw, 20.0, 20000.0, TONE_HZ)
    nz_u = _harm_mask(p, bw, 20000.0, 0.45 * fo, TONE_HZ)
    rel = lambda P: _db(P) - _db(tone)
    return {"tone_dBFS": _db(tone), "THDN": rel(float(np.sum(p[thdn_m]))), "FLOOR": rel(float(np.sum(p[nz_in]))),
            "LINE": rel(_strongest(p, nz_in)), "FLOOR_U": rel(float(np.sum(p[nz_u]))), "LINE_U": rel(_strongest(p, nz_u))}


def vector_path(paths, name):
    return os.path.join(paths.tmp_dir, f"dsd_vec_{name}.dsd")


def make_vector(args):
    """the 1 kHz tone through the production DSD modulator at the rate's DSD rate (DSD2048: DSD1024 with every bit repeated)"""
    repo_root, work_dir, name = args
    paths = Paths(repo_root, work_dir)
    ch = DsdChain(paths)
    out = vector_path(paths, name)
    if os.path.exists(out):
        return name
    cell = dsd_cell(name)
    n = int(SRC_HZ * (2.6 * NSEG / cell["fo"] + 0.15))
    if name in ZOH_BASE:
        base, rep = ZOH_BASE[name]
        bcell = dsd_cell(base)
        tmp = out + ".base"
        ch.modulate(SRC_HZ, bcell["fs"], TONE_HZ, TONE_A, n, tmp)
        bits = np.unpackbits(np.fromfile(tmp, dtype=np.uint8))
        np.packbits(np.repeat(bits, rep)).tofile(out + ".part")
        os.remove(tmp)
    else:
        ch.modulate(SRC_HZ, cell["fs"], TONE_HZ, TONE_A, n, out + ".part")
    os.replace(out + ".part", out)
    return name


def job(args):
    """one (family, unit, rate) -> (family, unit, rate, cells | error)"""
    repo_root, work_dir, family, unit, name = args
    paths = Paths(repo_root, work_dir)
    cell = dsd_cell(name)
    fs, fo = cell["fs"], cell["fo"]
    t = time.time()
    try:
        ch = DsdChain(paths)
        if family == "filter":
            res = filter_cells(ch.impulse(unit, fs, fo), fs, fo)
        else:
            raw = open(vector_path(paths, name), "rb").read()
            if unit == DSD_IDEAL:
                x = bits_pm1(raw)
                p, bw, _ = spectrum(x, fs, NSEG * cell["ratio"])
                p = p[: NSEG // 2 + 1]
            else:
                p, bw, _ = spectrum(ch.run(unit, raw, fs, fo), fo, NSEG)
            res = signal_cells(p, bw, fo)
        res["seconds"] = round(time.time() - t, 1)
        return family, unit, name, res
    except Exception:
        return family, unit, name, {"error": traceback.format_exc()}


def _weight(name, unit, family):
    """a rough relative cost, to start the longest jobs first (memory-heavy ones first, so they do not pile up at the end)"""
    return dsd_cell(name)["ratio"] * (3 if unit in ("VHQ", "FFM") else 1) * (2 if family == "signal" else 1)


def run_quality(paths, workers, log=print):
    """every rate x unit x family on a process pool; -> the baseline document (baseline/dsd_quality.json)"""
    from multiprocessing import Pool
    paths.ensure_work()
    names = [n for n, _, _ in DSD_SET]
    t0 = time.time()
    with Pool(min(workers, len(names))) as p:
        for n in p.imap_unordered(make_vector, [(paths.repo_root, paths.work_dir, nm) for nm in names]):
            log(f"[dsd] vector {n}")
    jobs = [(paths.repo_root, paths.work_dir, "filter", u, nm) for nm in names for u in DSD_UNITS]
    jobs += [(paths.repo_root, paths.work_dir, "signal", u, nm) for nm in names for u in DSD_CONTESTANTS]
    jobs.sort(key=lambda j: -_weight(j[4], j[3], j[2]))
    figs = {nm: {u: {} for u in DSD_CONTESTANTS} for nm in names}
    fails = 0
    with Pool(workers) as p:
        for fam, u, nm, res in p.imap_unordered(job, jobs, chunksize=1):
            if "error" in res:
                fails += 1
                log(f"[dsd] {fam} {u} {nm} FAIL\n{res['error']}")
                continue
            figs[nm][u].update({k: v for k, v in res.items() if k != "seconds"})
            log(f"[dsd] {fam:6s} {u:5s} {nm:8s} ok {res['seconds']:.0f}s")
    if fails:
        raise RuntimeError(f"{fails} dsd quality jobs failed")
    return finish(figs, t0)


def finish(figs, t0):
    """figures per rate and unit -> the document: the figures and the verdict string of ENG and FFM against VHQ (S / P / I per cell, CELL_KEYS order)"""
    doc = {"set": [{"name": n, "fs": fs, "fo": fo, "ratio": fs // fo} for n, fs, fo in DSD_SET], "cells": CELL_KEYS,
           "peer": DSD_PEER, "figs": figs, "verdicts": {}, "wall_seconds": round(time.time() - t0, 1),
           "note": "ENG through the double face; IMG N/A for a decimator; DSD2048 vector = DSD1024 Shaped Bit stream, every bit repeated (see dsd_metrics.py)"}
    for n, fs, fo in DSD_SET:
        doc["verdicts"][n] = {u: "".join(verdict_of(k, figs[n][u].get(k), figs[n][DSD_PEER].get(k), fo) for k in CELL_KEYS) for u in ("ENG", "FFM")}
    return doc


def table(doc):
    """the quality table, printable: per rate, per cell, ENG / FFM / VHQ / IDEAL and the verdicts"""
    out = []
    for n, fs, fo in DSD_SET:
        F = doc["figs"][n]
        out.append(f"== {n}  fs {fs} -> fo {fo} (ratio {fs // fo})   taps ENG/FFM/VHQ = " + " / ".join(str(F[u].get("taps")) for u in DSD_UNITS))
        out.append(f"{'cell':8s}{'unit':5s}{'band':>9s}{'ENG':>13s}{'FFM':>13s}{'VHQ':>13s}{'IDEAL':>13s}   ENG FFM")
        for k in CELL_KEYS:
            vals = [F[u].get(k) for u in DSD_CONTESTANTS]
            cells = "".join(f"{'-' if v is None else format(v, '.5g'):>13s}" for v in vals)
            vi = doc["verdicts"][n]
            out.append(f"{k:8s}{UNIT_OF[k]:5s}{band(k, fo):>9.5g}{cells}   {vi['ENG'][CELL_KEYS.index(k)]}   {vi['FFM'][CELL_KEYS.index(k)]}")
    return "\n".join(out)


def ultra_table(doc):
    """INFORMATIONAL readout (not a held cell, not in CELL_KEYS): peak |deviation| in dB re DC of each unit's equivalent response over 20 kHz .. 0.45 fo.
    IDEAL is the stream itself (no filter): flat by definition, 0."""
    out = ["ULT_DEV  peak |dB re DC| over 20 kHz .. 0.45 fo (informational)   rate       ENG        VHQ        FFM      IDEAL"]
    for n, f in doc["figs"].items():
        g = lambda u: ("%10.4f" % f[u]["ULT_DEV"]) if u in f and "ULT_DEV" in f[u] else "         -"
        out.append("%-8s %s %s %s %s" % (n, g("ENG"), g("VHQ"), g("FFM"), "    0.0000"))
    return chr(10).join(out)
