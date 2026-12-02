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

import com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy
import com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource
import com.voxmachinaaudio.player.audio.decode.FlacPcmSource
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadataFactory
import com.voxmachinaaudio.player.audio.dsd.DsdCodecNames
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.source.network.HttpFlacStreamSource
import com.voxmachinaaudio.player.audio.source.network.HttpPcmStreamSource
import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionPolicy
import com.voxmachinaaudio.player.engine.policy.SourceAdmissionResult
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement
import com.voxmachinaaudio.player.network.util.FidelityWitness

/**
 * Source-preparation layer for the one-file playback workflow.
 *
 * Sits alongside (not above) the [com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator].
 * The orchestrator prepares source material and evaluates readiness.
 * It does not tell the coordinator when to start — the coordinator
 * decides that via `isStartLawful` and `StartRequested`.
 *
 * Takes a [PlaybackSourceResolver] for all Android-dependent operations
 * (format probing, duration extraction, pipeline construction). The
 * orchestrator itself is pure Kotlin — no Android framework types.
 */
class OneFilePlaybackOrchestrator(private val resolver: PlaybackSourceResolver) {


    /**
     * Single representation for a prepared playback pipeline.
     * Replaces the previous dual nullable fields (pipeline + flacSource).
     * Each subtype owns its resources and exposes a single [close] disposal path.
     */
    private sealed class PreparedPipeline {
        abstract fun close()

        class Flac(val pipeline: BufferedSourcePipeline.Pipeline) : PreparedPipeline() {
            override fun close() {
                // Stop the producer thread first — deterministic exit at next loop check.
                // Without this, the producer continues writing into a closed buffer and
                // exits indeterminately when writeInterleaved() returns Closed.
                pipeline.requestStop()
                pipeline.source.close()
            }
        }

        class Ffmpeg(val pipeline: BufferedSourcePipeline.Pipeline) : PreparedPipeline() {
            override fun close() {
                pipeline.requestStop()
                pipeline.source.close()
            }
        }
    }


    private var state: OneFilePlaybackState = OneFilePlaybackState.IDLE
    private var request: OneFilePlaybackRequest? = null
    private var probedFormat: SourceFormat? = null
    private var admissionResult: SourceAdmissionResult? = null
    private var transformSummary: String? = null
    private var fileDurationMs: Long? = null
    private var targetFrames: Long? = null
    private var preparedPipeline: PreparedPipeline? = null
    private var decoderChoice: DecoderSelectionPolicy.DecoderChoice? = null
    private var probedMimeType: String? = null
    private var sourceMetadata: SourceMetadata? = null
    private var terminalResult: OneFilePlaybackResult? = null
    private var lastError: String? = null

    /**
     * Stash for the [NetworkPipelineBundle] returned by [PlaybackSourceResolver.openNetworkPipeline].
     *
     * Lifecycle:
     * - Initialized `null`.
     * - Populated by [probe] on the HTTP path after [openNetworkPipeline] returns successfully.
     * - Consumed-and-nulled atomically by [buildPipeline] on the HTTP path.
     * - Closed (then nulled) by [clearProbeState] if called between [probe] and [buildPipeline]
     *   (e.g. prewarm abandonment). Order is close-THEN-null.
     * - [cleanupPipeline] does NOT touch this field (it operates on [preparedPipeline] only).
     *
     * Each [QueueEventBridge] session-build creates a fresh [OneFilePlaybackOrchestrator],
     * so cross-session leakage via this field is structurally impossible.
     *
     * `@Volatile` ensures cross-thread visibility of writes. Compound read-check-null patterns
     * on this field are safe only because the orchestrator's architectural contract is
     * single-caller per state-changing method — [buildPipeline] and [clearProbeState] are
     * never invoked concurrently on the same orchestrator instance. Per-instance lifetime is
     * a single session-build coroutine (see QueueEventBridge session-build flow).
     */
    @Volatile
    private var stashedNetworkBundle: NetworkPipelineBundle? = null

    /**
     * Retains the [NetworkStreamDescriptor] extracted from the stashed bundle at
     * [buildPipeline] time, making it independently reachable after the bundle is consumed.
     *
     * Lifecycle:
     * - Null until [buildPipeline] consumes the HTTP stash.
     * - Set in [buildPipeline] from `bundle.descriptor` before `stashedNetworkBundle` is nulled.
     * - Cleared to null in [clearProbeState] alongside other probe-phase fields.
     * - Always null for local-file sessions.
     *
     * Diagnostics read this via [preparedNetworkDescriptor] to populate the diagnostic surface
     * (observedContentType, rangeUnsupported, transcodingVerdict) without requiring a second
     * open or re-inspection of the bundle.
     *
     * `@Volatile` ensures cross-thread visibility of writes. Compound read-check-null patterns
     * on this field are safe only because the orchestrator's architectural contract is
     * single-caller per state-changing method — [buildPipeline] and [clearProbeState] are
     * never invoked concurrently on the same orchestrator instance. Per-instance lifetime is
     * a single session-build coroutine (see QueueEventBridge session-build flow).
     */
    @Volatile
    private var preparedNetworkDescriptor: NetworkStreamDescriptor? = null

