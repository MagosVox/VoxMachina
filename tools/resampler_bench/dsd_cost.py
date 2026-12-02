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

"""Cost of the Sovereign Decimator. The Furnace's protocol (cost.py) applied to a 1-bit decimator, in ONE
native process (src/dsd_time.cpp, a sibling of rs_time.cpp), no Python in any timed loop:
  * ns per OUTPUT sample per channel (mono), the same random bit stream through three units, DSD_REFILL_BYTES (4096) bytes per channel per call (the production refill):
      ENG  the production MultiStageDsdDecimator (float32 face);
      VHQ  native libsoxr VHQ at the pinned commit (peer_build.py: static, WITH_CR64S=OFF, the scalar engine; the Furnace's host leg),
           decimating the +-1 float32 stream (bits -> float expansion untimed: favours VHQ, declared);
      FFM  FFmpeg n7.1 ff_dsd2pcm_translate /8 (pinned tag, peer_build.fetch_ffmpeg), then libsoxr VHQ / (R/8) above ratio 8, as FFmpeg's players run it;
  * one pinned core; N interleaved rounds (ENG, VHQ, FFM once each per round), a 300 ms memory-streaming warm-up spin before a rate's first run;
    the Furnace's output rule (warmed alike, queued output drained inside the region and counted, creation timed apart);
  * the statistic is the RATIO OF MEDIANS: median over the N ENG runs / median over the N peer runs. A ratio above 1.0 is a miss: no tolerance
    band. Both ratios are recorded;
  * timing is serial and single-core by construction (the quality jobs use the pool; nothing else runs while this does).
This host figure is a proxy on x86; libsoxr here is the scalar C engine, python-soxr's x86 VHQ is the AVX one."""
import json
import os
import statistics
import subprocess
import time

from config import DSD_REFILL_BYTES, FFMPEG_COMMIT, FFMPEG_TAG, PEER_COMMIT
from pairs import DSD_SET

PROTOCOL = ("ratio of medians over N interleaved rounds on one pinned core; mono float32; 4096-byte chunks (the production refill); ENG = the "
            "production MultiStageDsdDecimator, VHQ = native libsoxr VHQ (C API, SOXR_FLOAT32_I both ways, one soxr_process per chunk of 32768 "
            "+-1 samples, expansion untimed), FFM = FFmpeg n7.1 ff_dsd2pcm_translate /8 (+ libsoxr VHQ above ratio 8); one native process, no Python "
            "in any loop; the Furnace's output rule (warmed alike, queued output drained inside the region and counted, creation and first call "
            "timed apart); 300 ms memory-streaming warm-up spin per rate; no tolerance band")


def _med(v):
    return float(statistics.median(v))


def write_rates_file(path, rates=DSD_SET):
    with open(path, "w", newline="\n") as fh:
        for _, fs, fo in rates:
            fh.write(f"{fs // fo} {fo}\n")


