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

"""The PAIRED-EXCESS reader of the Sovereign Decimator's five signal cells.

Test support for app/src/main/cpp/test/dsd_decimator_tests.cpp (DsdDecimatorI1SignalPaired). On each of SEGS disjoint segments of ONE stimulus it reads, on that SAME segment and with ONE
reader (dsd_metrics.signal_cells over a Kaiser(30) spectrum of NSEG output samples, the harness's own definition), the five signal cells of
  ENG    the production decimator's delivered stream (given as a float64 file written by the test: flushed, the declared leading delay discarded),
  VHQ    libsoxr VHQ (python-soxr, float64) decimating the +-1 stream directly, with a context of PADF frames each side so a segment sees no start-up transient,
  IDEAL  the stream's own +-1 spectrum below fout/2 (no folding), the first NSEG/2 + 1 bins of the spectrum of NSEG*ratio bits.
It prints one line per (cell, segment):   SEG <rate> <cell> <k> <eng> <vhq> <ideal>
The test forms e_k = |ENG_k - IDEAL_k| - |VHQ_k - IDEAL_k|, mean_e and floor = max(e_k) - min(e_k), and applies the rule. VHQ and IDEAL are acceptance yardsticks only.
Segments are indices 1..SEGS of the stimulus (segment 0 is the lead-in that gives VHQ its left context). Usage: dsd_paired.py --rate DSD64 --vec stream.dsd --eng delivered.f64"""
import argparse
import os
import sys
from concurrent.futures import ProcessPoolExecutor

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import numpy as np
import soxr
from scipy.signal.windows import kaiser

import dsd_metrics as dm

NSEG = 1 << 17
SEGS = 8
PADF = 2048
RATES = {"DSD64": (2822400, 352800), "DSD128": (5644800, 705600), "DSD256": (11289600, 705600), "DSD512": (22579200, 705600),
         "DSD1024": (45158400, 705600), "DSD2048": (90316800, 705600)}
KEYS = ("THDN", "FLOOR", "LINE", "FLOOR_U", "LINE_U")


def spec(x, fs):
    """power per bin p_k = 2|X_k|^2 / (N sum w^2) of one Kaiser(beta = 30) window over the whole of x (the harness's chain.spectrum, on a segment given exactly)"""
    n = x.size
    w = kaiser(n, 30.0)
    s2 = float(np.sum(w * w))
    X = np.fft.rfft(w * x)
    p = 2.0 * (X.real ** 2 + X.imag ** 2) / (n * s2)
    p[0] *= 0.5
    return p, fs / n


def seg_job(args):
    rate, vecpath, engpath, g = args
    fs, fo = RATES[rate]
    R = fs // fo
    N = NSEG * R
    pad = PADF * R
    raw = np.memmap(vecpath, dtype=np.uint8, mode="r")
    b0 = g * N
    bits = np.unpackbits(np.asarray(raw[(b0 - pad) // 8:(b0 + N + pad) // 8])).astype(np.float64) * 2.0 - 1.0
    pI, bwI = spec(bits[pad:pad + N], fs)
    ideal = dm.signal_cells(pI[:NSEG // 2 + 1], bwI, fo)
    del pI
    yv = soxr.resample(bits, fs, fo, quality="VHQ")
    del bits
    pV, bwV = spec(np.ascontiguousarray(yv[PADF:PADF + NSEG]), fo)
    vhq = dm.signal_cells(pV, bwV, fo)
    eng_all = np.memmap(engpath, dtype=np.float64, mode="r")
    pE, bwE = spec(np.asarray(eng_all[g * NSEG:(g + 1) * NSEG]), fo)
    eng = dm.signal_cells(pE, bwE, fo)
    return g, eng, vhq, ideal


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--rate", required=True, choices=sorted(RATES))
    ap.add_argument("--vec", required=True)
    ap.add_argument("--eng", required=True)
    a = ap.parse_args()
    fs, fo = RATES[a.rate]
    R = fs // fo
    need_bits = (SEGS + 1) * NSEG * R + PADF * R
    have_bits = os.path.getsize(a.vec) * 8
    if have_bits < need_bits:
        print(f"ERROR stimulus too short: {have_bits} bits < {need_bits}")
        return 2
    if os.path.getsize(a.eng) // 8 < (SEGS + 1) * NSEG:
        print(f"ERROR delivered stream too short: {os.path.getsize(a.eng) // 8} frames < {(SEGS + 1) * NSEG}")
        return 2
    workers = 4 if R >= 64 else 8
    jobs = [(a.rate, a.vec, a.eng, g) for g in range(1, SEGS + 1)]
    with ProcessPoolExecutor(workers) as ex:
        res = sorted(ex.map(seg_job, jobs), key=lambda r: r[0])
    for key in KEYS:
        for g, eng, vhq, ideal in res:
            print(f"SEG {a.rate} {key} {g} {eng[key]!r} {vhq[key]!r} {ideal[key]!r}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
