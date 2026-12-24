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

package com.voxmachinaaudio.player.data.loudness

import android.content.Context
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.assay.LoudnessAccumulator
import com.voxmachinaaudio.player.audio.assay.LoudnessScanMeterJni
import com.voxmachinaaudio.player.audio.assay.LoudnessScanMeterNative
import com.voxmachinaaudio.player.audio.assay.NativeLoudnessScanMeter
import com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy
import com.voxmachinaaudio.player.audio.dsd.DsdDecimator
import com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils
import com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.audio.dsd.bridgeDecimator
import com.voxmachinaaudio.player.audio.dsd.clampedAtDeclaredSamples
import com.voxmachinaaudio.player.audio.dsd.parseDsdHeader
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.isDsdByMimeOrCompression
import com.voxmachinaaudio.player.engine.queue.PrewarmController
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Measurement-only decode primitive.
 *
 * Decodes a library file **fully** and feeds it to a fresh
 * [LoudnessAccumulator], returning the finalized integrated LUFS + true-peak.
 * **No spectral/FFT work of its own** (a supplied tempo tap does its own) — this deliberately does not use
 * [com.voxmachinaaudio.player.audio.assay.AssayMetricsAccumulator] (which
 * bundles [com.voxmachinaaudio.player.audio.assay.SpectralAccumulator]
 * and the full Tier-1 time-domain suite alongside loudness); paying
 * those per-sample costs on every scanned track would be needless waste at
 * library scale (30,000 tracks).
 *
 * **Decode-loop idiom reused from [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]
 * (studied, not extracted):** slice-bounded reads via
 * [com.voxmachinaaudio.player.audio.PcmFloatSource.readInterleaved],
 * `frames == 0 && isExhausted` as the sole EOS latch, and a per-slice
 * cancellation check. Deliberately **not** sharing `AssayDecodeDriver` itself
 * — that class is wired to the single-flight
 * [com.voxmachinaaudio.player.audio.assay.AssayDecodeGate], progress
 * callback, and `AssayResult` sealing contract, none of which this
 * scanner primitive has any use for.
 *
 * **Producer priority is a REQUIRED parameter.** The device-state governor owns the *scheduling
 * policy* (when to run, how many workers, thermal backoff) for the
 * scanner/backfill work classes that call this primitive;
 * this class does not decide that policy. But the *producer thread priority*
 * for the pipeline this class opens is a call-site obligation this class must
 * force, because [BufferedSourcePipeline.wrap]'s `producerPriority` parameter
 * silently defaults to `-18` (playback-grade, one notch below
 * `URGENT_AUDIO`) whenever a caller omits it or passes an explicit `null`
 * through [AndroidPlaybackSourceResolver.createBufferedFlacPipeline] /
 * [AndroidPlaybackSourceResolver.createBufferedFfmpegPipeline]'s
 * `producerPriority: Int?` (their `else` branch calls the resolver's
 * zero-arg / default-priority pipeline factory, landing on -18). A primitive that silently ran its decode producer at playback-grade priority
 * would cause audio-thread contention nobody chose deliberately. [measure]'s `producerPriority`
 * parameter therefore has **no default** — every call site must supply an
 * explicit value, compile-forcing the choice. The reference audio-subordinate
 * value is [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
 * `ASSAY_THREAD_NICE` (+5, foreground-cpuset — all cores available, but well
 * below the playback producer's -18 and the pacing loop's -19 by CFS weight);
 * a caller should pass that same value (or a governor-derived
 * equivalent) rather than inventing a new constant.
 *
 * **Zero-frame backoff.** [runAccumulationLoop]'s consumer loop backs off with a `Thread.sleep(1)` when a
 * `readInterleaved` read returns zero frames (transient ring-buffer starvation); retrying with no
 * backoff would burn a full core. This mirrors
 * [com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline]'s own
 * producer-loop idiom for the identical "frames == 0, transient starvation"
 * case. Nice-priority ordering alone is not proven sufficient
 * subordination without an on-device witness.
 *
 * One instance per decode attempt — not reused across files (mirrors
 * [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s own
 * lifecycle contract).
 *
 * **DSD is measured by decimation.** [measure] recognizes a source as DSD via TWO
 * independent signals — resolved MIME in
 * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_MIME_TYPES] OR
 * `requestCompressionType` (trimmed) in
 * [com.voxmachinaaudio.player.data.db.SongEntity.DSD_COMPRESSION_TYPES] —
 * and routes to a DSD-specific decode arm: parse the container header
 * ([com.voxmachinaaudio.player.audio.dsd.parseDsdHeader]), open the
 * correct [com.voxmachinaaudio.player.audio.dsd.DsdByteReader] subtype via
 * [com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils.chooseDsdByteSource]
 * (the same single source of dispatch truth the playback cold-start path
 * uses — covers raw DSD, WavPack-DSD, and DST uniformly), wrap it in
 * [com.voxmachinaaudio.player.audio.dsd.DsdToPcmSource] (the existing
 * decimator — reused verbatim, no second decimator; see [measureDsd]'s
 * KDoc for the exact reuse point), and feed the resulting decimated PCM
 * through the SAME [LoudnessAccumulator] slice-loop the PCM arm uses
 * ([runAccumulationLoop]). Provenance: the returned [Result] carries
 * [Result.decimationDerived] so callers never present a decimated measurement
 * as a bare/undisclosed claim.
 *
 * **No case gains a 1-bit stream.** This class only MEASURES; the
 * decimated PCM it produces for measurement purposes is never routed to
 * playback — an entirely separate decode occurs at play time via the
 * existing DoP/native or cold-start-decimation paths, untouched by this class.
 */
internal open class LoudnessMeasurementDecoder(
    private val context: Context,
    /** Monotonic clock for the zero-frame stall ceiling; injectable so a test runs in milliseconds. */
    private val nanoTime: () -> Long = System::nanoTime,
    /**
     * The bounded-call pool: every blocking open, DSD chunk read and close of this decoder runs through it, so
     * the caller's wait ends at a ceiling or on cancel. Defaults to the process-wide [BoundedCallPool.shared];
     * injectable so a test drives a latch-blocked call against a small pool and an injected clock.
     */
    private val calls: BoundedCallPool = BoundedCallPool.shared,
    /**
     * The DSD decimator factory, forwarded to [DsdToPcmSource]'s trailing `decimatorFactory`: when non-null it
     * replaces the native decimator (null falls back to `bridgeDecimator`, the source's own default), so a test can drive [measure] through [measureDsd]
     * into the bounded read loop without the native bridge. Production passes null (the native decimator).
     */
    private val dsdDecimatorFactory: ((dsdRateHz: Int, outputRateHz: Int, channels: Int) -> DsdDecimator)? = null,
    /**
     * The loudness scan's native meter: [runAccumulationLoop] runs the per-frame accumulation
     * through it above 6000 Hz when its library is loaded, the Kotlin meter otherwise (identical figures). Production passes the
     * real library ([LoudnessScanMeterJni]); injectable so a JVM test stands a fake in.
     */
    private val scanMeterNative: LoudnessScanMeterNative = LoudnessScanMeterJni,
) {
    companion object {
        private const val TAG = "LoudnessMeasurementDecoder"

        /**
         * Ceiling for every bounded OPEN (probe, header parse, pipeline open, byte-source open): the network ceiling,
         * [PacedStreamingSession.starvationTimeoutNsFor], so a cold provider is never cut short.
         */
        private val OPEN_CEILING_NS = PacedStreamingSession.starvationTimeoutNsFor(true)

        /** Bounded read slice, in milliseconds of audio, per loop iteration.
         *  Mirrors [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
         *  SLICE_MS. */
        private const val SLICE_MS = 80
    }

    private val cancelledFlag = AtomicBoolean(false)

    /**
     * Why the most recent [measure] ended, set before it returns and reset at its entry (never at construction: a
     * factory or test may hand back a shared instance). Read it beside the result: a non-null result is
     * [MeasureEndReason.MEASURED]; a null result is [MeasureEndReason.CANCELLED] (cancel observed, read first so a
     * cancel racing a teardown exception is a cancel), [MeasureEndReason.STALLED] (zero frames and no end-of-stream
     * past the stall ceiling, or an open or read that did not return within its ceiling), [MeasureEndReason.REJECTED]
     * (the bounded-call pool had no free permit, so the open or read was never tried; no verdict on the track) or
     * [MeasureEndReason.FAILED] (every other null). The initial value is MEASURED, so a
     * test double that returns null without setting it is read by the queue arm as FAILED.
     */
    @Volatile
    var endReason: MeasureEndReason = MeasureEndReason.MEASURED
        private set

    @Volatile private var pipeline: BufferedSourcePipeline.Pipeline? = null

    /**
     * Request cancellation. Idempotent, safe to call from any thread. The
     * decode loop observes this at the next slice boundary (at most one
     * slice late while reads return) and quiesces the pipeline before
     * [measure] returns null with [endReason] CANCELLED. A bounded open or DSD
     * read is released within one wait slice (25 ms) of the call: the
     * waiting thread returns and the blocked pool thread is abandoned, to
     * return (or not) on its own. The PCM arm's producer is a separate thread
     * this call does not interrupt: while it is blocked in a native read, the
     * consumer is released by the zero-frame stall ceiling, and the producer
     * thread and its native handle are left behind when
     * [BufferedSourcePipeline.Pipeline.stopAndJoin] gives up after 500 ms
     * (the native interrupt is docketed). A read that returns zero frames is
     * bounded by the stall ceiling too. The PCM arm's post-loop quiesce
     * (stopAndJoin, then the pipeline's source close) still runs on the
     * calling thread and is not bounded beyond the 500 ms join.
     *
     * `open`: [QueueDomainScanner] wires
     * `decoderFactory: () -> LoudnessMeasurementDecoder`, and a composition
     * test needs a fake decode body reachable
     * through that exact production type — see [measure]'s matching `open`
     * note. Overriding [cancel] alone (without also
     * overriding [measure]) is never a lawful test double: a fake must
     * override both together so its own cancellation flag is the one
     * [ProgressGate]-driven cancellation actually reaches.
     */
    open fun cancel() {
        cancelledFlag.set(true)
    }

    /**
     * Decode [uriString] fully and return the finalized loudness measurement,
     * or null if the source could not be opened/decoded, was cancelled
     * mid-decode, stalled (zero frames and no end-of-stream for longer than
     * [com.voxmachinaaudio.player.engine.session.PacedStreamingSession.starvationTimeoutNsFor]:
     * 5 s local, 30 s for an http source), or the accumulator produced no measurable result (e.g. a
     * zero-length or all-silent stream below the R128 absolute gate still
     * returns a finite value per [LoudnessAccumulator.finish]'s own contract;
     * null here means "no sample was ever folded in," i.e.
     * [LoudnessAccumulator.Result.integratedLoudnessLufs] came back null).
     *
     * **Whole-file only.** There is no partial-result return path —
     * either the full stream is decoded and [LoudnessAccumulator.finish] is
     * called once at the end, or the function returns null. A caller must
     * never persist a value from a cancelled/failed attempt; there is none to
     * persist.
     *
     * **Why a null ended is [endReason].** Set before this returns, reset at
     * entry: CANCELLED when [cancel] was observed (read first); STALLED on
     * ANY ceiling (zero frames past the stall ceiling, or a bounded open or
     * read that did not return within its ceiling); REJECTED when the pool
     * was full (no free permit: nothing was tried, no verdict on the track);
     * FAILED for every other null (unprobeable MIME, pipeline or DSD-arm open
     * failure that returned or threw, decode exception, no measurable
     * value); MEASURED with a result.
     * The arms read [endReason] beside the result
     * to decide whether to charge a failure.
     *
     * @param uriString The file's content/file URI (same string
     *   [com.voxmachinaaudio.player.data.Song.uri] carries).
     * @param displayName Used only for producer-thread naming and log
     *   messages — no behavioral effect.
     * @param requestMimeType The forge-witnessed MIME hint (mirrors
     *   [com.voxmachinaaudio.player.data.Song.mimeType]) — passed through
     *   to [AndroidPlaybackSourceResolver.probeMimeType]'s first-class rung.
     *   Also consulted by the DSD dispatch (class KDoc) — a resolved MIME in
     *   [SongEntity.DSD_MIME_TYPES] routes to the DSD arm before any PCM
     *   pipeline is opened.
     * @param requestCompressionType [com.voxmachinaaudio.player.data.db.SongEntity.compressionType]
     *   (mirrors [com.voxmachinaaudio.player.data.Song.compressionType]) —
     *   the ONLY signal that distinguishes DSD-content WavPack (`.wv`,
     *   `compressionType = "WVDSD"`) from PCM WavPack, since WavPack's
     *   `mimeType` is never DSD-shaped
     *   ([com.voxmachinaaudio.player.data.LibrarySyncManager.partitionCapableForTier2]'s
     *   own KDoc: "MediaStore cannot determine whether a .wv file contains
     *   PCM or DSD audio"). Trimmed and checked against
     *   [com.voxmachinaaudio.player.data.db.SongEntity.DSD_COMPRESSION_TYPES]
     *   BEFORE any pipeline is opened, mirroring the MIME guard's own
     *   before-any-pipeline placement exactly (never a wasted
     *   FD/native-handle open on a format this primitive cannot measure).
     *   Default `null` (source-compatible with every
     *   call site that has no compressionType to pass) — a `null` never refuses on its
     *   own; only a value trimming to a member of `DSD_COMPRESSION_TYPES`
     *   does.
     * @param producerPriority The [android.os.Process] thread priority the
     *   decode pipeline's producer thread runs at — REQUIRED, no default
     *   (class KDoc: forces every call site to choose rather than silently
     *   inheriting [BufferedSourcePipeline.wrap]'s playback-grade -18
     *   default). Pass
     *   [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s
     *   `ASSAY_THREAD_NICE` (+5) or a governor-derived equivalent — never the
     *   playback-grade default from a scanner/backfill call site.
     * @param durationMs Tag/MediaStore-sourced duration, in ms — used ONLY
     *   as [onProgress]'s denominator (mirrors
     *   [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.totalFramesFor]'s
     *   own hybrid-denominator contract: decoder-witnessed frames over a
     *   metadata-sourced duration). Optional (default 0, meaning "no
     *   denominator") — a caller with no progress interest may omit
     *   it entirely; [onProgress] simply never fires in that case.
     * @param fingerprintTap Optional, read-only ride-along on the
     *   existing loudness decode pass (no second decode pass) — see [FingerprintDecodeTap]'s own
     *   KDoc for the full contract (never alters this decoder's control flow
     *   or output; every call into it is exception-isolated). Default `null`;
     *   the decode loop's
     *   own behavior is provably unchanged when this is `null` (the same
     *   accumulate/slice logic runs either way; only an ADDITIONAL,
     *   fault-isolated call is made when a tap is supplied).
     * @param tempoTap The second ride-along, for the tempo estimate, under the same isolation as
     *   [fingerprintTap]. It is fed on a local decode, PCM or decimated DSD (never a network source); a
     *   [TempoDecodeTap] is also told the source's stated length.
     * @param onProgress Progress-gated cancellation hook.
     *   Invoked once per decode slice with the
     *   fraction complete, clamped to `[0.0, 0.99]` — same shape as
     *   [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]'s own
     *   `onProgress` (studied, reused via
     *   [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.totalFramesFor]
     *   / [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver.progressFraction],
     *   the same side-effect-free denominator/fraction functions, so the two
     *   progress idioms in the codebase stay numerically identical rather
     *   than diverging). Never invoked if [durationMs] yields no valid
     *   denominator. Default no-op.
     *
     * `open`: [QueueDomainScanner] wires
     * `decoderFactory: () -> LoudnessMeasurementDecoder` — the ONE seam that
     * type exposes for a test double is subclass-override, since the class
     * is otherwise concrete and opens a real Android decode pipeline. The
     * composition integration test
     * ([com.voxmachinaaudio.player.data.loudness.scan.QueueDomainScannerCompositionTest])
     * overrides [measure] (returning a controllable, cancelable fake result
     * while still driving the real [onProgress] callback contract) and
     * [cancel] together, so the assembled production call chain —
     * `ScannerController.start()` -> governor -> `workerLoop` ->
     * `WorkListCursor` -> `measureOne` -> `decoder.measure(...)` — runs
     * genuinely end-to-end with only the decode BODY substituted, never the
     * calling contract.
     */
    open fun measure(
        uriString: String,
        displayName: String,
        requestMimeType: String?,
        producerPriority: Int,
        requestCompressionType: String? = null,
        durationMs: Long = 0L,
        onProgress: (Float) -> Unit = {},
        fingerprintTap: FingerprintDecodeTap? = null,
        tempoTap: TempoDecodeTap? = null,
    ): Result? {
        endReason = MeasureEndReason.MEASURED
        val result = try {
            measureCore(
                uriString, displayName, requestMimeType, producerPriority,
                requestCompressionType, durationMs, onProgress, fingerprintTap, tempoTap,
            )
        } catch (t: Throwable) {
            endReason = if (cancelledFlag.get()) MeasureEndReason.CANCELLED else MeasureEndReason.FAILED
            throw t
        }
        // A null is classified here when the loop did not (and a STALLED the loop set yields to a cancel): cancel is read first, so a cancel racing
        // any early return (probe, pipeline open, DSD arm, no measurable value) is a cancel; every other null fails.
        if (result == null) {
            if (cancelledFlag.get()) {
                endReason = MeasureEndReason.CANCELLED
            } else if (endReason != MeasureEndReason.STALLED && endReason != MeasureEndReason.REJECTED) {
                endReason = MeasureEndReason.FAILED
            }
        }
        return result
    }

    private fun measureCore(
        uriString: String,
        displayName: String,
        requestMimeType: String?,
        producerPriority: Int,
        requestCompressionType: String?,
        durationMs: Long,
        onProgress: (Float) -> Unit,
        fingerprintTap: FingerprintDecodeTap?,
        tempoTap: TempoDecodeTap?,
    ): Result? {
        val resolver = AndroidPlaybackSourceResolver(context)
        // Every open below is one bounded call: a provider that never answers releases this thread at the
        // ceiling. The resolver itself is untouched; the bound sits here, at the measurement caller.
        val mime = when (val probe = openBounded<String?>("mime probe", displayName, producerPriority) { resolver.probeMimeType(uriString, requestMimeType) }) {
            is BoundedOutcome.Completed -> probe.value ?: return null
            is BoundedOutcome.Failed -> throw probe.error
            else -> return null
        }

        // DSD dispatch (measure-by-decimation arm; class KDoc). Both signals are checked BEFORE
        // any PCM pipeline is opened; this branch routes to measureDsd() instead of returning null.
        if (isDsdByMimeOrCompression(mime, requestCompressionType)) {
            return measureDsd(
                uriString, displayName, mime, durationMs, producerPriority, onProgress, fingerprintTap, tempoTap,
            )
        }

        val choice = DecoderSelectionPolicy.select(mime)

        // A pipeline built by a call the caller already left is closed on the pool thread and never published
        // (discardLate); the producer thread was never started, so the upstream is closed there too.
        val builtPipeline = when (
            val open = openBounded<BufferedSourcePipeline.Pipeline>(
                "pipeline open", displayName, producerPriority, discardLate = ::discardUnstartedPipeline,
            ) {
                when (choice) {
                    DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FLAC ->
                        resolver.createBufferedFlacPipeline(uriString, displayName, producerPriority = producerPriority)
                    DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG ->
                        resolver.createBufferedFfmpegPipeline(uriString, displayName, producerPriority = producerPriority)
                }
            }
        ) {
            is BoundedOutcome.Completed -> open.value
            is BoundedOutcome.Failed -> {
                if (open.error !is Exception) throw open.error
                VoxLog.e(TAG, "Loudness measurement pipeline open failed for $displayName: ${open.error.message}", open.error)
                return null
            }
            else -> return null
        }
        pipeline = builtPipeline

        if (cancelledFlag.get()) {
            // Never started: close the upstream and the endpoint, off this thread (a native close may block).
            calls.closeAsync("unstarted pipeline of $displayName") { discardUnstartedPipeline(builtPipeline) }
            return null
        }

        builtPipeline.producerThread.start()
        try {
            builtPipeline.readyLatch.await(2_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val source = builtPipeline.source
        val networkSourced = PrewarmController.isHttpUri(uriString)
        val result = runAccumulationLoop(
            source, displayName, durationMs, onProgress, fingerprintTap,
            networkSourced = networkSourced,
            decodeEnd = builtPipeline.upstream as? DecodeEndWitness,
            tempoTap = tempoTap?.takeIf { !networkSourced }
                ?.also { it.takeStatedLength(builtPipeline.upstream) },
        ) {
            quiesce(builtPipeline)
        }
        quiesce(builtPipeline)
        return result
    }

    /**
     * DSD measure-by-decimation arm. Reuses the existing decimation path verbatim — the SAME chain
     * `SessionCreationDispatcher.kt` (~:3855-3900, the cold-start DSD→PCM fallback)
     * wires for playback: [parseDsdHeader] →
     * [DsdStreamUtils.chooseDsdByteSource] → [DsdToPcmSource]. No second decimator
     * exists or is built here.
     *
     * Unlike the PCM arm, this method does not use a [BufferedSourcePipeline]
     * producer thread: [DsdToPcmSource] is itself a single-threaded, synchronous
     * [PcmFloatSource]. But the blocking work does not run on the
     * CALLING thread either: the header parse, the byte-source open and every
     * chunk read each run on a pool thread of this decoder's [calls] pool (at
     * `producerPriority`, taken for the call and restored by the pool), and the
     * calling thread only waits for them (bounded, and released at once on
     * cancel) and runs the accumulator over what they return. Each of them
     * holds one pool permit for the length of that one call.
     *
     * **`producerPriority` on the CALLING thread.**
     * The accumulator's own CPU work still runs on the calling thread
     * (a shared scanner/backfill worker), so [android.os.Process.setThreadPriority]
     * is applied to THIS thread for the duration of the arm, then restored to
     * whatever priority the thread held on entry: leaving it changed would
     * corrupt whatever the next coroutine dispatched onto the same physical
     * thread expects. Mirrors the house
     * `Process.getThreadPriority(Process.myTid())` save/restore idiom already
     * used at
     * [com.voxmachinaaudio.player.engine.session.PacedStreamingSession]
     * and its Heretical siblings.
     *
     * **Restore fallback.** If the priority
     * CAPTURE itself throws (the entry-time `getThreadPriority` call), there is no
     * genuine "prior value" to restore — the restore step falls back to
     * [android.os.Process.THREAD_PRIORITY_DEFAULT] rather than skipping the
     * restore entirely (a failed capture would otherwise silently leave
     * this shared worker thread pinned at `producerPriority` for the rest of its
     * lifetime, corrupting every subsequent coroutine dispatched onto it).
     *
     * @return null if the header cannot be parsed, the byte source cannot be
     *   opened, a bounded open or read passes its ceiling or is refused,
     *   cancellation fires, or the accumulator produces no measurable
     *   result — same null-contract as [measure]'s PCM arm ([endReason] says which).
     */
    private fun measureDsd(
        uriString: String,
        displayName: String,
        mime: String?,
        durationMs: Long,
        producerPriority: Int,
        onProgress: (Float) -> Unit,
        fingerprintTap: FingerprintDecodeTap? = null,
        tempoTap: TempoDecodeTap? = null,
    ): Result? {
        if (cancelledFlag.get()) return null

        // producerPriority applied to THIS (calling) thread for the entire
        // decimation-driving arm — header parse, byte-source open, decimator
        // construction, AND the accumulation loop, restored on every exit
        // path (method KDoc). This is a shared scanner/backfill worker
        // thread, never a one-shot producer thread the PCM arm can leave
        // altered for its whole lifetime, so the restore is load-bearing:
        // leaving the priority changed after this call returns would corrupt
        // whatever the next coroutine dispatched onto the same physical
        // thread expects.
        val savedPriority = try {
            android.os.Process.getThreadPriority(android.os.Process.myTid())
        } catch (_: Throwable) {
            null
        }
        try {
            try {
                android.os.Process.setThreadPriority(producerPriority)
            } catch (e: Exception) {
                VoxLog.e(TAG, "DSD arm setThreadPriority($producerPriority) failed for $displayName: ${e.message}", e)
            }

            // The header parse and the byte-source choice open streams and descriptors: each is one bounded call.
            // A byte source built by a call the caller already left is closed on the pool thread.
            val streamInfo = when (
                val parse = openBounded<com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo?>("DSD header parse", displayName, producerPriority) {
                    parseDsdHeader(
                        uriString = uriString,
                        displayName = displayName,
                        mimeType = mime,
                        openStream = { u -> context.contentResolver.openInputStream(android.net.Uri.parse(u)) },
                    )
                }
            ) {
                is BoundedOutcome.Completed -> parse.value ?: return null
                is BoundedOutcome.Failed -> {
                    if (parse.error !is Exception) throw parse.error
                    VoxLog.e(TAG, "Loudness DSD header parse failed for $displayName: ${parse.error.message}", parse.error)
                    return null
                }
                else -> return null
            }

            val dsdRate = streamInfo.dsdRate ?: return null

            val byteSource = when (
                val choose = openBounded<com.voxmachinaaudio.player.audio.dsd.DsdByteSource?>(
                    "DSD byte-source open", displayName, producerPriority,
                    discardLate = { late -> late?.close() },
                ) {
                    DsdStreamUtils.chooseDsdByteSource(
                        streamInfo = streamInfo,
                        streamFactory = { context.contentResolver.openInputStream(android.net.Uri.parse(uriString)) },
                        context = context,
                        uri = android.net.Uri.parse(uriString),
                    )
                }
            ) {
                is BoundedOutcome.Completed -> choose.value ?: return null
                is BoundedOutcome.Failed -> {
                    if (choose.error !is Exception) throw choose.error
                    VoxLog.e(TAG, "Loudness DSD byte-source open failed for $displayName: ${choose.error.message}", choose.error)
                    return null
                }
                else -> return null
            }

            if (cancelledFlag.get()) {
                calls.closeAsync("DSD byte source of $displayName") { byteSource.close() }
                return null
            }

            val intermediateRateHz = RegimeClassifier.selectDsdIntermediateRateHz(dsdRate)
            val decimatorSource = try {
                // The measurement decimates the declared stream and
                // no more - the DSF block pad (0x00, full-scale negative DC) must not reach the true-peak integration.
                // No hold is permitted here: this lane never joins; its loop sleeps and retries on a zero read and ends at the stall ceiling, on exhaustion or on cancel.
                val clamped = clampedAtDeclaredSamples(byteSource, streamInfo.sampleCountPerChannel)
                DsdToPcmSource(
                    dsdSource = clamped,
                    bitOrder = streamInfo.bitOrder,
                    targetOutputRateHz = intermediateRateHz,
                    decimatorFactory = dsdDecimatorFactory ?: ::bridgeDecimator,
                )
            } catch (e: Exception) {
                VoxLog.e(TAG, "Loudness DSD decimator open failed for $displayName: ${e.message}", e)
                calls.closeAsync("DSD byte source of $displayName") { byteSource.close() }
                return null
            }

            // Every chunk read is one bounded hand-off: a byte source that blocks releases the scan at the
            // read ceiling (the same ceiling as the zero-frame stall: 5 s local, 30 s http). The read runs on a pool
            // thread at producerPriority; this thread only waits. The byte-source close never blocks this thread, so a
            // measurement that completed is committed even if its close blocks.
            val networkSourced = PrewarmController.isHttpUri(uriString)
            val boundedSource = BoundedPcmFloatSource(
                inner = decimatorSource,
                pool = calls,
                ceilingNs = PacedStreamingSession.starvationTimeoutNsFor(networkSourced),
                cancelled = { cancelledFlag.get() },
                readPriority = producerPriority,
                label = "DSD decimator of $displayName",
                // Split close: the byte source on a stranded-close thread after an abandoned read (it unblocks a JVM
                // stream read, not a native one), else on the close lane; the native decimator inline when no read is
                // in flight, else by the stranded read's own thread on its return (BoundedPcmFloatSource KDoc).
                closeUnblock = decimatorSource::closeByteSource,
                closeLast = decimatorSource::closeDecimator,
            )
            val result = runAccumulationLoop(
                boundedSource, displayName, durationMs, onProgress, fingerprintTap,
                networkSourced = networkSourced,
                tempoTap = tempoTap?.takeIf { !networkSourced }?.also {
                    it.takeStatedLength(streamInfo.sampleCountPerChannel, streamInfo.sampleRateHz.toLong())
                },
            ) {
                boundedSource.close()
            }
            boundedSource.close()
            return result?.copy(decimationDerived = true)
        } finally {
            // Priority-restore asymmetry. A capture
            // FAILURE (savedPriority == null, the getThreadPriority call above threw) must
            // still restore SOMETHING, not silently skip the restore entirely: skipping
            // would leave this shared scanner/backfill worker thread pinned at
            // producerPriority indefinitely — corrupting whatever the NEXT coroutine
            // dispatched onto the same physical thread expects, exactly the hazard this
            // whole save/restore exists to prevent. android.os.Process.THREAD_PRIORITY_DEFAULT
            // (0) is the correct fallback baseline: it is the nice value any Kotlin
            // coroutine worker thread runs at absent an explicit prior elevation/demotion,
            // so restoring to it is the closest available approximation of "what this
            // thread's priority was" when the genuine prior value could not be captured.
            val restoreTarget = savedPriority ?: android.os.Process.THREAD_PRIORITY_DEFAULT
            try {
                android.os.Process.setThreadPriority(restoreTarget)
            } catch (e: Exception) {
                VoxLog.e(TAG, "DSD arm setThreadPriority restore failed for $displayName: ${e.message}", e)
            }
        }
    }

    /**
     * Shared accumulate-loop — the PCM arm ([measure]) and
     * the DSD arm ([measureDsd]) drive one [LoudnessAccumulator] loop
     * implementation (same slice sizing, same [com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver]
     * progress functions, same cancellation check ordering).
     *
     * @param onCancelledQuiesce Invoked at the null exits that happen inside the
     *   loop: a cancel observed between slices, the zero-frame stall, a bounded
     *   read that ended without a frame count (ceiling, refusal or cancel), and
     *   a decode exception. It is not invoked on normal completion, nor on the
     *   final cancel check or a null accumulator result after the loop. Both
     *   callers ALSO run their own post-loop quiesce on every path after this
     *   function returns, so on those exits the quiesce runs twice (the DSD
     *   arm's bounded source close and the PCM arm's
     *   [BufferedSourcePipeline.Pipeline.stopAndJoin] are each safe to repeat).
     * @param networkSourced Selects the zero-frame stall ceiling
     *   ([PacedStreamingSession.starvationTimeoutNsFor]: 30 s network, 5 s otherwise). The DSD arm builds its
     *   bounded-read ceiling from the same function of the same flag; the PCM arm's reads are not pool reads. This
     *   loop sets [endReason] at its own exits (CANCELLED, STALLED, REJECTED, FAILED, MEASURED); the [measure]
     *   wrapper is authoritative for early returns and throws, classifying cancel-first.
     * @param fingerprintTap See [measure]'s own KDoc + [FingerprintDecodeTap]'s contract. Every call
     *   into it below is wrapped in its own `try/catch` — a tap failure is
     *   logged and discarded, never allowed to alter this loop's return
     *   value or control flow (the loudness measurement's own behavior is
     *   byte-for-byte identical whether or not a tap is supplied).
     *
     * Exposed `internal` rather than `private` — mirrors [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor]'s
     * own established "expose `internal` purely so a focused test suite can
     * drive this predicate/loop directly" idiom (that object's
     * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.isThermallyHalted]/
     * [com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor.backfillWorkerCeiling]
     * KDocs state the identical rationale). [measure]/[measureDsd] open a
     * real Android decode pipeline neither Robolectric nor a plain JVM unit
     * test can drive (native `.so` boundary — see
     * [LoudnessMeasurementDecoderDsdDecimationTest]'s own documented
     * ceiling), so this is the only seam through which the fingerprint-tap
     * threading contract (exactly-once `onStart`/`onEnd` on every exit path;
     * loudness [Result] unaffected by tap presence) can be proven against
     * the REAL, unmodified loop body with a synthetic [PcmFloatSource] —
     * no logic here changes to accommodate the wider visibility.
     */
    internal fun runAccumulationLoop(
        source: PcmFloatSource,
        displayName: String,
        durationMs: Long,
        onProgress: (Float) -> Unit,
        fingerprintTap: FingerprintDecodeTap? = null,
        networkSourced: Boolean = false,
        decodeEnd: DecodeEndWitness? = null,
        tempoTap: TempoDecodeTap? = null,
        onCancelledQuiesce: () -> Unit,
    ): Result? {
        val sliceFrames = maxOf(1, source.sampleRateHz * SLICE_MS / 1000)
        val accumulator = LoudnessAccumulator(
            channelCount = source.channelCount,
            sampleRateHz = source.sampleRateHz,
            // The low-band scan scalars ride every loudness measurement, at the
            // source rate (a DSD source at the production decimator's rate), on the same blocks and gate.
            measureLowBand = true,
        )
        val readBuf = FloatArray(sliceFrames * source.channelCount)

        // Same denominator/fraction side-effect-free
        // functions AssayDecodeDriver uses, reused rather than re-derived
        // (class KDoc).
        val totalFrames = com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver
            .totalFramesFor(durationMs, source.sampleRateHz)
        var framesReadTotal = 0L

        // Stall fuse: set on the first zero read, reset on any read > 0.
        // A null start, not 0, is the unset sentinel: an injected or monotonic clock may legitimately read 0.
        val stallCeilingNs = PacedStreamingSession.starvationTimeoutNsFor(networkSourced)
        var zeroReadStartNs: Long? = null

        rideAlong(fingerprintTap, "fingerprintTap.onStart", displayName) { it.onStart(source.sampleRateHz, source.channelCount) }
        rideAlong(tempoTap, "tempoTap.onStart", displayName) { it.onStart(source.sampleRateHz, source.channelCount) }

        // The native meter, when one is built, runs the accumulation on the coefficients the Kotlin
        // meter above already designed, and that Kotlin meter scores its raw state. A local of this thread alone: created inside
        // the outer `try`, destroyed in its `finally` (every exit: measured, cancelled, stalled, rejected, thrown) after the
        // result has been copied out.
        var nativeMeter: NativeLoudnessScanMeter? = null

        // Wraps the entire remaining decode body so fingerprintTap.onEnd()
        // fires exactly once, on EVERY exit path (normal completion,
        // mid-loop cancellation, or a caught decode exception) — a `finally`
        // rather than a call at each of the four return sites below, so a
        // future return site added to this method can never forget it
        // (FingerprintDecodeTap KDoc: "always gets a terminal call").
        try {
        try {
            nativeMeter = NativeLoudnessScanMeter.createOrNull(scanMeterNative, accumulator, source.sampleRateHz, sliceFrames)
            while (true) {
                if (cancelledFlag.get()) {
                    endReason = MeasureEndReason.CANCELLED
                    onCancelledQuiesce()
                    return null
                }

                val framesRead = source.readInterleaved(readBuf, sliceFrames)
                if (framesRead > 0) {
                    zeroReadStartNs = null
                    val meter = nativeMeter
                    if (meter != null) meter.accumulate(readBuf, framesRead) else accumulator.accumulate(readBuf, framesRead)
                    framesReadTotal += framesRead
                    rideAlong(fingerprintTap, "fingerprintTap.onSlice", displayName) { it.onSlice(readBuf, framesRead) }
                    rideAlong(tempoTap, "tempoTap.onSlice", displayName) { it.onSlice(readBuf, framesRead) }
                } else if (source.isExhausted) {
                    break
                } else {
                    // Transient starvation (the ring buffer momentarily has
                    // nothing to hand back, producer not yet exhausted): back off
                    // with a plain blocking sleep. A zero-backoff spin against
                    // `readInterleaved` returning 0 would burn a full core on this
                    // consumer thread and is indistinguishable from useful work to any
                    // CPU governor/thermal reading. Mirrors the SAME `Thread.sleep(1)` idiom
                    // [com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline]'s
                    // own producer loop uses for its "frames == 0, transient starvation —
                    // retry" branch — a plain blocking sleep,
                    // not `kotlinx.coroutines.delay`, because this loop runs
                    // synchronously on a plain (non-suspend) worker/producer
                    // thread, the same shape that file's loop runs on.
                    val now = nanoTime()
                    val startNs = zeroReadStartNs ?: now.also { zeroReadStartNs = it }
                    if (now - startNs >= stallCeilingNs) {
                        android.util.Log.e(TAG, "Loudness decode stalled for $displayName: zero frames past the ceiling; ending")
                        endReason = if (cancelledFlag.get()) MeasureEndReason.CANCELLED else MeasureEndReason.STALLED
                        onCancelledQuiesce()
                        return null
                    }
                    Thread.sleep(1)
                }

                if (totalFrames != null) {
                    val fraction = com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver
                        .progressFraction(framesReadTotal, totalFrames)
                    if (fraction != null) onProgress(fraction)
                }
            }
        } catch (e: BoundedCallException) {
            // A bounded read ended without a frame count: a ceiling is a stall, a full pool is no verdict on the
            // track, and a cancel or interrupt is a cancel (the flag is set so the wrapper reads it first).
            endReason = when {
                e is BoundedCallException.Cancelled -> {
                    cancelledFlag.set(true)
                    MeasureEndReason.CANCELLED
                }
                cancelledFlag.get() -> MeasureEndReason.CANCELLED
                e is BoundedCallException.Rejected -> MeasureEndReason.REJECTED
                else -> {
                    android.util.Log.e(TAG, "Loudness decode read stalled for $displayName: a read passed its ceiling; ending")
                    MeasureEndReason.STALLED
                }
            }
            onCancelledQuiesce()
            return null
        } catch (e: Exception) {
            VoxLog.e(TAG, "Loudness decode loop failed for $displayName: ${e.message}", e)
            endReason = if (cancelledFlag.get()) MeasureEndReason.CANCELLED else MeasureEndReason.FAILED
            onCancelledQuiesce()
            return null
        }

        if (cancelledFlag.get()) {
            endReason = MeasureEndReason.CANCELLED
            return null
        }
        // A decoder that ended where a decoded frame changed shape did not
        // decode the whole file: FAILED.
        if (decodeEnd?.endedAtShapeChange == true) {
            endReason = MeasureEndReason.FAILED
            return null
        }

        val finished = nativeMeter?.finish() ?: accumulator.finish()
        val lufs = finished.integratedLoudnessLufs ?: run { endReason = MeasureEndReason.FAILED; return null }
        val truePeak = finished.truePeakDbtp ?: run { endReason = MeasureEndReason.FAILED; return null }
        endReason = MeasureEndReason.MEASURED
        return Result(integratedLufs = lufs, truePeakDbtp = truePeak, lowBand = finished.lowBand)
        } finally {
            try {
                nativeMeter?.close()
            } finally {
                rideAlong(fingerprintTap, "fingerprintTap.onEnd", displayName) { it.onEnd() }
                rideAlong(tempoTap, "tempoTap.onEnd", displayName) { it.onEnd() }
            }
        }
    }

    /** One isolated call into a ride-along tap: a failure is logged and discarded. */
    private inline fun rideAlong(
        tap: FingerprintDecodeTap?,
        call: String,
        displayName: String,
        block: (FingerprintDecodeTap) -> Unit,
    ) {
        if (tap == null) return
        try {
            block(tap)
        } catch (e: Exception) {
            VoxLog.e(TAG, "$call failed for $displayName (ride-along, loudness unaffected): ${e.message}", e)
        }
    }

    /**
     * One blocking open as a bounded call through [BoundedCallPool.call] at the one open ceiling
     * ([OPEN_CEILING_NS], the network ceiling), measured from the moment the task starts; the cancel flag is read
     * between wait slices. The task runs on a pool thread at [priority]. For the outcomes that carry no result this
     * sets the decoder's state and returns the outcome for the caller to turn into a null return:
     * [BoundedOutcome.TimedOut] is STALLED (charged by the arm unless its volume is absent),
     * [BoundedOutcome.Rejected] is REJECTED (no verdict: uncharged, skipped), [BoundedOutcome.Cancelled] sets the cancel
     * flag so the wrapper classifies it CANCELLED (an interrupt of the waiting thread is a cancel).
     * [BoundedOutcome.Completed] and [BoundedOutcome.Failed] are returned untouched.
     */
    private fun <T> openBounded(
        label: String,
        displayName: String,
        priority: Int,
        discardLate: (T) -> Unit = {},
        task: () -> T,
    ): BoundedOutcome<T> {
        val outcome = calls.call(
            ceilingNs = OPEN_CEILING_NS,
            cancelled = { cancelledFlag.get() },
            discardLate = discardLate,
            threadPriority = priority,
        ) { task() }
        when (outcome) {
            BoundedOutcome.TimedOut -> {
                android.util.Log.e(TAG, "Loudness $label stalled for $displayName: no return within the open ceiling; ending")
                endReason = MeasureEndReason.STALLED
            }
            BoundedOutcome.Rejected -> {
                android.util.Log.w(TAG, "Loudness $label for $displayName not tried: the bounded-call pool refused it")
                endReason = MeasureEndReason.REJECTED
            }
            BoundedOutcome.Cancelled -> cancelledFlag.set(true)
            else -> Unit
        }
        return outcome
    }

    private fun quiesce(p: BufferedSourcePipeline.Pipeline) {
        try {
            p.stopAndJoin()
        } catch (e: Exception) {
            VoxLog.e(TAG, "Loudness measurement pipeline quiesce failed: ${e.message}", e)
        }
        try {
            p.source.close()
        } catch (_: Exception) {
        }
    }

    /** Finalized measurement — the two loudness fields [LoudnessMeasurementEntity] stores,
     *  provenance and the low-band scan scalars ([lowBand]). */
    data class Result(
        val integratedLufs: Double,
        val truePeakDbtp: Double,
        /**
         * True when this measurement was derived from a decimated DSD stream
         * rather than a native PCM decode. Callers that
         * surface measurement provenance (e.g. a coverage/diagnostics
         * witness) must
         * disclose this flag rather than presenting the LUFS/true-peak values
         * as an undifferentiated claim. `false` for every PCM-arm measurement —
         * [LoudnessMeasurementEntity] itself carries no such column.
         */
        val decimationDerived: Boolean = false,
        /**
         * The scan scalars of the low band, measured on the same pass. Non-null on every
         * measurement this class returns; a default of null keeps a test double that builds a [Result] by hand
         * honest about not having measured them.
         */
        val lowBand: com.voxmachinaaudio.player.audio.assay.LowBandScanSeries.LowBandScalars? = null,
    )
}

/**
 * Why a [LoudnessMeasurementDecoder.measure] ended. [MEASURED] pairs with a result; the other four pair with null.
 * [CANCELLED] is never a failure; [STALLED] (zero frames and no end-of-stream past the ceiling, or an open or read that
 * did not return within its ceiling) and [FAILED] are. [REJECTED] (the bounded-call pool had no free permit, so
 * the open or read was never tried) is no verdict on the track: a caller charges nothing and skips it for this pass.
 */
internal enum class MeasureEndReason { MEASURED, CANCELLED, STALLED, FAILED, REJECTED }
