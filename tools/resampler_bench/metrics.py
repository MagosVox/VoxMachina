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

"""Quality: one pair through every contestant and every metric (frequencies
scaled per pairs.cell), and the S / P / I verdict of each Engine mode against libsoxr VHQ.
Bands: images / stopband / alias +-3 dB; passband gain +-0.01 dB; -3 dB point
+-250 Hz at 22.05 kHz, i.e. +-(250 / 22050) x the lower Nyquist; noise floors / THD+N +-0.5 dB; lines +-1 dB;
DC +-0.001 dB; phase +-1 deg. Cost carries NO band: a ratio above 1.0 is a miss.
IMG / ALI geometry: where the pair's lower Nyquist nl <= LONG_SEGMENT_NL_HZ (12 kHz) the
image and alias cells are read on a LONG_SEGMENT_FACTOR (4x) longer analysis segment. At the standard segment (bin
<= 1.5 Hz) the +-16-bin window around a top tone's mirror S - f overlaps the tone itself once the two are closer than
32 bins (the top tone sits 40/22050 x nl below nl, its mirror the same above: 29 Hz apart at 8 kHz, 20 Hz at 11.025),
and the cell then reads the tone's own leakage, not the image. The IMG cell's mirror_dBc (upward pairs, tones at or
above the audio edge) and the sweep tones' gain (ALI / ALIT, downward pairs) use the long segment; every other cell,
including the same tones' gain_dB for RIP / RIPX / F3 / CAR, keeps the standard geometry. A measurement defect is cured
in the measurement, never by guarding the design (the dft stopband begins AT nl).
DOMAIN: every cell and the I2 line of ALL FOUR modes are read on the
resampler's DOUBLE output against VHQ run with float64 I/O from the same exact double source (contestant VHQ). config.DOMAIN /
PEER_OF are the one source."""
import math
import time

import numpy as np

from chain import (Chain, analyse_h, fold, impulse_response, lvl, need_in, seg_n, sine, spectrum, strongest_other,
                   thd_n, tone_test)
from config import MODES, PEER_OF
from pairs import REF_NYQ

LONG_SEGMENT_NL_HZ = 12000.0        # pairs whose lower Nyquist is at or below this read IMG / ALI on the long segment
LONG_SEGMENT_FACTOR = 4             # the long segment's length over seg_n(R)

# metric order == the enum of the generated header
METRICS = ["RIP", "RIPX", "F3", "CAR", "IMG", "STOP", "ALI", "ALIT", "THDN64", "THDN24", "LINE", "FLOOR", "LOW90", "DC",
           "PH", "COST"]
CLOSENESS = {"RIP": 0.01, "RIPX": 0.01, "CAR": 0.01, "DC": 0.001}            # |value| within the band of |vhq|
LOWER_BETTER = {"IMG": 3.0, "STOP": 3.0, "ALI": 3.0, "ALIT": 3.0, "THDN64": 0.5, "THDN24": 0.5, "LINE": 1.0,
                "FLOOR": 0.5, "LOW90": 0.5, "PH": 1.0}
F3_BAND_FRACTION = 250.0 / REF_NYQ                                             # x the lower Nyquist, in Hz
UP_ONLY = {"IMG", "STOP"}
DOWN_ONLY = {"ALI", "ALIT"}
# The HELD-METRIC MASK: MATHEMATICAL
# and BRICKWALL are held to every cell, passband and phase included. MINIMUM_PHASE and APODIZING are exempt ONLY from
# the passband cells (RIP, RIPX, F3, CAR, DC) and phase (PH), which they DECLARE; "THD+N" is read as the whole
# distortion-and-noise family (THDN64, THDN24, LINE, FLOOR, LOW90), held beside stopband, images and alias: a declared
# mode may shape its passband and phase; it may not be noisier or dirtier than VHQ. COST is held for every mode.
# ONE source: the generated header's kHeld[][] is emitted from this table. The per-pair verdict letters are computed for
# every metric regardless (the full picture); the mask governs what a cure must meet.
DECLARED = {"RIP", "RIPX", "F3", "CAR", "DC", "PH"}
HELD_RELAXED = set(METRICS) - DECLARED
HELD = {"E0": set(METRICS), "E1": HELD_RELAXED, "E2": HELD_RELAXED, "E3": set(METRICS)}


def held(mode, key):
    return key in HELD[mode]
