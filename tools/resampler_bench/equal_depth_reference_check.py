#!/usr/bin/env python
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

"""Emits the mpmath (400-bit) cross-check constants for the double-double reference of
app/src/main/cpp/test/equal_depth_reference.h.

The C++ reference designs the Audio EQ Cookbook coefficients in double-double (Taylor sincos / exp written in the header). This script
re-derives the SAME coefficients (and the pre-gain, pi, ln 2, ln 10) in mpmath at 400 bits (120 digits) and writes them as hi + lo hex-float pairs to
app/src/main/cpp/test/equal_depth_reference_check.generated.h, which EqualDepthReference.* compares against. It is a one-shot dev tool,
run when the cell table changes; mpmath is NOT in requirements.txt (it is a verification oracle, not a test dependency), the committed
header is the product.

Usage: python tools/resampler_bench/equal_depth_reference_check.py [--out PATH]
The cell table below MUST mirror equal_depth_reference.h cells(); a mismatch is caught by the gtest (the C++ table is the truth).
"""
import argparse
import os
import numpy as np
from mpmath import mp, mpf, sqrt, exp, cos, sin, pi, log

mp.prec = 400   # 400 bits = 120 digits (the rounded-double oracle needs >= 100 digits)

F32 = lambda x: mpf(float(np.float32(x)))   # a float32 value widened exactly
QB = float(np.float32(0.70710677))
PEAK, LOW, HIGH, HP, LP = 0, 1, 2, 3, 4

CELLS = [
    (768000, [(20.0, 20.0, 20.0, PEAK)]),
    (768000, [(20.0, -20.0, 20.0, PEAK)]),
    (384000, [(30.0, 12.0, QB, LOW)]),
    (384000, [(30.0, -12.0, QB, LOW)]),
    (768000, [(20.0, 0.0, QB, HP)]),
    (44100, [(1000.0, 6.0, 4.0, PEAK)]),
]
centres = [20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630, 800, 1000, 1250, 1600, 2000, 2500, 3150, 4000,
           5000, 6300, 8000, 10000, 12500, 16000, 20000]
casc = []
for i, f in enumerate(centres):
    g = float(((7 * i) % 13) - 6)
    if i == 0:
        casc.append((f, g, QB, LOW))
    elif i == len(centres) - 1:
        casc.append((f, g, QB, HIGH))
    else:
        casc.append((f, g, 4.318, PEAK))
CELLS.append((192000, casc))
# the guard cells (appended; mirror equal_depth_reference.h cells())
CELLS.append((44100, [(200.0, 0.0, 0.7071, HP)]))
CELLS.append((44100, [(17640.0, 0.0, 0.5, LP)]))
CELLS.append((44100, [(17640.0, -20.0, 0.5, PEAK)]))


def design(fs, f, g, q, t):
    f, g, q = F32(f), F32(g), F32(q)
    if g == 0 and t in (PEAK, LOW, HIGH):   # a 0 dB peak or shelf publishes unity
        return [mpf(1), mpf(0), mpf(0), mpf(0), mpf(0)]
    f0 = max(mpf(1), min(f, mpf(fs) / 2 - 1))
    qv = min(max(mpf(float(0.01)), q), mpf(1000000))   # Q clamped to [0.01, 1e6]
    w0 = 2 * pi * f0 / fs
    c, s = cos(w0), sin(w0)
    alpha = s / (2 * qv)
    A = exp(g / 40 * log(10))
    if t == PEAK:
        b0, b1, b2 = 1 + alpha * A, -2 * c, 1 - alpha * A
        a0, a1, a2 = 1 + alpha / A, -2 * c, 1 - alpha / A
    elif t in (LOW, HIGH):
        sa = sqrt(A)
        tsa = 2 * sa * alpha
        if t == LOW:
            b0 = A * ((A + 1) - (A - 1) * c + tsa); b1 = 2 * A * ((A - 1) - (A + 1) * c); b2 = A * ((A + 1) - (A - 1) * c - tsa)
            a0 = (A + 1) + (A - 1) * c + tsa; a1 = -2 * ((A - 1) + (A + 1) * c); a2 = (A + 1) + (A - 1) * c - tsa
        else:
            b0 = A * ((A + 1) + (A - 1) * c + tsa); b1 = -2 * A * ((A - 1) + (A + 1) * c); b2 = A * ((A + 1) + (A - 1) * c - tsa)
            a0 = (A + 1) - (A - 1) * c + tsa; a1 = 2 * ((A - 1) - (A + 1) * c); a2 = (A + 1) - (A - 1) * c - tsa
    elif t == HP:
        b0, b1, b2 = (1 + c) / 2, -(1 + c), (1 + c) / 2
        a0, a1, a2 = 1 + alpha, -2 * c, 1 - alpha
    else:
        b0, b1, b2 = (1 - c) / 2, 1 - c, (1 - c) / 2
        a0, a1, a2 = 1 + alpha, -2 * c, 1 - alpha
    return [b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0]


