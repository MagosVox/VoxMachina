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

"""The PEERS of the parametric EQ: float64 second-order-section cascades run on the SAME
inputs as the unit. Three peers, each a black box (no peer source is read; nothing of a peer is copied):

    scipy       scipy.signal.sosfilt (pinned in tools/resampler_bench/requirements.txt), on the unit's OWN double coefficients
    ffmpeg      FFmpeg's `biquad` filter, precision=f64, direct form I (its default transform), on the unit's OWN coefficients
    camilladsp  CamillaDSP's Biquad Free (64-bit build), on the unit's OWN coefficients
    ffmpeg-design      FFmpeg's OWN design of each band (equalizer / lowshelf / highshelf / highpass / lowpass, width_type q, precision=f64)
    camilladsp-design  CamillaDSP's OWN design of each band (Biquad Peaking / Lowshelf / Highshelf / Highpass / Lowpass, by q)

The PEERS of the convolver and the graphic EQ's FIR, float64 FFT convolution of the SAME taps and inputs:
    oaconvolve      scipy.signal.oaconvolve (overlap-add FFT convolution, float64)
    ffmpeg-afir     FFmpeg's `afir` filter with precision=double and the IR left RAW (irnorm=-1, irgain=1; dry, wet and length at their defaults, which return the convolution alone)
    camilladsp-conv CamillaDSP's `Conv` filter, Raw IR in F64_LE, its 64-bit build

On the unit's coefficients a peer measures the recursion's arithmetic alone (the coefficient design is held equal). The -design peers take each
band's frequency, gain and Q (the cell's float32 values widened to double, printed %.17g, exactly) and the cell's sample rate, and design the filter themselves: they
measure design plus arithmetic, against the same double-double designed reference. ffmpeg and camilladsp are named peers held on the bench;
their executables live outside the repository, at the paths given on the command line.

Invoked by equal_depth_tests.cpp (EqualDepthPeer.*) through the Decimator precedent (RunShell / Py()):
    python -I equal_depth_peer.py <dir> <cells> <inputs> <realizations> [scipy | <peer> <executable>]
Files in <dir> (little-endian float64, no header, except spec_<c>.txt):
    coef_<c>.bin      [pre_gain, band_count, then band_count x (b0, b1, b2, a1, a2)]
    spec_<c>.txt      line 1: the sample rate; then one line per band: type ordinal (eq_processor.h: 0 peak, 1 low shelf, 2 high shelf,
                      3 high-pass, 4 low-pass), frequency Hz, gain dB, Q (read by the -design peers only)
    in_<c>_<i>.bin    <realizations> consecutive interleaved-stereo inputs (frames x 2 each), widened from float32
Writes out_<c>_<i>.bin (same layout, float64): per realization, the pre-gain multiply (in float64, here), then the peer's cascade from zero
initial state over the frame axis. The external peers take the realizations of one (cell, input) as parallel channels (realization r,
channel ch -> channel 2 r + ch): camilladsp all 16 in one invocation, ffmpeg 8 per invocation (FFMPEG_BATCH). Every realization starts from
zero state and none leaks into another.
"""
import os
import subprocess
import sys

import numpy as np


def read_cell(d, c):
    co = np.fromfile("%s/coef_%d.bin" % (d, c), dtype="<f8")
    gain, nb = co[0], int(co[1])
    return gain, co[2:2 + 5 * nb].reshape(nb, 5)


def read_spec(d, c):
    with open("%s/spec_%d.txt" % (d, c)) as fh:
        rows = [ln.split() for ln in fh.read().splitlines() if ln.strip()]
    return int(rows[0][0]), [(int(t), float(f), float(g), float(q)) for t, f, g, q in rows[1:]]


def peer_scipy(x, bands, work):
    from scipy.signal import sosfilt
    sos = np.zeros((len(bands), 6), dtype=np.float64)
    sos[:, 0:3] = bands[:, 0:3]
    sos[:, 3] = 1.0
    sos[:, 4:6] = bands[:, 3:5]
    return sosfilt(sos, x, axis=1)


def to_channels(x):
    """(realizations, frames, 2) -> (frames, 2 x realizations), channel 2 r + ch."""
    r, f, _ = x.shape
    return np.ascontiguousarray(x.transpose(1, 0, 2).reshape(f, 2 * r), dtype="<f8")


def from_channels(y, r):
    f = y.shape[0]
    return y.reshape(f, r, 2).transpose(1, 0, 2)


