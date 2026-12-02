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

"""
The DERIVATION of every constant in app/src/main/cpp/resampler_trig.cpp
(deterministic sin / cos / log / exp for the resampler's table synthesis and minimum-phase transform).

    python tools/resampler_trig_design.py --check         re-derive every constant (mpmath, 70 digits) and compare it, as a
                                                          double, with the hex-float literal in resampler_trig.cpp; exit 1 on
                                                          any difference or any constant missing on either side
    python tools/resampler_trig_design.py --print         print the derived constants as the C++ literals, and each fit's
                                                          maximum error (this is how the .cpp block is written)

Why this file exists. resampler_trig.cpp carries its constants as exact hex-float literals so that the same bits come out on
every IEEE-754 platform by construction. A literal in a .cpp is only trustworthy if the way it was derived is on
record and repeatable: this script IS that record, and --check is the repeat.

Derivations (all at 70 decimal digits; each double is the correctly rounded value of the 70-digit result):
  pi/2 pieces       kPio2A, kPio2B, kPio2C: successive 33-significant-bit truncations of pi/2 (so n * piece is exact for
                    |n| < 2^20); kPio2T: the remainder rounded to a double. kTwoOverPi = 2/pi rounded.
  sin kernel        Remez minimax on z = r^2 in [0, (pi/4)^2] of (sin r - r) / r^3 by S(z) of degree 5 (S0..S5), weight r^3:
                    the ABSOLUTE error of sin r - (r + r^3 S(z)) is minimised.
  cos kernel        Remez minimax of (cos r - 1 + z/2) / z^2 by C(z) of degree 5 (C0..C5), weight z^2.
  ln2 pieces        kLn2Hi: ln 2 truncated to 33 significant bits (k * kLn2Hi exact for |k| < 2^20), kLn2Lo: the remainder
                    rounded to a double; kInvLn2 = 1/ln 2 rounded.
  sqrt 2            kSqrt2 = sqrt 2 rounded: the log's mantissa split point (m >= kSqrt2 is halved).
  log kernel        m in [sqrt(1/2), sqrt(2)), f = m - 1, s = f / (2 + f), z = s^2, |s| <= (sqrt 2 - 1) / (sqrt 2 + 1). With
                    R(z) = (log(1 + f) - 2 s) / s = 2 sum_{k>=1} z^k / (2k + 1), log(1 + f) = f - (f^2/2 - s (f^2/2 + R(z)))
                    (the fdlibm arrangement, which keeps the rounding error in terms that are small against f). R(z) =
                    z (L1 + L2 z + .. + L7 z^6): Remez minimax of R(z) / z by a degree-6 polynomial on [0, s_max^2], weight z,
                    i.e. the ABSOLUTE error of R is minimised.
  exp kernel        r in [-ln2/2, ln2/2], exp(r) = 1 + (r + r^2 Q(r)), Q(r) = E0 + E1 r + .. + E9 r^9: Remez minimax of
                    (exp r - 1 - r) / r^2 by a degree-9 polynomial on [-ln2/2, ln2/2], weight r^2 (the ABSOLUTE error of exp r).
The step counts (S: 5, C: 5, L: 6, E: 9) were chosen so every fit's maximum error is below 2^-58 (about 0.03 ulp of 1): the
rounding of the evaluation, not the fit, limits the accuracy. The measured ulp error of the finished functions against
mpmath is stated in resampler_trig.cpp's header.
"""
import argparse
import os
import re
import sys

from mpmath import ldexp, floor, frexp, log, lu_solve, matrix, mp, mpf, nstr, pi, sqrt
from mpmath import cos as mcos
from mpmath import exp as mexp
from mpmath import sin as msin

mp.dps = 70

HERE = os.path.dirname(os.path.abspath(__file__))
CPP = os.path.join(HERE, "..", "app", "src", "main", "cpp", "resampler_trig.cpp")

#: the fit degrees (see the module docstring)
DEG_SIN, DEG_COS, DEG_LOG, DEG_EXP = 5, 5, 6, 9


def trunc_bits(x, bits):
    m, e = frexp(x)          # x = m * 2^e, 0.5 <= |m| < 1
    return ldexp(floor(m * 2 ** bits) / 2 ** bits, e)


def remez(f, deg, a, b, weight, iters=60):
    """Minimax of weight(x) * (f(x) - P(x)), P(x) = sum_{k<=deg} c_k x^k on [a, b]: the Remez exchange from a Chebyshev
    reference. Returns (coefficients, the levelled error E)."""
    n = deg + 2
    xs = sorted((a + b) / 2 - (b - a) / 2 * mcos(pi * (2 * k + 1) / (2 * n)) for k in range(n))
    c, e_lvl = None, None
    for _ in range(iters):
        A = matrix(n, n)
        rhs = matrix(n, 1)
        for i, x in enumerate(xs):
            w = weight(x)
            for k in range(deg + 1):
                A[i, k] = w * x ** k
            A[i, deg + 1] = (-1) ** i
            rhs[i] = w * f(x)
        sol = lu_solve(A, rhs)
        c = [sol[k] for k in range(deg + 1)]
        e_lvl = sol[deg + 1]

        def err(x, c=c):
            return weight(x) * (f(x) - sum(c[k] * x ** k for k in range(deg + 1)))
        grid = [a + (b - a) * mpf(i) / 4000 for i in range(4001)]
        vals = [err(x) for x in grid]
        segs, cur = [], [0]
        for j in range(1, len(grid)):
            if (vals[j] >= 0) == (vals[cur[0]] >= 0):
                cur.append(j)
            else:
                segs.append(cur)
                cur = [j]
        segs.append(cur)
        cand = []
        for sgm in segs:
            jm = max(sgm, key=lambda j: abs(vals[j]))
            lo, hi = grid[max(jm - 1, 0)], grid[min(jm + 1, len(grid) - 1)]
            for _ in range(60):
                m1 = lo + (hi - lo) * mpf("0.381966011250105151795")
                m2 = hi - (hi - lo) * mpf("0.381966011250105151795")
                if abs(err(m1)) > abs(err(m2)):
                    hi = m2
                else:
                    lo = m1
            xm = (lo + hi) / 2
            if jm == 0:
                xm = grid[0]
            if jm == len(grid) - 1:
                xm = grid[-1]
            cand.append((xm, abs(err(xm))))
        while len(cand) > n:
            if cand[0][1] < cand[-1][1]:
                cand.pop(0)
            else:
                cand.pop()
        if len(cand) < n:
            break
        xs = [x for x, _ in cand]
        mx, mn = max(v for _, v in cand), min(v for _, v in cand)
        if (mx - mn) / mx < mpf(10) ** -12:
            break
    return c, abs(e_lvl)