def pair(x):
    hi = float(x)
    lo = float(x - mpf(hi))
    return "{%s, %s}" % (hi.hex(), lo.hex())


def rounded(x):
    """The CORRECTLY ROUNDED double of x (round-to-nearest-even), as a hex-float literal. Refuses a value within 1e-80 (relative) of a rounding
    midpoint: at 400 bits the design is good to ~1e-115, so the rounding of every emitted coefficient is unambiguous."""
    r = float(x)
    if r != 0.0:
        up, dn = np.nextafter(r, np.inf), np.nextafter(r, -np.inf)
        for mid in ((mpf(r) + mpf(float(up))) / 2, (mpf(r) + mpf(float(dn))) / 2):
            if abs(x - mid) <= mpf(10) ** -80 * abs(x):
                raise SystemExit("coefficient %s sits within 1e-80 of a rounding midpoint" % x)
    return r.hex()


# ---------------------------------------------------------------------------------------------------------------------------------
# Nearest-filter rounding oracle. Independent mpmath transcription of the criterion:
#   among the +-1-ulp lattice around the correctly rounded (CR) set (3^5 = 243 points; 3^4 = 81 for a PEAK, whose a1 is tied to b1),
#   the point of least first-order error energy  E = n^T P n,  n = coefficients of N = dB*A - dA*B (degree 4; d = lattice - EXACT design),
#   P_ij = r[|i-j|], r = autocorrelation of the impulse response of 1/A^2, from  sum_k D_k r[|m-k|] = [m == 0],  D = A^2.
# Exact ties would go to the lexicographically first step tuple (steps in the order (-1, 0, +1) per coefficient, b0 first); the generator REFUSES to emit a band whose best two
# points are tied exactly, so no emitted band depends on the tie-break (the 0 dB shelf, the only exact-tie class, publishes unity).
# The nearest point is the oracle's FIRST choice, emitted bit for bit; the tests accept nothing else.
# ---------------------------------------------------------------------------------------------------------------------------------
SW_FS = [44100, 48000, 96000, 192000, 384000, 768000]
SW_T = [PEAK, LOW, HIGH, HP, LP]


def sweep_bands():
    """The deterministic sweep (5 types x 6 rates x 72 = 2,160 bands). Per (rate, type): f0 index 0 is below the 1 Hz clamp (0.5 Hz), 1..69 are log-spread 1 Hz .. fs/2
    inclusive, 70 is fs/2 - 1 (the upper clamp exactly), 71 is above it (1.5 fs/2); Q log-spread 0.01 .. 40 (index 0 is 0.005, below the Q clamp); gain linear -30 .. +30 dB in
    71 steps, with 0 dB forced at i mod 24 == 5 for every type. Parameters are rounded to float32 here and EMITTED, so the C++ test configures exactly these values
    (no second implementation of the sweep to drift)."""
    out = []
    per = 72
    for ri, fs in enumerate(SW_FS):
        for ti, t in enumerate(SW_T):
            for i in range(per):
                if i == 0:
                    f = 0.5
                elif i <= 69:
                    f = (fs / 2.0) ** ((i - 1) / 68.0)
                elif i == 70:
                    f = fs / 2.0 - 1.0
                else:
                    f = fs / 2.0 * 1.5
                j = (i * 13 + ti * 5 + ri * 3) % per
                q = 0.005 if i == 0 else 0.01 * 4000.0 ** (j / 71.0)
                k = (i * 29 + ti * 11 + ri * 7) % per
                g = 0.0 if i % 24 == 5 else -30.0 + 60.0 * k / 71.0
                out.append((fs, t, float(np.float32(f)), float(np.float32(g)), float(np.float32(q))))
    return out


