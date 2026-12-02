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

package com.voxmachinaaudio.player.heretical.session

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * ABI-seam coverage for the G1 AAudio format-constant swap-back (Rite of the Realized Concord).
 *
 * ## What is tested
 *
 * The NDK `aaudio.h` truth is `AAUDIO_FORMAT_PCM_I16 = 1`, `AAUDIO_FORMAT_PCM_FLOAT = 2`.
 * The codebase previously had these transposed (FLOAT=1, I16=2). This test suite exercises the
 * JVM-testable readback seam — [bytesPerSampleForAAudioFormat] in [ResolvePassthroughSource] —
 * which references [HereticalAAudioSink]'s const-val constants via compile-time inlining, so the
 * native-loading clinit does NOT fire.
 *
 * All tests run on the JVM. No Android framework, no JNI, no instrumentation required.
 *
 * ## Assertions structure
 *
 * §1  Constant values — the declared Kotlin constants carry the correct NDK integer values.
 * §2  Bytes-per-sample — [bytesPerSampleForAAudioFormat] maps each format code to the correct
 *     byte width.
 * §3  NDK-value mapping — the raw integer codes (1 and 2) produce the correct byte widths,
 *     independent of the symbolic constants, so a future transposition is caught by both axes.
 * §4  Field-regression — the I16 path (NDK value 1) continues to map to 2 bytes/sample,
 *     guarding currently-working integer-passthrough devices from regressing.
 * §5  SinkSelector constant parity — SinkSelector's local copies must equal HereticalAAudioSink's
 *     canonical values (no independent-literal drift).
 */
class RealizedConcordAbiTest {

    // ── §1: Constant values ───────────────────────────────────────────────────────────────────

    @Test
    fun `NDK-truth I16 constant equals 1`() {
        assertEquals(
            "AAUDIO_FORMAT_PCM_I16 must equal 1 per NDK aaudio.h",
            1,
            HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16,
        )
    }

    @Test
    fun `NDK-truth FLOAT constant equals 2`() {
        assertEquals(
            "AAUDIO_FORMAT_PCM_FLOAT must equal 2 per NDK aaudio.h",
            2,
            HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT,
        )
    }

    @Test
    fun `constants are distinct`() {
        val different = HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16 !=
            HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT
        assertEquals("I16 and FLOAT constants must be distinct values", true, different)
    }

    // ── §2: Bytes-per-sample via symbolic constants ───────────────────────────────────────────

    @Test
    fun `bytesPerSample FLOAT symbolic returns 4`() {
        assertEquals(
            "FLOAT (symbolic) must yield 4 bytes/sample",
            4,
            bytesPerSampleForAAudioFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT),
        )
    }

    @Test
    fun `bytesPerSample I16 symbolic returns 2`() {
        assertEquals(
            "I16 (symbolic) must yield 2 bytes/sample",
            2,
            bytesPerSampleForAAudioFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16),
        )
    }

    @Test
    fun `bytesPerSample I24_PACKED symbolic returns 3`() {
        assertEquals(
            "I24_PACKED (symbolic) must yield 3 bytes/sample",
            3,
            bytesPerSampleForAAudioFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I24_PACKED),
        )
    }

    @Test
    fun `bytesPerSample I32 symbolic returns 4`() {
        assertEquals(
            "I32 (symbolic) must yield 4 bytes/sample",
            4,
            bytesPerSampleForAAudioFormat(HereticalAAudioSink.AAUDIO_FORMAT_PCM_I32),
        )
    }

    // ── §3: NDK-value mapping (raw integer codes) ─────────────────────────────────────────────
    //
    // These assert the raw integer literals so a future constant transposition is caught
    // independently of whether the symbolic-constant tests pass.

    @Test
    fun `NDK raw code 1 (I16) maps to 2 bytes per sample`() {
        assertEquals(
            "NDK format code 1 (I16) must yield 2 bytes/sample — pre-swap produced 4 (FLOAT)",
            2,
            bytesPerSampleForAAudioFormat(1),
        )
    }

    @Test
    fun `NDK raw code 2 (FLOAT) maps to 4 bytes per sample`() {
        assertEquals(
            "NDK format code 2 (FLOAT) must yield 4 bytes/sample — pre-swap produced 2 (I16)",
            4,
            bytesPerSampleForAAudioFormat(2),
        )
    }

    // ── §4: Field-regression — I16 path guard for currently-working devices ──────────────────
    //
    // Devices that successfully realize integer passthrough today map format code 1 → 2 bytes.
    // This assertion guards against any future edit that restores the transposed values.

    @Test
    fun `field-regression realized-I16 path NDK-value-1 yields 2 bytes per sample`() {
        val ndkI16Code = HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16  // must equal 1
        assertEquals(
            "Regression guard: I16 (NDK=1) must yield 2 bytes/sample; " +
                "restoring FLOAT=1/I16=2 would break currently-working integer-passthrough devices",
            2,
            bytesPerSampleForAAudioFormat(ndkI16Code),
        )
    }

    // ── §5: SinkSelector constant parity ─────────────────────────────────────────────────────
    //
    // SinkSelector declares its own copies of the AAudio constants for use in AAudioRequest.
    // They must equal HereticalAAudioSink's canonical values — no independent-literal drift.

    @Test
    fun `SinkSelector FLOAT constant matches HereticalAAudioSink canonical`() {
        assertEquals(
            "SinkSelector.AAUDIO_FORMAT_PCM_FLOAT must equal HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT",
            HereticalAAudioSink.AAUDIO_FORMAT_PCM_FLOAT,
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
        )
    }

    @Test
    fun `SinkSelector I16 constant matches HereticalAAudioSink canonical`() {
        assertEquals(
            "SinkSelector.AAUDIO_FORMAT_PCM_I16 must equal HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16",
            HereticalAAudioSink.AAUDIO_FORMAT_PCM_I16,
            SinkSelector.AAUDIO_FORMAT_PCM_I16,
        )
    }

    @Test
    fun `SinkSelector float request encoding equals NDK FLOAT (2)`() {
        // The float arms in SinkSelector pass AAUDIO_FORMAT_PCM_FLOAT in the AAudioRequest.
        // Post-fix this must equal 2 (NDK FLOAT) — pre-fix it was 1 (transposed to I16 territory).
        assertEquals(
            "Float AAudioRequest.encoding must equal 2 (NDK AAUDIO_FORMAT_PCM_FLOAT)",
            2,
            SinkSelector.AAUDIO_FORMAT_PCM_FLOAT,
        )
    }
}