def run_cost(paths, rounds, out_target, core, log=print, channels=1, only=None, cand=None, pattern="random"):
    """-> the baseline document (baseline/dsd_cost.json). `channels` N: ENG is ONE planar N-channel call per refill and its ns is per output sample
    PER CHANNEL; VHQ / FFM stay one mono run (N independent mono runs cost N x the mono figure: the per-channel peer figure is the mono figure).
    `only`: a rate name of DSD_SET (a live reading of that rate alone). `cand`: a plan file: ENG is then the plan's cascade
    (src/dsd_candidates.cpp, its shipping float32 face), every other line of the protocol unchanged."""
    paths.ensure_work()
    rates = [r for r in DSD_SET if only in (None, r[0])]
    pf = os.path.join(paths.tmp_dir, "dsd_cost_rates.txt")
    write_rates_file(pf, rates)
    t0 = time.time()
    proc = subprocess.Popen([paths.driver("dsd_time"), pf, str(rounds), str(out_target), str(core), "--channels", str(channels)]
                            + (["--cand", cand] if cand else []) + (["--pattern", pattern] if pattern != "random" else []),
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    rows = []
    for ln in proc.stdout:
        ln = ln.strip()
        if not ln.startswith("{"):
            continue
        raw = json.loads(ln)
        row = {"ratio": raw["ratio"], "fo": raw["fo"], "rounds": raw["rounds"], "out_samples": raw["out_samples"], "core": raw["core"]}
        for u in ("ENG", "VHQ", "FFM"):
            row[u] = {"ns_median": _med(raw[u]["ns_runs"]), "ns_runs": raw[u]["ns_runs"], "out_samples_produced_median": _med(raw[u]["out_runs"]),
                      "aux_ms_median": _med(raw[u].get("create_ms_runs") or raw[u].get("first_call_ms_runs"))}
        row["ratio_ENG_VHQ"] = row["ENG"]["ns_median"] / row["VHQ"]["ns_median"]
        row["ratio_ENG_FFM"] = row["ENG"]["ns_median"] / row["FFM"]["ns_median"]
        row["ratio_FFM_VHQ"] = row["FFM"]["ns_median"] / row["VHQ"]["ns_median"]
        rows.append(row)
        log(f"[dsd-cost] R={row['ratio']:<3d} ENG {row['ENG']['ns_median']:8.2f} ns  VHQ {row['VHQ']['ns_median']:8.2f} ns  "
            f"FFM {row['FFM']['ns_median']:8.2f} ns | ENG/VHQ {row['ratio_ENG_VHQ']:.3f}  ENG/FFM {row['ratio_ENG_FFM']:.3f}")
    err = proc.stderr.read()
    if proc.wait() != 0 or len(rows) != len(rates):
        raise RuntimeError(f"dsd_time rc={proc.returncode}, {len(rows)}/{len(rates)} rates\n{err}")
    from build import dsd_options
    from peer_build import HOST_FLAGS
    by = {}
    for (n, fs, fo), row in zip(rates, rows):
        by[n] = row
    return {"protocol": PROTOCOL, "leg": "host proxy (informational; the verdict leg is the device's)", "runs": rounds, "out_samples_per_run": out_target,
            "core": core, "dtype": "float32", "channels": channels, "chunk_bytes": DSD_REFILL_BYTES,
            "peers": {"VHQ": f"libsoxr VHQ, native C API, commit {PEER_COMMIT} (peer_build.py), static, WITH_CR64S=OFF, {HOST_FLAGS}",
                      "FFM": f"FFmpeg {FFMPEG_TAG} ({FFMPEG_COMMIT}) libavcodec/dsd.c ff_dsd2pcm_translate, bench-only object; above ratio 8 + the same libsoxr VHQ"},
            "engine_flags": " ".join(dsd_options(paths)), "wall_seconds": round(time.time() - t0, 1), "rates": by}


def lut_floor(paths, groups, rounds, outputs, core):
    """ns per byte-LUT lookup of a direct FIR window of `groups` groups (src/dsd_time.cpp `lut`): the kernel floor of the feasibility bound.
    -> the median over `rounds` runs"""
    r = subprocess.run([paths.driver("dsd_time"), "lut", str(groups), str(rounds), str(outputs), str(core)], capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"dsd_time lut rc={r.returncode} {r.stderr}")
    line = next(ln for ln in r.stdout.splitlines() if ln.startswith("{"))
    return _med(json.loads(line)["ns_per_lookup_runs"])


def ensure_driver_fresh(paths, log=lambda s: None):
    """Stale-driver hazard: a live cost read through a dsd_time built from OLDER sources than the tree measures a different unit. If the driver is missing or
    older than any source it was built from (the decimator, its generated plans, the driver, the harness shim and refill constant), it is REBUILT (build.build_dsd)."""
    drv = paths.driver("dsd_time")
    srcs = [os.path.join(paths.cpp_dir, n) for n in ("dsd_decimator.cpp", "dsd_decimator.h", "dsd_decimator_plans.generated.h", "CMakeLists.txt")]  # CMakeLists: the decimator's flags (build._read_dec_options)
    srcs += [os.path.join(paths.src_dir, n) for n in ("dsd_time.cpp", "dsd_refill.h", "dsd_candidates.cpp", "dsd_candidates.h")]
    shim = os.path.join(paths.src_dir, "ffmpeg_shim")
    for root, _, files in os.walk(shim):
        srcs += [os.path.join(root, f) for f in files]
    newest = max(os.path.getmtime(s) for s in srcs if os.path.exists(s))
    if not os.path.exists(drv) or os.path.getmtime(drv) < newest:
        log("[dsd-cost-live] dsd_time is older than its sources: rebuilding (bench.py dsd-build)")
        from build import build_dsd
        build_dsd(paths, log=lambda s: log(str(s)[:200]))
        if not os.path.exists(drv) or os.path.getmtime(drv) < newest:
            raise RuntimeError("dsd_time is still older than its sources after the rebuild: refusing to read a cost through a stale driver")


LIVE_ROUNDS = 7                  # dsd-cost-live: interleaved rounds (the ratio of medians is over these)
LIVE_INPUT_BYTES = 16 << 20      # dsd-cost-live: DSD bytes per channel per timed run, the same at every rate (outputs = this / (R / 8)); ~10-20 s at DSD64


def live_line(paths, rate, channels=1, rounds=LIVE_ROUNDS, core=None, log=lambda s: None, cand=None, pattern="random"):
    """dsd-cost-live: ENG / VHQ / FFM interleaved through dsd_time on the pinned core at the PRODUCTION chunking (DSD_REFILL_BYTES = 4096 bytes per
    channel per call), ENG as ONE planar `channels`-channel call, ns per output sample per channel (peers: the mono figure, declared above).
    -> (the machine-readable line, the row). The line is exactly
        ENG_NS=<x> VHQ_NS=<y> FFM_NS=<z> ENG_VHQ=<r1> ENG_FFM=<r2>
    (ns: medians over the rounds; r1, r2: ratio of medians, above 1.0 a miss)."""
    core = (os.cpu_count() or 2) - 1 if core is None else core
    ratio = next(fs // fo for n, fs, fo in DSD_SET if n == rate)
    out_target = LIVE_INPUT_BYTES // (ratio // 8) // channels         # frames per run: N channels keep the wall time of the mono reading
    ensure_driver_fresh(paths, log)
    doc = run_cost(paths, rounds, out_target, core, log=log, channels=channels, only=rate, cand=cand, pattern=pattern)
    row = doc["rates"][rate]
    line = (f"ENG_NS={row['ENG']['ns_median']:.3f} VHQ_NS={row['VHQ']['ns_median']:.3f} FFM_NS={row['FFM']['ns_median']:.3f} "
            f"ENG_VHQ={row['ratio_ENG_VHQ']:.4f} ENG_FFM={row['ratio_ENG_FFM']:.4f}")
    return line, row


DEVICE_PATTERNS = ("random", "idle")      # the input bytes: random, and the DSD transport idle (every byte 0x69)
DEVICE_ROUNDS = 7
DEVICE_LATENCY_RUNS = 31


def _stats(v):
    s = sorted(v)
    return {"median": float(statistics.median(s)), "worst": float(s[-1]), "best": float(s[0]), "runs": v}


def _device_run(adb, serial, argv, tag, expect, tmp_dir, log, poll_s=15, max_wall_s=2 * 3600, stall_s=1800):
    """run `dsd_time_arm64 <argv>` DETACHED on the phone (nohup, a log, a DONE sentinel; the USB link is not trusted for hours), wait through
    cost._device_wait (fails loud on an error word, a driver gone without DONE, `stall_s` without a new row, or `max_wall_s` in all), pull;
    -> the parsed JSON objects, one per line. `expect`: how many objects the run owes."""
    import cost
    d = cost.DEVICE_DIR
    cost._adb(adb, serial, "shell", f"rm -f {d}/dsd_{tag}.log {d}/dsd_{tag}.err")
    subprocess.Popen([adb, "-s", serial, "shell", f"cd {d} && exec nohup ./dsd_time_arm64 {argv} > dsd_{tag}.log 2> dsd_{tag}.err < /dev/null"],
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    cost._device_wait(adb, serial, f"dsd_{tag}", "dsd_time_arm64", expect, "rows", ("usage", "refused", "cannot", "failed", "no output"),
                      poll_s, max_wall_s, stall_s, log)
    local = os.path.join(tmp_dir, f"dsd_{tag}.log")
    cost._adb(adb, serial, "pull", f"{d}/dsd_{tag}.log", local)
    rows = [json.loads(ln) for ln in open(local, encoding="utf8").read().splitlines() if ln.startswith("{")]
    if len(rows) != expect:
        raise RuntimeError(f"device log {tag} has {len(rows)} of {expect} rows")
    return rows


def big_core(adb, serial):
    """the core with the highest cpuinfo_max_freq (the device's prime core); ties -> the highest index"""
    import cost
    out = cost._adb(adb, serial, "shell", "for f in /sys/devices/system/cpu/cpu[0-9]*/cpufreq/cpuinfo_max_freq; do echo $f $(cat $f); done")
    best = (-1, -1)
    for ln in out.splitlines():
        p = ln.split()
        if len(p) == 2 and p[1].isdigit():
            idx = int(p[0].split("/cpufreq")[0].split("/cpu")[-1])
            best = max(best, (int(p[1]), idx))
    if best[1] < 0:
        raise RuntimeError("no cpufreq max frequencies readable: pass --core")
    return best[1]


def install_device_driver(paths, adb, serial, log):
    import cost
    from build import build_dsd_device
    drv, recipe = build_dsd_device(paths, log)
    cost._adb(adb, serial, "shell", f"mkdir -p {cost.DEVICE_DIR}")
    cost._adb(adb, serial, "push", drv, f"{cost.DEVICE_DIR}/dsd_time_arm64")
    cost._adb(adb, serial, "shell", f"chmod 755 {cost.DEVICE_DIR}/dsd_time_arm64")
    return recipe


def run_device(paths, serial, core, rounds, channels, input_bytes, do=("cost", "latency"), latency_runs=DEVICE_LATENCY_RUNS, only=None, log=print):
    """-> the device measurement document: ENG vs native VHQ per output sample per channel at every rate, random and idle input, interleaved rounds on one
    pinned core (the dsd-cost-live protocol, FFmpeg skipped); and the construction / first-frame latencies. Never the host baseline."""
    import cost
    from config import PEER_COMMIT
    adb = cost.adb_path()
    paths.ensure_work()
    recipe = install_device_driver(paths, adb, serial, log)
    core = big_core(adb, serial) if core is None else core
    props = cost._device_props(adb, serial, core)
    rates = [r for r in DSD_SET if only in (None, r[0])]
    pf = os.path.join(paths.tmp_dir, "dsd_device_rates.txt")
    write_rates_file(pf, rates)
    cost._adb(adb, serial, "push", pf, f"{cost.DEVICE_DIR}/dsd_rates.txt")
    log(f"[dsd-device-cost] {props['model']} ({serial}), core {core}, {len(rates)} rates, {channels} ch, {rounds} rounds, patterns {DEVICE_PATTERNS}")
    t0 = time.time()
    doc = {"protocol": PROTOCOL + "; DEVICE leg: arm64-v8a NDK; FFmpeg skipped (--no-ffm); ENG is ONE planar " + str(channels) +
           "-channel call per refill (ns per output sample per channel), VHQ the mono figure; input bytes per channel per run fixed, outputs = input / (R / 8) frames",
           "leg": "device (the I11 / L2 verdict leg)", "device_label": props["model"], "device": props, "core": core, "channels": channels, "rounds": rounds,
           "input_bytes_per_channel": input_bytes, "chunk_bytes": DSD_REFILL_BYTES,
           "engine_flags": " ".join(recipe["flags"]) + "; " + ", ".join(recipe["pinned_tus"]) + ": " + " ".join(recipe["pinned_flags"]) +
                           f" (NDK {recipe['ndk']}, android-{recipe['api']}, {recipe['stl']})",
           "peer": f"libsoxr VHQ, native C API, commit {PEER_COMMIT}, static, arm64-v8a NDK {recipe['peer']['ndk']} {recipe['peer']['platform']} Release (-O3), scalar C engine"}
    if "cost" in do:
        doc["cost"] = {}
        for pat in DEVICE_PATTERNS:
            by = {}
            for n, fs, fo in rates:
                ratio = fs // fo
                out_target = input_bytes // (ratio // 8)
                one = os.path.join(paths.tmp_dir, "dsd_device_one.txt")
                with open(one, "w", newline="\n") as fh:
                    fh.write(f"{ratio} {fo}\n")
                cost._adb(adb, serial, "push", one, f"{cost.DEVICE_DIR}/dsd_one.txt")
                row = _device_run(adb, serial, f"dsd_one.txt {rounds} {out_target} {core} --channels {channels} --pattern {pat} --no-ffm",
                                  f"cost_{pat}_{n}", 1, paths.tmp_dir, log)[0]
                eng, vhq = _med(row["ENG"]["ns_runs"]), _med(row["VHQ"]["ns_runs"])
                by[n] = {"ratio": row["ratio"], "fo": row["fo"], "rounds": row["rounds"], "out_samples": row["out_samples"], "core": row["core"],
                         "ENG": {"ns_median": eng, "ns_runs": row["ENG"]["ns_runs"], "create_ms_median": _med(row["ENG"]["create_ms_runs"]),
                                 "out_samples_produced_median": _med(row["ENG"]["out_runs"])},
                         "VHQ": {"ns_median": vhq, "ns_runs": row["VHQ"]["ns_runs"], "first_call_ms_median": _med(row["VHQ"]["first_call_ms_runs"]),
                                 "out_samples_produced_median": _med(row["VHQ"]["out_runs"])},
                         "ratio_ENG_VHQ": eng / vhq}
                log(f"[dsd-device-cost] {pat:6s} {n:8s} ENG {eng:8.2f} ns  VHQ {vhq:8.2f} ns | ENG/VHQ {eng / vhq:.4f}")
            doc["cost"][pat] = by
    if "latency" in do:
        rows = _device_run(adb, serial, f"latency dsd_rates.txt {latency_runs} {core} --channels {channels}", "latency", len(rates), paths.tmp_dir, log)
        lat = {}
        for (n, _, _), r in zip(rates, rows):
            lat[n] = {"ratio": r["ratio"], "fo": r["fo"], "channels": r["channels"], "runs": r["runs"], "leading_trim_frames": r["leading_trim_frames"],
                      "calls_to_first": r["calls_to_first"], "table_bytes": r["table_bytes"],
                      "construct_us": _stats(r["construct_us"]), "cold_first_frame_us": _stats(r["cold_first_frame_us"]),
                      "reset_us": _stats(r["reset_us"]), "reset_first_frame_us": _stats(r["reset_first_frame_us"])}
            log(f"[dsd-device-cost] latency {n:8s} construct {lat[n]['construct_us']['median']:9.0f}/{lat[n]['construct_us']['worst']:9.0f} us  "
                f"cold-first {lat[n]['cold_first_frame_us']['median']:9.0f}/{lat[n]['cold_first_frame_us']['worst']:9.0f} us  "
                f"reset-first {lat[n]['reset_first_frame_us']['median']:9.0f}/{lat[n]['reset_first_frame_us']['worst']:9.0f} us  (median/worst)")
        doc["latency"] = {"note": "microseconds; caches evicted (8 MiB write sweep) before each run; first frame = the call that delivers frame index leading_trim_frames, "
                                  "at the production refill (calls_to_first calls of DSD_REFILL_BYTES per channel); cold = construction + feed, reset = reset() on a used handle",
                          "runs": latency_runs, "rates": lat}
    doc["wall_seconds"] = round(time.time() - t0, 1)
    return doc
