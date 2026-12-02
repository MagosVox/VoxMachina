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

"""Build and drive src/soxr_probe.cpp, the native libsoxr yardstick driver of the strict gate.

BUILD: the same link as build.py's rs_time (build.py:155-163): the host clang, the peer's /MD static soxr.lib, the dynamic-CRT flags and the
nodefaultlib trio on Windows. peer_build's recipe, COMMON and HOST_FLAGS are consumed unchanged (build_host is called, never edited). A RECIPE
STAMP (<bin>/soxr_probe.recipe.json) records the compiler, flags, the peer's recipe and the driver source's SHA-256; an unchanged stamp and
an existing binary skip the build.
RUN: the stream protocol of chain.py Chain.run_peer (1024-frame chunks, then a NULL-input flush) is the driver's own; this module only moves
a float64 stream through it. The configuration is a NAME of the closed table (strict_peers.STRICT_CONFIGS); there is no phase flag.
StrictChain is chain.Chain with the three strict names added to run(); everything else (the Engine, VHQ) is inherited."""
import hashlib
import json
import os
import subprocess
import sys
import uuid

import numpy as np

from build import compiler, run_cc
from chain import Chain
from config import EXE
from strict_peers import STRICT_CONFIGS

DRIVER = "soxr_probe"
FLAGS = ["-O2", "-std=c++20"] + (["-D_CRT_SECURE_NO_WARNINGS"] if sys.platform == "win32" else [])


def _sha256(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def build_soxr_probe(paths, cxx=None, log=print, force=False):
    """-> the recipe dict; the binary is paths.driver('soxr_probe')"""
    from peer_build import build_host
    paths.ensure_work()
    prefix, vcvars = compiler(cxx)
    peer_lib, peer_recipe = build_host(paths, log)
    src = os.path.join(paths.src_dir, DRIVER + ".cpp")
    out = paths.driver(DRIVER)
    host_link = []
    libs = [peer_lib]
    if sys.platform == "win32":
        # build.py:157-159: the peer's soxr.lib is a /MD (dynamic CRT) static library: match it
        host_link = ["-D_DLL", "-D_MT", "-Xclang", "--dependent-lib=msvcrt", "-Xclang", "--dependent-lib=ucrt",
                     "-Xclang", "--dependent-lib=vcruntime"]
        libs += ["-Wl,/nodefaultlib:libcmt", "-Wl,/nodefaultlib:libucrt", "-Wl,/nodefaultlib:libvcruntime"]
    inc = ["-I", os.path.join(paths.peer_src, "src")]
    recipe = {"driver": DRIVER, "compiler": " ".join(prefix), "flags": FLAGS + host_link, "libs": libs, "peer": peer_recipe,
              "source_sha256": _sha256(src), "peer_lib": os.path.basename(peer_lib)}
    stamp = out + ".recipe.json"
    if not force and os.path.exists(out) and os.path.exists(stamp) and json.load(open(stamp)) == recipe:
        log(f"[soxr_probe] up to date: {out}")
        return recipe
    log(f"[build] {DRIVER} <- {' '.join(prefix)} {' '.join(FLAGS + host_link)}")
    msg = run_cc(prefix, vcvars, FLAGS + host_link + inc + [src] + libs + ["-o", out])
    if msg.strip():
        log(msg.strip())
    if not os.path.exists(out):
        raise RuntimeError(f"{out} not produced")
    json.dump(recipe, open(stamp, "w"))
    return recipe


def resolved_table(paths):
    """the closed table as the built library resolves it (`soxr_probe LIST`): {name: {precision, phase_response, ...}} plus the version"""
    r = subprocess.run([paths.driver(DRIVER), "LIST"], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"{DRIVER} LIST rc={r.returncode} {r.stderr}")
    table, version = {}, None
    for line in r.stdout.splitlines():
        parts = line.split()
        if parts[0] == "soxr_version":
            version = parts[1]
            continue
        table[parts[0]] = dict(kv.split("=") for kv in parts[1:])
    return table, version


def check_table(paths):
    """refuse unless the driver's closed table equals strict_peers.STRICT_CONFIGS; -> (resolved table, libsoxr version)"""
    table, version = resolved_table(paths)
    if set(table) != set(STRICT_CONFIGS):
        raise RuntimeError(f"soxr_probe table {sorted(table)} != strict_peers {sorted(STRICT_CONFIGS)}")
    for name, want in STRICT_CONFIGS.items():
        got = table[name]
        if float(got["precision"]) != want["precision"] or float(got["phase_response"]) != want["phase_response"]:
            raise RuntimeError(f"soxr_probe {name}: resolved {got}, strict_peers wants {want}")
    return table, version


def run_strict(paths, name, x, src, tgt):
    """one named configuration over a float64 stream -> the float64 output (the whole stream, flushed)"""
    if name not in STRICT_CONFIGS:
        raise KeyError(name)
    os.makedirs(paths.tmp_dir, exist_ok=True)
    tag = uuid.uuid4().hex[:10]
    ip, op = os.path.join(paths.tmp_dir, tag + ".sin"), os.path.join(paths.tmp_dir, tag + ".sout")
    np.asarray(x, dtype=np.float64).tofile(ip)
    try:
        r = subprocess.run([paths.driver(DRIVER), name, str(src), str(tgt), ip, op], capture_output=True, text=True)
        if r.returncode in ABORT_RCS:
            raise YardstickUnavailable(f"{DRIVER} {name} {src}->{tgt} libsoxr abort rc={r.returncode} {r.stderr.strip()}")
        if r.returncode != 0:      # any OTHER failure is a harness defect, never an absent yardstick
            raise RuntimeError(f"{DRIVER} {name} {src}->{tgt} failed with rc={r.returncode} (not the libsoxr abort): {r.stderr.strip()}")
        return np.fromfile(op, dtype=np.float64)
    finally:
        for p in (ip, op):
            if os.path.exists(p):
                os.remove(p)


# The ONLY exit codes that mean "libsoxr itself aborted": 0xC0000409 (3221226505, the Windows fail-fast / stack-buffer-overrun exit of the
# static libsoxr at VHQ minimum phase for ratios 64 and 96), and SIGABRT on POSIX (-6 from subprocess, 134 from a shell). The reason is recorded in the job file.
ABORT_RCS = (3221226505, -6, 134)


class YardstickUnavailable(RuntimeError):
    """libsoxr itself fails on this (configuration, pair): the driver process died or refused. The yardstick is then ABSENT at that pair -- recorded
    as such in the RECORD (the gtest then holds the mode to its stand-ins) (VHQ_MP aborts at ratios 96 and 64: 8 -> 768, 12 -> 768 and 11.025 -> 705.6 kHz)."""


class StrictChain(Chain):
    """chain.Chain whose run() also answers the three strict names (the native libsoxr driver); metrics.run_pair accepts it unchanged"""
    def run(self, name, x, src, tgt):
        if name in STRICT_CONFIGS:
            return run_strict(self.paths, name, x, src, tgt)
        return super().run(name, x, src, tgt)
