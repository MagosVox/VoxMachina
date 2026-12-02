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

"""The PAIRED-EXCESS reader and strict record.
Acceptance tooling only: the libsoxr yardsticks and the
IDEAL tone are read here, and nothing here is an input to the Engine or to resampler_filter_design.py.

WHAT IS READ. The five signal cells THDN64, THDN24, LINE, FLOOR, LOW90 (metrics.py's definitions, on the harness's Kaiser(30) spectrum), each on
SEGMENTS (= 32) disjoint seg_n(R) output segments of ONE long stimulus, after a LEAD-segment lead-in, at EIGHT stimulus phases (PHASES, the golden-angle sequence; chain.sine's
phase argument). Contestants: the three strict yardsticks (strict_peers.YARDSTICKS, native libsoxr through soxr_probe), each with its own-phase IDEAL (the tone generated directly at R at the contestant's own gain) and, for the live
DIAGNOSIS only, the Engine's modes E0..E3 (never recorded: ENG is measured live in the gtest).
THE PAIRED EXCESS. e_k = (ENG_k - IDEAL_E,k) - (YARD_k - IDEAL_Y,k) (dB, SIGNED, see below), k over the segments. Each contestant's IDEAL is the tone generated at
THAT contestant's own amplitude and phase -- IDEAL_E for the Engine mode, IDEAL_Y for the yardstick -- the reference being the contestant's OWN impulse response at the tone (read_own: the shape that cannot hide a defect, see
strict_reader.py), never a fit to the output under test. THE TIE FLOOR is
floor = min(max(e_k) - min(e_k), floor_y) (the Engine's own scatter never widens the tie), floor_y the RECORD's
ENG-independent figure max(d_k) - min(d_k) with d_k = |YARD_k - IDEAL_Y,k| (the yardstick's own scatter about IDEAL; mean_dev is the mean of d_k). A NaN
floor (an available yardstick without a scatter figure) FAILS closed. The gtest's ClassifyPaired is the same rule, on one (mean, floor) (pooled over the phases; THDN24 per phase):
  CLOSER   mean_e < -floor
  TIE      |mean_e| <= floor             (a measured tie at the stated floor: no further escalation)
  TRAILS   mean_e > floor                (and NaN)
ALL FIVE CELLS ARE SIGNED: e_k = X_E,k - X_Y,k, X_c,k = cell(c,k) - cell(IDEAL_c,k) (dB), no |.| fold.
THDN64, LINE, FLOOR, LOW90 ARE JUDGED POOLED OVER THE EIGHT PHASES: ONE judgement per cell on the 256 signed e (phase-major,
index p * 32 + k), one plain sequential sum, mean = sum / 256. The tie is s = min(max(e) - min(e) over all 256, max over the 8 phases of floor_y_p) + slack (the cap is the LARGEST
within-phase floor_y, a NaN floor_y at ANY phase FAILS closed). slack = A = REGIME_SLACK_DB[cell] iff the largest of the yardstick's eight mean_dev <= REGIME_MEAN_DEV_DB (1e-2 dB; exactly 1e-2 is IN; one phase
above it puts the cell OUT), else 0; a NaN mean_dev fails closed (A is the cloud-measured two-reader resolution; a cell inside it is INDISTINGUISHABLE, "not resolved at this
reading", never "better"). The class is CLOSER iff mean < -s, TIE iff mean <= s, else WORSE (one class per cell, no per-phase class); margin = s - mean. NAMED LOSS: a defect at ONE phase only can cancel in the
pooled mean; the per-phase means, floor_y_p and mean_dev_p are carried as diagnostics and as data, never as a verdict.
THDN24 IS JUDGED OTHERWISE: its e_k is the SIGNED paired difference X_E,k - X_Y,k and its
floor is the derived band b = z C(N, beta) sqrt((pbar_E + pbar_Y) / K) per phase (thdn24_band; z = THDN24_Z; C = THDN24_SLOPE sqrt((1 - beta/3) / (beta N4)), N4 = (sum w^2)^2 / sum w^4 of the Kaiser(30) window; beta = 2 B / N,
B the bins of the THD+N numerator; K = SEGMENTS), pbar_c the contestant's MEASURED mean flip rate (pbar_of). It is judged on phases A and B ONLY (THDN24_PHASES) (any phase WORSE -> WORSE, all CLOSER -> CLOSER, else TIE);
the other six phases' THDN24 readings and pbar are carried as data and never change its class. The Engine's own scatter does not widen the band.
SHAPE vs SCATTER: a trail is SCATTER iff the pooled mean_e <= s (THDN24: mean_e <= b at A and B); otherwise it is SHAPE
and earns a cure.
THE CANONICAL DITHER REALISATION (THDN24): one stream, declared in DITHER and mirrored bit-for-bit by a C++ reader. The 24-bit TPDF dither of
segment k, sample i is u(c) - u(c + 1) with c = (k << 33) + 2 i and u(c) = (mix64(SEED + (c + 1) * GAMMA) >> 11) * 2^-53, mix64 the splitmix64
finalizer; integer arithmetic mod 2^64 and exact power-of-two scaling, so it is the same in Python and C++. The same k gives the same dither to every
contestant and to every phase: a segment's quantisation is the one realisation, so e_k carries no dither difference.
RECORD: baseline/paired_signal.json (strict_emit.py owns its emission and check). No ENG value is in it.

    python paired.py build                       build the native libsoxr driver (soxr_probe) and verify its closed table
    python paired.py measure [--subset|--pairs]  yardsticks (+ each one's own gain and own-phase IDEAL) -> <work>/out_paired/*.json (cached, resumable)
    python paired.py record [--subset|--pairs]   fold the raw jobs -> baseline/paired_signal.json
    python paired.py diagnose [--subset|--pairs] ENG live vs the record's yardsticks -> shape/scatter table (stdout, <work>/paired_diag.json)
    python paired.py reader-parity [--pairs]     the reader-parity control: the native reader library vs the pure-numpy twin, bit for bit
    python paired.py parity [--subset|--pairs]   driver-parity control: native VHQ_LIN vs python-soxr VHQ float64
    python paired.py snapshot                    state the pinned cost snapshot"""
import argparse
import hashlib
import json
import math
import os
import sys
import time

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import chain as C
from config import PEER_COMMIT, Paths, subset_pairs
from pairs import PAIRS, cell as pair_cell
from paired_filter import FILTER_METRICS
from strict_peers import FROZEN_FLOOR_CELLS, FROZEN_FLOOR_MODE, MATCHED_FALLBACK, STRICT_PEERS, YARDSTICKS
import strict_reader as SR

SEGMENTS = 32
LEAD_SEGMENTS = 1
PHASES = [("A", 0.0), ("B", 2.399963229728653), ("C", 4.799926459457306), ("D", 0.9167043820063725), ("E", 3.316667611735026), ("F", 5.7166308414636795),
          ("G", 1.833408764012745), ("H", 4.2333719937414)]      # theta_j = (j * golden angle) mod 2 pi, j = 0..7, as LITERAL doubles, never recomputed (C++ reads them from the emitted header)
THDN24_PHASES = ["A", "B"]                               # THDN24 is judged on these two phases ONLY; the other six are carried as data
CELLS = ["THDN64", "THDN24", "LINE", "FLOOR", "LOW90"]
DITHER_BITS = 24
DITHER = {"kind": "splitmix64-counter TPDF", "seed": 0x564F584449544852, "gamma": 0x9E3779B97F4A7C15, "mul1": 0xBF58476D1CE4E5B9,
          "mul2": 0x94D049BB133111EB, "counter": "c = (k << 33) + 2 i; dither = u(c) - u(c + 1)", "u": "(mix64(seed + (c + 1) * gamma) >> 11) * 2^-53",
          "bits": DITHER_BITS, "quantiser": "v = x * sc + dither; q = clip(floor(v + 0.5), -sc - 1, sc) / sc; sc = 2^(bits-1) - 1"}
MIN_MARGIN_DB = {c: 0.0 for c in CELLS}                  # the stated minimum margin: MEETS is mean_e <= 0 or mean_e <= floor; no cushion is added
TONE_A = 0.5
LOW_TONE_DBFS = -90.0
LOW_TONE_A = 10 ** (LOW_TONE_DBFS / 20.0)               # the -90 dBFS tone's amplitude, ONE double, emitted into the header (C++ never recomputes it with its own pow)
LOW_TONE_HZ = 997.3
TONES = [("k1000", 1000.0, TONE_A), ("k997", LOW_TONE_HZ, LOW_TONE_A)]       # the two tones of a contestant's own gain: key, frequency, amplitude
THDN24_Z = 3.21                                          # alpha = 0.0027 per test, Sidak over the two stimulus phases
THDN24_ALPHA = math.erfc(THDN24_Z / math.sqrt(2.0))      # the two-sided normal tail of z: 1.33e-3 per phase
THDN24_ZCHEB = 1.0 / math.sqrt(THDN24_ALPHA)             # the Chebyshev z (distribution-free) below the Gaussian regime: ~27.4; emitted into the header, never a separate constant
THDN24_REGIME = 30.0                                     # the Gaussian regime holds when K N4 (pbar_E + pbar_Y) >= 30
THDN24_R = 3.657e-10                                     # the reader resolution (dB), added to b
THDN24_SLOPE = 40.0 / math.log(10.0)                     # 40 / ln 10, dB: the band's constant, ONE double, emitted into the header (C++ never recomputes it with its own log)
REGIME_MEAN_DEV_DB = 1e-2                                # the float64-floor regime: the yardstick's record mean_dev of the cell <= this at EVERY stimulus phase (the largest of the eight decides; exactly this value is IN)
REGIME_SLACK_DB = {"THDN64": 2.028e-4, "LINE": 2.488e-4, "FLOOR": 1.640e-4, "LOW90": 1.027e-4}      # the tie slack A inside the regime (dB): the cloud-measured two-reader resolution; never chosen from outcomes. THDN24 has none (its own band)