    /**
     * Retains the [HttpPcmStreamSource] extracted from the stashed bundle at
     * [buildPipeline] time, making the live [HttpPcmStreamSource.rangeUnsupported] flag
     * reachable after the bundle is consumed.
     *
     * Lifecycle:
     * - Null until [buildPipeline] consumes the HTTP stash.
     * - Set in [buildPipeline] from `bundle.pipeline.upstream as HttpPcmStreamSource`
     *   BEFORE `stashedNetworkBundle` is nulled (write-ordering: descriptor
     *   and source are both written before the stash is nulled, preventing a concurrent
     *   [clearProbeState] from leaving either absent).
     * - Cleared to null in [clearProbeState] alongside [preparedNetworkDescriptor] —
     *   NOT in [cleanupPipeline] (which closes [preparedPipeline] only, matching the
     *   established descriptor pattern).
     * - Always null for local-file sessions.
     *
     * `@Volatile` ensures cross-thread visibility of writes. Compound read-check-null
     * patterns on this field are safe only because the orchestrator's architectural
     * contract is single-caller per state-changing method — [buildPipeline] and
     * [clearProbeState] are never invoked concurrently on the same orchestrator instance.
     *
     * [snapshot] re-captures `preparedNetworkSource?.rangeUnsupported` on each call,
     * producing `OneFilePlaybackSnapshot.networkRangeUnsupportedLive`. This live Boolean
     * reflects post-seek discovery of range non-support and feeds the "Range seeking" row
     * in Advanced Diagnostics (live field for diagnostics; frozen descriptor field
     * remains authoritative for migration eligibility).
     */
    @Volatile
    private var preparedNetworkSource: HttpPcmStreamSource? = null

    /**
     * Retains the [HttpFlacStreamSource] extracted from the stashed bundle at
     * [buildPipeline] time, when the HTTP session routed to the native libFLAC
     * stream decoder instead of ffmpeg.
     * The [HttpFlacStreamSource]/[HttpPcmStreamSource] split mirrors
     * [PreparedPipeline]'s own concrete-cast idiom — no shared source-layer
     * interface (deliberately not abstracted).
     *
     * Lifecycle mirrors [preparedNetworkSource] exactly: at most ONE of the two
     * fields is non-null after [buildPipeline] consumes an HTTP stash (never
     * both — [AndroidPlaybackSourceResolver.openNetworkPipeline] constructs
     * exactly one decoder per session); both are null for local-file sessions.
     * Cleared alongside [preparedNetworkSource] in [clearProbeState] — NOT in
     * [cleanupPipeline] (the source itself is closed via
     * `preparedPipeline.upstream.close()`; this is a read-only diagnostic
     * reference).
     *
     * [snapshot] re-captures `rangeUnsupported` from whichever of the two
     * fields is set, so [OneFilePlaybackSnapshot.networkRangeUnsupportedLive]
     * is decoder-agnostic.
     */
    @Volatile
    private var preparedNetworkFlacSource: HttpFlacStreamSource? = null


    /**
     * Select a source for playback.
     *
     * Stores the request and sets state to [OneFilePlaybackState.SOURCE_SELECTED].
     * Cleans up any prior pipeline. Does not start playback.
     */
    fun selectSource(request: OneFilePlaybackRequest) {
        cleanupPipeline()
        clearProbeState()
        this.request = request
        state = OneFilePlaybackState.SOURCE_SELECTED
        terminalResult = null
        lastError = null
    }

