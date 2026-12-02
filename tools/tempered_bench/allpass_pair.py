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

"""The all-pass quadrature pair of tier 2's phase-halving divider.

    python -I tools/tempered_bench/allpass_pair.py            # design, then verify at every family rate
    python -I tools/tempered_bench/allpass_pair.py --check    # verify the PINNED constants only (no search)

The divider needs the source band twice, a quarter-cycle apart: `I = AP_a(band)`, `Q = AP_b(band)`, each a cascade of
two first-order all-pass sections. The Engine's own design (nothing taken from a peer product): the analog phase of a
first-order all-pass with break frequency `fb` is `-2·atan(f/fb)`, so the pair's phase difference at `f` is

    D(f) = 2·[atan(f/fa1) + atan(f/fa2) - atan(f/fb1) - atan(f/fb2)]

and the design is the minimax of `|D(f) - 90 deg|` over the widest source band the stage ever feeds it,
`[2·f_T, 2·100·2^(-1/6)]` = 80 .. 178.2 Hz, so ONE pair serves every corner. The search is deterministic: the epigraph
form `min t  s.t.  |D(f_i) - 90 deg| <= t` on a fixed 600-point log grid, solved by SLSQP from a fixed analytic start
(four break frequencies on a geometric ladder across the band), no random seed anywhere. The digital sections at a
rate `fs` use the bilinear coefficient `a = (tan(pi·fb/fs) - 1)/(tan(pi·fb/fs) + 1)`
(`SubOctaveSynthesiser.allPassBiquad`); the pinned break frequencies are the rounded search result, and `--check`
re-measures the error of the PINNED values at every family rate through the digital response.

Output: the four break frequencies (branch I: `FA`, branch Q: `FB`) and the worst departure from 90 degrees over the band
at each family rate. The figures are pinned in `TemperedConstants.ALL_PASS_I_HZ` / `ALL_PASS_Q_HZ` and
`QUADRATURE_ERROR_*` and re-checked by `SubOctaveSynthesiserTest`.
"""
import math
import sys

import numpy as np
from scipy import optimize

F_T = 40.0
TOP = 2.0 ** (-1.0 / 6.0)
BAND_LO = 2.0 * F_T
BAND_HI = 2.0 * 100.0 * TOP  # 178.2 Hz: the widest source band, corner 100
RATES = (8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
         705600, 768000)

# The pinned result (rounded at the fourth decimal of a hertz); `--check` re-measures these.
FA = (22.8989, 181.3987)  # branch I
FB = (78.5804, 622.4911)  # branch Q


def analog_diff_deg(f, fa, fb):
    d = 2.0 * (np.arctan(f / fa[0]) + np.arctan(f / fa[1]) - np.arctan(f / fb[0]) - np.arctan(f / fb[1]))
    return np.degrees(d)


def design():
    grid = np.geomspace(BAND_LO, BAND_HI, 600)
    # Fixed analytic start: four break frequencies on a geometric ladder spanning a decade around the band's geometric
    # centre, alternating between the two branches (the classical interleaving of an all-pass Hilbert pair).
    centre = math.sqrt(BAND_LO * BAND_HI)
    ladder = [centre * 10.0 ** (e / 3.0) for e in (-1.0, -0.5, 0.5, 1.0)]  # 1/3 decade steps
    x0 = np.log([ladder[0], ladder[2], ladder[1], ladder[3]])  # fa1, fa2, fb1, fb2: interleaved a,b,a,b by rank

    def unpack(x):
        e = np.exp(x[:4])
        return (e[0], e[1]), (e[2], e[3])

    def residual(x):
        fa, fb = unpack(x)
        return analog_diff_deg(grid, fa, fb) - 90.0

    cons = [{"type": "ineq", "fun": lambda x: x[4] - residual(x)},
            {"type": "ineq", "fun": lambda x: x[4] + residual(x)}]
    start = np.concatenate([x0, [float(np.max(np.abs(residual(x0))))]])
    r = optimize.minimize(lambda x: x[4], start, method="SLSQP", constraints=cons,
                          options={"maxiter": 2000, "ftol": 1e-14})
    fa, fb = unpack(r.x)
    # Order each branch's two breaks ascending so the result is canonical whichever label SLSQP kept.
    return tuple(sorted(fa)), tuple(sorted(fb)), float(r.x[4])


def digital_ap(f, fb, fs):
    t = math.tan(math.pi * fb / fs)
    a = (t - 1.0) / (t + 1.0)
    z = np.exp(1j * 2.0 * np.pi * f / fs)
    return (a + 1.0 / z) / (1.0 + a / z)


def digital_diff_deg(f, fa, fb, fs):
    ha = digital_ap(f, fa[0], fs) * digital_ap(f, fa[1], fs)
    hb = digital_ap(f, fb[0], fs) * digital_ap(f, fb[1], fs)
    d = np.degrees(np.angle(ha / hb))  # branch I leads or lags branch Q by +-90
    return np.abs(d)


def worst_error_deg(fa, fb, fs, n=4000):
    f = np.geomspace(BAND_LO, BAND_HI, n)
    return float(np.max(np.abs(digital_diff_deg(f, fa, fb, fs) - 90.0)))


def main():
    check_only = "--check" in sys.argv
    if check_only:
        fa, fb = FA, FB
    else:
        fa, fb, t = design()
        print("search: branch I %s Hz, branch Q %s Hz, analog minimax error %.6f deg" % (
            tuple(round(float(v), 4) for v in fa), tuple(round(float(v), 4) for v in fb), t))
        fa = tuple(round(float(v), 4) for v in fa)
        fb = tuple(round(float(v), 4) for v in fb)
    print("pinned: FA = %r, FB = %r" % (fa, fb))
    worst = 0.0
    for fs in RATES:
        e = worst_error_deg(fa, fb, fs)
        worst = max(worst, e)
        print("  fs %7d: worst |departure from 90 deg| over %.1f .. %.1f Hz = %.5f deg" % (fs, BAND_LO, BAND_HI, e))
    print("worst over the family rates: %.5f deg" % worst)


if __name__ == "__main__":
    main()
