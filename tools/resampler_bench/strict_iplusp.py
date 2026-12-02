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

"""The FROZEN I1-P VERDICTS of the strict gate.

WHAT IS FROZEN. For every pair of the strict record: the LIVE Engine's verdict class and margin per (mode, yardstick the mode is held to, signal cell) by the paired rule, and per (mode, held filter cell, yardstick) by the
strict comparator. The gtest (ResamplerStrictIPlusPVerdicts) re-measures them live and asserts that no class worsens, no margin shrinks below the frozen one minus a stated slack, and that the live set of WORSE / TRAILS
cells is a SUBSET of the header's explicit expected-red list : a new trail fails the default run by name; a cured cell passes and is printed CURED (no forced re-freeze).
WHERE. baseline/strict_iplusp.json is the measured source (NEVER paired_signal.json: the record keeps ENG out); test/resampler_strict_iplusp.generated.h is derived from it and re-derived byte for byte
by --check-tables (strict_emit.check_strict). The JSON pins the strict record's FNV-1a 64: re-measuring the record without re-freezing turns the check red.
HOW TO FREEZE (after any change of the Engine or of the record; the live reading is the gtest's, on the final tree):
    mkdir <dir>; RS_IPLUSP_FREEZE_DIR=<dir> resampler_tests --gtest_filter='PerPair/ResamplerStrictIPlusPVerdicts.*'      (shardable: GTEST_TOTAL_SHARDS / GTEST_SHARD_INDEX)
    python tools/resampler_bench/strict_iplusp.py freeze <dir> [--accept-worsened <reason>] [--accept-class-worsened <reason>] [--accept-cells <json>]   (writes the JSON and the header)
    --accept-cells <json>: PER-CELL accept, a list of {"cell": "<src>-><tgt> <mode> vs <yardstick> <cell> [signal|filter]", "reason": "...", ...}; exactly those cells, each with its own reason; refuses a stale
    (non-worsened) entry, a duplicate, a missing reason, ANY worsened cell not listed (margin-only included), an entry whose listed KIND (class-worsened vs margin-only, from class_frozen / class_now) differs from the fresh
    kind, and an entry whose listed margin_now differs from the fresh margin by more than the kind's measured resolution (RESOLUTION_DB for the signal kinds; the strict comparator's own SLACK, or one unit of the diff's printed ninth digit, for filter cells);
    neither --accept-worsened nor --accept-class-worsened can be combined with it. A pair of the frozen document ABSENT from the fresh fragments is reported and REFUSED in every mode.
The freeze REFUSES stale fragments (another record or Engine source than the current files) and any regression against the existing frozen document (a cell worsening in class or margin beyond the slack, or the
set of judged cells changing) unless accepted: a CLASS worsening needs its own --accept-class-worsened <reason>, distinct from --accept-worsened <reason> (margin-only shrinks and changes of the judged set); the counts are recorded separately; the full diff is printed either way and an accepted reason is recorded in the JSON ("accepted").
NOTE: the frozen values are ACCEPTANCE FLOORS the live Engine must not fall below, not a replayed Engine reading; the gtest always measures ENG live.
Class codes: signal 0 CLOSER, 1 TIED, 2 WORSE; filter 0 MEETS, 2 TRAILS; 3 = not judged. Acceptance tooling only."""
import json
import os
import sys

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

JSON_NAME = "strict_iplusp.json"
HEADER_NAME = "resampler_strict_iplusp.generated.h"
MODES, YARDS, SIGS, FILTERS = 4, 3, 5, 10
SLACK = {"signal_db": 1e-9, "signal_rel": 1e-6, "filter_abs": 1e-12, "filter_rel": 1e-9}
# The bench's MEASURED RESOLUTION per signal kind, dB (max |A - B| of the two equivalent readers over the 24-pair subset). --accept-cells binds a listed margin_now to the
# fresh margin within THIS, so a listed figure that disagrees with the fresh reading by more than the bench can resolve is refused. Derived from the measurement, never from any cell's outcome. Filter cells are not read
# through the Spectrum: their slack is the strict comparator's own (SLACK filter_*), via _slack.
RESOLUTION_DB = {"THDN64": 6.137e-4, "LINE": 6.496e-3, "FLOOR": 3.688e-4, "LOW90": 3.168e-4}
# THDN24 has NO entry: its slack (diff/fold and --accept-cells) is each cell's OWN tie band b (paired.thdn24_band, z = 3.21, from the cell's measured pbar_E and pbar_Y), which the
# freezer carries as the THIRD element of the cell's signal entry [class, margin, b, [pbar_E per phase], [pbar_Y per phase], [z per phase]] (margin = b - mean_e at the worst phase; the lists state the measured inputs of b and the z the switch chose, so the record quotes b with both p-bar and z). The reader-to-reader resolution (3.657e-10 dB) cannot see the quantiser's re-roll.
# THDN64 / LINE / FLOOR / LOW90: judged on the SIGNED difference, with the float64-floor regime's tie slack A (paired.REGIME_SLACK_DB) added to the capped floor where the yardstick's mean_dev
# is <= paired.REGIME_MEAN_DEV_DB at EVERY one of the eight phases, the cell judged POOLED over the eight phases (ONE class per cell). The freezer carries each judged cell as [class, margin, s, A, regime] (margin = s - mean_e of the pooled mean; s the pooled tie incl. A; A the regime slack USED, 0 outside; regime 1 / 0), so the
# record quotes the slack and the regime flag, never hides them. RESOLUTION_DB above is UNCHANGED: it still binds a listed margin_now (--accept-cells) to the fresh margin (the record resolution).


