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

"""Per-track measurement for the Tempered Foundation bench.

The loudness and true-peak arithmetic is a port of the Engine's
`app/src/main/java/com/voxmachinaaudio/player/audio/assay/LoudnessAccumulator.kt`,
quirks included: K-weighting re-derived per sample rate from the analog prototype,
400 ms blocks opened every 100 ms (int(fs*0.4), int(fs*0.1) frames), channel SUM,
tail blocks scored on the frames they saw when they saw at least blockFrames/2,
-70 absolute gate, -10 LU relative gate with fallback to the absolute set when it
empties, -70 returned when the absolute gate empties, no blocks -> no figure, and the
BS.1770-5 Annex 2 4x polyphase interpolator (coefficients copied from the Kotlin source,
12-sample history starting from silence). Everything else rides the same surviving
blocks. Streamed: a file is never held whole; chunks are float32 from the decoder,
float64 only per chunk.
"""
from __future__ import annotations

import math
from math import gcd

import numpy as np
from scipy import signal

ABSOLUTE_GATE_LUFS = -70.0
RELATIVE_GATE_OFFSET_LU = 10.0
MIN_LINEAR_FOR_DB = 1.0e-12

TRUE_PEAK_PHASES = np.array([
    [0.0017089843750, 0.0109863281250, -0.0196533203125, 0.0332031250000,
     -0.0594482421875, 0.1373291015625, 0.9721679687500, -0.1022949218750,
     0.0476074218750, -0.0266113281250, 0.0148925781250, -0.0083007812500],
    [-0.0291748046875, 0.0292968750000, -0.0517578125000, 0.0891113281250,
     -0.1665039062500, 0.4650878906250, 0.7797851562500, -0.2003173828125,
     0.1015625000000, -0.0582275390625, 0.0330810546875, -0.0189208984375],
    [-0.0189208984375, 0.0330810546875, -0.0582275390625, 0.1015625000000,
     -0.2003173828125, 0.7797851562500, 0.4650878906250, -0.1665039062500,
     0.0891113281250, -0.0517578125000, 0.0292968750000, -0.0291748046875],
    [-0.0083007812500, 0.0148925781250, -0.0266113281250, 0.0476074218750,
     -0.1022949218750, 0.9721679687500, 0.1373291015625, -0.0594482421875,
     0.0332031250000, -0.0196533203125, 0.0109863281250, 0.0017089843750],
])
TAPS = 12
# y_p[n] = sum_j h_p[j] x[n-j]; over a window w[k] = x[n-11+k] that is sum_k h_p[11-k] w[k].
_TP_MATRIX = TRUE_PEAK_PHASES[:, ::-1].T.copy()  # (12, 4)

CORNERS_HZ = (80, 100, 120)                     # B_t corners and the P_low first-order paths
BAND_CENTRES_HZ = tuple(1000.0 * 10 ** (n / 10) for n in range(-17, -8))  # 19.95 ... 125.9 (nominal 20..125)
BAND_NOMINAL = ("20", "25", "31p5", "40", "50", "63", "80", "100", "125")
SRC_BAND_HZ = (80.0, 160.0)                     # the synthesis source band (octave)
PUNCH_BAND_HZ = (40.0, 120.0)
PUNCH_FS_TARGET = 4000.0                        # envelope followers run on the band decimated to ~4 kHz
PUNCH_ATT_FAST, PUNCH_REL_FAST = 0.001, 0.020
PUNCH_ATT_SLOW, PUNCH_REL_SLOW = 0.020, 0.150
PUNCH_E_SLOW_FLOOR = 1e-4
PUNCH_D_MAX_DB = 20.0
PUNCH_THRESHOLD_DB = 6.0
PUNCH_REFRACTORY_S = 0.100
PUNCH_GATE_DBFS = -30.0
PUNCH_WINDOW_S = 0.030


def k_weighting_sos(fs: int) -> np.ndarray:
    """highShelfCoefficients + highPassCoefficients, verbatim arithmetic, as two SOS rows."""
    fc, gain_db, q = 1681.9744509555319, 3.999843853973347, 0.7071752369554196
    k = math.tan(math.pi * fc / fs)
    vh = 10.0 ** (gain_db / 20.0)
    vb = vh ** 0.4996667741545416
    a0 = 1.0 + k / q + k * k
    shelf = [(vh + vb * k / q + k * k) / a0, 2.0 * (k * k - vh) / a0, (vh - vb * k / q + k * k) / a0,
             1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0]
    fc, q = 38.13547087602444, 0.5003270373238773
    k = math.tan(math.pi * fc / fs)
    a0 = 1.0 + k / q + k * k
    hp = [1.0 / a0, -2.0 / a0, 1.0 / a0, 1.0, 2.0 * (k * k - 1.0) / a0, (1.0 - k / q + k * k) / a0]
    return np.array([shelf, hp])


