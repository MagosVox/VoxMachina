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

// Heretical sovereign decode resolver.
// Implements the fallback ladder: sovereign (libFLAC or FFmpeg) → MediaCodec fallback.
// Zero engine.* or audio.* imports. MIME probe uses a 4-rung ladder: Song.mimeType (rung 1),
// ContentResolver (rung 2), extension table (rung 3), MediaExtractor codec-level MIME (rung 4).
// MediaExtractor open is unconditional — it is the sole duration source regardless of MIME rung.
package com.voxmachinaaudio.player.heretical.decode

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecOracle
import com.voxmachinaaudio.player.heretical.source.MediaExtractorPcmSource
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource

/**
 * Resolved audio source with decode provenance.
 *
 * @param source The opened [SeekablePcmSource] ready for read.
 * @param decoderLabel Listener-facing decoder identity string:
 *   - `"libFLAC"` — sovereign libFLAC path succeeded.
 *   - `"FFmpeg"` — sovereign FFmpeg path succeeded.
 *   - `"MediaCodec · <FMT> (fallback)"` — platform MediaCodec fallback was used
 *     because the sovereign decoder failed. `<FMT>` is the listener-friendly codec
 *     label (e.g. "FLAC", "AAC"). The `(fallback)` marker is mandatory — fidelity
 *     truth: if the engine's own decoder could not serve the track, the Pipeline Card
 *     confesses it.
 * @param sourceCodecLabel MIME-derived source format label (e.g. "FLAC", "MP3").
 *   On the FFmpeg-sovereign path, [com.voxmachinaaudio.player.heretical.session.HereticalSessionFactory]
 *   overrides this with the canonical [HereticalSourceTruth.codecLabel] after [HereticalSourceTruthFactory]
 *   runs — so for FFmpeg, this field is an intermediate value only.
 *   On the MediaCodec-fallback path, this field is the final label (MIME map is the best available source).
 * @param probedDurationMs Track duration in milliseconds probed from the container,
 *   or -1 when unavailable.
 */
data class HereticalDecodeResult(
    val source: SeekablePcmSource,
    val decoderLabel: String,
    val sourceCodecLabel: String,
    val probedDurationMs: Long,
    /**
     * The forge-witnessed container MIME resolved by [probeContainer]'s 4-rung ladder (the
     * same value that drove [sourceCodecLabel] via [mimeToCodecLabel]). Carried so the
     * MediaCodec-fallback source-truth derivation can feed the real MIME straight to
     * [com.voxmachinaaudio.player.heretical.diagnostics.HereticalSourceTruthFactory.forMediaCodec]
     * — no lossy label→MIME reverse-map. Blank ("") when the probe could not resolve a MIME.
     */
    val sourceMime: String,
)

/**
 * Heretical sovereign decode resolver.
 *
 * Implements the three-rung fallback ladder for PCM source construction:
 *
 * 1. **MIME probe** — [probeContainer] resolves the MIME type and duration from a
 *    4-rung ladder (mirroring `AndroidPlaybackSourceResolver.probeMimeType`):
 *    - Rung 1: `requestMimeType` — forge-witnessed `Song.mimeType`.
 *    - Rung 2: `ContentResolver.getType` — container-level MIME.
 *    - Rung 3: extension table (FLAC-focused).
 *    - Rung 4: `MediaExtractor` codec-level MIME (least authoritative).
 *    The `MediaExtractor` open is unconditional — it is the sole duration source
 *    regardless of which MIME rung wins.
 *
 * 2. **Sovereign attempt** — [DecoderSelectionPolicy] selects libFLAC or FFmpeg.
 *    The selected [FlacPcmSource] or [FfmpegPcmSource] is constructed and opened.
 *    On success the result carries `decoderLabel = "libFLAC"` or `"FFmpeg"`. If the
 *    sovereign source's decoded codec is DSD, openWith closes it and throws
 *    HereticalDecodedDsdRefusedException before the MediaCodec rung (Site C, this lane's
 *    only decoded-DSD refusal).
 *
 * 3. **Fallback** — if the sovereign decoder throws or fails to open, the existing
 *    [MediaExtractorPcmSource.open] is called. On success the result carries
 *    `decoderLabel = "MediaCodec · <FMT> (fallback)"` where `<FMT>` is the
 *    listener-friendly codec label. The `(fallback)` marker is mandatory per
 *    fidelity-truth doctrine — the Pipeline Card must confess when the engine's own
 *    decoder was not used.
 *
 * 4. **Clean failure** — if both sovereign and fallback fail, returns null.
 *    The caller maps this to [RejectionReason.FORMAT_NOT_DECODABLE_ON_SHARED_PATH]. A
 *    decoder-reported DSD is not a clean failure; the caller maps the marker to
 *    RejectionReason.DECODED_DSD_REFUSED.
 *
 * No imports from `engine.*` or `audio.*`. Uses only `android.*`, `kotlin.*`,
 * `heretical.*`.
 */
