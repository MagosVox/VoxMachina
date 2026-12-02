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

package com.voxmachinaaudio.player.engine.workflow

import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat

/**
 * Thin interface abstracting Android-dependent source operations
 * away from the [OneFilePlaybackOrchestrator].
 *
 * The real implementation ([AndroidPlaybackSourceResolver]) uses
 * [android.content.Context], [android.net.Uri], and [android.media.MediaExtractor].
 *
 * Test fakes can implement this with pure Kotlin data — no Android deps.
 */
interface PlaybackSourceResolver {

    /**
     * Probe the audio source format.
     *
     * @param uriString String form of the content URI.
     * @param displayName Human-readable source description.
     * @return The probed [SourceFormat].
     * @throws Exception on probe failure.
     */
    fun probeFormat(uriString: String, displayName: String): SourceFormat

    /**
     * Probe the MIME type of the audio source.
     *
     * Decoder routing should be determined once from the best available container
     * truth and reused across all playback entry paths.
     *
     * Resolution order:
     * 1. [requestMimeType] — from MediaStore (first-class truth when available)
     * 2. ContentResolver.getType() — container-level MIME from file provider
     * 3. File extension — narrow table (.flac only)
     * 4. MediaExtractor — last resort (may return codec-level MIME on some devices)
     *
     * @param uriString String form of the content URI.
     * @param requestMimeType MIME type from [OneFilePlaybackRequest.mimeType], or null.
     * @return The MIME type string (e.g. "audio/flac"), or null if no audio track.
     */
    fun probeMimeType(uriString: String, requestMimeType: String? = null): String?

    /**
     * Create a buffered FLAC decode pipeline.
     *
     * Opens the FLAC source and wraps it in a [BufferedSourcePipeline.Pipeline]
     * with a producer thread and ring buffer. The caller must start the producer
     * thread and await [BufferedSourcePipeline.Pipeline.readyLatch] before
     * starting the session.
     *
     * @param uriString String form of the content URI.
     * @param displayName Human-readable source description.
     * @param producerPriority [android.os.Process] thread priority for the pipeline's
     *   producer thread. Defaults to null, meaning "use [BufferedSourcePipeline.wrap]'s
     *   own default" (`-18`, the live playback value) — live playback call sites must
     *   never pass a non-null value here, preserving byte-for-byte behavior. Non-playback
     *   callers (the source assay) pass a subordinate priority — the assay's
     *   `AssayDecodeDriver.ASSAY_THREAD_NICE` (+5: foreground cpuset, audio still preempts
     *   by nice weight). This replaces the earlier [android.os.Process.THREAD_PRIORITY_BACKGROUND]
     *   / background-cpuset form — the background
     *   cpuset starved the FFT-heavy decode below real-time even on pause.
     * @return A prepared [BufferedSourcePipeline.Pipeline]. Producer thread not yet started.
     * @throws Exception on open failure.
     */
    fun createBufferedFlacPipeline(
        uriString: String,
        displayName: String,
        producerPriority: Int? = null,
    ): BufferedSourcePipeline.Pipeline

    /**
     * Create a buffered FFmpeg decode pipeline.
     *
     * Opens the FFmpeg source and wraps it in a [BufferedSourcePipeline.Pipeline]
     * with a producer thread and ring buffer. The caller must start the producer
     * thread and await [BufferedSourcePipeline.Pipeline.readyLatch] before
     * starting the session.
     *
     * @param uriString String form of the content URI.
     * @param displayName Human-readable source description.
     * @param producerPriority [android.os.Process] thread priority for the pipeline's
     *   producer thread. Defaults to null, meaning "use [BufferedSourcePipeline.wrap]'s
     *   own default" (`-18`, the live playback value) — live playback call sites must
     *   never pass a non-null value here, preserving byte-for-byte behavior. Non-playback
     *   callers (the source assay) pass a subordinate priority — the assay's
     *   `AssayDecodeDriver.ASSAY_THREAD_NICE` (+5: foreground cpuset, audio still preempts
     *   by nice weight). This replaces the earlier [android.os.Process.THREAD_PRIORITY_BACKGROUND]
     *   / background-cpuset form — the background
     *   cpuset starved the FFT-heavy decode below real-time even on pause.
     * @return A prepared [BufferedSourcePipeline.Pipeline]. Producer thread not yet started.
     * @throws Exception on open failure (unsupported format, channel count > 2, corrupt file).
     */
    fun createBufferedFfmpegPipeline(
        uriString: String,
        displayName: String,
        producerPriority: Int? = null,
    ): BufferedSourcePipeline.Pipeline

