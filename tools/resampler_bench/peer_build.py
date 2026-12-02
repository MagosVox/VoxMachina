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

"""The NATIVE peer leg: libsoxr at the PINNED
commit, built twice from source with CMake, both static, no LSR bindings, no OpenMP, tests and examples off.

  HOST   HOST_FLAGS: -O2 -DNDEBUG -ffp-contract=off -fno-fast-math (pinned; the peer is not rebuilt to follow the Engine's -O3
         with the FMA3 ISA, build.py host_flags()), WITH_CR64S=OFF. With the AVX cr64s engine off, libsoxr VHQ
         runs its scalar C cr64 engine, the like-for-like proxy of what it is on arm64 (on x86 python-soxr's VHQ is a 4-lane
         AVX engine, so a host ratio against it measures lane width, not the algorithm). Compiler: the Visual Studio LLVM clang.
  DEVICE arm64-v8a with the NDK toolchain file, android-29, Release with the upstream/toolchain defaults (-O3): the peer as it
         would ship. libsoxr's x86 SIMD engines do not exist there; VHQ is the scalar C cr64 engine.

The source is fetched by `git clone` of PEER_REPO into <work>/peer-untrusted/soxr (gitignored build/), `git checkout` of
PEER_COMMIT, and the checked-out HEAD is VERIFIED against the pin: a mismatch (or a dirty tree) refuses to proceed. The source
is untrusted data: it is never a working directory (every CMake call passes -S / -B), and nothing in it is run except the
CMake build the harness asked for. The build trees live on a short path (Paths.peer_build).

THE FFMPEG YARDSTICK: the DSD -> PCM decimator is benched against FFmpeg's
ff_dsd2pcm_translate (libavcodec/dsd.c). The same discipline: `git clone --depth 1 --branch n7.1` into <work>/peer-untrusted/ffmpeg (gitignored
build/), HEAD VERIFIED against FFMPEG_COMMIT (the full sha) and the tag by `git describe --exact-match`, a modified tree refused; ONLY
libavcodec/dsd.c is compiled (with the shim headers of src/ffmpeg_shim/, written for this bench, which stand in for libavutil), to an object
that exists inside the bench drivers alone. It is never vendored, never committed, never linked into the app or any production CMake target."""
import glob
import json
import os
import shutil
import subprocess
import sys

from config import FFMPEG_COMMIT, FFMPEG_REPO, FFMPEG_TAG, PEER_COMMIT, PEER_REPO

HOST_FLAGS = "-O2 -DNDEBUG -ffp-contract=off -fno-fast-math"
COMMON = ["-DBUILD_SHARED_LIBS=OFF", "-DBUILD_TESTS=OFF", "-DBUILD_EXAMPLES=OFF", "-DWITH_OPENMP=OFF", "-DWITH_LSR_BINDINGS=OFF"]
ANDROID_PLATFORM = "android-29"


def sdk_root():
    for k in ("ANDROID_SDK_ROOT", "ANDROID_HOME"):
        if os.environ.get(k) and os.path.isdir(os.environ[k]):
            return os.environ[k]
    guess = os.path.join(os.environ.get("LOCALAPPDATA", os.path.expanduser("~")), "Android", "Sdk")
    if os.path.isdir(guess):
        return guess
    raise RuntimeError("Android SDK not found: set ANDROID_SDK_ROOT")


def find_ndk(sdk=None):
    """the newest 28.x NDK under the SDK (the engine's NDK is 28.2)"""
    sdk = sdk or sdk_root()
    cands = sorted(glob.glob(os.path.join(sdk, "ndk", "28.*")))
    if not cands:
        raise RuntimeError("NDK 28.x not found under " + sdk)
    return cands[-1]


def find_cmake(sdk=None):
    """-> (cmake, ninja): the SDK's cmake bundle (it carries ninja), else PATH"""
    sdk = sdk or sdk_root()
    exe = ".exe" if sys.platform == "win32" else ""
    for d in sorted(glob.glob(os.path.join(sdk, "cmake", "*", "bin")), reverse=True):
        c, n = os.path.join(d, "cmake" + exe), os.path.join(d, "ninja" + exe)
        if os.path.exists(c) and os.path.exists(n):
            return c, n
    c, n = shutil.which("cmake"), shutil.which("ninja")
    if c and n:
        return c, n
    raise RuntimeError("cmake + ninja not found")


def _git(args, cwd=None):
    r = subprocess.run(["git"] + args, capture_output=True, text=True, cwd=cwd)
    if r.returncode != 0:
        raise RuntimeError("git " + " ".join(args) + " failed:\n" + r.stdout + r.stderr)
    return r.stdout.strip()


