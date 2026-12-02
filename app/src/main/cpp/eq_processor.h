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

#ifndef EQ_PROCESSOR_H
#define EQ_PROCESSOR_H

/**
 * Mode-aware equalizer engine.
 *
 * Single native handle hosting two coexisting sub-engines:
 *   - PARAMETRIC mode: biquad cascade (Audio EQ Cookbook coefficients,
 *     Direct Form II Transposed) in float64: the
 *     coefficients, the filter state and the whole cascade are double, with the
 *     fused multiply-adds spelled and the stereo pair run as one two-lane
 *     vector (deep_simd.h). The float entry eq_process widens once, runs the
 *     cascade, and casts to float once; eq_process_double is the interior.
 *   - GRAPHIC mode: partitioned overlap-save
 *     FIR convolution synthesized from the band table via
 *     synthesize_graphic_fir() and processed through a dedicated
 *     ConvolverState instance owned BY THIS engine (arch.DSP.3: not shared with
 *     DspStage.CONVOLVER's instance).
 *
 * Mode selection is a configure-time parameter (eq_configure's mode).
 * Mode-switch is a configure call, not destroy-recreate; both sub-engines
 * remain instantiated. Inactive engine's residual state is reset on switch
 * so re-entry is glitch-free (state hygiene).
 *
 * Threading contract:
 *   - eq_configure(): any thread (writes to back buffer, atomic swap;
 *     in graphic mode, also synthesizes FIR + rebuilds convolver under
 *     configure_mutex — kept off the audio thread)
 *   - eq_prepare_graphic_plan(), eq_plan_*(), eq_plan_free(): any thread (no live state)
 *   - eq_commit_graphic_plan(): under the caller's process lock; O(1)
 *   - eq_warm_from_history(): pacing thread only
 *   - eq_process(): pacing thread only (reads front buffer, owns filter state)
 *   - eq_reset(): pacing thread only (clears BOTH sub-engines' state)
 *   - eq_peak_gain_db(), eq_effective_pre_gain_db(), eq_is_flat(): any thread
 *     (read-only; mode-aware semantics)
 *
 * Private-convolver invariant: Convolver stage (DspStage.CONVOLVER) is unaffected.
 * The internal ConvolverState here is a private instance; it shares no
 * state with the user's room-IR convolver.
 * Doctrine anchor: arch.DSP.3
 *
 * Frame-count invariant: frame-count preserving. Both sub-engines write back the
 * exact frame count handed in (graphic mode buffers up to block_size frames
 * to feed the convolver, but always returns sample_count frames from a
 * matching output queue).
 * Doctrine anchor: arch.DSP.4
 */

#include "fir_synthesis.h"

#include <atomic>
#include <mutex>

static constexpr int EQ_MAX_BANDS = 31;
static constexpr int EQ_MAX_CHANNELS = 2;
static constexpr double EQ_DENORMAL_THRESHOLD = 1e-20;
/** Parametric sub-block ceiling (frames): eq_process runs its double scratch in blocks of at most this many frames. */
static constexpr int EQ_PROCESS_BLOCK_FRAMES = 1024;

/** EQ operating mode — must mirror Kotlin EqMode.ordinal. */
enum EqEngineMode {
    EQ_MODE_GRAPHIC    = 0,
    EQ_MODE_PARAMETRIC = 1,
};

/** FIR engine partition block sizes (the private graphic convolver's block; power of 2, >= 16, convolver.h contract).
 *  The block is chosen ONCE per state, at eq_create, by eq_fir_block_for_rate (the sample rate is invariant for the life of
 *  a state: a session at another rate builds a new EqProcessor, hence a new state), and it is also the EQ's intrinsic
 *  latency in frames (the pre-roll):
 *    - EQ_FIR_BLOCK_STANDARD = 256 wherever the tap tier is below the top one (compute_fir_tap_count < kMaxFirTapCount; including 352.8 / 384 kHz): 5.3 ms at 48 kHz, 1.3 ms at 192 kHz,
 *      0.73 ms at 352.8 kHz, 0.67 ms at 384 kHz.
 *    - EQ_FIR_BLOCK_TOP = 1024 wherever compute_fir_tap_count is the top tier, 65,536 taps (every rate above 480 kHz, so 705.6 kHz and above
 *      among the standard rates): 1.45 ms at 705.6 kHz, 1.33 ms at
 *      768 kHz. That is 768 frames more than the standard block there: +1.09 ms at 705.6 kHz, +1.0 ms at 768 kHz, and at those
 *      rates only (at block 256 the float64 FDL cannot keep real time at
 *      the 65,536-tap tier on the target phone, because the FFT floor fixes F = 1024 and the partition shrinks to F - B = 768 taps;
 *      at block 1024 the partition is B = 1024 taps,
 *      F = 2048). The only consumer of this latency is the audio itself: the Engine reports no EQ latency upward (no A/V
 *      sync, gapless or crossfade term reads it), and the DSP apply seek-back (100 ms) exceeds it at every rate.
 *  Independent of the FIR tap count (which scales with sample rate). */
