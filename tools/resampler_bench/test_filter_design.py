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

"""Witness for tools/resampler_filter_design.py: SCHEMA v7 -- four modes, the engine column, the kDftUpN stage, the constants header, the
stopEdge column and the F_hi floor (kMinPhaseFloorBelowStopband = 10^(-23/20), applied to the lowest sliding-window stopband reference;
the kappa and optimism constants are retired).

The generator is the ORACLE for the plan rows. The poly passband carries no roll-off allowance (see
test_poly_rolloff_is_retired_and_the_poly_is_flat_to_the_audio_edge). The design attenuation is A = 250 dB and the transition-image
placement of the poly is POLY_IMAGE_INTO_TRANSITION = 0.50: the smallest two-decimal t (on the as-built ODD poly) at which the composite
image floor reaches the dft stage's own stopband (test_the_placement_is_the_smallest_two_decimal_t re-derives it); the
poly's first image may fall 0.50 of the way into the dft stage's transition band, so the poly's transition is rateIn - 2 g nl wide,
g = 0.96 + 0.50 x 0.04 = 0.98. The plan is a single-dft-stage shape: ONE sharp FFT
overlap-save stage (dft_up2 / dft_lowpass), then the exact P/Q polyphase of a short prototype at the oversampled rate,
octave steps as halfbands only where their low rate is >= 2 min(src, tgt). These tests pin the rows of the eight pair shapes, the
placement law (re-derived HERE from the header's PLACEMENT paragraph, not read from the
generator), the dft-tap and poly-Lp laws (re-derived from Kaiser's length), the six pairs that carry no halfband, and the acceptance home
(`--emit` / `--check-tables`) with a positive control.

Run:  python -I -m unittest discover -s tools/resampler_bench -p test_filter_design.py

DOCUMENTED CLI (the spec these tests are written to; the generator's own --help is authoritative where it differs):
  python tools/resampler_filter_design.py --emit          writes app/src/main/cpp/resampler_plan_rows.generated.h and
                                                          tools/resampler_bench/baseline/plan_rows.json
  python tools/resampler_filter_design.py --check-tables  re-derives both in memory, byte-diffs with the committed
                                                          files; exit 0 equal, exit 1 on any difference
plan_rows.json shape (the single adapter `_stages_of` absorbs key-name drift; "pairs" are mode 0's rows, "modes" maps "1", "2", "3" to theirs):
  {"schema": 7, "pairs": [{"src": Hz, "tgt": Hz, "stages": [{"kind": "dft_lowpass"|"dft_up2"|"dft_upn"|"poly"|"halfband_up"|
       "halfband_down", "P": int, "Q": int, "rate_in": Hz, "rate_out": Hz, "Lp": int, "taps": int, "block": int, "engine": 0..3, "stop_edge": cycles/sample, ...}]}],
   "modes": {"1": [...], "2": [...], "3": [...]}}
NOTE: the generator emits NO generic 2/1 kind (header: "no generic 2/1 kind exists"); an up pair of at least 3 octaves carries ONE
post-dft x2^k stage (kind dft_upn, kDftUpN) in place of its halfbands (the DftUpN rule: test_the_dft_upn_rule_...).
test_the_six_f_rs_t_pairs_carry_no_halfband_and_no_generic_stage_exists pins the generic-kind absence, so a later introduction is a visible, deliberate change.

Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant / clause it binds),
per Doctrine/test_attestation_charter.md.
"""
import json
import math
import os
import subprocess
import sys
import unittest
from fractions import Fraction

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
GENERATOR = os.path.join(ROOT, "tools", "resampler_filter_design.py")
HEADER = os.path.join(ROOT, "app", "src", "main", "cpp", "test", "resampler_plan_rows.generated.h")
CONSTANTS = os.path.join(ROOT, "app", "src", "main", "cpp", "resampler_design_constants.generated.h")   # the ONE source of the design constants
ROWS_JSON = os.path.join(HERE, "baseline", "plan_rows.json")

S = [8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
     705600, 768000]
PAIRS = [(a, b) for a in S for b in S if a != b]
A_DB = 250.0            # the dft stages' design attenuation (constants header kDesignAttenDb)
POLY_A_DB = 270.0       # the polyphase prototype's OWN attenuation (kPolyAttenDb)
HALFBAND_MARGIN_DB = -10.0   # kHalfbandMarginDb: the halfbands are designed at A + this (240 dB)
DFT_CAP_APODIZING = 270.0    # kDftAttenCapApodizing: APODIZING's dft stages are designed to at most this, inside the block 250 dB asks
AUDIO_EDGE = 20000.0 / 22050.0   # kAudioEdge: the poly is flat to min(the mode's dft edge, this) x nl
MODE_EDGE = {0: 0.96, 1: 0.96, 2: 0.90, 3: 0.98}   # kDftPassEdge* per mode (APODIZING 0.90 is the relaxed band)
MODE_MIN_PHASE = {0: False, 1: True, 2: True, 3: False}
UPN_MIN_OCTAVES = 3     # kDftUpNMinOctaves
DFT_PASS_EDGE = 0.96    # header kDftPassEdge
POLY_IMAGE_INTO_TRANSITION = 0.50   # header kPolyImageIntoTransition: how far into the dft transition band the poly's first image may fall (on the AS-BUILT odd poly)
# The poly's edge as a fraction of the lower Nyquist, evaluated HERE as the point POLY_IMAGE_INTO_TRANSITION of the way from the dft
# stage's pass edge DFT_PASS_EDGE to its stopband start nl (Fs1 = 1 in nl units): edge + t (1 - edge); not read from the generator.
POLY_EDGE_G = DFT_PASS_EDGE + (1.0 - DFT_PASS_EDGE) * POLY_IMAGE_INTO_TRANSITION
def _poly_design(rate_in, low, p, edge=DFT_PASS_EDGE):
    """The poly's design from first principles (no roll-off allowance): returns (design transition W in Hz, width in cycles per prototype
    sample, -6 dB centre in Hz). Fs = rateIn - g nl, Fp = min(edge, kAudioEdge) nl (flat, no allowance), W = Fs - Fp, centre = Fs - W / 2."""
    nl = low / 2.0
    fs = rate_in - (edge + POLY_IMAGE_INTO_TRANSITION * (1.0 - edge)) * nl
    fp = min(edge, AUDIO_EDGE) * nl
    w = fs - fp
    return w, (w / rate_in) / p, fs - w / 2.0