internal object HereticalDecodeResolver {

    private const val TAG = "HereticalDecodeResolver"

    /**
     * Map an audio MIME type to a listener-friendly codec label.
     *
     * Used on the MediaCodec-fallback path (when the FFmpeg sovereign decoder fails and only
     * the container MIME is known). On the FFmpeg-sovereign path, [HereticalSessionFactory]
     * overrides this MIME-derived label with [HereticalSourceTruth.codecLabel] from
     * [HereticalSourceTruthFactory.ffmpegCodecToEngineName] —
     * so the two paths no longer share a single label source.
     *
     * "PCM" is the terminal fallback for unrecognised MIMEs.
     *
     * MIRRORED-AT: SourceMetadataFactory.codecNameFromMime — Law SR6
     * (declared divergences: WMA superset, clean else → "PCM" not raw MIME)
     */
    internal fun mimeToCodecLabel(mime: String): String = when (mime.lowercase()) {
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
     * Open a [SeekablePcmSource] for the given [uriString] using the fallback ladder.
     *
     * Thin delegate to [openWith] with production-default implementations for every rung.
     * The (context, uriString) prefix of this function is load-bearing — [HereticalSessionFactory]
     * depends on it and it must not change. [requestMimeType] is an additive optional rung-1
     * hint: the forge-witnessed `Song.mimeType` forwarded across the service boundary.
     *
     * @param context Application context for content resolver access.
     * @param uriString String form of a content:// URI for the audio track.
     * @param requestMimeType Forge-witnessed MIME type (rung 1 of the probe ladder); null
     *   disables rung 1 and lets the ladder fall through to ContentResolver / extension /
     *   MediaExtractor.
     * @return [HereticalDecodeResult] on success, or null on clean failure.
     */
    internal fun open(
        context: Context,
        uriString: String,
        requestMimeType: String? = null,
    ): HereticalDecodeResult? =
        openWith(context, uriString, probe = { c, u -> probeContainer(c, u, requestMimeType) })

    /**
     * Execute the three-rung fallback ladder with injectable rung implementations.
     *
     * Each rung is supplied as a function parameter so JVM unit tests can exercise the
     * ladder logic without touching native decoders (libFLAC, FFmpeg) or MediaCodec.
     * Production callers use [open], which supplies the real defaults.
     *
     * Rung semantics:
     * - [probe]     — returns (mimeType, durationMs) or null when the container cannot
     *                 be read.  Resolves MIME via a 4-rung ladder (forge-witnessed MIME →
     *                 ContentResolver → extension table → MediaExtractor). MediaExtractor
     *                 open is unconditional for duration. A blank or null final MIME causes
     *                 the sovereign rung to be skipped entirely (documented blank-MIME
     *                 behaviour).
     * - [sovereign] — returns (SeekablePcmSource, decoderLabel) or null when the
     *                 sovereign decoder (libFLAC / FFmpeg) fails or is unavailable.
     * - [fallback]  — returns (SeekablePcmSource, sourceCodecLabel, durationMs) or null
     *                 when the MediaCodec fallback also fails.
     *
     * @param context Application context forwarded to rung implementations.
     * @param uriString String form of a content:// URI for the audio track.
     * @param probe Container probe rung; default: [probeContainer].
     * @param sovereign Sovereign decode rung; default: delegates to [attemptSovereign].
     * @param fallback MediaCodec fallback rung; default: [attemptFallbackTriple].
     * @param codecNameOf Reads the decoded codec name from the sovereign source; default: the
     *   FFmpeg source's codec name, or null for any other source type.
     * @param sourceDurationMsOf Reads the length the sovereign source states, in ms (≤ 0: none); default: the
     *   FFmpeg source's total frames over its rate, or -1 for any other source type. Shown when the probe
     *   gives no duration.
     * @return [HereticalDecodeResult] on success, or null when all rungs fail.
     * @throws HereticalDecodedDsdRefusedException when the sovereign rung opened a source whose
     *   decoded codec is DSD; the MediaCodec rung does not run.
     */
    internal fun openWith(
        context: Context,
        uriString: String,
        probe: (Context, String) -> Pair<String, Long>? = ::probeContainer,
        sovereign: (Context, Uri, String) -> Pair<SeekablePcmSource, String>? =
            { c, u, m -> attemptSovereign(c, u, m, uriString) },
        fallback: (Context, String) -> Triple<SeekablePcmSource, String, Long>? =
            ::attemptFallbackTriple,
        codecNameOf: (SeekablePcmSource) -> String? = { (it as? FfmpegPcmSource)?.codecName },
        sourceDurationMsOf: (SeekablePcmSource) -> Long = ::ffmpegSourceDurationMs,
    ): HereticalDecodeResult? {
        val uri = Uri.parse(uriString)

        // ── Rung 0: Probe MIME + duration via 4-rung MIME ladder ─────────────────────
        // The MediaExtractor is opened unconditionally for duration. Final MIME is resolved
        // via resolveMime (forge-witnessed → ContentResolver → extension → extractor).
        val probeResult = probe(context, uriString)
        val mime = probeResult?.first ?: ""
        val probedDurationMs = probeResult?.second ?: -1L
        val sourceCodecLabel = mimeToCodecLabel(mime)

        Log.d(TAG, "openWith: mime=$mime codecLabel=$sourceCodecLabel " +
            "durationMs=$probedDurationMs uri=$uriString")

        // ── Rung 1: Sovereign decode attempt ─────────────────────────────────────────
        if (mime.isNotBlank()) {
            val sovereignResult = sovereign(context, uri, mime)
            if (sovereignResult != null) {
                // Site C - the heretical lane's ONLY decoded-DSD
                // refusal for a DSD the host witness did NOT see. This lane never runs the engine's
                // StartTrack probe (the engine is dark under HERETICAL; PlaybackService.
                // probeActiveDsdWitness is its only DSD witness). That witness opts into
                // the structural refusal, so a structurally refused DSD container is refused typed
                // before this ladder runs (RejectionReason.DSD_CONTAINER_REFUSED), and an
                // unmodelled-rate DSD is a Present witness that takes the DSD path - neither
                // arrives here. What still arrives here as a plain PCM candidate is a DSD the
                // header probe reported as Absent: a leading-ID3v2 .dff, a header too short to
                // judge, a non-DSD magic under a DSD label, or a transient parse failure mapped
                // to Absent (a mislabelled sibling whose header is complete is witnessed by
                // its real magic and never arrives here). This arm is the one place a
                // decoder-reported DSD of that kind is refused on this lane. The throw precedes
                // rung 2, so MediaCodec is never handed it.
                val codec = codecNameOf(sovereignResult.first)
                if (codec != null && codec.trim().lowercase() in HereticalCodecOracle.HERETICAL_DSD_CODECS) {
                    runCatching { sovereignResult.first.close() }
                    throw HereticalDecodedDsdRefusedException(codec)
                }
                return HereticalDecodeResult(
                    source = sovereignResult.first,
                    decoderLabel = sovereignResult.second,
                    sourceCodecLabel = sourceCodecLabel,
                    // Android's extractor gave no duration, so the opened
                    // source's own is shown (display only: the content target stays the unknown ceiling).
                    probedDurationMs = probedDurationMs.takeIf { it > 0L }
                        ?: sourceDurationMsOf(sovereignResult.first),
                    sourceMime = mime,
                )
            }
            Log.w(TAG, "openWith: sovereign decoder failed — falling through to MediaCodec fallback " +
                "(mime=$mime uri=$uriString)")
        } else {
            Log.w(TAG, "openWith: MIME probe returned blank — skipping sovereign, " +
                "trying MediaCodec fallback directly (uri=$uriString)")
        }

        // ── Rung 2: MediaCodec fallback ───────────────────────────────────────────────
        val fallbackTriple = fallback(context, uriString)
        if (fallbackTriple != null) {
            val (fallbackSource, fallbackCodecLabel, fallbackDurationMs) = fallbackTriple
            // decoderLabel: explicitly mark as (fallback) — fidelity-truth doctrine.
            val decoderLabel = "MediaCodec · $fallbackCodecLabel (fallback)"
            Log.d(TAG, "openWith: MediaCodec fallback succeeded — decoderLabel=$decoderLabel " +
                "uri=$uriString")
            return HereticalDecodeResult(
                source = fallbackSource,
                decoderLabel = decoderLabel,
                sourceCodecLabel = fallbackCodecLabel,
                probedDurationMs = fallbackDurationMs,
                sourceMime = mime,
            )
        }

        // ── Rung 3: Clean failure ─────────────────────────────────────────────────────
        Log.w(TAG, "openWith: all decode paths exhausted — returning null (uri=$uriString)")
        return null
    }

    /**
     * Probe the container MIME type and duration, resolving MIME via the 4-rung ladder.
     *
     * The [MediaExtractor] is opened unconditionally — it is the sole duration source.
     * The extractor is released immediately and is not used for decode.
     *
     * MIME resolution order (via [resolveMime]):
     * - Rung 1: [requestMimeType] — forge-witnessed `Song.mimeType`.
     * - Rung 2: `ContentResolver.getType` — container-level MIME.
     * - Rung 3: extension table (FLAC-focused).
     * - Rung 4: [MediaExtractor] codec-level MIME (least authoritative).
     *
     * Returns `(resolvedMime, durationMs)` where durationMs is -1 when unavailable.
     * Returns null only when all four MIME rungs are blank/null.
     * When the extractor throws, rungs 1–3 are still consulted; if one resolves, returns
     * `(resolvedMime, -1L)` rather than null.
     */
    private fun probeContainer(
        context: Context,
        uriString: String,
        requestMimeType: String? = null,
    ): Pair<String, Long>? {
        // ContentResolver MIME — fetched before the extractor so rung 2 is always available
        // even if the extractor throws. Wrapped in runCatching: getType throws
        // SecurityException / IllegalArgumentException on revoked or dead content:// URIs.
        val contentResolverMime = runCatching {
            context.contentResolver.getType(Uri.parse(uriString))
        }.getOrNull()

        var extractorMime: String? = null
        var durationMs = -1L

        var extractor: MediaExtractor? = null
        try {
            extractor = MediaExtractor()
            extractor.setDataSource(context, Uri.parse(uriString), null)

            val trackIndex = (0 until extractor.trackCount).firstOrNull { i ->
                extractor.getTrackFormat(i)
                    .getString(MediaFormat.KEY_MIME)
                    ?.startsWith("audio/") == true
            }

            if (trackIndex != null) {
                val format = extractor.getTrackFormat(trackIndex)
                extractorMime = format.getString(MediaFormat.KEY_MIME)
                durationMs = if (format.containsKey(MediaFormat.KEY_DURATION))
                    format.getLong(MediaFormat.KEY_DURATION) / 1000L
                else -1L
            } else {
                Log.w(TAG, "probeContainer: no audio track found in extractor — uri=$uriString")
            }
        } catch (e: Exception) {
            Log.w(TAG, "probeContainer: extractor open/probe failed — uri=$uriString", e)
            // extractorMime stays null; durationMs stays -1L.
            // Still fall through to resolveMime so rungs 1-3 can serve.
        } finally {
            extractor?.release()
        }

        val resolvedMime = resolveMime(requestMimeType, uriString, contentResolverMime, extractorMime)
        if (resolvedMime.isNullOrBlank()) {
            Log.w(TAG, "probeContainer: all MIME rungs blank — uri=$uriString")
            return null
        }

        Log.d(TAG, "probeContainer: resolvedMime=$resolvedMime durationMs=$durationMs " +
            "requestMime=$requestMimeType crMime=$contentResolverMime extractorMime=$extractorMime")
        return resolvedMime to durationMs
    }

    /**
     * Resolve the final MIME for a track from four ordered rungs.
     *
     * // MIRROR of AndroidPlaybackSourceResolver.probeMimeType — diff the rung ladder on changes.
     *
     * @param requestMimeType Rung 1 — forge-witnessed `Song.mimeType` (highest authority).
     * @param uriString       Rung 3 — extension is extracted from the last path segment.
     * @param contentResolverMime Rung 2 — `ContentResolver.getType` result (may be null).
     * @param extractorMime   Rung 4 — `MediaExtractor` codec-level MIME (least authoritative).
     * @return The first winning rung's MIME, or null when all rungs are blank.
     */
    internal fun resolveMime(
        requestMimeType: String?,
        uriString: String,
        contentResolverMime: String?,
        extractorMime: String?,
    ): String? {
        // rung 1: forge-witnessed Song.mimeType
        if (requestMimeType != null && requestMimeType.startsWith("audio/")) return requestMimeType
        // rung 2: ContentResolver container MIME
        if (contentResolverMime != null && contentResolverMime.startsWith("audio/")) return contentResolverMime
        // rung 3: extension fallback (FLAC-focused)
        val ext = Uri.parse(uriString).lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        if (ext == "flac") return "audio/flac"
        // rung 4: extractor codec-level MIME (least authoritative)
        if (extractorMime != null && extractorMime.startsWith("audio/")) return extractorMime
        return null
    }

    /**
     * Attempt the sovereign decode path.
     *
     * Selects libFLAC or FFmpeg via [DecoderSelectionPolicy], constructs the
     * corresponding source, calls open(), and returns the source + decoderLabel pair.
     * Returns null if the sovereign decoder throws or the library is unavailable.
     */
    private fun attemptSovereign(
        context: Context,
        uri: Uri,
        mime: String,
        uriString: String,
    ): Pair<SeekablePcmSource, String>? {
        return try {
            when (DecoderSelectionPolicy.select(mime)) {
                DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FLAC -> {
                    val source = FlacPcmSource(context, uri)
                    source.open()
                    Log.d(TAG, "attemptSovereign: libFLAC opened — uri=$uriString")
                    source to "libFLAC"
                }
                DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG -> {
                    if (!FfmpegNativeBridge.isAvailable()) {
                        Log.w(TAG, "attemptSovereign: FFmpeg bridge unavailable — uri=$uriString")
                        return null
                    }
                    val source = FfmpegPcmSource(context, uri)
                    source.open()
                    Log.d(TAG, "attemptSovereign: FFmpeg opened — uri=$uriString " +
                        "codec=${source.codecName} ch=${source.channelCount}")
                    source to "FFmpeg"
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "attemptSovereign: sovereign open threw — mime=$mime uri=$uriString", e)
            null
        }
    }

    /**
     * Attempt the MediaCodec fallback path via [MediaExtractorPcmSource.open].
     *
     * Returns the opened [MediaExtractorPcmSource] on success, or null on failure.
     */
    private fun attemptFallback(context: Context, uriString: String): MediaExtractorPcmSource? {
        return try {
            MediaExtractorPcmSource.open(context, uriString).also { result ->
                if (result == null) {
                    Log.w(TAG, "attemptFallback: MediaExtractorPcmSource.open returned null " +
                        "— uri=$uriString")
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "attemptFallback: MediaExtractorPcmSource.open threw — uri=$uriString", e)
            null
        }
    }

    /** The length an FFmpeg source states, in ms, or -1 when it states none or is another source type. */
    internal fun ffmpegSourceDurationMs(source: SeekablePcmSource): Long {
        val ffmpeg = source as? FfmpegPcmSource ?: return -1L
        return if (ffmpeg.totalFrames > 0L && ffmpeg.sampleRateHz > 0) {
            ffmpeg.totalFrames * 1000L / ffmpeg.sampleRateHz
        } else {
            -1L
        }
    }

    /**
     * Adapter that calls [attemptFallback] and extracts the fields the ladder needs into
     * a [Triple] so the fallback rung is decoupled from the concrete [MediaExtractorPcmSource]
     * type.  This lets JVM unit tests supply a fake [SeekablePcmSource] via the [openWith]
     * injection seam without constructing a real MediaCodec/MediaExtractor.
     *
     * Returns `Triple(source, sourceCodecLabel, probedDurationMs)` or null.
     */
    private fun attemptFallbackTriple(
        context: Context,
        uriString: String,
    ): Triple<SeekablePcmSource, String, Long>? {
        val src = attemptFallback(context, uriString) ?: return null
        return Triple(src, src.sourceCodecLabel, src.probedDurationMs)
    }
}