static constexpr int EQ_FIR_BLOCK_STANDARD = 256;
static constexpr int EQ_FIR_BLOCK_TOP = 1024;
/** The largest block any state uses: the input and output rings are allocated for it at eq_create, whatever the tier. */
static constexpr int EQ_FIR_BLOCK_MAX = EQ_FIR_BLOCK_TOP;
/** The one place the graphic convolver's block is chosen, and it is derived from the tap tier, not from a second rate threshold:
 *  EQ_FIR_BLOCK_TOP exactly when compute_fir_tap_count(rate) is the top tier (kMaxFirTapCount, 65,536 taps; every rate above
 *  480 kHz, i.e. 705.6 / 768 kHz among the standard rates), else EQ_FIR_BLOCK_STANDARD. */
inline int eq_fir_block_for_rate(int sample_rate_hz) {
    return compute_fir_tap_count(sample_rate_hz) == static_cast<size_t>(kMaxFirTapCount) ? EQ_FIR_BLOCK_TOP : EQ_FIR_BLOCK_STANDARD;
}

/** Maximum FIR tap count synthesize_graphic_fir can produce (65536 @ 705.6/768 kHz, == kMaxIrTaps). Documentation constant; not used for static buffer sizing. */
static constexpr int EQ_FIR_MAX_TAPS = 65536;

/** Filter types — must match Kotlin FilterType.ordinal */
enum EqFilterType {
    EQ_FILTER_PEAK      = 0,
    EQ_FILTER_LOW_SHELF  = 1,
    EQ_FILTER_HIGH_SHELF = 2,
    EQ_FILTER_HIGH_PASS  = 3,
    EQ_FILTER_LOW_PASS   = 4,
};

/** Biquad coefficients — normalized (a0 = 1), float64. */
struct EqCoeffs {
    double b0, b1, b2, a1, a2;
};

/** Immutable coefficient snapshot — double-buffered for lock-free configure/process */
struct EqConfigSnapshot {
    EqCoeffs coeffs[EQ_MAX_BANDS];
    bool enabled[EQ_MAX_BANDS];
    /** Configured EqFilterType per band (-1 when disabled or unused): selects the band's kernel spelling. */
    int filter_type[EQ_MAX_BANDS];
    int band_count;
    double pre_gain_linear;  // float64: computed via resampler_trig::exp
    float peak_gain_db;
    float preamp_db;
    float headroom_db;
    /** Active sub-engine for this snapshot (graphic FIR or parametric biquad). */
    int mode;  // EqEngineMode value
    /** True iff configured band gains are zero (pre-synthesis predicate,
     *  gain-only gate for the graphic FIR; bands_identity, not this, matches EqConfiguration.isFlat() for bands). */
    bool band_table_flat;
    /** Type-aware identity for the status answer eq_is_flat ONLY: band_table_flat AND no enabled
     *  HIGH_PASS / LOW_PASS band (a cut is never identity, whatever its stored gain). Never read by the audio thread or the graphic FIR gates. */
    bool bands_identity;
};

/** Forward declaration — full type defined in convolver.cpp. */
struct ConvolverState;

/** Opaque graphic FIR kernel plan (eq_processor.cpp): a prepared kernel (pre-gain folded in) and the snapshot a commit publishes. */
struct EqKernelPlan;

/** Per-session native EQ state */
struct NativeEqState {
    int sample_rate_hz;
    int channel_count;

