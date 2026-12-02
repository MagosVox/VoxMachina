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

"""The feasibility bound: from first principles, what does ONE direct FIR (a byte-LUT window, the
shape the core has today) cost at each rate of D if it is to meet the L1 STOP and ALI cells at VHQ's level? A FIGURE, NOT A DESIGN: it says what a
single stage must pay, so that the cost peer is chosen knowing which cells and which peer are jointly satisfiable. It designs nothing the
Engine will build, and it reads no peer's filter: VHQ and FFmpeg enter only as MEASURED figures (the floors of the held cells, and their cost).

Method (the Engine's own tool, tools/dsd_filter_design.py):
  1. The requirement. The attenuation A (dB) is the floor of the cell: VHQ's measured figure plus the band (STOP/ALI +-3 dB: the worst figure that is
     still PARITY), i.e. A = -(VHQ + 3). The transition runs from VHQ's -3 dB point f3 (the passband the held F3 cell demands, read at the peer's
     figure, by convention) to
        STOP-driven   fout/2          (the spill cell: every input above fout/2 folds into 0 .. fout/2);
        ALI-only      fout - 20 kHz   (only what folds onto 0 .. 20 kHz; the spill above is NOT held; shown for the ALI cell alone).
  2. The estimate. Kaiser's formula: beta = 0.1102 (A - 8.7), N = (A - 7.95) / (14.36 df / fs) with df the transition width and fs the DSD bit rate.
     At ratio 8, 150 dB: ~3180 taps (~397 byte lookups per output); 180 dB: ~3850 (~481); ALI-only 180 dB: ~206 (~26).
  3. The verification. A windowed-sinc low-pass is designed with the Engine's design_kaiser_sinc (its Kaiser window, its Bessel I0), cutoff at the middle
     of the transition, the beta above, and the smallest N (a multiple of 8, the LUT grouping) whose measured attenuation over the held region reaches
     A is found by bisection around the estimate. That N is the verified minimum for a single Kaiser-windowed stage; no other window is claimed.
  4. The cost. One output of a direct byte-LUT FIR costs N/8 lookups (every output needs the whole window). The kernel floor c is MEASURED
     (dsd_time `lut`: an int64 table[groups][256], one sliding byte window, the pinned core): predicted ns per output = (N/8) x c(groups).
     It is a floor of the lookup arithmetic alone (no history ring, no modulus, no store), compared with the MEASURED ns per output of FFM and VHQ
     (dsd_cost.py) and of ENG today.
CAVEAT: every figure here is the cost of ONE shape, a single direct byte-LUT Kaiser FIR: an UPPER BOUND on a feasible design, not a floor on
any design. A cascade meets the same cells far cheaper (VHQ meets STOP at 47.5 ns by one); this table must never be read as what a design must cost.
The same table also carries the fixed 150 dB and 180 dB columns (the prior estimate) so the estimate can be read against the measured floors."""
import json
import math
import os
import sys

import numpy as np

from config import DSD_PEER
from pairs import DSD_SET

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..")))
from dsd_filter_design import design_kaiser_sinc  # noqa: E402   (the Engine's own design tool, tools/dsd_filter_design.py)

BAND_STOP = BAND_ALI = 3.0          # metrics.LOWER_BETTER: STOP, ALI +-3 dB


def kaiser_beta(A):
    return 0.1102 * (A - 8.7) if A > 50 else (0.5842 * (A - 21) ** 0.4 + 0.07886 * (A - 21) if A > 21 else 0.0)


def kaiser_taps(A, df, fs):
    """Kaiser's estimate of the length of a low-pass with attenuation A (dB) and transition width df (Hz) at rate fs"""
    return (A - 7.95) / (14.36 * df / fs) + 1.0


