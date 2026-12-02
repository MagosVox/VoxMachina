#!/usr/bin/env python3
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

"""The I2 spur reading's YARDSTICK table.

The I2 spur cell reads the strongest spectral line (outside +-16 bins of the 0.45 x lower-rate tone, above 20 Hz, below the audio edge) of the Kaiser(30)-windowed central segment, in dBFS. One such
reading has a spread of about 0.1 dB (the line is the tone's own window skirt, -267 dBFS, against a measurement chain whose residual is -249 dBFS): the same size as the 0.1 dB tie. So the
reading is the MEAN level over N = 16 fixed realisations of the stimulus, the same set for the Engine (resampler_tests.cpp MeanI2LineDbfs) and for libsoxr VHQ (this script):

    realisation k = 0 .. N-1:  tone phase 2 pi k / N + PHASE_OFFSET_RAD (added to the argument), start offset SHIFT_BASE + SHIFT_STEP k input samples.

VHQ is the python `soxr` module (VHQ, float64, from the exact double source), the harness's own VHQ. Output: baseline/i2_line_vhq_mean.json, read and pinned by strict_emit.py (`kI2LineVhqMean` in
test/resampler_strict.generated.h; `bench.py --check-tables` re-derives it). libsoxr is a yardstick here and nowhere else.

    python tools/resampler_bench/i2_vhq_mean.py [--workers 8]
"""
import argparse
import json
import math
import os
import sys
import time
from multiprocessing import Pool

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import numpy as np  # noqa: E402

REALISATIONS = 16
PHASE_OFFSET_RAD = 0.1234
SHIFT_STEP = 37
SHIFT_BASE = 5
TONE_AMP = 0.5
EXCLUDE_BINS = 16          # chain.py EXC
OUT = os.path.join(HERE, "baseline", "i2_line_vhq_mean.json")


def realisation(k):
    return 2.0 * math.pi * k / REALISATIONS + PHASE_OFFSET_RAD, SHIFT_BASE + SHIFT_STEP * k


def seg_n(rate):
    return 1 << int(math.ceil(math.log2(rate / 1.5)))


def need_in(S, R, nseg, extra=4096):
    return int(math.ceil((2 * nseg + extra) * S / R)) + 2048


def kaiser30(n):
    from scipy.signal.windows import kaiser
    return kaiser(n, 30.0)


def tone(f, S, n, phase, shift):
    """the harness tone (chain.sine / resampler_tests.cpp Sine): exact integer phase (i F) mod M, F = llround(1000 f), M = 1000 S, started `shift` samples late"""
    F = int(round(f * 1000.0))
    M = 1000 * int(round(S))
    i = np.arange(shift, shift + n, dtype=np.int64)
    ph = ((i * F) % M).astype(np.float64) / float(M)
    return TONE_AMP * np.sin(2.0 * math.pi * ph + phase)


def line_dbfs(y, R, f0, fa):
    """ThdN's strongest line (resampler_tests.cpp): 3-bin sums outside +-16 bins of f0, with bins in [ceil(20 / bw), min(fa / bw, last)], dBFS re 0.5"""
    n = seg_n(R)
    w = kaiser30(n)
    c = len(y) // 2
    seg = y[c - n // 2: c - n // 2 + n]
    X = np.fft.rfft(w * seg)
    p = 2.0 * np.abs(X) ** 2 / (n * float(np.sum(w * w)))
    p[0] *= 0.5
    bw = R / n
    a = int(math.ceil(20.0 / bw))
    b = min(int(fa / bw), p.size - 1)
    q = p.copy()
    k = int(round(f0 / bw))
    q[max(k - EXCLUDE_BINS, 0): min(k + EXCLUDE_BINS, p.size - 1) + 1] = 0.0
    q[:a] = 0.0
    q[b + 1:] = 0.0
    v = q[:-2] + q[1:-1] + q[2:]
    lo, hi = max(a - 1, 0), min(b, v.size)       # window start i with i + 1 in [a, b]
    best = float(v[lo:hi].max()) if hi > lo else 0.0
    return 10.0 * math.log10(max(best, 1e-300) / 0.5)


def one_pair(args):
    import soxr
    S, R, f0, fa = args
    n = need_in(S, R, seg_n(R))
    levels = []
    for k in range(REALISATIONS):
        phase, shift = realisation(k)
        x = tone(f0, S, n, phase, shift)
        y = soxr.resample(x, S, R, quality="VHQ")
        levels.append(line_dbfs(np.asarray(y, dtype=np.float64), R, f0, fa))
    return S, R, float(np.mean(levels)), float(np.std(levels, ddof=1))


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--workers", type=int, default=8)
    a = ap.parse_args(argv)
    import soxr
    from pairs import PAIRS, cell
    jobs = [(S, R, cell(S, R)["i2_tone_hz"], cell(S, R)["audio_edge_hz"]) for (S, R) in PAIRS]
    jobs.sort(key=lambda j: -j[1])      # the deepest output rates first
    t0 = time.time()
    with Pool(a.workers) as pool:
        res = pool.map(one_pair, jobs, chunksize=1)
    by = {(S, R): (m, sd) for S, R, m, sd in res}
    doc = {"realisations": REALISATIONS, "phase_offset_rad": PHASE_OFFSET_RAD, "shift_step": SHIFT_STEP, "shift_base": SHIFT_BASE, "tone_amp": TONE_AMP,
           "estimator": "ThdN strongest 3-bin line, Kaiser(30) central segment of SegN(R), +-16 bins of the tone and below 20 Hz excluded, up to the audio edge; mean of the dBFS levels",
           "yardstick": "python soxr %s VHQ float64" % soxr.__version__, "seconds": round(time.time() - t0, 1),
           "pairs": [{"src": S, "tgt": R, "mean_dbfs": by[(S, R)][0], "sd_dbfs": by[(S, R)][1]} for (S, R) in PAIRS]}
    with open(OUT, "w", newline="\n") as f:
        json.dump(doc, f, indent=1)
        f.write("\n")
    print("[i2_vhq_mean] %d pairs x %d realisations in %.0f s -> %s" % (len(PAIRS), REALISATIONS, time.time() - t0, OUT))
    return 0


if __name__ == "__main__":
    sys.exit(main())