    // Double buffer: configure() writes to back, swaps. process() reads front.
    // reading_buffer: set by process() to indicate which buffer it's reading.
    // -1 = not reading. configure() spins if its write target is occupied.
    // configure_mutex: serializes concurrent configure() calls (not taken by process).
    EqConfigSnapshot buffers[2];
    std::atomic<int> front_index{0};       // 0 or 1
    std::atomic<int> reading_buffer{-1};   // -1 = idle, 0 or 1 = process is reading
    std::atomic<int> config_generation{0}; // bumped on every configure, detected by process for smoothing
    std::mutex configure_mutex;            // serializes configure() — never held by process()

    // Filter state — pacing thread only
    double w1[EQ_MAX_BANDS][EQ_MAX_CHANNELS];
    double w2[EQ_MAX_BANDS][EQ_MAX_CHANNELS];

    // Parametric double scratch: EQ_PROCESS_BLOCK_FRAMES * EQ_MAX_CHANNELS doubles, allocated at eq_create
    // (nothing is allocated on the audio thread). Pacing thread only.
    double* parametric_scratch;

    // Coefficient smoothing — pacing thread only
    EqCoeffs current_coeffs[EQ_MAX_BANDS];
    int smoothing_remaining;
    int smoothing_block_size;
    int last_seen_generation;  // generation counter for config change detection (replaces pointer ABA)

    // ---- Graphic-mode FIR sub-engine ----
    //
    // The FIR sub-engine is built and torn down inside eq_configure when the
    // mode is GRAPHIC and the band table is non-flat. It is a DEDICATED
    // ConvolverState instance, NOT shared with DspStage.CONVOLVER (arch.DSP.3).
    //
    // Lifecycle:
    //   - graphic configure with non-flat bands: synthesize FIR taps,
    //     destroy any existing fir_convolver, create a new one with the new
    //     taps. Cached fir_peak_gain_db is recomputed.
    //   - graphic configure with flat bands: leave fir_convolver intact (it
    //     won't be invoked because eq_process gates on band_table_flat) but
    //     reset its filter state so a future re-engagement is clean.
    //   - parametric configure: reset fir_convolver state (hygiene). The
    //     allocation is retained — recreating on every mode-flip would be
    //     wasteful and would also require holding a heavy lock across alloc.
    //   - eq_reset(): reset BOTH biquad and FIR state.
    //   - eq_destroy(): tear down fir_convolver if non-null.
    //
    // input_pending_frames / output_pending_frames are simple ring-style
    // counters into fir_input_ring / fir_output_ring. The convolver consumes
    // exactly fir_block frames per call, but eq_process is given
    // arbitrary sample_count. We accumulate input frames until block_size,
    // run convolution, append to output queue, and emit at most sample_count
    // output frames per call. arch.DSP.4 frame-count preservation is honored
    // because output and input frame counts always match modulo the
    // intrinsic block_size delay (steady-state).
    ConvolverState* fir_convolver;  // owned; nullptr until first graphic configure
    int fir_convolver_taps;          // taps the convolver was built with (0 if none)
    float fir_peak_gain_db;          // cached for nativePeakGainDb
    // The plan that stands for the kernel the convolver serves (kernel_live: the convolver owns the kernel; the state owns this shell). Set when a
    // graphic convolver is built, replaced by eq_commit_graphic_plan, nullptr when there is no convolver.
    EqKernelPlan* fir_plan;

    // The convolver's block for this state, chosen at eq_create by eq_fir_block_for_rate and never changed (arch.DSP.2/.3: a
    // rate change builds a new state). It is the partition block, the ring unit, the pre-roll and the latency, in frames.
    int fir_block;

    // Block-aligned ring buffers for feeding the convolver from arbitrary-
    // sized eq_process() blocks. Sized at eq_create for stereo + EQ_FIR_BLOCK_MAX
    // capacity per side, so no tier ever allocates later. Pacing thread only.
    double* fir_input_ring;  // [EQ_FIR_BLOCK_MAX * EQ_MAX_CHANNELS] float64; fir_block frames are used
                             // Carries up to (block-1) frames across calls.
    int fir_input_count;     // frames accumulated in fir_input_ring [0, fir_block)

