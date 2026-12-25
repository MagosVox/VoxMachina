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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.PcmPacker
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.dither.DitherMode
import com.voxmachinaaudio.player.audio.dither.DitherSource
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.transform.unwrapConformWrappers
import com.voxmachinaaudio.player.common.SessionClipLedger
import com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor
import com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor
import com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor
import com.voxmachinaaudio.player.engine.dsp.EqProcessor

/**
 * Float-domain payload assembler: readInterleaved → tempered stage → headroom → EQ → crossfeed → auditory comp →
 * convolver → dither → PcmPacker.
 *
 * The tempered stage runs first, ahead of the headroom
 * block, on the ordinary path and on the end-of-stream flush alike, and its ring-out joins the tail the flush owes.
 * Its per-track `H_t` is its own lift's room, never above the file's own peak: the one scoped exception to "EQ owns
 * all pre-EQ gain" below (architecture.md arch.DSP.1).
 *
 * Used by the unified pacing loop in [PacedStreamingSession] for
 * [PipelineDomain.FLOAT32][com.voxmachinaaudio.player.audio.source.PipelineDomain.FLOAT32] sessions.
 *
 * Program audio is dithered (TPDF), silence is not (§PK1).
 *
 * The convolver runs AFTER EQ and BEFORE PcmPacker
 * — same float buffer, in place, frames-not-samples to match the native
 * convolver's `frames` contract. Provider lambda allows hot replacement
 * (e.g. mid-session bypass toggle on the live processor).
 *
 * ## Headroom runtime derivation
 *
 * HeadroomApplier and EqProcessor are MUTUALLY EXCLUSIVE by design (doctrinal
 * EqConfiguration.kt:27: "When EQ is active, EqProcessor owns all pre-EQ gain —
 * HeadroomApplier is bypassed to prevent double-attenuation"). The tempered stage's `H_t` is not pre-EQ gain in that
 * sense: it is the stage's own room for its own lift, and it runs with either.
 *
 * Capturing headroom as a frozen constructor value at session build would cause two signal-path defects:
 *
 *   - **Scenario A** (EQ-built session → hot-disable EQ): HeadroomApplier stayed
 *     off even after EQ vanished, leaving zero attenuation — hot content clips at
 *     PcmPacker.
 *   - **Scenario B** (clean session → hot-add EQ): HeadroomApplier continued running
 *     after EQ enabled — double attenuation, signal ~2 dB quieter than an
 *     EQ-started session with the same config.
 *
 * **Rule:** headroom is derived per chunk, never captured at construction.
 * `headroomWanted = !bitPerfect && eqProcessorProvider() == null` is evaluated
 * on every `assembleChunk` call. The per-frame linear ramp over 20 ms
 * ([HeadroomApplier.RAMP_LENGTH_MS]) provides clickless gain transitions.
 *
 * ## BIT_PERFECT sessions
 *
 * [bitPerfect] = true → initial derivation always false → target permanently 1.0
 * → steady-state skip path fires → zero ramp state updated → zero per-chunk overhead.
 *
 * ## Thread safety
 *
 * [activeEqProcessor] on [PacedStreamingSession] is `@Volatile`. The
 * [eqProcessorProvider] lambda reads it from the pacing loop thread while
 * [PlaybackEngine.updateEqConfiguration] writes it from main/IO thread.
 * Ramp state ([currentGainLinear], [targetGainLinear], [rampFramesRemaining])
 * is pacing-loop-only; `@Volatile` markers are defensive only.
 */