def autocorr_matrix(a1, a2):
    one = a1 * 0 + 1
    D = [one, 2 * a1, a1 * a1 + 2 * a2, 2 * a1 * a2, a2 * a2]
    M = [[a1 * 0 for _ in range(5)] for _ in range(5)]
    for m in range(5):
        for k in range(5):
            M[m][abs(m - k)] += D[k]
    return M, D


def nearest_filter(co, t):
    """co = exact design [b0, b1, b2, a1, a2] (400 bits). Returns (best[5], tied) as Python floats / bool; tied = the best two lattice points have EXACTLY equal energy."""
    cr = [float(x) for x in co]
    tied = (t == PEAK)
    steps = (-1, 0, 1)
    opts = [[float(np.nextafter(c, -np.inf)), c, float(np.nextafter(c, np.inf))] for c in cr]
    b0, b1, b2, a1, a2 = co
    M, _ = autocorr_matrix(a1, a2)
    r = mp.lu_solve(mp.matrix(M), mp.matrix([1, 0, 0, 0, 0]))
    r = [r[i] for i in range(5)]
    pts = []
    for s0 in range(3):
        for s1 in range(3):
            for s2 in range(3):
                for s3 in ([s1] if tied else range(3)):
                    for s4 in range(3):
                        p = [opts[0][s0], opts[1][s1], opts[2][s2], opts[1][s1] if tied else opts[3][s3], opts[4][s4]]
                        dB = [mpf(p[0]) - b0, mpf(p[1]) - b1, mpf(p[2]) - b2]
                        dA = [mpf(0), mpf(p[3]) - a1, mpf(p[4]) - a2]
                        A = [mpf(1), a1, a2]
                        B = [b0, b1, b2]
                        n = [mpf(0)] * 5
                        for i in range(3):
                            for l in range(3):
                                n[i + l] += dB[i] * A[l] - dA[i] * B[l]
                        E = sum(n[i] * n[j] * r[abs(i - j)] for i in range(5) for j in range(5))
                        pts.append((E, len(pts), p))
    pts.sort(key=lambda x: (x[0], x[1]))
    return pts[0][2], pts[0][0] == pts[1][0]


def nearest_band(fs, f, g, q, t, label=""):
    co = design(fs, f, g, q, t)
    if g == 0 and t in (PEAK, LOW, HIGH):
        return [1.0, 0.0, 0.0, 0.0, 0.0]
    best, tied = nearest_filter(co, t)
    if tied:
        raise SystemExit("band %s (fs %d type %d f %r g %r q %r): the best two lattice points are tied EXACTLY; the oracle would depend on the tie-break" % (label, fs, t, f, g, q))
    return best


def nearest_struct(best):
    return "{{%s}}" % ", ".join(float(x).hex() for x in best)