def _own_band_cell(label):
    """True for a THDN24 signal cell: the one kind whose slack is the cell's own band"""
    return label.endswith(" THDN24 [signal]")


def json_path(paths):
    return os.path.join(paths.baseline_dir, JSON_NAME)


def header_path(paths):
    return os.path.join(paths.cpp_dir, "test", HEADER_NAME)


def canonical(doc):
    return json.dumps(doc, separators=(",", ":")) + "\n"


def record_fnv(paths):
    from strict_emit import fnv1a64, record_path
    return fnv1a64(open(record_path(paths), "rb").read())


MODE_NAMES = ["E0", "E1", "E2", "E3"]
YARD_NAMES = ["VHQ_LIN", "VHQ_MP", "VHQ_P33"]
SIG_NAMES = ["THDN64", "THDN24", "LINE", "FLOOR", "LOW90"]
FILTER_NAMES = ["RIP", "RIPX", "F3", "CAR", "DC", "PH", "IMG", "STOP", "ALI", "ALIT"]


DECLARED_HEADER = "resampler_declared_figures.generated.h"       # data ABOUT the Engine (what describe() reports), struck from it: excluded from the Engine hash (it would be circular)


def engine_flags_text(cmake_text):
    """the Engine's per-source compile flags as CMakeLists.txt states them: the non-comment, non-blank lines of (a) set(RESAMPLER_CASCADE_COMPILE_OPTIONS ... ), (b) every set_source_files_properties(resampler_cascade.cpp ... )
    block (the production library's and the host test target's), (c) set(RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS ...) (one line) and (d) set(VOX_DSD_MODULATOR_HOST_ISA_OPTIONS ...) .. endif() (the host ISA options), trailing
    blanks removed, joined by LF. resampler_tests.cpp EngineFlagsText is its twin."""
    lines = cmake_text.replace("\r", "").split("\n")
    out, i = [], 0
    while i < len(lines):
        s = lines[i].strip()
        if s.startswith("set(RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS"):
            out.append(lines[i].rstrip())
            i += 1
            continue
        if s.startswith("set(RESAMPLER_CASCADE_COMPILE_OPTIONS") or s.startswith("set_source_files_properties(resampler_cascade.cpp"):
            end = ")"
        elif s.startswith("set(VOX_DSD_MODULATOR_HOST_ISA_OPTIONS"):
            end = "endif()"
        else:
            i += 1
            continue
        while i < len(lines):
            t = lines[i].strip()
            if t and not t.startswith("#"):
                out.append(lines[i].rstrip())
            i += 1
            if t == end:
                break
    return "\n".join(out)


def engine_fnv(paths):
    """FNV-1a 64 over the ENGINE: the sorted production files app/src/main/cpp/resampler_*.{cpp,h} (but not the declared-figures header, which is struck FROM the Engine), then handle_registry.h (the seam the Engine is
    reached through), then the per-source compile flags of CMakeLists.txt (engine_flags_text), each as name, NUL, bytes, every CR removed: the gtest computes the same value from the files at test time. A change of an
    Engine file, of the handle registry or of a flag that shapes the Engine's bits moves the hash (the pin READS TRUE when they change)."""
    import glob
    from strict_emit import fnv1a64
    names = sorted(os.path.basename(f) for f in glob.glob(os.path.join(paths.cpp_dir, "resampler_*.cpp")) + glob.glob(os.path.join(paths.cpp_dir, "resampler_*.h")))
    names = [n for n in names if n != DECLARED_HEADER]
    data = b"".join(n.encode() + b"\x00" + open(os.path.join(paths.cpp_dir, n), "rb").read() for n in names)
    data += b"handle_registry.h\x00" + open(os.path.join(paths.cpp_dir, "handle_registry.h"), "rb").read()
    cm = open(os.path.join(paths.cpp_dir, "CMakeLists.txt"), "rb").read().decode("utf8")
    data += b"CMakeLists.txt#engine-flags\x00" + engine_flags_text(cm).encode("utf8")
    return fnv1a64(data)


