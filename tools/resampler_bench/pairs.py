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

"""The set S (17 rates, every ordered pair, 272) and each pair's measurement
cell: the frequencies every metric is taken at, scaled to the pair's LOWER Nyquist. The original bench
was taken on the 44.1 / 48 kHz families at absolute frequencies; the cell reproduces those exactly at
nl = 22 050 Hz (20 000 / 22 050 = 0.907 of the lower Nyquist is the audio-band edge) and scales them to every other
pair. A 20 kHz tone exists only where both rates are >= 44.1 kHz (90 of 272 pairs); 1 kHz exists everywhere."""
import math

RATES = [8000, 11025, 12000, 16000, 22050, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000, 352800, 384000,
         705600, 768000]
PAIRS = [(s, r) for s in RATES for r in RATES if s != r]
assert len(PAIRS) == 272

REF_NYQ = 22050.0
AUDIO_EDGE = 20000.0 / REF_NYQ          # 0.9070: the audio band as a fraction of the lower Nyquist
EXT_EDGE = 21768.0 / REF_NYQ            # 0.9872: the extended passband (RIPX)
CARRIAGE = 21500.0 / REF_NYQ            # 0.9751: the carriage tone (CAR)
I2_TONE = 0.9                           # I2: 0.45 x the lower RATE = 0.9 x the lower Nyquist
GUARD = 40.0 / REF_NYQ                  # the top tone sits GUARD x nl below the Nyquist
# the ripple grid of the bench (100 Hz .. 20 kHz at 22.05k) as fractions of nl
RIPPLE_GRID = [f / REF_NYQ for f in (100.0, 500.0, 1000.0, 2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 7000.0, 8000.0, 9000.0,
                                     10000.0, 11000.0, 12000.0, 13000.0, 14000.0, 15000.0, 16000.0, 17000.0, 18000.0,
                                     19000.0, 19500.0, 20000.0)]
# the named top-octave tones of the bench (20 000 .. 22 000 Hz at 22.05k)
NAMED_TOP = [f / REF_NYQ for f in (20000.0, 20500.0, 21000.0, 21500.0, 21768.0, 22000.0)]
TOP_START = 18000.0 / REF_NYQ           # the dense -3 dB grid starts here ...
TOP_STEP = 250.0 / REF_NYQ              # ... in these steps
SWEEP_OFFSETS = [d / REF_NYQ for d in (40, 100, 200, 400, 800, 1500, 2050, 3000, 5000, 8000, 12000, 20000, 30000, 50000,
                                       100000, 200000)]
SWEEP_MARGIN = 300.0 / REF_NYQ          # a sweep tone stays this far below the source Nyquist


def lower_nyquist(src, tgt):
    return min(src, tgt) / 2.0


def cell(src, tgt):
    """Every frequency the pair is measured at, in Hz, plus the band edges the metrics use."""
    nl = lower_nyquist(src, tgt)
    top = nl * (1.0 - GUARD)
    fa, fx, fc = nl * AUDIO_EDGE, nl * EXT_EDGE, nl * CARRIAGE
    curve = set(nl * g for g in RIPPLE_GRID) | set(nl * g for g in NAMED_TOP) | {top, 1000.0, nl * I2_TONE}
    f = nl * TOP_START
    while f < top:
        curve.add(f)
        f += nl * TOP_STEP
    if nl >= REF_NYQ:
        curve.add(20000.0)
    curve = sorted(round(v, 3) for v in curve if v <= top)
    sweep = []
    if src > tgt:                       # downward: tones above the target Nyquist, to be aliased
        hi = src / 2.0 - nl * SWEEP_MARGIN
        cand = [nl + nl * d for d in SWEEP_OFFSETS] + [tgt - fx, tgt - fa, tgt - nl * (19000.0 / REF_NYQ), tgt - nl * (12000.0 / REF_NYQ)]
        sweep = sorted(set(round(v, 3) for v in cand if nl + nl * GUARD / 2 < v < hi))
    return {
        "src": src, "tgt": tgt, "nyquist_low_hz": nl,
        "audio_edge_hz": fa, "ext_edge_hz": fx, "carriage_hz": fc, "i2_tone_hz": nl * I2_TONE,
        "phase_band_hz": nl * 0.9, "top_grid_start_hz": nl * TOP_START,
        "has_20k": nl >= REF_NYQ,
        "curve_tones_hz": curve, "sweep_tones_hz": sweep,
        "thd_tone_hz": 1000.0, "low_tone_hz": 997.3, "low_tone_dbfs": -90.0,
    }


def all_cells():
    return [cell(s, r) for (s, r) in PAIRS]


# ---------------------------------------------------------------------------------------------------------------------------------
# THE RATE SET D of the Sovereign Decimator: every DSD rate the Engine admits, at the PRODUCTION
# intermediate rate (RegimeClassifier.selectDsdIntermediateRateHz: the highest of 705.6 / 352.8 / ... whose ratio is a multiple of 8 and >= 8).
# (name, DSD bit rate fs, intermediate rate fo); the ratio R = fs / fo is the bits per output frame.
DSD_SET = [
    ("DSD64",   2822400,  352800),     # ratio 8
    ("DSD128",  5644800,  705600),     # ratio 8
    ("DSD256",  11289600, 705600),     # ratio 16
    ("DSD512",  22579200, 705600),     # ratio 32
    ("DSD1024", 45158400, 705600),     # ratio 64
    ("DSD2048", 90316800, 705600),     # ratio 128
]
assert [fs // fo for _, fs, fo in DSD_SET] == [8, 8, 16, 32, 64, 128] and all(fs % fo == 0 for _, fs, fo in DSD_SET)
DSD_AUDIO_EDGE = 20000.0                # the audio band: 0 .. 20 kHz at every rate (the DSD stream is far above any Nyquist scaling)
DSD_ULTRA_EDGE = 0.45                   # the bypass-regime band: 20 kHz .. 0.45 x fout


def dsd_cell(name):
    """-> {name, fs, fo, ratio, nyquist_out_hz (fo / 2: the band-scaling Nyquist), audio_edge_hz, ultra_hi_hz}"""
    for n, fs, fo in DSD_SET:
        if n == name:
            return {"name": n, "fs": fs, "fo": fo, "ratio": fs // fo, "nyquist_out_hz": fo / 2.0,
                    "audio_edge_hz": DSD_AUDIO_EDGE, "ultra_hi_hz": DSD_ULTRA_EDGE * fo}
    raise KeyError(name)


if __name__ == "__main__":
    c = all_cells()
    print(len(c), "pairs;", sum(1 for x in c if x["has_20k"]), "with a 20 kHz tone")
    print(cell(44100, 48000))