    /**
     * Probe the selected source's format and evaluate admission.
     *
     * Delegates to [PlaybackSourceResolver.probeFormat] for format truth
     * and evaluates admission via [SourceAdmissionPolicy.evaluate].
     * Duration is deferred to [buildPipeline] where decoder truth is available.
     *
     * @return [ProbeOutcome.Ready] if admitted or transformable,
     *   [ProbeOutcome.Rejected] if rejected, [ProbeOutcome.Failed] on error.
     */
    fun probe(
        targetSampleRateHz: Int,
        targetChannelCount: Int,
        /**
         * Supersession hook forwarded to [PlaybackSourceResolver.openNetworkPipeline]
         * for the blocking HTTP open. Null for local
         * sources and for lanes with no supersede site.
         */
        openGuard: com.voxmachinaaudio.player.network.stream.NetworkOpenGuard? = null,
        /**
         * The SESSION's current resampler filter mode, under which admission asks the memory ceiling. The default
         * (MATHEMATICAL) is for callers with no session; every engine door passes the live mode.
         */
        filterMode: com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode =
            com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode.MATHEMATICAL,
        /**
         * Wide only: admission learns the Wide mono wire - a 2ch source folds, a 3.0 / 5.1 source
         * downmixes then folds (see [SourceAdmissionPolicy.evaluate]). Every door passes `wideStereoConformApplies(policy)`.
         */
        foldToMonoAdmitted: Boolean = false,
    ): ProbeOutcome {
        val req = request ?: return ProbeOutcome.Failed(ProbeFailureReason.LocalCodecError("No source selected"))
        state = OneFilePlaybackState.PROBING

        // ---- HTTP/HTTPS scheme dispatch: one-shot resolver entry point ----
        // If the URI is an HTTP(S) URL, delegate entirely to openNetworkPipeline which
        // opens the stream, probes via FFmpeg, and returns a NetworkPipelineBundle.
        // The bundle is stashed here; buildPipeline() consumes it without re-opening.
        // The local-file two-step path below has decoded-DSD arms (typed catch in probe, defence in build).
        if (req.uriString.startsWith("http://") || req.uriString.startsWith("https://")) {
            // Pre-open typed refusal, consolidated onto the shared
            // FidelityWitness oracle. The server's OWN catalog response declared a
            // player-profile transcode is configured for this track
            // (OneFilePlaybackRequest.serverDeclaredTranscode, surfaced from
            // Advertised.SourceFile.transcodeDeclared by NetworkTrack.toPlaybackRequest).
            // This site DELEGATES the verdict to FidelityWitness.declaredTranscodeRefusal
            // — the SAME function NetworkInputStream.open's funnel consults for the other
            // six sites — rather than hand-rolling the refusal shape a second time (single
            // source of truth, never a double-refuse). Refused here, BEFORE
            // openNetworkPipeline is called — no HTTP request is issued for a
            // declared-transcode track (this early-return, not the oracle call itself,
            // is what preserves the zero-I/O property; the oracle performs no I/O and
            // would refuse identically if reached via the funnel instead).
            //
            // Scope: this covers the HONEST-declaration case only. A server that lies
            // about transcodeDeclared while transcoding anyway leaves this flag false;
            // openNetworkPipeline's post-open byte-witness machinery — now covering ALL
            // SEVEN NetworkInputStream.open sites via the funnel-level FidelityWitness
            // header-MIME leg, plus decode-truth witnesses at every render
            // site (the resolver's own Steps 3/5/6-bis/6-ter for THIS lane,
            // the parametric TranscodingDetector reuse at the two integer-bypass
            // sites, and HttpDsdByteSource's read-from-zero self-witness at the three
            // DSD render sites) — is untouched and remains the sole arbiter for that
            // case, per the charter §XI cl.1 rule, stated here as: "a
            // byte-witness mismatch is refused typed at open — never played under a
            // downgraded classification."
            FidelityWitness.declaredTranscodeRefusal(
                serverDeclaredTranscode = req.serverDeclaredTranscode,
                advertisedMimeType = req.mimeType,
            )?.let { refusal ->
                // `observed` is a noun phrase, not a sentence — it fills userVisibleCopy's
                // "...but is sending '$observed'." template slot. The fuller story — no bytes observed yet at this site,
                // only the server's own catalog declaration that a transcode is
                // configured, refused BEFORE any HTTP request is sent — lives in this
                // comment and in ProbeFailureReason.observed's own KDoc, not on glass.
                val reason = ProbeFailureReason.TranscodingRejected(
                    advertised = refusal.advertised,
                    observed = refusal.observed,
                )
                state = OneFilePlaybackState.FAILED
                // `lastError`/`terminalResult` here are diagnostic-only — the
                // sole reader of `OneFilePlaybackSnapshot` outside this class
                // (`DiagnosticsTextExporter.appendWorkflowSection`) renders only `state`,
                // never `lastError`. The user-facing surface is the returned
                // `ProbeOutcome.Failed(reason)` below: its caller (QueueEventBridge's
                // StartTrack probe consumer) re-derives the listener's copy from `reason`
                // directly via `reason.userVisibleCopy()`, bypassing this field entirely.
                lastError = reason.displayMessage()
                terminalResult = OneFilePlaybackResult.Failed(lastError!!)
                return ProbeOutcome.Failed(reason)
            }

            return try {
                val bundle = resolver.openNetworkPipeline(
                    uriString = req.uriString,
                    advertisedMimeType = req.mimeType,
                    displayName = req.displayName,
                    sourceServerId = req.sourceServerId,
                    openGuard = openGuard,
                    advertisedBitDepth = req.advertisedBitDepth,
                    advertisedSamplingRate = req.advertisedSamplingRate,
                )
                stashedNetworkBundle = bundle
                probedFormat = bundle.sourceFormat
                // Evaluate admission using the probed format from the network stream
                val admission = SourceAdmissionPolicy.evaluate(
                    sourceFormat = bundle.sourceFormat,
                    targetSampleRateHz = targetSampleRateHz,
                    targetChannelCount = targetChannelCount,
                    filterMode = filterMode,
                    foldToMonoAdmitted = foldToMonoAdmitted,
                )
                admissionResult = admission
                transformSummary = deriveTransformSummary(admission)
                when (admission) {
                    is SourceAdmissionResult.Rejected -> {
                        state = OneFilePlaybackState.REJECTED
                        val result = OneFilePlaybackResult.Rejected(admission.reasons)
                        terminalResult = result
                        // Close the stash — probe rejected, bundle will not be consumed
                        stashedNetworkBundle?.let { bundle ->
                            bundle.pipeline.requestStop()
                            bundle.pipeline.upstream.close()
                        }
                        stashedNetworkBundle = null
                        ProbeOutcome.Rejected(admission.reasons, admission.resamplerRefusal, bundle.sourceFormat.channelCount)
                    }
                    is SourceAdmissionResult.Admitted,
                    is SourceAdmissionResult.RequiresTransformation -> {
                        state = OneFilePlaybackState.READY
                        ProbeOutcome.Ready
                    }
                }
            } catch (e: NetworkPipelineOpenException) {
                state = OneFilePlaybackState.FAILED
                // Diagnostic-only — see the identical note on the declared-transcode
                // refusal arm above.
                lastError = e.reason.displayMessage()
                terminalResult = OneFilePlaybackResult.Failed(lastError!!)
                ProbeOutcome.Failed(e.reason)
            } catch (e: Exception) {
                state = OneFilePlaybackState.FAILED
                lastError = e.message ?: "Network probe failed"
                terminalResult = OneFilePlaybackResult.Failed(lastError!!)
                ProbeOutcome.Failed(ProbeFailureReason.NetworkError(e))
            }
        }

        return try {
            val format = resolver.probeFormat(req.uriString, req.displayName)
            probedFormat = format

            // Probe MIME type and select decoder
            val mime = resolver.probeMimeType(req.uriString, req.mimeType)
            probedMimeType = mime
            // Null MIME (no audio track detected by MediaExtractor) → route to
            // FFmpeg which will attempt its own probe and fail cleanly if unsupported.
            decoderChoice = if (mime != null) {
                DecoderSelectionPolicy.select(mime)
            } else {
                DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG
            }

            // Duration and targetFrames are set in buildPipeline() from decoder
            // truth — not from MediaExtractor (charter.§I.1).

            val admission = SourceAdmissionPolicy.evaluate(
                sourceFormat = format,
                targetSampleRateHz = targetSampleRateHz,
                targetChannelCount = targetChannelCount,
                filterMode = filterMode,
                foldToMonoAdmitted = foldToMonoAdmitted,
            )
            admissionResult = admission
            transformSummary = deriveTransformSummary(admission)

            when (admission) {
                is SourceAdmissionResult.Rejected -> {
                    state = OneFilePlaybackState.REJECTED
                    val result = OneFilePlaybackResult.Rejected(admission.reasons)
                    terminalResult = result
                    ProbeOutcome.Rejected(admission.reasons, admission.resamplerRefusal, format.channelCount)
                }
                is SourceAdmissionResult.Admitted,
                is SourceAdmissionResult.RequiresTransformation -> {
                    state = OneFilePlaybackState.READY
                    ProbeOutcome.Ready
                }
            }
        } catch (e: DecodedDsdRefusedException) {
            // A decoder-reported DSD. Usually a file the
            // in-house probe did not recognise; also a recognised DSD on the cold-start fallback
            // probe, where the queue door tolerates the refusal. Typed, so the probe-failed door
            // keys the DSD-container refusal. Must precede the generic catch below - arms
            // are evaluated in order.
            state = OneFilePlaybackState.FAILED
            lastError = e.reason.displayMessage()
            terminalResult = OneFilePlaybackResult.Failed(lastError!!)
            ProbeOutcome.Failed(e.reason)
        } catch (e: Exception) {
            state = OneFilePlaybackState.FAILED
            lastError = e.message ?: "Probe failed"
            terminalResult = OneFilePlaybackResult.Failed(lastError!!)
            ProbeOutcome.Failed(ProbeFailureReason.LocalCodecError(lastError!!))
        }
    }

