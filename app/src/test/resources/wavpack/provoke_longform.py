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

"""Try to make WavPack 5.9.0 emit a LONG-FORM ID_CHANNEL_INFO sub-block.

Campaign premise P4 (Rite of the Faithful Mirror) says "what triggers long form is
UNKNOWN and no long-form file can be produced". The Forge World architecture review
flagged that as an assumption, not a discharge -- the reference encoder is in hand.

Long form is `data_len >= 6` per wv_file_engine.cpp:435. Payload is 1 count byte +
mask bytes, and the native reads at most 4 mask bytes -- so long form needs a channel
configuration whose mask does not fit in 4 bytes, or a channel count that overflows
one byte. This sweeps channel counts to find where the encoder switches.

Emits multichannel WAV (channel config is the variable; ID_CHANNEL_INFO layout is a
property of the channel metadata, not of PCM-vs-DSD), encodes each, and walks the
resulting .wv metadata sub-blocks reporting every ID_CHANNEL_INFO found.
"""
import os
import struct
import subprocess
import sys
import tempfile

ID_CHANNEL_INFO = 0x0D
ID_CHANNEL_IDENTITIES = 0x2B
ID_ODD_SIZE = 0x40
ID_LARGE = 0x80
FN_MASK = 0x3F  # 6-bit function id (Named Ceiling G1: kIdMask 0x3F)


def write_wav(path, channels, frames=800, rate=44100, mask=None):
    """WAVE_FORMAT_EXTENSIBLE so an explicit channel mask can be carried."""
    bits, block_align = 16, 2 * channels
    data = bytearray()
    for i in range(frames):
        for c in range(channels):
            data += struct.pack("<h", ((i * 37 + c * 101) % 8000) - 4000)
    if mask is None:
        mask = (1 << channels) - 1
    fmt = struct.pack(
        "<HHIIHH", 0xFFFE, channels, rate, rate * block_align, block_align, bits
    ) + struct.pack("<HHI", 22, bits, mask) + \
        b"\x01\x00\x00\x00\x00\x00\x10\x00\x80\x00\x00\xaa\x00\x38\x9b\x71"
    with open(path, "wb") as f:
        f.write(b"RIFF" + struct.pack("<I", 4 + 8 + len(fmt) + 8 + len(data)) + b"WAVE")
        f.write(b"fmt " + struct.pack("<I", len(fmt)) + fmt)
        f.write(b"data" + struct.pack("<I", len(data)) + bytes(data))


def walk_subblocks(path):
    """Yield (function_id, data_len, payload) for every metadata sub-block."""
    d = open(path, "rb").read()
    off = 0
    out = []
    while off + 32 <= len(d):
        if d[off:off + 4] != b"wvpk":
            break
        cksize, = struct.unpack_from("<I", d, off + 4)
        block_end = off + 8 + cksize
        p = off + 32
        while p + 2 <= block_end and p + 2 <= len(d):
            idb = d[p]
            fn = idb & FN_MASK
            if idb & ID_LARGE:
                if p + 4 > len(d):
                    break
                words = d[p + 1] | (d[p + 2] << 8) | (d[p + 3] << 16)
                hdr = 4
            else:
                words = d[p + 1]
                hdr = 2
            nbytes = words * 2
            payload = d[p + hdr:p + hdr + nbytes]
            if idb & ID_ODD_SIZE:
                payload = payload[:-1] if payload else payload
            out.append((fn, len(payload), payload))
            p += hdr + nbytes
            if words == 0 and fn == 0:
                break
        off = block_end
    return out


def main():
    wavpack = sys.argv[1]
    tmp = tempfile.mkdtemp(prefix="lf_")
    print(f"{'chans':>6} {'mask':>12} {'CHINFO len':>11} {'form':>6}  payload")
    print("-" * 72)
    findings = []
    # Sweep: standard counts, then counts/masks that plausibly overflow 4 mask bytes.
    cases = [(2, None), (6, 0x3F), (8, 0x63F), (10, None), (16, None),
             (24, None), (32, None), (33, None), (48, None), (64, None)]
    for ch, mask in cases:
        src = os.path.join(tmp, f"c{ch}.wav")
        dst = os.path.join(tmp, f"c{ch}.wv")
        try:
            write_wav(src, ch, mask=mask)
            r = subprocess.run([wavpack, "-y", "-q", src, "-o", dst],
                               capture_output=True, text=True)
            if r.returncode != 0 or not os.path.exists(dst):
                print(f"{ch:>6} {'-':>12} {'ENCODE FAILED':>11}  "
                      f"{(r.stderr or '').strip()[:40]}")
                continue
            for fn, ln, payload in walk_subblocks(dst):
                if fn == ID_CHANNEL_INFO:
                    form = "LONG" if ln >= 6 else "short"
                    hexs = " ".join(f"{b:02x}" for b in payload[:12])
                    mtxt = hex(mask) if mask else "auto"
                    print(f"{ch:>6} {mtxt:>12} {ln:>11} {form:>6}  {hexs}")
                    findings.append((ch, ln, form, payload))
                    break
            else:
                print(f"{ch:>6} {'-':>12} {'ABSENT':>11}")
        except Exception as exc:
            print(f"{ch:>6} {'-':>12} {'ERROR':>11}  {exc}")

    print()
    longs = [f for f in findings if f[2] == "LONG"]
    if longs:
        print(f"LONG FORM PRODUCED at channel counts: {[f[0] for f in longs]}")
        ch, ln, _, payload = longs[0]
        print(f"  first long-form: {ch} channels, data_len={ln}, byte0={payload[0]} "
              f"(0x{payload[0]:02x}) -> native decodes as {payload[0] + 1} channels")
    else:
        print("NO LONG FORM produced across " +
              f"{[c for c, _ in cases]} channels. P4 stays open OR long form is "
              "unreachable via channel count alone.")


if __name__ == "__main__":
    main()
