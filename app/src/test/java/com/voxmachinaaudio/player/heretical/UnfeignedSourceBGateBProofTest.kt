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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Gate B proof artifact — Rite of the Unfeigned Source.
 *
 * ## Scope and seam justification (campaign §VII F1 / Gate B mandatory proof)
 *
 * The campaign requires: DSD → sourceBitsPerSample==1 WHILE sourceBytesPerSample==4;
 * FLAC 24-bit → ==24; MP3 → ==null AND bitrateKbps!=null; header-less FLAC → ==null.
 *
 * [HereticalSessionFactory.buildAudioSource] is Android/JNI-bound (native decoder handles,
 * ContentResolver, MediaExtractor). It CANNOT be driven in a JVM unit test. The minimal
 * internal seam exposed for proof purposes is:
 *
 * 1. [HereticalSourceTruthFactory] — the oracle-gating logic itself (pure Kotlin, no Android).
 *    Tested here with realistic inputs for each decode path.
 * 2. [HereticalDiagnosticsSnapshot] — the snapshot data class that carries the truth.
 *    Constructed with the truth values that the factory would produce at the commit sites,
 *    proving the snapshot ACCEPTS the oracle-gated nullable values and the stride field
 *    (bitsPerSample) is independent of the truth field (sourceBitsPerSample).
 *
 * Together, (1) + (2) trace: factory input → truth derivation → snapshot boundary.
 * The compile gate backstops that buildAudioSource actually calls the factory and writes
 * to sourceTruthBitDepth/sourceBitrateKbps (HereticalSegregationTest guards the imports).
 *
 * This mirrors the pattern from HereticalSourceTruthParityTest (Gate A) — pure oracle
 * assertions, no JNI. The proof artifact is narrower than the campaign would prefer for a
 * full end-to-end test but is the widest seam available without Android instrumentation.
 */
class UnfeignedSourceBGateBProofTest {

    // ── DSD: sourceBitsPerSample == 1 WHILE sourceBytesPerSample (stride) == 4 ──────

    /**
     * PROOF (F1 named mechanism): DSD oracle truth is 1; the stride field (bitsPerSample = 32)
     * is INDEPENDENT of the source-truth field (sourceBitsPerSample = 1).
     *
     * In production, buildAudioSource sets sourceBitDepthActual=32 (stride) and
     * sourceTruthBitDepth = forDsd("DSD64").bitDepth == 1 in separate fields, then both
     * snapshot commit sites write sourceBitsPerSample = sourceTruthBitDepth (not sourceBitDepth).
     * The snapshot below models the exact state after that commit.
     */
    @Test
    fun dsd_sourceBitsPerSample_is1_while_stride_bitsPerSample_is32() {
        // Step 1: oracle produces bitDepth=1 for DSD.
        val truth = HereticalSourceTruthFactory.forDsd("DSD64")
        assertEquals("DSD oracle bitDepth must be 1 (1-bit PDM)", 1, truth.bitDepth)
        assertNull("DSD oracle bitrateKbps must be null", truth.bitrateKbps)

        // Step 2: snapshot carries both independently.
        // bitsPerSample = 32 (float pipeline stride, load-bearing for WidenAtDecode).
        // sourceBitsPerSample = truth.bitDepth = 1 (the confessed source truth).
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 352_800,
            bitsPerSample = 32,              // DSD float stride — stays 32
            sourceBitsPerSample = truth.bitDepth, // 1 from oracle
            sourceBitrateKbps = truth.bitrateKbps, // null
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        // CORE ASSERTION: stride did NOT leak into source truth.
        assertEquals("DSD sourceBitsPerSample must be 1", 1, snap.sourceBitsPerSample)
        assertEquals("DSD pipeline stride bitsPerSample must remain 32", 32, snap.bitsPerSample)
        assertNull("DSD sourceBitrateKbps must be null", snap.sourceBitrateKbps)
        // Independence proof: the two fields are distinct.
        assertNotNull("sourceBitsPerSample must be non-null for DSD", snap.sourceBitsPerSample)
        assertEquals(
            "DSD sourceBitsPerSample (1) must NOT equal bitsPerSample (32) — stride did not leak",
            false,
            snap.sourceBitsPerSample == snap.bitsPerSample,
        )
    }

    // ── FLAC 24-bit: sourceBitsPerSample == 24 ────────────────────────────────────────

