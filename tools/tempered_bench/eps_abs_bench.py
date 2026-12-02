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

"""The divider's ABSOLUTE rate term, candidates.

    python -I -X utf8 tools/tempered_bench/eps_abs_bench.py            # per-sinusoid figures (seconds)
    python -I -X utf8 tools/tempered_bench/eps_abs_bench.py --l1       # + whole-signal L1-of-difference figures (about a minute)
    python -I -X utf8 tools/tempered_bench/eps_abs_bench.py --table    # D(file rate, corner): every family pair, writes the fixture (about 3 minutes)

`eps_a_bench.py` benches the RELATIVE rate term eps_A on content near the source band. Out of band the relative spread is far
larger (peak-A spread between 8 kHz and 768 kHz of 2.7 %, 6.0 % and 17 % for tones at 2x, 3x, 5x the band's top edge at
corner 100) on content that sits 40-80 dB down. This script measures candidate ABSOLUTE terms, in units of the file's true peak.

The front at rate r is two linear time-invariant filters of the input, I_r = AP_I(band_r(x)), Q_r = AP_Q(band_r(x)), and
A_r = ||(I_r, Q_r)||_2, so for the same continuous input sampled at two rates  |A_r1 - A_r2| <= ||(I_r1 - I_r2, Q_r1 - Q_r2)||_2.

(1) PER-SINUSOID (default). For a unit sine at f (steady state), over every pair of family rates 8 k ... 768 k and every f below
    the lower Nyquist (the file holds nothing above its own, nor the stage's resampler above its own):
      dA_sup     sup_f |peakA_r1(f) - peakA_r2(f)|, peakA the unit sine's peak of A, analytic from H_I, H_Q (the sine sweep)
      excess     sup_f max(0, |dA| - EPS_A * min(peakA_r1, peakA_r2))   the part the relative term eps_A does not cover
      D_sup      sup_f sqrt(|dH_I|^2 + |dH_Q|^2)   the linear route's figure (looser in band: it does not see that a quadrature
                 error ROTATES (I, Q) without changing A)
    A per-sinusoid figure is NOT a proof for an arbitrary signal: a superposition's peak is bounded by the L1 norm of the
    difference's continuous-time impulse response, which is >= sup_f |dH|, equal only for one sinusoid.

(2) WHOLE-SIGNAL (--l1). For an input band-limited to B = the lower Nyquist, I_r(t) = (h_r * sinc_B)(.) applied to x, so
    |dI| <= ||g_I1 - g_I2||_L1 * peak(x) with g_r the band-limited continuous-time impulse response (the sample sequence h_r
    sinc-interpolated by an FFT brick wall at B, sampled on a common fine grid, L1 = sum |.| / grid rate), and likewise for Q;
    then |dA| <= sqrt(L1_I^2 + L1_Q^2) * peak(x). Rigorous for band-limited x with peak(x) = the true peak, in band AND out of
    band (so it REPLACES eps_A * P_A rather than adding to it); it does not cover the inter-sample part of P_A (the scan peak
    is a sample peak of A at the file's rate), which is eps_A's bench. Pairs with the 8 kHz end only (the warp of the pair's
    622 Hz break is largest there; the figure falls about with (f/fs)^2) and a common fine grid that exists (an integer multiple of
    both rates).
"""
import json
import math
import os
import sys
from multiprocessing import Pool

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import phase_halver as ph  # noqa: E402
from allpass_pair import FA, FB  # noqa: E402

RATES = (8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
         705600, 768000)
CORNERS = (50.0, 63.0, 80.0, 100.0)


def front_response(corner, fs, freqs):
    """(H_I, H_Q) of the composite fronts at fs, on the frequencies below fs/2 (complex arrays)."""
    src = ph.src_sos(corner, fs)
    out = []
    for fbs in (FA, FB):
        b, a = ph.ap_ba(fbs, fs)
        sos = np.vstack([src, signal.tf2sos(b, a)])
        _, h = signal.sosfreqz(sos, worN=freqs, fs=fs)
        out.append(h)
    return out