    /**
     * Construct the decode pipeline for the probed source.
     *
     * Only valid when state is [OneFilePlaybackState.READY].
     *
     * @return [PipelineOutcome.Ready] on success, [PipelineOutcome.Failed] on error.
     */
    fun buildPipeline(): PipelineOutcome {
        val req = request ?: return PipelineOutcome.Failed("No source selected")
        if (state != OneFilePlaybackState.READY) {
            return PipelineOutcome.Failed("Not ready for pipeline construction: state=$state")
        }

        state = OneFilePlaybackState.BUILDING_PIPELINE

        // ---- HTTP path: consume stashed bundle (no second open) ----
        val bundle = stashedNetworkBundle
        if (bundle != null) {
            // Capture descriptor and live source BEFORE nulling the stash:
            // Both writes must precede the stash null-out. If the stash were nulled first,
            // a concurrent clearProbeState() could interleave and leave either field absent
            // while the other was already written — violating the invariant ("null for local sessions;
            // non-null iff network session is prepared").
            preparedNetworkDescriptor = bundle.descriptor
            // bundle.pipeline.upstream is
            // EXACTLY one of HttpFlacStreamSource or HttpPcmStreamSource —
            // AndroidPlaybackSourceResolver.openNetworkPipeline constructs exactly
            // one decoder per HTTP session (per-branch concrete
            // cast, mirroring the local-file when(choice) idiom below; no shared
            // source-layer interface). preparedNetworkSource / preparedNetworkFlacSource
            // are read-only references to the live object — it is not owned here, it
            // remains owned by the BufferedSourcePipeline (preparedPipeline), which
            // closes it via preparedPipeline.upstream.close().
            val upstream = bundle.pipeline.upstream
            preparedNetworkSource = upstream as? HttpPcmStreamSource
            preparedNetworkFlacSource = upstream as? HttpFlacStreamSource
            // Atomically consume: null the stash, then use the bundle.
            stashedNetworkBundle = null

            val flacUpstream = preparedNetworkFlacSource
            if (flacUpstream != null) {
                // ---- libFLAC network arm ----
                // Decoder truth (charter.§I.1): read totalFrames + sampleRateHz from the
                // live HttpFlacStreamSource, populated by FlacNativeBridge.getSourceInfo()
                // at open time. Mirrors the ffmpeg arm's identical fallback-to-DIDL-hint
                // shape below.
                if (flacUpstream.totalFrames > 0 && flacUpstream.sampleRateHz > 0) {
                    targetFrames = flacUpstream.totalFrames
                    fileDurationMs = (flacUpstream.totalFrames * 1000L) / flacUpstream.sampleRateHz
                } else if (req.durationMs != null && req.durationMs > 0) {
                    fileDurationMs = req.durationMs
                    if (flacUpstream.sampleRateHz > 0) {
                        targetFrames = (req.durationMs * flacUpstream.sampleRateHz) / 1000L
                    }
                }
                preparedPipeline = PreparedPipeline.Flac(bundle.pipeline)
                // Network sourceIdentifier (non-null) + streamTags carry:
                // resolver.buildFlacSourceMetadata is the SAME factory the local-file
                // FLAC arm below uses (FLAC metadata
                // construction, NOT ffmpegCodecToEngineName; SourceMetadataFactory.forFlac
                // hardcodes codec="FLAC" and needs no codec-name mapping). That factory
                // has no sourceIdentifier/friendlyName/streamTags parameters — the
                // local-file FLAC lane never needed them (SourceMetadata.sourceIdentifier
                // is null-for-local by contract) — but a NETWORK FLAC session does (sourceIdentifier's
                // own KDoc: "Non-null for network sessions after buildPipeline"). This
                // `.copy()` completes the metadata identically to how
                // SourceMetadataFactory.forHttpStream populates the same two fields for
                // the ffmpeg arm below — additive only, no field buildFlacSourceMetadata
                // itself sets is overwritten.
                val effectiveIdentifier = req.sourceFriendlyName?.let { "$it / ${req.displayName}" }
                    ?: req.displayName
                sourceMetadata = resolver.buildFlacSourceMetadata(
                    sampleRateHz = flacUpstream.sampleRateHz,
                    channelCount = flacUpstream.channelCount,
                    bitDepth = flacUpstream.sourceBitDepth,
                    durationMs = fileDurationMs,
                    replayGain = flacUpstream.replayGain,
                ).copy(
                    sourceIdentifier = effectiveIdentifier,
                    // Stream-decoded textual tags
                    // ride the same libFLAC probe — the Charta's network-track derivation
                    // consumes them identically to the ffmpeg arm's streamTags.
                    streamTags = flacUpstream.streamTags,
                )
            } else {
                // ---- ffmpeg network arm ----
                // Decoder truth (charter.§I.1): read totalFrames + durationUs from the live
                // HttpPcmStreamSource, populated by FfmpegNativeBridge.getSourceInfo() at
                // open time. If FFmpeg could not determine duration (totalFrames == 0L —
                // truncated stream metadata, server emits chunk-encoded body without
                // container duration), fall back to the DIDL @duration hint carried via
                // OneFilePlaybackRequest.durationMs. Either way, the seekbar gets a value.
                preparedNetworkSource?.let { httpSrc ->
                    if (httpSrc.totalFrames > 0 && httpSrc.sampleRateHz > 0) {
                        targetFrames = httpSrc.totalFrames
                        fileDurationMs = (httpSrc.totalFrames * 1000L) / httpSrc.sampleRateHz
                    } else if (req.durationMs != null && req.durationMs > 0) {
                        // Defensive fallback to DIDL hint — charter.§I.1 still satisfied because decoder truth was attempted first.
                        fileDurationMs = req.durationMs
                        if (httpSrc.sampleRateHz > 0) {
                            targetFrames = (req.durationMs * httpSrc.sampleRateHz) / 1000L
                        }
                    }
                }
                preparedPipeline = PreparedPipeline.Ffmpeg(bundle.pipeline)
                // Populate sourceMetadata for HTTP sessions so the pipeline card SOURCE
                // row is reachable (diag.E1). sourceIdentifier = request.displayName (the
                // track title from the source catalog item; toPlaybackRequest
                // sets displayName = title). preparedNetworkSource is non-null at this
                // point: it was assigned from bundle.pipeline.upstream before the stash was
                // nulled. Duration is null — network streams
                // mostly do not surface totalFrames at probe time (a chained Ogg stream does: its
                // counted length); progress is tracked via frame accounting.
                // SourceMetadataFactory.forHttpStream is called directly here because
                // HttpPcmStreamSource is internal and cannot be exposed through the public
                // PlaybackSourceResolver interface.
                sourceMetadata = preparedNetworkSource?.let { httpSrc ->
                    val tableCodecName = com.voxmachinaaudio.player.common.ffmpegTableCodecName(httpSrc.codecName, httpSrc.profile)
                    val engineCodecName = SourceMetadataFactory.ffmpegCodecToEngineName(tableCodecName)
                    val codecClass = SourceMetadataFactory.ffmpegCodecClass(tableCodecName)
                    SourceMetadataFactory.forHttpStream(
                        codecName = engineCodecName,
                        codecClass = codecClass,
                        sampleRateHz = httpSrc.sampleRateHz,
                        channelCount = httpSrc.channelCount,
                        bitDepth = if (httpSrc.sourceBitDepth > 0) httpSrc.sourceBitDepth else null,
                        durationMs = fileDurationMs,
                        bitrateKbps = if (httpSrc.bitrateBps > 0) httpSrc.bitrateBps / 1000 else null,
                        replayGain = httpSrc.replayGain,
                        sourceIdentifier = req.displayName,
                        friendlyName = req.sourceFriendlyName,
                        // Stream-decoded textual tags ride the
                        // same probe — the Charta's network-track derivation consumes them.
                        streamTags = httpSrc.streamTags,
                        // The live decoder's open-time witness.
                        sampleEncoding = httpSrc.sampleEncoding,
                    )
                }
            }
            state = OneFilePlaybackState.PIPELINE_READY
            return PipelineOutcome.Ready
        }

        return try {
            val choice = decoderChoice
                ?: return PipelineOutcome.Failed("No decoder selected")
            preparedPipeline = when (choice) {
                DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FLAC -> {
                    val pipeline = resolver.createBufferedFlacPipeline(req.uriString, req.displayName)
                    val flacSource = pipeline.upstream as FlacPcmSource
                    // Decoder truth supersedes framework estimate (charter.§I.1).
                    if (flacSource.totalSamples > 0) {
                        targetFrames = flacSource.totalSamples
                        fileDurationMs = (flacSource.totalSamples * 1000L) / flacSource.sampleRateHz
                    }
                    sourceMetadata = resolver.buildFlacSourceMetadata(
                        sampleRateHz = pipeline.format.sampleRateHz,
                        channelCount = pipeline.format.channelCount,
                        bitDepth = pipeline.format.sourceBitDepth,
                        durationMs = fileDurationMs,
                        replayGain = flacSource.replayGain,
                    )
                    PreparedPipeline.Flac(pipeline)
                }
                DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG -> {
                    val pipeline = resolver.createBufferedFfmpegPipeline(req.uriString, req.displayName)
                    val ffmpegSource = checkNotNull(pipeline.upstream as? FfmpegPcmSource) {
                        "FFmpeg pipeline upstream must be FfmpegPcmSource, was ${pipeline.upstream::class.simpleName}"
                    }
                    // Site B - defence, untyped. Reached only if
                    // the platform extractor accepted at probe time a file FFmpeg reports as DSD
                    // at build time (no stock extractor demuxes DSF/DFF; an OEM extractor could);
                    // the probe-time refusal (Site A, AndroidPlaybackSourceResolver.probeFormat)
                    // is the typed door. DECLARED LIMIT: the generic catch below
                    // flattens this typed reason into PipelineOutcome.Failed, so if it ever fires
                    // the listener sees the ordinary decode-failure card, not the DSD card - safe,
                    // never PCM, but not the typed cause. The source is closed here: no pipeline
                    // is prepared.
                    if (DsdCodecNames.isDsdCodec(ffmpegSource.codecName)) {
                        pipeline.requestStop()
                        pipeline.upstream.close()
                        throw DecodedDsdRefusedException(
                            ProbeFailureReason.UnsupportedContainerVariant(
                                AndroidPlaybackSourceResolver.DSD_DECODED_REFUSED_COPY,
                            ),
                        )
                    }
                    // Decoder truth supersedes framework estimate (charter.§I.1).
                    if (ffmpegSource.totalFrames > 0) {
                        targetFrames = ffmpegSource.totalFrames
                        fileDurationMs = (ffmpegSource.totalFrames * 1000L) / ffmpegSource.sampleRateHz
                    } else {
                        // The decoder states no length (a raw TrueHD or MLP
                        // stream, or a raw DTS-HD Master Audio or High Resolution stream), so the request's
                        // stored length is shown and seeds the seek bar, read as the queue bridge reads it
                        // (declaredFramesOf). It never bounds content: the session ends
                        // only when the source is exhausted (PacedStreamingSession's exit check).
                        val storedMs = (req.scrobbleMetadata?.durationMs ?: req.durationMs)?.takeIf { it > 0L }
                        if (storedMs != null && ffmpegSource.sampleRateHz > 0) {
                            fileDurationMs = storedMs
                            targetFrames = (storedMs * ffmpegSource.sampleRateHz) / 1000L
                        }
                    }
                    sourceMetadata = resolver.buildFfmpegSourceMetadata(
                        ffmpegSource = ffmpegSource,
                        durationMs = fileDurationMs,
                    )
                    PreparedPipeline.Ffmpeg(pipeline)
                }
            }
            state = OneFilePlaybackState.PIPELINE_READY
            PipelineOutcome.Ready
        } catch (e: Exception) {
            state = OneFilePlaybackState.FAILED
            lastError = e.message ?: "Pipeline construction failed"
            terminalResult = OneFilePlaybackResult.Failed(lastError!!)
            PipelineOutcome.Failed(lastError!!)
        }
    }