    // Output ring sized at eq_create. eq_process_impl hands the graphic core at most EQ_PROCESS_BLOCK_FRAMES (1024) frames per call,
    // so a call of n <= 1024 frames stacks, on top of a carry of at most one block, at most nc = ceil((block - 1 + n) / block) convolves:
    // carry + nc * block <= block + (n + 2 * block - 2) < n + 3 * block <= 4 * 1024 frames at every tier (block <= EQ_FIR_BLOCK_MAX).
    // That bound does not grow with the sample rate or the chunk size, and FIR_OUTPUT_RING_MIN_FRAMES (4096) meets it. The allocation
    // keeps a larger rate-scaled rule as slack:
    //   max(4096, max(1, sampleRateHz/100) + 4*1024) rounded up to a 1024 boundary
    // (a multiple of every block in use); the guard in eq_process_graphic_fir never fires inside either bound.
    static constexpr int FIR_OUTPUT_RING_MIN_FRAMES = 4096;
    int fir_output_ring_capacity;  // actual allocated frames (>= FIR_OUTPUT_RING_MIN_FRAMES)
    double* fir_output_ring; // [fir_output_ring_capacity * EQ_MAX_CHANNELS] float64
    int fir_output_head;     // read index in fir_output_ring (frames)
    int fir_output_tail;     // write index in fir_output_ring (frames)

    // Pre-roll flag: set true after eq_configure has seeded the output ring
    // with one block (fir_block) of zero-padded-input convolution. Ensures steady-state
    // calls always have at least one block queued, so phase-2 drain can
    // satisfy `frames` even when chunk-size does not divide block-size.
    // Without pre-roll: Call 1 enters with oq_carry=0; phase-1 produces
    // floor(frames/block) blocks of output; phase-2 needs `frames` frames →
    // under-filled by `frames - floor(frames/block)*block`. With pre-roll,
    // oq_carry=block at first call → satisfies the worst-case under-fill.
    bool fir_pre_rolled;
};

// ---- API ----

NativeEqState* eq_create(int max_bands, int channel_count, int sample_rate_hz);
void eq_destroy(NativeEqState* state);

/**
 * Configure EQ bands.
 *
 * Mode-aware:
 *   - mode == EQ_MODE_PARAMETRIC: computes biquad coefficients from band
 *     parameters; resets the FIR sub-engine's filter state (state hygiene).
 *   - mode == EQ_MODE_GRAPHIC: invokes synthesize_graphic_fir() to build
 *     a minimum-phase FIR from the band table, rebuilds the engine's
 *     internal partitioned-overlap-save convolver, and resets biquad
 *     state. The biquad coefficient snapshot is also computed (it stays
 *     unused while in graphic mode) so that a subsequent mode-flip back
 *     to PARAMETRIC has correct coefficients without an extra configure.
 *
 * Safe to call from any thread — writes to back buffer, atomic swap.
 * Heavy work (FIR synthesis + convolver rebuild) is gated by the existing
 * configure_mutex and runs OFF the audio thread.
 */
void eq_configure(NativeEqState* state,
                  const float* frequencies, const float* gains_db,
                  const float* q_values, const int* filter_types,
                  const bool* enabled, int band_count,
                  float preamp_db, float headroom_db,
                  int mode);

/**
 * Process audio in-place. Widen once to float64, pre-gain and (PARAMETRIC) every band or (GRAPHIC)
 * the FIR convolution in double, cast to float once, in sub-blocks of at most
 * EQ_PROCESS_BLOCK_FRAMES frames. Pacing thread only. Reads front buffer for coefficients.
 *
 * @param buffer Interleaved float32 samples (mono or stereo).
 * @param sample_count Total samples (frames × channels).
 */
void eq_process(NativeEqState* state, float* buffer, int sample_count);

/**
 * The double face: the same processing on interleaved float64 samples, in place, with no
 * widening or casting (eq_process is a widen, this core, a cast), in both modes.
 * Same threading contract, smoothing schedule and frame accounting as eq_process.
 * Build with -DEQUAL_DEPTH_SCALAR to force the scalar kernel for stereo too (bit-identical).
 */
void eq_process_double(NativeEqState* state, double* buffer, int sample_count);

/**
 * ---- The graphic kernel hot swap (arch.DSP.1(c)) ----
 *
 * The graphic FIR kernel of a non-flat band table is prepared OFF the audio path and committed in O(1), keeping the FDL, the partial-block
 * rings and the output ring (the tap count is fixed per rate, so the geometry is unchanged). The PRE-GAIN is folded into the graphic kernel
 * (each tap times the gain in double-double, one rounding with the spectrum) from session build on, eq_configure included, so the graphic
 * path applies the pre-gain exactly once, inside the kernel. The parametric path is untouched.
 */

