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

import com.voxmachinaaudio.player.audio.NativeEqBridge
import com.voxmachinaaudio.player.common.CrossfadeForm
import com.voxmachinaaudio.player.common.InputRing
import com.voxmachinaaudio.player.common.StageCrossfader
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.abs
import kotlin.math.pow

/**
 * Equalizer processor — graphic-mode FIR convolution, parametric-mode biquad cascade.
 * Mode-aware native engine; single handle with internal mode select.
 *
 * Production: delegates to native C++ engine which hosts both
 * sub-engines:
 *   - GRAPHIC: minimum-phase FIR synthesized from the band table
 *     (FIR-by-frequency-sampling matching EqualizerAPO),
 *     processed via a dedicated partitioned-overlap-save convolver instance owned
 *     by the EQ engine — NOT shared with [DspStage.CONVOLVER]'s instance (arch.DSP.3).
 *   - PARAMETRIC: biquad cascade in double precision (Audio EQ Cookbook, Direct Form II
 *     Transposed; vectorised for stereo).
 *
 * Mode selection is plumbed through [configure] and is part of the engine's
 * configure-time snapshot. A mode-flip is a configure call, not destroy/recreate;
 * inactive engine state is reset on switch.
 *
 * JVM tests: falls back to pure Kotlin biquad when native library is unavailable.
 * The Kotlin fallback covers PARAMETRIC mode only — graphic-mode FIR rendering in
 * JVM tests routes through the graphic-mode reference artifact.
 *
 * Threading contract:
 * - [configure]: any thread (atomic snapshot publish; in graphic mode, also
 *   synthesizes FIR + rebuilds convolver under native configure_mutex — kept off
 *   the audio thread)
 * - [process]: pacing thread only (reads config, owns filter state)
 * - [resetState]: pacing thread only (clears BOTH sub-engines' state)
 * - Diagnostic accessors: any thread (read-only)
 *
 * BIT_PERFECT exclusion: this processor is never instantiated under BIT_PERFECT.
 * It is absent from the pipeline, not bypassed. Enforced at SessionFactory assembly.
 *
 * Frame count preserved (charter.C2, arch.DSP.4) — processing is strictly in-place.
 * The graphic-mode FIR path uses internal block-aligned ring buffers to feed the
 * convolver in chunks of the state's FIR block (256 frames, or 1024 at sample rates
 * >= 705.6 kHz, i.e. +1.0-1.1 ms of latency at 705.6/768 kHz only: eq_fir_block_for_rate in eq_processor.h); the engine always emits
 * exactly the frame count handed in (steady-state — pre-warm phase emits silence for
 * the intrinsic block latency: 256 or 1024 frames by tier). The end-of-stream flush reads [tailFrames]: that
 * block plus the FIR's taps - 1 of ring-out; the sample rate is fixed per processor (a session at another rate builds a new one).
 */
