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
 * Immutable description of the audio source's original characteristics.
 *
 * Source truth — what the file contains.
 * Never conflated with render truth — what the engine delivered.
 *
 * Sub-charter Law SR1, SR2, SR5, SR6.
 */
data class SourceMetadata(
    /** Codec name. Human-readable, factual. "FLAC", "AAC", "MP3". */
    val codec: String,

    /** Codec class. Never fabricated. */
    val codecClass: CodecClass,

    /**
     * Sample rate as reported by the source container.
     * Never the session target rate.
     */
    val sampleRateHz: Int,

    /**
     * Bit depth as reported by the source container.
     *
     * NULL for lossy codecs — never fabricated from codec output encoding.
     * The engine shall not fabricate a bit depth from decoder output encoding.
     * That is render truth. This field carries source truth only.
     *
     * Populated from:
     *   SOFTWARE_FLAC: FlacNativeSourceInfo.bitDepth
     *   SOFTWARE_FFMPEG: AVCodecContext.bits_per_raw_sample for lossless,
     *                    null for lossy codecs
     */
    val bitDepth: Int?,

    /** Channel count as reported by the source. */
    val channelCount: Int,

    /** Duration in milliseconds. Null if unavailable from container. */
    val durationMs: Long?,

    /** Decoder path used. Enum — not a string. */
    val decoderPath: DecoderPath,

    /**
     * Bitrate in kbps. Meaningful for lossy codecs.
     * Null if unavailable or not meaningful for this codec class.
     */
    val bitrateKbps: Int?,

    /**
     * ReplayGain tags probed from the source container at session-creation time.
     *
     * Null when:
     * - No RG tags are present in the file (most common case)
     * - The decoder path does not support RG extraction (DSD)
     * - All four native tag fields were NaN at the JNI boundary
     *
     * When non-null, individual fields within [ReplayGainTags] may themselves
     * be null for absent or malformed individual tags.
     *
     */
    val replayGain: ReplayGainTags? = null,

    /**
     * On-disk container envelope.
     *
     * **Asymmetric population:** populated
     * **only for DSD rows** via `forDsd(envelope = ...)`. Non-DSD rows leave this
     * field at the factory default `null`; the UI surface (Pipeline Peek + Advanced
     * Diagnostics) reads `source.envelope` and, when null, falls back to deriving
     * non-DSD envelope from `Song.containerFormat` via
     * [LosslessContainerOracle.envelopeFromContainerFormat] at render time.
     *
     * Do **not** stamp this field from non-DSD factory entry-points
     * (`forFlac` / `forFfmpeg`) — the asymmetry is the load-bearing shape and was
     * doctrinally adopted (no non-DSD runtime widening).
     *
     * Witness-only field — no admission policy, routing, rendering, or DSP consumes
     * it.
     */
    val envelope: SourceEnvelope? = null,

    /**
     * Stream-decoded textual tags for network sessions:
     * the Charta populates from the stream's
     * own metadata for network tracks.
     *
     * Populated by [SourceMetadataFactory.forHttpStream] from [HttpPcmStreamSource]'s
     * FFmpeg `avformat_find_stream_info` probe (the SAME probe that supplies
     * codec/rate/depth above, no second read) for the ffmpeg network arm, AND by
     * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.buildFlacSourceMetadata]'s
     * caller (`OneFilePlaybackOrchestrator`'s network FLAC arm) via a
     * `.copy(streamTags = ...)` from [HttpFlacStreamSource]'s libFLAC Vorbis-comment
     * probe — both decoder arms read the SAME
     * class of stream-decoded tag, no second write path in spirit even though it is a
     * second call site. Always null for local sessions: a local track's tags live on
     * its library [com.voxmachinaaudio.player.data.Song] row (D3 boundary);
     * threading them here as well would create a second, divergent tag source.
     *
     * Witness-only field — display consumer is the Pressing Sheet's
     * network-track derivation. No admission policy, routing, rendering, or
     * DSP consumes it.
     */
    val streamTags: StreamChartaTags? = null,

    /**
     * Display label for the source. NOT a stable key.
     *
     * - null for local files (path-based sources).
     * - Track title (DIDL-Lite `dc:title`) for network sources, derived from
     *   [OneFilePlaybackRequest.displayName] at [buildPipeline] time. The
     *   [NetworkTrack.toPlaybackRequest] sets displayName = title, so server
     *   name is not presently concatenated. Future refinement may
     *   prepend a friendly server label when server context is available at request time.
     * - Local cache path post-migration.
     *
     * Not guaranteed unique; duplicate titles from the same server collide.
     * Must not be used as a database key or for identity comparison.
     *
     * Non-null for network sessions after [buildPipeline] (I36). Null for local sessions.
     */
    val sourceIdentifier: String? = null,

    /**
     * Sample encoding of the source (integer or float), as witnessed by the live decoder at open:
     * set only for WAV, WavPack and AIFF decoded by FFmpeg (local and network), classed by
     * [com.voxmachinaaudio.player.common.stateEncoding]. Null whenever it is not witnessed
     * (every other source, a lossy PCM-container codec, a placeholder); never defaulted to
     * integer or float (SR5).
     *
     * This is a witness of the live decoder, not an envelope (see [envelope], which is the
     * on-disk container). No admission policy, routing, rendering or DSP reads it; the
     * Pipeline Peek's Format row is its only consumer.
     */
    val sampleEncoding: SampleEncoding? = null,
)

/**
 * Textual tags decoded from a network stream's own container metadata —
 * SNC Resurrection II.
 *
 * Extracted by FFmpeg's `avformat_find_stream_info` at
 * [com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource.open]
 * (the same probe that supplies format truths — no additional network read).
 * The four fields mirror what the native bridge surfaces
 * ([com.voxmachinaaudio.player.audio.decode.FfmpegNativeSourceInfo]'s
 * tag tail): title / artist / album / year. Blank-string
 * sentinels from the JNI layer are folded to null at the
 * [HttpPcmStreamSource] boundary — a null field here IS honest absence
 * (charter.§I.1), never a placeholder.
 *
 * Consumed by the Pressing Sheet's network-track derivation
 * (`deriveNetworkChartaSong`, NowPlayingScreen.kt), which prefers these
 * decoded stream tags over the DIDL-Lite advertisement fields the server
 * supplied at browse time — decoder truth over directory claim.
 */
data class StreamChartaTags(
    /** Title tag. Null = tag absent from the stream's container. */
    val title: String? = null,
    /** Artist tag. Null = tag absent from the stream's container. */
    val artist: String? = null,
    /** Album tag. Null = tag absent from the stream's container. */
    val album: String? = null,
    /** Release year parsed from the container date tag. Null = absent or unparseable. */
    val year: Int? = null,
)
