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

package com.voxmachinaaudio.player.heretical.diagnostics

import com.voxmachinaaudio.player.common.SampleEncoding
import com.voxmachinaaudio.player.common.ffmpegTableCodecName
import com.voxmachinaaudio.player.common.stateEncoding

// MIRRORED-AT: audio/diagnostics/SourceMetadataFactory.kt
// Foundation copy — charter.H1 forbids importing audio.*. The gating semantics
// of forFlac/forFfmpeg/forDsd and the ffmpegCodecToEngineName mapping are copied verbatim
// from SourceMetadataFactory. Return type is HereticalSourceTruth (lean primitives struct;
// no SourceMetadata/DecoderPath/ReplayGainTags dependency). When SourceMetadataFactory.kt
// changes its gating logic, update here in lock-step.
// The sample-encoding witness is classed by the shared pure function
// common/stateEncoding (the heretical tree already imports common/), not copied. forFfmpeg takes the
// container name and a nullable integer-eligibility witness; the caller passes a real value only when
// the live source is the FFmpeg decoder, else null (a raw false would read as float for WavPack).

/**
 * Lean source-truth struct for the heretical/penitent pipeline card.
 *
 * Mirrors [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata] on the
 * fields the Pipeline Card and NowPlayingScreen provenance line actually consume:
 * - [codecLabel]    — engine-standard factual codec name ("FLAC", "MP3", "DSD64", …).
 * - [bitDepth]      — null for lossy/unknown (Law SR5), 1 for DSD, header value for lossless.
 * - [bitrateKbps]   — non-null only for lossy (mirrors SourceMetadata.bitrateKbps).
 * - [codecClass]    — heretical-internal mirror of CodecClass.
 * - [sampleEncoding] — integer or float for WAV, WavPack and AIFF; null otherwise. See [SampleEncoding].
 *
 * The `0 / > 0` sentinel pattern is deleted by design. null means "unknown / not applicable."
 */
data class HereticalSourceTruth(
    val codecLabel: String,
    val bitDepth: Int?,
    val bitrateKbps: Int?,
    val codecClass: HereticalCodecClass,
    val sampleEncoding: SampleEncoding? = null,
)

/**
 * Factory — assembles [HereticalSourceTruth] from probed format data.
 *
 * Three entry points mirroring [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory]:
 * - [forFlac]   — SOFTWARE_FLAC decode path.
 * - [forFfmpeg] — SOFTWARE_FFMPEG decode path.
 * - [forDsd]    — in-house DSD parser path.
 *
 * Gating semantics are copied verbatim from SourceMetadataFactory (lines 82–173 + 174–234).
 * Zero audio.* / engine.* imports.
 */
object HereticalSourceTruthFactory {

    /**
     * Assemble [HereticalSourceTruth] for the SOFTWARE_FLAC decode path.
     *
     * FLAC codec class is always LOSSLESS. Bit depth is the real header value — never a
     * literal fallback. `rawBitDepth <= 0` (absent / malformed header)
     * maps to null; the `?: 16` sentinel is excised.
     *
     * @param codecLabel  human-readable codec label (always "FLAC").
     * @param rawBitDepth bit depth from FLAC stream header; <= 0 means absent/malformed.
     */
    fun forFlac(
        codecLabel: String = "FLAC",
        rawBitDepth: Int,
    ): HereticalSourceTruth = HereticalSourceTruth(
        codecLabel = codecLabel,
        codecClass = HereticalCodecClass.LOSSLESS,
        bitDepth = rawBitDepth.takeIf { it > 0 },   // <= 0 → null (absent header confesses unknown)
        bitrateKbps = null,
    )

