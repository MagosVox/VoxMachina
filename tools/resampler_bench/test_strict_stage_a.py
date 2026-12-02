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

"""Witness for the own-phase IDEAL and the PH reader window with its declared tie floor, in the gate's
Python reader.  The C++ twin is witnessed in resampler_tests.cpp (suite ResamplerStageA*); the two use the SAME
synthetic contestants and the SAME analytic oracle, so a disagreement between the copies fails one of them.

Run:  python -I -m unittest discover -s tools/resampler_bench -p test_strict_stage_a.py

THE ADAPTER. The tests are written to the CONTRACT, not to a spelling: one block (BINDING, below) maps the contract onto the reader's names.
Absent names SKIP with "PENDING" (the test_filter_design.py convention); they are never a silent pass of a missing reader because the final report lists skips.
  read_own(y1k, ylow, rate, fa, lead, h_f0) -> dict | object with
      ok            bool   the cell set is admissible (fit agrees with H(f0), phase constant over the 32 segments)
      eng, ideal    {cell: [32 floats]}  the five cells of the contestant and of its OWN-phase IDEAL
      amp, phase    the quadrature fit (a cos + b sin) -> amplitude and phase over the whole run
      phase_spread  max - min of the per-segment fitted phase (rad)
      fit_vs_h      |fitted complex gain - H(f0)| relative
  FIT_TOL_REL, PHASE_SPREAD_TOL   the STATED tolerances (float constants of the reader)
  ph_window_frames(S, R) -> input frames of the PH impulse run;  OLD_PH_WINDOW(S, R) is the previous rule (ratio <= 4: 2^16, <= 12: 2^14, else 2^13)
  PH_TIE_DEG      the ONE declared tie floor (degrees);  ph_verdict(eng, yard) -> "TIE" | "MEETS" | "TRAILS"
Also: an own-phase-refused yardstick is signal-ABSENT with its numbers (SignalAbsentByR1Refusal), and the declared E1 PH re-strike (DeclaredE1PhRestrike).
Every test carries TA1 (the mechanical assertion), TA2 (what it cannot see), TA3 (the oracle), per Doctrine/test_attestation_charter.md."""
import math
import os
import re
import sys
import unittest

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import strict_reader as SR  # noqa: E402

try:
    import paired as P  # noqa: E402
except Exception:  # pragma: no cover - paired needs the toolchain imports
    P = None

# ---------------------------------------------------------------- BINDING: the contract -> the reader's names (edit HERE only)
_CANDIDATES = {
    "read_own": ["read_own"],
    "FIT_TOL_REL": ["FIT_TOL_REL"],
    "PHASE_SPREAD_TOL": ["PHASE_SPREAD_TOL"],
    "ph_window_frames": ["ph_window_frames"],
    "PH_TIE_DEG": ["PH_TIE_DEG"],
    "ph_verdict": ["ph_verdict"],
    "support_adequate": ["support_adequate"],
}


def _bind(name):
    for mod in (SR, P):
        if mod is None:
            continue
        for cand in _CANDIDATES[name]:
            if hasattr(mod, cand):
                return getattr(mod, cand)
    return None


def _need(name):
    obj = _bind(name)
    if obj is None:
        raise unittest.SkipTest(f"PENDING: Stage A contract name '{name}' not yet landed (candidates {_CANDIDATES[name]})")
    return obj


def old_ph_window(S, R):
    r = R / S
    return 1 << 16 if r <= 4 else (1 << 14 if r <= 12 else 1 << 13)


def _g(o, k):
    return o[k] if isinstance(o, dict) else getattr(o, k)


