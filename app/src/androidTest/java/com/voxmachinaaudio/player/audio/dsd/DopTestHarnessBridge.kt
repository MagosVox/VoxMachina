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

package com.voxmachinaaudio.player.audio.dsd

/**
 * JNI bridge to the F20 DoP packing test harness.
 *
 * Loads `libdop_spike.so` — a debug-only native library compiled from
 * `usb_iso_transport.cpp` with `-DDOP_TEST_HARNESS_ENABLED`. That compile
 * definition unlocks the `nativePackDsdToDopForTest` entry point inside the
 * transport source, which seeds the one global the packer reads/mutates
 * (`g_dop_marker_even`), calls the real `PackDsdToDop()`, then restores it.
 *
 * **Architectural guarantee:** `nativePackDsdToDopForTest` invokes the actual
 * production, otherwise-`static` `PackDsdToDop()` function without any
 * reimplementation. If the production DoP packing logic changes incorrectly,
 * the instrumented fixtures in [NativeDopPackingBridgeTest] will detect it.
 * This bridge cannot lie by divergence. Mirrors the WL-FC2
 * `GainTestHarnessBridge` precedent exactly.
 *
 * **Why this closes coverage gap F20:** the existing
 * `app/src/test/.../audio/dsd/NativeDopPackingTest.kt` is tautological — it
 * only exercises the Kotlin `DopPacker` mirror, and the real native
 * `PackDsdToDop()` (`usb_iso_transport.cpp`) is otherwise reachable only from
 * the production `nativeWriteDsdDopOutput` JNI entry, which requires a live
 * USB transport session. This harness closes that gap the same way
 * `GainTestHarnessBridge` closed the analogous `ApplyGain()` gap.
 *
 * **Infrastructure rationale:** JNI requires the native `.so` to be loaded
 * from device memory; JVM-side unit tests (`test/`) cannot load Android
 * native libraries. Therefore the fixture set lives in `androidTest/` and
 * runs on a connected device or emulator.
 *
 * Called from [NativeDopPackingBridgeTest] only. Never shipped in the
 * production APK — `dop_spike` is gated on `CMAKE_BUILD_TYPE STREQUAL
 * "Debug"` in `CMakeLists.txt` and excludes `seal_check.cpp`.
 */
internal object DopTestHarnessBridge {

    init {
        System.loadLibrary("dop_spike")
    }

    /**
     * Pack [rawDsd] through the production native `PackDsdToDop()` and return
     * the packed DoP S24_3LE wire bytes.
     *
     * @param rawDsd         Interleaved raw DSD bytes:
     *                       `[ch0_b0, ch1_b0, ch0_b1, ch1_b1, ...]` — 2 DSD
     *                       bytes per DoP frame per channel. Matches the
     *                       layout `readBytesInterleaved` produces in production.
     * @param dsdByteCount   Number of bytes of [rawDsd] to consume. Frame count
     *                       is derived as `dsdByteCount / (2 * channelCount)`,
     *                       matching `nativeWriteDsdDopOutput`.
     * @param channelCount   Channel count (2 = stereo).
     * @param reverseBits    If true, each DSD byte is bit-reversed via the
     *                       native LUT before packing (matches
     *                       `DopPacker.packInterleaved`'s `reverseBits` param).
     * @param markerEvenSeed Seeds `g_dop_marker_even` before the call (true =
     *                       first frame emits `MARKER_EVEN` / 0x05); restored
     *                       to its prior value after the call so tests never
     *                       leak marker-parity state into one another.
     * @return Packed DoP bytes, `frameCount * 3 * channelCount` long, in
     *         S24_3LE little-endian `[dsdLow, dsdHigh, marker]` per channel
     *         per frame. Zero-length on invalid or oversized input.
     */
    @JvmStatic
    external fun nativePackDsdToDopForTest(
        rawDsd: ByteArray,
        dsdByteCount: Int,
        channelCount: Int,
        reverseBits: Boolean,
        markerEvenSeed: Boolean,
    ): ByteArray
}