def fetch(paths, log=print):
    """clone (if absent), check out the pin, VERIFY it; -> the full commit hash. Refuses on mismatch or a modified tree."""
    src = paths.peer_src
    if not os.path.isdir(os.path.join(src, ".git")):
        os.makedirs(os.path.dirname(src), exist_ok=True)
        log(f"[peer] git clone {PEER_REPO} -> {src}")
        _git(["clone", "--quiet", PEER_REPO, src])
    head = _git(["rev-parse", "HEAD"], cwd=src)
    if head != PEER_COMMIT:
        log(f"[peer] checkout {PEER_COMMIT} (HEAD was {head[:12]})")
        _git(["checkout", "--quiet", PEER_COMMIT], cwd=src)
        head = _git(["rev-parse", "HEAD"], cwd=src)
    if head != PEER_COMMIT:      # the FULL sha, compared exactly (a prefix is not a pin)
        raise RuntimeError(f"peer commit mismatch: HEAD {head}, pin {PEER_COMMIT}; refusing to proceed")
    if _git(["status", "--porcelain"], cwd=src):
        raise RuntimeError("peer source tree is modified; refusing to proceed")
    log(f"[peer] libsoxr source verified at {head}")
    return head


def _run_logged(argv_or_cmd, log_path, shell=False, what=""):
    r = subprocess.run(argv_or_cmd, capture_output=True, text=True, shell=shell)
    with open(log_path, "a", encoding="utf8") as fh:
        fh.write((r.stdout or "") + (r.stderr or ""))
    if r.returncode != 0:
        tail = "\n".join(((r.stdout or "") + (r.stderr or "")).splitlines()[-30:])
        raise RuntimeError(f"{what} failed (see {log_path}):\n{tail}")


def build_host(paths, log=print, force=False):
    """-> (static library path, recipe dict)"""
    from build import find_vs_clang
    head = fetch(paths, log)
    sdk = sdk_root()
    cmake, ninja = find_cmake(sdk)
    out = os.path.join(paths.peer_build, "host")
    lib = os.path.join(out, "src", "soxr.lib" if sys.platform == "win32" else "libsoxr.a")
    recipe = {"leg": "host", "commit": head, "flags": HOST_FLAGS, "WITH_CR64S": "OFF", "cmake_build_type": "Release",
              "options": COMMON}
    if sys.platform == "win32":
        vs = find_vs_clang()
        if not vs:
            raise RuntimeError("Visual Studio LLVM clang not found")
        recipe["compiler"] = vs[0]
    stamp = os.path.join(out, "recipe.json")
    if not force and os.path.exists(lib) and os.path.exists(stamp) and json.load(open(stamp)) == recipe:
        log(f"[peer] host build up to date: {lib}")
        return lib, recipe
    shutil.rmtree(out, ignore_errors=True)
    os.makedirs(paths.peer_build, exist_ok=True)
    cfg = [cmake, "-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=" + ninja, "-DCMAKE_BUILD_TYPE=Release",
           "-DCMAKE_C_FLAGS_RELEASE=" + HOST_FLAGS, "-DWITH_CR64S=OFF"] + COMMON
    if sys.platform == "win32":
        cfg.append("-DCMAKE_C_COMPILER=" + recipe["compiler"].replace("clang++.exe", "clang.exe").replace("\\", "/"))
    cfg += ["-S", paths.peer_src, "-B", out]
    bld = [cmake, "--build", out]
    logp = os.path.join(paths.peer_build, "host.log")
    open(logp, "w").close()
    log(f"[peer] configuring + building the HOST leg ({HOST_FLAGS}, WITH_CR64S=OFF) -> {out}")
    if sys.platform == "win32":
        q = lambda a: " ".join('"' + x + '"' for x in a)
        bat = os.path.join(paths.peer_build, "host_build.bat")
        with open(bat, "w") as fh:
            fh.write('@echo off\ncall "' + vs[1] + '" >nul\n' + q(cfg) + "\nif errorlevel 1 exit /b 1\n" + q(bld) + "\nexit /b %errorlevel%\n")
        _run_logged(["cmd", "/c", bat], logp, what="host libsoxr build")
    else:
        _run_logged(cfg, logp, what="host libsoxr configure")
        _run_logged(bld, logp, what="host libsoxr build")
    if not os.path.exists(lib):
        raise RuntimeError(lib + " not produced")
    json.dump(recipe, open(stamp, "w"))
    return lib, recipe