IR_OFFSETS = [0, 1, 3, 7, 19, 37]                                              # phase-quantisation witnesses


def band_of(key, nl):
    if key in CLOSENESS:
        return CLOSENESS[key]
    if key in LOWER_BETTER:
        return LOWER_BETTER[key]
    if key == "F3":
        return F3_BAND_FRACTION * nl
    return 0.0                                                                  # COST: no band


def verdict(key, e, v, nl):
    """S / P / I of an Engine figure e against the peer's v; '-' where either is absent"""
    if e is None or v is None or (isinstance(e, float) and math.isnan(e)) or (isinstance(v, float) and math.isnan(v)):
        return "-"
    b = band_of(key, nl)
    if key in LOWER_BETTER:
        return "S" if e < v - b else ("I" if e > v + b else "P")
    if key in CLOSENESS:
        ee, vv = abs(e), abs(v)
        return "S" if ee < vv - b else ("I" if ee > vv + b else "P")
    if key == "F3":
        return "S" if e > v + b else ("I" if e < v - b else "P")
    if key == "COST":
        return "I" if e > 1.0 else ("P" if e == 1.0 else "S")
    return "-"


def floor_of(key, v, nl):
    """the worst Engine figure that is still PARITY with the peer's v (the parity floor); COST's floor is 1.0"""
    if key == "COST":
        return 1.0
    if v is None or (isinstance(v, float) and math.isnan(v)):
        return None
    b = band_of(key, nl)
    if key in LOWER_BETTER:
        return v + b
    if key in CLOSENESS:
        return abs(v) + b
    if key == "F3":
        return v - b
    return None


# ---------------------------------------------------------------- the measurements of one contestant
def ir_n_in(S, R):
    """the input frames of the impulse run of the PH / STOP / gain readers: ONE rule, strict_reader.ph_window_frames: max(the ratio ladder 2^16 | 2^14 | 2^13, the next power of two >= IR_OUT_MIN S / R).
    The C++ twin is resampler_strict_reader.h PhWindowFrames (the gtest's ReadImpulseFiguresProc)."""
    from strict_reader import ph_window_frames
    return ph_window_frames(S, R)


def ir_metrics(chain, name, S, R, cell, offs):
    res = []
    n_in = ir_n_in(S, R)
    fa, nl = cell["audio_edge_hz"], cell["nyquist_low_hz"]
    for off in offs:
        h, pos = impulse_response(chain, name, S, R, off, n_in=n_in)
        from strict_reader import support_adequate
        if not support_adequate(h):          # self-check: a window that does not hold the response's support yields NO reading (the C++ reader fails closed the same way)
            raise RuntimeError(f"{name} {S}->{R}: the impulse response's support leaves the central half of the {n_in}-frame window (offset {off})")
        a = analyse_h(h, R, pos)
        f, mag, tau, ph = a["f"], a["mag"], a["tau"], a["ph"]
        dc = 20.0 * math.log10(R / float(S))      # ideal DC gain of an impulse response sampled at R from an impulse at S
        r = {"off": off, "dc_dB": a["dc_dB"], "dc_ref_dB": dc, "delay_out_samples": a["delay_out_samples"]}
        rel = mag - dc
        if R > S:                                  # image stopband of an upward conversion
            m1 = (f >= S - fa) & (f <= R / 2.0)
            m2 = (f >= S / 2.0) & (f <= R / 2.0)
            r["stop_from_S_minus_audio_dB"] = float(rel[m1].max()) if m1.any() else None
            r["stop_from_Nyq_dB"] = float(rel[m2].max()) if m2.any() else None
            r["gain_at_Nyq_dB"] = float(np.interp(S / 2.0, f, rel))
        fe = cell["phase_band_hz"]
        m = (f >= 20.0) & (f <= fe)
        tm = tau[m]
        r["gd_us_1k"] = float(np.interp(1000.0, f, tau) * 1e6)
        r["gd_us_top"] = float(np.interp(fe, f, tau) * 1e6)
        r["gd_spread_us"] = float((tm.max() - tm.min()) * 1e6)
        c = np.polyfit(f[m], ph[m], 1)
        res_deg = np.degrees(ph[m] - np.polyval(c, f[m]))
        r["phase_nonlin_maxdev_deg"] = float(np.abs(res_deg).max())
        pk = int(np.argmax(np.abs(h)))
        pkv = abs(h[pk])
        pre = {}
        for lvl_db in (-60.0, -100.0, -140.0):
            thr = pkv * 10 ** (lvl_db / 20.0)
            idxs = np.nonzero(np.abs(h[:pk]) > thr)[0]
            pre[str(int(lvl_db))] = int(pk - idxs[0]) if idxs.size else 0
        r["prering_samples_out"] = pre
        r["prering_ms"] = {k: v / R * 1e3 for k, v in pre.items()}
        thr = pkv * 10 ** (-60.0 / 20.0)
        idxs = np.nonzero(np.abs(h[pk + 1:]) > thr)[0]
        r["postring_ms_60"] = float((idxs[-1] + 1) / R * 1e3) if idxs.size else 0.0
        res.append(r)
    return res


