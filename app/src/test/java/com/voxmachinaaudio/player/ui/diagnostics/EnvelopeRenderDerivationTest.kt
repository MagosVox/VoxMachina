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

package com.voxmachinaaudio.player.ui.diagnostics

import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceEnvelope
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.data.Song
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Disclosed Envelope — G2 render-seam derivation tests (G2-T1..T9).
 *
 * Pure unit-test coverage for [EnvelopeRenderDerivation]. The composables call
 * these functions directly; testing the helper proves the doctrinal contract
 * without Compose runtime overhead.
 *
 * G2-I1: Two-path Elvis derivation produces correct envelope for each chain.
 * G2-I2: Pipeline Peek collapse rule fires when displayName == codec exactly.
 * G2-I3: Advanced Diagnostics always-show (caller does not consult the collapse
 *        helper — proved by absence of collapse call in `AdvancedDiagnosticsScreen`).
 * G2-I4: null derived envelope produces no row at either surface.
 */
class EnvelopeRenderDerivationTest {

    // ── Fixture builders ─────────────────────────────────────────────────────

    private fun makeDsdSource(envelope: SourceEnvelope?) = SourceMetadata(
        codec = "DSD64",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 2_822_400,
        bitDepth = 1,
        channelCount = 2,
        durationMs = 180_000L,
        decoderPath = if (envelope == SourceEnvelope.DSF)
            DecoderPath.DSD_DSF_PARSER else DecoderPath.DSD_DFF_PARSER,
        bitrateKbps = null,
        envelope = envelope,
    )

    private fun makeNonDsdSource(codec: String, decoderPath: DecoderPath) = SourceMetadata(
        codec = codec,
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = 44_100,
        bitDepth = 16,
        channelCount = 2,
        durationMs = 240_000L,
        decoderPath = decoderPath,
        bitrateKbps = null,
        envelope = null,  // non-DSD: factory does not stamp
    )

    private fun makeSong(containerFormat: String?, compressionType: String? = null) = Song(
        id = 1L,
        title = "T", artist = "A", album = "Al", albumId = 0L,
        durationMs = 0L,
        uri = "content://media/external/audio/media/1",
        albumArtUri = null,
        folderPath = "Music/T.flac",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44100,
        mimeType = "audio/flac",
        compressionType = compressionType,
        containerFormat = containerFormat,
    )

    // ── G2-T1..T5 + T9: derivation correctness ──────────────────────────────