    /**
     * Assemble [HereticalSourceTruth] for the SOFTWARE_FFMPEG decode path.
     *
     * Mirrors SourceMetadataFactory.forFfmpeg lines 120–143 exactly:
     * - LOSSY / UNKNOWN → bitDepth = null (Law SR5: cannot prove provenance).
     * - LOSSY → bitrateKbps = bitrateBps / 1000 when bitrateBps > 0, else null.
     * - Non-lossy → bitrateKbps = null (bitrate not meaningful for lossless).
     *
     * @param ffmpegCodecName  raw FFmpeg codec name (e.g. "mp3", "flac", "alac").
     * @param rawBitDepth      best-effort from AVCodecContext.bits_per_raw_sample; may be 0.
     * @param bitrateBps       container bitrate in bits/sec; may be 0 or negative.
     * @param containerFormat  FFmpeg container name of the live decode ("wav", "aiff", "wv", …); null if unknown.
     * @param integerEligible  the live FFmpeg decoder's integer-eligibility, or null when there is no
     *                         live FFmpeg source to ask. Never a defaulted false: for WavPack, false
     *                         reads as float. Deliberately not defaulted.
     * @param profile          the codec profile FFmpeg read at open; with [ffmpegCodecName] it names the
     *                         stream for the label and the class ([ffmpegTableCodecName]). Not defaulted.
     */
    fun forFfmpeg(
        ffmpegCodecName: String,
        rawBitDepth: Int,
        bitrateBps: Int,
        containerFormat: String?,
        integerEligible: Boolean?,
        profile: Int,
    ): HereticalSourceTruth {
        val tableCodecName = ffmpegTableCodecName(ffmpegCodecName, profile)
        val codecLabel = ffmpegCodecToEngineName(tableCodecName)
        val codecClass = HereticalCodecOracle.classifyCodec(tableCodecName)
        return HereticalSourceTruth(
            codecLabel = codecLabel,
            codecClass = codecClass,
            bitDepth = when (codecClass) {
                HereticalCodecClass.LOSSY,
                HereticalCodecClass.UNKNOWN -> null  // Law SR5: cannot prove provenance
                else -> rawBitDepth.takeIf { it > 0 }
            },
            bitrateKbps = when (codecClass) {
                HereticalCodecClass.LOSSY -> if (bitrateBps > 0) bitrateBps / 1000 else null
                else -> null  // bitrate not meaningful for lossless
            },
            sampleEncoding = stateEncoding(containerFormat, ffmpegCodecName, integerEligible),
        )
    }

    /**
     * Assemble [HereticalSourceTruth] for DSD file paths.
     *
     * DSD is 1-bit PDM. Codec label is the DSD rate name ("DSD64", "DSD128", etc.).
     * Bit depth is 1. No bitrate.
     *
     * @param dsdRateName  DSD rate label from in-house DSD parser ("DSD64", "DSD128", …).
     */
    fun forDsd(
        dsdRateName: String,
    ): HereticalSourceTruth = HereticalSourceTruth(
        codecLabel = dsdRateName,
        codecClass = HereticalCodecClass.LOSSLESS,
        bitDepth = 1,
        bitrateKbps = null,
    )

    /**
     * Assemble [HereticalSourceTruth] for the MediaCodec fallback decode path.
     *
     * Uses [HereticalCodecOracle.classify] with the container MIME to determine codec class,
     * then applies the IDENTICAL SR5 gating as [forFfmpeg]:
     * - LOSSY / UNKNOWN → bitDepth = null (Law SR5: cannot prove provenance).
     * - LOSSY → bitrateKbps = bitrateBps / 1000 when bitrateBps > 0, else null.
     * - Non-lossy → bitrateKbps = null.
     *
     * `codecName` is null because MediaCodec does not expose an FFmpeg-style codec name;
     * the oracle falls back to the MIME-only path (classifyMime).
     *
     * @param mime           MIME type from [android.media.MediaFormat.KEY_MIME].
     * @param rawBitDepth    best-effort from [android.media.MediaFormat] bit-depth key;
     *                       absent for compressed codecs (0 → null gate).
     * @param bitrateBps     container bitrate in bits/sec from [android.media.MediaFormat.KEY_BIT_RATE];
     *                       0 when absent.
     */
    fun forMediaCodec(
        mime: String,
        rawBitDepth: Int,
        bitrateBps: Int,
    ): HereticalSourceTruth {
        // No FFmpeg codec name on the MediaCodec path — MIME-only oracle entry (classifyMime).
        val codecClass = HereticalCodecOracle.classify(mime, codecName = null, isDsd = false)
        // codecLabel from the MIME — use the same mapping as HereticalDecodeResolver/MediaExtractorPcmSource.
        val codecLabel = mimeToCodecLabel(mime)
        return HereticalSourceTruth(
            codecLabel = codecLabel,
            codecClass = codecClass,
            bitDepth = when (codecClass) {
                HereticalCodecClass.LOSSY,
                HereticalCodecClass.UNKNOWN -> null  // Law SR5: cannot prove provenance
                else -> rawBitDepth.takeIf { it > 0 }
            },
            bitrateKbps = when (codecClass) {
                HereticalCodecClass.LOSSY -> if (bitrateBps > 0) bitrateBps / 1000 else null
                else -> null
            },
        )
    }

