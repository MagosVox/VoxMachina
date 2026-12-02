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

"""resampler_bench: ONE analysis chain for every contestant (the Engine's four modes through the production
resampler, and libsoxr VHQ through python-soxr), in 1024-frame chunks (the production call pattern; the Engine driver
chunks natively, the peer through soxr.ResampleStream). QUALITY DOMAIN (config.DOMAIN):
ALL FOUR modes are judged on the resampler's DOUBLE output (before the float32 cast) from an EXACT float64 source, against VHQ
run with float64 I/O (SOXR_FLOAT64_I) from the same exact source -- no float32 rounding anywhere before the metrics. The
float32 wire (run_f32) survives only as the goldens' basis: the production entry points, input rounded to float32.
Spectrum: one Kaiser(beta = 30) segment from the middle of the stream, power per bin p_k = 2|X_k|^2 / (N sum w^2) so a
sine's +-16-bin sum is its mean square; dBFS = 10 log10(P / 0.5) (0 dBFS = full-scale sine, mean square 0.5). A tone
is excluded +-16 bins. Bin width <= 1.5 Hz (the segment is 2^ceil(log2(R / 1.5)) samples).

THE SOVEREIGN DECIMATOR: DsdChain at the foot of this file registers the DSD -> PCM contestants (ENG, FFM,
VHQ; config.DSD_*) into the same Chain, with the same spectrum / band_mask / EXC / thd_n analysis, from a 1-bit stream instead of a PCM one."""
import math
import os
import subprocess
import uuid

import numpy as np
import soxr
from scipy.signal.windows import kaiser

from config import MODES, PEER

EXC = 16
CHUNK = 1024


def f32(x):
    return np.asarray(x, dtype=np.float64).astype(np.float32).astype(np.float64)


class Chain:
    def __init__(self, paths, driver="rs_probe"):
        self.paths = paths
        self.driver = paths.driver(driver)
        os.makedirs(paths.tmp_dir, exist_ok=True)

    def run_engine(self, mode, x, src, tgt, double=True, stage=None):
        """double=True: the DOUBLE domain (float64 input unrounded, the resampler's float64 output before the cast; the cascade is created
        with doubleFace = true); double=False: the float32 wire (input rounded to float32 at the call, float32 output). stage=k: only
        stage k of the pair's plan is driven (rs_probe `stage K`, the cascade's stage-isolation test binding)."""
        tag = uuid.uuid4().hex[:10]
        ip, op = os.path.join(self.paths.tmp_dir, tag + ".in"), os.path.join(self.paths.tmp_dir, tag + ".out")
        np.asarray(x, dtype=np.float64).tofile(ip)
        try:
            extra = (["f64"] if double and stage is None else []) + (["stage", str(stage)] if stage is not None else [])
            r = subprocess.run([self.driver, str(mode), str(src), str(tgt), ip, op] + extra, capture_output=True, text=True)
            if r.returncode != 0:
                raise RuntimeError(f"{self.driver} rc={r.returncode} {r.stderr}")
            return np.fromfile(op, dtype=np.float64)
        finally:
            for p in (ip, op):
                if os.path.exists(p):
                    os.remove(p)

    def stage_taps(self, mode, src, tgt, k, twin=False):
        """STAGE ISOLATION (rs_probe `stage K [twin]`, the cascade's designTaps test binding): stage k's as-built taps in time order at the stage's
        high rate, and the stage's record {kind, p, q, rateIn, rateOut, of}. twin: the linear-phase prototype a minimum-phase stage derives from."""
        tag = uuid.uuid4().hex[:10]
        ip, op = os.path.join(self.paths.tmp_dir, tag + ".in"), os.path.join(self.paths.tmp_dir, tag + ".out")
        open(ip, "wb").close()
        try:
            r = subprocess.run([self.driver, str(mode), str(src), str(tgt), ip, op, "stage", str(k)] + (["twin"] if twin else []),
                               capture_output=True, text=True)
            if r.returncode != 0:
                raise RuntimeError(f"{self.driver} stage rc={r.returncode} {r.stderr}")
            rec = dict(kv.split("=") for kv in r.stdout.split())
            for key in ("stage", "of", "p", "q", "rateIn", "rateOut", "taps", "twin"):
                rec[key] = int(rec[key])
            return np.fromfile(op, dtype=np.float64), rec
        finally:
            for p in (ip, op):
                if os.path.exists(p):
                    os.remove(p)

    @staticmethod
    def run_peer(x, src, tgt, quality="VHQ", dtype="float32"):
        """libsoxr through python-soxr's stream API, 1024-frame chunks, flushed at EOS. dtype float32: SOXR_FLOAT32_I both
        ways, the input rounded to float32 like the Engine's decoded source. dtype float64: SOXR_FLOAT64_I both ways, the
        input fed EXACT (soxr_ext.cpp CSoxr: soxr_io_spec(ntype, ntype), ntype = to_i_dtype<T>), float64 output."""
        npdt = np.float32 if dtype == "float32" else np.float64
        xs = np.ascontiguousarray(x, dtype=npdt)
        st = soxr.ResampleStream(src, tgt, 1, dtype=dtype, quality=quality)
        parts = []
        n = xs.size
        for pos in range(0, n, CHUNK):
            last = pos + CHUNK >= n
            parts.append(st.resample_chunk(xs[pos:pos + CHUNK], last=last))
        return np.concatenate(parts).astype(np.float64)

    def run(self, name, x, src, tgt):
        """one contestant in the DOUBLE domain: E0..E3 through the double face, VHQ in float64, both from the exact double source"""
        if name in MODES:
            return self.run_engine(int(name[1]), x, src, tgt, double=True)
        if name == PEER:
            return self.run_peer(x, src, tgt, "VHQ", "float64")
        raise KeyError(name)

    def run_f32(self, mode, x, src, tgt):
        """a mode on the float32 wire (the goldens' basis: the production entry points)"""
        return self.run_engine(int(mode[1]), f32(x), src, tgt, double=False)