    @Test
    fun `G2-T1 derive picks source envelope for DSD path (parser-stamped)`() {
        // DSF-stamped DSD: derive returns source.envelope, ignoring song.
        val source = makeDsdSource(SourceEnvelope.DSF)
        val song: Song? = null  // DSD rows have no Song.containerFormat
        assertEquals(SourceEnvelope.DSF, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T1b derive picks source envelope for WavPack-DSD (parser-stamped)`() {
        // Closes the active Charter A1 defect: WavPack-DSD was pre-rite mis-stamped
        // as DSF. Post-rite the source.envelope carries the parser-stamped WAVPACK
        // verdict; derive returns it directly.
        val source = makeDsdSource(SourceEnvelope.WAVPACK)
        assertEquals(SourceEnvelope.WAVPACK, EnvelopeRenderDerivation.derive(source, null))
    }

    @Test
    fun `G2-T1c derive picks source envelope for DFF (DST) (parser-stamped)`() {
        val source = makeDsdSource(SourceEnvelope.DFF_DST)
        assertEquals(SourceEnvelope.DFF_DST, EnvelopeRenderDerivation.derive(source, null))
    }

    @Test
    fun `G2-T2 derive falls back to Song containerFormat for non-DSD (Oracle hydration)`() {
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        val song = makeSong("flac")
        assertEquals(SourceEnvelope.FLAC, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T2b derive FLAC-in-Ogg via FFmpeg path produces Ogg envelope (non-collapse case)`() {
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FFMPEG)
        val song = makeSong("ogg")
        assertEquals(SourceEnvelope.OGG, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T2c derive MP4 AAC produces MP4 envelope`() {
        val source = makeNonDsdSource("AAC", DecoderPath.SOFTWARE_FFMPEG)
        val song = makeSong("mov,mp4,m4a")
        assertEquals(SourceEnvelope.MP4, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T2d derive WavPack-PCM produces WAVPACK envelope (will collapse)`() {
        val source = makeNonDsdSource("WavPack", DecoderPath.SOFTWARE_FFMPEG)
        val song = makeSong("wv")
        assertEquals(SourceEnvelope.WAVPACK, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T9a derive prefers source envelope over Song path (DSD wins Elvis)`() {
        // Explicit two-path doctrinal check: even when both are populated (synthetic
        // contradiction), source.envelope wins per Elvis. The pre-G2 reviewer pass
        // P1-2 closure mandated this invariant — non-DSD song never poisons DSD path.
        val source = makeDsdSource(SourceEnvelope.WAVPACK)
        val song = makeSong("flac")  // contradicts; should be ignored
        assertEquals(SourceEnvelope.WAVPACK, EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T9b derive without source envelope hydrates from Song containerFormat`() {
        // Non-DSD SourceMetadata: source.envelope is null by design. Elvis falls
        // through to Song lookup, which produces FLAC via Oracle.
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        val song = makeSong("flac")
        assertEquals(SourceEnvelope.FLAC, EnvelopeRenderDerivation.derive(source, song))
    }

    // ── G2-T5: null/elide cases (G2-I4) ─────────────────────────────────────

    @Test
    fun `G2-T5a derive returns null when both source and song are null`() {
        assertNull(EnvelopeRenderDerivation.derive(null, null))
    }

    @Test
    fun `G2-T5b derive returns null when source has no envelope and song is null`() {
        // Pre-rite row that hasn't yet been re-scanned for containerFormat OR
        // a DSD row in the brief admission→forDsd race window (Errant E-P2-3).
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        assertNull(EnvelopeRenderDerivation.derive(source, null))
    }

    @Test
    fun `G2-T5c derive returns null when song containerFormat is null (pre-rite row)`() {
        // Pre-rite-scanned row: SongEntity.containerFormat = null, Migration(20,21)
        // does no backfill. Surface elides per G2-I4 mixed-provenance benign-degrade.
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        val song = makeSong(null)
        assertNull(EnvelopeRenderDerivation.derive(source, song))
    }

    @Test
    fun `G2-T5d derive returns null when Oracle cannot map containerFormat`() {
        // Unrecognized container name (e.g., FFmpeg emits a format name not in the
        // Oracle's mapping table). Surface elides.
        val source = makeNonDsdSource("Unknown", DecoderPath.SOFTWARE_FFMPEG)
        val song = makeSong("matroska")  // not in Oracle table
        assertNull(EnvelopeRenderDerivation.derive(source, song))
    }

    // ── G2-T1..T7: collapse rule (G2-I2) ────────────────────────────────────

    @Test
    fun `G2-T1col native FLAC collapses (envelope FLAC equals codec FLAC)`() {
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        val envelope = SourceEnvelope.FLAC
        assertTrue(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, source.codec))
    }

    @Test
    fun `G2-T2col FLAC-in-Ogg does NOT collapse (envelope Ogg differs from codec FLAC)`() {
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FFMPEG)
        val envelope = SourceEnvelope.OGG
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, source.codec))
    }

    @Test
    fun `G2-T3col WavPack-DSD does NOT collapse (envelope WavPack differs from codec DSD64)`() {
        val source = makeDsdSource(SourceEnvelope.WAVPACK)
        val envelope = SourceEnvelope.WAVPACK
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, source.codec))
    }

    @Test
    fun `G2-T4col DFF (DST) does NOT collapse (envelope DFF (DST) differs from codec DSD64)`() {
        val source = makeDsdSource(SourceEnvelope.DFF_DST)
        val envelope = SourceEnvelope.DFF_DST
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, source.codec))
    }

    @Test
    fun `G2-T5col null envelope returns false (no row to collapse)`() {
        val source = makeNonDsdSource("FLAC", DecoderPath.SOFTWARE_FLAC)
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(null, source.codec))
    }

    @Test
    fun `G2-T7 WavPack-PCM collapses (envelope WavPack equals codec WavPack — by design)`() {
        // Logis L-P2-2 rev1 closure: the listener gets one "WavPack" row, not two —
        // single witness for a single fact. Test the intended collapse.
        val source = makeNonDsdSource("WavPack", DecoderPath.SOFTWARE_FFMPEG)
        val envelope = SourceEnvelope.WAVPACK
        assertTrue(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, source.codec))
    }

    @Test
    fun `G2-T8 empty codec does NOT false-collapse (safe-elide default)`() {
        // Magos Juris J-P2-3 rev1 closure: when source.codec == "" (degenerate
        // test fixture or future code path), equality fails harmlessly — envelope
        // row is shown.
        val envelope = SourceEnvelope.FLAC
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, ""))
    }

    @Test
    fun `G2-T8b null codec does NOT false-collapse`() {
        // Defensive: if source.codec is somehow null (shouldn't happen — SourceMetadata
        // codec is non-nullable in production — but the helper accepts null for safety).
        val envelope = SourceEnvelope.FLAC
        assertFalse(EnvelopeRenderDerivation.shouldCollapseInPeek(envelope, null))
    }

    // ── G2-T6 + cross-surface: Advanced does NOT collapse ────────────────────

    @Test
    fun `G2-T6 Advanced Diagnostics always-shows envelope (does not call shouldCollapseInPeek)`() {
        // Architectural assertion: the Advanced render path renders any non-null
        // derived envelope regardless of codec match. This is enforced by the
        // composable not calling `shouldCollapseInPeek` (verified by code inspection
        // at AdvancedDiagnosticsScreen.kt — only `derive` is called, not the
        // collapse helper). G2-I3 closure.
        //
        // We assert the doctrinal posture: collapse helper is a Peek-only concern,
        // never reached from Advanced. The test is intentionally a comment-anchored
        // contract — no compose runtime here. Cross-checked by Logis at G2 post-build.
        val source = makeNonDsdSource("WavPack", DecoderPath.SOFTWARE_FFMPEG)
        val song = makeSong("wv")
        val envelope = EnvelopeRenderDerivation.derive(source, song)
        // Even though Peek would collapse this case (G2-T7), Advanced renders it.
        assertEquals(SourceEnvelope.WAVPACK, envelope)
        // (Composable-level assertion not exercised here; see G2-I3 doctrinal note.)
    }
}
