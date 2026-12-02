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

"""Cost: for every pair of S and every Engine mode, the cost
per output sample per channel of the production resampler against libsoxr VHQ at the pinned commit, in ONE native process
(src/rs_time.cpp; no Python in either timed loop):
  * the same uniform-noise float32 stream, mono, 1024-frame chunks, the production call pattern on both sides: the Engine
    through the JNI's one entry (rc::Resampler::create: all four modes on the cascade), the peer through libsoxr's C API with
    python-soxr's call shape (soxr_quality_spec(SOXR_VHQ, 0), SOXR_FLOAT32_I both ways, one soxr_process per chunk);
  * both on ONE pinned core (the driver pins its own thread);
  * N interleaved rounds: in each round every requested Engine mode runs once and the peer runs once after each of them, so the
    peer yields (modes x N) figures against N per mode; drift and thermal state fall on both alike. N = 9, which tightens the medians;
  * THE PAIR'S WARM-UP SPIN, MEMORY-SIDE: before
    a pair's first timed run the driver streams a 16 MB buffer at a line-defeating stride for 300 ms, untimed (rs_time.cpp
    warm_spin()). It runs once per pair, before the interleaved rounds, identical for both sides; the round order is FIXED
    (Engine first, then the peer), so the Engine's first run is always the one nearest the spin. A compute-only spin ramps the core
    but leaves the memory side (LLCC / DDR) cold; under it one binary spread +-25-35 % between invocations on the dft-heavy pairs;
  * the OUTPUT RULE, applied to the Engine and the peer by ONE function of the driver (rs_time.cpp
    measure()):
      - WARMED ALIKE: each side is fed, untimed, until at least 16 chunks are in AND it has delivered output (its first block
        done: latency, the cold first transform, first touch), then its deliverable output is drained, untimed. The Engine's
        create and the peer's first call (libsoxr's lazy filter build) are timed apart and excluded;
      - THE RING DRAIN COUNTED AS PRODUCED: input is fed (the pool cycled) until at least out_samples output samples have been
        delivered; then, INSIDE the timed region, each side's deliverable output is drained (the Engine: process() with no input,
        which only empties its output ring; the peer: soxr_process() with a non-null zero-length input, not a flush) and counted;
        the figure divides the region's time by every sample it computed, delivered or queued.
    The bias this removes: the earlier rule stopped at the chunk whose DELIVERED total reached the
    target, leaving a stage-0 burst completed late in the region queued and uncounted, and timed the Engine cold while the peer was
    warmed. 8000 -> 705600 E3 (stage 0: dft_up2, FFT 16384, 3373 taps -> 13012 outputs at 16 kHz = 6506 source frames ~ 573,800
    final samples per block): the earlier rule fed 13,388 frames (two blocks computed, ~1,147,700 samples) and counted 568,517 -- a bias
    of 2.02; 23.759 ns x 568,517 / 1,147,700 = 11.77 ns against the peer's 11.357: the ratio 2.092 reads ~1.04 under this rule.
    The drain is chosen over ">= 4 stage-0 blocks in the region" because it makes counted == computed (the bias removed, not
    bounded at (k + 1) / k) at that sample count;
  * the statistic is the RATIO OF MEDIANS: median over the N Engine runs / median over the peer's runs. There is no Python
    call-overhead correction: the peer is called natively, as the Engine is;
  * a ratio above 1.0 is a miss. There is no tolerance band.
TWO LEGS. The DEVICE leg (arm64 libsoxr built with the NDK toolchain, the Engine at the production flags, run on a phone's
pinned prime core) carries the VERDICT: it is the silicon the product ships on. The HOST leg (libsoxr built WITH_CR64S=OFF
with our flags, the scalar-C like-for-like proxy) is INFORMATIONAL: recorded, no verdict (`verdict_domain: "silicon"`)."""
import json
import os
import statistics
import subprocess
import sys
import time

from config import MODES

CHUNK = 1024
VERDICT_DOMAIN = "silicon"