def _dft_design(width, cap, block_min=1024):
    """Written independently of the generator: B = nextpow2(odd Kaiser N(A = 250)); the stage is designed to `cap` when its odd
    Kaiser length still fits B - 1, else to the attenuation Kaiser's rule grants the length B - 1. B is the room the ACTUAL block leaves,
    max(nextpow2(N(250)), block_min / 4), block_min the stage's own block floor (1024; 1024 nn for kDftUpN). Returns (taps, attenuation, capped)."""
    def odd(a):
        n = int(math.ceil(_kaiser_length(a, width / (2.0 * math.pi))))
        return n + (n % 2 == 0)
    n0 = odd(A_DB)
    if cap == A_DB:
        return n0, A_DB, False
    b = max(_pow2_ceil(n0), block_min // 4)   # The room the stage's ACTUAL block (its own floor included) leaves
    n = odd(cap)
    if n <= b - 1:
        return n, cap, False
    return b - 1, 8.0 + 2.285 * width * (b - 2), True


DFT, DFT_UP2, DFT_UPN, POLY, HB_UP, HB_DOWN = "dft_lowpass", "dft_up2", "dft_upn", "poly", "halfband_up", "halfband_down"
KINDS = {DFT, DFT_UP2, DFT_UPN, POLY, HB_UP, HB_DOWN}
ENGINE_SYM_HALFBAND, ENGINE_DENSE_POLY, ENGINE_OVERLAP_SAVE, ENGINE_PURE_DECIMATOR = 0, 1, 2, 3

# The eight pair shapes, as (kind, P, Q, rate_in, rate_out). Hand-derived from the header's
# PLACEMENT paragraph; e.g. 44.1 -> 48: dft_up2 to 88.2 k, then the exact 80/147 polyphase.
EIGHT = {
    (44100, 48000): [(DFT_UP2, 2, 1, 44100, 88200), (POLY, 80, 147, 88200, 48000)],
    (48000, 44100): [(DFT_UP2, 2, 1, 48000, 96000), (POLY, 147, 320, 96000, 44100)],
    (44100, 96000): [(DFT_UP2, 2, 1, 44100, 88200), (POLY, 160, 147, 88200, 96000)],
    (96000, 44100): [(DFT, 1, 1, 96000, 96000), (POLY, 147, 320, 96000, 44100)],
    (11025, 768000): [(DFT_UP2, 2, 1, 11025, 22050), (POLY, 160, 147, 22050, 24000), (DFT_UPN, 32, 1, 24000, 768000)],
    (768000, 44100): [(HB_DOWN, 1, 2, 768000, 384000), (HB_DOWN, 1, 2, 384000, 192000), (HB_DOWN, 1, 2, 192000, 96000),
                      (DFT, 1, 1, 96000, 96000), (POLY, 147, 320, 96000, 44100)],
    (8000, 44100): [(DFT_UP2, 2, 1, 8000, 16000), (POLY, 441, 320, 16000, 22050), (HB_UP, 2, 1, 22050, 44100)],
    (32000, 22050): [(DFT_UP2, 2, 1, 32000, 64000), (POLY, 441, 1280, 64000, 22050)],
}
# The six pairs whose halfband would sit at the carried band's rate (22.05/11.025 <-> 32, 11.025 <-> 16)
# carry NO halfband: the dyadic step is the dft stage itself.
F_RS_T_SIX = {
    (11025, 32000): [(DFT_UP2, 2, 1, 11025, 22050), (POLY, 640, 441, 22050, 32000)],
    (32000, 11025): [(DFT, 1, 1, 32000, 32000), (POLY, 441, 1280, 32000, 11025)],
    (22050, 32000): [(DFT_UP2, 2, 1, 22050, 44100), (POLY, 320, 441, 44100, 32000)],
    (32000, 22050): [(DFT_UP2, 2, 1, 32000, 64000), (POLY, 441, 1280, 64000, 22050)],
    (11025, 16000): [(DFT_UP2, 2, 1, 11025, 22050), (POLY, 320, 441, 22050, 16000)],
    (16000, 11025): [(DFT_UP2, 2, 1, 16000, 32000), (POLY, 441, 1280, 32000, 11025)],
}


def _run(*args):
    return subprocess.run([sys.executable, "-I", GENERATOR, *args], cwd=ROOT, capture_output=True, text=True)


def _read(path):
    with open(path, "rb") as f:
        return f.read()


def _stages_of(row):
    """Adapter: one pair row -> list of normalised stage dicts."""
    out = []
    for st in row["stages"]:
        low = {k.lower(): v for k, v in st.items()}
        out.append({"kind": low["kind"], "P": int(low["p"]), "Q": int(low["q"]), "rate_in": int(low["rate_in"]),
                    "rate_out": int(low["rate_out"]), "lp": low.get("lp"), "taps": low.get("taps"),
                    "block": low.get("block"), "cut": low.get("cut"), "engine": low.get("engine"), "beta": low.get("beta"),
                    "atten": low.get("atten"), "capped": low.get("capped"), "stop_edge": low.get("stop_edge"), "mp_nfft": low.get("mp_nfft"), "alias_width": low.get("alias_width"), "out_noise": low.get("out_noise")})
    return out


def _load_rows(mode=0):
    data = json.loads(_read(ROWS_JSON).decode("utf-8"))
    rows = (data["pairs"] if mode == 0 else data["modes"][str(mode)]) if isinstance(data, dict) else data
    return {(int(r["src"]), int(r["tgt"])): _stages_of(r) for r in rows}


def _kaiser_length(atten_db, cycles_per_sample):
    """Kaiser's length rule N - 1 = (A - 8) / (2.285 * width), width in radians per sample."""
    return 1 + (atten_db - 8.0) / (2.285 * 2.0 * math.pi * cycles_per_sample)


def _const(name, path=None):
    """A numeric constant parsed from the TEXT of the constants header (the one source of the design constants): `constexpr double|int NAME = VALUE;`."""
    import re
    text = _read(path or CONSTANTS).decode("utf-8")
    m = re.search(r"constexpr\s+(?:double|int)\s+%s\s*=\s*([^;/]+);" % re.escape(name), text)
    if not m:
        raise AssertionError("constant %s missing from %s" % (name, path or CONSTANTS))
    return float(m.group(1).strip())


def _pow2_ceil(n):
    p = 1
    while p < n:
        p <<= 1
    return p


def _odd(n):
    n = int(math.ceil(n))
    return n + (n % 2 == 0)


def _expected_kinds(src, tgt):
    """The header's PLACEMENT paragraph, written independently of the generator: [(kind, P, Q, rate_in, rate_out)]."""
    mn = min(src, tgt)
    out = []
    rate = src
    if tgt > src:
        out.append((DFT_UP2, 2, 1, rate, 2 * rate))
        rate *= 2
        k = 0
        for cand in range(1, 30):
            if tgt % (1 << cand) == 0 and tgt // (1 << cand) >= 2 * mn:
                k = cand
        poly_out = tgt >> k
        if poly_out != rate:
            f = Fraction(poly_out, rate)
            out.append((POLY, f.numerator, f.denominator, rate, poly_out))
            rate = poly_out
        if k >= UPN_MIN_OCTAVES:
            out.append((DFT_UPN, 1 << k, 1, rate, tgt))   # the DftUpN rule: ONE post-dft x2^k stage in place of the k halfbands
        else:
            for _ in range(k):
                out.append((HB_UP, 2, 1, rate, 2 * rate))
                rate *= 2
    else:
        while rate % 2 == 0 and rate // 2 >= 2 * mn:
            out.append((HB_DOWN, 1, 2, rate, rate // 2))
            rate //= 2
        if rate >= 2 * mn:
            out.append((DFT, 1, 1, rate, rate))
        else:
            out.append((DFT_UP2, 2, 1, rate, 2 * rate))
            rate *= 2
        f = Fraction(tgt, rate)
        out.append((POLY, f.numerator, f.denominator, rate, tgt))
    return out


@unittest.skipUnless(os.path.exists(GENERATOR), "PENDING: tools/resampler_filter_design.py has not landed")
class FilterDesignRows(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        # Snapshot so that no test of this file can leave a committed artefact changed.
        cls._snap = {p: (_read(p) if os.path.exists(p) else None) for p in (HEADER, ROWS_JSON, CONSTANTS)}
        r = _run("--emit")
        if r.returncode != 0:
            raise AssertionError("--emit failed (%d): %s" % (r.returncode, r.stderr[-2000:]))
        cls.rows = _load_rows()
        cls.mode_rows = {m: _load_rows(m) for m in (0, 1, 2, 3)}
        cls.raw = json.loads(_read(ROWS_JSON).decode("utf-8"))

    @classmethod
    def tearDownClass(cls):
        for p, b in cls._snap.items():
            if b is not None:
                with open(p, "wb") as f:
                    f.write(b)

    @staticmethod
    def _tuples(stages):
        return [(s["kind"], s["P"], s["Q"], s["rate_in"], s["rate_out"]) for s in stages]

    # TA1: the generator emits a row for exactly the 272 ordered pairs of S (none missing, duplicated or extra), schema 7, in EACH of the four modes
    #      (mode 0 under "pairs", modes 1..3 under "modes").
    # TA2: a pair without a row has no plan; the listener's conversion is refused or takes an unspecified path.
    # TA3: the set S, 272 ordered pairs; the generator emits and check-pins every pair's decomposition.
    def test_every_ordered_pair_of_S_has_exactly_one_row_in_schema_7(self):
        self.assertEqual(self.raw["schema"], 7)
        self.assertEqual(len(self.rows), 272)
        self.assertEqual(sorted(self.rows), sorted(PAIRS))
        self.assertEqual(len(self.raw["pairs"]), 272)
        self.assertEqual(sorted(self.raw["modes"]), ["1", "2", "3"])
        for m in (1, 2, 3):
            self.assertEqual(len(self.raw["modes"][str(m)]), 272, "mode %d" % m)
            self.assertEqual(sorted(self.mode_rows[m]), sorted(PAIRS), "mode %d" % m)

    # TA1: each of the eight pair shapes (44.1<->48, 96->44.1, 44.1->96, 11.025->768, 768->44.1, 8->44.1, 32->22.05)
    #      appears exactly: kinds, P/Q and in/out rates, in order (e.g. 44.1 -> 48 = dft_up2 + poly 80/147).
    # TA2: the decomposition is the filter a listener hears; a different cascade is a different, unproven filter.
    # TA3: the generator's planner (the pair shapes); the exact P/Q interval and the zero time offset are
    #      measured on these exact plans.
    def test_the_eight_act_2a_pair_shapes_are_pinned_exactly(self):
        self.assertEqual(len(EIGHT), 8)
        for pair, want in EIGHT.items():
            self.assertEqual(self._tuples(self.rows[pair]), want, "%s" % (pair,))

    # TA1: every pair carries exactly ONE dft stage (the sharp stage) and at most ONE poly; the poly is in lowest terms
    #      (a pure decimator p == 1 has Lp 1 and one tap); real polys have Lp in [25, 36] (the prototype at kPolyAttenDb = 270 dB, g = 0.98,
    #      flat to the audio edge, no roll-off) and a table <= 23,040 coefficients (P <= 640 at Lp <= 36), P <= 640; no kind
    #      outside the six kinds exists (no generic 2/1; the one post stage is kDftUpN).
    # TA2: a second sharp stage doubles the block latency; an unreduced or oversized table is memory the listener's phone pays.
    # TA3: one rational stage kept; no generic 2/1 kind; table sizing.
    def test_one_sharp_stage_at_most_one_poly_and_bounded_tables(self):
        biggest = 0
        for pair, stages in self.rows.items():
            kinds = [s["kind"] for s in stages]
            self.assertTrue(set(kinds) <= KINDS, "%s: %s" % (pair, kinds))
            self.assertEqual(sum(k in (DFT, DFT_UP2) for k in kinds), 1, "%s: exactly one dft stage" % (pair,))
            self.assertLessEqual(kinds.count(POLY), 1, "%s" % (pair,))
            self.assertLessEqual(kinds.count(DFT_UPN), 1, "%s" % (pair,))
            self.assertFalse(DFT_UPN in kinds and HB_UP in kinds, "%s: a kDftUpN pair keeps no halfband up" % (pair,))
            for s in stages:
                if s["kind"] != POLY:
                    continue
                self.assertEqual(math.gcd(s["P"], s["Q"]), 1, "%s: poly not reduced" % (pair,))
                if s["P"] == 1:
                    self.assertEqual((s["lp"], s["taps"]), (1, 1), "%s: pure decimator" % (pair,))
                else:
                    self.assertTrue(25 <= s["lp"] <= 36, "%s: Lp %s" % (pair, s["lp"]))
                    self.assertEqual(s["taps"], s["lp"] * s["P"])
                    self.assertLessEqual(s["P"], 640)
                    biggest = max(biggest, s["taps"])
        self.assertLessEqual(biggest, 36 * 640)
        self.assertGreater(biggest, 19200, "the retired roll-off lengthens the largest poly past its pre-rite 19,200")

    # TA1: the stages chain (rate_in of stage 0 = src, rate_out of the last = tgt, each out = in * P/Q), halfbands are
    #      exactly 2/1 or 1/2, dft_up2 is 2/1, dft_lowpass is 1/1, and the product of the stage ratios is tgt/src exactly.
    # TA2: a cascade that does not land on the target rate resamples to the wrong pitch and duration.
    # TA3: exact interval P/Q at the plan level.
    def test_stages_chain_to_the_exact_ratio(self):
        for (src, tgt), stages in self.rows.items():
            self.assertEqual(stages[0]["rate_in"], src)
            self.assertEqual(stages[-1]["rate_out"], tgt)
            prod = Fraction(1)
            for i, s in enumerate(stages):
                self.assertEqual(Fraction(s["rate_in"]) * s["P"] / s["Q"], s["rate_out"], "%s stage %d" % ((src, tgt), i))
                if i:
                    self.assertEqual(stages[i - 1]["rate_out"], s["rate_in"])
                want = {HB_UP: (2, 1), DFT_UP2: (2, 1), HB_DOWN: (1, 2), DFT: (1, 1)}.get(s["kind"])
                if want:
                    self.assertEqual((s["P"], s["Q"]), want, "%s %s" % ((src, tgt), s["kind"]))
                prod *= Fraction(s["P"], s["Q"])
            self.assertEqual(prod, Fraction(tgt, src))

    # TA1: for ALL 272 pairs the row equals the placement law re-derived in this file from the header's PLACEMENT paragraph
    #      (up: dft_up2 at src, poly, then k halfband_up with k the largest >= 1 keeping tgt/2^k integral and >= 2 min;
    #      down: halfband_down while rateIn/2 >= 2 min, then dft_lowpass if rateIn >= 2 min else dft_up2, then the poly);
    #      and no stage boundary rate falls below min(src, tgt), and every halfband's LOW rate is >= 2 min(src, tgt).
    # TA2: a boundary below the carried band's Nyquist low-passes the music itself; a halfband too close to the band edge
    #      is a knife-edge filter (K up to 87) the cost model never priced.
    # TA3: placement ("no intermediate rate's Nyquist may fall below the carried band");
    #      header kHalfbandMaxRho = 1/4.
    def test_all_272_rows_follow_the_placement_law_and_no_rate_falls_below_the_lower_of_the_pair(self):
        for (src, tgt), stages in self.rows.items():
            self.assertEqual(self._tuples(stages), _expected_kinds(src, tgt), "%s" % ((src, tgt),))
            mn = min(src, tgt)
            for s in stages:
                self.assertGreaterEqual(min(s["rate_in"], s["rate_out"]), mn, "%s" % ((src, tgt),))
                if s["kind"] in (HB_UP, HB_DOWN):
                    self.assertGreaterEqual(min(s["rate_in"], s["rate_out"]), 2 * mn, "%s halfband too close" % ((src, tgt),))

    # TA1: the six higher-rate-side pairs are exactly [dft stage, poly] with NO halfband and no generic kind, rows
    #      pinned verbatim; and across all 272 rows the kind set contains neither a generic_up2/generic_down2 nor a
    #      dft_post_upN kind (the absence is the witness).
    # TA2: a halfband at the carried band's own Nyquist is -6 dB at the edge by construction (measured -7.6 dB ALIT): the
    #      listener loses the top of the band.
    # TA3: no generic 2/1 kind exists; a halfband at the carried band's own Nyquist is not built.
    def test_the_six_f_rs_t_pairs_carry_no_halfband_and_no_generic_stage_exists(self):
        self.assertEqual(len(F_RS_T_SIX), 6)
        for pair, want in F_RS_T_SIX.items():
            self.assertEqual(self._tuples(self.rows[pair]), want, "%s" % (pair,))
        seen = {s["kind"] for stages in self.rows.values() for s in stages}
        self.assertEqual(seen, KINDS)
        self.assertFalse(any("generic" in k or "post" in k for k in seen))   # dft_upn is the named post stage, not a "post_upN"/"generic" kind

    # TA1: every real poly's Lp equals ceil(N / P), N = Kaiser's length at kPolyAttenDb = 270 dB (the poly's OWN attenuation; the dft stages stay at
    #      250) for the design transition W / (P * rateIn)
    #      cycles per prototype sample, W = Fs - min(0.96, kAudioEdge) nl, Fs = rateIn - g nl, g = 0.98 (the transition-image placement, t = 0.50; the
    #      roll-off retired), computed here from first principles. POSITIVE CONTROLS inside the test: the RETIRED law (W = (Fs - 0.96 nl) / (1 - 0.1710))
    #      and the g = 1 placement would each give a different Lp on at least one row, so a generator that kept the roll-off or ignored the placement would
    #      fail; the rows agree with the current law on ALL of them.
    # TA2: Lp is the stopband quality at the oversampled rate; a shorter table lets the dft stage's stopband image through,
    #      a longer one is cost for nothing.
    # TA3: header ROW FORMAT kPoly.
    def test_poly_lp_follows_kaiser_length_for_the_oversampled_transition(self):
        n_checked = 0
        differs_from_v2_placement = 0
        differs_from_retired_rolloff_law = 0
        differs_from_a250 = 0   # POSITIVE CONTROL: the poly at the dft stages' 250 dB gives another Lp on some row
        for (src, tgt), stages in self.rows.items():
            nl2 = min(src, tgt)
            for s in stages:
                if s["kind"] != POLY or s["P"] == 1:
                    continue
                _, width, _ = _poly_design(s["rate_in"], nl2, s["P"])
                want = math.ceil(_kaiser_length(POLY_A_DB, width) / s["P"])
                self.assertEqual(s["lp"], want, "%s: Lp %s vs Kaiser %s" % ((src, tgt), s["lp"], want))
                retired_rolloff_width = ((s["rate_in"] - POLY_EDGE_G * nl2 - DFT_PASS_EDGE * nl2) / 0.829) / (s["P"] * s["rate_in"])   # the retired roll-off law (x = 0.1710)
                v2_width = (s["rate_in"] - nl2) / (s["P"] * s["rate_in"])
                if math.ceil(_kaiser_length(POLY_A_DB, retired_rolloff_width) / s["P"]) != want:
                    differs_from_retired_rolloff_law += 1
                if math.ceil(_kaiser_length(POLY_A_DB, v2_width) / s["P"]) != want:
                    differs_from_v2_placement += 1
                if math.ceil(_kaiser_length(A_DB, width) / s["P"]) != want:
                    differs_from_a250 += 1
                n_checked += 1
        self.assertEqual(n_checked, 227 - 63)
        self.assertGreater(differs_from_v2_placement, 0, "vacuous: the placement changes no row's Lp, so this test cannot see it")
        self.assertGreater(differs_from_retired_rolloff_law, 0, "vacuous: retiring the roll-off changes no row's Lp, so this test cannot see it")
        self.assertGreater(differs_from_a250, 0, "vacuous: the 270 dB poly lever changes no row's Lp, so this test cannot see it")

    # TA1: every dft stage's tap count is the smallest odd length >= Kaiser's N for the transition
    #      (1 - 0.96) * (min(src, tgt) / 2) / rate_out at A = kDesignAttenDb = 250 dB (mode 0's rows), and its block is 4 x the next power of two >= taps (min 1024).
    # TA2: the dft stage is the sharp filter; an even length shifts the impulse by half a sample (breaks the zero time offset), a short one
    #      leaks the stopband.
    # TA3: odd prototype length -> zero time offset; header ROW FORMAT kDftUp2 ("taps (odd)", the generator's block rule: DFT_BLOCK_FACTOR 4, DFT_BLOCK_MIN 1024).
    def test_dft_taps_are_odd_kaiser_length_and_block_is_four_times_the_power_of_two(self):
        for (src, tgt), stages in self.rows.items():
            for s in stages:
                if s["kind"] not in (DFT, DFT_UP2):
                    continue
                width = (1.0 - DFT_PASS_EDGE) * (min(src, tgt) / 2.0) / s["rate_out"]
                n = math.ceil(_kaiser_length(A_DB, width))
                n += (n % 2 == 0)
                self.assertEqual(s["taps"], n, "%s taps" % ((src, tgt),))
                self.assertEqual(s["taps"] % 2, 1)
                block = max(1024, 4 * (1 << (s["taps"] - 1).bit_length()))
                self.assertEqual(s["block"], block, "%s block" % ((src, tgt),))

    # TA1: the ENGINE column (resampler_cascade.h EngineKind, header "engine") of every stage of every pair in EVERY mode follows the rule re-derived here:
    #      the dft kinds (dft_lowpass, dft_up2, dft_upn) run on the overlap-save engine (2); a pure-decimator poly (P == 1) on engine 3; a real poly
    #      on the dense polyphase engine (1); a halfband on the SYMMETRIC engine (0) in the linear modes (0, 3) and on the DENSE engine (1) in
    #      the minimum-phase modes (1, 2: a minimum-phase halfband has no symmetry). The JSON twin and the C++ header's rows are one emission.
    # TA2: the engine is the cost the listener's phone pays and the arithmetic their DAC receives; a halfband mislabelled symmetric in a minimum-phase mode
    #      would be run as if it had a centre it does not have (a broken filter, not a slow one).
    # TA3: PlanStage.engine; resampler_cascade.h "EngineKind values equal the rows' engine column".
    def test_the_engine_column_follows_the_rule_in_every_mode(self):
        seen = set()
        for mode in (0, 1, 2, 3):
            for pair, stages in self.mode_rows[mode].items():
                for st in stages:
                    if st["kind"] in (DFT, DFT_UP2, DFT_UPN):
                        want = ENGINE_OVERLAP_SAVE
                    elif st["kind"] == POLY:
                        want = ENGINE_PURE_DECIMATOR if st["P"] == 1 else ENGINE_DENSE_POLY
                    else:
                        want = ENGINE_DENSE_POLY if MODE_MIN_PHASE[mode] else ENGINE_SYM_HALFBAND
                    self.assertEqual(st["engine"], want, "mode %d %s %s" % (mode, pair, st["kind"]))
                    seen.add((mode, st["kind"], st["engine"]))
        # POSITIVE CONTROL of the witness: a halfband appears on BOTH engines (symmetric in modes 0/3, dense in 1/2), so the rule is exercised
        self.assertIn((0, HB_UP, ENGINE_SYM_HALFBAND), seen)
        self.assertIn((1, HB_UP, ENGINE_DENSE_POLY), seen)
        self.assertIn((2, HB_DOWN, ENGINE_DENSE_POLY), seen)
        self.assertIn((3, HB_DOWN, ENGINE_SYM_HALFBAND), seen)

    # TA1: the four modes differ ONLY where the design says: for every pair the stage list (kinds, P, Q, rates) is identical across the four modes; MINIMUM_PHASE's
    #      rows equal MATHEMATICAL's field for field except the engine of the halfbands; the dft stage of each mode has the odd Kaiser length at A = 250 dB (APODIZING: block-bounded 270) for the
    #      mode's own edge (0.96 / 0.96 / 0.90 / 0.98 of the lower Nyquist), its block 4 x the next power of two (min 1024), its cut (1 + edge) nl / rate_in; the
    #      halfbands and the pure decimators are the SAME rows in every mode, and so are the dft_upn stages but for APODIZING's capped taps/beta (placed from nl alone).
    # TA2: a listener's mode choice must change the filter's edge and its phase character, nothing else (APODIZING's 0.90 is the relaxed band;
    #      BRICKWALL's 0.98 the sharpest): a stray difference elsewhere is an unreviewed filter.
    # TA3: rows for all four modes; MODE_PASS_EDGE; resampler_cascade.h "Modes".
    def test_the_modes_differ_only_in_the_dft_edge_and_the_halfband_engine(self):
        for pair in PAIRS:
            base = self.mode_rows[0][pair]
            for mode in (1, 2, 3):
                other = self.mode_rows[mode][pair]
                self.assertEqual(self._tuples(base), self._tuples(other), "mode %d %s: the stage list moved" % (mode, pair))
            for mode in (0, 1, 2, 3):
                edge = MODE_EDGE[mode]
                nl = min(pair) / 2.0
                for st in self.mode_rows[mode][pair]:
                    if st["kind"] in (DFT, DFT_UP2):
                        width = 2.0 * math.pi * (1.0 - edge) * nl / st["rate_out"]
                        taps, atten, capped = _dft_design(width, DFT_CAP_APODIZING if mode == 2 else A_DB, 1024)
                        self.assertEqual(st["taps"], taps, "mode %d %s dft taps" % (mode, pair))
                        self.assertEqual(bool(st["capped"]), capped, "mode %d %s dft capped" % (mode, pair))
                        self.assertAlmostEqual(st["atten"], atten, places=9, msg="mode %d %s dft atten" % (mode, pair))
                        self.assertEqual(st["block"], max(1024, 4 * _pow2_ceil(_odd(_kaiser_length(A_DB, width / (2.0 * math.pi))))), "mode %d %s dft block (R3 changes none)" % (mode, pair))
                        self.assertAlmostEqual(st["cut"], (1.0 + edge) * nl / st["rate_in"], places=12, msg="mode %d %s dft cut" % (mode, pair))
                    elif st["kind"] in (HB_UP, HB_DOWN, DFT_UPN) or (st["kind"] == POLY and st["P"] == 1):
                        ref = [x for x in base if (x["kind"], x["rate_in"]) == (st["kind"], st["rate_in"])][0]
                        for key in ("lp", "cut", "taps", "block", "beta"):
                            if st["kind"] == DFT_UPN and mode == 2 and key in ("taps", "beta"):
                                continue   # APODIZING's kDftUpN is block-bounded to the 270 dB cap (taps and beta follow it; pinned in the DftUpN test)
                            self.assertEqual(st[key], ref[key], "mode %d %s %s %s differs from mode 0" % (mode, pair, st["kind"], key))
            m1 = self.mode_rows[1][pair]
            for a, b in zip(base, m1):
                for key in ("kind", "P", "Q", "rate_in", "rate_out", "lp", "cut", "beta", "taps", "block"):
                    self.assertEqual(a[key], b[key], "MINIMUM_PHASE %s %s %s differs from MATHEMATICAL" % (pair, a["kind"], key))
        # POSITIVE CONTROL: the edges really differ (the dft taps of 44.1 -> 48 are four different lengths over the modes 0.96 / 0.96 / 0.90 / 0.98)
        taps = [[s for s in self.mode_rows[m][(44100, 48000)] if s["kind"] == DFT_UP2][0]["taps"] for m in (0, 1, 2, 3)]
        self.assertEqual(taps[0], taps[1])
        self.assertEqual(len({taps[0], taps[2], taps[3]}), 3, taps)
        self.assertLess(taps[2], taps[0])
        self.assertGreater(taps[3], taps[0])

    # TA1: THE DftUpN RULE. For all 272 pairs, in every mode: a pair carries a dft_upn stage IFF it is an up pair whose octave count k (the largest k with tgt / 2^k integral and
    #      >= 2 min(src, tgt)) is at least 3 -- exactly 33 pairs of S -- and then ONE stage replaces its k halfbands: P = 2^k, Q = 1, rate_out = tgt, rate_in = the
    #      poly's output (or the dft's, where no poly), taps the odd Kaiser length at A = 250 dB (mode 2: the 270 cap inside the 250 dB block) for the width 2 pi (rate_in - nl - nl) / rate_out (flat to nl, stopband
    #      from rate_in - nl), block max(1024 P, 4 x next power of two), cut = (nl + (rate_in - nl)) / rate_in = 1, engine 2; up pairs of k = 1, 2 keep their halfbands
    #      (no dft_upn); down pairs never carry one.
    # TA2: a listener at 11.025 -> 768 kHz pays the block latency of ONE long overlap-save stage instead of five cascaded halfbands (10-45 ms more, fewer ns); a
    #      rule that fired on the wrong pairs would add that latency to pairs that did not need it, or leave the high-rate family on the dearer chain.
    # TA3: kDftUpN, kDftUpNMinOctaves = 3; header ROW FORMAT kDftUpN.
    def test_the_dft_upn_rule_fires_on_exactly_the_up_pairs_of_three_octaves_or_more(self):
        n_upn = 0
        k_hist = {}
        for mode in (0, 1, 2, 3):
            for (src, tgt), stages in self.mode_rows[mode].items():
                mn = min(src, tgt)
                k = 0
                if tgt > src:
                    while tgt % (1 << (k + 1)) == 0 and tgt // (1 << (k + 1)) >= 2 * mn:
                        k += 1
                upn = [s for s in stages if s["kind"] == DFT_UPN]
                hb_up = [s for s in stages if s["kind"] == HB_UP]
                where = "mode %d %s (k=%d)" % (mode, (src, tgt), k)
                if tgt > src and k >= UPN_MIN_OCTAVES:
                    self.assertEqual(len(upn), 1, where)
                    self.assertEqual(hb_up, [], where + ": the halfbands are replaced")
                    u = upn[0]
                    nl = mn / 2.0
                    self.assertEqual((u["P"], u["Q"], u["rate_out"]), (1 << k, 1, tgt), where)
                    self.assertEqual(u["rate_in"] * (1 << k), tgt, where)
                    self.assertEqual(u["engine"], ENGINE_OVERLAP_SAVE, where)
                    f_stop = u["rate_in"] - nl
                    width = (f_stop - nl) / tgt
                    taps, _, capped = _dft_design(2.0 * math.pi * width, DFT_CAP_APODIZING if mode == 2 else A_DB, 1024 * (1 << k))
                    self.assertEqual(u["taps"], taps, where + ": taps")
                    self.assertEqual(bool(u["capped"]), capped, where + ": capped")
                    self.assertEqual(u["block"], max(1024 * (1 << k), 4 * _pow2_ceil(_odd(_kaiser_length(A_DB, width)))), where + ": block (R3 changes none)")
                    self.assertAlmostEqual(u["cut"], (nl + f_stop) / u["rate_in"], places=12, msg=where + ": cut")
                    self.assertAlmostEqual(u["cut"], 1.0, places=12, msg=where + ": the stage's input Nyquist is its -6 dB point")
                    if mode == 0:
                        n_upn += 1
                        k_hist[k] = k_hist.get(k, 0) + 1
                else:
                    self.assertEqual(upn, [], where + ": no dft_upn outside up pairs of >= 3 octaves")
                    self.assertEqual(len(hb_up), k if tgt > src else 0, where + ": halfbands kept")
        self.assertEqual(n_upn, 33)
        self.assertGreater(len(k_hist), 1, "vacuous: only one octave count carries the stage")

    # TA1: every halfband row's design is re-derived here: rho = nl / (its low rate), K = ceil(((N - 1) - 2) / 4) with N - 1 = (A_h - 8) / (2.285 pi (1 - 2 rho)),
    #      A_h = A + kHalfbandMarginDb = 250 - 10 = 240 dB; lp == K, taps == 4K + 3, cut == 2 rho, beta == 0.1102 (A_h - 8.7), and rho <= 1/4 (the h12 class).
    #      POSITIVE CONTROL: at the previous margin (-30 dB, A_h = 220) at least one row's K would differ.
    # TA2: the halfbands carry the octave steps; a halfband designed 10 dB shallower than the dft stages would leave an image above the floors the harness struck.
    # TA3: kHalfbandMarginDb = -10, Ah = 240: the stopband sits >= 3 dB under the deepest peer line, ripple <= 1/5 of the strictest peer RIP; header kHalfbandMaxRho.
    def test_the_halfband_design_is_kaiser_at_the_dft_attenuation_plus_the_margin(self):
        a_h = A_DB + HALFBAND_MARGIN_DB
        self.assertEqual(a_h, 240.0)
        n = 0
        differs_at_old_margin = 0
        for mode in (0, 1, 2, 3):
            for pair, stages in self.mode_rows[mode].items():
                nl = min(pair) / 2.0
                for st in stages:
                    if st["kind"] not in (HB_UP, HB_DOWN):
                        continue
                    low = min(st["rate_in"], st["rate_out"])
                    rho = nl / low
                    self.assertLessEqual(rho, 0.25 + 1e-12, "mode %d %s" % (mode, pair))
                    width = math.pi * (1.0 - 2.0 * rho)
                    k = math.ceil((((a_h - 8.0) / (2.285 * width)) - 2.0) / 4.0)
                    self.assertEqual(st["lp"], k, "mode %d %s halfband at %d: K" % (mode, pair, st["rate_in"]))
                    self.assertEqual(st["taps"], 4 * k + 3)
                    self.assertAlmostEqual(st["cut"], 2.0 * rho, places=12)
                    self.assertAlmostEqual(st["beta"], 0.1102 * (a_h - 8.7), places=9)
                    old = math.ceil((((A_DB - 30.0 - 8.0) / (2.285 * width)) - 2.0) / 4.0)
                    differs_at_old_margin += (old != k)
                    n += 1
        self.assertEqual(n, 4 * (68 + 188))
        self.assertGreater(differs_at_old_margin, 0, "vacuous: the margin changes no row's K")

    # TA1: the constants header (resampler_design_constants.generated.h) equals the generator's constants -- every `constexpr` it carries equals the generator module's own
    #      value (kDesignAttenDb 250, kPolyAttenDb 270, kHalfbandMarginDb -10, kDftPassEdge{Mathematical,MinimumPhase,Apodizing,Brickwall} 0.96 / 0.96 / 0.90 / 0.98,
    #      kDftUpNMinOctaves 3, kDftUpNPassEdge 1, kDftInputFftMin 1024, the placement (0.50), Kaiser and block constants, kDftAttenCapApodizing 270, the min-phase NFFT multiples and the F_hi floor (kMinPhaseFloorBelowStopbandDb 23 and the factor 10^(-23/20), pinned here as independent literals; the kappa and optimism constants are RETIRED and asserted absent), kDesignSchema 7; the roll-off constants are RETIRED), AND this file's independently
    #      written literals agree with the header: the header is the one source, neither side drifted.
    # TA2: the C++ cascade reads ONLY this header; a constant that differed from the generator's would be a filter designed by one rule and judged by another.
    # TA3: the constants header; the generator's plan() and the C++ buildStages() are the two spellings of ONE rule.
    def test_the_constants_header_equals_the_generators_constants(self):
        import importlib.util
        spec = importlib.util.spec_from_file_location("resampler_filter_design_under_test", GENERATOR)
        gen = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(gen)
        pairs = {
            "kDesignSchema": gen.SCHEMA, "kDesignAttenDb": gen.DESIGN_ATTEN_DB, "kPolyAttenDb": gen.POLY_ATTEN_DB,
            "kKaiserBetaSlope": gen.KAISER_BETA_SLOPE, "kKaiserBetaOffset": gen.KAISER_BETA_OFFSET,
            "kKaiserLenOffset": gen.KAISER_LEN_OFFSET, "kKaiserLenSlope": gen.KAISER_LEN_SLOPE,
            "kHalfbandMarginDb": gen.HALFBAND_MARGIN_DB,
            "kDftPassEdgeMathematical": gen.MODE_PASS_EDGE[0], "kDftPassEdgeMinimumPhase": gen.MODE_PASS_EDGE[1],
            "kDftPassEdgeApodizing": gen.MODE_PASS_EDGE[2], "kDftPassEdgeBrickwall": gen.MODE_PASS_EDGE[3],
            "kDftBlockFactor": gen.DFT_BLOCK_FACTOR, "kDftBlockMin": gen.DFT_BLOCK_MIN, "kPolyMinRateRatio": gen.POLY_MIN_RATE_RATIO,
            "kPolyImageIntoTransition": gen.POLY_IMAGE_INTO_TRANSITION, "kHalfbandMaxRho": gen.HALFBAND_MAX_RHO,
            "kDftAttenCapApodizing": gen.DFT_ATTEN_CAP_APODIZING,
            "kMinPhaseNfftMultiple": gen.MINPHASE_NFFT_MULTIPLE, "kMinPhaseNfftMultipleDft": gen.MINPHASE_NFFT_MULTIPLE_DFT,
            "kMinPhaseNfftMultiplePoly": gen.MINPHASE_NFFT_MULTIPLE_POLY, "kMinPhaseNfftMin": gen.MINPHASE_NFFT_MIN,
            "kMinPhaseNfftPolySoftMax": gen.MINPHASE_NFFT_POLY_SOFT_MAX, "kNepersPerDb": gen.NEPERS_PER_DB,
            "kMinPhaseFloorBelowStopbandDb": gen.MINPHASE_FLOOR_BELOW_STOPBAND_DB, "kMinPhaseFloorBelowStopband": gen.MINPHASE_FLOOR_BELOW_STOPBAND,
            "kRoundoffUnitSquared": gen.ROUNDOFF_UNIT_SQUARED,
            "kDftUpNMinOctaves": gen.DFT_UPN_MIN_OCTAVES, "kDftUpNPassEdge": gen.DFT_UPN_PASS_EDGE, "kDftInputFftMin": gen.DFT_INPUT_FFT_MIN,
        }
        for name, want in pairs.items():
            self.assertEqual(_const(name), float(want), name)
        # this file's own literals (written independently of the generator)
        literals = {"kDesignSchema": 7, "kDftAttenCapApodizing": DFT_CAP_APODIZING, "kMinPhaseNfftMultiple": 16, "kMinPhaseNfftMultipleDft": 64, "kMinPhaseNfftMultiplePoly": 32,
                    "kMinPhaseNfftMin": 16384, "kMinPhaseNfftPolySoftMax": 1 << 20, "kNepersPerDb": math.log(10.0) / 20.0, "kMinPhaseFloorBelowStopbandDb": 23.0, "kRoundoffUnitSquared": 2.0 ** -106, "kDesignAttenDb": A_DB, "kPolyAttenDb": POLY_A_DB, "kHalfbandMarginDb": HALFBAND_MARGIN_DB,
                    "kDftPassEdgeMathematical": 0.96, "kDftPassEdgeMinimumPhase": 0.96, "kDftPassEdgeApodizing": 0.90, "kDftPassEdgeBrickwall": 0.98,
                    "kDftUpNMinOctaves": UPN_MIN_OCTAVES, "kDftUpNPassEdge": 1.0, "kDftInputFftMin": 1024, "kDftBlockMin": 1024, "kDftBlockFactor": 4,
                    "kPolyMinRateRatio": 2, "kPolyImageIntoTransition": 0.50, "kHalfbandMaxRho": 0.25}
        for name, want in literals.items():
            self.assertEqual(_const(name), float(want), name)
        # the F_hi factor 10^(-23/20), an independent literal (0.0707945784384138; math.pow agrees to 2 ulp: the header carries resampler_trig::exp's bits)
        self.assertLessEqual(abs(_const("kMinPhaseFloorBelowStopband") - 0.0707945784384138) / 0.0707945784384138, 3e-16)
        self.assertLessEqual(abs(_const("kMinPhaseFloorBelowStopband") - 10.0 ** (-23.0 / 20.0)) / 0.0707945784384138, 3e-16)
        # the retired constants are GONE from the header (kappa per kind, the optimism figures)
        hdr = _read(CONSTANTS).decode("utf-8")
        for gone in ("kMinPhaseFloorCoef", "kMinPhaseOptimismDb"):
            self.assertNotIn(gone, hdr, gone + " is retired (G3, F_hi)")
        # every constant the header declares is covered by one of the two tables above (a new constant must be pinned here, deliberately)
        import re
        declared = set(re.findall(r"constexpr\s+(?:double|int)\s+(k\w+)\s*=", _read(CONSTANTS).decode("utf-8")))
        self.assertEqual(declared - set(pairs) - {"kAudioEdge"}, set(), "constants the header declares that this file does not pin")
        self.assertAlmostEqual(_const("kAudioEdge"), 20000.0 / 22050.0, places=15)

    # TA1: POSITIVE CONTROL for the constants header's acceptance: --check-tables covers it. After flipping one byte of the emitted constants header --check-tables exits exactly
    #      1; the original bytes are restored in `finally` and the check passes again.
    # TA2: proves a hand-edited design constant cannot slip past the generator, so "the generator is the one source" means something.
    # TA3: the constants header is emitted by --emit and diffed by --check-tables.
    def test_positive_control_check_tables_sees_a_perturbed_constants_header(self):
        self.assertEqual(_run("--emit").returncode, 0)
        original = _read(CONSTANTS)
        self.assertGreater(len(original), 64)
        perturbed = bytearray(original)
        perturbed[len(perturbed) - 80] ^= 0x01
        try:
            with open(CONSTANTS, "wb") as f:
                f.write(perturbed)
            r = _run("--check-tables")
            self.assertEqual(r.returncode, 1, "expected exit 1 on a perturbed constants header, got %d" % r.returncode)
        finally:
            with open(CONSTANTS, "wb") as f:
                f.write(original)
        self.assertEqual(_run("--check-tables").returncode, 0)

    # TA1: two consecutive --emit runs produce byte-identical header and JSON (and both are non-empty).
    # TA2: a non-deterministic generator makes --check-tables flap and the committed rows untrustworthy.
    # TA3: one acceptance home, the --emit/--check-tables pattern.
    def test_emit_is_deterministic(self):
        self.assertEqual(_run("--emit").returncode, 0)
        a = (_read(HEADER), _read(ROWS_JSON))
        self.assertEqual(_run("--emit").returncode, 0)
        b = (_read(HEADER), _read(ROWS_JSON))
        self.assertEqual(a, b)
        self.assertTrue(len(a[0]) > 0 and len(a[1]) > 0)

    # TA1: --check-tables exits 0 on a fresh --emit.
    # TA2: a header that drifts from the generator is a plan table no one derived; the C++ rule is checked against it.
    # TA3: the generator's rows are check-pinned.
    def test_check_tables_passes_on_a_fresh_emit(self):
        self.assertEqual(_run("--emit").returncode, 0)
        r = _run("--check-tables")
        self.assertEqual(r.returncode, 0, r.stdout[-1500:] + r.stderr[-1500:])

    # TA1: POSITIVE CONTROL. After flipping one byte of the emitted header --check-tables exits exactly 1; the original
    #      bytes are restored in `finally`, and the check passes again after the restore.
    # TA2: proves the byte-diff can see a drifted header, so the green result above means something.
    # TA3: the PositiveControl_ precedent (withoutReset_staleContentServed_demonstratesHazard).
    def test_positive_control_check_tables_fails_exit_1_on_a_one_byte_perturbation(self):
        self.assertEqual(_run("--emit").returncode, 0)
        original = _read(HEADER)
        self.assertGreater(len(original), 64)
        perturbed = bytearray(original)
        perturbed[len(perturbed) // 2] ^= 0x01
        try:
            with open(HEADER, "wb") as f:
                f.write(perturbed)
            r = _run("--check-tables")
            self.assertEqual(r.returncode, 1, "expected exit 1 on a perturbed header, got %d" % r.returncode)
        finally:
            with open(HEADER, "wb") as f:
                f.write(original)
        self.assertEqual(_run("--check-tables").returncode, 0)

    # TA1: the header's kPairCount / kMaxStages / kPlanSchema constants equal the JSON's (272 / max stage count / 3), and the
    #      header text carries one PlanRow per pair of S (the C++ array and the JSON twin describe the same table).
    # TA2: a header whose constants drift from its rows overruns or truncates the C++ array the plan loader walks.
    # TA3: the header and the JSON twin are one acceptance home; ResamplerPlanRows bound in resampler_tests.cpp.
    def test_header_constants_agree_with_the_json_twin(self):
        text = _read(HEADER).decode("utf-8")
        max_stages = max(len(v) for v in self.rows.values())

        def const(name):
            for line in text.splitlines():
                if line.startswith("constexpr int") and (" " + name + " ") in line:
                    return int(line.split("=")[1].strip().rstrip(";"))
            self.fail("constant %s missing from the header" % name)

        self.assertEqual(const("kPairCount"), 272)
        self.assertEqual(const("kPlanSchema"), 7)
        self.assertEqual(const("kModeCount"), 4)
        for m in range(4):
            self.assertIn("constexpr PlanRow kPlanRowsMode%d[kPairCount]" % m, text)
        self.assertIn("kPlanRowsByMode[kModeCount] = {kPlanRowsMode0, kPlanRowsMode1, kPlanRowsMode2, kPlanRowsMode3}", text)
        self.assertIn("constexpr double kDftPassEdge = kDftPassEdgeMathematical;", text)
        self.assertEqual(const("kMaxStages"), max_stages)
        self.assertEqual(self.raw["summary"]["pairs"], 272)

    # TA1: THE POLY'S STOPBAND SITS 0.50 OF THE WAY INTO THE DFT STAGE'S TRANSITION BAND (POLY_IMAGE_INTO_TRANSITION). The poly's
    #      stopband starts at Fs = rateIn - g nl, g = Fp1 + t (Fs1 - Fp1), Fp1 = the dft pass edge, Fs1 = 1 (the dft stopband start, in nl units), t = 0.50.
    #      Evaluated here with Fp1 = 0.96 and Fs1 = 1 it is 0.98; the test asserts (a) the header's kPolyImageIntoTransition is
    #      0.50, kDftPassEdge 0.96 and kDesignAttenDb 250 (parsed from the text), and the JSON design records the same; (b) the
    #      expression g = pass + 0.50 (1 - pass) equals 0.98 to 1e-15; (c) the 44.1 -> 48 poly (P = 80, Q = 147 at
    #      88.2 kHz) has its stopband start Fs = rateIn - g nl = 66591.0 Hz (the g = 1 placement would put it at 66150 Hz); (d) the
    #      placement reaches the rows: moving only g to 1 would change the Lp or the cut of at least one real poly under the current law (the Lp law
    #      is pinned by test_poly_lp_follows_kaiser_length_for_the_oversampled_transition, the retired roll-off by test_poly_rolloff_*).
    # TA2: the poly's stopband edge sets how much of the dft stage's transition-band image the poly must itself reject: placed
    #      nearer the dft stage's pass edge, the image floor rises (measured: E2 8 -> 24 STOP falls to -204 dB at t = 0, against -216), a grit near the top of the band;
    #      placed nearer its stopband, the poly narrows and lengthens (cost the listener's battery pays) for no gain past the dft stage's own stopband leak (the minimality is
    #      test_the_placement_is_the_smallest_two_decimal_t).
    # TA3: the generator and the header are one acceptance home.
    def test_poly_stopband_is_placed_point_five_zero_into_the_dft_transition_band(self):
        dconst = _const   # the constants header is the ONE source: the rows header only `using`s them

        self.assertEqual(dconst("kPolyImageIntoTransition"), POLY_IMAGE_INTO_TRANSITION)
        self.assertEqual(dconst("kDftPassEdgeMathematical"), DFT_PASS_EDGE)
        self.assertEqual(dconst("kDesignAttenDb"), A_DB)
        self.assertEqual(self.raw["design"]["poly_image_into_transition"], POLY_IMAGE_INTO_TRANSITION)
        self.assertEqual(self.raw["design"]["minphase_floor_below_stopband_db"], 23.0)
        self.assertEqual(self.raw["design"]["design_atten_db"], A_DB)
        fp1, fs1 = DFT_PASS_EDGE, 1.0
        self.assertAlmostEqual(fp1 + (fs1 - fp1) * 0.50, 0.98, places=15)
        self.assertAlmostEqual(POLY_EDGE_G, 0.98, places=15)
        # (c) the stopband start of the 44.1 -> 48 poly (P = 80, Q = 147 at 88.2 kHz): Fs = rateIn - g nl = 66591.0 Hz (g = 1: 66150 Hz; t = 0.7: 66414.6 Hz)
        poly = [st for st in self.rows[(44100, 48000)] if st["kind"] == POLY][0]
        self.assertEqual((poly["P"], poly["Q"], poly["rate_in"]), (80, 147, 88200))
        self.assertAlmostEqual(88200 - POLY_EDGE_G * 22050.0, 66591.0, places=6)
        self.assertAlmostEqual(88200 - 1.0 * 22050.0, 66150.0, places=6)
        # (d) the placement reaches every poly row: moving only g (to 1) changes some row's Lp or cut under the no-roll-off law
        moved = 0
        for (src, tgt), stages in self.rows.items():
            for st in stages:
                if st["kind"] == POLY and st["P"] != 1:
                    nl = min(src, tgt) / 2.0
                    w1 = (st["rate_in"] - nl) - min(DFT_PASS_EDGE, AUDIO_EDGE) * nl
                    lp1 = math.ceil(_kaiser_length(A_DB, (w1 / st["rate_in"]) / st["P"]) / st["P"])
                    cut1 = 2.0 * ((st["rate_in"] - nl) - w1 / 2.0) / min(st["rate_in"], st["rate_out"])
                    if lp1 != st["lp"] or abs(cut1 - st["cut"]) > 1e-6:   # Lp is quantised by ceil; the cut carries g continuously
                        moved += 1
        self.assertGreater(moved, 0, "vacuous: g = 1 gives the same Lp on every row")

    # TA1: THE POLY HAS NO ROLL-OFF ALLOWANCE. Asserted: (a) the constants header and the JSON design
    #      carry no roll-off constant; (b) for the 44.1 -> 48 poly, by hand: Fs = 88200 - 0.98 x 22050 = 66591.0 Hz, the poly is flat to Fp = min(0.96, 20000/22050) nl = 20000 Hz,
    #      W = Fs - Fp = 46591.0 Hz, width = W / (80 x 88200) = 0.0066030 cycles per prototype sample, Kaiser N = 2765 at 270 dB, Lp = ceil(2765 / 80) = 35 and
    #      cut = 2 (Fs - W / 2) / min(rateIn, rateOut) = 2 x 43295.5 / 48000 = 1.80398; (c) on EVERY real poly the row's cut equals 2 x centre / min(rateIn, rateOut) with the
    #      centre from the same first-principles design, to 1e-9; (d) the pure decimators (P = 1) carry cut 0.
    # TA2: the poly's passband is where the composite's flatness is made or lost: a Kaiser prototype at 270 dB is 2.7e-13 dB off unity at its edge, so the flat edge is the audio edge
    #      and the converted track's top octave is not dulled by an allowance a Kaiser prototype at 270 dB does not need.
    # TA3: the generator and the header are one acceptance home.
    def test_poly_rolloff_is_retired_and_the_poly_is_flat_to_the_audio_edge(self):
        hdr = _read(CONSTANTS).decode("utf-8")
        self.assertNotIn("Rolloff", hdr)
        self.assertNotIn("rolloff", self.raw["design"])
        self.assertFalse([k for k in self.raw["design"] if "rolloff" in k])
        self.assertEqual(_const("kDesignAttenDb"), A_DB)
        poly = [st for st in self.rows[(44100, 48000)] if st["kind"] == POLY][0]
        w, width, centre = _poly_design(88200, 44100, 80)
        self.assertAlmostEqual(w, 46591.0, places=6)
        self.assertAlmostEqual(width, 0.0066030, places=7)
        self.assertEqual(math.ceil(_kaiser_length(POLY_A_DB, width)), 2765)
        self.assertEqual(poly["lp"], 35)
        self.assertEqual(poly["taps"], 35 * 80)
        self.assertAlmostEqual(2.0 * centre / 48000.0, 1.80398, places=5)
        checked = 0
        for row in self.raw["pairs"]:
            src, tgt = row["src"], row["tgt"]
            for st in row["stages"]:
                if st["kind"] != POLY:
                    continue
                if st["P"] == 1:
                    self.assertEqual(st["cut"], 0.0, "%s: pure decimator carries no cut" % ((src, tgt),))
                    continue
                _, _, c = _poly_design(st["rate_in"], min(src, tgt), st["P"])
                lower = min(st["rate_in"], st["rate_out"])
                self.assertAlmostEqual(st["cut"], 2.0 * c / lower, places=9, msg="%s: cut" % ((src, tgt),))
                checked += 1
        self.assertEqual(checked, 227 - 63)

    # TA1: the JSON twin's design.rules records the IMG / ALI geometry rule: it names the 12 kHz lower-Nyquist
    #      threshold, the 4x longer analysis segment and "begins AT nl"; its numbers equal metrics.py's LONG_SEGMENT_NL_HZ (12000)
    #      and LONG_SEGMENT_FACTOR (4), read from that file's text; the recorded dft pass edge equals this file's 0.96 and the
    #      recorded design attenuation equals A_DB.
    # TA2: a measurement geometry that reads the top tone's leakage as an image would call a clean cascade defective (or hide a
    #      defective one); the rule must travel with the rows it judges, not live only in a code comment.
    # TA3: the generator and the harness are one acceptance home; a measurement defect is cured
    #      in the measurement; header DESIGN CONSTANTS.
    def test_the_img_ali_geometry_rule_is_recorded_in_design_rules_and_matches_the_harness(self):
        design = self.raw["design"]
        rule = design["rules"]["img_ali_geometry"]
        for needle in ("12 kHz", "4x", "LONG_SEGMENT", "begins AT nl"):
            self.assertIn(needle, rule)
        metrics = _read(os.path.join(HERE, "metrics.py")).decode("utf-8")
        self.assertRegex(metrics, r"(?m)^LONG_SEGMENT_NL_HZ\s*=\s*12000\.0(?!\d)")
        self.assertRegex(metrics, r"(?m)^LONG_SEGMENT_FACTOR\s*=\s*4(?!\d)")
        self.assertEqual(design["dft_pass_edge"], DFT_PASS_EDGE)
        self.assertEqual(design["design_atten_db"], A_DB)
        for key in ("shape", "dft_stage", "poly_stage", "halfband", "f_rs_t", "placement_up", "placement_down", "ordering", "cost_model"):
            self.assertIn(key, design["rules"])


    # TA1: the stopEdge column (schema 7) equals this file's independently derived stopband edge, cycles per sample of the stage prototype's rate, in all four modes at all 272 pairs:
    #      dft_lowpass / dft_up2 nl / rate_out; dft_upn (rate_in - nl) / rate_out; poly (rate_in - g nl) / (P rate_in), g = edge + 0.50 (1 - edge); halfbands (low rate - nl) / (high rate);
    #      0 for a pure decimator. Relative 1e-12.
    # TA2: the minimum-phase floor of every E1/E2 stage is set from this edge; a wrong edge floors the stopband against the wrong level and either damages the stopband or leaves the
    #      cepstral nulls to ring in the minimum-phase modes.
    # TA3: F_hi: the stopband edge is passed to minimumPhase; the plan rows carry stopEdge, not the floor.
    def test_the_stop_edge_column_is_the_independent_stopband_edge(self):
        n = 0
        for mode in (0, 1, 2, 3):
            edge = MODE_EDGE[mode]
            for (src, tgt), stages in self.mode_rows[mode].items():
                nl = min(src, tgt) / 2.0
                for st in stages:
                    if st["kind"] == POLY and st["P"] == 1:
                        want = 0.0
                    elif st["kind"] in (DFT, DFT_UP2):
                        want = nl / st["rate_out"]
                    elif st["kind"] == DFT_UPN:
                        want = (st["rate_in"] - nl) / st["rate_out"]
                    elif st["kind"] == POLY:
                        want = (st["rate_in"] - (edge + POLY_IMAGE_INTO_TRANSITION * (1.0 - edge)) * nl) / (st["P"] * st["rate_in"])
                    else:
                        low = min(st["rate_in"], st["rate_out"])
                        want = (low - nl) / max(st["rate_in"], st["rate_out"])
                    got = float(st["stop_edge"])
                    self.assertLessEqual(abs(got - want), 1e-12 * max(want, 1e-300), "mode %d %s %s" % (mode, (src, tgt), st["kind"]))
                    n += 1
        self.assertGreater(n, 4 * 700)   # every stage of the four modes (725 filtering stages per mode plus the pure decimators)

    # TA1: the capped rule on the ROWS: in APODIZING a dft stage is `capped` exactly when Kaiser's odd length at the cap exceeds the room its ACTUAL block leaves (this file's _dft_design, block floor
    #      1024 / 1024 nn). Of the 305 APODIZING dft stages 21 are capped (a room of nextpow2(N(250)) - 1 would cap 27); the six stages that differ are exactly the kDftUpN
    #      rows 11025->192000, 11025->384000, 11025->768000, 22050->384000, 22050->768000, 44100->768000, which are uncapped at the cap (270) with the SAME block. No other mode has a capped stage.
    # TA2: those six large up-conversions would be built shallower than the block they already pay for allows; the actual-block rule gives the apodizing listener the full stopband at the same wait.
    # TA3: the cap changes no block size.
    def test_item_4_the_six_mislabelled_kdftupn_stages_are_uncapped_and_keep_their_blocks(self):
        old = new = total = 0
        moved = []
        for mode in (0, 1, 2, 3):
            for (src, tgt), stages in self.mode_rows[mode].items():
                nl = min(src, tgt) / 2.0
                for st in stages:
                    if st["kind"] not in (DFT, DFT_UP2, DFT_UPN):
                        continue
                    if st["kind"] == DFT_UPN:
                        width = 2.0 * math.pi * (st["rate_in"] - 2.0 * nl) / st["rate_out"]
                        floor = 1024 * st["P"]
                    else:
                        width = 2.0 * math.pi * (1.0 - MODE_EDGE[mode]) * nl / st["rate_out"]
                        floor = 1024
                    b250 = _pow2_ceil(_odd(_kaiser_length(A_DB, width / (2.0 * math.pi))))
                    len_cap = _odd(_kaiser_length(DFT_CAP_APODIZING if mode == 2 else A_DB, width / (2.0 * math.pi)))
                    binds, was = len_cap > max(b250, floor // 4) - 1, len_cap > b250 - 1
                    self.assertEqual(bool(st["capped"]), binds, "mode %d %s %s" % (mode, (src, tgt), st["kind"]))
                    self.assertEqual(st["block"], max(floor, 4 * b250), "mode %d %s %s: the block moved" % (mode, (src, tgt), st["kind"]))
                    if mode == 2:
                        total += 1
                        old += was
                        new += binds
                        if was and not binds:
                            moved.append((src, tgt))
                            self.assertEqual(st["atten"], DFT_CAP_APODIZING)
                            self.assertEqual(st["taps"], len_cap)
                    else:
                        self.assertFalse(st["capped"])
        self.assertEqual((total, old, new), (305, 27, 21))
        self.assertEqual(sorted(moved), sorted([(11025, 192000), (11025, 384000), (11025, 768000), (22050, 384000), (22050, 768000), (44100, 768000)]))

    # TA1: the cepstral FFT sizes of the rows (mp_nfft, modes 1 and 2; independent literals): the soft max is 2^20 (kMinPhaseNfftPolySoftMax); exactly TWO stages sit at 2^20, the
    #      11025->32000 poly (stage 1) in E1 and E2; every other stage is a power of two within [16384, 2^19]; the six E2 kDftUpN stages whose taps the actual-block rule grew sit at 32768 / 65536 / 131072 / 32768 / 65536 / 32768
    #      (11025->192000, 11025->384000, 11025->768000, 22050->384000, 22050->768000, 44100->768000); the linear modes carry 0.
    # TA2: the transform's size sets the build memory and time a minimum-phase conversion costs before the first sound; a stage silently doubled would blow the build ceiling on a phone.
    # TA3: the soft max 2^20 (48 MB); kBuildPeakCeilingBytes 48 MB lives in resampler_cascade.h (the generator does not emit it).
    def test_the_cepstral_fft_sizes_pin_the_two_moved_polys_and_the_six_item_4_stages(self):
        six = {(11025, 192000): 32768, (11025, 384000): 65536, (11025, 768000): 131072, (22050, 384000): 32768, (22050, 768000): 65536, (44100, 768000): 32768}
        top = 0
        for mode in (0, 1, 2, 3):
            for (src, tgt), stages in self.mode_rows[mode].items():
                for i, st in enumerate(stages):
                    n = int(st["mp_nfft"]) if "mp_nfft" in st and st["mp_nfft"] is not None else 0
                    if mode in (0, 3) or (st["kind"] == POLY and st["P"] == 1):
                        self.assertEqual(n, 0, "mode %d %s stage %d" % (mode, (src, tgt), i))
                        continue
                    self.assertTrue(16384 <= n <= (1 << 20) and (n & (n - 1)) == 0, "mode %d %s stage %d: %d" % (mode, (src, tgt), i, n))
                    if n == (1 << 20):
                        top += 1
                        self.assertEqual((src, tgt, i, st["kind"]), (11025, 32000, 1, POLY))
                    if mode == 2 and st["kind"] == DFT_UPN and (src, tgt) in six:
                        self.assertEqual(n, six[(src, tgt)], (src, tgt))
        self.assertEqual(top, 2)


    # TA1: the floor's two design INPUTS in the rows (schema 7), re-derived here from u = 2^-53, the stage accumulation counts and the rates, in all four modes at all 272 pairs: with fa = AUDIO_EDGE nl,
    #      out_noise = sqrt(sum_k u^2 m_k min(1, 2 fa / rate_out_k)) (m_k: a poly's Lp, a halfband's Lp + 1, a dft stage's 2 log2(block)), the same on every stage of the pair; alias_width = 2 fa / Rp
    #      (Rp: P x rate_in for a poly, the higher of the stage's two rates otherwise; 0.0 for a pure decimator); both to 1e-12 relative. The unit u^2 is the independent literal 2^-106.
    # TA2: the minimum-phase floor of every E1/E2 stage is judged on top of this arithmetic noise and over this window; a drifted input moves the floor of every minimum-phase filter silently.
    # TA3: F_hi: the plan rows carry the floor's inputs, not the floor.
    def test_the_floor_inputs_alias_width_and_out_noise_are_re_derived_from_u_and_the_rates(self):
        u2 = 2.0 ** -106
        n = 0
        for mode in (0, 1, 2, 3):
            for (src, tgt), stages in self.mode_rows[mode].items():
                nl = min(src, tgt) / 2.0
                fa = AUDIO_EDGE * nl
                l2 = 0.0
                for st in stages:
                    if st["kind"] in (DFT, DFT_UP2, DFT_UPN):
                        m = 2.0 * math.log2(st["block"])
                    elif st["kind"] == POLY:
                        m = float(st["lp"])
                    else:
                        m = float(st["lp"]) + 1.0
                    l2 += u2 * m * min(1.0, 2.0 * fa / st["rate_out"])
                want = math.sqrt(l2)
                for st in stages:
                    self.assertLessEqual(abs(float(st["out_noise"]) - want), 1e-12 * want, "mode %d %s out_noise" % (mode, (src, tgt)))
                    pure = st["kind"] == POLY and st["P"] == 1
                    rp = st["P"] * st["rate_in"] if st["kind"] == POLY else max(st["rate_in"], st["rate_out"])
                    aw = 0.0 if pure else 2.0 * fa / rp
                    self.assertLessEqual(abs(float(st["alias_width"]) - aw), 1e-12 * max(aw, 1e-300), "mode %d %s alias_width" % (mode, (src, tgt)))
                    n += 1
        self.assertGreater(n, 4 * 700)


TWIN_MAP = os.path.join(ROOT, "tools", "resampler_twin_map.json")
TWIN_LOOKBACK = 120  # lines above a cited range within which the named symbol must occur (its signature precedes its body)


def _twin_tokens(symbol):
    """The identifiers a twin-map `symbol` field names: split on ' / ' and ';', parenthetical notes dropped, the last identifier of each
    part (so 'PolyStage::process' names process, 'DsdOversampler::process (rational block)' names process); '(none)' names nothing."""
    import re
    out = []
    for part in re.split(r"\s*/\s*|;", symbol):
        part = re.sub(r"\(.*?\)", "", part).strip()
        if not part:
            continue
        ids = re.findall(r"[A-Za-z_][A-Za-z_0-9]*", part)
        if ids:
            out.append(ids[-1])
    return out


def _twin_sides(row):
    """The cited sides a twin-map row carries (cascade, shaped_bit, and any other side such as eq_synthesis): every dict member that names a file."""
    return [s for s, v in row.items() if isinstance(v, dict) and "file" in v]


def _twin_citation_failures(tmap):
    """Every (file, symbol, lines) citation of the map judged INDEPENDENTLY of the generator's own check_twin_map: the file exists, the
    line range lies inside it, each named identifier occurs somewhere in the file, and at least one named identifier occurs within
    the stated lines or TWIN_LOOKBACK lines above them. Returns a list of failure strings."""
    failures = []
    cache = {}

    def lines_of(rel):
        if rel not in cache:
            with open(os.path.join(ROOT, rel.replace("/", os.sep)), "r", encoding="utf-8") as fh:
                cache[rel] = fh.read().replace("\r\n", "\n").split("\n")
        return cache[rel]

    for kind in ("mirrored", "divergences"):
        for row in tmap[kind]:
            for side in _twin_sides(row):
                ref = row[side]
                where = "%s %s (%s %s lines %s)" % (kind, row["id"], side, ref["file"], ref["lines"])
                try:
                    src = lines_of(ref["file"])
                except OSError as e:
                    failures.append("%s: cannot read (%s)" % (where, e))
                    continue
                lo, hi = ref["lines"]
                if not (1 <= lo <= hi <= len(src)):
                    failures.append("%s: range outside the file (%d lines)" % (where, len(src)))
                    continue
                tokens = _twin_tokens(ref["symbol"])
                inside = "\n".join(src[lo - 1:hi])
                if not tokens:   # '(none)': the row declares there is no counterpart symbol; the range itself must still hold the probe
                    if ref["probe"] not in inside:
                        failures.append("%s: probe %r not in the range" % (where, ref["probe"]))
                    continue
                whole = "\n".join(src)
                missing = [t for t in tokens if t not in whole]
                if missing:
                    failures.append("%s: symbol(s) %s do not occur in the file" % (where, missing))
                else:
                    # A cited range is usually a function's BODY, so the symbol's own signature line precedes it: the symbol must occur in
                    # [lo - TWIN_LOOKBACK, hi] (at or just before the range, never after it, never far above it).
                    window = "\n".join(src[max(0, lo - 1 - TWIN_LOOKBACK):hi])
                    if not any(t in window for t in tokens):
                        failures.append("%s: none of %s occurs in the stated lines or the %d lines above them" % (where, tokens, TWIN_LOOKBACK))
    return failures


# ---------------------------------------------------------------------------------------------------------------------
# The placement rule, re-derived here from DESIGNED responses: the generator's stage designs and this file's own DTFT.
# ---------------------------------------------------------------------------------------------------------------------
def _atten_db(h, rate, freqs):
    """-20 log10 |H(f)| / |sum h| (positive dB) by the direct sum, double precision, chunked."""
    import numpy as np
    k = np.arange(h.size, dtype=float)
    s = abs(h.sum())
    out = np.empty(len(freqs))
    step = max(1, int(4000000 // h.size))
    for i in range(0, len(freqs), step):
        f = freqs[i:i + step]
        v = np.abs(np.exp(-2j * np.pi * np.outer(f / rate, k)) @ h) / s
        out[i:i + step] = -20.0 * np.log10(np.maximum(v, 1e-300))
    return out


def _dft_stop_atten_db(h, rate, nl):
    """S_dft = -20 log10 max |H(f)|/|H(0)| for f >= nl, by a >= 128x zero-padded transform (converged to 1e-5 dB against 32x and 512x)."""
    import numpy as np
    nfft = 1 << 18
    while nfft < 128 * h.size:
        nfft <<= 1
    spec = np.abs(np.fft.rfft(h, nfft)) / abs(h.sum())
    bins = np.arange(spec.size) * (rate / nfft)
    return -20.0 * math.log10(float(spec[bins >= nl].max()))


@unittest.skipUnless(os.path.exists(GENERATOR), "PENDING: tools/resampler_filter_design.py has not landed")
class PlacementRule(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        import importlib.util
        spec = importlib.util.spec_from_file_location("resampler_filter_design_placement", GENERATOR)
        cls.gen = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.gen)
        cls.t0 = _const("kPolyImageIntoTransition")

    def _prep(self, src, tgt, mode, points):
        import numpy as np
        g = self.gen
        g.POLY_IMAGE_INTO_TRANSITION = self.t0
        stages = g.plan(src, tgt, mode)
        idx = next((i for i, s in enumerate(stages) if s["kind"] == POLY and s["P"] > 1 and i > 0 and s["kind"] != DFT and stages[i - 1]["kind"] in g.DFT_KINDS), None)
        if idx is None:
            return None
        d = stages[idx - 1]
        nl = min(src, tgt) / 2.0
        edge = MODE_EDGE[mode]
        hd, rate_d = g.stage_taps(d)
        f = np.linspace(edge * nl, nl, points)
        return dict(src=src, tgt=tgt, mode=mode, edge=edge, nl=nl, f=f, a_dft=_atten_db(hd, rate_d, f), s=_dft_stop_atten_db(hd, rate_d, nl),
                    R=stages[idx]["rate_in"], P=stages[idx]["P"], Q=stages[idx]["Q"], low=min(src, tgt))

    def _composite(self, pr, t):
        g = self.gen
        g.POLY_IMAGE_INTO_TRANSITION = t
        try:
            st = g.poly_stage(pr["P"], pr["Q"], pr["R"], pr["R"] * pr["P"] // pr["Q"], pr["low"], pr["edge"])
            # the Engine's AS-BUILT poly: an even lp * p loses its last (zero-pad) tap, so the prototype is ODD; the generator's stage_taps would model the even one, a different filter
            m = st["taps"] - (1 if st["taps"] % 2 == 0 else 0)
            h = g.kaiser_sinc(m, st["cut"], max(st["P"], st["Q"]), st["beta"], float(st["P"]))
            return float((pr["a_dft"] + _atten_db(h, st["P"] * st["rate_in"], pr["R"] - pr["f"])).min())
        finally:
            g.POLY_IMAGE_INTO_TRANSITION = self.t0

    def _t_star(self, pr, tol=1e-5):
        if self._composite(pr, 0.0) >= pr["s"]:
            return 0.0
        lo, hi = 0.0, 1.0
        while hi - lo > tol:
            mid = 0.5 * (lo + hi)
            if self._composite(pr, mid) >= pr["s"]:
                hi = mid
            else:
                lo = mid
        return hi

    # TA1: THE PLACEMENT IS THE SMALLEST TWO-DECIMAL t. From the generator's stage geometry, the Engine's AS-BUILT poly prototype (an even lp * p loses its last zero-pad tap: ODD) built here with kaiser_sinc, and this file's own direct-sum DTFT (321 points over the dft transition band [edge nl, nl], 1281 for the binders):
    #      C(t) = min_f A_dft(f) + A_poly(R - f) against S_dft, the dft stage's own designed stopband attenuation (>= 128x zero-padded transform). Over a sample of (pair, mode) stages (the E2 80/147 binders
    #      11025->12000, 22050->24000, 44100->48000, the largest poly 11025->32000, 8000->44100, and one stage per other mode): (a) C(0.50) >= S_dft at EVERY stage; (b) C(0.49) < S_dft at the 80/147
    #      binders (so the 0.01 step down fails, at at least one stage); (c) the bisected t* of the 11025->12000 E2 binder (tolerance 1e-5) lies in (0.49, 0.50] and rounds UP to two decimals as 0.50, the
    #      emitted constant. TOLERANCE relied on: the generator's even-prototype model would give t* = 0.48988 (0.49); the Engine's as-built ODD poly gives C(0.49) - S_dft = -0.557 dB and C(0.50) - S_dft = +0.163 dB, so 0.50. The binder's margin at 0.50 is +0.163 dB; the reader's error is below 1e-6 dB (the direct DTFT) plus
    #      1e-5 dB (S, converged between 32x and 512x padding), 10000x smaller. VOX_G3_FULL=1 also runs all 656 stages (slow) and asserts max t* rounds up to the emitted t.
    # TA2: the poly's first image may be no louder than the leak the dft stage already has; below the minimal t an image of a transition-band component becomes the loudest leak of the stage pair (a grit a
    #      listener of the apodizing mode could hear at about -249 dB); above it the poly is longer (battery) for nothing.
    # TA3: the smallest t with C(t) >= T = S_dft, rounded up to two decimals.
    def test_the_placement_is_the_smallest_two_decimal_t(self):
        self.assertEqual(self.t0, 0.50)
        binders = [(11025, 12000, 2), (22050, 24000, 2), (44100, 48000, 2)]
        others = [(11025, 32000, 2), (8000, 44100, 2), (48000, 44100, 2), (11025, 12000, 1), (8000, 12000, 0), (8000, 12000, 3)]
        fails_below = 0
        for (s, r, m) in binders + others:
            pr = self._prep(s, r, m, 1281 if (s, r, m) in binders else 321)
            self.assertIsNotNone(pr, (s, r, m))
            c = self._composite(pr, self.t0)
            self.assertGreaterEqual(c, pr["s"], "C(0.50) < S_dft at %s mode %d: %.5f vs %.5f" % ((s, r), m, c, pr["s"]))
            if (s, r, m) in binders:
                self.assertLess(c - pr["s"], 0.3, "the binder is not tight at 0.50")
                if self._composite(pr, self.t0 - 0.01) < pr["s"]:
                    fails_below += 1
        self.assertEqual(fails_below, len(binders), "C(0.49) must fall under S_dft at every 80/147 binder")
        pr = self._prep(11025, 12000, 2, 321)
        ts = self._t_star(pr)
        self.assertGreater(ts, 0.49)
        self.assertLessEqual(ts, 0.50)
        self.assertEqual(math.ceil(ts * 100.0 - 1e-9) / 100.0, 0.50)

    @unittest.skipUnless(os.environ.get("VOX_G3_FULL") == "1", "set VOX_G3_FULL=1 for the 656-stage certificate (minutes)")
    def test_the_placement_certificate_over_all_656_poly_stages(self):
        tmax = 0.0
        for mode in (0, 1, 2, 3):
            for (s, r) in PAIRS:
                pr = self._prep(s, r, mode, 321)
                if pr is None:
                    continue
                self.assertGreaterEqual(self._composite(pr, self.t0), pr["s"], "C(0.50) < S_dft at %s mode %d" % ((s, r), mode))
                tmax = max(tmax, self._t_star(pr, 1e-4))
        self.assertEqual(math.ceil(tmax * 100.0 - 1e-9) / 100.0, self.t0)


@unittest.skipUnless(os.path.exists(GENERATOR) and os.path.exists(TWIN_MAP), "PENDING: the twin check has not landed")
class TwinCheck(unittest.TestCase):
    """The cascade's mirror twins are diffed and declared; the check is pinned here."""

    # TA1: `python tools/resampler_filter_design.py --check-twin` exits 0 and prints 'Twin check PASSED' and 'AGREE' (the map's citations hold
    #      and the value-level prototype / halfband comparison is inside its declared tolerance).
    # TA2: the cascade resampler is a port of the DSD oversampler's polyphase shape; a silent drift of either side (a re-tuned accumulation, a
    #      moved prototype) changes the bits a listener's DAC receives from one of the two engines while the other's proof no longer applies.
    # TA3: mirror twins, diff and declare.
    def test_check_twin_exits_zero(self):
        r = _run("--check-twin")
        self.assertEqual(r.returncode, 0, r.stdout[-2500:] + r.stderr[-1500:])
        self.assertIn("Twin check PASSED", r.stdout)
        self.assertIn("AGREE", r.stdout)

    # TA1: every (file, symbol, lines) of the map's 'mirrored' and 'divergences' rows, on both sides, is judged by THIS test's own reader (not
    #      the generator's): the file exists, the lines lie inside it, every named symbol occurs in the file, and at least one named symbol
    #      occurs within the stated lines or the 120 lines above them (DsdInterpolationPlan::Create is defined at line 217, its halfband rows cited at 289-310) (a cited range is a function's body; its signature precedes it); the map is non-trivial (>= 10 mirrored rows, >= 8 divergences, all four keys on every cited side a row carries, `cascade` among them).
    # TA2: a citation that points at the wrong lines sends the next maintainer to compare the wrong code and declare a twin unchanged.
    # TA3: the map's own contract ('a drifted range fails').
    def test_every_cited_symbol_exists_at_its_stated_lines(self):
        with open(TWIN_MAP, "r", encoding="utf-8") as f:
            tmap = json.load(f)
        self.assertGreaterEqual(len(tmap["mirrored"]), 10)
        self.assertGreaterEqual(len(tmap["divergences"]), 8)
        for kind in ("mirrored", "divergences"):
            for row in tmap[kind]:
                self.assertIn("cascade", row, "%s %s lacks its cascade side" % (kind, row["id"]))
                for side in _twin_sides(row):
                    for key in ("file", "symbol", "lines", "probe"):
                        self.assertIn(key, row[side], "%s %s %s lacks %s" % (kind, row["id"], side, key))
        failures = _twin_citation_failures(tmap)
        self.assertEqual(failures, [], "\n".join(failures))

    # TA1: POSITIVE CONTROL for both checks above. A copy of the map with one cascade range shifted 100000 lines (past the end of the file) is
    #      rejected by `--check-twin --twin-map <copy>` (exit exactly 1, 'DRIFTED' printed) and by this test's own reader (>= 1 failure); a copy
    #      with one probe string altered is rejected by the generator's check as well; the real map is untouched and still holds.
    # TA2: proves the checks can see a drifted citation, so the green results above mean the citations hold.
    # TA3: the PositiveControl_ precedent (withoutReset_staleContentServed_demonstratesHazard).
    def test_positive_control_a_drifted_map_is_rejected(self):
        import copy
        import tempfile
        with open(TWIN_MAP, "r", encoding="utf-8") as f:
            tmap = json.load(f)
        shifted = copy.deepcopy(tmap)
        lo, hi = shifted["mirrored"][0]["cascade"]["lines"]
        shifted["mirrored"][0]["cascade"]["lines"] = [lo + 100000, hi + 100000]
        altered = copy.deepcopy(tmap)
        altered["mirrored"][1]["cascade"]["probe"] = altered["mirrored"][1]["cascade"]["probe"] + " THIS TEXT IS NOT IN THE SOURCE"
        for label, bad in (("shifted range", shifted), ("altered probe", altered)):
            with tempfile.TemporaryDirectory() as d:
                path = os.path.join(d, "twin_map.json")
                with open(path, "w", encoding="utf-8") as f:
                    json.dump(bad, f)
                r = _run("--check-twin", "--twin-map", path)
                self.assertEqual(r.returncode, 1, "%s: expected exit 1, got %d\n%s" % (label, r.returncode, r.stdout[-800:]))
                self.assertIn("DRIFTED", r.stdout, label)
        self.assertTrue(_twin_citation_failures(shifted), "this test's own reader must also reject a shifted range")
        self.assertEqual(_twin_citation_failures(tmap), [])


if __name__ == "__main__":
    unittest.main()
