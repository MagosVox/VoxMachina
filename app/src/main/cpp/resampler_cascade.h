/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

/**
 * The cascade resampler (the production core, all four modes).
 *
 * The multistage shape with our design rules: ONE sharp FFT overlap-save lowpass stage (kDftUp2, L = 2, or
 * kDftLowpass, L = 1) designed to the pair's lower Nyquist; the exact rational ratio as a SHORT direct polyphase at the
 * oversampled rate; octave steps as halfbands of the h12 class -- or, on an up pair of at least kDftUpNMinOctaves octaves, ONE
 * post-dft x2^k overlap-save stage (kDftUpN: fewer ns than the halfband chain, 10-45 ms more block latency).
 * The closed-form PLACEMENT RULE (peel, order, cut, Kaiser length, block size) lives here, in C++, for every pair of S and every
 * pair outside it; the generator tools/resampler_filter_design.py is the oracle whose rows (test/resampler_plan_rows.generated.h)
 * this rule must reproduce (ResamplerPlanRows) and whose constants header (resampler_design_constants.generated.h) is the ONE
 * source of every design constant. The generator emits no coefficient tables; every stage is synthesised at create.
 *
 * DESIGN vs RUNTIME (the DsdInterpolationPlan Inspect / Create precedent). Describe is pure closed-form arithmetic ("inspect":
 * the engine, delay, table bytes and build transient of every stage, no allocation). Create builds, per stage, a StageDesign
 * (kind, engine, taps in time order, delayIn, table bytes, peak build bytes) by the mode's DESIGN POLICY and hands it to the
 * engine, which reads its delay from the design (it re-derives no symmetric centre). The two policies:
 *   linear phase (MATHEMATICAL, BRICKWALL): the Kaiser-windowed prototype as designed; engines trim its symmetric centre;
 *   minimum phase (MINIMUM_PHASE, APODIZING): the SAME prototype converted by the cepstral transform (resampler_minphase.h) at
 *     an FFT size of its kind's multiple x its length (kMinPhaseNfftMultiple*, per stage kind) and the floor F_hi set from the stage's own stopband energy over L_out (StageInfo::stopEdge, aliasWidth, outNoise); delayIn = 0 (a causal minimum-delay stage has
 *     no centre to trim); a halfband has no symmetry any more, so it runs on the dense polyphase engine (p/q = 2/1 or 1/2).
 * The design RETAINS NOTHING: an engine consumes its taps into its tables, and designTaps REGENERATES the as-built taps
 * deterministically on demand (the design is consumed into each handle; there is no shared immutable plan) (the byte-pinned synthesis makes the regenerated bits the engine's own). Retaining them would
 * double the poly and dft footprint and move the working set the ceiling is measured on.
 *
 * Modes. kModeMathematical: the dft stage's passband edge is 0.96 of the pair's lower Nyquist nl (stopband from nl).
 * kModeBrickwall: the SAME cascade with every stage's placement following the mode's 0.98 edge (the dft stage's passband edge at
 * 0.98 nl, the polyphase with it: the placement rule puts the poly's stopband at the image of the point 70 % through the dft
 * stage's transition). kModeMinimumPhase: kModeMathematical's placement, every stage minimum phase. kModeApodizing: the same at
 * the relaxed 0.90 edge. Only the halfbands,
 * placed from nl alone, are the same stages in the linear modes.
 *
 * Design figures (the generated constants header): A = 250 dB for the dft stages, kPolyAttenDb for the polyphase prototype alone,
 * the halfbands at A + kHalfbandMarginDb; the polyphase flat to min(the mode's edge, kAudioEdge) x nl and
 * placed by kPolyImageIntoTransition; in APODIZING the dft stages at the deepest attenuation their power-of-two block admits; table synthesis uses the
 * deterministic sin / cos / log / exp of resampler_trig.h (no platform libm); a double-output face (processDouble / flushDouble)
 * over the same core path.
 *
 * Wrapper contract:
 *   - the core stages take at most kCoreFrames (128) input frames per call; process() slices any input into such calls;
 *   - process() and flush() perform NO allocation (every buffer is sized at create);
 *   - maxOutputFrames is enforced natively: no call returns more frames than it was given room for, and none writes a
 *     float past maxOutputFrames * channels; output the cap withholds is QUEUED (a fixed ring) and delivered, in order, by
 *     the next process/flush calls;
 *   - flush is finite, then 0, callable repeatedly into any buffer; after flush the output total is exactly
 *     ceil(inputFrames * P / Q);
 *   - reset zeroes ALL state; the `flushing` FORCER holds: process() returns 0 while flushing,
 *     only reset() clears it;
 *   - the leading delay is trimmed at create and at reset (linear modes: an impulse at source index n0 peaks at output
 *     index n0 * P / Q exactly -- zero offset, odd prototype lengths, integral stage delays). The minimum-phase modes trim NOTHING
 *     (each stage's delayIn is 0): a causal minimum-delay stage has no centre; the response to an impulse begins at output n0 * P / Q
 *     and its energy follows;
 *   - interleaved float32 I/O, double accumulation, per-channel state, tables shared across channels. The core is double
 *     throughout; a production handle queues its output in a float ring, a doubleFace handle in a double
 *     ring; the float face widens input and narrows output at the edges, the double face does neither, and queued output
 *     is delivered identically through either (a doubleFace handle driven through the float face narrows at delivery).
 *
 * Numeric contract: never contracted; byte-pinned as host == device == scalar == vector
 * (-ffp-contract=off -fno-fast-math stay). The means: the fused multiply-adds below are spelled explicitly. The dense polyphase rows (and the two-phase 2/1 pass), the halfband
 * pair-term (symPairSum), the overlap-save spectrum product (cmul) and resampler_fft's radix-4 twiddle products are std::fma (one rounding)
 * in scalar code and its lane-wise two-lane form (vfma) on the vector path; every other product and sum is a separate multiply and add.
 * The vector path is the two-lane `v2d` extension on every target (float64x2 on arm64, SSE2/FMA3 on the host; there is no __ARM_NEON
 * branch): lane-wise vfma in the scalar order, bit-identical to the scalar path (-DRESAMPLER_CASCADE_SCALAR).
 *
 * MIRROR -- this core's twin is the DSD oversampler's polyphase in dsd_oversampler.cpp (the rational
 * block of DsdOversampler::process, GeneralFir2, HalfbandFixed / HalfbandGeneric, DsdInterpolationPlan::Create's prototype and
 * halfband synthesis, BesselI0) and its generator tools/dsd_filter_design.py. The DSD oversampler files are READ ONLY to this core:
 * nothing here links to them, and no edit of this file may be ported there. The twin map is
 * tools/resampler_twin_map.json (each pair: file, symbol, line range, probe string, on both sides), checked by
 * `python tools/resampler_filter_design.py --check-twin`, which also compares the DSD oversampler's documented prototypes by value.
 * The cascade side of the discipline, "diff on change; port or declare": a change to any MIRRORED algorithm below, in either
 * file, is diffed against the other and either ported or declared as a divergence row in the map.
 *   MIRRORED (the exact correspondence, same operations in the same order):
 *     - the integer phase accumulator of the rational p/q polyphase (`while (r < p) { emit; r += q; } r -= p`);
 *     - prototype indexing: phase r, tap j oldest -> newest is h[(Lp - 1 - j) * P + r], rows applied oldest -> newest;
 *     - the linear history buffer (new samples after the Lp - 1 history, the tail memmove'd to the front each call);
 *     - four fixed-order accumulators over j mod 4, the remainder taps into a0, summed (a0 + a1) + (a2 + a3);
 *     - double accumulation throughout (no float intermediate);
 *     - the linear-phase halfband x2 (odd-offset taps, implicit centre, symmetric pre-add) and its coefficient synthesis;
 *     - the Kaiser-sinc prototype formula and the I0 power series (both stop at term < 1e-17 * total).
 *   DECLARED DIVERGENCES (each a row of the map):
 *     - the I0 tolerance: the two C++ cores agree bit for bit, but the generators' windows do not (the DSD oversampler's Python
 *       series stops at 1e-12, numpy's np.i0 is another evaluation); the value check states the tolerance;
 *     - the odd prototype length: an even Lp * P loses its last tap so an impulse peaks at n0 * P / Q exactly
 *       (the DSD oversampler's prototype is even, 330 * 147 = 48,510);
 *     - deterministic trig (resampler_trig.h) in place of libm / math.sin / np.sin in table synthesis; and,
 *       deterministic log / exp in the minimum-phase transform (the DSD oversampler has no cepstral path);
 *     - rows zero-padded to a multiple of 4 taps (no remainder loop; the added products are exact +0);
 *     - the two-lane vector path (float64x2: NEON / SSE2), lane-wise in the scalar order, forced off by
 *       -DRESAMPLER_CASCADE_SCALAR; the DSD oversampler has none;
 *     - the per-pair design rule and the placement rule (kPolyImageIntoTransition,
 *       the Kaiser length at A = 250 dB, the poly at kPolyAttenDb), against the DSD oversampler's single fixed 147/80 design;
 *     - the halfband accumulation order: four accumulators here (with the decimator's centre term seeding a0), ONE running
 *       sum there -- the halfbands are structural twins, not bitwise ones;
 *     - the fused accumulate: each polyphase tap and halfband pair term is std::fma'd into its
 *       accumulator here; the DSD oversampler multiplies, rounds, then adds (its byte-pin forbids fusion) -- the four-accumulator
 *       shape and its sum order stay mirrored, the per-tap rounding does not;
 *     - the halfband's mirrored-history plane: the history the pair-term reads backwards is kept a second
 *       time in reverse order (per channel: 2K + 1 + kCoreFrames doubles up, 2K + 1 + kCoreFrames / 2 + 1 down, counted in the
 *       working set and peakBuildBytes), so both halves are forward loads; the DSD oversampler reads one history both ways;
 *     - cascade-only structure: the FFT overlap-save stage (L = 1, 2 and 2^k), the decimating halfband, the pure-decimator poly,
 *       the leading-delay trim, the 128-frame call slicing, the output ring and flush target; the minimum-phase stages and the
 *       dense 2:1 / 1:2 polyphase that replaces the halfbands in them; the design / runtime split (StageDesign);
 *     - the create-time non-finite guard (Status::kNonFiniteTable).
 *
 * Memory ceiling (the minimum-phase build peak has its own, kBuildPeakCeilingBytes = 48 MB, below): kWorkingSetCeilingBytes = 32 MB of working set per handle (tables + per-channel state + stage
 * scratch + the output ring, as built), for EVERY mode. A pair whose build would exceed it is refused at create AND by describe
 * (Status::kMemoryCeiling) BEFORE any large allocation. It is the sole refusal ground (a stage whose FFT would exceed
 * resampler_fft::kMaxSize, in the overlap-save engine or in the cepstral transform, is a ceiling refusal too, computed before
 * allocation). A refused pair's Description::workingSetBytes is the figure as computed: exact, except that the output ring's size is bounded
 * (a burst past kWorkingSetCeilingBytes / sizeof(float) frames is not enumerated further), in which case it is a LOWER BOUND
 * that still exceeds the ceiling. The one exception is a refusal from `beyondAnyCeiling` (a stage unrepresentable in 32-bit sizes, or an
 * FFT beyond resampler_fft::kMaxSize): the stage list is EMPTY and tableBytes / workingSetBytes / peakBuildBytes carry the SENTINEL 4.0e18,
 * not a figure as computed. For every ACCEPTED pair workingSetBytes equals create's measuredWorkingSetBytes() exactly.
 * MINIMUM PHASE: the 32 MB ceiling applies to the steady-state working set; Description::peakBuildBytes
 * (the most memory create holds at any instant: the cepstral transform's transient is build-time memory the device must have; peakBuildBytes
 * is at least the measured heap peak at every channel count, the engines' per-channel struct arrays and the allocator's page rounding of the
 * transform's blocks included) is held to kBuildPeakCeilingBytes = 48 MB (the 2^20
 * transform the two 11025 -> 32000 polyphase prototypes' 32x multiple needs). A minimum-phase pair is refused if either exceeds its ceiling. The linear modes keep the
 * steady-state-only ceiling (their create transient, about one extra table near the ceiling, is REPORTED in peakBuildBytes, not
 * refused; the pairs the linear modes admit do not change).
 *
 * TEST BINDING (all four modes; the C++ gtest suite binds HERE, it does not guess):
 *   - Create/destroy: `voxmachina::resampler_cascade::Resampler::create(int src, int tgt, int channels, int mode,
 *     Status* status, bool doubleFace = false)` returns a heap `Resampler*` (null on failure, *status set; status may be null); `delete` destroys.
 *     All four modes are served here (an unknown mode is kInvalidArgument); resampler_jni.cpp hands the pointer out as the handle.
 *   - Run: `int Resampler::process(const float* input, int inputFrames, float* output, int maxOutputFrames)`,
 *     `int Resampler::flush(float* output, int maxOutputFrames)`, `void Resampler::reset()`.
 *   - Run, double face (TEST BINDING only, NOT exposed through JNI; the quality lock judges the resampler's double output):
 *     `int Resampler::processDouble(const double* input, int inputFrames, double* output, int maxOutputFrames)`,
 *     `int Resampler::flushDouble(double* output, int maxOutputFrames)`, served ONLY by a handle created with
 *     `create(src, tgt, channels, mode, &status, true)` (doubleFace = true) (a double output ring; a float-ring handle returns
 *     kDoubleFaceNotEnabled = -1 from both). The SAME contract as process / flush (slicing to
 *     kCoreFrames, no allocation, the output ring, the FORCER, the output totals); the float and double faces are one arithmetic
 *     (float output == static_cast<float> of the double output for the same input, bit for bit). A handle should be driven
 *     through one face (the ring is shared, so mixing faces mid-stream is lawful but pointless).
 *   - Handle-less: `Status describe(int src, int tgt, int mode, int channels, Description* out, bool doubleFace = false)`
 *     (doubleFace sizes the ring as a double-face handle's: the working set of `create(..., true)`).
 *   - Test hooks (const, no production setter): `int widestCoreCall() const` (largest input-frame count any stage call
 *     received since create/reset; contract <= kCoreFrames), `int64_t droppedFrames() const` (INPUT frames lost, one unit: when
 *     the output left undelivered -- a call's yield beyond maxOutputFrames, plus whatever earlier calls left queued -- exceeds
 *     the ring's slack at a slice that may complete a block, process() refuses the rest of that call's input
 *     and counts it here; a slice that loses output counts its n input frames once. process() just returns fewer frames, so
 *     this counter is the ONLY sign of the loss -- exported as nativeDroppedFrames on both JNI lanes, which the Kotlin seat reads per
 *     call. The slack is per pair: max(16384, callerRoom + lastBo), callerRoom = ceil(1024 P / Q) + 64 (the production room for a 1024-frame
 *     call at the reduced ratio P / Q) and lastBo the last FFT stage's valid outputs per block (resampler_cascade.cpp ringSlackFrames).
 *     A caller whose per-call room is at least ceil(n P / Q) + 64 for calls of n <= 1024 input frames never loses any; the production
 *     shape is exactly that), `bool flushing() const` (the FORCER), `uint64_t measuredWorkingSetBytes() const`
 *     (sum of allocated capacities; cross-check against Description::workingSetBytes).
 *   - As-built taps (double): `Status designTaps(src, tgt, mode, stageIndex, linearTwin, std::vector<double>* taps)` (handle-less; the
 *     JNI export is nativeDesignTaps) regenerates one stage's taps in TIME ORDER, exactly as the engine was
 *     given them (linearTwin = true: the linear-phase prototype a minimum-phase stage was derived from, the per-stage figure's
 *     reference). It returns stage k's as-built taps, time order, exactly describe's `taps` values (an odd poly prototype is
 *     zero-padded at the end to lp * p). dft stages: the FIR at the stage's high rate (sums to p); poly: the prototype (sums to p; a pure decimator: {1});
 *     halfbands: the FULL FIR of 4K + 3 taps at the high rate (up: sums to 2; down: sums to 1), zeros at the even offsets included.
 *   - Scalar twin: compile resampler_cascade.cpp with -DRESAMPLER_CASCADE_SCALAR to force the scalar polyphase and halfband inner loops
 *     (two-lane vector path off) so a test target can pin the vector path bit-identical to the scalar one by building both.
 *
 * SHARED-WITH-THE-GENERATOR NAMES: StageKind values equal resampler_plan::StageKind (kHalfbandUp 0 .. kDftUpN 5); EngineKind values equal
 * the rows' `engine` column.
 */
