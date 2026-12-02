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

"""The strict gate's RUNNER. One command shards a gtest run BY PAIR.

    python tools/resampler_bench/run_strict.py default [--build C:\\t\\smB] [--scalar]
    python tools/resampler_bench/run_strict.py freeze  --dir <fragment dir> [--build ...]
    python tools/resampler_bench/run_strict.py claim   [--build ...]
    python tools/resampler_bench/run_strict.py parity  [--build ...]      (scalar digests == vector digests)

Why by pair. gtest's own shard index scatters one pair's suites across processes and defeats the per-process caches (the live signal
stimuli, the Engine impulse responses, the four-mode filter figures): they are all keyed by pair. Here the 272 pairs are split into
`--groups` groups (default 16), balanced by a cost estimate (deep pairs cost about 3x a small one), and each group is one process whose
--gtest_filter names that group's pairs in EVERY PerPair suite. The non-PerPair tests run in one extra process.

Modes.
  default  the guard run: `-*ExpectedRed*:*Freezer*:ResamplerStrictParity.*` (README_strict, "The two runs"), on the VECTOR binary
           (`--scalar` runs the scalar binary instead; the scalar one is licensed by parity, not by this run).
  freeze   RS_IPLUSP_FREEZE_DIR=<dir>, `PerPair/ResamplerStrictIPlusPVerdicts.*` only; the tests write their fragments and SKIP.
           Then: python tools/resampler_bench/strict_iplusp.py freeze <dir>.
  claim    `*ExpectedRed*` (the "yes" witnesses; the same sharding).
  parity   the digest writer (`PerPair/ResamplerStrictParityFreezer.*`, RS_PARITY_WRITE_DIR) on the vector then the scalar binary, then the
           checker `ResamplerStrictParity.*` (vector binary) over the two digest directories; it fails by name at the first differing
           (pair, mode, item).

Assertions made on EVERY run (this runner is its own test): (1) the union of the process filters covers each of the 272 pairs exactly once
in every PerPair suite, and every test of the base filter exactly once overall (a missing or duplicated test id is NAMED); (2) the number of
tests the processes report as run equals the expected total. Any mismatch is a loud failure (exit 3). Exit 0 only if every process passed
and both assertions hold. TMP and TEMP are C:\\t (the Robolectric/sqlite MAX_PATH limit applies to temp files here too).
"""
import argparse
import math
import os
import re
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))
DEFAULT_BUILD = r"C:\t\smB"
WORK = r"C:\t\smB_runs"
EXPECTED_PAIRS = 272

BASE_NEGATIVE = "-*ExpectedRed*:*Freezer*:ResamplerStrictParity.*"


#: Measured seconds of the non-PerPair tests that take 1 s or more (default run, 8 processes); every other test is estimated at NONPERPAIR_DEFAULT_S. The table only balances the shards; a stale
#: entry costs balance, never correctness (the coverage assertion is exact).
NONPERPAIR_DEFAULT_S = 0.5
NONPERPAIR_SECONDS = {
    "ResamplerStrictReader.TheLiveReaderOnTheIdealStimulusReproducesTheFrozenIdeal": 133, "ResamplerCeiling.PeakBuildBytesBoundsTheHeapPeakOfCreateAtEveryChannelCount": 105,
    "ResamplerFloorsHeader.FloorsHeaderIsTheHarnessEmission": 89, "ResamplerFence.TrigDesignCheckExitsZero": 63, "ResamplerFence.ShapedBitTablesCheckTablesExitsZero": 38,
    "ResamplerCeiling.ProductionCallShapeDropsNothingOnEveryDftUpNPair_Brickwall": 38, "ResamplerCeiling.ProductionCallShapeDropsNothingOnEveryDftUpNPair_Mathematical": 38,
    "ResamplerStrictImpulse.PositiveControlsAndLiveStopbandOnRepresentativeUpwardPairs": 37, "ResamplerCeiling.ProductionCallShapeDropsNothingOnEveryDftUpNPair_MinimumPhase": 36,
    "ResamplerCeiling.ProductionCallShapeDropsNothingOnEveryDftUpNPair_Apodizing": 34, "ResamplerG1StageB.TheDftMinPhaseNfftMultipleIs64AndEveryE1E2CreateSucceeds": 24,
    "ResamplerGoldens.TheHostCascadeReproducesEveryCommittedGoldenVectorBitForBit": 21, "ResamplerI2ExactIntervalMinimumPhase.QkInGivesPkOutOnEveryPair": 16,
    "ResamplerDoubleDomain.TheFloatOutputIsTheFloat32CastOfTheDoubleOutputSampleForSampleIncludingAcrossTheRingAndFlush": 16, "ResamplerI2ExactIntervalApodizing.QkInGivesPkOutOnEveryPair": 11,
    "ResamplerFilterDesign.CheckTwinPassesOnTheCommittedTwinMapBeforeAnyEmit": 8, "ResamplerMinimumPhase.TheMinimumPhaseTablesAreBitIdenticalAcrossHandles": 6,
    "ResamplerStageAPhWindow.TheWindowCoversALongTailAndTheEngineReadingIsConverged": 4, "ResamplerPositiveControl.ADoubleDomainNoiseFloorThreeDbAboveVhqFailsTheI1Floor": 4,
    "ResamplerI1PerStage.EveryStageOfTheIterationSubsetMeetsItsOwnStopbandFigureInEveryMode": 3, "ResamplerMinimumPhase.TheCascadeEqualsADirectReferenceConvolutionOfItsOwnStageTaps": 3,
    "ResamplerFlushContract.FlushIsFiniteThenZeroRepeatedlyIntoAnyBufferSize": 3,
}
NONPERPAIR_SHARDS = 6


