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

// Reconciled Audible Gate B — parity, label-shape, and source-path tests.
// B.5(a): Assert HereticalSourceTruth.ffmpegCodecToEngineName == SourceMetadataFactory.ffmpegCodecToEngineName
//         entry-for-entry for every build-enabled codec, AND that the three heretical MIME maps
//         match covenant codecNameFromMime except the declared divergences (WMA superset, clean else).
// B.5(b): Label-shape guard — every build-enabled FFmpeg codec resolves to a curated label,
//         never the raw-uppercase else (catches a future built-but-unmapped codec at CI).
// B.5(c): Source-path test — exercise the real factory/resolver chain for audio/vorbis on BOTH the
//         FFmpeg-sovereign path (→ "Vorbis" via sourceTruth.codecLabel / ffmpegCodecToEngineName)
//         and the MediaCodec-fallback path (→ "Vorbis" via the fixed MIME map). They must AGREE.
//
// Zero engine.* or audio.* imports in src/main/java/heretical/ — this test lives in src/test/java
// and may import both canon and heretical types freely (same discipline as HereticalSourceTruthParityTest).
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResolver
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory
import com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Reconciled Audible Gate B — label-vocabulary parity and source-path correctness.
 *
 * Campaign spec: §IV Gate B.5 (a), (b), (c).
 */
class ReconciledAudibleGateBTest {

    // ── Build-enabled FFmpeg codec set (scripts/build_ffmpeg_android.sh:135) ─────────────
    // Explicit curated codecs that the build enables. The label-shape guard (B.5b) must pass
    // for every member — no raw-uppercase else leakage allowed.
    private val buildEnabledFfmpegCodecs: List<String> = listOf(
        "mp3", "mp3float",
        "aac", "aac_fixed",
        "alac",
        "opus",
        "vorbis",
        "wavpack",
        "ape",
        // FLAC: primary decoder is libFLAC, but FFmpeg can reach this path when libFLAC is
        // unavailable (DecoderSelectionPolicy fallback). Legitimate defensive entry — keep it.
        "flac",
        // Only LE variants are enabled: scripts/build_ffmpeg_android.sh:135 lists
        // pcm_s16le,pcm_s24le,pcm_s32le,pcm_f32le — the BE variants are NOT built.
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le",
    )

    // Expected curated labels for every build-enabled codec (matches ffmpegCodecToEngineName).
    // Only LE PCM variants are included — the BE variants are not built (build_ffmpeg_android.sh:135).
    private val expectedLabels: Map<String, String> = mapOf(
        "mp3"       to "MP3",
        "mp3float"  to "MP3",
        "aac"       to "AAC",
        "aac_fixed" to "AAC",
        "alac"      to "ALAC",
        "opus"      to "Opus",
        "vorbis"    to "Vorbis",
        "wavpack"   to "WavPack",
        "ape"       to "APE",
        "flac"      to "FLAC",
        "pcm_s16le" to "PCM",
        "pcm_s24le" to "PCM",
        "pcm_s32le" to "PCM",
        "pcm_f32le" to "PCM",
    )

    // ── B.5(a) — Parity: codec mirror entry-for-entry ────────────────────────────────────

    /**
     * Assert HereticalSourceTruthFactory.ffmpegCodecToEngineName produces the identical output
     * as SourceMetadataFactory.ffmpegCodecToEngineName for every build-enabled codec.
     * Future covenant drift that is not mirrored into the heretical copy will fail this test.
     */
    @Test
    fun `B5a codec mirror parity - heretical ffmpegCodecToEngineName matches covenant for all build codecs`() {
        for (codec in buildEnabledFfmpegCodecs) {
            val covenant = SourceMetadataFactory.ffmpegCodecToEngineName(codec)
            val heretical = HereticalSourceTruthFactory.ffmpegCodecToEngineName(codec)
            assertEquals(
                "ffmpegCodecToEngineName parity FAILED for codec='$codec': " +
                    "covenant='$covenant' heretical='$heretical' — " +
                    "update HereticalSourceTruth.ffmpegCodecToEngineName to match (Law SR6)",
                covenant,
                heretical,
            )
        }
    }