class FloatPayloadAssembler(
    private val source: PcmFloatSource,
    private val spec: StreamSpec,
    private val framesPerChunk: Int,
    /** True for BIT_PERFECT sessions — HeadroomApplier never runs, zero runtime overhead. */
    private val bitPerfect: Boolean,
    private val eqProcessorProvider: () -> EqProcessor?,
    private val crossfeedProcessorProvider: () -> CrossfeedProcessor? = { null },
    private val auditoryCompProcessorProvider: () -> AuditoryCompProcessor? = { null },
    private val convolverProcessorProvider: () -> ConvolverProcessor? = { null },
    /** The tempered stage, first in the chain. Null off the float lane's DSP. */
    private val temperedProcessorProvider: () -> com.voxmachinaaudio.player.engine.tempered.TemperedProcessor? = { null },
    private val ditherSource: DitherSource? = null,
    /** Sealed Witness: ring buffer for source-to-transport checkpoint correlation.
     *  No default — omission at the construction site (PSS:1261) is a compile error. */
    val ledger: com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger,
    /** The per-session clip carrier. The headroom clamp and the packer
     *  clamp counts are handed to it by value (DETECTORs; no clamp reads them). The session reads this
     *  property and hands it to the diagnostics publisher, which owns the reset (a fresh ledger per
     *  session). The default is a private ledger so a bare construction still counts. */
    val clipLedger: SessionClipLedger = SessionClipLedger(),
) : PayloadAssembler {

    /** Sealed Witness: running CRC32 of packed output bytes (post-PcmPacker pack/packInto;
     *  both the full-chunk path via packInto and the short-read path via pack accumulate here).
     *  Hashes the same bytes that enter the reservoir — critical for checkpoint match. */
    val sourceCrc = java.util.zip.CRC32()
    var sourceBytesHashed = 0L

    private val samplesPerChunk = framesPerChunk * spec.channelCount

    /** Number of frames over which a gain ramp completes (20 ms at session rate). */
    val rampBlockFrames: Int = (HeadroomApplier.RAMP_LENGTH_MS * spec.sampleRateHz) / 1000

    // Ramp state (pacing-loop-thread-owned; @Volatile for defensive safety)

    /** Current interpolated linear gain. Advances one step per frame during ramp. */
    @Volatile var currentGainLinear: Float

    /** Target linear gain after ramp completes. */
    @Volatile var targetGainLinear: Float

    /** Frames remaining in the current ramp. 0 = steady-state. */
    @Volatile var rampFramesRemaining: Int

    init {
        // Invariant 7 (cold-start): compute initial headroomWanted immediately using
        // runtime derivation. Set current = target to steady-state immediately —
        // no startup ramp.
        val headroomWanted = !bitPerfect && eqProcessorProvider() == null
        val initialGain = if (headroomWanted) HeadroomApplier.STABLE_HEADROOM_LINEAR else 1.0f
        currentGainLinear = initialGain
        targetGainLinear = initialGain
        rampFramesRemaining = 0
    }

    private val floatBuf = FloatArray(samplesPerChunk)

    /**
     * The Passage's host, between the convolver and [PcmPacker]. Null off Wide
     * (and under Wide until a natural fade is eligible): every Passage branch below is behind this one null check.
     * Attached and read on the pacing thread only; never written from another thread.
     */
    internal var passageHost: PassageHost? = null

    /** Pre-allocated zero buffer for silence assembly — never modified. */
    private val silenceFloatBuf = FloatArray(samplesPerChunk)

    /** Dither mode for program audio. TPDF when ditherSource is non-null. */
    private val programDitherMode = if (ditherSource != null) DitherMode.TPDF else DitherMode.NONE

    override fun assembleChunk(chunkFrames: Int, packedBuf: ByteArray): AssembleResult {
        val host = passageHost
        // Passage RELEASE serves its held frames before the source is read (the HWSS serveTail idiom). They are
        // already post-chain: they go straight to the packer, never through the chain a second time.
        if (host != null) {
            val served = host.serveRelease(floatBuf, chunkFrames)
            if (served > 0) return packChunk(floatBuf, served, packedBuf)
        }

        val actualFrames = source.readInterleaved(floatBuf, chunkFrames)

        if (actualFrames == 0) {
            if (source.isExhausted) {
                // The stream has ended, but the graphic EQ still holds its last block of program
                // audio and its FIR's ring-out, and the room convolver its block and its decay (each block + taps - 1 frames). Zeros are fed
                // through the chain for exactly that, and the frames that emerge are the withheld program tail and the room's ring-out. They take the ordinary path (Passage hold, packer),
                // so a Passage mix sees them as the end of B before its own drain below.
                val flush = nextDspTailFrames(chunkFrames)
                if (flush > 0) {
                    java.util.Arrays.fill(floatBuf, 0, flush * spec.channelCount, 0f)
                    tailRemaining -= flush
                    // With the tempered stage active the flush runs the pre-chain step too: the stage's ring-out, then the
                    // headroom block over it. Without it the flush is today's (I1: zeros need no pre-chain step).
                    val eqFlush = eqProcessorProvider()
                    if (temperedProcessorProvider()?.isActive == true) applyPreChain(eqFlush, flush)
                    host?.noteRingOut()
                    return runChainAndPack(eqFlush, flush, host, packedBuf)
                }
                // The source ended inside a Passage's mix (the end of the queue): the held remainder fades out alone.
                if (host != null) {
                    val tail = host.drainTail(floatBuf, chunkFrames)
                    if (tail > 0) return packChunk(floatBuf, tail, packedBuf)
                }
                return AssembleResult.Exhausted
            }
            return AssembleResult.Starved
        }
        // Real program audio flowed: any armed tail is void (a seek or a swap rejoined the stream).
        disarmTail()

        val eqProcessorSnapshot = eqProcessorProvider()
        applyPreChain(eqProcessorSnapshot, actualFrames)
        return runChainAndPack(eqProcessorSnapshot, actualFrames, host, packedBuf)
    }

    /**
     * The step ahead of the DSP chain, over [actualFrames] frames of [floatBuf]: the tempered stage, then the headroom
     * block. Shared by the ordinary path and the end-of-stream tail flush.
     */
    private fun applyPreChain(eqProcessorSnapshot: EqProcessor?, actualFrames: Int) {
        val actualSamples = actualFrames * spec.channelCount

        // The tempered stage, first in the float chain. Identity is untouched.
        temperedProcessorProvider()?.process(floatBuf, actualFrames)

        // Derive headroomWanted on every chunk — never frozen. HeadroomApplier and
        // EqProcessor are mutually exclusive: HeadroomApplier runs iff non-BP AND EQ absent.
        //
        // TOCTOU: cache the eqProcessorProvider()
        // result into a single local read so the headroom derivation and the downstream
        // eq.process() call below use the SAME snapshot of activeEqProcessor. Without
        // this, a perfectly-timed hot EQ toggle between the two reads could produce a
        // one-chunk window of protocol drift (~10 ms). The cache reduces the window to
        // zero for the remaining duration of this chunk. (The snapshot is taken by the caller and handed in.)
        if (!bitPerfect) {
            val headroomWanted = eqProcessorSnapshot == null
            val wantedGain = if (headroomWanted) HeadroomApplier.STABLE_HEADROOM_LINEAR else 1.0f

            // Invariant 8 (ramp reversal): if target changed, retarget immediately.
            // Ramp starts from currentGainLinear (wherever it happens to be).
            if (wantedGain != targetGainLinear) {
                targetGainLinear = wantedGain
                rampFramesRemaining = rampBlockFrames
            }

            // Apply gain to the buffer — three paths per Invariants 9, 10.
            if (rampFramesRemaining > 0) {
                // Invariant 9 (per-frame interpolation): smooth ramp over actualFrames.
                applyRampedGain(floatBuf, actualFrames, spec.channelCount)
            } else {
                // Invariant 10 (steady-state fast path)
                if (currentGainLinear != 1.0f) {
                    // HeadroomApplier steady-state: delegate to the original fast path
                    // with clamp. currentGainLinear == STABLE_HEADROOM_LINEAR here.
                    clipLedger.addHeadroom(HeadroomApplier.applyInPlace(floatBuf, actualSamples).toLong())
                }
                // else: gain == 1.0 → no-op (EQ active or initial EQ-on session)
            }
        }
        // else: bitPerfect == true → Invariant 11 — zero runtime cost, skip entirely.
    }

    /**
     * The DSP chain (EQ, crossfeed, auditory comp, convolver) in place over [frames] frames of [floatBuf], then the
     * Passage hold and the packer. Shared by the ordinary path and the end-of-stream tail flush.
     */
    private fun runChainAndPack(
        eqProcessorSnapshot: EqProcessor?,
        actualFrames: Int,
        host: PassageHost?,
        packedBuf: ByteArray,
    ): AssembleResult {
        val actualSamples = actualFrames * spec.channelCount
        eqProcessorSnapshot?.process(floatBuf, actualSamples)
        // Crossfeed: binaural channel mixing
        crossfeedProcessorProvider()?.process(floatBuf, actualSamples)
        // Auditory Compensation: level-aware loudness shelving
        auditoryCompProcessorProvider()?.process(floatBuf, actualSamples)
        // Convolver expects FRAMES (not samples). Each
        // process call must equal the convolver's configured block size; the
        // session-level chunk-size pre-roll ensures this.
        convolverProcessorProvider()?.process(floatBuf, actualFrames)

        // The hold sits between the chain and the packer. It may hand the packer
        // a different frame count than was read (fewer while it fills, the oldest held frames in its FIFO).
        var packFrames = actualFrames
        if (host != null) {
            // The chain's live delay, for a stretch plan: the graphic EQ's block and the room's block and peak.
            val room = convolverProcessorProvider()
            host.noteChain(
                delayFrames = (eqProcessorSnapshot?.delayFrames ?: 0) + (room?.delayFrames ?: 0),
                busy = eqProcessorSnapshot?.isBusy == true || room?.isBusy == true,
                frames = actualFrames,
            )
            packFrames = host.process(floatBuf, actualFrames)
            if (packFrames == 0) return AssembleResult.Held
        }
        return packChunk(floatBuf, packFrames, packedBuf)
    }

    /**
     * Frames of end-of-stream tail still to flush: [TAIL_UNARMED] until the first flush read after the source
     * ended, then the live chain's tail (the graphic EQ's block + taps - 1 + the room's block + taps - 1, read from the stages, never assumed),
     * counting down to 0. Pacing thread only. Reset by any read that returns real frames.
     */
    private var tailRemaining: Int = TAIL_UNARMED

    /**
     * The delay the live chain holds: the tempered stage's ring-out, the graphic EQ's block + taps - 1 and the room's
     * block + taps - 1 (each decay played out whole). BIT_PERFECT: none.
     */
    private fun liveDspTailFrames(): Int =
        if (bitPerfect) 0
        else (temperedProcessorProvider()?.tailFrames ?: 0) +
            (eqProcessorProvider()?.tailFrames ?: 0) + (convolverProcessorProvider()?.tailFrames ?: 0)

    /** Arms the tail on first use; returns the frames to flush this chunk (at most [chunkFrames] and one buffer). */
    private fun nextDspTailFrames(chunkFrames: Int): Int {
        if (tailRemaining == TAIL_UNARMED) {
            tailRemaining = liveDspTailFrames()
            // No stage-internal crossfade is installed while the tail is armed (13.35 H2): the stages hold their pending edges.
            eqProcessorProvider()?.holdEdges(true)
            convolverProcessorProvider()?.holdEdges(true)
        }
        return minOf(tailRemaining, chunkFrames, framesPerChunk)
    }

    /** The armed tail is void (real frames flowed, or a seek): the stages may install their pending edges again. */
    override fun disarmTail() {
        if (tailRemaining == TAIL_UNARMED) return
        tailRemaining = TAIL_UNARMED
        eqProcessorProvider()?.holdEdges(false)
        convolverProcessorProvider()?.holdEdges(false)
    }

    override val owesTail: Boolean
        get() = if (tailRemaining == TAIL_UNARMED) source.isExhausted && liveDspTailFrames() > 0 else tailRemaining > 0

    /**
     * Pack [frames] frames at the start of [buf] and account for them (clip ledger, CRC, ledger). [AssembleResult.Produced]
     * carries the PACKED count (charter A4: bytes = frames x bpf), which under a Passage can differ from the count read.
     */
    private fun packChunk(buf: FloatArray, frames: Int, packedBuf: ByteArray): AssembleResult.Produced {
        val samples = frames * spec.channelCount
        // Program audio — dithered (§PK1). Both full-chunk and short-read paths.
        val packed = if (samples == samplesPerChunk) {
            PcmPacker.packInto(buf, spec, packedBuf, programDitherMode, ditherSource)
        } else {
            PcmPacker.pack(buf.copyOf(samples), spec, programDitherMode, ditherSource)
        }

        // G-CLIP: the packer's clamp count (by value on the result) joins the session carrier.
        clipLedger.addPacker(packed.clippedSamples)

        // Sealed Witness: accumulate CRC over packed output (= reservoir content).
        // Under BIT_PERFECT + DVC, this CRC is compared against the native transport
        // checkpoint (post-gain, over the URB buffer immediately before submit). Divergence source is the native DVC gain
        // stage only — dither is absent (ditherSource = null) for BP sessions.
        sourceCrc.update(packed.bytes, 0, packed.bytes.size)
        sourceBytesHashed += packed.bytes.size
        ledger.append(sourceBytesHashed, sourceCrc.value)

        return AssembleResult.Produced(packed, frames)
    }

    /** Sealed Witness: reset source CRC + ledger on seek.
     *  Called by pacing thread after a single native FlushReservoir CRC reset
     *  (seek path). Ledger generation bumps by +1 in lockstep with native.
     *  Post-seek evidence covers the new playback segment only.
     *  For T14 double-flush paths, use [resetIntegrityCrcsToGeneration]. */
    fun resetIntegrityCrcs() {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        ledger.clear()
    }

    /** Sealed Witness: reset source CRC + ledger, slaving ledger generation
     *  to the authoritative native checkpoint generation [target]. Use after
     *  any native FlushReservoir sequence whose increment count is not
     *  guaranteed to be exactly one (e.g., T14 double-flush). */
    fun resetIntegrityCrcsToGeneration(target: Int) {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        ledger.resetToGeneration(target)
    }

    /**
     * Per-frame linear gain interpolation (Invariant 9).
     *
     * Ramps [currentGainLinear] toward [targetGainLinear] over [rampFramesRemaining]
     * frames. Each frame's gain is applied uniformly to all channels in that frame
     * (interleaved layout). Uses a constant per-frame step computed once outside the
     * loop to avoid per-sample division.
     *
     * When [rampFramesRemaining] reaches zero mid-chunk, [currentGainLinear] is
     * snapped to [targetGainLinear] and remaining frames use steady-state gain
     * (inline within the loop). The outer chunk loop continues without branching
     * for the post-ramp portion.
     */
    private fun applyRampedGain(buf: FloatArray, frames: Int, channels: Int) {
        var remaining = rampFramesRemaining
        var current = currentGainLinear
        val target = targetGainLinear

        // Compute per-frame step. remaining > 0 guaranteed by caller.
        val step = (target - current) / remaining.toFloat()

        var sampleIdx = 0
        for (frame in 0 until frames) {
            // Advance gain for this frame.
            if (remaining > 0) {
                current += step
                remaining--
                if (remaining == 0) current = target
            }
            // Apply current gain to all channels of this frame.
            for (ch in 0 until channels) {
                buf[sampleIdx] *= current
                sampleIdx++
            }
        }

        // Commit ramp state back.
        currentGainLinear = current
        rampFramesRemaining = remaining
    }

    override fun assembleSilence(framesPerChunk: Int, bytesPerFrame: Int, packedBuf: ByteArray): PackedAudioBuffer {
        // Intentional silence — no dither (§PK1 constraint C1: silence stays silent).
        // Reuses pre-allocated zero buffer — no allocation per call.
        return PcmPacker.packInto(silenceFloatBuf, spec, packedBuf, DitherMode.NONE)
    }

    override val isExhausted: Boolean get() = source.isExhausted

    private companion object {
        const val TAIL_UNARMED = -1
    }

    override fun clearExhaustion() {
        disarmTail()
        // Unwrap MonoToStereoPcmSource before the
        // HotSwappableResamplerSource / SwappablePcmSource / BufferedPcmFloatSource cast-ladder.
        // Without this unwrap, any mono float session (SOURCE_MATCHING+mono, WIDE+mono) has
        // source = MonoToStereoPcmSource(HotSwappableResamplerSource(...)) — the outermost type
        // matches none of the three as? branches, Elvis bottoms to null, and post-seek EOS-clear
        // silently no-ops.
        // Every conform wrapper is unwrapped, nested: the Wide mono fold too.
        val unwrapped = source.unwrapConformWrappers()
        (unwrapped as? HotSwappableResamplerSource)?.clearBufferEos()
            ?: (unwrapped as? com.voxmachinaaudio.player.audio.source.SwappablePcmSource)?.clearBufferEos()
            ?: (unwrapped as? com.voxmachinaaudio.player.audio.source.BufferedPcmFloatSource)?.buffer?.resetForSeek()
    }
}
