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

import com.voxmachinaaudio.player.audio.diagnostics.LosslessContainerOracle
import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.engine.queue.QueueEventBridge
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecClass
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * Gate A parity test — Rite of the Unfeigned Source.
 *
 * Machine-checked anti-drift proof for the three heretical/diagnostics foundation copies.
 * Placed in src/test/java (NOT src/main/java) so it may freely import both
 * audio.* canon and heretical.* copy without triggering HereticalSegregationTest
 * (which scans only src/main/java/.../heretical/).
 *
 * Two assertion families (per campaign §VII F7):
 *
 * (a) CLASSIFIER PARITY — for the full codec-name key set and full MIME key set in
 *     LosslessContainerOracle's tables, assert HereticalCodecOracle returns a
 *     HereticalCodecClass whose .name equals LosslessContainerOracle's CodecClass.name.
 *     This is the proof the copy is faithful and will catch future drift.
 *
 * (b) GATING SEMANTICS — assert HereticalSourceTruthFactory.forFfmpeg/forFlac/forDsd
 *     gate bitDepth and bitrateKbps exactly as SourceMetadataFactory does (Law SR5).
 */
class HereticalSourceTruthParityTest {

    // ── (a) Classifier Parity ─────────────────────────────────────────────────────────

    /**
     * Full codec-name key set from LosslessContainerOracle.classifyCodec (verbatim enumeration
     * of every non-else branch). HereticalCodecOracle must return the same class name for each.
     */
    private val allCodecKeys: List<String> = listOf(
        // Lossless
        "flac", "alac", "wavpack", "ape", "tta", "tak", "mlp", "truehd", "als",
        "wmalossless", "ralf", "atrac3al", "atrac3pal",
        // DSD
        "dsd_lsbf", "dsd_msbf", "dsd_lsbf_planar", "dsd_msbf_planar",
        // DST
        "dst",
        // WavPack-DSD seatbelt
        "wvdsd",
        // Uncompressed PCM
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le",
        "pcm_s16be", "pcm_s24be", "pcm_s32be", "pcm_f32be",
        "pcm_s64le", "pcm_s64be", "pcm_f64le", "pcm_f64be",
        "pcm_u8", "pcm_s8",
        // Lossy
        "mp3", "mp3float", "mp3adu", "mp3adufloat",
        "mp2", "mp2float",
        "aac", "aac_fixed", "aac_latm",
        "vorbis", "opus",
        "wmav1", "wmav2", "wmapro", "wmavoice",
        "pcm_mulaw", "pcm_alaw",
        "adpcm_ima_wav", "adpcm_ms", "adpcm_ima_qt", "adpcm_g726", "adpcm_yamaha",
        "g722", "g729",
        "gsm", "gsm_ms",
        "amr_nb", "amr_wb",
        "ac3", "eac3",
        "dts",
        "atrac1", "atrac3", "atrac3p", "atrac9",
        "mace3", "mace6",
        "qdm2", "qdmc",
        "xma1", "xma2",
        "cook", "sipr", "real_144", "real_288",
        "musepack7", "musepack8",
        "speex",
        "nellymoser",
    )

    /**
     * Full MIME key set from LosslessContainerOracle.classifyMime (verbatim enumeration
     * of every non-else branch). HereticalCodecOracle must return the same class name for each.
     * isDsd=false for all (the isDsd=true shortcut is a single-case branch, tested below).
     */
    private val allMimeKeys: List<String> = listOf(
        // Lossless
        "audio/flac", "audio/x-flac", "audio/alac", "audio/x-alac",
        "audio/x-wavpack", "audio/wavpack", "audio/x-ape", "audio/ape",
        // DSD MIMEs
        "audio/dsd", "audio/x-dsd",
        "audio/dsf", "audio/x-dsf",
        "audio/dff", "audio/x-dff",
        "application/dsf", "application/dff",
        // Uncompressed
        "audio/wav", "audio/x-wav", "audio/wave",
        "audio/vnd.wave", "audio/x-pn-wav",
        "audio/aiff", "audio/x-aiff", "audio/aif", "audio/aifc", "audio/x-aifc",
        // Lossy
        "audio/mpeg", "audio/mp3",
        "audio/aac",
        "audio/mp4a-latm", "audio/mp4", "audio/m4a", "audio/x-m4a",
        "audio/vorbis",
        "audio/ogg",
        "audio/opus",
        "audio/x-ms-wma",
        // Unknown
        "audio/x-matroska", "audio/webm",
    )