    /**
     * Assert the three heretical MIME maps agree with covenant codecNameFromMime on every
     * MIME except the declared divergences (WMA superset, clean else).
     *
     * Declared divergences (per §IV Gate B.2):
     *  - `audio/wma` / `audio/x-ms-wma` → "WMA" (heretical-only; covenant falls to raw-MIME else)
     *  - Unknown MIME else → "PCM" (heretical clean fallback; covenant uses raw MIME string)
     * These are intentional and excluded from the parity assertion.
     *
     * Coverage: all non-diverging MIMEs present in at least one of the two maps.
     */
    @Test
    fun `B5a MIME map parity - all three heretical maps match covenant except declared divergences`() {
        // MIMEs that must agree with covenant codecNameFromMime on all three heretical maps.
        val pairedMimes: List<String> = listOf(
            "audio/flac",
            "audio/x-flac",
            "audio/x-wav",
            "audio/wav",
            "audio/raw",
            "audio/alac",
            "audio/x-wavpack",
            "audio/mpeg",
            "audio/mp3",          // Reconciled Audible Gate B P2: mp3 alias added to drift guard
            "audio/mp4a-latm",
            "audio/aac",          // Reconciled Audible Gate B P2: aac alias added to drift guard
            "audio/x-aiff",       // Reconciled Audible Gate B P2: AIFF aliases added to drift guard
            "audio/aiff",
            "audio/vorbis",
            "audio/ogg",
            "audio/opus",
        )
        for (mime in pairedMimes) {
            val covenant = SourceMetadataFactory.codecNameFromMime(mime)
            val fromResolver = HereticalDecodeResolver.mimeToCodecLabel(mime)
            val fromMeSource = MediaExtractorPcmSource.mimeToCodecLabel(mime)
            val fromTruthFactory = hereticalSourceTruthMimeToCodecLabel(mime)

            assertEquals(
                "MIME map parity FAILED (HereticalDecodeResolver) for mime='$mime': " +
                    "covenant='$covenant' resolver='$fromResolver'",
                covenant, fromResolver,
            )
            assertEquals(
                "MIME map parity FAILED (MediaExtractorPcmSource) for mime='$mime': " +
                    "covenant='$covenant' meSource='$fromMeSource'",
                covenant, fromMeSource,
            )
            assertEquals(
                "MIME map parity FAILED (HereticalSourceTruthFactory.mimeToCodecLabel) for mime='$mime': " +
                    "covenant='$covenant' truthFactory='$fromTruthFactory'",
                covenant, fromTruthFactory,
            )
        }
    }

    /**
     * Assert the WMA divergence is present and consistent across all three heretical MIME maps.
     * This is the declared superset: covenant lacks WMA; heretical keeps it truthfully.
     */
    @Test
    fun `B5a WMA declared divergence - all three heretical maps return WMA`() {
        val wmaMimes = listOf("audio/wma", "audio/x-ms-wma")
        for (mime in wmaMimes) {
            assertEquals("HereticalDecodeResolver must return WMA for $mime",
                "WMA", HereticalDecodeResolver.mimeToCodecLabel(mime))
            assertEquals("MediaExtractorPcmSource must return WMA for $mime",
                "WMA", MediaExtractorPcmSource.mimeToCodecLabel(mime))
            assertEquals("HereticalSourceTruthFactory mimeToCodecLabel must return WMA for $mime",
                "WMA", hereticalSourceTruthMimeToCodecLabel(mime))
        }
    }

    /**
     * Assert the clean-else divergence: all three heretical maps return "PCM" for unknown MIMEs
     * (not the raw MIME string that covenant's else branch would return).
     */
    @Test
    fun `B5a clean-else divergence - all three heretical maps return PCM not raw MIME for unknown`() {
        val unknownMime = "audio/totally-unrecognized-xyz"
        assertEquals("HereticalDecodeResolver must return 'PCM' for unknown MIME, not raw string",
            "PCM", HereticalDecodeResolver.mimeToCodecLabel(unknownMime))
        assertEquals("MediaExtractorPcmSource must return 'PCM' for unknown MIME, not raw string",
            "PCM", MediaExtractorPcmSource.mimeToCodecLabel(unknownMime))
        assertEquals("HereticalSourceTruthFactory mimeToCodecLabel must return 'PCM' for unknown MIME",
            "PCM", hereticalSourceTruthMimeToCodecLabel(unknownMime))
        // Covenant returns the raw MIME — confirm they diverge here (documents the declared gap).
        assertFalse(
            "Covenant else returns raw MIME for unknown — confirms the heretical clean-else is a declared divergence",
            SourceMetadataFactory.codecNameFromMime(unknownMime) == "PCM",
        )
    }

