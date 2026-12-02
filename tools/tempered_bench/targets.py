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

"""The slider's targets: reproducible provenance.

    python tools/tempered_bench/targets.py      reads out/scan.csv, writes out/targets.json, prints the figures

The cohort is the library's modern electronic tracks: scanned OK, lossless, not a duplicate, year >= 2015, a genre tag
naming an electronic family (ELECTRONIC below), and a finite B_t at 120 Hz.

- FULL TARGET: the cohort's largest B_t(120), frozen as a constant.
- NOTCHES: notch n targets FULL - (10 - n) dB, n = 1 ... 10.
- BAND PROFILE: the median third-octave level, re the power mean of the 100 and
  125 Hz bands, over the cohort's bassiest tenth (B_t(120) at or above its 90th percentile).

These are one listener's library (LIBRARY-SPECIFIC), never population figures.
"""
import csv
import json
import math
import os

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
ELECTRONIC = ("dance", "house", "electr", "lectronique", "elektro", "trance", "edm", "techno", "drum", "dubstep",
              "bass", "garage", "hardstyle")
BANDS = ("20", "25", "31p5", "40", "50", "63", "80", "100", "125")
NOTCHES = 10
NOTCH_STEP_DB = 1.0


def year_of(r):
    try:
        return int(r["year"][:4])
    except (ValueError, TypeError):
        return 0


def cohort(rows):
    return [r for r in rows
            if r["status"] == "ok" and not r["dup_of"] and r["lossless"] in ("1", "True", "true")
            and year_of(r) >= 2015 and any(w in r["genre"].casefold() for w in ELECTRONIC)
            and r["bt120_db"] not in ("", "nan") and math.isfinite(float(r["bt120_db"]))]


def profile_of(r):
    lv = {b: float(r[f"band{b}_db"]) for b in BANDS}
    ref = 10 * math.log10((10 ** (lv["100"] / 10) + 10 ** (lv["125"] / 10)) / 2)
    return [lv[b] - ref for b in BANDS]


def main():
    rows = list(csv.DictReader(open(os.path.join(OUT, "scan.csv"), encoding="utf-8")))
    c = cohort(rows)
    bt = np.array([float(r["bt120_db"]) for r in c])
    top = max(c, key=lambda r: float(r["bt120_db"]))
    full = float(top["bt120_db"])
    p90 = float(np.percentile(bt, 90))
    tenth = [r for r in c if float(r["bt120_db"]) >= p90]
    prof = np.median(np.array([profile_of(r) for r in tenth]), axis=0)
    out = {
        "rule": __doc__.strip().splitlines()[0],
        "cohort_n": len(c),
        "cohort_artists": len({r["artist"] for r in c}),
        "full_target_bt120_db": full,
        "full_target_track": {"artist": top["artist"], "title": top["title"], "year": top["year"]},
        "next_bassiest_bt120_db": sorted(bt.tolist(), reverse=True)[1:3],
        "notch_targets_bt120_db": [full - (NOTCHES - n) * NOTCH_STEP_DB for n in range(1, NOTCHES + 1)],
        "profile_tenth_n": len(tenth),
        "profile_re_ref_db": {b.replace("p", "."): round(float(v), 3) for b, v in zip(BANDS, prof)},
    }
    json.dump(out, open(os.path.join(OUT, "targets.json"), "w", encoding="utf-8"), indent=1, ensure_ascii=False)
    print(json.dumps(out, indent=1, ensure_ascii=False))


if __name__ == "__main__":
    main()