def seg_n(R):
    """analysis segment: 2^ceil(log2(R / 1.5)) bins -> bin <= 1.5 Hz"""
    return 1 << int(math.ceil(math.log2(R / 1.5)))


def sine(f, A, n, S, phase=0.0):
    """A sine of frequency f (Hz) at rate S with an EXACTLY reduced phase (sin(2 pi f k / S) with the argument reaching
    1e4..2e5 rad carries an argument ulp of 1.8e-12..2.9e-11, a structured phase-noise error at -226..-244 dBFS that both contestants pass and
    the cells read as the Engine's line). The frequency is taken in integer milli-hertz F (every tone of pairs.cell is rounded to 0.001 Hz; the
    8f-integer tones, 0.125 Hz steps, are exact in it): the phase is ((k * F) mod (1000 * S)) / (1000 * S), computed in integers, a number in
    [0, 1) whose double rounding is the ulp of a small argument, then A * sin(2 pi * phase). The C++ mirror: phase = double((k * F) % (1000 * S))
    / double(1000 * S), F = llround(f * 1000), k a 64-bit integer; value = A * sin(2 * pi * phase)."""
    F = int(round(f * 1000.0))
    k = np.arange(n, dtype=np.int64)
    ph = ((k * F) % (1000 * int(S))).astype(np.float64) / float(1000 * int(S))
    return A * np.sin(2.0 * np.pi * ph + phase)


def need_in(S, R, nseg, extra=4096):
    """input length giving >= 2 * nseg + margin output samples"""
    return int(math.ceil((2 * nseg + extra) * S / R)) + 2048


