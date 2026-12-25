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

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.os.PowerManager
import android.os.Process
import android.util.Log
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.FrameMath
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.common.PassageLaw
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.gain.NormalizationPair
import com.voxmachinaaudio.player.engine.gain.NormalizationWrite
import com.voxmachinaaudio.player.audio.HeadroomApplier
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.TransportBudget
import com.voxmachinaaudio.player.audio.TransportDiagnostics
import com.voxmachinaaudio.player.audio.AnsweringWitness
import com.voxmachinaaudio.player.audio.AnsweringCause
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.captureAltFor
import com.voxmachinaaudio.player.audio.boundProfileDisagreement
import com.voxmachinaaudio.player.audio.NativeUsbByteSink
import com.voxmachinaaudio.player.audio.UsbByteSink
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.scrobble.ScrobbleEventListener
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.LockSupport

/**
 * Result of a T14 pacing-thread-owned cut.
 *
 * Returned by [PacedStreamingSession.performImmediateCut] via [CompletableDeferred].
 * Three-way branch enforces explicit bridge-side handling:
 *  - [Success] — pacing thread proved the audible cut; bridge runs post-cut obligations.
 *  - [Wedged]  — transport failure, timeout, or the T14 shape-floor refusal (swap target shape mismatch); bridge falls through to cold-start.
 *  - [Superseded] — a later T14 replaced this one before drain; bridge takes no action
 *    (the superseding request's bridge processing handles the final track).
 */
internal sealed interface T14Result {
    /** Pacing thread proved the audible cut. */
    data object Success : T14Result
    /** Transport failure or timeout — fall through to cold-start. */
    data class Wedged(val reason: String) : T14Result
    /** A later T14 replaced this one before drain — no-op at bridge. */
    data object Superseded : T14Result
}

/**
 * T14 request enqueued by the engine thread,
 * drained and executed by the pacing thread.
 *
 * Named `T14Request` for the law identifier ([queue.T14]); the `Any`-typed
 * `swappable` / `newSource` / `newPipeline` fields make it a de facto source-swap
 * primitive. A future network→local source migration can add a
 * `when` branch on `SwappableNetworkSource` in the pacing-loop gate without
 * modifying this type. If a second distinct cut primitive ships, rename to
 * `SourceSwapRequest` (a mechanical rename).
 */
internal data class T14Request(
    /** Swappable source wrapper — one of SwappableByteSource / SwappablePcmSource / SwappableDsdByteSource. */
    val swappable: Any,
    /** New underlying source — one of PcmByteSource / PcmFloatSource / DsdByteReader. */
    val newSource: Any,
    /** Float-domain pipeline buffer (null for byte/DSD domains). */
    val newPipeline: Any?,
    /** Incoming track's total frames in output domain. */
    val newTargetFrames: Long,
    /** Completion handshake — pacing thread completes with [T14Result]. */
    val ack: CompletableDeferred<T14Result>,
    /**
     * Float-domain only. Session resampler wrapper to reconfigure atomically
     * with the source swap on the pacing thread. Null for byte/DSD domains (no resampler).
     * Pacing thread calls [HotSwappableResamplerSource.reconfigure] with [newSourceRateHz]
     * immediately after [com.voxmachinaaudio.player.audio.source.SwappablePcmSource.swapSource].
     */
    val resamplerRef: HotSwappableResamplerSource? = null,
    /**
     * New track's native input sample rate (Hz). Zero for byte/DSD domains.
     * Passed to [HotSwappableResamplerSource.reconfigure] when [resamplerRef] is non-null.
     */
    val newSourceRateHz: Int = 0,
    /**
     * Bit-order truth (not queue.T14(c), the skip fade) — DoP / DSD Native domains only. New track's bit-order truth (true = LSB-first).
     * Null for PCM domains (byte/float) — no bit-order rebind obligation.
     *
     * DoP native-packer path: pacing thread reads this value during the immediate cut to rebind
     * [dopReverseBits] so subsequent pacing iterations observe the new track's bit-order truth.
     * DSD Native path: carried for call-site symmetry only; bit-order flips
     * on that path route to cold-start, so the value is never consumed by the pacing thread.
     */
    val reverseBits: Boolean? = null,
    /**
     * Skip fade, the tap's decision: the mix length Sf in output frames, 0 for today's flush.
     * Decided on the bridge BEFORE `cancelSpeculation` zeroes the transition ledger (no transition pending, the host
     * IDLE), as min(S*R, dA/2, dB/2) over the audible and the tap-target tracks' declared durations. The float
     * cut re-validates it on the pacing thread. The default 0 leaves every other construction site unchanged: the
     * integer and DoP paths do not set [skipFadeFrames] or [skipCommitSeq] (both default 0), and the float cut's
     * withdrawal branch is entered only with `skipFadeFrames > 0`, so they take today's flush.
     */
    val skipFadeFrames: Long = 0L,
    /**
     * The post-tap commit: [PacedStreamingSession.drainCommits] as the tap read it, in the same queue
     * hold as its pending-ledger read. The cut honours [skipFadeFrames] only while the live count still equals it; a
     * drain-swap commit since the tap (same-rate included) gives today's flush. Meaningless while [skipFadeFrames] is 0.
     */
    val skipCommitSeq: Long = 0L,
    /**
     * What the skip fade needs to match beats; null when either track's grid was not read by the enqueue, and on every
     * other construction. Read only with [skipFadeFrames] > 0.
     */
    val skipMatch: SkipMatch? = null,
    /**
     * Float domain only: the incoming track's tempered resolution, published
     * by the bridge before the cut. The cut resets the stage on it, unconditionally, after the flush; null
     * (an unwired publication) resets it to identity, so the outgoing track's stage never runs on the incoming one.
     */
    val temperedAtCut: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null,
    /**
     * The incoming track's seed, built by the bridge from B's metadata, its id and [temperedAtCut]:
     * it runs `onNormalizationBoundaryCleared`, then `onDrainSwapSourceAdvanced`, catching internally. The float cut runs it on every
     * skip-fade request ([skipFadeFrames] > 0), at one call site after the withdraw-or-flush split and before the ack; the bridge
     * withholds its post-ack copy on the same condition. Null for every other construction.
     */
    val seedAtCut: (() -> Unit)? = null,
    /**
     * The skip's level callback, built by the bridge: given the pair in force at the cut and the mix span,
     * it places the unplaced entry and its queue edge and returns the heard law. The cut hands it to [PassageHost.loadSkip] only when
     * it installed a hold (the withdrawal took bytes with [normalizationOnWire], or under HARDWARE with a [heardHardwareSnapshot]); its last
     * argument is the outgoing state the DAC half carries by value (null for the native half), decided once in the cut: the state of
     * the first queue entry beyond the withdrawal's cut, else `displayed`. Null for every other construction.
     */
    val levelAtMix: ((cutPair: FloatArray, spanFrames: Int, outgoing: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?) -> PassageLaw)? = null,
    /**
     * True when the wire carries the normalization natively (DIGITAL with DVC on): the withdrawal's hold
     * flag. Read on the pacing thread at the withdrawal; the default (false) is today's withdrawal.
     */
    val normalizationOnWire: () -> Boolean = { false },
    /**
     * The skip's outgoing snapshot under HARDWARE: what the heard-state resolver answers at the cut (the snapshot of
     * the first queue entry beyond the cut if one is pending, otherwise `displayed`), as the `displayed` value class; null under every other sink.
     * The cut reads it on the pacing thread, after the withdrawal and after the entries at or behind the cut have been taken out of the queue,
     * and before the Passage's disposal; it installs it on the hand-over entry. The default (null) is no HARDWARE hold.
     */
    val heardHardwareSnapshot: () -> com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = { null },
)

/**
 * Outcome returned by the local [performT14Rite] helper.
 *
 * Two singleton cases; no [WedgedThrew] variant because the helper does not catch
 * internally — thrown exceptions propagate to the caller's catch block, which acks
 * Wedged then rethrows.
 */
internal sealed class T14RiteOutcome {
    /** Cut completed successfully; ack.complete(Success) already issued inside helper. */
    object Success : T14RiteOutcome()
    /**
     * Cut detected an in-cut recoverable failure (e.g. flushReservoir returned false);
     * ack.complete(Wedged(...)) already issued inside helper. Caller does not re-ack.
     */
    object WedgedAcked : T14RiteOutcome()
}

/**
 * Concrete [StreamingSession] — paced USB audio streaming for all payload formats.
 *
 * Operates in one of two pipeline domains (settled at assembly, Law T4):
 * - **FLOAT32**: Owns [source] (PcmFloatSource). DSP chain (headroom, EQ) applies.
 *   [PcmPacker] quantizes and packs to transport format.
 * - **INTEGER_PASSTHROUGH**: Owns [byteSource] (PcmByteSource). Raw integer bytes
 *   flow from decoder to DAC with zero float conversion. [BytePassthroughFormatter]
 *   handles structural formatting only (containerization, zero-padding).
 *
 * Owns all sources and the [sink] — closes exactly once on termination.
 * Runs a monotonic-clock paced loop at ~10ms per chunk (frames scaled to sample rate).
 *
 * Supports pause (T13 silence, F10 frozen position), seek (F11 atomic jump),
 * and stop (cooperative flag).
 *
 * No UI. No Compose. No ViewModel. No descriptor scanning. No policy selection.
 * Receives settled truth and streams it.
 *
 * Open-time throws: after `sink.open()` and the `sinkOpened` hoist,
 * [start] checks that the profile it opened is the one [spec] was built from and then
 * runs the UAC1 rate request, whose refusal is thrown after the write-once of the clock fields.
 * A throw BEFORE that write-once (the binding check, or a transfer that throws) leaves the ten
 * clock-adjacent snapshot fields at their defaults in the error snapshot; that is the declared
 * default shape (the ten clock-adjacent fields at their defaults).
 */