def _cells(p):
    """-> {label: (kind, cls, margin, scale)} of a pair row (kind 'sig' | 'flt')"""
    out = {}
    for kind, items, per, names in (("sig", p["sig"], SIGS, SIG_NAMES), ("flt", p["flt"], FILTERS, FILTER_NAMES)):
        for m in range(MODES):
            for y in range(YARDS):
                for c in range(per):
                    cell = items[(m * YARDS + y) * per + c]
                    label = "%s->%s %s vs %s %s [%s]" % (p["src"], p["tgt"], MODE_NAMES[m], YARD_NAMES[y], names[c], "signal" if kind == "sig" else "filter")
                    scale = cell[2] if len(cell) > 2 else (float("nan") if _own_band_cell(label) else 0.0)      # a THDN24 signal cell without its band has no slack: NaN (freeze refuses it)
                    out[label] = (kind, cell[0], cell[1], scale)
    return out


def _slack(kind, margin, scale, own_band=False):
    if kind == "sig":
        if own_band:
            return scale           # THDN24: the cell's own band b (a NaN band makes every comparison false: no cell is called worsened or improved on it; freeze refuses the fragment)
        return SLACK["signal_db"] + SLACK["signal_rel"] * abs(margin)
    return SLACK["filter_abs"] + SLACK["filter_rel"] * max(abs(margin), scale)


def diff_docs(old, new_pairs, kinds=None, details=None):
    """-> (lines, counts): every cell whose judged status, class or margin (beyond the slack) changed between the frozen document and the fresh fragments.
    kinds (optional dict): filled with label -> "class" | "margin_only" | "na_changed" for every worsened or judged-set-changed cell (--accept-cells reads it)
    details (optional dict): filled with the same labels -> (old class, old margin, new class, new margin, new scale) (--accept-cells binds the listed figures to it; scale = a THDN24 cell's own band b, else the filter floor's scale).
    A pair of the old document ABSENT from new_pairs is reported ("REMOVED PAIR") and counted in counts["removed"]; freeze refuses it."""
    lines, counts = [], {"worsened": 0, "class_worsened": 0, "margin_only": 0, "na_changed": 0, "improved": 0, "unchanged": 0, "removed": 0}
    oldp = {(p["src"], p["tgt"]): p for p in old["pairs"]}
    for p in new_pairs:
        o = oldp.get((p["src"], p["tgt"]))
        if o is None:
            lines.append("NEW PAIR %s->%s" % (p["src"], p["tgt"]))
            counts["na_changed"] += 1
            if kinds is not None:
                kinds["%s->%s" % (p["src"], p["tgt"])] = "na_changed"
            continue
        oc, nc = _cells(o), _cells(p)
        for label in nc:
            _, ocls, om, _ = oc[label]
            kind, ncls, nm, nscale = nc[label]
            if (ocls == 3) != (ncls == 3):
                counts["na_changed"] += 1
                if kinds is not None:
                    kinds[label] = "na_changed"
                if details is not None:
                    details[label] = (ocls, om, ncls, nm, nscale)
                lines.append("NA-SET   %s: %s -> %s" % (label, "not judged" if ocls == 3 else "class %d margin %.6g" % (ocls, om), "not judged" if ncls == 3 else "class %d margin %.6g" % (ncls, nm)))
            elif ncls == 3:
                counts["unchanged"] += 1
            elif ncls > ocls or nm < om - _slack(kind, om, nscale, _own_band_cell(label)):
                counts["worsened"] += 1
                counts["class_worsened" if ncls > ocls else "margin_only"] += 1
                if kinds is not None:
                    kinds[label] = "class" if ncls > ocls else "margin_only"
                if details is not None:
                    details[label] = (ocls, om, ncls, nm, nscale)
                lines.append("WORSENED %s: class %d -> %d, margin %.9g -> %.9g%s" % (label, ocls, ncls, om, nm, " [CLASS]" if ncls > ocls else " [margin only]"))
            elif ncls < ocls or nm > om + _slack(kind, om, nscale, _own_band_cell(label)):
                counts["improved"] += 1
                lines.append("IMPROVED %s: class %d -> %d, margin %.9g -> %.9g" % (label, ocls, ncls, om, nm))
            else:
                counts["unchanged"] += 1
    newkeys = {(p["src"], p["tgt"]) for p in new_pairs}
    for (src, tgt) in oldp:
        if (src, tgt) not in newkeys:
            lines.append("REMOVED PAIR %s->%s (present in the frozen document, absent from the fresh fragments)" % (src, tgt))
            counts["removed"] += 1
    return lines, counts