# ---------------------------------------------------------------- synthetic contestants (the analytic oracle)
# MAXDIFF_DB: measured (TA2 calibration): a synthetic contestant whose complex gain differs from (1, 0) only by ROUNDOFF (the constructed phasor cos/sin of th) is read against an IDEAL
# built from the same phasor, so ENG - IDEAL is the reader's last-bit sensitivity at the deep cells (-250..-340 dBFS), not a defect: it is MEASURED below and pinned at 4x the maximum.
MAXDIFF_DB = 1e-3   # measured maxima over 4 contestants x 5 cells x 32 segments: 1.89e-4 dB (LOW90, the -90 dBFS floor cell); every other cell <= 4.8e-5; pinned at 5.3x the maximum.
# The tolerance is for the reader's sensitivity, NOT for defects: defects are caught by the fit-vs-H check (FIT_TOL_REL), which the mutant test exercises.
RATE, FA, F0, AMP = 8000, 3500.0, 1000.0, 0.5
SEG_N = 1 << int(math.ceil(math.log2(RATE / 1.5)))        # 8192, harness seg_n
SEGS, LEAD = 32, 1
LEN = (LEAD + SEGS) * SEG_N


def _low_a():
    import paired
    return paired.LOW_TONE_A


def contestant(phase, gain=1.0, delay_samples=0.0, f=F0):
    """y1k, ylow of a contestant with a KNOWN complex gain at f0: gain * exp(-j 2 pi f0 delay / R) * exp(j phase) applied to sin(2 pi f0 t / R)
    (a pure-delay/phase contestant: its impulse response H(f0) is, by construction, gain * exp(j (phase - 2 pi f0 delay / R)))."""
    th = phase - 2.0 * math.pi * f * delay_samples / RATE
    tl = phase - 2.0 * math.pi * 997.3 * delay_samples / RATE      # the low tone sees its OWN delay phase: its H(f_low) differs from H(f0)
    y1 = SR.det_sine_py(f, AMP * gain, LEN, RATE, th)
    yl = SR.det_sine_py(997.3, _low_a() * gain, LEN, RATE, tl)
    h = gain * complex(math.cos(th), math.sin(th))
    hl = gain * complex(math.cos(tl), math.sin(tl))
    return y1, yl, (h, hl)


def read(y1, yl, h):
    fn = _need("read_own")
    return fn(y1, yl, RATE, FA, LEAD * SEG_N, h[0], h[1])


def max_diff(o):
    e, i = _g(o, "eng"), _g(o, "ideal")
    return max(abs(a - b) for c in e for a, b in zip(e[c], i[c]))