def protocol():
    """the record's protocol block: everything a reader needs to reproduce a figure, and what the check compares to the committed record"""
    return {"segments": SEGMENTS, "lead_segments": LEAD_SEGMENTS, "phases": [{"id": i, "radians": r} for i, r in PHASES], "cells": CELLS,
            "kaiser_beta": 30.0, "exclusion_bins": C.EXC, "chunk_frames": C.CHUNK,
            "seg_n": "2^ceil(log2(R / 1.5))", "out_frames": "(lead_segments + segments + 1) * seg_n + 4096",
            "in_frames": "ceil(out_frames * S / R) + 4096", "segment_k": "output[lead_segments * seg_n + k * seg_n : +seg_n]",
            "reader": "strict_reader (deterministic: det_sincos sine, series Kaiser, radix-2 FFT, IEEE + - * / sqrt only; the C++ twin test/resampler_strict_reader.h is bit-identical)",
            "stimulus": "strict_reader.det_sine(f, A, n, rate, phase) (chain.sine's exact phase reduction); THDN64, FLOOR, LINE at 1000 Hz A 0.5; LOW90 at 997.3 Hz A = -90 dBFS; f_hi = the pair's audio edge",
            "excess": "e_k = (ENG_k - IDEAL_E,k) - (YARD_k - IDEAL_Y,k) (dB, SIGNED, no |.| fold, every cell); each contestant's IDEAL is the tone at that contestant's OWN complex gain (R1)", "dither": DITHER, "min_margin_db": MIN_MARGIN_DB,
            "own_phase": {"ruling": "R1 Own phase, all (ruled 2026-11-07): IDEAL = a0 sin(theta) + b0 cos(theta), (a0, b0) = A (Re G, Im G), G the contestant's own complex gain at the tone",
                          "reference": "G = (S/R) e^{+j 2 pi f p/S} sum_m h[m] e^{-j 2 pi f m/R} from the contestant's OWN unit-impulse response (offsets %s, window ph_window_frames), mean over the offsets; never fitted to the output" % list(SR.OWN_OFFSETS),
                          "fit": "per segment, the least-squares (a, b) of y on (sin theta, cos theta) (normal equations); must agree with the reference to fit_tol_rel (complex, relative) or the cell FAILS",
                          "phase_constant": "t_k = cross/dot of segment k's fit against segment 0's; max - min over the 32 segments <= phase_spread_tol or the cell FAILS (no atan2)",
                          "fit_tol_rel": SR.FIT_TOL_REL, "phase_spread_tol": SR.PHASE_SPREAD_TOL, "tones": [[k, f, a] for k, f, a in TONES]},
            "ph_reader": {"ruling": "R2 Fix window + floor (ruled 2026-11-07)",
                          "window": "input frames = max(ratio ladder 2^16 (R/S <= 4) | 2^14 (<= 12) | 2^13, next power of two >= ir_out_min * S / R)", "ir_out_min": SR.IR_OUT_MIN,
                          "self_check": "support (|h| > ir_tail_theta max|h|) inside the central half [n/4, n - n/4) of the output window, else NO reading (fail closed)", "ir_tail_theta": SR.IR_TAIL_THETA,
                          "tie_floor_deg": SR.PH_TIE_DEG, "tie_rule": "PH at or below tie_floor_deg on BOTH sides is a TIE; otherwise Meets as before (eng <= yard)"},
            "floor_y": "per phase: max(d_k) - min(d_k), d_k = |YARD_k - IDEAL_Y,k|; mean_dev = mean(d_k); both are carried per phase (data); only the largest floor_y over the phases enters the pooled cap",
            "pooled": {"ruling": "ruled 2026-11-09: the 8-phase pooled rule (R1 pooled F2); THDN64, LINE, FLOOR, LOW90 only",
                       "population": "e_{p,k}, p over the 8 phases (phase-major), k over the 32 segments: 256 signed values per cell, one fixed flat order p * 32 + k",
                       "mean": "one plain sequential sum over the flat order, divided by 256",
                       "tie": "s = min(max(e) - min(e) over all 256, max over the 8 phases of floor_y_p) + slack; the tie cap stands: the Engine's scatter never widens the tie; a NaN floor_y at ANY phase fails closed",
                       "regime": {"mean_dev_db": REGIME_MEAN_DEV_DB, "slack_db": REGIME_SLACK_DB,
                                  "rule": "slack = A[cell] iff the largest mean_dev of the yardstick over the 8 phases is <= mean_dev_db (exactly it is IN; one phase above it makes the cell OUT: slack 0); a NaN mean_dev fails closed; A is the cloud-measured two-reader resolution, ruled (a cell inside it is 'not resolved at this reading', never 'better')"},
                       "class": "ONE class per cell: CLOSER iff mean < -s, TIE iff mean <= s, else WORSE; a NaN mean or s fails closed; margin = s - mean; there is NO per-phase class",
                       "named_loss": "a defect at one phase only can cancel in the pooled mean; per-phase means, floor_y and mean_dev are carried as diagnostics only",
                       "r1": "a yardstick R1-refused at ANY of the 8 phases is ABSENT for its signal cells at the pair; a non-admissible Engine fit at ANY phase makes the Engine's signal cells SHAPE"},
            "thdn24_band": {"ruling": "ruled 2026-11-09: z = 3.21 Sidak; the Engine's own scatter may not widen the band; THDN24 is the signed difference X_E,k - X_Y,k vs the band; F_hi kept",
                            "excess": "e_k = (THDN24_E,k - THDN24(IDEAL_E,k)) - (THDN24_Y,k - THDN24(IDEAL_Y,k)) (dB, SIGNED), THDN24 cell only",
                            "band": "b = z_eff C(N, beta) sqrt((pbar_E + pbar_Y) / K) + r per phase (z_eff: see switch); C = slope sqrt((1 - beta/3) / (beta N4)); N4 = (sum w^2)^2 / sum w^4 (Kaiser(30), N = seg_n); beta = 2 B / N, B = the bins of the THD+N numerator (band & ~excl)",
                            "pbar": "per segment (sum_n (|y_n - ideal_n| sc) w_n^4) / sum_n w_n^4, sc = 2^(bits-1) - 1 (1 LSB = 1 / sc), then the mean over the K segments; y the contestant's 1 kHz output, ideal its own-phase IDEAL, sequential sums",
                            "z": THDN24_Z, "slope": THDN24_SLOPE, "K": SEGMENTS, "z_cheb": THDN24_ZCHEB, "alpha": THDN24_ALPHA, "regime": THDN24_REGIME, "r": THDN24_R,
                            "switch": "per phase: if K N4 (pbar_E + pbar_Y) < regime then z_cheb = 1/sqrt(alpha), alpha = erfc(z/sqrt(2)), else z; b = z_eff C sqrt((pbar_E + pbar_Y)/K) + r",
                            "phases": THDN24_PHASES,
                            "class": "judged on phases A and B ONLY (T-AB, ruled 2026-11-09): per phase CLOSER iff mean_e < -b, TIE iff mean_e <= b, else WORSE; a NaN pbar / band fails closed; any judged phase WORSE gives WORSE, all CLOSER gives CLOSER, else TIE; the other six phases' THDN24 readings and pbar are data and never change the class"},
            "shape_scatter": "scatter iff the pooled mean_e <= s (THDN64 / LINE / FLOOR / LOW90: s = min(max(e) - min(e) over the 256, max_p floor_y_p) + slack) or, for THDN24, mean_e <= b at phases A and B; otherwise shape",
            "yardsticks": YARDSTICKS, "strict_peers": STRICT_PEERS, "matched_fallback": MATCHED_FALLBACK,
            "frozen_floor": {"mode": FROZEN_FLOOR_MODE, "cells": FROZEN_FLOOR_CELLS, "source": "the frozen quality snapshot (strict_cost.QUALITY_*)"},
            "filter_cells": FILTER_METRICS,
            "filter_reader": "the C++ readers (resampler_tests.cpp MeasureQuality + ReadImpulseFiguresProc, the Engine's own) over the native driver through soxr_probe; null = not applicable",
            "filter_py_reader": "metrics.run_pair + metrics.figs on the native driver (StrictChain): the driver-parity witness only"}


def protocol_id():
    return hashlib.sha256(json.dumps(protocol(), sort_keys=True).encode()).hexdigest()[:16]


def geometry(S, R):
    N = C.seg_n(R)
    nout = (LEAD_SEGMENTS + SEGMENTS + 1) * N + 4096
    return {"seg_n": N, "lead": LEAD_SEGMENTS * N, "out_frames": nout, "in_frames": int(math.ceil(nout * S / R)) + 4096}


# ---------------------------------------------------------------- the readers (metrics.py's, on an explicit segment)
def _mix64(z):
    with np.errstate(over="ignore"):
        z = (z ^ (z >> np.uint64(30))) * np.uint64(DITHER["mul1"])
        z = (z ^ (z >> np.uint64(27))) * np.uint64(DITHER["mul2"])
        return z ^ (z >> np.uint64(31))


def dither_tpdf(k, n):
    """the canonical TPDF dither of segment k, n samples (see the module docstring); bit-reproducible in C++"""
    with np.errstate(over="ignore"):
        c = (np.uint64(k) << np.uint64(33)) + np.arange(2 * n, dtype=np.uint64)
        z = np.uint64(DITHER["seed"]) + (c + np.uint64(1)) * np.uint64(DITHER["gamma"])
        u = (_mix64(z) >> np.uint64(11)).astype(np.float64) * 2.0 ** -53
    return u[0::2] - u[1::2]


def quantise(seg, k, bits=DITHER_BITS):
    sc = float(2 ** (bits - 1) - 1)
    v = seg * sc + dither_tpdf(k, seg.size)
    return np.clip(np.floor(v + 0.5), -sc - 1, sc) / sc


def spec_seg(seg):
    return SR.spectrum_det(seg)


def thdn_of(p, R, N, f0, f_hi):
    """(THD+N dBc, noise dBFS) of a tone's spectrum p: chain.thd_n on an explicit segment"""
    bw = R / N
    band = C.band_mask(p, bw, 20.0, f_hi)
    excl = np.zeros(p.size, bool)
    k0 = int(round(f0 / bw))
    excl[max(k0 - C.EXC, 0):k0 + C.EXC + 1] = True
    tone = float(np.sum(p[excl]))
    thdn = float(np.sum(p[band & ~excl]))
    ex2 = excl.copy()
    for h in range(2, 11):
        fh = h * f0
        if fh >= R / 2 - 100:
            break
        kh = int(round(fh / bw))
        ex2[max(kh - C.EXC, 0):kh + C.EXC + 1] = True
    noise = float(np.sum(p[band & ~ex2]))
    return 10 * math.log10(max(thdn, 1e-300) / tone), C.db(noise)


def thdn_band_bins(R, N, f0, f_hi):
    """B: the number of bins thdn_of sums into its THD+N numerator (the band 20 Hz .. f_hi less the tone's +-EXC bins); beta = 2 B / N is the fraction of Nyquist it spans"""
    size = N // 2 + 1
    bw = R / N
    a, b = int(math.ceil(20.0 / bw)), min(int(f_hi / bw), size - 1)
    k0 = int(round(f0 / bw))
    lo, hi = max(k0 - C.EXC, 0), min(k0 + C.EXC, size - 1)
    n = max(0, b - a + 1)
    return n - max(0, min(b, hi) - max(a, lo) + 1) if n else 0


def thdn24_beta(S, R):
    """beta of the pair's THDN24 reading: 2 B / N (B = thdn_band_bins at the 1 kHz tone and the pair's audio edge)"""
    N = C.seg_n(R)
    B = thdn_band_bins(R, N, 1000.0, pair_cell(S, R)["audio_edge_hz"])
    return float("nan") if B == 0 else 2.0 * B / N                 # an empty numerator has no band: NaN fails closed


def window_sums(N):
    """(sum w^2, sum w^4) of the Kaiser(30) window of N points, sequential sums; w^4 = (w w)(w w) (the C++ twin's arithmetic)"""
    w, s2 = SR.kaiser_det(N)
    w2 = w * w
    return s2, SR.seq_sum(w2 * w2)


def pbar_of(y, ideal, N):
    """the contestant's MEASURED mean flip rate p-bar: y / ideal the judged range (SEGMENTS * N samples, the contestant's 1 kHz output and its own-phase IDEAL); per segment
    (sum (|y - ideal| sc) w^4) / sum w^4 with sc = 2^(bits-1) - 1 (the 24-bit LSB is 1 / sc), then the mean over the segments. Sequential sums throughout (np.cumsum), the C++ MeanFlipRate's order."""
    sc = float(2 ** (DITHER_BITS - 1) - 1)
    w, _ = SR.kaiser_det(N)
    w2 = w * w
    w4 = w2 * w2
    sw4 = SR.seq_sum(w4)
    d = np.abs(np.asarray(y, dtype=np.float64) - np.asarray(ideal, dtype=np.float64)) * sc
    acc = 0.0
    for k in range(SEGMENTS):
        acc += SR.seq_sum(d[k * N:(k + 1) * N] * w4) / sw4
    return acc / SEGMENTS