def _cell_slack(label, margin, scale):
    """the slack a listed margin_now is bound to: the kind's measured resolution (signal, RESOLUTION_DB; THDN24: the cell's own band b, passed as scale) or the strict comparator's own slack (filter)"""
    name = label.rsplit(" [", 1)[0].rsplit(" ", 1)[1]
    if _own_band_cell(label):
        return scale               # THDN24: the cell's own band b
    if label.endswith("[signal]"):
        return RESOLUTION_DB[name]
    import math
    # a filter cell is deterministic (no reader): the listed figure is the diff's own "%.9g" print, so it may differ from the fresh margin by the strict comparator's slack or one unit of the printed ninth digit
    unit = 10.0 ** (math.floor(math.log10(abs(margin))) - 8) if margin else 0.0
    return max(_slack("flt", margin, scale), unit)


def check_listed(listed, kinds, details):
    """-> list of refusal strings for --accept-cells entries whose listed figures disagree with the FRESH reading (kinds / details of diff_docs): (a) the listed kind (from class_frozen / class_now: a judged-set change when either
    is 3, class-worsened when class_now > class_frozen, else margin-only) must equal the fresh kind; (b) class_frozen / class_now must equal the fresh classes; (c) margin_now must equal the fresh margin within _cell_slack
    (and margin_frozen the frozen one, likewise). The cell must have worsened (be in kinds) -- the staleness refusal precedes this."""
    bad = []
    for label, c in listed.items():
        ocls, om, ncls, nm, nscale = details[label]
        cscale = nscale if _own_band_cell(label) else 0.0
        lk = "na_changed" if 3 in (c.get("class_frozen"), c.get("class_now")) else ("class" if c.get("class_now", -1) > c.get("class_frozen", 99) else "margin_only")
        if lk != kinds[label]:
            bad.append("%s: listed kind %s, fresh kind %s" % (label, lk, kinds[label]))
            continue
        if (c.get("class_frozen"), c.get("class_now")) != (ocls, ncls):
            bad.append("%s: listed classes %s -> %s, fresh %s -> %s" % (label, c.get("class_frozen"), c.get("class_now"), ocls, ncls))
            continue
        if ncls == 3 or ocls == 3:
            continue
        for key, fresh in (("margin_now", nm), ("margin_frozen", om)):
            if key not in c or abs(float(c[key]) - fresh) > _cell_slack(label, fresh, cscale):
                bad.append("%s: listed %s %s, fresh %.9g (beyond the kind's resolution %.3g)" % (label, key, c.get(key), fresh, _cell_slack(label, fresh, cscale)))
                break
    return bad


def _thdn24_cell_refusal(cell):
    """-> None if a judged THDN24 signal cell is [class, margin, b, [pbar_E...], [pbar_Y...], [z...]] with b a finite non-negative number, every p-bar finite and non-negative and every z finite and positive, else the reason.
    The old 3-element form [class, margin, b] (no measured inputs) is REFUSED here: the record must state b with p-bar_E, p-bar_Y and z, the measured inputs b was computed from. The FROZEN document's older cells are still read (diff_docs reads only class, margin and b)."""
    ok = lambda v: isinstance(v, (int, float)) and v == v and abs(v) != float("inf")
    if len(cell) != 6:
        return "%d elements, wants 6 (class, margin, b, p-bar_E, p-bar_Y, z)" % len(cell)
    if not (ok(cell[2]) and cell[2] >= 0.0):
        return "b %r is not a finite non-negative number" % (cell[2],)
    for name, lst, lo_open in (("p-bar_E", cell[3], False), ("p-bar_Y", cell[4], False), ("z", cell[5], True)):
        if not (isinstance(lst, list) and len(lst) >= 1 and all(ok(v) and (v > 0.0 if lo_open else v >= 0.0) for v in lst)):
            return "%s %r is not a list of finite %s numbers" % (name, lst, "positive" if lo_open else "non-negative")
    if not (len(cell[3]) == len(cell[4]) == len(cell[5])):
        return "the p-bar_E, p-bar_Y and z lists differ in length"
    import paired
    if len(cell[3]) != len(paired.PHASES):
        return "the p-bar / z lists carry %d phases, the record has %d (THDN24 is judged on A and B only, but all %d phases' inputs are carried as data)" % (len(cell[3]), len(paired.PHASES), len(paired.PHASES))
    return None