def _mask(nf, fs, fo, region):
    df = fs / nf
    if region == "stop":
        m = np.zeros(nf // 2 + 1, dtype=bool)
        m[int(math.ceil(fo / 2 / df)):] = True
        return m
    m = np.zeros(nf // 2 + 1, dtype=bool)                      # "ali": the bands k * fo +- 20 kHz
    k = 1
    while k * fo - 20000 < fs / 2:
        m[int(math.ceil((k * fo - 20000) / df)):min(int((k * fo + 20000) / df), m.size - 1) + 1] = True
        k += 1
    return m


def attenuation(N, A, f_cut, fs, fo, region):
    """measured attenuation (dB) of the Engine's Kaiser-windowed sinc of N taps over the held region, cutoff f_cut Hz, beta from A"""
    cut_equiv = 0.45 / (f_cut / fs)               # design_kaiser_sinc's ratio argument: its cutoff is 0.45 / ratio (cycles per input sample)
    h = np.array(design_kaiser_sinc(N, cut_equiv, kaiser_beta(A)))
    nf = 1 << int(math.ceil(math.log2(max(N * 64, 1 << 16))))
    H = np.abs(np.fft.rfft(h, nf))
    H /= H[0]
    m = _mask(nf, fs, fo, region)
    return -20 * math.log10(max(float(H[m].max()), 1e-300)), H, nf


def verified_taps(A, f_pass, f_stop, fs, fo, region):
    """smallest N (a multiple of 8) whose Kaiser-windowed sinc, cutoff mid-transition, reaches A over the region; (N, achieved dB)"""
    f_cut = 0.5 * (f_pass + f_stop)
    est = kaiser_taps(A, f_stop - f_pass, fs)
    lo = max(8, int(est * 0.7) // 8 * 8)
    hi = int(est * 1.4) // 8 * 8 + 8
    while attenuation(hi, A, f_cut, fs, fo, region)[0] < A:
        hi = int(hi * 1.3) // 8 * 8 + 8
    best = hi
    while hi - lo > 8:
        mid = (lo + hi) // 16 * 8
        if attenuation(mid, A, f_cut, fs, fo, region)[0] >= A:
            hi = best = mid
        else:
            lo = mid
    return best, attenuation(best, A, f_cut, fs, fo, region)[0]


def row(name, fs, fo, f3, A, stop_edge, region, c_of):
    """one (rate, requirement) row: estimate, verified N, lookups, predicted ns"""
    est = kaiser_taps(A, stop_edge - f3, fs)
    N, got = verified_taps(A, f3, stop_edge, fs, fo, region)
    groups = N // 8
    return {"A_dB": A, "transition_Hz": stop_edge - f3, "taps_estimate": est, "lookups_estimate": est / 8, "taps_verified": N, "achieved_dB": got,
            "lookups": groups, "ns_per_lookup": c_of(groups), "predicted_ns_per_output": groups * c_of(groups)}


def run_feasibility(paths, quality, cost, core, log=print):
    """-> the document (baseline/dsd_feasibility.json); quality / cost are the dsd_quality.json / dsd_cost.json documents"""
    from dsd_cost import lut_floor
    memo = {}

    def c_of(groups):
        if groups not in memo:
            memo[groups] = lut_floor(paths, groups, 9, max(20000, int(4e6 / groups)), core)
        return memo[groups]
    out = {"method": __doc__, "peer": DSD_PEER, "rates": {}}
    for n, fs, fo in DSD_SET:
        V = quality["figs"][n][DSD_PEER]
        f3 = V["F3"]
        A_stop, A_ali = -(V["STOP"] + BAND_STOP), -(V["ALI"] + BAND_ALI)
        r = {"fs": fs, "fo": fo, "ratio": fs // fo, "f3_vhq_Hz": f3, "vhq_STOP_dB": V["STOP"], "vhq_ALI_dB": V["ALI"],
             "cost_ns": {u: cost["rates"][n][u]["ns_median"] for u in ("ENG", "FFM", "VHQ")}, "rows": {}}
        r["rows"]["STOP@VHQ"] = row(n, fs, fo, f3, A_stop, fo / 2, "stop", c_of)
        r["rows"]["STOP@150"] = row(n, fs, fo, f3, 150.0, fo / 2, "stop", c_of)
        r["rows"]["STOP@180"] = row(n, fs, fo, f3, 180.0, fo / 2, "stop", c_of)
        r["rows"]["ALI@VHQ"] = row(n, fs, fo, f3, A_ali, fo - 20000.0, "ali", c_of)
        r["rows"]["ALI@180"] = row(n, fs, fo, f3, 180.0, fo - 20000.0, "ali", c_of)
        for k, v in r["rows"].items():
            v["ratio_to_VHQ"] = v["predicted_ns_per_output"] / r["cost_ns"]["VHQ"]
            v["ratio_to_FFM"] = v["predicted_ns_per_output"] / r["cost_ns"]["FFM"]
            log(f"[dsd-feas] {n:8s} {k:9s} A {v['A_dB']:6.1f} dB  df {v['transition_Hz'] / 1e3:8.2f} kHz  N est {v['taps_estimate']:9.0f} ver {v['taps_verified']:7d} "
                f"(got {v['achieved_dB']:.1f})  lookups {v['lookups']:6d}  {v['ns_per_lookup']:.3f} ns/lk -> {v['predicted_ns_per_output']:9.1f} ns/out  "
                f"x{v['ratio_to_VHQ']:.2f} VHQ  x{v['ratio_to_FFM']:.2f} FFM")
        out["rates"][n] = r
    return out


def table(doc):
    lines = [f"{'rate':8s}{'req':9s}{'A dB':>7s}{'df kHz':>9s}{'taps est':>10s}{'taps ver':>9s}{'lookups':>8s}{'pred ns':>10s}{'FFM ns':>9s}{'VHQ ns':>9s}{'ENG ns':>9s}{'/FFM':>7s}{'/VHQ':>7s}"]
    for n, r in doc["rates"].items():
        for k, v in r["rows"].items():
            lines.append(f"{n:8s}{k:9s}{v['A_dB']:7.1f}{v['transition_Hz'] / 1e3:9.2f}{v['taps_estimate']:10.0f}{v['taps_verified']:9d}{v['lookups']:8d}"
                         f"{v['predicted_ns_per_output']:10.1f}{r['cost_ns']['FFM']:9.1f}{r['cost_ns']['VHQ']:9.1f}{r['cost_ns']['ENG']:9.1f}"
                         f"{v['ratio_to_FFM']:7.2f}{v['ratio_to_VHQ']:7.2f}")
    return "\n".join(lines)
