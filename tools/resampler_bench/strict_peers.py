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

"""The STRICT YARDSTICKS.

Kept SEPARATE from config.py's CONTESTANTS / PEER_OF / DOMAIN, which the banded verdict (metrics.verdict, vstring) and every emitted
baseline read: nothing here changes any of them. The strict gate holds an Engine mode to each of ITS named libsoxr configurations
raw (band 0, meets-or-beats; the comparators live in the gtest, resampler_tests.cpp: Meets / FloorOf with FloorMode::Strict). libsoxr is a YARDSTICK ONLY: these names are acceptance numbers read by the
bench; none of it is an input to tools/resampler_filter_design.py or to the Engine, and APODIZING's yardstick is never defined AS a soxr
phase setting."""

# The CLOSED configuration table: name -> what the native driver (src/soxr_probe.cpp) must resolve it to. The driver's `LIST` output is
# compared with this table at every build (soxr_driver.check_table); a disagreement refuses.
STRICT_CONFIGS = {
    "VHQ_LIN": {"phase_response": 50.0, "precision": 28.0, "what": "soxr_quality_spec(SOXR_VHQ, 0), float64 I/O, linear phase"},
    "VHQ_MP":  {"phase_response": 0.0,  "precision": 28.0, "what": "VHQ_LIN with phase_response 0 (minimum phase)"},
    "VHQ_P33": {"phase_response": 50.0, "precision": 33.0, "what": "VHQ_LIN with precision 33 (the highest custom precision libsoxr accepts)"},
}
YARDSTICKS = list(STRICT_CONFIGS)

# Which named configurations each Engine mode is held to. LIN and P33 are the named configurations of every mode; MP is E1's matched
# yardstick (MINIMUM_PHASE). APODIZING (E2) is given NO phase-setting yardstick: its SIGNAL cells are held to LIN and P33, which name
# no phase of their own, and its declared filter cells to a frozen no-regression floor (FROZEN_FLOOR_* below).
STRICT_PEERS = {
    "E0": ["VHQ_LIN", "VHQ_P33"],
    "E1": ["VHQ_LIN", "VHQ_MP", "VHQ_P33"],
    "E2": ["VHQ_LIN", "VHQ_P33"],
    "E3": ["VHQ_LIN", "VHQ_P33"],
}
# Where a MATCHED yardstick is ABSENT because libsoxr itself aborts (VHQ_MP at ratios 96 and 64: 8 -> 768, 12 -> 768 and 11.025 -> 705.6 kHz), the mode is held strict to these
# configurations INSTEAD (declared filter cells and signal cells), and the pair is reported as judged, never as UNMEASURABLE.
MATCHED_FALLBACK = {"VHQ_MP": ["VHQ_LIN", "VHQ_P33"]}
# APODIZING (E2) takes NO soxr yardstick on its declared filter cells; they are held to a FROZEN no-regression floor of the mode's own prior figures.
FROZEN_FLOOR_MODE = "E2"
FROZEN_FLOOR_CELLS = ["RIP", "RIPX", "F3", "CAR", "DC", "PH"]
assert set(STRICT_PEERS) == {"E0", "E1", "E2", "E3"}
assert all(k in STRICT_CONFIGS and all(v in STRICT_CONFIGS for v in vs) for k, vs in MATCHED_FALLBACK.items())
assert all(p in STRICT_CONFIGS for ps in STRICT_PEERS.values() for p in ps)
