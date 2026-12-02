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

"""Hand-build a minimal multi-frame FLAC, plus a variant with one frame corrupted.

Purpose: verify the premise that libFLAC RECOVERS from FRAME_CRC_MISMATCH and keeps
decoding, rather than aborting the stream. Uses VERBATIM subframes so no compression
modelling is needed -- every sample is stored raw, and the file is trivially correct
by construction.

Emits:
  flac_clean.flac    -- N frames, all valid
  flac_corrupt.flac  -- identical, except one middle frame's payload is altered so its
                        CRC-16 no longer matches -> FLAC__STREAM_DECODER_ERROR_STATUS_FRAME_CRC_MISMATCH
"""
import struct
import sys

SAMPLE_RATE = 44100
CHANNELS = 1
BPS = 16
BLOCK = 4096
FRAMES = 8
CORRUPT_FRAME = 3  # 0-based; a middle frame so we can see decoding resume after it


def crc8(data):
    crc = 0
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = ((crc << 1) ^ 0x07) & 0xFF if crc & 0x80 else (crc << 1) & 0xFF
    return crc


def crc16(data):
    crc = 0
    for b in data:
        crc ^= b << 8
        for _ in range(8):
            crc = ((crc << 1) ^ 0x8005) & 0xFFFF if crc & 0x8000 else (crc << 1) & 0xFFFF
    return crc


class BitWriter:
    def __init__(self):
        self.bits = []

    def write(self, value, nbits):
        for i in range(nbits - 1, -1, -1):
            self.bits.append((value >> i) & 1)

    def bytes(self):
        assert len(self.bits) % 8 == 0, "not byte aligned"
        out = bytearray()
        for i in range(0, len(self.bits), 8):
            b = 0
            for bit in self.bits[i:i + 8]:
                b = (b << 1) | bit
            out.append(b)
        return bytes(out)


def sample_at(frame_idx, i):
    """Deterministic, and distinct per frame so we can tell which frames decoded."""
    return ((frame_idx * 1000 + i) % 20000) - 10000


def build_frame(frame_idx, n_samples):
    bw = BitWriter()
    bw.write(0b11111111111110, 14)  # sync
    bw.write(0, 1)                  # reserved
    bw.write(0, 1)                  # blocking strategy: fixed blocksize
    bw.write(0b1100, 4)             # block size = 256 * 2^4 = 4096
    bw.write(0b1001, 4)             # sample rate = 44.1 kHz
    bw.write(0b0000, 4)             # channel assignment = 1 channel
    bw.write(0b100, 3)              # sample size = 16 bit
    bw.write(0, 1)                  # reserved
    bw.write(frame_idx, 8)          # UTF-8 frame number (< 128 -> single byte)
    header = bw.bytes()
    header += bytes([crc8(header)])

    sw = BitWriter()
    sw.write(0x02, 8)  # subframe header: VERBATIM, no wasted bits
    for i in range(n_samples):
        sw.write(sample_at(frame_idx, i) & 0xFFFF, BPS)
    body = sw.bytes()

    frame = header + body
    return frame + struct.pack(">H", crc16(frame))


def build_streaminfo(total_samples, sample_rate=SAMPLE_RATE):
    bw = BitWriter()
    bw.write(BLOCK, 16)            # min blocksize
    bw.write(BLOCK, 16)            # max blocksize
    bw.write(0, 24)                # min framesize (0 = unknown)
    bw.write(0, 24)                # max framesize (0 = unknown)
    bw.write(sample_rate, 20)
    bw.write(CHANNELS - 1, 3)
    bw.write(BPS - 1, 5)
    bw.write(total_samples, 36)
    info = bw.bytes() + b"\x00" * 16  # MD5 all-zero = unset
    assert len(info) == 34, len(info)
    return bytes([0x80]) + struct.pack(">I", 34)[1:] + info  # last-block flag | type 0


def main(outdir):
    total = BLOCK * FRAMES
    head = b"fLaC" + build_streaminfo(total)
    frames = [build_frame(i, BLOCK) for i in range(FRAMES)]

    clean = head + b"".join(frames)
    with open(f"{outdir}/flac_clean.flac", "wb") as f:
        f.write(clean)

    # Corrupt: flip bits deep inside one frame's PAYLOAD. The frame header, sync code
    # and length stay intact, so the decoder finds the frame, decodes it, and only the
    # trailing CRC-16 disagrees -> FRAME_CRC_MISMATCH specifically.
    bad = bytearray(frames[CORRUPT_FRAME])
    mid = len(bad) // 2
    for k in range(8):
        bad[mid + k] ^= 0xFF
    corrupt_frames = list(frames)
    corrupt_frames[CORRUPT_FRAME] = bytes(bad)
    corrupt = head + b"".join(corrupt_frames)
    with open(f"{outdir}/flac_corrupt.flac", "wb") as f:
        f.write(corrupt)

    # Present-but-invalid STREAMINFO: the sample_rate field is written as 0 (illegal per
    # spec) while every frame header still carries the true 44.1 kHz rate. Exercises the
    # value-based guard fallback in FlacDecoderWrapper::OpenFromFd — the decoder must still
    # OPEN by recovering rate/channels/bits from the first frame header. Regression guard
    # for the Rite of the Faithful Frame, Gate A (round-1 Forge World fail-to-open finding:
    # gating on STREAMINFO *presence* rather than value validity would reject this file).
    zero_rate = b"fLaC" + build_streaminfo(total, sample_rate=0) + b"".join(frames)
    with open(f"{outdir}/flac_streaminfo_zero_rate.flac", "wb") as f:
        f.write(zero_rate)

    assert len(clean) == len(corrupt), "sizes must match -- only content differs"
    print(f"frames={FRAMES} block={BLOCK} total_samples={total}")
    print(f"clean={len(clean)} bytes  corrupt={len(corrupt)} bytes "
          f"(frame {CORRUPT_FRAME} payload altered)")
    print(f"streaminfo_zero_rate={len(zero_rate)} bytes (STREAMINFO sample_rate=0, frames intact)")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else ".")
