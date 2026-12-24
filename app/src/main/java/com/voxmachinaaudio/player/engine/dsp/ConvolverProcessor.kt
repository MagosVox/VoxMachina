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

package com.voxmachinaaudio.player.engine.dsp

import android.util.Log
import com.voxmachinaaudio.player.common.CrossfadeForm
import com.voxmachinaaudio.player.common.InputRing
import com.voxmachinaaudio.player.common.StageCrossfader
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray

/**
 * Partitioned-overlap convolver wrapping the native convolution engine.
 *
 * The IR is baked in at construction time, and thereafter replaced by a WARM FLIP (arch.DSP.2): [prepareFlip] builds a second native state for the new IR off every lock, [commitFlip]
 * publishes it, and the pacing thread WARMS it from the input-history ring (the FDL filled by forward transforms), catches it
 * up on the frames that arrived since, and crossfades the old room into the new one through the stage crossfader, the very
 * machinery of [EqProcessor]'s flip. The new room is never switched in at a block boundary: that step would be broadband
 * (a different kernel against the same input history), so the swap is a window of [StageCrossfader] (4 x the tail, clamped
 * to 10-150 ms, after the incoming prime has drained). A flip with too little history is a DECLARED cold start
 * ([warmFellCold]). Master-enable transitions are the same window with one form dry: a fresh
 * processor enters with a DECLARED cold fade-in from dry ([declareColdFadeIn]); a turned-off one fades to dry and then
 * RETIRES through its owner ([beginFadeOut], [isRetireDue]): the owner nulls the provider fields, republishes the chain
 * and destroys the native handle deferred, off the pacing thread. On native construction failure the owner's catch
 * block calls `forceStructuralConfigStale` (fail-safe), routing the next track boundary
 * through TRANSPORT_CYCLE for cold-start recovery. The hot path itself stays atomic-free: edge adoption happens on
 * the pacing thread inside [process], under the same [nativeCallLock] that already serializes it. A window can only
 * advance on the pacing thread: if the session ends inside one, the owner calls [abandonWindow].
 *
 * **Block-size rebuffering layer:** the native
 * `convolver_process` requires `frames == blockSize` exactly (it logs an
 * error and returns early on any mismatch). The float producer thread,
 * however, sends cadence-derived chunks (~10ms = 480 frames at 48 kHz, 441
 * at 44.1 kHz, 3840 at 384 kHz, etc.) — none of which match the convolver's
 * fixed power-of-two block size. Without rebuffering, every native call
 * was rejected and the convolver silently no-op'd, passing audio through
 * unchanged while the pipeline card claimed it was active.
 *
 * The rebuffering layer accepts arbitrary frame counts at the [process]
 * boundary and translates them into fixed-size native blocks via:
 *   - **Input accumulator**: collects incoming frames until one full
 *     `blockSize` block is available, then triggers a native call.
 *   - **Output ring**: buffers processed samples awaiting delivery to the
 *     caller, pre-filled with one block of zeros so the very first call
 *     can deliver clean output without waiting for the accumulator to fill.
 * Each native state owns its own layer ([WetForm]): during a flip the two forms run side by side.
 *
 * The trade-off is one block of latency (~21 ms at 48 kHz, ~5 ms at 192 kHz),
 * which is invisible because the reservoir buffers ~30 seconds of audio
 * upstream. Standard FFT-block-processor design.
 *
 * Threading contract:
 * - Constructor: any thread (cold path, allocates).
 * - [process] / [resetState]: pacing thread only (audio-thread-only on the
 *   native side, matches `convolver.h`'s doctrine).
 * - [destroy]: any thread.
 * - Diagnostic accessors: any thread, read-only.
 *
 * BIT_PERFECT exclusion: this processor is never instantiated under
 * BIT_PERFECT — same gating as [EqProcessor]. Enforced at SessionFactory
 * assembly AND at the UI layer (the master enable switch
 * is gated under BIT_PERFECT). Convolver is on or
 * off — there is no bypass state.
 *
 * No JVM fallback path: unlike [EqProcessor], the convolver is not
 * reimplemented in pure Kotlin for unit tests. JVM tests cover the surrounding
 * Kotlin layer (config, persistence, classifier, fidelity, RenderTruth); the
 * JNI bridge itself is exercised by an instrumented test on hardware via
 * `ConvolverBridgeInstrumentedTest`.
 *
 * Frame count preserved (charter.C2) — processing is strictly in-place.
 */