    // ── B.5(b) — Label-shape guard ───────────────────────────────────────────────────────

    /**
     * Assert every build-enabled FFmpeg codec resolves to a curated label — never the
     * raw-uppercase `else` path. A future built-but-unmapped decoder will fail this test,
     * preventing a raw codec name from reaching the Pipeline Card or Sanctum.
     *
     * The entry-for-entry parity test (B.5a) cannot catch this: both covenant and heretical
     * share the same `else -> uppercase()` branch, so they agree on the raw leak. The label-shape
     * guard independently asserts that the `else` branch is unreachable for build-enabled codecs.
     */
    @Test
    fun `B5b label-shape guard - every build-enabled codec resolves to a curated label not raw uppercase`() {
        for (codec in buildEnabledFfmpegCodecs) {
            val expected = expectedLabels[codec]
                ?: error("Test setup error: no expected label for build-enabled codec '$codec' — " +
                    "update expectedLabels in this test when adding to buildEnabledFfmpegCodecs")

            val hereticalLabel = HereticalSourceTruthFactory.ffmpegCodecToEngineName(codec)
            val covenantLabel  = SourceMetadataFactory.ffmpegCodecToEngineName(codec)

            assertEquals(
                "Label-shape FAILED (heretical) for codec='$codec': " +
                    "expected curated='$expected' got='$hereticalLabel' — " +
                    "add a curated entry to HereticalSourceTruth.ffmpegCodecToEngineName",
                expected, hereticalLabel,
            )
            assertEquals(
                "Label-shape FAILED (covenant) for codec='$codec': " +
                    "expected curated='$expected' got='$covenantLabel' — " +
                    "add a curated entry to SourceMetadataFactory.ffmpegCodecToEngineName",
                expected, covenantLabel,
            )
        }
    }

    /**
     * Demonstrate that the raw-uppercase `else` branch is still reachable for unknown codecs
     * (documenting the shape of the leak the B.5b guard is designed to catch).
     * An unknown codec MUST NOT appear in buildEnabledFfmpegCodecs.
     */
    @Test
    fun `B5b label-shape guard baseline - unknown codec leaks raw uppercase from else branch`() {
        val unknownCodec = "totally_unknown_codec_xyz"
        val hereticalLabel = HereticalSourceTruthFactory.ffmpegCodecToEngineName(unknownCodec)
        assertEquals(
            "The else branch must uppercase the raw codec name (documents leak shape)",
            unknownCodec.uppercase(),
            hereticalLabel,
        )
        // Confirm the unknown codec is NOT in the curated build set — any future addition must
        // add a curated entry AND add it to expectedLabels before adding to buildEnabledFfmpegCodecs.
        assertFalse(
            "Unknown codec must not be in buildEnabledFfmpegCodecs",
            buildEnabledFfmpegCodecs.contains(unknownCodec),
        )
    }

    // ── B.5(c) — Source-path test: audio/vorbis on both paths must agree ─────────────────

    /**
     * FFmpeg-sovereign path: Vorbis file decoded by FFmpeg.
     * HereticalSourceTruthFactory.forFfmpeg("vorbis", ...) must return codecLabel = "Vorbis".
     * This is the value HereticalSessionFactory consumes (Gate B.1) to set sourceFormatLabel.
     *
     * Exercises the REAL factory chain — not a hand-seeded "Vorbis" constant.
     */
    @Test
    fun `B5c FFmpeg sovereign path - vorbis codec yields Vorbis label via ffmpegCodecToEngineName`() {
        // forFfmpeg("vorbis") → ffmpegCodecToEngineName("vorbis") → "Vorbis"
        val sourceTruth = HereticalSourceTruthFactory.forFfmpeg(
            ffmpegCodecName = "vorbis",
            rawBitDepth = 0,       // LOSSY → bitDepth null regardless
            bitrateBps = 192_000,  // standard Vorbis bitrate
            containerFormat = null,
            integerEligible = null, profile = -99,
        )
        assertEquals(
            "FFmpeg sovereign path: forFfmpeg(\"vorbis\").codecLabel must be \"Vorbis\" — " +
                "HereticalSessionFactory Gate B.1 consumes this value for sourceFormatLabel",
            "Vorbis",
            sourceTruth.codecLabel,
        )
    }

