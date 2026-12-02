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

// Rite of the Undecimated Voice — Gate A. Unit tests for HereticalNativeDsdProbe (JVM branch).
// Zero engine.* or audio.* imports (C1 hermeticity).
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.session.HereticalNativeDsdProbe
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM-reachable branch coverage for [HereticalNativeDsdProbe].
 *
 * ## What runs here (JVM / plain unit tests)
 *
 * The project's `testOptions { unitTests.isReturnDefaultValues = true }` config means Android
 * stub methods return 0/null/false rather than throwing "Stub!". The SDK 36 android.jar used
 * by this project defines `AudioFormat.ENCODING_DSD = 31` at compile time, so the reflection
 * call in [HereticalNativeDsdProbe.encodingDsdConstant] SUCCEEDS on the JVM — returning 31.
 *
 * The probe then calls `AudioTrack.getMinBufferSize(bitClockHz, channelMask, 31)`. With
 * `isReturnDefaultValues = true`, this stub returns 0 (int default). Since 0 is not > 0,
 * `probe()` returns the UNSUPPORTED sentinel (`supported=false`, `minBufferBytes=0`,
 * `encodingDsd=null`).
 *
 * ## What is device-only
 *
 * The success path — `supported = true`, a positive `minBufferBytes`, a non-null `encodingDsd` —
 * requires a DAP ROM whose HAL responds positively to `getMinBufferSize` for ENCODING_DSD.
 * This cannot be exercised in a JVM unit test or emulator. Covered by field verification on
 * physical DAP hardware (Regent field-test protocol, campaign §V Gate B).
 *
 * ## Singleton memoization note
 *
 * [HereticalNativeDsdProbe] is a Kotlin `object` and memoizes its reflection result. On the JVM
 * the memoized value is always 31 (the SDK 36 field value), so test ordering within this JVM
 * process is safe — all tests observe the same deterministic memoized state.
 */
class HereticalNativeDsdProbeTest {

    /**
     * On the JVM with the SDK 36 android.jar, `AudioFormat.ENCODING_DSD` is defined and equals
     * 31. Reflection succeeds; the probe caches and returns 31 (not null).
     *
     * Note: on a device ROM that does NOT expose this field (e.g. a plain phone vendor build that
     * strips hidden API fields), reflection would throw NoSuchFieldException → the catch returns
     * null. That branch is device-only and cannot be forced on the JVM against SDK 36.
     */
    @Test
    fun encodingDsdConstant_isNonNull_onJvmWithSdk36Jar() {
        val constant = HereticalNativeDsdProbe.encodingDsdConstant()
        // 31 is the AOSP-defined value for ENCODING_DSD. If this changes in a future SDK revision,
        // the constant will still be non-null — the exact value is declared non-normative in the
        // probe's KDoc (value-drift caveat), but on SDK 36 it is 31.
        assertEquals(
            "ENCODING_DSD must be present in the SDK 36 android.jar stub at value 31",
            31,
            constant,
        )
    }

    /**
     * Even though `encodingDsdConstant()` returns 31 on the JVM, `AudioTrack.getMinBufferSize`
     * returns 0 (the int stub default under `isReturnDefaultValues = true`). Since 0 is not > 0,
     * `probe()` returns the UNSUPPORTED sentinel. All three sentinel fields are asserted.
     */
    @Test
    fun probe_returnsUnsupported_onJvm() {
        val result = HereticalNativeDsdProbe.probe(bitClockHz = 2_822_400)
        assertFalse("supported must be false: getMinBufferSize stub returns 0, which is not > 0", result.supported)
        assertEquals("minBufferBytes must be 0 in the unsupported sentinel", 0, result.minBufferBytes)
        assertNull(
            "encodingDsd must be null in the unsupported sentinel — not 0, to avoid ENCODING_DEFAULT confusion",
            result.encodingDsd,
        )
    }

    /**
     * Mono channel count variant: same UNSUPPORTED result regardless of [channelCount], because
     * `getMinBufferSize` returns 0 for any argument combination on the JVM stub.
     */
    @Test
    fun probe_returnsUnsupported_monoChannelCount_onJvm() {
        val result = HereticalNativeDsdProbe.probe(bitClockHz = 2_822_400, channelCount = 1)
        assertFalse(result.supported)
        assertEquals(0, result.minBufferBytes)
        assertNull(result.encodingDsd)
    }
}