def thdn24_z(N, pbar_e, pbar_y):
    """z_eff of the phase: THDN24_ZCHEB (Chebyshev) below the Gaussian regime K N4 (pbar_E + pbar_Y) < THDN24_REGIME, else THDN24_Z; N4 = (sum w^2)^2 / sum w^4 (the C++ Thdn24Z). A NaN gives THDN24_Z (the band is NaN anyway)."""
    s2, sw4 = window_sums(N)
    n4 = (s2 * s2) / sw4
    return THDN24_ZCHEB if (SEGMENTS * n4) * (pbar_e + pbar_y) < THDN24_REGIME else THDN24_Z


def thdn24_band(N, beta, pbar_e, pbar_y):
    """b = z_eff C(N, beta) sqrt((pbar_E + pbar_Y) / K) + r, C = slope sqrt((1 - beta/3) / (beta N4)), N4 = (sum w^2)^2 / sum w^4, z_eff = thdn24_z, r = THDN24_R: the C++ Thdn24Band, op for op. A NaN pbar gives NaN (fails closed in phase_class)."""
    s2, sw4 = window_sums(N)
    n4 = (s2 * s2) / sw4
    c = THDN24_SLOPE * math.sqrt((1.0 - beta / 3.0) / (beta * n4))
    return thdn24_z(N, pbar_e, pbar_y) * c * math.sqrt((pbar_e + pbar_y) / SEGMENTS) + THDN24_R


def line_of(p, R, N, f):
    bw = R / N
    fo = C.fold(f, R)
    tone = C.lvl(p, bw, fo)
    lo, _ = C.strongest_other(p, bw, [fo])
    return 10 * math.log10(max(lo, 1e-300) / max(tone, 1e-300))


def segments_of(y, N, lead):
    need = lead + SEGMENTS * N
    if y.size < need:
        raise RuntimeError(f"stream too short: {y.size} < {need}")
    return [y[lead + k * N: lead + (k + 1) * N] for k in range(SEGMENTS)]


def cells_of_range(y1k, ylow, R, fa, f_low):
    """the five cells, SEGMENTS values each, of the 1 kHz output y1k and the low-tone output ylow, each given as exactly the judged range (SEGMENTS * seg_n samples; segment k = [k n, (k + 1) n))"""
    N = C.seg_n(R)
    assert y1k.size >= SEGMENTS * N and ylow.size >= SEGMENTS * N, (y1k.size, ylow.size, SEGMENTS * N)
    out = {c: [] for c in CELLS}
    for k in range(SEGMENTS):
        seg = y1k[k * N:(k + 1) * N]
        p = spec_seg(seg)
        t, fl = thdn_of(p, R, N, 1000.0, fa)
        out["THDN64"].append(t)
        out["FLOOR"].append(fl)
        out["LINE"].append(line_of(p, R, N, 1000.0))
        out["THDN24"].append(thdn_of(spec_seg(quantise(seg, k)), R, N, 1000.0, fa)[0])
    for k in range(SEGMENTS):
        out["LOW90"].append(thdn_of(spec_seg(ylow[k * N:(k + 1) * N]), R, N, f_low, fa)[1])
    return out


def ideal_cells(rate, fa, phase, gain_1k=(1.0, 0.0), gain_low=(1.0, 0.0)):
    """the five cells of the IDEAL tone pair generated DIRECTLY at `rate` at the given complex gains (A-normalised; (1, 0) = linear phase, unit gain), stimulus phase `phase` (radians):
    a0 sin(theta) + b0 cos(theta), (a0, b0) = A (Re G, Im G), over the judged range (the lead excluded; theta is the global-sample phase, so the segments are the ones a contestant is read on)"""
    N = C.seg_n(rate)
    lead, span = LEAD_SEGMENTS * N, SEGMENTS * N
    ys = []
    for (key, f, A), g in zip(TONES, (gain_1k, gain_low)):
        ys.append(SR.sine_ab(f, A * g[0], A * g[1], span, rate, phase, lead))
    return cells_of_range(ys[0], ys[1], rate, fa, LOW_TONE_HZ)


class OwnRead:
    """the result of read_own: ok (the admissibility: every tone's fit agrees with the contestant's own gain, and its phase is constant over the segments), eng / ideal ({cell: [SEGMENTS]}), amp / phase (the
    whole-run quadrature fit of the 1 kHz tone: amplitude, and phase in radians, REPORTING only), pbar (the contestant's measured mean flip rate at the 1 kHz tone, pbar_of: the THDN24 band's input), phase_spread (max over tones of the spread, a tan, ~ radians), fit_vs_h (max over tones of the relative complex
    disagreement of the per-segment fit with the contestant's own gain), per_tone ({tone key: {rel, spread, ok}}), ref ({tone key: (a0, b0)} the reference phasors)"""
    def __init__(self):
        self.ok = False
        self.eng = self.ideal = None
        self.amp = self.phase = self.phase_spread = self.fit_vs_h = self.pbar = float("nan")
        self.per_tone, self.ref = {}, {}

    def __getitem__(self, k):
        return getattr(self, k)


def _cx(g):
    return (float(g.real), float(g.imag)) if isinstance(g, complex) else (float(g[0]), float(g[1]))


def fit_tone(y, s, c, a0, b0):
    """the fit check of one tone: y, s, c are the judged range (SEGMENTS * n samples). -> (rel, spread, a, b): the C++ rsr::FitAgainstReference, op for op (NaN sticky)"""
    n = y.size // SEGMENTS
    ref_mag = math.sqrt(a0 * a0 + b0 * b0)
    af0 = bf0 = 0.0
    rel = t_max = t_min = 0.0
    any_nan = False
    for k in range(SEGMENTS):
        sl = slice(k * n, (k + 1) * n)
        a, b = SR.fit_quad(y[sl], s[sl], c[sl])
        da, db = a - a0, b - b0
        e = math.sqrt(da * da + db * db) / ref_mag
        if k == 0:
            af0, bf0 = a, b
        t = (af0 * b - bf0 * a) / (af0 * a + bf0 * b)
        if math.isnan(e) or math.isnan(t):
            any_nan = True
        rel, t_max, t_min = max(rel, e), max(t_max, t), min(t_min, t)
    a, b = SR.fit_quad(y, s, c)
    return (float("nan") if any_nan else rel), (float("nan") if any_nan else t_max - t_min), a, b


def read_own(y1k, ylow, rate, fa, lead, h_f0, h_low=None, stim_phase=0.0):
    """the five cells of the contestant (`eng`) and of its OWN-phase IDEAL (`ideal`), and the admissibility of the pair. y1k / ylow: the contestant's output streams for the 1 kHz and the 997.3 Hz (-90 dBFS) tones
    (at least lead + SEGMENTS seg_n samples), rate: the output rate, fa the audio edge, lead the lead-in in samples, stim_phase the stimulus phase (radians) the streams were generated at.
    h_f0 / h_low: the contestant's OWN A-normalised complex gain at 1 kHz / 997.3 Hz, read from its impulse response (own_gains / strict_reader.tone_gain) -- a complex number or (re, im); h_low defaults to h_f0 (a contestant
    whose gain is the same at both tones). The reference phasor of a tone is A * h; the fit is only the CHECK: ok is False when any tone's per-segment fit disagrees with it by more than FIT_TOL_REL, or when its
    phase spread exceeds PHASE_SPREAD_TOL, or on a NaN."""
    N = C.seg_n(rate)
    span = SEGMENTS * N
    r = OwnRead()
    gains = {"k1000": _cx(h_f0), "k997": _cx(h_low if h_low is not None else h_f0)}
    ys, ideals, oks = {}, {}, []
    for key, f, A in TONES:
        y = np.asarray(y1k if key == "k1000" else ylow, dtype=np.float64)
        if y.size < lead + span:
            raise RuntimeError(f"stream too short: {y.size} < {lead + span}")
        y = y[lead:lead + span]
        s, c = SR.det_basis(f, span, rate, stim_phase, lead)
        a0, b0 = A * gains[key][0], A * gains[key][1]
        rel, spread, a, b = fit_tone(y, s, c, a0, b0)
        ok = (rel <= SR.FIT_TOL_REL) and (spread <= SR.PHASE_SPREAD_TOL)         # a NaN is not <= anything
        r.per_tone[key] = {"rel": rel, "spread": spread, "ok": bool(ok)}
        r.ref[key] = (a0, b0)
        oks.append(ok)
        ys[key], ideals[key] = y, a0 * s + b0 * c
        if key == "k1000":
            r.amp, r.phase = math.sqrt(a * a + b * b), math.atan2(b, a)         # REPORTING only: nothing judged reads these
    r.ok = bool(all(oks))
    r.fit_vs_h = max(v["rel"] for v in r.per_tone.values()) if not any(math.isnan(v["rel"]) for v in r.per_tone.values()) else float("nan")
    r.phase_spread = max(v["spread"] for v in r.per_tone.values()) if not any(math.isnan(v["spread"]) for v in r.per_tone.values()) else float("nan")
    r.pbar = pbar_of(ys["k1000"], ideals["k1000"], N)
    r.eng = cells_of_range(ys["k1000"], ys["k997"], rate, fa, LOW_TONE_HZ)
    r.ideal = cells_of_range(ideals["k1000"], ideals["k997"], rate, fa, LOW_TONE_HZ)
    return r


class WindowInadequate(RuntimeError):
    """the impulse response's support does not lie in the central half of the window (strict_reader.support_adequate): no reading is taken"""


def own_gains(ch, name, S, R):
    """the contestant's OWN complex gain at each tone, from its own unit-impulse responses (OWN_OFFSETS, the impulse window), mean over the offsets. -> {tone key: (re, im)}, A-normalised. Raises WindowInadequate."""
    n_in = SR.ph_window_frames(S, R)
    per = {k: [] for k, _, _ in TONES}
    for off in SR.OWN_OFFSETS:
        x = np.zeros(n_in)
        p0 = n_in // 2 + off
        x[p0] = SR.OWN_IMPULSE_AMPLITUDE
        h = np.asarray(ch.run(name, x, S, R), dtype=np.float64) / SR.OWN_IMPULSE_AMPLITUDE
        if not SR.support_adequate(h):
            raise WindowInadequate(f"{name} {S}->{R}: the impulse response's support leaves the central half of the {n_in}-frame window (offset {off})")
        for key, f, _ in TONES:
            per[key].append(SR.tone_gain(h, S, R, f, p0))
    return {k: SR.mean_gain(v) for k, v in per.items()}