PROTOCOL = ("ratio of medians over N interleaved rounds on one pinned core; mono float32, 1024-frame chunks; the Engine and "
            "libsoxr VHQ (C API, SOXR_FLOAT32_I both ways, soxr_quality_spec(SOXR_VHQ, 0), one soxr_process per chunk) timed "
            "in ONE native process, no Python in either loop; the OUTPUT RULE, one "
            "function for both sides: each side warmed alike (untimed: >= 16 chunks and its first output delivered, then its "
            "deliverable output drained; the Engine's create and the peer's first call timed apart), then input is fed until at "
            "least out_samples_per_run output samples have been DELIVERED in the timed region and each side's queued output is "
            "drained inside the region and COUNTED AS PRODUCED (the figure divides by every sample the region computed); before a "
            "pair's first timed run a 300 ms MEMORY-STREAMING warm-up spin (16 MB, strided), "
            "untimed, the same for both sides; N = 9 rounds; ratio = median(Engine runs) / median(peer "
            "runs); no tolerance band; the verdict is the DEVICE leg's (verdict_domain: silicon), the host leg is "
            "informational")
RULER = "warmed alike, ring drain counted; memory-streaming warm-up spin, N = 9"


def default_core():
    return (os.cpu_count() or 2) - 1


def write_pairs_file(path, pairs):
    with open(path, "w", newline="\n") as fh:
        for S, R in pairs:
            fh.write(f"{S} {R}\n")


def _med(v):
    return float(statistics.median(v))


def finish_row(raw):
    """a driver line (raw runs) -> the baseline row: medians and per-mode ratios"""
    p = raw["peer"]
    pm = _med(p["ns_runs"])
    row = {"src": raw["src"], "tgt": raw["tgt"], "runs": raw["rounds"], "out_samples": raw["out_samples"], "core": raw["core"],
           "fkhz_before": raw["fkhz_before"], "fkhz_after": raw["fkhz_after"],
           "peer": {"ns_median": pm, "ns_runs": p["ns_runs"], "first_call_ms_median": _med(p["first_call_ms_runs"]),
                    "out_samples_produced_median": _med(p["out_runs"]), "in_frames_fed_median": _med(p["in_runs"]),
                    "drained_median": _med(p["drained_runs"]), "warm_chunks_median": _med(p["warm_chunks_runs"])},
           "modes": {}}
    for m, e in raw["modes"].items():
        em = _med(e["ns_runs"])
        r = em / pm if pm > 0 else float("inf")
        row["modes"][m] = {"ns_median": em, "ns_runs": e["ns_runs"], "create_ms_median": _med(e["create_ms_runs"]),
                           "out_samples_produced_median": _med(e["out_runs"]), "in_frames_fed_median": _med(e["in_runs"]),
                           "drained_median": _med(e["drained_runs"]), "warm_chunks_median": _med(e["warm_chunks_runs"]),
                           "ratio": r, "miss": r > 1.0}
    return row


def mode_stats(rows, modes=MODES):
    out = {}
    for m in modes:
        rs = [r["modes"][m]["ratio"] for r in rows if m in r["modes"]]
        if rs:
            out[m] = {"min": min(rs), "median": _med(rs), "max": max(rs), "count_gt_1": sum(1 for x in rs if x > 1.0), "pairs": len(rs)}
    return out


def freq_range(rows):
    v = [x for r in rows for x in (r["fkhz_before"], r["fkhz_after"]) if x and x > 0]
    return {"min_khz": min(v), "max_khz": max(v)} if v else None


def _parse_line(ln, k, total, log):
    """one driver line -> a row (None for anything that is not a pair line)"""
    ln = ln.strip()
    if not ln.startswith("{"):
        return None
    row = finish_row(json.loads(ln))
    log(f"[{k}/{total}] {row['src']}->{row['tgt']} peer {row['peer']['ns_median']:.1f} ns | " +
        " ".join(f"{m} {row['modes'][m]['ns_median']:.1f} ns x{row['modes'][m]['ratio']:.3f}" for m in row["modes"]) +
        (f" | {row['fkhz_before']}->{row['fkhz_after']} kHz" if row["fkhz_before"] > 0 else ""))
    return row


