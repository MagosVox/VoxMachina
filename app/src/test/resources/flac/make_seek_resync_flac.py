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

"""Build a FLAC fixture with an INTERIOR span of frames destroyed in place --
a seek whose target frame no longer exists anywhere in the file.

Purpose: feed `FlacSeekIntoHollowedRegionTest`, which exercises the lawful
seek-into-destroyed-region contract (charter.D3, per the Magos Juris ruling):
a seek into a hollowed span resolves to one of two LAWFUL terminal outcomes --
(a) the decoder re-syncs forward past the hole and delivers genuine audio, OR
(b) it finds nothing recoverable and degrades to a clean, latched EOS -- and in
BOTH cases never stalls, never serves garbage, never poisons a later seek. It is
NOT guaranteed to keep playing; on the forge's real hardware (LG G8) this
fixture takes branch (b), clean EOS with 0 frames delivered. (An earlier version
of this generator claimed its purpose was to "prove framesDelivered > 0 after a
seek that FAILED" -- the "play whatever's there" fiction the Rite of the
Faithful Frame retracted. That claim was false and is struck; the fixture's real
value is proving the seek degrades LAWFULLY, not that it keeps playing.)

Mechanism (unchanged, correct): hollow out an INNER span of frames -- destroying
every sync code in that span so libFLAC's seek bisection cannot land a frame
there -- while leaving later frames fully intact. `seek_absolute`'s bisection
(vendored `stream_decoder.c::seek_to_absolute_sample_`) narrows its bounds using
only frames it can decode; when the target's frame no longer exists the bounds
collapse and the seek returns FLAC__STREAM_DECODER_SEEK_ERROR. The wrapper
(`FlacDecoderWrapper::SeekToUs`) then flushes the decoder back to
SEARCH_FOR_FRAME_SYNC so the next read attempt is unwedged -- which resolves to
branch (a) or (b) above, both lawful.

Same hand-built VERBATIM-subframe idiom as `make_flac.py` (no `flac` CLI on
the forge) -- every sample is stored raw, so both files are correct by
construction and the corrupt variant's un-hollowed frames are byte-identical
to the clean variant's.

Emits (to app/src/androidTest/assets/):
  flac_seek_resync_clean.flac   -- 6 frames, all valid, ground truth
  flac_seek_resync_corrupt.flac -- identical, except frames 2 and 3 (0-based)
                                    are overwritten with zero bytes of the
                                    SAME total length -- no accidental 0xFF
                                    sync byte survives in that span, and no
                                    frame boundary information for those two
                                    frames exists anywhere in the file. Frames
                                    0, 1, 4, 5 are untouched.
"""
import os
import struct

SAMPLE_RATE = 44100
CHANNELS = 1
BPS = 16
BLOCK = 4096
FRAMES = 6
HOLLOWED_FRAMES = (2, 3)  # 0-based; destroyed entirely, not just CRC-flipped

ASSET_DIR = os.path.join("app", "src", "androidTest", "assets")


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
    """Deterministic, and distinct per frame so ground truth is checkable."""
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
    clean_path = os.path.join(outdir, "flac_seek_resync_clean.flac")
    with open(clean_path, "wb") as f:
        f.write(clean)

    # Hollow out frames 2 and 3 ENTIRELY: overwrite with zero bytes of the
    # identical length. Zero bytes cannot form a sync code (which requires a
    # leading 0xFF byte), so no accidental re-sync inside the hollowed span is
    # possible -- the ONLY valid sync codes remaining in the file are at the
    # (untouched) starts of frames 0, 1, 4 and 5. Total file length, and every
    # byte offset before/after the hollowed span, is unchanged, so STREAMINFO's
    # total_samples remains truthful for frames 0, 1, 4, 5 (frames 2 and 3's
    # 8192 samples are the ones that no longer exist anywhere in the file).
    hollowed_frames = list(frames)
    for idx in HOLLOWED_FRAMES:
        hollowed_frames[idx] = bytes(len(frames[idx]))
    corrupt = head + b"".join(hollowed_frames)
    corrupt_path = os.path.join(outdir, "flac_seek_resync_corrupt.flac")
    with open(corrupt_path, "wb") as f:
        f.write(corrupt)

    assert len(clean) == len(corrupt), "sizes must match -- only content differs"
    print(f"frames={FRAMES} block={BLOCK} total_samples={total}")
    print(f"clean={clean_path} ({len(clean)} bytes)")
    print(
        f"corrupt={corrupt_path} ({len(corrupt)} bytes) -- "
        f"frames {HOLLOWED_FRAMES} hollowed to zero bytes"
    )


if __name__ == "__main__":
    import sys
    outdir = sys.argv[1] if len(sys.argv) > 1 else ASSET_DIR
    main(outdir)
