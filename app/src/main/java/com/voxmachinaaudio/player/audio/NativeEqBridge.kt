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

package com.voxmachinaaudio.player.audio

/**
 * Crucible of Frequency — JNI bridge for the mode-aware native EQ processor.
 *
 * All EQ math (coefficient computation, biquad cascade, FIR synthesis,
 * partitioned-overlap-save convolution, state management) lives in native
 * C++, in double precision (float32 only at the hand-off). This bridge relays band parameters and the active
 * [EqMode] (Graphic FIR vs. Parametric biquad cascade) and delegates
 * processing. No coefficients, no IR taps cross the JNI boundary.
 *
 * FIR-engine entry points:
 *   - [nativeConfigure] now carries a `mode` parameter. mode == 0 (GRAPHIC)
 *     synthesizes a minimum-phase FIR via the engine's internal
 *     fir_synthesis path and rebuilds its private partitioned-overlap-save
 *     convolver instance. mode == 1 (PARAMETRIC) computes biquad
 *     coefficients (legacy behavior).
 *   - [nativeProcess] dispatches to FIR convolution or biquad cascade per
 *     the configured mode; identical signature.
 *   - [nativePeakGainDb] returns the synthesized FIR's post-min-phase
 *     `max|H(ω)|` in dB for graphic mode (TG.4); biquad cascade peak for
 *     parametric mode.
 *   - [nativeIsFlat] returns the band-table pre-synthesis predicate (TG.3) —
 *     mode-blind by design, matching `EqConfiguration.isFlat()`.
 *   - [nativeResetState] resets BOTH sub-engines uniformly (R6 mode-switch
 *     state hygiene): biquad delay-lines AND FIR convolver partition history.
 *
 * Loaded from voxmachina_secundus_transport (same .so as USB transport).
 */
object NativeEqBridge {

    // Library loaded by UsbIsoJniBridge init — shared .so, no duplicate load needed.

