# resampler_bench

The harness: the Engine's PCM resampler (the Furnace) and the DSD -> PCM Sovereign Decimator, each
benched LIVE against runnable peers on one analysis chain. The command list and the method are the docstring of `bench.py`; this page is the
bring-up of a forge and the standing cautions. Run everything from the repository root: `python tools/resampler_bench/bench.py <command>`.

## Bring-up (a fresh forge or worktree), in order

1. **Python.** `pip install -r tools/resampler_bench/requirements.txt` (numpy, scipy, soxr: python-soxr, wrapping libsoxr, the VHQ peer's
   Python face).
2. **LF for the Furnace's emitted files.** The Furnace's `emit.py` (and so `bench.py --check-tables`) byte-compares its baselines and headers, so
   they must be LF on disk. The `.gitattributes` files beside them (`eol=lf` for the baselines, the twin map and the generated headers; no conversion
   at all for the two SHA-256-pinned snapshots `baseline/frozen_*.json`) make every checkout so; no manual step is needed.
   The Decimator's `dsd-emit` / `dsd-check-tables` are NOT affected: they drop carriage returns on both sides (`dsd_emit.py`).
3. **`python tools/resampler_bench/bench.py build`.** Compiles the Furnace's drivers (`rs_probe`, `rs_time`) against the production resampler.
   The Furnace's `--check-tables` re-derives its goldens through `rs_probe` and reports MISSING without it.
4. **`python tools/resampler_bench/bench.py dsd-build`.** Fetches the peers (libsoxr at its pinned commit, built static with `WITH_CR64S=OFF`; FFmpeg n7.1
   at its pinned tag, of which ONLY `libavcodec/dsd.c` is compiled, with the shim headers in `src/ffmpeg_shim/`), verifies each HEAD against its pin,
   then compiles `dsd_probe` (quality) and `dsd_time` (cost) over the PRODUCTION `dsd_decimator.cpp` / `dsd_modulator.cpp` / `dsd_oversampler.cpp`,
   unforked. A peer exists in these drivers and nowhere else: no peer design leaves `tools/` (peers are yardsticks only).
   Needs the network once (the clones go to `build/peer-untrusted/`, gitignored) and a clang (PATH, `--cxx`, `RSBENCH_CXX`, or the Visual Studio LLVM clang).
5. **The gtest target** (`-DDSD_DECIMATOR_TESTS=ON`, see the recipe in `app/src/main/cpp/CMakeLists.txt`). The SDK's cmake is 3.22.1; the target's
   `FetchContent_Declare` carries `DOWNLOAD_EXTRACT_TIMESTAMP` (a cmake >= 3.24 keyword), so on 3.22 do not let it download: pre-fetch googletest
   v1.14.0 into a directory and configure with `-DFETCHCONTENT_SOURCE_DIR_GOOGLETEST=<that googletest-1.14.0 dir> -DFETCHCONTENT_FULLY_DISCONNECTED=ON`.
   The Windows host builds inside a `vcvars64` environment with the VS clang. Keep the build tree on a short path (MAX_PATH).
6. **Emitted files.** `bench.py dsd-emit` writes `app/src/main/cpp/test/dsd_decimator_floors.generated.h` from `baseline/dsd_{quality,cost}.json`;
   `bench.py dsd-check-tables` (alias `--check-tables --dsd`) re-derives it and diffs; `dsd-check-tables --remeasure` also re-runs the quality jobs.

## Standing cautions

- **The candidate bench is design exploration ONLY.** `dsd_candidates.py` and `src/dsd_candidates.*` (the prototype cascades, run inside `dsd_probe` / `dsd_time` through `--cand` and the `cand` / `imp cand` / `cand-info` modes) explored shapes before the production core existed. They are never used by a test, never an acceptance figure, and never a design input to the shipped plans: those come from `tools/dsd_filter_design.py` and its frozen record. The production figures are the `dsd_decimator` ones (`eng`, `dsd-quality`, `dsd-cost-live`).

- **`C:/vmtmp/rsbench-peer` is a ONE-HOLDER resource.** On win32 the libsoxr build trees live on that short path (`RSBENCH_PEER_BUILD` moves them) and are
  shared by every worktree on the forge. Two processes running `peer-build`, `build` or `dsd-build` at once will overwrite each other's `soxr` libraries.
  One holder at a time; the rest wait.
- **Timing is serial and pinned.** `dsd-cost`, `dsd-cost-live` and `dsd-feasibility` pin their thread to one core (default: the last) and want a quiet
  machine; run no builds, test suites or quality pools beside them. Quality jobs are the parallel work (a process pool, `--workers`).
- **The cost reading is a ratio, taken live.** `bench.py dsd-cost-live <RATE> [--channels N] [--rounds K]` prints exactly one line,
  `ENG_NS=<x> VHQ_NS=<y> FFM_NS=<z> ENG_VHQ=<r1> ENG_FFM=<r2>`, at the production chunking: `DSD_REFILL_BYTES` (4096 bytes per channel per call,
  defined once in `src/dsd_refill.h`, read by `dsd_probe`, `dsd_time` and `config.py`). With `--channels N`, ENG is ONE planar N-channel
  `MultiStageDsdDecimator(R, N, 0)` call per refill and its figure is ns per output sample per channel; VHQ and FFM are N independent mono runs, whose
  per-channel figure is the mono figure.
- **`dsd_probe` has one ENG face.** `eng` and `imp eng` both go through `runEng()`; the double face is one switch there.
- **Run the gtest target's I1 and paired rows at `ctest -j 2` at most, and the cost rows (`I11Cost*`) serially.** Each paired row starts
  `dsd_paired.py` with 4 to 8 numpy workers, each holding arrays of 128 MB or more. At `-j 4` this host exhausted committable memory once in
  three runs. That run failed 17 rows with OpenBLAS and numpy `MemoryError` before any figure was compared: a harness failure, not a quality
  reading. The cost rows are timing-sensitive, and their `dsd_time` link collides on its output exe under parallel runs.
  A failure at `-j 2`, or a host with less committable memory, would call for capping `dsd_paired.py`'s workers.
- **The device cost leg fails loud.** `dsd-device-cost` aborts at 2 h of wall time, or after 1800 s with no new result row (`dsd_cost._device_run`,
  via `cost._device_wait`). A rate whose row takes longer than that on a throttled core needs `stall_s` raised; this is not a device fault.