    /**
     * Map MIME type to engine-standard factual codec label.
     *
     * Used on the MediaCodec fallback path where no FFmpeg codec name is available.
     * Mirrors [com.voxmachinaaudio.player.heretical.decode.HereticalDecodeResolver.mimeToCodecLabel]
     * and [com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource.mimeToCodecLabel]
     * (all three heretical MIME maps updated in lock-step).
     *
     * MIRRORED-AT: SourceMetadataFactory.codecNameFromMime — Law SR6
     * (declared divergences: WMA superset, clean else → "PCM" not raw MIME)
     */
    private fun mimeToCodecLabel(mime: String): String = when (mime.lowercase()) {
        "audio/flac", "audio/x-flac"          -> "FLAC"
        "audio/mpeg", "audio/mp3"             -> "MP3"
        "audio/mp4a-latm", "audio/aac"        -> "AAC"
        "audio/x-aiff", "audio/aiff"          -> "AIFF"
        "audio/raw"                           -> "PCM"
        "audio/wav", "audio/x-wav"            -> "WAV"
        "audio/opus"                          -> "Opus"
        "audio/ogg"                           -> "OGG"        // honest container: codec uninspected
        "audio/vorbis"                        -> "Vorbis"     // explicit codec MIME → canonical name
        "audio/x-wavpack"                     -> "WavPack"
        "audio/alac"                          -> "ALAC"
        "audio/wma", "audio/x-ms-wma"        -> "WMA"        // superset: covenant lacks this entry
        "audio/ac3"                           -> "AC-3"
        "audio/eac3"                          -> "E-AC-3"
        "audio/vnd.dts"                       -> "DTS"
        "audio/vnd.dts.hd"                    -> "DTS-HD"
        "audio/true-hd"                       -> "TrueHD"
        "audio/x-mlp"                         -> "MLP"
        else                                  -> "PCM" // safe fallback (not raw MIME — honest unknown)
    }

    /**
     * Map the codec table's name for a decoded stream (FFmpeg's decoder name through
     * `ffmpegTableCodecName`, which names `dca` by its profile; [forFfmpeg] passes that name)
     * to engine-standard factual codec label. Copied verbatim
     * from SourceMetadataFactory.ffmpegCodecToEngineName. Law SR6.
     *
     * `"ape"` added to both this mirror and the covenant original
     * — a built decoder (scripts/build_ffmpeg_android.sh:135) absent from the `when` arms,
     * which would otherwise leak the raw-uppercase `else` path as "APE" without a curated entry.
     * Convention: short codec names ("APE" matches the style of "MP3", "AAC", "PCM", "ALAC").
     *
     * WMA family (`wmav1`/`wmav2`/`wmapro`/`wmalossless`)
     * collapses to a single "WMA" label — lossless vs lossy distinction is carried by
     * CodecClass → RenderFidelity → badge (WavPack precedent; one "WavPack" label covers
     * both its lossless and lossy modes). Without this entry the `else` arm would leak
     * raw codec names ("WMALOSSLESS", "WMAPRO") to the UI.
     */
    fun ffmpegCodecToEngineName(ffmpegCodecName: String): String = when (ffmpegCodecName) {
        "alac" -> "ALAC"
        "mp3", "mp3float" -> "MP3"
        "aac", "aac_fixed" -> "AAC"
        "vorbis" -> "Vorbis"
        "opus" -> "Opus"
        "wavpack" -> "WavPack"
        "ape" -> "APE"   // Built decoder, curated label
        "wmav1", "wmav2", "wmapro", "wmalossless" -> "WMA"   // WMA family → single label
        "pcm_s16le", "pcm_s24le", "pcm_s32le", "pcm_f32le",
        "pcm_s16be", "pcm_s24be", "pcm_s32be", "pcm_f32be" -> "PCM"
        "flac" -> "FLAC"
        // The family's names as the codec table holds them
        // (ffmpegTableCodecName has turned FFmpeg's `dca` into `dts` or `dts_hd_ma`).
        "ac3" -> "AC-3"
        "eac3" -> "E-AC-3"
        "dts" -> "DTS"
        "dts_hd_ma" -> "DTS-HD MA"
        "truehd" -> "TrueHD"
        "mlp" -> "MLP"
        // Musepack as the codec table holds it (ffmpegTableCodecName
        // has turned FFmpeg's `mpc7`/`mpc8` into `musepack7`/`musepack8`). `tta` and `tak` read
        // "TTA" and "TAK" by the `else` arm.
        "musepack7", "musepack8" -> "Musepack"
        else -> ffmpegCodecName.uppercase()
    }
}
