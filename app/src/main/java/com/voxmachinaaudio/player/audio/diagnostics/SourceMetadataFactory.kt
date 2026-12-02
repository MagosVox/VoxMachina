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
import com.voxmachinaaudio.player.common.SampleEncoding

/**
 * Assembles [SourceMetadata] from probed format data.
 *
 * Pure Kotlin — no Android framework types. Classification helpers
 * for MIME types to [CodecClass] and human-readable codec names.
 *
 * Sub-charter Law SR2: source metadata is assembled from probed truth only.
 */
object SourceMetadataFactory {

    /**
     * Classify a MIME type into its [CodecClass].
     *
     * Delegates to [LosslessContainerOracle.classifyMime] (Path 2A — forward-compat
     * scaffolding; this function has zero current callers in app/src/main/java).
     * Hardcodes `isDsd=false`: DSD provenance is established upstream by [SongEntity];
     * a future caller with `isDsd` access should call the oracle directly.
     *
     * Never fabricated — if the MIME type is unknown, returns [CodecClass.UNKNOWN].
     *
     * Path 2A.
     */
    fun classifyMime(mime: String?): CodecClass =
        LosslessContainerOracle.classifyMime(mime, isDsd = false)

    /**
     * Derive a human-readable codec name from a MIME type.
     *
     * Factual, not marketing. "FLAC", not "Free Lossless Audio Codec".
     */
    fun codecNameFromMime(mime: String?): String = when (mime) {
        "audio/flac", "audio/x-flac" -> "FLAC"
        "audio/x-wav", "audio/wav" -> "WAV"
        "audio/raw" -> "PCM"
        "audio/alac" -> "ALAC"
        "audio/x-aiff", "audio/aiff" -> "AIFF"
        "audio/x-wavpack" -> "WavPack"
        "audio/mpeg", "audio/mp3" -> "MP3"
        "audio/mp4a-latm", "audio/aac" -> "AAC"
        "audio/vorbis" -> "Vorbis"
        "audio/ogg" -> "OGG"
        "audio/opus" -> "Opus"
        "audio/ac3" -> "AC-3"
        "audio/eac3" -> "E-AC-3"
        "audio/vnd.dts" -> "DTS"
        "audio/vnd.dts.hd" -> "DTS-HD"
        "audio/true-hd" -> "TrueHD"
        "audio/x-mlp" -> "MLP"
        else -> mime ?: "Unknown"
    }

    /**
     * Build [SourceMetadata] for the SOFTWARE_FLAC decode path.
     *
     * FLAC always reports bit depth from the stream header — never null.
     *
     * @param replayGain ReplayGain tags probed from the Vorbis comment block via the native
     *   bridge, or null if no RG tags were present.
     */
    fun forFlac(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        durationMs: Long?,
        replayGain: ReplayGainTags? = null,
    ): SourceMetadata = SourceMetadata(
        codec = "FLAC",
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = sampleRateHz,
        bitDepth = bitDepth,
        channelCount = channelCount,
        durationMs = durationMs,
        decoderPath = DecoderPath.SOFTWARE_FLAC,
        bitrateKbps = null,
        replayGain = replayGain,
    )

    /**
     * Build [SourceMetadata] for the SOFTWARE_FFMPEG decode path.
     *
     * Codec name comes from FFmpeg's [AVCodecDescriptor] via the native bridge,
     * mapped to engine-standard factual names.
     *
     * [bitDepth]: best-effort from [AVCodecContext.bits_per_raw_sample] for lossless;
     * null for lossy per Law SR5. Used for fidelity classification —
     * BIT_PERFECT rejects lossless tracks with unknown bit depth.
     *
     * [bitrateKbps]: meaningful for lossy, null for lossless.
     *
     * [replayGain]: RG tags from the format-level metadata dict via the native bridge.
     * Null for Opus (FFmpeg applies output_gain automatically; double-application
     * is prevented by the native C++ gate).
     *
     * [sampleEncoding]: the live decoder's witness (`FfmpegPcmSource.sampleEncoding`), or null
     * where unwitnessed. Deliberately not defaulted: a caller that forgets it must not silently
     * drop the witness.
     */
    fun forFfmpeg(
        codecName: String,
        codecClass: CodecClass,
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int?,
        durationMs: Long?,
        bitrateKbps: Int?,
        replayGain: ReplayGainTags? = null,
        sampleEncoding: SampleEncoding?,
    ): SourceMetadata = SourceMetadata(
        codec = codecName,
        codecClass = codecClass,
        sampleRateHz = sampleRateHz,
        bitDepth = when (codecClass) {
            CodecClass.LOSSY,
            CodecClass.UNKNOWN -> null  // Law SR5: cannot prove provenance
            else -> bitDepth
        },
        channelCount = channelCount,
        durationMs = durationMs,
        decoderPath = DecoderPath.SOFTWARE_FFMPEG,
        bitrateKbps = when (codecClass) {
            CodecClass.LOSSY -> bitrateKbps
            else -> null  // bitrate not meaningful for lossless
        },
        replayGain = replayGain,
        sampleEncoding = sampleEncoding,
    )