def read_contestant(ch, name, S, R, phase_index):
    """one contestant (a strict yardstick, or an Engine mode E0..E3) at one stimulus phase: -> {cells, ideal, gain, fit}: the five cells of its output, of its own-phase IDEAL, its own gain at the two tones, and the
    admissibility numbers {ok, rel, spread}"""
    cl = pair_cell(S, R)
    assert cl["thd_tone_hz"] == 1000.0 and cl["low_tone_hz"] == LOW_TONE_HZ and cl["low_tone_dbfs"] == LOW_TONE_DBFS
    g = geometry(S, R)
    ph = PHASES[phase_index][1]
    gains = own_gains(ch, name, S, R)
    y1 = ch.run(name, SR.det_sine(1000.0, TONE_A, g["in_frames"], S, ph), S, R)
    yl = ch.run(name, SR.det_sine(LOW_TONE_HZ, LOW_TONE_A, g["in_frames"], S, ph), S, R)
    o = read_own(y1, yl, R, cl["audio_edge_hz"], g["lead"], gains["k1000"], gains["k997"], ph)
    doc = {"cells": o.eng, "ideal": o.ideal, "gain": {k: [v[0], v[1]] for k, v in gains.items()},
           "fit": {"ok": o.ok, "rel": o.fit_vs_h, "spread": o.phase_spread}, "pbar": o.pbar}
    if not o.ok:              # an inadmissible read carries the MEASURED pitch of its 1 kHz output (reporting; nothing judged reads it)
        span = SEGMENTS * g["seg_n"]
        doc["tone_hz"] = zero_crossing_hz(np.asarray(y1, dtype=np.float64)[g["lead"]:g["lead"] + span], R)
    return doc


R1_REFUSAL_CAUSE = "R1 inadmissible yardstick"