    @Test
    fun `classifyCodec parity - heretical oracle matches canonical for every codec key`() {
        for (codec in allCodecKeys) {
            val canonical = LosslessContainerOracle.classifyCodec(codec)
            val heretical = HereticalCodecOracle.classifyCodec(codec)
            assertEquals(
                "classifyCodec parity FAILED for codec='$codec': " +
                    "canonical=${canonical.name} heretical=${heretical.name}",
                canonical.name,
                heretical.name,
            )
        }
    }

    @Test
    fun `classifyMime parity - heretical oracle matches canonical for every MIME key`() {
        for (mime in allMimeKeys) {
            val canonical = LosslessContainerOracle.classifyMime(mime, isDsd = false)
            val heretical = HereticalCodecOracle.classifyMime(mime, isDsd = false)
            assertEquals(
                "classifyMime parity FAILED for mime='$mime': " +
                    "canonical=${canonical.name} heretical=${heretical.name}",
                canonical.name,
                heretical.name,
            )
        }
    }

    @Test
    fun `classifyMime isDsd=true - both oracles return LOSSLESS`() {
        val canonical = LosslessContainerOracle.classifyMime(null, isDsd = true)
        val heretical = HereticalCodecOracle.classifyMime(null, isDsd = true)
        assertEquals("canonical must be LOSSLESS for isDsd=true", "LOSSLESS", canonical.name)
        assertEquals("heretical must be LOSSLESS for isDsd=true", "LOSSLESS", heretical.name)
    }

    @Test
    fun `classify parity - heretical oracle matches canonical for codec+MIME combinations`() {
        // Representative cross-product: a few critical combinations the combination rule exercises.
        // Full key-set parity is covered by classifyCodec + classifyMime tests above.
        val combinations = listOf(
            // (mime, codec, isDsd) → expected class name
            Triple("audio/ogg", "flac", false),         // FLAC-in-Ogg: codec wins → LOSSLESS
            Triple("audio/mp4a-latm", "alac", false),   // ALAC-in-m4a: codec wins → LOSSLESS
            Triple("audio/x-ms-wma", "wmalossless", false), // WMA Lossless: codec wins → LOSSLESS
            Triple("audio/ogg", "vorbis", false),        // Ogg Vorbis: LOSSY
            Triple("audio/wav", null, false),            // WAV no codec: UNCOMPRESSED
            Triple("audio/wav", "pcm_mulaw", false),     // WAV μ-law: codec wins → LOSSY
            Triple(null, null, true),                    // DSD: shortcut → LOSSLESS
        )
        for ((mime, codec, isDsd) in combinations) {
            val canonical = LosslessContainerOracle.classify(mime, codec, isDsd)
            val heretical = HereticalCodecOracle.classify(mime, codec, isDsd)
            assertEquals(
                "classify parity FAILED for mime='$mime' codec='$codec' isDsd=$isDsd: " +
                    "canonical=${canonical.name} heretical=${heretical.name}",
                canonical.name,
                heretical.name,
            )
        }
    }

    @Test
    fun `unknown codec and MIME - both oracles return UNKNOWN`() {
        val unknownCodec = "totally_unrecognized_codec_xyz"
        val unknownMime = "audio/totally-unrecognized"
        assertEquals(
            "canonical must return UNKNOWN for unrecognized codec",
            "UNKNOWN",
            LosslessContainerOracle.classifyCodec(unknownCodec).name,
        )
        assertEquals(
            "heretical must return UNKNOWN for unrecognized codec",
            "UNKNOWN",
            HereticalCodecOracle.classifyCodec(unknownCodec).name,
        )
        assertEquals(
            "canonical must return UNKNOWN for unrecognized MIME",
            "UNKNOWN",
            LosslessContainerOracle.classifyMime(unknownMime, isDsd = false).name,
        )
        assertEquals(
            "heretical must return UNKNOWN for unrecognized MIME",
            "UNKNOWN",
            HereticalCodecOracle.classifyMime(unknownMime, isDsd = false).name,
        )
    }