def _regime_cell_refusal(name, cell):
    """-> None if a judged THDN64 / LINE / FLOOR / LOW90 signal cell is [class, margin, s, A, regime] with s finite and non-negative, regime 1 or 0, and A the regime slack paired.REGIME_SLACK_DB[name] exactly when regime is 1, exactly 0.0 when 0, else the reason.
    The old 2-element form [class, margin] (no slack, no regime flag) is REFUSED here: the record must state the slack and the regime flag it was judged with. A null (NaN meanDev, failed closed) is refused."""
    import paired
    ok = lambda v: isinstance(v, (int, float)) and not isinstance(v, bool) and v == v and abs(v) != float("inf")
    if len(cell) != 5:
        return "%d elements, wants 5 (class, margin, s, A, regime)" % len(cell)
    if not (ok(cell[2]) and cell[2] >= 0.0):
        return "s %r is not a finite non-negative number" % (cell[2],)
    if cell[4] not in (0, 1) or isinstance(cell[4], bool) or cell[4] is None:
        return "regime %r is not 0 or 1 (null = the yardstick's mean_dev was NaN)" % (cell[4],)
    want = paired.REGIME_SLACK_DB[name] if cell[4] == 1 else 0.0
    if not (ok(cell[3]) and cell[3] == want):
        return "A %r is not %r, the slack for regime %d" % (cell[3], want, cell[4])
    return None


