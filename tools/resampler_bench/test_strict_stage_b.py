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

"""The ENGINE-side facts that live in the generator and its emitted headers. Lean:
no tests of the tooling itself; these hold the ENGINE's emitted constants and blocks (TA charters apply to engine witnesses).
Run:  python -I -m unittest discover -s tools/resampler_bench -p test_strict_stage_b.py

TA1: (a) the dft attenuation cap is spelled ONCE: one `constexpr ... kDftAttenCapApodizing` in the emitted design-constants header, one assignment in the generator, the two equal, and no literal 270 left in resampler_cascade.cpp;
     (b) the poly roll-off construct is gone from the emitted header, the generator and the Engine source (no kPolyRolloff*, no POLY_ROLLOFF*, no second flat-edge constant: kAudioEdge is the one);
     (c) the live plan-rows header's dft blocks equal the fixture test/resampler_prerite_blocks.fixture.h stage for stage at all 4 x 272 rows.
TA2: (a) a cap spelled twice lets the Engine's E2 filters drift from the ones the gate measured and the patch notes declare; (b) a surviving roll-off droops the top octave of every converted track; (c) a longer dft block
     is a longer wait before the first sound after a seek or start (the SEAMLESSNESS rule).
TA3: the cap is stated once; the roll-off is retired outright, leaving one audio-edge constant; the cap changes no dft block.
"""
import os
import re
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
CPP = os.path.join(ROOT, "app", "src", "main", "cpp")
CONSTS = os.path.join(CPP, "resampler_design_constants.generated.h")
ROWS = os.path.join(CPP, "test", "resampler_plan_rows.generated.h")
FIXTURE = os.path.join(CPP, "test", "resampler_prerite_blocks.fixture.h")
GEN = os.path.join(ROOT, "tools", "resampler_filter_design.py")


def _read(p):
    with open(p, "rb") as f:
        return f.read().decode().replace("\r", "")


def _blocks(txt):
    """{mode: [(src, tgt, [block per stage])]} from a plan-rows header."""
    parts = re.split(r"constexpr PlanRow kPlanRowsMode(\d)\[kPairCount\] = \{", txt)
    out = {}
    for m in range(4):
        body = parts[2 + 2 * m]
        rows = []
        for pm in re.finditer(r"\{(\d+), (\d+), (\d+), \{[^\n]*\n((?:\s*\{k[^\n]*\n?)+)", body):
            blocks = [int(sm.group(1).split(", ")[8]) for sm in re.finditer(r"\{k\w+, ([^}\n]*)\}", pm.group(4))]   # fields after the kind: p q rateIn rateOut lp cut beta taps block ...
            assert len(blocks) == int(pm.group(3))
            rows.append((int(pm.group(1)), int(pm.group(2)), blocks))
        out[m] = rows
    return out


class StageBEngineFacts(unittest.TestCase):
    def test_the_r3_cap_is_spelled_once(self):
        hdr = _read(CONSTS)
        defs = re.findall(r"^constexpr\s+double\s+kDftAttenCapApodizing\s*=\s*([0-9eE+.\-]+);", hdr, re.M)
        self.assertEqual(len(defs), 1, "kDftAttenCapApodizing must be emitted exactly once")
        gen = _read(GEN)
        assigns = re.findall(r"^(DFT_ATTEN_CAP\w*)\s*=\s*(.+)$", gen, re.M)
        self.assertEqual(len(assigns), 1, f"the generator must assign the cap exactly once, found {assigns}")
        import importlib.util
        spec = importlib.util.spec_from_file_location("rfd_stage_b", GEN)
        mod = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(mod)
        self.assertEqual(float(defs[0]), float(getattr(mod, assigns[0][0])), "the emitted cap differs from the generator's")
        casc = _read(os.path.join(CPP, "resampler_cascade.cpp"))
        self.assertIsNone(re.search(r"(?<![0-9.])270(?![0-9])", casc), "a literal 270 survives in resampler_cascade.cpp: the cap must come from kDftAttenCapApodizing")

    def test_the_poly_rolloff_is_gone(self):
        hdr, gen, casc = _read(CONSTS), _read(GEN), _read(os.path.join(CPP, "resampler_cascade.cpp"))
        self.assertNotRegex(hdr, r"kPolyRolloff|kPolyFlatFrac")
        self.assertNotRegex(gen, r"POLY_ROLLOFF|POLY_FLAT_FRAC")
        self.assertNotRegex(casc, r"kPolyRolloff|kPolyFlatFrac")
        self.assertRegex(hdr, r"kAudioEdge")

    def test_dft_blocks_in_the_rows_equal_the_fixture(self):
        live = _blocks(_read(ROWS))
        fx = _read(FIXTURE)
        for m in range(4):
            rows = re.findall(r"\{(\d+), (\d+), (\d+), \{([0-9, ]+)\}\},", fx.split(f"kBlocksMode{m}[272]")[1].split("};")[0])
            frozen = [(int(r[0]), int(r[1]), [int(x) for x in r[3].split(",")][:int(r[2])]) for r in rows]
            self.assertEqual(len(frozen), 272)
            self.assertEqual(live[m], frozen, f"mode {m}: the plan rows' dft blocks differ from the fixture")


if __name__ == "__main__":
    unittest.main()