    /**
     * Return the prepared [PcmFloatSource] for the session.
     *
     * Only valid when state is [OneFilePlaybackState.PIPELINE_READY].
     */
    fun preparedSource(): PcmFloatSource? = when (val p = preparedPipeline) {
        is PreparedPipeline.Flac -> p.pipeline.source
        is PreparedPipeline.Ffmpeg -> p.pipeline.source
        null -> null
    }

    /**
     * Return the [BufferedSourcePipeline.Pipeline] for buffered playback
     * (FLAC or FFmpeg).
     *
     * The caller must:
     * 1. Start [BufferedSourcePipeline.Pipeline.producerThread]
     * 2. Await [BufferedSourcePipeline.Pipeline.readyLatch] for pre-warm
     * 3. Call [BufferedSourcePipeline.Pipeline.requestStop] on stop
     *
     * Only valid when state is [OneFilePlaybackState.PIPELINE_READY].
     */
    fun preparedProducerPipeline(): BufferedSourcePipeline.Pipeline? = when (val p = preparedPipeline) {
        is PreparedPipeline.Flac -> p.pipeline
        is PreparedPipeline.Ffmpeg -> p.pipeline
        null -> null
    }

    /**
     * Hands the prepared producer pipeline to the caller and forgets it: an ownership TRANSFER, not
     * a read. After this returns the orchestrator no longer
     * holds the pipeline, so [cleanup] will not close it and no site that reads
     * [preparedProducerPipeline] (the session-lifecycle start, the stop paths, the installer's
     * unclaimed-pipeline stop) can find it to start or stop. For the modulated session family, which
     * takes the pipeline's never-started decoder over directly and must not have a float producer
     * thread started over the same decoder.
     *
     * Returns null when no pipeline is prepared. The caller owns the pipeline's decoder (`upstream`)
     * from here; the unstarted producer thread's `finally` never runs, so nothing else closes it.
     */
    fun claimPreparedPipeline(): BufferedSourcePipeline.Pipeline? {
        val pipeline = preparedProducerPipeline()
        preparedPipeline = null
        return pipeline
    }

