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

"""resampler_bench paths and constants. Nothing here is machine-specific: the repository root is an argument
(`--repo-root`, or the RSBENCH_REPO_ROOT environment variable, or the directory three levels above this file),
the work directory (driver binaries, raw per-pair results, temp streams) defaults to tools/resampler_bench/build/
(gitignored by the repository's `build/` pattern) and may be moved with `--work-dir` / RSBENCH_WORK_DIR."""
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
MODES = ["E0", "E1", "E2", "E3"]
MODE_NAMES = {"E0": "MATHEMATICAL", "E1": "MINIMUM_PHASE", "E2": "APODIZING", "E3": "BRICKWALL"}
PEER = "VHQ"                      # libsoxr VHQ through python-soxr, float64 I/O (SOXR_FLOAT64_I): the parity floor of the DOUBLE domain
IDEAL = "IDEAL"                   # not a resampler: the metric read on the IDEAL output (an exactly reduced sine generated directly at the target rate)
CONTESTANTS = MODES + [PEER, IDEAL]
# QUALITY DOMAIN: ALL FOUR modes are judged on the resampler's DOUBLE output
# (before the float32 cast) from an exact double source, against VHQ run with float64 I/O.
DOMAIN = {"E0": "double", "E1": "double", "E2": "double", "E3": "double", PEER: "double"}
PEER_OF = {m: PEER for m in MODES}
# The libsoxr commit the python-soxr wheel was built from; the native peer leg is pinned to it (the FULL sha, compared exactly).
PEER_COMMIT = "a66f3eeeeb62a32403ff143b756eed92b1ec6b62"
PEER_REPO = "https://github.com/dofuuz/soxr.git"
EXE = ".exe" if sys.platform == "win32" else ""


# THE ITERATION SUBSET: 24 ordered pairs of S, each standing for a ratio class the rule has. A cure is
# iterated on THESE (`bench.py all --subset`: quality + host cost, about 3 minutes with 12 workers); the full 272-pair S remains the
# WITNESS (`bench.py all --emit`). (name, S, R, the class it stands for)
ITERATION_SUBSET = [
    ("44.1->48",      44100,  48000, "1:1-class rational, 160/147, the 44.1 -> 48 family crossing"),
    ("48->44.1",      48000,  44100, "1:1-class rational, 147/160, the 48 -> 44.1 family crossing"),
    ("48->96",        48000,  96000, "x2 upsampling, 48 family (48 <-> 96 class)"),
    ("96->48",        96000,  48000, "/2 pure decimator, 48 family (48 <-> 96 class)"),
    ("44.1->88.2",    44100,  88200, "x2 upsampling, 44.1 family"),
    ("88.2->44.1",    88200,  44100, "/2 pure decimator, 44.1 family"),
    ("32->48",        32000,  48000, "3/2 class, up"),
    ("48->32",        48000,  32000, "2/3 class, down"),
    ("24->32",        24000,  32000, "4/3 class, up"),
    ("32->24",        32000,  24000, "3/4 class, down"),
    ("192->48",       192000, 48000, "/4 pure decimator, high-rate source"),
    ("384->48",       384000, 48000, "/8: the >= 8x decimation family, 48 family"),
    ("705.6->44.1",   705600, 44100, "/16: the >= 8x decimation family, 44.1 family"),
    ("768->8",        768000, 8000,  "the largest rate to the smallest, /96: deepest decimation, 8 kHz target"),
    ("44.1->705.6",   44100,  705600, "x16: the >= 16x upsampling family (the kDftUpN stage), 44.1 family"),
    ("22.05->352.8",  22050,  352800, "x16: the >= 16x upsampling family, 22.05-rooted"),
    ("8->768",        8000,   768000, "the smallest rate to the largest, x96: deepest upsampling, 8 kHz source"),
    ("8->44.1",       8000,   44100, "8 kHz source, rational up 441/80"),
    ("8->11.025",     8000,   11025, "8 kHz source, near-unity up, both rates below 12 kHz (the long-segment IMG/ALI geometry)"),
    ("11.025->44.1",  11025,  44100, "11.025-rooted, x4 integer up"),
    ("22.05->11.025", 22050,  11025, "22.05-rooted, /2 pure decimator, the low half-rate pair"),
    ("22.05->48",     22050,  48000, "22.05-rooted, cross-family rational up 320/147"),
    ("96->88.2",      96000,  88200, "1:1-class rational at the 2x tier, down (147/160 at 96/88.2)"),
    ("96->192",       96000, 192000, "x2 upsampling at the high-rate tier"),
]
assert len(ITERATION_SUBSET) == 24 and len({(s_, r_) for _, s_, r_, _ in ITERATION_SUBSET}) == 24