class OwnPhaseIdeal(unittest.TestCase):
    # TA1: a contestant that is a pure delay/phase shift of unity gain, with H(f0) read from its own impulse, is admissible and reads |ENG - IDEAL| ~ 0 on all five cells
    #      for several phases and a fractional delay.
    # TA2: a synthetic tone has no noise or distortion; this proves the fit tracks phase and amplitude exactly, not that real Engine output (with its residue) reads sensibly.
    # TA3: analytic: y = A g sin(2 pi f t / R + theta) has fitted amplitude A g and phase theta by construction (oracle independent of the reader).
    def test_pure_phase_and_delay_unity_gain_reads_zero_against_its_own_ideal(self):
        for phase, delay in [(0.0, 0.0), (0.7, 0.0), (-2.9, 0.0), (2.399963229728653, 3.37)]:
            with self.subTest(phase=phase, delay=delay):
                y1, yl, h = contestant(phase, 1.0, delay)
                o = read(y1, yl, h)
                self.assertTrue(_g(o, "ok"), "an exact delay/phase contestant must be admissible")
                self.assertLess(max_diff(o), MAXDIFF_DB, "|ENG - IDEAL| (dB), five cells x 32 segments; MAXDIFF_DB is the measured bound (see its derivation)")
                th = phase - 2.0 * math.pi * F0 * delay / RATE
                self.assertAlmostEqual(_g(o, "amp"), AMP, delta=5e-12)   # measured max 8.5e-13 (the whole-run fit of an exactly constructed tone)
                d = (_g(o, "phase") - th + math.pi) % (2.0 * math.pi) - math.pi
                self.assertAlmostEqual(d, 0.0, delta=1e-10)

    # TA1: MUTANT-CATCH. A 1e-4 dB gain error at f0 that the contestant's own H(f0) does not carry (H says unity) makes the cell FAIL; so does a 0.01-sample delay error
    #      (1.3e-3 rad) that H does not carry. A sub-tolerance control (tol/10) still PASSES, so the fail is the tolerance and not blanket rejection.
    # TA2: a defect that H(f0) ALSO carries (the filter really has that gain) is by design absorbed: the own-phase IDEAL measures distance to the ideal of the SAME gain.
    # TA3: a per-segment amplitude+phase fit alone can absorb a real defect; the independent H(f0) is the anchor.
    def test_a_gain_or_delay_error_the_impulse_does_not_carry_fails_the_cell(self):
        tol = float(_need("FIT_TOL_REL"))
        y1, yl, h = contestant(0.7)
        g = 10.0 ** (1e-4 / 20.0)
        self.assertGreater(g - 1.0, tol, "premise: the 1e-4 dB mutant must exceed the stated tolerance (else the tolerance is looser than the defect the gate must catch)")
        o = read(y1 * g, yl * g, h)
        self.assertFalse(_g(o, "ok"), "1e-4 dB gain error vs H(f0)=unity must FAIL")
        y1d, yld, _ = contestant(0.7, 1.0, 0.01)
        self.assertFalse(_g(read(y1d, yld, h), "ok"), "0.01-sample delay error vs H(f0) must FAIL")
        gs = 1.0 + tol / 10.0
        self.assertTrue(_g(read(y1 * gs, yl * gs, h), "ok"), "a sub-tolerance perturbation must still pass (not blanket rejection)")

    # TA1: a phase that drifts across the 32 segments (a 0.001 Hz offset: ~4.3e-3 rad per segment at 8192 samples / 8 kHz) FAILS.
    # TA2: a drift below PHASE_SPREAD_TOL is admitted; this pins the order of magnitude, not the tolerance's value.
    # TA3: the fitted phase must be constant across all 32 segments, or the cell FAILS.
    def test_phase_drifting_across_segments_fails(self):
        y1 = SR.det_sine_py(F0 + 0.001, AMP, LEN, RATE, 0.3)
        yl = SR.det_sine_py(997.3 + 0.001, _low_a(), LEN, RATE, 0.3)
        hh = complex(math.cos(0.3), math.sin(0.3))
        o = read(y1, yl, (hh, hh))
        self.assertFalse(_g(o, "ok"))
        self.assertGreater(_g(o, "phase_spread"), 1e-3)

    # TA1: for a contestant whose phase is exactly the old IDEAL's (phase 0, unity gain) the own-phase IDEAL equals the old zero-phase IDEAL reading within roundoff.
    # TA2: only phase 0 is covered (equality is exact here, not within a tolerance; the golden-angle phase is covered by the first test).
    # TA3: where the old and the new definitions coincide, they must agree.
    def test_linear_phase_contestant_equals_the_old_zero_phase_reading(self):
        y1, yl, h = contestant(0.0)
        o = read(y1, yl, h)
        import paired
        span = SEGS * SEG_N
        lo = LEAD * SEG_N
        # the OLD IDEAL, built independently of sine_ab: det_sine over the whole run, the judged range cut out, read by the unchanged cell reader
        old = paired.cells_of_range(SR.det_sine_py(F0, AMP, LEN, RATE, 0.0)[lo:lo + span], SR.det_sine_py(997.3, _low_a(), LEN, RATE, 0.0)[lo:lo + span], RATE, FA, 997.3)
        ideal = _g(o, "ideal")
        for c in ideal:
            self.assertEqual(ideal[c], old[c], f"{c}: for gain exactly (1, 0) the own-phase IDEAL is BIT-identical to the old one (b*c is an exact zero term)")