def long_segment(cell):
    return cell["nyquist_low_hz"] <= LONG_SEGMENT_NL_HZ


def tone_test_long(chain, name, S, R, f, A=0.5):
    """chain.tone_test on the LONG_SEGMENT_FACTOR x longer segment (IMG / ALI geometry, module docstring)."""
    Nseg = seg_n(R) * LONG_SEGMENT_FACTOR
    x = sine(f, A, need_in(S, R, Nseg), S)
    y = chain.run(name, x, S, R)
    p, bw, _ = spectrum(y, R, Nseg)
    Pin = A * A / 2
    fo = fold(f, R)
    tone = lvl(p, bw, fo)
    out = {"f": f, "f_out": fo, "gain_dB": 10 * math.log10(max(tone, 1e-300) / Pin), "segment_factor": LONG_SEGMENT_FACTOR}
    if R > S and 0 < (S - f) < R / 2:
        m = lvl(p, bw, S - f)
        out["mirror_Hz"] = S - f
        out["mirror_dBc"] = 10 * math.log10(max(m, 1e-300) / max(tone, 1e-300))
    lo, fl = strongest_other(p, bw, [fo])
    out["other_dBc"] = 10 * math.log10(max(lo, 1e-300) / max(tone, 1e-300))
    out["other_Hz"] = fl
    return out


def tone_series(chain, name, S, R, cell):
    out = {"pass": [], "sweep": []}
    lng = long_segment(cell)
    fa = cell["audio_edge_hz"]
    for f in cell["curve_tones_hz"]:
        t = tone_test(chain, name, S, R, f)
        if lng and R > S and f >= fa - 0.5 and "mirror_dBc" in t:
            t["mirror_dBc"] = tone_test_long(chain, name, S, R, f)["mirror_dBc"]   # the IMG cell only; gain_dB stays
            t["mirror_segment_factor"] = LONG_SEGMENT_FACTOR
        out["pass"].append(t)
    for f in cell["sweep_tones_hz"]:
        out["sweep"].append(tone_test_long(chain, name, S, R, f) if lng else tone_test(chain, name, S, R, f))
    return out


def dc_test(chain, name, S, R):
    n = need_in(S, R, 4096)
    y = chain.run(name, np.full(n, 0.5), S, R)
    c = y.size // 2
    seg = y[c - 2048:c + 2048]
    return {"dc_gain_dB": 20 * math.log10(abs(seg.mean()) / 0.5), "dc_ripple_pp": float(seg.max() - seg.min())}


def overs_test(chain, name, S, R):
    """+3 dBTP pattern: fs/4 sine at 45 deg with sample values +-0.5 (true peak 0.7071); output peak re the input
    SAMPLE peak. Informational (no verdict): the unit clips nothing."""
    if S / 4.0 > 0.9 * min(S, R) / 2.0:
        return {"na": "pattern at S/4 = %g Hz is outside the passband of the conversion" % (S / 4.0)}
    n = need_in(S, R, 4096)
    k = np.arange(n)
    x = 0.5 * math.sqrt(2.0) * np.sin(np.pi * k / 2.0 + np.pi / 4.0)
    x = np.round(x * 2 ** 30) / 2 ** 30
    y = chain.run(name, x, S, R)
    c = y.size // 2
    seg = y[c - 2048:c + 2048]
    return {"input_sample_peak": float(np.abs(x).max()),
            "out_peak_over_input_sample_peak_dB": 20 * math.log10(max(np.abs(seg).max(), 1e-30) / 0.5)}


