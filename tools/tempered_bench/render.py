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

"""Tempered Foundation bench: the renderer, its controls, the pre-listening fit, the first listening-session renders.

Run from the repository root:

  python tools/tempered_bench/render.py controls      renderer controls; non-zero exit on any FAIL
  python tools/tempered_bench/render.py fit           pre-listening fit -> out/fit.json (η on 50 records, T, f_T, X, G_max, H_req(1))
  python tools/tempered_bench/render.py sitting1      40 excerpts x 2 hearings, condition U -> C:\\t\\tempered_ab\\sitting1\\
                                                      + the key -> out/sitting1_key.json (never beside the renders)

The product's order: headroom attenuation H_eff, then the stage, then the normalisation gain taken from the
file AS MEASURED (scan.csv, pre-stage), with the Engine's boost refusal mirrored (GainSourceCascade.select /
clampToTruePeak). Never limited: a render that clips is reported as a defect, never repaired.
Reads D:\\Music read-only; reads out/scan.csv (never rescans); no raw streams to disk.
"""
from __future__ import annotations

import os

# One numerical thread per worker, set before numpy is imported here or in any spawned worker (the scan's
# oversubscription). Spawned workers inherit this environment.
for _v in ("OMP_NUM_THREADS", "OPENBLAS_NUM_THREADS", "MKL_NUM_THREADS"):
    os.environ[_v] = "1"

import argparse  # noqa: E402
import csv  # noqa: E402
import json  # noqa: E402
import math  # noqa: E402
import sys  # noqa: E402
import time  # noqa: E402
from multiprocessing import Pool  # noqa: E402

import numpy as np  # noqa: E402
import soundfile as sf  # noqa: E402
from scipy import signal  # noqa: E402

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from measure import (CORNERS_HZ, PUNCH_ATT_FAST, PUNCH_ATT_SLOW, PUNCH_BAND_HZ, PUNCH_E_SLOW_FLOOR,  # noqa: E402
                     PUNCH_FS_TARGET, PUNCH_GATE_DBFS, PUNCH_REL_FAST, PUNCH_REL_SLOW, TrackMeter, k_weighting_sos,
                     measure_array)

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "out")
SCAN_CSV = os.path.join(OUT, "scan.csv")
SUMMARY = os.path.join(OUT, "summary.json")
SITTING1_DIR = r"C:\t\tempered_ab\sitting1"
MAX_WORKERS = 8
CHUNK = 1 << 17

LN_TARGET_LUFS = np.float32(-18.0)        # GainSourceCascade.LN_TARGET_LUFS (GainSourceCascade.kt:81)
SAFETY_NET_HEADROOM_DB = -2.0             # HeadroomApplier.STABLE_HEADROOM_DB (audio/HeadroomApplier.kt:57), EQ off
M_DB = 1.0                                # m = 1 dB, PROVISIONAL
EXCERPT_S = 20.0
PREROLL_S = 2.0                           # the stage's filters run warm into the excerpt (the product never resets)
FADE_S = 0.010                            # half-cosine edge fades, identical for every condition of an excerpt
PCM24_MAX = (2 ** 23 - 1) / 2 ** 23


def normalisation_gain(lufs: float, tp_dbtp: float):
    """GainSourceCascade.select's Measured branch + clampToTruePeak (GainSourceCascade.kt:214-225, 270-295), in Float.

    raw = target - measured LUFS; a cut (raw <= 0) passes; a boost is capped at -truePeak (dBTP); a non-finite peak
    refuses the boost (gain 0). boostRefused = capped < raw, exactly as the Kotlin reports it.
    """
    raw = np.float32(LN_TARGET_LUFS - np.float32(lufs))
    if raw <= 0:
        return float(raw), False
    if tp_dbtp is None or not math.isfinite(tp_dbtp):
        return 0.0, True
    capped = np.float32(min(float(raw), -float(tp_dbtp)))
    return float(capped), bool(capped < raw)


def lp1_sos(fc, fs):
    return signal.butter(1, fc, fs=fs, output="sos")