    // ── (b) Gating Semantics ──────────────────────────────────────────────────────────

    @Test
    fun `forFfmpeg lossy - bitDepth is null and bitrateKbps is populated`() {
        val result = HereticalSourceTruthFactory.forFfmpeg("mp3", rawBitDepth = 32, bitrateBps = 320_000, containerFormat = null, integerEligible = null, profile = -99)
        assertNull("LOSSY codec must yield null bitDepth (Law SR5)", result.bitDepth)
        assertEquals("LOSSY codec bitrateKbps must be bitrateBps/1000", 320, result.bitrateKbps)
    }

    @Test
    fun `forFfmpeg lossless - bitDepth is populated and bitrateKbps is null`() {
        val result = HereticalSourceTruthFactory.forFfmpeg("flac", rawBitDepth = 24, bitrateBps = 0, containerFormat = null, integerEligible = null, profile = -99)
        assertEquals("Lossless bitDepth must be header value", 24, result.bitDepth)
        assertNull("Lossless bitrateKbps must be null", result.bitrateKbps)
    }

    @Test
    fun `forFfmpeg unknown class - bitDepth is null`() {
        val result = HereticalSourceTruthFactory.forFfmpeg(
            "totally_unrecognized_codec_xyz",
            rawBitDepth = 16,
            bitrateBps = 0,
            containerFormat = null,
            integerEligible = null, profile = -99,
        )
        assertNull("UNKNOWN codec class must yield null bitDepth (Law SR5)", result.bitDepth)
    }

    @Test
    fun `forFfmpeg lossy zero bitrate - bitrateKbps is null`() {
        val result = HereticalSourceTruthFactory.forFfmpeg("aac", rawBitDepth = 32, bitrateBps = 0, containerFormat = null, integerEligible = null, profile = -99)
        assertNull("LOSSY with bitrateBps==0 must yield null bitrateKbps", result.bitrateKbps)
    }

    @Test
    fun `forFlac positive bitDepth - returned as-is`() {
        val result = HereticalSourceTruthFactory.forFlac(rawBitDepth = 24)
        assertEquals("forFlac positive rawBitDepth must be preserved", 24, result.bitDepth)
        assertNull("forFlac bitrateKbps must always be null", result.bitrateKbps)
    }

    @Test
    fun `forFlac zero bitDepth - mapped to null (F10)`() {
        val result = HereticalSourceTruthFactory.forFlac(rawBitDepth = 0)
        assertNull("forFlac rawBitDepth==0 must become null per F10", result.bitDepth)
    }

    @Test
    fun `forFlac negative bitDepth - mapped to null (F10)`() {
        val result = HereticalSourceTruthFactory.forFlac(rawBitDepth = -1)
        assertNull("forFlac negative rawBitDepth must become null per F10", result.bitDepth)
    }

    @Test
    fun `forDsd - bitDepth is 1 and bitrateKbps is null`() {
        val result = HereticalSourceTruthFactory.forDsd("DSD64")
        assertEquals("DSD bitDepth must be 1 (1-bit PDM)", 1, result.bitDepth)
        assertNull("DSD bitrateKbps must be null", result.bitrateKbps)
        assertNotNull("DSD codecLabel must be the rate name", result.codecLabel)
        assertEquals("DSD codecLabel must be the passed rate name", "DSD64", result.codecLabel)
    }

