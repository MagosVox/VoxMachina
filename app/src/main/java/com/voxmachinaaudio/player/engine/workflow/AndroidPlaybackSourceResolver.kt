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

import android.content.Context
import android.media.AudioFormat
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacNativeBridge
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.ReplayGainTags
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.audio.source.network.HttpFlacStreamSource
import com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource
import com.voxmachinaaudio.player.audio.source.network.DownloadFailureReason
import com.voxmachinaaudio.player.audio.source.network.TranscodingDetector
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.network.stream.NetworkInputStream
import com.voxmachinaaudio.player.network.stream.StreamDiagnosticEvent
import com.voxmachinaaudio.player.network.stream.StreamDiagnosticsPublisher
import com.voxmachinaaudio.player.network.stream.StreamHandleRegistry
import com.voxmachinaaudio.player.network.stream.StreamOpenOutcome
import com.voxmachinaaudio.player.network.stream.dossierRangeWitnessSink
import com.voxmachinaaudio.player.network.subsonic.witnessSubsonicDownloadCapability
import com.voxmachinaaudio.player.network.VoxNetworkModule
import com.voxmachinaaudio.player.network.credential.CredentialProviderRegistry
import com.voxmachinaaudio.player.network.jellyfin.JellyfinAuthNegotiator
import com.voxmachinaaudio.player.network.jellyfin.JellyfinCredentialProvider
import com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.ServerLane
import com.voxmachinaaudio.player.VoxMachinaApplication

/**
 * Android implementation of [PlaybackSourceResolver].
 *
 * This is the thin Android-edge adapter that bridges the pure-Kotlin
 * orchestration core to the Android framework. All [Context], [Uri],
 * and [MediaExtractor] usage is confined here.
 *
 * @param context Application context (Android edge layer per charter §I.6).
 */
