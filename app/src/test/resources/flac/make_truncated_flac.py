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

"""Build a truncated-but-STREAMINFO-lying FLAC fixture from matrix_b4608_c2.flac.

Purpose: provoke a seek-into-missing-data condition for the FLAC seek-FAILURE
contract test (Rite of the Faithful Frame follow-up). Copies the real, fully
valid `matrix_b4608_c2.flac` (3 frames x 4608 samples/frame, stereo/16-bit),
keeps STREAMINFO's declared `total_samples` = 13824 (the TRUE, untouched
value) but physically cuts the file off partway through frame 1 (of 0..2),
discarding all of frame 2's audio bytes entirely and the back half of frame 1.

Result: a seek target landing in frame 2's region (samples >= ~9216) has NO
corresponding bytes in the file at all -- the decoder must either fail the
seek cleanly or run off the end of the stream searching for a sync it will
never find. Either way, the production contract under test is that
`FlacPcmSource` never stalls: bounded reads after such a seek must return
either real frames or reach `isExhausted`.

Output: app/src/androidTest/assets/matrix_b4608_c2_truncated.flac
"""
import os

SRC = os.path.join(
    "app", "src", "androidTest", "assets", "matrix_b4608_c2.flac",
)
DST = os.path.join(
    "app", "src", "androidTest", "assets", "matrix_b4608_c2_truncated.flac",
)


def main(repo_root):
    src_path = os.path.join(repo_root, SRC)
    dst_path = os.path.join(repo_root, DST)

    with open(src_path, "rb") as f:
        data = f.read()

    assert data[:4] == b"fLaC", "not a FLAC file"

    # Walk metadata blocks to find where STREAMINFO ends / audio frames begin.
    # matrix_b4608_c2.flac has exactly one metadata block (STREAMINFO, last=True).
    pos = 4
    header = data[pos]
    is_last = bool(header & 0x80)
    btype = header & 0x7F
    length = int.from_bytes(data[pos + 1:pos + 4], "big")
    assert btype == 0, f"expected STREAMINFO first, got type {btype}"
    assert is_last, "fixture has more than one metadata block -- adjust script"
    audio_start = pos + 4 + length

    # Locate frame sync codes (0xFF, top-6-bits-of-next-byte = 111110) to find
    # frame boundaries precisely, so the cut lands mid-frame-1 deliberately
    # (not accidentally on a frame boundary, which would be a cleaner and less
    # interesting case).
    frame_starts = []
    i = audio_start
    while i < len(data) - 1:
        if data[i] == 0xFF and (data[i + 1] & 0xFC) == 0xF8:
            frame_starts.append(i)
        i += 1

    assert len(frame_starts) == 3, f"expected 3 frames, found {len(frame_starts)}: {frame_starts}"
    frame0, frame1, frame2 = frame_starts
    frame1_len = frame2 - frame1

    # Cut partway through frame 1 -- keep frame 0 whole, keep the first half
    # of frame 1's bytes, discard the rest of frame 1 and all of frame 2.
    cut_at = frame1 + frame1_len // 2

    truncated = data[:cut_at]

    # Sanity: STREAMINFO bytes (including total_samples) are byte-identical --
    # only the tail is cut. The file now claims 13824 samples but physically
    # contains audio data for barely more than 1.5 frames (~7000 samples worth
    # of bytes, most of it frame 0's genuine 4608 samples plus an incomplete,
    # undecodeable frame 1).
    assert truncated[:audio_start] == data[:audio_start], "STREAMINFO must be untouched"

    with open(dst_path, "wb") as f:
        f.write(truncated)

    print(f"src={len(data)} bytes, 3 frames at {frame_starts}")
    print(f"truncated={len(truncated)} bytes (cut mid-frame-1 at offset {cut_at})")
    print("STREAMINFO total_samples unchanged at 13824 (verify via getSourceInfo in test)")


if __name__ == "__main__":
    import sys
    repo_root = sys.argv[1] if len(sys.argv) > 1 else "."
    main(repo_root)