def freeze(paths, frag_dir, accept_reason=None, log=print, accept_class_reason=None, accept_cells=None):
    """fold the gtest's per-pair fragments into baseline/strict_iplusp.json and emit the header. REFUSES (exit 3) if the fragments are stale (another record or Engine than the current files). Against the
    existing frozen document it also refuses, by kind: (1) a judged cell whose CLASS worsened, unless accept_class_reason is given (--accept-class-worsened); (2) a judged cell whose margin shrank beyond the
    slack with its class unchanged, or a change of the set of judged cells, unless accept_reason is given (--accept-worsened). Each accepted reason is recorded separately in the JSON ('accepted'). Improvements
    (cures) are never refused and need no reason; the gtest passes a cured cell without a re-freeze, so freezing is owed after an Engine edit (the engine-source pin) and at the claim gate."""
    from strict_emit import load_record
    rec = load_record(paths)
    rfnv, efnv = record_fnv(paths), engine_fnv(paths)
    pairs = []
    for h, r in enumerate(rec["pairs"]):
        p = os.path.join(frag_dir, "pair_%d.json" % h)
        if not os.path.exists(p):
            raise RuntimeError("missing fragment " + p)
        d = json.load(open(p))
        if (d["h"], d["src"], d["tgt"]) != (h, r["src"], r["tgt"]):
            raise RuntimeError("fragment %d is for %s->%s, the record's pair is %s->%s" % (h, d["src"], d["tgt"], r["src"], r["tgt"]))
        if d.get("record_fnv") != rfnv or d.get("engine_fnv") != efnv:
            raise RuntimeError("fragment %d is STALE: struck against record %s / engine %s, the current files are %s / %s (rebuild, re-run the freezer)" % (h, d.get("record_fnv"), d.get("engine_fnv"), rfnv, efnv))
        if len(d["sig"]) != MODES * YARDS * SIGS or len(d["flt"]) != MODES * YARDS * FILTERS:
            raise RuntimeError("fragment %d has the wrong shape" % h)
        for m in range(MODES):                 # a judged THDN24 cell carries its own band and the measured inputs of it: [class, margin, b, [pbar_E per phase], [pbar_Y per phase], [z per phase]]
            for y in range(YARDS):
                cell = d["sig"][(m * YARDS + y) * SIGS + SIG_NAMES.index("THDN24")]
                why = None if cell[0] == 3 else _thdn24_cell_refusal(cell)
                if why:
                    raise RuntimeError("fragment %d: the THDN24 cell of mode %s vs %s is refused: %s (the freezer writes [class, margin, b, [pbar_E], [pbar_Y], [z]]; an older fragment must be re-struck: rebuild and re-run the freezer)" % (h, MODE_NAMES[m], YARD_NAMES[y], why))
                for name in ("THDN64", "LINE", "FLOOR", "LOW90"):      # the four regime cells: [class, margin, s, A, regime]; an older 2-element fragment is refused by name
                    rc = d["sig"][(m * YARDS + y) * SIGS + SIG_NAMES.index(name)]
                    if rc[0] == 3:
                        continue
                    why = _regime_cell_refusal(name, rc)
                    if why:
                        raise RuntimeError("fragment %d: the %s cell of mode %s vs %s is refused: %s (the freezer writes [class, margin, s, A, regime]; an older fragment must be re-struck: rebuild and re-run the freezer)" % (h, name, MODE_NAMES[m], YARD_NAMES[y], why))
        pairs.append({"src": d["src"], "tgt": d["tgt"], "sig": d["sig"], "flt": d["flt"]})
    accepted = []
    if os.path.exists(json_path(paths)):
        old = json.load(open(json_path(paths), encoding="utf8"))
        accepted = list(old.get("accepted", []))
        kinds, details = {}, {}
        lines, counts = diff_docs(old, pairs, kinds, details)
        log("[freeze] diff against the frozen document: %s" % counts)
        for l in lines:
            log("[freeze]   " + l)
        if counts["removed"]:
            log("[freeze] REFUSED: %d pair(s) of the frozen document are absent from the fresh fragments (a record that lost pairs is not a fold)" % counts["removed"])
            raise SystemExit(3)
        listed = {}
        if accept_cells:
            if accept_class_reason:
                log("[freeze] REFUSED: --accept-class-worsened may not be combined with --accept-cells; list every class-worsened cell with its own reason")
                raise SystemExit(3)
            # PER-CELL accept (--accept-cells <json>): a list of {"cell": the diff's label, "reason": text, ...}. It accepts EXACTLY the listed cells, each with its own reason, and REFUSES if a listed
            # cell did not worsen (stale list), if a listed cell is listed twice, or if ANY worsened (class, margin-only or judged-set-changed) cell is not listed. The blanket --accept-worsened is refused together
            # with --accept-cells.
            for c in json.load(open(accept_cells, encoding="utf8")):
                if c["cell"] in listed:
                    log("[freeze] REFUSED: cell listed twice in %s: %s" % (accept_cells, c["cell"]))
                    raise SystemExit(3)
                if not c.get("reason"):
                    log("[freeze] REFUSED: cell without a reason in %s: %s" % (accept_cells, c["cell"]))
                    raise SystemExit(3)
                listed[c["cell"]] = c
            stale = [c for c in listed if c not in kinds]
            if stale:
                log("[freeze] REFUSED: %d listed cell(s) did not worsen (stale list): %s" % (len(stale), stale[:5]))
                raise SystemExit(3)
            mismatched = check_listed(listed, kinds, details)
            if mismatched:
                log("[freeze] REFUSED: %d listed cell(s) disagree with the fresh reading (kind or margin): %s" % (len(mismatched), mismatched[:5]))
                raise SystemExit(3)
            unlisted_hard = [c for c, k in kinds.items() if k in ("class", "na_changed") and c not in listed]
            if unlisted_hard:
                log("[freeze] REFUSED: %d class-worsened / judged-set cell(s) are not in %s: %s" % (len(unlisted_hard), accept_cells, unlisted_hard[:5]))
                raise SystemExit(3)
            unlisted_margin = [c for c, k in kinds.items() if k == "margin_only" and c not in listed]
            if unlisted_margin:   # ANY unlisted worsened cell, margin-only included, is refused; the blanket --accept-worsened is not available with --accept-cells
                log("[freeze] REFUSED: %d margin-only shrink(s) are not listed in %s: %s" % (len(unlisted_margin), accept_cells, unlisted_margin[:5]))
                raise SystemExit(3)
            if accept_reason:
                log("[freeze] REFUSED: --accept-worsened (a blanket) may not be combined with --accept-cells; list every worsened cell")
                raise SystemExit(3)
            accepted.append({"reason": accept_reason or "", "per_cell": [listed[c] for c in sorted(listed)], "listed_class": sum(1 for c in listed if kinds[c] == "class"), "listed_margin_only": sum(1 for c in listed if kinds[c] == "margin_only"),
                             "improved": counts["improved"], "record_fnv1a64": rfnv, "engine_fnv1a64": efnv})
            log("[freeze] ACCEPTED %d listed cell(s) (%s)" % (len(listed), accept_cells))
        elif counts["worsened"] or counts["na_changed"]:
            if counts["class_worsened"] and not accept_class_reason:
                log("[freeze] REFUSED: %d cell(s) worsened in CLASS; accept deliberately and separately with --accept-class-worsened <reason>" % counts["class_worsened"])
                raise SystemExit(3)
            if (counts["margin_only"] or counts["na_changed"]) and not accept_reason:
                log("[freeze] REFUSED: %d cell(s) shrank in margin only and %d changed their judged status; accept deliberately with --accept-worsened <reason>" % (counts["margin_only"], counts["na_changed"]))
                raise SystemExit(3)
            entry = {"reason": accept_reason or "", "worsened": counts["worsened"], "na_changed": counts["na_changed"], "improved": counts["improved"], "record_fnv1a64": rfnv, "engine_fnv1a64": efnv,
                     "class_worsened": counts["class_worsened"], "margin_only": counts["margin_only"], "judged_set_changed": counts["na_changed"]}
            if accept_class_reason:
                entry["class_reason"] = accept_class_reason
            accepted.append(entry)
            log("[freeze] ACCEPTED (class: %s; margin / judged set: %s)" % (accept_class_reason, accept_reason))
    else:
        log("[freeze] first freeze: no frozen document to compare with")
    doc = {"schema": "iplusp/2", "record_fnv1a64": rfnv, "engine_fnv1a64": efnv, "slack": SLACK, "accepted": accepted, "pairs": pairs}
    with open(json_path(paths), "w", encoding="utf8", newline="\n") as fh:
        fh.write(canonical(doc))
    emit(paths, log)