    /**
     * PROOF: 24-bit FLAC oracle yields bitDepth=24; snapshot carries it as non-null.
     */
    @Test
    fun flac24bit_sourceBitsPerSample_is24() {
        val truth = HereticalSourceTruthFactory.forFlac(rawBitDepth = 24)
        assertEquals("FLAC 24-bit oracle bitDepth must be 24", 24, truth.bitDepth)
        assertNull("FLAC bitrateKbps must be null", truth.bitrateKbps)

        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 96_000,
            bitsPerSample = 16,
            sourceBitsPerSample = truth.bitDepth, // 24
            sourceBitrateKbps = truth.bitrateKbps,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertEquals("FLAC 24-bit sourceBitsPerSample must be 24", 24, snap.sourceBitsPerSample)
        assertNull("FLAC sourceBitrateKbps must be null", snap.sourceBitrateKbps)
    }

    // ── MP3: sourceBitsPerSample == null AND sourceBitrateKbps != null ────────────────

    /**
     * PROOF: MP3 (lossy FFmpeg path) oracle yields bitDepth=null and bitrateKbps=320 for
     * 320kbps input. Snapshot carries both: sourceBitsPerSample=null and sourceBitrateKbps=320.
     */
    @Test
    fun mp3_sourceBitsPerSample_isNull_and_sourceBitrateKbps_nonNull() {
        // FFmpeg reports rawBitDepth=32 for MP3 (float output width) — oracle MUST gate it away.
        val truth = HereticalSourceTruthFactory.forFfmpeg(
            ffmpegCodecName = "mp3",
            rawBitDepth = 32,    // native FFmpeg lies: float output width, not source depth
            bitrateBps = 320_000,
            containerFormat = null,
            integerEligible = null, profile = -99,
        )
        assertNull("MP3 oracle bitDepth must be null (LOSSY gates rawBitDepth away)", truth.bitDepth)
        assertEquals("MP3 oracle bitrateKbps must be 320", 320, truth.bitrateKbps)

        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            sourceBitsPerSample = truth.bitDepth,     // null
            sourceBitrateKbps = truth.bitrateKbps,    // 320
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertNull("MP3 snapshot sourceBitsPerSample must be null", snap.sourceBitsPerSample)
        assertNotNull("MP3 snapshot sourceBitrateKbps must be non-null", snap.sourceBitrateKbps)
        assertEquals("MP3 snapshot sourceBitrateKbps must be 320", 320, snap.sourceBitrateKbps)
    }

    // ── Header-less FLAC: sourceBitsPerSample == null ─────────────────────────────────

    /**
     * PROOF (F10): FlacPcmSource now returns 0 when the FLAC header is absent (was ?: 16).
     * forFlac maps rawBitDepth=0 → bitDepth=null. Snapshot carries null.
     */
    @Test
    fun headerlessFlac_sourceBitsPerSample_isNull() {
        // FlacPcmSource now returns 0 for absent header (F10: ?: 0 replaces ?: 16).
        val truth = HereticalSourceTruthFactory.forFlac(rawBitDepth = 0)
        assertNull("Header-less FLAC oracle bitDepth must be null (F10)", truth.bitDepth)
        assertNull("Header-less FLAC bitrateKbps must be null", truth.bitrateKbps)

        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            sourceBitsPerSample = truth.bitDepth, // null
            sourceBitrateKbps = truth.bitrateKbps,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertNull("Header-less FLAC snapshot sourceBitsPerSample must be null", snap.sourceBitsPerSample)
    }

    // ── G3 sentinel guard: no ?: 0 re-mints the int sentinel ────────────────────────

    /**
     * G3: confirm that sourceBitsPerSample null is preserved as null through the snapshot
     * data class and does NOT become 0 via any implicit coercion. The `?: 0` re-mint
     * is the specific migration smell forbidden by the campaign.
     */
    @Test
    fun g3_null_sourceBitsPerSample_is_not_coerced_to_zero() {
        val snap = HereticalDiagnosticsSnapshot(
            codec = null,
            sampleRateHz = 44_100,
            bitsPerSample = 16,
            sourceBitsPerSample = null,
            sourceBitrateKbps = null,
            isCodecWitnessed = false,
            deviceProductName = "Speaker",
            profile = null,
        )
        assertNull("null sourceBitsPerSample must remain null — no ?: 0 coercion", snap.sourceBitsPerSample)
        // The render guard is != null, not > 0. Null must NOT pass the lossless branch.
        assertEquals(
            "null sourceBitsPerSample must NOT be treated as a valid depth",
            false,
            snap.sourceBitsPerSample != null,
        )
    }
}