    /**
     * Build [SourceMetadata] for the SOFTWARE_FLAC path.
     *
     * Called after FLAC source has been opened and format is known.
     *
     * @param sampleRateHz FLAC stream sample rate.
     * @param channelCount FLAC stream channel count.
     * @param bitDepth FLAC stream bit depth (never null for FLAC).
     * @param durationMs Duration from decoder truth, or null if unknown.
     * @param replayGain RG tags from FLAC Vorbis comment block, or null.
     */
    fun buildFlacSourceMetadata(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        durationMs: Long?,
        replayGain: ReplayGainTags? = null,
    ): SourceMetadata

    /**
     * Build [SourceMetadata] for the SOFTWARE_FFMPEG path.
     *
     * Called after FFmpeg source has been opened and stream info is known.
     *
     * @param ffmpegSource The opened [FfmpegPcmSource] with settled stream info.
     * @param durationMs Duration from decoder truth, or null if unknown.
     */
    fun buildFfmpegSourceMetadata(
        ffmpegSource: FfmpegPcmSource,
        durationMs: Long?,
    ): SourceMetadata

    /**
     * Open an HTTP/HTTPS stream, probe its format via FFmpeg, and return a fully
     * assembled [NetworkPipelineBundle] in a single round-trip.
     *
     * **One-shot contract:** the stream is opened exactly once per call. The returned
     * [NetworkPipelineBundle.pipeline] owns the [com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource]
     * and [com.voxmachinaaudio.player.network.stream.NetworkInputStream] from
     * construction. The caller must close [NetworkPipelineBundle.pipeline] to release
     * all resources.
     *
     * **Default implementation:** throws [UnsupportedOperationException]. Present only
     * for interface compatibility with test fakes and any non-Android resolver impls.
     * The real implementation is in [AndroidPlaybackSourceResolver].
     *
     * @param uriString Absolute HTTP or HTTPS URL of the stream resource.
     * @param advertisedMimeType MIME type from DIDL-Lite `protocolInfo`, or null if absent.
     *   Used by [com.voxmachinaaudio.player.audio.source.network.TranscodingDetector]
     *   to produce the [com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict].
     * @param displayName Human-readable source label (e.g. track title). Used for logging
     *   and [com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata.sourceIdentifier].
     * @param sourceServerId Canonical server UUID carried from library-tap time
     *   ([OneFilePlaybackRequest.sourceServerId]) — the server-identity seam.
     *   Not consulted for admission: transcoded streams are refused absolutely.
     * @param advertisedBitDepth Catalog-claimed source bit depth
     *   ([OneFilePlaybackRequest.advertisedBitDepth]), or null.
     *   An additional post-decode contradiction trigger, never a
     *   substitute for the MIME/codec witness above.
     * @param advertisedSamplingRate Catalog-claimed source sample rate (Hz)
     *   ([OneFilePlaybackRequest.advertisedSamplingRate]), or null. Companion
     *   to [advertisedBitDepth].
     * @return A [NetworkPipelineBundle] with [SourceFormat], pipeline, and
     *   [com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor].
     * @throws Exception on stream open failure, auth failure, network error, or
     *   transcoding rejection (absolute — [ProbeFailureReason.TranscodingRejected]).
     *   Callers should catch and map to [ProbeOutcome.Failed].
     */
    fun openNetworkPipeline(
        uriString: String,
        advertisedMimeType: String?,
        displayName: String,
        sourceServerId: String? = null,
        /**
         * Supersession hook for the blocking HTTP open —
         * see [com.voxmachinaaudio.player.network.stream.NetworkOpenGuard]. Null
         * when the calling lane has no supersede site (e.g. file-mode prep).
         */
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        advertisedBitDepth: Int? = null,
        advertisedSamplingRate: Int? = null,
    ): NetworkPipelineBundle {
        throw UnsupportedOperationException("openNetworkPipeline not implemented by ${this::class.simpleName}")
    }
}
