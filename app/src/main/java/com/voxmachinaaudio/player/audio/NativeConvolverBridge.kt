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
 * JNI bridge for the partitioned overlap-save
 * convolution engine.
 *
 * The IR is supplied at create time and copied into the convolver's internal
 * partition spectra during the call — there is no separate `loadIr` function.
 * IR replacement = destroy + recreate, matching the convolver's atomic-free
 * hot path. Per Constitutional Amendment Phase II
 * (behavioral divergence D1), IR changes and master-enable transitions are
 * DynamicTruth mutations that hot-swap the processor WITHOUT a session rebuild
 * — the destroy+recreate runs under the engine's convolverHotSwapLock and the
 * new processor is atomically injected into the live pacing session.
 *
 * Library load is delegated to [UsbIsoJniBridge.ensureLoaded] — same .so as
 * the USB transport, EQ processor, and resampler. No duplicate System.loadLibrary.
 *
 * Threading contract:
 * - [nativeCreate] / [nativeDestroy]: any thread (cold path, allocates).
 * - [nativeProcess] / [nativeReset]: pacing thread only (audio-thread-only on
 *   the native side, matches `convolver.h`'s doctrine).
 * - Diagnostic getters: any thread, read-only of immutable config.
 */
internal object NativeConvolverBridge {

    fun ensureLoaded() = UsbIsoJniBridge.ensureLoaded()

    /**
     * Create a convolver with the IR pre-loaded. Returns 0 (null handle) on
     * invalid parameters or allocation failure — caller treats 0 as failure
     * and inspects logcat (tag "Convolver") for the native error.
     *
     * @param sampleRateHz Signal-path sample rate (informational; the convolver
     *   does not resample, IR rate must already match the signal rate).
     * @param channelCount Signal channel count (1 or 2).
     * @param blockSize Frames per process call. Power of 2, >= 16.
     *   Sacred Imprint default: 1024.
     * @param irData IR sample data. Interleaved if [irChannels] == 2
     *   (L, R, L, R, ...). Length must equal `irTaps * irChannels`.
     * @param irTaps Per-channel IR length in samples. Range [1, 131072] (the native `kConvolverMaxRoomTaps`); the Kotlin ceiling for a rate, `min(131072, 65536 * 768000 / rate)`, lies inside it.
     * @param irChannels IR channel count (1 or 2). Stereo IR with mono signal
     *   is rejected by the native layer (returns 0).
     */
    @JvmStatic
    external fun nativeCreate(
        sampleRateHz: Int,
        channelCount: Int,
        blockSize: Int,
        irData: FloatArray,
        irTaps: Int,
        irChannels: Int,
    ): Long

    /** Release the convolver and its internal buffers. No-op on handle == 0. */
    @JvmStatic
    external fun nativeDestroy(handle: Long)

    /**
     * Process exactly `frames` frames of audio in place. `frames` must equal
     * the convolver's configured block size; partial blocks are not supported.
     *
     * @param buffer Interleaved float32 buffer of length `frames * channelCount`.
     * @param frames Frame count, must equal block size from create.
     */
    @JvmStatic
    external fun nativeProcess(handle: Long, buffer: FloatArray, frames: Int)

    /** Clear the FDL slots and time-domain overlap. Called on seek. */
    @JvmStatic
    external fun nativeReset(handle: Long)


    @JvmStatic external fun nativeGetPartitionCount(handle: Long): Int
    @JvmStatic external fun nativeGetIrTaps(handle: Long): Int
    @JvmStatic external fun nativeGetPeakIrGainDb(handle: Long): Float

    /**
     * The frequency of [nativeGetPeakIrGainDb]'s peak as a fraction of the convolver's sample rate (DC 0, Nyquist 0.5), measured with
     * the dB; NaN for an all-zero IR, a kernel not measured as a room's, or a null handle. The caller multiplies by its own rate.
     * Engine bridge only: the heretical lane does not read it.
     */
    @JvmStatic external fun nativeGetPeakIrFrequencyFraction(handle: Long): Float

    /**
     * The peak gain of an IR kernel, 20 * log10(max|H(f)|) over the kernel's frequency response (the maximum over channels),
     * and the frequency of that peak, measured natively with the same function that [nativeGetPeakIrGainDb] and
     * [nativeGetPeakIrFrequencyFraction] report for a created convolver. Needs no handle.
     * Returns `[dB, fraction of the sample rate]`: the dB is -Infinity for an all-zero IR, whose fraction is NaN.
     * Returns null ONLY when the measurement cannot run (allocation failure, a non-finite tap,
     * or arguments outside the measurer's range). Cold path, any thread, never the audio thread.
     *
     * @param ir Interleaved IR samples, length at least `frames * channels`.
     * @param frames Taps per channel, [1, 131072] (the native bound, 1,048,576 / 8, which equals the room's `kMaxRoomTaps`; the room's rate-aware ceiling, at most 131,072, lies inside it).
     * @param channels 1 or 2.
     */
    @JvmStatic
    external fun nativeMeasurePeakGainDb(ir: FloatArray, frames: Int, channels: Int): FloatArray?

    // ---- The room flip's warm (JNI contract g2_handoff_contract.md). A live IR change is a flip: a second state built with nativeCreate, warmed here; no kernel is prepared or committed from Kotlin. ----
    /**
     * Fill a freshly created state's FDL and overlap from INPUT HISTORY by forward transforms only (the flip's warm; the same
     * contract as `NativeEqBridge.nativeWarmFromHistory`): `interleaved` holds `frames` frames, the most recent last; the next
     * process call receives the frames that follow. Bounded: at most `maxUnits` history blocks per call. Returns the units
     * REMAINING (0 = the fill is complete), or -1 when the history cannot be used (the caller starts cold, declared).
     * Pacing thread only, under the native-call lock. Engine package only: the heretical lane has no flip.
     */
    @JvmStatic
    external fun nativeWarmFromHistory(handle: Long, interleaved: FloatArray, frames: Int, maxUnits: Int): Int
}