class AndroidPlaybackSourceResolver(
    private val context: Context,
) : PlaybackSourceResolver {

    override fun probeFormat(uriString: String, displayName: String): SourceFormat {
        val uri = Uri.parse(uriString)

        // Primary probe: MediaExtractor handles standard formats (FLAC, MP3, AAC, WAV, AIFF, Opus).
        // APE and WavPack are not demuxable by MediaExtractor — fall through to FFmpeg.
        val extractorFormat = runCatching {
            probeFormatViaMediaExtractor(uri, displayName)
        }.getOrNull()
        if (extractorFormat != null) return extractorFormat

        // FFmpeg fallback — handles APE, WavPack, and any other format MediaExtractor cannot demux.
        // Also fires when MediaExtractor throws on a supported format (corrupt file, permission
        // error) — FFmpeg then probes independently and throws if it also cannot open the file.
        // open() is inside the try so finally always runs, even if open() throws mid-way
        // (e.g. getSourceInfo returns null after the native handle is already set).
        val ffmpegSource = FfmpegPcmSource(context, uri, displayName)
        return try {
            ffmpegSource.open()
            // Local twin of the network Step 6-bis-D refusal:
            // fires for any FFmpeg-reported DSD codec the in-house header probe did not recognise
            // (a leading-ID3v2 .dff - the DSDIFF demuxer walks chunks relatively; a .dsf behind a
            // tag fails loud in FFmpeg's own absolute seek - a transient open failure, any
            // unrecognised DSD container FFmpeg can open). It ALSO fires for a DSD the in-house
            // probe DID recognise: the cold-start door runs this probe before it knows it will
            // decimate, and tolerates the refusal when the header probe recognised the file
            // or a prewarmed DsdPcmFloatPayload is carried
            // (QueueEventBridge: coldDsdStreamInfo != null, pinned by
            // QueueEventBridgeDoubtedTongueSeamTest); the lawful DSD-to-PCM fallback then skips
            // the build and decodes through the sovereign decimator, which never reads this result.
            if (DsdCodecNames.isDsdCodec(ffmpegSource.codecName)) {
                throw DecodedDsdRefusedException(
                    ProbeFailureReason.UnsupportedContainerVariant(DSD_DECODED_REFUSED_COPY),
                )
            }
            SourceFormat(
                sampleRateHz = ffmpegSource.sampleRateHz,
                channelCount = ffmpegSource.channelCount,
                sourceBitDepth = ffmpegSource.sourceBitDepth,
                description = displayName,
            )
        } finally {
            ffmpegSource.close()
        }
    }

    private fun probeFormatViaMediaExtractor(uri: Uri, displayName: String): SourceFormat? {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    return SourceFormat(
                        sampleRateHz = format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        channelCount = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        sourceBitDepth = extractBitDepth(format),
                        description = displayName,
                    )
                }
            }
            return null
        } finally {
            extractor.release()
        }
    }

    override fun probeMimeType(uriString: String, requestMimeType: String?): String? {
        // 1. Request MIME — the forge-witnessed Song.mimeType (NICHE_EXTENSIONS-corrected for
        //    niche formats, raw MediaStore otherwise), first-class truth when available.
        if (requestMimeType != null && requestMimeType.startsWith("audio/")) {
            return requestMimeType
        }

        val uri = Uri.parse(uriString)

        // 2. ContentResolver — usually provides container-level MIME.
        //    Better primary truth source than MediaExtractor for decoder routing.
        val contentResolverMime = context.contentResolver.getType(uri)
        if (contentResolverMime != null && contentResolverMime.startsWith("audio/")) {
            return contentResolverMime
        }

        // 3. Extension fallback — narrow table, FLAC-focused.
        val extension = uri.lastPathSegment?.substringAfterLast('.', "")?.lowercase()
        if (extension == "flac") return "audio/flac"

        // 4. Last resort: MediaExtractor (may return codec-level MIME on some devices).
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) return mime
            }
            return null
        } finally {
            extractor.release()
        }
    }

    override fun createBufferedFlacPipeline(
        uriString: String,
        displayName: String,
        producerPriority: Int?,
    ): BufferedSourcePipeline.Pipeline {
        val uri = Uri.parse(uriString)
        val flacSource = FlacPcmSource(context, uri, displayName)
        flacSource.open()
        val format = SourceFormat(
            sampleRateHz = flacSource.sampleRateHz,
            channelCount = flacSource.channelCount,
            sourceBitDepth = flacSource.sourceBitDepth,
            description = displayName,
        )
        return if (producerPriority != null) {
            BufferedSourcePipeline.wrap(
                upstream = flacSource,
                format = format,
                threadName = "flac-producer",
                producerPriority = producerPriority,
            )
        } else {
            BufferedSourcePipeline.wrap(
                upstream = flacSource,
                format = format,
                threadName = "flac-producer",
            )
        }
    }

    override fun createBufferedFfmpegPipeline(
        uriString: String,
        displayName: String,
        producerPriority: Int?,
    ): BufferedSourcePipeline.Pipeline {
        val uri = Uri.parse(uriString)
        val ffmpegSource = FfmpegPcmSource(context, uri, displayName)
        ffmpegSource.open()
        val format = SourceFormat(
            sampleRateHz = ffmpegSource.sampleRateHz,
            channelCount = ffmpegSource.channelCount,
            sourceBitDepth = ffmpegSource.sourceBitDepth,
            description = displayName,
        )
        return if (producerPriority != null) {
            BufferedSourcePipeline.wrap(
                upstream = ffmpegSource,
                format = format,
                threadName = "ffmpeg-producer",
                producerPriority = producerPriority,
            )
        } else {
            BufferedSourcePipeline.wrap(
                upstream = ffmpegSource,
                format = format,
                threadName = "ffmpeg-producer",
            )
        }
    }

    override fun buildFlacSourceMetadata(
        sampleRateHz: Int,
        channelCount: Int,
        bitDepth: Int,
        durationMs: Long?,
        replayGain: ReplayGainTags?,
    ): SourceMetadata = SourceMetadataFactory.forFlac(
        sampleRateHz = sampleRateHz,
        channelCount = channelCount,
        bitDepth = bitDepth,
        durationMs = durationMs,
        replayGain = replayGain,
    )

    override fun buildFfmpegSourceMetadata(
        ffmpegSource: FfmpegPcmSource,
        durationMs: Long?,
    ): SourceMetadata {
        val tableCodecName = com.voxmachinaaudio.player.common.ffmpegTableCodecName(ffmpegSource.codecName, ffmpegSource.profile)
        val engineCodecName = SourceMetadataFactory.ffmpegCodecToEngineName(tableCodecName)
        val codecClass = SourceMetadataFactory.ffmpegCodecClass(tableCodecName)
        return SourceMetadataFactory.forFfmpeg(
            codecName = engineCodecName,
            codecClass = codecClass,
            sampleRateHz = ffmpegSource.sampleRateHz,
            channelCount = ffmpegSource.channelCount,
            bitDepth = if (ffmpegSource.sourceBitDepth > 0) ffmpegSource.sourceBitDepth else null,
            durationMs = durationMs,
            bitrateKbps = if (ffmpegSource.bitrateBps > 0) ffmpegSource.bitrateBps / 1000 else null,
            replayGain = ffmpegSource.replayGain,
            // The live decoder's open-time witness.
            sampleEncoding = ffmpegSource.sampleEncoding,
        )
    }

    /**
     * Open an HTTP/HTTPS stream, probe its format via FFmpeg, and return a
     * [NetworkPipelineBundle] in a single open pass.
     *
     * **Threading contract:** This method performs synchronous I/O —
     * `OkHttp.Call.execute()` inside [NetworkInputStream.open]. MUST NOT be
     * called from the main thread. Current callers run on the engine's session-build
     * thread (off-main); future callers must preserve this invariant.
     *
     * **One-shot contract:** one [NetworkInputStream.open] call per track.
     * The returned [NetworkPipelineBundle.pipeline] owns the [HttpPcmStreamSource]
     * and [NetworkInputStream] from construction. Caller closes [pipeline] to release
     * all resources.
     *
     * **Transcoding detection:** [TranscodingDetector.compare] runs against the DIDL-Lite
     * [advertisedMimeType] and [NetworkInputStream.observedContentType]. A
     * [TranscodingVerdict.Transcoded] verdict refuses the stream ABSOLUTELY with
     * [ProbeFailureReason.TranscodingRejected] — no opt-in, no per-server trust store
     * (matches the download path's refusal; there is no Wide-tier opt-in).
     * [TranscodingVerdict.Unverifiable]
     * (either MIME side absent — evidence missing, not evidence of transcoding) proceeds,
     * matching [NetworkDownloadStream.open]'s verdict routing; the diagnostic event still fires.
     * An observed `application/octet-stream` is folded into the Unverifiable cohort at the
     * routing site (Step 3-bis). **This is NOT parity with the download path** — both sites
     * fork on the same [DownloadFailureReason.isOctetStream] predicate, but their
     * dispositions diverge deliberately: the download path still REFUSES the octet-stream
     * cohort (typed [DownloadFailureReason.MimeUnverifiable], E16 dialog — an unverifiable
     * file must never be written to the library), while this path PROCEEDS (an ephemeral
     * stream is decoded, not kept, and the decoder witnesses the actual bytes). Residual
     * risk closed by the Step 6-bis post-decode codec-identity check: a server that genuinely transcodes while
     * erasing its Content-Type (misconfigured Gerbera/MediaTomb exec-profile class)
     * passes the header carve but is refused at Step 6-bis when the decoded codec
     * contradicts the advertised family — decode truth outranks header truth. Step
     * 6-bis ALSO fires whenever the advertised MIME is DSD-family, regardless of
     * verdict — the TranscodingDetector's DSD short-circuit means a spoofed
     * `Content-Type: audio/dsf` header never reaches Unverifiable, so DSD
     * advertisement is the resolver's second, verdict-independent trigger for the
     * decode witness. **Step 6-ter:** [advertisedBitDepth]/
     * [advertisedSamplingRate] (catalog claims — OpenSubsonic Child fields, or the DLNA
     * `<res>` element's `@bitsPerSample`/`@sampleFrequency` attributes; null when unattested) add a
     * THIRD, independent contradiction trigger — numeric decoder-truth comparison,
     * unconditional on the MIME/codec verdict — see that step's own inline comment.
     *
     * @param advertisedBitDepth Catalog-claimed source bit depth, or null.
     * @param advertisedSamplingRate Catalog-claimed source sample rate (Hz), or null.
     *
     * **ServerId:** [sourceServerId] carries the canonical server UUID
     * ([DiscoveredDevice.uuid] / [NetworkLibrarySource.serverId]) from library-tap time via
     * [OneFilePlaybackRequest.sourceServerId]. Since the opt-in repeal it is not consulted
     * on this path; it remains on the signature as the server-identity seam shared with the
     * download path.
     *
     * **Teardown on exception:** if [HttpPcmStreamSource.open] throws after [NetworkInputStream]
     * is already open, [NetworkInputStream.close] is called to cancel the OkHttp call and a
     * [ProbeFailureReason.NetworkCodecError] is thrown — distinguishing "stream opened, decode
     * failed" from [ProbeFailureReason.NetworkError] ("couldn't reach server"). Bounded
     * one-open-cycle leak.
     *
     * @throws Exception on any stream open, auth, transcoding-rejection, or decoder failure.
     */
    override fun openNetworkPipeline(
        uriString: String,
        advertisedMimeType: String?,
        displayName: String,
        sourceServerId: String?,
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard?,
        advertisedBitDepth: Int?,
        advertisedSamplingRate: Int?,
    ): NetworkPipelineBundle {
        // Step 1: acquire network module early — needed for both registry and publisher.
        // Safe-cast: misconfigured Application produces a typed LocalCodecError failure
        // rather than an uncategorised ClassCastException.
        val networkModule = (context.applicationContext as? VoxMachinaApplication)?.networkModule
        // Acquire publisher for diagnostic event emission. Null when networkModule
        // is absent (misconfigured Application) — all downstream emission sites are null-safe.
        val publisher = networkModule?.streamDiagnosticsPublisher

        // Resolver-level cold-start
        // rehydration. A widget/notification ACTION_PLAY queue-resume can reach
        // this call before any browse session or Service-scoped scrobble wiring
        // has ever run in this process; ensureWired is the single idempotent
        // guarantee the CredentialProviderRegistry is warm before the resolve-
        // by-serverId lookup below. runBlocking mirrors the house idiom already
        // used to bridge a suspend call into this synchronous decoder-thread
        // resolver (PlaybackService.onCreate's persistedRgSink read); the fast
        // path inside ensureWired (a couple of @Volatile boolean reads once the
        // sweep has already run) makes every call after the first cheap. Only
        // for network-lane requests (sourceServerId != null) — a purely local
        // playback path never reaches this function at all.
        //
        // Best-effort, never fatal to stream-open: runCatching swallows any
        // failure (keystore/DB hiccup) the SAME way PlaybackService.onCreate's
        // own ensureWired call degrades on error. The two call SHAPES differ,
        // though — this one wraps runBlocking and therefore DOES block the
        // calling decoder thread for the duration of the (fast-path-after-
        // first-call) sweep, unlike PlaybackService's fire-and-forget launch
        // on serviceScope, which never blocks its caller at all. A failure
        // here just leaves CredentialProviderRegistry cold — the SAME
        // existing status quo NetworkInputStream.open already handles safely
        // via its own resolve-by-serverId-miss posture.
        if (sourceServerId != null) {
            runCatching {
                kotlinx.coroutines.runBlocking {
                    com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade.ensureWired(context)
                }
            }
        }

        val rangeWitnessSink = buildJellyfinRangeWitnessSink(sourceServerId, networkModule?.appScope)

        // Step 2: open HTTP stream — inject publisher so NetworkInputStream.seek() can emit
        // SeekRangeRequest and SeekUnsupported events.
        val outcome = NetworkInputStream.open(
            url = uriString,
            client = VoxNetworkModule.streamingClient,
            publisher = publisher,
            openGuard = openGuard,
            // Registry resolution by serverId (a miss behaves
            // identically to no serverId at all — DLNA byte-identical
            // with zero servers enrolled).
            serverId = sourceServerId,
            rangeWitnessSink = rangeWitnessSink,
            // Threads this call's own
            // advertisedMimeType into the funnel's FidelityWitness Leg 2
            // (header-MIME comparison). Redundant-but-harmless with Step 3/5
            // below: the funnel adds coverage and does not subtract this
            // site's own existing check.
            advertisedMimeType = advertisedMimeType,
        )

        // See witnessSubsonicDownloadCapability's
        // own KDoc. No-ops for every non-Subsonic-lane / non-downloads-
        // disabled-typed outcome.
        witnessSubsonicDownloadCapability(context, sourceServerId, uriString, outcome)

        val networkInputStream: NetworkInputStream = when (outcome) {
            is StreamOpenOutcome.Success -> outcome.stream
            is StreamOpenOutcome.AuthRequired ->
                throw NetworkPipelineOpenException(ProbeFailureReason.NetworkAuthRequired(outcome.realm))
            is StreamOpenOutcome.Failed ->
                throw NetworkPipelineOpenException(ProbeFailureReason.NetworkOpenFailed(outcome.httpCode, outcome.reason))
            is StreamOpenOutcome.NetworkError ->
                // probeFailureReasonForNetworkError distinguishes
                // an auth-rejection cause from a genuine transport failure —
                // see its own KDoc.
                throw NetworkPipelineOpenException(probeFailureReasonForNetworkError(outcome.cause))
            is StreamOpenOutcome.AuthRejected ->
                // A credential was presented and
                // refused — never folds into NetworkError's "connection lost"
                // territory. See probeFailureReasonForAuthRejected's own KDoc.
                throw NetworkPipelineOpenException(probeFailureReasonForAuthRejected(outcome))
            is StreamOpenOutcome.TranscodingRefused ->
                throw NetworkPipelineOpenException(
                    ProbeFailureReason.TranscodingRejected(advertised = outcome.advertised, observed = outcome.observed)
                )
        }

        // Step 3: transcoding detection before opening decoder (fast path to rejection).
        // This Step 3/3-bis/4/5 sequence is
        // now functionally shadowed for THIS call site — NetworkInputStream.open above
        // already applied the identical header-MIME-vs-octet-stream-carve check via
        // FidelityWitness.headerMimeRefusal and would have thrown TranscodingRejected
        // before this line is ever reached for a Transcoded verdict. Left in place
        // (the funnel adds coverage; it does not subtract the resolver's existing check) — this remains the mechanism that reaches
        // Steps 6-bis/6-ter's decode-truth witness below, which the funnel does not
        // (and structurally cannot) perform.
        val observedContentType = networkInputStream.observedContentType
        val rawVerdict = TranscodingDetector.compare(advertisedMimeType, observedContentType)

        // Step 3-bis: carve the octet-stream cohort out of the Transcoded verdict.
        // Same fork predicate as NetworkDownloadStream.open's routing-site fork
        // (detector semantics untouched), DIFFERENT disposition,
        // deliberately: the download path still REFUSES this cohort (MimeUnverifiable:
        // an unverifiable file must never be written to the library); this path
        // PROCEEDS (ephemeral stream, decoder witnesses the actual bytes). Rationale:
        // an observed 'application/octet-stream' means the server ERASED the MIME
        // evidence rather than declaring a different format. The genuinely-
        // transcoding-behind-erased-header cohort is caught downstream at
        // Step 6-bis (post-decode codec-identity check). Any non-octet-stream mismatch keeps the
        // absolute refusal here.
        val verdict = if (
            rawVerdict is TranscodingVerdict.Transcoded &&
            DownloadFailureReason.isOctetStream(rawVerdict.observed)
        ) TranscodingVerdict.Unverifiable else rawVerdict

        // Step 4: emit transcoding diagnostic event BEFORE the refusal check.
        // No emission on Clean (silence = clean signal, diag.P4). Null-safe: publisher
        // absent in misconfigured-Application path — stream is still closed cleanly below.
        when (verdict) {
            is TranscodingVerdict.Transcoded ->
                publisher?.tryEmit(
                    StreamDiagnosticEvent.TranscodingDetected(
                        advertised = verdict.advertised,
                        observed = verdict.observed,
                    )
                )
            is TranscodingVerdict.Unverifiable ->
                publisher?.tryEmit(
                    StreamDiagnosticEvent.TranscodingUnverifiable(advertised = advertisedMimeType)
                )
            TranscodingVerdict.Clean -> { /* silence = clean signal; no event */ }
        }

        // Step 5: transcoding refusal — ABSOLUTE. Transcoded network streams are refused
        // exactly as transcoded downloads are; there is no per-server Wide-tier opt-in
        // and no consulted state can admit a transcoded stream.
        // Unverifiable (either MIME side absent, or the evidence erased to octet-stream
        // per Step 3-bis) proceeds — absence of evidence is not evidence of transcoding,
        // matching NetworkDownloadStream.open's verdict routing; the Step 4 diagnostic
        // event has already witnessed it.
        if (verdict is TranscodingVerdict.Transcoded) {
            networkInputStream.close()
            throw NetworkPipelineOpenException(
                ProbeFailureReason.TranscodingRejected(
                    advertised = verdict.advertised,
                    observed = verdict.observed,
                )
            )
        }

        // Step 6: decoder-consistency routing.
        // networkModule may be null from Step 1 if Application is misconfigured.
        if (networkModule == null) {
            networkInputStream.close()
            throw NetworkPipelineOpenException(
                ProbeFailureReason.LocalCodecError("Application context not configured for network streaming")
            )
        }
        val registry: StreamHandleRegistry = networkModule.streamHandleRegistry

        // Seekability pre-gate (chunked / no-Content-Length
        // servers): route to the native libFLAC stream decoder iff the wire declares
        // FLAC (advertised MIME preferred; observed Content-Type when the catalog
        // carried none — the same fallback order the local-file MIME ladder already
        // applies), the native library is loaded, AND the server declared a
        // Content-Length. libFLAC's seek_absolute hard-requires LENGTH_STATUS_OK — a
        // chunked/no-Content-Length FLAC endpoint would leave every in-track seek
        // silently refusing under libFLAC, so that cohort is routed to ffmpeg's own
        // unknown-size seek handling PRE-EMPTIVELY, before any libFLAC init consumes
        // bytes off the socket.
        // The HttpFlacStreamSource/HttpPcmStreamSource
        // construction sites below (float lane) are NOT covered by
        // `HttpIntegerStreamRoutingSourceGrepTest` — that pin censuses ONLY the
        // integer-lane funnel (`NetworkIntegerStreamRouting`). The pin is
        // inapplicable to this float-lane shape:
        // each concrete class has exactly one construction site, both inside this
        // single function, not an N-of-M door pattern a census pin would meaningfully
        // guard. Do not assume the integer-lane pin's coverage extends here.
        val routingMimeType = advertisedMimeType ?: observedContentType
        val routeToFlac = shouldRouteNetworkStreamToFlac(
            routingMimeType = routingMimeType,
            flacNativeAvailable = FlacNativeBridge.isAvailable(),
            contentLength = networkInputStream.contentLength,
        )

        var flacSource: HttpFlacStreamSource? = null
        var pcmSource: HttpPcmStreamSource? = null

        if (routeToFlac) {
            val candidateFlac = HttpFlacStreamSource(networkInputStream, registry)
            try {
                candidateFlac.open()
                flacSource = candidateFlac
            } catch (e: Exception) {
                // The libFLAC-first, ffmpeg-fallback reopen. The failed libFLAC init already consumed
                // STREAMINFO off the socket, so the SAME stream cannot be handed to
                // ffmpeg — close it, re-open a FRESH NetworkInputStream with the SAME
                // in-scope params (url/client/publisher/openGuard/serverId/
                // rangeWitnessSink/advertisedMimeType — all live locals, no cross-
                // method re-thread), and fall into the
                // ffmpeg path below. Exactly-once: this catch block never re-enters —
                // an ffmpeg-side open failure on the fresh stream throws
                // NetworkCodecError (never an infinite ladder).
                // libFLAC when it can; ffmpeg (bit-identical) when it must;
                // never a lost track that plays today.
                Log.w(
                    "AndroidPlaybackSourceResolver",
                    "libFLAC network open failed, falling back to ffmpeg: ${e.message}"
                )
                candidateFlac.close()

                val reopenOutcome = NetworkInputStream.open(
                    url = uriString,
                    client = VoxNetworkModule.streamingClient,
                    publisher = publisher,
                    openGuard = openGuard,
                    serverId = sourceServerId,
                    rangeWitnessSink = rangeWitnessSink,
                    advertisedMimeType = advertisedMimeType,
                )
                // Witness-refire seam: REPEAT, not suppress. witnessSubsonicDownloadCapability's
                // dossier write is keyed on (serverId, endpointClass), but the write
                // itself is NOT idempotent in mechanism — ServerEndpointDossierDao.
                // recordWitness's UPDATE arm accumulates `witnessCount = witnessCount
                // + 1` on every call, so a second witness on the fallback's fresh open
                // genuinely bumps that counter. It is benign anyway: witnessCount is a
                // write-only accumulator with no production reader — nothing in the
                // Engine branches, ranks, or displays on its value — so the re-fire is
                // idempotent in EFFECT on downstream behavior even though the write
                // itself is not. There is no per-request side effect here that would
                // double-count on this rare path, and suppressing it would require NEW
                // state (an "already witnessed this open cycle" latch) to prevent a
                // no-op — more machinery than the benign re-fire it would guard
                // against. Contrast: the Step 3-5
                // transcoding gate is deliberately NOT re-run on the fresh stream —
                // that verdict is carried forward (see below), because re-emitting it
                // WOULD double-count a diagnostic event for a single logical refusal
                // decision, which witnessSubsonicDownloadCapability's idempotent DB
                // write does not risk.
                witnessSubsonicDownloadCapability(context, sourceServerId, uriString, reopenOutcome)
                val reopenedStream: NetworkInputStream = when (reopenOutcome) {
                    is StreamOpenOutcome.Success -> reopenOutcome.stream
                    is StreamOpenOutcome.AuthRequired ->
                        throw NetworkPipelineOpenException(ProbeFailureReason.NetworkAuthRequired(reopenOutcome.realm))
                    is StreamOpenOutcome.Failed ->
                        throw NetworkPipelineOpenException(
                            ProbeFailureReason.NetworkOpenFailed(reopenOutcome.httpCode, reopenOutcome.reason)
                        )
                    is StreamOpenOutcome.NetworkError ->
                        // See the identical conversion above.
                        throw NetworkPipelineOpenException(probeFailureReasonForNetworkError(reopenOutcome.cause))
                    is StreamOpenOutcome.AuthRejected ->
                        // See the identical conversion above.
                        throw NetworkPipelineOpenException(probeFailureReasonForAuthRejected(reopenOutcome))
                    is StreamOpenOutcome.TranscodingRefused ->
                        throw NetworkPipelineOpenException(
                            ProbeFailureReason.TranscodingRejected(
                                advertised = reopenOutcome.advertised,
                                observed = reopenOutcome.observed,
                            )
                        )
                }

                val candidatePcm = HttpPcmStreamSource(reopenedStream, registry)
                // NetworkOpenGuard "Post-open closeable extension": the native open
                // of an Ogg stream may read past the open (the peek, the tail check, the walk of a
                // chained file, its light opens), so the stream is
                // registered with the SAME openGuard that covered its open() for the length of the
                // native open: a supersede closes it, and the blocked reads end promptly.
                openGuard?.registerCloseable(reopenedStream)
                try {
                    candidatePcm.open()
                } catch (e2: Exception) {
                    // Same bounded one-open-cycle discipline as the non-fallback arm
                    // below — applied to the reopened stream.
                    reopenedStream.close()
                    throw NetworkPipelineOpenException(
                        ProbeFailureReason.NetworkCodecError(e2.message ?: "unknown codec error")
                    )
                } finally {
                    openGuard?.unregisterCloseable(reopenedStream)
                }
                pcmSource = candidatePcm
            }
        } else {
            val candidatePcm = HttpPcmStreamSource(networkInputStream, registry)
            // NetworkOpenGuard "Post-open closeable extension": the native open
            // of an Ogg stream may read past the open (the peek, the tail check, the walk of a
            // chained file, its light opens), so the stream is
            // registered with the SAME openGuard that covered its open() for the length of the
            // native open: a supersede closes it, and the blocked reads end promptly.
            openGuard?.registerCloseable(networkInputStream)
            try {
                candidatePcm.open()
            } catch (e: Exception) {
                // Bounded one-open-cycle — close the stream, rethrow with
                // NetworkCodecError so the caller sees "stream opened, decode failed"
                // rather than the catch-all NetworkError ("couldn't reach server").
                networkInputStream.close()
                throw NetworkPipelineOpenException(
                    ProbeFailureReason.NetworkCodecError(e.message ?: "unknown codec error")
                )
            } finally {
                openGuard?.unregisterCloseable(networkInputStream)
            }
            pcmSource = candidatePcm
        }

        // Steps 6-bis/6-ter/7/9 run identically for either decoder arm — factored into
        // assembleNetworkDecodeTruth (primitive-parameter helper, no
        // shared source-layer interface). A server can resample/transcode FLAC exactly
        // as it can any other format, so both arms run the SAME decode-truth witness.
        val decodeTruth = if (flacSource != null) {
            assembleNetworkDecodeTruth(
                codecName = flacSource.codecName,
                decodedBitDepth = flacSource.sourceBitDepth,
                decodedSampleRateHz = flacSource.sampleRateHz,
                channelCount = flacSource.channelCount,
                rangeUnsupported = flacSource.rangeUnsupported,
                advertisedMimeType = advertisedMimeType,
                advertisedBitDepth = advertisedBitDepth,
                advertisedSamplingRate = advertisedSamplingRate,
                observedContentType = observedContentType,
                verdict = verdict,
                displayName = displayName,
                publisher = publisher,
                closeOnRefusal = { flacSource.close() },
            )
        } else {
            val pcm = checkNotNull(pcmSource) {
                "Exactly one of flacSource/pcmSource must be set after Step 6"
            }
            assembleNetworkDecodeTruth(
                codecName = pcm.codecName,
                decodedBitDepth = pcm.sourceBitDepth,
                decodedSampleRateHz = pcm.sampleRateHz,
                channelCount = pcm.channelCount,
                rangeUnsupported = pcm.rangeUnsupported,
                advertisedMimeType = advertisedMimeType,
                advertisedBitDepth = advertisedBitDepth,
                advertisedSamplingRate = advertisedSamplingRate,
                observedContentType = observedContentType,
                verdict = verdict,
                displayName = displayName,
                publisher = publisher,
                closeOnRefusal = { pcm.close() },
            )
        }

        // Step 8: wrap in BufferedSourcePipeline — source ownership transfers here.
        // Whichever arm ran, exactly one of flacSource/pcmSource is non-null here
        // (assembleNetworkDecodeTruth threw above on any refusal, so both arms of
        // this expression are only reached on a clean decode-truth pass).
        val pipeline = BufferedSourcePipeline.wrap(
            upstream = flacSource ?: pcmSource!!,
            format = decodeTruth.format,
            threadName = if (flacSource != null) "flac-http-producer" else "http-producer",
        )

        return NetworkPipelineBundle(
            sourceFormat = decodeTruth.format,
            pipeline = pipeline,
            descriptor = decodeTruth.descriptor,
        )
    }

    /**
     * Result of [assembleNetworkDecodeTruth] — the [SourceFormat] + [NetworkStreamDescriptor]
     * pair Steps 7/9 assemble from decode truth, once Steps 6-bis/6-ter have cleared.
     */
    private data class NetworkDecodeTruth(
        val format: SourceFormat,
        val descriptor: NetworkStreamDescriptor,
    )

    /**
     * Steps 6-bis → 9 of [openNetworkPipeline], factored into a primitive-parameter
     * helper so [HttpFlacStreamSource] and [HttpPcmStreamSource] share ONE decode-truth/
     * numeric-witness/format-assembly path without a shared source-layer interface.
     *
     * Deliberately NOT abstracted: mirror the local-file `when(choice)`
     * idiom (per-branch concrete cast, each arm builds its own metadata from its own
     * getters) at the CALL sites in [openNetworkPipeline] above, and factor only the
     * shared STEPS here as primitive parameters — never widen [HttpFlacStreamSource]/
     * [HttpPcmStreamSource] into a common supertype (the house has twice preferred
     * duplication over a source-layer interface: [com.voxmachinaaudio.player.audio.source.network.HttpIntegerStreamSource]
     * vs [HttpPcmStreamSource] share none either).
     *
     * A server can resample/transcode FLAC exactly as it can any other format — the
     * decode-truth witness below is NOT ffmpeg-specific, so both decoder arms must run
     * it identically.
     *
     * @param closeOnRefusal Closes the caller's own concrete source on a refusal path —
     *   a lambda rather than a shared `close(): Unit` contract, keeping this helper
     *   interface-free by design.
     * @throws NetworkPipelineOpenException on any Step 6-bis, Step 6-bis-D, or Step 6-ter refusal.
     */
    private fun assembleNetworkDecodeTruth(
        codecName: String,
        decodedBitDepth: Int,
        decodedSampleRateHz: Int,
        channelCount: Int,
        rangeUnsupported: Boolean,
        advertisedMimeType: String?,
        advertisedBitDepth: Int?,
        advertisedSamplingRate: Int?,
        observedContentType: String?,
        verdict: TranscodingVerdict,
        displayName: String,
        publisher: StreamDiagnosticsPublisher?,
        closeOnRefusal: () -> Unit,
    ): NetworkDecodeTruth {
        // Step 6-bis: post-decode codec-identity check. When header evidence was absent or erased
        // (Unverifiable with a known advertised MIME), the decoder's probe is the
        // final witness: a decoded codec that contradicts the advertised MIME's
        // family is a conversion IN FACT. Unknown advertised families skip the check
        // (no confident expectation → no manufactured refusal).
        //
        // "Never trust the server's account of the bytes": DSD advertisement is ALSO byte-arbitered
        // here regardless of verdict, closing the DSD short-circuit blind spot
        // ([TranscodingDetector.compare] routes ANY DSD-MIME pair straight to Clean).
        //
        // [codecName] here is the caller's own decode-truth string — for the FLAC arm
        // this is HARDCODED "flac" ([HttpFlacStreamSource.codecName]'s own KDoc "Codec-
        // name normalization"), matching ffmpeg's identical lowercase convention, so
        // this comparator behaves IDENTICALLY regardless of which decoder produced the
        // bytes — the whole point of routing both arms through this one function.
        val advertisedIsDsdFamily = advertisedMimeType != null &&
            TranscodingDetector.isDsdFamily(advertisedMimeType)
        if (advertisedMimeType != null &&
            (verdict is TranscodingVerdict.Unverifiable || advertisedIsDsdFamily) &&
            TranscodingDetector.decodedCodecContradictsAdvertised(advertisedMimeType, codecName)
        ) {
            publisher?.tryEmit(
                StreamDiagnosticEvent.TranscodingDetected(
                    advertised = advertisedMimeType,
                    observed = codecName,
                )
            )
            closeOnRefusal()
            throw NetworkPipelineOpenException(
                ProbeFailureReason.TranscodingRejected(
                    advertised = advertisedMimeType,
                    observed = codecName,
                )
            )
        }

        // Step 6-bis-D (Charter XI.1): the decoded-codec-keyed refusal. If the DECODER says DSD, the Engine
        // refuses - regardless of what, if anything, was advertised and regardless of the
        // transcode verdict. This arm sits deliberately OUTSIDE Step 6-bis's
        // `advertisedMimeType != null` conjunct: a stream whose header the in-house probe
        // could not recognise (a capture too short for the header, a post-magic read failure)
        // reaches FFmpeg with no advertisement at all, and FFmpeg's DSD decoders emit float
        // PCM - a conversion in fact. DST-compressed DFF decodes under `dst`, covered by the
        // same predicate. WavPack-DSD decodes under `wavpack` and is NOT caught here (a
        // declared limit - it rests on the header sniff). The reason type is
        // UnsupportedContainerVariant, not TranscodingRejected: the latter asserts "this
        // server is converting the stream", which is unwitnessed here - the server sent DSD
        // and FFmpeg would be the converter.
        if (DsdCodecNames.isDsdCodec(codecName)) {
            publisher?.tryEmit(
                StreamDiagnosticEvent.TranscodingDetected(
                    advertised = advertisedMimeType ?: "no declared format",
                    observed = codecName,
                )
            )
            closeOnRefusal()
            throw NetworkPipelineOpenException(
                ProbeFailureReason.UnsupportedContainerVariant(DSD_DECODED_REFUSED_COPY)
            )
        }

        // Step 6-ter: advertised bit-depth/sample-rate contradiction check. A SECOND, independent contradiction trigger alongside
        // Step 6-bis's codec-identity check — compares catalog-directory claims
        // against decoder truth regardless of the MIME/codec verdict. ONLY
        // an additional refusal trigger, NEVER an independent claim of purity
        // Corroboration-gated: refusal requires
        // BOTH dimensions to confidently mismatch; a lone mismatch admits but is
        // inscribed via advertisedFormatLoneMismatch below.
        if (TranscodingDetector.advertisedFormatContradictsDecoded(
                advertisedBitDepth = advertisedBitDepth,
                advertisedSamplingRate = advertisedSamplingRate,
                decodedBitDepth = decodedBitDepth,
                decodedSampleRateHz = decodedSampleRateHz,
            )
        ) {
            val advertisedDescription = "${advertisedBitDepth ?: "?"}-bit/${advertisedSamplingRate ?: "?"}Hz"
            val decodedDescription = "$decodedBitDepth-bit/${decodedSampleRateHz}Hz"
            publisher?.tryEmit(
                StreamDiagnosticEvent.TranscodingDetected(
                    advertised = advertisedDescription,
                    observed = decodedDescription,
                )
            )
            closeOnRefusal()
            throw NetworkPipelineOpenException(
                ProbeFailureReason.TranscodingRejected(
                    advertised = advertisedDescription,
                    observed = decodedDescription,
                    // Symmetric witness: the NUMERIC leg proves a catalog/delivery mismatch,
                    // not a conversion — a stale catalog entry yields the identical
                    // evidence. Only this construction site sets the flag: the
                    // codec/MIME legs above keep conversion framing.
                    catalogMismatch = true,
                )
            )
        }
        // Corroboration-weighted witness: a LONE single-dimension numeric contradiction is
        // ADMITTED — refusal above requires both dimensions — but never
        // swallowed: inscribe it on the diagnostic channel so the
        // admitted-with-contradiction cohort stays measurable.
        TranscodingDetector.advertisedFormatLoneMismatch(
            advertisedBitDepth = advertisedBitDepth,
            advertisedSamplingRate = advertisedSamplingRate,
            decodedBitDepth = decodedBitDepth,
            decodedSampleRateHz = decodedSampleRateHz,
        )?.let { lone ->
            publisher?.tryEmit(StreamDiagnosticEvent.NumericAttestationContradiction(lone))
        }

        // Step 7: assemble SourceFormat from decoder metadata.
        val format = SourceFormat(
            sampleRateHz = decodedSampleRateHz,
            channelCount = channelCount,
            sourceBitDepth = decodedBitDepth,
            description = displayName,
        )

        // Step 9: assemble descriptor (rangeUnsupported captured at open; may be false
        // until first seek — that's correct, seeks happen during playback).
        val descriptor = NetworkStreamDescriptor(
            observedContentType = observedContentType,
            rangeUnsupported = rangeUnsupported,
            transcodingVerdict = verdict,
        )

        return NetworkDecodeTruth(format, descriptor)
    }

    /**
     * Dossier `recordWitness` wiring.
     * Non-null ONLY for a live Jellyfin-lane stream — every other case
     * ([sourceServerId] `null`, a registry miss, an unenrolled/Subsonic-lane
     * `serverId`, or a `null` [appScope] — the caller's own
     * `networkModule?.appScope`, `null` when Application is misconfigured)
     * returns `null`, byte-identical to every lane/lifecycle stage before
     * the witness wiring.
     *
     * **Lane resolution adds NO new blocking read to the open path.**
     * [CredentialProviderRegistry.lookup] is the SAME fresh-per-call lookup
     * [NetworkInputStream.open] itself performs a moment later via its own
     * `resolveCredentialProvider` — this function merely inspects the
     * ALREADY-RESOLVED provider's concrete type rather than reading
     * [com.voxmachinaaudio.player.data.db.ServerEnrollmentDao]'s `lane`
     * column fresh. [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance]
     * is a cheap synchronous handle acquisition (Room instance/dao proxy, not
     * a query) — mirrors every other call site in this codebase that reaches
     * a dao off a `Context` (e.g. `ServerEnrollmentFacade`'s own dao
     * accessors).
     *
     * Takes [appScope] directly, rather than the whole
     * [com.voxmachinaaudio.player.network.lifecycle.NetworkApplicationModule],
     * so this function is unit-testable with a bare [CoroutineScope] fixture
     * instead of that module's own heavier construction (WifiManager,
     * discovery, coordinator) — see
     * `AndroidPlaybackSourceResolverRangeWitnessSinkTest`'s reflection pin,
     * mirroring `ServerEnrollmentFacadeJellyfinTest`'s own
     * reflection-into-private-method idiom for an Android-framework-heavy
     * class this project does not otherwise exercise end-to-end in a JVM
     * unit test (this class's own KDoc precedent: Step 6 requires the native
     * FFmpeg decoder, which the JVM test runner cannot load).
     *
     * See `NetworkInputStreamRangeWitnessSourceGrepTest` for the sibling
     * source-structural pin confirming this is the ONE production call site
     * that wires a non-default [NetworkInputStream.RangeWitnessSink].
     */
    private fun buildJellyfinRangeWitnessSink(
        sourceServerId: String?,
        appScope: kotlinx.coroutines.CoroutineScope?,
    ): NetworkInputStream.RangeWitnessSink? {
        if (sourceServerId == null || appScope == null) return null
        if (CredentialProviderRegistry.lookup(sourceServerId) !is JellyfinCredentialProvider) return null
        val dossierDao = AppDatabase.getInstance(context).serverEndpointDossierDao()
        return dossierRangeWitnessSink(
            dao = dossierDao,
            scope = appScope,
            serverId = sourceServerId,
            lane = ServerLane.JELLYFIN,
            endpointClass = JellyfinLibrarySource.ENDPOINT_CLASS_STREAM,
            // The dossier's own persisted auth row is
            // the negotiated-version authority for this serverId
            // (JellyfinAuthNegotiator's onNegotiated binding writes it at
            // every enroll/edit) — read it FRESH on every witness, per
            // dossierRangeWitnessSink's own "Re-attestation" contract, so a
            // server upgraded between witnesses re-attests automatically.
            // A missing auth row (never negotiated on this install — should
            // be unreachable for a registry-resolved Jellyfin serverId, but
            // never a crash) yields null, the sink's own lawful
            // "no version signal" case. This runs inside the sink's
            // scope-launched write coroutine, never on the stream thread.
            serverVersionOrBuild = {
                dossierDao.byKey(sourceServerId, JellyfinAuthNegotiator.ENDPOINT_CLASS_AUTH)
                    ?.serverVersionOrBuild
            },
        )
    }


    /**
     * Extract source bit depth from [MediaFormat] on a best-effort basis.
     *
     * Android's [MediaExtractor] exposes bit depth inconsistently:
     * - FLAC/WAV containers may carry "bits-per-sample"
     * - [MediaFormat.KEY_PCM_ENCODING] is rarely available at extractor level
     * - Compressed lossy formats have no meaningful source PCM bit depth
     *
     * Returns best-known provenance, or 16 as conservative default.
     */
    private fun extractBitDepth(format: MediaFormat): Int {
        if (format.containsKey("bits-per-sample")) {
            val depth = format.getInteger("bits-per-sample")
            if (depth in listOf(16, 24, 32)) return depth
        }
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            return when (format.getInteger(MediaFormat.KEY_PCM_ENCODING)) {
                AudioFormat.ENCODING_PCM_16BIT -> 16
                AudioFormat.ENCODING_PCM_32BIT -> 32
                AudioFormat.ENCODING_PCM_FLOAT -> 32
                else -> 16
            }
        }
        return 16
    }

    companion object {
        // Lane-neutral: shown when a track the Engine could not recognise as DSD before
        // decoding turns out, at decode, to BE DSD - the leading sentence says so in the
        // listener's order: it proved to be DSD only once a decoder opened it. Teaching
        // register, plain, no internal nouns. The collapsed error card shows the FIRST
        // sentence; the expanded card shows the whole.
        // It names no server conversion, because none is witnessed - the Engine, not the
        // server, is what declines to let a decoder convert the track.
        internal const val DSD_DECODED_REFUSED_COPY =
            "This track proved to be DSD only once a decoder opened it, so it was not " +
                "played. The Engine will not hand DSD to a decoder that would convert it to PCM."
    }
}