/** Prepare a graphic kernel plan for the band table (the arguments of eq_configure, mode GRAPHIC). Touches NO live state: safe on any thread.
 *  Returns nullptr when the table is flat, the arguments are unusable, or creation fails. The caller owns the plan until a commit succeeds
 *  (eq_commit_graphic_plan) or frees it (eq_plan_free). */
EqKernelPlan* eq_prepare_graphic_plan(int sample_rate_hz, int channel_count,
                                      const float* freqs, const float* gains_db, const float* qs, const int* types, const bool* enabled,
                                      int count, float preamp_db, float headroom_db);

/** The plan's measured peak (dB, before the fold) and its effective pre-gain (preamp + headroom + auto-attenuation, dB): diagnostics for the
 *  caches a commit refreshes. 0 for nullptr. */
float eq_plan_peak_gain_db(const EqKernelPlan* plan);
float eq_plan_effective_pre_gain_db(const EqKernelPlan* plan);

/** Free a plan the caller owns (a refused or retired one). nullptr is a no-op. Off the audio thread. */
void eq_plan_free(EqKernelPlan* plan);

/**
 * Commit a prepared plan: O(1), no allocation. Returns 0 on success: the plan is now owned by the state, and *out_old receives the previous
 * kernel plan (never nullptr on success), which the caller frees (eq_plan_free) OFF the audio thread. Returns nonzero when refused (the plan
 * stays the caller's, *out_old untouched, the state unchanged): the state is not graphic-live (1); the taps, block, channel count or sample
 * rate differ from the state's (2); the convolver refused the kernel (3); bad arguments (-1). Keeps the FDL, the partial-block rings and the
 * output ring; publishes the plan's snapshot (peak, pre-gain factor, band table) the way eq_configure does. Serialised against eq_configure;
 * the caller serialises it against eq_process (the Kotlin nativeCallLock). It switches the filter at one block boundary, which is a step:
 * the Engine commits only with NO live session; a live edit is a warm flip to a second state.
 */
int eq_commit_graphic_plan(NativeEqState* state, EqKernelPlan* plan, EqKernelPlan** out_old);

/**
 * Fill the graphic FIR FDL from input history by forward transforms only (the warmed incoming form of an EQ-internal transition into
 * graphic non-flat, after eq_configure has built the convolver). `interleaved` is `frames` frames of the EQ input, the most recent last;
 * the same history is passed on every call of one fill. Each call does at most `max_units` history-block transforms and returns the units
 * remaining (0 = done; also 0 when there is no graphic convolver). Frames waiting in the EQ input ring are excluded from the history so the
 * convolver block grid stays aligned. Pacing thread only.
 */
int eq_warm_from_history(NativeEqState* state, const float* interleaved, int frames, int max_units);

/** Reset filter state (w1, w2) and smoothing. Pacing thread only. */
void eq_reset(NativeEqState* state);

// ---- Diagnostics (any thread, read-only) ----

float eq_peak_gain_db(const NativeEqState* state);
float eq_effective_pre_gain_db(const NativeEqState* state);
bool eq_is_flat(const NativeEqState* state);

/** Frames of latency the EQ currently holds (its pre-filled block): the state's fir_block while the graphic FIR is the live path (graphic
 *  mode, a non-empty and non-flat band table, a convolver present), else 0 (parametric, flat, no convolver, null state). This is the latency
 *  block only, not the whole end-of-stream tail: the processor adds the FIR's taps - 1 (eq_get_fir_taps) to it, so its tail is block + taps - 1.
 *  Reads the front snapshot like the other diagnostics; the block never changes after eq_create. */
int eq_get_tail_frames(const NativeEqState* state);

/** The tap count the graphic FIR uses at this state's sample rate (the compute_fir_tap_count tier), whether or not the FIR is live: the one
 *  source of truth for callers that size a warm history. Immutable after eq_create (the rate never changes); any thread. 0 for null. */
int eq_get_fir_taps(const NativeEqState* state);

#endif // EQ_PROCESSOR_H
