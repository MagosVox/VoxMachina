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
 * JNI bridge to the WL-FC2 gain path test harness.
 *
 * Loads `libgain_spike.so` — a debug-only native library compiled from
 * `usb_iso_transport.cpp` with `-DGAIN_TEST_HARNESS_ENABLED`. That compile
 * definition unlocks the `nativeApplyGainForTest` entry point inside the
 * transport source, which sets the exact same globals that the production
 * `ApplyGain()` reads, calls the real `ApplyGain()`, then restores globals.
 *
 * **Architectural guarantee:** `nativeApplyGainForTest` invokes the actual
 * production `ApplyGain()` function without any reimplementation. If the
 * production gain logic changes incorrectly, the instrumented fixtures in
 * [NativeGainPathTest] will detect it. This bridge cannot lie by divergence.
 *
 * **Infrastructure rationale:** JNI requires the native `.so` to be loaded
 * from device memory; JVM-side unit tests (`test/`) cannot load Android
 * native libraries. Therefore the fixture set lives in `androidTest/` and
 * runs on a connected device or emulator. This matches the [FftRealBridge]
 * precedent established for Sacred Imprint Gate 0.
 *
 * **Why not `GainSaturationReferenceTest`?** That test validates a pure-Kotlin
 * reimplementation of the gain math. It does not call the C++ `ApplyGain()`.
 * Any divergence between the Kotlin reference and the C++ production code
 * would be invisible to it — exactly the category of defect that produced two
 * consecutive P1s in WL-FC2 fix-pass rounds. This bridge closes that gap.
 *
 * Called from [NativeGainPathTest] only. Never shipped in the production APK.
 */
internal object GainTestHarnessBridge {

    init {
        System.loadLibrary("gain_spike")
    }

    /**
     * Apply the production native gain path to [samples] with the given
     * configuration, and return the post-gain wire bytes.
     *
     * The input [samples] array is NOT mutated; a copy is passed to native.
     * The returned array is a freshly allocated buffer of the same length.
     *
     * @param subslotSize   Wire container size in bytes per sample: 2, 3, or 4.
     *                      Maps directly to `g_subslot_size` (the switch key in
     *                      `ApplyGain()`).
     * @param gainShiftBits Bit-shift for MSB-justified formats:
     *                      - 0  for S16_LE, S24_3LE, S32_LE, S24_IN_32_LSB
     *                      - 8  for S24_IN_32, S16_IN_S24_3LE
     *                      - 16 for S16_IN_4BYTE_SUBSLOT
     *                      Matches [PayloadFormat.gainShiftBits()].
     * @param gainLeft      Linear gain for the left (or mono) channel.
     * @param gainRight     Linear gain for the right channel.
     * @param channelCount  1 (mono) or 2 (stereo).
     * @param bytesPerFrame [subslotSize] * [channelCount] — used by `ApplyGain`
     *                      to compute the frame count from the buffer length.
     * @param ditherSeed    Seed for the TPDF LCG. For deterministic dither-off
     *                      tests use gain == 1.0f (unity bypass) or use a known
     *                      seed and assert with tolerance.
     * @param samples       Input PCM bytes in the wire format implied by
     *                      [subslotSize] and [gainShiftBits]. Length must be a
     *                      whole multiple of [bytesPerFrame].
     * @return Post-gain wire bytes, same length as [samples].
     */
    @JvmStatic
    external fun nativeApplyGainForTest(
        subslotSize: Int,
        gainShiftBits: Int,
        gainLeft: Float,
        gainRight: Float,
        channelCount: Int,
        bytesPerFrame: Int,
        ditherSeed: Long,
        samples: ByteArray,
    ): ByteArray
}