def tone_quality(chain, name, S, R, f0, A, f_hi):
    from chain import seg_n
    Nseg = seg_n(R)
    x = sine(f0, A, need_in(S, R, Nseg), S)
    y = chain.run(name, x, S, R)
    out = {"f0": f0, "A_dBFS": 20 * math.log10(A)}
    out["f64"] = thd_n(y, R, f0, f_hi)
    for bits in (16, 24):
        out[f"q{bits}_round"] = thd_n(y, R, f0, f_hi, quant=(bits, False))
        out[f"q{bits}_tpdf"] = thd_n(y, R, f0, f_hi, quant=(bits, True))
    return out


def i2_line_test(chain, name, S, R, cell):
    """I2's tone: 0.45 x the lower rate; the strongest other line re the tone, and the noise floor it is read against"""
    f0 = cell["i2_tone_hz"]
    from chain import seg_n
    Nseg = seg_n(R)
    x = sine(f0, 0.5, need_in(S, R, Nseg), S)
    y = chain.run(name, x, S, R)
    t = thd_n(y, R, f0, cell["audio_edge_hz"])
    return {"f0": f0, "strongest_line_dBFS": t["strongest_line_dBFS"], "strongest_line_Hz": t["strongest_line_Hz"],
            "noise_dBFS": t["noise_dBFS"], "tone_dBFS": t["tone_dBFS"]}


def i2_line_ideal(S, R, cell):
    """the I2 metric (i2_line_test) read on the IDEAL output: the pair's I2 tone, exactly reduced (chain.sine), generated DIRECTLY at the target
    rate R with no resampler. It is the measurement floor of the metric -- the window's own skirt at 17.6..18.4 bins from the tone, just outside
    the +-16-bin exclusion, plus the double rounding of the sine -- below which no resampler's line can be called a miss."""
    f0 = cell["i2_tone_hz"]
    Nseg = seg_n(R)
    y = sine(f0, 0.5, 2 * Nseg + 8192, R)
    t = thd_n(y, R, f0, cell["audio_edge_hz"])
    return {"f0": f0, "strongest_line_dBFS": t["strongest_line_dBFS"], "strongest_line_Hz": t["strongest_line_Hz"],
            "noise_dBFS": t["noise_dBFS"], "tone_dBFS": t["tone_dBFS"]}


def run_pair(chain, cell, names):
    S, R = cell["src"], cell["tgt"]
    res = {"src": S, "tgt": R, "cell": cell, "contestants": {}}
    for nm in names:
        t0 = time.time()
        c = {}
        if nm == "IDEAL":
            c["i2"] = i2_line_ideal(S, R, cell)
            c["seconds"] = time.time() - t0
            res["contestants"][nm] = c
            continue
        c["tones"] = tone_series(chain, nm, S, R, cell)
        c["ir"] = ir_metrics(chain, nm, S, R, cell, IR_OFFSETS)
        c["dc"] = dc_test(chain, nm, S, R)
        c["thd_6"] = tone_quality(chain, nm, S, R, cell["thd_tone_hz"], 0.5, cell["audio_edge_hz"])
        c["tone_m90"] = tone_quality(chain, nm, S, R, cell["low_tone_hz"], 10 ** (cell["low_tone_dbfs"] / 20.0),
                                     cell["audio_edge_hz"])
        c["i2"] = i2_line_test(chain, nm, S, R, cell)
        c["overs"] = overs_test(chain, nm, S, R)
        c["seconds"] = time.time() - t0
        res["contestants"][nm] = c
        print(f"[{S}->{R}] {nm} done {c['seconds']:.1f}s", flush=True)
    return res