class EqProcessor internal constructor(
    val sampleRateHz: Int,
    injectedOps: EqNativeOps?,
) {
    /** Production constructor: the native engine (or, on the JVM without the library, the Kotlin biquad fallback). */
    constructor(sampleRateHz: Int) : this(sampleRateHz, null)

    companion object {
        private const val MAX_BANDS = 31
        private const val CHANNEL_COUNT = 2
        private const val DENORMAL_THRESHOLD = 1e-20f

        /**
         * The input-history ring's capacity in frames: the longest FIR the EQ
         * builds (65,536 taps) plus slack for a partial block. A literal (65,536 + 4,096), pinned: it does not follow the
         * room's ceiling, which can reach 131,072, so the EQ's ring does not move. Allocated at EqProcessor
         * construction in any native mode (off the pacing thread, never in [process]), so the first flip warms from real history.
         */
        internal const val HISTORY_FRAMES = 65_536 + 4_096

        /** Partition transforms the warm fill may spend in ONE [process] call (the arch.DSP.1(a)(iii) bounded-per-read idiom). */
        private const val WARM_UNITS_PER_READ = 16

        /** The catch-up replay's budget, in multiples of the read's own frame count (so it converges on the live stream). */
        private const val CATCHUP_READS = 2

        /**
         * The parametric warm replay's budget, in multiples of the read's own frame count: the 31-band biquad cascade is
         * linear in frames, so one read's replay costs 4 normal reads of the cascade (the same order as the catch-up's 2).
         */
        private const val PARAMETRIC_REPLAY_READS = 4

        /** Slots in the graveyard of retired native states (see [graveyard]); each flip needs a prepare and a window, and both reap first. */
        private const val GRAVEYARD_SLOTS = 4

        /** True if native EQ library is loaded. False in JVM test environment. */
        private val libraryLoaded: Boolean = try {
            // Attempt a trivial native call to verify library is loaded.
            // UsbIsoJniBridge or NativeEqBridge init loads the .so on Android.
            // In JVM tests, this throws UnsatisfiedLinkError.
            NativeEqBridge.nativeCreate(1, 1, 48000).also {
                NativeEqBridge.nativeDestroy(it)
            }
            true
        } catch (_: UnsatisfiedLinkError) {
            false
        }
    }

    /** The native operations: the bridge in production, a fake in a JVM test that drives the real edge state machine. */
    private val ops: EqNativeOps = injectedOps ?: NativeEqOps
    private val nativeAvailable: Boolean = injectedOps != null || libraryLoaded

    // Native-handle lifecycle is serialized by [nativeCallLock]: every JNI entry point —
    // both legacy biquad-cascade entries and the mode-aware FIR-engine entries — acquires the lock before snapshotting
    // the handle. The full enumeration:
    //   - nativeConfigure (mode-aware: GRAPHIC ⇒ FIR synthesis + convolver rebuild;
    //     PARAMETRIC ⇒ biquad coefficient compute)
    //   - nativeProcess (mode dispatches inside the native engine to FIR convolution
    //     or biquad cascade)
    //   - nativeIsFlat (pre-synthesis band-table predicate, mode-blind)
    //   - nativePeakGainDb (graphic-mode reads the synthesized FIR's post-min-phase
    //     peak; parametric-mode reads the max gain among bands that do not ignore gain, high-pass/low-pass excluded)
    //   - nativeEffectivePreGainDb (mode-blind diagnostic accessor)
    //   - nativeResetState (resets BOTH biquad and FIR sub-engine state uniformly)
    //   - destroy() — also acquires the lock before nativeDestroy.
    // This structurally closes the use-after-free TOCTOU window between nativeHandle.get()
    // and the JNI call — destroy() cannot free the native object while any entry point
    // holds the lock, and entries cannot run with a freed handle because destroy() zeroes
    // nativeHandle while holding the same lock. The AtomicLong wrapping is retained for
    // visibility and because destroy()'s getAndSet(0L) keeps the single-winner property if
    // concurrent destroy() calls ever reach here (belt to the suspender). Kotlin-fallback path stays OUTSIDE the lock — it
    // touches no JNI state. `@Volatile` diagnostic fields (cachedPreampDb/cachedHeadroomDb/
    // cachedPeakGainDb) are written by both paths and read by diagnostic accessors from any
    // thread; the volatile visibility contract covers them independently of this lock.
    //
    // Two-lock governance: this is the in-instance JNI serialization lock. The
    // cross-thread destroy+recreate / coalesced-regen surface is `eqHotSwapLock` in
    // DspChainManager.kt:337 — the outer lock for sequencing rebuild events, while
    // nativeCallLock is the inner lock for sequencing JNI work within one event. The
    // Convolver stage's `convolverHotSwapLock` is NOT borrowed.
    private val nativeCallLock = Any()
    private val nativeHandle = AtomicLong(
        if (nativeAvailable) ops.create(MAX_BANDS, CHANNEL_COUNT, sampleRateHz) else 0L
    )

    // Mirrors the old EqProcessor internals. Only active when nativeAvailable == false.
    private val fallbackCoeffs = Array(MAX_BANDS) { BiquadCoefficients.UNITY }
    private val fallbackEnabled = BooleanArray(MAX_BANDS)
    private val fallbackW1 = Array(MAX_BANDS) { FloatArray(CHANNEL_COUNT) }
    private val fallbackW2 = Array(MAX_BANDS) { FloatArray(CHANNEL_COUNT) }
    private var fallbackBandCount = 0
    private var fallbackPreGainLinear = 1f
    private var fallbackPeakGainDb = 0f
    private var fallbackSmoothingRemaining = 0
    private var fallbackSmoothingBlockSize = 0
    private val fallbackCurrentCoeffs = Array(MAX_BANDS) { BiquadCoefficients.UNITY }
    @Volatile private var fallbackConfigGeneration = 0
    private var fallbackLastGeneration = -1

    @Volatile private var cachedPreampDb: Float = 0f
    @Volatile private var cachedHeadroomDb: Float = EqConfiguration.DEFAULT_HEADROOM_DB
    @Volatile private var cachedPeakGainDb: Float = 0f

    // The processor owns ONE stage in up to two forms for a window: the PRIMARY native state (nativeHandle) and, for a FLIP (any
    // graphic edit on a live session, or a graphic<->parametric change), an INCOMING native state. An edge is REQUESTED from a non-pacing thread (the declare /
    // begin / commit calls below publish under nativeCallLock) and ADOPTED by the pacing thread at the top of a
    // process() call, never while the end-of-stream tail is armed. The edge state below is pacing-thread state guarded by
    // nativeCallLock (process runs under it). Nothing here allocates on the pacing thread: the crossfader's scratch, the
    // ring and the warm snapshot are all built off it, lazily, on the first long-FIR enable.
    private enum class Edge { NONE, COLD_FADE_IN, FADE_OUT, FLIP }
    private enum class Phase { IDLE, WARMING, CATCHUP, WINDOW }

    /**
     * One native state as a [CrossfadeForm]. [drained] counts input frames already replayed through it (warm catch-up), so
     * [primeFrames] is the pre-roll still to drain: the whole tail for a cold form, 0 once catch-up replayed >= one block.
     */
    private class NativeForm(val handle: Long, private val ops: EqNativeOps) : CrossfadeForm {
        var drained = 0
        override fun processInPlace(buf: FloatArray, frames: Int) = ops.process(handle, buf, frames * CHANNEL_COUNT)
        override val tailFrames: Int get() = ops.tailFrames(handle)
        override val primeFrames: Int get() = maxOf(0, ops.tailFrames(handle) - drained)
    }

    private val edgeInitLock = Any()
    /** The pacing-thread-only INPUT history, allocated at creation in any mode (off the pacing thread) so the first flip warms from real history. */
    private val ring: InputRing? = if (nativeAvailable) InputRing(HISTORY_FRAMES, CHANNEL_COUNT) else null
    @Volatile private var crossfader: StageCrossfader? = null
    private var pendingEdge = Edge.NONE
    private var activeEdge = Edge.NONE
    private var phase = Phase.IDLE
    private var primaryForm: NativeForm? = null
    private var incomingForm: NativeForm? = null
    private var incomingGraphic = false
    private var warmSnapshot: FloatArray? = null
    private var warmSnapshotFrames = 0
    /** Frames of [warmSnapshot] already replayed through a PARAMETRIC incoming form (the graphic warm counts natively). */
    private var warmReplayed = 0
    private var replayCursor = 0L

    /** A cold window that is due but HELD because the end-of-stream tail is armed (arch.DSP.1(c)(v)): begins on disarm. */
    private var heldCold = false

    /**
     * Old primary states completed flips gave up: destroyed by [reapRetiredForms] OFF the pacing thread. A small array of
     * slots, never one: [bury] fills an EMPTY slot and never overwrites, so a second flip that completes before the first
     * was reaped cannot orphan a live native handle.
     */
    private val graveyard = AtomicLongArray(GRAVEYARD_SLOTS)
    @Volatile private var cachedMode: EqMode? = null
    @Volatile private var tailArmed = false
    @Volatile private var busy = false
    @Volatile private var fadingOut = false
    @Volatile private var destroyed = false

    /** True once the fade to dry has completed: the processor is dry pass-through awaiting retirement by its owner. */
    @Volatile var isRetireDue: Boolean = false
        private set

    /** True when a graphic warm-up could not be completed lawfully and the flip ran cold (declared; the owner logs it). */
    @Volatile var warmFellCold: Boolean = false
        private set

    /** The engine mode last committed by [configure] or [commitEdit]; null before the first configure. */
    val mode: EqMode? get() = cachedMode

    /** True from the moment an edge is committed until its window ends (or retirement): further edits WAIT. */
    val isBusy: Boolean get() = busy

    /** True once a fade to dry has been requested. */
    val isFadingOut: Boolean get() = fadingOut

    /** True after [destroy]. */
    val isDestroyed: Boolean get() = destroyed

    /** Edges run as windows only on the native engine; the JVM fallback applies every edit immediately (test double). */
    val supportsEdges: Boolean get() = nativeAvailable

    /**
     * Configure EQ bands and active engine mode.
     *
     * @param mode Engine mode. [EqMode.GRAPHIC] activates
     *             FIR convolution synthesized from the band table; [EqMode.PARAMETRIC]
     *             activates the biquad cascade. Mode-flip is a configure call, not
     *             destroy/recreate; inactive engine state is reset on switch.
     *             Defaults to PARAMETRIC for backwards-compat with the legacy single-mode
     *             call sites and JVM tests; production callers in DspChainManager pass
     *             the live [EqConfiguration.mode].
     */
    fun configure(
        bands: List<BiquadBand>,
        preampDb: Float = 0f,
        userHeadroomDb: Float = EqConfiguration.DEFAULT_HEADROOM_DB,
        mode: EqMode = EqMode.PARAMETRIC,
    ) {
        val count = bands.size.coerceAtMost(MAX_BANDS)
        cachedPreampDb = preampDb
        cachedHeadroomDb = userHeadroomDb
        cachedMode = mode

        if (nativeAvailable) {
            val frequencies = FloatArray(count) { bands[it].frequency }
            val gainsDb = FloatArray(count) { bands[it].gainDb }
            val qValues = FloatArray(count) { bands[it].q }
            val filterTypes = IntArray(count) { bands[it].type.ordinal }
            val enabled = BooleanArray(count) { bands[it].enabled }
            // Both JNI calls (nativeConfigure + nativePeakGainDb) must be inside ONE
            // synchronized block — a split would let destroy() land between them and the
            // second call would use a freed handle.
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                ops.configure(
                    handle, frequencies, gainsDb, qValues, filterTypes,
                    enabled, count, preampDb, userHeadroomDb, mode.ordinal,
                )
                cachedPeakGainDb = ops.peakGainDb(handle)
            }
        } else {
            // Kotlin fallback
            var peak = 0f
            for (i in 0 until count) {
                val band = bands[i]
                fallbackEnabled[i] = band.enabled
                fallbackCoeffs[i] = if (band.enabled) {
                    BiquadCoefficients.compute(band, sampleRateHz)
                } else BiquadCoefficients.UNITY
                // HP/LP ignore gain: their stored gain never enters the level reduction.
                if (band.enabled && !band.type.ignoresGain && band.gainDb > peak) peak = band.gainDb
            }
            for (i in count until MAX_BANDS) {
                fallbackEnabled[i] = false
                fallbackCoeffs[i] = BiquadCoefficients.UNITY
            }
            fallbackBandCount = count
            fallbackPeakGainDb = peak
            cachedPeakGainDb = peak
            val autoAtten = if (peak > 0f) -peak else 0f
            val combinedDb = preampDb + userHeadroomDb + autoAtten
            fallbackPreGainLinear = if (combinedDb != 0f) 10f.pow(combinedDb / 20f) else 1f
            fallbackConfigGeneration++
        }
    }

    fun process(buffer: FloatArray, sampleCount: Int) {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                if (ring == null && crossfader == null) {
                    ops.process(handle, buffer, sampleCount)
                } else {
                    processWithEdges(buffer, sampleCount / CHANNEL_COUNT, handle)
                }
                // Read here, under the lock this call already holds; the edges above may have promoted a new form.
                delayFrames = if (isRetireDue) 0 else ops.tailFrames(nativeHandle.get())
            }
        } else {
            processFallback(buffer, sampleCount)
        }
    }

    fun isFlat(): Boolean {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return true  // destroyed — report flat (no-op semantics)
                return ops.isFlat(handle)
            }
        }
        for (i in 0 until fallbackBandCount) {
            if (fallbackEnabled[i] && fallbackCoeffs[i] != BiquadCoefficients.UNITY) return false
        }
        return true
    }

    /**
     * End-of-stream tail: the frames of graphic EQ still owed after the last input frame. The FIR delays the stream by
     * one native block (its output ring is pre-rolled with one block), and the FIR's last nonzero output sits taps - 1
     * frames after the last input, so the tail is block + taps - 1 of the form that is playing. Feeding this many zero
     * frames through [process] plays the FIR's ring-out whole. Both numbers are read from the native state at the moment
     * of the read, never hard-coded. During a crossfade window it is the larger of the outgoing and incoming forms. 0 in
     * parametric mode, with a flat graphic table, in the JVM fallback, after [destroy], and once the fade to dry has
     * completed. This is the processor's figure; [NativeForm.tailFrames] stays the one-block latency the stage
     * crossfader reads.
     */
    val tailFrames: Int
        get() {
            if (!nativeAvailable) return 0
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L || isRetireDue) return 0
                val xf = crossfader
                if (xf != null && xf.isActive) {
                    return maxOf(endOfStreamTail(handle), incomingForm?.let { endOfStreamTail(it.handle) } ?: 0)
                }
                return endOfStreamTail(handle)
            }
        }

    /**
     * Frames the playing form delayed the stream by at the last [process]: the graphic FIR's one block, 0 where no FIR
     * ran (the minimum-phase kernel adds none of its own) and before the first chunk. Pacing thread.
     */
    var delayFrames: Int = 0
        private set

    /** One native state's end-of-stream tail: block + taps - 1 while its graphic FIR is live (the block reads 0 otherwise), else 0. */
    private fun endOfStreamTail(handle: Long): Int {
        val block = ops.tailFrames(handle)
        return if (block == 0) 0 else block + ops.firTaps(handle) - 1
    }

    fun resetState() {
        if (nativeAvailable) {
            synchronized(nativeCallLock) {
                val handle = nativeHandle.get()
                if (handle == 0L) return
                ops.resetState(handle)
                primaryForm?.drained = 0  // re-primed by the reset
                // A seek ends any window and installs the successor COLD at the seek position (lawful).
                endEdgeCold()
                ring?.clear()
            }
        } else {
            for (b in 0 until MAX_BANDS) {
                fallbackW1[b][0] = 0f; fallbackW1[b][1] = 0f
                fallbackW2[b][0] = 0f; fallbackW2[b][1] = 0f
                fallbackCurrentCoeffs[b] = BiquadCoefficients.UNITY
            }
            fallbackSmoothingRemaining = 0
            fallbackLastGeneration = -1
        }
    }

    fun destroy() {
        destroyed = true
        if (!nativeAvailable) return
        synchronized(nativeCallLock) {
            val handle = nativeHandle.getAndSet(0L)
            if (handle != 0L) {
                ops.destroy(handle)
            }
            incomingForm?.let { ops.destroy(it.handle) }
            incomingForm = null
            for (i in 0 until GRAVEYARD_SLOTS) {
                val old = graveyard.getAndSet(i, 0L)
                if (old != 0L) ops.destroy(old)
            }
            pendingEdge = Edge.NONE
            phase = Phase.IDLE
        }
    }


    /**
     * Request the DECLARED cold fade-in of a freshly created processor (an absent -> present edge: EQ on, flat -> non-flat
     * when the processor was not in the chain): the stage enters fading in from dry. No content is lost, because dry
     * carries full weight at the window's start; the wet form starts cold (a cold fade-in has no
     * outgoing signal to preserve, so no warm is owed). Returns false on the
     * JVM fallback (no windows: the edit is immediate). Call before publishing the processor to the session.
     */
    fun declareColdFadeIn(): Boolean {
        if (!nativeAvailable) return false
        ensureCrossfader()
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L) return false
            pendingEdge = Edge.COLD_FADE_IN
            busy = true
        }
        return true
    }

    /**
     * Request the fade to dry (a present -> absent edge: EQ off, band table flat). The stage stays in the chain, fading
     * out, until the window ends; then [isRetireDue] is raised and the OWNER retires it (nulls its fields under its
     * hot-swap lock, republishes the chain, destroys this processor deferred). False: nothing was started (JVM fallback,
     * destroyed, or another window is running), and the caller decides.
     */
    fun beginFadeOut(): Boolean {
        if (!nativeAvailable) return false
        ensureCrossfader()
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

    /**
     * Prepare an edit OFF every live lock (any thread but the pacing thread; the owner runs it on its own scope).
     * - A mode flip, OR a same-mode graphic edit on a LIVE session ([live]): a second native state configured to the new
     *   curve (the incoming form), plus its warm snapshot buffer (graphic AND parametric: both forms warm from history), allocated here off the pacing thread. The same-mode graphic edit is a FLIP too:
     *   the new kernel is heard through the stage crossfade, never as a hard switch at a block boundary, because
     *   the folded pre-gain makes that switch a broadband step.
     * - A same-mode graphic edit with NO live session ([live] false): a kernel plan, designed in double-double with the
     *   pre-gain folded, for the O(1) hard commit. Nothing is playing, so nothing can step, and no window could ever advance.
     * Null: nothing to prepare (parametric -> parametric, a flat table, a JVM fallback, or the native call failed); the
     * caller applies the edit in place with [configure].
     */
    internal fun prepareEdit(config: EqConfiguration, live: Boolean): EqPrepared? {
        if (!nativeAvailable || destroyed) return null
        reapRetiredForms()
        val count = config.bands.size.coerceAtMost(MAX_BANDS)
        val frequencies = FloatArray(count) { config.bands[it].frequency }
        val gainsDb = FloatArray(count) { config.bands[it].gainDb }
        val qValues = FloatArray(count) { config.bands[it].q }
        val filterTypes = IntArray(count) { config.bands[it].type.ordinal }
        val enabled = BooleanArray(count) { config.bands[it].enabled }
        if (cachedMode == config.mode && !(live && config.mode == EqMode.GRAPHIC)) {
            if (config.mode != EqMode.GRAPHIC) return null
            val plan = ops.prepareGraphicPlan(
                sampleRateHz, CHANNEL_COUNT, frequencies, gainsDb, qValues, filterTypes, enabled, count,
                config.preampDb, config.userHeadroomDb,
            )
            if (plan == 0L) return null
            return EqPrepared.GraphicPlan(plan, ops.planPeakGainDb(plan), config)
        }
        ensureCrossfader()
        val handle = ops.create(MAX_BANDS, CHANNEL_COUNT, sampleRateHz)
        if (handle == 0L) return null
        try {
            ops.configure(
                handle, frequencies, gainsDb, qValues, filterTypes, enabled, count,
                config.preampDb, config.userHeadroomDb, config.mode.ordinal,
            )
            val peak = ops.peakGainDb(handle)
            val snapshot = FloatArray(HISTORY_FRAMES * CHANNEL_COUNT)
            return EqPrepared.Incoming(handle, config.mode, snapshot, peak, config)
        } catch (t: Throwable) {
            ops.destroy(handle)
            throw t
        }
    }

    /**
     * Commit a prepared edit. The OWNER calls this under its hot-swap lock after its key check (generation, processor
     * identity, adoption gate). True: the edit is installed (a plan swapped in O(1) under the native
     * lock, the old plan freed here OFF the pacing thread; or the incoming form published for the pacing thread to adopt).
     * False: refused (not graphic-live, geometry mismatch, another window running); the caller still owns [prepared].
     * The diagnostic caches (peak, preamp, headroom, mode) are set HERE, at commit, never at request.
     */
    internal fun commitEdit(prepared: EqPrepared): Boolean {
        if (!nativeAvailable) return false
        var oldPlan = 0L
        val committedOld = LongArray(1)
        synchronized(nativeCallLock) {
            val handle = nativeHandle.get()
            if (handle == 0L || busy || destroyed) return false
            when (prepared) {
                is EqPrepared.GraphicPlan -> {
                    if (cachedMode != EqMode.GRAPHIC) return false
                    // Amendment A1: status + out array; a handle is NEVER compared by sign.
                    if (ops.commitGraphicPlan(handle, prepared.plan, committedOld) != 0) return false
                    oldPlan = committedOld[0]
                }
                is EqPrepared.Incoming -> {
                    if (crossfader == null) return false
                    incomingForm = NativeForm(prepared.handle, ops)
                    incomingGraphic = prepared.mode == EqMode.GRAPHIC
                    warmSnapshot = prepared.warmSnapshot
                    pendingEdge = Edge.FLIP
                    busy = true
                }
            }
            cachedPreampDb = prepared.config.preampDb
            cachedHeadroomDb = prepared.config.userHeadroomDb
            cachedPeakGainDb = prepared.peakGainDb
            cachedMode = prepared.config.mode
        }
        if (oldPlan != 0L) ops.freePlan(oldPlan)
        return true
    }

    /** Release a prepared edit that was not committed (stale, refused). Never on the audio thread. */
    internal fun discardEdit(prepared: EqPrepared) {
        if (!nativeAvailable) return
        when (prepared) {
            is EqPrepared.GraphicPlan -> ops.freePlan(prepared.plan)
            is EqPrepared.Incoming -> ops.destroy(prepared.handle)
        }
    }

    /** Destroy the old primary state a completed flip gave up. The owner polls this; never called on the pacing thread. */
    fun reapRetiredForms() {
        if (!nativeAvailable) return
        // getAndSet per slot: each handle is taken by exactly one reaper (the owner's watcher, prepareEdit, destroy).
        for (i in 0 until GRAVEYARD_SLOTS) {
            val old = graveyard.getAndSet(i, 0L)
            if (old != 0L) ops.destroy(old)  // never on the pacing thread, and never under its lock
        }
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

    /**
     * The window this processor belongs to can never advance (its session ended: only [process] on the pacing thread advances a
     * window): end it NOW, lawfully cold, the seek's rule. A fade to dry becomes retire-due, so the owner retires it; a
     * cold fade-in completes; a flip installs its incoming state (reset) and gives up the old one. Owner thread; idle if no window runs.
     */
    fun abandonWindow() {
        if (!nativeAvailable) return
        synchronized(nativeCallLock) {
            if (nativeHandle.get() == 0L) return
            endEdgeCold()
        }
    }

    private fun ensureCrossfader() {
        if (crossfader != null) return
        synchronized(edgeInitLock) {
            if (crossfader != null) return
            primaryForm = NativeForm(nativeHandle.get(), ops)
            crossfader = StageCrossfader(CHANNEL_COUNT, sampleRateHz)
        }
    }

    // Pacing-thread side: called inside process / resetState, under nativeCallLock.

    private fun processWithEdges(buffer: FloatArray, frames: Int, handle: Long) {
        // The INPUT history is recorded before any in-place processing; the warm forms are filled from it.
        ring?.append(buffer, frames)
        if (isRetireDue) return  // the dry successor is installed: input passes untouched until the owner retires us
        val xf = crossfader
        if (xf == null) {
            ops.process(handle, buffer, frames * CHANNEL_COUNT)
            return
        }
        if (phase == Phase.IDLE && pendingEdge != Edge.NONE && !tailArmed) startEdge(xf)
        when (phase) {
            Phase.IDLE -> ops.process(handle, buffer, frames * CHANNEL_COUNT)
            Phase.WARMING -> {
                ops.process(handle, buffer, frames * CHANNEL_COUNT)
                advanceWarm(xf, frames)
            }
            Phase.CATCHUP -> {
                ops.process(handle, buffer, frames * CHANNEL_COUNT)
                advanceCatchUp(xf, frames)
            }
            Phase.WINDOW -> if (xf.process(buffer, frames)) completeEdge()
        }
    }

    private fun startEdge(xf: StageCrossfader) {
        val edge = pendingEdge
        pendingEdge = Edge.NONE
        activeEdge = edge
        when (edge) {
            Edge.COLD_FADE_IN -> { xf.begin(null, primaryForm); phase = Phase.WINDOW }
            Edge.FADE_OUT -> { xf.begin(primaryForm, null); phase = Phase.WINDOW }
            Edge.FLIP -> beginFlip(xf)
            Edge.NONE -> {}
        }
    }

    /**
     * A flip WARMS the incoming form from the ring's history first, bounded per read, whichever way it flips:
     * - into graphic: the native FDL fill, with a FULL kernel's worth of history or a declared cold start;
     * - into parametric: the ring tail is replayed through the biquad cascade (a low or high-Q band settles over tens to
     *   hundreds of ms, far past the 10-21 ms window, so a cold cascade would play its transient at full weight).
     * Either warm is followed by the one catch-up, then the window. Anything it cannot warm starts cold, declared.
     */
    private fun beginFlip(xf: StageCrossfader) {
        val inc = incomingForm
        if (inc == null) { activeEdge = Edge.NONE; busy = false; return }
        val r = ring
        val snap = warmSnapshot
        warmFellCold = false  // per flip
        heldCold = false
        // Warm only with a FULL kernel's worth of real history; a shorter ring is a declared cold start.
        if (incomingGraphic && r != null && snap != null && r.end - r.start >= ops.firTaps(inc.handle)) {
            val cap = snap.size / CHANNEL_COUNT
            warmSnapshotFrames = r.copyTo(maxOf(r.start, r.end - cap), snap, cap)
            replayCursor = r.end
            phase = Phase.WARMING
        } else if (!incomingGraphic && r != null && snap != null && r.end - r.start > 0) {
            val cap = snap.size / CHANNEL_COUNT
            warmSnapshotFrames = r.copyTo(maxOf(r.start, r.end - cap), snap, cap)
            warmReplayed = 0
            replayCursor = r.end
            // Residue exists only once the ring has wrapped (r.start > 0), for bands settling slower than its span (~1.58 s at 44.1 kHz, ~91 ms at 768 kHz): a standing property declared in arch.DSP.1(c)(iii), not flagged per flip.
            phase = Phase.WARMING
        } else {
            warmFellCold = true  // declared cold: graphic with less history than the kernel's taps, or parametric with none
            xf.begin(primaryForm, inc)
            phase = Phase.WINDOW
        }
    }

    private fun advanceWarm(xf: StageCrossfader, frames: Int) {
        val inc = incomingForm ?: return
        val snap = warmSnapshot ?: return
        if (!incomingGraphic) { advanceParametricReplay(xf, inc, snap, frames); return }
        val remaining = ops.warmFromHistory(inc.handle, snap, warmSnapshotFrames, WARM_UNITS_PER_READ)
        if (remaining < 0) { startColdWindow(xf, inc); return }
        if (remaining == 0) phase = Phase.CATCHUP
    }

    /** Replays the snapshot through the incoming biquad cascade into the preallocated scratch (output discarded), bounded per read. */
    private fun advanceParametricReplay(xf: StageCrossfader, inc: NativeForm, snap: FloatArray, frames: Int) {
        var budget = frames * PARAMETRIC_REPLAY_READS
        while (warmReplayed < warmSnapshotFrames && budget > 0) {
            val n = minOf(budget, xf.sliceFrames, warmSnapshotFrames - warmReplayed)
            System.arraycopy(snap, warmReplayed * CHANNEL_COUNT, xf.scratch, 0, n * CHANNEL_COUNT)
            ops.process(inc.handle, xf.scratch, n * CHANNEL_COUNT)
            inc.drained += n
            warmReplayed += n
            budget -= n
        }
        if (warmReplayed >= warmSnapshotFrames) phase = Phase.CATCHUP
    }

    /** Replays the frames that arrived since the warm snapshot through the incoming form (output discarded), bounded per read. */
    private fun advanceCatchUp(xf: StageCrossfader, frames: Int) {
        val inc = incomingForm ?: return
        if (heldCold) {
            if (!tailArmed) { heldCold = false; xf.begin(primaryForm, inc); phase = Phase.WINDOW }
            return
        }
        val r = ring ?: run { startColdWindow(xf, inc); return }
        if (replayCursor < r.start) { startColdWindow(xf, inc); return }
        var budget = frames * CATCHUP_READS
        while (replayCursor < r.end && budget > 0) {
            val got = r.copyTo(replayCursor, xf.scratch, minOf(budget, xf.sliceFrames))
            if (got <= 0) break
            ops.process(inc.handle, xf.scratch, got * CHANNEL_COUNT)
            inc.drained += got  // the incoming prime drains while history replays; the window's hold covers any rest
            replayCursor += got
            budget -= got
        }
        // Caught up. While the tail is armed no window begins: the incoming stays held (replay keeps it in step) and the
        // primary drains the tail alone; the window begins on the first read after disarm (arch.DSP.1(c)(v)).
        if (replayCursor >= r.end && !tailArmed) {
            xf.begin(primaryForm, inc)
            phase = Phase.WINDOW
        }
    }

    private fun startColdWindow(xf: StageCrossfader, inc: NativeForm) {
        ops.resetState(inc.handle)
        warmReplayed = 0
        inc.drained = 0  // the reset re-primes the state: a stale count would shorten the hold and leak prime zeros into the ramp
        warmFellCold = true
        if (tailArmed) {
            heldCold = true  // the window is due but held; advanceCatchUp begins it on disarm
            phase = Phase.CATCHUP
        } else {
            xf.begin(primaryForm, inc)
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
        val inc = incomingForm ?: return
        val old = nativeHandle.getAndSet(inc.handle)
        primaryForm = inc
        incomingForm = null
        warmSnapshot = null
        if (old != 0L) bury(old)
    }

    /** A seek: end the window now and install the successor cold (a dry successor retires at once). */
    private fun endEdgeCold() {
        crossfader?.end()
        heldCold = false
        val edge = if (phase != Phase.IDLE) activeEdge else pendingEdge
        phase = Phase.IDLE
        pendingEdge = Edge.NONE
        activeEdge = Edge.NONE
        when (edge) {
            Edge.FADE_OUT -> isRetireDue = true
            Edge.FLIP -> {
                incomingForm?.let { ops.resetState(it.handle); it.drained = 0 }
                promoteIncoming()
                busy = false
            }
            Edge.COLD_FADE_IN -> busy = false
            Edge.NONE -> {}
        }
    }


    fun preampDb(): Float = cachedPreampDb
    fun userHeadroomDb(): Float = cachedHeadroomDb
    fun peakGainDb(): Float = cachedPeakGainDb
    fun autoAttenuationDb(): Float = peakGainDb().let { if (it > 0f) -it else 0f }
    fun effectivePreGainDb(): Float = cachedPreampDb + cachedHeadroomDb + autoAttenuationDb()


    private fun processFallback(buffer: FloatArray, sampleCount: Int) {
        if (fallbackBandCount == 0) return
        val frames = sampleCount / CHANNEL_COUNT

        // Detect new config
        if (fallbackConfigGeneration != fallbackLastGeneration) {
            fallbackLastGeneration = fallbackConfigGeneration
            fallbackSmoothingBlockSize = frames
            fallbackSmoothingRemaining = frames
        }

        // Pre-gain
        if (fallbackPreGainLinear != 1f) {
            for (i in 0 until sampleCount) buffer[i] *= fallbackPreGainLinear
        }

        // Per-band biquad
        for (band in 0 until fallbackBandCount) {
            if (!fallbackEnabled[band]) continue
            val smoothing = fallbackSmoothingRemaining > 0
            val c: BiquadCoefficients = if (smoothing) {
                val t = 1f - (fallbackSmoothingRemaining.toFloat() / fallbackSmoothingBlockSize)
                lerpCoeffs(fallbackCurrentCoeffs[band], fallbackCoeffs[band], t)
            } else {
                fallbackCurrentCoeffs[band] = fallbackCoeffs[band]
                fallbackCoeffs[band]
            }
            val bw1 = fallbackW1[band]
            val bw2 = fallbackW2[band]
            for (frame in 0 until frames) {
                for (ch in 0 until CHANNEL_COUNT) {
                    val idx = frame * CHANNEL_COUNT + ch
                    val x = buffer[idx]
                    val y = c.b0 * x + bw1[ch]
                    bw1[ch] = c.b1 * x - c.a1 * y + bw2[ch]
                    bw2[ch] = c.b2 * x - c.a2 * y
                    if (abs(bw1[ch]) < DENORMAL_THRESHOLD) bw1[ch] = 0f
                    if (abs(bw2[ch]) < DENORMAL_THRESHOLD) bw2[ch] = 0f
                    buffer[idx] = y
                }
            }
        }

        if (fallbackSmoothingRemaining > 0) {
            fallbackSmoothingRemaining -= frames
            if (fallbackSmoothingRemaining <= 0) {
                fallbackSmoothingRemaining = 0
                for (i in 0 until fallbackBandCount) {
                    fallbackCurrentCoeffs[i] = fallbackCoeffs[i]
                }
            }
        }
    }

    private fun lerpCoeffs(from: BiquadCoefficients, to: BiquadCoefficients, t: Float) =
        BiquadCoefficients(
            b0 = from.b0 + (to.b0 - from.b0) * t,
            b1 = from.b1 + (to.b1 - from.b1) * t,
            b2 = from.b2 + (to.b2 - from.b2) * t,
            a1 = from.a1 + (to.a1 - from.a1) * t,
            a2 = from.a2 + (to.a2 - from.a2) * t,
        )
}

/**
 * An edit prepared off-lock by [EqProcessor.prepareEdit]. The owner keys it (generation, processor identity, adoption
 * gate) under its hot-swap lock and then commits or discards it.
 */
internal sealed class EqPrepared(val config: EqConfiguration, val peakGainDb: Float) {
    /** A graphic kernel plan for the O(1) hard commit of a same-geometry edit, used ONLY with no live session (a live edit is the FLIP). */
    class GraphicPlan(val plan: Long, peakGainDb: Float, config: EqConfiguration) : EqPrepared(config, peakGainDb)

    /** A second native state in the new mode, for the crossfade across a graphic <-> parametric flip. */
    class Incoming(
        val handle: Long,
        val mode: EqMode,
        val warmSnapshot: FloatArray?,
        peakGainDb: Float,
        config: EqConfiguration,
    ) : EqPrepared(config, peakGainDb)
}