#pragma once

#include <cstddef>
#include <cstdint>
#include <limits>
#include <memory>
#include <vector>

#include "resampler_design_constants.generated.h"

namespace voxmachina::resampler_cascade {

constexpr int kModeMathematical = 0;
constexpr int kModeMinimumPhase = 1;
constexpr int kModeApodizing = 2;
constexpr int kModeBrickwall = 3;

constexpr int kCoreFrames = 128;                                   ///< most input frames any single stage call receives
constexpr uint64_t kWorkingSetCeilingBytes = 32ull * 1024 * 1024;  ///< every mode: the steady-state working set per handle
/** The minimum-phase BUILD-PEAK ceiling (create's transient high-water mark, Description::peakBuildBytes; modes 1 and 2 only): 48 MB.
 *  The 32x cepstral multiple of the two 11025 -> 32000 polyphase prototypes
 *  (22,400 taps in E1, 21,760 in E2) needs a 2^20 transform (workspace 44 MB), since at 2^19 the multiple falls to 23-24x, where the
 *  transform's stopband loss at the 21,760-tap stage was 0.175 dB against the one-tap-pair bound 0.024 dB (0.019 dB at 2^20). The steady-state working
 *  set keeps 32 MB; no linear-mode admission moves. */
constexpr uint64_t kBuildPeakCeilingBytes = 48ull * 1024 * 1024;
constexpr int kMaxChannels = 32;
constexpr int kMaxRateHz = 100000000;
constexpr int kDoubleFaceNotEnabled = -1;   ///< processDouble / flushDouble on a handle created without doubleFace

enum class StageKind : int { kHalfbandUp = 0, kHalfbandDown = 1, kPoly = 2, kDftLowpass = 3, kDftUp2 = 4, kDftUpN = 5 };

/** The engine that runs a stage. A halfband is the symmetric fast path in linear phase and the DENSE polyphase engine in minimum
 *  phase (a minimum-phase halfband has no symmetry); a pure-decimator poly has no filter. */
enum class EngineKind : int { kSymmetricHalfband = 0, kDensePolyphase = 1, kOverlapSave = 2, kPureDecimator = 3 };

/** Minimum-phase design: the cepstral transform's FFT size is the next power of two >= (kMinPhaseNfftMultiple x the stage's prototype
 *  length; kMinPhaseNfftMultiplePoly x for a polyphase prototype, which is designed 20 dB deeper; kMinPhaseNfftMultipleDft x for the dft
 *  kinds), and never below kMinPhaseNfftMin. All of these constants, and the floor's distance under the lowest stopband-window reference (kMinPhaseFloorBelowStopband = 10^(-M/20), M = 23 dB from eps), are GENERATED (resampler_design_constants.generated.h;
 *  the generator derives them); below is the record of the first sweep.
 *  MEASURED per stage kind (a scratch sweep over every stage of S): at 16x the dft kinds and kDftUpN
 *  reach their linear twin's stopband figure within 0.65 dB; the polys (A = 270, Kaiser ~265.6 built) need 32x (an n = 3839 poly: 262.6
 *  at 17x against 265.6, 265.5 at 34x); the SHORT stages (halfbands of 31-71 taps, polys of ~100) need an absolute floor, not a multiple
 *  (kMinPhaseNfftMin). The halfbands' own figures of that sweep are not restated. Cost: tens of ms per stage at create only;
 *  the transient (resampler_minphase.h workBytes) is reported in peakBuildBytes and ceilinged. */
constexpr int kMinPhaseNfftMultiple = resampler_design::kMinPhaseNfftMultiple;
constexpr int kMinPhaseNfftMultipleDft = resampler_design::kMinPhaseNfftMultipleDft;
constexpr int kMinPhaseNfftMultiplePoly = resampler_design::kMinPhaseNfftMultiplePoly;
constexpr int kMinPhaseNfftMin = resampler_design::kMinPhaseNfftMin;
/** The polyphase multiple of 32 holds only while the transform stays within this size (2^20:
 *  its workspace, 44 MB, is the largest build transient the 48 MB build-peak ceiling is spent on); beyond it the 16x multiple
 *  applies. At 2^19 (with the 32 MB ceiling) S's two largest prototypes, the 22,400-tap (E1) and 21,760-tap (E2) 11.025 -> 32 kHz
 *  polys, ran at 23-24x and the E2 stage lost 0.175 dB of stopband to the transform against 0.024 dB for a tap pair; at 2^20 (47-48x) it loses 0.019 dB.
 *  Only those two stages reach the cap; the other transform sizes are set by their own multiples (the six kDftUpN transforms sit below the cap). */
constexpr int kMinPhaseNfftPolySoftMax = resampler_design::kMinPhaseNfftPolySoftMax;

/** Typed outcome of describe() and create(). The Kotlin admission reads kMemoryCeiling (-> existing skip code E23). */
enum class Status : int {
    kOk = 0,
    kInvalidArgument = 1,   ///< a rate or channel count outside (0, kMaxRateHz] / [1, kMaxChannels], or a mode outside 0..3
    kMemoryCeiling = 2,     ///< the SOLE refusal: the working set (or, in minimum phase, the build peak) would exceed its ceiling (kWorkingSetCeilingBytes, or kBuildPeakCeilingBytes for the build peak),
                            ///< or a stage's FFT would exceed resampler_fft::kMaxSize (computed before any allocation)
    /* 3 (kNotCascadeMode) and 5 (kUnsupportedGeometry) are RETIRED: unreachable, their numbers are not reused */
    kOutOfMemory = 4,       ///< an allocation failed at create
    kNonFiniteTable = 6       ///< create only: a synthesised coefficient table was not finite (unreachable by the rule; typed, never a silent NaN table)
};

/** One stage "as built". Fields as the generator's PlanStage plus the stage's own delay and bytes. */
struct StageInfo {
    StageKind kind = StageKind::kPoly;
    int p = 1;               ///< interpolation factor of the stage's ratio p/q (reduced)
    int q = 1;
    int rateIn = 0;
    int rateOut = 0;
    int lp = 0;              ///< kPoly: taps per phase; halfbands: K (odd-offset taps); dft stages: 0
    double cut = 0.0;        ///< see the generated header's ROW FORMAT
    double beta = 0.0;
    int taps = 0;            ///< kPoly: lp * p (the table); halfbands: 4K + 3; dft: the FIR length (odd)
    int block = 0;           ///< dft: the FFT length; 0 elsewhere
    bool capped = false;     ///< dft stages: the attenuation is limited by the BLOCK (attenDb < the cap), not by the cap
    double attenDb = 0.0;    ///< dft stages: the Kaiser design attenuation (continuous in APODIZING, 250 elsewhere); 0 elsewhere
    double aliasWidth = 0.0;       ///< every filtering stage: the audio band's two-sided width 2 fa / Rp, in cycles per sample of the prototype's rate, fa = kAudioEdge x nl: the stopband
                                   ///< window the minimum-phase floor is judged over (what can fold into the audio band); 0 for a pure decimator. Pinned by the plan rows
    double outNoise = 0.0;         ///< the pair's and mode's arithmetic noise L_out at the cascade output, relative to full scale (sum over the stages of u^2 m_k min(1, 2 fa / R_k), square-rooted: m_k the
                                   ///< stage's accumulations per output, 2 log2 block for a dft stage); the same on every stage; pinned by the plan rows
    double stopEdge = 0.0;         ///< every filtering stage: where the design's stopband starts, as a fraction of the prototype's sample rate (cycles / sample, in (0, 0.5]; the minimum-phase guard refuses stopEdge <= 0 or > 0.5):
                                   ///< dft nl / rateOut; kDftUpN (rateIn - nl) / rateOut; poly fs / (p rateIn); halfband (hi / 2 - nl) / hi; 0 for a pure decimator. The
                                   ///< minimum-phase transform reads the stage's own stopband from the bins above it (F_hi); pinned by the plan rows
    int minPhaseNfft = 0;          ///< minimum-phase modes: the cepstral transform's FFT size; 0 elsewhere / pure decimator
    double delayIn = 0.0;    ///< the stage's causal delay in ITS OWN input samples (trimmed by the core); 0 in minimum phase
    uint64_t tableBytes = 0; ///< coefficient storage the stage holds (poly rows, halfband coefficients, dft spectrum)
    EngineKind engine = EngineKind::kPureDecimator;   ///< the engine that runs the stage in the description's mode
    uint64_t peakBuildBytes = 0;   ///< the stage's design-time transient ABOVE its retained tables (taps, padded copy, cepstral arrays)
};

/** The handle-less description of a pair under a mode: the stage list plus totals, "as built". */
struct Description {
    Status status = Status::kOk;
    int src = 0;
    int tgt = 0;
    int mode = 0;
    int channels = 1;
    int ratioP = 1;                       ///< reduced tgt / src
    int ratioQ = 1;
    std::vector<StageInfo> stages;        ///< empty for src == tgt (identity) and for a refused-by-argument pair
    double groupDelaySourceFrames = 0.0;  ///< total causal delay the core trims, in SOURCE frames
    double blockLatencySourceFrames = 0.0;///< FFT block latency (input held before the first output), in SOURCE frames
    uint64_t tableBytes = 0;
    uint64_t workingSetBytes = 0;         ///< the whole handle at `channels` (what the ceiling is measured on)
    uint64_t perChannelBytes = 0;         ///< state added by each further channel
    double passbandEdge = 0.0;            ///< the dft stage's passband edge as a fraction of the pair's lower Nyquist
    bool minimumPhase = false;            ///< modes 1 and 2
    uint64_t peakBuildBytes = 0;          ///< the most memory create holds at any instant (>= workingSetBytes); in minimum phase also ceilinged
    double spanSourceFrames = 0.0;        ///< the FIR span of the cascade in SOURCE frames: input older than this no longer reaches an output
                                          ///< (the warm-replay window; in minimum phase groupDelaySourceFrames is 0 and this is not)
    /** The DECLARED figures of the pair under the mode (MINIMUM_PHASE and APODIZING DECLARE their measured passband and phase
     *  figures; the linear modes publish theirs beside their held bands): the harness baseline's RIP / F3 / PH, from the generated
     *  resampler_declared_figures.generated.h. NaN for a pair outside S (unmeasured). */
    double passbandRippleDb = std::numeric_limits<double>::quiet_NaN();      ///< RIP: largest |gain| (dB) up to the audio edge
    double minus3dBHz = std::numeric_limits<double>::quiet_NaN();            ///< F3: the -3 dB point (Hz)
    double phaseDeviationDeg = std::numeric_limits<double>::quiet_NaN();     ///< PH: largest deviation (deg) of the phase from linear
};

/** Handle-less description. channels sizes the working set (>= 1). Never allocates tables. */
Status describe(int src, int tgt, int mode, int channels, Description* out, bool doubleFace = false);

/**
 * Handle-less: one stage's as-built taps in time order (see TEST BINDING). stageIndex outside [0, stages) -> kInvalidArgument;
 * a refused pair returns describe's status. linearTwin: the linear-phase prototype (equal to the as-built taps in modes 0 and 3).
 * Allocates (a minimum-phase design runs the cepstral transform): not for the audio thread.
 */
Status designTaps(int src, int tgt, int mode, int stageIndex, bool linearTwin, std::vector<double>* taps);

/**
 * Flat encoding of a Description for JNI (the layout the Kotlin seat reads), as doubles. LAYOUT VERSION 3:
 *   header, kDescribeHeaderLen (18) values:
 *     [0] layout version (3)            [1] status (Status as int)       [2] stage count
 *     [3] stage stride (13)             [4] group delay, source frames   [5] block latency, source frames
 *     [6] table bytes                   [7] working-set bytes            [8] per-channel bytes
 *     [9] ceiling bytes (32 MB working set; the 48 MB build peak vs [12] is separate) [10] ratio P (reduced tgt/src)   [11] ratio Q
 *     [12] peakBuildBytes               [13] channels (the figure [7] was computed at)   [14] span, source frames
 *     [15] passbandRippleDb             [16] minus3dBHz                  [17] phaseDeviationDeg
 *          (the DECLARED figures of the pair under the mode, all four modes; NaN = unmeasured, a pair outside S)
 *   then stage count records of kDescribeStageStride (13) values:
 *     [0] kind (StageKind)  [1] p  [2] q  [3] rateIn  [4] rateOut  [5] taps  [6] block  [7] lp  [8] cut  [9] beta
 *     [10] delayIn (stage input samples)  [11] table bytes  [12] engine (EngineKind)
 * Status 2 (kMemoryCeiling) is the SOLE refusal signal. Version 2 had a 15-value header (no declared figures); version 1 a 12-value header
 * and stride 12.
 */
constexpr int kDescribeLayoutVersion = 3;
constexpr int kDescribeHeaderLen = 18;
constexpr int kDescribeStageStride = 13;
size_t describeEncodedLength(const Description& d);
void encodeDescription(const Description& d, double* out);   // out has describeEncodedLength(d) values

/** The handle. Not thread-safe (one caller at a time). */
class Resampler {
public:
    /** Builds the cascade; null on failure with *status set (status may be null). doubleFace (TEST BINDING, default false)
     *  gives the handle a double output ring so processDouble / flushDouble are served; otherwise the footprint is the float ring's
     *  memory exactly (a production handle never pays for the double face). */
    static Resampler* create(int src, int tgt, int channels, int mode, Status* status, bool doubleFace = false);
    ~Resampler();
    Resampler(const Resampler&) = delete;
    Resampler& operator=(const Resampler&) = delete;