    /**
     * Build [SourceMetadata] for DSD file paths.
     *
     * DSD files are parsed by in-house container parsers, never decoded by FFmpeg.
     * The codec label is the DSD rate name ("DSD64", "DSD128", etc.). Bit depth is 1
     * (DSD is 1-bit PDM). Codec class is LOSSLESS.
     *
     * **Four envelopes served**:
     *  - [SourceEnvelope.DSF] — DSF container.
     *  - [SourceEnvelope.DFF] — raw DSD payload in DSDIFF envelope.
     *  - [SourceEnvelope.DFF_DST] — DST-compressed DSD payload in DSDIFF envelope.
     *  - [SourceEnvelope.WAVPACK] — DSD payload in WavPack envelope.
     *  - (Reserved) [SourceEnvelope.WSD].
     *
     * The envelope is **parser-stamped** on [com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo.dsdContainer]
     * at construction; call sites pass it through via
     * [com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.deriveDsdEnvelope]
     * (a trivial passthrough — no derivation chains, no interleaveMode classifiers).
     *
     * **Soft doctrine-bend preserved:**
     * [decoderPath] still maps DSF → `DSD_DSF_PARSER` and every other DSD envelope
     * (DFF / DFF_DST / WAVPACK / WSD) → `DSD_DFF_PARSER`. The decoder-axis label
     * cleanup is out of scope; the new envelope axis carries the truth instead.
     */
    fun forDsd(
        dsdRateName: String,
        sampleRateHz: Int,
        channelCount: Int,
        durationMs: Long?,
        envelope: SourceEnvelope?,
    ): SourceMetadata = SourceMetadata(
        codec = dsdRateName,
        codecClass = CodecClass.LOSSLESS,
        sampleRateHz = sampleRateHz,
        bitDepth = 1,
        channelCount = channelCount,
        durationMs = durationMs,
        decoderPath = if (envelope == SourceEnvelope.DSF) {
            DecoderPath.DSD_DSF_PARSER
        } else {
            DecoderPath.DSD_DFF_PARSER
        },
        bitrateKbps = null,
        envelope = envelope,
    )