def peak_a(hi, hq):
    """Peak over time of sqrt(I^2 + Q^2) for a unit sine: I = |hi| cos(t), Q = |hq| cos(t - d), d the phase difference."""
    a2, b2 = np.abs(hi) ** 2, np.abs(hq) ** 2
    cos2d = np.cos(2.0 * (np.angle(hq) - np.angle(hi)))
    return np.sqrt(0.5 * (a2 + b2) + 0.5 * np.sqrt(a2 * a2 + b2 * b2 + 2.0 * a2 * b2 * cos2d))


def impulse_response(corner, fs, fbs, seconds):
    imp = np.zeros(int(fs * seconds))
    imp[0] = 1.0
    return ph.ap_run(signal.sosfilt(ph.src_sos(corner, fs), imp), fbs, fs)


def band_limited(h, fs, fine, bandwidth):
    """The sample sequence h at fs as the continuous function sum h[k] sinc_B(t - k/fs), sampled at `fine` (a multiple of fs and
    of the length's grid): an FFT brick wall at `bandwidth`. Its L1 norm is sum(|.|) / fine."""
    n = h.size * fine // fs
    spectrum = np.fft.rfft(h)
    keep = int((np.fft.rfftfreq(h.size, 1.0 / fs) <= bandwidth).sum())
    g = np.zeros(n // 2 + 1, complex)
    g[:keep] = spectrum[:keep] * fine
    return np.fft.irfft(g, n)


def l1_mode(partners=(12000, 16000, 24000, 32000, 44100, 48000, 96000, 768000), seconds=6.0):
    print("== whole-signal L1 of the response difference, 8 kHz against each partner (band-limited at 3996 Hz) ==")
    worst = 0.0
    for corner in CORNERS:
        row = []
        for fs2 in partners:
            fine = int(np.lcm(8000, fs2))
            if fine * seconds > 4.5e7:
                continue
            l1 = []
            for fbs in (FA, FB):
                g1 = band_limited(impulse_response(corner, 8000, fbs, seconds), 8000, fine, 3996.0)
                g2 = band_limited(impulse_response(corner, fs2, fbs, seconds), fs2, fine, 3996.0)
                l1.append(float(np.abs(g1 - g2).sum()) / fine)
            row.append((math.hypot(l1[0], l1[1]), fs2, l1))
        w = max(row)
        worst = max(worst, w[0])
        print("corner %3d: worst sqrt(L1_I^2 + L1_Q^2) = %.5f vs %d Hz (L1_I %.5f, L1_Q %.5f); per partner %s" % (
            corner, w[0], w[1], w[2][0], w[2][1], " ".join("%d:%.4f" % (p, v) for v, p, _ in row)))
    print("worst over corners: %.5f of the input's true peak" % worst)


# ---- --table: D(file rate, session rate, corner) for TemperedConstants.rateTransferL1 -------------
#
# For a file at rate F and a stage at rate S (every family rate, higher AND lower: the chain can resample down), the two
# composite fronts (source band, then each all-pass branch) have impulse responses h_F, h_S. For a file band-limited to the
# lower Nyquist, |A_S - A_F| <= D * peak(x) with D = sqrt(L1_I^2 + L1_Q^2), L1_X = || g_X,F - g_X,S ||_1 of the band-limited
# continuous-time responses g = (fs * the FFT-sinc interpolation of h at fs) on a common fine grid. EVERY pair is computed
# directly: the grid need not be an integer multiple of both rates, because both sequences cover the SAME duration
# T = 3 s (F*T and S*T integers) and an FFT interpolation onto M = T*G points gives grid rate G = M/T for either (a
# brick wall at the lower Nyquist, G = GRID_FACTOR * F, i.e. 8x the bandwidth). No pair is skipped or bounded from neighbours.
TABLE_SECONDS = 3.0
GRID_FACTOR = 4          # grid = 4 x the lower rate = 8 x the lower Nyquist
TABLE_ROUND = 1.0e4      # each figure is rounded UP at the 4th decimal


def _g(corner, fs, fbs, t_s, grid, band_hz):
    """Continuous-time response (fs * band-limited interpolation) of the front (source band, branch) on `grid` Hz."""
    n = int(round(fs * t_s))
    imp = np.zeros(n)
    imp[0] = 1.0
    h = ph.ap_run(signal.sosfilt(ph.src_sos(corner, fs), imp), fbs, fs)
    tail = float(np.abs(h[int(0.8 * n):]).sum())        # truncation indicator: l1 of the last fifth of the response
    spectrum = np.fft.rfft(h)
    keep = int((np.fft.rfftfreq(n, 1.0 / fs) <= band_hz).sum())
    m = int(round(t_s * grid))
    spec = np.zeros(m // 2 + 1, complex)
    spec[:keep] = spectrum[:keep] * (m / n)
    return np.fft.irfft(spec, m) * fs, tail


def _pair(args):
    corner, lo, hi, factor = args
    grid = factor * lo
    band = 0.5 * lo * 0.9995
    l1 = []
    tail = 0.0
    for fbs in (FA, FB):
        g_lo, t1 = _g(corner, lo, fbs, TABLE_SECONDS, grid, band)
        g_hi, t2 = _g(corner, hi, fbs, TABLE_SECONDS, grid, band)
        l1.append(float(np.abs(g_lo - g_hi).sum()) / grid)
        tail = max(tail, t1, t2)
    return corner, lo, hi, math.hypot(l1[0], l1[1]), l1[0], l1[1], tail


def table_mode():
    import time
    t0 = time.time()
    tasks = [(c, r1, r2, GRID_FACTOR) for c in CORNERS for i, r1 in enumerate(RATES) for r2 in RATES[i + 1:]]
    tasks.sort(key=lambda t: -t[2])      # big grids first, for load balance
    workers = int(sys.argv[sys.argv.index("--workers") + 1]) if "--workers" in sys.argv else 8
    with Pool(workers) as pool:
        out = pool.map(_pair, tasks, chunksize=1)
    # convergence: the same pairs on a grid twice as fine, for a spread of pairs
    probe = [(c, lo, hi, 2 * GRID_FACTOR) for (c, lo, hi) in ((100.0, 8000, 768000), (100.0, 11025, 705600), (50.0, 16000, 768000),
                                                              (63.0, 44100, 705600), (80.0, 8000, 48000), (100.0, 44100, 48000))]
    with Pool(min(workers, len(probe))) as pool:
        fine = pool.map(_pair, probe, chunksize=1)
    pair = {(c, lo, hi): d for c, lo, hi, d, _, _, _ in out}
    worst_conv = 0.0
    for (c, lo, hi, d, _, _, _) in fine:
        d0 = pair[(c, lo, hi)]
        worst_conv = max(worst_conv, abs(d - d0) / d0)
        print("grid check corner %3d %6d vs %6d: D %.6f at 4x, %.6f at 8x (%.3f %%)" % (c, lo, hi, d0, d, 100 * abs(d - d0) / d0))
    tail = max(t for *_, t in out)
    # D(file rate, session rate, corner): the pair figure is symmetric, same-rate pairs are exactly 0, every other entry is
    # rounded UP at the 4th decimal (so a non-zero figure never pins 0.0000).
    table = {}
    for c in CORNERS:
        grid_c = {}
        for f in RATES:
            row = {}
            for r in RATES:
                row[str(r)] = 0.0 if f == r else math.ceil(pair[(c, min(f, r), max(f, r))] * TABLE_ROUND) / TABLE_ROUND
            grid_c[str(f)] = row
        table[str(int(c))] = grid_c
    print("pairs computed directly: %d (every family pair x %d corners; none skipped, none bounded from neighbours)" % (len(out), len(CORNERS)))
    print("truncation: largest l1 of a response's last fifth (2.4-3 s) = %.3e" % tail)
    print("grid convergence: worst relative change doubling the grid = %.4f" % worst_conv)
    print("file rate: min / max over the session rates (other than its own), per corner")
    for f in RATES:
        cells = []
        for c in CORNERS:
            vals = [table[str(int(c))][str(f)][str(r)] for r in RATES if r != f]
            cells.append("%.4f/%.4f" % (min(vals), max(vals)))
        print("%7d " % f + "  ".join(cells))
    for c in CORNERS:
        worst = max(((pair[(c, min(r, s), max(r, s))], r, s) for r in RATES for s in RATES if r < s))
        print("corner %3d worst pair %.5f (%d vs %d)" % ((c,) + worst))
    path = os.path.join(HERE, "..", "..", "app", "src", "test", "resources", "tempered", "eps_abs_l1.json")
    with open(path, "w", encoding="utf-8", newline="\n") as f:
        json.dump({"table": table}, f, indent=1)
        f.write("\n")
    print("wrote %s; %.0f s wall" % (os.path.normpath(path), time.time() - t0))


def main():
    if "--table" in sys.argv:
        table_mode()
        return
    n_grid = 60000
    if "--grid" in sys.argv:
        n_grid = int(sys.argv[sys.argv.index("--grid") + 1])
    eps_a = ph.EPSILON_A
    nyq_top = RATES[-1] / 2.0
    # log grid 1 Hz .. top Nyquist, plus a dense linear grid over the source band's neighbourhood (every 0.05 Hz, 20-1000 Hz)
    freqs = np.unique(np.concatenate([np.geomspace(1.0, nyq_top * 0.999, n_grid), np.arange(20.0, 1000.0, 0.05)]))
    print("eps_A = %.4f; %d frequencies, %d rates, corners %s" % (eps_a, freqs.size, len(RATES), CORNERS))
    worst_all = (0.0, 0.0, 0.0)
    for corner in CORNERS:
        resp = {}
        for fs in RATES:
            f = freqs[freqs < 0.5 * fs * 0.999]
            hi, hq = front_response(corner, fs, f)
            resp[fs] = (f, hi, hq, peak_a(hi, hq))
        d_sup = ex_sup = da_sup = 0.0
        at_d = at_ex = at_da = None
        for ia, r1 in enumerate(RATES):
            for r2 in RATES[ia + 1:]:
                f1, hi1, hq1, a1 = resp[r1]
                f2, hi2, hq2, a2 = resp[r2]
                m = f1.size  # r1 < r2 so f1 is a prefix of f2
                d = np.sqrt(np.abs(hi1 - hi2[:m]) ** 2 + np.abs(hq1 - hq2[:m]) ** 2)
                da = np.abs(a1 - a2[:m])
                ex = np.maximum(0.0, da - eps_a * np.minimum(a1, a2[:m]))
                k = int(np.argmax(d))
                if d[k] > d_sup:
                    d_sup, at_d = d[k], (float(f1[k]), r1, r2)
                k = int(np.argmax(da))
                if da[k] > da_sup:
                    da_sup, at_da = da[k], (float(f1[k]), r1, r2)
                k = int(np.argmax(ex))
                if ex[k] > ex_sup:
                    ex_sup, at_ex = ex[k], (float(f1[k]), r1, r2)
        print("corner %3d: dA_sup %.6f at %.2f Hz (%d vs %d) | excess %.6f at %.2f Hz (%d vs %d) | D_sup %.6f at %.2f Hz (%d vs %d)" % (
            (corner, da_sup) + at_da + (ex_sup,) + at_ex + (d_sup,) + at_d))
        worst_all = (max(worst_all[0], da_sup), max(worst_all[1], ex_sup), max(worst_all[2], d_sup))
    print("worst over corners: dA_sup %.6f   excess %.6f   D_sup %.6f" % worst_all)
    if "--l1" in sys.argv:
        l1_mode()


if __name__ == "__main__":
    main()
