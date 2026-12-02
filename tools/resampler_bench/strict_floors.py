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

"""The SCOPED floor freezer's folder.

The frozen no-regression floors of APODIZING's RIPX, CAR and PH and of MINIMUM_PHASE's PH (the cells allowed to move: E2's shortened dft stages and the PH reader's crop-and-rebase change
every PH reading) are re-struck from the LIVE Engine, one file per pair (`run_strict.py floorfreeze`, the gtest `ResamplerStrictFloorFreezer`). This tool folds the files into
baseline/frozen_floor_restrike.json; strict_emit.py applies the table (kFrozen floors in resampler_strict.generated.h) and `bench.py --check-tables` re-derives it. Nothing else is re-struck:
a cell outside {E2: RIPX, CAR, PH; E1: PH}, a missing or duplicated pair or a non-finite figure is REFUSED.

    python tools/resampler_bench/strict_floors.py freeze <dir>
"""
import json
import math
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

SCOPE = {"E2": ["RIPX", "CAR", "PH"], "E1": ["PH"]}
REASON = "re-rule: R3 / v6 / kappa_hb / PH crop-and-rebase (ruled 2026-11-07 and 2026-11-08)"
OUT = os.path.join(HERE, "baseline", "frozen_floor_restrike.json")
DECLARED_OUT = os.path.join(HERE, "baseline", "declared_figures.json")


def main(argv):
    if len(argv) != 3 or argv[1] != "freeze":
        print(__doc__)
        return 2
    d = argv[2]
    from pairs import PAIRS
    import strict_emit as E
    from config import Paths
    from strict_cost import pinned_quality_snapshot
    qdoc, _ = pinned_quality_snapshot(Paths())
    q = {(r["src"], r["tgt"]): r["figs"] for r in qdoc["pairs"]}
    rows, seen = [], set()
    for f in sorted(os.listdir(d)):
        if not (f.startswith("pair_") and f.endswith(".json")):
            continue
        r = json.load(open(os.path.join(d, f)))
        key = (r["src"], r["tgt"])
        if key in seen:
            print("REFUSED: pair %s twice" % (key,))
            return 3
        seen.add(key)
        for mode, cells in SCOPE.items():
            if set(r[mode]) != set(cells):
                print("REFUSED: %s carries %s, the scope is %s" % (key, sorted(r[mode]), cells))
                return 3
            for c in cells:
                if not (isinstance(r[mode][c], float) and math.isfinite(r[mode][c])):
                    print("REFUSED: %s %s %s is not a finite figure: %r" % (key, mode, c, r[mode][c]))
                    return 3
        rows.append(r)
    missing = [p for p in PAIRS if p not in seen]
    if missing or len(rows) != len(PAIRS):
        print("REFUSED: %d pairs struck, %d expected; missing %s" % (len(rows), len(PAIRS), missing[:6]))
        return 3
    # the report: how far each re-struck floor moved from the pinned snapshot's (E2's are declared to move)
    worse = {}
    for r in rows:
        old = q[(r["src"], r["tgt"])]
        for mode, cells in SCOPE.items():
            for c in cells:
                o, n = old[mode].get(c), r[mode][c]
                if o is None:
                    continue
                w = abs(n) > abs(o) if c == "CAR" else n > o
                s = worse.setdefault((mode, c), [0, 0, 0.0])
                s[0] += 1
                s[1] += 1 if w else 0
                s[2] = max(s[2], abs(n - o))
    for (mode, c), (cnt, w, mx) in sorted(worse.items()):
        print("[floors] %s %-5s: %3d pairs, %3d floors move to a worse figure, largest move %.4g" % (mode, c, cnt, w, mx))
    # E1 PH: is the new floor WORSE than the frozen figure (the pinned snapshot's, or the declared E1PH_RESTRIKE where one applies)?
    pre = E.restrike_table(dict(((r["src"], r["tgt"]), r) for r in qdoc["pairs"]), list(PAIRS))
    e1w = []
    for r in rows:
        k = (r["src"], r["tgt"])
        o = pre.get(k, q[k]["E1"]["PH"])
        if r["E1"]["PH"] > o:
            e1w.append((r["E1"]["PH"] - o, k, o, r["E1"]["PH"]))
    e1w.sort(reverse=True)
    print("[floors] E1 PH vs the earlier frozen figure: %d of %d floors are WORSE (larger), worst +%.4g" % (len(e1w), len(rows), e1w[0][0] if e1w else 0.0))
    for d, k, o, n in e1w:
        print("[floors]   E1 PH worse %s->%s: %.6g -> %.6g (+%.4g)" % (k[0], k[1], o, n, d))
    # the stamped record of the FINAL Engine's declared figures (RIP, F3, PH per pair per mode)
    import strict_iplusp
    efnv = strict_iplusp.engine_fnv(Paths())
    drows = [{"src": r["src"], "tgt": r["tgt"], **{m: r["declared"][m] for m in ("E0", "E1", "E2", "E3")}} for r in sorted(rows, key=lambda r: PAIRS.index((r["src"], r["tgt"])))]
    for r in drows:
        for m in ("E0", "E1", "E2", "E3"):
            for c in ("RIP", "F3", "PH"):
                v = r[m][c]
                if not (isinstance(v, float) and math.isfinite(v)):
                    print("REFUSED: declared %s->%s %s %s is not finite: %r" % (r["src"], r["tgt"], m, c, v))
                    return 3
    moved = {}
    for r in drows:
        old = q[(r["src"], r["tgt"])]
        for m in ("E0", "E1", "E2", "E3"):
            for c in ("RIP", "F3", "PH"):
                o = old.get(m, {}).get(c)
                if o is None:
                    continue
                n = r[m][c]
                bad = (n < o) if c == "F3" else (n > o)
                st = moved.setdefault((m, c), [0, 0, 0, 0.0, None])
                st[0] += 1
                if abs(n - o) > 1e-9 * max(1.0, abs(o)):
                    st[1] += 1
                    if bad:
                        st[2] += 1
                        if abs(n - o) > st[3]:
                            st[3], st[4] = abs(n - o), (r["src"], r["tgt"], o, n)
    for (m, c), (cnt, mv, wr, mx, at) in sorted(moved.items()):
        print("[declared] %s %-3s: %3d pairs, %3d moved, %3d worse; largest worsening %.4g%s" % (m, c, cnt, mv, wr, mx, " at %s->%s %.6g -> %.6g" % at if at else ""))
    ddoc = {"schema": "declared/1", "engine_fnv1a64": efnv, "reason": "the final Engine's declared RIP (dB), F3 (Hz), PH (deg) per pair per mode E0..E3, struck by the C++ readers that judge it (run_strict.py floorfreeze)", "pairs": drows}
    with open(DECLARED_OUT, "w", newline="\n") as f:
        json.dump(ddoc, f, indent=1)
        f.write("\n")
    print("[declared] wrote %s (%d pairs, engine %s)" % (DECLARED_OUT, len(drows), efnv))
    doc = {"reason": REASON, "scope": SCOPE, "pairs": [{"src": r["src"], "tgt": r["tgt"], "E2": r["E2"], "E1": r["E1"]} for r in sorted(rows, key=lambda r: PAIRS.index((r["src"], r["tgt"])))]}
    with open(OUT, "w", newline="\n") as f:
        json.dump(doc, f, indent=1)
        f.write("\n")
    print("[floors] wrote %s (%d pairs)" % (OUT, len(rows)))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