def subset_pairs():
    return [(s_, r_) for _, s_, r_, _ in ITERATION_SUBSET]


class Paths:
    def __init__(self, repo_root=None, work_dir=None):
        root = repo_root or os.environ.get("RSBENCH_REPO_ROOT") or os.path.abspath(os.path.join(HERE, "..", ".."))
        self.repo_root = os.path.abspath(root)
        self.cpp_dir = os.path.join(self.repo_root, "app", "src", "main", "cpp")
        self.bench_dir = HERE
        self.src_dir = os.path.join(HERE, "src")
        self.baseline_dir = os.path.join(HERE, "baseline")
        self.work_dir = os.path.abspath(work_dir or os.environ.get("RSBENCH_WORK_DIR") or os.path.join(HERE, "build"))
        self.bin_dir = os.path.join(self.work_dir, "bin")
        self.tmp_dir = os.path.join(self.work_dir, "tmp")
        self.out_dir = os.path.join(self.work_dir, "out")          # raw per-pair quality results (not committed)
        self.iter_out_dir = os.path.join(self.work_dir, "out_iter")    # the iteration runs' raw results (--subset; wiped at every run)
        self.iter_dir = os.path.join(self.work_dir, "iter")            # the iteration runs' aggregates (never the committed baseline)
        # the native peer leg (peer_build.py): the UNTRUSTED clone lives under the gitignored build/; the CMake build trees sit on a
        # SHORT path (Windows path-length limits bite): RSBENCH_PEER_BUILD or C:/vmtmp/rsbench-peer (win32) or <work>/peer-build
        self.peer_src = os.path.join(self.work_dir, "peer-untrusted", "soxr")
        self.ffmpeg_src = os.path.join(self.work_dir, "peer-untrusted", "ffmpeg")      # the FFmpeg yardstick's untrusted clone (gitignored build/)
        self.peer_build = os.path.abspath(os.environ.get("RSBENCH_PEER_BUILD") or
                                          ("C:/vmtmp/rsbench-peer" if sys.platform == "win32" else os.path.join(self.work_dir, "peer-build")))
        # --emit targets
        self.floors_header = os.path.join(self.cpp_dir, "test", "resampler_floors.generated.h")
        self.waiver_header = os.path.join(self.cpp_dir, "test", "resampler_cost_waiver.generated.h")   # the cost waiver, from a FROZEN snapshot
        self.cells_json = os.path.join(self.baseline_dir, "cells.json")
        self.carried_json = os.path.join(self.baseline_dir, "carried_cells.json")        # the 28 carried cells: figure and margin now
        self.quality_json = os.path.join(self.baseline_dir, "quality.json")
        self.cost_json = os.path.join(self.baseline_dir, "cost.json")                 # host proxy (informational, no verdict)
        self.cost_device_json = os.path.join(self.baseline_dir, "cost_device.json")   # the device leg: the verdict
        self.quality_csv = os.path.join(self.baseline_dir, "quality_baseline.csv")
        self.cost_csv = os.path.join(self.baseline_dir, "cost_baseline.csv")
        self.verdicts_txt = os.path.join(self.baseline_dir, "verdicts.txt")
        # the Sovereign Decimator's emit targets: new files; no Furnace file above is touched
        self.dsd_floors_header = os.path.join(self.cpp_dir, "test", "dsd_decimator_floors.generated.h")
        self.dsd_quality_json = os.path.join(self.baseline_dir, "dsd_quality.json")
        self.dsd_cost_json = os.path.join(self.baseline_dir, "dsd_cost.json")
        self.dsd_feasibility_json = os.path.join(self.baseline_dir, "dsd_feasibility.json")
        self.goldens_json = os.path.join(self.repo_root, "app", "src", "androidTest", "assets",
                                         "resampler_goldens", "host_scalar_goldens.json")

    def driver(self, name):
        return os.path.join(self.bin_dir, name + EXE)

    def ensure_work(self):
        for d in (self.bin_dir, self.tmp_dir, self.out_dir, self.iter_out_dir, self.iter_dir):
            os.makedirs(d, exist_ok=True)


