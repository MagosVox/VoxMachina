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

"""The measurement controls 2-5 (control 1 is export-golden / check-golden plus a throwaway JVM driver).

A failed control halts the scan: the exit code is non-zero and the failure is printed, never tuned away.
"""
from __future__ import annotations

import math
import os

import numpy as np
import soundfile as sf
from scipy import signal

from measure import CORNERS_HZ, k_weighting_sos, measure_array

FS = 48000


def _sine(dbfs, secs, f=1000.0, phase=0.0, ch=2, fs=FS):
    n = int(round(secs * fs))
    x = 10 ** (dbfs / 20) * np.sin(2 * np.pi * f * np.arange(n) / fs + phase)
    return np.repeat(x[:, None], ch, axis=1)


def control2():
    """EBU Tech 3341 signals synthesised here (tests 1-5 loudness, 15-19 true peak), +-0.1."""
    print("\n== control 2: EBU Tech 3341 signals synthesised in the harness (±0.1) ==")
    seq = lambda parts: np.concatenate([_sine(d, s) for d, s in parts])
    lufs_cases = [
        ("3341-1  1 kHz -23 dBFS 20 s", _sine(-23, 20), -23.0),
        ("3341-2  1 kHz -33 dBFS 20 s", _sine(-33, 20), -33.0),
        ("3341-3  -36/-23/-36 dBFS 10/60/10 s", seq([(-36, 10), (-23, 60), (-36, 10)]), -23.0),
        ("3341-4  -72/-36/-23/-36/-72 10/10/20/10/10 s", seq([(-72, 10), (-36, 10), (-23, 20), (-36, 10), (-72, 10)]), -23.0),
        ("3341-5  -26/-20/-26 dBFS 20/20.1/20 s", seq([(-26, 20), (-20, 20.1), (-26, 20)]), -23.0),
    ]
    ok = True
    for name, x, want in lufs_cases:
        got = measure_array(x, FS)["lufs"]
        good = abs(got - want) <= 0.1
        ok &= good
        print(f"  {name}: {got:+.3f} LUFS, stated {want:+.1f} -> {'PASS' if good else 'FAIL'}")
    tp_cases = [
        ("3341-15 fs/4 sine, -6 dBFS, phase 0", _sine(-6, 5, FS / 4, 0.0), -6.0),
        ("3341-16 fs/4 sine, -6 dBFS, phase 45°", _sine(-6, 5, FS / 4, np.pi / 4), -6.0),
        ("3341-17 fs/6 sine, -6 dBFS, phase 60°", _sine(-6, 5, FS / 6, np.pi / 3), -6.0),
        ("3341-18 fs/8 sine, -6 dBFS, phase 67.5°", _sine(-6, 5, FS / 8, 3 * np.pi / 8), -6.0),
        ("3341-19 fs/4 sine, +3.01 dBFS (samples at 0 dBFS), phase 45°", _sine(20 * math.log10(math.sqrt(2)), 5, FS / 4, np.pi / 4), 3.0),
    ]
    for name, x, want in tp_cases:
        r = measure_array(x, FS)
        got = r["tp_dbtp"]
        good = abs(got - want) <= 0.1
        ok &= good
        print(f"  {name}: {got:+.3f} dBTP (sample peak {r['sample_peak_dbfs']:+.3f}), stated {want:+.1f} -> {'PASS' if good else 'FAIL'}")
    return ok


def _desk_signals():
    """The desk bench's pink noise and kick mix, verbatim."""
    rng = np.random.default_rng(7)
    N = FS * 20
    pink = signal.lfilter([0.049922, -0.095993, 0.050612, -0.004408], [1, -2.494956, 2.017265, -0.522189], rng.standard_normal(N))
    pink /= np.max(np.abs(pink)) * 1.5

    def kick(f0=55, dur=0.35, period=0.5, click=True):
        out = np.zeros(N); n = int(dur * FS); tt = np.arange(n) / FS
        env = np.exp(-tt / 0.12); ph = 2 * np.pi * (f0 * tt + 60 * 0.015 * (1 - np.exp(-tt / 0.015)))
        k = env * np.sin(ph)
        if click:
            k[:48] += np.hanning(96)[:48] * 0.6
        for s in range(0, N - n, int(period * FS)):
            out[s:s + n] += k
        return out
    mix = 0.35 * pink / np.max(np.abs(pink)) + 0.8 * kick()
    mix /= np.max(np.abs(mix)) / 10 ** (-0.5 / 20)
    return pink, mix


def _desk_bt(x, fc=100):
    """The desk bench's own B_t (ungated, 48 kHz K-weighting table, LP2), for the reproduction target."""
    bK1, aK1 = [1.53512485958697, -2.69169618940638, 1.19839281085285], [1, -1.69065929318241, 0.73248077421585]
    bK2, aK2 = [1.0, -2.0, 1.0], [1, -1.99004745483398, 0.99007225036621]
    b, a = signal.butter(2, fc / (FS / 2))
    lo = signal.lfilter(b, a, x); k = signal.lfilter(bK2, aK2, signal.lfilter(bK1, aK1, x))
    return 10 * np.log10(np.mean(lo ** 2) / np.mean(k ** 2))


def _shelf(x, fc, db, fs=FS):
    b, a = signal.butter(1, fc, fs=fs)
    return x + (10 ** (db / 20) - 1) * signal.lfilter(b, a, x, axis=0)


