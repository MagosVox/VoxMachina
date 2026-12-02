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

"""Compile the bench drivers against the PRODUCTION resampler: the cascade core's translation units (every
resampler_*.cpp but the JNI lane), through the host
shim of <android/log.h>. No source is copied or forked: the drivers call the same entry point the JNI does,
voxmachina::resampler_cascade::Resampler::create. Two binaries:
  rs_probe          quality driver, the production path at the cascade's own flags (the goldens' basis)
  rs_time           cost driver, IN-PROCESS with the native libsoxr (peer_build.py; static, WITH_CR64S=OFF)
and, for the device, rs_time_arm64 (build_device_driver): the same source cross-compiled with the NDK clang, production flags
(the Release defaults -O3 -DNDEBUG; the cascade core's TUs at RESAMPLER_CASCADE_COMPILE_OPTIONS), linked against the arm64 libsoxr.
THE CASCADE'S FLAGS ARE READ, NEVER COPIED: cascade_options() takes RESAMPLER_CASCADE_COMPILE_OPTIONS from the measured tree's
app/src/main/cpp/CMakeLists.txt (the one flag site; warnings dropped), so a build from HEAD's export runs at HEAD's flags and a build
from the lever at the lever's. On an x86_64 host the FMA3 ISA is added (-mfma -mavx2, the VOX_DSD_MODULATOR_HOST_ISA_OPTIONS
precedent): the kernels' spelled std::fma then compiles to the hardware fused multiply-add, the operation arm64's fmadd / fmla
performs; -ffp-contract=off keeps every other multiply-add unfused.
THE SOVEREIGN DECIMATOR'S DRIVERS (build_dsd()): dsd_probe (quality) and dsd_time (cost, in-process with the native
libsoxr and FFmpeg's dsd.c), over the PRODUCTION dsd_decimator.cpp / dsd_modulator.cpp / dsd_oversampler.cpp, unforked. The modulator's flags are
READ from the tree's CMakeLists.txt (VOX_DSD_MODULATOR_COMPILE_OPTIONS, warnings dropped, the clang NaN flags and the host FMA ISA as the CMake
test targets add them). The decimator HAS a flag site of its own:
VOX_DSD_DECIMATOR_COMPILE_OPTIONS (-O3 -ffp-contract=off -fno-fast-math; no NaN flags), READ the same way (dec_options) and applied to the
decimator TU alone, on the host and on the arm64 device build; its multiply-adds are spelled fused in the source, so on x86_64 the host FMA ISA
(-mfma -mavx2) makes them the hardware fma, as for the Furnace. The modulator and oversampler keep the modulator's set (-O2).
Compiler: --cxx / RSBENCH_CXX, else clang++ or g++ on PATH; on Windows, else the Visual Studio LLVM clang++ run inside
vcvars64 (located through vswhere)."""
import json
import os
import platform
import re
import shutil
import subprocess
import sys

from config import EXE

HOST_ISA = ["-mfma", "-mavx2"] if platform.machine().lower() in ("amd64", "x86_64") else []


def cascade_options(paths):
    """RESAMPLER_CASCADE_COMPILE_OPTIONS of the measured tree's CMakeLists.txt, the warning flags dropped"""
    text = open(os.path.join(paths.cpp_dir, "CMakeLists.txt"), encoding="utf8").read()
    m = re.search(r"set\(RESAMPLER_CASCADE_COMPILE_OPTIONS\s+([^)]*)\)", text)
    if not m:
        raise RuntimeError("RESAMPLER_CASCADE_COMPILE_OPTIONS not found in " + paths.cpp_dir)
    return [f for f in m.group(1).split() if not f.startswith("-W")]


def host_flags(paths):
    """every host driver TU: the cascade's production options, C++20, the host FMA3 ISA"""
    return cascade_options(paths) + ["-std=c++20"] + HOST_ISA + (["-D_CRT_SECURE_NO_WARNINGS"] if sys.platform == "win32" else [])


def find_vs_clang():
    vswhere = os.path.join(os.environ.get("ProgramFiles(x86)", "C:/Program Files (x86)"),
                           "Microsoft Visual Studio", "Installer", "vswhere.exe")
    if not os.path.exists(vswhere):
        return None
    r = subprocess.run([vswhere, "-latest", "-property", "installationPath"], capture_output=True, text=True)
    root = r.stdout.strip()
    clang = os.path.join(root, "VC", "Tools", "Llvm", "x64", "bin", "clang++.exe")
    vcvars = os.path.join(root, "VC", "Auxiliary", "Build", "vcvars64.bat")
    if os.path.exists(clang) and os.path.exists(vcvars):
        return clang, vcvars
    return None