def lufs_to_energy(l):
    return 10.0 ** ((l + 0.691) / 10.0)


def energy_to_lufs(e):
    return -0.691 + 10.0 * np.log10(np.maximum(e, 1e-15))


class _Filter:
    """An SOS cascade over (C, N) with state carried across chunks."""

    def __init__(self, sos: np.ndarray, channels: int):
        self.sos = sos
        self.zi = np.zeros((sos.shape[0], channels, 2))

    def __call__(self, x: np.ndarray) -> np.ndarray:
        y, self.zi = signal.sosfilt(self.sos, x, axis=-1, zi=self.zi)
        return y


class TrackMeter:
    """Feed (N, C) chunks in stream order; finish() returns the row figures."""

    def __init__(self, fs: int, channels: int, plant_shelf=None):
        self.fs, self.ch = int(fs), int(channels)
        fs, ch = self.fs, self.ch
        self.block = max(int(fs * 0.4), 1)
        self.hop = max(int(fs * 0.1), 1)
        self.g = gcd(self.block, self.hop)
        self.k = _Filter(k_weighting_sos(fs), ch)
        self.lp2 = [_Filter(signal.butter(2, f, fs=fs, output="sos"), ch) for f in CORNERS_HZ]
        self.lp1 = [_Filter(signal.butter(1, f, fs=fs, output="sos"), ch) for f in CORNERS_HZ]
        self.bands = [_Filter(signal.butter(3, [f * 10 ** (-1 / 20), f * 10 ** (1 / 20)], "bandpass", fs=fs,
                                            output="sos"), ch) for f in BAND_CENTRES_HZ]
        self.src = _Filter(signal.butter(3, list(SRC_BAND_HZ), "bandpass", fs=fs, output="sos"), ch)
        self.punch_bp = _Filter(signal.butter(2, list(PUNCH_BAND_HZ), "bandpass", fs=fs, output="sos"), 1)
        self.dec = max(1, int(round(fs / PUNCH_FS_TARGET)))
        self.fs_d = fs / self.dec
        self.punch_aa = _Filter(signal.butter(4, 0.4 * self.fs_d, fs=fs, output="sos"), 1) if self.dec > 1 else None
        # planted defect (control 4 only): x + (G-1)·LP1_fc(x), applied before everything
        self.plant = None
        if plant_shelf is not None:
            fc, db = plant_shelf
            self.plant = (_Filter(signal.butter(1, fc, fs=fs, output="sos"), ch), 10 ** (db / 20) - 1)
        self.n_series = 1 + len(CORNERS_HZ) + len(BAND_CENTRES_HZ) + 1 + 1  # K, LP2 x3, bands x9, src, punch band
        self.totals = np.zeros(self.n_series)
        self.checkpoints = [np.zeros((self.n_series, 1))]  # S at multiples of g, column 0 = position 0
        self.frames = 0
        self.tp_hist = np.zeros((ch, TAPS - 1))
        self.true_peak = 0.0
        self.sample_peak = 0.0
        self.p_low = np.zeros(len(CORNERS_HZ))
        self.punch_peak = 0.0
        # envelope followers and onset detection (decimated stream)
        self.ef = 0.0
        self.es = 0.0
        self.d_prev = 0.0
        self.last_onset = -10 ** 18
        self.pending = []  # [end_index_exclusive, running max]
        self.onset_values = []
        self.onset_index = []  # decimated-stream index of each onset (render.py's excerpt window)
        self.dec_index = 0  # global index of the next decimated sample
        self.c_af, self.c_rf = math.exp(-1 / (PUNCH_ATT_FAST * self.fs_d)), math.exp(-1 / (PUNCH_REL_FAST * self.fs_d))
        self.c_as, self.c_rs = math.exp(-1 / (PUNCH_ATT_SLOW * self.fs_d)), math.exp(-1 / (PUNCH_REL_SLOW * self.fs_d))

    def feed(self, chunk: np.ndarray) -> None:
        if chunk.ndim == 1:
            chunk = chunk[:, None]
        n = chunk.shape[0]
        if n == 0:
            return
        x = np.ascontiguousarray(chunk.T, dtype=np.float64)  # (C, N); float32 -> double as the Kotlin does
        if self.plant is not None:
            f, a = self.plant
            x = x + a * f(x)
        c0 = self.frames

        # true peak: sample itself and the four Annex 2 phases, history carried
        ext = np.concatenate([self.tp_hist, x], axis=1)
        win = np.lib.stride_tricks.sliding_window_view(ext, TAPS, axis=1)  # (C, N, 12)
        ph = win @ _TP_MATRIX
        sp = float(np.max(np.abs(x)))
        self.sample_peak = max(self.sample_peak, sp)
        self.true_peak = max(self.true_peak, sp, float(np.max(np.abs(ph))))
        self.tp_hist = ext[:, -(TAPS - 1):].copy()
        del win, ph, ext

        e = np.empty((self.n_series, n))
        e[0] = np.sum(self.k(x) ** 2, axis=0)
        i = 1
        for f in self.lp2:
            e[i] = np.sum(f(x) ** 2, axis=0); i += 1
        for f in self.bands:
            e[i] = np.sum(f(x) ** 2, axis=0); i += 1
        e[i] = np.sum(self.src(x) ** 2, axis=0); i += 1
        for j, f in enumerate(self.lp1):
            self.p_low[j] = max(self.p_low[j], float(np.max(np.abs(f(x)))))
        mid = np.mean(x, axis=0, keepdims=True)
        pb = self.punch_bp(mid)
        e[i] = pb[0] ** 2
        self.punch_peak = max(self.punch_peak, float(np.max(np.abs(pb))))

        cs = np.cumsum(e, axis=1) + self.totals[:, None]
        first = ((c0 // self.g) + 1) * self.g
        pos = np.arange(first, c0 + n + 1, self.g)
        if pos.size:
            self.checkpoints.append(cs[:, pos - c0 - 1])
        self.totals = cs[:, -1].copy()
        self.frames += n

        self._punch(pb, c0, n)

    def _punch(self, pb: np.ndarray, c0: int, n: int) -> None:
        if self.punch_aa is not None:
            pb = self.punch_aa(pb)
        off = (-c0) % self.dec
        xd = np.abs(pb[0, off::self.dec])
        m = xd.size
        if m == 0:
            return
        ef_out = np.empty(m)
        es_out = np.empty(m)
        ef, es = self.ef, self.es
        caf, crf, cas, crs = self.c_af, self.c_rf, self.c_as, self.c_rs
        for j, a in enumerate(xd.tolist()):
            c = caf if a > ef else crf
            ef = c * ef + (1 - c) * a
            c = cas if a > es else crs
            es = c * es + (1 - c) * a
            ef_out[j] = ef
            es_out[j] = es
        self.ef, self.es = ef, es
        d = np.clip(20 * np.log10(np.maximum(ef_out, 1e-9) / np.maximum(es_out, PUNCH_E_SLOW_FLOOR)), 0, PUNCH_D_MAX_DB)
        base = self.dec_index
        # pending windows from earlier chunks
        still = []
        for end, mx in self.pending:
            k = min(end - base, m)
            if k > 0:
                mx = max(mx, float(d[:k].max()))
            if end > base + m:
                still.append([end, mx])
            else:
                self.onset_values.append(mx)
        self.pending = still
        prev = np.concatenate([[self.d_prev], d[:-1]])
        cand = np.nonzero((d >= PUNCH_THRESHOLD_DB) & (prev < PUNCH_THRESHOLD_DB)
                          & (ef_out > 10 ** (PUNCH_GATE_DBFS / 20)))[0]
        refr = PUNCH_REFRACTORY_S * self.fs_d
        w = max(1, int(PUNCH_WINDOW_S * self.fs_d))
        for j in cand.tolist():
            gi = base + j
            if gi - self.last_onset > refr:
                self.last_onset = gi
                self.onset_index.append(gi)
                end = gi + w
                mx = float(d[j:min(j + w, m)].max())
                if end > base + m:
                    self.pending.append([end, mx])
                else:
                    self.onset_values.append(mx)
        self.d_prev = float(d[-1])
        self.dec_index = base + m

    def finish(self) -> dict:
        out = {"frames": self.frames}
        if self.frames == 0:
            out.update(lufs=None, tp_dbtp=None)
            return out
        for _, mx in self.pending:
            self.onset_values.append(mx)
        self.pending = []
        n = self.frames
        cp = np.concatenate(self.checkpoints, axis=1)  # S at 0, g, 2g, ... <= n

        def s_at(p):
            p = np.asarray(p)
            full = p // self.g
            res = cp[:, np.minimum(full, cp.shape[1] - 1)]
            at_end = p == n
            if np.any(at_end):
                res[:, at_end] = self.totals[:, None]
            return res

        starts = np.arange(0, n, self.hop)
        ends = np.minimum(starts + self.block, n)
        seen = ends - starts
        keep = seen >= self.block // 2  # full blocks always; tail blocks at >= half a block
        starts, ends, seen = starts[keep], ends[keep], seen[keep]
        sums = s_at(ends) - s_at(starts)
        ms = sums / seen
        tp = 20 * math.log10(max(self.true_peak, MIN_LINEAR_FOR_DB))
        out.update(tp_dbtp=tp, sample_peak_dbfs=20 * math.log10(max(self.sample_peak, MIN_LINEAR_FOR_DB)))
        for j, f in enumerate(CORNERS_HZ):
            out[f"p_low{f}_dbfs"] = 20 * math.log10(max(self.p_low[j], MIN_LINEAR_FOR_DB))

        valid = ms[0] > 0.0  # retireBlock adds only meanSquare > 0
        kms = ms[:, valid]
        blocks = -0.691 + 10.0 * np.log10(kms[0]) if kms.shape[1] else np.array([])
        out["n_blocks"] = int(blocks.size)
        nan_fields = self._nan_fields()
        if blocks.size == 0:
            out.update(lufs=None, n_gated=0, **nan_fields)
            return out
        abs_mask = blocks > ABSOLUTE_GATE_LUFS
        if not abs_mask.any():
            out.update(lufs=ABSOLUTE_GATE_LUFS, n_gated=0, **nan_fields)
            return out
        abs_vals = blocks[abs_mask]
        ungated_mean = float(np.mean(lufs_to_energy(abs_vals)))
        rel_thr = float(energy_to_lufs(ungated_mean)) - RELATIVE_GATE_OFFSET_LU
        rel_mask = abs_mask & (blocks > rel_thr)
        final = rel_mask if rel_mask.any() else abs_mask
        k_energy = float(np.mean(lufs_to_energy(blocks[final])))
        out["lufs"] = float(energy_to_lufs(k_energy))
        out["n_gated"] = int(final.sum())
        g = kms[:, final].mean(axis=1)  # gated mean-square of every series over the surviving blocks
        kg = g[0]
        i = 1
        for f in CORNERS_HZ:
            out[f"bt{f}_db"] = _db10(g[i] / kg); i += 1
        for name in BAND_NOMINAL:
            out[f"band{name}_db"] = _db10(g[i] / kg); i += 1
        out["src80_160_db"] = _db10(g[i] / kg); i += 1
        pg = g[i]
        out["punch_crest_db"] = 20 * math.log10(self.punch_peak / math.sqrt(pg)) if pg > 0 and self.punch_peak > 0 else float("nan")
        out["punch_onsets"] = len(self.onset_values)
        out["punch_ldr_db"] = float(np.mean(self.onset_values)) if self.onset_values else float("nan")  # no onset -> no measurement
        return out

    @staticmethod
    def _nan_fields():
        d = {f"bt{f}_db": float("nan") for f in CORNERS_HZ}
        d.update({f"band{n}_db": float("nan") for n in BAND_NOMINAL})
        d.update(src80_160_db=float("nan"), punch_crest_db=float("nan"), punch_onsets=0, punch_ldr_db=float("nan"))
        return d


def _db10(r):
    return 10 * math.log10(r) if r > 0 else float("nan")


def measure_array(x: np.ndarray, fs: int, chunk: int = 1 << 17, plant_shelf=None) -> dict:
    """Synthetic signals for the controls: (N,) or (N, C), fed through the streaming path."""
    if x.ndim == 1:
        x = x[:, None]
    m = TrackMeter(fs, x.shape[1], plant_shelf=plant_shelf)
    for s in range(0, x.shape[0], chunk):
        m.feed(x[s:s + chunk])
    return m.finish()