def shaper_d(x: np.ndarray, fs: int, d_max: float) -> np.ndarray:
    """Onset excess d(t) >= 0 (dB), full rate: the bench's punch path (BP 40-120 on the channel mean, ~4 kHz, fast/slow
    followers, e_slow floor), clamped at d_max, zero below the -30 dBFS level gate (no onset -> shaping 0, never max),
    smoothed by a 2 ms one-pole and interpolated back to the source rate."""
    mid = np.mean(x, axis=1)
    pb = signal.sosfilt(signal.butter(2, list(PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos"), mid)
    dec = max(1, int(round(fs / PUNCH_FS_TARGET)))
    fs_d = fs / dec
    if dec > 1:
        pb = signal.sosfilt(signal.butter(4, 0.4 * fs_d, fs=fs, output="sos"), pb)
    xd = np.abs(pb[::dec])
    caf, crf = math.exp(-1 / (PUNCH_ATT_FAST * fs_d)), math.exp(-1 / (PUNCH_REL_FAST * fs_d))
    cas, crs = math.exp(-1 / (PUNCH_ATT_SLOW * fs_d)), math.exp(-1 / (PUNCH_REL_SLOW * fs_d))
    ef_o, es_o = np.empty(xd.size), np.empty(xd.size)
    ef = es = 0.0
    for j, a in enumerate(xd.tolist()):
        c = caf if a > ef else crf
        ef = c * ef + (1 - c) * a
        c = cas if a > es else crs
        es = c * es + (1 - c) * a
        ef_o[j], es_o[j] = ef, es
    d = np.clip(20 * np.log10(np.maximum(ef_o, 1e-9) / np.maximum(es_o, PUNCH_E_SLOW_FLOOR)), 0, d_max)
    d[ef_o <= 10 ** (PUNCH_GATE_DBFS / 20)] = 0.0
    c = math.exp(-1 / (0.002 * fs_d))
    d = signal.lfilter([1 - c], [1, -c], d)
    return np.interp(np.arange(x.shape[0]), np.arange(xd.size) * dec, d)


def halve(band: np.ndarray) -> np.ndarray:
    """Zero-crossing polarity halving (dbx 120 method): |x| with its sign toggled at every upward zero crossing,
    per channel. A sine of f becomes a signal of fundamental f/2 (odd harmonics only, b1 = 8/(3π)).
    Superseded by the phase-halving divider (`phase_halver.py`), tier 2's production divider."""
    up = np.zeros_like(band, dtype=bool)
    up[1:] = (band[:-1] < 0) & (band[1:] >= 0)
    sign = 1.0 - 2.0 * (np.cumsum(up, axis=0) % 2)
    return np.abs(band) * sign


def synth_filters(f_T, f_corner, fs):
    """ELLIPTIC reference, kept only for `stepg.py`'s renders and the `tier2_probe*.py`
    probes, which still import it; nothing in the production tier 2 does: its post-filter is `phase_halver.post_sos`.
    Source band-pass [2 f_T, 2 f_corner·2^(-1/6)] (4th-order Butterworth) and the post-filter: an
    elliptic band-pass, passband [f_T, f_corner·2^(-1/6)] at 0.5 dB ripple, stopband from f_corner up (and below
    f_T·2^(-1/2)) at 60 dB, the design margin over the -40 dB residue target."""
    src = signal.butter(4, [2 * f_T, 2 * f_corner * 2 ** (-1 / 6)], "bandpass", fs=fs, output="sos")
    wp, ws = [f_T, f_corner * 2 ** (-1 / 6)], [f_T * 2 ** (-1 / 2), f_corner]
    n, wn = signal.ellipord(wp, ws, 0.5, 60, fs=fs)
    post = signal.ellip(n, 0.5, 60, wn, "bandpass", fs=fs, output="sos")
    return src, post, int(n)


def synth(x, fs, f_T, f_corner):
    """Tier 2 at sigma = 1, the production form: source band, quadrature pair, phase-halving divider,
    Butterworth post-filter (`phase_halver.synth`)."""
    import phase_halver
    assert f_T == phase_halver.F_T, "the production tier 2 is built on f_T = 40 Hz"
    return phase_halver.synth(x, fs, f_corner)[0]


def per_track_cap(a, k, d_max, P_full, P_low, P_S, H_eff_db, g_pos_db, m_db=M_DB):
    """Triangle bound: 10^((H_eff+g+)/20)·(P_full + (|a| + k·d_max)·P_low + P_S) <= 10^(-m/20).
    g+ = the positive part of the post-stage normalisation gain (the product applies it after the stage; a
    pre-normalisation form would omit it). The cap REDUCES a, never limits.
    Linear inputs (P_full true peak, P_low, P_S). Returns (a_capped, record)."""
    allowed = (10 ** (-(m_db + H_eff_db + g_pos_db) / 20) - P_full - P_S) / P_low - k * d_max
    binds = abs(a) > allowed
    a_c = math.copysign(max(allowed, 0.0), a) if binds else a
    return a_c, {"a_commanded": a, "a_applied": a_c, "cap_binds": bool(binds), "allowed_abs_a": allowed,
                 "unmeetable_by_a": bool(allowed < 0)}


def stage(x: np.ndarray, fs: int, fc: float, a: float, k: float = 0.0, d_max: float = 12.0, sigma: float = 0.0,
          f_T: float | None = None, f_corner: float | None = None) -> np.ndarray:
    """y = x + (a + k·d(t))·LP1_fc(x) + σ·synth(x). The LP is first order: 1 + a·LP1 is an exact shelf."""
    l = signal.sosfilt(lp1_sos(fc, fs), x, axis=0)
    coeff = a + k * shaper_d(x, fs, d_max)[:, None]
    y = x + coeff * l
    if f_T is not None and f_corner is not None:
        y = y + sigma * synth(x, fs, f_T, f_corner)
    return y


def load_rows():
    rows = list(csv.DictReader(open(SCAN_CSV, encoding="utf-8")))
    for r in rows:
        for kf in ("lufs", "tp_dbtp", "duration_s", "bt80_db", "bt100_db", "bt120_db", "punch_ldr_db", "punch_crest_db",
                   "p_low80_dbfs", "p_low100_dbfs", "p_low120_dbfs", "sample_peak_dbfs"):
            r[kf] = float(r[kf]) if r.get(kf) not in (None, "") else float("nan")
    return rows


def base_rows(rows):
    """Lossless, de-duplicated, measured (the 934)."""
    return [r for r in rows if r["status"] == "ok" and r["lossless"] == "1" and not r["dup_of"]]


FS = 48000


def _pink(n, seed=7):
    rng = np.random.default_rng(seed)
    p = signal.lfilter([0.049922, -0.095993, 0.050612, -0.004408], [1, -2.494956, 2.017265, -0.522189], rng.standard_normal(n))
    return p / (np.max(np.abs(p)) * 1.5)


def control_shelf():
    """A commanded +4 dB shelf on pink noise moves B_t by η·4 ± 0.3 (η = control 3's pink η at +4, 100 Hz: 0.7786)."""
    print("\n== R1: commanded +4 dB shelf on pink noise moves B_t by η·4 ± 0.3 ==")
    pink = np.repeat(_pink(FS * 20)[:, None], 2, axis=1)
    eta_ref = 0.7786
    r0 = measure_array(pink, FS)
    a = 10 ** (4 / 20) - 1
    ok = True
    for fc in CORNERS_HZ:
        r1 = measure_array(stage(pink, FS, fc, a), FS)
        moved = r1[f"bt{fc}_db"] - r0[f"bt{fc}_db"]
        line = f"  shelf LP1@{fc}, B_t{fc}: moved {moved:+.3f} dB (η_pink {moved / 4:.4f})"
        if fc == 100:
            good = abs(moved - eta_ref * 4) <= 0.3
            ok &= good
            line += f"; η·4 = {eta_ref * 4:+.3f} -> {'PASS' if good else 'FAIL'}"
        else:
            line += " (context)"
        print(line)
    return ok, {"eta_ref": eta_ref}


def control_synth():
    """A 100 Hz sine through synthesis emerges at 50 Hz at the stated level, residue above f_corner <= -40 dB."""
    print("\n== R2: 100 Hz sine through synthesis -> 50 Hz at the stated level; residue above f_corner <= -40 dB ==")
    f_T, f_corner, A, sigma = 40.0, 63.0, 0.5, 0.7
    n = FS * 8
    t = np.arange(n) / FS
    x = np.repeat((A * np.sin(2 * np.pi * 100 * t))[:, None], 2, axis=1)
    y = stage(x, FS, 100.0, 0.0, 0.0, 12.0, sigma, f_T, f_corner) - x  # the synthesised term alone
    import phase_halver
    src, post = phase_halver.src_sos(f_corner, FS), phase_halver.post_sos(f_corner, FS)
    _, hs = signal.sosfreqz(src, worN=[100.0], fs=FS)
    _, hp = signal.sosfreqz(post, worN=[50.0], fs=FS)
    # The phase-halving divider turns a tone of size A into a pure octave-down at the SAME size (no 8/(3π) of the
    # zero-crossing divider's rectified wave): the band's size is A·|H_src|, the sub-octave's σ times that times |H_post|.
    stated = sigma * A * abs(hs[0]) * abs(hp[0])
    order = "8th-order Butterworth low-pass at the corner·2^(-1/6) + 2nd-order high-pass"
    seg = y[FS * 3:FS * 7, 0]  # steady state, 4 s = 200 whole periods of 50 Hz
    tt = np.arange(seg.size) / FS
    amp50 = 2 / seg.size * abs(np.sum(seg * np.exp(-2j * np.pi * 50 * tt)))
    err = 20 * math.log10(amp50 / stated)
    win = signal.windows.blackmanharris(seg.size)
    spec = np.abs(np.fft.rfft(seg * win)) ** 2
    f = np.fft.rfftfreq(seg.size, 1 / FS)
    inband = spec[(f >= f_T) & (f <= f_corner)].sum()
    above = spec[f > f_corner].sum()
    below = spec[f < f_T].sum()
    residue = 10 * math.log10(above / inband)
    cont = 10 * math.log10((above + below) / inband)
    pk = np.argsort(spec)[-1]
    ok_level = abs(err) <= 0.1
    ok_res = residue <= -40
    print(f"  f_T {f_T} Hz, f_corner {f_corner} Hz, post-filter {order}, σ {sigma}, A {A}")
    print(f"  spectral peak at {f[pk]:.2f} Hz; 50 Hz amplitude {amp50:.6f} vs stated σ·A·|H_src(100)|·|H_post(50)| = {stated:.6f} "
          f"({err:+.4f} dB, tolerance ±0.1) -> {'PASS' if ok_level else 'FAIL'}")
    print(f"  residue above f_corner {residue:+.1f} dB re the synthesised band (budget -40) -> {'PASS' if ok_res else 'FAIL'}; "
          f"containment (outside [f_T, f_corner]) {cont:+.1f} dB")
    # report only: the same path on band-limited noise filling the source band (a harder, broadband case)
    nb = signal.sosfilt(signal.butter(4, [80, 126], "bandpass", fs=FS, output="sos"), np.random.default_rng(3).standard_normal(n))
    yn = synth(np.repeat(nb[:, None], 2, axis=1), FS, f_T, f_corner)[FS * 2:, 0]
    fn, Pn = signal.welch(yn, FS, nperseg=1 << 16)
    rn = 10 * math.log10(Pn[fn > f_corner].sum() / Pn[(fn >= f_T) & (fn <= f_corner)].sum())
    print(f"  report only: source-band noise 80-126 Hz through synthesis, residue above f_corner {rn:+.1f} dB")
    return ok_level and ok_res, {"order": order, "level_err_db": err, "residue_db": residue, "containment_db": cont,
                                 "noise_residue_db": rn}


def control_identity(library_track):
    """Shaper at k = 0 and shelf at a = 0 are bit-identical to their input (synthetic and one library excerpt)."""
    print("\n== R3: shelf at a = 0 and shaper at k = 0 bit-identical to their input ==")
    pink = np.repeat(_pink(FS * 10)[:, None], 2, axis=1)
    with sf.SoundFile(library_track) as f:
        fs = f.samplerate
        f.seek(int(60 * fs))
        lib = f.read(int(10 * fs), dtype="float32", always_2d=True).astype(np.float64)
    ok = True
    for name, x, rate in (("pink 48k", pink, FS), (f"library excerpt {fs} Hz", lib, fs)):
        y0 = stage(x, rate, 100.0, 0.0, 0.0)  # a = 0, k = 0, σ = 0 (the whole stage at identity)
        a = 10 ** (4 / 20) - 1
        shelf_only = x + a * signal.sosfilt(lp1_sos(100.0, rate), x, axis=0)
        y1 = stage(x, rate, 100.0, a, 0.0)  # shaper at k = 0 against its input (the shelf's output)
        e0, e1 = np.array_equal(y0, x), np.array_equal(y1, shelf_only)
        b0 = e0 and np.array_equal(np.signbit(y0), np.signbit(x))
        ok &= b0 and e1
        print(f"  {name}: a=0,k=0,σ=0 identical to input: {'PASS' if b0 else 'FAIL'}; "
              f"k=0 identical to shelf-only (a={a:.4f}): {'PASS' if e1 else 'FAIL'}")
    return ok, {}


def control_cap():
    """A cap that binds is recorded (and one that does not bind is not); the capped render's peak obeys the bound."""
    print("\n== R4: a binding cap is recorded ==")
    x = np.repeat(_pink(FS * 10)[:, None], 2, axis=1)
    x *= 10 ** (-0.5 / 20) / np.max(np.abs(x))
    r = measure_array(x, FS)
    P_full = 10 ** (r["tp_dbtp"] / 20)
    P_low = 10 ** (r["p_low100_dbfs"] / 20)
    ok = True
    out = {}
    for lift, H in ((8.0, -2.0), (2.0, -8.0)):
        a = 10 ** (lift / 20) - 1
        a_c, rec = per_track_cap(a, 0.0, 12.0, P_full, P_low, 0.0, H, 0.0)
        y = stage(x * 10 ** (H / 20), FS, 100.0, a_c)
        peak = 20 * math.log10(np.max(np.abs(y)))
        expect_bind = lift == 8.0
        good = rec["cap_binds"] == expect_bind and peak <= -M_DB + 1e-9
        ok &= good
        print(f"  lift +{lift:.0f} dB at H_eff {H:+.0f} dB: cap_binds={rec['cap_binds']} (expected {expect_bind}), "
              f"a {a:.4f} -> {a_c:.4f}; output sample peak {peak:+.3f} dBFS (<= -m = {-M_DB:+.1f}) -> {'PASS' if good else 'FAIL'}")
        out[f"lift{lift:.0f}"] = {**rec, "peak_dbfs": peak}
    return ok, out


def cmd_controls(a):
    rows = load_rows()
    track = next(r["path"] for r in base_rows(rows) if r["fs"] == "96000" and r["duration_s"] > 120)
    t0 = time.perf_counter()
    res = {}
    for name, fn in (("R1", control_shelf), ("R2", control_synth), ("R3", lambda: control_identity(track)), ("R4", control_cap)):
        ok, info = fn()
        res[name] = {"pass": bool(ok), **info}
    print(f"\nRENDERER CONTROLS: {' '.join(f'{k}={'PASS' if v['pass'] else 'FAIL'}' for k, v in res.items())} "
          f"({time.perf_counter() - t0:.1f} s)")
    with open(os.path.join(OUT, "render_controls.json"), "w", encoding="utf-8") as fh:
        json.dump(res, fh, indent=1)
    return 0 if all(v["pass"] for v in res.values()) else 1


LIFTS = (2.0, 4.0, 6.0)


def _gated(seg_sums, seg_frames, block_segs=4):
    """The Engine's block gate over hop-length segments (block = 4 hops for every rate here): blocks open every hop,
    tail blocks kept at >= half a block; -70 absolute, -10 LU relative with fallback. seg_sums[0] is the K series.
    Returns the gated mean of every series (the scan's 'same surviving blocks')."""
    n = seg_frames.size
    cs = np.concatenate([np.zeros((seg_sums.shape[0], 1)), np.cumsum(seg_sums, axis=1)], axis=1)
    cf = np.concatenate([[0], np.cumsum(seg_frames)])
    starts = np.arange(n)
    ends = np.minimum(starts + block_segs, n)
    seen = cf[ends] - cf[starts]
    block = block_segs * seg_frames[0]
    keep = seen >= block // 2
    sums = (cs[:, ends] - cs[:, starts])[:, keep]
    ms = sums / seen[keep]
    valid = ms[0] > 0
    ms = ms[:, valid]
    blocks = -0.691 + 10 * np.log10(ms[0])
    absm = blocks > -70
    ungated = np.mean(10 ** ((blocks[absm] + 0.691) / 10))
    rel = absm & (blocks > -0.691 + 10 * math.log10(ungated) - 10)
    final = rel if rel.any() else absm
    return ms[:, final].mean(axis=1)


def eta_track(path, lifts=LIFTS):
    """Commanded first-order shelves +2/+4/+6 dB at each corner; B_t of the shelved low band at that corner against the
    FIXED pre-stage K-weighted reference and gate (the file as measured). The variable-reference η (reference and gate
    re-measured on the shelved signal) rides as a secondary 'varref_' column. Linear algebra: K(x + aL) = Kx + a·KL, so six energy series per corner give
    every lift from one decode. Variant a = 0 reproduces the scan row (reading-truth check)."""
    with sf.SoundFile(path) as f:
        fs, ch = f.samplerate, f.channels
        hop = int(fs * 0.1)
        assert int(fs * 0.4) == 4 * hop
        ksos = k_weighting_sos(fs)
        filt = {}
        zi = {}
        for fc in CORNERS_HZ:
            filt[("lp1", fc)] = lp1_sos(fc, fs)
            filt[("lp2", fc)] = signal.butter(2, fc, fs=fs, output="sos")
        def run(key, sos, x):
            z = zi.get(key)
            if z is None:
                z = np.zeros((sos.shape[0], x.shape[0], 2))
            y, zi[key] = signal.sosfilt(sos, x, axis=-1, zi=z)
            return y
        series = []  # per segment: [Kx², then per fc: KxKL, KL², Lx², LxLL, LL²]
        frames = []
        carry = None
        while True:
            c = f.read(CHUNK, dtype="float32", always_2d=True)
            if c.shape[0] == 0:
                break
            x = np.ascontiguousarray(c.T, dtype=np.float64)
            kx = run("k", ksos, x)
            e = [np.sum(kx ** 2, axis=0)]
            for fc in CORNERS_HZ:
                l1 = run(("lp1", fc), filt[("lp1", fc)], x)
                kl = run(("k", fc), ksos, l1)
                lx = run(("lp2x", fc), filt[("lp2", fc)], x)
                ll = run(("lp2l", fc), filt[("lp2", fc)], l1)
                e += [np.sum(kx * kl, axis=0), np.sum(kl ** 2, axis=0), np.sum(lx ** 2, axis=0),
                      np.sum(lx * ll, axis=0), np.sum(ll ** 2, axis=0)]
            e = np.array(e)
            if carry is not None:
                e = np.concatenate([carry, e], axis=1)
            nseg = e.shape[1] // hop
            if nseg:
                series.append(e[:, :nseg * hop].reshape(e.shape[0], nseg, hop).sum(axis=2))
                frames += [hop] * nseg
            carry = e[:, nseg * hop:]
        if carry is not None and carry.shape[1]:
            series.append(carry.sum(axis=1, keepdims=True))
            frames.append(carry.shape[1])
    S = np.concatenate(series, axis=1)
    F = np.array(frames)
    out = {"path": path}
    for j, fc in enumerate(CORNERS_HZ):
        kxkl, kl2, lx2, lxll, ll2 = S[1 + 5 * j: 6 + 5 * j]
        bt, btv = {}, {}
        for lift in (0.0,) + tuple(lifts):
            a = 10 ** (lift / 20) - 1
            el = lx2 + 2 * a * lxll + a * a * ll2
            # DEFINITION: the K-weighted reference and its gate stay those of
            # the file as measured, pre-stage; only the low band moves.
            g = _gated(np.vstack([S[0], el]), F)
            bt[lift] = 10 * math.log10(g[1] / g[0])
            # secondary, labelled: the reference re-measured on the shelved signal (the scan's reading of a new file)
            ek = S[0] + 2 * a * kxkl + a * a * kl2
            gv = _gated(np.vstack([ek, el]), F)
            btv[lift] = 10 * math.log10(gv[1] / gv[0])
        out[f"bt{fc}_base"] = bt[0.0]
        for lift in lifts:
            out[f"eta{fc}_{lift:.0f}"] = (bt[lift] - bt[0.0]) / lift
            out[f"varref_eta{fc}_{lift:.0f}"] = (btv[lift] - btv[0.0]) / lift
    return out


def _lift_needed(need, e, lifts):
    """Commanded lift (dB) at which the fixed-reference B_t100 move reaches `need`, linear between measured lifts;
    None when even the largest lift falls short."""
    pts = [(0.0, 0.0)] + [(l, e[f"eta100_{l:.0f}"] * l) for l in lifts]
    for (l0, m0), (l1, m1) in zip(pts, pts[1:]):
        if m0 <= need <= m1:
            return l0 + (need - m0) / (m1 - m0) * (l1 - l0)
    return None


def pick_spread(rows, n, key):
    """n rows at evenly spaced ranks of `key` (ranks (i + 0.5)/n)."""
    s = sorted(rows, key=lambda r: r[key])
    return [s[int((i + 0.5) / n * len(s))] for i in range(n)]


def _dist(v):
    v = np.asarray([x for x in v if math.isfinite(x)])
    return {"n": int(v.size), "mean": float(v.mean()), "sd": float(v.std(ddof=1)), "p5": float(np.percentile(v, 5)),
            "p25": float(np.percentile(v, 25)), "p50": float(np.median(v)), "p75": float(np.percentile(v, 75)),
            "p95": float(np.percentile(v, 95)), "min": float(v.min()), "max": float(v.max())}


BANDS = ("20", "25", "31p5", "40", "50", "63", "80", "100", "125")
BAND_HZ = (20, 25, 31.5, 40, 50, 63, 80, 100, 125)


def f_corner_of(r, X):
    """Lowest band of the contiguous run, walking down from 80 Hz, whose level stays >= L_ref - X, with L_ref the
    power mean of the 100 and 125 Hz bands. 100 Hz when even 80 falls short."""
    L = [float(r[f"band{b}_db"]) for b in BANDS]
    ref = 10 * math.log10((10 ** (L[7] / 10) + 10 ** (L[8] / 10)) / 2)
    idx = 7
    for i in range(6, -1, -1):
        if L[i] >= ref - X:
            idx = i
        else:
            break
    return BAND_HZ[idx]


def cmd_fit(a):
    rows = load_rows()
    base = [r for r in base_rows(rows) if math.isfinite(r["bt100_db"])]
    summ = json.load(open(SUMMARY, encoding="utf-8"))
    fit = {"what": "Tempered Foundation fit before the first sitting (f_c, κ, P_T, d_max, ς and the "
                   "descriptor wait on that sitting)", "n_base": len(base)}
    # η on 50 records spread across bt100
    picks = pick_spread(base, 50, "bt100_db")
    t0 = time.perf_counter()
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        res = pool.map(eta_track, [r["path"] for r in picks], chunksize=1)
    wall = time.perf_counter() - t0
    by_path = {r["path"]: r for r in picks}
    check = max(abs(e[f"bt{fc}_base"] - by_path[e["path"]][f"bt{fc}_db"]) for e in res for fc in CORNERS_HZ)
    eta = {}
    for fc in CORNERS_HZ:
        allv = [e[f"eta{fc}_{l:.0f}"] for e in res for l in LIFTS]
        eta[str(fc)] = {"all_lifts": _dist(allv), **{f"+{l:.0f}": _dist([e[f'eta{fc}_{l:.0f}'] for e in res]) for l in LIFTS},
                        "secondary_variable_reference_all_lifts": _dist([e[f"varref_eta{fc}_{l:.0f}"] for e in res for l in LIFTS])}
    pb = [r["bt100_db"] for r in picks]
    fit["eta"] = {"tracks": 50, "picked_bt100_range": [min(pb), max(pb)], "wall_s": wall,
                  "base_variant_vs_scan_max_abs_db": check, "per_corner": eta,
                  "per_track": [{"bt100": by_path[e["path"]]["bt100_db"], **{k: v for k, v in e.items() if k.startswith(("eta", "varref_eta"))}}
                                for e in res]}
    eta_med = {fc: eta[str(fc)]["all_lifts"]["p50"] for fc in CORNERS_HZ}
    # T (65th percentile of the modern cohort), from the scan's summary
    T = {fc: summ["modern_cohort"][f"bt{fc}"]["p65"] for fc in CORNERS_HZ}
    fit["T"] = {str(fc): T[fc] for fc in CORNERS_HZ}
    fit["T_rule"] = "65th percentile of B_t over the modern cohort (year >= 2015, lossless, de-duplicated; n = %d)" % summ["modern_cohort"]["n"]
    # X and f_T from the band-level distribution
    modern = [r for r in base if r["year"] and int(r["year"]) >= 2015]

    def rel_levels(r):
        L = np.array([float(r[f"band{b}_db"]) for b in BANDS])
        return L - 10 * math.log10((10 ** (L[7] / 10) + 10 ** (L[8] / 10)) / 2)
    med = np.median([rel_levels(r) for r in modern], axis=0)  # the modern median record, re L_ref, per band
    steps = [(med[i + 1] - med[i], i) for i in range(0, 6)]   # adjacent drops at and below 80 Hz
    drop, i_star = max(steps)
    X = round(-(med[i_star] + med[i_star + 1]) / 2)
    table = []
    for Xc in range(6, 25):
        fcs = [f_corner_of(r, Xc) for r in base]
        p = np.array([fcs.count(b) for b in BAND_HZ], float) / len(fcs)
        mfc = sorted(f_corner_of(r, Xc) for r in modern)
        fT = mfc[int(math.floor(0.35 * (len(mfc) - 1)))]
        table.append({"X": Xc, "entropy_bits": float(-(p[p > 0] * np.log2(p[p > 0])).sum()),
                      "share_by_band": dict(zip(map(str, BAND_HZ), p.round(4).tolist())), "f_T": fT,
                      "admissible_share": sum(1 for v in fcs if v > fT) / len(fcs)})
    best = next(t for t in table if t["X"] == X)
    fit["modern_median_band_levels_re_ref_db"] = dict(zip(map(str, BAND_HZ), med.round(3).tolist()))
    fit["X_rule"] = ("X = the midpoint of the modern median record's steepest third-octave drop at or below 80 Hz "
                     f"({BAND_HZ[i_star + 1]} -> {BAND_HZ[i_star]} Hz, {med[i_star + 1]:+.2f} -> {med[i_star]:+.2f} dB re "
                     "L_ref), rounded to 1 dB: the modern median record's corner then sits at the upper band of its own "
                     "roll-off step, and a record is called short when it falls halfway down that step one band higher. "
                     "f_corner = lowest band of the contiguous run below 100 Hz within X dB of L_ref (the 100/125 Hz power "
                     "mean). REJECTED and disclosed: maximum entropy of f_corner over 6..24 dB (no interior maximum; it "
                     "runs to the range's edge, X_table).")
    fit["f_T_rule"] = ("f_T = the 35th percentile (lower-index rank) of f_corner over the modern cohort at the chosen X: "
                       "the bassy (lower-frequency) side, mirroring F1's 65th percentile for T")
    fit["X"] = X
    fit["f_T"] = best["f_T"]
    fit["synthesis_admissible_share"] = best["admissible_share"]
    fit["f_corner_share_at_X"] = best["share_by_band"]
    fit["X_table"] = table
    # η depends on the record: a linear fit η(B_t) per corner (the thin records, which take the big lifts, move more)
    eta_fit = {}
    for fc in CORNERS_HZ:
        bx = np.array([by_path[e["path"]][f"bt{fc}_db"] for e in res])
        ey = np.array([np.mean([e[f"eta{fc}_{l:.0f}"] for l in LIFTS]) for e in res])
        slope, icpt = np.polyfit(bx, ey, 1)
        resid = ey - (icpt + slope * bx)
        eta_fit[fc] = (icpt, slope)
        eta[str(fc)]["vs_bt"] = {"intercept": float(icpt), "slope_per_db": float(slope),
                                 "r": float(np.corrcoef(bx, ey)[0, 1]), "resid_sd": float(resid.std(ddof=2))}
    eta_of = lambda fc, b: max(eta_fit[fc][0] + eta_fit[fc][1] * b, 0.05)
    # G_max, G_max/η, H_req(1) tier 1
    gm = {}
    for fc in CORNERS_HZ:
        bts = [r[f"bt{fc}_db"] for r in base]
        mbts = [r[f"bt{fc}_db"] for r in modern]
        b5 = float(np.percentile(bts, 5))
        g_lib = T[fc] - b5
        g_mod = T[fc] - float(np.percentile(mbts, 5))
        cmd = g_lib / eta_med[fc]
        cmd_r = g_lib / eta_of(fc, b5)
        # per-track triangle bound at s = 1, tier 1 only: a_t = 10^(lift_t/20) - 1, lift_t = (T - B_t)/η(B_t)
        hs, hs_chain, hs_med = [], [], []
        for r in base:
            g, _ = normalisation_gain(r["lufs"], r["tp_dbtp"])
            for lst, e in ((hs, eta_of(fc, r[f"bt{fc}_db"])), (hs_med, eta_med[fc])):
                at = 10 ** ((T[fc] - r[f"bt{fc}_db"]) / e / 20) - 1
                bound = 10 ** (r["tp_dbtp"] / 20) + abs(at) * 10 ** (r[f"p_low{fc}_dbfs"] / 20)
                h = -(20 * math.log10(bound) + M_DB)
                lst.append(h)
                if lst is hs:
                    hs_chain.append(h - max(g, 0.0))
        gm[str(fc)] = {"eta_median": eta_med[fc], "eta_at_p5_bt": eta_of(fc, b5), "bt_p5": b5,
                       "G_max_db_library_p5": g_lib, "G_max_db_modern_p5": g_mod,
                       "G_max_over_eta_median_db": cmd, "G_max_over_eta_regressed_db": cmd_r,
                       "H_req1_formula_eta_median_db": -(cmd + M_DB), "H_req1_formula_eta_regressed_db": -(cmd_r + M_DB),
                       "H_req1_triangle_p5_db": float(np.percentile(hs, 5)), "H_req1_triangle_median_db": float(np.median(hs)),
                       "H_req1_triangle_eta_median_p5_db": float(np.percentile(hs_med, 5)),
                       "H_req1_triangle_chain_p5_db": float(np.percentile(hs_chain, 5)),
                       "H_req1_triangle_chain_median_db": float(np.median(hs_chain))}
    fit["G_max_and_H_req1"] = gm
    # report only: the B_t move a first-order shelf can reach on the records at the library's 5th percentile
    s5 = sorted(base, key=lambda r: r["bt100_db"])
    i5 = int(0.05 * len(s5))
    near = s5[i5 - 3:i5 + 3]
    big = (6.0, 9.0, 12.0, 15.0, 18.0, 21.0, 24.0, 30.0)
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        sat = pool.starmap(eta_track, [(r["path"], big) for r in near], chunksize=1)
    fit["shelf_reach_near_p5"] = [{"bt100": r["bt100_db"], "needed_move_db": T[100] - r["bt100_db"],
                                   "move_db_at_lift": {f"+{l:.0f}": e[f"eta100_{l:.0f}"] * l for l in big},
                                   "lift_needed_db": _lift_needed(T[100] - r["bt100_db"], e, big),
                                   "secondary_variable_reference_move_db_at_lift":
                                       {f"+{l:.0f}": e[f"varref_eta100_{l:.0f}"] * l for l in big}}
                                  for r, e in zip(near, sat)]
    for x in fit["shelf_reach_near_p5"]:
        print(f"  reach @100 (fixed ref), B_t {x['bt100']:.2f} needs {x['needed_move_db']:.2f} -> lift {x['lift_needed_db']}: " +
              " ".join(f"{k}->{v:.2f}" for k, v in x["move_db_at_lift"].items()))
    fit["m_db"] = M_DB
    fit["H_req_note"] = ("tier 1 only (σ_max = k_max = 0 until ς, κ, d_max are fitted after Sitting 1); PROVISIONAL with m. "
                         "'formula' = -(G_max/η + m); 'triangle' = per-track bound P_full + |a_t|·P_low at s = 1, "
                         "the 5th percentile covering 95% of tracks; 'chain' adds the positive part of the Engine's post-stage "
                         "normalisation gain, which the sketch's pre-normalisation bound omits.")
    with open(os.path.join(OUT, "fit.json"), "w", encoding="utf-8") as fh:
        json.dump(fit, fh, indent=1)
    print(f"η fit: 50 tracks in {wall:.1f} s; base variant vs scan.csv max |Δ| {check:.2e} dB")
    for fc in CORNERS_HZ:
        e = eta[str(fc)]
        print(f"  η@{fc}: all lifts p50 {e['all_lifts']['p50']:.4f} (p5 {e['all_lifts']['p5']:.4f}, p95 {e['all_lifts']['p95']:.4f}, "
              f"sd {e['all_lifts']['sd']:.4f}); by lift " + ", ".join(f"{l} {e[l]['p50']:.4f}" for l in ('+2', '+4', '+6')))
    print(f"  T: " + ", ".join(f"{fc} {T[fc]:+.3f}" for fc in CORNERS_HZ))
    print(f"  X = {X} dB (steepest modern-median drop {BAND_HZ[i_star + 1]}->{BAND_HZ[i_star]} Hz, {drop:.2f} dB); f_T = "
          f"{best['f_T']} Hz; synthesis admissible on {100 * best['admissible_share']:.1f}% of the 934")
    for fc in CORNERS_HZ:
        g, v = gm[str(fc)], eta[str(fc)]["vs_bt"]
        print(f"  @{fc}: η(B_t) = {v['intercept']:.3f} {v['slope_per_db']:+.4f}·B_t (r {v['r']:.3f}, resid sd {v['resid_sd']:.3f}); "
              f"G_max {g['G_max_db_library_p5']:.2f} dB (modern p5 {g['G_max_db_modern_p5']:.2f}); G_max/η median "
              f"{g['G_max_over_eta_median_db']:.2f}, regressed {g['G_max_over_eta_regressed_db']:.2f} (η {g['eta_at_p5_bt']:.3f}); "
              f"H_req(1) formula {g['H_req1_formula_eta_median_db']:+.2f} / {g['H_req1_formula_eta_regressed_db']:+.2f}; "
              f"triangle p5 {g['H_req1_triangle_p5_db']:+.2f} (median {g['H_req1_triangle_median_db']:+.2f}; median-η "
              f"{g['H_req1_triangle_eta_median_p5_db']:+.2f}); with norm boost p5 {g['H_req1_triangle_chain_p5_db']:+.2f}")
    return 0


NAMED_RULES = (("kokomo", None), ("teenage dream", None), ("you belong with me", "taylor"), ("you belong with me", "fearless"),
               ("the game of love", None))


def onsets_and_window(path):
    """Low-band onsets over the whole file (the scan's punch detector, exactly), then the 20 s window holding the most
    (0.25 s steps; ties -> the window nearest the track's middle)."""
    with sf.SoundFile(path) as f:
        fs, ch, nfr = f.samplerate, f.channels, f.frames
        m = TrackMeter(fs, ch)
        c0 = 0
        while True:
            c = f.read(CHUNK, dtype="float32", always_2d=True)
            if c.shape[0] == 0:
                break
            x = np.ascontiguousarray(c.T, dtype=np.float64)
            pb = m.punch_bp(np.mean(x, axis=0, keepdims=True))
            m._punch(pb, c0, x.shape[1])
            c0 += x.shape[1]
    t = np.array(m.onset_index, float) * m.dec / fs
    dur = nfr / fs
    starts = np.arange(0.0, max(dur - EXCERPT_S, 0.0) + 1e-9, 0.25)
    counts = np.searchsorted(t, starts + EXCERPT_S) - np.searchsorted(t, starts)
    best = counts.max()
    cand = starts[counts == best]
    start = float(cand[np.argmin(np.abs(cand + EXCERPT_S / 2 - dur / 2))])
    return {"path": path, "onsets_total": int(t.size), "window_start_s": start, "window_onsets": int(best), "duration_s": dur}


def render_u(job):
    """Condition U: H_eff = the EQ-off safety net, no stage, normalisation gain from the file as measured."""
    r, start, out_paths = job["row"], job["start"], job["out"]
    with sf.SoundFile(r["path"]) as f:
        fs = f.samplerate
        pre = min(PREROLL_S, start)
        f.seek(int(round((start - pre) * fs)))
        x = f.read(int(round((pre + EXCERPT_S) * fs)), dtype="float32", always_2d=True).astype(np.float64)
    x = x[int(round(pre * fs)):]  # U runs no filter, so the pre-roll is unused; kept for the conditions that do
    H = SAFETY_NET_HEADROOM_DB
    xin = x * 10 ** (H / 20)
    before = measure_array(xin, fs)
    after = before  # no stage in U
    g, refused = normalisation_gain(r["lufs"], r["tp_dbtp"])
    y = xin * 10 ** (g / 20)
    nf = int(FADE_S * fs)
    ramp = 0.5 - 0.5 * np.cos(np.pi * np.arange(nf) / nf)
    y[:nf] *= ramp[:, None]
    y[-nf:] *= ramp[::-1, None]
    peak = float(np.max(np.abs(y)))
    clipped = int(np.sum(np.abs(y) > PCM24_MAX))
    final = measure_array(y, fs)
    for p in out_paths:
        sf.write(p, y, fs, subtype="PCM_24", format="FLAC")
    pick = lambda m: {"lufs": m["lufs"], **{f"bt{fc}": m[f"bt{fc}_db"] for fc in CORNERS_HZ}}
    return {"path": r["path"], "fs": fs, "H_eff_db": H, "norm_gain_db": g, "boost_refused": refused,
            "norm_raw_db": float(LN_TARGET_LUFS) - r["lufs"], "file_lufs": r["lufs"], "file_tp_dbtp": r["tp_dbtp"],
            "excerpt_before_stage": pick(before), "excerpt_after_stage": pick(after),
            "final_lufs": final["lufs"], "final_tp_dbtp": final["tp_dbtp"], "final_sample_peak_dbfs": 20 * math.log10(peak),
            "clipped_samples": clipped, "bytes": [os.path.getsize(p) for p in out_paths]}


def choose_sitting1(base):
    """5 named tracks + 35 more, stratified: 8 per bt100 quintile; within a quintile, seeded by its named tracks (or the
    track nearest the quintile's centre), then greedy max-min distance in standardised (bt100, LDR, crest)."""
    pool = [r for r in base if r["duration_s"] >= 60 and math.isfinite(r["punch_ldr_db"]) and math.isfinite(r["punch_crest_db"])]
    named = []
    for t, hint in NAMED_RULES:
        c = [r for r in pool if t in r["title"].casefold()]
        if hint == "taylor":
            c = [r for r in c if "taylor" in r["title"].casefold()]
        elif hint == "fearless":
            c = [r for r in c if "taylor" not in r["title"].casefold() and "fearless" in (r["album"] + r["path"]).casefold()]
        assert c, (t, hint)
        named.append(sorted(c, key=lambda r: r["path"])[0])
    keys = ("bt100_db", "punch_ldr_db", "punch_crest_db")
    mu = {k: np.mean([r[k] for r in pool]) for k in keys}
    sd = {k: np.std([r[k] for r in pool]) for k in keys}
    z = lambda r: np.array([(r[k] - mu[k]) / sd[k] for k in keys])
    edges = np.percentile([r["bt100_db"] for r in pool], [20, 40, 60, 80])
    q = lambda r: int(np.searchsorted(edges, r["bt100_db"]))
    chosen = []
    for b in range(5):
        members = [r for r in pool if q(r) == b]
        sel = [r for r in named if q(r) == b]
        if not sel:
            cz = np.mean([z(r) for r in members], axis=0)
            sel = [min(members, key=lambda r: np.linalg.norm(z(r) - cz))]
        while len(sel) < 8:
            rest = [r for r in members if all(r is not s for s in sel)]
            sel.append(max(rest, key=lambda r: min(np.linalg.norm(z(r) - z(s)) for s in sel)))
        chosen += sel
    return chosen, named


def cmd_sitting1(a):
    rows = load_rows()
    base = [r for r in base_rows(rows) if math.isfinite(r["bt100_db"])]
    chosen, named = choose_sitting1(base)
    assert len(chosen) == 40 and all(n in chosen for n in named), len(chosen)
    t0 = time.perf_counter()
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        wins = pool.map(onsets_and_window, [r["path"] for r in chosen], chunksize=1)
    t_win = time.perf_counter() - t0
    # play order: each excerpt twice, shuffled, the two hearings at least 10 apart
    seed = 20261110
    rng = np.random.default_rng(seed)
    while True:
        order = rng.permutation(np.repeat(np.arange(40), 2))
        pos = {i: np.nonzero(order == i)[0] for i in range(40)}
        if min(abs(p[1] - p[0]) for p in pos.values()) >= 10:
            break
    os.makedirs(SITTING1_DIR, exist_ok=True)
    labels = [f"{i + 1:03d}" for i in range(80)]
    jobs = []
    for i, r in enumerate(chosen):
        outs = [os.path.join(SITTING1_DIR, labels[p] + ".flac") for p in pos[i]]
        jobs.append({"row": r, "start": wins[i]["window_start_s"], "out": outs})
    t1 = time.perf_counter()
    with Pool(min(a.workers, MAX_WORKERS)) as pool:
        logs = pool.map(render_u, jobs, chunksize=1)
    t_ren = time.perf_counter() - t1
    with open(os.path.join(SITTING1_DIR, "ratings.csv"), "w", newline="", encoding="utf-8") as fh:
        w = csv.writer(fh)
        w.writerow(["volume_step", "", ""])
        w.writerow(["label", "punch_1_to_7", "notes"])
        for lab in labels:
            w.writerow([lab, "", ""])
    with open(os.path.join(SITTING1_DIR, "instructions.txt"), "w", encoding="utf-8") as fh:
        fh.write("Sitting 1: low-end punch. Play the eighty excerpts in order, 001 to 080, each once through, and rate the "
                 "low-end punch of each on a scale of 1 (none) to 7 (the hardest-hitting low end you would expect from a "
                 "record) in the punch_1_to_7 column of ratings.csv, with any remark in notes. Some excerpts recur; rate "
                 "each hearing on its own, without looking back. Set the volume step once before the first excerpt, write it "
                 "on the sheet's first line (volume_step), and do not change it for the whole sitting, nor for Sittings 2 and 3. "
                 "Play in the Engine under BIT_PERFECT, so the files reach the DAC untouched.\n")
    key = {"what": "Sitting 1 key: label -> track, condition, excerpt window, logs. Not to be read until the sheet is in.",
           "condition": "U (H_eff = HeadroomApplier safety net -2 dB, no stage, normalisation gain from the file as measured, "
                        "boost refusal mirrored; 10 ms half-cosine edge fades)",
           "excerpt_s": EXCERPT_S, "shuffle_seed": seed, "min_hearing_gap": int(min(abs(p[1] - p[0]) for p in pos.values())),
           "window_rule": "20 s window with the most low-band onsets (scan punch detector), 0.25 s steps, ties nearest mid-track",
           "named": [r["path"] for r in named], "wall_s": {"windows": t_win, "renders": t_ren},
           "labels": {}, "tracks": []}
    for i, r in enumerate(chosen):
        entry = {"index": i, "path": r["path"], "artist": r["artist"], "title": r["title"], "year": r["year"], "genre": r["genre"],
                 "bt80": r["bt80_db"], "bt100": r["bt100_db"], "bt120": r["bt120_db"], "ldr": r["punch_ldr_db"],
                 "crest": r["punch_crest_db"], "labels": [labels[p] for p in pos[i]], "window": wins[i], "render_log": logs[i]}
        key["tracks"].append(entry)
        for p in pos[i]:
            key["labels"][labels[p]] = {"track_index": i, "path": r["path"], "condition": "U",
                                        "window_start_s": wins[i]["window_start_s"]}
    key["labels"] = dict(sorted(key["labels"].items()))
    with open(os.path.join(OUT, "sitting1_key.json"), "w", encoding="utf-8") as fh:
        json.dump(key, fh, indent=1, ensure_ascii=False)
    total = sum(sum(l["bytes"]) for l in logs)
    clipped = [l["path"] for l in logs if l["clipped_samples"]]
    refused = [l["path"] for l in logs if l["boost_refused"]]
    print(f"windows {t_win:.1f} s, renders {t_ren:.1f} s; 80 files, {total / 2 ** 20:.1f} MiB; clipped renders {len(clipped)}; "
          f"boost refused {len(refused)}")
    return 1 if clipped else 0


def main():
    sys.stdout.reconfigure(encoding="utf-8")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--workers", type=int, default=MAX_WORKERS)
    sub = ap.add_subparsers(dest="cmd", required=True)
    for c in ("controls", "fit", "sitting1"):
        sub.add_parser(c)
    a = ap.parse_args()
    if a.workers > MAX_WORKERS:
        ap.error(f"--workers is capped at {MAX_WORKERS}")
    return {"controls": cmd_controls, "fit": cmd_fit, "sitting1": cmd_sitting1}[a.cmd](a) or 0


if __name__ == "__main__":
    sys.exit(main())