    /** Create native EQ state. Returns opaque handle. */
    @JvmStatic
    external fun nativeCreate(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long

    /** Destroy native EQ state. Must be called when EqProcessor is discarded. */
    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /**
     * Configure EQ bands and active engine mode.
     *
     * @param mode Engine mode ordinal — 0 = GRAPHIC (FIR synthesis),
     *             1 = PARAMETRIC (biquad cascade). Must mirror
     *             [com.voxmachinaaudio.player.engine.dsp.EqMode] ordinals.
     *
     * Safe to call from any thread (writes to back buffer, atomic swap).
     * Heavy work in graphic mode — FIR synthesis, convolver rebuild — runs
     * inside the native configure_mutex; not the audio thread.
     */
    @JvmStatic
    external fun nativeConfigure(
        handle: Long,
        frequencies: FloatArray,
        gainsDb: FloatArray,
        qValues: FloatArray,
        filterTypes: IntArray,
        enabled: BooleanArray,
        bandCount: Int,
        preampDb: Float,
        headroomDb: Float,
        mode: Int,
    )

    /**
     * Process audio buffer in-place. Routes to FIR convolution or
     * the double-precision biquad cascade per the configured mode.
     * Pacing thread only. Uses GetPrimitiveArrayCritical for zero-copy.
     *
     * @param buffer Interleaved float32 stereo samples.
     * @param sampleCount Total samples (frames × channels).
     */
    @JvmStatic
    external fun nativeProcess(handle: Long, buffer: FloatArray, sampleCount: Int)

    /** Reset filter state for BOTH sub-engines (biquad + FIR — R6). Pacing thread only. */
    @JvmStatic
    external fun nativeResetState(handle: Long)


    /**
     * Maximum positive gain in dB.
     * - Graphic mode: synthesized FIR's max magnitude `|H(ω)|` in dB on the
     *   FFT grid AFTER min-phase conversion (TG.4 — measured on the final
     *   deployed IR so auto-attenuation sees the actual rendered peak).
     * - Parametric mode: max gain across all enabled biquad bands.
     */
    @JvmStatic
    external fun nativePeakGainDb(handle: Long): Float

    /** Net pre-EQ gain in dB: preamp + headroom + autoAttenuation (the tempered stage's `H_t` is not pre-EQ gain: arch.DSP.1(d)). */
    @JvmStatic
    external fun nativeEffectivePreGainDb(handle: Long): Float

    /**
     * True iff the configured band table is flat: no enabled band alters the signal
     * (a PEAK/shelf at 0 dB is inert; an enabled HP/LP never is — TG.3 pre-synthesis
     * predicate; matches [com.voxmachinaaudio.player.engine.dsp.EqConfiguration.isFlat]
     * semantics on the band-table axis). Mode-blind by design — graphic
     * mode's synthesized FIR coefficients are never numerically bit-flat,
     * so the canonical chain-membership gate inspects the band table
     * before synthesis.
     */
    @JvmStatic
    external fun nativeIsFlat(handle: Long): Boolean

    /**
     * Frames of delay the EQ engine currently imposes on the stream: the FIR block (pre-roll) in GRAPHIC
     * mode, 0 in PARAMETRIC mode or when no graphic FIR is live. Read from the native state, never assumed
     * (the block is chosen per sample rate: 256, or 1024 at >= 705.6 kHz). Any thread.
     * NATIVE CONTRACT (end-of-stream tail): returns the latency block only,
     * the frames eq_process holds back before the FIR's ring-out. The whole end-of-stream tail is that block
     * + the FIR's taps - 1 ([nativeFirTaps]); the EQ processor adds the taps - 1.
     */
    @JvmStatic
    external fun nativeTailFrames(handle: Long): Int

    // ---- The warm hand-off (JNI contract g2_handoff_contract.md) ----

    /**
     * Prepare a graphic-FIR kernel plan OFF the live state: DD-designed kernel spectra with the pre-gain FOLDED in.
     * Touches no live state, so it is safe on any thread. Returns 0 when the table is flat or creation fails.
     */
    @JvmStatic
    external fun nativePrepareGraphicPlan(
        rate: Int,
        channels: Int,
        freqs: FloatArray,
        gains: FloatArray,
        qs: FloatArray,
        types: IntArray,
        enabled: BooleanArray,
        count: Int,
        preampDb: Float,
        headroomDb: Float,
    ): Long

    /** Peak gain in dB of a prepared plan (diagnostic). Any thread. */
    @JvmStatic
    external fun nativePlanPeakGainDb(plan: Long): Float

    /** Free a plan that was never committed, or the OLD plan a commit returned. Never on the audio thread. */
    @JvmStatic
    external fun nativeFreePlan(plan: Long)

    /**
     * Commit a prepared plan into the graphic state in O(1). It switches the filter at one block boundary, a step, so the Engine
     * commits only with NO live session; a live edit is a warm flip (arch.DSP.1(c)(i)). Amendment A1: returns 0 on
     * success with the previous plan handle (possibly 0 = none) in `outOld[0]`; nonzero when refused (not graphic-live, or
     * taps/block mismatch), `outOld` untouched and the caller still owns [plan]. A handle is NEVER compared by sign
     * (arm64 tagged pointers are negative jlongs). Call under the native-call lock; free `outOld[0]` OFF the audio thread.
     */
    @JvmStatic
    external fun nativeCommitGraphicPlan(handle: Long, plan: Long, outOld: LongArray): Int

    /**
     * Fill the graphic FIR's FDL from input history by forward transforms only (EQ-internal transitions into
     * graphic non-flat). At most [maxUnits] partition transforms per call; returns the units remaining (0 when done), or -1 when the array cannot be pinned or the arguments are bad (Kotlin then starts cold, declared).
     */
    @JvmStatic
    external fun nativeWarmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int

    /**
     * The graphic FIR's tap count at this state's sample rate (compute_fir_tap_count), live or not; 0 when [handle] is 0.
     * Any thread.
     */
    @JvmStatic
    external fun nativeFirTaps(handle: Long): Int
}