def run_cost(paths, pairs, rounds, out_target, core, modes="0123", log=print):
    """the HOST leg: the native driver over the pair list; -> the cost.json document (informational, no verdict)"""
    paths.ensure_work()
    from build import require_fresh_driver
    require_fresh_driver(paths, "rs_time")       # a cost read through a stale / unstamped binary is refused (rebuild)
    pf = os.path.join(paths.tmp_dir, "cost_pairs.txt")
    write_pairs_file(pf, pairs)
    t0 = time.time()
    proc = subprocess.Popen([paths.driver("rs_time"), pf, str(rounds), str(out_target), str(core), modes],
                            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
    rows = []
    for ln in proc.stdout:
        row = _parse_line(ln, len(rows) + 1, len(pairs), log)
        if row:
            rows.append(row)
    err = proc.stderr.read()
    if proc.wait() != 0 or len(rows) != len(pairs):
        raise RuntimeError(f"rs_time rc={proc.returncode}, {len(rows)}/{len(pairs)} pairs\n{err}")
    from build import host_flags
    from config import PEER_COMMIT
    from peer_build import HOST_FLAGS
    return {"protocol": PROTOCOL, "ruler": RULER, "verdict_domain": VERDICT_DOMAIN, "leg": "host proxy (informational)",
            "runs": rounds, "out_samples_per_run": out_target, "core": core, "dtype": "float32", "channels": 1, "chunk_frames": CHUNK,
            "peer": f"libsoxr VHQ, native C API, commit {PEER_COMMIT} (peer_build.py), static, WITH_CR64S=OFF, {HOST_FLAGS}",
            "engine_flags": " ".join(host_flags(paths)), "modes_run": modes, "wall_seconds": time.time() - t0,
            "per_mode": mode_stats(rows), "freq": None, "pairs": rows}


def _adb(adb, serial, *a, timeout=600, check=True):
    r = subprocess.run([adb, "-s", serial, *a], capture_output=True, text=True, timeout=timeout)
    if check and r.returncode != 0:
        raise RuntimeError(f"adb {' '.join(a)} rc={r.returncode}: {r.stdout}{r.stderr}")
    return (r.stdout + r.stderr).strip()


def adb_path():
    from peer_build import sdk_root
    exe = ".exe" if sys.platform == "win32" else ""
    p = os.path.join(sdk_root(), "platform-tools", "adb" + exe)
    return p if os.path.exists(p) else "adb"


DEVICE_DIR = "/data/local/tmp/rsbench"


def _device_install(paths, adb, serial, name, log):
    """cross-compile the driver of `paths`' tree and push it to the phone as `name`; -> the build recipe"""
    from build import build_device_driver
    paths.ensure_work()
    drv, recipe = build_device_driver(paths, log)
    _adb(adb, serial, "shell", f"mkdir -p {DEVICE_DIR}")
    _adb(adb, serial, "push", drv, f"{DEVICE_DIR}/{name}")
    _adb(adb, serial, "shell", f"chmod 755 {DEVICE_DIR}/{name}")
    return recipe


def _device_props(adb, serial, core):
    props = {k: _adb(adb, serial, "shell", f"getprop {p}") for k, p in
             (("model", "ro.product.model"), ("soc", "ro.soc.model"), ("android", "ro.build.version.release"))}
    props["kernel"] = _adb(adb, serial, "shell", "uname -r")
    props["governor_cpu%d" % core] = _adb(adb, serial, "shell", f"cat /sys/devices/system/cpu/cpu{core}/cpufreq/scaling_governor", check=False)
    props["max_freq_khz_cpu%d" % core] = _adb(adb, serial, "shell", f"cat /sys/devices/system/cpu/cpu{core}/cpufreq/cpuinfo_max_freq", check=False)
    return props


def _device_wait(adb, serial, stem, name, expect, label, err_words, poll_s, max_wall_s, stall_s, log):
    """poll a detached device run (`<DEVICE_DIR>/<stem>.log` / `.err`, driver process `name`) until its DONE sentinel. FAILS LOUD, never waits blind: on
    an error word in the log or stderr, on the driver gone without a DONE (seen twice running), on no new row for `stall_s` (None: unchecked), and past
    `max_wall_s`. A USB hiccup only skips a poll: the run continues on the phone."""
    d = DEVICE_DIR
    t0 = time.time()
    last, last_move, gone = -1, time.time(), 0
    while True:
        time.sleep(poll_s)
        if time.time() - t0 > max_wall_s:
            raise RuntimeError(f"device run {stem} exceeded max wall ({max_wall_s} s)")
        try:
            out = _adb(adb, serial, "shell", f"grep -c '^{{' {d}/{stem}.log; tail -c 12 {d}/{stem}.log; cat {d}/{stem}.err; pidof {name} > /dev/null 2>&1; echo RC=$?",
                       timeout=60)
        except Exception as e:
            log(f"[device-cost] poll error {e}")
            continue
        first = out.splitlines()[0] if out else "0"
        n = int(first) if first.strip().isdigit() else last
        if n != last:
            log(f"[device-cost] {stem}: {n}/{expect} {label}, {time.time() - t0:.0f} s")
            last, last_move = n, time.time()
        if "DONE" in out:
            return
        if any(w in out for w in err_words):
            raise RuntimeError("device driver error:\n" + out)
        gone = gone + 1 if out.rstrip().endswith("RC=1") else 0          # pidof: 1 = no such process (127 = no pidof on this device: unknown)
        if gone >= 2:
            raise RuntimeError(f"device driver {name} exited without DONE ({stem}, {n}/{expect} {label}):\n" + out)
        if stall_s is not None and time.time() - last_move > stall_s:
            raise RuntimeError(f"device run {stem} made no progress for {stall_s} s ({n}/{expect} {label})")


def _device_job(adb, serial, name, tag, pairs, rounds, out_target, core, modes, tmp_dir, log, poll_s, max_wall_s):
    """run the installed driver `name` over `pairs` detached on the phone (nohup, a log file, a DONE sentinel -- the USB link is not
    trusted for an hour), pull, parse; -> the rows"""
    d = DEVICE_DIR
    pf = os.path.join(tmp_dir, f"cost_pairs_{tag}.txt")
    write_pairs_file(pf, pairs)
    _adb(adb, serial, "push", pf, f"{d}/pairs_{tag}.txt")
    _adb(adb, serial, "shell", f"rm -f {d}/cost_{tag}.log {d}/cost_{tag}.err")
    # detached: the launching adb shell must not be waited on (it holds the pipes of the background job open)
    subprocess.Popen([adb, "-s", serial, "shell", f"cd {d} && exec nohup ./{name} pairs_{tag}.txt {rounds} {out_target} {core} {modes} "
                      f"> cost_{tag}.log 2> cost_{tag}.err < /dev/null"],
                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    _device_wait(adb, serial, f"cost_{tag}", name, len(pairs), "pairs", ("usage", "failed"), poll_s, max_wall_s, None, log)
    local_log = os.path.join(tmp_dir, f"cost_{tag}.log")
    _adb(adb, serial, "pull", f"{d}/cost_{tag}.log", local_log)
    lines = open(local_log, encoding="utf8").read().splitlines()
    rows = [r for r in (_parse_line(ln, i + 1, len(pairs), lambda s: None) for i, ln in enumerate(lines)) if r]
    if len(rows) != len(pairs):
        raise RuntimeError(f"device log {tag} has {len(rows)} of {len(pairs)} pairs")
    return rows


def _device_doc(props, recipe, rounds, out_target, core, modes, wall, rows, schedule=None):
    from config import PEER_COMMIT
    doc = {"protocol": PROTOCOL, "ruler": RULER, "verdict_domain": VERDICT_DOMAIN, "leg": "device (the I11 verdict)", "device_label": props["model"], "device": props,
           "runs": rounds, "out_samples_per_run": out_target, "core": core, "dtype": "float32", "channels": 1, "chunk_frames": CHUNK,
           "peer": f"libsoxr VHQ, native C API, commit {PEER_COMMIT} (peer_build.py), static, arm64-v8a NDK {recipe['peer']['ndk']} android-{recipe['api']} Release (-O3)",
           "engine_flags": " ".join(recipe["flags"]) + "; " + ", ".join(recipe["pinned_tus"]) + ": " + " ".join(recipe["pinned_flags"]) + f" (NDK {recipe['ndk']}, android-{recipe['api']})", "modes_run": modes,
           "wall_seconds": wall, "per_mode": mode_stats(rows), "freq": freq_range(rows), "pairs": rows}
    if schedule:
        doc["schedule"] = schedule
    return doc


def run_device_cost(paths, pairs, serial, core, rounds, out_target, modes="0123", log=print, poll_s=20, max_wall_s=4 * 3600):
    """the DEVICE leg: cross-compile, push, run on the phone, pull, derive; -> the cost_device.json document (the verdict)"""
    adb = adb_path()
    recipe = _device_install(paths, adb, serial, "rs_time", log)
    props = _device_props(adb, serial, core)
    log(f"[device-cost] {props['model']} ({serial}), core {core}, {len(pairs)} pairs, modes {modes}, {rounds} rounds")
    t0 = time.time()
    rows = _device_job(adb, serial, "rs_time", "all", pairs, rounds, out_target, core, modes, paths.tmp_dir, log, poll_s, max_wall_s)
    return _device_doc(props, recipe, rounds, out_target, core, modes, time.time() - t0, rows)


def run_device_cost_paired(paths, paired_paths, pairs, serial, core, rounds, out_target, modes="0123", batch=17, log=print,
                           poll_s=5, max_wall_s=8 * 3600):
    """the DEVICE leg for TWO trees in ONE sitting, INTERLEAVED by pair batch: `paths` (the canonical document) and `paired_paths`
    (e.g. a scratch export of the previous HEAD) each cross-compiled and installed; the pair list cut into batches of `batch`, every
    batch run by both drivers back to back in alternating order (A B, B A, A B, ...), so drift and the phone's state fall on both
    alike. -> (the document of `paths`, the document of `paired_paths`)"""
    adb = adb_path()
    rec_a = _device_install(paths, adb, serial, "rs_time", log)
    rec_b = _device_install(paired_paths, adb, serial, "rs_time_paired", log)
    props = _device_props(adb, serial, core)
    batches = [pairs[i:i + batch] for i in range(0, len(pairs), batch)]
    log(f"[device-cost] {props['model']} ({serial}), core {core}, {len(pairs)} pairs x 2 trees in {len(batches)} interleaved batches, "
        f"modes {modes}, {rounds} rounds")
    rows_a, rows_b, wall_a, wall_b = [], [], 0.0, 0.0
    order = []
    for k, bp in enumerate(batches):
        legs = [("A", "rs_time"), ("B", "rs_time_paired")]
        for leg, name in (legs if k % 2 == 0 else legs[::-1]):
            t = time.time()
            rows = _device_job(adb, serial, name, f"{leg}{k}", bp, rounds, out_target, core, modes, paths.tmp_dir, log, poll_s, max_wall_s)
            if leg == "A":
                rows_a += rows
                wall_a += time.time() - t
            else:
                rows_b += rows
                wall_b += time.time() - t
            order.append(f"{leg}{k}")
    sched = {"interleave": f"pair batches of {batch}, both trees per batch, alternating order", "order": order}
    return (_device_doc(props, rec_a, rounds, out_target, core, modes, wall_a, rows_a, sched),
            _device_doc(props, rec_b, rounds, out_target, core, modes, wall_b, rows_b, dict(sched)))