def derive():
    """-> (OrderedDict name -> double, OrderedDict name -> max fit error as a string)"""
    out, errs = {}, {}
    # pi / 2
    r = pi / 2
    pieces = []
    for _ in range(3):
        p = trunc_bits(r, 33)
        pieces.append(p)
        r -= p
    out["kTwoOverPi"] = float(2 / pi)
    out["kPio2A"], out["kPio2B"], out["kPio2C"] = (float(p) for p in pieces)
    out["kPio2T"] = float(r)
    zmax = (pi / 4) ** 2
    # sin
    fs = lambda z: (msin(sqrt(z)) - sqrt(z)) / sqrt(z) ** 3 if z != 0 else mpf(-1) / 6
    cs, es = remez(fs, DEG_SIN, mpf(0), zmax, lambda z: z * sqrt(z))
    for k, c in enumerate(cs):
        out["kS%d" % k] = float(c)
    errs["sin"] = nstr(es, 6)
    # cos
    fc = lambda z: (mcos(sqrt(z)) - 1 + z / 2) / (z * z) if z != 0 else mpf(1) / 24
    cc, ec = remez(fc, DEG_COS, mpf(0), zmax, lambda z: z * z)
    for k, c in enumerate(cc):
        out["kC%d" % k] = float(c)
    errs["cos"] = nstr(ec, 6)
    # ln 2
    ln2 = log(mpf(2))
    hi = trunc_bits(ln2, 33)
    out["kLn2Hi"] = float(hi)
    out["kLn2Lo"] = float(ln2 - hi)
    out["kInvLn2"] = float(1 / ln2)
    out["kSqrt2"] = float(sqrt(mpf(2)))
    # log: R(z) = 2 sum z^k / (2k + 1) = 2 (atanh(s) / s - 1); Q(z) = R(z) / z
    smax = (sqrt(mpf(2)) - 1) / (sqrt(mpf(2)) + 1)
    zl = smax * smax

    def q_log(z):
        if z == 0:
            return mpf(2) / 3
        s = sqrt(z)
        return 2 * (mp.atanh(s) / s - 1) / z
    cl, el = remez(q_log, DEG_LOG, mpf(0), zl, lambda z: z)
    for k, c in enumerate(cl):
        out["kL%d" % (k + 1)] = float(c)
    errs["log"] = nstr(el, 6)
    # exp
    a = ln2 / 2

    def q_exp(x):
        if x == 0:
            return mpf(1) / 2
        return (mexp(x) - 1 - x) / (x * x)
    ce, ee = remez(q_exp, DEG_EXP, -a, a, lambda x: x * x)
    for k, c in enumerate(ce):
        out["kE%d" % k] = float(c)
    errs["exp"] = nstr(ee, 6)
    return out, errs


def read_cpp(path=CPP):
    with open(path, "r", encoding="utf-8") as f:
        text = f.read()
    found = {}
    for m in re.finditer(r"constexpr double (k\w+) = (-?0x[0-9a-fA-F.]+p[+-]\d+);", text):
        found[m.group(1)] = float.fromhex(m.group(2))
    return found


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("--check", action="store_true", help="re-derive and diff against resampler_trig.cpp; exit 1 on a difference")
    ap.add_argument("--print", action="store_true", dest="show", help="print the derived constants as C++ literals and the fit errors")
    a = ap.parse_args(argv)
    if not (a.check or a.show):
        ap.print_help()
        return 2
    derived, errs = derive()
    if a.show:
        for name, v in derived.items():
            print("constexpr double %s = %s;" % (name, v.hex()))
        print("// max |fit error| (absolute): " + ", ".join("%s %s (2^%.2f)" % (k, v, float(log(mpf(v), 2))) for k, v in errs.items()))
    if a.check:
        have = read_cpp()
        bad = 0
        for name, v in derived.items():
            if name not in have:
                print("CHECK FAIL: %s derived (%s) but absent from resampler_trig.cpp" % (name, v.hex()))
                bad += 1
            elif have[name] != v:
                print("CHECK FAIL: %s derived %s, the .cpp has %s" % (name, v.hex(), have[name].hex()))
                bad += 1
        for name in have:
            if name not in derived:
                print("CHECK FAIL: %s is in resampler_trig.cpp but is not derived here" % name)
                bad += 1
        print("resampler_trig constants: %d derived, %d in the .cpp, %s" % (len(derived), len(have), "AGREE" if not bad else "%d DIFFER" % bad))
        return 1 if bad else 0
    return 0


if __name__ == "__main__":
    sys.exit(main())