    @Test
    fun `forFfmpeg codec labels match expected engine names`() {
        assertEquals("MP3", HereticalSourceTruthFactory.forFfmpeg("mp3", 0, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("MP3", HereticalSourceTruthFactory.forFfmpeg("mp3float", 0, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("AAC", HereticalSourceTruthFactory.forFfmpeg("aac", 0, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("FLAC", HereticalSourceTruthFactory.forFfmpeg("flac", 24, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("ALAC", HereticalSourceTruthFactory.forFfmpeg("alac", 16, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("Vorbis", HereticalSourceTruthFactory.forFfmpeg("vorbis", 0, 128_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("Opus", HereticalSourceTruthFactory.forFfmpeg("opus", 0, 96_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("WavPack", HereticalSourceTruthFactory.forFfmpeg("wavpack", 24, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        // Rite of the Discerned Voices: all four WMA music flavors → single "WMA" label (Law SR6 mirror).
        assertEquals("WMA", HereticalSourceTruthFactory.forFfmpeg("wmav1", 0, 128_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("WMA", HereticalSourceTruthFactory.forFfmpeg("wmav2", 0, 192_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("WMA", HereticalSourceTruthFactory.forFfmpeg("wmapro", 0, 320_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
        assertEquals("WMA", HereticalSourceTruthFactory.forFfmpeg("wmalossless", 24, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel)
    }

    @Test
    fun `forFlac codecLabel is always FLAC`() {
        val result = HereticalSourceTruthFactory.forFlac(rawBitDepth = 16)
        assertEquals("FLAC", result.codecLabel)
    }

    @Test
    fun `forFlac codecClass is always LOSSLESS`() {
        val result = HereticalSourceTruthFactory.forFlac(rawBitDepth = 24)
        assertEquals("LOSSLESS", result.codecClass.name)
    }

    @Test
    fun `forDsd codecClass is always LOSSLESS`() {
        val result = HereticalSourceTruthFactory.forDsd("DSD256")
        assertEquals("LOSSLESS", result.codecClass.name)
    }

    // ── Gate B extension: forMediaCodec gating semantics ─────────────────────────────

    @Test
    fun `forMediaCodec MP3 MIME - bitDepth null bitrateKbps populated`() {
        val result = HereticalSourceTruthFactory.forMediaCodec(
            mime = "audio/mpeg",
            rawBitDepth = 0,
            bitrateBps = 192_000,
        )
        assertNull("LOSSY MIME must yield null bitDepth (Law SR5)", result.bitDepth)
        assertEquals("LOSSY MIME bitrateKbps must be bitrateBps/1000", 192, result.bitrateKbps)
        assertEquals("MP3 codecLabel", "MP3", result.codecLabel)
    }

    @Test
    fun `forMediaCodec AAC MIME zero bitrate - bitrateKbps null`() {
        val result = HereticalSourceTruthFactory.forMediaCodec(
            mime = "audio/mp4a-latm",
            rawBitDepth = 16,
            bitrateBps = 0,
        )
        assertNull("LOSSY with zero bitrateBps must yield null bitrateKbps", result.bitrateKbps)
        assertNull("LOSSY bitDepth must be null", result.bitDepth)
    }

    @Test
    fun `forMediaCodec unknown MIME - bitDepth null`() {
        val result = HereticalSourceTruthFactory.forMediaCodec(
            mime = "audio/totally-unrecognized",
            rawBitDepth = 16,
            bitrateBps = 0,
        )
        // "audio/totally-unrecognized" → UNKNOWN → bitDepth null (same gating as LOSSY for SR5)
        assertNull("UNKNOWN MIME class must yield null bitDepth (Law SR5 parity)", result.bitDepth)
    }

    @Test
    fun `forMediaCodec FLAC MIME - bitDepth from header bitrateKbps null`() {
        val result = HereticalSourceTruthFactory.forMediaCodec(
            mime = "audio/flac",
            rawBitDepth = 24,
            bitrateBps = 0,
        )
        assertEquals("LOSSLESS MIME must yield header bitDepth", 24, result.bitDepth)
        assertNull("LOSSLESS MIME must yield null bitrateKbps", result.bitrateKbps)
    }

    // ── Errant finding ① — depth-key-less lossless via MediaCodec must confess null ─────

    @Test
    fun `forMediaCodec FLAC MIME absent depth - bitDepth null not fabricated 16`() {
        // A lossless format reaching the MediaCodec fallback WITHOUT a bit-depth key must confess
        // null, never fabricate 16. MediaExtractorPcmSource.reportedBitDepth is null when the key
        // is absent, surfaced to the factory as rawBitDepth=0; the `> 0` gate then yields null.
        // The SR5 gate alone could not catch a fabricated 16 (16 > 0 passes), which is why the
        // absence must travel as 0/null from the source. (Mirrors the F10 FlacPcmSource discipline.)
        val result = HereticalSourceTruthFactory.forMediaCodec(
            mime = "audio/flac",
            rawBitDepth = 0, // absent depth key surfaced as 0
            bitrateBps = 0,
        )
        assertNull(
            "LOSSLESS MediaCodec fallback with absent depth must confess null, not 16",
            result.bitDepth,
        )
    }

    // ── Errant finding ② — drift guard: canon and copy must keep identical arm counts ──

    /**
     * Anti-drift guard for the foundation copy. The (a) classifier-parity tests above only cover
     * keys the author hand-enumerated in [allCodecKeys]/[allMimeKeys]; a NEW row added to canon
     * (LosslessContainerOracle or, post-relocation, common/CodecClassification's MIME table)
     * would slip past them silently. This guard counts the `when`-arm arrows mapping to the
     * codec-class enum across BOTH canon source files and asserts the sum equals the heretical
     * copy's count — so a canon row added without mirroring it into HereticalCodecOracle fails
     * the build.
     *
     * **Rite of the Single Tongue — G1/U4 split:** [classifyMime]'s MIME table relocated from
     * `LosslessContainerOracle.kt` to `common/CodecClassification.kt` (the neutral layer);
     * `HereticalCodecOracle.kt` stays a verbatim mirror of the pre-split arm count (it may not
     * import `common.*` — heretical seal §III.A). The canon side of the comparison is therefore
     * `LosslessContainerOracle.kt`'s `classifyCodec`/`classify` arms PLUS
     * `CodecClassification.kt`'s `classifyMime` arms.
     *
     * Limitation: catches new/removed ARMS (the Errant's named scenario — a new row). It does not
     * catch a new key appended to an EXISTING multi-key arm; the verbatim-copy + MIRRORED-AT
     * discipline and the value-parity tests cover that narrower case.
     */
    @Test
    fun `drift guard - canon and heretical oracle have identical classification arm counts`() {
        val canonOracle = readMainSource("audio/diagnostics/LosslessContainerOracle.kt")
        val canonCommon = readMainSource("common/CodecClassification.kt")
        val copy = readMainSource("heretical/diagnostics/HereticalCodecOracle.kt")
        val canonArms = Regex("""->\s*CodecClass\.""").findAll(canonOracle).count() +
            Regex("""->\s*CodecClass\.""").findAll(canonCommon).count()
        val copyArms = Regex("""->\s*HereticalCodecClass\.""").findAll(copy).count()
        assertEquals(
            "Classification-arm count diverged: canon (LosslessContainerOracle + " +
                "CodecClassification) has $canonArms `-> CodecClass.` arms but the heretical copy " +
                "HereticalCodecOracle has $copyArms `-> HereticalCodecClass.` arms. A canon row was " +
                "added/removed without mirroring it into the heretical copy (and the parity key " +
                "lists in this test). Re-sync both.",
            canonArms, copyArms,
        )
    }

    // ── Rite of the Doubted Tongue, G2B — the DSD codec-name twin ─────────────────────

    /**
     * TA1 (what tested): Reads the heretical oracle's literal DSD codec-name set and the
     *   production `DsdCodecNames.ALL_DSD_CODECS`, asserts the two sets are equal, then asserts
     *   that each name classifies LOSSLESS in both oracles and that the fictional `dsd_u8` and
     *   the never-emitted `wvdsd` are NOT members of either set.
     *
     * TA2 (user-observable): A DSD stream whose codec name reaches the fidelity readout is
     *   named and judged the same way in the ordinary playback mode and in the
     *   processing-active mode; a listener never sees one mode call a DSD decode lossless while
     *   the other cannot name it, and the Engine never admits a codec name that does not exist
     *   as though it were DSD.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (one account of the received bytes on both
     *   lanes) and the heretical wall (`HereticalSegregationTest` Rule 2) - the twin set is
     *   restated, not imported; this test, living in src/test, is the drift guard (INV-DT-7: the
     *   decoded `dsd_*`/`dst` set both lanes name is one set).
     */
    @Test
    fun `heretical DSD codec twin equals the production DSD codec set`() {
        assertEquals(
            "The heretical literal DSD codec set drifted from DsdCodecNames.ALL_DSD_CODECS",
            DsdCodecNames.ALL_DSD_CODECS,
            HereticalCodecOracle.HERETICAL_DSD_CODECS,
        )
        DsdCodecNames.ALL_DSD_CODECS.forEach { name ->
            assertEquals(
                "$name must classify LOSSLESS in the production oracle (G4 I19)",
                CodecClass.LOSSLESS,
                LosslessContainerOracle.classifyCodec(name),
            )
            assertEquals(
                "$name must classify LOSSLESS in the heretical oracle (G4 I19)",
                HereticalCodecClass.LOSSLESS,
                HereticalCodecOracle.classifyCodec(name),
            )
        }
        listOf("dsd_u8", "wvdsd").forEach { notDsdCodec ->
            assertFalse(
                "$notDsdCodec must not be a member of the production DSD codec set",
                DsdCodecNames.isDsdCodec(notDsdCodec),
            )
            assertFalse(
                "$notDsdCodec must not be a member of the heretical DSD codec set",
                notDsdCodec in HereticalCodecOracle.HERETICAL_DSD_CODECS,
            )
        }
    }

    /**
     * TA1 (what tested): Reads the heretical lane's decoded-DSD rejection text and the ordinary
     *   lane's decoded-DSD refusal copy constant, and asserts the two strings are equal.
     *
     * TA2 (user-observable): A listener who expands the error card for a track that "proved to
     *   be DSD only once a decoder opened it, so it was not played" reads the same words in the
     *   expanded card whichever playback mode refused it (the processing-active mode's
     *   collapsed card shows only its generic rejection line); the two modes never give two
     *   accounts of the same refusal.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (one account of the received bytes on both
     *   lanes), ruling S-R13 (the lane-neutral copy) and the heretical wall
     *   (`HereticalSegregationTest` Rule 2) - the copy is restated, not imported, and this test,
     *   living in src/test, is the drift guard (INV-DT-7, ruling F-G3-1).
     */
    @Test
    fun `heretical decoded DSD rejection copy equals the production refusal copy`() {
        assertEquals(
            "The heretical DECODED_DSD_REFUSED text drifted from DSD_DECODED_REFUSED_COPY",
            AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY,
            HereticalSessionFactory.RejectionReason.DECODED_DSD_REFUSED.displayMessage,
        )
    }

    /**
     * TA1 (what tested): Reads the heretical lane's DSD-container rejection text and the
     *   ordinary lane's DSD-container refusal copy constant, and asserts the two strings are
     *   equal.
     *
     * TA2 (user-observable): A listener who EXPANDS the error card for a DSD file with a
     *   damaged container reads the same words (could not accept this DSD file's container, so
     *   it was not played) whichever playback mode refused it; the processing-active mode's
     *   collapsed card shows only its generic rejection line. The two modes never give two
     *   accounts of the same refusal.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (one account of the received bytes on
     *   both lanes), ruling S-R13 (the lane-neutral copy), the heretical wall
     *   (`HereticalSegregationTest` Rule 2) and Rite of the Doubted Tongue G3-C (ruling F-G3-4):
     *   the copy is restated, not imported, and this test, living in src/test, is the drift
     *   guard.
     */
    @Test
    fun `heretical DSD container rejection copy equals the production refusal copy`() {
        assertEquals(
            "The heretical DSD_CONTAINER_REFUSED text drifted from DSD_CONTAINER_REFUSED_COPY",
            QueueEventBridge.DSD_CONTAINER_REFUSED_COPY,
            HereticalSessionFactory.RejectionReason.DSD_CONTAINER_REFUSED.displayMessage,
        )
    }

    /** Locate a main-source file via the same root candidates as HereticalSegregationTest. */
    private fun readMainSource(relPath: String): String {
        val base = "src/main/java/com/voxmachinaaudio/player"
        val candidates = listOf(File("$base/$relPath"), File("app/$base/$relPath"))
        val f = candidates.firstOrNull { it.exists() }
            ?: throw AssertionError(
                "drift guard could not locate $relPath (JVM cwd = ${File(".").absolutePath}); " +
                    "update the root candidates if the module layout changed.",
            )
        return f.readText()
    }
}