    /**
     * Return the [NetworkStreamDescriptor] captured during [buildPipeline] for HTTP sessions.
     *
     * Available after [buildPipeline] has consumed the stashed [NetworkPipelineBundle].
     * Always null for local-file sessions.
     *
     * Diagnostics read this to populate the diagnostic surface with observedContentType,
     * rangeUnsupported, and transcodingVerdict without a second stream open.
     */
    fun preparedNetworkDescriptor(): NetworkStreamDescriptor? = preparedNetworkDescriptor

    /**
     * Return the assembled [SourceMetadata], or null if not yet probed/built.
     *
     * Available after [buildPipeline] (requires source open for both FLAC and FFmpeg).
     */
    fun sourceMetadata(): SourceMetadata? = sourceMetadata

    /**
     * Return the current playback request, or null if no source selected.
     *
     * Exposed for engine-level integer bypass routing (needs URI to open
     * a parallel integer source).
     */
    fun request(): OneFilePlaybackRequest? = request

    /**
     * Return the computed target frames for the session.
     */
    fun targetFrames(): Long = targetFrames ?: 0L

    /**
     * Signal that the session is now running.
     */
    fun onPlaying() {
        state = OneFilePlaybackState.PLAYING
    }

    /**
     * Signal that a stop has been requested.
     */
    fun onStopping() {
        state = OneFilePlaybackState.STOPPING
    }

