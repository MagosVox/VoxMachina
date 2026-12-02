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

"""The COST SNAPSHOT of the strict gate: the frozen device cost document, a tracked snapshot file read as raw bytes
and verified against a pinned SHA-256 -- never the live baseline/cost_device.json, which a later measurement
re-emits, and not baseline/verdicts.txt (two decimals).

WHERE THE COST CEILINGS LIVE (stated once): the LAW is a generated header, test/resampler_cost_ceilings.generated.h, emitted by strict_emit.render_cost_ceilings from THIS
snapshot by the same pattern as emit.py's _waiver_snapshot / render_cost_waiver (the file's raw bytes, SHA-256 re-verified at every emit and check):
per (pair, mode) a ceiling of 1.10 x VHQ where the snapshot ratio is <= 1.0, and 1.10 x the snapshot ratio where it exceeds 1.0. The existing
resampler_cost_waiver.generated.h cannot carry them: its test is exact equality and it is derived from the waiver's own pin. The snapshot
file is the one the waiver reads (same SHA-256), so the two pins agree; this module is the strict gate's own pin and does not import the waiver's.
ResamplerStrictCost reads that header as the law."""
import hashlib
import json
import os

COST_SOURCE = "tools/resampler_bench/baseline/frozen_cost_device.json"       # the frozen device cost document, as it stood at Version 2.4 (versionCode 81)
QUALITY_SOURCE = "tools/resampler_bench/baseline/frozen_quality.json"        # the frozen quality document, as it stood at the same version
QUALITY_SHA256 = "527b332d760b802c89b97badb145c803626e47013919ea12ce20158a761008cf"   # the snapshot file's raw bytes: the frozen no-regression floor figures for APODIZING's declared cells
COST_SHA256 = "4c2d691378efda08cbd0c80af100c35f80c6714c2d09e54b4c08f2edbfe7e201"   # the snapshot file's raw bytes
COST_CEILING_FACTOR = 1.10                                           # the ceiling margin: +10 %


def _snapshot_bytes(paths, source):
    """the tracked snapshot file's raw bytes (binary read: no newline translation); a missing file raises"""
    with open(os.path.join(paths.repo_root, *source.split("/")), "rb") as fh:
        return fh.read()


def pinned_cost_snapshot(paths):
    """-> (document, pin dict); refuses on a missing file or a SHA-256 mismatch"""
    raw = _snapshot_bytes(paths, COST_SOURCE)
    sha = hashlib.sha256(raw).hexdigest()
    if sha != COST_SHA256:
        raise RuntimeError(f"cost snapshot: SHA-256 of {COST_SOURCE} is {sha}, the pin {COST_SHA256}; refusing")
    return json.loads(raw.decode("utf8")), {"source": COST_SOURCE, "sha256": COST_SHA256, "bytes": len(raw)}


def pinned_quality_snapshot(paths):
    """-> (document, pin dict): the frozen quality document, read from its snapshot file and verified against its pinned SHA-256"""
    raw = _snapshot_bytes(paths, QUALITY_SOURCE)
    sha = hashlib.sha256(raw).hexdigest()
    if sha != QUALITY_SHA256:
        raise RuntimeError(f"quality snapshot: SHA-256 of {QUALITY_SOURCE} is {sha}, the pin {QUALITY_SHA256}; refusing")
    return json.loads(raw.decode("utf8")), {"source": QUALITY_SOURCE, "sha256": QUALITY_SHA256, "bytes": len(raw)}
