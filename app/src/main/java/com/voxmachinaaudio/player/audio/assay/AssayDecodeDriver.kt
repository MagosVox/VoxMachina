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

package com.voxmachinaaudio.player.audio.assay

import android.content.Context
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.decode.DecoderSelectionPolicy
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.loudness.BoundedCallPool
import com.voxmachinaaudio.player.data.loudness.BoundedOutcome
import com.voxmachinaaudio.player.data.loudness.discardUnstartedPipeline
import com.voxmachinaaudio.player.engine.queue.PrewarmController
import com.voxmachinaaudio.player.common.DecodeEndWitness
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Clock-decoupled, audio-subordinate background decode driver for the
 * source assay.
 *
 * **EI4 (no second decoder):** opens a **second, independent** decode
 * pipeline via [AndroidPlaybackSourceResolver.createBufferedFlacPipeline] /
 * [AndroidPlaybackSourceResolver.createBufferedFfmpegPipeline] — the exact
 * same factory methods [com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackOrchestrator]
 * uses for the live playback path. No hand-rolled decoder. The concurrent
 * second-instance case is architecturally safe (per-instance
 * `HandleRegistry` + per-handle mutex + `thread_local` error state + each
 * open detaching its own FD — see `flac_decoder_jni.cpp`).
 *
 * **EI1/EI9 (subordination + throttle):** runs on the calling thread (the
 * Charta's dedicated assay thread, or the Share decode's pooled IO thread; see
 * [run]) as the consumer and on its own producer thread, both set to a
 * **foreground-cpuset nice** ([ASSAY_THREAD_NICE], +5) — well below the playback producer's
 * `-18` and the pacing loop's `-19` by CFS weight, so audio preempts on
 * every core, but NOT banished to the background cpuset's little cores.
 * (not the earlier [android.os.Process.THREAD_PRIORITY_BACKGROUND]
 * model: the background cpuset throttled the FFT-heavy decode below
 * real-time even on pause — see [ASSAY_THREAD_NICE] KDoc; the EI1 axis is
 * reopened for an on-device re-witness during playback.) Reads are pulled
 * from the pipeline's ring-buffer source in bounded ~80ms slices with a
 * [Thread.yield] between slices — the chunked/yielding throttle the
 * is mandatory (nice ordering alone is fairness, not
 * hard-RT; the yield gives the scheduler explicit slack). The loop sleeps
 * 1 ms only when a read returns zero frames before end of stream, as the
 * loudness scan's loop does.
 *
 * **EI5 (lifetime):** the driver is cancellable via [cancel] — the caller
 * (the [PlaybackViewModel][com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]
 * assay cache owner) calls this on track change; the Share card's decode never
 * cancels its driver and finishes on the song the card was struck for. [cancel] quiesces the
 * assay's own pipeline ([BufferedSourcePipeline.Pipeline.stopAndJoin])
 * before returning, so a subsequent track's session-creation native init
 * never races against this decode's native teardown. The one exception
 * is a pipeline that was built but never
 * started because the cancel was observed right after the open has no
 * producer thread to join; its upstream and endpoint are closed
 * ASYNCHRONOUSLY on [BoundedCallPool]'s close lane, so [run] may return
 * before that close has finished. An open still blocked when the cancel
 * arrives is abandoned the same way (its pool thread returns, or not, on its own).
 *
 * **Concurrent-decode resource cap.**
 * **One active decode at a time; superseded generations bail at the gate.**
 * The generation-counter machinery in `PlaybackViewModel` bounds which
 * generation's *result* is publishable, but does not by itself bound how
 * many decode threads can be transiently *alive* — each holding an open FD
 * + native decoder handle — during a rapid dismiss/skip/re-summon sequence
 * faster than the ~80ms slice + up to 500ms `stopAndJoin` teardown window.
 * [gate] closes that gap: [run] acquires [gate]'s single permit **before**
 * [openPipeline] — so a decode attempt that is parked waiting for the
 * permit, or superseded before it acquires one, holds no FD and no native
 * handle, only its own stack. [isSuperseded] is re-checked immediately after
 * acquiring the permit; a superseded attempt releases the permit and exits
 * without opening a pipeline. See [AssayDecodeGate] KDoc for the full
 * mechanism rationale.
 *
 * Not reused across tracks — one driver instance per assay decode attempt.
 *
 * @param gate The single-permit resource gate shared across all decode
 *   attempts — production passes [AssayDecodeGate.shared], the one
 *   process-wide instance (the Charta's decode and the Share card's alike), so
 *   the cap is enforced across generations, view models and callers, not
 *   merely within a single driver's lifetime.
 * @param isSuperseded Returns true if this driver's generation is no longer
 *   the live one of record. Checked at the gate (after permit acquisition,
 *   before [openPipeline]) so a superseded attempt never opens an FD.
 * @param onProgress Invoked once per
 *   ~[SLICE_MS] decode slice with the current fraction complete, clamped to
 *   `[0.0, 0.99]` (never 1.0 before the caller observes `sealed`, per RI3/EI2).
 *   Only ever reached from the PCM decode loop in [runGated] — never invoked
 *   for a DSD source (that branch returns before any loop iteration, RI5) and
 *   never invoked at all if no valid denominator exists ([totalFramesFor]
 *   returns null — RI5). Gated on [isSuperseded] immediately before each
 *   emission (RI6) — a driver whose generation has already been superseded
 *   never fires a late slice's fraction. Off-audio-thread: this callback runs
 *   on the assay's own +5-nice decode thread (RI2), same as the rest of
 *   [runGated]'s loop body. The default no-op keeps every existing call site
 *   ([run]'s prior callers) source-compatible.
 */
internal class AssayDecodeDriver(
    private val context: Context,
    private val song: Song,
    private val gate: AssayDecodeGate,
    private val isSuperseded: () -> Boolean = { false },
    private val onProgress: (Float) -> Unit = {},
    /** Monotonic clock for the zero-frame stall ceiling; injectable so a test runs in milliseconds. */
    private val nanoTime: () -> Long = System::nanoTime,
    /** Test seam: when non-null, replaces [openPipeline]'s resolver path. Production passes null. */
    private val openPipelineOverride: (() -> BufferedSourcePipeline.Pipeline?)? = null,
    /**
     * The bounded-call pool: the assay's blocking opens (the pipeline open and the
     * DSD header probe) release this thread at the open ceiling or on cancel, so an assay always reaches the `finally`
     * that calls `assayFinished`. Injectable for tests.
     */
    private val calls: BoundedCallPool = BoundedCallPool.shared,
) {
    companion object {
        private const val TAG = "AssayDecodeDriver"

        /** Ceiling for every open: the network ceiling, [PacedStreamingSession.starvationTimeoutNsFor] (as the loudness decoder's opens). */
        private val OPEN_CEILING_NS = PacedStreamingSession.starvationTimeoutNsFor(true)

        /** Bounded read slice, in milliseconds of audio, per throttle
         *  iteration ("~50-100ms of audio"). */
        private const val SLICE_MS = 80

        /**
         * Foreground-cpuset nice value for the assay decode — applied to BOTH
         * the producer (the actual FLAC/FFmpeg decode, via [openPipeline]'s
         * `producerPriority`) and this consumer thread (via
         * [android.os.Process.setThreadPriority] in [runGated]).
         *
         * **Deliberately NOT [android.os.Process.THREAD_PRIORITY_BACKGROUND]
         * (+10).** That value crosses Android's `SP_BACKGROUND` threshold and
         * moves the thread into the restricted background `cpuset` (little
         * cores only, ~5% cpu.shares) — a restriction enforced regardless of
         * whether audio is playing. The field-witnessed consequence:
         * the assay ran *slower than real-time even on pause*, big cores idle,
         * because the per-slice FFT/K-weighting load was pinned to a
         * throttled little core. The time-domain metrics alone were cheap enough
         * to hide it.
         *
         * A mild positive nice (+5) keeps the thread in the **foreground
         * cpuset** (all cores available) while remaining well below the live
         * audio path: the pacing loop runs at -19 and the playback producer at
         * -18, whose CFS weights dwarf this thread's (~40:1+), so audio
         * preempts decisively on every core it wants. EI1/EI9 subordination now
         * rests on **nice ordering**, not cpuset banishment — this reopens the
         * EI1 axis and requires a fresh on-device witness during active
         * playback (carried EI1 obligation).
         *
         * Not a named [android.os.Process] constant: the only named value
         * between DEFAULT (0) and BACKGROUND (+10) is LESS_FAVORABLE (a +1
         * *delta*, not an absolute). +5 is chosen as the midpoint — clearly
         * below the UI/default band (0) so a decode never janks the frame
         * thread, clearly above BACKGROUND's cpuset cliff.
         */
        private const val ASSAY_THREAD_NICE = 5

        /**
         * Pure-function denominator
         * computation, extracted so it is unit-testable in isolation from the
         * decode loop.
         *
         * **Honest hybrid:** the numerator
         * ([framesReadTotal] in the decode loop) is decoder-witnessed frames;
         * this denominator is `durationMs` (MediaStore/tag metadata) ×
         * `sampleRateHz` (the assay's own opened [BufferedSourcePipeline.Pipeline.source]
         * rate — the exact field [runGated] already uses for `sliceFrames`,
         * **not** [Song.sampleRate] which is nullable and not decoder-witnessed,
         * and **not** any live-playback-session rate). Units are frames: a
         * duration in ms times a rate in Hz, divided by 1000ms/s.
         *
         * @return null when either input cannot support a meaningful estimate
         *   (`durationMs <= 0` or `sampleRateHz <= 0`) — RI5's dual
         *   divide-by-zero / false-progress guard. Callers must treat null as
         *   "no denominator, do not emit progress," not "denominator is zero."
         */
        internal fun totalFramesFor(durationMs: Long, sampleRateHz: Int): Long? {
            if (durationMs <= 0L || sampleRateHz <= 0) return null
            return durationMs * sampleRateHz / 1000L
        }

        /**
         * Pure-function progress
         * fraction: `framesReadTotal / totalFrames`, clamped to `[0.0, 0.99]`
         * (RI3 — never reaches 1.0 before the caller observes `sealed`; the UI
         * snaps to complete on seal instead). Monotone by construction as long
         * as the caller passes a monotonically-increasing `framesReadTotal`
         * (the decode loop's own accumulator never regresses — see
         * [runGated]'s `framesReadTotal` comment).
         *
         * @return null when [totalFrames] is null or non-positive (mirrors
         *   [totalFramesFor]'s null contract — a caller with no denominator
         *   must never synthesize a fraction).
         */
        internal fun progressFraction(framesReadTotal: Long, totalFrames: Long?): Float? {
            if (totalFrames == null || totalFrames <= 0L) return null
            return (framesReadTotal.toFloat() / totalFrames.toFloat()).coerceIn(0f, 0.99f)
        }
    }

    private val cancelled = AtomicBoolean(false)
    @Volatile private var pipeline: BufferedSourcePipeline.Pipeline? = null

    /**
     * Request cancellation. Idempotent. If a decode is in flight, the
     * decode loop observes this at the next slice boundary (at most one
     * slice's worth of frames late) and quiesces the pipeline's producer
     * thread via [BufferedSourcePipeline.Pipeline.stopAndJoin] before
     * [run] returns — so by the time [run] returns after a [cancel], the
     * assay's native decoder handle is guaranteed closed (no teardown/init
     * race against an incoming track's session creation — EI5). The exception
     * is a pipeline that was built but never started (the cancel landed right
     * after the open): it is closed asynchronously, so [run] can return before
     * that close completes.
     */
    fun cancel() {
        cancelled.set(true)
    }

    /**
     * Run the assay decode to completion (or cancellation) on the calling
     * thread. The Charta starts this on its own dedicated thread; the Share job
     * runs it on a pooled IO thread and restores
     * that thread's prior priority afterwards. [runGated]
     * lowers the calling thread to [ASSAY_THREAD_NICE] (+5, foreground-cpuset) internally
     * and never restores it — this function does not spawn a thread itself, it assumes it is
     * running on a thread whose priority its caller owns (mirrors the composability of
     * [BufferedSourcePipeline.wrap]'s producer-thread body). See the class
     * KDoc and [ASSAY_THREAD_NICE] for why the retired
     * [android.os.Process.THREAD_PRIORITY_BACKGROUND] model was replaced.
     *
     * @return A sealed [AssayResult] on successful full-stream decode,
     *   or null if cancelled, superseded, or the source could not be
     *   opened/decoded. Never returns a partially-sealed result —
     *   [AssayResult.sealed] is only ever true on the returned value, never
     *   observable mid-decode (EI2).
     */
    fun run(): AssayResult? {
        // Concurrent-decode resource cap:
        // acquire the single decode permit BEFORE any resource-holding work
        // (FD open, native decoder handle, header probe). A decode attempt
        // parked here holds only its own stack — no FD, no handle. Blocks
        // this background thread only, never the main thread (see
        // AssayDecodeGate KDoc — acquire() must never be called from main).
        val permit = gate.acquire()
        try {
            // Re-check supersession at the gate, immediately after acquiring
            // the permit and before opening anything. A generation that was
            // superseded while parked waiting for the permit consumes
            // nothing beyond the wait itself.
            if (isSuperseded() || cancelled.get()) return null

            return runGated()
        } finally {
            permit.release()
        }
    }

    /**
     * The resource-holding body of [run] — everything that may open an FD
     * or a native decoder handle. Only ever called while [gate]'s single
     * permit is held (see [run]).
     */
    private fun runGated(): AssayResult? {
        // DSD entry requirement: PCM-idiom
        // Tier-1 fields are meaningless for 1-bit DSD. Withhold full decode;
        // report format/rate only via a header-only probe (no PCM decode,
        // no native DSD bridge). See AssayDsdFormatLabel KDoc.
        if (song.isDsd) {
            if (cancelled.get()) return null
            // The header probe opens a stream: a bounded call (I22). A probe that does not return, is rejected or is
            // cancelled leaves the label null, exactly as a probe that fails does.
            val label = when (val probe = calls.call<String?>(OPEN_CEILING_NS, { cancelled.get() }) { AssayDsdFormatLabel.derive(context, song) }) {
                is BoundedOutcome.Completed -> probe.value
                is BoundedOutcome.Failed -> {
                    if (probe.error !is Exception) throw probe.error
                    null
                }
                else -> {
                    android.util.Log.e(TAG, "Assay DSD header probe for ${song.title} ended without a label: $probe")
                    null
                }
            }
            if (cancelled.get()) return null
            return AssayResult(
                sealed = true,
                isDsd = true,
                postDecimation = false,
                dsdFormatLabel = label,
            )
        }

        // The open is one bounded call: a provider that never answers releases this thread at the open
        // ceiling, so the assay ends and the caller's `finally` runs `assayFinished`. A pipeline built by a call this
        // thread already left is closed on the pool thread and never published. A pool that is full or a ceiling that
        // passes ends the assay with a null result, as an open failure does.
        val builtPipeline = when (
            val open = calls.call<BufferedSourcePipeline.Pipeline?>(
                OPEN_CEILING_NS, { cancelled.get() }, discardLate = { late -> late?.let(::discardUnstartedPipeline) },
            ) { openPipeline() }
        ) {
            is BoundedOutcome.Completed -> open.value ?: return null
            is BoundedOutcome.Failed -> {
                if (open.error !is Exception) throw open.error
                VoxLog.e(TAG, "Assay pipeline open failed for ${song.title}: ${open.error.message}", open.error)
                return null
            }
            else -> {
                android.util.Log.e(TAG, "Assay pipeline open for ${song.title} ended without a pipeline: $open")
                return null
            }
        }
        pipeline = builtPipeline

        if (cancelled.get()) {
            // Never started: close the upstream and the endpoint, off this thread (a native close may block).
            calls.closeAsync("unstarted assay pipeline of ${song.title}") { discardUnstartedPipeline(builtPipeline) }
            return null
        }

        // Subordinate this consumer thread to a foreground-cpuset nice — well
        // below the playback producer (-18) and pacing loop (-19) by nice
        // weight, but NOT banished to the background cpuset's little cores.
        // EI1 (nice-ordering subordination — see ASSAY_THREAD_NICE KDoc for
        // why THREAD_PRIORITY_BACKGROUND was retired here).
        android.os.Process.setThreadPriority(ASSAY_THREAD_NICE)

        builtPipeline.producerThread.start()
        // Await minimum buffering the same way the playback path does —
        // bounded wait, not indefinite (mirrors OneFilePlaybackOrchestrator
        // usage pattern for BufferedSourcePipeline.Pipeline.readyLatch).
        try {
            builtPipeline.readyLatch.await(2_000, java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val source = builtPipeline.source
        val sliceFrames = maxOf(1, source.sampleRateHz * SLICE_MS / 1000)

        // Denominator computed
        // here, immediately after readyLatch, using the assay's own opened
        // source.sampleRateHz — the same decoder-witnessed rate sliceFrames
        // above already uses. song.durationMs is the constructor's Song param
        // (non-null Long, metadata-sourced). Null → no valid denominator →
        // onProgress is never invoked below (RI5 fallback: cog-only, no bar).
        val totalFrames = totalFramesFor(song.durationMs, source.sampleRateHz)

        val channelCount = source.channelCount
        val containerBits = source.sourceBitDepth.let { if (it in 1..32) it else 24 }
        val accumulator = AssayMetricsAccumulator(
            channelCount = channelCount,
            containerBitDepth = containerBits,
            sampleRateHz = source.sampleRateHz,
        )
        val readBuf = FloatArray(sliceFrames * channelCount)

        var framesReadTotal = 0L
        // Stall fuse: set on the first zero read, reset on any read > 0.
        // A source that yields zero frames and no end-of-stream past the ceiling ends the assay as a null result,
        // so an assay cannot hold the broker's slot (and with it every scan) for the process life.
        val stallCeilingNs = PacedStreamingSession.starvationTimeoutNsFor(PrewarmController.isHttpUri(song.uri))
        // (a null start, not 0, is the unset sentinel: an injected or monotonic clock may legitimately read 0)
        var zeroReadStartNs: Long? = null
        try {
            while (true) {
                if (cancelled.get()) {
                    quiescePipeline(builtPipeline)
                    return null
                }

                val framesRead = source.readInterleaved(readBuf, sliceFrames)
                if (framesRead > 0) {
                    zeroReadStartNs = null
                    accumulator.accumulate(readBuf, framesRead)
                    framesReadTotal += framesRead
                } else if (source.isExhausted) {
                    break
                } else {
                    // Transient starvation — the producer hasn't caught up yet. Past the ceiling the stall is
                    // terminal; below it the loop backs off 1 ms. An interrupt during the backoff ends the
                    // assay without a result.
                    val now = nanoTime()
                    val startNs = zeroReadStartNs ?: now.also { zeroReadStartNs = it }
                    if (now - startNs >= stallCeilingNs) {
                        android.util.Log.e(TAG, "Assay decode stalled for ${song.title}: zero frames past the ceiling; ending")
                        quiescePipeline(builtPipeline)
                        return null
                    }
                    try {
                        Thread.sleep(1)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        quiescePipeline(builtPipeline)
                        return null
                    }
                }

                // Per-slice progress emission, PCM loop only (never reached by
                // the DSD branch above, which returns before this loop — RI5).
                // isSuperseded() is re-checked immediately before the emission
                // — the source-side half of RI6's generation gate (the VM adds
                // the belt-and-suspenders publish-side gen-check on top). Only
                // a Float ever crosses onProgress (RI7/EI2) — never AssayResult.
                if (totalFrames != null && !isSuperseded()) {
                    val fraction = progressFraction(framesReadTotal, totalFrames)
                    if (fraction != null) {
                        onProgress(fraction)
                    }
                }

                // Chunked/yielding throttle (EI9): a bounded slice, then a
                // yield to the scheduler. No sleep per slice; the +5 nice on
                // the foreground cpuset orders this below audio.
                Thread.yield()
            }
        } catch (e: Exception) {
            VoxLog.e(TAG, "Assay decode loop failed for ${song.title}: ${e.message}", e)
            quiescePipeline(builtPipeline)
            return null
        }

        quiescePipeline(builtPipeline)

        if (cancelled.get()) return null
        // A decoder that ended where a decoded frame changed shape did not
        // decode the whole file; the assay ends without a result, as a failed decode does.
        if ((builtPipeline.upstream as? DecodeEndWitness)?.endedAtShapeChange == true) return null

        val snap = accumulator.finish()
        return AssayResult(
            sealed = true,
            isDsd = false,
            postDecimation = false,
            dsdFormatLabel = null,
            effectiveBitDepthStrict = snap.effectiveBitDepthStrict,
            effectiveBitDepthFloor = snap.effectiveBitDepthFloor,
            monoInStereo = snap.monoInStereo,
            outOfPhase = snap.outOfPhase,
            clippedSampleCount = snap.clippedSampleCount,
            longestClippedRunSamples = snap.longestClippedRunSamples,
            dcOffsetPerChannel = snap.dcOffsetPerChannel,
            peakLinear = snap.peakLinear,
            rmsLinear = snap.rmsLinear,
            crestFactor = snap.crestFactor,
            leadingSilenceFrames = snap.leadingSilenceFrames,
            trailingSilenceFrames = snap.trailingSilenceFrames,
            interChannelCorrelation = snap.interChannelCorrelation,
            framesDecoded = snap.framesDecoded,
            // Tier-2 spectral/loudness fields. PCM sources only
            // (the DSD branch above returns before reaching here — see the
            // DSD-withhold note on AssayResult's Tier-2 KDoc).
            spectralEdgeHz = snap.spectralEdgeHz,
            spectralEdgeFloorDbfs = snap.spectralEdgeFloorDbfs,
            noiseFloorDbfs = snap.noiseFloorDbfs,
            integratedLoudnessLufs = snap.integratedLoudnessLufs,
            loudnessRangeLu = snap.loudnessRangeLu,
            truePeakDbtp = snap.truePeakDbtp,
        )
    }

    /**
     * Open a second, independent [BufferedSourcePipeline.Pipeline] for [song]
     * (the playing track for the Charta, the tapped track for Share) — reusing exactly the resolver + decoder-
     * selection path the live playback session uses (EI4). Opens its own
     * FD (see [com.voxmachinaaudio.player.audio.decode.FlacPcmSource.openDetachedReadFd]
     * / [com.voxmachinaaudio.player.audio.decode.FfmpegPcmSource] — both
     * open a fresh `ContentResolver.openFileDescriptor(uri, "r").detachFd()`
     * independent of whatever FD the playback path already holds).
     *
     * @return null if the source could not be probed (e.g. no audio track);
     *   the caller treats this as "assay unavailable," never a crash.
     */
    private fun openPipeline(): BufferedSourcePipeline.Pipeline? {
        openPipelineOverride?.let { return it() }
        val resolver = AndroidPlaybackSourceResolver(context)
        val mime = resolver.probeMimeType(song.uri, song.mimeType) ?: return null
        val choice = DecoderSelectionPolicy.select(mime)
        // The assay's
        // decode+buffer-fill work must itself be audio-subordinate, not just
        // the consumer thread here in run(). Without this, wrap()'s default
        // -18 (playback-grade) producer competed with the live audio path.
        // Subordinate via a
        // foreground-cpuset nice ([ASSAY_THREAD_NICE]), NOT the background
        // cpuset — the prior THREAD_PRIORITY_BACKGROUND pinned the decode to a
        // throttled little core and ran the assay below real-time even on
        // pause. See [ASSAY_THREAD_NICE] KDoc.
        return when (choice) {
            DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FLAC ->
                resolver.createBufferedFlacPipeline(
                    song.uri, song.title,
                    producerPriority = ASSAY_THREAD_NICE,
                )
            DecoderSelectionPolicy.DecoderChoice.SOFTWARE_FFMPEG ->
                resolver.createBufferedFfmpegPipeline(
                    song.uri, song.title,
                    producerPriority = ASSAY_THREAD_NICE,
                )
        }
    }

    private fun quiescePipeline(p: BufferedSourcePipeline.Pipeline) {
        try {
            p.stopAndJoin()
        } catch (e: Exception) {
            VoxLog.e(TAG, "Assay pipeline quiesce failed: ${e.message}", e)
        }
        try {
            p.source.close()
        } catch (_: Exception) {}
    }
}