    /**
     * Record the terminal result of the workflow.
     */
    fun onTerminated(result: OneFilePlaybackResult) {
        terminalResult = result
        state = when (result) {
            is OneFilePlaybackResult.Completed -> OneFilePlaybackState.COMPLETED
            is OneFilePlaybackResult.Stopped -> OneFilePlaybackState.STOPPED
            is OneFilePlaybackResult.Failed -> OneFilePlaybackState.FAILED
            is OneFilePlaybackResult.Rejected -> OneFilePlaybackState.REJECTED
        }
        if (result is OneFilePlaybackResult.Failed) {
            lastError = result.error
        }
    }

    /**
     * Build an immutable snapshot of the orchestrator's current state.
     */
    fun snapshot(): OneFilePlaybackSnapshot = OneFilePlaybackSnapshot(
        state = state,
        request = request,
        probedFormat = probedFormat,
        admissionResult = admissionResult,
        transformSummary = transformSummary,
        fileDurationMs = fileDurationMs,
        targetFrames = targetFrames,
        terminalResult = terminalResult,
        lastError = lastError,
        decoderChoice = decoderChoice?.name,
        probedMimeType = probedMimeType,
        sourceMetadata = sourceMetadata,
        networkDescriptor = preparedNetworkDescriptor,
        // Re-capture live rangeUnsupported on each snapshot tick.
        // Null for local sessions (both preparedNetworkSource and
        // preparedNetworkFlacSource are null — semantically matches
        // networkDescriptor == null). For network sessions, reflects the current value
        // of NetworkInputStream.rangeUnsupported — updated after any seek that receives
        // a 200 response. See OneFilePlaybackSnapshot.networkRangeUnsupportedLive KDoc.
        // Decoder-agnostic — exactly one of the two fields is set for any
        // network session, so at most one branch of this `?:` chain is live.
        networkRangeUnsupportedLive = preparedNetworkSource?.rangeUnsupported
            ?: preparedNetworkFlacSource?.rangeUnsupported,
    )

    /**
     * Reset to IDLE, cleaning up pipeline resources.
     */
    fun reset() {
        cleanupPipeline()
        clearProbeState()
        request = null
        terminalResult = null
        lastError = null
        state = OneFilePlaybackState.IDLE
    }