def zero_crossing_hz(y, rate):
    """the frequency of a tone by its upward zero crossings over the MIDDLE HALF of y (linear interpolation of the first and last crossing): (crossings - 1) / (t_last - t_first) * rate. Reported as the
    measured pitch of an R1-refused yardstick (reporting only); NaN when fewer than two crossings"""
    n = y.size
    z = y[n // 4: n - n // 4]
    idx = np.nonzero((z[:-1] < 0.0) & (z[1:] >= 0.0))[0]
    if idx.size < 2:
        return float("nan")
    t = idx + z[idx] / (z[idx] - z[idx + 1])
    return float((idx.size - 1) / (t[-1] - t[0]) * rate)


# ---------------------------------------------------------------- the sweep (cached per job, resumable)
def _job(args):
    repo_root, work_dir, out_dir, S, R, name, pi, pid = args
    import traceback
    from soxr_driver import StrictChain, YardstickUnavailable
    SR.use_native(Paths(repo_root, work_dir))
    fn = os.path.join(out_dir, f"pair_{S}_{R}_{name}_{PHASES[pi][0]}.json")
    if os.path.exists(fn) and json.load(open(fn)).get("protocol_id") == pid:
        return (S, R, name, PHASES[pi][0]), "skip"
    t = time.time()
    try:
        doc = read_contestant(StrictChain(Paths(repo_root, work_dir)), name, S, R, pi)
        if name in YARDSTICKS and not doc["fit"]["ok"]:
            # the yardstick's own gain disagrees with its output (or its phase drifts): there is no admissible IDEAL for it. The job is recorded as an
            # R1 REFUSAL with its numbers (no cells, no IDEAL); build_record makes the yardstick's SIGNAL cells absent at the pair (its filter cells stay). An Engine job is never refused this way.
            refused = {"cause": R1_REFUSAL_CAUSE, "rel": doc["fit"]["rel"], "spread": doc["fit"]["spread"], "tone_hz": doc["tone_hz"], "gain": doc["gain"]}
            with open(fn + ".part", "w") as fh:
                json.dump({"protocol_id": pid, "src": S, "tgt": R, "name": name, "phase": PHASES[pi][0], "r1_refused": refused}, fh)
            os.replace(fn + ".part", fn)
            return (S, R, name, PHASES[pi][0]), (f"R1-REFUSED (signal cells absent) {R1_REFUSAL_CAUSE}: fit_vs_h {doc['fit']['rel']:.3e} (tol {SR.FIT_TOL_REL:g}), "
                                                 f"phase spread {doc['fit']['spread']:.3e} (tol {SR.PHASE_SPREAD_TOL:g}), tone {doc['tone_hz']:.4f} Hz")
        with open(fn + ".part", "w") as fh:
            json.dump({"protocol_id": pid, "src": S, "tgt": R, "name": name, "phase": PHASES[pi][0], **doc}, fh)
        os.replace(fn + ".part", fn)
        return (S, R, name, PHASES[pi][0]), f"ok {time.time() - t:.0f}s"
    except YardstickUnavailable as e:         # libsoxr's own failure at this pair: recorded as absent, not as a harness failure
        with open(fn + ".part", "w") as fh:
            json.dump({"protocol_id": pid, "src": S, "tgt": R, "name": name, "phase": PHASES[pi][0], "unavailable": str(e)}, fh)
        os.replace(fn + ".part", fn)
        return (S, R, name, PHASES[pi][0]), "UNAVAILABLE " + str(e)
    except Exception:
        return (S, R, name, PHASES[pi][0]), "FAIL " + traceback.format_exc()


def _weight(S, R):
    return R + 0.5 * S


def engine_hash(paths):
    """SHA-256 over the production resampler sources the Engine drivers are built from (app/src/main/cpp/resampler_*.{cpp,h}, CR removed): a cached ENG job of another Engine is stale"""
    import glob
    h = hashlib.sha256()
    for f in sorted(glob.glob(os.path.join(paths.cpp_dir, "resampler_*.cpp")) + glob.glob(os.path.join(paths.cpp_dir, "resampler_*.h"))):
        h.update(os.path.basename(f).encode() + b"\x00" + open(f, "rb").read().replace(b"\r\n", b"\n"))
    return h.hexdigest()


def run_jobs(paths, pairs, names, workers, out_dir):
    from concurrent.futures import ProcessPoolExecutor
    os.makedirs(out_dir, exist_ok=True)
    pid = protocol_id()
    if any(n in ("E0", "E1", "E2", "E3") for n in names):       # an ENG job is keyed to the Engine source too: never served stale
        pid += "+engine-" + engine_hash(paths)[:16]
    jobs = [(paths.repo_root, paths.work_dir, out_dir, S, R, nm, pi, pid) for (S, R) in pairs for nm in names for pi in range(len(PHASES))]
    jobs.sort(key=lambda j: -_weight(j[3], j[4]))
    t0, fails = time.time(), 0
    with ProcessPoolExecutor(workers) as ex:
        for key, st in ex.map(_job, jobs, chunksize=1):
            print(key, st, flush=True)
            fails += st.startswith("FAIL")
    print(f"[paired] {len(pairs)} pairs, {len(jobs)} jobs, {fails} failed, wall {time.time() - t0:.0f} s", flush=True)
    return fails == 0


def load_job(out_dir, S, R, name, phase):
    """the cells of one job; None where libsoxr was unavailable at this pair"""
    return json.load(open(os.path.join(out_dir, f"pair_{S}_{R}_{name}_{phase}.json"))).get("cells")


def job_state(out_dir, S, R, name, phase):
    """-> (state, document) of one cached job: "measured" (cells, ideal, gain, fit), "abort" (libsoxr aborted: 'unavailable') or "r1_refused" (a YARDSTICK R1 refused, with its numbers).
    RAISES on anything else: a missing job (it failed for another reason, or was never run), an R1 refusal that is not a yardstick's or whose numbers lie inside the tolerances, or a document of none of the
    three shapes is never recorded as absent"""
    fn = os.path.join(out_dir, f"pair_{S}_{R}_{name}_{phase}.json")
    if not os.path.exists(fn):
        raise RuntimeError(f"no job document {fn}: the job failed or was not run (re-run paired.py measure); only a libsoxr abort or an R1 refusal is recorded as absent")
    with open(fn) as fh:
        d = json.load(fh)
    if "cells" in d:
        return "measured", d
    if "unavailable" in d:
        return "abort", d
    if "r1_refused" in d:
        r = d["r1_refused"]
        rel, spread = r.get("rel"), r.get("spread")
        outside = (isinstance(rel, float) and (math.isnan(rel) or rel > SR.FIT_TOL_REL)) or (isinstance(spread, float) and (math.isnan(spread) or spread > SR.PHASE_SPREAD_TOL))
        if name not in YARDSTICKS or r.get("cause") != R1_REFUSAL_CAUSE or not outside or "tone_hz" not in r:
            raise RuntimeError(f"{fn}: an R1 refusal must be a yardstick's, name the cause {R1_REFUSAL_CAUSE!r}, carry its tone_hz and numbers outside the tolerances")
        return "r1_refused", d
    raise RuntimeError(f"{fn}: a job document of no known shape (cells | unavailable | r1_refused)")


def load_job_doc(out_dir, S, R, name, phase):
    """the whole job document ({cells, ideal, gain, fit, ...}); None where libsoxr was unavailable at this pair. RAISES on an R1 refusal and on any other shape (the diagnosis reads the Engine, never absent)"""
    st, d = job_state(out_dir, S, R, name, phase)
    if st == "r1_refused":
        raise RuntimeError(f"{S}->{R} {name} {phase}: an R1-refused job has no cells")
    return d if st == "measured" else None


# ---------------------------------------------------------------- the record (yardsticks + IDEAL; NO ENG)
def load_cpp_filter(cdir):
    """the yardsticks' filter figures as READ BY THE C++ READERS (the gtest's ResamplerStrictFreezer, which shells out to the native soxr_probe):
        RS_YARD_FILTER_FREEZE_DIR=<cdir> RS_SOXR_PROBE=<work>/bin/soxr_probe[.exe] resampler_tests --gtest_filter='PerPair/ResamplerStrictFreezer.*'      (shardable)
    -> {(src, tgt): {yardstick: {metric: value|None} | None}}; a null yardstick is one libsoxr aborts at"""
    import glob
    out = {}
    for f in glob.glob(os.path.join(cdir, "pair_*.json")):
        d = json.load(open(f))
        out[(d["src"], d["tgt"])] = {y: (None if v is None else dict(zip(FILTER_METRICS, v))) for y, v in d["fig"].items()}
    return out


def build_record(paths, pairs, out_dir, scope):
    from paired_filter import load_filter
    from strict_cost import pinned_cost_snapshot
    from soxr_driver import ABORT_RCS, check_table
    table, version = check_table(paths)
    _, pin = pinned_cost_snapshot(paths)
    cpp = load_cpp_filter(os.path.join(paths.work_dir, "out_cppfilter"))
    missing = [(S, R) for (S, R) in pairs if (S, R) not in cpp]
    if missing:
        raise RuntimeError(f"no C++-read yardstick filter figures for {len(missing)} pair(s), e.g. {missing[:3]}: run the freezer (RS_YARD_FILTER_FREEZE_DIR, see load_cpp_filter)")
    rows = []
    for (S, R) in pairs:
        row = {"src": S, "tgt": R}
        row.update(geometry(S, R))
        states = {y: {ph: job_state(out_dir, S, R, y, ph) for ph, _ in PHASES} for y in YARDSTICKS}
        docs = {y: {ph: (d if st == "measured" else None) for ph, (st, d) in states[y].items()} for y in YARDSTICKS}
        row["unavailable"] = [y for y in YARDSTICKS if any(st == "abort" for st, _ in states[y].values())]
        # a yardstick R1 refused at ANY of the eight phases (and not aborted) is ABSENT for its SIGNAL cells only; the refusal is carried per refused phase with its numbers (a measured fact, never a typed list)
        row["signal_absent"] = {y: {ph: {k: d["r1_refused"][k] for k in ("cause", "rel", "spread", "tone_hz")} for ph, (st, d) in states[y].items() if st == "r1_refused"}
                                for y in YARDSTICKS if y not in row["unavailable"] and any(st == "r1_refused" for st, _ in states[y].values())}
        sig_out = set(row["unavailable"]) | set(row["signal_absent"])
        row["ideal"] = {y: (None if y in sig_out else {ph: docs[y][ph]["ideal"] for ph, _ in PHASES}) for y in YARDSTICKS}      # each yardstick's OWN-phase IDEAL
        row["yard"] = {y: {ph: (None if y in sig_out else docs[y][ph]["cells"]) for ph, _ in PHASES} for y in YARDSTICKS}
        row["floor_y"], row["mean_dev"], row["gain"], row["fit"], row["pbar"] = {}, {}, {}, {}, {}
        for y in YARDSTICKS:
            row["floor_y"][y], row["mean_dev"][y], row["pbar"][y] = {}, {}, {}
            if y in sig_out:
                row["gain"][y] = row["fit"][y] = None
                for ph, _ in PHASES:
                    row["floor_y"][y][ph] = row["mean_dev"][y][ph] = row["pbar"][y][ph] = None
                continue
            ga = docs[y][PHASES[0][0]]["gain"]
            for ph, _ in PHASES:                                   # the gain is phase-independent: every phase's impulse reads must be the same bits
                if docs[y][ph]["gain"] != ga:
                    raise RuntimeError(f"{S}->{R} {y}: the own gain differs between the stimulus phases")
            row["gain"][y] = ga
            row["fit"][y] = {ph: {"rel": docs[y][ph]["fit"]["rel"], "spread": docs[y][ph]["fit"]["spread"]} for ph, _ in PHASES}
            for ph, _ in PHASES:
                d = {c: np.abs(np.array(row["yard"][y][ph][c]) - np.array(row["ideal"][y][ph][c])) for c in CELLS}
                row["floor_y"][y][ph] = {c: float(d[c].max() - d[c].min()) for c in CELLS}
                row["mean_dev"][y][ph] = {c: float(d[c].mean()) for c in CELLS}
                row["pbar"][y][ph] = float(docs[y][ph]["pbar"])          # THDN24's band input (the yardstick's measured mean flip rate); THDN24's floor_y is not judged
        fdir = out_dir + "_filter"
        row["filter_py"] = {y: load_filter(fdir, S, R, y) for y in YARDSTICKS}      # the Python harness's reading of the native drivers: the driver-parity witness ONLY
        row["filter"] = {y: cpp.get((S, R), {}).get(y) for y in YARDSTICKS}         # the C++ readers' reading (the Engine's own readers): what every verdict judges against
        row["unavailable"] = [y for y in YARDSTICKS if y in row["unavailable"] or row["filter_py"][y] is None or row["filter"][y] is None]
        for y in row["unavailable"]:
            row["filter"][y] = None
            row["filter_py"][y] = None
        rows.append(row)
    return {"schema": "paired/2", "scope": scope, "protocol": protocol(), "protocol_id": protocol_id(),
            "driver": {"name": "soxr_probe", "libsoxr": version, "closed_table": table, "peer_commit": PEER_COMMIT,
                       "unavailable_means": "the libsoxr process aborted (exit code in abort_rcs); any other non-zero exit raises and is never recorded as absent",
                       "signal_absent_means": ("ruled 2026-11-07: R1 refused the yardstick's own read at the pair (its output disagrees with its own impulse gain beyond fit_tol_rel, "
                                               "or its phase drifts beyond phase_spread_tol; libsoxr VHQ_MP plays the tone at the wrong pitch at deep up-conversions): its SIGNAL cells are absent and the mode is judged "
                                               "against the other yardsticks it is held to; its FILTER cells stay. Per refused phase: cause, rel, spread, tone_hz (the measured pitch of the 1 kHz output)"),
                       "abort_rcs": list(ABORT_RCS)},
            "cost_snapshot": pin, "pairs": rows}


# ---------------------------------------------------------------- the diagnosis (ENG LIVE; never recorded)
def regime_slack(cell, mean_devs):
    """the float64-floor regime's tie slack of THDN64 / LINE / FLOOR / LOW90 -> (A, in_regime): A = REGIME_SLACK_DB[cell] iff the LARGEST of the yardstick's record mean_dev of the cell over ALL the stimulus phases (eight) is <= REGIME_MEAN_DEV_DB
    (exactly it is IN), else 0.0; a NaN or missing mean_dev FAILS closed: (NaN, False). The C++ RegimeSlack, op for op. THDN24 has no entry (KeyError: it keeps its own band)."""
    a = REGIME_SLACK_DB[cell]
    md = [float("nan") if v is None else float(v) for v in mean_devs]
    if not md or any(math.isnan(v) for v in md):
        return float("nan"), False
    inside = max(md) <= REGIME_MEAN_DEV_DB
    return (a if inside else 0.0), inside


def phase_class(mean, floor):
    """the C++ ClassifyPaired of ONE phase: CLOSER iff mean < -floor, TIE iff mean <= floor, else WORSE; a NaN mean or floor FAILS closed (WORSE)"""
    if math.isnan(mean) or math.isnan(floor):
        return "WORSE"
    if mean < -floor:
        return "CLOSER"
    if mean <= floor:
        return "TIE"
    return "WORSE"


def pooled_floor_y(floor_ys):
    """the pooled cap: the LARGEST within-phase floor_y; a NaN at ANY position FAILS closed (explicit test, never max() over a list holding a NaN); an empty list is NaN. The C++ PooledFloorY, op for op."""
    best = None
    for v in floor_ys:
        v = float("nan") if v is None else float(v)
        if math.isnan(v):
            return float("nan")
        if best is None or v > best:
            best = v
    return float("nan") if best is None else best


def pooled_stats(eng, yard, ideal, ideal_eng=None, slack=0.0, diag=None):
    """THDN64 / LINE / FLOOR / LOW90, pooled over the phases of `eng` (PHASES order): e is the SIGNED difference of the contestants' own-IDEAL-relative readings, flattened phase-major (index p * K + k);
    mean = ONE plain sequential sum over the flat order / len (the C++ StrictPairedStats' sum, to the ulp; numpy's pairwise sum is NOT used); s = min(max(e) - min(e) over ALL, pooled_floor_y) + slack, NaN if the cap or the
    slack is NaN. -> (mean, s). `diag` (optional dict) is filled with the per-phase mean_e, floor_y and the range (data only: no per-phase class)."""
    flat, fys, pmean = [], {}, {}
    for ph in eng:
        xe = np.array(eng[ph]) - np.array((ideal if ideal_eng is None else ideal_eng)[ph])
        xy = np.array(yard[ph]) - np.array(ideal[ph])
        e = xe - xy
        d = np.abs(xy)
        fys[ph] = float(d.max() - d.min())
        acc = 0.0
        for v in e:
            acc += float(v)
        pmean[ph] = acc / len(e)
        flat.extend(float(v) for v in e)
    acc = 0.0
    for v in flat:
        acc += v
    mean = acc / len(flat)
    arr = np.array(flat)
    cap = pooled_floor_y(fys.values())
    rng = float(arr.max() - arr.min())
    s = float("nan") if (math.isnan(cap) or math.isnan(slack)) else min(rng, cap) + slack
    if diag is not None:
        diag.update({"phase_mean": pmean, "phase_floor_y": fys, "range": rng, "cap": cap})
    return mean, s


def classify(eng, yard, ideal, ideal_eng=None, band=None, slack=0.0, diag=None):
    """EVERY cell: e_k is the SIGNED difference (ENG_k - IDEAL_E,k) - (YARD_k - IDEAL_Y,k).
    THDN24 (band = {phase: b}, the derived band of thdn24_band): per phase, the floor is b (no yardstick scatter, no Engine scatter), judged on the phases of `band` ONLY (A and B: the other phases of `eng` are data); a NaN b fails closed;
    cross-phase: any WORSE -> SHAPE, all CLOSER -> CLOSER, else TIE; per = {phase: (mean_e, b)}.
    Every other cell (band None): POOLED over every phase of `eng` (pooled_stats): ONE class on (mean, s); per = {"pooled": (mean, s)}; `slack` is the regime's A (regime_slack over ALL the phases; 0.0 outside, NaN fails closed), added after the cap.
    `ideal` is the YARDSTICK's own-phase IDEAL and `ideal_eng` the ENGINE's (None = the same one, kept for the hand figures)
    -> (class, per) with the C++ rule (JudgeSignal / ClassifyPaired): CLOSER | TIE | SHAPE (WORSE: earns a cure)"""
    if band is None:
        mean, s = pooled_stats(eng, yard, ideal, ideal_eng, slack, diag)
        c = phase_class(mean, s)
        return ("SHAPE" if c == "WORSE" else c), {"pooled": (mean, s)}
    per = {}
    for ph in eng:
        if ph not in band:
            continue
        xe = np.array(eng[ph]) - np.array((ideal if ideal_eng is None else ideal_eng)[ph])
        xy = np.array(yard[ph]) - np.array(ideal[ph])
        e = xe - xy
        acc = 0.0
        for v in e:                                  # a plain loop in index order: the C++ StrictPairedStats' sum, to the ulp (numpy's mean sums pairwise)
            acc += float(v)
        per[ph] = (acc / len(e), float(band[ph]))
    cls = [phase_class(m, f) for m, f in per.values()]
    if "WORSE" in cls:
        return "SHAPE", per
    if all(c == "CLOSER" for c in cls):
        return "CLOSER", per
    return "TIE", per


def classify_selfcheck():
    """hand-figure parity with the gtest's rule (ResamplerStrictPaired.RuleAndClaimsMatchHandFigures), exact in binary: -> [complaints]. Run by strict_emit.check_strict, i.e. by --check-tables, i.e. by the default gtest."""
    n = 32
    k2 = np.arange(n) % 2
    ideal = {"A": np.zeros(n)}

    def one(e_vals, s, nan_yard=False, extra=None, slack=0.0):
        d = 1.0 + s * k2                       # the yardstick's deviation: scatter exactly s
        if nan_yard:
            d = d.copy()
            d[0] = float("nan")
        e = np.array([e_vals[0] if k % 2 == 0 else e_vals[1] for k in range(n)])
        yard, eng = {"A": d}, {"A": d + e}
        if extra is not None:                  # a second phase
            yard["B"], eng["B"], ideal["B"] = d, d + np.array(extra), np.zeros(n)
        return classify(eng, yard, ideal, slack=slack)[0]
    cases = [("exact tie (mean 0, floor 0)", one((0.0, 0.0), 0.5), "TIE"),
             ("mean == positive cap", one((0.25, 0.75), 0.5), "TIE"),
             ("cap binding (0.25 < scatter 0.5), mean 0.5", one((0.25, 0.75), 0.25), "SHAPE"),
             ("cap non-binding (2 > scatter 0.5), mean 0.5 == floor", one((0.25, 0.75), 2.0), "TIE"),
             ("mean < -cap", one((-0.25, -0.75), 0.25), "CLOSER"),
             ("mean == -cap is a tie, not closer", one((-0.25, -0.75), 0.5), "TIE"),
             ("all -1: closer", one((-1.0, -1.0), 1.0), "CLOSER"),
             ("NaN floor_y fails closed", one((0.0, 0.0), 0.5, nan_yard=True), "SHAPE"),
             ("pooled, two phases: closer + tie -> tie (mean -0.5, range 1, cap 1)", one((-1.0, -1.0), 1.0, extra=[0.0] * n), "TIE"),
             ("pooled, two phases: closer + worse CANCELS to a tie (mean 0, the named loss: no 'any phase worse')", one((-1.0, -1.0), 1.0, extra=[1.0] * n), "TIE"),
             ("pooled, two phases: both closer -> closer (mean -1, range 0, s 0)", one((-1.0, -1.0), 1.0, extra=[-1.0] * n), "CLOSER"),
             ("pooled, two phases: both worse -> shape (mean 1)", one((1.0, 1.0), 1.0, extra=[1.0] * n), "SHAPE")]
    bad = [f"paired.classify {name}: got {got}, the C++ rule says {want}" for name, got, want in cases if got != want]

    def band_one(x_e, x_y, b, extra=None, data_only=None):
        """THDN24: X_E = x_e, X_Y = x_y constant over the segments (IDEAL 0), the band b (phase A; `extra` = (x_e, x_y, b) of a second phase B; `data_only` = (x_e, x_y) of a THIRD phase C that has NO band: carried as data, never judged)"""
        eng, yard, idl, bd = {"A": np.full(n, float(x_e))}, {"A": np.full(n, float(x_y))}, {"A": np.zeros(n)}, {"A": float(b)}
        if extra is not None:
            eng["B"], yard["B"], idl["B"], bd["B"] = np.full(n, float(extra[0])), np.full(n, float(extra[1])), np.zeros(n), float(extra[2])
        if data_only is not None:
            eng["C"], yard["C"], idl["C"] = np.full(n, float(data_only[0])), np.full(n, float(data_only[1])), np.zeros(n)
        return classify(eng, yard, idl, band=bd)[0]
    band_cases = [("THDN24 band: exact tie (mean 0, b 0)", band_one(0.5, 0.5, 0.0), "TIE"),
                  ("THDN24 band: mean == b is a tie", band_one(0.75, 0.5, 0.25), "TIE"),
                  ("THDN24 band: mean > b is worse", band_one(0.75, 0.5, 0.125), "SHAPE"),
                  ("THDN24 band: mean < -b is closer", band_one(0.5, 0.75, 0.125), "CLOSER"),
                  ("THDN24 band: mean == -b is a tie, not closer", band_one(0.5, 0.75, 0.25), "TIE"),
                  ("THDN24 signed: X_E -1, X_Y -2 is WORSE by +1 (the |.| construction read it CLOSER)", band_one(-1.0, -2.0, 0.5), "SHAPE"),
                  ("THDN24 signed: X_E -2, X_Y -1 is CLOSER by -1 (the |.| construction read it WORSE)", band_one(-2.0, -1.0, 0.5), "CLOSER"),
                  ("THDN24 band: NaN b fails closed", band_one(0.0, 0.0, float("nan")), "SHAPE"),
                  ("THDN24 band: two phases closer + tie -> tie", band_one(0.5, 1.0, 0.25, extra=(0.5, 0.5, 0.25)), "TIE"),
                  ("THDN24 band: two phases closer + worse -> shape", band_one(0.5, 1.0, 0.25, extra=(1.0, 0.5, 0.25)), "SHAPE"),
                  ("THDN24 T-AB: a phase C value far beyond any band (+100) is data only: A, B tie -> tie", band_one(0.5, 0.5, 0.25, extra=(0.5, 0.5, 0.25), data_only=(100.0, 0.0)), "TIE"),
                  ("THDN24 T-AB: a phase C value far below (-100) does not make A, B closer-or-tie into closer", band_one(0.5, 0.5, 0.25, extra=(0.5, 0.5, 0.25), data_only=(-100.0, 0.0)), "TIE"),
                  ("THDN24 T-AB: A, B closer stay closer whatever phase C reads", band_one(0.5, 1.0, 0.25, extra=(0.5, 1.0, 0.25), data_only=(100.0, 0.0)), "CLOSER")]
    bad += [f"paired.classify {name}: got {got}, the C++ rule says {want}" for name, got, want in band_cases if got != want]

    def slack_one(x_e, x_y, slack, extra=None):
        """THDN64 / LINE / FLOOR / LOW90: X_E = x_e, X_Y = x_y constant over the segments (IDEAL 0): floor_y = 0, so s = slack (phase A; `extra` = (x_e, x_y) of a second phase B at the same slack)"""
        eng, yard, idl = {"A": np.full(n, float(x_e))}, {"A": np.full(n, float(x_y))}, {"A": np.zeros(n)}
        if extra is not None:
            eng["B"], yard["B"], idl["B"] = np.full(n, float(extra[0])), np.full(n, float(extra[1])), np.zeros(n)
        return classify(eng, yard, idl, slack=slack)[0]
    A = 0.25
    nan = float("nan")
    slack_cases = [("regime: mean 0.125 inside s = 0 + A 0.25 is a tie", slack_one(0.625, 0.5, A), "TIE"),
                   ("regime: the same cell outside (s = 0) is worse", slack_one(0.625, 0.5, 0.0), "SHAPE"),
                   ("regime: mean == A is a tie", slack_one(0.75, 0.5, A), "TIE"),
                   ("regime: mean 0.375 beyond A is worse", slack_one(0.875, 0.5, A), "SHAPE"),
                   ("regime: mean == -A is a tie, not closer", slack_one(0.5, 0.75, A), "TIE"),
                   ("regime: mean -0.375 beyond -A is closer", slack_one(0.5, 0.875, A), "CLOSER"),
                   ("outside the regime: a mean of -0.125 beyond s = 0 is closer (unchanged)", slack_one(0.5, 0.625, 0.0), "CLOSER"),
                   ("regime signed: X_E -1, X_Y -2 is WORSE by +1 (the |.| construction read it CLOSER)", slack_one(-1.0, -2.0, A), "SHAPE"),
                   ("regime signed: X_E -2, X_Y -1 is CLOSER by -1 (the |.| construction read it WORSE)", slack_one(-2.0, -1.0, A), "CLOSER"),
                   ("regime: a NaN slack (NaN mean_dev) fails closed even at an exact tie", slack_one(0.5, 0.5, nan), "SHAPE"),
                   ("regime pooled: two phases closer + tie -> tie (mean -0.25 == -s)", slack_one(0.5, 1.0, A, extra=(0.5, 0.5)), "TIE"),
                   ("regime pooled: a phase worse ALONE (e +0.5, beyond A) with a zero phase: mean 0.25 == s is a TIE (the named loss, pinned)", slack_one(1.0, 0.5, A, extra=(0.5, 0.5)), "TIE"),
                   ("regime pooled: closer -0.5 + worse +0.5 cancels to mean 0: tie", slack_one(0.5, 1.0, A, extra=(1.0, 0.5)), "TIE"),
                   ("regime pooled: both phases beyond A (e +0.5, +0.75; mean 0.625) is worse", slack_one(1.0, 0.5, A, extra=(1.25, 0.5)), "SHAPE"),
                   ("regime: A is added after the cap (floor_y 0.25, scatter 0.5, A 0.25: s 0.5), mean 0.5 is a tie", one((0.25, 0.75), 0.25, slack=A), "TIE"),
                   ("regime: floor_y 0.125 + A 0.25 = 0.375 < mean 0.5 is worse", one((0.25, 0.75), 0.125, slack=A), "SHAPE"),
                   ("regime: a NaN floor_y still fails closed", one((0.0, 0.0), 0.5, nan_yard=True, slack=A), "SHAPE")]
    bad += [f"paired.classify {name}: got {got}, the C++ rule says {want}" for name, got, want in slack_cases if got != want]
    nextup = math.nextafter(REGIME_MEAN_DEV_DB, 1.0)
    for name, ok in (("regime_slack: mean_dev exactly 1e-2 at both phases is IN, A returned", regime_slack("THDN64", [1e-2, 1e-2]) == (REGIME_SLACK_DB["THDN64"], True)),
                     ("regime_slack: one ulp above 1e-2 is OUT, slack 0", regime_slack("LINE", [1e-2, nextup]) == (0.0, False)),
                     ("regime_slack: the larger phase decides (0.005, 0.02 -> out)", regime_slack("FLOOR", [0.005, 0.02]) == (0.0, False) and regime_slack("FLOOR", [0.02, 0.005]) == (0.0, False)),
                     ("regime_slack: both inside (0.005, 0.0099) -> in", regime_slack("LOW90", [0.005, 0.0099]) == (REGIME_SLACK_DB["LOW90"], True)),
                     ("regime_slack: a NaN or missing mean_dev fails closed", all(math.isnan(regime_slack("THDN64", m)[0]) and not regime_slack("THDN64", m)[1] for m in ([nan, 0.005], [0.005, nan], [None, 0.005], []))),
                     ("regime_slack, eight phases: all exactly 1e-2 is IN", regime_slack("THDN64", [1e-2] * 8) == (REGIME_SLACK_DB["THDN64"], True)),
                     ("regime_slack, eight phases: ONE phase one ulp above 1e-2 makes the cell OUT, at any position", all(regime_slack("FLOOR", [nextup if i == j else 0.005 for i in range(8)]) == (0.0, False) for j in range(8))),
                     ("regime_slack, eight phases: one phase far above (0.02) with seven at 1e-4 is OUT", regime_slack("LINE", [1e-4] * 7 + [0.02]) == (0.0, False) and regime_slack("LINE", [0.02] + [1e-4] * 7) == (0.0, False)),
                     ("regime_slack, eight phases: all inside (the largest 0.0099) is IN", regime_slack("LOW90", [0.001, 0.002, 0.003, 0.004, 0.005, 0.006, 0.007, 0.0099]) == (REGIME_SLACK_DB["LOW90"], True)),
                     ("regime_slack, eight phases: a NaN at the last position fails closed even when the rest are IN", math.isnan(regime_slack("THDN64", [0.005] * 7 + [nan])[0])),
                     ("regime_slack: the ruled figures (a)", [REGIME_SLACK_DB[k] for k in ("THDN64", "LINE", "FLOOR", "LOW90")] == [2.028e-4, 2.488e-4, 1.640e-4, 1.027e-4]),
                     ("regime_slack: THDN24 has no regime slack", "THDN24" not in REGIME_SLACK_DB)):
        if not ok:
            bad.append(f"paired.regime_slack {name}: failed")
    def eight(e_pairs, floor_ys, slack, regime=None, nan_floor_at=None):
        """THDN64 / LINE / FLOOR / LOW90 over the EIGHT phases: phase p has IDEAL 0, the yardstick's d_p = 1 + floor_ys[p] * (k % 2) (floor_y_p exactly floor_ys[p]) and the Engine e_k = e_pairs[p][k % 2]; -> (class, (mean, s))"""
        eng, yard, idl = {}, {}, {}
        for p, (ph, _) in enumerate(PHASES):
            d = 1.0 + floor_ys[p] * k2
            if nan_floor_at == p:
                d = d.copy()
                d[0] = float("nan")
            yard[ph], idl[ph] = d, np.zeros(n)
            eng[ph] = d + np.array([e_pairs[p][k % 2] for k in range(n)])
        cls, per = classify(eng, yard, idl, slack=slack)
        return cls, per["pooled"]
    p8 = len(PHASES)
    half_pair = [(0.25, 0.75)] * p8                       # mean 0.5, range 0.5 at every phase
    fy_cap = lambda at, hi, lo: [hi if i == at else lo for i in range(p8)]
    zero_pair = [(0.0, 0.0)] * p8
    eight_cases = [("pooled8: PHASES has 8 entries, A and B are the old pair bit for bit", p8 == 8 and PHASES[0] == ("A", 0.0) and PHASES[1] == ("B", 2.399963229728653) and THDN24_PHASES == ["A", "B"], True),
                   ("pooled8: the cap is the LARGEST floor_y (0.5 at phase D, 0.25 elsewhere): s 0.5, mean 0.5 is a tie", eight(half_pair, fy_cap(3, 0.5, 0.25), 0.0)[0], "TIE"),
                   ("pooled8: the same largest floor_y at phase A (position-free)", eight(half_pair, fy_cap(0, 0.5, 0.25), 0.0)[0], "TIE"),
                   ("pooled8: the same largest floor_y at phase H (position-free)", eight(half_pair, fy_cap(7, 0.5, 0.25), 0.0)[0], "TIE"),
                   ("pooled8: every floor_y 0.25 caps s at 0.25: mean 0.5 is worse", eight(half_pair, [0.25] * p8, 0.0)[0], "SHAPE"),
                   ("pooled8: s is cap + A after the cap (0.25 + 0.25 = 0.5): mean 0.5 is a tie", eight(half_pair, [0.25] * p8, 0.25)[0], "TIE"),
                   ("pooled8: a NaN floor_y at phase A fails closed", eight(zero_pair, [0.5] * p8, 0.0, nan_floor_at=0)[0], "SHAPE"),
                   ("pooled8: a NaN floor_y at phase F (a middle position) fails closed", eight(zero_pair, [0.5] * p8, 0.0, nan_floor_at=5)[0], "SHAPE"),
                   ("pooled8: a NaN floor_y at phase H (the LAST position, after a larger finite one) fails closed", eight(zero_pair, fy_cap(2, 0.75, 0.25), 0.0, nan_floor_at=7)[0], "SHAPE"),
                   ("pooled8: the NaN-explicit cap, three positions", all(math.isnan(pooled_floor_y(v)) for v in ([float("nan"), 1.0], [1.0, float("nan"), 2.0], [2.0, 1.0, float("nan")], [])), True),
                   ("pooled8: one phase worse ALONE (e +1 at phase C, 0 elsewhere): mean 0.125 <= s 0.125 (A) is a tie, the named loss", eight([(1.0, 1.0) if i == 2 else (0.0, 0.0) for i in range(p8)], [0.0] * p8, 0.125)[0], "TIE"),
                   ("pooled8: the same lone phase beyond by one ulp-scale step (e +1.125 at phase C): mean 0.140625 > 0.125 is worse", eight([(1.125, 1.125) if i == 2 else (0.0, 0.0) for i in range(p8)], [0.0] * p8, 0.125)[0], "SHAPE"),
                   ("pooled8: all eight beyond -s (e -1, s 0.25): closer", eight([(-1.0, -1.0)] * p8, [0.0] * p8, 0.25)[0], "CLOSER"),
                   ("pooled8: mean exactly -s is a tie, not closer (e -0.25, s 0.25)", eight([(-0.25, -0.25)] * p8, [0.0] * p8, 0.25)[0], "TIE")]
    for name, got, want in eight_cases:
        if got != want:
            bad.append(f"paired.classify {name}: got {got}, the C++ rule says {want}")
    # the mean is ONE plain sequential sum over the flat phase-major order, / 256: 1.0 then 255 x 2^-53 (each addition rounds back to 1.0, ties-to-even) sums to exactly 1.0 -> mean 2^-8; a pairwise sum would give 1 + 255 2^-53
    flat_eng = {ph: np.full(n, 2.0 ** -53) for ph, _ in PHASES}
    flat_eng["A"] = flat_eng["A"].copy()
    flat_eng["A"][0] = 1.0
    zeros8 = {ph: np.zeros(n) for ph, _ in PHASES}
    if pooled_stats(flat_eng, zeros8, zeros8, slack=1.0)[0] != 2.0 ** -8:
        bad.append("paired.pooled_stats: the mean is not ONE plain sequential sum over the flat phase-major order (1.0 then 255 x 2^-53 must sum to exactly 1.0, mean 2^-8)")
    # the band's hand figures (against exact scalings): b = z_eff C sqrt((pE + pY)/K) + r. N 32768, beta 0.831: N4 = 7490 (K N4 = 239680), so the switch lies at a p-bar sum of 30/239680 = 1.25e-4
    r = THDN24_R
    zc = THDN24_ZCHEB
    b0 = thdn24_band(32768, 0.831, 0.0, 0.0)
    b1, b4 = thdn24_band(32768, 0.831, 2.0 ** -9, 2.0 ** -9), thdn24_band(32768, 0.831, 2.0 ** -7, 2.0 ** -7)          # sums 2^-8, 2^-6: both ABOVE the switch (Gaussian z)
    c_hand = (thdn24_band(32768, 0.831, 0.5 * SEGMENTS, 0.5 * SEGMENTS) - r) / THDN24_Z                                  # sqrt((pE + pY)/K) = 1: z C
    lo_sum = 2.0 ** -14                                                                                                  # 6.1e-5 < 1.25e-4: BELOW the switch (Chebyshev z)
    b_lo = thdn24_band(32768, 0.831, lo_sum / 2, lo_sum / 2)
    b_hi = thdn24_band(32768, 0.831, 2.0 ** -12, 2.0 ** -12)                                                             # sum 2^-11 = 4.9e-4 > 1.25e-4: ABOVE
    sc = float(2 ** (DITHER_BITS - 1) - 1)
    half = np.full(SEGMENTS * 64, 0.5 / sc)

    def near(a, b, rel=1e-12):
        return abs(a - b) <= rel * abs(b)
    for name, ok in (("THDN24 pbar of a constant half-LSB residual is 0.5 (and 0 for none)", pbar_of(half, np.zeros(SEGMENTS * 64), 64) == 0.5 and pbar_of(half, half, 64) == 0.0),
                     ("THDN24 numerator bins of 8000 Hz at N 8192, edge 3628.1179138321995 are 3662, beta 0.89404296875", thdn_band_bins(8000, 8192, 1000.0, 3628.1179138321995) == 3662 and 2.0 * 3662 / 8192 == 0.89404296875),
                     ("THDN24 Kaiser(30) window sums at N 32768 (sum w^2 5313.3159613784, sum w^4 3768.98971356)", abs(window_sums(32768)[0] - 5313.3159613784) < 1e-6 and abs(window_sums(32768)[1] - 3768.98971356) < 1e-6),
                     ("THDN24 band(pbar 0, 0) == r (the reader resolution)", b0 == r),
                     ("THDN24 band: 4 x the p-bar sum is 2 x (b - r), above the switch", near(b4 - r, 2.0 * (b1 - r)) and b1 > r),
                     ("THDN24 band symmetric in E, Y", thdn24_band(8192, 0.65, 2.0 ** -9, 2.0 ** -7) == thdn24_band(8192, 0.65, 2.0 ** -7, 2.0 ** -9)),
                     ("THDN24 C(32768, 0.831) within 1e-3 of the derivation's 0.1873 dB", abs(c_hand - 0.1873) < 1e-3 * 0.1873),
                     ("THDN24 z_cheb = 1/sqrt(erfc(z/sqrt 2)), about 27.4", near(zc, 1.0 / math.sqrt(math.erfc(THDN24_Z / math.sqrt(2.0)))) and 27.3 < zc < 27.5),
                     ("THDN24 switch: p-bar sum 2^-14 (K N4 sum 14.6 < 30) uses z_cheb", thdn24_z(32768, lo_sum / 2, lo_sum / 2) == zc and near(b_lo - r, zc * c_hand * math.sqrt(lo_sum / SEGMENTS))),
                     ("THDN24 switch: p-bar sum 2^-11 (K N4 sum 117 >= 30) uses z", thdn24_z(32768, 2.0 ** -12, 2.0 ** -12) == THDN24_Z and near(b_hi - r, THDN24_Z * c_hand * math.sqrt(2.0 ** -11 / SEGMENTS))),
                     ("THDN24 band NaN p-bar is NaN", math.isnan(thdn24_band(32768, 0.831, float("nan"), 0.0)))):
        if not ok:
            bad.append(f"paired.thdn24_band {name}: failed")
    return bad


def _nan(v):
    return float("nan") if v is None else float(v)


def diagnose(paths, rec, pairs, workers, eng_dir, modes):
    ok = run_jobs(paths, pairs, modes, workers, eng_dir)
    rows = {(r["src"], r["tgt"]): r for r in rec["pairs"]}
    table, summary = [], {}
    for (S, R) in pairs:
        r = rows[(S, R)]
        for m in modes:
            edoc = {ph: load_job_doc(eng_dir, S, R, m, ph) for ph, _ in PHASES}
            eng = {ph: edoc[ph]["cells"] for ph, _ in PHASES}
            inadmissible = [ph for ph, _ in PHASES if not edoc[ph]["fit"]["ok"]]
            for y in STRICT_PEERS[m]:
                if y in r["unavailable"] or y in r["signal_absent"]:
                    table.append({"src": S, "tgt": R, "mode": m, "yard": y, "cell": "*", "class": "UNAVAILABLE"})
                    summary.setdefault(f"{m}/{y}/*", {}).setdefault("UNAVAILABLE", 0)
                    summary[f"{m}/{y}/*"]["UNAVAILABLE"] += 1
                    continue
                for c in CELLS:
                    band = None
                    if c == "THDN24":       # the signed difference against the derived band, per phase (the C++ JudgeSignal's); a missing p-bar is NaN: it fails closed
                        N, beta = C.seg_n(R), thdn24_beta(S, R)
                        band = {ph: thdn24_band(N, beta, _nan(edoc[ph].get("pbar")), _nan(r["pbar"][y][ph])) for ph in THDN24_PHASES}      # judged on A and B only
                    slack = 0.0 if c == "THDN24" else regime_slack(c, [r["mean_dev"][y][ph][c] for ph in eng])[0]      # the four others: the regime's A over ALL the phases (0 outside, NaN fails closed)
                    cls, per = classify({ph: eng[ph][c] for ph in eng}, {ph: r["yard"][y][ph][c] for ph in eng}, {ph: r["ideal"][y][ph][c] for ph in eng}, {ph: edoc[ph]["ideal"][c] for ph in eng}, band=band, slack=slack)
                    if inadmissible:                                   # an Engine whose output disagrees with its own gain (or drifts in phase) has no admissible IDEAL: the cell FAILS
                        cls = "SHAPE"
                    table.append({"src": S, "tgt": R, "mode": m, "yard": y, "cell": c, "class": cls,
                                  "mean_e": {ph: per[ph][0] for ph in per}, "floor_e": {ph: per[ph][1] for ph in per}})
                    summary.setdefault(f"{m}/{y}/{c}", {}).setdefault(cls, 0)
                    summary[f"{m}/{y}/{c}"][cls] += 1
    return table, summary, ok


# ---------------------------------------------------------------- the driver-parity positive control
def parity(paths, pairs):
    """native VHQ_LIN (soxr_probe) against python-soxr VHQ float64 (Chain.run_peer) on the same exact float64 stream: a 1 kHz sine and seeded
    full-band noise, 2 seg_n + 4096 output frames each; -> rows {src, tgt, stimulus, n, len_native, len_python, max_abs_dev}"""
    from soxr_driver import StrictChain
    ch = StrictChain(paths)
    rng = np.random.default_rng(20261106)
    rows = []
    for (S, R) in pairs:
        n_out = 2 * C.seg_n(R) + 4096
        n_in = int(math.ceil(n_out * S / R)) + 4096
        for stim, x in (("sine1k", C.sine(1000.0, 0.5, n_in, S)), ("noise", 0.25 * (2.0 * rng.random(n_in) - 1.0))):
            a = ch.run("VHQ_LIN", x, S, R)
            b = C.Chain.run_peer(x, S, R, "VHQ", "float64")
            n = min(a.size, b.size)
            row = {"src": S, "tgt": R, "stimulus": stim, "n": int(n), "len_native": int(a.size), "len_python": int(b.size),
                   "max_abs_dev": float(np.abs(a[:n] - b[:n]).max())}
            if stim == "noise":      # the configurations are DISTINCT: neither knob is a no-op (deviation from native VHQ_LIN)
                for nm in ("VHQ_MP", "VHQ_P33"):
                    c = ch.run(nm, x, S, R)
                    m = min(a.size, c.size)
                    row["dev_" + nm] = float(np.abs(a[:m] - c[:m]).max())
            rows.append(row)
    return rows


def reader_parity(paths, pairs):
    """the reader-parity control: the native library (the gtest's reader source) against the pure-numpy twin, on IDEAL for each pair and phase: the sine stream (all samples) and the spectrum of segments
    0, 15 and 31 (every bin) must be BIT-IDENTICAL; the five cells read from both must then be equal. -> 0 if identical"""
    import ctypes
    if not SR.use_native(paths):
        print("[reader-parity] the native library is not built (paired.py build)")
        return 2
    worst, bad = 0.0, 0
    for (S, R) in pairs:
        g = geometry(S, R)
        N = g["seg_n"]
        for pi, (ph_id, ph) in enumerate(PHASES):
            a = SR.det_sine_native(1000.0, TONE_A, g["out_frames"], R, ph)
            b = SR.det_sine_py(1000.0, TONE_A, g["out_frames"], R, ph)
            if not np.array_equal(a, b):
                bad += 1
                print(f"[reader-parity] SINE DIFFERS {S}->{R} phase {ph_id}: max |d| {np.abs(a - b).max():.3e}")
            for k in (0, SEGMENTS // 2 - 1, SEGMENTS - 1):
                seg = a[g["lead"] + k * N: g["lead"] + (k + 1) * N]
                pn, pp = SR.spectrum_native(seg), SR.spectrum_py(seg)
                if not np.array_equal(pn, pp):
                    bad += 1
                    print(f"[reader-parity] SPECTRUM DIFFERS {S}->{R} phase {ph_id} segment {k}: max |d| {np.abs(pn - pp).max():.3e}")
                fa = pair_cell(S, R)["audio_edge_hz"]
                dn = thdn_of(pn, R, N, 1000.0, fa)
                dp_ = thdn_of(pp, R, N, 1000.0, fa)
                worst = max(worst, abs(dn[0] - dp_[0]), abs(dn[1] - dp_[1]), abs(line_of(pn, R, N, 1000.0) - line_of(pp, R, N, 1000.0)))
        print(f"[reader-parity] {S}->{R}: ok so far (bad {bad})", flush=True)
    bad += own_phase_parity(paths, pairs)
    print(f"[reader-parity] {len(pairs)} pairs: {bad} bit differences; max cell deviation {worst:.3e} dB")
    return 0 if bad == 0 else 1


def own_phase_parity(paths, pairs):
    """the reader-parity: the native twin (the gtest's reader source) against the numpy twin, BIT FOR BIT, for the basis (both tones, both phases, a lead offset), the own-phase sine, the quadrature fit, the tone
    gain of a seeded synthetic impulse response, the window rule and the support self-check. -> the count of differences"""
    import ctypes
    bad = 0
    L = SR._NATIVE
    dp = ctypes.POINTER(ctypes.c_double)
    for (S, R) in pairs:
        N = C.seg_n(R)
        lead = LEAD_SEGMENTS * N
        for (ph_id, ph) in PHASES:
            for key, f, A in TONES:
                n = 4096
                sn, cn = SR.det_basis_native(f, n, R, ph, lead)
                sp, cp = SR.det_basis_py(f, n, R, ph, lead)
                if not (np.array_equal(sn, sp) and np.array_equal(cn, cp)):
                    bad += 1
                    print(f"[reader-parity] BASIS DIFFERS {S}->{R} {key} phase {ph_id}")
                a, b = 0.37 * A, -0.21 * A
                out = np.empty(n, dtype=np.float64)
                L.sr_sine_ab(float(f), float(a), float(b), int(lead), int(n), float(R), float(ph), out.ctypes.data_as(dp))
                if not np.array_equal(out, a * sp + b * cp):
                    bad += 1
                    print(f"[reader-parity] SINE_AB DIFFERS {S}->{R} {key} phase {ph_id}")
                y = out + 1e-6 * sp[::-1]
                ab = np.empty(2, dtype=np.float64)
                L.sr_fit(np.ascontiguousarray(y).ctypes.data_as(dp), np.ascontiguousarray(sp).ctypes.data_as(dp), np.ascontiguousarray(cp).ctypes.data_as(dp), int(n), ab.ctypes.data_as(dp))
                if tuple(ab) != tuple(SR.fit_quad(y, sp, cp)):
                    bad += 1
                    print(f"[reader-parity] FIT DIFFERS {S}->{R} {key} phase {ph_id}")
        if L.sr_window(S, R) != SR.ph_window_frames(S, R):
            bad += 1
            print(f"[reader-parity] WINDOW DIFFERS {S}->{R}: native {L.sr_window(S, R)} numpy {SR.ph_window_frames(S, R)}")
    rng = np.random.default_rng(20261107)
    for (S, R) in (pairs[:3] if pairs else []):
        h = rng.standard_normal(5000) * np.exp(-np.arange(5000) / 800.0)
        p_imp = 12345
        for key, f, A in TONES:
            g = np.empty(2, dtype=np.float64)
            L.sr_gain(np.ascontiguousarray(h).ctypes.data_as(dp), int(h.size), int(S), int(R), float(f), int(p_imp), g.ctypes.data_as(dp))
            if tuple(g) != tuple(SR.tone_gain_py(h, S, R, f, p_imp)):
                bad += 1
                print(f"[reader-parity] GAIN DIFFERS {S}->{R} {key}")
    for name, h in (("centred", np.pad(np.ones(100), (400, 500))), ("edge", np.pad(np.ones(100), (10, 890))), ("zeros", np.zeros(1000)), ("late", np.pad(np.ones(10), (980, 10)))):
        if bool(L.sr_adequate(np.ascontiguousarray(h).ctypes.data_as(dp), int(h.size))) != SR.support_adequate(h):
            bad += 1
            print(f"[reader-parity] ADEQUACY DIFFERS on {name}")
    print(f"[reader-parity] own-phase / window reader: {bad} differences")
    return bad


def _pairs_arg(a):
    if a.pairs:
        return [tuple(int(v) for v in item.split(":")) for item in a.pairs.split(",")], "pairs"
    if a.subset:
        return subset_pairs(), "subset"
    return list(PAIRS), "full"


def main(argv=None):
    ap = argparse.ArgumentParser(prog="paired.py", description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("command", choices=["build", "measure", "filter", "record", "diagnose", "parity", "reader-parity", "snapshot"])
    ap.add_argument("--subset", action="store_true", help="config.ITERATION_SUBSET (24 pairs)")
    ap.add_argument("--pairs", default=None, help='"44100:48000,96000:44100"')
    ap.add_argument("--workers", type=int, default=4)
    ap.add_argument("--modes", default="E0,E1,E2,E3", help="diagnose: the Engine modes read live")
    ap.add_argument("--repo-root", default=None)
    ap.add_argument("--work-dir", default=None)
    ap.add_argument("--cxx", default=None)
    ap.add_argument("--fresh", action="store_true", help="measure / diagnose: wipe the cached jobs first")
    a = ap.parse_args(argv)
    paths = Paths(a.repo_root, a.work_dir)
    paths.ensure_work()
    out_dir, eng_dir = os.path.join(paths.work_dir, "out_paired"), os.path.join(paths.work_dir, "out_paired_eng")
    pairs, scope = _pairs_arg(a)
    if a.command == "snapshot":
        from strict_cost import pinned_cost_snapshot
        doc, pin = pinned_cost_snapshot(paths)
        print(json.dumps({**pin, "pairs": len(doc["pairs"]), "ruler": doc.get("ruler"), "runs": doc.get("runs")}, indent=1))
        return 0
    from soxr_driver import build_soxr_probe, check_table
    if a.command == "build":
        SR.build_native(paths, a.cxx)
        build_soxr_probe(paths, a.cxx)
        print(json.dumps(check_table(paths), indent=1))
        return 0
    if a.command == "reader-parity":
        return reader_parity(paths, pairs)
    SR.use_native(paths)
    if a.fresh:
        import shutil
        shutil.rmtree(out_dir if a.command == "measure" else eng_dir, ignore_errors=True)
    if a.command == "measure":
        return 0 if run_jobs(paths, pairs, YARDSTICKS, a.workers, out_dir) else 1
    if a.command == "filter":
        from paired_filter import run_filter_jobs
        return 0 if run_filter_jobs(paths, pairs, YARDSTICKS, a.workers, out_dir + "_filter") else 1
    if a.command == "record":
        rec = build_record(paths, pairs, out_dir, scope)
        from strict_emit import record_path, canonical
        with open(record_path(paths), "w", encoding="utf8", newline="\n") as fh:
            fh.write(canonical(rec))
        print(f"[paired] {record_path(paths)}: {len(rec['pairs'])} pairs, scope {scope}")
        return 0
    if a.command == "diagnose":
        rec = build_record(paths, pairs, out_dir, scope)
        table, summary, ok = diagnose(paths, rec, pairs, a.workers, eng_dir, a.modes.split(","))
        with open(os.path.join(paths.work_dir, "paired_diag.json"), "w") as fh:
            json.dump({"table": table, "summary": summary}, fh)
        for k in sorted(summary):
            print(k, summary[k])
        for t in table:
            if t["class"] == "SHAPE":
                print("SHAPE", t["src"], t["tgt"], t["mode"], t["yard"], t["cell"], {p: round(v, 5) for p, v in t["mean_e"].items()},
                      {p: round(v, 5) for p, v in t["floor_e"].items()})
        return 0 if ok else 1
    if a.command == "parity":
        rows = parity(paths, pairs)
        for r in rows:
            print(r)
        from paired_filter import parity_vs_python
        fd = out_dir + "_filter"
        if all(os.path.exists(os.path.join(fd, f"filter_{S}_{R}_VHQ_LIN.json")) for S, R in pairs):
            for m, (d, at) in parity_vs_python(paths, fd, pairs).items():
                print(f"[parity] filter cell {m}: max |native VHQ_LIN - python-soxr VHQ| = {d:.3e} at {at}")
        print(f"[parity] {len(rows)} streams over {len(pairs)} pairs: max |native - python-soxr| = {max(r['max_abs_dev'] for r in rows):.3e}; "
              f"length mismatches {sum(r['len_native'] != r['len_python'] for r in rows)}")
        return 0
    return 2


if __name__ == "__main__":
    sys.exit(main())