def control3():
    """The desk bench's shelf range and η ≈ 0.78 (1st-order shelf at 100 Hz, B_t at 100 Hz, pink), ±0.05."""
    print("\n== control 3: desk-bench shelf range and η ≈ 0.78 reproduce (±0.05) ==")
    w = np.logspace(1, np.log10(2000), 400)
    b, a = signal.butter(1, 100, fs=FS)
    _, h = signal.freqz(b, a, worN=w, fs=FS)
    for lift in (4, -4, 8):
        mag = 20 * np.log10(np.abs(1 + (10 ** (lift / 20) - 1) * h))
        print(f"  shelf range, LP1@100 lift {lift:+d} dB: [{mag.min():+.2f}, {mag.max():+.2f}] dB "
              f"(overshoot {mag.max() - max(0, lift):+.2f}, undershoot {mag.min() - min(0, lift):+.2f})")
    pink, mix = _desk_signals()
    ok = True
    for name, x in (("pink", pink), ("kick+pink mix", mix)):
        h0 = measure_array(x, FS)["bt100_db"]; d0 = _desk_bt(x)
        for lift in (2, 4, 6):
            y = _shelf(x, 100, lift)
            eh = (measure_array(y, FS)["bt100_db"] - h0) / lift
            ed = (_desk_bt(y) - d0) / lift
            line = f"  {name} +{lift} dB: η harness {eh:.4f}, desk formula {ed:.4f}"
            if name == "pink":
                good = abs(eh - 0.78) <= 0.05
                ok &= good
                line += f" vs 0.78 -> {'PASS' if good else 'FAIL'}"
            else:
                line += " (report only)"
            print(line)
        print(f"  {name}: B_t100 harness (gated, per-rate K) {h0:.3f} dB vs desk (ungated, 48k table) {d0:.3f} dB")
    return ok


def _ref_bt_whole(path, plant=None):
    """Independent, non-streaming reference: whole file in memory (control only), ungated desk metric, channel sum."""
    x, fs = sf.read(path, dtype="float32", always_2d=True)
    x = x.astype(np.float64)
    if plant:
        x = _shelf(x, plant[0], plant[1], fs)
    sos = k_weighting_sos(fs)
    k = signal.sosfilt(sos, x, axis=0)
    ke = np.sum(np.mean(k ** 2, axis=0))
    out = {}
    for fc in CORNERS_HZ:
        b, a = signal.butter(2, fc, fs=fs)
        lo = signal.lfilter(b, a, x, axis=0)
        out[fc] = 10 * np.log10(np.sum(np.mean(lo ** 2, axis=0)) / ke)
    return out


def control4(library):
    """A planted +6 dB, 60 Hz first-order shelf moves the scan row's B_t by η·6 ± 0.3."""
    from scan import measure_file, walk
    print("\n== control 4: planted +6 dB 60 Hz first-order shelf goes red (η·6 ± 0.3) ==")
    pink, _ = _desk_signals()
    h0 = measure_array(pink, FS)
    h1 = measure_array(pink, FS, plant_shelf=(60, 6))
    for fc in CORNERS_HZ:
        print(f"  context, pink: B_t{fc} moves {h1[f'bt{fc}_db'] - h0[f'bt{fc}_db']:+.3f} dB -> η_pink(60 Hz shelf) {(h1[f'bt{fc}_db'] - h0[f'bt{fc}_db']) / 6:.3f}")
    # one library track: a 44.1 kHz FLAC of ordinary length (the first by path, read in place)
    track = next(p for p in walk(library) if p.lower().endswith(".flac") and sf.info(p).samplerate == 44100
                 and 150 < sf.info(p).duration < 300)
    print(f"  track: {track}")
    r0 = measure_file(track)
    r1 = measure_file(track, plant_shelf=(60, 6))
    ref0 = _ref_bt_whole(track)
    ref1 = _ref_bt_whole(track, plant=(60, 6))
    ok = True
    for fc in CORNERS_HZ:
        moved = r1[f"bt{fc}_db"] - r0[f"bt{fc}_db"]
        eta = (ref1[fc] - ref0[fc]) / 6
        good = abs(moved - eta * 6) <= 0.3
        ok &= good
        print(f"  B_t{fc}: row {r0[f'bt{fc}_db']:.3f} -> planted row {r1[f'bt{fc}_db']:.3f} (moved {moved:+.3f}); "
              f"independent whole-file reference η_track {eta:.4f}, η·6 = {eta * 6:+.3f} -> {'PASS' if good else 'FAIL'}")
    print(f"  planted row also shows: LUFS {r0['lufs']:.3f} -> {r1['lufs']:.3f}, band63 {r0['band63_db']:.2f} -> {r1['band63_db']:.2f}, "
          f"P_low100 {r0['p_low100_dbfs']:.2f} -> {r1['p_low100_dbfs']:.2f}")
    return ok


def control5(library):
    """Coverage on the full library walk (no decode): every file is either queued for decode or refused with a reason."""
    from collections import Counter
    from scan import DECODED, REFUSED, SECTION4_COUNT, walk
    print("\n== control 5: coverage (the walk; the decode-side half runs on the sample) ==")
    files = walk(library)
    ext = Counter(os.path.splitext(p)[1].lower() for p in files)
    queued = sum(ext[e] for e in DECODED)
    refused = sum(ext[e] for e in REFUSED)
    ok = queued + refused == len(files) == SECTION4_COUNT
    print(f"  by extension: {dict(ext)}")
    print(f"  queued for decode {queued} + refused with reason {refused} = {len(files)}; expected count {SECTION4_COUNT} -> {'PASS' if ok else 'FAIL'}")
    return ok


def run(a):
    which = a.only.split(",") if getattr(a, "only", None) else ["2", "3", "4", "5"]
    fns = {"2": control2, "3": control3, "4": lambda: control4(a.library), "5": lambda: control5(a.library)}
    results = {k: fns[k]() for k in which}
    print("\nCONTROLS:", " ".join(f"{k}={'PASS' if v else 'FAIL'}" for k, v in results.items()))
    return 0 if all(results.values()) else 1
