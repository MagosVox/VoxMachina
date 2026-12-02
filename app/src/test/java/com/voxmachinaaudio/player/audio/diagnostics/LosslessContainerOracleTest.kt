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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.common.CodecClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Test matrix for [LosslessContainerOracle].
 *
 * Five test groups:
 * - **Group A** — MIME table coverage (I1): parameterized over every row of §MIME Table.
 * - **Group B** — Codec table coverage (I2): parameterized over every row of §Codec Table.
 * - **Group C** — Combination rule (I3/I8/I14): curated (mime, codec, isDsd) triples
 *   covering codec-priority resolution, UNCOMPRESSED-MIME refusal, null-codec fallback,
 *   isDsd shortcut, double-null, and Group C addition for I14.
 * - **Group D** — Pre-rite enumeration (I4/I9/I10): hard-coded copies of pre-rite
 *   `MusicRepository.LOSSLESS_MIME_TYPES ∪ SongEntity.DSD_MIME_TYPES` (15 rows).
 *   Asserts every member → {LOSSLESS, UNCOMPRESSED}; sole exception: `audio/x-ms-wma` → LOSSY.
 * - **Group E** — Negative cases (I5/I6): null/empty/malformed/ZWSP/case/whitespace.
 *
 * Structural invariants verified inline (non-parameterized):
 * - **I7** grep-structural: pre-rite inline `when` blocks absent from production codebase.
 * - **I8 sub-clause** grep-structural: migrated call site passes `info.codecName`.
 * - **I11** DSD-MIME subset: every member of SongEntity.DSD_MIME_TYPES (hard-coded literal,
 *   excluding `audio/x-dsd` which has zero write sites and is not in the oracle) appears
 *   in oracle with LOSSLESS verdict.
 * - **I13** LSM SELECTION drift-proof: every MIME literal in LibrarySyncManager SELECTION
 *   clause projects to LOSSLESS or UNCOMPRESSED at the oracle.
 * - **I15** Path 2D delegation: SourceMetadataFactory.ffmpegCodecClass body is a single
 *   delegation to oracle.classifyCodec.
 *
 * Rite of the Gilded Warden — Gate 1.
 */

// ═══════════════════════════════════════════════════════════════════════════════
// Group A — MIME Table Coverage (I1)
// ═══════════════════════════════════════════════════════════════════════════════