def build_device(paths, log=print, force=False):
    """-> (static library path, recipe dict): arm64-v8a, NDK toolchain file, android-29, Release (-O3, the toolchain's/upstream's defaults)"""
    head = fetch(paths, log)
    sdk = sdk_root()
    ndk = find_ndk(sdk)
    cmake, ninja = find_cmake(sdk)
    out = os.path.join(paths.peer_build, "arm64")
    lib = os.path.join(out, "src", "libsoxr.a")
    recipe = {"leg": "device", "commit": head, "ndk": os.path.basename(ndk), "abi": "arm64-v8a", "platform": ANDROID_PLATFORM,
              "cmake_build_type": "Release", "flags": "NDK toolchain Release defaults (-O3 -DNDEBUG); upstream options", "options": COMMON}
    stamp = os.path.join(out, "recipe.json")
    if not force and os.path.exists(lib) and os.path.exists(stamp) and json.load(open(stamp)) == recipe:
        log(f"[peer] device build up to date: {lib}")
        return lib, recipe
    shutil.rmtree(out, ignore_errors=True)
    os.makedirs(paths.peer_build, exist_ok=True)
    cfg = [cmake, "-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=" + ninja,
           "-DCMAKE_TOOLCHAIN_FILE=" + os.path.join(ndk, "build", "cmake", "android.toolchain.cmake"),
           "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=" + ANDROID_PLATFORM, "-DCMAKE_BUILD_TYPE=Release"] + COMMON + \
          ["-S", paths.peer_src, "-B", out]
    logp = os.path.join(paths.peer_build, "arm64.log")
    open(logp, "w").close()
    log(f"[peer] configuring + building the DEVICE leg (arm64-v8a, {ANDROID_PLATFORM}, Release) -> {out}")
    _run_logged(cfg, logp, what="device libsoxr configure")
    _run_logged([cmake, "--build", out], logp, what="device libsoxr build")
    if not os.path.exists(lib):
        raise RuntimeError(lib + " not produced")
    json.dump(recipe, open(stamp, "w"))
    return lib, recipe


# ---------------------------------------------------------------- the FFmpeg yardstick (a bench-only object)
def fetch_ffmpeg(paths, log=print):
    """clone (if absent) the pinned tag, VERIFY commit and tag; -> the full commit hash. Refuses on mismatch or a modified tree."""
    src = paths.ffmpeg_src
    if not os.path.isdir(os.path.join(src, ".git")):
        os.makedirs(os.path.dirname(src), exist_ok=True)
        log(f"[peer] git clone --depth 1 --branch {FFMPEG_TAG} {FFMPEG_REPO} -> {src}")
        _git(["clone", "--quiet", "--depth", "1", "--branch", FFMPEG_TAG, FFMPEG_REPO, src])
    head = _git(["rev-parse", "HEAD"], cwd=src)
    if head != FFMPEG_COMMIT:      # the FULL sha, compared exactly
        raise RuntimeError(f"FFmpeg commit mismatch: HEAD {head}, pin {FFMPEG_COMMIT} ({FFMPEG_TAG}); refusing to proceed")
    tag = _git(["describe", "--tags", "--exact-match"], cwd=src)
    if tag != FFMPEG_TAG:
        raise RuntimeError(f"FFmpeg HEAD is tagged {tag!r}, pin {FFMPEG_TAG!r}; refusing to proceed")
    if _git(["status", "--porcelain"], cwd=src):
        raise RuntimeError("FFmpeg source tree is modified; refusing to proceed")
    log(f"[peer] FFmpeg source verified: tag {tag}, commit {head}")
    return head


def c_compiler(prefix):
    """the C compiler beside a C++ one: clang++ -> clang, g++ -> gcc (dsd.c is C)"""
    return [a.replace("clang++", "clang").replace("g++", "gcc") for a in prefix]


def build_ffmpeg_dsd(paths, prefix, vcvars, log=print):
    """compile libavcodec/dsd.c (+ the shim's ff_reverse table) to objects under <work>/obj_ffmpeg; -> (objects, shim include dir, recipe).
    `prefix`, `vcvars` are build.compiler()'s."""
    from build import run_cc
    head = fetch_ffmpeg(paths, log)
    shim = os.path.join(paths.src_dir, "ffmpeg_shim")
    obj_dir = os.path.join(paths.work_dir, "obj_ffmpeg")
    os.makedirs(obj_dir, exist_ok=True)
    cc = c_compiler(prefix)
    flags = ["-O2", "-I", shim] + (["-D_CRT_SECURE_NO_WARNINGS"] if sys.platform == "win32" else [])
    objs = []
    for src in (os.path.join(paths.ffmpeg_src, "libavcodec", "dsd.c"), os.path.join(shim, "libavutil", "reverse.c")):
        o = os.path.join(obj_dir, os.path.basename(src) + ".o")
        run_cc(cc, vcvars, flags + ["-c", src, "-o", o])
        objs.append(o)
    log(f"[build] FFmpeg {FFMPEG_TAG} dsd.c -> {obj_dir} ({' '.join(cc)} {' '.join(flags)})")
    return objs, shim, {"tag": FFMPEG_TAG, "commit": head, "sources": ["libavcodec/dsd.c"], "flags": flags, "compiler": " ".join(cc)}


def cmd_peer_build(paths, which="both", force=False):
    if which in ("host", "both"):
        build_host(paths, force=force)
    if which in ("device", "both"):
        build_device(paths, force=force)
    if which in ("ffmpeg", "dsd"):         # the Sovereign Decimator's yardstick: fetch + verify (the compile rides `bench.py dsd-build`)
        fetch_ffmpeg(paths)
    return True


if __name__ == "__main__":
    from config import Paths
    cmd_peer_build(Paths(), sys.argv[1] if len(sys.argv) > 1 else "both")