def shard_nonperpair(ids, n):
    """Split the non-PerPair test ids into n shards, longest-processing-time-first by the measured seconds above. -> list of lists (empty shards dropped)."""
    shards = [{"cost": 0.0, "ids": []} for _ in range(n)]
    for t in sorted(ids, key=lambda t: -NONPERPAIR_SECONDS.get(t, NONPERPAIR_DEFAULT_S)):
        s = min(shards, key=lambda s: s["cost"])
        s["ids"].append(t)
        s["cost"] += NONPERPAIR_SECONDS.get(t, NONPERPAIR_DEFAULT_S)
    return [s for s in shards if s["ids"]]


def pair_rates(name):
    m = re.search(r"(\d+)_to_(\d+)$", name)
    return int(m.group(1)), int(m.group(2))


def cost_of(pair):
    """Estimated seconds of one pair across every PerPair suite, fitted to a measured freeze run (16 processes): a pair costs
    about 20 s plus a term in its OUTPUT rate (the spectra are SegN(R) long: 25-70 s at R <= 48 kHz, ~100 s at 176-192 kHz, ~225 s at 352.8-384 kHz,
    ~650 s at 705.6-768 kHz) plus a small term in its input rate (the Engine renders)."""
    s, r = pair
    return 18.0 + 1.0e-6 * r ** 1.5 + 1.5e-4 * s


def list_tests(binary, gtest_filter, env):
    """The set of test ids ('Suite.Test/param' with PerPair suites prefixed) a --gtest_filter selects, by --gtest_list_tests."""
    out = subprocess.run([binary, "--gtest_list_tests", "--gtest_filter=" + gtest_filter], capture_output=True, text=True, env=env, check=True).stdout
    ids, suite = [], None
    for line in out.splitlines():
        if not line.strip() or line.startswith("Running main"):
            continue
        if not line.startswith(" "):
            suite = line.split("#")[0].strip()
        else:
            ids.append(suite + line.split("#")[0].strip())
    return ids


def split_groups(pairs, n):
    """Longest-processing-time-first into n groups balanced by cost_of."""
    groups = [{"cost": 0.0, "pairs": []} for _ in range(n)]
    for p in sorted(pairs, key=lambda p: -cost_of(p)):
        g = min(groups, key=lambda g: g["cost"])
        g["pairs"].append(p)
        g["cost"] += cost_of(p)
    return [g for g in groups if g["pairs"]]


def pin_to_core(proc, slot, smt_stride):
    """Windows: pin the child to ONE logical processor of its own physical core (slot s -> logical processor s * smt_stride; the two SMT siblings of a core are adjacent), so no two of the
    concurrent processes share a core's execution units. A failure to pin is not an error (the run is merely slower)."""
    try:
        import ctypes
        ctypes.windll.kernel32.SetProcessAffinityMask(int(proc._handle), 1 << (slot * smt_stride))
    except Exception:
        pass