# THE CARRIED CELLS: the 28 open double-domain cells: 5 LINE cells + 23 spur
# cells, MATHEMATICAL (E0) and BRICKWALL (E3).
# This list does NOT shrink when a cure lands -- baseline/carried_cells.json reports each cell's figure and margin NOW, so a cure shows.
# (src, tgt, mode, metric, ruled_dbfs): ruled_dbfs is the cell's as-built figure when the list was fixed, dBFS, rounded up to 0.001 dB.
CARRIED_CELLS = [
    (16000, 8000, "E0", "LINE", -255.690),
    (32000, 8000, "E0", "LINE", -257.469),
    (16000, 8000, "E3", "LINE", -255.690),
    (32000, 8000, "E3", "LINE", -257.469),
    (32000, 48000, "E3", "LINE", -252.950),
    (8000, 12000, "E0", "I2", -255.205),
    (32000, 16000, "E0", "I2", -243.105),
    (32000, 192000, "E0", "I2", -243.012),
    (88200, 22050, "E0", "I2", -246.425),
    (88200, 44100, "E0", "I2", -239.815),
    (96000, 8000, "E0", "I2", -267.080),
    (96000, 24000, "E0", "I2", -245.503),
    (176400, 11025, "E0", "I2", -254.715),
    (192000, 8000, "E0", "I2", -267.249),
    (192000, 48000, "E0", "I2", -239.787),
    (352800, 22050, "E0", "I2", -252.444),
    (384000, 8000, "E0", "I2", -267.277),
    (8000, 12000, "E3", "I2", -254.171),
    (32000, 16000, "E3", "I2", -243.105),
    (32000, 192000, "E3", "I2", -243.012),
    (88200, 22050, "E3", "I2", -246.425),
    (88200, 44100, "E3", "I2", -239.815),
    (96000, 8000, "E3", "I2", -267.080),
    (96000, 24000, "E3", "I2", -245.503),
    (176400, 11025, "E3", "I2", -254.716),
    (192000, 8000, "E3", "I2", -267.249),
    (192000, 48000, "E3", "I2", -239.787),
    (352800, 22050, "E3", "I2", -252.444),
]
assert len(CARRIED_CELLS) == 28


# THE SOVEREIGN DECIMATOR: the DSD -> PCM decimator, benched by this same harness.
# Contestants: ENG = the production MultiStageDsdDecimator (its double face), FFM = FFmpeg's
# ff_dsd2pcm_translate (/8) then libsoxr VHQ above ratio 8, VHQ = libsoxr VHQ decimating the +-1 stream directly (the quality peer that GATES),
# IDEAL = the input stream's own spectrum below fout/2 (no folding). FFmpeg is a yardstick: fetched at its pinned tag, compiled only
# inside the bench drivers, never linked into the app, never vendored.
def _read_refill():
    """DSD_REFILL_BYTES, read as text from src/dsd_refill.h: the ONE definition the C++ drivers (dsd_probe, dsd_time) and this harness share"""
    m = re.search(r"DSD_REFILL_BYTES\s*=\s*(\d+)", open(os.path.join(HERE, "src", "dsd_refill.h"), encoding="utf8").read())
    if not m:
        raise RuntimeError("DSD_REFILL_BYTES not found in src/dsd_refill.h")
    return int(m.group(1))


DSD_REFILL_BYTES = _read_refill()                        # bytes PER CHANNEL per decimator call: DsdToPcmSource.kt:135-139 (readChunkBytesPerChannel)
DSD_ENG, DSD_FFM, DSD_VHQ, DSD_IDEAL = "ENG", "FFM", "VHQ", "IDEAL"
DSD_UNITS = [DSD_ENG, DSD_FFM, DSD_VHQ]
DSD_CONTESTANTS = DSD_UNITS + [DSD_IDEAL]
DSD_PEER = DSD_VHQ                                       # "VHQ alone": VHQ gates every held cell; FFM and IDEAL are reported beside it
# The FFmpeg yardstick: the tag n7.1, the commit it dereferences to (the FULL sha, compared exactly, like PEER_COMMIT).
FFMPEG_REPO = "https://github.com/FFmpeg/FFmpeg.git"
FFMPEG_TAG = "n7.1"
FFMPEG_COMMIT = "b08d7969c550a804a59511c7b83f2dd8cc0499b8"