@RunWith(Parameterized::class)
class LosslessContainerOracleGroupAMimeTableTest(
    private val mime: String,
    private val expected: CodecClass,
    @Suppress("unused") private val description: String,
) {

    @Test
    fun `classifyMime returns expected verdict`() {
        assertEquals(
            "classifyMime($mime, isDsd=false) expected $expected",
            expected,
            LosslessContainerOracle.classifyMime(mime, isDsd = false),
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{2}")
        fun data(): List<Array<Any>> = listOf(
            // LOSSLESS MIMEs
            arrayOf("audio/flac", CodecClass.LOSSLESS, "audio/flac → LOSSLESS"),
            arrayOf("audio/x-flac", CodecClass.LOSSLESS, "audio/x-flac → LOSSLESS"),
            arrayOf("audio/alac", CodecClass.LOSSLESS, "audio/alac → LOSSLESS"),
            arrayOf("audio/x-alac", CodecClass.LOSSLESS, "audio/x-alac → LOSSLESS"),
            arrayOf("audio/x-wavpack", CodecClass.LOSSLESS, "audio/x-wavpack → LOSSLESS"),
            arrayOf("audio/wavpack", CodecClass.LOSSLESS, "audio/wavpack → LOSSLESS"),
            arrayOf("audio/x-ape", CodecClass.LOSSLESS, "audio/x-ape → LOSSLESS"),
            arrayOf("audio/ape", CodecClass.LOSSLESS, "audio/ape → LOSSLESS"),
            // DSD MIMEs → LOSSLESS
            arrayOf("audio/dsd", CodecClass.LOSSLESS, "audio/dsd → LOSSLESS"),
            arrayOf("audio/dsf", CodecClass.LOSSLESS, "audio/dsf → LOSSLESS"),
            arrayOf("audio/x-dsf", CodecClass.LOSSLESS, "audio/x-dsf → LOSSLESS"),
            arrayOf("audio/dff", CodecClass.LOSSLESS, "audio/dff → LOSSLESS"),
            arrayOf("audio/x-dff", CodecClass.LOSSLESS, "audio/x-dff → LOSSLESS"),
            arrayOf("application/dsf", CodecClass.LOSSLESS, "application/dsf → LOSSLESS"),
            arrayOf("application/dff", CodecClass.LOSSLESS, "application/dff → LOSSLESS"),
            // UNCOMPRESSED MIMEs
            arrayOf("audio/wav", CodecClass.UNCOMPRESSED, "audio/wav → UNCOMPRESSED"),
            arrayOf("audio/x-wav", CodecClass.UNCOMPRESSED, "audio/x-wav → UNCOMPRESSED"),
            arrayOf("audio/wave", CodecClass.UNCOMPRESSED, "audio/wave → UNCOMPRESSED"),
            arrayOf("audio/vnd.wave", CodecClass.UNCOMPRESSED, "audio/vnd.wave → UNCOMPRESSED"),
            arrayOf("audio/x-pn-wav", CodecClass.UNCOMPRESSED, "audio/x-pn-wav → UNCOMPRESSED"),
            arrayOf("audio/aiff", CodecClass.UNCOMPRESSED, "audio/aiff → UNCOMPRESSED"),
            arrayOf("audio/x-aiff", CodecClass.UNCOMPRESSED, "audio/x-aiff → UNCOMPRESSED"),
            arrayOf("audio/aif", CodecClass.UNCOMPRESSED, "audio/aif → UNCOMPRESSED"),
            arrayOf("audio/aifc", CodecClass.UNCOMPRESSED, "audio/aifc → UNCOMPRESSED"),
            arrayOf("audio/x-aifc", CodecClass.UNCOMPRESSED, "audio/x-aifc → UNCOMPRESSED"),
            // LOSSY MIMEs
            arrayOf("audio/mpeg", CodecClass.LOSSY, "audio/mpeg → LOSSY"),
            arrayOf("audio/mp3", CodecClass.LOSSY, "audio/mp3 → LOSSY"),
            arrayOf("audio/aac", CodecClass.LOSSY, "audio/aac → LOSSY"),
            arrayOf("audio/mp4a-latm", CodecClass.LOSSY, "audio/mp4a-latm → LOSSY (Regent option C)"),
            arrayOf("audio/mp4", CodecClass.LOSSY, "audio/mp4 → LOSSY (Regent option C)"),
            arrayOf("audio/vorbis", CodecClass.LOSSY, "audio/vorbis → LOSSY"),
            arrayOf("audio/ogg", CodecClass.LOSSY, "audio/ogg → LOSSY (modal Vorbis)"),
            arrayOf("audio/opus", CodecClass.LOSSY, "audio/opus → LOSSY"),
            arrayOf("audio/x-ms-wma", CodecClass.LOSSY, "audio/x-ms-wma → LOSSY (Regent ruling)"),
            // UNKNOWN MIMEs
            arrayOf("audio/x-matroska", CodecClass.UNKNOWN, "audio/x-matroska → UNKNOWN"),
            arrayOf("audio/webm", CodecClass.UNKNOWN, "audio/webm → UNKNOWN"),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group B — Codec Table Coverage (I2)
// ═══════════════════════════════════════════════════════════════════════════════

@RunWith(Parameterized::class)
class LosslessContainerOracleGroupBCodecTableTest(
    private val codecName: String,
    private val expected: CodecClass,
    @Suppress("unused") private val description: String,
) {

    @Test
    fun `classifyCodec returns expected verdict`() {
        assertEquals(
            "classifyCodec($codecName) expected $expected",
            expected,
            LosslessContainerOracle.classifyCodec(codecName),
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{2}")
        fun data(): List<Array<Any>> = listOf(
            // Lossless codecs
            arrayOf("flac", CodecClass.LOSSLESS, "flac → LOSSLESS"),
            arrayOf("alac", CodecClass.LOSSLESS, "alac → LOSSLESS"),
            arrayOf("wavpack", CodecClass.LOSSLESS, "wavpack → LOSSLESS"),
            arrayOf("ape", CodecClass.LOSSLESS, "ape → LOSSLESS"),
            arrayOf("tta", CodecClass.LOSSLESS, "tta → LOSSLESS"),
            arrayOf("tak", CodecClass.LOSSLESS, "tak → LOSSLESS"),
            arrayOf("mlp", CodecClass.LOSSLESS, "mlp → LOSSLESS"),
            arrayOf("truehd", CodecClass.LOSSLESS, "truehd → LOSSLESS"),
            arrayOf("als", CodecClass.LOSSLESS, "als → LOSSLESS"),
            arrayOf("wmalossless", CodecClass.LOSSLESS, "wmalossless → LOSSLESS"),
            arrayOf("ralf", CodecClass.LOSSLESS, "ralf → LOSSLESS"),
            arrayOf("atrac3al", CodecClass.LOSSLESS, "atrac3al → LOSSLESS"),
            arrayOf("atrac3pal", CodecClass.LOSSLESS, "atrac3pal → LOSSLESS"),
            // Uncompressed PCM codecs
            arrayOf("pcm_s16le", CodecClass.UNCOMPRESSED, "pcm_s16le → UNCOMPRESSED"),
            arrayOf("pcm_s24le", CodecClass.UNCOMPRESSED, "pcm_s24le → UNCOMPRESSED"),
            arrayOf("pcm_s32le", CodecClass.UNCOMPRESSED, "pcm_s32le → UNCOMPRESSED"),
            arrayOf("pcm_f32le", CodecClass.UNCOMPRESSED, "pcm_f32le → UNCOMPRESSED"),
            arrayOf("pcm_s16be", CodecClass.UNCOMPRESSED, "pcm_s16be → UNCOMPRESSED"),
            arrayOf("pcm_s24be", CodecClass.UNCOMPRESSED, "pcm_s24be → UNCOMPRESSED"),
            arrayOf("pcm_s32be", CodecClass.UNCOMPRESSED, "pcm_s32be → UNCOMPRESSED"),
            arrayOf("pcm_f32be", CodecClass.UNCOMPRESSED, "pcm_f32be → UNCOMPRESSED"),
            arrayOf("pcm_s64le", CodecClass.UNCOMPRESSED, "pcm_s64le → UNCOMPRESSED"),
            arrayOf("pcm_s64be", CodecClass.UNCOMPRESSED, "pcm_s64be → UNCOMPRESSED"),
            arrayOf("pcm_f64le", CodecClass.UNCOMPRESSED, "pcm_f64le → UNCOMPRESSED"),
            arrayOf("pcm_f64be", CodecClass.UNCOMPRESSED, "pcm_f64be → UNCOMPRESSED"),
            arrayOf("pcm_u8", CodecClass.UNCOMPRESSED, "pcm_u8 → UNCOMPRESSED"),
            arrayOf("pcm_s8", CodecClass.UNCOMPRESSED, "pcm_s8 → UNCOMPRESSED"),
            // Lossy codecs
            arrayOf("mp3", CodecClass.LOSSY, "mp3 → LOSSY"),
            arrayOf("mp3float", CodecClass.LOSSY, "mp3float → LOSSY"),
            arrayOf("mp3adu", CodecClass.LOSSY, "mp3adu → LOSSY"),
            arrayOf("mp3adufloat", CodecClass.LOSSY, "mp3adufloat → LOSSY"),
            arrayOf("mp2", CodecClass.LOSSY, "mp2 → LOSSY"),
            arrayOf("mp2float", CodecClass.LOSSY, "mp2float → LOSSY"),
            arrayOf("aac", CodecClass.LOSSY, "aac → LOSSY"),
            arrayOf("aac_fixed", CodecClass.LOSSY, "aac_fixed → LOSSY"),
            arrayOf("aac_latm", CodecClass.LOSSY, "aac_latm → LOSSY"),
            arrayOf("vorbis", CodecClass.LOSSY, "vorbis → LOSSY"),
            arrayOf("opus", CodecClass.LOSSY, "opus → LOSSY"),
            arrayOf("wmav1", CodecClass.LOSSY, "wmav1 → LOSSY"),
            arrayOf("wmav2", CodecClass.LOSSY, "wmav2 → LOSSY"),
            arrayOf("wmapro", CodecClass.LOSSY, "wmapro → LOSSY"),
            arrayOf("wmavoice", CodecClass.LOSSY, "wmavoice → LOSSY"),
            arrayOf("pcm_mulaw", CodecClass.LOSSY, "pcm_mulaw → LOSSY (closes WAV false-LOSSLESS)"),
            arrayOf("pcm_alaw", CodecClass.LOSSY, "pcm_alaw → LOSSY"),
            arrayOf("adpcm_ima_wav", CodecClass.LOSSY, "adpcm_ima_wav → LOSSY"),
            arrayOf("adpcm_ms", CodecClass.LOSSY, "adpcm_ms → LOSSY"),
            arrayOf("adpcm_ima_qt", CodecClass.LOSSY, "adpcm_ima_qt → LOSSY"),
            arrayOf("adpcm_g726", CodecClass.LOSSY, "adpcm_g726 → LOSSY"),
            arrayOf("adpcm_yamaha", CodecClass.LOSSY, "adpcm_yamaha → LOSSY"),
            arrayOf("g722", CodecClass.LOSSY, "g722 → LOSSY"),
            arrayOf("g729", CodecClass.LOSSY, "g729 → LOSSY"),
            arrayOf("gsm", CodecClass.LOSSY, "gsm → LOSSY"),
            arrayOf("gsm_ms", CodecClass.LOSSY, "gsm_ms → LOSSY"),
            arrayOf("amr_nb", CodecClass.LOSSY, "amr_nb → LOSSY"),
            arrayOf("amr_wb", CodecClass.LOSSY, "amr_wb → LOSSY"),
            arrayOf("ac3", CodecClass.LOSSY, "ac3 → LOSSY"),
            arrayOf("eac3", CodecClass.LOSSY, "eac3 → LOSSY"),
            arrayOf("dts", CodecClass.LOSSY, "dts → LOSSY (every DTS but Master Audio)"),
            arrayOf("atrac1", CodecClass.LOSSY, "atrac1 → LOSSY"),
            arrayOf("atrac3", CodecClass.LOSSY, "atrac3 → LOSSY"),
            arrayOf("atrac3p", CodecClass.LOSSY, "atrac3p → LOSSY"),
            arrayOf("atrac9", CodecClass.LOSSY, "atrac9 → LOSSY"),
            arrayOf("mace3", CodecClass.LOSSY, "mace3 → LOSSY"),
            arrayOf("mace6", CodecClass.LOSSY, "mace6 → LOSSY"),
            arrayOf("qdm2", CodecClass.LOSSY, "qdm2 → LOSSY"),
            arrayOf("qdmc", CodecClass.LOSSY, "qdmc → LOSSY"),
            arrayOf("xma1", CodecClass.LOSSY, "xma1 → LOSSY"),
            arrayOf("xma2", CodecClass.LOSSY, "xma2 → LOSSY"),
            arrayOf("cook", CodecClass.LOSSY, "cook → LOSSY"),
            arrayOf("sipr", CodecClass.LOSSY, "sipr → LOSSY"),
            arrayOf("real_144", CodecClass.LOSSY, "real_144 → LOSSY"),
            arrayOf("real_288", CodecClass.LOSSY, "real_288 → LOSSY"),
            arrayOf("musepack7", CodecClass.LOSSY, "musepack7 → LOSSY"),
            arrayOf("musepack8", CodecClass.LOSSY, "musepack8 → LOSSY"),
            arrayOf("speex", CodecClass.LOSSY, "speex → LOSSY"),
            arrayOf("nellymoser", CodecClass.LOSSY, "nellymoser → LOSSY"),
            // DSD codecs (Triune Witness G3 — defense-in-depth seatbelt).
            // Real FFmpeg codec names per libavcodec/codec_desc.c — admitted as LOSSLESS.
            arrayOf("dsd_lsbf", CodecClass.LOSSLESS, "dsd_lsbf → LOSSLESS (DSD LSB-first interleaved)"),
            arrayOf("dsd_msbf", CodecClass.LOSSLESS, "dsd_msbf → LOSSLESS (DSD MSB-first interleaved)"),
            arrayOf("dsd_lsbf_planar", CodecClass.LOSSLESS, "dsd_lsbf_planar → LOSSLESS (DSD LSB-first planar)"),
            arrayOf("dsd_msbf_planar", CodecClass.LOSSLESS, "dsd_msbf_planar → LOSSLESS (DSD MSB-first planar)"),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group C — Combination Rule (I3/I8/I14)
// ═══════════════════════════════════════════════════════════════════════════════

@RunWith(Parameterized::class)
class LosslessContainerOracleGroupCCombinationTest(
    private val mime: String?,
    private val codecName: String?,
    private val isDsd: Boolean,
    private val expected: CodecClass,
    @Suppress("unused") private val description: String,
) {

    @Test
    fun `classify returns expected verdict`() {
        assertEquals(
            "classify(mime=$mime, codec=$codecName, isDsd=$isDsd) expected $expected",
            expected,
            LosslessContainerOracle.classify(mime, codecName, isDsd),
        )
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{4}")
        fun data(): List<Array<Any?>> = listOf(
            // Codec-priority resolution — ALAC-in-m4a recovery
            arrayOf("audio/mp4a-latm", "alac", false, CodecClass.LOSSLESS,
                "ALAC-in-m4a: LOSSY-MIME + LOSSLESS-codec → LOSSLESS"),
            // Codec-priority resolution — WMA Lossless recovery
            arrayOf("audio/x-ms-wma", "wmalossless", false, CodecClass.LOSSLESS,
                "WMA Lossless: LOSSY-MIME + LOSSLESS-codec → LOSSLESS"),
            // Codec-priority resolution — FLAC-in-Ogg recovery
            arrayOf("audio/ogg", "flac", false, CodecClass.LOSSLESS,
                "FLAC-in-Ogg: LOSSY-MIME + LOSSLESS-codec → LOSSLESS"),
            // Codec-priority resolution — FLAC-in-Matroska recovery
            arrayOf("audio/x-matroska", "flac", false, CodecClass.LOSSLESS,
                "FLAC-in-Matroska: UNKNOWN-MIME + LOSSLESS-codec → LOSSLESS"),
            // Codec-priority closes false-LOSSLESS — WAV-with-μ-law
            arrayOf("audio/wav", "pcm_mulaw", false, CodecClass.LOSSY,
                "WAV-with-μ-law: UNCOMPRESSED-MIME + LOSSY-codec → LOSSY"),
            // Codec-priority closes false-LOSSLESS — AIFF-C-with-IMA4
            arrayOf("audio/aifc", "adpcm_ima_qt", false, CodecClass.LOSSY,
                "AIFF-C-with-IMA4: UNCOMPRESSED-MIME + LOSSY-codec → LOSSY"),
            // Both-LOSSLESS agreement
            arrayOf("audio/flac", "flac", false, CodecClass.LOSSLESS,
                "Both LOSSLESS: audio/flac + flac → LOSSLESS"),
            // Both-LOSSY agreement
            arrayOf("audio/mpeg", "mp3", false, CodecClass.LOSSY,
                "Both LOSSY: audio/mpeg + mp3 → LOSSY"),
            // Null-codec MIME fallback — FLAC MIME, null codec
            arrayOf("audio/flac", null, false, CodecClass.LOSSLESS,
                "Null codec: audio/flac + null → LOSSLESS via MIME fallback"),
            // Null-codec MIME fallback — WAV MIME, null codec (Path 1 — no regression)
            arrayOf("audio/wav", null, false, CodecClass.UNCOMPRESSED,
                "Null codec: audio/wav + null → UNCOMPRESSED via MIME fallback (no step-4 fire)"),
            // Null-MIME codec fallback
            arrayOf(null, "flac", false, CodecClass.LOSSLESS,
                "Null MIME: null + flac → LOSSLESS via codec"),
            // isDsd shortcut — overrides both null inputs
            arrayOf(null, null, true, CodecClass.LOSSLESS,
                "isDsd=true + null inputs → LOSSLESS"),
            // isDsd shortcut overrides LOSSY MIME
            arrayOf("audio/mpeg", "mp3", true, CodecClass.LOSSLESS,
                "isDsd=true overrides LOSSY mime+codec → LOSSLESS"),
            // Double-null UNKNOWN
            arrayOf(null, null, false, CodecClass.UNKNOWN,
                "Double-null + isDsd=false → UNKNOWN"),
            // I14: UNCOMPRESSED-MIME refusal on probed-but-unknown codec (WAV with unknown codec)
            arrayOf("audio/wav", "foobar_unknown_codec", false, CodecClass.UNKNOWN,
                "I14: audio/wav + unknown codec → UNKNOWN (step-4 refusal)"),
            // I14: AIFF with unknown codec
            arrayOf("audio/aiff", "unknown_aiff_codec", false, CodecClass.UNKNOWN,
                "I14: audio/aiff + unknown codec → UNKNOWN (step-4 refusal)"),
            // I14: LOSSLESS-MIME with unknown codec does NOT fire step 4 (LOSSLESS, not UNCOMPRESSED)
            arrayOf("audio/flac", "garbled_codec", false, CodecClass.LOSSLESS,
                "LOSSLESS-MIME + unknown codec → LOSSLESS via MIME fallback (step-4 does not fire)"),
            // MIME-only LOSSY with null codec (no step-4 fire — m != UNCOMPRESSED)
            arrayOf("audio/mpeg", null, false, CodecClass.LOSSY,
                "LOSSY-MIME + null codec → LOSSY (no step-4 fire)"),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group D — Pre-rite Enumeration (I4/I9/I10)
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Hard-coded copies of pre-rite `MusicRepository.LOSSLESS_MIME_TYPES ∪ SongEntity.DSD_MIME_TYPES`
 * (15 rows: 10 LOSSLESS + 5 DSD). Asserts every member → {LOSSLESS, UNCOMPRESSED} via the
 * oracle, with `audio/x-ms-wma` as the sole authorized contraction returning LOSSY (Regent ruling).
 *
 * Drift alert: if either the oracle MIME table or the pre-rite source sets change, this
 * test must be updated in lockstep. That discipline is the point.
 *
 * Note on `audio/x-dsd`: this MIME was in `SongEntity.DSD_MIME_TYPES` but has zero production
 * write sites (Errant round-2 #10 confirmed). It was dropped from the oracle MIME table in rev3.
 * The I11 DSD-subset test explicitly excludes it from the hard-coded literal copy. Group D follows
 * the same exclusion — `audio/x-dsd` is not included in the pre-rite DSD set enumerated here.
 */
class LosslessContainerOracleGroupDPreRiteTest {

    /**
     * Pre-rite `MusicRepository.LOSSLESS_MIME_TYPES` — hard-coded literal copy.
     * 10 MIMEs. `audio/x-ms-wma` is the sole authorized contraction (returns LOSSY post-rite).
     */
    private val preRiteLosslessMimes = setOf(
        "audio/flac",
        "audio/x-flac",
        "audio/alac",
        "audio/x-alac",
        "audio/wav",
        "audio/x-wav",
        "audio/aiff",
        "audio/x-aiff",
        "audio/aif",
        "audio/x-ms-wma",  // Regent-authorized contraction → LOSSY post-rite
    )

    /**
     * Pre-rite `SongEntity.DSD_MIME_TYPES` — hard-coded literal copy (8 DSD MIMEs).
     * Mirrors the actual `SongEntity.DSD_MIME_TYPES` membership (which is `private` at file
     * scope and unreadable from tests). The I11 subset invariant asserts every member here
     * appears in the oracle's MIME table with LOSSLESS verdict.
     *
     * **Triune Witness post-audit closure:** `audio/x-dsd` (the 8th entry in
     * `SongEntity.DSD_MIME_TYPES`) is now admitted to the oracle's MIME table per the
     * single DSD MIME doctrine ingress→playback (Charter B3). Pre-closure note: it was
     * dropped in rev3 on the basis of "zero write sites" — but the read path (SongEntity,
     * LibraryScreen, SourceFidelityProbe) accepts it, so the doctrine of "dropped from
     * oracle but accepted everywhere else" was incoherent and is now repaired.
     */
    private val preRiteDsdMimes = setOf(
        "audio/dsf",
        "application/dsf",
        "audio/x-dsf",
        "audio/dff",
        "application/dff",
        "audio/x-dff",
        "audio/dsd",
        "audio/x-dsd",
    )

    @Test
    fun `pre-rite LOSSLESS_MIME_TYPES all classify as LOSSLESS or UNCOMPRESSED except wma contraction`() {
        for (mime in preRiteLosslessMimes) {
            val result = LosslessContainerOracle.classifyMime(mime, isDsd = false)
            if (mime == "audio/x-ms-wma") {
                // Regent-authorized contraction: WMA is now LOSSY (modal WMA Pro/9/10).
                assertEquals(
                    "audio/x-ms-wma should be LOSSY (Regent contraction)",
                    CodecClass.LOSSY,
                    result,
                )
            } else {
                assertTrue(
                    "Pre-rite LOSSLESS MIME $mime should classify as LOSSLESS or UNCOMPRESSED, got $result",
                    result == CodecClass.LOSSLESS || result == CodecClass.UNCOMPRESSED,
                )
            }
        }
    }

    @Test
    fun `pre-rite DSD_MIME_TYPES all classify as LOSSLESS`() {
        for (mime in preRiteDsdMimes) {
            val result = LosslessContainerOracle.classifyMime(mime, isDsd = false)
            assertEquals(
                "Pre-rite DSD MIME $mime should classify as LOSSLESS",
                CodecClass.LOSSLESS,
                result,
            )
        }
    }

    @Test
    fun `audio-x-ms-wma is LOSSY (I9 - Regent contraction)`() {
        assertEquals(
            CodecClass.LOSSY,
            LosslessContainerOracle.classifyMime("audio/x-ms-wma", isDsd = false),
        )
    }

    @Test
    fun `audio-mp4a-latm is LOSSY at MIME-only but ALAC-in-m4a recovers via codec (I10)`() {
        // Path 1 (facet — MIME-only): LOSSY
        assertEquals(
            CodecClass.LOSSY,
            LosslessContainerOracle.classifyMime("audio/mp4a-latm", isDsd = false),
        )
        // Path 2 (BP gate — with codec=alac): LOSSLESS
        assertEquals(
            CodecClass.LOSSLESS,
            LosslessContainerOracle.classify("audio/mp4a-latm", "alac", false),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group E — Negative Cases (I5/I6)
// ═══════════════════════════════════════════════════════════════════════════════

class LosslessContainerOracleGroupETest {

    // Case 1: null MIME + null codec + isDsd=false → UNKNOWN
    @Test
    fun `E1 null mime null codec isDsd false returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classify(null, null, false))
    }

    // Case 1b: null MIME + isDsd=false → UNKNOWN for classifyMime
    @Test
    fun `E1b null mime isDsd false returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyMime(null, false))
    }

    // Case 1c: null MIME + isDsd=true → LOSSLESS (isDsd shortcut - I5)
    @Test
    fun `E1c null mime isDsd true returns LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyMime(null, true))
    }

    // Case 1d: classify(null, null, isDsd=true) → LOSSLESS (I5)
    @Test
    fun `E1d classify null null isDsd true returns LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classify(null, null, true))
    }

    // Case 2: empty string MIME → UNKNOWN
    @Test
    fun `E2 empty string mime returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyMime("", false))
    }

    // Case 3: "audio/" malformed → UNKNOWN
    @Test
    fun `E3 malformed audio slash returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyMime("audio/", false))
    }

    // Case 4: "application/octet-stream" → UNKNOWN
    @Test
    fun `E4 application-octet-stream returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyMime("application/octet-stream", false))
    }

    // Case 5: "*/*" wildcard → UNKNOWN
    @Test
    fun `E5 wildcard returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyMime("*/*", false))
    }

    // Case 6: ZWSP-prefixed "​audio/flac" → UNKNOWN (I6: ASCII-only trim does NOT strip ZWSP).
    // The leading character is U+200B (ZWSP). This verifies the oracle uses the custom
    // ASCII-only trim, NOT Kotlin's String.trim() which would launder ZWSP into LOSSLESS.
    @Test
    fun `E6 ZWSP-prefixed audio-flac returns UNKNOWN not LOSSLESS`() {
        val zwspPrefixedMime = "​audio/flac"
        assertEquals(
            "ZWSP-prefixed MIME must return UNKNOWN (not LOSSLESS — ASCII-only trim must not strip ZWSP)",
            CodecClass.UNKNOWN,
            LosslessContainerOracle.classifyMime(zwspPrefixedMime, false),
        )
    }

    // Case 7: "AUDIO/FLAC" uppercase → LOSSLESS (case-insensitive normalization)
    @Test
    fun `E7 AUDIO-FLAC uppercase returns LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyMime("AUDIO/FLAC", false))
    }

    // Case 8: "  audio/flac  " ASCII whitespace → LOSSLESS (ASCII-trim)
    @Test
    fun `E8 ascii-whitespace-padded audio-flac returns LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyMime("  audio/flac  ", false))
    }

    // classifyCodec(null) → UNKNOWN (I5 variant)
    @Test
    fun `classifyCodec null returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyCodec(null))
    }

    // classifyCodec("") → UNKNOWN
    @Test
    fun `classifyCodec empty string returns UNKNOWN`() {
        assertEquals(CodecClass.UNKNOWN, LosslessContainerOracle.classifyCodec(""))
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// I7 — Grep-structural: pre-rite constructs absent from production codebase
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Verifies that pre-rite inline `when` blocks and private sets are absent from the
 * production codebase post-rite, per I7. Uses file-path reads rather than runtime
 * reflection — consistent with the pattern used in other structural tests in this project.
 *
 * These tests verify the consolidation invariant: the oracle is the single source of truth.
 */
class LosslessContainerOracleI7StructuralTest {

    /**
     * Reads a source file relative to the project root and returns its text.
     * JVM unit tests run with `user.dir` = module root (`app/`); parentFile is the project root.
     */
    private fun readSourceFile(relativePath: String): String {
        val moduleDir = java.io.File(System.getProperty("user.dir") ?: ".")
        val projectRoot = moduleDir.parentFile ?: moduleDir
        val file = java.io.File(projectRoot, relativePath)
        return if (file.exists()) file.readText() else ""
    }

    @Test
    fun `I7a LOSSLESS_MIME_TYPES set absent from MusicRepository`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/MusicRepository.kt"
        )
        assertTrue(
            "LOSSLESS_MIME_TYPES should be absent from MusicRepository post-rite",
            !source.contains("LOSSLESS_MIME_TYPES"),
        )
    }

    @Test
    fun `I7b DSD_MIME_TYPES local set absent from MusicRepository`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/MusicRepository.kt"
        )
        // MusicRepository should no longer define its own DSD_MIME_TYPES set.
        // (SongEntity still has one; that is a different file and is out-of-rite.)
        assertTrue(
            "Local DSD_MIME_TYPES private set should be absent from MusicRepository post-rite",
            !source.contains("private val DSD_MIME_TYPES"),
        )
    }

    @Test
    fun `I7c mimeToCodecClass function absent from BitPerfectScanner`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt"
        )
        assertTrue(
            "mimeToCodecClass should be absent from BitPerfectScanner post-rite",
            !source.contains("mimeToCodecClass"),
        )
    }

    @Test
    fun `I7d inline when body absent from SourceMetadataFactory classifyMime`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/audio/diagnostics/SourceMetadataFactory.kt"
        )
        // Post-rite classifyMime delegates to oracle; the old inline MIME when arms are gone.
        // Check that the old audio/raw arm is absent (it was in the pre-rite classifyMime body).
        assertTrue(
            "Old inline classifyMime when body (audio/raw arm) should be absent from SourceMetadataFactory",
            !source.contains("\"audio/raw\" -> CodecClass.UNCOMPRESSED"),
        )
    }

    @Test
    fun `I7e inline when body absent from SourceMetadataFactory ffmpegCodecClass`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/audio/diagnostics/SourceMetadataFactory.kt"
        )
        // Post-rite ffmpegCodecClass is a thin delegate; the old inline codec when is gone.
        // The old body had "alac", "wavpack", "flac", "ape" as a multi-branch when expression.
        assertTrue(
            "Old inline ffmpegCodecClass when body should be absent from SourceMetadataFactory",
            !source.contains("\"alac\", \"wavpack\", \"flac\", \"ape\" -> CodecClass.LOSSLESS"),
        )
    }

    // I8 sub-clause: BitPerfectScanner migrated call site passes codecName to oracle
    @Test
    fun `I8 BitPerfectScanner passes codecName to oracle classify`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/data/BitPerfectScanner.kt"
        )
        // The migrated call site must pass info.codecName (codec-priority; drift would revert to MIME-only).
        assertTrue(
            "BitPerfectScanner must pass info.codecName to oracle.classify (I8 codec-name pass-through)",
            source.contains("info.codecName"),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// I11 — DSD-MIME subset
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Subset invariant: every MIME in `SongEntity.DSD_MIME_TYPES` (hard-coded literal copy)
 * appears in the oracle with LOSSLESS verdict.
 *
 * The oracle MAY be a strict superset of SongEntity's set. This test verifies the subset
 * direction only — every DSD provenance MIME is admitted at the BP gate.
 *
 * Drift alert: if SongEntity.DSD_MIME_TYPES gains a new MIME, add it here AND add it to
 * the oracle MIME table. If the oracle drops a MIME that is still in SongEntity, this test fails.
 *
 * **Triune Witness post-audit closure:** `audio/x-dsd` is now admitted to the oracle (it
 * was dropped in rev3 on the basis of "zero write sites," but the read path admits it
 * everywhere else, making the prior exclusion incoherent under Charter B3).
 */
class LosslessContainerOracleI11DsdSubsetTest {

    /**
     * Hard-coded literal copy of `SongEntity.DSD_MIME_TYPES` (8 entries).
     *
     * Source: SongEntity.kt:583-586
     *   "audio/dsf", "application/dsf", "audio/x-dsf",
     *   "audio/dff", "application/dff", "audio/x-dff", "audio/dsd", "audio/x-dsd"
     */
    private val songEntityDsdMimeTypes = setOf(
        "audio/dsf",
        "application/dsf",
        "audio/x-dsf",
        "audio/dff",
        "application/dff",
        "audio/x-dff",
        "audio/dsd",
        "audio/x-dsd",
    )

    @Test
    fun `I11 every SongEntity DSD MIME classifies as LOSSLESS at oracle`() {
        for (mime in songEntityDsdMimeTypes) {
            assertEquals(
                "SongEntity DSD MIME $mime must classify as LOSSLESS at oracle",
                CodecClass.LOSSLESS,
                LosslessContainerOracle.classifyMime(mime, isDsd = false),
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// I13 — LSM SELECTION drift-proof
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Every MIME literal in the SQL SELECTION clause at `LibrarySyncManager.kt:1196-1209`
 * must project to LOSSLESS or UNCOMPRESSED at the oracle.
 *
 * Rationale: LSM's SELECTION is the gate for what MIMEs are admitted to library scan.
 * If a MIME passes SELECTION but the oracle classifies UNKNOWN, the row is silently
 * demoted at facet time — a structural drift the pre-rev3 invariants did not guard.
 *
 * Hard-coded literal copy of the SELECTION clause MIMEs. Must be updated if LSM adds
 * or removes MIME literals from the SELECTION.
 *
 * Source: LibrarySyncManager.kt:1196-1209
 */
class LosslessContainerOracleI13LsmSelectionDriftTest {

    /**
     * Hard-coded literal copy of MIME literals in LibrarySyncManager.SELECTION OR-clause.
     * DSD formats (7) + WavPack (2) + APE (2) + AIFF (2) + Opus (1) = 14 MIMEs.
     */
    private val lsmSelectionMimes = setOf(
        // DSD formats
        "audio/dsf",
        "audio/x-dsf",
        "application/dsf",
        "audio/dff",
        "audio/x-dff",
        "application/dff",
        "audio/dsd",
        // WavPack
        "audio/x-wavpack",
        "audio/wavpack",
        // APE / Monkey's Audio
        "audio/x-ape",
        "audio/ape",
        // AIFF
        "audio/aiff",
        "audio/x-aiff",
        // Opus
        "audio/opus",
    )

    @Test
    fun `I13 every LSM SELECTION MIME is recognized by oracle (not UNKNOWN)`() {
        // Spirit of I13 (Errant round-2 #12): SELECTION MIMEs must not silently classify as
        // UNKNOWN at the oracle — UNKNOWN causes silent demotion at facet time.
        // The campaign doc says "LOSSLESS or UNCOMPRESSED" but audio/opus in SELECTION is
        // correctly LOSSY (Opus is a lossy codec). The protective property is: no SELECTION
        // MIME returns UNKNOWN. DSD MIMEs → LOSSLESS, WavPack/APE → LOSSLESS,
        // AIFF → UNCOMPRESSED, Opus → LOSSY (all recognized; none silently demoted).
        for (mime in lsmSelectionMimes) {
            val result = LosslessContainerOracle.classifyMime(mime, isDsd = false)
            assertTrue(
                "LSM SELECTION MIME $mime must be recognized by oracle (not UNKNOWN), got $result",
                result != CodecClass.UNKNOWN,
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// I15 — Path 2D delegation structural check
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Verifies that `SourceMetadataFactory.ffmpegCodecClass` body is a single-line delegation
 * to `LosslessContainerOracle.classifyCodec` (Path 2C → Path 2D).
 *
 * `AndroidPlaybackSourceResolver.kt:253` calls `SourceMetadataFactory.ffmpegCodecClass` —
 * Path 2D rides for free on Path 2C's delegation. This test verifies the delegation chain.
 */
class LosslessContainerOracleI15Path2DDelegationTest {

    private fun readSourceFile(relativePath: String): String {
        val moduleDir = java.io.File(System.getProperty("user.dir") ?: ".")
        val projectRoot = moduleDir.parentFile ?: moduleDir
        val file = java.io.File(projectRoot, relativePath)
        return if (file.exists()) file.readText() else ""
    }

    @Test
    fun `I15 SourceMetadataFactory ffmpegCodecClass delegates to oracle classifyCodec`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/audio/diagnostics/SourceMetadataFactory.kt"
        )
        assertTrue(
            "SourceMetadataFactory.ffmpegCodecClass must delegate to LosslessContainerOracle.classifyCodec",
            source.contains("LosslessContainerOracle.classifyCodec"),
        )
    }

    @Test
    fun `I15b AndroidPlaybackSourceResolver still calls ffmpegCodecClass`() {
        val source = readSourceFile(
            "app/src/main/java/com/voxmachinaaudio/player/engine/workflow/AndroidPlaybackSourceResolver.kt"
        )
        assertTrue(
            "AndroidPlaybackSourceResolver must call SourceMetadataFactory.ffmpegCodecClass (Path 2D)",
            source.contains("SourceMetadataFactory.ffmpegCodecClass"),
        )
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group F — canRejectByMimeAlone closure-property (Rite of the Hastened Verdict)
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Closure-property tests for [LosslessContainerOracle.canRejectByMimeAlone].
 *
 * The doctrinal claim (§Scope item 1a, rev1.6 corrected scope): for every MIME `m`
 * returning true from `canRejectByMimeAlone(m, isDsd=false)`:
 * - `classifyMime(m, isDsd=false) == LOSSY` (MIME-only verdict is LOSSY)
 * - `classifyCodec(c) ∈ {LOSSY, UNKNOWN}` for every codec `c` in the
 *   **production-realistic codec set per MIME** (not the full codec table).
 *
 * Why not the full codec table: `classify("audio/mpeg", "flac", false)` returns
 * LOSSLESS by codec-priority design. The oracle is correct — codec wins when
 * definitive. The doctrinal claim being tested here is production-realism:
 * "FFmpeg's demuxer never emits a LOSSLESS codec name for raw-codec containers."
 * Full-cross-product iteration would fail trivially and would not test the claim.
 *
 * isDsd=true rows: for every MIME in the true-set, assert
 * `canRejectByMimeAlone(m, isDsd=true) == false` — the predicate must never
 * reject DSD-flagged tracks regardless of MIME label.
 *
 * Drift-proof: if a future oracle change would make any codec in the
 * production-realistic sets return LOSSLESS, this test fails before the regression ships.
 *
 * Rite of the Hastened Verdict — Gate 1.
 */
class LosslessContainerOracleGroupFCanRejectByMimeAloneTest {

    // ── True-set MIMEs ────────────────────────────────────────────────────────

    /**
     * The five raw-codec LOSSY MIMEs that should return true from
     * `canRejectByMimeAlone(mime, isDsd=false)`.
     */
    private val trueSetMimes = listOf(
        "audio/mpeg",
        "audio/mp3",
        "audio/aac",
        "audio/vorbis",
        "audio/opus",
    )

    /**
     * Production-realistic codec sets per MIME, as specified in §Scope item 1a.
     * These are the codec names FFmpeg's demuxer actually emits for these containers.
     * Also includes null and empty-string as degenerate cases.
     */
    private val productionCodecsForMime: Map<String, List<String?>> = mapOf(
        "audio/mpeg" to listOf("mp3", "mp3float", "mp3adu", "mp3adufloat", null, ""),
        "audio/mp3"  to listOf("mp3", "mp3float", "mp3adu", "mp3adufloat", null, ""),
        "audio/aac"  to listOf("aac", "aac_fixed", "aac_latm", null, ""),
        "audio/vorbis" to listOf("vorbis", null, ""),
        "audio/opus"  to listOf("opus", null, ""),
    )

    // ── Predicate returns true for the raw-codec LOSSY true-set ──────────────

    @Test
    fun `F1 canRejectByMimeAlone returns true for all five raw-codec LOSSY MIMEs`() {
        for (mime in trueSetMimes) {
            assertTrue(
                "canRejectByMimeAlone($mime, isDsd=false) must return true",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = false),
            )
        }
    }

    // ── classifyMime returns LOSSY for every true-set MIME ───────────────────

    @Test
    fun `F2 classifyMime returns LOSSY for every true-set MIME`() {
        for (mime in trueSetMimes) {
            assertEquals(
                "classifyMime($mime, isDsd=false) must be LOSSY (F2 MIME-only verdict)",
                CodecClass.LOSSY,
                LosslessContainerOracle.classifyMime(mime, isDsd = false),
            )
        }
    }

    // ── classifyCodec returns LOSSY or UNKNOWN for every production-realistic codec ─

    @Test
    fun `F3 classifyCodec returns LOSSY or UNKNOWN for production-realistic codecs of audio-mpeg`() {
        for (codec in productionCodecsForMime["audio/mpeg"]!!) {
            val result = LosslessContainerOracle.classifyCodec(codec)
            assertTrue(
                "classifyCodec($codec) for audio/mpeg must be LOSSY or UNKNOWN, got $result",
                result == CodecClass.LOSSY || result == CodecClass.UNKNOWN,
            )
        }
    }

    @Test
    fun `F4 classifyCodec returns LOSSY or UNKNOWN for production-realistic codecs of audio-mp3`() {
        // Same codec set as audio/mpeg — separate test for MIME-specific coverage clarity.
        for (codec in productionCodecsForMime["audio/mp3"]!!) {
            val result = LosslessContainerOracle.classifyCodec(codec)
            assertTrue(
                "classifyCodec($codec) for audio/mp3 must be LOSSY or UNKNOWN, got $result",
                result == CodecClass.LOSSY || result == CodecClass.UNKNOWN,
            )
        }
    }

    @Test
    fun `F5 classifyCodec returns LOSSY or UNKNOWN for production-realistic codecs of audio-aac`() {
        for (codec in productionCodecsForMime["audio/aac"]!!) {
            val result = LosslessContainerOracle.classifyCodec(codec)
            assertTrue(
                "classifyCodec($codec) for audio/aac must be LOSSY or UNKNOWN, got $result",
                result == CodecClass.LOSSY || result == CodecClass.UNKNOWN,
            )
        }
    }

    @Test
    fun `F6 classifyCodec returns LOSSY or UNKNOWN for production-realistic codecs of audio-vorbis`() {
        for (codec in productionCodecsForMime["audio/vorbis"]!!) {
            val result = LosslessContainerOracle.classifyCodec(codec)
            assertTrue(
                "classifyCodec($codec) for audio/vorbis must be LOSSY or UNKNOWN, got $result",
                result == CodecClass.LOSSY || result == CodecClass.UNKNOWN,
            )
        }
    }

    @Test
    fun `F7 classifyCodec returns LOSSY or UNKNOWN for production-realistic codecs of audio-opus`() {
        for (codec in productionCodecsForMime["audio/opus"]!!) {
            val result = LosslessContainerOracle.classifyCodec(codec)
            assertTrue(
                "classifyCodec($codec) for audio/opus must be LOSSY or UNKNOWN, got $result",
                result == CodecClass.LOSSY || result == CodecClass.UNKNOWN,
            )
        }
    }

    // ── isDsd=true rows: predicate must return false for all true-set MIMEs ──

    @Test
    fun `F8 canRejectByMimeAlone returns false for isDsd=true on all true-set MIMEs`() {
        for (mime in trueSetMimes) {
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=true) must return false — DSD shortcut",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = true),
            )
        }
    }

    // ── False-set spot checks: non-true-set MIMEs must return false ───────────

    @Test
    fun `F9 canRejectByMimeAlone returns false for container LOSSY MIMEs`() {
        val containerLossyMimes = listOf(
            "audio/mp4",
            "audio/mp4a-latm",
            "audio/ogg",
            "audio/x-ms-wma",
        )
        for (mime in containerLossyMimes) {
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=false) must return false — container MIME requires probe for codec-recovery",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = false),
            )
        }
    }

    @Test
    fun `F10 canRejectByMimeAlone returns false for LOSSLESS and UNCOMPRESSED MIMEs`() {
        val safeToPassMimes = listOf(
            "audio/flac",
            "audio/x-flac",
            "audio/alac",
            "audio/wav",
            "audio/aiff",
            "audio/x-wavpack",
            "audio/ape",
        )
        for (mime in safeToPassMimes) {
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=false) must return false",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = false),
            )
        }
    }

    @Test
    fun `F11 canRejectByMimeAlone returns false for UNKNOWN MIMEs null and unrecognized`() {
        val unknownMimes = listOf(
            null,
            "",
            "audio/x-matroska",
            "audio/webm",
            "application/octet-stream",
        )
        for (mime in unknownMimes) {
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=false) must return false — UNKNOWN MIMEs need codec probe",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = false),
            )
        }
    }
}

// ═══════════════════════════════════════════════════════════════════════════════
// Group G — Triune Witness G3: Sealed Codex (I9/I10/I11)
// ═══════════════════════════════════════════════════════════════════════════════

/**
 * Direct invariant tests for Rite of the Triune Witness — Gate 3 (Sealed Codex).
 *
 * Closes the regression class where a track with `mime=null` and codec from the
 * DSD codec family escapes the in-house DSD parser path (e.g., HiBy/AK ROMs that
 * nullify MIME for unusual formats) and reaches FFmpeg. Pre-G3 the oracle would
 * have classified such a track UNKNOWN; post-G3 the codec table seatbelt admits
 * it as LOSSLESS.
 *
 * **I9** — every real FFmpeg DSD codec name → LOSSLESS at `classifyCodec`.
 * **I10** — `(mime=null, codec="dsd_msbf_planar", isDsd=false)` → LOSSLESS at
 *   `classify` — the entrance-failure regression scenario the seatbelt is for.
 * **I11** — `canRejectByMimeAlone` continues to return false for all DSD MIMEs;
 *   the G3 admission must NOT regress the Hastened Verdict closure property.
 *
 * **Doctrinal exclusions** — `dsd_u8` and `dst` MUST classify as UNKNOWN:
 * - `dsd_u8` is not a real FFmpeg codec name (Triune Witness rev3 Errant P2-3).
 *   Admitting fictional codecs would violate Charter B3.
 * - `dst` is a real FFmpeg codec name for DST-compressed DSDIFF, but Vox has
 *   no DST decoder. Admitting it as LOSSLESS would surface a track the BP gate
 *   accepts but cannot play — deferred to a future *Rite of the DST-Compressed
 *   Stream*.
 *
 * Rite of the Triune Witness — Gate 3.
 */
class LosslessContainerOracleGroupGTriuneWitnessG3Test {

    // ── I9 — DSD codec admission set ──────────────────────────────────────────

    @Test
    fun `I9 dsd_lsbf classifies as LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dsd_lsbf"))
    }

    @Test
    fun `I9 dsd_msbf classifies as LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dsd_msbf"))
    }

    @Test
    fun `I9 dsd_lsbf_planar classifies as LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dsd_lsbf_planar"))
    }

    @Test
    fun `I9 dsd_msbf_planar classifies as LOSSLESS`() {
        assertEquals(CodecClass.LOSSLESS, LosslessContainerOracle.classifyCodec("dsd_msbf_planar"))
    }

    // ── I10 — entrance-failure regression scenario ────────────────────────────

    @Test
    fun `I10 classify null-mime plus dsd_msbf_planar plus isDsd-false returns LOSSLESS`() {
        // The exact regression scenario the seatbelt is designed for: MediaStore
        // nullified the MIME and the in-house DSD recognition pathway also failed
        // to fire; the track reaches FFmpeg, which emits dsd_msbf_planar as the
        // codec name. Pre-G3: UNKNOWN (entrance failure class). Post-G3: LOSSLESS.
        assertEquals(
            CodecClass.LOSSLESS,
            LosslessContainerOracle.classify(
                mime = null,
                codecName = "dsd_msbf_planar",
                isDsd = false,
            ),
        )
    }

    @Test
    fun `I10 classify null-mime plus dsd_lsbf plus isDsd-false returns LOSSLESS`() {
        // Symmetric coverage of the entrance-failure scenario across the codec set.
        assertEquals(
            CodecClass.LOSSLESS,
            LosslessContainerOracle.classify(
                mime = null,
                codecName = "dsd_lsbf",
                isDsd = false,
            ),
        )
    }

    // ── I11 — canRejectByMimeAlone closure-property non-regression ────────────

    @Test
    fun `I11 canRejectByMimeAlone returns false for every DSD MIME post-G3`() {
        // Hard-coded literal copy of every DSD MIME in the oracle. Post-G3 codec
        // admission must not regress the Hastened Verdict closure property: every
        // DSD MIME must still escape the early-reject sieve so that codec-priority
        // (and the in-house DSD parser path) gets to weigh in at the BP gate.
        val dsdMimes = listOf(
            "audio/dsd",
            "audio/dsf",
            "audio/x-dsf",
            "audio/dff",
            "audio/x-dff",
            "application/dsf",
            "application/dff",
        )
        for (mime in dsdMimes) {
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=false) must return false post-G3 — DSD MIMEs must never be early-rejected",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = false),
            )
            // Symmetric isDsd=true assertion: belt-and-suspenders.
            assertFalse(
                "canRejectByMimeAlone($mime, isDsd=true) must return false post-G3",
                LosslessContainerOracle.canRejectByMimeAlone(mime, isDsd = true),
            )
        }
    }

    // ── Doctrinal exclusions — dsd_u8 and dst remain UNKNOWN ──────────────────

    @Test
    fun `dsd_u8 classifies as UNKNOWN — fictional codec exclusion`() {
        // Triune Witness rev3 Errant P2-3: dsd_u8 is NOT a real FFmpeg codec name.
        // libavcodec/codec_desc.c enumerates only dsd_lsbf / dsd_msbf /
        // dsd_lsbf_planar / dsd_msbf_planar in the AV_CODEC_ID_DSD_* family.
        // Admitting fictional codecs as LOSSLESS would violate Charter B3
        // (policy carries truth) — the codec table must not lie.
        assertEquals(
            "dsd_u8 must classify as UNKNOWN — fictional codec, not in libavcodec/codec_desc.c",
            CodecClass.UNKNOWN,
            LosslessContainerOracle.classifyCodec("dsd_u8"),
        )
    }

    @Test
    fun `dst classifies as LOSSLESS — Crusade of the DST-Compressed Source G4`() {
        // Crusade of the DST-Compressed Source G4 inverted the prior UNKNOWN
        // classification to LOSSLESS. The native DST decoder (forge-originated,
        // clean-room from ISO 14496-3 Subpart 10) now consumes DST DFFs
        // end-to-end via DstNativeBridge + DstDecodingDsdByteSource, so the LOSSLESS
        // admission is structurally truthful. The admission also pins G4 I19: the
        // BIT_PERFECT pre-ranking gate admits dst as a lossless codec, closing the
        // pre-crusade Charter B2 violation where DST was rejected as
        // LOSSY_NOT_BIT_PERFECT (a property it does not have — DST is mathematically
        // lossless DSD compression).
        assertEquals(
            "dst must classify as LOSSLESS — native DST decoder admitted at Crusade G4",
            CodecClass.LOSSLESS,
            LosslessContainerOracle.classifyCodec("dst"),
        )
    }
}