def spectrum(y, R, N=None):
    N = N or seg_n(R)
    assert y.size >= N + 64, (y.size, N)
    c = y.size // 2
    seg = y[c - N // 2:c + N // 2]
    w = kaiser(N, 30.0)
    s2 = float(np.sum(w * w))
    X = np.fft.rfft(w * seg)
    p = 2.0 * (X.real ** 2 + X.imag ** 2) / (N * s2)
    p[0] *= 0.5
    return p, R / N, seg


def lvl(p, bw, f):
    k = int(round(f / bw))
    return float(np.sum(p[max(k - EXC, 0):k + EXC + 1]))


def db(P, ref=0.5):
    return 10.0 * math.log10(max(P, 1e-300) / ref)


def fold(f, R):
    """frequency at which a real tone f lands in a stream sampled at R"""
    return abs(f - R * round(f / R))


def strongest_other(p, bw, f_excl_list):
    q = p.copy()
    for f in f_excl_list:
        k = int(round(f / bw))
        q[max(k - EXC, 0):k + EXC + 1] = 0
    q[:int(math.ceil(20.0 / bw))] = 0     # ignore the DC region
    l3 = q[:-2] + q[1:-1] + q[2:]
    kk = int(np.argmax(l3)) + 1
    return float(l3[kk - 1]), kk * bw


def tone_test(chain, name, S, R, f, A=0.5):
    """one tone through the contestant: gain at the folded frequency (dB re input), mirror image S - f (dBc re the
    OUTPUT tone, upward conversions), strongest other line"""
    Nseg = seg_n(R)
    x = sine(f, A, need_in(S, R, Nseg), S)
    y = chain.run(name, x, S, R)
    p, bw, _ = spectrum(y, R, Nseg)
    Pin = A * A / 2
    fo = fold(f, R)
    tone = lvl(p, bw, fo)
    out = {"f": f, "f_out": fo, "gain_dB": 10 * math.log10(max(tone, 1e-300) / Pin)}
    if R > S and 0 < (S - f) < R / 2:
        m = lvl(p, bw, S - f)
        out["mirror_Hz"] = S - f
        out["mirror_dBc"] = 10 * math.log10(max(m, 1e-300) / max(tone, 1e-300))
    lo, fl = strongest_other(p, bw, [fo])
    out["other_dBc"] = 10 * math.log10(max(lo, 1e-300) / max(tone, 1e-300))
    out["other_Hz"] = fl
    return out


def band_mask(p, bw, f1, f2):
    a, b = int(math.ceil(f1 / bw)), min(int(f2 / bw), p.size - 1)
    m = np.zeros(p.size, dtype=bool)
    m[a:b + 1] = True
    return m


def thd_n(y, R, f0, f_hi, quant=None, rng_seed=1):
    """THD+N and noise floor of a tone over the band 20 Hz .. f_hi (the pair's audio edge). quant = None | (bits, dither)"""
    Nseg = seg_n(R)
    if quant is not None:
        bits, dither = quant
        sc = float(2 ** (bits - 1) - 1)
        rng = np.random.default_rng(rng_seed)
        v = y * sc
        if dither:
            v = v + (rng.random(y.size) - rng.random(y.size))
        y = np.clip(np.floor(v + 0.5), -sc - 1, sc) / sc
    p, bw, _ = spectrum(y, R, Nseg)
    band = band_mask(p, bw, 20.0, f_hi)
    excl = np.zeros(p.size, dtype=bool)
    k0 = int(round(f0 / bw))
    excl[max(k0 - EXC, 0):k0 + EXC + 1] = True
    tone = float(np.sum(p[excl]))
    thdn = float(np.sum(p[band & ~excl]))
    ex2 = excl.copy()
    harm = []
    for h in range(2, 11):
        fh = h * f0
        if fh >= R / 2 - 100:
            break
        kh = int(round(fh / bw))
        ex2[max(kh - EXC, 0):kh + EXC + 1] = True
        if fh <= f_hi:
            harm.append(float(np.sum(p[max(kh - EXC, 0):kh + EXC + 1])))
    noise = float(np.sum(p[band & ~ex2]))
    q = p.copy()
    q[~(band & ~excl)] = 0
    l3 = q[:-2] + q[1:-1] + q[2:]
    kk = int(np.argmax(l3)) + 1
    return {"tone_dBFS": db(tone), "thdn_dBc": 10 * math.log10(max(thdn, 1e-300) / tone), "thdn_dBFS": db(thdn),
            "noise_dBFS": db(noise), "thd_dBc": 10 * math.log10(max(sum(harm), 1e-300) / tone) if harm else None,
            "strongest_line_dBFS": db(float(l3[kk - 1])), "strongest_line_Hz": kk * bw}


def impulse_response(chain, name, S, R, off=0, A=0.5, n_in=None):
    """an impulse of amplitude A at frame n_in / 2 + off; returns h (output rate, scaled by 1 / A) and the nominal
    output position of the impulse"""
    n_in = n_in or max(1 << 17, int(S) * 3)
    p0 = n_in // 2 + off
    x = np.zeros(n_in)
    x[p0] = A
    y = chain.run(name, x, S, R) / A
    return y, p0 * R / S


CROP_MARGIN = 64        # samples kept either side of the response's support (the PH crop-and-rebase)
CROP_THETA = 1e-15      # the support: |h| > CROP_THETA max|h| (strict_reader.IR_TAIL_THETA)


def crop_support(h, pos_nom):
    """(h cropped to [first - CROP_MARGIN, last + CROP_MARGIN] of its support, pos_nom relative to the crop start). The PH reader multiplies H by exp(2 pi j f pos / R): at a large pos
    that phasor's own rounding grows with the window (zeroing outside the support does not cure it); a crop keeps pos small and the reading independent of the window. A response without
    support is returned whole."""
    a = np.abs(h)
    pk = float(a.max()) if a.size else 0.0
    if not pk > 0.0:
        return h, pos_nom
    idx = np.nonzero(a > CROP_THETA * pk)[0]
    c0 = max(int(idx[0]) - CROP_MARGIN, 0)
    c1 = min(int(idx[-1]) + CROP_MARGIN + 1, h.size)
    return h[c0:c1], pos_nom - c0


def analyse_h(h, R, pos_nom):
    """magnitude / phase analysis of an impulse response (the response is cropped to its support and the position rebased: crop_support)"""
    pk = int(np.argmax(np.abs(h)))
    delay = float(pk - pos_nom)
    h, pos_c = crop_support(h, pos_nom)
    nfft = 1 << 21
    while nfft < 4 * h.size:
        nfft <<= 1
    H = np.fft.rfft(h, nfft)
    f = np.fft.rfftfreq(nfft, 1.0 / R)
    mag = 20 * np.log10(np.maximum(np.abs(H), 1e-30))
    out = {"dc_dB": float(mag[0])}
    out["peak_idx"] = pk
    out["delay_out_samples"] = delay
    ph = np.unwrap(np.angle(H * np.exp(2j * np.pi * f * pos_c / R)))
    om = 2 * np.pi * f
    tau = -np.gradient(ph, om)
    out["f"] = f
    out["mag"] = mag
    out["tau"] = tau
    out["ph"] = ph
    return out


def stage_response(taps, rec, nl, ref_taps=None):
    """a stage ALONE (every stage passes its per-stage figure before the path-level floor is read). The stage's taps run at its high rate
    Rh = rateIn * p (a halfband up: 2 * rateIn); H is normalised to its DC gain (the taps sum to p, or 2). Figures, dB:
      pass_ripple_db  max |H| deviation over [0, 0.9 nl]      stop_db  max |H| over [min(rateIn, rateOut) - nl, Rh / 2] (images / alias of the stage)
    and, with ref_taps (the linear twin of a minimum-phase stage), mag_dev_db: max | |H| - |Href| | over the band [0, 0.9 nl] and the stop band."""
    kind = rec["kind"]
    rate_hi = float(rec["rateIn"]) if kind in ("halfband_down", "dft_lowpass") else float(rec["rateIn"]) * (2 if kind == "halfband_up" else rec["p"])
    nfft = 1 << int(math.ceil(math.log2(max(len(taps) * 8, 1 << 16))))

    def mag(t):
        H = np.abs(np.fft.rfft(t, nfft))
        return H / max(abs(float(np.sum(t))), 1e-300)
    f = np.fft.rfftfreq(nfft, 1.0 / rate_hi)
    H = mag(taps)
    db_ = lambda x: 20.0 * np.log10(np.maximum(x, 1e-13))      # clamped at -260 dB: below that is rounding, not a response
    pas = f <= 0.9 * nl
    edge = max((rec["rateOut"] if rec["rateOut"] < rec["rateIn"] else rec["rateIn"]) - nl, nl)
    stop = (f >= edge) & (f <= rate_hi / 2.0)
    out = {"kind": rec["kind"], "rate_hi": rate_hi, "taps": int(len(taps)), "stop_edge_hz": edge, "pass_ripple_db": float(np.max(np.abs(db_(H[pas])))),
           "stop_db": float(np.max(db_(H[stop]))) if stop.any() else None}
    if ref_taps is not None:
        R = mag(ref_taps)
        sel = pas | stop
        out["mag_dev_db"] = float(np.max(np.abs(db_(H[sel]) - db_(R[sel]))))
    return out


def bits_pm1(raw):
    """1-bit bytes (MSB first) -> the +-1 float64 stream"""
    return np.unpackbits(np.frombuffer(raw, dtype=np.uint8)).astype(np.float64) * 2.0 - 1.0


class DsdChain(Chain):
    """The DSD -> PCM contestants through ONE chain: `run(name, raw, fs, fo)` takes the 1-bit bytes of a stream at bit rate fs and returns the PCM at fo.
    ENG = the production MultiStageDsdDecimator through dsd_probe (the DOUBLE face: processDouble, the loop the shipping float32 face casts); FFM = FFmpeg's dsd2pcm /8 through dsd_probe, then libsoxr VHQ (float64) above ratio 8;
    VHQ = libsoxr VHQ (float64, python-soxr one-shot: the same filter as ResampleStream) decimating the +-1 stream directly; IDEAL is not run
    (dsd_metrics reads the stream's own spectrum). `impulse(name, fs, fo)` is the unit's equivalent INPUT-RATE impulse response."""

    def __init__(self, paths, driver="dsd_probe"):
        super().__init__(paths, driver)

    def _drv(self, *args):
        r = subprocess.run([self.driver, *map(str, args)], capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError(f"{self.driver} {' '.join(map(str, args))} rc={r.returncode} {r.stderr}")
        return r.stdout

    def _tmp(self, ext):
        return os.path.join(self.paths.tmp_dir, uuid.uuid4().hex[:12] + ext)

    def modulate(self, src, fs, f, A, n_src, out_path):
        """a tone through the PRODUCTION DSD modulator -> 1-bit bytes at fs (the vector source)"""
        self._drv("mod", src, fs, f, A, n_src, out_path)

    def _driver_run(self, unit, raw, ratio, fo=None):
        i, o = self._tmp(".dsd"), self._tmp(".f64")
        try:
            with open(i, "wb") as fh:
                fh.write(raw)
            self._drv(unit.lower(), *( [ratio, "--out-hz", fo] if unit == "ENG" else [] ), i, o)
            return np.fromfile(o)
        finally:
            for q in (i, o):
                if os.path.exists(q):
                    os.remove(q)

    @staticmethod
    def vhq(x, fi, fo):
        return soxr.resample(x, fi, fo, quality="VHQ")

    def run(self, name, raw, fs, fo):
        ratio = fs // fo
        if name == "ENG":
            return self._driver_run("ENG", raw, ratio, fo)
        if name == "FFM":
            y = self._driver_run("FFM", raw, ratio)
            return y if ratio == 8 else self.vhq(y, fs // 8, fo)
        if name == "VHQ":
            return self.vhq(bits_pm1(raw), fs, fo)
        raise KeyError(name)

    def impulse(self, name, fs, fo):
        """the equivalent input-rate impulse response (one tap per input bit, a constant offset): bit flips against a 0x55 background for
        ENG (and FFM at ratio 8), float impulses per input phase through libsoxr for VHQ (and the FFM -> VHQ chain above ratio 8)"""
        R = fs // fo
        if name == "ENG" or (name == "FFM" and R == 8):
            o = self._tmp(".f64")
            try:
                self._drv("imp", name.lower(), R, o, *(["--out-hz", fo] if name == "ENG" else []))
                return np.fromfile(o)
            finally:
                if os.path.exists(o):
                    os.remove(o)
        L = max(1 << 16, 6000 * R)
        c = (L // 2) // R * R
        hf = None
        if name == "FFM":                # FFmpeg's as-built /8 stage (bit flips), then VHQ /(R/8) in float64
            o = self._tmp(".f64")
            try:
                self._drv("imp", "ffm", 8, o)
                hf = np.fromfile(o)
            finally:
                if os.path.exists(o):
                    os.remove(o)
            nz = np.nonzero(hf)[0]
            hf = hf[nz.min():nz.max() + 1]
        acc = {}
        for p in range(R):
            q = c + p
            if name == "VHQ":
                x = np.zeros(L)
                x[q] = 1.0
                y = self.vhq(x, fs, fo)
            else:                        # the /8 stage of an impulse at q: s[m] = hf[8 m - q] (np.convolve(x, hf)[::8], without the O(L * taps) pass)
                s8 = np.zeros(L // 8)
                m = np.arange(-(-q // 8), min(L // 8, (q + hf.size - 1) // 8 + 1))
                s8[m] = hf[8 * m - q]
                y = self.vhq(s8, fs // 8, fo)
            for k in np.nonzero(np.abs(y) > 0)[0]:
                acc[k * R - (c + p)] = y[k]
        ts = np.array(sorted(acc))
        h = np.zeros(ts.max() - ts.min() + 1)
        h[ts - ts.min()] = [acc[t] for t in ts]
        return h