def _row(p):
    def arr(items, per, with_margin_only):
        out = []
        for m in range(MODES):
            ys = []
            for y in range(YARDS):
                base = (m * YARDS + y) * per
                ys.append(items[base:base + per])
            out.append(ys)
        return out
    return arr(p["sig"], SIGS, True), arr(p["flt"], FILTERS, False)


def render_header(doc):
    o = ["// GENERATED by tools/resampler_bench/strict_iplusp.py from baseline/strict_iplusp.json -- do not edit by hand. Check: bench.py --check-tables (byte-exact).",
         "// The FROZEN I1-P verdicts. Per pair of the strict record, the LIVE Engine's verdict class and margin per (mode, yardstick, signal cell) by the paired rule and per",
         "// (mode, held filter cell, yardstick) by the strict comparator, struck from the final tree. The gtest ResamplerStrictIPlusPVerdicts re-measures them: no class worsens, no margin shrinks below the frozen one",
         "// minus the slack, and the live WORSE / TRAILS cells are a SUBSET of kExpectedRed (a new red fails by name; a cured cell passes, printed CURED). Class codes: signal 0 CLOSER 1 TIED 2 WORSE; filter 0 MEETS 2 TRAILS; 3 = not judged.",
         "// Index order: [mode E0..E3][yardstick VHQ_LIN, VHQ_MP, VHQ_P33][cell: signal THDN64 THDN24 LINE FLOOR LOW90 / filter RIP RIPX F3 CAR DC PH IMG STOP ALI ALIT].",
         "// Pinned to the strict record's bytes (kPinnedRecordFnv1a64): re-measuring the record without re-freezing fails the gtest.",
         "#pragma once",
         "",
         "namespace voxmachina::resampler_strict_iplusp {",
         "",
         "inline constexpr unsigned long long kPinnedRecordFnv1a64 = 0x%016XULL;" % doc["record_fnv1a64"],
         "// the production resampler sources (app/src/main/cpp/resampler_*.{cpp,h}) the verdicts were struck from: the gtest recomputes the hash and fails on a difference",
         "inline constexpr unsigned long long kEngineFnv1a64 = 0x%016XULL;" % doc.get("engine_fnv1a64", 0),
         "inline constexpr double kSignalSlackDb = %r, kSignalSlackRel = %r, kFilterSlackAbs = %r, kFilterSlackRel = %r;" % (
             SLACK["signal_db"], SLACK["signal_rel"], SLACK["filter_abs"], SLACK["filter_rel"]),
         "",
         "struct Row {",
         "    int src; int tgt;",
         "    signed char sigCls[4][3][5];",
         "    double sigMargin[4][3][5];",
         "    signed char fltCls[4][3][10];",
         "    double fltMargin[4][3][10];",
         "};",
         "struct Red { short pair; signed char kind; signed char mode; signed char yard; signed char cell; };   // kind 0 signal, 1 filter",
         "",
         "inline constexpr Row kRows[] = {"]
    red = []
    for h, p in enumerate(doc["pairs"]):
        sig, flt = _row(p)
        cs = "{" + ", ".join("{" + ", ".join("{" + ", ".join(str(c[0]) for c in cells) + "}" for cells in ys) + "}" for ys in sig) + "}"
        ms = "{" + ", ".join("{" + ", ".join("{" + ", ".join(repr(float(c[1])) if c[0] != 3 else "0.0" for c in cells) + "}" for cells in ys) + "}" for ys in sig) + "}"
        cf = "{" + ", ".join("{" + ", ".join("{" + ", ".join(str(c[0]) for c in cells) + "}" for cells in ys) + "}" for ys in flt) + "}"
        mf = "{" + ", ".join("{" + ", ".join("{" + ", ".join(repr(float(c[1])) if c[0] != 3 else "0.0" for c in cells) + "}" for cells in ys) + "}" for ys in flt) + "}"
        o.append("    {%d, %d,\n     %s,\n     %s,\n     %s,\n     %s}," % (p["src"], p["tgt"], cs, ms, cf, mf))
        for kind, grid in ((0, sig), (1, flt)):
            for m, ys in enumerate(grid):
                for y, cells in enumerate(ys):
                    for c, cell in enumerate(cells):
                        if cell[0] == 2:
                            red.append("{%d, %d, %d, %d, %d}" % (h, kind, m, y, c))
    o += ["};",
          "inline constexpr int kRowCount = %d;" % len(doc["pairs"]),
          "static_assert(sizeof(kRows) / sizeof(kRows[0]) == kRowCount, \"the row list and its count disagree\");",
          "",
          "// the explicit expected-red set: every WORSE (signal) and TRAILS (filter) cell of the rows above",
          "inline constexpr Red kExpectedRed[] = {" + ("\n    " + ",\n    ".join(red) + ",\n" if red else "{0, 0, 0, 0, 0}") + "};",
          "inline constexpr int kExpectedRedCount = %d;" % len(red),
          "",
          "}  // namespace voxmachina::resampler_strict_iplusp",
          ""]
    return "\n".join(o)


