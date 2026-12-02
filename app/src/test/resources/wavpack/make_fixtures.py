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

"""Regenerate the WavPack-DSD reference fixtures.

Synthesises DSF sources with exactly-known per-channel content, then hands them to the
WavPack 5.9.0 reference encoder. See README.md for ground truth and the bit-order caveat.

    python make_fixtures.py --wavpack /path/to/wavpack

Deterministic: same inputs, same bytes out.
"""
import argparse
import os
import shutil
import struct
import subprocess
import sys
import tempfile

BLK = 4096  # blockSizePerChannel, as the encoder expects for DSF


def write_dsf(path, sample_rate, channel_type, channels, blocks, byte_for):
    """Write a DSF whose channel c, block b is the constant byte byte_for(c, b).

    DSF stores DSD as blocks of `BLK` bytes per channel, interleaved block-wise:
    [ch0 block0][ch1 block0]...[ch0 block1][ch1 block1]...
    bitsPerSample = 1 means LSB-first (see README).
    """
    per_ch = BLK * blocks
    n_samples = per_ch * 8
    fmt = b"fmt " + struct.pack(
        "<QIIIIIIQII",
        52,            # chunk size
        1,             # format version
        0,             # format id: DSD raw
        channel_type,
        channels,
        sample_rate,
        1,             # bitsPerSample -> LSB_FIRST
        n_samples,
        BLK,
        0,             # reserved
    )
    body = bytearray()
    for b in range(blocks):
        for c in range(channels):
            body += bytes([byte_for(c, b) & 0xFF]) * BLK
    data = b"data" + struct.pack("<Q", 12 + len(body)) + bytes(body)
    header = b"DSD " + struct.pack("<QQQ", 28, 28 + len(fmt) + len(data), 0)
    with open(path, "wb") as f:
        f.write(header)
        f.write(fmt)
        f.write(data)


def write_dsf_huge(path, sample_rate, per_ch_bytes):
    """Mono DSF large enough that the encoded header's 40-bit fields cross 2**32.

    WavPack counts DSD total_samples in PACKED BYTES, so per-channel bytes must exceed
    2**32 -- roughly 4.3 GB. Constant-pattern content compresses to almost nothing, so the
    resulting .wv is a few MB.
    """
    n_samples = per_ch_bytes * 8
    fmt = b"fmt " + struct.pack(
        "<QIIIIIIQII", 52, 1, 0, 1, 1, sample_rate, 1, n_samples, BLK, 0
    )
    with open(path, "wb") as f:
        f.write(b"DSD " + struct.pack("<QQQ", 28, 28 + len(fmt) + 12 + per_ch_bytes, 0))
        f.write(fmt)
        f.write(b"data" + struct.pack("<Q", 12 + per_ch_bytes))
        chunk = bytes([0x69]) * (4 << 20)
        written = 0
        while written < per_ch_bytes:
            take = min(len(chunk), per_ch_bytes - written)
            f.write(chunk[:take])
            written += take


def encode(wavpack, src, dst):
    subprocess.run([wavpack, "-y", "-q", src, "-o", dst], check=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--wavpack", default=shutil.which("wavpack"),
                    help="path to the WavPack 5.9.0 CLI encoder")
    ap.add_argument("--skip-huge", action="store_true",
                    help="skip dsd_beyond_2p32.wv (needs ~4.3 GB of scratch)")
    args = ap.parse_args()

    if not args.wavpack:
        sys.exit("wavpack CLI not found; pass --wavpack /path/to/wavpack")

    here = os.path.dirname(os.path.abspath(__file__))
    tmp = tempfile.mkdtemp(prefix="wvfix_")
    try:
        # 5.1 multichannel -- channel c block b == 0x10*(c+1) + b
        src = os.path.join(tmp, "mc51.dsf")
        write_dsf(src, 2822400, channel_type=7, channels=6, blocks=24,
                  byte_for=lambda c, b: 0x10 * (c + 1) + b)
        encode(args.wavpack, src, os.path.join(here, "mc51_5p1.wv"))

        # FALSE_STEREO -- L and R byte-identical, block b == 0x69 + b
        src = os.path.join(tmp, "fs.dsf")
        write_dsf(src, 2822400, channel_type=2, channels=2, blocks=40,
                  byte_for=lambda c, b: 0x69 + b)
        encode(args.wavpack, src, os.path.join(here, "false_stereo_identical.wv"))

        if not args.skip_huge:
            # Header fields past 2**32. per_ch must exceed 2**32 PACKED BYTES.
            src = os.path.join(tmp, "huge.dsf")
            write_dsf_huge(src, 22579200, per_ch_bytes=(2 ** 32) + BLK * 200)
            encode(args.wavpack, src, os.path.join(here, "dsd_beyond_2p32.wv"))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

    print("fixtures regenerated in", here)


if __name__ == "__main__":
    main()