NAMED = [   # named witnesses: a wrong pole-side choice (z0) must have a named failing band on each side of the circle
    ("peak_nyquist_minus_1Hz_96k_Q4.35_-6.34dB", 96000, PEAK, 47999.0, -6.33802795, 4.34638739),   # poles near z = -1; verified to FAIL under a constant z0 = +1
    ("highpass_1Hz_768k_Q0.7071", 768000, HP, 1.0, 0.0, 0.7071),                      # poles near z = +1, the 1 Hz floor
]


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    default = os.path.normpath(os.path.join(here, "..", "..", "app", "src", "main", "cpp", "test", "equal_depth_reference_check.generated.h"))
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=default)
    out = ap.parse_args().out
    L = ["// GENERATED by tools/resampler_bench/equal_depth_reference_check.py (mpmath, 400-bit). DO NOT EDIT.",
         "// hi + lo hex-float pairs: the oracle EqualDepthReference.* compares equal_depth_reference.h against.",
         "#pragma once", "", "namespace equal_depth {", "",
         "struct DDConst { double hi; double lo; };", "",
         "inline constexpr DDConst kOracleConstants[3] = {  // pi, ln 2, ln 10",
         "    %s, %s, %s};" % (pair(pi), pair(log(2)), pair(log(10))), "",
         "inline constexpr DDConst kOraclePreGain[%d] = {  // 10^(-peak/20), 1 when no positive band" % len(CELLS)]
    for fs, bands in CELLS:
        peak = max([0.0] + [float(np.float32(b[1])) for b in bands])
        L.append("    %s," % pair(mpf(10) ** (-mpf(peak) / 20) if peak > 0 else mpf(1)))
    L += ["};", "", "// [cell][band][b0, b1, b2, a1, a2], bands beyond the cell's count are zero.",
          "inline constexpr DDConst kOracleCoeffs[%d][31][5] = {" % len(CELLS)]
    for fs, bands in CELLS:
        L.append("    {")
        for i in range(31):
            if i < len(bands):
                f, g, q, t = bands[i]
                co = design(fs, f, g, q, t)
                L.append("        {" + ", ".join(pair(x) for x in co) + "},")
            else:
                L.append("        {" + ", ".join("{0.0, 0.0}" for _ in range(5)) + "},")
        L.append("    },")
    L += ["};", "", "// The CORRECTLY ROUNDED doubles (hex-float) of the same coefficients, from the 400-bit values: the unit's published b0 b1 b2 a1 a2",
          "// are the lattice centre of the nearest-filter oracle below (EqualDepthDesign.PublishedCoefficientsEqualTheMpmathNearestFilterOracle, ...StayInTheLatticeAndKeepTheKernelContract).",
          "inline constexpr double kOracleRounded[%d][31][5] = {" % len(CELLS)]
    for fs, bands in CELLS:
        L.append("    {")
        for i in range(31):
            if i < len(bands):
                f, g, q, t = bands[i]
                L.append("        {" + ", ".join(rounded(x) for x in design(fs, f, g, q, t)) + "},")
            else:
                L.append("        {0.0, 0.0, 0.0, 0.0, 0.0},")
        L.append("    },")
    L += ["};", "",
          "// Nearest-filter rounding oracle: the lattice argmin at 400 bits (the criterion's first choice; no emitted band is an exact tie). The unit must publish it bit for bit.",
          "// A 0 dB peak or shelf is unity. No fallback is predicted: any published set that is not the argmin fails the test.",
          "struct OracleNearest { double best[5]; };",
          "inline constexpr OracleNearest kOracleNearestCells[%d][31] = {" % len(CELLS)]
    zero = "{{0.0, 0.0, 0.0, 0.0, 0.0}}"
    for fs, bands in CELLS:
        L.append("    {")
        for i in range(31):
            if i < len(bands):
                f, g, q, t = bands[i]
                L.append("        " + nearest_struct(nearest_band(fs, f, g, q, t)) + ",")
            else:
                L.append("        " + zero + ",")
        L.append("    },")
    sw = sweep_bands()
    L += ["};", "", "struct OracleSweepBand { int fs; int type; double freq; double gainDb; double q; double cr[5]; OracleNearest nearest; };",
          "inline constexpr int kOracleSweepCount = %d;" % len(sw),
          "inline constexpr OracleSweepBand kOracleSweep[%d] = {" % len(sw)]
    for fs, t, f, g, q in sw:
        co = design(fs, f, g, q, t)
        L.append("    {%d, %d, %s, %s, %s, {%s}, %s}," % (fs, t, f.hex(), g.hex(), q.hex(), ", ".join(rounded(x) for x in co), nearest_struct(nearest_band(fs, f, g, q, t))))
    L += ["};", "", "struct OracleNamedBand { const char* name; int fs; int type; double freq; double gainDb; double q; double cr[5]; OracleNearest nearest; };",
          "inline constexpr int kOracleNamedCount = %d;" % len(NAMED),
          "inline constexpr OracleNamedBand kOracleNamed[%d] = {" % len(NAMED)]
    for name, fs, t, f, g, q in NAMED:
        f, g, q = float(np.float32(f)), float(np.float32(g)), float(np.float32(q))
        co = design(fs, f, g, q, t)
        L.append('    {"%s", %d, %d, %s, %s, %s, {%s}, %s},' % (name, fs, t, f.hex(), g.hex(), q.hex(), ", ".join(rounded(x) for x in co), nearest_struct(nearest_band(fs, f, g, q, t, name))))
    L += ["};", "", "}  // namespace equal_depth", ""]
    with open(out, "w", newline="\n") as fh:
        fh.write("\n".join(L))
    print("wrote", out)


if __name__ == "__main__":
    main()