    /** Interleaved float32 in/out. Returns the output frames written (<= maxOutputFrames); 0 while flushing. */
    int process(const float* input, int inputFrames, float* output, int maxOutputFrames);
    /** Finite tail, then 0. Sets the flushing FORCER. */
    int flush(float* output, int maxOutputFrames);
    /** TEST BINDING: the double face of process (input and output are the core's own precision; see the header comment).
     *  Returns kDoubleFaceNotEnabled (negative) on a handle created without doubleFace. */
    int processDouble(const double* input, int inputFrames, double* output, int maxOutputFrames);
    /** TEST BINDING: the double face of flush; kDoubleFaceNotEnabled on a handle created without doubleFace. */
    int flushDouble(double* output, int maxOutputFrames);
    /** Zeroes all state, clears the FORCER, re-arms the leading-delay trim. */
    void reset();

    int channels() const;
    int sourceRate() const;
    int targetRate() const;
    int mode() const;
    const Description& description() const;   ///< the same record describe() returns for this handle's arguments
    double passbandEdge() const;

    // Diagnostics / test access (no production setter).
    int widestCoreCall() const;               ///< the largest frame count any stage call received since create/reset
    int64_t droppedFrames() const;            ///< INPUT frames lost (one unit) because the undelivered output exceeded the ring's slack (see TEST BINDING); nativeDroppedFrames
    bool flushing() const;
    uint64_t measuredWorkingSetBytes() const; ///< sum of the capacities actually allocated (cross-check of describe)

private:
    struct Impl;
    explicit Resampler(std::unique_ptr<Impl> impl);
    std::unique_ptr<Impl> impl_;
};

}  // namespace voxmachina::resampler_cascade