def run_processes(jobs, max_procs, log_dir, pin=True):
    """jobs: list of dict(name, cmd, env). Runs at most max_procs at once, each on its own core; returns results in job order."""
    os.makedirs(log_dir, exist_ok=True)
    results = [None] * len(jobs)
    slots = list(range(max_procs))
    lock = threading.Lock()
    sem = threading.Semaphore(max_procs)
    smt_stride = 2 if (os.cpu_count() or 1) >= 2 * max_procs else 1

    def work(i, job):
        with sem:
            with lock:
                slot = slots.pop(0)
            try:
                log = os.path.join(log_dir, job["name"] + ".log")
                t0 = time.time()
                with open(log, "wb") as f:
                    p = subprocess.Popen(job["cmd"], stdout=f, stderr=subprocess.STDOUT, env=job["env"])
                    if pin and os.name == "nt":
                        pin_to_core(p, slot, smt_stride)
                    rc = p.wait()
                text = open(log, "rb").read().decode("utf-8", "replace")
                results[i] = {"name": job["name"], "rc": rc, "secs": time.time() - t0, "log": log, "text": text}
            finally:
                with lock:
                    slots.append(slot)

    threads = [threading.Thread(target=work, args=(i, j)) for i, j in enumerate(jobs)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    return results


def summarise(res):
    ran = re.findall(r"\[==========\] (\d+) tests? from \d+ test suites? ran", res["text"])
    passed = re.findall(r"\[  PASSED  \] (\d+) tests?", res["text"])
    skipped = re.findall(r"\[  SKIPPED \] (\d+) tests?", res["text"])
    failed = sorted(set(re.findall(r"^\[  FAILED  \] (\S+)", res["text"], re.M)))
    return {"ran": int(ran[-1]) if ran else None, "passed": int(passed[-1]) if passed else 0,
            "skipped": int(skipped[-1]) if skipped else 0, "failed": failed}


def execute(label, jobs, expected, max_procs, log_dir, pin=True):
    t0 = time.time()
    print("%s: %d processes (<= %d at once), expected %d tests; logs in %s" % (label, len(jobs), max_procs, expected, log_dir))
    # the heaviest group first; the non-PerPair process leads (it is the longest single stream of unsharded tests)
    order = sorted(range(len(jobs)), key=lambda i: -jobs[i].get("cost", 0.0))   # longest first (the non-PerPair shards carry a +100000 bias so they lead)
    res = run_processes([jobs[i] for i in order], max_procs, log_dir, pin)
    wall = time.time() - t0
    ok, total_ran = True, 0
    print("%-28s %5s %7s %7s %7s  %s" % ("process", "rc", "ran", "passed", "secs", "failed"))
    for r in sorted(res, key=lambda r: r["name"]):
        s = summarise(r)
        if r["rc"] != 0 or s["failed"] or s["ran"] is None:
            ok = False
        total_ran += s["ran"] or 0
        print("%-28s %5d %7s %7d %7.0f  %s" % (r["name"], r["rc"], s["ran"], s["passed"], r["secs"], ", ".join(s["failed"][:6]) + (" ..." if len(s["failed"]) > 6 else "")))
    if total_ran != expected:
        ok = False
        print("COUNT FAIL: the processes ran %d tests, the expected total is %d" % (total_ran, expected))
    print("%s: wall %.0f s (%.1f min), %d/%d tests ran, %s" % (label, wall, wall / 60.0, total_ran, expected, "PASS" if ok else "FAIL"))
    return ok


def environment(extra=None):
    env = dict(os.environ)
    env["TMP"] = env["TEMP"] = r"C:\t"
    env["GTEST_COLOR"] = "no"
    for k in ("RS_IPLUSP_FREEZE_DIR", "RS_YARD_FILTER_FREEZE_DIR", "RS_PARITY_WRITE_DIR", "RS_PARITY_VECTOR_DIR", "RS_PARITY_SCALAR_DIR"):
        env.pop(k, None)   # an ordinary run must not inherit a freezer's environment (ResamplerStrictGuard)
    env.update(extra or {})
    return env


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("mode", choices=("default", "freeze", "claim", "parity", "yardfreeze", "floorfreeze"))
    ap.add_argument("--build", default=DEFAULT_BUILD, help="the build tree holding resampler_tests.exe and resampler_tests_scalar.exe (default %s)" % DEFAULT_BUILD)
    ap.add_argument("--scalar", action="store_true", help="default/claim/freeze: run the scalar binary instead of the vector one")
    ap.add_argument("--groups", type=int, default=16, help="pair groups (default 16)")
    ap.add_argument("--max-procs", type=int, default=8, help="concurrent processes (default 8: the host is memory-bandwidth bound; measured throughput peaks at 6-8 processes and falls beyond, so 16 is slower)")
    ap.add_argument("--no-pin", action="store_true", help="do not pin each process to its own physical core (Windows)")
    ap.add_argument("--dir", default=None, help="freeze: the fragment directory (RS_IPLUSP_FREEZE_DIR)")
    ap.add_argument("--coverage-only", action="store_true", help="make the coverage assertions (every pair of every PerPair suite exactly once) and stop; runs no test")
    a = ap.parse_args(argv)

    vec = os.path.join(a.build, "resampler_tests.exe")
    sca = os.path.join(a.build, "resampler_tests_scalar.exe")
    binary = sca if a.scalar else vec
    stamp = time.strftime("%Y%m%d_%H%M%S")
    log_dir = os.path.join(WORK, "%s_%s" % (a.mode, stamp))
    wall0 = time.time()

    if a.mode in ("default", "claim"):
        positive = "*" if a.mode == "default" else "*ExpectedRed*"
        negative = BASE_NEGATIVE if a.mode == "default" else ""
        env = environment()
        # default: base = "*" - negatives; claim: base = "*ExpectedRed*"; the PerPair patterns of a group are narrowed to the claim suites
        ok, expected, jobs = coverage_jobs(binary, a.mode, positive, negative, env, a.groups)
        if not ok:
            return 3
        if a.coverage_only:
            return 0
        good = execute(a.mode, jobs, expected, a.max_procs, log_dir, not a.no_pin)
    elif a.mode == "yardfreeze":
        # re-strike the yardsticks' filter figures through the C++ readers (README_strict, "Re-striking the yardsticks' filter figures"); then copy <dir>/pair_*.json to <work>/out_cppfilter/
        if not a.dir:
            ap.error("yardfreeze needs --dir")
        os.makedirs(a.dir, exist_ok=True)
        probe = os.path.join(HERE, "build", "bin", "soxr_probe.exe" if os.name == "nt" else "soxr_probe")
        env = environment({"RS_YARD_FILTER_FREEZE_DIR": os.path.abspath(a.dir), "RS_SOXR_PROBE": probe})
        ok, expected, jobs = coverage_jobs(binary, "freeze", "PerPair/ResamplerStrictFreezer.*", "", env, a.groups)
        if not ok:
            return 3
        if a.coverage_only:
            return 0
        good = execute("yardfreeze", jobs, expected, a.max_procs, log_dir, not a.no_pin)
        print("yardfreeze: %d file(s) in %s" % (len([f for f in os.listdir(a.dir) if f.endswith(".json")]), a.dir))
    elif a.mode == "floorfreeze":
        # the scoped frozen-floor freezer: then python tools/resampler_bench/strict_floors.py freeze <dir>
        if not a.dir:
            ap.error("floorfreeze needs --dir")
        os.makedirs(a.dir, exist_ok=True)
        env = environment({"RS_FLOOR_FREEZE_DIR": os.path.abspath(a.dir)})
        ok, expected, jobs = coverage_jobs(binary, "freeze", "PerPair/ResamplerStrictFloorFreezer.*", "", env, a.groups)
        if not ok:
            return 3
        if a.coverage_only:
            return 0
        good = execute("floorfreeze", jobs, expected, a.max_procs, log_dir, not a.no_pin)
    elif a.mode == "freeze":
        if not a.dir:
            ap.error("freeze needs --dir")
        os.makedirs(a.dir, exist_ok=True)
        env = environment({"RS_IPLUSP_FREEZE_DIR": os.path.abspath(a.dir)})
        ok, expected, jobs = coverage_jobs(binary, "freeze", "PerPair/ResamplerStrictIPlusPVerdicts.*", "", env, a.groups)
        if not ok:
            return 3
        if a.coverage_only:
            return 0
        good = execute("freeze", jobs, expected, a.max_procs, log_dir, not a.no_pin)
        frags = [f for f in os.listdir(a.dir) if f.endswith(".json")]
        print("freeze: %d fragment file(s) in %s; next: python tools/resampler_bench/strict_iplusp.py freeze %s" % (len(frags), a.dir, a.dir))
    else:
        base = os.path.join(WORK, "parity_%s" % stamp)
        dirs = {"vector": os.path.join(base, "vector"), "scalar": os.path.join(base, "scalar")}
        good = True
        for name, exe in (("vector", vec), ("scalar", sca)):
            os.makedirs(dirs[name], exist_ok=True)
            env = environment({"RS_PARITY_WRITE_DIR": dirs[name]})
            ok, expected, jobs = coverage_jobs(exe, "parity", "PerPair/ResamplerStrictParityFreezer.*", "", env, a.groups)
            if not ok:
                return 3
            if a.coverage_only:
                continue
            good = execute("parity writer (%s)" % name, jobs, expected, a.max_procs, os.path.join(log_dir, name), not a.no_pin) and good
        if a.coverage_only:
            return 0
        env = environment({"RS_PARITY_VECTOR_DIR": dirs["vector"], "RS_PARITY_SCALAR_DIR": dirs["scalar"]})
        chk = subprocess.run([vec, "--gtest_filter=ResamplerStrictParity.TheScalarBinaryEqualsTheVectorBinaryBitForBit"], env=env, capture_output=True, text=True)
        print(chk.stdout[-3000:])
        good = good and chk.returncode == 0 and "[  PASSED  ] 1 test" in chk.stdout
        print("parity: the scalar digests %s the vector digests" % ("EQUAL" if good else "DO NOT EQUAL (or the run failed)"))

    wall = time.time() - wall0
    print("run_strict %s: TOTAL wall time %.0f s (%.1f min) -> %s" % (a.mode, wall, wall / 60.0, "PASS" if good else "FAIL"))
    return 0 if good else 1


def coverage_jobs(binary, kind, positive, negative, env, groups):
    """Jobs for one sharded run. kind: default | claim | freeze | parity. For freeze/parity there is no non-PerPair process (the selection is
    one PerPair suite); for default/claim the extra process runs everything outside PerPair/."""
    sys.path.insert(0, HERE)
    from pairs import PAIRS
    assert len(PAIRS) == EXPECTED_PAIRS
    gs = split_groups(list(PAIRS), groups)
    jobs, filters = [], []
    tag = kind
    if kind in ("default", "claim"):
        if kind == "default":
            flt = "*" + negative + ":PerPair/*"
        else:
            flt = "*ExpectedRed*-PerPair/*"
        # the non-PerPair tests, sharded BY TEST (exact names, no caches shared between them) and balanced by their measured seconds
        for si, sh in enumerate(shard_nonperpair(list_tests(binary, flt, env), NONPERPAIR_SHARDS)):
            sflt = ":".join(sh["ids"])
            filters.append(sflt)
            jobs.append({"name": "%s_nonperpair_s%d" % (tag, si), "cmd": [binary, "--gtest_filter=" + sflt], "env": env, "cost": sh["cost"] + 100000.0})
    for gi, g in enumerate(gs):
        if kind == "default":
            pats = ":".join("PerPair/*/%d_to_%d" % p for p in sorted(g["pairs"]))
            flt = pats + negative
        elif kind == "claim":
            pats = ":".join("PerPair/ExpectedRed*/%d_to_%d" % p for p in sorted(g["pairs"]))
            flt = pats
        else:
            head = positive.split(".")[0]   # PerPair/<Suite>
            pats = ":".join("%s.*/%d_to_%d" % ((head,) + p) for p in sorted(g["pairs"]))
            flt = pats
        filters.append(flt)
        jobs.append({"name": "%s_g%02d" % (tag, gi), "cmd": [binary, "--gtest_filter=" + flt], "env": env, "cost": g["cost"]})
    # the base selection the filters must cover exactly
    if kind == "default":
        base_flt = "*" + negative
    elif kind == "claim":
        base_flt = "*ExpectedRed*"
    else:
        base_flt = positive
    ok = check_against(binary, base_flt, filters, env)
    return ok[0], ok[1], jobs


def check_against(binary, base_flt, filters, env):
    base = list_tests(binary, base_flt, env)
    seen = {}
    for flt in filters:
        for tid in list_tests(binary, flt, env):
            seen[tid] = seen.get(tid, 0) + 1
    ok = True
    baseset = set(base)
    missing = [t for t in base if t not in seen]
    dup = sorted(t for t, c in seen.items() if c > 1)
    extra = sorted(t for t in seen if t not in baseset)
    for label, items in (("MISSING from every process", missing), ("DUPLICATED across processes", dup), ("selected by a process but not in the base selection", extra)):
        if items:
            ok = False
            print("COVERAGE FAIL: %d test(s) %s:" % (len(items), label))
            for t in items[:40]:
                print("   " + t)
            if len(items) > 40:
                print("   ... and %d more" % (len(items) - 40))
    per_test = {}
    for tid in base:
        if tid.startswith("PerPair/"):
            st, _, pair = tid.rpartition("/")
            per_test.setdefault(st, set()).add(pair)
    for st, prs in sorted(per_test.items()):
        if len(prs) != EXPECTED_PAIRS:
            ok = False
            print("COVERAGE FAIL: %s covers %d pairs, expected %d" % (st, len(prs), EXPECTED_PAIRS))
    print("coverage: %d tests selected, %d PerPair suite-tests x %d pairs, each exactly once: %s" % (len(base), len(per_test), EXPECTED_PAIRS, "OK" if ok else "FAILED"))
    return ok, len(base)


if __name__ == "__main__":
    sys.exit(main())