def compiler(cxx=None):
    """-> (argv prefix list, vcvars or None)"""
    cxx = cxx or os.environ.get("RSBENCH_CXX")
    if cxx:
        return [cxx], None
    for c in ("clang++", "g++"):
        if shutil.which(c):
            return [c], None
    if sys.platform == "win32":
        vs = find_vs_clang()
        if vs:
            return [vs[0]], vs[1]
    raise RuntimeError("no C++ compiler: pass --cxx or set RSBENCH_CXX")


def run_cc(prefix, vcvars, args):
    if vcvars:
        q = " ".join('"' + a + '"' for a in prefix + args)
        cmd = ["cmd", "/c", '"' + vcvars + '" >nul && ' + q]
        r = subprocess.run(" ".join(cmd[:2]) + " " + '"' + cmd[2] + '"', capture_output=True, text=True, shell=True)
    else:
        r = subprocess.run(prefix + args, capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("compile failed:\n" + r.stdout + r.stderr)
    return r.stdout + r.stderr


def driver_sources(paths, name):
    """the files a host driver is built from: its own source, the production translation units, every header of the production directory (the Engine's, the generated ones, handle_registry.h) and the host shims"""
    import glob
    files = [os.path.join(paths.src_dir, name + ".cpp")] + _prod_sources(paths)
    files += sorted(glob.glob(os.path.join(paths.cpp_dir, "*.h")))
    files += sorted(f for f in glob.glob(os.path.join(paths.src_dir, "host", "**", "*"), recursive=True) if os.path.isfile(f))
    return files


def driver_recipe(paths, name):
    """-> the recipe a driver binary is stamped with (<binary>.recipe.json, the strict_reader.dll mechanism): the flags it is built at and the SHA-256 of its sources (CR removed, so a checkout's line endings do not move it)"""
    import hashlib
    sha = hashlib.sha256()
    for f in driver_sources(paths, name):
        sha.update(os.path.relpath(f, paths.cpp_dir).replace("\\", "/").encode() + b"\0")
        sha.update(open(f, "rb").read().replace(b"\r\n", b"\n"))
    return {"driver": name, "flags": host_flags(paths), "sources_sha256": sha.hexdigest()}


def driver_stale(paths, name):
    """-> None if the driver binary exists and its stamp equals the recipe of the CURRENT sources and flags, else the reason string"""
    out = paths.driver(name)
    stamp = out + ".recipe.json"
    if not os.path.exists(out):
        return f"{name} is not built"
    if not os.path.exists(stamp):
        return f"{name} is UNSTAMPED (no {os.path.basename(stamp)}): its sources are unproven"
    have, want = json.load(open(stamp)), driver_recipe(paths, name)
    for k in ("driver", "flags", "sources_sha256"):
        if have.get(k) != want[k]:
            return f"{name} is STALE ({k} differs: stamped {str(have.get(k))[:16]}, current {str(want[k])[:16]})"
    return None


def require_fresh_driver(paths, name):
    """refuse (RuntimeError) to read through a driver binary built from other sources or flags than the tree's, or unstamped: rebuild with `bench.py build`"""
    why = driver_stale(paths, name)
    if why:
        raise RuntimeError(why + ": REBUILD it (python tools/resampler_bench/bench.py build) before reading through it")


def build_all(paths, cxx=None, log=print):
    paths.ensure_work()
    prefix, vcvars = compiler(cxx)
    inc = ["-I", paths.cpp_dir, "-I", os.path.join(paths.src_dir, "host")]
    prod = _prod_sources(paths)       # the linear-phase cascade core (modes 0 and 3) is part of the production kernel measured
    from peer_build import build_host
    peer_lib, peer_recipe = build_host(paths, log)
    peer_inc = ["-I", os.path.join(paths.peer_src, "src")]
    host_link = []
    if sys.platform == "win32":
        # the peer's soxr.lib is a /MD (dynamic CRT) static library: match it, as the clang driver defaults otherwise
        host_link = ["-D_DLL", "-D_MT", "-Xclang", "--dependent-lib=msvcrt", "-Xclang", "--dependent-lib=ucrt",
                     "-Xclang", "--dependent-lib=vcruntime"]
    targets = [
        ("rs_probe", [os.path.join(paths.src_dir, "rs_probe.cpp")], [], []),
        ("rs_time", [os.path.join(paths.src_dir, "rs_time.cpp")], host_link + peer_inc,
         [peer_lib] + (["-Wl,/nodefaultlib:libcmt", "-Wl,/nodefaultlib:libucrt", "-Wl,/nodefaultlib:libvcruntime"] if sys.platform == "win32" else [])),
    ]
    flags = host_flags(paths)
    for name, srcs, extra, libs in targets:
        out = paths.driver(name)
        log(f"[build] {name} <- {' '.join(prefix)} {' '.join(flags + extra)}")
        msg = run_cc(prefix, vcvars, flags + extra + inc + srcs + prod + libs + ["-o", out])
        if msg.strip():
            log(msg.strip())
        if not os.path.exists(out):
            raise RuntimeError(f"{out} not produced")
        json.dump(dict(driver_recipe(paths, name), compiler=" ".join(prefix)), open(out + ".recipe.json", "w"))
    return {"compiler": " ".join(prefix), "vcvars": vcvars, "flags": flags, "bin_dir": paths.bin_dir, "exe": EXE,
            "peer_host": peer_recipe}


# The shipped Release build (app/build.gradle.kts release: no flag override; the NDK toolchain's Release defaults -O3 -DNDEBUG), with the
# cascade core's per-source flags read from the tree's CMakeLists.txt (byte-pinned): cascade_options().
DEVICE_FLAGS = ["-O3", "-DNDEBUG", "-std=c++20"]
def cascade_tus(paths):
    """the cascade core's translation units: every resampler_*.cpp of the production tree but the JNI lane (CMakeLists.txt gives them
    RESAMPLER_CASCADE_COMPILE_OPTIONS per source). Globbed, so a translation unit the core grows is
    measured at its production flags without a harness edit."""
    import glob
    return sorted(os.path.basename(f) for f in glob.glob(os.path.join(paths.cpp_dir, "resampler_*.cpp"))
                  if os.path.basename(f) != "resampler_jni.cpp")


def _prod_sources(paths):
    """the production resampler translation units: the cascade core's (the JNI lane excluded)."""
    names = cascade_tus(paths)
    return [os.path.join(paths.cpp_dir, n) for n in names]


def build_device_driver(paths, log=print):
    """rs_time cross-compiled for arm64-v8a (NDK clang, android-29) against the arm64 libsoxr, every production translation unit with
    the flags it has in the shipped Release build; -> (binary path, recipe)"""
    import glob
    from peer_build import ANDROID_PLATFORM, build_device, find_ndk
    paths.ensure_work()
    lib, recipe = build_device(paths, log)
    ndk = find_ndk()
    clang = glob.glob(os.path.join(ndk, "toolchains", "llvm", "prebuilt", "*", "bin", "clang++" + EXE))[0]
    out = os.path.join(paths.bin_dir, "rs_time_arm64")
    obj_dir = os.path.join(paths.work_dir, "obj_arm64")
    os.makedirs(obj_dir, exist_ok=True)
    api = ANDROID_PLATFORM.split("-")[1]
    base = [clang, "--target=aarch64-linux-android" + api, "-I", paths.cpp_dir, "-I", os.path.join(paths.peer_src, "src")]
    objs = []
    tus = cascade_tus(paths)
    pinned = cascade_options(paths)
    for src in [os.path.join(paths.src_dir, "rs_time.cpp")] + _prod_sources(paths):
        o = os.path.join(obj_dir, os.path.basename(src) + ".o")
        flags = DEVICE_FLAGS + (pinned if os.path.basename(src) in tus else [])
        r = subprocess.run(base + flags + ["-c", src, "-o", o], capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError(f"device compile of {src} failed:\n" + r.stdout + r.stderr)
        objs.append(o)
    log(f"[build] rs_time_arm64 <- {' '.join(DEVICE_FLAGS)}; {', '.join(tus)}: {' '.join(pinned)} (NDK {os.path.basename(ndk)}, android-{api})")
    r = subprocess.run(base + ["-static-libstdc++"] + objs + [lib, "-llog", "-o", out], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("device link failed:\n" + r.stdout + r.stderr)
    return out, {"flags": DEVICE_FLAGS, "pinned_flags": pinned, "pinned_tus": list(tus),
                 "ndk": os.path.basename(ndk), "api": api, "peer": recipe}


def dsd_options(paths):
    """VOX_DSD_MODULATOR_COMPILE_OPTIONS of the measured tree's CMakeLists.txt (warnings dropped) + the clang NaN flags + the host ISA + C++20"""
    text = open(os.path.join(paths.cpp_dir, "CMakeLists.txt"), encoding="utf8").read()
    m = re.search(r"set\(VOX_DSD_MODULATOR_COMPILE_OPTIONS\s+([^)]*)\)", text)
    if not m:
        raise RuntimeError("VOX_DSD_MODULATOR_COMPILE_OPTIONS not found in " + paths.cpp_dir)
    opts = [f for f in m.group(1).split() if not f.startswith("-W")]
    return opts + ["-fhonor-nans", "-fhonor-infinities", "-std=c++20", "-g0"] + HOST_ISA +         (["-D_CRT_SECURE_NO_WARNINGS", "-D_USE_MATH_DEFINES"] if sys.platform == "win32" else [])


def _read_dec_options(paths):
    """VOX_DSD_DECIMATOR_COMPILE_OPTIONS of the measured tree's CMakeLists.txt, the warning flags dropped (dsd_decimator.cpp's per-source COMPILE_OPTIONS)"""
    text = open(os.path.join(paths.cpp_dir, "CMakeLists.txt"), encoding="utf8").read()
    m = re.search(r"set\(VOX_DSD_DECIMATOR_COMPILE_OPTIONS\s+([^)]*)\)", text)
    if not m:
        raise RuntimeError("VOX_DSD_DECIMATOR_COMPILE_OPTIONS not found in " + paths.cpp_dir)
    return [f for f in m.group(1).split() if not f.startswith("-W")]


def dec_options(paths):
    """the decimator TU on the host: its own flag site + the host FMA ISA + C++20"""
    return _read_dec_options(paths) + ["-std=c++20", "-g0"] + HOST_ISA + (["-D_CRT_SECURE_NO_WARNINGS", "-D_USE_MATH_DEFINES"] if sys.platform == "win32" else [])


def build_dsd(paths, cxx=None, log=print):
    """dsd_probe + dsd_time against the PRODUCTION decimator / modulator and the pinned peers; -> the recipe"""
    from peer_build import build_ffmpeg_dsd, build_host
    paths.ensure_work()
    prefix, vcvars = compiler(cxx)
    peer_lib, peer_recipe = build_host(paths, log)
    ff_objs, ff_shim, ff_recipe = build_ffmpeg_dsd(paths, prefix, vcvars, log)
    flags = dsd_options(paths)
    inc = ["-I", paths.cpp_dir, "-I", os.path.join(paths.ffmpeg_src, "libavcodec"), "-I", ff_shim, "-I", os.path.join(paths.peer_src, "src")]
    dec_flags = dec_options(paths)
    obj_dir = os.path.join(paths.work_dir, "obj_host_dsd")
    os.makedirs(obj_dir, exist_ok=True)
    mod = [os.path.join(paths.cpp_dir, n) for n in ("dsd_modulator.cpp", "dsd_oversampler.cpp")]
    host_link, peer_link = [], [peer_lib]
    if sys.platform == "win32":
        # the peer's soxr.lib is a /MD (dynamic CRT) static library: match it, as the clang driver defaults otherwise
        host_link = ["-D_DLL", "-D_MT", "-Xclang", "--dependent-lib=msvcrt", "-Xclang", "--dependent-lib=ucrt", "-Xclang", "--dependent-lib=vcruntime"]
        peer_link += ["-Wl,/nodefaultlib:libcmt", "-Wl,/nodefaultlib:libucrt", "-Wl,/nodefaultlib:libvcruntime"]
    # dsd_candidates.cpp (the candidate shapes' prototype kernels, bench only) is compiled with the decimator above
    targets = [("dsd_probe", [os.path.join(paths.src_dir, "dsd_probe.cpp")] + mod, [], []),
               ("dsd_time", [os.path.join(paths.src_dir, "dsd_time.cpp")], host_link, peer_link)]
    for name, srcs, extra, libs in targets:
        out = paths.driver(name)
        dec_objs = []      # the decimator TU (and the bench-only candidates) at the DECIMATOR's flags, compiled per driver so the CRT choice (extra) matches the link
        for src in (os.path.join(paths.cpp_dir, "dsd_decimator.cpp"), os.path.join(paths.src_dir, "dsd_candidates.cpp")):
            o = os.path.join(obj_dir, name + "." + os.path.basename(src) + ".o")
            log(f"[build] {os.path.basename(src)} ({name}) <- {' '.join(prefix)} {' '.join(dec_flags + extra)}")
            msg = run_cc(prefix, vcvars, dec_flags + extra + inc + ["-c", src, "-o", o])
            if msg.strip():
                log(msg.strip())
            dec_objs.append(o)
        log(f"[build] {name} <- {' '.join(prefix)} {' '.join(flags + extra)}")
        msg = run_cc(prefix, vcvars, flags + extra + inc + srcs + dec_objs + ff_objs + libs + ["-o", out])
        if msg.strip():
            log(msg.strip())
        if not os.path.exists(out):
            raise RuntimeError(f"{out} not produced")
    return {"compiler": " ".join(prefix), "vcvars": vcvars, "flags": flags, "decimator_flags": dec_flags, "bin_dir": paths.bin_dir, "exe": EXE, "peer_host": peer_recipe,
            "ffmpeg": ff_recipe}


def dsd_device_options(paths):
    """the decimator's flags as they MIRROR the shipped Release build (not the shipped command: no -fPIC / stack protector / fortify): the NDK toolchain's Release defaults (-O3 -DNDEBUG, c++_static, gnu++20 from CMAKE_CXX_STANDARD 20)
    followed by dsd_decimator.cpp's per-source COMPILE_OPTIONS = VOX_DSD_DECIMATOR_COMPILE_OPTIONS (read from the tree's CMakeLists.txt, warnings dropped; the
    decimator's own flag site). The per-source options come AFTER the Release defaults and so win, as in the app's build. -> (default flags, pinned flags)"""
    pinned = _read_dec_options(paths)
    return ["-O3", "-DNDEBUG", "-std=gnu++20"], pinned


def build_dsd_device(paths, log=print):
    """dsd_time cross-compiled for arm64-v8a (NDK clang, android-29, libc++ static): the SAME dsd_time.cpp over the PRODUCTION dsd_decimator.cpp at its shipped
    Release flags, against the arm64 libsoxr (peer_build.build_device). FFmpeg is not built for arm64 at all: the device leg is ENG vs VHQ only, so dsd_time.cpp is
    compiled with -DDSD_TIME_NO_FFM (its FFM unit and dsd.h compiled out, --no-ffm implied). -> (binary path, recipe)"""
    import glob
    from peer_build import ANDROID_PLATFORM, build_device, find_ndk
    paths.ensure_work()
    lib, recipe = build_device(paths, log)
    ndk = find_ndk()
    bindir = glob.glob(os.path.join(ndk, "toolchains", "llvm", "prebuilt", "*", "bin"))[0]
    cxx = os.path.join(bindir, "clang++" + EXE)
    api = ANDROID_PLATFORM.split("-")[1]
    tgt = "--target=aarch64-linux-android" + api
    obj_dir = os.path.join(paths.work_dir, "obj_arm64_dsd")
    os.makedirs(obj_dir, exist_ok=True)
    default, pinned = dsd_device_options(paths)
    inc = ["-I", paths.cpp_dir, "-I", os.path.join(paths.peer_src, "src")]
    jobs = []        # (compiler, flags, source)
    for name in ("dsd_decimator.cpp",):                       # the production unit: Release defaults + its per-source options
        jobs.append((cxx, default + pinned, os.path.join(paths.cpp_dir, name)))
    jobs.append((cxx, default + pinned, os.path.join(paths.src_dir, "dsd_candidates.cpp")))     # bench-only (the candidate prototypes), same flags as the host build
    jobs.append((cxx, default + ["-DDSD_TIME_NO_FFM"], os.path.join(paths.src_dir, "dsd_time.cpp")))     # the driver itself: Release defaults, the FFM unit compiled out
    objs = []
    for comp, flags, src in jobs:
        o = os.path.join(obj_dir, os.path.basename(src) + ".o")
        r = subprocess.run([comp, tgt] + inc + flags + ["-c", src, "-o", o], capture_output=True, text=True)
        if r.returncode != 0:
            raise RuntimeError(f"device compile of {src} failed:\n" + r.stdout + r.stderr)
        objs.append(o)
    out = os.path.join(paths.bin_dir, "dsd_time_arm64")
    log(f"[build] dsd_time_arm64 <- default {' '.join(default)}; dsd_decimator.cpp: {' '.join(pinned)} (NDK {os.path.basename(ndk)}, android-{api}, libc++ static)")
    r = subprocess.run([cxx, tgt, "-static-libstdc++"] + objs + [lib, "-llog", "-o", out], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError("device link failed:\n" + r.stdout + r.stderr)
    return out, {"flags": default, "pinned_flags": pinned, "pinned_tus": ["dsd_decimator.cpp"], "ndk": os.path.basename(ndk), "api": api,
                 "stl": "c++_static (-static-libstdc++)", "peer": recipe}
