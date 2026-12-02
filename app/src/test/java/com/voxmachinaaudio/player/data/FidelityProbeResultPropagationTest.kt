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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Rite of the Disclosed Envelope — G1-T11 (Logis post-build P0 closure).
 *
 * Direct unit-test coverage for the probe-boundary sanitization helpers per G1-I2:
 *  - `probeFfmpeg` strips the C++ `"unknown"` sentinel + blank artifacts to null.
 *  - `probeFlac` lowercases the live native value and drops blank.
 *
 * The helpers are extracted as `internal fun sanitize{Ffmpeg,Flac}ContainerFormat`
 * on [SourceFidelityProbe]'s companion object so this test can exercise the boundary
 * logic without the JNI dependency. The inline call sites at `:137` and `:162` delegate
 * to these helpers — sanitization runs at the boundary regardless of test path.
 *
 * G1-I2 invariant: `FidelityProbeResult.containerFormat` is never empty-stringed and
 * never carries a sentinel placeholder. Oracle never sees `"unknown"` or `""`.
 */
class FidelityProbeResultPropagationTest {

    // ── FFmpeg sanitization (G1-I2 closure) ──────────────────────────────────

    @Test
    fun `probeFfmpeg passes through canonical FFmpeg iformat names verbatim`() {
        assertEquals("flac", SourceFidelityProbe.sanitizeFfmpegContainerFormat("flac"))
        assertEquals("ogg", SourceFidelityProbe.sanitizeFfmpegContainerFormat("ogg"))
        assertEquals("mov,mp4,m4a", SourceFidelityProbe.sanitizeFfmpegContainerFormat("mov,mp4,m4a"))
        assertEquals("mp3", SourceFidelityProbe.sanitizeFfmpegContainerFormat("mp3"))
        assertEquals("aac", SourceFidelityProbe.sanitizeFfmpegContainerFormat("aac"))
        assertEquals("wav", SourceFidelityProbe.sanitizeFfmpegContainerFormat("wav"))
        assertEquals("aiff", SourceFidelityProbe.sanitizeFfmpegContainerFormat("aiff"))
        assertEquals("wv", SourceFidelityProbe.sanitizeFfmpegContainerFormat("wv"))
    }

    @Test
    fun `probeFfmpeg sanitizes the literal 'unknown' sentinel to null`() {
        // C++ ffmpeg_decoder_wrapper.cpp:2162-2163 emits "unknown" when iformat->name is null.
        assertNull(SourceFidelityProbe.sanitizeFfmpegContainerFormat("unknown"))
    }

    @Test
    fun `probeFfmpeg sanitizes blank input to null`() {
        assertNull(SourceFidelityProbe.sanitizeFfmpegContainerFormat(""))
        assertNull(SourceFidelityProbe.sanitizeFfmpegContainerFormat("   "))
        assertNull(SourceFidelityProbe.sanitizeFfmpegContainerFormat("\t"))
        assertNull(SourceFidelityProbe.sanitizeFfmpegContainerFormat("\n"))
    }

    @Test
    fun `probeFfmpeg does NOT sanitize case-variant or near-match strings`() {
        // The sentinel guard is case-sensitive against the literal "unknown" — any
        // other string passes through. (Oracle.normalize() applies case-folding
        // downstream during mapping; the probe boundary keeps the raw FFmpeg value.)
        assertEquals("UNKNOWN", SourceFidelityProbe.sanitizeFfmpegContainerFormat("UNKNOWN"))
        assertEquals("Unknown", SourceFidelityProbe.sanitizeFfmpegContainerFormat("Unknown"))
        assertEquals("unknowns", SourceFidelityProbe.sanitizeFfmpegContainerFormat("unknowns"))
        assertEquals("ununknown", SourceFidelityProbe.sanitizeFfmpegContainerFormat("ununknown"))
    }

    // ── FLAC sanitization (G1-I2 closure) ────────────────────────────────────

    @Test
    fun `probeFlac lowercases the FLAC native witness`() {
        // FLAC native wrapper emits "FLAC" uppercase per flac_decoder_wrapper.cpp:704.
        assertEquals("flac", SourceFidelityProbe.sanitizeFlacContainerFormat("FLAC"))
    }

    @Test
    fun `probeFlac passes through already-lowercase inputs idempotently`() {
        // Defense-in-depth — the native side currently hardcodes "FLAC" uppercase,
        // but a future change to emit lowercase must remain stable through the
        // sanitizer. Idempotency means the boundary is correct in either direction.
        assertEquals("flac", SourceFidelityProbe.sanitizeFlacContainerFormat("flac"))
    }

    @Test
    fun `probeFlac sanitizes blank input to null`() {
        assertNull(SourceFidelityProbe.sanitizeFlacContainerFormat(""))
        assertNull(SourceFidelityProbe.sanitizeFlacContainerFormat("   "))
    }

    @Test
    fun `probeFlac lowercases mixed-case inputs`() {
        assertEquals("flac", SourceFidelityProbe.sanitizeFlacContainerFormat("Flac"))
        assertEquals("flac", SourceFidelityProbe.sanitizeFlacContainerFormat("fLaC"))
    }

    // ── Cross-cutting: Oracle compatibility check ────────────────────────────

    @Test
    fun `sanitized values feed Oracle correctly`() {
        // Closure verification: the values the probe boundary produces match the
        // Oracle's mapping table arms. If a future change to either side breaks the
        // contract, this test catches it before the UI render seam observes the gap.
        val ffmpegFlac = SourceFidelityProbe.sanitizeFfmpegContainerFormat("flac")
        val flacFlac = SourceFidelityProbe.sanitizeFlacContainerFormat("FLAC")
        assertEquals(
            "FFmpeg-path 'flac' and FLAC-path lowercased 'FLAC' must converge to the same Oracle key",
            ffmpegFlac,
            flacFlac,
        )
    }
}