    /**
     * Build [SourceMetadata] for the HTTP stream decode path.
     *
     * Fields are sourced from the [HttpPcmStreamSource] after [HttpPcmStreamSource.open]
     * has settled: codec, sample rate, channel count, bit depth, duration, bitrate, and
     * ReplayGain tags are all read from the FFmpeg AVIO probe identical to the local FFmpeg
     * path. The additional [sourceIdentifier] field carries [displayName] (the track title
     * from the DIDL-Lite item) so the pipeline card SOURCE row renders for network sessions
     * (I36; diag.E1 consumer reachability).
     *
     * HTTP sessions do not populate [durationMs] here — total-frames is unknown at
     * [buildPipeline] time for most HTTP streams; duration is tracked via frame accounting
     * during playback. callers should pass null unless they have a reliable value.
     *
     * @param codecName FFmpeg codec name mapped via [ffmpegCodecToEngineName].
     * @param codecClass Codec class from [ffmpegCodecClass].
     * @param sampleRateHz Sample rate from [HttpPcmStreamSource.sampleRateHz].
     * @param channelCount Channel count from [HttpPcmStreamSource.channelCount].
     * @param bitDepth Bit depth from [HttpPcmStreamSource.sourceBitDepth], or null for lossy.
     * @param durationMs Duration in ms if derivable from frame count, else null.
     * @param bitrateKbps Bitrate in kbps from [HttpPcmStreamSource.bitrateBps], or null.
     * @param replayGain RG tags from [HttpPcmStreamSource.replayGain], or null.
     * @param sourceIdentifier Display label — track title from [OneFilePlaybackRequest.displayName].
     *   Never a stable key. Null is structurally forbidden on this path (I36).
     * @param friendlyName Optional server friendly name from [OneFilePlaybackRequest.sourceFriendlyName].
     *   When non-null, the emitted [SourceMetadata.sourceIdentifier] becomes
     *   `"$friendlyName / $sourceIdentifier"` (I42). When null, falls back to [sourceIdentifier]
     *   alone — preserves backward-compatibility for earlier sessions.
     *
     * @param streamTags Textual tags from [HttpPcmStreamSource.streamTags] (the same
     *   FFmpeg probe), or null when the stream carries none. Consumed by the Charta
     *   Obscura's network-track derivation — see [SourceMetadata.streamTags].
     *
     * @param sampleEncoding The live decoder's witness ([HttpPcmStreamSource.sampleEncoding]),
     *   or null where unwitnessed. Deliberately not defaulted. See [SourceMetadata.sampleEncoding].
     *
     * friendlyName param.
     * streamTags param added (Charta from stream metadata).
     */
    fun forHttpStream(
        codecName: String,
        codecClass: CodecClass,
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int?,
        durationMs: Long?,
        bitrateKbps: Int?,
        replayGain: ReplayGainTags? = null,
        sourceIdentifier: String,
        friendlyName: String? = null,
        streamTags: StreamChartaTags? = null,
        sampleEncoding: SampleEncoding?,
    ): SourceMetadata {
        val effectiveIdentifier = if (friendlyName != null) {
            "$friendlyName / $sourceIdentifier"
        } else {
            sourceIdentifier
        }
        return SourceMetadata(
            codec = codecName,
            codecClass = codecClass,
            sampleRateHz = sampleRateHz,
            bitDepth = when (codecClass) {
                CodecClass.LOSSY,
                CodecClass.UNKNOWN -> null  // Law SR5: cannot prove provenance
                else -> bitDepth
            },
            channelCount = channelCount,
            durationMs = durationMs,
            decoderPath = DecoderPath.SOFTWARE_FFMPEG,
            bitrateKbps = when (codecClass) {
                CodecClass.LOSSY -> bitrateKbps
                else -> null
            },
            replayGain = replayGain,
            streamTags = streamTags,
            sourceIdentifier = effectiveIdentifier,
            sampleEncoding = sampleEncoding,
        )
    }

    /**
     * Map the codec table's name for a decoded stream (FFmpeg's decoder name through
     * `ffmpegTableCodecName`, which names `dca` by its profile; every caller passes that name)
     * to engine-standard factual codec label. No marketing.
     * Law SR6.
     *
     * `"ape"` added — a built decoder
     * (scripts/build_ffmpeg_android.sh:135) previously absent from the curated arms,
     * which would have leaked the raw-uppercase `else` as "APE" without this entry.
     * Convention: short codec names (matches "MP3", "AAC", "PCM", "ALAC" style).
     * Mirrored verbatim into HereticalSourceTruth.ffmpegCodecToEngineName (Law SR6).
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

    /**
     * Classify FFmpeg codec name into [CodecClass].
     *
     * Thin delegate to [LosslessContainerOracle.classifyCodec] for source-compatibility
     * (Path 2C). Live caller: [AndroidPlaybackSourceResolver.buildFfmpegSourceMetadata]
     * (Path 2D) — rides for free on this delegation.
     *
     * Behavior change at Path 2D is in the correct direction: codec names previously
     * returning UNKNOWN (e.g., `wmalossless`, `truehd`, `mlp`, `tta`, `tak`, `atrac*`,
     * `ralf`, etc.) now return their oracle-classified verdict, expanding the cohort for
     * which `forFfmpeg` correctly populates `bitDepth`.
     *
     * Path 2C delegate.
     */
    fun ffmpegCodecClass(ffmpegCodecName: String): CodecClass =
        LosslessContainerOracle.classifyCodec(ffmpegCodecName)
}