/**
 * The seekability pre-gate predicate (chunked / no-Content-Length servers) — extracted to a package-level pure function so
 * it is directly unit-testable without native availability, a `Context`, or reflection.
 * [AndroidPlaybackSourceResolver.openNetworkPipeline] itself is not exercisable end-to-end
 * in a JVM unit test (Step 6 requires either native bridge to be loaded — see
 * [AndroidPlaybackSourceResolverRangeWitnessSinkTest]'s own KDoc for the identical
 * constraint on the earlier shape) — [flacNativeAvailable] is injected here specifically
 * so the ROUTING LOGIC can be pinned in isolation from that constraint.
 *
 * **Verify-point note:** this deliberately consults
 * [DecoderSelectionPolicy.isFlacMime] rather than [DecoderSelectionPolicy.select] —
 * `select` bundles its OWN internal, non-injectable
 * [com.voxmachinaaudio.player.audio.decode.FlacNativeBridge.isAvailable] consult
 * into its return value, which would make the [flacNativeAvailable] parameter here
 * dead for the true-branch (JVM tests always observe the real bridge as unavailable,
 * so `select(...) == SOFTWARE_FLAC` could never be true in-process regardless of what
 * is passed here). Splitting the MIME-classification half from the availability half
 * is what makes this predicate genuinely testable.
 *
 * Route to the native libFLAC stream decoder iff **all** hold:
 * - [routingMimeType] is a FLAC MIME per [DecoderSelectionPolicy.isFlacMime].
 * - [flacNativeAvailable] — the native libFLAC library is loaded.
 * - [contentLength] is a known, positive value ([NetworkInputStream.contentLength]'s
 *   `-1L` sentinel for chunked/no-`Content-Length` responses excludes that cohort
 *   PRE-EMPTIVELY: libFLAC's `seek_absolute` hard-requires `LENGTH_STATUS_OK`, so an
 *   endpoint that cannot declare a length would leave every in-track libFLAC seek
 *   silently refusing — routed to ffmpeg's own unknown-size seek handling instead).
 *
 * A null [routingMimeType] (neither the catalog's advertised MIME nor the observed
 * `Content-Type` header was available) never routes to libFLAC — absence of evidence
 * is not evidence of FLAC, matching the house's [TranscodingDetector] doctrine.
 */
internal fun shouldRouteNetworkStreamToFlac(
    routingMimeType: String?,
    flacNativeAvailable: Boolean,
    contentLength: Long,
): Boolean {
    if (routingMimeType == null) return false
    if (!DecoderSelectionPolicy.isFlacMime(routingMimeType)) return false
    return flacNativeAvailable && contentLength > 0
}
