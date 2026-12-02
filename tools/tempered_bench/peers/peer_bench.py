#!/usr/bin/env python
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

"""PEER PARITY of the three tiers: Airwindows only, CPU and residue only (LSP Beat Breather is not runnable without a plugin host).

One command, from anywhere (the script path is the only argument-free entry; peers' folders are passed as paths, nothing is run from them):

    python tools/tempered_bench/peers/peer_bench.py [--airwindows C:\\t\\peers\\airwindows\\src] [--work C:\\t\\peers\\g3c_work]
                                                    [--ffmpeg <ffmpeg.exe>] [--camilla <camilladsp.exe>] [--out C:\\t\\peers\\g3c_results.json]

It prints a table per unit and writes the JSON. Units:

  1 SHELF      tier 1 (y = x + a LP1(x), LP1 = ButterworthDesign.lowPass order 1; the stage's recursion mirrored in C++: double state, float in/out)
               vs FFmpeg `lowshelf` p=1 (precision f32 as it ships, and f64) and CamillaDSP `LowshelfFO`, against a DOUBLE-DOUBLE reference of the
               same ideal shelf (the production dd kit, app/src/main/cpp/dd_math.h, included read-only). Cells: rates 44.1/48/96/192/768 k, gains
               +3/+6/+12 dB, corners 50/80/120 Hz. Metrics: max |error| (dBFS), RMS error on -20 dBFS noise (the noise floor, dBFS), CPU.
               The peers' corner is the shelf MIDPOINT (verified from their impulse responses: pole at f/sqrt(G)); ours is the pole. "Matched" means the
               peer's frequency parameter is set so the two ideal filters coincide (coefficients checked, reported as max relative deviation).
               Errors are read on the float32 OUTPUT WORD (the product's pipeline word); f64 peers are also read at native width.
  2 SYNTHESIS  tier 2 (phase_halver.synth: src band-pass -> all-pass quadrature pair -> phase halving -> Butterworth post-filter) vs Airwindows DubSub at its sub-octave settings
               (grind and bass lanes muted, wet 1): the same stimuli through both, third-octave levels ABOVE f_corner re the in-band
               power [f_T, f_corner], and CPU.
  3 SHAPING    tier 3 (the punch follower modulating the shelf coefficient, k = 1, a = 0: the shaping term alone) vs Airwindows Point: CPU, and the
               added term's (y - x) energy above the corner re below it.

Airwindows source is UNTRUSTED data: it is only READ, and its two DSP .cpp files per plugin are compiled with a wrapper of ours (wrap/) against a minimal VST
stub (wrap/vst_stub/); none of its build files or scripts is run. The fetched commit is verified against PINNED_COMMIT.
"""
import argparse
import ctypes
import hashlib
import json
import math
import os
import subprocess
import sys
import time
from concurrent.futures import ThreadPoolExecutor
from ctypes import wintypes

import numpy as np
from scipy import signal

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
sys.path.insert(0, os.path.join(REPO, "tools", "tempered_bench"))
import phase_halver  # noqa: E402  (the bench's own design of tier 2: one source of truth)
from measure import PUNCH_BAND_HZ  # noqa: E402

PINNED_COMMIT = "94cb6793893027fb418ffac7cdbfcb9b4c82aadb"   # github.com/airwindows/airwindows, master, 2026-11-07 (MIT)
AW_FILES = {"DubSub": ("DubSub.cpp", "DubSubProc.cpp", "DubSub.h"), "Point": ("Point.cpp", "PointProc.cpp", "Point.h")}
TOL_DB = 3.0                 # a dB metric is PARITY within +/- 3 dB of the peer
CPU_SUP, CPU_INF = 0.8, 1.25  # a CPU ratio (ours / peer) is SUPERIOR below 0.8, INFERIOR above 1.25

RATES = (44100, 48000, 96000, 192000, 768000)
GAINS = (3.0, 6.0, 12.0)
CORNERS = (50.0, 80.0, 120.0)
GREEN = "\033[0m"


def verdict(ours, peer, kind):
    """Lower is better in every metric here. kind 'db' (tolerance TOL_DB) or 'ratio' (ours / peer)."""
    if kind == "db":
        return "SUPERIOR" if ours < peer - TOL_DB else "INFERIOR" if ours > peer + TOL_DB else "PARITY"
    r = ours / peer
    return "SUPERIOR" if r < CPU_SUP else "INFERIOR" if r > CPU_INF else "PARITY"


_k32 = ctypes.windll.kernel32
_k32.GetProcessTimes.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4