class PacedStreamingSession(
    private val device: UsbDevice,
    private val connection: UsbDeviceConnection,
    private val profile: DescriptorProfile,
    private val spec: StreamSpec,
    private val source: PcmFloatSource? = null,
    private val sink: UsbByteSink,
    targetFrames: Long,
    private val wakeLock: PowerManager.WakeLock? = null,
    private val quirkProfile: com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile =
        com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry.DEFAULT,
    eqProcessor: com.voxmachinaaudio.player.engine.dsp.EqProcessor? = null,
    /** Optional convolver. Null = no convolution in chain. */
    convolverProcessor: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor? = null,
    /** Optional crossfeed. Null = no crossfeed in chain. */
    crossfeedProcessor: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = null,
    /** Optional auditory compensation. Null = no auditory comp in chain. */
    auditoryCompProcessor: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = null,
    /** The tempered stage. Null where the float chain does not run it. */
    temperedProcessor: com.voxmachinaaudio.player.engine.tempered.TemperedProcessor? = null,
    private val bitPerfect: Boolean = false,
    private val pipelineDomain: PipelineDomain = PipelineDomain.FLOAT32,
    /** DVC structurally enabled for this session.
     *  Used to distinguish ALTERED (expected DVC divergence) from MISMATCH (corruption). */
    private val dvcEnabled: Boolean = false,
    /** Source is DSD (decimation path).
     *  Narrows the BP+FLOAT32 Witness arm to BP+DSD+DVC exclusively;
     *  mono-on-stereo-DAC now lands in INTEGER_PASSTHROUGH via MonoToStereoByteSource. */
    private val sourceIsDsd: Boolean = false,
    private val byteSource: PcmByteSource? = null,
    private val sourceBytesPerSample: Int = 0,
    /** Whether GET_RANGE succeeded during scan. False = fallback-path device with unverified rates. */
    private val clockRangeQuerySucceeded: Boolean = true,
    /** Scan-time baseline rate in Hz. Used by the fallback-path STALL guard to exempt baseline playback. */
    private val scanBaselineRateHz: Int = spec.sampleRateHz,
    /** User override for postSetCurDelayMs. Null = use quirk profile value. */
    private val postSetCurDelayOverrideMs: Long? = null,
    /** Post-SET_INTERFACE dwell. Null = default
     *  (PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS, 150ms). */
    private val postSetInterfaceDelayOverrideMs: Int? = null,
    /** SET_INTERFACE retry count. Null = default (3). */
    private val setInterfaceRetryCountOverride: Int? = null,
    /** Pre-open alt-0 bounce. Null = default (true). */
    private val forceIfaceResetOverride: Boolean? = null,
    /** Unified resource budget. Drives chunk size, pre-roll, and buffer parameters. */
    private val budget: TransportBudget? = null,
    /** DSD byte source for the DoP, DSD Native and modulated-DSD assemblers. Non-null when pipelineDomain == DOP, DSD_NATIVE or DSD_MODULATED (the modulating reader). Accepts DsdByteReader (DsdByteSource or SwappableDsdByteSource). */
    private val dsdByteSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader? = null,
    /** DSD metadata for DoP assembler (bit order). Non-null when pipelineDomain == DOP. */
    private val dsdStreamInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo? = null,
    /** Dither source for float→int quantization. Null = no dither (§PK1). */
    private val ditherSource: com.voxmachinaaudio.player.audio.dither.DitherSource? = null,
    /**
     * Float pipeline ring buffer for §SC6 buffer EOS clear on Phase 2 seek.
     * Non-null for FLOAT32 sessions (both queue and non-queue, including DSD→PCM).
     * Direct reference to the buffer avoids the GainSource cast blind spot in
     * FloatPayloadAssembler.clearExhaustion(). Same structural pattern as
     * [dsdByteSource] → dopReader for DoP/Native.
     *
     * May be set post-construction by [executeStartSession] when the pipeline
     * is finalized after session creation (cold-start path). Same pattern as
     * [activeEqProcessor].
     */
    floatPipelineBuffer: com.voxmachinaaudio.player.audio.source.PcmFloatBuffer? = null,
    /**
     * Funnel onto
     * [com.voxmachinaaudio.player.engine.usb.UsbConnectionManager.runOnAc], threaded
     * to [Uac2StreamConfigurator.configurePreOpen] so its selector/SET_CUR/readback/poll
     * AC-interface claims are serialized against the HVC family and every other
     * session-config claimant. Defaults to
     * [com.voxmachinaaudio.player.engine.usb.AcFunnel.PASSTHROUGH] (direct
     * execution) for JVM tests constructing this session directly; production
     * ([SessionFactory]) always threads the real funnel down from
     * [SessionCreationDispatcher]'s [com.voxmachinaaudio.player.engine.usb
     * .UsbConnectionManager].
     *
     * **Not used for the AS-interface claims** ([claimAudioInterfaces]: the target stream
     * and, for an answering source, its capture stream) — those claims are deliberately never
     * funneled; they are distinct interfaces from the AC one this funnel serializes.
     */
    private val runOnAc: com.voxmachinaaudio.player.engine.usb.AcFunnel =
        com.voxmachinaaudio.player.engine.usb.AcFunnel.PASSTHROUGH,
) : StreamingSession {

    /**
     * Active EQ processor. Mutable for mid-session hot-swap.
     * Written by engine (main/IO thread), read by pacing loop (IO thread).
     * @Volatile ensures cross-thread visibility.
     * Null = no EQ processing (BIT_PERFECT, disabled, or flat).
     */
    @Volatile var activeEqProcessor: com.voxmachinaaudio.player.engine.dsp.EqProcessor? = eqProcessor

    /**
     * Active convolver processor.
     *
     * Written by engine (main/IO thread), read by pacing loop (IO thread).
     * @Volatile ensures cross-thread visibility. Mutable for mid-session
     * hot-swap: IR replacement and master-enable transitions are supported
     * via [PlaybackEngine.applyConvolverHotSwap], which destroys + recreates the native processor
     * (deferred destroy via IO scope for use-after-free safety) while the
     * Apply Now orchestrator drains the reservoir to flush pre-swap audio.
     * On native construction failure the catch block in `applyConvolverHotSwap`
     * calls `forceStructuralConfigStale`,
     * routing the next track boundary through TRANSPORT_CYCLE for cold-start
     * recovery. Null = no convolver in chain.
     */
    @Volatile var activeConvolverProcessor: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor? = convolverProcessor

    /**
     * Active crossfeed processor.
     *
     * Written by engine (main/IO thread), read by pacing loop (IO thread).
     * @Volatile ensures cross-thread visibility. Mutable for mid-session
     * hot-swap: preset changes and master-enable transitions destroy the old
     * processor and construct a new one (coefficients are baked in at
     * construction time, same pattern as Convolver).
     * Null = no crossfeed in chain.
     */
    @Volatile var activeCrossfeedProcessor: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor? = crossfeedProcessor

    /**
     * Active auditory compensation processor.
     *
     * Written by engine (main/IO thread), read by pacing loop (IO thread).
     * @Volatile ensures cross-thread visibility. Mutable for mid-session
     * hot-swap: reference level changes destroy the old processor and
     * construct a new one (coefficients are baked in at construction time,
     * same pattern as Crossfeed).
     * Null = no auditory compensation in chain.
     */
    @Volatile var activeAuditoryCompProcessor: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor? = auditoryCompProcessor

    /**
     * The tempered stage, first in the float chain. Built with the session and
     * never swapped: its resolution changes only at a reset site, on the pacing thread ([resetTemperedStage]).
     */
    val activeTemperedProcessor: com.voxmachinaaudio.player.engine.tempered.TemperedProcessor? = temperedProcessor

    /**
     * A tempered reset site, on the pacing thread: the join at `placeBoundary`'s entry and the T14 cut pass
     * [fromRest] true at [trackFrame] 0, the seek binder false at the seek's track-relative output frame (the
     * follower's decimation phase is aligned to the track's grid). A session without the stage ignores it.
     */
    internal fun resetTemperedStage(resolution: com.voxmachinaaudio.player.data.loudness.TemperedResolution?, fromRest: Boolean, trackFrame: Long) {
        activeTemperedProcessor?.reset(resolution, fromRest, trackFrame)
    }

    /**
     * §SC6: Float pipeline buffer for buffer EOS clear on Phase 2 seek.
     * Set at construction (prewarmed) or post-construction (cold-start).
     * Written by engine thread, read by pacing thread. @Volatile for visibility.
     */
    @Volatile var activeFloatPipelineBuffer: com.voxmachinaaudio.player.audio.source.PcmFloatBuffer? = floatPipelineBuffer

    /** §PS2, §TR6: extends on commit, never on prepare. Thread-safe for pacing thread reads. */
    private val _targetFrames = java.util.concurrent.atomic.AtomicLong(targetFrames)

    /**
     * The frames, in the session-continuous [framesEmitted] domain, at which an armed Passage mix's
     * audible span begins (B's first frame, the cut) and ends (the cut plus the mix's span). -1 = no mix. The coordinator
     * derives the snapshot's CROSSFADE label from these against the deployed position every pacing tick, and a skip's cut
     * reads the end to refuse a beat match while the mix still sounds; the session's own disposal
     * of the Passage (T14, seek, flush) withdraws them, and the session's end withdraws the label at once (the coordinator,
     * on termination). Written on the pacing thread (arm, dispose); @Volatile for the tick.
     *
     * Ordering contract: arm writes start then end; dispose writes end (-1) then start. A reader reads end first, then
     * start: a reader that sees a live end then sees its start, and an end of -1 is not sounding.
     */
    @Volatile var passageMixStartFrames: Long = -1L
        private set

    @Volatile var passageMixEndFrames: Long = -1L
        private set

    /** Marks the armed mix's audible span: [cutFrames] is B's first frame, [spanFrames] the mix's span. */
    fun markPassageMix(cutFrames: Long, spanFrames: Int) {
        passageMixStartFrames = cutFrames
        passageMixEndFrames = cutFrames + spanFrames
    }

    /**
     * The seek gates' disposal: a placement the host deferred to RELEASE runs first (the reservoir was just flushed, so
     * the write cursor is exact), then the Passage is disposed. A seek that races a commit would otherwise drop the body
     * and leave the bridge's ledger count raised with nothing pushed. Every other disposal site drops it.
     * While the body runs, [deferredRunsAtSeek] is true: the seek's target is the unchanged track offset plus p, and the
     * body must record that offset, not the pre-seek cursor.
     */
    private fun disposePassageAtSeek() {
        deferredRunsAtSeek = true
        try {
            passageHost?.runDeferred()
        } finally {
            deferredRunsAtSeek = false
        }
        // A seek that disposes a non-empty queue clears it, then fires one dispatch, so it reads live and the DAC is
        // never left at an outgoing level. The non-empty test precedes the clear. Only here, at the two seek gates: a rate reopen is a teardown
        // (the next session's cold start dispatches), and the T14 cut's disposal and the session's stop share the plain disposal and never fire.
        val owesStep = !passageEdges.isEmpty()
        disposePassage()
        if (owesStep) fireHardwareStep()
    }

    /**
     * The engine's one HARDWARE resync, owed at a queue entry's pop and at a seek's disposal. Set by the session dispatcher
     * (the `onTransportSettled` idiom); the engine's lambda fires `onHardwareRgBoundary` only while the sink is HARDWARE, so nothing fires
     * under DIGITAL. Pacing thread; isolated, so a throw cannot reach the pacing loop.
     */
    @Volatile internal var onPassageEdgeHardwareStep: (() -> Unit)? = null

    private fun fireHardwareStep() {
        runCatching { onPassageEdgeHardwareStep?.invoke() }
            .onFailure { Log.w(TAG, "Passage edge: the HARDWARE resync threw - continuing", it) }
    }

    /** The per-pop action the edge compare hands [PassageEdgeQueue.settle]: one field, so the per-chunk compare allocates no lambda. */
    private val onPassageEdgePopped: (PassageEdge) -> Unit = { _ -> fireHardwareStep() }

    /**
     * True only while a seek gate runs the host's deferred placement body ([disposePassageAtSeek]). Pacing thread only,
     * read by that body (in `QueueEventBridge`): the transition it pushes then carries the current track offset, which
     * makes the position after the seek read `framesEmitted - offset = p`. False on every other path.
     */
    internal var deferredRunsAtSeek = false
        private set

    /**
     * The deployed edges of the crossfades whose normalization change is still ahead of the wire, oldest first.
     * Owned by the pacing thread (the placement appends, the per-chunk compare pops); other threads read only
     * [PassageEdgeQueue.published], which the gain route reads for `edgePending`.
     */
    internal val passageEdges = PassageEdgeQueue()

    /** The sink's threshold move at the placement ([NativeUsbByteSink.moveNewestPendingNormalization]); -1 on a non-native sink. Pacing thread (the bridge's placement). */
    internal fun moveNewestPendingNormalization(deltaFrames: Long): Long =
        (sink as? NativeUsbByteSink)?.moveNewestPendingNormalization(deltaFrames) ?: -1L

    /**
     * Queues a crossfade's deployed edge, in [framesEmitted]'s domain. Pacing thread (the bridge's placement).
     * [snapshot] (HARDWARE only) is the outgoing track's state the DAC is held at until the edge; null under DIGITAL.
     */
    internal fun appendPassageEdge(
        edgeFrames: Long,
        snapshot: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null,
        moved: Boolean = false,
        emittedFrames: Long = framesEmitted,
    ) {
        passageEdges.append(
            PassageEdge(edgeFrames, snapshot, moved), emittedFrames,
            (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0,
            FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize),
        )
    }

    /**
     * Places the skip's entry at the mix's first byte. The level callback calls it on the pacing thread, once, with the
     * written cursor at W: the native move by [requestedFrames] (Delta = 0 is W, Delta = R is W + R), then the newest queue edge set to
     * W + the move's return (W when it returns -1). Returns the move's return; the law follows it, never the request.
     * Under a HARDWARE hold ([nativeMove] false) no native entry exists to move: the edge is set at W + [requestedFrames], which is the return.
     */
    internal fun placeSkipEntry(requestedFrames: Long, nativeMove: Boolean = true): Long {
        val placed = if (nativeMove) moveNewestPendingNormalization(requestedFrames) else requestedFrames
        passageEdges.replaceNewest(
            PassageEdge(framesEmitted + maxOf(placed, 0L), moved = placed > 0L), framesEmitted,
            (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0,
            FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize),
        )
        return placed
    }

    /**
     * Withdraws the mix's span with the Passage the session just disposed. [handOverHold] is the T14 cut's hand-over: it never lapses,
     * and when the skip's withdrawal took bytes under a sink that carries the normalization (natively, or on the DAC), it installs the one
     * queue entry (edge `Long.MAX_VALUE`, set by the level callback at W) in this same call, published before the seed writes. Under
     * HARDWARE the entry carries [outgoingSnapshot], taken by the cut before this call.
     */
    private fun disposePassage(
        handOverHold: Boolean = false,
        outgoingSnapshot: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null,
        keptAtCut: List<PassageEdge> = emptyList(),
        cutFrames: Long = 0L,
    ) {
        passageHost?.dispose()
        passageEdges.clear()
        skipSpanEndFrames = -1L
        passageMixEndFrames = -1L
        passageMixStartFrames = -1L
        if (handOverHold) {
            // The entries the withdrawal keeps (edge at or behind the cut) are re-based into the domain the cut's
            // item 6 resets to: the cut is that domain's frame 0, so an old edge E becomes E - cutFrames (at or below 0). They sit ahead of the
            // hand-over, in wire order. The figures are the new domain's too (0 emitted frames, the sink's source depth: the ring plus the in-flight bytes), so the published
            // pending flag reads true to the kept entries. The re-base is exact for any in-flight figure: the in-flight bytes sit in the source
            // depth of both domains equally, so E - cutFrames is crossed exactly when E would have been. The hand-over's edge, Long.MAX_VALUE, is never crossed under either figure.
            val depth = (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0
            val bpf = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
            for (kept in keptAtCut) passageEdges.append(PassageEdge(kept.edgeFrames - cutFrames, kept.snapshot, kept.moved), 0L, depth, bpf)
            appendPassageEdge(Long.MAX_VALUE, outgoingSnapshot, emittedFrames = 0L)
        }
    }

    /** Extend session duration by additional frames. Called from pacing thread on swap commit (§PS2). */
    fun extendTargetFrames(additionalFrames: Long) {
        _targetFrames.addAndGet(additionalFrames)
        refreshWakeLockHorizon()
    }

    /**
     * Refresh the WL timeout to match the current session
     * frame horizon. Call only after a real-horizon write (never after
     * [pinTargetFramesToMax] — that writes [Long.MAX_VALUE], a sentinel, not a real horizon).
     *
     * Helper takes no parameters; reads [_targetFrames], [_framesEmitted], and
     * [spec.sampleRateHz] from session state so the caller cannot pass the wrong
     * frame domain.
     */
    private fun refreshWakeLockHorizon() {
        wakeLock?.acquire(
            computeWakeLockTimeoutMs(
                _targetFrames.get(), _framesEmitted.get(), spec.sampleRateHz,
            )
        )
    }

    /**
     * Unconditional pause-path WL acquire.
     * Under [setReferenceCounted(false)], calling acquire() on any held state is safe —
     * it is a timeout reset. This function is
     * the canonical pause-entry WL refresh.
     */
    private fun pauseAcquireWakeLock() {
        wakeLock?.acquire(PAUSE_WAKE_LOCK_TIMEOUT_MS)
    }

    /**
     * queue.T14 — Pin [_targetFrames] to [Long.MAX_VALUE] during the immediate-cut
     * silence phase. Called synchronously on tap (before the inline build coroutine
     * launches) to prevent a phantom [SessionState.COMPLETING] / SessionCompleted event
     * while the build runs concurrently.
     *
     * [Long.MAX_VALUE] is load-bearing: without it, [framesEmitted] advancing through
     * the silence phase can exhaust the old track's remaining [_targetFrames] and fire
     * [emissionComplete], causing a phantom coordinator queue advance that collides
     * with the still-running inline build.
     *
     * `performImmediateCut` / `enqueueImmediateCut` overwrite this with the new
     * track's actual duration on successful ack resolution.
     */
    internal fun pinTargetFramesToMax() {
        _targetFrames.set(Long.MAX_VALUE)
    }

    /**
     * The target the pacing snapshot reports. Under a Passage's HOLD it is `target - Lf_armed` from engagement until
     * the placement: A's last Lf frames are held at the packer (a stretch plan's h is its Lf), so the cut sits Lf before the declared end and the
     * prewarm must meet the cut. The [Long.MAX_VALUE] pin passes through untouched; the term is zero off Wide, in
     * every other state, and on RELEASE. Pacing thread (the snapshot is emitted there).
     */
    private fun snapshotTargetFrames(): Long {
        val target = _targetFrames.get()
        val term = passageHost?.snapshotTargetTerm() ?: 0L
        return if (term == 0L || target == Long.MAX_VALUE) target else target - term
    }

    // T14 pacing-thread-owned primitive.
    //
    // The sole T14 cut path. Bridge coroutine calls [enqueueImmediateCut] under
    // its `commitGuardLock` (non-suspend), then awaits the returned ack OUTSIDE
    // the lock. The pacing-loop T14 gate (at the top of the inner emission loop)
    // drains the request and performs flush + swap + integrity reset + frame/
    // clock/counter reset + stale-seek drain as a single atomic sequence on the
    // pacing thread, then acks with [T14Result.Success] / [Wedged] / [Superseded].

    /**
     * Non-suspend enqueue helper (float domain).
     *
     * Stores a [T14Request] into [_t14Request]; returns the [CompletableDeferred] ack.
     * If a prior request was queued-but-not-yet-drained, it is completed with
     * [T14Result.Superseded] before the new request replaces it — distinct from
     * [T14Result.Wedged] so the bridge can branch supersede-vs-transport-failure
     * without cold-starting intermediate rapid-skip requests.
     *
     * The caller holds the ack and can either `await()` it directly (see
     * [performImmediateCut]) or pass it to a `withTimeoutOrNull` scope. Intended
     * to be called under `QueueEventBridge.commitGuardLock` (non-suspend, safe
     * under `synchronized { }`); the await MUST happen outside the lock.
     */
    internal fun enqueueImmediateCut(
        swappable: com.voxmachinaaudio.player.audio.source.SwappablePcmSource,
        newSource: com.voxmachinaaudio.player.audio.PcmFloatSource,
        newPipeline: com.voxmachinaaudio.player.audio.source.PcmFloatBuffer?,
        newTargetFrames: Long,
        /** Session resampler to reconfigure atomically with the source swap. Null = bypass. */
        resamplerRef: HotSwappableResamplerSource? = null,
        /** New track's native input sample rate (Hz). Zero when resamplerRef is null. */
        newSourceRateHz: Int = 0,
        /** The tap's skip-fade length in output frames; 0 = today's flush. */
        skipFadeFrames: Long = 0L,
        /** [drainCommits] as the tap read it; the cut compares it before the withdrawal. */
        skipCommitSeq: Long = 0L,
        /** The skip fade's beat match, null for none. */
        skipMatch: SkipMatch? = null,
        /** The incoming track's tempered resolution, for the cut's reset. */
        temperedAtCut: com.voxmachinaaudio.player.data.loudness.TemperedResolution? = null,
        /** The incoming track's seed, run inside the cut on a skip-fade request. */
        seedAtCut: (() -> Unit)? = null,
        /** The skip's level callback, handed to the host when the cut installs the hold. */
        levelAtMix: ((cutPair: FloatArray, spanFrames: Int, outgoing: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization?) -> PassageLaw)? = null,
        /** The withdrawal's hold predicate (DIGITAL with DVC on). */
        normalizationOnWire: () -> Boolean = { false },
        /** The skip's outgoing snapshot under HARDWARE (null under every other sink). */
        heardHardwareSnapshot: () -> com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = { null },
    ): CompletableDeferred<T14Result> {
        val ack = CompletableDeferred<T14Result>()
        val req = T14Request(swappable, newSource, newPipeline, newTargetFrames, ack,
            resamplerRef, newSourceRateHz, skipFadeFrames = skipFadeFrames, skipCommitSeq = skipCommitSeq, skipMatch = skipMatch,
            temperedAtCut = temperedAtCut, seedAtCut = seedAtCut, levelAtMix = levelAtMix,
            normalizationOnWire = normalizationOnWire, heardHardwareSnapshot = heardHardwareSnapshot)
        val prior = _t14Request.getAndSet(req)
        prior?.ack?.complete(T14Result.Superseded)
        return ack
    }

    /**
     * Non-suspend enqueue helper (integer-bypass).
     */
    internal fun enqueueImmediateCut(
        swappable: com.voxmachinaaudio.player.audio.source.SwappableByteSource,
        newSource: com.voxmachinaaudio.player.audio.source.PcmByteSource,
        newTargetFrames: Long,
    ): CompletableDeferred<T14Result> {
        val ack = CompletableDeferred<T14Result>()
        val req = T14Request(swappable, newSource, null, newTargetFrames, ack)
        val prior = _t14Request.getAndSet(req)
        prior?.ack?.complete(T14Result.Superseded)
        return ack
    }

    /**
     * Non-suspend enqueue helper (raw DSD).
     *
     * @param reverseBits New track's bit-order truth (true = LSB-first / DSF).
     *   DoP native-packer path: pacing thread uses this value to rebind [dopReverseBits] during
     *   the immediate cut. DSD Native path: reserved for call-site symmetry; bit-order flips on that path
     *   route to cold-start, so the value is never consumed by the pacing
     *   thread. Null = PCM caller (no bit-order rebind obligation).
     */
    internal fun enqueueImmediateCut(
        swappable: com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource,
        newSource: com.voxmachinaaudio.player.audio.dsd.DsdByteReader,
        newTargetFrames: Long,
        reverseBits: Boolean? = null,
    ): CompletableDeferred<T14Result> {
        val ack = CompletableDeferred<T14Result>()
        val req = T14Request(swappable, newSource, null, newTargetFrames, ack, reverseBits = reverseBits)
        val prior = _t14Request.getAndSet(req)
        prior?.ack?.complete(T14Result.Superseded)
        return ack
    }

    init {
        when (pipelineDomain) {
            PipelineDomain.FLOAT32 -> requireNotNull(source) {
                "FLOAT32 pipeline requires a PcmFloatSource"
            }
            PipelineDomain.INTEGER_PASSTHROUGH -> {
                requireNotNull(byteSource) {
                    "INTEGER_PASSTHROUGH pipeline requires a PcmByteSource"
                }
                require(sourceBytesPerSample > 0) {
                    "INTEGER_PASSTHROUGH requires sourceBytesPerSample > 0"
                }
            }
            PipelineDomain.DOP -> {
                requireNotNull(dsdByteSource) {
                    "DOP pipeline requires a DsdByteSource"
                }
                requireNotNull(dsdStreamInfo) {
                    "DOP pipeline requires DsdStreamInfo"
                }
            }
            PipelineDomain.DSD_NATIVE -> {
                requireNotNull(dsdByteSource) {
                    "DSD_NATIVE pipeline requires a DsdByteSource"
                }
            }
            PipelineDomain.DSD_MODULATED -> {
                // A modulated session has NO DsdStreamInfo by construction (the source is PCM;
                // a fabricated info would make every consumer read the FLAC as a DSD file).
                requireNotNull(dsdByteSource) {
                    "DSD_MODULATED pipeline requires a DsdByteSource (the modulating reader)"
                }
            }
        }
    }

    companion object {
        private const val TAG = "PacedSession"

        /**
         * Sealed Witness eligibility of a session, a pure function of its domain. DSD_MODULATED is
         * absent BY CONSTRUCTION (the bytes are the Engine's modulation of PCM, not any file's
         * bytes; a witness over them would attest a stream no file contains) - pinned by
         * `ModulatedPayloadCensusTest` over every [PipelineDomain].
         */
        internal fun integrityEligibleFor(
            pipelineDomain: com.voxmachinaaudio.player.audio.source.PipelineDomain,
            bitPerfect: Boolean,
            sourceIsDsd: Boolean,
        ): Boolean = pipelineDomain == com.voxmachinaaudio.player.audio.source.PipelineDomain.INTEGER_PASSTHROUGH
            || pipelineDomain == com.voxmachinaaudio.player.audio.source.PipelineDomain.DSD_NATIVE
            || (pipelineDomain == com.voxmachinaaudio.player.audio.source.PipelineDomain.FLOAT32 && bitPerfect && sourceIsDsd)

        /**
         * The integrity ledger's capacity, in checkpoints. Reaches back the
         * whole native reservoir ([reservoirCapacityBytes] / [checkpointInterval]) plus a 64-entry margin;
         * when either is not positive (no reservoir read) the 4096 fallback holds.
         */
        internal fun integrityLedgerCapacity(reservoirCapacityBytes: Int, checkpointInterval: Int): Int =
            if (reservoirCapacityBytes > 0 && checkpointInterval > 0) reservoirCapacityBytes / checkpointInterval + 64 else 4096

        /**
         * Pure-function policy: returns true when a failing selector SET_CUR
         * should cause session abort. Callable without a [PacedStreamingSession] instance,
         * specifically to keep [ClockSelectorSessionPolicyTest] free of Android/USB
         * construction dependencies.
         *
         * REQUIRED → abort. OPTIONAL → continue. SKIP → never reached in production.
         */
        internal fun shouldAbortOnSelectorFailure(
            setCurBehavior: com.voxmachinaaudio.player.audio.device.SetCurBehavior,
        ): Boolean = setCurBehavior == com.voxmachinaaudio.player.audio.device.SetCurBehavior.REQUIRED

        /**
         * Whether this session is permitted to attempt native feedback interpretation discovery. Permitted only when the session's GET_CUR clock readback matched the requested rate — a discovered octave shift is never the sole rate witness for a readback-null session (this function is the sole Kotlin boundary enforcing it).
         *
         * `clockReadbackRateHz == null` (every UAC1 session; a UAC2 session whose `clockReadbackSupport` yields no value) is NOT_PERMITTED — there is no independent witness to cross-check a discovered shift against. Callable without a [PacedStreamingSession] instance: the session is constructible on the JVM under Robolectric (`PacedStreamingSessionRefusedChainTest` drives the real `start()`), but the decision is made here, in a pure function, so its test needs neither a session nor a runner.
         *
         * Caution: `!isClockReadbackMismatch(...)` is NOT equivalent — its negation admits a null readback as permitted, which this function must never do.
         */
        internal fun computeFeedbackDiscoveryPermitted(
            clockReadbackRateHz: Int?,
            requestedRateHz: Int,
        ): Boolean = clockReadbackRateHz != null && clockReadbackRateHz == requestedRateHz

        /**
         * The one resolution of the post-SET_INTERFACE dwell: the listener's override, else
         * `PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS`. A session hands exactly this
         * value to the native open (`start()`), and `SessionFactory` stamps the same call's result
         * into `TransportConfig.postSetInterfaceDelayMs` at assembly, so the `[TRANSPORT CONFIG]`
         * export names the dwell the session used and the two cannot drift.
         */
        internal fun resolvePostSetInterfaceDelayMs(overrideMs: Int?): Int =
            overrideMs ?: com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_POST_SET_INTERFACE_DELAY_MS

        /**
         * Compute a ~10ms chunk size aligned to a whole USB packet cycle.
         *
         * 44.1kHz is the canonical wound here:
         * - 480 frames @ 44.1kHz = 10.88ms, which spans 11 one-millisecond service
         *   intervals and forces a short final packet on every write.
         * - 441 frames = exactly 10ms and lands cleanly on the packet cadence.
         *
         * LAW: chunk sizing is derived from time and packet cadence, not a
         * 48kHz-biased floor. The hot loop must not manufacture chronic short packets.
         */
        fun framesPerChunkForSampleRate(sampleRateHz: Int, packetRateHz: Int): Int =
            UsbIsoMath.alignedChunkFrames(sampleRateHz, packetRateHz)

        /**
         * Number of chunks to write before starting the pacing clock.
         * Pre-roll primes the USB URB queue so the device has continuous
         * data from the very first audible moment.
         *
         * 10 chunks × framesPerChunk = ~100ms at any sample rate.
         * (e.g. 48kHz: 10×480=4800 frames, 192kHz: 10×1920=19200 frames)
         * The native transport will have a full URB queue before the
         * pacing clock starts.
         *
         * 100ms provides sufficient margin to absorb thread-scheduling
         * jitter during the pacing clock's initial convergence period.
         * Pre-roll writes silence only — framesEmitted stays at 0.
         * The first real audio frame is the first sample of the song.
         */
        private const val PRE_ROLL_CHUNKS = 10

        /**
         * Maximum wall-clock time to wait for source data during pre-roll,
         * in milliseconds. If the source cannot produce enough data within
         * this window (e.g. decoder startup latency), pre-roll ends
         * early with whatever was written. Prevents indefinite hang.
         */
        private const val PRE_ROLL_TIMEOUT_MS = 500L

        /**
         * Pre-open settle, in milliseconds: kernel time to drain bandwidth
         * reservations left by a previous session before native open attempts
         * SET_INTERFACE on a higher-bandwidth alt-setting. One symmetric value
         * for every session start, regardless of incoming subslot size.
         */
        private const val PRE_OPEN_SETTLE_MS = 60L

        /**
         * Wall-clock timeout (nanoseconds) before declaring decoder starvation.
         * 5 seconds of real elapsed time with no frames produced — even a heavily
         * backgrounded process gets some CPU slices over 5s, so this catches
         * genuinely broken decoders without false-positiving on scheduling delays.
         * Law T13: unbounded silence from a stalled decoder is undiagnosed failure.
         *
         * This budget was sized for LOCAL reads (storage I/O + decode). Network
         * sessions select [NETWORK_STARVATION_TIMEOUT_NS] instead via
         * [starvationTimeoutNsFor] — see that constant for the network budget.
         * Local sessions keep this value byte-identical.
         */
        internal const val STARVATION_TIMEOUT_NS = 5_000_000_000L

        /**
         * Wall-clock starvation ceiling (nanoseconds) for NETWORK-sourced
         * sessions.
         *
         * **Budget: 30 seconds, matching the OkHttp streaming client's
         * `readTimeout` (`VoxNetworkModule.streamingClient`).**
         * A mid-play WiFi hiccup parks the producer inside a blocking
         * `NetworkInputStream.read`; that read is itself bounded by the 30s
         * transport timeout (and, past it, by the bounded mid-stream reconnect
         * on the same stream). Killing the session at 5s — a budget derived
         * from local storage latency — fused the session before the transport
         * layer got its full chance: the ring (10s cap 2MB ≈ 1.4–5.9s of PCM
         * by rate) drains in seconds while the 30s ADAPTIVE reservoir may
         * still be sounding. 30s lets the transport exhaust its own budget
         * (timeout → reconnect → recovery or typed failure) before the
         * session declares death; the typed [StreamStallPhase.STALLED]
         * surface keeps the window honest on-glass the whole time.
         */
        internal const val NETWORK_STARVATION_TIMEOUT_NS = 30_000_000_000L

        /**
         * Pure ceiling selection: NETWORK-sourced sessions get the transport-
         * budget ceiling, everything else keeps the local 5s fuse untouched.
         * Pinned by [StarvationCeilingTest] without constructing a session.
         */
        internal fun starvationTimeoutNsFor(networkSourced: Boolean): Long =
            if (networkSourced) NETWORK_STARVATION_TIMEOUT_NS else STARVATION_TIMEOUT_NS

        /**
         * Pure message selection for the stall fuse, shaped like
         * [starvationTimeoutNsFor] and pinned the same way ([StarvationCeilingTest]): a MODULATED
         * session's fuse speaks the stalled-stream voice - the text carries
         * [ErrorCode.MODULATED_STALL_MARKER], which both humanizer tables map to E17 BEFORE their E02
         * arm - and every other session keeps the decoder text byte-identical (E02). The voice is
         * CAUSE-NEUTRAL: it says the modulated stream stalled, never why (the fuse cannot know). The
         * modulated text must never contain the substring the E02 arm keys on ("starvation").
         */
        internal fun starvationMessageFor(modulated: Boolean, elapsedSeconds: String): String =
            if (modulated) {
                "${ErrorCode.MODULATED_STALL_MARKER}: no modulated DSD for ${elapsedSeconds}s"
            } else {
                "Decoder starvation: no frames for ${elapsedSeconds}s"
            }

        /**
         * Compute the DSD idle fill byte from bit-order truth.
         *
         * 0x69 = DSD idle pattern (MSB-first). When reverseBits=true (LSB-first / DSF),
         * the byte is mirrored via [DsdBitUtils.BIT_REVERSE]. Matches the derivation at
         * session-open (PSS:~1740–1744) — extracted here so T14 rebind and session open
         * share a single authoritative source.
         */
        internal fun computeSilenceByte(reverseBits: Boolean): Int =
            if (reverseBits)
                com.voxmachinaaudio.player.audio.dsd.DsdBitUtils.BIT_REVERSE[0x69].toInt() and 0xFF
            else 0x69

        /**
         * Build a 2-frame silence pattern from an explicit bit-order flag.
         *
         * Parallel to [buildSilencePattern] but takes [reverseBits] directly (resolved by
         * the caller) rather than a [DsdStreamInfo]. Used by the T14 cut body rebind
         * cluster where the new track's bit-order is already known from [T14Request.reverseBits],
         * and constructing a new [DsdStreamInfo] would be unnecessary overhead.
         */
        internal fun buildSilencePatternFromBitOrder(
            domain: com.voxmachinaaudio.player.audio.source.PipelineDomain,
            spec: com.voxmachinaaudio.player.audio.StreamSpec,
            bytesPerFrame: Int,
            reverseBits: Boolean,
        ): ByteArray {
            val pattern = ByteArray(bytesPerFrame * 2)
            when (domain) {
                com.voxmachinaaudio.player.audio.source.PipelineDomain.DOP -> {
                    val idle: Byte = if (reverseBits)
                        com.voxmachinaaudio.player.audio.dsd.DsdBitUtils.BIT_REVERSE[0x69].toByte()
                    else 0x69.toByte()
                    for (ch in 0 until spec.channelCount) {
                        val baseEven = ch * spec.subslotSize
                        pattern[baseEven] = idle
                        pattern[baseEven + 1] = idle
                        pattern[baseEven + 2] = 0x05
                        val baseOdd = bytesPerFrame + ch * spec.subslotSize
                        pattern[baseOdd] = idle
                        pattern[baseOdd + 1] = idle
                        pattern[baseOdd + 2] = 0xFA.toByte()
                    }
                }
                // DSD_MODULATED: the wire is native DSD, MSB-first, so the idle byte is 0x69 as native.
                com.voxmachinaaudio.player.audio.source.PipelineDomain.DSD_NATIVE,
                com.voxmachinaaudio.player.audio.source.PipelineDomain.DSD_MODULATED -> {
                    val idleByte = if (reverseBits)
                        com.voxmachinaaudio.player.audio.dsd.DsdBitUtils.BIT_REVERSE[0x69].toByte()
                    else 0x69.toByte()
                    pattern.fill(idleByte)
                }
                else -> { /* PCM: zeros (default) */ }
            }
            return pattern
        }


        /**
         * Pause-path WL budget: 30 minutes. Sized to cover the longest pause
         * a user is likely to take mid-session. Under setReferenceCounted(false),
         * calling acquire(PAUSE_WAKE_LOCK_TIMEOUT_MS) resets the timeout regardless
         * of prior held state.
         *
         * Internal for testing — [SustainedVigilWakeLockTest] verifies the constant.
         */
        internal const val PAUSE_WAKE_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        /**
         * Compute the WakeLock timeout for a given frame horizon.
         *
         * `timeoutMs = (remaining * 1000L) / sampleRateHz + 10_000L`
         *
         * [remaining] is clamped to 0 so a negative difference (framesEmitted
         * briefly ahead of targetFrames at drain boundary) does not produce a
         * negative timeout — the +10_000L floor keeps the lock alive through
         * the drain window.
         *
         * Internal for testing — [SustainedVigilWakeLockTest] exercises the formula
         * directly without running the pacing loop.
         */
        internal fun computeWakeLockTimeoutMs(
            targetFrames: Long,
            framesEmitted: Long,
            sampleRateHz: Int,
        ): Long {
            val remaining = (targetFrames - framesEmitted).coerceAtLeast(0L)
            return (remaining * 1000L) / sampleRateHz + 10_000L
        }

        /** §SC3: Build a 2-frame silence pattern for drain-pause. */
        private fun buildSilencePattern(
            domain: com.voxmachinaaudio.player.audio.source.PipelineDomain,
            spec: com.voxmachinaaudio.player.audio.StreamSpec,
            bytesPerFrame: Int,
            dsdStreamInfo: com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo?,
        ): ByteArray {
            val reverseBits = dsdStreamInfo?.bitOrder ==
                com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST
            return buildSilencePatternFromBitOrder(domain, spec, bytesPerFrame, reverseBits)
        }
    }


    private val _state = AtomicReference(SessionState.IDLE)
    private val _stateFlow = MutableStateFlow(SessionState.IDLE)
    override val state: StateFlow<SessionState> = _stateFlow.asStateFlow()

    private val _snapshots = MutableStateFlow<SessionSnapshot?>(null)
    override val snapshots: StateFlow<SessionSnapshot?> = _snapshots.asStateFlow()

    @Volatile
    private var stopRequested = false
    private val pauseRequested = AtomicBoolean(false)

    /** Read-only view of the pause request, for the bridge's cut-over discriminator. */
    val isPauseRequested: Boolean get() = pauseRequested.get()

    /** §SC4: Drain-swap pending signal. Engine sets, drain-wait gate consumes. */
    private val _drainSwapPending = AtomicBoolean(false)
    fun signalDrainSwapPending() { _drainSwapPending.set(true) }

    /** Withdraw an unconsumed drain-swap signal (the staged swap was withdrawn). */
    fun clearDrainSwapPending() { _drainSwapPending.set(false) }

    /**
     * T14 request slot (queued, not yet drained).
     *
     * Engine-thread callers store a [T14Request] via [enqueueImmediateCut]; the
     * pacing-loop T14 gate drains it with `getAndSet(null)` and promotes to
     * [_inFlightRequest] for the duration of the cut. The combined disjunction
     * `_t14Request.get() != null || _inFlightRequest != null` spans the full
     * commit-pending window observed by [isImmediateCutCommitPending].
     */
    private val _t14Request: AtomicReference<T14Request?> = AtomicReference(null)

    /**
     * T14 request currently mid-cut on the
     * pacing thread (dequeued but not yet acked). Non-null only inside the T14
     * gate's `try { ... } finally { _inFlightRequest = null }` block.
     *
     * Read by [isImmediateCutCommitPending] (disjunction with [_t14Request]) so the
     * commit-pending window stays asserted across the entire cut, not just the
     * enqueue→dequeue interval. Read by [stop] to release any mid-cut ack awaiter.
     *
     * `@Volatile` for cross-thread visibility: written by pacing thread, read by
     * bridge coroutine (via accessor) and stop() caller.
     */
    @Volatile private var _inFlightRequest: T14Request? = null

    /**
     * Public read accessor for the T14 commit-pending window. Used as a
     * belt-and-suspenders live-flag by the publication layer alongside the primary
     * snapshot-captured [SessionDiagnostics.trackOffsetFrames] pair.
     *
     * The window is "commit pending" because the cut is not proven audible
     * until the pacing thread acks Success.
     *
     * Backed by the disjunction of the two T14 slots: `_t14Request` (queued,
     * pre-drain) OR `_inFlightRequest` (mid-cut, post-drain-pre-ack). Together
     * these span the full `enqueue → ack` interval; neither alone covers both
     * ends.
     */
    val isImmediateCutCommitPending: Boolean
        get() = _t14Request.get() != null || _inFlightRequest != null

    /**
     * Snapshot-captured track-offset pair.
     *
     * The session captures the SLM-owned `trackOffsetFrames` at each snapshot
     * emission so that downstream consumers compute track-relative position from a
     * COHERENT pair `(framesEmitted, trackOffsetFrames)` drawn from the same instant.
     *
     * Without this, SLM would read live `trackOffsetFrames` (updated by the bridge
     * on T14 to 0) while processing a stale pre-skip snapshot (framesEmitted carrying
     * the old session-continuous count), producing the hardware-observed position flash.
     *
     * Installed by [SessionLifecycleManager] post-construction. Defaults to a constant
     * 0 so tests and session-factory paths that don't wire the provider see
     * `trackOffsetFrames=0` (equivalent to no track-offset adjustment).
     */
    @Volatile
    var trackOffsetFramesProvider: () -> Long = { 0L }

    /**
     * Track-generation coherence token.
     *
     * Written by the bridge at every track-commit site (T14 / drain-swap /
     * StartTrack / cold-start adoption) to the generation value authoritative at
     * that commit (see `PlaybackQueueCoordinator.currentGeneration`). Captured in
     * each `SessionDiagnostics` emission and propagated through `PacingDiagnostics`.
     *
     * Publication consumers (`SessionLifecycleManager` → `PacingDiagnostics` →
     * `PlaybackViewModel` / `MediaSyncProjection`) check
     * `pacing.trackGeneration == queue.currentGeneration` to prove the
     * (queue metadata, pacing diagnostics) pair is drawn from the same track
     * epoch. Mismatch → coerce position to 0 (pacing is stale relative to the
     * queue's current track). The check is LEVEL-triggered — evaluated on every
     * emission — not edge-triggered on URI change, closing the residual race
     * where a later non-queue-carrying emission would have re-enabled stale
     * pacing after a one-shot reset.
     */
    private val _currentTrackGeneration = AtomicLong(0L)

    /** Track-generation coherence token. Readable from any thread via atomic get. */
    val currentTrackGeneration: Long get() = _currentTrackGeneration.get()

    /**
     * Advance [currentTrackGeneration] to [target] using a monotonic-max update.
     *
     * Safe to call from any thread. If [target] is less than the current value (e.g.
     * a stale T14 continuation racing against a newer one), the update is a no-op.
     * Returns the value actually stored after the update.
     *
     * Used uniformly by ALL `currentTrackGeneration` write sites for defense-in-depth
     * and surface uniformity: T14 Success path (where monotonicity is mandatory due to
     * §TR7 concurrent Phase B continuations on Dispatchers.IO), drain-swap commit
     * (`applyBoundaryTransition`, pacing-thread-owned single-writer — equivalent to
     * plain `set` here), and session-adoption seeding (`SessionCreationDispatcher`,
     * job-cancel-serialized — also equivalent to plain `set`). The `cleanupQueue`
     * terminal-reset site is on the QEB-owned `queueSessionGeneration` field, not
     * this one; PSS's `_currentTrackGeneration` is per-session and dies with the
     * session object.
     */
    internal fun monotonicAdvanceTrackGeneration(target: Long): Long =
        _currentTrackGeneration.updateAndGet { current -> maxOf(current, target) }

    /** True when emission is complete. Read by engine for drain-phase detection.
     *  Never falsified by pause (§SC3). */
    @Volatile var emissionComplete: Boolean = false
        private set

    /**
     * The LIVE join host of the engine DSD-to-PCM pipeline (a
     * getter, because the installed pipeline changes at each commit); null off that lane. On a reservoir transport
     * the decimator producer HOLDs at the end of its track until B is staged or the bridge declares the end; the pacing
     * loop reads the host to leave emission for the unfused drain-wait while the hold awaits its verdict, and to re-enter
     * emission when it no longer does.
     */
    @Volatile var heldSourceJoin: (() -> com.voxmachinaaudio.player.audio.dsd.DsdJoinHost?)? = null

    /** Promoted from local in start() for pause/seek visibility across threads. */
    private val _framesEmitted = AtomicLong(0)

    /** Session-continuous frames emitted. §PS6: subtract [trackOffsetFrames] for track-relative position. */
    val framesEmitted: Long get() = _framesEmitted.get()

    /**
     * True when this session is the modulated DSD family ([PipelineDomain.DSD_MODULATED]). Exactly three readers
     * OUTSIDE this class, each for its own question:
     *  - the Engine's step-down binding (`PlaybackEngine.newModulatorStepDown`'s `sessionIsModulated`), which keys
     *    the starvation CONFESSIONS on the session being judged rather than on the live policy, so a creed left
     *    mid-track never silences a starvation;
     *  - the lifecycle manager's snapshot collector (`SessionLifecycleManager.launchSnapshotCollection`), which
     *    reads it once per session to run the modulator-cost seat only on a modulated one;
     *  - the STOPGAP guard in `QueueEventBridge.executeQueueImmediateCutSwap`, which
     *    withdraws T14 from the modulated family (a Modulated skip takes the cold-start door). It is NOT a
     *    payload-admission decision. The guard and this mention are deleted together when the stopgap is removed, leaving two readers.
     * Inside the class: [admitsPayload], the one family decision the queue bridge's six DSD doors CALL (which
     * PAYLOADS may join this session; apart from the stopgap above, the bridge never reads this flag itself), and
     * the session's own starvation voice and snapshot cadence.
     */
    val isModulatedDsd: Boolean get() = pipelineDomain == PipelineDomain.DSD_MODULATED

    /**
     * The ONE cross-family admission decision: a payload joins this
     * session's DSD byte side only when its family matches the session's - a modulated payload joins
     * only a modulated session (a file-DSD session holds DSD stream info and a bit-order-bound
     * assembler the payload has no truth for), and a file-DSD payload (DoP or Native) never joins a
     * modulated one (which has neither). The queue bridge's three immediate-cut doors and three
     * drain-swap doors fail CLOSED on `false`, each keeping its own log line and exit.
     */
    fun admitsPayload(payload: SessionPayload): Boolean =
        (payload is SessionPayload.ModulatedPayload) == isModulatedDsd
    /**
     * The pending seek: target frame and the join host's veto stamp as ONE immutable pair in ONE atomic, so the pacing
     * loop's claim can never take a target with another seek's stamp. Null = no seek pending. Set by seekTo(),
     * consumed by pacing loop. (F11) Coalescing keeps the latest target and the highest stamp.
     */
    private class SeekRequest(val frame: Long, val vetoStamp: Long)
    private val pendingSeek = AtomicReference<SeekRequest?>(null)

    /** Post [claimed] through [onSeekRequested] with its veto stamp armed on the join host that will post it. */
    private fun invokeSeekRequested(claimed: SeekRequest): Long? {
        val host = if (claimed.vetoStamp > 0L) heldSourceJoin?.invoke() else null
        host?.armSeekStamp(claimed.vetoStamp)
        try {
            return onSeekRequested?.invoke(claimed.frame)
        } finally {
            host?.armSeekStamp(0L)
        }
    }
    /** Pacing clock origin — mutable for clock recalibration on resume/seek. */
    private var clockStartNs: Long = 0

    /**
     * Callback invoked when the pacing loop detects a seek.
     * The engine sets this to signal the producer pipeline to seek.
     * Session doesn't know about pipeline internals — clean boundary.
     */
    /**
     * Callback invoked when the pacing loop detects a seek.
     * Returns the actual frame position the source landed on (may differ from
     * requested due to DSF block alignment). Null callback = identity (seekTarget).
     */
    /** `@Volatile` — bridge IO writes via [bindIntegerSeek]/rebind, pacing thread reads. */
    @Volatile var onSeekRequested: ((Long) -> Long)? = null

    /** §SC11: Callback fired when a boundary marker is crossed (wire-deployed).
     *  Called once per marker, with the marker's epoch. Engine validates epoch
     *  against cancellationEpoch (§SC25) before applying Phase B. */
    var onBoundaryReached: ((epoch: Int) -> Unit)? = null

    /**
     * Scrobble event listener.
     * Set by [SessionCreationDispatcher.adoptSession]. Called from the pacing hot path
     * ([onFramesDelivered]) and seek sites ([onSeek]). Must be zero-allocation.
     * @Volatile ensures cross-thread visibility (engine thread writes, pacing thread reads).
     */
    @Volatile var scrobbleListener: ScrobbleEventListener? = null

    /**
     * Mid-stream stall callback.
     *
     * Set by [SessionCreationDispatcher.adoptSession] to the
     * `EngineDiagnosticsPublisher.markStreamStalled` / `clearStreamStalled`
     * pair — the session stays free of any direct diagnostics-publisher
     * dependency, riding the same post-construction callback seam as
     * [scrobbleListener] / [onSeekRequested]. `@Volatile`: engine thread
     * writes at adoption, pacing thread reads.
     *
     * Invocation contract (all sites on the pacing thread — `start()` IS the
     * pacing thread's body, including its `finally`):
     * - `invoke(true)` on EVERY starved iteration — level-triggered, not
     *   edge-gated. The publisher dedupes
     *   (value-guarded StateFlow update), so re-marks are emission-free; the
     *   level trigger is what makes a cross-session stale-clear interleave
     *   self-healing within ~1ms (a still-starving loop
     *   re-asserts its own truth).
     * - `invoke(false)` at every recovery / starvation-debt reset site
     *   (frames produced, seek, pause-resume, drain-swap arm/commit), at
     *   Phase-1 emission exit, and unconditionally in the session `finally` —
     *   STALLED cannot latch past this session on any exit path.
     */
    @Volatile var onStreamStallChanged: ((stalled: Boolean) -> Unit)? = null

    /**
     * Live network-source truth.
     *
     * Set by [SessionCreationDispatcher.adoptSession] to
     * `{ PrewarmController.isHttpUri(activeTrackUriString()) }` — the SAME
     * predicate + URI truth the prewarm budget arms already use
     * (`prewarmReadyLatchSecondsFor`), read LIVE so mixed local↔network
     * queues stay truthful across T14 / drain-swap track boundaries
     * (`activeTrackUriString` is rewritten at every commit site: cold-start
     * `:2389`, T14 `:3439`, drain-swap §TR6(a) step 4 — all in
     * `QueueEventBridge`). Mirrors the established live-first-read idiom
     * ([onSeekRequested]'s live pipeline-rate derivation) instead of a
     * constructor-baked flag that would lie after a same-regime swap.
     *
     * Consulted only on the starved path (≤1/ms while already silent) by
     * [starvationTimeoutNsFor]. Null (JVM tests, pre-adoption) → false →
     * local 5s fuse.
     */
    @Volatile var isNetworkSourced: (() -> Boolean)? = null

    /**
     * The Passage config, published by the bridge as one immutable
     * value ([PassageConfig]). Replaced whole through this single `@Volatile` reference, never
     * mutated; the bridge is the only writer, and a throw while computing it stores
     * [PassageConfig.NONE]. **The pacing thread reads it once per chunk, whole (the hold's
     * engagement); the arm's validation reads none of it.** Starts [PassageConfig.NONE] (ineligible), so a session no publish has
     * reached behaves exactly as today.
     */
    @Volatile internal var passageConfig: PassageConfig = PassageConfig.NONE

    /**
     * The Passage's host (`charter.D1` widened), created by the pacing thread
     * at the config's first natural eligibility and shared with the float assembler. **Null off Wide**, and under
     * Wide until a natural fade is eligible; every Passage branch in this class is behind it. Pacing-thread-owned
     * (`arch.DSP.1(b)`): written and read on the pacing thread, which also runs the bridge's placement. The host
     * is also created for a skip-eligible config; the host's states stay the pacing thread's alone, and the two
     * cross-thread views are the derived fields below.
     */
    internal var passageHost: PassageHost? = null

    /**
     * Read by the bridge at the tap: the host exists, is IDLE and has its skip segment. False off Wide.
     * Derived by the pacing thread once per chunk (and at the cut's load), never latched: it is stale by at most one
     * chunk, and the cut re-validates on the pacing thread anyway.
     */
    @Volatile internal var skipFadeReady: Boolean = false
        private set

    /**
     * The count of drain-swap commits this session has advanced the queue pointer for, every one counted
     * (same-rate included, which HWSS `swapEpoch` misses). Bumped ONCE per commit by the bridge's commit callback, as the
     * first act of its one `queueLock` hold (the hold that runs the stale-epoch fence,
     * advances the pointer and takes the pending ledger), so the count moves on every path: a commit that aborts on a
     * stale epoch, a voided commit (StopSession) and a landed one alike. No tap can fall between the pointer advance and
     * the ledger, so one bump covers both. Only compared for equality. Read by
     * the tap in its pending-ledger hold and by the skip's withdrawal gate.
     */
    internal val drainCommits = java.util.concurrent.atomic.AtomicLong()

    /**
     * Read by the gain route: a skip-loaded host is active (loaded, its mix not yet complete), or the skip
     * span's end has not yet deployed (see [skipSpanEndFrames]), which lies past the crossfade's edge. False off Wide. Derived by the
     * pacing thread once per chunk and at the cut's load (before the ack, so the T14 seed's writes route UPDATE_PENDING); stale by at
     * most one chunk afterwards, which the native FIFO absorbs (empty falls to live).
     */
    @Volatile internal var skipFadeActive: Boolean = false
        private set

    /** The fade floor (max(20 ms, one chunk)) in frames, published before [skipFadeReady] turns true; the tap's Sf floor. */
    @Volatile internal var skipFadeFloorFrames: Long = 0L
        private set

    // Pacing thread only. The end, in emitted frames, of the skip span whose gain route must stay open (the cut plus the
    // mix); -1 = none. The route stays open until the DEPLOYED position (emitted minus the pipeline depth) passes it,
    // not merely until the span is emitted. Cleared with the Passage at its dispose sites.
    private var skipSpanEndFrames = -1L

    // The skip segment is allocated once per session by a one-shot background task and handed over here; the pacing
    // thread adopts it into the host and never allocates.
    @Volatile private var skipSegmentAlloc: SkipSegment? = null
    private var skipSegmentRequested = false

    /**
     * The pacing thread's write of the track offset (`SessionLifecycleManager.trackOffsetFrames`), wired
     * beside [trackOffsetFramesProvider]. Used only by a skip-fade T14 (its cut resets the offset to 0 in place of the
     * bridge's post-ack write, and the A-alone prefix moves it). A no-op until wired.
     */
    var trackOffsetFramesSetter: (Long) -> Unit = {}

    /**
     * The policy this session's spec was CLASSIFIED under
     * (`SessionCreationDispatcher.SessionCreationContext.policyClassifiedUnder`), null for
     * a scan-probe spec that carries none. This is NOT the build's non-null `assemblyPolicy`,
     * which takes the live policy for such a spec: the dispatcher stamps only the nullable one here.
     * Set once by the dispatcher at install, before the session
     * starts, and never changed. This is the session's OWN classification: unlike the engine's
     * `sessionFidelityPolicy` it has no fallback to the scan stamp or to the live preference, so a
     * policy flipped since the session was built cannot make it read Wide. Null is ineligible for
     * the Passage ([PassageEligibility]).
     */
    @Volatile var policyClassifiedUnder: com.voxmachinaaudio.player.common.FidelityPolicy? = null

    /**
     * Invoked on the pacing thread once the sink is open and the
     * transport strategy is settled ([isReservoirTransportLive] is only true from here). Set by the
     * dispatcher at install to the bridge's Passage publish, which is the "session start" publish site.
     * Exception-fenced at the call site; null (JVM tests, pre-adoption) is a no-op.
     */
    @Volatile var onTransportSettled: (() -> Unit)? = null

    /** The session's output rate in Hz: the frame domain of the Passage config's durations. */
    val outputRateHz: Int get() = spec.sampleRateHz

    /** True when this session carries the float payload domain (the Passage's only domain). */
    val isFloatPayloadDomain: Boolean get() = pipelineDomain == PipelineDomain.FLOAT32

    /**
     * True when the sink's transport is the RESERVOIR strategy, read live from the open sink
     * (false before the sink opens, and for any non-native sink). Not the cached
     * [isReservoirStrategy], which the pacing thread owns and settles at sink open.
     */
    val isReservoirTransportLive: Boolean
        get() = (sink as? NativeUsbByteSink)?.transportStrategy() == 1

    /** §SC17: Clear boundary marker FIFO and fired events. */
    fun clearBoundaryMarkers() {
        (sink as? NativeUsbByteSink)?.clearBoundaryMarkers()
    }

    /** §SC22: Set boundary marker at current cumulative written bytes. */
    fun setBoundaryMarker(epoch: Int) {
        (sink as? NativeUsbByteSink)?.setBoundaryMarker(epoch)
    }

    /** Reset native DoP marker state. Called by engine from seek callback
     *  with track-relative aligned frame parity. Session owns the sink. */
    fun resetDopMarker(even: Boolean) {
        (sink as? NativeUsbByteSink)?.resetDopMarker(even)
    }

    /** Pending gains for blast-window prevention. Set by engine before start.
     *  Applied by pacing thread after sink.open(), before first frame read.
     *  [setNativeGain] always updates these first, ensuring pre-open writes survive.
     *  Per-channel pair. */
    @Volatile var pendingGainLeft: Float = 1.0f
    @Volatile var pendingGainRight: Float = 1.0f

    /** The audio-focus duck as a linear scale, cached beside [pendingGainLeft] / [pendingGainRight]
     *  and re-pushed at open (nativeOpenIsoOutput resets the native duck scale to 1.0). */
    @Volatile var pendingDuckScale: Float = 1.0f

    /** N1: set the native duck scale (live, lock-free). Always caches first so a pre-open write survives. */
    fun setNativeDuckScale(scale: Float) {
        pendingDuckScale = scale
        (sink as? NativeUsbByteSink)?.setDuckScale(scale)
    }

    /** Set native post-reservoir gain. Always caches to [pendingGainLeft] /
     *  [pendingGainRight], then pushes to native if sink is open. Pre-open writes
     *  survive via the pending pair. */
    fun setNativeGain(linearGainLeft: Float, linearGainRight: Float) {
        pendingGainLeft = linearGainLeft
        pendingGainRight = linearGainRight
        (sink as? NativeUsbByteSink)?.setGain(linearGainLeft, linearGainRight)
    }

    /** The normalization factor, split from the lever pair.
     *  Pre-open cache applied after sink.open() beside [pendingGainLeft] / [pendingGainRight]
     *  (nativeOpenIsoOutput resets the native factor to unity). Always the NEWEST value —
     *  a staged or pending-updated write that never reached an open sink is, at open, simply
     *  the live factor (nothing is in the reservoir yet to wait behind). */
    @Volatile var pendingNormalization: NormalizationPair = NormalizationPair.UNITY

    /** Push one normalization write to the native transport per its [NormalizationWrite]
     *  (see that enum for the three shapes). Caches to [pendingNormalization] first so a
     *  pre-open write survives. A [NormalizationWrite.STAGE_AT_BOUNDARY] write arrives on
     *  the pacing thread inside the §TR6(a) commitCallback, before [setBoundaryMarker],
     *  under the same written-cursor value (see [NativeUsbByteSink.stageNormalizationAtBoundary]). */
    fun setNativeNormalization(pair: NormalizationPair, write: NormalizationWrite) {
        pendingNormalization = pair
        val nativeSink = sink as? NativeUsbByteSink ?: return
        when (write) {
            NormalizationWrite.LIVE -> nativeSink.setNormalization(pair.factor, pair.ceiling)
            NormalizationWrite.STAGE_AT_BOUNDARY -> nativeSink.stageNormalizationAtBoundary(pair.factor, pair.ceiling)
            NormalizationWrite.UPDATE_PENDING -> nativeSink.updatePendingNormalization(pair.factor, pair.ceiling)
        }
    }

    private var outcome: SessionOutcome? = null
    private var errorMessage: String? = null

    /** §SC2: Settled transport strategy. Set once after sink open. */
    private var isReservoirStrategy: Boolean = false

    /** Kotlin-side SET_CUR result. True if controlTransfer succeeded. */
    private var setCurSucceeded: Boolean = false

    /** Raw controlTransfer return code. Positive = bytes transferred, negative = errno. */
    private var setCurResultCode: Int = 0

    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers attempted this session. */
    private var selectorControlsIssued: Int = 0
    /** Number of SET_CUR(CS_CLOCK_SELECTOR_CONTROL) transfers that returned an error. */
    private var selectorControlsFailed: Int = 0

    /** Clock rate read back via GET_CUR after SET_CUR. Null if unsupported or skipped. */
    private var clockReadbackRateHz: Int? = null

    /** CS_CLOCK_VALID_CONTROL poll result. */
    private var clockValidPollResult: ClockValidPollResult = ClockValidPollResult.UNSUPPORTED
    /** Wall-clock ms spent polling clock lock status. */
    private var clockValidPollElapsedMs: Long = 0

    /**
     * Rate the UAC1 endpoint SET_CUR proceeded at (USB Audio 1.0
     * §5.2.3.2.3.1). 0 when no UAC1 SET_CUR was issued (D0-clear, or a UAC2 session) and 0
     * on a REFUSED witness. Read in emitSnapshot → SessionDiagnostics → PacingDiagnostics;
     * surfaced by the UAC1_SWITCHED diagnostic arm (deriveRateSwitchOutcome, SLM,
     * AdvancedDiagnosticsScreen).
     */
    private var uac1RateSwitchAcceptedHz: Int = 0

    /**
     * The UAC1 SetCurWitness record — SET_CUR rc/elapsed,
     * settle, GET_CUR read series, verdict. Null on a UAC2 or D0-clear session. Write-once
     * below, BEFORE the refused-path throw, so the error-path snapshot carries it (no lie
     * window). One of the ten clock-adjacent fields.
     */
    private var setCurWitness: SetCurWitness? = null


    private val claimedInterfaces = mutableListOf<Int>()

    /** The capture interface's claim, tracked apart from [claimedInterfaces]: the target claim keeps its
     *  fail-fast, and a capture claim alone can never satisfy it. Empty unless the answering mode was
     *  attempted. Released with the target claim, after the sink closes. */
    private val captureClaimedInterfaces = mutableListOf<Int>()

    /** The capture alt resolved once at the claim ([captureAltFor]) and handed to the sink: non-null only when
     *  the profile carries a source, the capacity rule passes at this rate, and the capture interface was
     *  claimed in full. A failed capture claim only keeps the mode off. */
    private var answeringCaptureAlt: AnsweringWitness.CaptureAlt? = null

    /** The refusal the session itself made ([AnsweringCause.CAPACITY_MISS], [AnsweringCause.CLAIM_REFUSED]). */
    private var answeringSessionCause: AnsweringCause = AnsweringCause.OFF

    /** Contract flag — set after sink.close() in the finally block.
     *  releaseClaimedInterfaces() checks this to enforce ordering. Releasing interfaces while
     *  native transport holds URBs is undefined behavior in the Linux USB stack.
     *  charter.§I.1: fail at the seam. */
    @Volatile private var sinkClosed = false


    override fun start() {
        check(transition(SessionState.IDLE, SessionState.STARTING)) {
            "start() requires IDLE state, current: ${_state.get()}"
        }

        // Elevate thread priority before any audio work.
        // THREAD_PRIORITY_URGENT_AUDIO (-19) is the highest non-real-time
        // priority on Linux — same level as AudioFlinger's mixer thread.
        // At -16 (AUDIO), any thread at -17 to -19 can preempt us.
        // At -19, only SCHED_FIFO (root-only) can preempt. We fill USB
        // URBs on the same deadline as AudioFlinger fills HAL buffers.
        // Must be set on the calling thread — affects only this thread.
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val sessionThreadPriority = Process.getThreadPriority(Process.myTid())
        Log.i(TAG, "Session thread priority: $sessionThreadPriority")

        // Wake lock is pre-acquired by the adapter layer with appropriate timeout.
        // Session only logs and releases. Law D1: session does not own Context.
        if (wakeLock != null) {
            Log.i(TAG, "Wake lock active: ${wakeLock.isHeld}")
        }

        var sinkOpened = false
        _framesEmitted.set(0)
        // Local cache of _framesEmitted for hot-path performance.
        // Written back to _framesEmitted.set() on every increment.
        // Pause/seek read _framesEmitted directly (cross-thread).
        var framesEmitted = 0L
        // The commit count at the last seek. While it still equals the live count the written track was reached by a seek,
        // so the frame count is its position only as far as its source seeks exactly. Pacing thread.
        var seekedAtCommits = -1L
        var latestDriftNs = 0L
        var peakDriftNs = 0L
        var peakPositiveDriftNs = 0L
        var positiveDriftOver250usCount = 0L
        var positiveDriftOver500usCount = 0L
        var positiveDriftOver1msCount = 0L
        var positiveDriftOver2msCount = 0L
        var lateChunkCount = 0L
        var emptyReadCount = 0L
        var lastSuccessfulReadNanos = System.nanoTime()
        var starvationAccumulatedNs = 0L  // Clock rebase debt
        var firstFrameArrivalMs: Long? = null

        // Transport CRC computed in native (post-gain, over the URB buffer just before it is handed to the kernel).
        // Source CRC from Kotlin assembler for all eligible domains (the assembler's formatted output).
        val integrityEligible = integrityEligibleFor(pipelineDomain, bitPerfect, sourceIsDsd)

        val packetRateHz = UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass)
        val framesPerChunk = budget?.framesPerChunk
            ?: framesPerChunkForSampleRate(spec.sampleRateHz, packetRateHz)
        val nsPerFrame = 1_000_000_000.0 / spec.sampleRateHz
        val halfChunkNs = (framesPerChunk * nsPerFrame / 2.0).toLong()
        val mainLoopChunkNs = (framesPerChunk * nsPerFrame).toLong()  // For reservoir pacing
        val samplesPerChunk = framesPerChunk * spec.channelCount
        val floatBuf = FloatArray(samplesPerChunk)
        val bytesPerFrame = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
        val packedBuf = ByteArray(framesPerChunk * bytesPerFrame)

        val bytesPerMs = spec.sampleRateHz * bytesPerFrame / 1000

        // M2 fix: cache reservoir fill, update at snapshot interval (100ms) not per-chunk (10ms).
        // Reduces JNI crossing from ~100/s to ~10/s. The cached value is stale by at most 100ms,
        // which is acceptable for pacing decisions (the reservoir's target fill is seconds deep).
        var cachedReservoirFillMs = 0

        val startMs = System.currentTimeMillis()

        val effectiveSetInterfaceRetryCount = setInterfaceRetryCountOverride
            ?: com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_SET_INTERFACE_RETRY_COUNT

        try {
            claimAudioInterfaces()

            // Pre-open settle: give the kernel time to drain bandwidth
            // reservations from any previous session before native open attempts
            // SET_INTERFACE on a higher-bandwidth alt-setting. One symmetric value
            // for every open.
            Log.i(TAG, "Pre-open settle delay: ${PRE_OPEN_SETTLE_MS}ms (subslot=${spec.subslotSize})")
            Thread.sleep(PRE_OPEN_SETTLE_MS)

            // Version-pure SET_CUR execution split.
            // UAC2 configures the Clock Source BEFORE sink.open() (SET_INTERFACE pivot);
            // UAC1 addresses the Sampling Frequency Control to the ENDPOINT (USB Audio 1.0
            // §5.2.3.2.3.1), which exists only in an operating alt, so its SET_CUR follows
            // sink.open() — an ordering INFERRED from endpoint addressing (the spec states
            // none; mainline's UAC1 `iface_first` does the same — `sound/usb/endpoint.c`
            // @ v7.3-rc7 :1504-1522). Opposite control
            // flows around one call — a dispatch, not a flag. Only THIS site branches on
            // version; the configurators carry zero isUac1. The configurators
            // own all transfers, throws, and the shared diagnostic fields (write-once below).
            // The open sequence below is one "walk". A first-try
            // success is exactly one walk. Only a transient SET_INTERFACE
            // refusal re-walks it (at most twice, after plain waits, never at Communion Attempts = 1);
            // the claim and the pre-open settle above are not repeated. The last walk's outcome is the
            // session's: uac2Outcome, the sink config and the write-once block below all read it.
            var uac2Outcome: Uac2SetCurOutcome? = null
            val openWalk = {
                uac2Outcome =
                    if (profile.isUac1) null
                    else Uac2StreamConfigurator.configurePreOpen(
                        device = device,
                        connection = connection,
                        profile = profile,
                        spec = spec,
                        quirkProfile = quirkProfile,
                        scanBaselineRateHz = scanBaselineRateHz,
                        clockRangeQuerySucceeded = clockRangeQuerySucceeded,
                        postSetCurDelayOverrideMs = postSetCurDelayOverrideMs,
                        runOnAc = runOnAc,
                    )

                val fd = connection.fileDescriptor
                val headroomLabel = if (bitPerfect) "NONE (BIT_PERFECT)" else "Dynamic: ${HeadroomApplier.STABLE_HEADROOM_DB}dB safety-net when EQ absent, 0dB when EQ active"
                Log.i(TAG, "start: fd=$fd targetFrames=${_targetFrames.get()} framesPerChunk=$framesPerChunk headroom=$headroomLabel")
                (sink as? NativeUsbByteSink)?.apply {
                    postSetInterfaceDelayMs = resolvePostSetInterfaceDelayMs(postSetInterfaceDelayOverrideMs)
                    Log.i(
                        TAG,
                        "open: post-SET_INTERFACE dwell ${postSetInterfaceDelayMs}ms " +
                            "(${if (postSetInterfaceDelayOverrideMs != null) "Interface Stilling override" else "default"})",
                    )
                    setInterfaceRetryCount = effectiveSetInterfaceRetryCount
                    forceIfaceReset = forceIfaceResetOverride
                        ?: com.voxmachinaaudio.player.persistence.PlaybackStateStore.DEFAULT_FORCE_IFACE_RESET
                    feedbackDiscoveryPermitted = computeFeedbackDiscoveryPermitted(
                        clockReadbackRateHz = uac2Outcome?.clockReadbackRateHz,
                        requestedRateHz = spec.sampleRateHz,
                    )
                    answeringCaptureAlt = this@PacedStreamingSession.answeringCaptureAlt
                    answeringSessionCause = this@PacedStreamingSession.answeringSessionCause
                }
                sink.open(fd, profile, spec)
            }
            when (
                val opened = SecondAsking.openWithRewalk(
                    effectiveAttemptCap = effectiveSetInterfaceRetryCount,
                    walk = openWalk,
                    sleepMs = Thread::sleep,
                    isStopRequested = { stopRequested },
                    log = { Log.w(TAG, it) },
                )
            ) {
                SecondAsking.Outcome.Opened -> Unit
                // A stop, skip or supersede seen between walks: no sink was opened (sinkOpened stays
                // false, so the finally closes none); the session ends CANCELLED, never ERROR.
                SecondAsking.Outcome.Cancelled -> {
                    terminate(SessionState.CANCELLED, SessionOutcome.CANCELLED, null)
                    return
                }
                is SecondAsking.Outcome.Failed -> throw opened.error
            }
            // Hoist sinkOpened=true to IMMEDIATELY after sink.open(), BEFORE the UAC1
            // configurator and before anything that can throw. The UAC1 SET_CUR refusal
            // throws (below, after the write-once); without this hoist a throw would leak
            // the native worker (finally sees sinkOpened=false → no teardown). The position
            // is pinned by `ReportedRateSourceGrepTest` (a): `sinkOpened = true` precedes
            // `configurePostOpen(` in source; the behaviour is driven by
            // `PacedStreamingSessionRefusedChainTest`. The UAC1 configurator itself never
            // throws on a device refusal — the refusal is an in-band outcome; the throw below
            // is this session's own. ("after sink.open()" is after the walk that
            // opened it; a refused walk never set it, so a re-walk leaves nothing to close.)
            sinkOpened = true

            // Bound = selected: the profile this
            // session opened must be the one the spec was built from, by the spec's whole identity
            // (endpoint address and alt number). Placed AFTER the hoist above, so the `finally`
            // closes the sink this throw leaves open, and BEFORE the UAC1 configurator, so no UAC1
            // endpoint rate request is sent over a wrong binding; a UAC2 session has already issued
            // its pre-open clock request and selected the alt by the time this check runs (the
            // mismatch is caught after that traffic, not before). Not evaluated for a spec without an alt
            // identity (the test default). The message is the raw text of the live error; on the
            // coordinator route it reads as the existing generic playback error with this text as
            // its detail (no new user-visible string). A throw here precedes the write-once block
            // below, so the ten clock-adjacent snapshot fields keep their defaults: the declared
            // default shape (the ten clock-adjacent fields at their defaults), as for any throw
            // before the write-once.
            val bindingDisagreement = boundProfileDisagreement(profile, spec)
            if (bindingDisagreement != null) {
                throw IllegalStateException(bindingDisagreement)
            }

            // UAC1 endpoint SET_CUR (USB Audio 1.0 §5.2.3.2.3.1) — keyed on the bound alt's
            // D0 (endpointSamplingFreqControl), post-sink.open(). Continuous-capable. Returns
            // a REFUSED outcome IN-BAND (never throws) so the witness is written before the
            // throw.
            val uac1Outcome: Uac1SetCurOutcome? =
                if (profile.isUac1)
                    Uac1StreamConfigurator.configurePostOpen(
                        connection, profile, spec,
                        quirkProfile, postSetCurDelayOverrideMs,
                    )
                else null

            // Write-once: assign the shared diagnostic fields from the version-appropriate
            // outcome (no lie window). Version-specific telemetry defaults to
            // its inert value when the other path ran; `clockReadbackRateHz` is shared by
            // both paths (UAC1 writes its final
            // informative readback), and `setCurWitness` is UAC1-only.
            val common: SetCurOutcomeCommon = uac2Outcome ?: uac1Outcome ?: SetCurOutcomeCommon.SKIPPED
            setCurSucceeded = common.succeeded
            setCurResultCode = common.resultCode
            // ONE write site for the flat readback, one writer
            // per path — exactly one outcome is non-null per session. The UAC1 writer is the
            // witness's last INFORMATIVE read; an implausible raw value never lands here.
            clockReadbackRateHz = uac2Outcome?.clockReadbackRateHz ?: uac1Outcome?.witness?.finalInformativeHz
            clockValidPollResult = uac2Outcome?.clockValidPollResult ?: ClockValidPollResult.UNSUPPORTED
            clockValidPollElapsedMs = uac2Outcome?.clockValidPollElapsedMs ?: 0L
            selectorControlsIssued = uac2Outcome?.selectorControlsIssued ?: 0
            selectorControlsFailed = uac2Outcome?.selectorControlsFailed ?: 0
            uac1RateSwitchAcceptedHz = uac1Outcome?.acceptedRateHz ?: 0
            setCurWitness = uac1Outcome?.witness

            // Delivery: the record is written (above); NOW
            // the refused path ends the session. Discriminate on the witness VERDICT, never
            // on `succeeded == false` (UAC2 OPTIONAL also produces that and streams on).
            val refusal = uac1Outcome?.witness?.verdict as? SetCurWitnessVerdict.Refused
            if (refusal != null) {
                throw IllegalStateException(
                    com.voxmachinaaudio.player.engine.SetCurRefusalCopy.rawMessage(
                        kind = refusal.kind,
                        requestedRateHz = spec.sampleRateHz,
                        reportedRateHz = refusal.reportedHz,
                        where = "endpoint=0x${profile.endpointAddress.toString(16)} rc=${common.resultCode}",
                    )
                )
            }

            // Apply pending gains immediately after open, before first frame.
            // nativeOpenIsoOutput resets g_gain_left/g_gain_right to 1.0; pendingGain* overrides them.
            (sink as? NativeUsbByteSink)?.setDuckScale(pendingDuckScale)
            (sink as? NativeUsbByteSink)?.setGain(pendingGainLeft, pendingGainRight)
            // The split normalization factor likewise (reset to unity at open).
            pendingNormalization.let { (sink as? NativeUsbByteSink)?.setNormalization(it.factor, it.ceiling) }
            sink.notifySetCurResult(setCurSucceeded)

            // Cross-thread worker priority elevation.
            // Captured immediately after sink.open() returns. Locals live in the enclosing try
            // scope — visible to all 7 emitSnapshot call sites within the try, but NOT to the
            // error-path catch block (which falls back to data-class defaults per the
            // SessionDiagnostics constructor — see SessionDiagnostics.kt:141-150). The handshake fields only become
            // meaningful after sink.open() succeeds, so try-scope is the structurally correct
            // home; pre-sink-open hoisting would emit zeros on throw with no information gain.
            // The native readiness handshake in nativeOpenIsoOutput guarantees workerTid is valid here.
            val workerTid = (sink as? NativeUsbByteSink)?.workerTid() ?: -1
            val workerTidHandshakeWaitMs =
                (sink as? NativeUsbByteSink)?.lastHandshakeWaitMs() ?: -1L

            if (workerTid > 0) {
                try {
                    Process.setThreadPriority(workerTid, Process.THREAD_PRIORITY_URGENT_AUDIO)
                    Log.i(TAG, "Worker priority elevated: tid=$workerTid → THREAD_PRIORITY_URGENT_AUDIO")
                } catch (e: SecurityException) {
                    Log.w(TAG, "Worker priority elevation denied: ${e.message}")
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "Worker priority elevation rejected (TID invalid?): ${e.message}")
                }
            } else {
                Log.w(TAG, "Worker TID not available (handshake wait=${workerTidHandshakeWaitMs}ms); skipping elevation")
            }
            val sessionWorkerNicePriority = if (workerTid > 0) {
                try { Process.getThreadPriority(workerTid) } catch (_: Throwable) { Int.MIN_VALUE }
            } else Int.MIN_VALUE
            Log.i(TAG, "Worker thread priority readback: $sessionWorkerNicePriority (tid=$workerTid, handshakeWait=${workerTidHandshakeWaitMs}ms)")

            // §SC2: transport strategy settled at sink open, never inferred from depth.
            // MUST be evaluated after sink.open() — transportStrategy() returns 0
            // (isOpen=false) before open, making every session appear INLINE.
            isReservoirStrategy = (sink as? NativeUsbByteSink)?.transportStrategy() == 1

            // The transport is settled - the "session start" publish site for the
            // Passage config. Fenced: a throw here must never reach the pacing loop.
            try {
                onTransportSettled?.invoke()
            } catch (t: Throwable) {
                // Fatal errors and cancellation are not swallowed (the repo's pattern: BufferedDsdByteSourcePipeline).
                if (t is VirtualMachineError || t is kotlinx.coroutines.CancellationException) throw t
                Log.w(TAG, "onTransportSettled threw: ${t.message}")
            }

            // Warn if INLINE transport with sub-unity gain (SYNC device, gain dormant).
            if (!isReservoirStrategy && (pendingGainLeft != 1.0f || pendingGainRight != 1.0f)) {
                Log.w(TAG, "Living Gain: INLINE transport — native gain will not apply (SYNC device, gain dormant)")
            }

            // §TC4: DSD Native idle byte for native worker fallback.
            // PCM zeros = DSD max negative DC → DAC mutes. Use DSD idle pattern instead.
            // Bit orientation must match audio data (assembleSilence law).
            if (sink is NativeUsbByteSink &&
                (pipelineDomain == PipelineDomain.DSD_NATIVE || pipelineDomain == PipelineDomain.DSD_MODULATED)
            ) {
                val reverseBits = dsdStreamInfo?.bitOrder ==
                    com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST
                val silenceByte = if (reverseBits)
                    com.voxmachinaaudio.player.audio.dsd.DsdBitUtils.BIT_REVERSE[0x69].toInt() and 0xFF
                    else 0x69
                (sink as NativeUsbByteSink).setSilenceByte(silenceByte)
            }

            // §SC3: Set 2-frame silence pattern for drain-pause.
            if (sink is NativeUsbByteSink && isReservoirStrategy) {
                (sink as NativeUsbByteSink).setSilencePattern(
                    buildSilencePattern(pipelineDomain, spec, bytesPerFrame, dsdStreamInfo)
                )
            }

            // Endpoint stabilization delay — gives the DAC's PLL time to lock
            // onto USB SOF timing before the first URB arrives. Without this,
            // devices like the TC44Grip fail the first write with errno=19.
            if (quirkProfile.postOpenStabilizationMs > 0) {
                Log.i(TAG, "Post-open stabilization: ${quirkProfile.postOpenStabilizationMs}ms")
                Thread.sleep(quirkProfile.postOpenStabilizationMs)
            }

            var preRollFrames = 0L

            // DoP on RESERVOIR: raw DSD bytes go to native layer for packing.
            // Eliminates Kotlin-side DopPayloadAssembler from the hot path.
            // INLINE DoP (if it ever exists) stays on the Kotlin assembler.
            val isDopNativePack = pipelineDomain == PipelineDomain.DOP
                && sink is NativeUsbByteSink
                && isReservoirStrategy
            // dopReader: accepts SwappableDsdByteSource (wrapping buffered reader)
            // or BufferedDsdByteReader directly. Both support readBytesInterleaved.
            val dopReader: com.voxmachinaaudio.player.audio.dsd.DsdByteReader? =
                if (isDopNativePack) dsdByteSource else null
            // var: the T14 cut rebinds on DoP track swap (bit-order truth; queue.T14(c) is the skip fade).
            // Single-writer: pacing thread only. Do not widen.
            var dopReverseBits = if (isDopNativePack) {
                dsdStreamInfo?.bitOrder == com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST
            } else false
            // readBytesInterleaved takes bytesPerChannel, outputs interleaved into dopRawBuf.
            // Buffer holds total interleaved bytes = bytesPerCh * channelCount.
            val dopBytesPerChannel = if (isDopNativePack) framesPerChunk * 2 else 0  // 2 DSD bytes per DoP frame
            val dopRawBufSize = dopBytesPerChannel * spec.channelCount  // total interleaved output
            val dopRawBuf = if (isDopNativePack) ByteArray(dopRawBufSize) else null
            val dopIdleBuf = if (isDopNativePack) ByteArray(dopRawBufSize).also {
                it.fill(0x69.toByte())
            } else null
            val dopSink = if (isDopNativePack) sink as NativeUsbByteSink else null

            val checkpointInterval = framesPerChunk * bytesPerFrame
            val ledgerCapacity = if (integrityEligible && checkpointInterval > 0) {
                // Read after sink.open (native sized the ring once, there), before the first IntegrityLedger( below.
                val nativeSink = sink as? NativeUsbByteSink
                val nativeCapacityBytes = nativeSink?.reservoirCapacityBytes() ?: 0
                if (nativeSink != null && nativeCapacityBytes == 0) {
                    Log.w(TAG, "Integrity ledger: native reservoir capacity read 0 on an open sink; using the 4096 fallback")
                }
                integrityLedgerCapacity(nativeCapacityBytes, checkpointInterval)
            } else 16  // minimal allocation for non-eligible (unused)

            // DoP native pack bypasses assembler entirely — null assembler, gated below.
            val assembler: PayloadAssembler? = if (isDopNativePack) {
                null
            } else {
                when (pipelineDomain) {
                    PipelineDomain.FLOAT32 -> FloatPayloadAssembler(
                        source = source!!,
                        spec = spec,
                        framesPerChunk = framesPerChunk,
                        bitPerfect = bitPerfect,
                        eqProcessorProvider = { activeEqProcessor },
                        crossfeedProcessorProvider = { activeCrossfeedProcessor },
                        auditoryCompProcessorProvider = { activeAuditoryCompProcessor },
                        convolverProcessorProvider = { activeConvolverProcessor },
                        temperedProcessorProvider = { activeTemperedProcessor },
                        ditherSource = ditherSource,
                        ledger = com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger(ledgerCapacity),
                        clipLedger = clipLedger,
                    )
                    PipelineDomain.INTEGER_PASSTHROUGH -> IntegerPayloadAssembler(
                        byteSource = byteSource!!,
                        spec = spec,
                        framesPerChunk = framesPerChunk,
                        sourceBytesPerSample = sourceBytesPerSample,
                        bytesPerFrame = bytesPerFrame,
                        ledger = com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger(ledgerCapacity),
                    )
                    PipelineDomain.DOP -> {
                        // Scope: this path is not T14-reachable today.
                        // The outer guard `!isDopNativePack` excludes all reservoir-strategy
                        // NativeUsbByteSink DoP sessions — the only sessions that reach T14
                        // on the DoP path. If a future change makes DopPayloadAssembler
                        // constructable on a T14-reachable path (e.g. inline DoP or a non-
                        // reservoir sink that somehow survives same-regime feasibility),
                        // queue.T14 MUST be amended to cover it before that path is merged.
                        com.voxmachinaaudio.player.audio.dsd.DopPayloadAssembler(
                            dsdSource = dsdByteSource!!,
                            channelCount = spec.channelCount,
                            framesPerChunk = framesPerChunk,
                            reverseBits = dsdStreamInfo?.bitOrder == com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
                        )
                    }
                    PipelineDomain.DSD_NATIVE -> com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler(
                        dsdSource = dsdByteSource!!,
                        channelCount = spec.channelCount,
                        bytesPerFrame = bytesPerFrame,
                        dsdBytesPerSample = spec.subslotSize,
                        reverseBits = dsdStreamInfo?.bitOrder == com.voxmachinaaudio.player.audio.dsd.DsdBitOrder.LSB_FIRST,
                        ledger = com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger(ledgerCapacity),
                    )
                    // Modulated DSD: the same raw-byte assembler (the wire is native DSD), with the
                    // minimal non-eligible ledger (ledgerCapacity is 16 here: integrityEligible is
                    // false for this domain) and no CRC taps armed. MSB-first, so no bit reversal.
                    PipelineDomain.DSD_MODULATED -> com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler(
                        dsdSource = dsdByteSource!!,
                        channelCount = spec.channelCount,
                        bytesPerFrame = bytesPerFrame,
                        dsdBytesPerSample = spec.subslotSize,
                        reverseBits = false,
                        ledger = com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger(ledgerCapacity),
                        // A modulator's reads are routinely not subslot multiples (the end-of-track tail,
                        // a short write after a decoder zero-read): carry the remainder, drop no byte.
                        carryUnalignedTail = true,
                    )
                }
            }

            // Expose assembler seek for engine callbacks.
            // Null when isDopNativePack — engine callback handles seek directly.
            assemblerSeekFn = if (assembler != null) {
                { frame -> assembler.seekTo(frame) }
            } else null

            // The only assembler a host can attach to. Null for every other domain.
            val passageAssembler = assembler as? FloatPayloadAssembler

            // §TR6(c) — Expose integrity generation bump for drain-swap commit callback.
            // Called on the pacing thread from QueueEventBridge.commitCallback (§TR6(a) step 3).
            // Captures sink and assembler locals by reference so the lambda executes with
            // the same objects the pacing loop uses — no external exposure of private fields.
            // FLOAT32-under-BP sessions ARE integrity-eligible: the sink IS
            // armed (integrityEligible=true), so bumpIntegrityGeneration returns >=0 and the
            // FloatPayloadAssembler ledger must be reslaved to the new generation. Omitting
            // this site would silence the Witness after the first drain-swap gapless advance.
            bumpIntegrityGenerationFn = {
                val newGen = (sink as? NativeUsbByteSink)?.bumpIntegrityGeneration() ?: -1
                if (newGen >= 0) {
                    when (assembler) {
                        is IntegerPayloadAssembler -> {
                            assembler.resetIntegrityCrcsToGeneration(newGen)
                            // L/R CRC resets are implicit — the native
                            // BumpIntegrityGenerationOnly resets g_integrity_l/r_channel_crc
                            // alongside source/transport CRCs. No Kotlin-side
                            // wrapper reset needed.
                        }
                        is com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler ->
                            assembler.resetIntegrityCrcsToGeneration(newGen)
                        is FloatPayloadAssembler ->
                            assembler.resetIntegrityCrcsToGeneration(newGen)
                        else -> { /* DoP / null — no ledger to reslave */ }
                    }
                }
                newGen
            }

            // Source CRC from Kotlin assembler for all eligible domains. Native checkpoint
            // correlation at matched byte positions via IntegrityLedger.
            // INTEGER_PASSTHROUGH: Kotlin source CRC (formatted output) vs native
            //   transport checkpoint CRC (post-gain) at matched byte position.
            // DSD_NATIVE: Kotlin source/reconciled CRC vs native transport checkpoint.
            // FLOAT32 (bitPerfect=true AND sourceIsDsd=true): Kotlin source CRC (packed output,
            //   post-PcmPacker) vs native transport checkpoint CRC (post-DVC-gain). Status =
            //   VERIFIED at unity gain, ALTERED at non-unity DVC gain, MISMATCH on genuine corruption.
            fun buildIntegrity(): com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest? {
                if (!integrityEligible) return null

                val nativeCrcsRaw = (sink as? NativeUsbByteSink)?.getIntegrityCrcs() ?: return null
                // The 9-long array is read through a NAMED snapshot,
                // so the JNI-boundary index→field mapping is unit-testable and no
                // raw magic indices sit at the call site.
                val snap = com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot(nativeCrcsRaw)
                val nativeChunksHashed = snap.chunksHashed
                // Ledger: checkpoint state from native worker.
                val checkpointCrc = snap.checkpointCrc
                val checkpointBytes = snap.checkpointBytes
                // The LEDGER-LOOKUP generation is the checkpoint
                // snapshot's OWN generation (buf index 9) — seqlock-coherent with
                // checkpointCrc/checkpointBytes above, never the live generation
                // (buf index 6, snap.liveGeneration). Using the live generation here
                // reopens the false-MISMATCH-on-seek bug (a fresh
                // live generation could pair with a stale checkpointBytes value from
                // the PREVIOUS checkpoint instant during a reset transient).
                val checkpointGeneration = snap.generationForLedgerLookup

                // No checkpoint has fired yet — not enough data drained.
                if (checkpointBytes == 0L) return null

                when (val a = assembler) {
                    is IntegerPayloadAssembler -> {
                        // Ledger correlation: look up Kotlin source CRC at the byte
                        // position where the native checkpoint snapshotted transport CRC.
                        val entry = a.ledger.lookup(checkpointGeneration, checkpointBytes)
                        if (entry == null) {
                            a.ledger.recordMiss()
                            return null  // generation mismatch or ledger not yet at this position
                        }
                        a.ledger.recordCheckpoint(checkpointBytes)
                        // Derive channelDupeMatch from native L/R CRCs
                        // vs Kotlin source CRC at the matched checkpoint.
                        // For mono-dupe sessions: entry.crc is the upstream mono hash;
                        // native L-CRC strides the L bytes of post-wrap stereo (which equal
                        // the mono bytes on a correct duplication) — comparison witnesses both
                        // perfect preservation AND perfect duplication independently of the
                        // wrapper's own output.
                        // For non-mono-dupe sessions: null (field omitted from digest).
                        // L/R checkpoint CRCs come from the SAME
                        // snapshot (indices 7,8) as checkpointBytes/generation — one JNI call,
                        // no ledger-lookup gap (no phantom-MISMATCH-on-seek tear). The
                        // derivation is the pure deriveChannelDupeMatch(), unit-testable.
                        val channelDupeMatch: Boolean? =
                            com.voxmachinaaudio.player.audio.diagnostics.deriveChannelDupeMatch(
                                snap, a.isMonoDupeSession(), entry.crc,
                            )
                        // Mono-dupe sessions must derive
                        // status from channelDupeMatch, NOT from entry.crc == checkpointCrc.
                        // The source CRC hashes the MODELED PADDED reference (pre-wrapper);
                        // the transport CRC hashes STEREO post-gain bytes —
                        // different byte domains, never equal by construction. Using the CRC
                        // comparison directly would always yield MISMATCH/ALTERED regardless of
                        // health; channelDupeMatch (native post-gain L/R stride vs the modeled
                        // padded reference) is the correct derivation.
                        //
                        // Flat tri-state: both true and false branches gate
                        // on dvcEnabled. At unity, true → VERIFIED (whole chain, including the
                        // gain stage, witnessed); false → MISMATCH (genuine corruption). Under
                        // non-unity DVC, dither makes the padded reference diverge from the
                        // post-gain edge by construction — true and false both read ALTERED.
                        // This is not a regression: it conforms mono-dupe to the general
                        // pattern's SHAPE, not byte-for-byte parity — mono-dupe is intentionally
                        // STRICTER than the general path. The general path gates on the CRC-pair
                        // comparison alone (`entry.crc == checkpointCrc → VERIFIED`, `dvcEnabled →
                        // ALTERED`, else `MISMATCH`); mono-dupe additionally gates `dvcEnabled`
                        // BEFORE consulting the byte comparison, so a DVC-enabled-but-unity-gain
                        // session (dither content-neutral at 1.0x, coincidentally matching) reads
                        // ALTERED here where the general path's equivalent case would read
                        // VERIFIED. This divergence is deliberate: mono-dupe's structural axis
                        // treats "DVC is active" itself as sufficient to withhold VERIFIED, since
                        // the modeled padded reference cannot distinguish a coincidental unity
                        // match from a declared-gain divergence the way an aggregate CRC pair can.
                        // Non-mono-dupe sessions use the CRC-pair derivation.
                        // The derivation is the pure function
                        // deriveIntegrityStatus() — one copy of the rule, driven by both
                        // production and tests (no hand-duplicated
                        // mirror that could silently diverge).
                        val status = com.voxmachinaaudio.player.audio.diagnostics.deriveIntegrityStatus(
                            isMonoDupeSession = a.isMonoDupeSession(),
                            channelDupeMatch = channelDupeMatch,
                            dvcEnabled = dvcEnabled,
                            sourceCrc = entry.crc,
                            checkpointCrc = checkpointCrc,
                        )
                        return com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest(
                            transportCrc32 = checkpointCrc,
                            transportBytesHashed = checkpointBytes,
                            chunksHashed = nativeChunksHashed,
                            sourceCrc32 = entry.crc,
                            status = status,
                            channelDupeMatch = channelDupeMatch,
                        )
                    }
                    is com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler -> {
                        // isUnverifiableDsf is structurally always false — retained as forward
                        // guard for any future format where reconciliation is impossible.
                        // When false: source/reconciled from ledger, transport from checkpoint.
                        if (a.isUnverifiableDsf) {
                            return com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest(
                                transportCrc32 = checkpointCrc,
                                transportBytesHashed = checkpointBytes,
                                chunksHashed = nativeChunksHashed,
                                sourceCrc32 = a.sourceCrc.value,
                                reconciledCrc32 = null,
                                status = com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.UNVERIFIABLE,
                            )
                        }
                        val entry = a.ledger.lookup(checkpointGeneration, checkpointBytes)
                        if (entry == null) {
                            a.ledger.recordMiss()
                            return null
                        }
                        a.ledger.recordCheckpoint(checkpointBytes)
                        val compareCrc = entry.reconciledCrc ?: entry.crc
                        val status = if (compareCrc == checkpointCrc)
                            com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.VERIFIED
                        else com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.MISMATCH
                        return com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest(
                            transportCrc32 = checkpointCrc,
                            transportBytesHashed = checkpointBytes,
                            chunksHashed = nativeChunksHashed,
                            sourceCrc32 = entry.crc,
                            reconciledCrc32 = entry.reconciledCrc,
                            status = status,
                        )
                    }
                    is FloatPayloadAssembler -> {
                        // Ledger correlation: look up Kotlin source CRC at the byte
                        // position where the native checkpoint snapshotted transport CRC.
                        // Same logic as INTEGER_PASSTHROUGH arm: packed bytes cross the
                        // Kotlin→native handoff into the reservoir, native checkpoint fires
                        // post-DVC-gain, over the URB buffer just before kernel handoff. Divergence source = DVC gain only (dither
                        // is absent for BP sessions — ditherSource = null at SF:531).
                        val entry = a.ledger.lookup(checkpointGeneration, checkpointBytes)
                        if (entry == null) {
                            a.ledger.recordMiss()
                            return null  // generation mismatch or ledger not yet at this position
                        }
                        a.ledger.recordCheckpoint(checkpointBytes)
                        val status = when {
                            entry.crc == checkpointCrc ->
                                com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.VERIFIED
                            dvcEnabled ->
                                com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.ALTERED
                            else ->
                                com.voxmachinaaudio.player.audio.diagnostics.IntegrityStatus.MISMATCH
                        }
                        return com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest(
                            transportCrc32 = checkpointCrc,
                            transportBytesHashed = checkpointBytes,
                            chunksHashed = nativeChunksHashed,
                            sourceCrc32 = entry.crc,
                            reconciledCrc32 = null,
                            status = status,
                        )
                    }
                    else -> return null
                }
            }

            val silencePackedBuf = ByteArray(framesPerChunk * bytesPerFrame)

            val effectivePreRollChunks = budget?.preRollChunks ?: PRE_ROLL_CHUNKS
            Log.i(TAG, "Silent pre-roll: priming $effectivePreRollChunks chunks " +
                "(${effectivePreRollChunks * framesPerChunk} frames of silence, " +
                "${effectivePreRollChunks * framesPerChunk * 1000 / spec.sampleRateHz}ms)")

            repeat(effectivePreRollChunks) {
                if (stopRequested) return@repeat
                if (isDopNativePack) {
                    dopSink!!.writeDsdDop(dopIdleBuf!!, dopRawBufSize, spec.channelCount, dopReverseBits)
                } else {
                    val packed = assembler!!.assembleSilence(framesPerChunk, bytesPerFrame, silencePackedBuf)
                    sink.write(packed)
                }
            }

            preRollFrames = (effectivePreRollChunks * framesPerChunk).toLong()
            Log.i(TAG, "Silent pre-roll complete: $effectivePreRollChunks chunks of silence")

            // Arm native CRC accumulation now that pre-roll
            // silence is complete. Without this, pre-roll silence bytes contaminate
            // the native transport CRC but are absent from the Kotlin source CRC.
            if (integrityEligible) {
                val nativeSink = sink as? NativeUsbByteSink
                // Set the session-class discriminator for mono-dupe L/R CRC
                // accumulation BEFORE armIntegrityCrcs — the worker starts hashing after arm,
                // so the flag must be visible before the first chunk reaches the native worker.
                // Publish-before-spin: same benign-race regime as g_integrity_eligible.
                if (assembler is IntegerPayloadAssembler && assembler.isMonoDupeSession()) {
                    nativeSink?.setIntegrityMonoDupeSession(true)
                }
                nativeSink?.armIntegrityCrcs()
            }

            // §I.1: STREAMING means audio is flowing. Transition after pre-roll.
            transition(SessionState.STARTING, SessionState.STREAMING)

            clockStartNs = System.nanoTime()
            var lastSnapshotMs = 0L

            // Plain local function declared inside start() so it closes over all
            // pacing-thread-local vars (framesEmitted, clockStartNs, etc.) natively.
            // Declared before the OUTER while.
            // NOT inline — Kotlin rejects inline on local functions.
            //
            // Items 1-10 execute in canonical order identical to Phase 1.
            // Phase 1 and Phase 2 call sites differ only in the post-return flow:
            //   Phase 1: Success → continue; WedgedAcked → continue.
            //   Phase 2: Success → reenterEmission = true; break; WedgedAcked → continue.
            // Thrown exceptions propagate to the caller's catch block, which acks
            // Wedged then rethrows — no internal catch here.
            // The edge compare. Pops every front edge the deployed position has crossed, once each, and
            // republishes the pair (a pop republishes before it fires). The measure is the sink's SOURCE depth, the cursor the
            // boundary marker pops against. Nothing is read while the queue is empty. Each pop fires the engine's one resync hook
            // once, which the engine fires only under HARDWARE: under DIGITAL a pop fires nothing.
            // Declared ahead of the T14 cut, which settles before it takes the edges at or behind the cut.
            fun settlePassageEdges() {
                if (passageEdges.isEmpty()) return
                passageEdges.settle(framesEmitted, (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0, bytesPerFrame, onPassageEdgePopped)
            }

            // The T14 cut helper: the notes above settlePassageEdges describe it.
            fun performT14Rite(t14Pending: T14Request): T14RiteOutcome {
                // 0. Shape floor: a float target of another channel count than the live
                // swappable is refused BEFORE anything is flushed or swapped (the session keeps playing untouched);
                // Wedged is the existing T14 failure path - the bridge falls through to cold start.
                (t14Pending.swappable as? com.voxmachinaaudio.player.audio.source.SwappablePcmSource)?.let { live ->
                    val target = t14Pending.newSource as com.voxmachinaaudio.player.audio.PcmFloatSource
                    if (!live.admitsSwapTarget(target)) {
                        Log.w(TAG, "T14: SWAP_SHAPE_REFUSED - target is ${target.channelCount}ch, live source is " +
                            "${live.channelCount}ch; falling through to cold start")
                        t14Pending.ack.complete(T14Result.Wedged("swap target shape mismatch"))
                        return T14RiteOutcome.WedgedAcked
                    }
                }
                // 1. Flush reservoir — Phase 2 holds old-track tail; must purge.
                // Skip fade (queue.T14(c)): with the tap's Sf > 0, on the float payload and the
                // RESERVOIR transport, with the host still IDLE (nothing pending, no mix), no seek queued and a ring
                // deeper than G + the fade floor, and not paused, the purge is a WITHDRAWAL: the guard stays, the bytes beyond it (up to
                // Sf + M) are copied into the host's segment and the ring is truncated at the cut. A withdrawal that
                // withdraws nothing, or fails, FLUSHES inside, as this line does. Sf = 0 evaluates the one compare.
                val skipSf = t14Pending.skipFadeFrames
                val skipHost = if (skipSf > 0L) passageHost else null
                val skipSink = sink as? NativeUsbByteSink
                var withdrawnBytes = 0
                // The beat match's cut, in [framesEmitted]'s pre-cut domain; read only when the request carries a match.
                val skipMatch = t14Pending.skipMatch
                var matchCutFrames = 0L
                // Read before the disposal below clears it: a cut before this end still hears the earlier mix.
                val earlierMixEndFrames = passageMixEndFrames
                // The pair in force at the cut (factor, ceiling), written by a successful withdrawal that holds; the
                // level callback reads it as A's level at the mix's first byte.
                val skipCutPair = FloatArray(2)
                // The hold has two halves, decided once here. The NATIVE half (`holdUnderDigitalDvc`): the withdrawal stages
                // one unplaced entry instead of the cut entry, only where the wire carries the normalization natively (DIGITAL with DVC on); it
                // alone sets the withdrawal's flag, reads the cut pair and moves a native entry. The DAC half (`holdUnderHardware`): under
                // HARDWARE the withdrawal is today's and no native entry is moved, but the hand-over's queue entry and the level callback are
                // installed, the entry carrying the outgoing snapshot (`outgoingSnapshot`). DVC off holds neither. Either half also requires the
                // bridge's level callback (`levelAtMix` non-null), so an entry is never installed without the one callback that places it;
                // `skipLevelCallback` is null exactly when no hold is installed.
                var holdUnderDigitalDvc = false
                var holdUnderHardware = false
                // The entries the withdrawal keeps (the native FIFO keeps an entry at or behind the cut and pops only
                // those beyond it), and the cut's frame in [framesEmitted]'s pre-cut domain.
                // [takeAtOrBehind] runs whenever the native hold is not taken (HARDWARE, and DIGITAL with DVC off) and the level callback is
                // present; only a HARDWARE hold re-installs the list, and under DIGITAL with DVC off it is discarded at the disposal.
                // Empty otherwise.
                var keptAtCut: List<PassageEdge> = emptyList()
                var cutFramesOld = 0L
                var outgoingSnapshot: com.voxmachinaaudio.player.engine.gain.DisplayedNormalization? = null
                var skipLevelCallback: ((spanFrames: Int) -> PassageLaw)? = null
                val flushOk: Boolean
                if (skipHost != null && skipSink != null && isReservoirStrategy &&
                    t14Pending.swappable is com.voxmachinaaudio.player.audio.source.SwappablePcmSource &&
                    skipHost.skipReady && pendingSeek.get() == null && !pauseRequested.get() &&
                    t14Pending.skipCommitSeq == drainCommits.get() &&
                    skipSink.reservoirFillBytes() >=
                    (PassageHost.SKIP_GUARD_MS * spec.sampleRateHz / 1000L + skipHost.skipFloorFrames) * bytesPerFrame
                ) {
                    val guardBytes = (PassageHost.SKIP_GUARD_MS * spec.sampleRateHz / 1000L * bytesPerFrame).toInt()
                    val wantBytes = (skipSf + PassageHost.SKIP_PREFIX_BUDGET_MS * spec.sampleRateHz / 1000L) * bytesPerFrame
                    // Under HARDWARE no native entry is moved, so the cap the native clamp makes at a moved
                    // entry is made here. The copy ends at the first moved held entry's edge E (emitted frames); bytes past it are the incoming track
                    // alone, written for a DAC at gB, and would replay with the DAC held at gA. Measured from the cut in [framesEmitted]'s domain:
                    // the cut sits (fill - guard) bytes behind the write head, so cap = (E - framesEmitted) * bytesPerFrame + (fill - guard).
                    // E and framesEmitted are frames; fill and guard are bytes; guard is frame-aligned. At or below 0 the withdrawal refuses and
                    // the flush runs inside; below minBytes the native floor returns Nothing, as the clamp does.
                    //
                    // Cut window: an entry whose edge lies at or behind the cut is crossed for the cut, as the native FIFO keeps it. The cut is at
                    // framesEmitted - (fill - guard) / bytesPerFrame, the same identity as the cap's. [takeAtOrBehind] sets those entries aside
                    // (never under the native DIGITAL hold, which the native clamp already serves), so the cap, the outgoing snapshot and the
                    // clear below all see only the entries beyond the cut; the kept ones are re-installed re-based, ahead of the hand-over.
                    holdUnderDigitalDvc = t14Pending.normalizationOnWire() && t14Pending.levelAtMix != null
                    val fillBytes = skipSink.reservoirFillBytes()
                    if (!holdUnderDigitalDvc && t14Pending.levelAtMix != null) {
                        // Settle first: an edge the deployed position has already crossed but the pacing loop's settle has not yet popped
                        // (it lags up to ~100 ms at the gated sites) would otherwise be kept as pending and pop at its re-based frame, after
                        // the step already owed. The same call the loop makes, with the same figures; the deployed position (emitted less
                        // source depth) is at or behind the cut, so what it pops lies behind the cut, and its step fires as it would.
                        settlePassageEdges()
                        cutFramesOld = framesEmitted - (fillBytes - guardBytes) / bytesPerFrame
                        keptAtCut = passageEdges.takeAtOrBehind(cutFramesOld, framesEmitted, skipSink.sourceDepthBytes(), bytesPerFrame)
                    }
                    val edgeCapBytes = passageEdges.firstMovedHeldEdgeFrames()?.let { edge ->
                        ((edge - framesEmitted) * bytesPerFrame + (fillBytes - guardBytes))
                            .coerceIn(0L, Int.MAX_VALUE.toLong())
                    } ?: Long.MAX_VALUE
                    val maxBytes = minOf(wantBytes, skipHost.skipSegmentCapacityBytes.toLong(), edgeCapBytes).toInt()
                    val minBytes = (skipHost.skipFloorFrames * bytesPerFrame).toInt()
                    // The cut is exact from what the withdrawal itself discarded: only this thread writes or withdraws.
                    val writtenBefore = if (skipMatch != null) skipSink.cumulativeWrittenBytes() else 0L
                    val withdrawn = skipSink.withdrawReservoir(guardBytes, maxBytes, minBytes, skipHost.skipSegmentBuffer!!, holdUnderDigitalDvc, skipCutPair)
                    if (skipMatch != null) {
                        matchCutFrames = framesEmitted - (writtenBefore - skipSink.cumulativeWrittenBytes()) / bytesPerFrame
                    }
                    withdrawnBytes = maxOf(withdrawn, 0)
                    flushOk = withdrawn != NativeUsbByteSink.WITHDRAW_WEDGED
                } else {
                    flushOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true
                }
                if (!flushOk) {
                    Log.w(TAG, "T14 (synchronous): flushReservoir returned false (wedged transport)")
                    t14Pending.ack.complete(T14Result.Wedged("flushReservoir returned false"))
                    return T14RiteOutcome.WedgedAcked
                }
                // The outgoing snapshot, as what the heard-state resolver answers NOW (the front entry's snapshot if a hold is up,
                // otherwise `displayed`; the entries at or behind the cut are out of the queue by now, so the front entry lies beyond the cut),
                // taken after the withdrawal and BEFORE the disposal below clears the queue. Only under HARDWARE (the hook
                // answers null elsewhere), and only for a withdrawal that took bytes; the flush fallback takes the post-ack resync as today.
                if (withdrawnBytes > 0 && !holdUnderDigitalDvc && t14Pending.levelAtMix != null) {
                    outgoingSnapshot = t14Pending.heardHardwareSnapshot()
                    holdUnderHardware = outgoingSnapshot != null
                }
                val holdInstalled = holdUnderDigitalDvc || holdUnderHardware
                skipLevelCallback = t14Pending.levelAtMix?.takeIf { holdInstalled }
                    ?.let { level -> { spanFrames: Int -> level(skipCutPair, spanFrames, outgoingSnapshot.takeIf { holdUnderHardware }) } }
                // The held tail belongs to the content just discarded; it goes with the ring's.
                // The hand-over. No lapse; a withdrawal that took bytes under the hold installs the skip's one queue
                // entry in this same call (published before any seed write), its edge `Long.MAX_VALUE` until the level callback at W.
                disposePassage(
                    handOverHold = holdInstalled && withdrawnBytes > 0, outgoingSnapshot = outgoingSnapshot,
                    keptAtCut = if (holdUnderHardware) keptAtCut else emptyList(), cutFrames = cutFramesOld,
                )

                // 2. Swap source — type-dispatched per pipeline domain.
                when (val s = t14Pending.swappable) {
                    is com.voxmachinaaudio.player.audio.source.SwappablePcmSource -> {
                        // Float-domain: also update pipeline buffer reference.
                        // INVARIANT: do NOT call cache-invalidating methods (resetForSeek,
                        // flush, close, clearExhaustion) on activeFloatPipelineBuffer below
                        // this rebind. The new pipeline carries a prewarm-buffered lead-in
                        // that is load-bearing for audio-at-frame-0 correctness on T14
                        // re-entry. The regression this guards against produced
                        // 0:00 seek-bar / 0:05 audible offset when this invariant was
                        // violated.
                        activeFloatPipelineBuffer =
                            t14Pending.newPipeline as? com.voxmachinaaudio.player.audio.source.PcmFloatBuffer
                        s.swapSource(t14Pending.newSource as com.voxmachinaaudio.player.audio.PcmFloatSource)
                        // 3. Reconfigure the resampler atomically with the source swap:
                        // same pacing thread, zero gap between old source exit and new
                        // resampler ratio taking effect (§T14(b) atomic unit invariant).
                        // A user cut: the outgoing resampler's look-ahead, any queued tail and any
                        // boundary action behind it are DISCARDED (keepOutgoingTail = false) — step 1
                        // purged the old track's reservoir bytes, and queue.T14 begins the new
                        // track's audio at its own first sample. Only the gapless drain-swap and a
                        // filter toggle keep the tail.
                        t14Pending.resamplerRef?.reconfigure(t14Pending.newSourceRateHz, keepOutgoingTail = false)
                    }
                    is com.voxmachinaaudio.player.audio.source.SwappableByteSource ->
                        s.swapSource(t14Pending.newSource as com.voxmachinaaudio.player.audio.source.PcmByteSource)
                    is com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource -> {
                        // 4. Per-stream bit-order truth rebinding (queue.T14(c) is the skip fade).
                        // Executes AFTER the flush above (residual bytes under old
                        // bit-order/marker phase have drained) and BEFORE the
                        // swapSource call below (new source will be packed/read under
                        // the new truth). Matches seek's authoritative ordering.
                        if (pipelineDomain == PipelineDomain.DOP) {
                            // DoP branch only: reset DoP marker parity so the new track's
                            // first DoP frame carries the correct marker byte (0x05, even).
                            // Without this, if the old track ended on an odd-parity frame
                            // the DAC loses DoP lock and interprets subsequent bytes as PCM.
                            resetDopMarker(true)

                            // Rebind silence fill byte for the new bit-order.
                            // setSilenceByte on the DoP RESERVOIR path is defensive/forward-
                            // protective: g_silence_byte is the starvation fallback only when
                            // g_silence_pattern is null — on reservoir sessions it is never
                            // null, so this write precedes the setSilencePattern below and
                            // is not consulted at runtime. Retained here so both axes are
                            // explicitly authoritative on each T14 swap, making bit-order
                            // divergence impossible if the pattern-based path ever changes.
                            (sink as? NativeUsbByteSink)?.setSilenceByte(
                                computeSilenceByte(t14Pending.reverseBits ?: dopReverseBits)
                            )

                            // Rebind silence pattern. nativeSetSilencePattern zeroes
                            // g_silence_pattern_offset unconditionally under g_transport_mutex,
                            // which simultaneously restores offset-zero for the new track's
                            // DoP frame cycle — no separate offset-zero primitive required.
                            (sink as? NativeUsbByteSink)?.setSilencePattern(
                                buildSilencePatternFromBitOrder(
                                    pipelineDomain, spec, bytesPerFrame,
                                    t14Pending.reverseBits ?: dopReverseBits,
                                )
                            )

                            // Rebind dopReverseBits so the pacing loop's four DoP emit sites
                            // (readBytesInterleaved calls) observe the new bit-order truth on
                            // subsequent iterations. Without this rebind the var would revert
                            // to the old track's value at the very next pacing iteration.
                            // Null-coalesce: if bridge did not populate reverseBits (unexpected;
                            // defensive), preserve the current value.
                            dopReverseBits = t14Pending.reverseBits ?: dopReverseBits
                        } else {
                            // DSD_NATIVE branch: no DoP marker (DSD Native uses raw DSD bytes,
                            // not the 3-byte-per-subframe DoP framing). No dopReverseBits
                            // update — the bridge routes bit-order flips on this
                            // path to cold-start, ensuring the DsdNativePayloadAssembler (which
                            // captures reverseBits as an immutable constructor field) always
                            // operates under the same bit-order it was built with.
                            // Null-coalesce to false only as a defensive fallback: in the
                            // cleared path, t14Pending.reverseBits is populated by
                            // the bridge at commit time (p.streamInfo.bitOrder == LSB_FIRST)
                            // and the bridge guarantees it matches the session's captured
                            // bit-order. If the field is unexpectedly null, falling back to
                            // MSB-first (false) yields a defined silence byte/pattern rather
                            // than propagating a null further into native calls.
                            val nativeBitOrder = t14Pending.reverseBits ?: false
                            (sink as? NativeUsbByteSink)?.setSilenceByte(
                                computeSilenceByte(nativeBitOrder)
                            )
                            (sink as? NativeUsbByteSink)?.setSilencePattern(
                                buildSilencePatternFromBitOrder(pipelineDomain, spec, bytesPerFrame, nativeBitOrder)
                            )
                        }

                        s.swapSource(t14Pending.newSource as com.voxmachinaaudio.player.audio.dsd.DsdByteReader)
                    }
                    else -> {
                        Log.e(TAG, "T14 (synchronous): unknown swappable type: ${s::class.qualifiedName}")
                        t14Pending.ack.complete(T14Result.Wedged("unknown swappable type"))
                        return T14RiteOutcome.WedgedAcked
                    }
                }

                // The incoming track's stage starts from rest on its own resolution,
                // unconditionally after the flush and outside the withdrawal below.
                resetTemperedStage(t14Pending.temperedAtCut, fromRest = true, trackFrame = 0L)

                // The skip's withdrawal took bytes (float payload only, by the gate at step 1).
                // The incoming track's chain starts clean, as the float binder's seek does (the DSP state still
                // holds the outgoing track's history, and its withdrawn frames never pass the chain again); then
                // the host is loaded: MIX over the segment, the mix marked for the derived "Mixing" label.
                // The load holds the bridge's level callback when the hand-over installed the hold, so the
                // unplaced entry is placed at the mix's first byte (W or W + R); the span-0 case is placed below, after the seed.
                var heldSpanZero = false
                if (withdrawnBytes > 0 && skipHost != null) {
                    activeEqProcessor?.resetState()
                    activeCrossfeedProcessor?.resetState()
                    activeAuditoryCompProcessor?.resetState()
                    activeConvolverProcessor?.resetState()
                    val span = skipHost.loadSkip(withdrawnBytes, skipSf, skipLevelCallback)
                    if (span > 0) {
                        if (skipMatch != null) {
                            skipHost.planSkip(
                                skipMatch, matchCutFrames, framesEmitted - matchCutFrames, matchCutFrames - trackOffsetFramesProvider(),
                                positionExact = skipMatch.exactSeek || seekedAtCommits != drainCommits.get(),
                                withdrawnBytes = withdrawnBytes,
                                mixEndFrames = earlierMixEndFrames,
                            )
                        }
                        markPassageMix(0L, span)
                        skipSpanEndFrames = span.toLong()
                    } else {
                        // Defensive (the native floor makes it unreachable). Without the hold the cut is staged, so the route still
                        // opens until the cut deploys, never leaving it under A's factor; under the hold the hand-over's entry is
                        // still unplaced here, and the span-0 branch below clears it and places the native entry after the seed.
                        skipSpanEndFrames = 0L
                    }
                    // Published before the ack, so the seed below sees the gain route open (its writes route UPDATE_PENDING).
                    skipFadeReady = false
                    skipFadeActive = true
                    // Span 0 loaded nothing: no callback will place the hand-over's entry, so it leaves the queue at once (no hold can
                    // strand) and the native entry is placed after the seed.
                    if (span == 0 && holdInstalled) {
                        passageEdges.clear()
                        heldSpanZero = holdUnderDigitalDvc
                    }
                }

                // The incoming track's seed, at the one call site after the withdraw-or-flush
                // split (a flush fallback seeds live after its flush; a withdrawal's writes land in the unplaced or cut entry through
                // UPDATE_PENDING). The bridge withholds its post-ack copy on the same condition, `skipFadeFrames > 0`.
                if (skipSf > 0L) t14Pending.seedAtCut?.invoke()
                // Span 0 under the native hold: the unplaced entry moves to W (Delta = 0), after the seed has written it. (Under the DAC hold
                // there is no native entry; the queue entry was removed above.)
                if (heldSpanZero) moveNewestPendingNormalization(0L)

                // 5. Integrity reset — single authoritative native-gen read,
                // same thread, immediately after flush.
                // DoP / null assembler: no CRC analog, no action.
                val nativeGen = (sink as? NativeUsbByteSink)
                    ?.getIntegrityCrcs()
                    // Named index constant, not a raw magic 6 —
                    // same source of truth as the native buf packing (NativeIntegritySnapshot).
                    ?.getOrNull(com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot.IDX_LIVE_GENERATION)
                    ?.toInt()
                when (val a = assembler) {
                    is com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler ->
                        nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) } ?: a.resetIntegrityCrcs()
                    is IntegerPayloadAssembler -> {
                        nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) } ?: a.resetIntegrityCrcs()
                        // L/R CRC reset is implicit via native FlushReservoir.
                    }
                    is FloatPayloadAssembler ->
                        nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) } ?: a.resetIntegrityCrcs()
                }

                // No resetForSeek/clearExhaustion call here: item 2 has already rebound
                // activeFloatPipelineBuffer to the new pipeline, so the call would discard the
                // new track's prewarmed lead-in. A fresh prewarmed assembler has no EOS flag to clear.

                // 6. Frame / clock / counter reset.
                framesEmitted = 0L
                _framesEmitted.set(0L)
                seekedAtCommits = -1L // the incoming track is written from its first frame
                clockStartNs = System.nanoTime()
                clearBoundaryMarkers()
                _targetFrames.set(t14Pending.newTargetFrames)
                lateChunkCount = 0L
                emptyReadCount = 0L
                firstFrameArrivalMs = null
                preRollFrames = 0L
                // A skip-fade request owns its offset reset (the bridge's post-ack write of 0 is
                // withheld for it, as the A-alone prefix moves the offset on this thread): B starts at 0.
                if (skipSf > 0L) trackOffsetFramesSetter(0L)

                // 6-bis. Drain stale seek target queued against the old track's
                // frame domain. A seek queued during Phase 2 against the old track
                // must not be applied to the new track.
                pendingSeek.set(null)

                // 7. Drain stale drain-swap signal from old track's natural-advance
                // prewarm. T14 supersedes it; without this clear the new track's
                // first Phase 2 iteration spuriously fires drain-swap against the
                // bypassed prewarm slot.
                //
                // RACE-WINDOW NOTE: a signalDrainSwapPending() arriving on the bridge
                // coroutine AFTER this clear and BEFORE the Phase 2 `break` is
                // legitimate — it belongs to the new track's natural-advance prewarm
                // (not the bypassed old one) and will be processed correctly on the
                // new track's first Phase 2 iteration. The clear here only invalidates
                // the OLD track's pre-T14 signal.
                _drainSwapPending.set(false)

                // 8. emissionComplete = false — MUST precede ack.complete (item 9).
                // §TR6 inDrainPhase bridge observers must see emissionComplete=false
                // at the time of ack — see ack-completion contract in T14RiteOutcome
                // kdoc. Mirrors Phase 1 canonical ordering
                // inside this helper where the pendingSeek drain and counter resets
                // precede the ack.
                emissionComplete = false

                // Refresh WL after real-horizon write.
                // Placement is load-bearing — must follow _targetFrames.set above
                // (which replaced the Long.MAX_VALUE sentinel from pinTargetFramesToMax
                // with the new track's actual duration) and precede the ack below.
                // Invoking before the set would read Long.MAX_VALUE and overflow.
                refreshWakeLockHorizon()

                // 9. Ack — bridge's post-cut obligations run after this resumes.
                // Idempotent: if stop() already acked Wedged, this is a no-op.
                t14Pending.ack.complete(T14Result.Success)

                return T14RiteOutcome.Success
            }

            // "A alone, then fade". The skip is loaded and A's next withdrawn bytes go out RAW (no unpack, no chain,
            // no second dither): for a matched skip's wait, whatever the ring holds, before B is read; and when B is not
            // ready, while the ring holds at most G, so the listener hears A continue until B arrives. They advance the frame count and the target, and are credited to nobody. E0, their
            // count, is B's offset: B's position is framesEmitted - E0, published with each chunk so the audible position
            // reads 0 (clamped) until B's first frame. Returns true when a chunk went out (the caller continues).
            fun appendSkipPrefix(host: PassageHost): Boolean {
                if (!host.skipPrefixPending) return false
                if (!host.skipWaitPending &&
                    !host.releaseDue(
                        (sink as? NativeUsbByteSink)?.reservoirFillBytes() ?: 0,
                        bytesPerFrame, PassageHost.SKIP_GUARD_MS,
                    )
                ) return false
                val prefix = host.takePrefix() ?: return false
                extendTargetFrames(framesPerChunk.toLong())
                sink.write(com.voxmachinaaudio.player.audio.PackedAudioBuffer(prefix, framesPerChunk, 0L))
                framesEmitted += framesPerChunk
                trackOffsetFramesSetter(framesEmitted) // the offset first, so a reader never sees the position ahead of it
                _framesEmitted.set(framesEmitted)
                markPassageMix(framesEmitted, host.mixSpanFrames)
                skipSpanEndFrames = framesEmitted + host.mixSpanFrames
                lastSuccessfulReadNanos = System.nanoTime()
                if (starvationAccumulatedNs > 0) {
                    clockStartNs += starvationAccumulatedNs
                    starvationAccumulatedNs = 0
                    onStreamStallChanged?.invoke(false)
                }
                return true
            }

            while (!stopRequested) { // OUTER LOOP — emission + drain-wait
            emissionComplete = false
            // True when Phase 1 was left because the held source drained awaiting its verdict (see the Starved arm).
            var heldVerdictWait = false

            while (!stopRequested) {

                // Pacing-thread-owned cut primitive. Bridge coroutine enqueues a
                // [T14Request] via [enqueueImmediateCut]; the pacing thread drains
                // it here as an atomic sequence: flush, swap, integrity reset
                // (gen-sync), frame/clock/counter reset, stale-seek drain, then
                // ack. The whole cut runs on one thread — no cross-thread leakage
                // window, no double-flush required.
                //
                // [_inFlightRequest] is set BEFORE any work and cleared in
                // `finally` — the commit-pending observability window (via
                // [isImmediateCutCommitPending]) spans the entire cut.
                val t14Pending = _t14Request.getAndSet(null)
                if (t14Pending != null) {
                    _inFlightRequest = t14Pending
                    try {
                        when (performT14Rite(t14Pending)) {
                            T14RiteOutcome.Success -> { /* ack already completed inside helper */ }
                            T14RiteOutcome.WedgedAcked -> { /* ack already completed inside helper */ }
                        }
                    } catch (e: Throwable) {
                        // Mirror Phase 1 canonical at PSS:1511-1530: helper threw past
                        // item 10; ack Wedged with exception detail then rethrow so the
                        // pacing-thread outer catch can log + terminate the session.
                        // Idempotent if stop() already acked.
                        t14Pending.ack.complete(
                            T14Result.Wedged("T14 rite threw: ${e.javaClass.simpleName}: ${e.message}"),
                        )
                        throw e
                    } finally {
                        // Pure bookkeeping — closes the commit-pending observability
                        // window. Ack correctness is guaranteed by idempotent
                        // CompletableDeferred.complete() regardless of this write.
                        _inFlightRequest = null
                    }
                    continue
                }


                // Iteration-local snapshot of target frames.
                // Captures `_targetFrames.get()` ONCE per iteration so that both
                // the EXIT CHECK and the `remaining` computation below use a
                // target that is coherent with the thread-local `framesEmitted`.
                val currentTargetFrames = _targetFrames.get()

                // Pause — checked first.
                if (pauseRequested.get() && _state.get() == SessionState.STREAMING) {
                    transition(SessionState.STREAMING, SessionState.PAUSED)
                    // setPauseState FIRST, then pauseDrain.
                    (sink as? NativeUsbByteSink)?.setPauseState(true)
                    if (isReservoirStrategy) {
                        val drainOk = (sink as? NativeUsbByteSink)?.pauseDrain() ?: true
                        if (!drainOk) {
                            Log.e(TAG, "Pause drain failed — transport wedged, terminating session")
                            terminate(SessionState.ERROR, SessionOutcome.PAUSE_DRAIN_FAILURE,
                                      "Transport drain timeout during pause")
                            return  // Exit start() into finally
                        }
                    }

                    // Unconditional acquire resets the
                    // 30-min pause timer regardless of prior held state. Under
                    // setReferenceCounted(false) this is always safe — repeated
                    // acquire() on a non-reference-counted lock is a timeout reset.
                    pauseAcquireWakeLock()

                    if (isReservoirStrategy) {
                        // Park — native worker handles DAC lock with silence pattern.
                        while (pauseRequested.get() && !stopRequested) {
                            LockSupport.parkNanos(100_000_000L)
                            val pauseNowMs = System.currentTimeMillis()
                            if (pauseNowMs - lastSnapshotMs >= 100) {
                                lastSnapshotMs = pauseNowMs
                                emitSnapshot(
                                    framesEmitted, startMs, 0L,
                                    peakDriftNs, peakPositiveDriftNs,
                                    positiveDriftOver250usCount, positiveDriftOver500usCount,
                                    positiveDriftOver1msCount, positiveDriftOver2msCount,
                                    lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                                    preRollFrames, sessionThreadPriority, framesPerChunk,
                                    sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                                    integrity = buildIntegrity(),
                                )
                            }
                        }
                    } else {
                        // INLINE: silence-write pause (T13)
                        val chunkNs = (framesPerChunk * nsPerFrame).toLong()
                        while (pauseRequested.get() && !stopRequested) {
                            if (isDopNativePack) {
                                dopSink!!.writeDsdDop(dopIdleBuf!!, dopRawBufSize, spec.channelCount, dopReverseBits)
                            } else {
                                val silencePacked = assembler!!.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
                                sink.write(silencePacked)
                            }
                            LockSupport.parkNanos(chunkNs)
                            val pauseNowMs = System.currentTimeMillis()
                            if (pauseNowMs - lastSnapshotMs >= 100) {
                                lastSnapshotMs = pauseNowMs
                                emitSnapshot(
                                    framesEmitted, startMs, 0L,
                                    peakDriftNs, peakPositiveDriftNs,
                                    positiveDriftOver250usCount, positiveDriftOver500usCount,
                                    positiveDriftOver1msCount, positiveDriftOver2msCount,
                                    lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                                    preRollFrames, sessionThreadPriority, framesPerChunk,
                                    sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                                    integrity = buildIntegrity(),
                                )
                            }
                        }
                    }

                    // Resume — skip if stop was requested during pause
                    if (!stopRequested) {
                        if (isReservoirStrategy) {
                            (sink as? NativeUsbByteSink)?.resumeDrain()
                        }
                        clockStartNs = System.nanoTime() - (framesEmitted * nsPerFrame).toLong()
                        latestDriftNs = 0L
                        lastSuccessfulReadNanos = System.nanoTime()
                        starvationAccumulatedNs = 0
                        // Debt reset closes any open stall window.
                        onStreamStallChanged?.invoke(false)
                        (sink as? NativeUsbByteSink)?.setPauseState(false)
                        transition(SessionState.PAUSED, SessionState.STREAMING)
                    }
                    continue
                }

                val claimedSeek = pendingSeek.getAndSet(null)
                val seekTarget = claimedSeek?.frame ?: -1L
                if (claimedSeek != null) {
                    val drainOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true
                    if (!drainOk) {
                        Log.e(TAG, "Seek drain failed — transport wedged, terminating session")
                        throw IllegalStateException("Transport drain timeout during seek")
                    }
                    // The held tail is disposed with the ring's (a deferred placement runs first).
                    disposePassageAtSeek()
                    // Reset Kotlin CRCs + ledger on seek.
                    // Native CRCs + checkpoint auto-reset inside FlushReservoir().
                    // Seek path is single-flush (native gen += 1); slave ledger to
                    // native gen for lawful-by-construction symmetry with T14 path —
                    // immune to any future atomicity doctrine that adds a second flush.
                    val nativeGen = (sink as? NativeUsbByteSink)
                        ?.getIntegrityCrcs()
                        // Named index constant, not a raw magic 6.
                        ?.getOrNull(com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot.IDX_LIVE_GENERATION)
                        ?.toInt()
                    when (val a = assembler) {
                        is com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler ->
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                        is IntegerPayloadAssembler -> {
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                            // L/R CRC reset is implicit via native FlushReservoir.
                        }
                        is FloatPayloadAssembler ->
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                    }

                    // Uniform seek routing: all domains go through the engine callback
                    // which handles frame-domain conversion (session-continuous →
                    // track-relative) before delegating to pipeline or assembler seek.
                    // For DoP native pack: engine callback handles source seek AND
                    // calls session.resetDopMarker() with track-relative parity.
                    // Fallback to direct assembler.seekTo() is defensive only.
                    val actualFrame = invokeSeekRequested(claimedSeek)
                        ?: assembler?.seekTo(seekTarget)
                        ?: seekTarget

                    framesEmitted = actualFrame
                    _framesEmitted.set(actualFrame)
                    seekedAtCommits = drainCommits.get()
                    scrobbleListener?.onSeek()
                    // Async pipelines (float/integer) reset EOS here because
                    // the producer seek is fire-and-forget — buffer EOS from the
                    // prior track end must be cleared before assembleChunk runs.
                    // Sync pipelines (DSD Native / DoP) skip this: the seek latch
                    // guarantees the producer already cleared EOS via resetForSeek()
                    // before returning. clearExhaustion() on those assemblers is a no-op.
                    if (!isDopNativePack) {
                        activeFloatPipelineBuffer?.resetForSeek()
                            ?: assembler?.clearExhaustion()
                    }
                    // A seek always voids an armed end-of-stream tail: the float path's direct buffer reset above skips
                    // clearExhaustion, which disarms it too.
                    assembler?.disarmTail()
                    val seekExpectedNs = (actualFrame * nsPerFrame).toLong()
                    clockStartNs = System.nanoTime() - seekExpectedNs
                    latestDriftNs = 0L
                    lastSuccessfulReadNanos = System.nanoTime()
                    starvationAccumulatedNs = 0  // Clear stale debt — clock already reset
                    // Debt reset closes any open stall window.
                    onStreamStallChanged?.invoke(false)
                    Log.i(TAG, "Seek to frame $seekTarget → actual $actualFrame (recalibrated clock)")
                    continue
                }

                // Exit check — after seek consumed.
                val sourceFullyExhausted = if (isDopNativePack) dopReader!!.isExhausted
                    else assembler!!.isExhausted && !assembler.owesTail
                // A host in RELEASE still owes frames to serve (A's held tail, or a deferred placement);
                // a held frame is never dropped (charter.D1). Null off Wide.
                if (framesEmitted >= currentTargetFrames && sourceFullyExhausted && passageHost?.owesRelease != true) break

                if (isDopNativePack) {
                    val bytesPerCh = when (val dr = dopReader!!) {
                        is com.voxmachinaaudio.player.audio.dsd.SwappableDsdByteSource ->
                            dr.readBytesInterleaved(dopRawBuf!!, dopBytesPerChannel)
                        is com.voxmachinaaudio.player.audio.dsd.BufferedDsdByteReader ->
                            dr.readBytesInterleaved(dopRawBuf!!, dopBytesPerChannel)
                        else -> dr.readBytes(dopRawBuf!!, dopBytesPerChannel)
                    }
                    when {
                        bytesPerCh > 0 -> {
                            val totalDsdBytes = bytesPerCh * spec.channelCount
                            val framesWritten = dopSink!!.writeDsdDop(
                                dopRawBuf, totalDsdBytes, spec.channelCount, dopReverseBits,
                            )
                            if (framesWritten > 0) {
                                framesEmitted += framesWritten
                                _framesEmitted.set(framesEmitted)
                                scrobbleListener?.onFramesDelivered(framesWritten * 1000L / spec.sampleRateHz)
                                lastSuccessfulReadNanos = System.nanoTime()
                                emptyReadCount = 0
                                if (starvationAccumulatedNs > 0) {
                                    clockStartNs += starvationAccumulatedNs
                                    starvationAccumulatedNs = 0
                                    // Frames flowed — window closed.
                                    onStreamStallChanged?.invoke(false)
                                }
                                if (firstFrameArrivalMs == null) {
                                    firstFrameArrivalMs = System.currentTimeMillis() - startMs
                                }
                            }
                        }
                        dopReader.isExhausted -> break
                        else -> {
                            // RESERVOIR: skip idle write — same rationale as assembler path.
                            // INLINE: DSD idle via native packer (queue.T13).
                            // Level-triggered per iteration;
                            // publisher dedupes (see onStreamStallChanged KDoc).
                            onStreamStallChanged?.invoke(true)
                            if (!isReservoirStrategy) {
                                dopSink!!.writeDsdDop(
                                    dopIdleBuf!!, dopRawBufSize, spec.channelCount, dopReverseBits,
                                )
                            }
                            emptyReadCount++
                            val starvationElapsedNs = System.nanoTime() - lastSuccessfulReadNanos
                            if (starvationElapsedNs >= starvationTimeoutNsFor(isNetworkSourced?.invoke() == true)) {
                                val elapsedSec = starvationElapsedNs / 1_000_000_000.0
                                throw IllegalStateException(
                                    starvationMessageFor(isModulatedDsd, String.format("%.1f", elapsedSec))
                                )
                            }
                            val parkNs = if (isReservoirStrategy) 1_000_000L else mainLoopChunkNs
                            starvationAccumulatedNs += parkNs
                            LockSupport.parkNanos(parkNs)
                        }
                    }
                    // Diagnostics — same 100ms cadence as assembler path
                    val dopNowMs = System.currentTimeMillis()
                    if (dopNowMs - lastSnapshotMs >= 100) {
                        lastSnapshotMs = dopNowMs
                        if (isReservoirStrategy) {
                            val fillBytes = (sink as? NativeUsbByteSink)?.reservoirFillBytes() ?: 0
                            cachedReservoirFillMs = if (bytesPerMs > 0) fillBytes / bytesPerMs else 0
                        }
                        emitSnapshot(
                            framesEmitted, startMs, 0L,
                            peakDriftNs, peakPositiveDriftNs,
                            positiveDriftOver250usCount, positiveDriftOver500usCount,
                            positiveDriftOver1msCount, positiveDriftOver2msCount,
                            lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                            preRollFrames, sessionThreadPriority, framesPerChunk,
                            sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                            integrity = buildIntegrity(),
                        )

                        // §SC11: Poll boundary events
                        if (isReservoirStrategy) {
                            val epochs = (sink as? NativeUsbByteSink)?.consumeBoundaryEvents()
                            if (epochs != null) {
                                for (epoch in epochs) {
                                    onBoundaryReached?.invoke(epoch)
                                }
                            }
                        }
                    }
                    // No Java pacing for RESERVOIR — native backpressure only.
                    continue
                }

                // Engagement (Wide only; pacing thread).
                // The config is read once per chunk, whole. Off Wide it is NONE: one volatile read and a false test.
                // The host is created at the first natural eligibility, and engages when A's DECLARED remaining
                // (this iteration's target - emitted) is within max(Lf, a stretch plan's h) + 1 s; the ring's live depth is read only then
                // (each chunk while the refusal is transient, inside the window only; once otherwise).
                if (passageAssembler != null) {
                    settlePassageEdges()
                    val passageCfg = passageConfig
                    var host = passageHost
                    if (host == null && (passageCfg.naturalEligible || passageCfg.skipEligible)) {
                        host = PassageHost(spec.channelCount, framesPerChunk, spec.sampleRateHz)
                        passageHost = host
                        passageAssembler.passageHost = host
                    }
                    // The skip's segment is allocated once per session by a background task, off this thread, and
                    // adopted here when ready (never at the cut, never mid-play). Nothing happens unless skip-eligible.
                    if (host != null && passageCfg.skipEligible && !skipSegmentRequested) {
                        skipSegmentRequested = true
                        val segSpec = spec
                        val segChunk = framesPerChunk
                        Thread({ skipSegmentAlloc = allocateSkipSegment(segSpec, segChunk) }, "SkipSegmentAlloc")
                            .apply { isDaemon = true }.start()
                    }
                    if (host != null && skipSegmentRequested && host.skipSegmentBuffer == null) {
                        skipSegmentAlloc?.let { host.adoptSkipSegment(it, spec) }
                    }
                    // The cross-thread views of the host, derived once per chunk and published on change (stale by
                    // at most one chunk). The gain route stays open while a skip is loaded OR the span's end has not yet
                    // DEPLOYED (emitted minus the pipeline depth): derived each chunk, never latched.
                    if (host != null) {
                        val ready = host.skipReady
                        if (ready != skipFadeReady) {
                            if (ready) skipFadeFloorFrames = host.skipFloorFrames
                            skipFadeReady = ready
                        }
                        var active = host.skipActive
                        if (!active && skipSpanEndFrames >= 0L) {
                            val depthFrames = ((sink as? NativeUsbByteSink)?.pipelineDepthBytes() ?: 0) / bytesPerFrame
                            if (framesEmitted - depthFrames < skipSpanEndFrames) active = true else skipSpanEndFrames = -1L
                        }
                        if (active != skipFadeActive) skipFadeActive = active
                    }
                    // A's declared remaining, never negative: past the declared end (the room's decay) it is 0, which both
                    // functions treat as a negative was treated (0 <= the window; Lf = 0 is below the floor): no behaviour change.
                    val remainingDeclared = (currentTargetFrames - framesEmitted).coerceAtLeast(0L)
                    if (host != null && host.wantsEngagement(passageCfg, remainingDeclared)) {
                        host.engage(
                            passageCfg,
                            (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0,
                            bytesPerFrame,
                            remainingDeclared,
                        )
                    }
                }

                // A matched skip's wait: one chunk a pass before the source is read, so pause, seek, stop and T14 stay live.
                val waitingHost = passageHost
                if (waitingHost != null && waitingHost.skipWaitPending && appendSkipPrefix(waitingHost)) continue

                val remaining = currentTargetFrames - framesEmitted
                // Drain-swap continuation: if remaining is zero but we didn't break
                // (swap pending → sourceFullyExhausted was false), request a full chunk
                // so the assembler reads from the swappable source, detects exhaustion,
                // and commits the pending swap. The swap's extendTargetFrames() call
                // accommodates the new frames.
                val chunkFrames = if (remaining <= 0) framesPerChunk
                    else minOf(framesPerChunk.toLong(), remaining).toInt()

                when (val result = assembler!!.assembleChunk(chunkFrames, packedBuf)) {
                    is AssembleResult.Produced -> {
                        sink.write(result.packed)
                        // Transport CRC is computed in native
                        // (post-gain, just before kernel handoff) — no Kotlin-side hashing needed.
                        // Listening credit stops at a KNOWN declared end (the session's cumulative declared target, _targetFrames > 0;
                        // the published position clamps per track, on trackDurationFrames > 0): the
                        // room's decay past it is played, never credited. An unknown target (0) credits every frame. The
                        // target is read fresh (a gapless commit inside assembleChunk has already extended it).
                        val declaredTarget = _targetFrames.get()
                        val creditedFrames = if (declaredTarget > 0L) {
                            minOf(result.framesProduced.toLong(), (declaredTarget - framesEmitted).coerceAtLeast(0L))
                        } else result.framesProduced.toLong()
                        framesEmitted += result.framesProduced
                        _framesEmitted.set(framesEmitted)
                        scrobbleListener?.onFramesDelivered(creditedFrames * 1000L / spec.sampleRateHz)
                        lastSuccessfulReadNanos = System.nanoTime()
                        // Rebase clock on recovery from starvation.
                        // Absorbs the gap so drift tracker doesn't see the first
                        // recovered chunk as late by the entire starvation duration.
                        if (starvationAccumulatedNs > 0) {
                            clockStartNs += starvationAccumulatedNs
                            starvationAccumulatedNs = 0
                            // Frames flowed — window closed.
                            onStreamStallChanged?.invoke(false)
                        }
                        if (firstFrameArrivalMs == null) {
                            firstFrameArrivalMs = System.currentTimeMillis() - startMs
                        }
                    }
                    is AssembleResult.Held -> {
                        // The chunk entered the hold; nothing is written or credited. The read
                        // succeeded, so this is neither starvation nor a stall: refresh the read clock, close any
                        // stall window and rebase the clock exactly as Produced does (only when starvation had
                        // accumulated: no StateFlow update per Held chunk), skip the park, and read on.
                        lastSuccessfulReadNanos = System.nanoTime()
                        if (starvationAccumulatedNs > 0) {
                            clockStartNs += starvationAccumulatedNs
                            starvationAccumulatedNs = 0
                            onStreamStallChanged?.invoke(false)
                        }
                        // The Produced path is skipped, so the snapshot cadence and the boundary poll are kept
                        // here: a fill of seconds must still feed the prewarm and show a pending marker's firing.
                        val heldNowMs = System.currentTimeMillis()
                        if (heldNowMs - lastSnapshotMs >= 100) {
                            lastSnapshotMs = heldNowMs
                            if (isReservoirStrategy) {
                                val fillBytes = (sink as? NativeUsbByteSink)?.reservoirFillBytes() ?: 0
                                cachedReservoirFillMs = if (bytesPerMs > 0) fillBytes / bytesPerMs else 0
                            }
                            emitSnapshot(
                                framesEmitted, startMs, latestDriftNs,
                                peakDriftNs, peakPositiveDriftNs,
                                positiveDriftOver250usCount, positiveDriftOver500usCount,
                                positiveDriftOver1msCount, positiveDriftOver2msCount,
                                lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                                preRollFrames, sessionThreadPriority, framesPerChunk,
                                sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                                integrity = buildIntegrity(),
                            )
                            if (isReservoirStrategy) {
                                val epochs = (sink as? NativeUsbByteSink)?.consumeBoundaryEvents()
                                if (epochs != null) {
                                    for (epoch in epochs) {
                                        onBoundaryReached?.invoke(epoch)
                                    }
                                }
                            }
                            settlePassageEdges()
                            // A fill that outruns the ring's drain: if the decode is too slow for the hold, the ring
                            // falls to G while A's tail is still filling. The held tail is released unmixed (as the
                            // Starved and late-B sites do) and the next iteration serves it: seamless, without a fade.
                            // The depth is read here, at most once per 100 ms, and only while holding.
                            val heldHost = passageHost
                            if (heldHost != null && heldHost.holding &&
                                heldHost.releaseDue((sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0, bytesPerFrame)
                            ) {
                                heldHost.release(null)
                            }
                        }
                        continue
                    }
                    is AssembleResult.Exhausted -> break
                    is AssembleResult.Starved -> {
                        // A starving A while the host holds its tail. The ring drains behind the
                        // hold, so at G the held tail is released unmixed, as Phase 2's late-B release does, and the
                        // next iteration serves it. The depth is read only while holding.
                        val starvedHost = passageHost
                        if (starvedHost != null && starvedHost.holding &&
                            starvedHost.releaseDue((sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0, bytesPerFrame)
                        ) {
                            starvedHost.release(null)
                            lastSuccessfulReadNanos = System.nanoTime()
                            starvationAccumulatedNs = 0
                            onStreamStallChanged?.invoke(false)
                            continue
                        }
                        // "A alone, then fade" (appendSkipPrefix, declared before the loop).
                        // While the prefix is pending and declined (the ring is above G), park without a stall flag, an
                        // empty-read count or starvation debt: B is late by design, A is still sounding.
                        if (starvedHost != null && starvedHost.skipPrefixPending) {
                            if (!appendSkipPrefix(starvedHost)) LockSupport.parkNanos(1_000_000L)
                            continue
                        }
                        // The source is a HOLD at the end of its track
                        // (the decimator producer holds A's last frames back until B is staged or the bridge declares the end),
                        // the ring is drained and the reservoir already holds the rest of A. Waiting for the verdict is not
                        // starvation: leave emission for the drain-wait (Phase 2), which has no fuse and no stall glow, and which
                        // re-enters emission when the verdict lands (a staged join, or the end). Every USB session runs the native
                        // reservoir, so the wait is always possible (the INLINE strategy is inert; the `!isReservoirStrategy` exit
                        // after emission is reachable only by a non-native test sink, never in production). A hold still
                        // RESOLVING (a staged ticket is crossing, or the end was declared and the producer is flushing - until the
                        // first frames after that verdict are written: [DsdJoinHost.isResolving]) is a wait of milliseconds: it
                        // lights no stall glow, and the fuse below still counts.
                        val heldJoin = heldSourceJoin?.invoke()
                        if (heldJoin != null && heldJoin.isAwaitingVerdict) {
                            heldVerdictWait = true
                            break
                        }
                        val holdResolving = heldJoin?.isResolving == true
                        // RESERVOIR: skip silence write — native worker owns DAC lock
                        // via g_silence_pattern. Java-side silence corrupts the
                        // reservoir at deep depth (assembler outpaces producer during fill).
                        // INLINE: queue.T13 — session IS the clock.
                        // Level-triggered per iteration;
                        // publisher dedupes (see onStreamStallChanged KDoc).
                        if (!holdResolving) onStreamStallChanged?.invoke(true)
                        if (!isReservoirStrategy) {
                            val silencePacked = assembler.assembleSilence(framesPerChunk, bytesPerFrame, packedBuf)
                            sink.write(silencePacked)
                        }
                        emptyReadCount++

                        val starvationElapsedNs = System.nanoTime() - lastSuccessfulReadNanos
                        if (starvationElapsedNs >= starvationTimeoutNsFor(isNetworkSourced?.invoke() == true)) {
                            val elapsedSec = starvationElapsedNs / 1_000_000_000.0
                            val starvationMessage = starvationMessageFor(isModulatedDsd, String.format("%.1f", elapsedSec))
                            Log.e(TAG, "$starvationMessage — terminating")
                            throw IllegalStateException(starvationMessage)
                        }

                        val parkNs = if (isReservoirStrategy) 1_000_000L else mainLoopChunkNs
                        starvationAccumulatedNs += parkNs
                        LockSupport.parkNanos(parkNs)

                        // MODULATED DOMAIN ONLY: the periodic snapshot is emitted on a STARVED iteration too,
                        // at the same 100 ms cadence as the Produced path below (the DoP path above already
                        // does). Without it a starving modulated session emits NOTHING - the loop `continue`s
                        // past the snapshot - and the modulator-cost watch is blind exactly while the
                        // transport is starving: the Starved-regime samples ARE its evidence, and a thin
                        // stream stretches its window from 2.5 s to many seconds. The boundary poll stays
                        // with the Produced path.
                        // Why the gate: the snapshot stream reaches EVERY session's consumers, and the Annex
                        // DistressCanary requires lateDelta > 0 AND emptyDelta > 0 AND starvationDelta > 0
                        // in one sample. A starving session with the chunk clock idle presents all-starved
                        // samples with lateDelta == 0, which RESET the canary's sustained timer where, before
                        // this emission, no sample arrived at all; the position projection and the prewarm
                        // timing would likewise start following a draining depth. A non-modulated starving
                        // session therefore keeps its behaviour from before: no Starved-branch snapshot.
                        val starvedNowMs = System.currentTimeMillis()
                        if (isModulatedDsd && starvedNowMs - lastSnapshotMs >= 100) {
                            lastSnapshotMs = starvedNowMs
                            if (isReservoirStrategy) {
                                val fillBytes = (sink as? NativeUsbByteSink)?.reservoirFillBytes() ?: 0
                                cachedReservoirFillMs = if (bytesPerMs > 0) fillBytes / bytesPerMs else 0
                            }
                            emitSnapshot(
                                framesEmitted, startMs, latestDriftNs,
                                peakDriftNs, peakPositiveDriftNs,
                                positiveDriftOver250usCount, positiveDriftOver500usCount,
                                positiveDriftOver1msCount, positiveDriftOver2msCount,
                                lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                                preRollFrames, sessionThreadPriority, framesPerChunk,
                                sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                                integrity = buildIntegrity(),
                            )
                        }
                        continue
                    }
                }

                val expectedNs = (framesEmitted * nsPerFrame).toLong()
                val actualNs = System.nanoTime() - clockStartNs
                val driftNs = actualNs - expectedNs
                latestDriftNs = driftNs

                val absDrift = if (driftNs < 0) -driftNs else driftNs
                if (absDrift > peakDriftNs) peakDriftNs = absDrift
                if (driftNs > 0) {
                    if (driftNs > peakPositiveDriftNs) peakPositiveDriftNs = driftNs
                    if (driftNs > 250_000L) positiveDriftOver250usCount++
                    if (driftNs > 500_000L) positiveDriftOver500usCount++
                    if (driftNs > 1_000_000L) positiveDriftOver1msCount++
                    if (driftNs > 2_000_000L) positiveDriftOver2msCount++
                }

                val maxCatchupDriftNs = halfChunkNs * 10
                if (driftNs > maxCatchupDriftNs) {
                    clockStartNs = System.nanoTime() - expectedNs
                    latestDriftNs = 0L
                    Log.w(TAG, "Drift ceiling: ${driftNs / 1_000_000}ms — clock reset")
                } else if (driftNs > halfChunkNs) {
                    lateChunkCount++
                }

                // Sleep decision: RESERVOIR vs INLINE (one clock law).
                // RESERVOIR: no Java-side pacing sleep. Native AppendToReservoir()
                // backpressure is the only pacing law. The worker thread is the clock.
                // INLINE: clock-driven pacing (session IS the clock).
                if (!isReservoirStrategy) {
                    if (driftNs < 0) {
                        LockSupport.parkNanos(-driftNs)
                    }
                }

                val nowMs = System.currentTimeMillis()
                if (nowMs - lastSnapshotMs >= 100) {
                    lastSnapshotMs = nowMs

                    if (isReservoirStrategy) {
                        val fillBytes = (sink as? NativeUsbByteSink)?.reservoirFillBytes() ?: 0
                        cachedReservoirFillMs = if (bytesPerMs > 0) fillBytes / bytesPerMs else 0
                    }

                    emitSnapshot(
                        framesEmitted, startMs, latestDriftNs,
                        peakDriftNs, peakPositiveDriftNs,
                        positiveDriftOver250usCount, positiveDriftOver500usCount,
                        positiveDriftOver1msCount, positiveDriftOver2msCount,
                        lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                        preRollFrames, sessionThreadPriority, framesPerChunk,
                        sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                        integrity = buildIntegrity(),
                    )

                    // §SC11: Poll boundary events at snapshot cadence
                    if (isReservoirStrategy) {
                        val epochs = (sink as? NativeUsbByteSink)?.consumeBoundaryEvents()
                        if (epochs != null) {
                            for (epoch in epochs) {
                                onBoundaryReached?.invoke(epoch)
                            }
                        }
                    }
                    settlePassageEdges()
                }
            }

            emissionComplete = true
            // Emission over (exhausted / drain / stop) —
            // a stall latched by a final starved iteration must not glow through
            // the drain-wait (the reservoir tail is sounding; nothing is stalled).
            onStreamStallChanged?.invoke(false)

            if (stopRequested) break
            if (!isReservoirStrategy) break

            val nominalPacketBytes = bytesPerFrame * (spec.sampleRateHz / packetRateHz)
            var reenterEmission = false
            // Capture entry time + exit reason
            // so the Phase 2 exit log can disambiguate empty-wire vs silence-heavy
            // exit in the field.
            val phase2EnterNs = System.nanoTime()
            var phase2ExitReason = "stop"

            while (!stopRequested) {

                // Phase 2 T14 gate: mirrors Phase 1 position (first check in loop,
                // before pause / seek / drain-swap / depth-exit). T14 is a transport-
                // continuous swap; resume is irrelevant, so T14 precedes pause.
                // T14 supersedes any pending seek or drain-swap, so it precedes those.
                val t14PendingP2 = _t14Request.getAndSet(null)
                if (t14PendingP2 != null) {
                    _inFlightRequest = t14PendingP2
                    // MUST stay adjacent to the try block; Kotlin's break-from-try
                    // restriction requires the outcome to be captured here and switched
                    // on after the finally clears _inFlightRequest.
                    var p2RiteOutcome: T14RiteOutcome? = null
                    try {
                        p2RiteOutcome = performT14Rite(t14PendingP2)
                    } catch (e: Throwable) {
                        // Mirror Phase 1 canonical at PSS:1511-1530: ack Wedged then
                        // rethrow so the pacing-thread outer catch terminates the session.
                        t14PendingP2.ack.complete(
                            T14Result.Wedged("T14 rite threw: ${e.javaClass.simpleName}: ${e.message}"),
                        )
                        throw e
                    } finally {
                        _inFlightRequest = null
                    }
                    when (p2RiteOutcome) {
                        T14RiteOutcome.Success -> { reenterEmission = true; phase2ExitReason = "t14"; break }
                        T14RiteOutcome.WedgedAcked -> continue
                        null -> { /* thrown — unreachable after rethrow above */ }
                    }
                }

                // Pause first
                if (pauseRequested.get()) {
                    transition(SessionState.STREAMING, SessionState.PAUSED)
                    (sink as? NativeUsbByteSink)?.setPauseState(true)
                    val drainOk = (sink as? NativeUsbByteSink)?.pauseDrain() ?: true
                    if (!drainOk) {
                        Log.e(TAG, "Pause drain failed — transport wedged, terminating session")
                        terminate(SessionState.ERROR, SessionOutcome.PAUSE_DRAIN_FAILURE,
                                  "Transport drain timeout during pause")
                        return  // Exit start() into finally
                    }

                    while (pauseRequested.get() && !stopRequested) {
                        LockSupport.parkNanos(100_000_000L)
                        val pauseNowMs = System.currentTimeMillis()
                        if (pauseNowMs - lastSnapshotMs >= 100) {
                            lastSnapshotMs = pauseNowMs
                            emitSnapshot(
                                framesEmitted, startMs, 0L,
                                peakDriftNs, peakPositiveDriftNs,
                                positiveDriftOver250usCount, positiveDriftOver500usCount,
                                positiveDriftOver1msCount, positiveDriftOver2msCount,
                                lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                                preRollFrames, sessionThreadPriority, framesPerChunk,
                                sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                                integrity = buildIntegrity(),
                            )
                        }
                    }
                    if (!stopRequested) {
                        (sink as? NativeUsbByteSink)?.resumeDrain()
                        clockStartNs = System.nanoTime() - (framesEmitted * nsPerFrame).toLong()
                        latestDriftNs = 0L; starvationAccumulatedNs = 0
                        lastSuccessfulReadNanos = System.nanoTime()
                        // Debt reset closes any open stall window.
                        onStreamStallChanged?.invoke(false)
                        (sink as? NativeUsbByteSink)?.setPauseState(false)
                        transition(SessionState.PAUSED, SessionState.STREAMING)
                    }
                    continue
                }

                // Seek — consume before depth exit
                val claimedSeek = pendingSeek.getAndSet(null)
                val seekTarget = claimedSeek?.frame ?: -1L
                if (claimedSeek != null) {
                    val drainOk = (sink as? NativeUsbByteSink)?.flushReservoir() ?: true
                    if (!drainOk) {
                        Log.e(TAG, "Seek drain failed — transport wedged, terminating session")
                        throw IllegalStateException("Transport drain timeout during seek")
                    }
                    // The held tail is disposed with the ring's (a deferred placement runs first).
                    disposePassageAtSeek()
                    // Reset Kotlin CRCs + ledger (Phase 2 seek).
                    // Slave ledger generation to post-flush native gen — matches T14
                    // and Phase 1 seek path for lawful-by-construction symmetry.
                    val nativeGen = (sink as? NativeUsbByteSink)
                        ?.getIntegrityCrcs()
                        // Named index constant, not a raw magic 6.
                        ?.getOrNull(com.voxmachinaaudio.player.audio.diagnostics.NativeIntegritySnapshot.IDX_LIVE_GENERATION)
                        ?.toInt()
                    when (val a = assembler) {
                        is com.voxmachinaaudio.player.audio.dsd.DsdNativePayloadAssembler ->
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                        is IntegerPayloadAssembler -> {
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                            // L/R CRC reset is implicit via native FlushReservoir.
                        }
                        is FloatPayloadAssembler ->
                            nativeGen?.let { a.resetIntegrityCrcsToGeneration(it) }
                                ?: a.resetIntegrityCrcs()
                    }
                    val actualFrame = invokeSeekRequested(claimedSeek)
                        ?: assembler?.seekTo(seekTarget)
                        ?: seekTarget
                    framesEmitted = actualFrame; _framesEmitted.set(framesEmitted)
                    seekedAtCommits = drainCommits.get()
                    scrobbleListener?.onSeek()
                    emissionComplete = false
                    // Async pipelines (float/integer) reset EOS here because
                    // the producer seek is fire-and-forget — buffer EOS from the
                    // prior track end must be cleared before Phase 1 re-entry.
                    // Sync pipelines (DSD Native / DoP) skip this: the seek latch
                    // guarantees the producer already cleared EOS via resetForSeek()
                    // before returning. clearExhaustion() on those assemblers is a no-op.
                    // Float: direct buffer reset bypasses GainSource cast blind spot.
                    // Integer fallback: assembler cast chain (no GainSource wrapper).
                    if (!isDopNativePack) {
                        activeFloatPipelineBuffer?.resetForSeek()
                            ?: assembler?.clearExhaustion()
                    }
                    // A seek always voids an armed end-of-stream tail: the float path's direct buffer reset above skips
                    // clearExhaustion, which disarms it too.
                    assembler?.disarmTail()
                    clockStartNs = System.nanoTime() - (framesEmitted * nsPerFrame).toLong()
                    latestDriftNs = 0L; starvationAccumulatedNs = 0
                    lastSuccessfulReadNanos = System.nanoTime()
                    // Debt reset closes any open stall window.
                    onStreamStallChanged?.invoke(false)
                    reenterEmission = true
                    phase2ExitReason = "seek"
                    break
                }

                // This Phase 2 was entered because the held source drained awaiting its verdict. The
                // verdict re-enters emission through the drain-swap wake-up below, and it is DERIVED here every iteration (the
                // join host no longer awaits: a ticket was staged, the end was declared, or the host closed), so a verdict
                // that lands in the gap between the Phase 1 exit and this loop is never lost.
                if (heldVerdictWait && heldSourceJoin?.invoke()?.isAwaitingVerdict != true) _drainSwapPending.set(true)

                // §SC4: Drain-swap signal — consume before depth exit
                if (_drainSwapPending.compareAndSet(true, false)) {
                    // §SC4: Reset starvation clock — Phase 2 drain-wait must not count against new source.
                    lastSuccessfulReadNanos = System.nanoTime()
                    starvationAccumulatedNs = 0
                    // Fresh source — window closed.
                    onStreamStallChanged?.invoke(false)
                    emissionComplete = false
                    reenterEmission = true
                    phase2ExitReason = "swap"
                    break
                }

                // A late B. A hold with frames never lets Phase 2 exit on depth: when no swap is pending
                // (the drain-swap block above consumed it) and the ring's source depth has fallen to G, the held tail is
                // released unmixed and Phase 1 serves it (mirrors the drain-swap block's re-entry).
                val phase2Host = passageHost
                if (phase2Host != null && phase2Host.holding &&
                    phase2Host.releaseDue((sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0, bytesPerFrame)
                ) {
                    phase2Host.release(null)
                    lastSuccessfulReadNanos = System.nanoTime()
                    starvationAccumulatedNs = 0
                    onStreamStallChanged?.invoke(false)
                    emissionComplete = false
                    reenterEmission = true
                    phase2ExitReason = "release"
                    break
                }

                // Depth exit AFTER seek/swap consumed.
                //
                // Consults SOURCE depth, not total
                // pipeline depth. The ride-through silence keeps the wire
                // perpetually non-empty between final source byte and session
                // termination; on full-speed UAC1 devices, silence-submission
                // outruns consumption up to 8× and pins in-flight at the queue
                // cap. Asking "is the wire idle?" (pipelineDepthBytes) deadlocks
                // against ride-through doctrine on the regime-break EOS path.
                // Asking "has the last byte of music reached the wire?"
                // (sourceDepthBytes) exits the moment emission's tail reaps,
                // indifferent to silence pacing and speed class. The total-depth
                // semantics are preserved for diagnostics (PSS:2492 snapshot).
                settlePassageEdges()
                val depthBytes = (sink as? NativeUsbByteSink)?.sourceDepthBytes() ?: 0
                if (depthBytes <= nominalPacketBytes) {
                    // The Phase 2 BACKSTOP: cut-off insurance, distinct from the coordinator's TIMELY END at
                    // HOLD_END_FLOOR_MS (QueueCommand.EndHold), which fires while the reservoir still sounds. A Phase 2 entered
                    // for a held source's verdict never takes the depth exit while that wait lasts. If
                    // the reservoir is empty and the source STILL awaits its verdict (the coordinator's early END never came:
                    // no pacing tick reached it - the insurance named at SessionLifecycleManager's holdAwaitingVerdict), the
                    // session declares the end itself, late but whole; and either way (declared here, or the verdict landed
                    // since the derived wake above) it `continue`s, so the derived wake on the next iteration re-enters
                    // emission and A's owed tail is emitted. The exit below is reached only by a Phase 2 with no held verdict.
                    if (heldVerdictWait) {
                        heldSourceJoin?.invoke()?.declareEndIfAwaiting()
                        continue
                    }
                    phase2ExitReason = "depth"
                    break
                }

                // Snapshot + boundary poll + park
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastSnapshotMs >= 100) {
                    lastSnapshotMs = nowMs
                    emitSnapshot(
                        framesEmitted, startMs, 0L,
                        peakDriftNs, peakPositiveDriftNs,
                        positiveDriftOver250usCount, positiveDriftOver500usCount,
                        positiveDriftOver1msCount, positiveDriftOver2msCount,
                        lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                        preRollFrames, sessionThreadPriority, framesPerChunk,
                        sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                        integrity = buildIntegrity(),
                    )

                    // §SC11: Poll boundary events
                    val epochs = (sink as? NativeUsbByteSink)?.consumeBoundaryEvents()
                    if (epochs != null) {
                        for (epoch in epochs) {
                            onBoundaryReached?.invoke(epoch)
                        }
                    }
                }
                // While a held source awaits its verdict the wake is derived each iteration, so the park is short (10 ms);
                // otherwise the drain-wait parks 100 ms.
                LockSupport.parkNanos(if (heldVerdictWait) 10_000_000L else 100_000_000L)
            }

            // One witness log per Phase 2 exit
            // recording the four facts that disambiguate empty-wire from
            // silence-heavy exit: exit reason, final
            // source-depth, final total-depth, final in-flight URB count, dwell ms.
            run {
                val nativeSink = sink as? NativeUsbByteSink
                val sourceDepth = nativeSink?.sourceDepthBytes() ?: 0
                val totalDepth = nativeSink?.pipelineDepthBytes() ?: 0
                val urbCount = nativeSink?.inflightUrbCount() ?: 0
                val dwellMs = (System.nanoTime() - phase2EnterNs) / 1_000_000L
                Log.i(
                    TAG,
                    "Phase 2 exit: reason=$phase2ExitReason sourceDepth=$sourceDepth " +
                        "totalDepth=$totalDepth inflightUrbs=$urbCount dwellMs=$dwellMs",
                )
            }

            // Final drain-swap safety check. The depth-exit may fire in the
            // same drain-wait iteration where the engine races to set _drainSwapPending
            // (signal arrives after the §SC4 consume-check above, before the depth-exit).
            // Without this guard, reenterEmission stays false, the outer loop breaks, and
            // requestGracefulDrain() fires for what is a SOURCE_SWAP boundary — inserting
            // a 50ms gap into gapless playback. Invariant: graceful drain fires only
            // on TRANSPORT_CYCLE boundaries, never on SOURCE_SWAP.
            if (!reenterEmission && _drainSwapPending.compareAndSet(true, false)) {
                // Reset starvation clock — Phase 2 drain-wait must not count against new source.
                lastSuccessfulReadNanos = System.nanoTime()
                starvationAccumulatedNs = 0
                // Fresh source — window closed.
                onStreamStallChanged?.invoke(false)
                emissionComplete = false
                reenterEmission = true
            }
            if (!reenterEmission) break
            }

            // Final snapshot
            emitSnapshot(
                framesEmitted, startMs, if (pauseRequested.get()) 0L else latestDriftNs,
                peakDriftNs, peakPositiveDriftNs,
                positiveDriftOver250usCount, positiveDriftOver500usCount,
                positiveDriftOver1msCount, positiveDriftOver2msCount,
                lateChunkCount, emptyReadCount, firstFrameArrivalMs,
                preRollFrames, sessionThreadPriority, framesPerChunk,
                sessionWorkerNicePriority, workerTidHandshakeWaitMs,
                integrity = buildIntegrity(),
            )

            // §SC16: stopRequested always → CANCELLED. At deep reservoir, emission
            // can be complete while the tail is still draining. A stop during drain-wait
            // must not be classified as COMPLETED — that would auto-advance the queue.

            // Graceful drain — fires on ALL session exits where the sink
            // is still open. Skip (CANCELLED) gets the same silence tail as natural
            // completion, eliminating the audible click on user skip.
            // Device detach with sink logically closed → requestGracefulDrain() is no-op
            // (isOpen guard) and isGracefulDrainComplete() returns true immediately.
            // Physical detach with sink still logically open → JNI calls succeed (pure
            // atomic reads, no ioctl) but the worker stops advancing completion; the
            // 50ms deadline exits the loop. Both paths are safe.
            // Only meaningful for RESERVOIR strategy (INLINE has no worker thread to
            // submit silence URBs).
            if (isReservoirStrategy) {
                (sink as? com.voxmachinaaudio.player.audio.NativeUsbByteSink)?.let { nativeSink ->
                    if (stopRequested) {
                        // Manual skip: flush reservoir so silence tail reaches the DAC
                        // before SETINTERFACE teardown. Without this, ~30s of buffered
                        // audio blocks the silence path and the DAC pops on reset.
                        // Return ignored — session is terminal, drain failure is moot.
                        val flushOk = nativeSink.flushReservoir()
                        if (!flushOk) Log.w(TAG, "Silent Transit: pre-drain flush failed (non-fatal)")
                        // The held tail is disposed with the ring's.
                        disposePassage()
                    }
                    nativeSink.requestGracefulDrain()
                    val drainDeadline = System.currentTimeMillis() + 50L
                    while (!nativeSink.isGracefulDrainComplete()
                        && System.currentTimeMillis() < drainDeadline) {
                        java.util.concurrent.locks.LockSupport.parkNanos(1_000_000L)
                    }
                    Log.i(TAG, "Silent Transit: graceful drain ${if (nativeSink.isGracefulDrainComplete()) "complete" else "timeout"}")
                }
            }

            if (stopRequested) {
                terminate(SessionState.CANCELLED, SessionOutcome.CANCELLED, null)
            } else {
                terminate(SessionState.COMPLETED, SessionOutcome.COMPLETED, null)
            }

        } catch (e: Exception) {
            errorMessage = "${e.javaClass.simpleName}: ${e.message}"
            VoxLog.e(TAG, "Session error: $errorMessage", e)

            // Best-effort final snapshot
            try {
                val elapsedMs = System.currentTimeMillis() - startMs
                // Use atomic _framesEmitted — correct for both float (local matches)
                // and integer (local may not have been updated from LoopStats result).
                val finalFrames = _framesEmitted.get()
                _snapshots.value = SessionSnapshot(
                    transport = if (sinkOpened) sink.diagnostics() else emptyTransportDiag(),
                    session = SessionDiagnostics(
                        framesEmitted = finalFrames,
                        targetFrames = snapshotTargetFrames(),
                        // Coherent-quad capture (see periodic emit site).
                        trackOffsetFrames = trackOffsetFramesProvider(),
                        // Capture the full three-way disjunction via the accessor so the
                        // coerce-to-zero guard covers the `resetPending` path AND both immediate-cut slots.
                        immediateCutCommitPendingAtSnapshot = isImmediateCutCommitPending,
                        trackGenerationAtSnapshot = currentTrackGeneration,
                        elapsedMs = elapsedMs,
                        framesPerChunk = framesPerChunk,
                        driftNs = if (pauseRequested.get()) 0L else latestDriftNs,
                        peakDriftNs = peakDriftNs,
                        peakPositiveDriftNs = peakPositiveDriftNs,
                        positiveDriftOver250usCount = positiveDriftOver250usCount,
                        positiveDriftOver500usCount = positiveDriftOver500usCount,
                        positiveDriftOver1msCount = positiveDriftOver1msCount,
                        positiveDriftOver2msCount = positiveDriftOver2msCount,
                        lateChunkCount = lateChunkCount,
                        // sessionWorkerNicePriority and
                        // workerTidHandshakeWaitMs intentionally emit sentinel defaults
                        // (Int.MIN_VALUE / -1L) on the error-path snapshot — the same sentinels
                        // used for non-USB sessions. These locals are declared inside the try block
                        // (after sink.open()) and are not in scope here. The Kotlin compiler
                        // enforces this.
                        // UI displays "—" for both sentinels; error-terminal snapshots are indistinguishable
                        // from non-USB sessions on the worker-priority rows, which is acceptable.
                        //
                        // Truthful witness on the error path.
                        // Nine of the ten clock-adjacent fields below are write-once instance
                        // vars; the
                        // tenth, `clockReadbackMatch`, is derived from `clockReadbackRateHz` by
                        // the same expression at both snapshot sites.
                        // All ten are in scope on every exit from `start()`, so they are
                        // assigned here identically to the periodic snapshot (`emitSnapshot`,
                        // below) — no lie window, no default-shaped export after a fault.
                        // Contrast with sessionWorkerNicePriority/workerTidHandshakeWaitMs above: those ARE
                        // legitimately try-scoped locals, unreachable at this catch site, and
                        // stay sentinel by construction, not by omission.
                        //
                        // Pre-open UAC2 throws leave these fields at defaults, and so does the
                        // bound-profile throw (it precedes the write-once block).
                        // A UAC1 refusal carries all ten (the UAC2-only ones at their inert
                        // defaults): its configurator returns the refusal IN-BAND, the
                        // write-once block runs, and only then does the session throw.
                        setCurSucceeded = setCurSucceeded,
                        setCurResultCode = setCurResultCode,
                        selectorControlsIssued = selectorControlsIssued,
                        selectorControlsFailed = selectorControlsFailed,
                        uac1RateSwitchAcceptedHz = uac1RateSwitchAcceptedHz,
                        clockReadbackRateHz = clockReadbackRateHz,
                        clockReadbackMatch = clockReadbackRateHz?.let { it == spec.sampleRateHz },
                        clockValidPollResult = clockValidPollResult,
                        clockValidPollElapsedMs = clockValidPollElapsedMs,
                        setCurWitness = setCurWitness,
                    ),
                )
            } catch (snapErr: Exception) {
                Log.w(TAG, "Final snapshot on error failed (non-fatal): ${snapErr.message}")
            }

            terminate(SessionState.ERROR, SessionOutcome.ERROR, errorMessage)

        } finally {
            // Terminal clear on EVERY exit (completed,
            // cancelled, error) — STALLED must not latch past this session.
            // Runs on the pacing thread (start() IS the pacing thread's body);
            // the cross-session interleave (this clear landing after a NEWER
            // session's mark) needs no token guard — the newer session's
            // level-triggered mark re-asserts within ~1ms (see
            // onStreamStallChanged KDoc; contrast SessionStartClearGuard,
            // whose window had no re-asserting writer).
            try { onStreamStallChanged?.invoke(false) } catch (e: Exception) {
                Log.w(TAG, "Stall clear on teardown failed (non-fatal): ${e.message}")
            }
            // Release wake lock before transport teardown
            if (wakeLock?.isHeld == true) {
                wakeLock.release()
                Log.i(TAG, "Wake lock released")
            }
            // Close sink exactly once — MUST complete before releaseClaimedInterfaces (V2 contract)
            if (sinkOpened) {
                try { sink.close() } catch (e: Exception) {
                    Log.w(TAG, "Sink close failed (non-fatal): ${e.message}")
                }
                sinkClosed = true
            }
            // Close sources exactly once
            try { source?.close() } catch (e: Exception) {
                Log.w(TAG, "Source close failed (non-fatal): ${e.message}")
            }
            try { byteSource?.close() } catch (e: Exception) {
                Log.w(TAG, "ByteSource close failed (non-fatal): ${e.message}")
            }
            try { dsdByteSource?.close() } catch (e: Exception) {
                Log.w(TAG, "DSD byte source close failed (non-fatal): ${e.message}")
            }
            // Release USB interfaces
            releaseClaimedInterfaces()
        }
    }


    override fun stop() {
        // Release any T14 awaiter immediately
        // so session teardown does not block on the bridge's 500ms timeout.
        // Drain BOTH slots:
        //   - _t14Request: request is queued but pacing thread has not yet dequeued.
        //   - _inFlightRequest: pacing thread has dequeued and is mid-cut (may
        //     still complete with Success before this Wedged if it wins the race;
        //     CompletableDeferred.complete() is idempotent — first winner wins).
        // Pacing thread tolerates _t14Request == null on its next T14-gate read
        // (structural — `if (pending != null)` guard), so no cooperation needed.
        _t14Request.getAndSet(null)?.ack?.complete(
            T14Result.Wedged("session terminating"),
        )
        _inFlightRequest?.ack?.complete(
            T14Result.Wedged("session terminating"),
        )
        stopRequested = true
    }

    override fun pause() {
        pauseRequested.set(true)
    }

    override fun resume() {
        pauseRequested.set(false)
        // Clock recalibration happens in the pacing loop when it exits the pause sub-loop.
    }

    override fun seekTo(framePosition: Long) = seekTo(framePosition, 0L)

    override fun seekTo(framePosition: Long, vetoStamp: Long) {
        if (framePosition < 0) { pendingSeek.set(null); return }
        pendingSeek.updateAndGet { SeekRequest(framePosition, maxOf(it?.vetoStamp ?: 0L, vetoStamp)) }
    }

    /** Engine-callable assembler seek. Set after start() creates the assembler.
     *  Returns actual aligned frame (may snap to DSF block boundary). */
    @Volatile var assemblerSeekFn: ((Long) -> Long)? = null

    /**
     * This session's clip ledger. Created with the session (a fresh ledger per session IS the reset), handed to
     * the float assembler when it is built, and attached to the diagnostics publisher by the dispatcher at adoption so
     * the counts publish while the session runs.
     */
    val clipLedger: com.voxmachinaaudio.player.common.SessionClipLedger =
        com.voxmachinaaudio.player.common.SessionClipLedger()

    /** §TR6(c) — Engine-callable Sealed Witness drain-swap generation bump.
     *  Set after start() creates the assembler and sink are live.
     *  Calls NativeUsbByteSink.bumpIntegrityGeneration() and reslaves the Kotlin
     *  assembler ledger to the new generation. Returns the new gen (≥0) or -1 if
     *  the session is ineligible / transport closed. */
    @Volatile var bumpIntegrityGenerationFn: (() -> Int)? = null

    override fun terminalOutcome(): SessionOutcome? = outcome

    override fun lastError(): String? = errorMessage


    private fun transition(from: SessionState, to: SessionState): Boolean {
        val success = _state.compareAndSet(from, to)
        if (success) {
            _stateFlow.value = to
        }
        return success
    }

    private fun terminate(terminalState: SessionState, terminalOutcome: SessionOutcome, error: String?) {
        val current = _state.get()
        if (current.isTerminal) return // already terminated

        // Force transition from whatever current state to STOPPING then terminal
        if (current != SessionState.STOPPING) {
            _state.set(SessionState.STOPPING)
            _stateFlow.value = SessionState.STOPPING
        }

        outcome = terminalOutcome
        errorMessage = error
        _state.set(terminalState)
        _stateFlow.value = terminalState
    }


    private fun emitSnapshot(
        framesEmitted: Long,
        startMs: Long,
        currentDriftNs: Long,
        peakDriftNs: Long,
        peakPositiveDriftNs: Long,
        positiveDriftOver250usCount: Long,
        positiveDriftOver500usCount: Long,
        positiveDriftOver1msCount: Long,
        positiveDriftOver2msCount: Long,
        lateChunkCount: Long,
        emptyReadCount: Long,
        firstFrameArrivalMs: Long?,
        preRollFrames: Long,
        sessionThreadPriority: Int,
        framesPerChunk: Int,
        sessionWorkerNicePriority: Int,
        workerTidHandshakeWaitMs: Long,
        integrity: com.voxmachinaaudio.player.audio.diagnostics.IntegrityDigest? = null,
    ) {
        val nowMs = System.currentTimeMillis()
        val elapsedMs = nowMs - startMs

        _snapshots.value = SessionSnapshot(
            transport = sink.diagnostics(),
            session = SessionDiagnostics(
                framesEmitted = framesEmitted,
                targetFrames = snapshotTargetFrames(),
                // Capture SLM-owned trackOffsetFrames, resetPending,
                // AND track-generation token at emission so downstream consumers can
                // compute track-relative position AND prove pacing/queue coherence
                // from values drawn at the same instant.
                trackOffsetFrames = trackOffsetFramesProvider(),
                // Capture the full three-way disjunction via the accessor so the
                // coerce-to-zero guard covers the `resetPending` path AND both immediate-cut slots.
                immediateCutCommitPendingAtSnapshot = isImmediateCutCommitPending,
                trackGenerationAtSnapshot = currentTrackGeneration,
                elapsedMs = elapsedMs,
                framesPerChunk = framesPerChunk,
                driftNs = currentDriftNs,
                peakDriftNs = peakDriftNs,
                peakPositiveDriftNs = peakPositiveDriftNs,
                positiveDriftOver250usCount = positiveDriftOver250usCount,
                positiveDriftOver500usCount = positiveDriftOver500usCount,
                positiveDriftOver1msCount = positiveDriftOver1msCount,
                positiveDriftOver2msCount = positiveDriftOver2msCount,
                lateChunkCount = lateChunkCount,
                emptyReadCount = emptyReadCount,
                firstFrameArrivalMs = firstFrameArrivalMs,
                preRollFrames = preRollFrames,
                sessionThreadPriority = sessionThreadPriority,
                sessionWorkerNicePriority = sessionWorkerNicePriority,
                workerTidHandshakeWaitMs = workerTidHandshakeWaitMs,
                wakeLockHeld = wakeLock?.isHeld == true,
                setCurSucceeded = this@PacedStreamingSession.setCurSucceeded,
                setCurResultCode = this@PacedStreamingSession.setCurResultCode,
                selectorControlsIssued = this@PacedStreamingSession.selectorControlsIssued,
                selectorControlsFailed = this@PacedStreamingSession.selectorControlsFailed,
                uac1RateSwitchAcceptedHz = this@PacedStreamingSession.uac1RateSwitchAcceptedHz,
                clockReadbackRateHz = this@PacedStreamingSession.clockReadbackRateHz,
                clockReadbackMatch = this@PacedStreamingSession.clockReadbackRateHz?.let { it == spec.sampleRateHz },
                clockValidPollResult = this@PacedStreamingSession.clockValidPollResult,
                clockValidPollElapsedMs = this@PacedStreamingSession.clockValidPollElapsedMs,
                setCurWitness = this@PacedStreamingSession.setCurWitness,
                // Pipeline depth for position correction.
                // Query sink directly — transportStrategy() is a cheap atomic read.
                pipelineDepthFrames = run {
                    val nativeSink = sink as? NativeUsbByteSink ?: return@run 0L
                    if (!isReservoirStrategy) return@run 0L
                    val depthBytes = nativeSink.pipelineDepthBytes()
                    val bpf = FrameMath.bytesPerFrame(spec.channelCount, spec.subslotSize)
                    if (bpf > 0) depthBytes.toLong() / bpf else 0L
                },
                isReservoirStrategy = isReservoirStrategy,
                integrity = integrity,
            ),
        )
    }

    // SET_CUR logic lives in the shared SetCurHelper (two call sites).
    // Session issues it unconditionally via the direct call above.

    /**
     * Extracted for testability: returns true when a failing selector SET_CUR
     * should cause session abort. Mirrors the REQUIRED gate for issueSetCurSampleRate().
     *
     * REQUIRED → abort (selector failure means sample-rate SET_CUR targets wrong source).
     * OPTIONAL → continue (device likely defaults to USB clock; best-effort is safe).
     * SKIP     → never called (applyPath is guarded by the outer clockSourceId block).
     *
     * Delegates to [Companion.shouldAbortOnSelectorFailure] so tests can call the pure
     * function without constructing a full [PacedStreamingSession].
     */
    internal fun shouldAbortOnSelectorFailure(
        setCurBehavior: com.voxmachinaaudio.player.audio.device.SetCurBehavior,
    ): Boolean = Companion.shouldAbortOnSelectorFailure(setCurBehavior)


    private fun claimAudioInterfaces() {
        claimedInterfaces.clear()
        captureClaimedInterfaces.clear()
        answeringCaptureAlt = null
        answeringSessionCause = AnsweringCause.OFF
        // Claim the target Audio Streaming interface, and ONLY that, with one auxiliary exception: the
        // capture Audio Streaming interface of the answering source, claimed only when the profile carries
        // a source and the capacity rule passes at this rate (so the device's input is never held for no
        // benefit). The capture claim is tracked apart and never fails the start: a refusal only keeps the
        // answering mode off for this start.
        // Do NOT claim the Audio Control (AC) interface for the streaming session.
        // The AC interface is claimed temporarily
        // only during clock control operations, then released. Permanently claiming
        // the AC interface can interfere with device firmware state.
        val answeringSource = profile.answering as? AnsweringWitness.Source
        val resolvedAlt = answeringSource?.captureAltFor(
            spec.sampleRateHz, UsbIsoMath.packetRateHz(profile.endpointInterval, profile.usbSpeedClass))
        if (answeringSource != null && resolvedAlt == null) answeringSessionCause = AnsweringCause.CAPACITY_MISS
        val captureInterfaceId = if (resolvedAlt != null) answeringSource.captureInterface else -1
        var captureClaimFailed = false
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val isAudioStreaming = iface.interfaceClass == UsbConstants.USB_CLASS_AUDIO &&
                iface.interfaceSubclass == 0x02
            val isTargetAS = isAudioStreaming && iface.id == profile.interfaceNumber
            val isCaptureAS = isAudioStreaming && iface.id == captureInterfaceId

            if (isTargetAS || isCaptureAS) {
                val claimed = connection.claimInterface(iface, true)
                Log.i(TAG, "claimInterface: AS iface.id=${iface.id} " +
                    "alt=${iface.alternateSetting} => $claimed")
                if (isTargetAS) {
                    if (claimed) {
                        claimedInterfaces.add(i)
                    } else {
                        Log.e(TAG, "claimInterface FAILED for AS iface.id=${iface.id}")
                    }
                } else if (claimed) {
                    captureClaimedInterfaces.add(i)
                } else {
                    captureClaimFailed = true
                    Log.w(TAG, "claimInterface FAILED for capture AS iface.id=${iface.id}; answering mode stays off")
                }
            }
        }
        if (resolvedAlt != null) {
            if (captureClaimedInterfaces.isNotEmpty() && !captureClaimFailed) {
                answeringCaptureAlt = resolvedAlt
            } else {
                answeringSessionCause = AnsweringCause.CLAIM_REFUSED
            }
        }
        // Fail fast if no audio interfaces were claimed.
        // Without a claimed interface, URB submission will fail immediately.
        // Better to surface a clear error than limp to starvation timeout.
        if (claimedInterfaces.isEmpty()) {
            throw IllegalStateException(
                "USB claim interface failed: no audio streaming interfaces claimed " +
                    "(iface=${profile.interfaceNumber}, alt=${profile.alternateSetting})"
            )
        }
    }

    private fun releaseClaimedInterfaces() {
        // V2 contract: native transport must be fully shut down before releasing
        // interfaces. Releasing while URBs are in flight is undefined behavior.
        if (!sinkClosed && (claimedInterfaces.isNotEmpty() || captureClaimedInterfaces.isNotEmpty())) {
            Log.e(TAG, "CONTRACT VIOLATION: releaseClaimedInterfaces() called before sink.close(). " +
                "Native transport may still hold URBs. Proceeding to avoid interface leak.")
        }
        for (i in claimedInterfaces + captureClaimedInterfaces) {
            try {
                val iface = device.getInterface(i)
                connection.releaseInterface(iface)
                Log.i(TAG, "releaseInterface: iface.id=${iface.id}")
            } catch (e: Exception) {
                Log.w(TAG, "releaseInterface failed for index $i: ${e.message}")
            }
        }
        claimedInterfaces.clear()
        captureClaimedInterfaces.clear()
        answeringCaptureAlt = null
    }

    private fun emptyTransportDiag() = TransportDiagnostics()
}
