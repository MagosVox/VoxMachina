# Peer parity bench

Yardsticks, never copied: nothing from a peer enters production or our designs (first-principles law).

## Command

    python tools/tempered_bench/peers/peer_bench.py

Prints one table per unit and writes `C:\t\peers\g3c_results.json`. About 15 s warm (plus about 30 s the first time, while the three
executables compile). Optional: `--only shelf,synth,shape`, `--airwindows`, `--work`, `--ffmpeg`, `--camilla`, `--out`, `--workers`.

Needs: Python with numpy and scipy; Visual Studio 2022 with its LLVM clang (found through vswhere, as `tools/resampler_bench/build.py` does);
the peers at their usual paths (`C:\t\peers\ffmpeg\ffmpeg-9.0.2-essentials_build`, `C:\t\peers\camilladsp\camilladsp.exe`).

## The Airwindows fetch

- Source: `https://github.com/airwindows/airwindows.git`, shallow, blob-less, sparse; MIT.
- Folder: `C:\t\peers\airwindows\src` (its own new directory; untrusted data).
- Pinned commit: **`94cb6793893027fb418ffac7cdbfcb9b4c82aadb`** (master, 2026-11-07). `peer_bench.py` refuses any other HEAD and records the
  SHA-256 of the six files below in the JSON.
- Files used: `plugins/WinVST/DubSub/{DubSub.cpp,DubSubProc.cpp,DubSub.h}` and `plugins/WinVST/Point/{Point.cpp,PointProc.cpp,Point.h}`.
  Nothing else in the checkout is read, run or built (no `.sln`, `.vcxproj`, scripts).
- LSP Beat Breather: not used: not runnable without a plugin host.

## Wrapper approach (`wrap/`)

- `vst_stub/audioeffectx.h`: a minimal stand-in for the VST2 base class (only the calls the two plugins make), authored here.
- `aw_dubsub.cpp`, `aw_point.cpp`: `#include` the plugin's own two DSP `.cpp` files (found through `-I` on the fetched folder) then `aw_main.inc`, a
  file-in/file-out CLI that calls `processDoubleReplacing` in 1024-frame blocks and times the DSP alone. Plugin source is never edited.
- `ours.cpp`: C++ MIRROR of the production stage (not the Kotlin): tier 1 (double state, float in/out), tier 2 (scipy-designed sections from
  `render.synth_filters`, zero-crossing halving at h = 0), tier 3 (the punch follower of `PunchFollower.kt` and the shelf it modulates), and the
  double-double reference of the ideal first-order shelf (production `app/src/main/cpp/dd_math.h`, included read-only).
- Build: `clang++ -std=c++17 -O2 -ffp-contract=off -fno-fast-math` (no fast-math, no contraction).

## Method notes

- Shelf: FFmpeg `lowshelf` and CamillaDSP `LowshelfFO` define their corner as the shelf midpoint; ours is the pole. The peer's frequency is set to
  `fs/pi * atan(sqrt(G) * tan(pi fc/fs))` so the two ideal filters coincide; the peers' impulse responses are checked against the ideal
  coefficients on every cell (the JSON's `peer_coefficient_max_rel_dev`).
- Errors are read on the float32 output word (the product's pipeline word); f64 peers are also read at native width. `floor_f32_rounding` is the
  reference rounded to float32, the best any float32-word unit can do.
- Peer CPU = child CPU time of a 32-stage chain minus a trivial baseline, divided by 32 stages (it includes the file I/O delta); ours is in-process.
- Verdict thresholds (lower is better everywhere): dB metrics PARITY within +/- 3 dB; CPU ratio ours/peer SUPERIOR below 0.8, INFERIOR above 1.25.
- JVM figure for tier 1 to 3 at 44.1 and 768 kHz: not produced here. Run `TemperedStageTiersTest`
  "the stage's JVM cost per second of audio at 44_1 and 768 kHz stereo, worst corner" (prints `TemperedStageTiersTest cost: fs=...`) under the one gradle holder.