def run(cmd, check=True):
    p = subprocess.run([str(c) for c in cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if check and p.returncode != 0:
        raise RuntimeError("exit %d: %s\n%s" % (p.returncode, " ".join(str(c) for c in cmd), p.stdout[-1500:]))
    return p.stdout


def run_cpu(cmd):
    """Run and return the child's CPU seconds (kernel + user)."""
    p = subprocess.Popen([str(c) for c in cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    out = p.communicate()[0]
    if p.returncode != 0:
        raise RuntimeError("exit %d: %s\n%s" % (p.returncode, " ".join(str(c) for c in cmd), out[-1500:]))
    ft = [wintypes.FILETIME() for _ in range(4)]
    _k32.GetProcessTimes(int(p._handle), *[ctypes.byref(f) for f in ft])
    ticks = lambda f: (f.dwHighDateTime << 32) | f.dwLowDateTime
    return (ticks(ft[2]) + ticks(ft[3])) / 1e7


def find_clang():
    vswhere = os.path.join(os.environ.get("ProgramFiles(x86)", r"C:\Program Files (x86)"), "Microsoft Visual Studio", "Installer", "vswhere.exe")
    root = subprocess.run([vswhere, "-latest", "-property", "installationPath"], capture_output=True, text=True).stdout.strip()
    clang = os.path.join(root, "VC", "Tools", "Llvm", "x64", "bin", "clang++.exe")
    vcvars = os.path.join(root, "VC", "Auxiliary", "Build", "vcvars64.bat")
    if not (os.path.exists(clang) and os.path.exists(vcvars)):
        sys.exit("Visual Studio LLVM clang not found")
    return clang, vcvars


def build_all(work, aw_src):
    """Compile ours.cpp and the two Airwindows wrappers with the VS LLVM clang (the resampler bench's compiler). -O2, no fast-math, no contraction."""
    clang, vcvars = find_clang()
    bat = os.path.join(work, "cc.bat")
    with open(bat, "w") as fh:
        fh.write('@echo off\r\ncall "%s" >nul 2>&1\r\n"%s" %%*\r\n' % (vcvars, clang))
    bindir = os.path.join(work, "bin")
    os.makedirs(bindir, exist_ok=True)
    wrap = os.path.join(HERE, "wrap")
    common = ["-std=c++17", "-O2", "-ffp-contract=off", "-fno-fast-math", "-w", "-D_CRT_SECURE_NO_WARNINGS"]
    jobs = [("ours", [os.path.join(wrap, "ours.cpp")], ["-I", os.path.join(REPO, "app", "src", "main", "cpp")])]
    for name in ("DubSub", "Point"):
        jobs.append((name.lower(), [os.path.join(wrap, "aw_%s.cpp" % name.lower())],
                     ["-I", os.path.join(wrap, "vst_stub"), "-I", os.path.join(aw_src, "plugins", "WinVST", name)]))
    exes = {}
    for name, srcs, inc in jobs:
        exe = os.path.join(bindir, name + ".exe")
        newest = max(os.path.getmtime(s) for s in srcs + [os.path.join(wrap, "aw_main.inc"), os.path.join(wrap, "vst_stub", "audioeffectx.h")])
        if not os.path.exists(exe) or os.path.getmtime(exe) < newest:
            run([bat] + common + inc + srcs + ["-o", exe])
        exes[name] = exe
    return exes


def verify_airwindows(aw_src):
    head = subprocess.run(["git", "-C", aw_src, "rev-parse", "HEAD"], capture_output=True, text=True).stdout.strip()
    if head != PINNED_COMMIT:
        sys.exit("airwindows checkout is at %s, pinned %s: refusing" % (head, PINNED_COMMIT))
    sha = {}
    for name, files in AW_FILES.items():
        for f in files:
            with open(os.path.join(aw_src, "plugins", "WinVST", name, f), "rb") as fh:
                sha["%s/%s" % (name, f)] = hashlib.sha256(fh.read()).hexdigest()
    return head, sha


def shelf_inputs(fs, work):
    """[ -20 dBFS uniform noise, 1 s | 60 Hz + 1237 Hz sines (0.4 / 0.1), 1 s ], stereo, L and R different, float32 and its float64 widening."""
    n = fs
    t = np.arange(n) / fs
    rng = [np.random.default_rng(1234), np.random.default_rng(4321)]
    a = 0.1 * math.sqrt(3.0)
    noise = np.stack([a * r.uniform(-1, 1, n) for r in rng], 1)
    sines = np.stack([0.4 * np.sin(2 * np.pi * 60 * t) + 0.1 * np.sin(2 * np.pi * 1237 * t + 0.7),
                      0.4 * np.sin(2 * np.pi * 45 * t + 0.3) + 0.1 * np.sin(2 * np.pi * 3100 * t)], 1)
    x = np.concatenate([noise, sines], 0).astype("<f4")
    p32, p64 = os.path.join(work, "shelf_in_%d.f32" % fs), os.path.join(work, "shelf_in_%d.f64" % fs)
    x.tofile(p32)
    x.astype("<f8").tofile(p64)
    return p32, p64, n


def peer_freq(fs, fc, g):
    """The peers' corner is the shelf midpoint: pole at f / sqrt(G) in the tan domain. The parameter that puts their pole on OURS (tan(pi fc/fs))."""
    G = 10 ** (g / 20)
    return fs / math.pi * math.atan(math.sqrt(G) * math.tan(math.pi * fc / fs))


def ideal_coeffs(fs, fc, g):
    K = math.tan(math.pi * fc / fs)
    b, a1 = K / (1 + K), (K - 1) / (1 + K)
    a = 10 ** (g / 20) - 1
    return 1 + a * b, a1 + a * b, a1


def ffmpeg_cmd(exe, fs, inp, out, chain, wide):
    f = "f64le" if wide else "f32le"
    c = "pcm_f64le" if wide else "pcm_f32le"
    return [exe, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-f", f, "-ar", fs, "-ac", 2, "-i", inp, "-af", chain, "-f", f, "-c:a", c, "-ac", 2, out]


def camilla_yaml(path, fs, inp, out, filters, fmt="F64_LE"):
    lines = ["devices:", "  samplerate: %d" % fs, "  chunksize: 1024", "  capture:", "    type: RawFile", "    channels: 2", "    filename: '%s'" % inp,
             "    format: %s" % fmt, "  playback:", "    type: File", "    channels: 2", "    filename: '%s'" % out, "    format: %s" % fmt, "filters:"]
    names = []
    for i, (typ, params) in enumerate(filters):
        lines += ["  f%d:" % i, "    type: %s" % typ, "    parameters:"] + ["      %s" % p for p in params]
        names.append("f%d" % i)
    lines += ["pipeline:", "  - type: Filter", "    channels: [0, 1]", "    names: [%s]" % ", ".join(names)]
    with open(path, "w", newline="\n") as fh:
        fh.write("\n".join(lines) + "\n")


def shelf_cell(task):
    ex, fs, g, fc, work, inp = task
    p32, p64, n = inp
    tag = "%d_%g_%g" % (fs, g, fc)
    stem = os.path.join(work, "ref_" + tag)
    run([ex["ours"], "shelf_ref", fs, fc, g, p32, stem])
    hi = np.fromfile(stem + ".hi", "<f8")
    lo = np.fromfile(stem + ".lo", "<f8")
    out = {}

    def read(path, dt):
        return np.fromfile(path, dt).astype(np.float64)[:hi.size]

    def err(y):
        """(max |e| dBFS over the whole run, RMS e dBFS over the noise half) of (y - ref), ref = hi + lo."""
        e = (y - hi) - lo
        h = 2 * n  # samples in the noise half (stereo interleaved)
        dbfs = lambda v: -400.0 if v <= 0 else max(-400.0, 20 * math.log10(v))
        return dbfs(float(np.max(np.abs(e)))), dbfs(float(np.sqrt(np.mean(e[:h] ** 2))))

    f32 = lambda y: y.astype(np.float32).astype(np.float64)  # the output WORD of the product's pipeline
    o = os.path.join(work, "ours_%s.f32" % tag)
    run([ex["ours"], "shelf_ours", fs, fc, g, p32, o, 0])
    out["floor_f32_rounding"] = err(f32(hi))
    out["ours"] = err(read(o, "<f4"))
    fp = peer_freq(fs, fc, g)
    # ffmpeg lowshelf p=1, f32 (as it ships: float samples, float coefficients' arithmetic) and f64
    o = os.path.join(work, "ff32_%s.f32" % tag)
    run(ffmpeg_cmd(ex["ffmpeg"], fs, p32, o, "aformat=sample_fmts=flt,lowshelf=f=%.17g:g=%.17g:p=1:precision=f32" % (fp, g), False))
    y = read(o, "<f4")
    guard(y, p32, "ffmpeg f32", tag)
    out["ffmpeg_f32"] = err(y)
    o = os.path.join(work, "ff64_%s.f64" % tag)
    run(ffmpeg_cmd(ex["ffmpeg"], fs, p64, o, "aformat=sample_fmts=dbl,lowshelf=f=%.17g:g=%.17g:p=1:precision=f64" % (fp, g), True))
    y = read(o, "<f8")
    out["ffmpeg_f64_word"], out["ffmpeg_f64_native"] = err(f32(y)), err(y)
    # camilladsp LowshelfFO (its 64-bit build)
    o = os.path.join(work, "cd_%s.f64" % tag)
    cfg = os.path.join(work, "cd_%s.yml" % tag)
    camilla_yaml(cfg, fs, p64, o, [("Biquad", ["type: LowshelfFO", "freq: %.17g" % fp, "gain: %.17g" % g])])
    run([ex["camilla"], "-l", "error", cfg])
    y = read(o, "<f8")
    out["camilla_word"], out["camilla_native"] = err(f32(y)), err(y)
    # coefficient check: the impulse responses of both peers against the ideal (the match of corner and gain)
    imp = np.zeros((64, 2), "<f8")
    imp[0] = 1.0
    ip, io = os.path.join(work, "imp_%s.f64" % tag), os.path.join(work, "impo_%s.f64" % tag)
    imp.tofile(ip)
    run(ffmpeg_cmd(ex["ffmpeg"], fs, ip, io, "aformat=sample_fmts=dbl,lowshelf=f=%.17g:g=%.17g:p=1:precision=f64" % (fp, g), True))
    out["coef_dev_ffmpeg"] = coef_dev(np.fromfile(io, "<f8").reshape(-1, 2)[:, 0], ideal_coeffs(fs, fc, g))
    camilla_yaml(cfg, fs, ip, io, [("Biquad", ["type: LowshelfFO", "freq: %.17g" % fp, "gain: %.17g" % g])])
    run([ex["camilla"], "-l", "error", cfg])
    out["coef_dev_camilla"] = coef_dev(np.fromfile(io, "<f8").reshape(-1, 2)[:, 0], ideal_coeffs(fs, fc, g))
    for f in os.listdir(work):  # the cell's scratch is large at 768 k
        if f.endswith(tag + ".f32") or f.endswith(tag + ".f64") or f.startswith("ref_" + tag):
            os.remove(os.path.join(work, f))
    return (fs, g, fc), out


def guard(y, inp32, name, tag):
    x = np.fromfile(inp32, "<f4").astype(np.float64)[:y.size]
    if np.array_equal(x, y):
        sys.exit("PEER %s returned its input unfiltered (%s)" % (name, tag))


def coef_dev(h, ideal):
    """Max relative deviation of (b0, b1, a1) recovered from a first-order impulse response h0, h1, h2 against the ideal coefficients."""
    b0 = h[0]
    a1 = -h[2] / h[1]
    b1 = h[1] + a1 * b0
    return max(abs(b0 - ideal[0]) / abs(ideal[0]), abs(b1 - ideal[1]) / abs(ideal[1]), abs(a1 - ideal[2]) / abs(ideal[2]))


def shelf_cpu(ex, work):
    """Marginal CPU per (frame x channel x stage): 32 cascaded stages vs the trivial baseline, child CPU time, best of 3. Ours: in-process best of 5."""
    fs, secs, stages = 192000, 10, 32
    n = fs * secs
    x = (0.1 * np.random.default_rng(7).uniform(-1, 1, (n, 2))).astype("<f4")
    p32, p64 = os.path.join(work, "cpu_in.f32"), os.path.join(work, "cpu_in.f64")
    x.tofile(p32)
    x.astype("<f8").tofile(p64)
    o = os.path.join(work, "cpu_out.raw")
    res = {"fs": fs, "frames": n, "stages": stages}
    best = lambda fn: min(fn() for _ in range(3))
    fp = peer_freq(fs, 80.0, 6.0)
    for name, wide, prec, inp in (("ffmpeg_f32", False, "f32", p32), ("ffmpeg_f64", True, "f64", p64)):
        fmt = "flt" if prec == "f32" else "dbl"
        chain_n = "aformat=sample_fmts=%s," % fmt + ",".join(["lowshelf=f=%.17g:g=6:p=1:precision=%s" % (fp, prec)] * stages)
        chain_0 = "aformat=sample_fmts=%s" % fmt
        t_n = best(lambda: run_cpu(ffmpeg_cmd(ex["ffmpeg"], fs, inp, o, chain_n, wide)))
        t_0 = best(lambda: run_cpu(ffmpeg_cmd(ex["ffmpeg"], fs, inp, o, chain_0, wide)))
        res[name] = (t_n - t_0) / (n * 2 * stages) * 1e9
    cfg = os.path.join(work, "cpu.yml")
    camilla_yaml(cfg, fs, p64, o, [("Biquad", ["type: LowshelfFO", "freq: %.17g" % fp, "gain: 6"])] * stages)
    t_n = best(lambda: run_cpu([ex["camilla"], "-l", "error", cfg]))
    camilla_yaml(cfg, fs, p64, o, [("Gain", ["gain: 0"])])
    t_0 = best(lambda: run_cpu([ex["camilla"], "-l", "error", cfg]))
    res["camilla"] = (t_n - t_0) / (n * 2 * stages) * 1e9
    res["ours"] = float(run([ex["ours"], "shelf_ours", fs, 80, 6, p32, o, 5]).split("=")[1])
    for f in (p32, p64, o):
        os.remove(f)
    return res


def run_shelf(ex, work, workers):
    t0 = time.time()
    inputs = {fs: shelf_inputs(fs, work) for fs in RATES}
    tasks = [(ex, fs, g, fc, work, inputs[fs]) for fs in RATES for g in GAINS for fc in CORNERS]
    with ThreadPoolExecutor(workers) as pool:
        cells = dict(pool.map(shelf_cell, tasks))
    for fs in RATES:
        for f in (inputs[fs][0], inputs[fs][1]):
            os.remove(f)
    cpu = shelf_cpu(ex, work)
    impls = ["ours", "ffmpeg_f32", "ffmpeg_f64_word", "camilla_word", "ffmpeg_f64_native", "camilla_native", "floor_f32_rounding"]
    agg = {}
    for im in impls:
        agg[im] = {"max_abs_dbfs_by_rate": {str(fs): max(cells[(fs, g, fc)][im][0] for g in GAINS for fc in CORNERS) for fs in RATES},
                   "max_abs_dbfs": max(cells[k][im][0] for k in cells),
                   "noise_floor_rms_dbfs_worst": max(cells[k][im][1] for k in cells),
                   "noise_floor_rms_dbfs_median": float(np.median([cells[k][im][1] for k in cells]))}
    coef = {p: max(cells[k]["coef_dev_" + p] for k in cells) for p in ("ffmpeg", "camilla")}
    peers = ["ffmpeg_f32", "ffmpeg_f64_word", "camilla_word"]
    best_max = min(agg[p]["max_abs_dbfs"] for p in peers)
    best_nf = min(agg[p]["noise_floor_rms_dbfs_worst"] for p in peers)
    v = {"max_abs_vs_best_peer": verdict(agg["ours"]["max_abs_dbfs"], best_max, "db"),
         "noise_floor_vs_best_peer": verdict(agg["ours"]["noise_floor_rms_dbfs_worst"], best_nf, "db"),
         "cpu_vs_best_peer": verdict(cpu["ours"], min(cpu["ffmpeg_f32"], cpu["ffmpeg_f64"], cpu["camilla"]), "ratio"),
         "per_peer": {}}
    cpu_of = {"ffmpeg_f32": cpu["ffmpeg_f32"], "ffmpeg_f64_word": cpu["ffmpeg_f64"], "camilla_word": cpu["camilla"]}
    for p in peers:
        v["per_peer"][p] = {"max_abs": verdict(agg["ours"]["max_abs_dbfs"], agg[p]["max_abs_dbfs"], "db"),
                            "noise_floor": verdict(agg["ours"]["noise_floor_rms_dbfs_worst"], agg[p]["noise_floor_rms_dbfs_worst"], "db"),
                            "cpu": verdict(cpu["ours"], cpu_of[p], "ratio")}
    return {"cells": {"%d,%g,%g" % k: c for k, c in cells.items()}, "aggregate": agg, "peer_coefficient_max_rel_dev": coef, "cpu_ns_per_frame_channel_stage": cpu,
            "verdict": v, "seconds": time.time() - t0}


def print_shelf(r):
    print("\n== 1. SHELF (tier 1) vs FFmpeg lowshelf p=1 / CamillaDSP LowshelfFO; reference = double-double ideal shelf; 45 cells ==")
    print("   error on the float32 output word unless 'native'; worst over 9 (gain, corner) cells per rate")
    head = "   %-20s" % "implementation" + "".join("%9s" % ("%gk" % (fs / 1000)) for fs in RATES) + "   max|e|  noise-floor(worst/med)"
    print(head)
    for im, a in r["aggregate"].items():
        print("   %-20s" % im + "".join("%9.1f" % a["max_abs_dbfs_by_rate"][str(fs)] for fs in RATES) +
              "  %7.1f  %7.1f / %7.1f" % (a["max_abs_dbfs"], a["noise_floor_rms_dbfs_worst"], a["noise_floor_rms_dbfs_median"]))
    print("   peer coefficient match to the ideal shelf (max relative deviation): ffmpeg %.2e, camilla %.2e" %
          (r["peer_coefficient_max_rel_dev"]["ffmpeg"], r["peer_coefficient_max_rel_dev"]["camilla"]))
    c = r["cpu_ns_per_frame_channel_stage"]
    print("   CPU ns/(frame x channel x stage) @192k, 32-stage chain minus baseline: ours(C++ mirror) %.2f | ffmpeg f32 %.2f | ffmpeg f64 %.2f | camilla %.2f  "
          "[peers include file I/O delta; ours in-process]" % (c["ours"], c["ffmpeg_f32"], c["ffmpeg_f64"], c["camilla"]))
    v = r["verdict"]
    print("   VERDICT vs best peer: max|e| %s | noise floor %s | CPU %s" % (v["max_abs_vs_best_peer"], v["noise_floor_vs_best_peer"], v["cpu_vs_best_peer"]))
    for p, d in v["per_peer"].items():
        print("     vs %-16s max|e| %-9s noise %-9s CPU %s" % (p, d["max_abs"], d["noise_floor"], d["cpu"]))


def stim_tone(fs, f, secs=4.0, amp=0.5):
    t = np.arange(int(fs * secs)) / fs
    return amp * np.sin(2 * np.pi * f * t)


def stim_sweep(fs, f0=80.0, f1=112.0, secs=4.0, amp=0.5):
    t = np.arange(int(fs * secs)) / fs
    return amp * signal.chirp(t, f0, secs, f1, method="logarithmic")


def stim_kicks(fs, secs=4.0, period=0.5, amp=0.8):
    n = int(fs * secs)
    x = np.zeros(n)
    m = int(period * fs)
    t = np.arange(m) / fs
    f = 90.0 + 20.0 * np.exp(-t / 0.03)
    burst = amp * np.exp(-t / 0.08) * np.sin(2 * np.pi * np.cumsum(f) / fs)
    for s in range(0, n - m + 1, m):
        x[s:s + m] += burst
    return x


def stim_kicks_hats(fs, secs=4.0):
    """Kicks plus hat-like high-passed noise bursts (30 ms every 0.25 s, amp 0.15): bass AND highs, for the shaper's residue."""
    n = int(fs * secs)
    x = stim_kicks(fs, secs)
    rng = np.random.default_rng(99)
    hp = signal.butter(4, 3000, "highpass", fs=fs, output="sos")
    m = int(0.03 * fs)
    for s in range(0, n - m, int(0.25 * fs)):
        x[s:s + m] += 0.15 * signal.sosfilt(hp, rng.uniform(-1, 1, m)) * np.exp(-np.arange(m) / (0.01 * fs))
    return x


def stereo(x):
    return np.stack([x, x], 1)


def psd(x, fs):
    nper = min(65536, len(x))
    f, P = signal.welch(x, fs, window="hann", nperseg=nper, noverlap=nper // 2)
    return f, P


def band_pow(f, P, lo, hi):
    m = (f >= lo) & (f < hi)
    return float(P[m].sum() * (f[1] - f[0]))


def residue_above(x, fs, f_T, f_corner):
    """Third-octave levels above f_corner re the in-band power [f_T, f_corner] (dB). Bands: base-2 centres 1000 * 2^(k/3), edges +/- 1/6 octave, whose
    centre lies above f_corner (the 80 Hz band upward for f_corner 63) and whose upper edge is below 0.9 Nyquist. Returns (max, total above f_corner, in-band power)."""
    f, P = psd(x, fs)
    p_in = band_pow(f, P, f_T, f_corner)
    levels = []
    for k in range(-12, 14):
        c = 1000.0 * 2 ** (k / 3)
        if c < f_corner * 2 ** (1 / 6) or c * 2 ** (1 / 6) > 0.45 * fs:
            continue
        levels.append(10 * math.log10(max(band_pow(f, P, c * 2 ** (-1 / 6), c * 2 ** (1 / 6)), 1e-300) / p_in))
    tot = 10 * math.log10(max(band_pow(f, P, f_corner, 0.45 * fs), 1e-300) / p_in)
    return max(levels), tot, p_in


DUBSUB_CFGS = {
    "sub_defaults": [0.9, 0.0, 0.74, 1.0, 0.95, 0.0, 0.2, 0.2, 1.0, 1.0],   # A..J: grind out 0, bass out 0, sub out 1, wet 1, the rest at the plugin's defaults
    "sub_tight":    [0.9, 0.0, 0.00, 1.0, 0.30, 0.0, 0.5, 0.5, 1.0, 1.0],   # crossover and voicings at their low end
}
F_T, F_CORNER = 40.0, 63.0


def write_coef(path, sos_a, sos_b=None):
    rows = [np.asarray(s) for s in ([sos_a] + ([sos_b] if sos_b is not None else []))]
    with open(path, "w") as fh:
        fh.write("%d %d\n" % (len(rows[0]), len(rows[1]) if len(rows) > 1 else 0))
        for s in rows:
            for r in s:
                fh.write("%.17g %.17g %.17g %.17g %.17g\n" % (r[0] / r[3], r[1] / r[3], r[2] / r[3], r[4] / r[3], r[5] / r[3]))


def aw_run(exe, x, fs, params, work, reps=0):
    ip, op = os.path.join(work, "aw_in.f64"), os.path.join(work, "aw_out.f64")
    np.ascontiguousarray(x, "<f8").tofile(ip)
    out = run([exe, ip, op, fs, reps] + params)
    y = np.fromfile(op, "<f8").reshape(-1, 2)
    ns = float(out.split("=")[1]) if reps else None
    return y, ns


def run_synth(ex, work):
    t0 = time.time()
    res = {"stimuli": {}, "cpu": {}}
    worst = {}
    for fs in (44100, 48000):
        src, post = phase_halver.src_sos(F_CORNER, fs), phase_halver.post_sos(F_CORNER, fs)
        order = 2 * post.shape[0]
        b_i, a_i = phase_halver.ap_ba(phase_halver.FA, fs)
        b_q, a_q = phase_halver.ap_ba(phase_halver.FB, fs)
        ap_rows = np.array([b_i + a_i, b_q + a_q])  # each row b0 b1 b2 a0 a1 a2, as scipy's sos
        coef = os.path.join(work, "synth_%d.txt" % fs)
        write_coef(coef, src, np.vstack([post, ap_rows]))  # the post-filter's sections, then the two all-pass biquads
        stims = {"tone80": stim_tone(fs, 80), "tone100": stim_tone(fs, 100), "tone112": stim_tone(fs, 112), "tone120": stim_tone(fs, 120),
                 "sweep80-112": stim_sweep(fs), "kicks": stim_kicks(fs)}
        for name, x in stims.items():
            xs = stereo(x)
            ip, op = os.path.join(work, "sy_in.f64"), os.path.join(work, "sy_out.f64")
            xs.astype("<f8").tofile(ip)
            run([ex["ours"], "synth_ours", fs, coef, ip, op, 0])
            yo = np.fromfile(op, "<f8").reshape(-1, 2)[:, 0]
            skip = int(1.0 * fs) if name.startswith(("tone", "sweep")) else int(0.5 * fs)
            ro = residue_above(yo[skip:], fs, F_T, F_CORNER)
            rin = 10 * math.log10(ro[2] / np.mean(x[skip:] ** 2))
            row = {"ours": {"worst_third_octave_db": ro[0], "total_above_db": ro[1], "inband_re_input_db": rin}}
            for cname, prm in DUBSUB_CFGS.items():
                y, _ = aw_run(ex["dubsub"], xs, fs, prm, work)
                r = residue_above(y[skip:, 0], fs, F_T, F_CORNER)
                row["dubsub_" + cname] = {"worst_third_octave_db": r[0], "total_above_db": r[1], "inband_re_input_db": 10 * math.log10(r[2] / np.mean(x[skip:] ** 2))}
            res["stimuli"]["%d/%s" % (fs, name)] = row
        # CPU, kicks, ns per frame-channel
        xs = stereo(stims["kicks"])
        ip, op = os.path.join(work, "sy_in.f64"), os.path.join(work, "sy_out.f64")
        xs.astype("<f8").tofile(ip)
        ours_ns = float(run([ex["ours"], "synth_ours", fs, coef, ip, op, 5]).split("=")[1])
        dub_ns = min(aw_run(ex["dubsub"], xs, fs, DUBSUB_CFGS[c], work, 5)[1] for c in DUBSUB_CFGS)
        t1 = time.perf_counter()
        for _ in range(3):
            phase_halver.synth(xs, fs, F_CORNER)  # the scipy mirror's rate, for the language caveat
        py_ns = (time.perf_counter() - t1) / 3 / xs.size * 1e9
        res["cpu"][str(fs)] = {"ours_cpp_ns": ours_ns, "dubsub_cpp_ns": dub_ns, "ours_scipy_ns": py_ns, "post_filter_order": int(order)}
    # verdicts: per stimulus family against the peer's BETTER config; aggregate worst over stimuli where a sub is really produced (in-band > -30 dB re input)
    def agg(key):
        o = []
        p = []
        for k, row in res["stimuli"].items():
            if row["ours"]["inband_re_input_db"] < -30:
                continue  # the tone lies outside tier 2's source band (tone120: its band-pass passes it at about -70 dB): no sub-octave to judge, reported not scored
            o.append(row["ours"][key])
            p.append(min(row[c][key] for c in row if c.startswith("dubsub_")))
        return max(o), max(p)
    vo, vp = agg("worst_third_octave_db")
    to, tp = agg("total_above_db")
    cpu_o = float(np.mean([c["ours_cpp_ns"] for c in res["cpu"].values()]))
    cpu_p = float(np.mean([c["dubsub_cpp_ns"] for c in res["cpu"].values()]))
    res["aggregate"] = {"worst_third_octave_db": {"ours": vo, "dubsub_best_cfg": vp}, "total_above_db": {"ours": to, "dubsub_best_cfg": tp},
                        "cpu_ns": {"ours_cpp": cpu_o, "dubsub_cpp": cpu_p}}
    res["verdict"] = {"worst_third_octave": verdict(vo, vp, "db"), "total_above": verdict(to, tp, "db"), "cpu": verdict(cpu_o, cpu_p, "ratio")}
    res["seconds"] = time.time() - t0
    return res


def print_synth(r):
    print("\n== 2. SYNTHESIS (tier 2, f_T 40 / f_corner 63) vs Airwindows DubSub (sub-octave settings; the better of two) ==")
    print("   above-corner residue re in-band [40, 63] Hz power: worst third-octave | total above 63 Hz (dB); in-band level re input (dB)")
    print("   %-18s %-28s %-28s %-28s" % ("stimulus", "ours", "dubsub sub_defaults", "dubsub sub_tight"))
    for k, row in r["stimuli"].items():
        cell = lambda d: "%7.1f | %7.1f ; %6.1f" % (d["worst_third_octave_db"], d["total_above_db"], d["inband_re_input_db"])
        print("   %-18s %-28s %-28s %-28s" % (k, cell(row["ours"]), cell(row["dubsub_sub_defaults"]), cell(row["dubsub_sub_tight"])))
    a = r["aggregate"]
    print("   scored worst (stimuli with in-band > -30 dB re input only): worst 1/3-oct ours %.1f vs dubsub %.1f ; total above ours %.1f vs dubsub %.1f" %
          (a["worst_third_octave_db"]["ours"], a["worst_third_octave_db"]["dubsub_best_cfg"], a["total_above_db"]["ours"], a["total_above_db"]["dubsub_best_cfg"]))
    for fs, c in r["cpu"].items():
        print("   CPU @%s: ours C++ mirror %.1f ns | DubSub C++ %.1f ns per frame x channel (our scipy mirror %.1f ns; JVM: run TemperedStageTiersTest cost)" %
              (fs, c["ours_cpp_ns"], c["dubsub_cpp_ns"], c["ours_scipy_ns"]))
    v = r["verdict"]
    print("   VERDICT: worst third-octave residue %s | total above-corner residue %s | CPU %s" % (v["worst_third_octave"], v["total_above"], v["cpu"]))


POINT_CFGS = {"default": [0.5, 0.5, 0.5], "attack": [0.5, 0.8, 0.5]}   # A trim 0 dB; B neutral / lifted transients; C 0.5


def run_shape(ex, work):
    t0 = time.time()
    res = {"residue": {}, "cpu": {}}
    corner = 100.0
    for fs in (44100, 48000, 192000, 768000):
        bp = signal.butter(2, list(PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos")
        dec = max(1, int(round(fs / 4000.0)))
        aa = signal.butter(4, 0.4 * (fs / dec), fs=fs, output="sos") if dec > 1 else np.zeros((0, 6))
        coef = os.path.join(work, "shape_%d.txt" % fs)
        with open(coef, "w") as fh:
            fh.write("%d %d\n" % (len(bp), len(aa)))
            for s in list(bp) + list(aa):
                fh.write("%.17g %.17g %.17g %.17g %.17g\n" % (s[0] / s[3], s[1] / s[3], s[2] / s[3], s[4] / s[3], s[5] / s[3]))
        x = stim_kicks_hats(fs, 4.0 if fs <= 48000 else 2.0)
        xs = stereo(x).astype("<f4")
        ip, op = os.path.join(work, "sh_in.f32"), os.path.join(work, "sh_out.f32")
        xs.tofile(ip)
        # ours: tier 3 alone (a = 0 dB shelf gain, k = 1) and tier 1 alone (the baseline cost the shaper adds to)
        out = run([ex["ours"], "shaper_ours", fs, corner, 0, 1, coef, ip, op, 5])
        ours_total = float(out.split("=")[1])
        yo = np.fromfile(op, "<f4").reshape(-1, 2)[:, 0].astype(np.float64)
        shelf_ns = float(run([ex["ours"], "shelf_ours", fs, corner, 6, ip, op, 5]).split("=")[1])
        xd = xs.astype("<f8")
        row = {"ours_total_ns": ours_total, "ours_shelf_only_ns": shelf_ns, "ours_tier3_marginal_ns": ours_total - shelf_ns}
        e = yo - xd[:, 0]
        skip = int(0.5 * fs)

        def split(e):
            f, P = psd(e[skip:], fs)
            lo, hi = band_pow(f, P, 20.0, corner), band_pow(f, P, corner, 0.45 * fs)
            return 10 * math.log10(max(hi, 1e-300) / max(lo, 1e-300)), 10 * math.log10(max(lo + hi, 1e-300) / np.mean(xd[skip:, 0] ** 2))
        row["ours_residue_above_re_below_db"], row["ours_added_re_input_db"] = split(e)
        for cname, prm in POINT_CFGS.items():
            y, ns = aw_run(ex["point"], xd, fs, prm, work, 5)
            r, lvl = split(y[:, 0] - xd[:, 0])
            row["point_" + cname] = {"ns": ns, "residue_above_re_below_db": r, "added_re_input_db": lvl}
        res["cpu"][str(fs)] = row
    # verdict: CPU = ours (tier 1 + tier 3 as the stage runs them) vs Point, mean over rates; residue at 44.1/48k vs Point's better config
    cpu_o = float(np.mean([c["ours_total_ns"] for c in res["cpu"].values()]))
    cpu_o3 = float(np.mean([c["ours_tier3_marginal_ns"] for c in res["cpu"].values()]))
    cpu_p = float(np.mean([min(c["point_default"]["ns"], c["point_attack"]["ns"]) for c in res["cpu"].values()]))
    r_o = max(res["cpu"][k]["ours_residue_above_re_below_db"] for k in ("44100", "48000"))
    r_p = min(max(res["cpu"][k]["point_" + c]["residue_above_re_below_db"] for k in ("44100", "48000")) for c in POINT_CFGS)
    res["aggregate"] = {"cpu_ns": {"ours_tier1plus3": cpu_o, "ours_tier3_marginal": cpu_o3, "point": cpu_p}, "residue_above_re_below_db": {"ours": r_o, "point_best_cfg": r_p}}
    res["verdict"] = {"cpu_ours_total_vs_point": verdict(cpu_o, cpu_p, "ratio"), "cpu_ours_tier3_marginal_vs_point": verdict(cpu_o3, cpu_p, "ratio"),
                      "residue_above_corner": verdict(r_o, r_p, "db")}
    res["seconds"] = time.time() - t0
    return res


def print_shape(r):
    print("\n== 3. SHAPING (tier 3, k = 1, a = 0, corner 100 Hz) vs Airwindows Point (default and B = 0.8) ==")
    print("   %-8s %12s %12s %12s | %10s %10s | residue above/below corner of (y - x), dB: ours | point default | point attack" % ("rate", "ours t1+t3", "ours t3 marg", "ours shelf", "pt default", "pt attack"))
    for fs, c in r["cpu"].items():
        print("   %-8s %9.1f ns %9.1f ns %9.1f ns | %7.1f ns %7.1f ns | %6.1f | %6.1f | %6.1f" %
              (fs, c["ours_total_ns"], c["ours_tier3_marginal_ns"], c["ours_shelf_only_ns"], c["point_default"]["ns"], c["point_attack"]["ns"],
               c["ours_residue_above_re_below_db"], c["point_default"]["residue_above_re_below_db"], c["point_attack"]["residue_above_re_below_db"]))
    a = r["aggregate"]
    print("   mean CPU: ours t1+t3 %.1f ns, ours t3 marginal %.1f ns, Point %.1f ns; residue (44.1/48 k worst) ours %.1f dB vs Point %.1f dB" %
          (a["cpu_ns"]["ours_tier1plus3"], a["cpu_ns"]["ours_tier3_marginal"], a["cpu_ns"]["point"], a["residue_above_re_below_db"]["ours"], a["residue_above_re_below_db"]["point_best_cfg"]))
    v = r["verdict"]
    print("   VERDICT: CPU (t1+t3 vs Point) %s | CPU (t3 marginal vs Point) %s | residue above corner %s" % (v["cpu_ours_total_vs_point"], v["cpu_ours_tier3_marginal_vs_point"], v["residue_above_corner"]))


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--airwindows", default=r"C:\t\peers\airwindows\src")
    ap.add_argument("--work", default=r"C:\t\peers\g3c_work")
    ap.add_argument("--ffmpeg", default=r"C:\t\peers\ffmpeg\ffmpeg-9.0.2-essentials_build\bin\ffmpeg.exe")
    ap.add_argument("--camilla", default=r"C:\t\peers\camilladsp\camilladsp.exe")
    ap.add_argument("--out", default=r"C:\t\peers\g3c_results.json")
    ap.add_argument("--workers", type=int, default=8)
    ap.add_argument("--only", default="shelf,synth,shape")
    a = ap.parse_args()
    os.makedirs(a.work, exist_ok=True)
    commit, sha = verify_airwindows(a.airwindows)
    ex = build_all(a.work, a.airwindows)
    ex["ffmpeg"], ex["camilla"] = a.ffmpeg, a.camilla
    meta = {"airwindows_commit": commit, "airwindows_sha256": sha,
            "ffmpeg": run([a.ffmpeg, "-version"]).splitlines()[0], "camilladsp": run([a.camilla, "--version"]).strip(),
            "numpy": np.__version__, "tolerances": {"db": TOL_DB, "cpu_superior_below": CPU_SUP, "cpu_inferior_above": CPU_INF},
            "lsp_beat_breather": "not run: not runnable without a plugin host"}
    results = {"meta": meta}
    t0 = time.time()
    which = a.only.split(",")
    if "shelf" in which:
        results["shelf"] = run_shelf(ex, a.work, a.workers)
        print_shelf(results["shelf"])
    if "synth" in which:
        results["synthesis"] = run_synth(ex, a.work)
        print_synth(results["synthesis"])
    if "shape" in which:
        results["shaping"] = run_shape(ex, a.work)
        print_shape(results["shaping"])
    results["meta"]["total_seconds"] = time.time() - t0
    with open(a.out, "w") as fh:
        json.dump(results, fh, indent=1, default=float)
    print("\nairwindows %s | %s | %s | total %.0f s -> %s" % (commit[:12], meta["ffmpeg"][:40], meta["camilladsp"], time.time() - t0, a.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