    /**
     * MediaCodec-fallback path: Vorbis file where sovereign decoder failed, only container MIME known.
     * The fixed MIME map (Gate B.2) must return "Vorbis" for audio/vorbis on all three maps.
     * These are the values MediaExtractorPcmSource.sourceCodecLabel and HereticalDecodeResult.sourceCodecLabel
     * carry on the fallback path.
     *
     * Exercises the REAL resolver/factory chain — not a hand-seeded constant.
     */
    @Test
    fun `B5c MediaCodec fallback path - audio-vorbis MIME yields Vorbis label via fixed MIME map`() {
        val mime = "audio/vorbis"

        val fromResolver   = HereticalDecodeResolver.mimeToCodecLabel(mime)
        val fromMeSource   = MediaExtractorPcmSource.mimeToCodecLabel(mime)
        val fromTruth      = hereticalSourceTruthMimeToCodecLabel(mime)

        assertEquals(
            "MediaCodec-fallback: HereticalDecodeResolver.mimeToCodecLabel(\"audio/vorbis\") must be \"Vorbis\"",
            "Vorbis", fromResolver,
        )
        assertEquals(
            "MediaCodec-fallback: MediaExtractorPcmSource.mimeToCodecLabel(\"audio/vorbis\") must be \"Vorbis\"",
            "Vorbis", fromMeSource,
        )
        assertEquals(
            "MediaCodec-fallback: HereticalSourceTruthFactory MIME path for \"audio/vorbis\" must be \"Vorbis\"",
            "Vorbis", fromTruth,
        )
    }

    /**
     * Both paths must agree on "Vorbis" — the whole point of Gate B.
     * Compares the FFmpeg-sovereign label (sourceTruth.codecLabel) against the fallback label
     * (MIME map) and asserts they are identical. A divergence here would mean a Vorbis file
     * gets different labels depending on which decode path was taken.
     */
    @Test
    fun `B5c path agreement - FFmpeg sovereign and MediaCodec fallback produce same Vorbis label`() {
        val ffmpegLabel = HereticalSourceTruthFactory.forFfmpeg("vorbis", 0, 192_000, containerFormat = null, integerEligible = null, profile = -99).codecLabel
        val fallbackLabel = HereticalDecodeResolver.mimeToCodecLabel("audio/vorbis")
        assertEquals(
            "FFmpeg-sovereign and MediaCodec-fallback paths must produce the SAME label for Vorbis — " +
                "ffmpegLabel='$ffmpegLabel' fallbackLabel='$fallbackLabel'",
            ffmpegLabel, fallbackLabel,
        )
    }

    /**
     * WavPack source-path agreement: both paths must produce "WavPack" — the other primary fix.
     * On the FFmpeg path, wavpack→"WavPack" via ffmpegCodecToEngineName (existed pre-Gate-B).
     * On the fallback path, audio/x-wavpack→"WavPack" via the fixed MIME map (Gate B.2).
     */
    @Test
    fun `B5c WavPack path agreement - FFmpeg sovereign and MediaCodec fallback produce same WavPack label`() {
        val ffmpegLabel   = HereticalSourceTruthFactory.forFfmpeg("wavpack", 24, 0, containerFormat = null, integerEligible = null, profile = -99).codecLabel
        val fallbackLabel = HereticalDecodeResolver.mimeToCodecLabel("audio/x-wavpack")
        assertEquals(
            "Both paths must produce 'WavPack': ffmpegLabel='$ffmpegLabel' fallbackLabel='$fallbackLabel'",
            ffmpegLabel, fallbackLabel,
        )
        assertEquals("WavPack via FFmpeg path", "WavPack", ffmpegLabel)
        assertEquals("WavPack via fallback MIME map", "WavPack", fallbackLabel)
    }

    // ── Helper: reach HereticalSourceTruthFactory.mimeToCodecLabel (private) ─────────────
    //
    // The factory's mimeToCodecLabel is private; exercise it indirectly via forMediaCodec,
    // which calls mimeToCodecLabel internally to populate codecLabel. This is the real chain,
    // not a hand-crafted test double (Scrutator P2: exercise the real chain).

    private fun hereticalSourceTruthMimeToCodecLabel(mime: String): String =
        HereticalSourceTruthFactory.forMediaCodec(mime = mime, rawBitDepth = 0, bitrateBps = 0).codecLabel
}