class ConvolverProcessor internal constructor(
    private val sampleRateHz: Int,
    private val channelCount: Int,
    private val blockSize: Int,
    ir: ConvolverIr,
    /** The native operations: the bridge in production, a fake in a JVM test that drives the real edge state machine. */
    private val ops: ConvolverNativeOps,
) {
    /** Production constructor. */
    constructor(sampleRateHz: Int, channelCount: Int, blockSize: Int, ir: ConvolverIr) :
        this(sampleRateHz, channelCount, blockSize, ir, NativeConvolverOps)

    init {
        ops.ensureLoaded()
        require(ir.finalRateHz == sampleRateHz) {
            "the IR's final rate (${ir.finalRateHz} Hz) must be the processor's rate ($sampleRateHz Hz): the kernel is fitted before it is built"
        }
        require(blockSize >= MIN_BLOCK_SIZE && (blockSize and (blockSize - 1)) == 0) {
            "blockSize must be a power of 2 >= $MIN_BLOCK_SIZE: $blockSize"
        }
        require(channelCount in 1..2) { "channelCount must be 1 or 2: $channelCount" }
    }

    /** Floats per native block (= blockSize × channelCount). */
    private val blockSamples: Int = blockSize * channelCount

    // Native-handle lifecycle is serialized by [nativeCallLock]: every JNI entry point
    // (process/resetState/partitionCount) and [destroy] acquire the lock before
    // snapshotting the handle. This structurally closes the use-after-free TOCTOU window
    // between nativeHandle.get() and the JNI call — destroy() cannot free the native object
    // while any entry point holds the lock, and entries cannot run with a freed handle because
    // destroy() zeroes nativeHandle while holding the same lock. The AtomicLong wrapping is
    // retained for visibility and because destroy()'s getAndSet(0L) keeps the single-winner
    // property if concurrent destroy() calls ever reach here (belt to the suspender).
    // The DspChainManager 500ms deferred-destroy on convolver hot-swap is retained as belt-and-suspenders;
    // this lock is the primary UAF mitigation.
    private val nativeCallLock = Any()
    private val nativeHandle = AtomicLong(
        ops.create(
            sampleRateHz, channelCount, blockSize,
            ir.samples, ir.taps, ir.channels,
        )
    )

    init {
        check(nativeHandle.get() != 0L) {
            "convolver_create returned null — check logcat tag \"Convolver\" for the" +
                " native error (rate=$sampleRateHz ch=$channelCount block=$blockSize" +
                " irTaps=${ir.taps} irCh=${ir.channels})"
        }
    }

    // The IR descriptors are diagnostic caches: ONE immutable snapshot, set at construction and again at every flip COMMIT
    // (never at request), so a reader on any thread sees one kernel's facts whole, never a mix of two.

    /**
     * The committed kernel's facts, published as one unit. [fileFrames] is the per-channel frame count of the FILE (before
     * resample and cap), the fact that states a cut; [sourceRateHz] is the file's own rate and [finalRateHz] the rate the
     * kept kernel plays at. [partitions] and [peakGain] are the kernel's own native figures, read from its handle and carried
     * (the partition count is never derived): native's partition count is (taps + seg_len - 1) / seg_len with
     * seg_len = fft_size - block_size and fft_size = max(2 * block, 1024). [peakGain]'s Hz is the handle's fraction of the
     * rate times this processor's own sample rate. [ir] is the committed kernel's own IR (the one the box states, via
     * [DspChainManager.roomIrFlow]).
     */
    internal data class CommittedIrFacts(
        val displayName: String,
        val taps: Int,
        val channels: Int,
        val fileFrames: Int,
        val sourceRateHz: Int,
        val finalRateHz: Int,
        val partitions: Int,
        val peakGain: PeakGain,
        val ir: ConvolverIr,
    )

    private fun factsOf(ir: ConvolverIr, partitions: Int, peakGain: PeakGain) = CommittedIrFacts(
        displayName = ir.displayName,
        taps = ir.taps,
        channels = ir.channels,
        fileFrames = ir.rawSamples.size / ir.channels,
        sourceRateHz = ir.originalRateHz,
        finalRateHz = ir.finalRateHz,
        partitions = partitions,
        peakGain = peakGain,
        ir = ir,
    )

    /** The peak gain of [handle]'s kernel: its dB, and its frequency (the native fraction times this processor's rate; null when silent). */
    private fun peakGainOf(handle: Long): PeakGain {
        val db = ops.peakIrGainDb(handle)
        val fraction = ops.peakIrFrequencyFraction(handle)
        return PeakGain(db, if (db.isFinite() && fraction.isFinite()) fraction * sampleRateHz else null)
    }

    /**
     * The committed kernel's facts: written at construction (a field initializer, safe by publication of the finished
     * processor) and at [commitFlip] under [nativeCallLock]; read lock-free through this one volatile reference.
     */
    @Volatile internal var committedIrFacts: CommittedIrFacts = nativeHandle.get().let { factsOf(ir, ops.partitionCount(it), peakGainOf(it)) }
        private set

    /** IR display name of the committed kernel, surfaced for diagnostics. */
    val irDisplayName: String get() = committedIrFacts.displayName

    /** Per-channel IR length of the committed kernel. */
    val irTaps: Int get() = committedIrFacts.taps

    /** IR channel count of the committed kernel. */
    val irChannels: Int get() = committedIrFacts.channels

    /** Per-channel frame count of the committed kernel's FILE (before resample and cap), the fact that states a cut. */
    val irFileFrames: Int get() = committedIrFacts.fileFrames

    /** Source WAV sample rate before the resample pass of the committed kernel. */
    val irSourceRateHz: Int get() = committedIrFacts.sourceRateHz

    /** The rate the committed kernel plays at (the session rate it was fitted to). */
    val irFinalRateHz: Int get() = committedIrFacts.finalRateHz

    // Pacing thread is the sole caller of [process] and [resetState]; the rebuffering state
    // itself (inputAccum/outputRing) therefore needs no dedicated synchronization. The
    // [nativeCallLock] that wraps these methods serializes them against [destroy] on the
    // native-handle axis — incidentally it also serializes the rebuffering state access, but
    // that is belt (single-caller by contract) not suspender.

    /**
     * One native convolver state with its OWN rebuffering layer, as a [CrossfadeForm]. Allocated off the pacing thread (the
     * primary at construction, an incoming form in [prepareFlip]). [drained] counts input frames already replayed through it
     * (the warm catch-up), so [primeFrames] is the pre-roll still to drain: the whole block for a cold form, 0 once a catch-up
     * replayed a block or more.
     */
    internal inner class WetForm(val handle: Long) : CrossfadeForm {
        /** Input accumulator: collects incoming samples until one full native block is available. */
        val inputAccum = FloatArray(blockSamples)
        var inputAccumFill = 0

        /**
         * Output ring buffer: holds processed samples awaiting delivery. Sized
         * generously to absorb the largest plausible incoming chunk (~7680 frames
         * at 768 kHz) plus one block of pre-fill latency (1024 frames). With the
         * worst-case stereo signal that's ~17 KB; we use 65536 samples (256 KB)
         * for safety. Negligible memory cost.
         */
        val outputRing = FloatArray(REBUFFER_RING_SAMPLES)
        var outputHead = 0
        var outputCount = blockSamples  // pre-filled with one full block of zeros (the array is zero): the latency contract, ~21 ms at 48 kHz, invisible behind the reservoir

        var drained = 0

        /** The frame of this form's IR peak: where the room's direct sound lands. Set off the pacing thread. */
        var peakFrame = 0

        /** Back to the freshly constructed layer: no partial block, one block of zeros in the ring (a seek, a cold restart). */
        fun resetRebuffer() {
            inputAccumFill = 0
            outputHead = 0
            outputCount = blockSamples
            java.util.Arrays.fill(outputRing, 0, blockSamples, 0f)
        }

        override fun processInPlace(buf: FloatArray, frames: Int) = processWet(this, buf, frames)

        /** The wet form's delay is the rebuffering block. */
        override val tailFrames: Int get() = blockSize

        /** A cold wet form emits its pre-filled block of zeros first: the window holds a = 0 until it has drained. */
        override val primeFrames: Int get() = maxOf(0, blockSize - drained)
    }

    // The room is either present or absent; its edges are on/off (one form is the dry input) and, for a live IR change, a FLIP
    // between two wet forms: the OUTGOING form keeps the live native state, the INCOMING one is a second native
    // state built off-lock with the new IR, warmed from the input history, then caught up, then crossfaded in. Edge state is
    // pacing-thread state guarded by nativeCallLock (process runs under it); the scratch and the ring are allocated here and in
    // [prepareFlip], never in process.
    private enum class Edge { NONE, COLD_FADE_IN, FADE_OUT, FLIP }
    private enum class Phase { IDLE, WARMING, CATCHUP, WINDOW }

    private var primary: WetForm = WetForm(nativeHandle.get()).also { it.peakFrame = peakFrameOf(ir) }
    private var incoming: WetForm? = null
    private var incomingTaps = 0

    /** The taps of the form that is PLAYING (the primary): set at construction and when a window promotes the incoming form. [committedIrFacts] runs ahead of it at commit. */
    @Volatile private var primaryTaps: Int = ir.taps
    private var warmSnapshot: FloatArray? = null
    private var warmSnapshotFrames = 0
    private var replayCursor = 0L

    /** The pacing-thread-only INPUT history, allocated at construction (off the pacing thread) so the first flip warms from real history. */
    private val ring = InputRing(ROOM_HISTORY_FRAMES, channelCount)

    private val crossfader = StageCrossfader(channelCount, sampleRateHz)
    private var pendingEdge = Edge.NONE
    private var activeEdge = Edge.NONE
    private var phase = Phase.IDLE

    /** A cold window that is due but HELD because the end-of-stream tail is armed (arch.DSP.1(c)(v)): begins on disarm. */
    private var heldCold = false

    /** Old primary states completed flips gave up: destroyed by [reapRetiredForms] OFF the pacing thread; [bury] never overwrites a live handle. */
    private val graveyard = AtomicLongArray(GRAVEYARD_SLOTS)
    @Volatile private var tailArmed = false
    @Volatile private var busy = false
    @Volatile private var fadingOut = false

    /** True once the fade to dry has completed: the processor is dry pass-through awaiting retirement by its owner. */
    @Volatile var isRetireDue: Boolean = false
        private set

    /** True when a flip's warm-up could not be completed lawfully and it ran cold (declared; the owner logs it). */
    @Volatile var warmFellCold: Boolean = false
        private set

    /** True from a fade request until the window ends (or retirement): further edits WAIT. */
    val isBusy: Boolean get() = busy

    /** True once a fade to dry has been requested. */
    val isFadingOut: Boolean get() = fadingOut

    /** True after [destroy]. */
    val isDestroyed: Boolean get() = nativeHandle.get() == 0L

    /**
     * Process [frames] frames of audio in place. Any frame count is accepted —
     * the rebuffering layer absorbs the impedance mismatch between the
     * cadence-derived chunk size and the convolver's fixed native block size.
     *
     * @param buffer Interleaved float32 buffer of length `frames * channelCount`.
     */
    fun process(buffer: FloatArray, frames: Int) {
        if (frames <= 0) return
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L) return
            // The INPUT history is recorded before any in-place processing; the incoming form is warmed from it.
            ring.append(buffer, frames)
            if (isRetireDue) return  // the dry successor is installed: input passes untouched until the owner retires us
            if (phase == Phase.IDLE && pendingEdge != Edge.NONE && !tailArmed) startEdge()
            when (phase) {
                Phase.IDLE -> processWet(primary, buffer, frames)
                Phase.WARMING -> {
                    processWet(primary, buffer, frames)
                    advanceWarm(frames)
                }
                Phase.CATCHUP -> {
                    processWet(primary, buffer, frames)
                    advanceCatchUp(frames)
                }
                Phase.WINDOW -> if (crossfader.process(buffer, frames)) completeEdge()
            }
        }
    }

    /** The wet path of one form: the rebuffering layer around its native convolver. Caller holds [nativeCallLock]. */
    private fun processWet(form: WetForm, buffer: FloatArray, frames: Int) {
        val samples = frames * channelCount

        // Step A: push input into the accumulator. Whenever the accumulator
        // fills to one full native block, fire the native convolver and append
        // the result to the output ring. The native call is in-place on the
        // accumulator buffer (the convolver overwrites its input on return).
        var i = 0
        while (i < samples) {
            val toCopy = minOf(samples - i, blockSamples - form.inputAccumFill)
            System.arraycopy(buffer, i, form.inputAccum, form.inputAccumFill, toCopy)
            form.inputAccumFill += toCopy
            i += toCopy

            if (form.inputAccumFill == blockSamples) {
                ops.process(form.handle, form.inputAccum, blockSize)
                appendToOutputRing(form, form.inputAccum, blockSamples)
                form.inputAccumFill = 0
            }
        }

        // Step B: drain `samples` floats from the output ring back into the
        // caller's buffer. The pre-fill guarantees the ring always has enough
        // samples for the drain (proven by induction: ring starts with one
        // block, and each call adds at least as many samples to the ring as it
        // drains, since the input goes through the accumulator that produces
        // exactly one block of output per block of input).
        drainOutputRing(form, buffer, samples)
    }

    private fun startEdge() {
        val edge = pendingEdge
        pendingEdge = Edge.NONE
        activeEdge = edge
        when (edge) {
            Edge.COLD_FADE_IN -> { crossfader.begin(null, primary); phase = Phase.WINDOW }
            Edge.FADE_OUT -> { crossfader.begin(primary, null); phase = Phase.WINDOW }
            Edge.FLIP -> beginFlip()
            Edge.NONE -> {}
        }
    }

    /**
     * A flip WARMS the incoming form from the ring's history first (the native FDL fill, bounded per read), with a FULL
     * kernel's worth of real history or a DECLARED cold start; then the one catch-up; then the window. The incoming form's
     * block grid starts where the snapshot ends, so the warm is exact.
     */
    private fun beginFlip() {
        val inc = incoming
        if (inc == null) { activeEdge = Edge.NONE; busy = false; return }
        val snap = warmSnapshot
        warmFellCold = false  // per flip
        heldCold = false
        // Warm only with a FULL kernel's worth of real history; a shorter ring is a declared cold start.
        if (snap != null && ring.end - ring.start >= incomingTaps) {
            val cap = snap.size / channelCount
            warmSnapshotFrames = ring.copyTo(maxOf(ring.start, ring.end - cap), snap, cap)
            replayCursor = ring.end
            phase = Phase.WARMING
        } else {
            warmFellCold = true  // declared cold: less input history than the new room's taps
            crossfader.begin(primary, inc)
            phase = Phase.WINDOW
        }
    }

    private fun advanceWarm(frames: Int) {
        val inc = incoming ?: return
        val snap = warmSnapshot ?: return
        val remaining = ops.warmFromHistory(inc.handle, snap, warmSnapshotFrames, WARM_UNITS_PER_READ)
        if (remaining < 0) { startColdWindow(inc); return }
        if (remaining == 0) phase = Phase.CATCHUP
    }

    /** Replays the frames that arrived since the warm snapshot through the incoming form (output discarded), bounded per read. */
    private fun advanceCatchUp(frames: Int) {
        val inc = incoming ?: return
        if (heldCold) {
            if (!tailArmed) { heldCold = false; crossfader.begin(primary, inc); phase = Phase.WINDOW }
            return
        }
        if (replayCursor < ring.start) { startColdWindow(inc); return }
        val scratch = crossfader.scratch
        var budget = frames * CATCHUP_READS
        while (replayCursor < ring.end && budget > 0) {
            val got = ring.copyTo(replayCursor, scratch, minOf(budget, crossfader.sliceFrames))
            if (got <= 0) break
            processWet(inc, scratch, got)  // output discarded: the form only advances its history
            inc.drained += got  // the incoming prime drains while history replays; the window's hold covers any rest
            replayCursor += got
            budget -= got
        }
        // Caught up. While the tail is armed no window begins: the incoming stays held (replay keeps it in step) and the
        // primary drains the tail alone; the window begins on the first read after disarm (arch.DSP.1(c)(v)).
        if (replayCursor >= ring.end && !tailArmed) {
            crossfader.begin(primary, inc)
            phase = Phase.WINDOW
        }
    }

    private fun startColdWindow(inc: WetForm) {
        ops.reset(inc.handle)
        inc.resetRebuffer()
        inc.drained = 0  // the reset re-primes the state: a stale count would shorten the hold and leak prime zeros into the ramp
        warmFellCold = true
        if (tailArmed) {
            heldCold = true  // the window is due but held; advanceCatchUp begins it on disarm
            phase = Phase.CATCHUP
        } else {
            crossfader.begin(primary, inc)
            phase = Phase.WINDOW
        }
    }

    private fun completeEdge() {
        val edge = activeEdge
        phase = Phase.IDLE
        activeEdge = Edge.NONE
        when (edge) {
            Edge.FADE_OUT -> isRetireDue = true  // busy stays up until the owner retires us
            Edge.FLIP -> { promoteIncoming(); busy = false }
            else -> busy = false
        }
    }

    /** The incoming state becomes the primary; the old primary goes to the graveyard (destroyed off the pacing thread). */
    private fun promoteIncoming() {
        val inc = incoming ?: return
        val old = nativeHandle.getAndSet(inc.handle)
        primary = inc
        primaryTaps = incomingTaps
        incoming = null
        warmSnapshot = null
        if (old != 0L) bury(old)
    }

    /**
     * Park an old primary state for [reapRetiredForms] (pacing thread, under the lock: no allocation, no native free). It fills an EMPTY
     * slot; with every slot taken (unreachable: a flip needs a prepare, which reaps, and a window the owner's watcher reaps after)
     * the state is freed here rather than ever overwriting a live handle.
     */
    private fun bury(old: Long) {
        for (i in 0 until GRAVEYARD_SLOTS) if (graveyard.compareAndSet(i, 0L, old)) return
        ops.destroy(old)
    }

    /** A seek (or an abandoned window): end the window now and install the successor cold (a dry successor retires at once). */
    private fun endEdgeCold() {
        crossfader.end()
        heldCold = false
        val edge = if (phase != Phase.IDLE) activeEdge else pendingEdge
        phase = Phase.IDLE
        pendingEdge = Edge.NONE
        activeEdge = Edge.NONE
        when (edge) {
            Edge.FADE_OUT -> isRetireDue = true
            Edge.FLIP -> {
                incoming?.let { ops.reset(it.handle); it.resetRebuffer(); it.drained = 0 }
                promoteIncoming()
                busy = false
            }
            Edge.COLD_FADE_IN -> busy = false
            Edge.NONE -> {}
        }
    }

    /**
     * The window this processor belongs to can never advance (its session ended: only [process] on the pacing thread advances a
     * window): end it NOW, lawfully cold, the seek's rule. A fade to dry becomes retire-due, so the owner retires it; a
     * cold fade-in completes; a flip installs its incoming state (reset) and gives up the old one. Owner thread; idle if no window runs.
     */
    fun abandonWindow() {
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L) return
            endEdgeCold()
        }
    }

    /**
     * Request the DECLARED cold fade-in of a freshly constructed processor (absent -> present: room on): the stage
     * enters fading in from dry; the wet form starts cold. Call before publishing the processor to the session.
     */
    fun declareColdFadeIn() {
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L) return
            pendingEdge = Edge.COLD_FADE_IN
            busy = true
        }
    }

    /**
     * Request the fade to dry (room off, room policy retire). The stage stays in the chain, fading out, until the
     * window ends; then [isRetireDue] is raised and the OWNER retires it. False when destroyed or a window is running.
     */
    fun beginFadeOut(): Boolean {
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L || busy) return false
            pendingEdge = Edge.FADE_OUT
            busy = true
            fadingOut = true
        }
        return true
    }

    /** The end-of-stream tail is armed: no edge is installed until it is disarmed. */
    fun holdEdges(held: Boolean) {
        tailArmed = held
    }


    /** A second native state for a new IR, built off-lock by [prepareFlip]; the owner keys it, then commits or discards it. */
    internal class PreparedFlip(
        val handle: Long,
        val ir: ConvolverIr,
        internal val form: WetForm,
        internal val warmSnapshot: FloatArray,
        /** The incoming kernel's own partition count, read from its valid handle at prepare. */
        val partitions: Int,
        /** The incoming kernel's measured peak gain and its Hz, read from its own valid handle at prepare. */
        val peakGain: PeakGain,
    )

    /**
     * Build the incoming state for [newIr] (the IR's double-double spectra for this processor's rate, block and channels) and
     * its rebuffering layer and warm snapshot, OFF every live lock. Any thread but the pacing thread. Null when the native side
     * refuses (non-finite input, failure).
     */
    internal fun prepareFlip(newIr: ConvolverIr): PreparedFlip? {
        if (isDestroyed) return null
        require(newIr.finalRateHz == sampleRateHz) {
            "the IR's final rate (${newIr.finalRateHz} Hz) must be the processor's rate ($sampleRateHz Hz): the kernel is fitted before it is built"
        }
        reapRetiredForms()
        val handle = ops.create(sampleRateHz, channelCount, blockSize, newIr.samples, newIr.taps, newIr.channels)
        if (handle == 0L) return null
        // The handle is private to this call until commit or discard: no lock needed to read its figure.
        return PreparedFlip(
            handle, newIr, WetForm(handle).also { it.peakFrame = peakFrameOf(newIr) }, FloatArray(ROOM_HISTORY_FRAMES * channelCount),
            ops.partitionCount(handle), peakGainOf(handle),
        )
    }

    /**
     * Publish a prepared incoming state for the pacing thread to adopt (it warms, catches up and crossfades; nothing is
     * switched here). The OWNER calls this under its hot-swap lock after its key check. True: committed; the diagnostic caches
     * (IR name, taps, channels, file frames, source and final rate) are set HERE, as one snapshot, at commit. False: refused (a window is running, destroyed); the
     * caller still owns [prepared] and discards it.
     */
    internal fun commitFlip(prepared: PreparedFlip): Boolean {
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L || busy) return false
            incoming = prepared.form
            incomingTaps = prepared.ir.taps
            warmSnapshot = prepared.warmSnapshot
            pendingEdge = Edge.FLIP
            busy = true
            committedIrFacts = factsOf(prepared.ir, prepared.partitions, prepared.peakGain)
        }
        return true
    }

    /** Release a prepared incoming state that was not committed (stale, refused). Never on the audio thread. */
    internal fun discardFlip(prepared: PreparedFlip) {
        ops.destroy(prepared.handle)
    }

    /** Destroy the old primary state a completed flip gave up. The owner polls this; never called on the pacing thread. */
    fun reapRetiredForms() {
        // getAndSet per slot: each handle is taken by exactly one reaper (the owner's watcher, prepareFlip, destroy).
        for (i in 0 until GRAVEYARD_SLOTS) {
            val old = graveyard.getAndSet(i, 0L)
            if (old != 0L) ops.destroy(old)  // never on the pacing thread, and never under its lock
        }
    }

    /**
     * Clear the FDL + overlap state AND the rebuffering layer. Called on seek
     * by the pacing loop — pre-seek samples in the accumulator and the output
     * ring should not bleed into post-seek audio.
     */
    fun resetState() {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return
            // Clear native FDL + time-domain overlap, the input accumulator (pre-seek partial-block samples must not be
            // processed against post-seek audio) and the output ring (drained and re-prefilled with one block of zeros to
            // restore the latency contract): the primary first, while it is still the primary.
            ops.reset(handle)
            primary.resetRebuffer()
            primary.drained = 0  // re-primed by the reset
            // A seek ends any window and installs the successor cold (lawful): a dry successor retires at once.
            endEdgeCold()
            ring.clear()
        }
    }

    /**
     * End-of-stream tail: the frames of room still owed after the last input frame. The rebuffering layer delays the stream by
     * one native block (the output ring is pre-filled with [blockSize] frames of zeros), and the kernel's last nonzero output
     * sits taps - 1 frames after the last input, so the tail is block + taps - 1 of the form that is playing. Feeding this many
     * zero frames through [process] plays the decay out whole. During a window it is the larger of the outgoing and incoming
     * rooms. 0 after [destroy], and 0 once the fade to dry has completed (the stage is then dry pass-through). This is the
     * processor's figure; [WetForm.tailFrames] stays the one-block latency the stage crossfader reads.
     *
     * PRECONDITION: read on the pacing thread (the thread that runs [process]); it takes no lock. [phase] and [incomingTaps]
     * are pacing-thread state guarded by [nativeCallLock]: [phase] is written on that thread ([process], the seek's
     * [resetState]) and by [destroy], which first zeroes the volatile [nativeHandle] this getter checks; and
     * [incomingTaps] is written by [commitFlip] under the lock before the pacing thread can enter [Phase.WINDOW] (also under
     * the lock), so a pacing-thread read sees the taps of the window it reads. [nativeHandle], [isRetireDue] and [primaryTaps]
     * are volatile. A read from any other thread may see a stale [phase] or [incomingTaps].
     */
    val tailFrames: Int
        get() {
            if (nativeHandle.get() == 0L || isRetireDue) return 0
            val taps = if (phase == Phase.WINDOW) maxOf(primaryTaps, incomingTaps) else primaryTaps
            return blockSize + taps - 1
        }

    /**
     * Frames the playing room delays the stream by: the rebuffering block plus its kernel's peak. 0 after [destroy] and
     * once the fade to dry has completed. Pacing thread.
     */
    val delayFrames: Int
        get() = if (nativeHandle.get() == 0L || isRetireDue) 0 else blockSize + primary.peakFrame

    /** The frame holding the largest sample of [ir], over all its channels. Never called on the pacing thread. */
    private fun peakFrameOf(ir: ConvolverIr): Int {
        var best = 0
        var peak = 0f
        for (i in ir.samples.indices) {
            val level = kotlin.math.abs(ir.samples[i])
            if (level > peak) {
                peak = level
                best = i
            }
        }
        return best / ir.channels.coerceAtLeast(1)
    }

    /** Idempotent destroy. Subsequent calls and any in-flight [process] are no-ops. */
    fun destroy() {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                ops.destroy(handle)
            }
            incoming?.let { ops.destroy(it.handle) }
            incoming = null
            for (i in 0 until GRAVEYARD_SLOTS) {
                val old = graveyard.getAndSet(i, 0L)
                if (old != 0L) ops.destroy(old)
            }
            pendingEdge = Edge.NONE
            phase = Phase.IDLE
        }
    }

    /**
     * The partition count of the PLAYING native state (0 after destroy), as native counts it: (taps + seg_len - 1) / seg_len with
     * seg_len = fft_size - block_size and fft_size = max(2 * block, 1024). That equals ceil(taps / blockSize) at the shipped block
     * (1024) and is not that below 512. During a flip it is still the outgoing state's; the committed kernel's count is
     * [CommittedIrFacts.partitions].
     */
    fun partitionCount(): Int {
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L) return 0
            return ops.partitionCount(handle)
        }
    }


    /**
     * Append [count] floats from [src] to [form]'s output ring. Caller guarantees
     * the ring has enough space — sized to hold `blockSize + maxChunkSize`
     * worst-case, which the engine's chunk sizing never exceeds.
     */
    private fun appendToOutputRing(form: WetForm, src: FloatArray, count: Int) {
        val ringBuf = form.outputRing
        var srcIdx = 0
        var ringTail = (form.outputHead + form.outputCount) % ringBuf.size
        var remaining = count
        while (remaining > 0) {
            val contiguous = minOf(remaining, ringBuf.size - ringTail)
            System.arraycopy(src, srcIdx, ringBuf, ringTail, contiguous)
            srcIdx += contiguous
            ringTail = (ringTail + contiguous) % ringBuf.size
            remaining -= contiguous
        }
        form.outputCount += count
        if (form.outputCount > ringBuf.size) {
            // Sizing bug — ring is too small for the chunk size in use. Should
            // never happen with REBUFFER_RING_SAMPLES sized for the worst case.
            Log.e(TAG, "Output ring overflow: count=${form.outputCount} > size=${ringBuf.size}")
            form.outputCount = ringBuf.size
        }
    }

    /**
     * Drain [count] floats from [form]'s output ring into [dst] starting at index 0.
     * If the ring is short on samples (shouldn't happen with the prefill), pads
     * with zeros so the caller still gets a full buffer and logs a warning.
     */
    private fun drainOutputRing(form: WetForm, dst: FloatArray, count: Int) {
        val ringBuf = form.outputRing
        val available = minOf(count, form.outputCount)
        var dstIdx = 0
        var remaining = available
        while (remaining > 0) {
            val contiguous = minOf(remaining, ringBuf.size - form.outputHead)
            System.arraycopy(ringBuf, form.outputHead, dst, dstIdx, contiguous)
            dstIdx += contiguous
            form.outputHead = (form.outputHead + contiguous) % ringBuf.size
            remaining -= contiguous
        }
        form.outputCount -= available
        if (available < count) {
            for (j in available until count) dst[dstIdx++] = 0f
            Log.w(TAG, "Output ring underflow: requested=$count available=$available, padded with zeros")
        }
    }

    companion object {
        private const val TAG = "ConvolverProcessor"

        /** Minimum block size, matches `convolver.cpp:kMinBlockSize`. */
        const val MIN_BLOCK_SIZE = 16

        /** Default block size — ~21ms at 48 kHz. */
        const val DEFAULT_BLOCK_SIZE = 1024

        /**
         * The room's input-history ring and flip snapshot, in frames: the room's highest ceiling ([ROOM_TAPS_TOP], 131,072
         * taps) plus 4,096 of slack for a partial block. Fixed: it does not follow the current taps or the rate, so a flip to a
         * longer room warms from a whole history. About 1 MB stereo. The EQ's own ring is its own literal.
         */
        internal const val ROOM_HISTORY_FRAMES = ROOM_TAPS_TOP + 4_096

        /**
         * Output ring buffer capacity in samples. Sized to absorb the largest
         * plausible incoming chunk (~7680 frames stereo at 768 kHz / 1 ms
         * packets) plus one block of pre-fill latency, with generous safety
         * margin. 65536 samples = 256 KB per session, negligible.
         */
        private const val REBUFFER_RING_SAMPLES = 65536

        /** Partition transforms the warm fill may spend in ONE [process] call (the arch.DSP.1(a)(iii) bounded-per-read idiom; the EQ's budget). */
        private const val WARM_UNITS_PER_READ = 16

        /** The catch-up replay's budget, in multiples of the read's own frame count (so it converges on the live stream). */
        private const val CATCHUP_READS = 2

        /** Slots in the graveyard of retired native states (see [graveyard]). */
        private const val GRAVEYARD_SLOTS = 4
    }
}