def emit(paths, log=print):
    if not os.path.exists(json_path(paths)):
        log(f"[emit] strict I1-P: no {JSON_NAME} yet (strict_iplusp.py freeze); skipped")
        return
    doc = json.load(open(json_path(paths), encoding="utf8"))
    with open(header_path(paths), "w", encoding="utf8", newline="\n") as fh:
        fh.write(render_header(doc))
    log(f"[emit] {header_path(paths)}")


def check(paths, diff_one, log=print):
    """the JSON canonical, pinned to the CURRENT strict record, and the header re-derived from it"""
    if not os.path.exists(json_path(paths)):
        log(f"[check-tables] MISSING {json_path(paths)}")
        return False
    doc = json.load(open(json_path(paths), encoding="utf8"))
    ok = True
    if doc.get("record_fnv1a64") != record_fnv(paths):
        log("[check-tables] STRICT I1-P: strict_iplusp.json is pinned to another strict record: re-freeze (strict_iplusp.py freeze)")
        ok = False
    if doc.get("engine_fnv1a64") != engine_fnv(paths):
        log("[check-tables] STRICT I1-P: strict_iplusp.json was struck from other production resampler sources: re-freeze (strict_iplusp.py freeze; a regression needs --accept-worsened <reason>)")
        ok = False
    ok = diff_one(json_path(paths), canonical(doc), log) and ok
    ok = diff_one(header_path(paths), render_header(doc), log) and ok
    return ok


if __name__ == "__main__":
    from config import Paths
    if len(sys.argv) >= 3 and sys.argv[1] == "freeze":
        reason = class_reason = cells_json = None
        rest = sys.argv[3:]
        while rest:
            if len(rest) >= 2 and rest[0] == "--accept-worsened":
                reason = rest[1]
            elif len(rest) >= 2 and rest[0] == "--accept-class-worsened":
                class_reason = rest[1]
            elif len(rest) >= 2 and rest[0] == "--accept-cells":
                cells_json = rest[1]
            else:
                print(__doc__)
                sys.exit(2)
            rest = rest[2:]
        freeze(Paths(), sys.argv[2], reason, accept_class_reason=class_reason, accept_cells=cells_json)
    else:
        print(__doc__)
        sys.exit(2)