# ---------------------------------------------------------------- the figures of one contestant
def figs(c, cell):
    if "tones" not in c:                       # the IDEAL pseudo-contestant: the I2 line of the ideal output only
        return {"I2_LINE": c["i2"]["strongest_line_dBFS"], "I2_FLOOR": c["i2"]["noise_dBFS"]}
    S, R, nl = cell["src"], cell["tgt"], cell["nyquist_low_hz"]
    fa, fx, fc = cell["audio_edge_hz"], cell["ext_edge_hz"], cell["carriage_hz"]
    pas = c["tones"]["pass"]
    sw = c["tones"]["sweep"]
    f = {}
    g = [abs(t["gain_dB"]) for t in pas if t["f"] <= fa + 0.5]
    f["RIP"] = max(g) if g else None
    g = [abs(t["gain_dB"]) for t in pas if t["f"] <= fx + 0.5]
    f["RIPX"] = max(g) if g else None
    pts = sorted((t["f"], t["gain_dB"]) for t in pas if t["f"] >= cell["top_grid_start_hz"] - 0.5)
    f3 = None
    for (f0, g0), (f1, g1) in zip(pts, pts[1:]):
        if g0 > -3.0 >= g1:
            f3 = f0 + (f1 - f0) * (g0 + 3.0) / (g0 - g1)
            break
    if f3 is None and pts and pts[-1][1] > -3.0:
        f3 = pts[-1][0]
    f["F3"] = f3
    car = [t["gain_dB"] for t in pas if abs(t["f"] - fc) < 1]
    f["CAR"] = car[0] if car else None
    if R > S:
        ab = [t["mirror_dBc"] + t["gain_dB"] for t in pas if t["f"] >= fa - 0.5 and "mirror_dBc" in t]
        f["IMG"] = max(ab) if ab else None
        s1 = [i["stop_from_S_minus_audio_dB"] for i in c["ir"] if i.get("stop_from_S_minus_audio_dB") is not None]
        s2 = [i["stop_from_Nyq_dB"] for i in c["ir"] if i.get("stop_from_Nyq_dB") is not None]
        f["STOP"] = max(s1) if s1 else (max(s2) if s2 else None)
        f["STOPN"] = max(s2) if s2 else None
        f["ALI"] = f["ALIT"] = None
    else:
        a20 = [t["gain_dB"] for t in sw if t["f_out"] <= fa]
        at = [t["gain_dB"] for t in sw if fa < t["f_out"] <= nl]
        f["ALI"] = max(a20) if a20 else None
        f["ALIT"] = max(at) if at else None
        f["IMG"] = f["STOP"] = f["STOPN"] = None
    th = c["thd_6"]
    f["THDN64"] = th["f64"]["thdn_dBc"]
    f["THDN24"] = th["q24_tpdf"]["thdn_dBc"]
    f["THDN16"] = th["q16_tpdf"]["thdn_dBc"]
    k1 = [t["other_dBc"] for t in pas if abs(t["f"] - 1000.0) < 1]
    f["LINE"] = k1[0] if k1 else None
    f["FLOOR"] = th["f64"]["noise_dBFS"]
    m = c["tone_m90"]["f64"]
    f["LOW90"] = m["noise_dBFS"]
    f["LOW90_LEVEL_ERR"] = m["tone_dBFS"] - cell["low_tone_dbfs"]
    f["DC"] = abs(c["dc"]["dc_gain_dB"])
    f["PH"] = max(i["phase_nonlin_maxdev_deg"] for i in c["ir"])
    f["GD"] = max(i["gd_spread_us"] for i in c["ir"])
    f["GD1k"] = c["ir"][0]["gd_us_1k"]
    f["PRE60"] = c["ir"][0]["prering_ms"]["-60"]
    f["PRE100"] = c["ir"][0]["prering_ms"]["-100"]
    f["OVERS"] = c.get("overs", {}).get("out_peak_over_input_sample_peak_dB")
    f["I2_LINE"] = c["i2"]["strongest_line_dBFS"]
    f["I2_FLOOR"] = c["i2"]["noise_dBFS"]
    return f


def verdict_keys(up):
    return ["RIP", "RIPX", "F3", "CAR", "IMG" if up else "ALI", "STOP" if up else "ALIT", "THDN64", "THDN24", "LINE",
            "FLOOR", "LOW90", "DC", "PH"]


def vstring(F, nm, nl, up):
    peer = PEER_OF[nm]              # each mode against VHQ in ITS OWN domain (config.DOMAIN / PEER_OF)
    return "".join(verdict(k, F[nm].get(k), F[peer].get(k), nl) for k in verdict_keys(up))


def aggregate_pair(raw):
    """raw per-pair results -> the baseline row: figures per contestant and verdicts per mode"""
    cell = raw["cell"]
    nl, up = cell["nyquist_low_hz"], raw["tgt"] > raw["src"]
    F = {nm: figs(c, cell) for nm, c in raw["contestants"].items()}
    row = {"src": raw["src"], "tgt": raw["tgt"], "up": up, "figs": F, "verdicts": {}}
    for m in MODES:
        if m in F:
            row["verdicts"][m] = vstring(F, m, nl, up)
    return row