    /**
     * Full cleanup — called on ViewModel clear.
     * Single authoritative disposal path via [cleanupPipeline].
     */
    fun cleanup() {
        cleanupPipeline()
        clearProbeState()
        request = null
        terminalResult = null
        lastError = null
        state = OneFilePlaybackState.IDLE
    }


    /**
     * Single authoritative disposal path for the prepared pipeline.
     * Dispatches close() on the sealed type — no duplicate teardown logic.
     */
    private fun cleanupPipeline() {
        preparedPipeline?.close()
        preparedPipeline = null
    }

    private fun clearProbeState() {
        // Close the stashed network bundle BEFORE nulling.
        // If probe() opened a network pipeline but buildPipeline() was never called
        // (e.g. prewarm abandonment), this prevents an orphaned HttpPcmStreamSource /
        // NetworkInputStream from leaking until the orchestrator is GC'd.
        // Order: requestStop() stops the producer (if started), then source.close() releases
        // the HttpPcmStreamSource which cancels the OkHttp Call.
        stashedNetworkBundle?.let { bundle ->
            bundle.pipeline.requestStop()
            bundle.pipeline.upstream.close()
        }
        stashedNetworkBundle = null
        preparedNetworkDescriptor = null
        // Clear the live-source reference alongside the descriptor.
        // NOT cleared in cleanupPipeline() — that method closes preparedPipeline only.
        // The source itself is closed by preparedPipeline.upstream.close() in cleanupPipeline
        // (via PreparedPipeline.Ffmpeg.close() / PreparedPipeline.Flac.close() →
        // pipeline.source.close()). This field is a read-only diagnostic reference and
        // must not be closed here.
        preparedNetworkSource = null
        // Mirrors preparedNetworkSource's clear exactly — decoder-agnostic pair.
        preparedNetworkFlacSource = null

        probedFormat = null
        admissionResult = null
        transformSummary = null
        fileDurationMs = null
        targetFrames = null
        decoderChoice = null
        probedMimeType = null
        sourceMetadata = null
    }

    companion object {
        /** The summary's phrase for a 3.0 / 5.1 source mixed down to stereo and folded to the mono wire. */
        internal const val DOWNMIX_THEN_FOLD_LABEL = "Downmix to stereo, then fold to mono"

        /**
         * Derive a human-readable transform summary from an admission result.
         *
         * Pure function — testable without Android context.
         *
         * @return null for [SourceAdmissionResult.Admitted] or [SourceAdmissionResult.Rejected],
         *   a joined requirements string for [SourceAdmissionResult.RequiresTransformation].
         */
        fun deriveTransformSummary(admissionResult: SourceAdmissionResult): String? {
            return when (admissionResult) {
                is SourceAdmissionResult.Admitted -> null
                is SourceAdmissionResult.Rejected -> null
                is SourceAdmissionResult.RequiresTransformation -> {
                    // Wide on a DAC with no stereo alternate mixes 3.0 / 5.1 down and then folds: one step to the
                    // listener, so one phrase.
                    val requirements = admissionResult.requirements
                    val downmixThenFold = TransformationRequirement.DOWNMIX_TO_STEREO in requirements &&
                        TransformationRequirement.FOLD_TO_MONO in requirements
                    val parts = requirements.mapNotNull {
                        when {
                            downmixThenFold && it == TransformationRequirement.DOWNMIX_TO_STEREO -> null
                            downmixThenFold && it == TransformationRequirement.FOLD_TO_MONO -> DOWNMIX_THEN_FOLD_LABEL
                            else -> it.label
                        }
                    }
                    val resampleDetail = admissionResult.resamplePlan?.let {
                        " (${it.sourceRateHz}→${it.targetRateHz}Hz)"
                    } ?: ""
                    parts.joinToString(", ") + resampleDetail
                }
            }
        }
    }
}

/**
 * Outcome of [OneFilePlaybackOrchestrator.probe].
 */
sealed class ProbeOutcome {
    data object Ready : ProbeOutcome()
    /**
     * Admission rejected the source. [resamplerRefusal] is the typed refusal (sentence and both rates) when the ground
     * is the resampler's memory ceiling; each door that refuses the track hands it on so it reaches the listener as E23.
     */
    data class Rejected(
        val reasons: List<com.voxmachinaaudio.player.engine.policy.AdmissionReason>,
        val resamplerRefusal: com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException? = null,
        /** The probed source's channel count, so a door under Wide can name the typed layout refusal. */
        val sourceChannelCount: Int? = null,
    ) : ProbeOutcome()
    /**
     * Probe failed with a typed [reason].
     *
     * Widened from `error: String` to `reason: ProbeFailureReason`.
     * Use [displayMessage] to obtain the human-readable string.
     */
    data class Failed(val reason: ProbeFailureReason) : ProbeOutcome()
}

/**
 * Extension: human-readable one-liner from [ProbeOutcome.Failed.reason].
 *
 * Behaviour-preserving migration shim for all callers that read `.error`.
 * Replace `probeResult.error` with `probeResult.displayMessage()` at each call site.
 */
fun ProbeOutcome.Failed.displayMessage(): String = reason.displayMessage()

/**
 * Outcome of [OneFilePlaybackOrchestrator.buildPipeline].
 */
sealed class PipelineOutcome {
    data object Ready : PipelineOutcome()
    data class Failed(val error: String) : PipelineOutcome()
}