def run_raw(cmd, inp, out, n_ch, frames, cwd):
    p = subprocess.run(cmd, cwd=cwd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    if p.returncode != 0:
        raise RuntimeError("peer exit %d: %s\n%s" % (p.returncode, " ".join(cmd), p.stdout[-2000:]))
    y = np.fromfile(out, dtype="<f8")
    if y.size < frames * n_ch:
        raise RuntimeError("peer wrote %d samples, expected %d: %s" % (y.size, frames * n_ch, " ".join(cmd)))
    return y[:frames * n_ch].reshape(frames, n_ch)  # a file sink may pad its last chunk; the first frames x channels are the output


FFMPEG_BATCH = 8  # realizations per invocation = 16 channels. Measured on 9.0.2: at 9 and at 32 channels (no default layout) the
                  # biquad filters NO channel and passes the input through; at 1-8 and 16 it filters every channel. The pass-through guard in
                  # main() fails any such run loudly.


FFMPEG_DESIGN = {0: "equalizer=f=%.17g:t=q:w=%.17g:g=%.17g", 1: "lowshelf=f=%.17g:t=q:w=%.17g:g=%.17g", 2: "highshelf=f=%.17g:t=q:w=%.17g:g=%.17g",
                 3: "highpass=f=%.17g:p=2:t=q:w=%.17g", 4: "lowpass=f=%.17g:p=2:t=q:w=%.17g"}


def ffmpeg_stages(bands, design):
    if design is None:
        return ["biquad=b0=%.17g:b1=%.17g:b2=%.17g:a0=1:a1=%.17g:a2=%.17g:precision=f64" % tuple(b) for b in bands]
    return [(FFMPEG_DESIGN[t] % ((f, q, g) if t <= 2 else (f, q))) + ":precision=f64" for t, f, g, q in design[1]]


def peer_ffmpeg(exe, x, bands, work, design=None):
    r, f, _ = x.shape
    fs = design[0] if design else 48000  # the coefficient path is rate-free; the design path designs at the cell's rate
    chain = ["aformat=sample_fmts=dbl"] + ffmpeg_stages(bands, design)
    inp, out = os.path.join(work, "ff_in.raw"), os.path.join(work, "ff_out.raw")
    parts = []
    for s in range(0, r, FFMPEG_BATCH):
        xs = x[s:s + FFMPEG_BATCH]
        n_ch = 2 * xs.shape[0]
        to_channels(xs).tofile(inp)
        cmd = [exe, "-nostdin", "-hide_banner", "-loglevel", "error", "-y", "-f", "f64le", "-ar", str(fs), "-ac", str(n_ch), "-i", inp,
               "-af", ",".join(chain), "-f", "f64le", "-c:a", "pcm_f64le", "-ac", str(n_ch), out]
        parts.append(from_channels(run_raw(cmd, inp, out, n_ch, f, work), xs.shape[0]))
    return np.concatenate(parts, axis=0)


CAMILLA_DESIGN = {0: "Peaking", 1: "Lowshelf", 2: "Highshelf", 3: "Highpass", 4: "Lowpass"}


def camilla_filters(bands, design):
    lines = []
    stages = list(bands) if design is None else design[1]
    for k, b in enumerate(stages):
        lines += ["  b%d:" % k, "    type: Biquad", "    parameters:"]
        if design is None:
            lines += ["      type: Free", "      b0: %.17g" % b[0], "      b1: %.17g" % b[1], "      b2: %.17g" % b[2], "      a1: %.17g" % b[3],
                      "      a2: %.17g" % b[4]]
        else:
            t, f, g, q = b
            lines += ["      type: %s" % CAMILLA_DESIGN[t], "      freq: %.17g" % f, "      q: %.17g" % q] + (["      gain: %.17g" % g] if t <= 2 else [])
    return lines, len(stages)


def peer_camilladsp(exe, x, bands, work, design=None):
    r, f, _ = x.shape
    n_ch = 2 * r
    fs = design[0] if design else 48000
    inp, out, cfg = (os.path.join(work, n) for n in ("cd_in.raw", "cd_out.raw", "cd.yml"))
    to_channels(x).tofile(inp)
    lines = ["devices:", "  samplerate: %d" % fs, "  chunksize: 1024",
             "  capture:", "    type: RawFile", "    channels: %d" % n_ch, "    filename: '%s'" % inp, "    format: F64_LE",
             "  playback:", "    type: File", "    channels: %d" % n_ch, "    filename: '%s'" % out, "    format: F64_LE",
             "filters:"]
    flines, n_st = camilla_filters(bands, design)
    lines += flines
    lines += ["pipeline:", "  - type: Filter", "    channels: [%s]" % ", ".join(str(i) for i in range(n_ch)),
              "    names: [%s]" % ", ".join("b%d" % k for k in range(n_st))]
    with open(cfg, "w", newline="\n") as fh:
        fh.write("\n".join(lines) + "\n")
    return from_channels(run_raw([exe, "-l", "error", cfg], inp, out, n_ch, f, work), r)


# ---- the convolver peers ----------------------------------------------------------------------------------------------------------------
CONV_PEERS = ("oaconvolve", "ffmpeg-afir", "camilladsp-conv")


def read_conv_cell(d, c):
    """conv_<c>.bin (little-endian float64): [ir_channels, taps, delay, gain, sample_rate, then ir_channels x taps de-interleaved IR]."""
    a = np.fromfile("%s/conv_%d.bin" % (d, c), dtype="<f8")
    irch, taps, delay, gain, fs = int(a[0]), int(a[1]), int(a[2]), float(a[3]), int(a[4])
    return delay, gain, fs, a[5:5 + irch * taps].reshape(irch, taps)


def ir_for(ir, ch):
    return ir[ch if ir.shape[0] == 2 else 0]


def peer_oaconvolve(exe, x, ir, fs, work):
    from scipy.signal import oaconvolve
    r, f, _ = x.shape
    y = np.empty((r, f, 2), dtype=np.float64)
    for ch in range(2):
        y[:, :, ch] = oaconvolve(x[:, :, ch], ir_for(ir, ch)[None, :], mode="full", axes=1)[:, :f]
    return y


def peer_ffmpeg_afir(exe, x, ir, fs, work):
    r, f, _ = x.shape
    taps = ir.shape[1]
    inp, irf, out = (os.path.join(work, n) for n in ("af_in.raw", "af_ir.raw", "af_out.raw"))
    graph = "[0:a][1:a]afir=irnorm=-1:irgain=1:irfmt=input:precision=double:maxir=60:length=1[o]"
    parts = []
    for s in range(0, r, FFMPEG_BATCH):
        xs = x[s:s + FFMPEG_BATCH]
        n_ch = 2 * xs.shape[0]
        to_channels(xs).tofile(inp)
        tiled = np.empty((taps, n_ch), dtype="<f8")
        for k in range(n_ch):
            tiled[:, k] = ir_for(ir, k % 2)
        tiled.tofile(irf)
        cmd = [exe, "-nostdin", "-hide_banner", "-loglevel", "error", "-y",
               "-f", "f64le", "-ar", str(fs), "-ac", str(n_ch), "-i", inp,
               "-f", "f64le", "-ar", str(fs), "-ac", str(n_ch), "-i", irf,
               "-filter_complex", graph, "-map", "[o]", "-f", "f64le", "-c:a", "pcm_f64le", "-ac", str(n_ch), out]
        parts.append(from_channels(run_raw(cmd, inp, out, n_ch, f, work), xs.shape[0]))
    return np.concatenate(parts, axis=0)


def peer_camilladsp_conv(exe, x, ir, fs, work):
    r, f, _ = x.shape
    n_ch = 2 * r
    inp, out, cfg = (os.path.join(work, n) for n in ("cd_in.raw", "cd_out.raw", "cd.yml"))
    to_channels(x).tofile(inp)
    lines = ["devices:", "  samplerate: %d" % fs, "  chunksize: 1024",
             "  capture:", "    type: RawFile", "    channels: %d" % n_ch, "    filename: '%s'" % inp, "    format: F64_LE",
             "  playback:", "    type: File", "    channels: %d" % n_ch, "    filename: '%s'" % out, "    format: F64_LE",
             "filters:"]
    names = []
    for k in range(2 if ir.shape[0] == 2 else 1):
        irf = os.path.join(work, "cd_ir%d.raw" % k)
        np.ascontiguousarray(ir[k], dtype="<f8").tofile(irf)
        lines += ["  c%d:" % k, "    type: Conv", "    parameters:", "      type: Raw", "      filename: '%s'" % irf, "      format: F64_LE"]
        names.append("c%d" % k)
    lines.append("pipeline:")
    for ch in range(2):
        chans = [2 * k + ch for k in range(r)]
        lines += ["  - type: Filter", "    channels: [%s]" % ", ".join(str(i) for i in chans), "    names: [%s]" % names[ch if len(names) == 2 else 0]]
    with open(cfg, "w", newline="\n") as fh:
        fh.write("\n".join(lines) + "\n")
    return from_channels(run_raw([exe, "-l", "error", cfg], inp, out, n_ch, f, work), r)


def main_conv(d, n_cells, n_inputs, n_real, peer, exe):
    tool = {"oaconvolve": peer_oaconvolve, "ffmpeg-afir": peer_ffmpeg_afir, "camilladsp-conv": peer_camilladsp_conv}[peer]
    work = os.path.abspath(d)
    for c in range(n_cells):
        delay, gain, fs, ir = read_conv_cell(d, c)
        for i in range(n_inputs):
            x = np.fromfile("%s/in_%d_%d.bin" % (d, c, i), dtype="<f8").reshape(n_real, -1, 2) * gain  # the unit's pre-gain, in float64, first
            f = x.shape[1]
            y = tool(exe, x, ir, fs, work)
            if tool is not peer_oaconvolve:  # a peer that is not the double convolution of the RAW taps (float precision, a normalised IR, a misaligned output) is a broken reading
                ref = peer_oaconvolve(None, x, ir, fs, work)
                rel = np.sqrt(np.mean((y - ref) ** 2)) / max(np.sqrt(np.mean(ref ** 2)), 1e-300)
                if not rel < 1e-9:
                    sys.exit("PEER %s disagrees with the float64 convolution of the raw taps (cell %d, input %d): relative RMS %.3g" % (peer, c, i, rel))
            z = np.zeros_like(y)
            z[:, delay:, :] = y[:, :f - delay, :]  # the graphic cells' one-block latency
            np.ascontiguousarray(z, dtype="<f8").tofile("%s/out_%d_%d.bin" % (d, c, i))
    print("PEER %s" % version(peer, exe))


def version(peer, exe):
    if peer in ("scipy", "oaconvolve"):
        import scipy
        return "scipy=%s numpy=%s" % (scipy.__version__, np.__version__)
    flag = "-version" if peer.startswith("ffmpeg") else "--version"
    first = subprocess.run([exe, flag], stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True).stdout.splitlines()
    return "%s=%s numpy=%s" % (peer, first[0].strip() if first else "?", np.__version__)


def main():
    d, n_cells, n_inputs, n_real = sys.argv[1], int(sys.argv[2]), int(sys.argv[3]), int(sys.argv[4])
    peer = sys.argv[5] if len(sys.argv) > 5 else "scipy"
    exe = sys.argv[6] if len(sys.argv) > 6 else None
    peers = ("scipy", "ffmpeg", "camilladsp", "ffmpeg-design", "camilladsp-design") + CONV_PEERS
    if peer not in peers or (peer not in ("scipy", "oaconvolve") and not exe):
        sys.exit("usage: equal_depth_peer.py <dir> <cells> <inputs> <realizations> [scipy | oaconvolve | <%s> <executable>]" % " | ".join(peers[1:]))
    if peer in CONV_PEERS:
        return main_conv(d, n_cells, n_inputs, n_real, peer, exe)
    tool = {"ffmpeg": peer_ffmpeg, "camilladsp": peer_camilladsp}.get(peer.replace("-design", ""))
    for c in range(n_cells):
        gain, bands = read_cell(d, c)
        design = read_spec(d, c) if peer.endswith("-design") else None
        for i in range(n_inputs):
            x = np.fromfile("%s/in_%d_%d.bin" % (d, c, i), dtype="<f8").reshape(n_real, -1, 2) * gain
            y = peer_scipy(x, bands, None) if tool is None else tool(exe, x, bands, os.path.abspath(d), design)
            for k in range(n_real):  # the pass-through guard: a peer that returns its input unfiltered is a broken reading, never a result
                for ch in range(2):
                    if np.any(x[k, :, ch] != 0.0) and np.array_equal(y[k, :, ch], x[k, :, ch]):
                        sys.exit("PEER %s returned its input unfiltered (cell %d, input %d, realization %d, channel %d)" % (peer, c, i, k, ch))
            np.ascontiguousarray(y, dtype="<f8").tofile("%s/out_%d_%d.bin" % (d, c, i))
    print("PEER %s" % version(peer, exe))


if __name__ == "__main__":
    main()
