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

// MIRROR: copied from audio/NativeEqBridge.kt per charter.H1.
// Diff on DSP/transport changes.
// HERETICAL DELTA: UsbIsoJniBridge.ensureLoaded() replaced with direct System.loadLibrary.
// NOTE: external fun decls compile; JNI symbols for heretical package are provided by the native library.
package com.voxmachinaaudio.player.heretical.native

/**
 * Crucible of Frequency — JNI bridge for the mode-aware native EQ processor.
 * Heretical-package copy. JNI symbols for this package path are provided by the native library.
 *
 * All EQ math (coefficient computation, biquad cascade, FIR synthesis,
 * partitioned-overlap-save convolution, state management) lives in native C++.
 *
 * Loaded from voxmachina_secundus_transport (same .so as the USB transport, EQ,
 * convolver, and resampler). JNI symbols for the heretical package path are
 * provided by the native library.
 */
object NativeEqBridge {

    init {
        // HERETICAL DELTA: Direct load — no UsbIsoJniBridge trampoline.
        // Same .so; the heretical JNI symbols are in it.
        System.loadLibrary("voxmachina_secundus_transport")
    }

    @JvmStatic
    external fun nativeCreate(maxBands: Int, channelCount: Int, sampleRateHz: Int): Long

    @JvmStatic
    external fun nativeDestroy(handle: Long)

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

    @JvmStatic
    external fun nativeProcess(handle: Long, buffer: FloatArray, sampleCount: Int)

    @JvmStatic
    external fun nativeResetState(handle: Long)

    @JvmStatic
    external fun nativePeakGainDb(handle: Long): Float

    @JvmStatic
    external fun nativeEffectivePreGainDb(handle: Long): Float

    @JvmStatic
    external fun nativeIsFlat(handle: Long): Boolean

    /**
     * Frames of delay the EQ engine currently imposes on the stream: the FIR block (pre-roll) in GRAPHIC
     * mode, 0 in PARAMETRIC mode or when no graphic FIR is live. Read from the native state, never assumed
     * (the block is chosen per sample rate: 256, or 1024 at >= 705.6 kHz). Any thread.
     * NATIVE CONTRACT: returns the latency block only,
     * the frames eq_process holds back before the FIR's ring-out. The whole end-of-stream tail is that block
     * + the FIR's taps - 1 ([nativeFirTaps]); the EQ processor adds the taps - 1.
     */
    @JvmStatic
    external fun nativeTailFrames(handle: Long): Int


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
     * commits only with NO live session; a live edit is a warm flip (arch.DSP.1(c)(i)). Returns 0 on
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