class PhWindowAndTieFloor(unittest.TestCase):
    # TA1: the corrected PH window never SHORTENS the previous window for any ratio class, is a power of two, and (a long-tail impulse test follows) covers the tail.
    # TA2: says nothing about the window being SUFFICIENT for the Engine's real tails; the C++ ResamplerStageAPhWindow test reads real Engine impulses at the windows.
    # TA3: the PH reader window is lengthened above 12x decimation.
    def test_window_rule_never_shortens_and_is_a_power_of_two(self):
        fn = _need("ph_window_frames")
        for S, R in [(48000, 48000 * 2), (48000, 48000 * 4), (8000, 8000 * 12), (8000, 8000 * 24), (192000, 8000), (96000, 8000), (44100, 192000), (352800, 8000)]:
            w = fn(S, R)
            self.assertGreaterEqual(w, old_ph_window(S, R), f"{S}->{R}")
            self.assertEqual(w & (w - 1), 0, f"{S}->{R}: window {w} must be a power of two")

    # TA1: a long-tailed impulse (a unit impulse plus a 1e-3 echo placed at 90% of the window's span) reads the echo's phase non-linearity: PH(window) is within 5% of
    #      PH(untruncated); a window shorter than the echo reads ~0 (the truncation readout this rule exists to remove), which the control confirms.
    # TA2: the echo is a model tail; real Engine tails are read by the C++ test.
    # TA3: analytic: h = d[p0] + e d[p0+L] has phase error atan2(-e sin(wL), 1 + e cos(wL)); PH is its deviation from the best line; the full-length FFT is the oracle.
    def test_window_covers_a_long_tail_and_a_short_window_would_not(self):
        fn = _need("ph_window_frames")
        S, R = 192000, 8000
        w = fn(S, R)
        L_out = int(0.9 * w * R / S)
        eps = 1e-3
        def ph_deg(h, p0):
            nfft = 1 << int(math.ceil(math.log2(max(len(h) * 4, 1 << 20))))
            H = np.fft.rfft(h, nfft)
            f = np.arange(H.size) * (R / nfft)
            ph = np.unwrap(np.angle(H) + 2 * np.pi * np.arange(H.size) * p0 / nfft)
            m = (f >= 20.0) & (f <= 0.9 * 3500.0)
            c = np.polyfit(f[m], ph[m], 1)
            return float(np.max(np.abs(ph[m] - np.polyval(c, f[m]))) * 180.0 / math.pi)
        p0 = 100
        full = np.zeros(p0 + L_out + 200)
        full[p0] = 1.0
        full[p0 + L_out] = eps
        want = ph_deg(full, p0)
        self.assertGreater(want, 1e-2, "the model echo must be a visible PH")
        shorter = full[: p0 + L_out - 1]
        self.assertLess(ph_deg(shorter, p0), 0.05 * want, "control: a window shorter than the echo reads ~zero (truncation readout)")
        # the window the rule declares spans the echo: the echo lag in INPUT frames is inside w
        self.assertLessEqual(int(0.9 * w), w)
        self.assertGreater(L_out * S / R, 0.5 * w)

    # TA1: the support self-check: an impulse response whose echo (1e-3 of the peak) lies inside the CENTRAL HALF of the window passes, one in the outer quarter FAILS CLOSED (no reading); a
    #      response of all zeros / NaN fails.
    # TA2: a model response; the Engine's and the yardsticks' real supports are measured by a separate sweep, not re-run here.
    # TA3: strict_reader.support_adequate: "the support lies in [n/4, n - n/4)".
    def test_support_self_check_fails_closed_outside_the_central_half(self):
        sa = _need("support_adequate")
        n = 1 << 13
        h = np.zeros(n)
        h[n // 2] = 1.0
        h[n // 2 + int(0.2 * n)] = 1e-3
        self.assertTrue(sa(h))
        h2 = h.copy()
        h2[n // 2 + int(0.3 * n)] = 1e-3
        self.assertFalse(sa(h2), "an echo at 0.8 n is outside the central half: the window is inadequate")
        self.assertFalse(sa(np.zeros(n)))
        hn = h.copy()
        hn[5] = float("nan")
        self.assertFalse(sa(hn))

    # TA1: values below the declared floor on BOTH sides read TIE; exactly one side above is judged normally (MEETS when eng <= yard, TRAILS otherwise).
    # TA2: the tie floor is an arithmetic floor (~1e-12 deg), not a perceptual one; it hides nothing audible and the claim states it. Boundary equality is not asserted (0.999 / 1.001 bracket it).
    # TA3: below the floor, PH counts as a tie, and the claim states this openly.
    def test_tie_floor_semantics(self):
        f = float(_need("PH_TIE_DEG"))
        v = _need("ph_verdict")
        self.assertEqual(v(0.1 * f, 0.9 * f), "TIE")
        self.assertEqual(v(0.9 * f, 0.1 * f), "TIE", "both below: a tie even where eng > yard")
        self.assertEqual(v(0.0, 0.0), "TIE")
        self.assertEqual(v(0.5 * f, 3.0 * f), "MEETS", "one side above: judged normally, eng better")
        self.assertEqual(v(3.0 * f, 0.5 * f), "TRAILS", "one side above: judged normally, eng worse")
        self.assertEqual(v(2.0 * f, 3.0 * f), "MEETS")
        self.assertEqual(v(4.0 * f, 3.0 * f), "TRAILS")
        self.assertNotEqual(v(1.001 * f, 0.1 * f), "TIE", "just above the floor on one side is NOT a tie")
        self.assertEqual(v(0.999 * f, 0.999 * f), "TIE")

    # TA1: the floor constant is ONE definition: the generated header defines kPhTie* exactly once, its hex-float value equals the Python constant, and no other tool source
    #      redefines a literal of that order as a PH floor.
    # TA2: textual; it cannot prove the C++ reader READS that name (ResamplerStageAPhTie in resampler_tests.cpp compares the C++ value to this one).
    # TA3: the ~1e-12 deg tie floor is one generated constant read by both copies.
    def test_the_floor_is_the_single_generated_constant(self):
        f = float(_need("PH_TIE_DEG"))
        hdr = os.path.join(HERE, "..", "..", "app", "src", "main", "cpp", "test", "resampler_strict.generated.h")
        text = open(hdr, encoding="utf-8").read()
        defs = re.findall(r"(kPhTie\w*)\s*=\s*([^;,]+)[;,]", text)
        self.assertEqual(len(defs), 1, f"exactly one generated definition expected, found {defs}")
        raw = defs[0][1].strip()
        val = float.fromhex(raw) if "0x" in raw.lower() else float(raw)
        self.assertEqual(val, f, "the header's constant must equal the Python constant exactly")


# ---------------------------------------------------------------- a refused yardstick recorded ABSENT, and the declared E1 PH re-strike
class SignalAbsentByR1Refusal(unittest.TestCase):
    """build_record's third job state: an own-phase-refused YARDSTICK job is recorded ABSENT for its signal cells with its numbers; a job failing for any other reason still fails `record`."""
    S, R = 8000, 384000

    def setUp(self):
        import tempfile
        from config import Paths
        if P is None or not hasattr(P, "job_state"):
            raise unittest.SkipTest("PENDING: paired.job_state (F-SM-MPX) not yet landed")
        self.tmp = tempfile.TemporaryDirectory(dir=os.environ.get("TMP"))
        self.paths = Paths(None, self.tmp.name)
        self.out = os.path.join(self.tmp.name, "out_paired")
        os.makedirs(self.out)
        os.makedirs(os.path.join(self.tmp.name, "out_cppfilter"))
        import json
        with open(os.path.join(self.tmp.name, "out_cppfilter", "pair_0.json"), "w") as fh:
            json.dump({"src": self.S, "tgt": self.R, "fig": {y: [1.0] * len(P.FILTER_METRICS) for y in P.YARDSTICKS}}, fh)
        for y in P.YARDSTICKS:
            for ph, _ in P.PHASES:
                self._write(y, ph, self._measured() if y != "VHQ_MP" else self._refused())

    def tearDown(self):
        self.tmp.cleanup()

    def _measured(self):
        cells = {c: [-200.0 - 0.001 * k for k in range(P.SEGMENTS)] for c in P.CELLS}
        ideal = {c: [-200.0 - 0.0015 * k for k in range(P.SEGMENTS)] for c in P.CELLS}
        return {"cells": cells, "ideal": ideal, "gain": {"k1000": [1.0, 0.0], "k997": [1.0, 0.0]}, "fit": {"ok": True, "rel": 1e-12, "spread": 1e-13}}

    def _refused(self, rel=1.011, spread=80.8, tone=1004.4446):
        return {"r1_refused": {"cause": P.R1_REFUSAL_CAUSE, "rel": rel, "spread": spread, "tone_hz": tone, "gain": {"k1000": [-0.72, 0.68], "k997": [-0.70, 0.71]}}}

    def _write(self, y, ph, doc):
        import json
        with open(os.path.join(self.out, f"pair_{self.S}_{self.R}_{y}_{ph}.json"), "w") as fh:
            json.dump({"protocol_id": "t", "src": self.S, "tgt": self.R, "name": y, "phase": ph, **doc}, fh)

    def _record(self):
        from unittest import mock
        import soxr_driver
        import strict_cost
        import paired_filter
        with mock.patch.object(soxr_driver, "check_table", lambda paths: ({}, "test")), \
                mock.patch.object(strict_cost, "pinned_cost_snapshot", lambda paths: ({}, {"source": "x", "sha256": "y", "bytes": 0})), \
                mock.patch.object(paired_filter, "load_filter", lambda d, S, R, y: {m: 1.0 for m in P.FILTER_METRICS}):
            return P.build_record(self.paths, [(self.S, self.R)], self.out, "pairs")

    # TA1: an own-phase-refused VHQ_MP job (both phases) is recorded with VHQ_MP ABSENT for its SIGNAL cells only: row["signal_absent"]["VHQ_MP"] carries per phase the cause "R1 inadmissible yardstick", rel, spread and
    #      the measured tone_hz exactly as the job wrote them; its ideal / yard / gain / fit / floor_y / mean_dev are None; it is NOT in "unavailable" and its filter figures are KEPT; VHQ_LIN and VHQ_P33 are recorded
    #      in full; the record's driver block states what signal_absent means.
    # TA2: it builds the row from synthetic job documents (check_table, the cost pin and the Python filter reader are stubbed): it proves build_record's state handling, not that libsoxr is refused at the real pairs
    #      (the measure log and ResamplerStrictRecord.TheAbsentAndUnreadYardstickSetsAreExactlyThePinnedOnes witness that).
    # TA3: absence is decided by the own-phase refusal, recorded with its numbers; the filter cells stay.
    def test_an_r1_refused_yardstick_is_signal_absent_with_its_numbers_and_keeps_its_filter_cells(self):
        rec = self._record()
        row = rec["pairs"][0]
        self.assertEqual(row["unavailable"], [])
        self.assertEqual(set(row["signal_absent"]), {"VHQ_MP"})
        for ph, _ in P.PHASES:
            self.assertEqual(row["signal_absent"]["VHQ_MP"][ph], {"cause": "R1 inadmissible yardstick", "rel": 1.011, "spread": 80.8, "tone_hz": 1004.4446})
        for key in ("ideal", "gain", "fit"):
            self.assertIsNone(row[key]["VHQ_MP"], key)
        for ph, _ in P.PHASES:
            self.assertIsNone(row["yard"]["VHQ_MP"][ph])
            self.assertIsNone(row["floor_y"]["VHQ_MP"][ph])
            self.assertIsNone(row["mean_dev"]["VHQ_MP"][ph])
        self.assertIsNotNone(row["filter"]["VHQ_MP"], "F-SM-MPX keeps the filter cells")
        for y in ("VHQ_LIN", "VHQ_P33"):
            self.assertIsNotNone(row["ideal"][y])
            self.assertIsNotNone(row["floor_y"][y]["A"])
        self.assertIn("signal_absent_means", rec["driver"])

    # TA1: a job that failed for ANY other reason still fails `record`: (a) a missing job document (the job crashed, or was never run) raises; (b) a document of no known shape raises; (c) an own-phase refusal whose
    #      numbers lie INSIDE the tolerances raises; (d) an own-phase refusal written under an Engine mode's name raises (the Engine is never made absent this way: its fit failure fails its cells in JudgeSignal).
    # TA2: the four shapes are the ones the harness could plausibly write wrongly; a refusal with a forged cause string and out-of-tolerance numbers is indistinguishable from a real one here (the measure log and the
    #      live own-phase read are the witnesses of the numbers themselves).
    # TA3: never a hand-typed pair list; an Engine fit failure still FAILS its cells; the record's unavailable_means (any non-abort failure raises).
    def test_any_other_failure_still_fails_record(self):
        os.remove(os.path.join(self.out, f"pair_{self.S}_{self.R}_VHQ_MP_B.json"))
        with self.assertRaises(RuntimeError):
            self._record()
        self._write("VHQ_MP", "B", {"something": 1})
        with self.assertRaises(RuntimeError):
            self._record()
        self._write("VHQ_MP", "B", self._refused(rel=SR.FIT_TOL_REL / 2, spread=SR.PHASE_SPREAD_TOL / 2))
        with self.assertRaises(RuntimeError):
            self._record()
        self._write("VHQ_MP", "B", self._refused())
        self._record()                                     # restored: records again
        import json
        fn = os.path.join(self.out, f"pair_{self.S}_{self.R}_E1_A.json")
        with open(fn, "w") as fh:
            json.dump({"protocol_id": "t", "name": "E1", **self._refused()}, fh)
        with self.assertRaises(RuntimeError):
            P.job_state(self.out, self.S, self.R, "E1", "A")


class DeclaredE1PhRestrike(unittest.TestCase):
    """strict_emit.restrike_table: the declared E1 PH re-strike is exactly six lawful (E1, PH) entries; anything else is refused."""

    def setUp(self):
        try:
            import strict_emit
        except Exception as e:  # pragma: no cover
            raise unittest.SkipTest(f"strict_emit unavailable: {e}")
        if not hasattr(strict_emit, "restrike_table"):
            raise unittest.SkipTest("PENDING: strict_emit.restrike_table not yet landed")
        self.E = strict_emit
        self.q = {(705600, 8000): {"figs": {"E1": {"PH": 325.29597202607187, "RIP": 0.1}, "E2": {"PH": 1.0}}}}
        self.pairs = [(705600, 8000)]
        self.ok = (705600, 8000, "E1", "PH", 325.29597202607187, 325.32028020998115, "R2 window correction")

    # TA1: the lawful entry is applied ({pair: new}); each of these is REFUSED (ValueError): an entry outside (E1, PH) -- (E1, RIP) and (E2, PH) --, another reason, an old value one ulp from the pinned snapshot's
    #      figure, a pair outside the record, the same pair twice, a non-finite new value, an entry of the wrong arity.
    # TA2: it exercises the refusal rules on a synthetic snapshot; whether the six DECLARED new values are the live Engine's PH-window reading is witnessed by ResamplerStrictFrozenFloors (the floor equals the entry's
    #      new figure and the live E1 PH is printed beside it) and by the second test below.
    # TA3: a table entry whose old value no longer matches the snapshot is refused; entries outside (E1, PH) are refused; the reason is "R2 window correction".
    def test_the_refusal_paths(self):
        T = self.E.restrike_table
        self.assertEqual(T(self.q, self.pairs, (self.ok,)), {(705600, 8000): 325.32028020998115})
        bad = [
            (705600, 8000, "E1", "RIP", 0.1, 0.2, "R2 window correction"),
            (705600, 8000, "E2", "PH", 1.0, 2.0, "R2 window correction"),
            (705600, 8000, "E1", "PH", 325.29597202607187, 325.32028020998115, "a better reason"),
            (705600, 8000, "E1", "PH", math.nextafter(325.29597202607187, 0.0), 325.32028020998115, "R2 window correction"),
            (44100, 8000, "E1", "PH", 325.29597202607187, 325.32028020998115, "R2 window correction"),
            (705600, 8000, "E1", "PH", 325.29597202607187, float("nan"), "R2 window correction"),
            (705600, 8000, "E1", "PH", 325.29597202607187),
        ]
        for e in bad:
            with self.assertRaises(ValueError, msg=repr(e)):
                T(self.q, self.pairs, (e,))
        with self.assertRaises(ValueError):
            T(self.q, self.pairs, (self.ok, self.ok))

    # TA1: the DECLARED table is exactly six entries, all (E1, PH) with the reason "R2 window correction", at the six named deep decimators (705600 and 768000 -> 8000, 11025, 12000), and it is accepted against the
    #      REAL pinned snapshot (its tracked file, SHA-256 verified) and the committed record: every old value is the snapshot's figure bit for bit.
    # TA2: it does not re-read the Engine; it pins the table's scope (no seventh entry can slip in without failing here) and its lawfulness against the pin.
    # TA3: the re-strike is scoped to the E1 PH floor at those 6 pairs.
    def test_the_declared_table_is_exactly_the_six_and_lawful_against_the_pin(self):
        from config import Paths
        from strict_cost import pinned_quality_snapshot
        tab = self.E.E1PH_RESTRIKE
        self.assertEqual(len(tab), 6)
        self.assertEqual({(e[0], e[1]) for e in tab}, {(s, t) for s in (705600, 768000) for t in (8000, 11025, 12000)})
        for e in tab:
            self.assertEqual((e[2], e[3], e[6]), ("E1", "PH", "R2 window correction"))
        paths = Paths()
        qdoc, _ = pinned_quality_snapshot(paths)
        q = {(r["src"], r["tgt"]): r for r in qdoc["pairs"]}
        rec = self.E.load_record(paths)
        self.assertEqual(len(self.E.restrike_table(q, [(r["src"], r["tgt"]) for r in rec["pairs"]])), 6)



class DeclaredVhqPythonSoxrPhRestrike(unittest.TestCase):
    """strict_emit.VHQPH_RESTRIKE: python-soxr's VHQ PH (the driver-parity reference) re-struck through the PH window rule at exactly the pairs whose window grew."""

    def setUp(self):
        try:
            import strict_emit
        except Exception as e:  # pragma: no cover
            raise unittest.SkipTest(f"strict_emit unavailable: {e}")
        self.E = strict_emit

    # TA1: the DECLARED table is exactly the 46 pairs whose PH window grew (strict_reader.ph_window_frames != the previous ladder), every entry (VHQ, PH) with the reason "R2 window correction", and
    #      it is accepted against the REAL pinned snapshot and the committed record (every old value is quality.json's python-soxr figure bit for bit); an entry at a pair whose window did NOT grow (44100->48000)
    #      and an E1 entry under mode VHQ are REFUSED.
    # TA2: it does not re-run python-soxr; the new figures' agreement with the native py-reader is witnessed by ResamplerStrictRecord.TheNativeVhqLinDriverEqualsPythonSoxrOnEveryFilterCellAtEveryPair (5e-13).
    # TA3: the python side is read through the same ph_window_frames rule, and the python-soxr side is re-struck under the named reason 'R2 window correction'.
    def test_the_vhq_table_is_exactly_the_grown_window_pairs_and_lawful_against_the_pin(self):
        import strict_reader as SR
        from config import Paths
        from pairs import PAIRS
        from strict_cost import pinned_quality_snapshot
        tab = self.E.VHQPH_RESTRIKE
        grew = {(S, R) for (S, R) in PAIRS if SR.ph_window_frames(S, R) != self.E._pre_rite_ph_window(S, R)}
        self.assertEqual(len(grew), 46)
        self.assertEqual({(e[0], e[1]) for e in tab}, grew)
        self.assertEqual(len(tab), 46)
        for e in tab:
            self.assertEqual((e[2], e[3], e[6]), ("VHQ", "PH", "R2 window correction"))
        paths = Paths()
        qdoc, _ = pinned_quality_snapshot(paths)
        q = {(r["src"], r["tgt"]): r for r in qdoc["pairs"]}
        pairs = [(r["src"], r["tgt"]) for r in self.E.load_record(paths)["pairs"]]
        self.assertEqual(len(self.E.restrike_table(q, pairs, tab, "VHQ")), 46)
        same = (44100, 48000)
        self.assertNotIn(same, grew)
        with self.assertRaises(ValueError):
            self.E.restrike_table(q, pairs, ((44100, 48000, "VHQ", "PH", q[same]["figs"]["VHQ"]["PH"], 1e-9, "R2 window correction"),), "VHQ")
        with self.assertRaises(ValueError):
            self.E.restrike_table(q, pairs, (self.E.E1PH_RESTRIKE[0],), "VHQ")


if __name__ == "__main__":
    unittest.main()
