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
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.VoxLog
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.EqDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.EqStatus
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesProcessorChain
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

/**
 * Owns DSP chain state (EQ, Convolver, Crossfeed, Auditory Compensation) for
 * [com.voxmachinaaudio.player.engine.PlaybackEngine].
 *
 * Responsibilities:
 * - Field ownership for all four DSP processor pairs (config + active processor).
 * - Hot-swap logic for mid-session enable/disable transitions and parameter changes.
 * - IR re-resample.
 * - DSP-chain rebuild helper [recomputeLiveFidelity] invoked after every hot-swap;
 *   posts the rebuilt chain via [onDspStateChanged] for PlaybackEngine to publish
 *   under [classificationInputLock] (which stays in PlaybackEngine).
 *
 * Lock ownership:
 * - [eqHotSwapLock] — serializes concurrent [applyEqConfigurationLocked] / session teardown
 *   callers. Adoption backstop check lives inside this lock.
 * - [eqDebounceLock] — serializes the EQ trailing-edge debounce coalescer; NEVER held
 *   simultaneously with [eqHotSwapLock]. The debounce job exits [eqDebounceLock] before
 *   calling [applyEqConfigurationLocked] (which acquires [eqHotSwapLock]).
 * - [convolverHotSwapLock] — serializes concurrent [applyConvolverHotSwap] callers.
 *   Adoption backstop check lives inside this lock.
 * - [crossfeedHotSwapLock] — serializes concurrent [applyCrossfeedHotSwap] callers.
 *   Adoption backstop check lives inside this lock.
 * - [auditoryCompHotSwapLock] — serializes concurrent [applyAuditoryCompHotSwap] callers.
 *   Adoption backstop check lives inside this lock.
 * - [classificationInputLock] is NOT owned here; it lives in PlaybackEngine. All
 *   [onDspStateChanged] calls happen AFTER releasing hot-swap locks to avoid
 *   cross-lock inversion (reentrancy ban).
 *
 * Adoption signal ([sessionAdopting]):
 * - A [StateFlow<Boolean>] raised at the start of session creation in
 *   [SessionCreationDispatcher] and cleared in its `finally` block.
 * - Hot-swap methods check it INSIDE each per-processor lock (not at the call site —
 *   a call-site check reinstates a TOCTOU). If set, the hot-swap DROPs the mutation
 *   without installing. This is a genuine raise/clear
 *   span — no pre-existing live predicate covers the [setActiveSession]→
 *   [adoptSessionProcessors] window (that is why [isPrewarmActive] cannot be reused).
 *   The dedicated signal is NOT a latch-and-fence regression against derive-from-live-truth
 *   doctrine: the adoption window has no derivable live equivalent.
 *
 * Thread contract: all public mutating methods may be called from any thread.
 * The audio thread reads [@Volatile] processor fields directly without acquiring
 * any lock.
 */
internal class DspChainManager(
    private val scope: CoroutineScope,
    /**
     * Called after a hot-swap to let PlaybackEngine rebuild the
     * [com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot]
     * under [classificationInputLock]. MUST be called AFTER releasing
     * all hot-swap locks — never inside a [synchronized] block.
     */
    private val onDspStateChanged: () -> Unit,
    /**
     * Called when a hot-swap failure requires structural reconfiguration on the
     * next track boundary. Maps to [PlaybackEngine.forceStructuralConfigStale].
     */
    private val onStructuralConfigStale: () -> Unit,
    /** Returns the current active session for processor injection. */
    private val currentSession: () -> PacedStreamingSession?,
    /**
     * Returns the current fidelity policy. Used to gate DSP processor
     * creation under BIT_PERFECT (Law T4).
     */
    private val currentFidelityPolicy: () -> FidelityPolicy,
    /**
     * Returns the channel count for the current or last active session.
     * Fallback is 2. Used when constructing processors mid-session.
     */
    private val currentChannelCount: () -> Int,
    /**
     * Diagnostics publisher for EQ status updates. Owned by PlaybackEngine;
     * injected here so [updateEqConfiguration] can update the EQ surface
     * without a callback for every EQ diagnostic variant.
     */
    private val diagnosticsPublisher: EngineDiagnosticsPublisher,
    /**
     * IR resample dispatcher. Adapts a loaded IR to a new session sample rate without re-parsing the WAV file. One instance per engine lifetime; stateless between calls. Production keeps the default,
     * constructed with the manager (the native library loads at the same point as before); a JVM test injects a fake.
     */
    private val irResampleDispatcher: IrResampleDispatcher = NativeIrResampleDispatcher(),
    /**
     * Measures a re-resampled IR's peak gain ([reresampleIrIfNeeded]): the same native function the loader and the room
     * convolver use, so the card, the DSP screen and the export read one figure. Production keeps the default (it loads the
     * native library at its first measurement); a JVM test injects a fake.
     */
    private val irPeakGainMeasurer: IrPeakGainMeasurer = NativeIrPeakGainMeasurer(),
) {


    /** Live EQ configuration. Seeded from the store by [seedDspSettings] when the service starts; then every user change is pushed by the ViewModel. */
    @Volatile var eqConfiguration: EqConfiguration? = null

    /** Active [EqProcessor] for the current session. Null under BIT_PERFECT or when EQ is
     *  disabled or flat. Written by hot-swap logic and by PlaybackEngine session teardown. */
    @Volatile var activeEqProcessor: EqProcessor? = null
        internal set


    /**
     * The room's wanted configuration (master enable, IR URI, IR display name): half of the engine's ONE intent, the other
     * half being [loadedConvolverIr]. Written only by the delta acts [setRoomEnabled], [loadRoom], [clearRoom] and the cold
     * seed [seedRoomIntent] ([seedDspSettings] when the service starts), all under [convolverHotSwapLock] (and by
     * [setRoomIntentForTest]); every write publishes [roomIntentFlow]. The ViewModel mirrors it and the store is write-behind
     * ([com.voxmachinaaudio.player.persistence.ConvolverConfigStore]). The IR sample buffer lives on [loadedConvolverIr];
     * the startup restore ([restoreRoom]) installs it for the saved URI.
     */
    @Volatile var convolverConfiguration: ConvolverConfiguration? = null
        private set(value) {
            synchronized(roomIntentLock) {
                field = value
                _roomIntentFlow.value = value
            }
        }

    /** The leaf lock of [convolverConfiguration]'s publish: held only to write the field and set [_roomIntentFlow]; nothing is acquired under it. */
    private val roomIntentLock: Any = Any()

    private val _roomIntentFlow = MutableStateFlow<ConvolverConfiguration?>(null)

    /**
     * The engine's wanted [ConvolverConfiguration], published inside [convolverHotSwapLock] through the leaf [roomIntentLock]
     * (as [roomIrFlow] is published through [roomIrLock]); null until the cold seed or a first act. It carries the
     * configuration ONLY, never the IR: the re-fit write-back of [loadedConvolverIr] does not publish it. A collector must
     * post off the writer's thread (the ViewModel uses `Dispatchers.Main`, never `Main.immediate`), since an act publishes
     * under an engine lock.
     */
    val roomIntentFlow: StateFlow<ConvolverConfiguration?> = _roomIntentFlow.asStateFlow()

    /**
     * The wanted IR at its last fit: the other half of the engine's ONE intent. Set by [loadRoom] and by the startup restore's
     * commit [restoreRoom], cleared by [clearRoom] (all under [convolverHotSwapLock]), and replaced by the re-fit to the session's rate ([reresampleIrIfNeeded], under the
     * same lock, and so by [buildSessionConvolver] at a session build and a gapless prewarm), which preserves
     * [ConvolverIr.rawSamples]: that array's identity is the IR's identity. It is the DSP screen's fallback box when no
     * processor exists, so it keeps this meaning. Survives session rebuilds and is cleared only by an explicit user
     * act. Every write republishes [roomIrFlow].
     */
    @Volatile var loadedConvolverIr: ConvolverIr? = null
        private set(value) {
            field = value
            republishRoomIr()
        }

    /**
     * The one test seam over the intent's private setters: writes [config] and [ir] under [convolverHotSwapLock], with NO
     * reconcile and no [onDspStateChanged] (a test calls [applyConvolverHotSwap] itself when it wants the apply).
     */
    @VisibleForTesting
    internal fun setRoomIntentForTest(config: ConvolverConfiguration?, ir: ConvolverIr?) {
        synchronized(convolverHotSwapLock) {
            convolverConfiguration = config
            loadedConvolverIr = ir
        }
    }

    /** The room's intent as one session build reads it: the wanted configuration and the wanted IR, taken together. */
    internal data class RoomIntent(val config: ConvolverConfiguration?, val ir: ConvolverIr?)

    /**
     * One consistent read of the intent, under [convolverHotSwapLock]: no delta act can fall between the two reads. For the
     * session build's pre-launch read (`SessionCreationDispatcher`), which holds none of the engine's locks; it is NEVER
     * called under `classificationInputLock` (the hot-swap lock is taken BEFORE it).
     */
    internal fun roomIntentSnapshot(): RoomIntent =
        synchronized(convolverHotSwapLock) { RoomIntent(convolverConfiguration, loadedConvolverIr) }

    /**
     * The live intent, read lock-free (two volatile reads): for the in-lock revalidation, which runs under
     * `classificationInputLock` and so cannot take [convolverHotSwapLock]. It can diverge from the build's snapshot, and that
     * divergence is what it is for. Because it takes no lock, it may TEAR between its two reads: an act landing between them
     * can yield a configuration from one intent and an IR from the next. That is tolerated: the adoption-end reconcile
     * ([endSessionAdoption]) is the backstop, and it applies the intent the acts wrote, whole.
     */
    internal fun liveRoomIntent(): RoomIntent = RoomIntent(convolverConfiguration, loadedConvolverIr)

    /** The [ConvolverProcessor] of the session last built, as the DSP screen's box and the card state it. Null under BIT_PERFECT,
     *  when the convolver is master-disabled, or when no IR is loaded.
     *  Written only by [unlinkConvolver] (nulls the processor it unlinks), [installNewConvolver] (a hot-swap install),
     *  [adoptSessionProcessors] (a session's adoption), and the session build's `installBuild` in SessionCreationDispatcher
     *  (which nulls the previous domain's processor, through its delegate). Nothing nulls it on stop or on a switch to the
     *  heretical lane: after a stop it, and so the box and the card, still states the stopped session's kernel until the next
     *  build, unlink or adoption. Every write republishes [roomIrFlow]. */
    @Volatile var activeConvolverProcessor: ConvolverProcessor? = null
        internal set(value) {
            field = value
            republishRoomIr()
        }

    /** The leaf lock of [republishRoomIr]: held only to read the two inputs and set [_roomIrFlow]; nothing is acquired under it. */
    private val roomIrLock: Any = Any()

    private val _roomIrFlow = MutableStateFlow<ConvolverIr?>(null)

    /**
     * The IR of the room that plays, for the DSP screen's box, chart and badges: the playing processor's one committed
     * kernel ([ConvolverProcessor.CommittedIrFacts.ir]) when a processor exists (including one fading out after a clear), else
     * [loadedConvolverIr] at its last fit. It is the rule [buildLiveConvolverDynamicState] states for the card. It does NOT
     * mean "an IR is loaded": a cleared IR with a room still fading leaves it non-null. Derived, never latched: it is
     * set only by [republishRoomIr], which every write of [loadedConvolverIr] and of [activeConvolverProcessor], and every
     * committed flip, calls.
     */
    val roomIrFlow: StateFlow<ConvolverIr?> = _roomIrFlow.asStateFlow()

    /**
     * Recompute [roomIrFlow] from its two inputs and publish it. The read and the set share [roomIrLock], so the last
     * mutation's republish reads the newest inputs and the writes are never reordered.
     */
    private fun republishRoomIr() {
        synchronized(roomIrLock) {
            _roomIrFlow.value = activeConvolverProcessor?.committedIrFacts?.ir ?: loadedConvolverIr
        }
    }

    /**
     * Private lock serializing [applyConvolverHotSwap] callers. Audio thread does NOT
     * touch this lock — it reads the [@Volatile] [activeConvolverProcessor] directly.
     *
     * Lock-order note: this lock is always acquired BEFORE
     * [classificationInputLock] (in PlaybackEngine). No caller holds
     * [classificationInputLock] when entering [applyConvolverHotSwap]. [roomIrLock] is a leaf: it is taken under this
     * lock, under `SessionCreationDispatcher`'s `installLock` and under none, and nothing is acquired while it is held.
     */
    val convolverHotSwapLock: Any = Any()

    /**
     * The last room build that failed (session build or live flip), the REASON only: whether it is stated is derived live by
     * [buildLiveConvolverDynamicState] (room wanted, none built). Written under [convolverHotSwapLock]; cleared by a successful
     * install, a committed flip, any hot-swap request that does not want a room ([applyConvolverHotSwap]'s `!wantConvolver`:
     * room off, no IR loaded, a policy that refuses the processor chain, or no live DSP rate), and by the delta acts that
     * change its key ([setRoomEnabled] off, [loadRoom], [clearRoom]), before the adoption backstop. It is also the "failed
     * matches" half of the reconcile's no-op test: a failure naming the wanted IR's identity ([roomBuildFailureIr])
     * and the live rate is not retried until its key changes. The session build records its
     * own failure when it happens ([recordRoomBuildFailure]), and the session's adoption ([adoptSessionProcessors]) then sets it
     * to the ADOPTED session's own outcome: cleared when it adopts a built room or states no failure, that session's build
     * failure otherwise. So a build superseded before adoption, or a live clear before it, cannot outlive the adoption of the
     * session that plays.
     */
    @Volatile private var roomBuildFailureRecord: RoomBuildFailure? = null

    /**
     * The identity of the IR whose build failed (its [ConvolverIr.rawSamples] reference, never its contents): with the record's
     * rate it is the failure's key. Held privately beside [roomBuildFailureRecord], written and cleared at exactly the same
     * sites under [convolverHotSwapLock] ([setRoomBuildFailure], [clearRoomBuildFailure]); read only by [roomFailedMatches],
     * never published, so the public [RoomBuildFailure] carries no array.
     */
    @Volatile private var roomBuildFailureIr: FloatArray? = null

    /** Caller holds [convolverHotSwapLock]. Writes the failure record and its private IR identity together. */
    private fun setRoomBuildFailure(failure: RoomBuildFailure?, irRawSamples: FloatArray?) {
        roomBuildFailureRecord = failure
        roomBuildFailureIr = if (failure == null) null else irRawSamples
    }

    /** Caller holds [convolverHotSwapLock]. Clears the failure record and its private IR identity together. */
    private fun clearRoomBuildFailure() = setRoomBuildFailure(null, null)

    /**
     * Records a failed room build ([RoomBuildFailure]); the session build calls this for its own failure (adoption re-keys it).
     * [irRawSamples] is the [ConvolverIr.rawSamples] of the IR whose fit failed: with [rateHz] it is the failure's key.
     */
    fun recordRoomBuildFailure(rateHz: Int, reason: RoomBuildFailure.Reason, irRawSamples: FloatArray) {
        synchronized(convolverHotSwapLock) { setRoomBuildFailure(RoomBuildFailure(rateHz, reason), irRawSamples) }
    }

    // ---- Crossfeed configuration ----

    /**
     * Live crossfeed configuration (master enable, preset, custom voicing). Seeded from the store by [seedDspSettings] when the service
     * starts; then every user toggle is pushed by the ViewModel. On or off; no mid-session bypass.
     */
    @Volatile var crossfeedConfiguration: CrossfeedConfiguration? = null

    /** Active [CrossfeedProcessor] for the current session. Null under BIT_PERFECT,
     *  master-disabled, or no session active.
     *  Written by hot-swap logic and by PlaybackEngine session teardown. */
    @Volatile var activeCrossfeedProcessor: CrossfeedProcessor? = null
        internal set

    /**
     * Private lock serializing [applyCrossfeedHotSwap] callers.
     * Audio thread does NOT touch this lock.
     */
    private val crossfeedHotSwapLock: Any = Any()

    /**
     * Private lock serializing concurrent writers of [activeEqProcessor].
     *
     * The former concurrent writer `recomputeProcessorsForRateChange` (IO thread, drain-swap commit path) is retired.
     * The lock is retained as defense-in-depth for any future concurrent EQ writer
     * and to serialize [updateEqConfiguration] (Main/ViewModel thread) with session teardown.
     *
     * Audio thread does NOT touch this lock — it reads [@Volatile] [activeEqProcessor]
     * directly.
     */
    private val eqHotSwapLock: Any = Any()

    // Owner: DspChainManager, the one canonical entry-coalescer. Programmatic batched edits (parser load, preset
    // switch, AutoEQ import, drag-stream from the slider) coalesce into a
    // single configure pass after 50 ms of edit-stream quiescence. The
    // graphic-mode FIR rebuild is the heavy work this debounce protects:
    // synthesizing a 4k–16k-tap min-phase IR + rebuilding the partitioned
    // convolver on every drag-frame would burn CPU for no audible benefit
    // (visual perception saturates well below configure cadence; audio is
    // released-paced anyway).
    //
    // Slider-release pre-emption: callers pass `immediate = true` to flush
    // any pending debounce timer and commit synchronously. The user's hand
    // off the slider is the most-recent intent; subsequent programmatic
    // edits that arrive during the same 50 ms window will reschedule a new
    // debounce on top.
    //
    // Latest-config-wins: pendingEqConfig holds the most recent payload; a
    // newer call before the timer fires overwrites it. The fired config is
    // always the freshest at firing time.
    private val eqDebounceLock: Any = Any()
    @Volatile private var pendingEqConfig: EqConfiguration? = null
    private var eqDebounceJob: Job? = null

    // [eqConfigGeneration] is monotone: bumped under [eqDebounceLock] with every request, immediate OR debounced, together
    // with the payload it stamps ([pendingEqGeneration]). A prepared edit commits, and an older payload applies, only while
    // its generation is still the latest AND (for a commit) the processor is still the active one AND no adoption is in
    // flight: all three checked under [eqHotSwapLock]. [eqDeferredWhileBusy] records an edit that arrived while a window
    // ran (it WAITS; the settle re-applies the latest configuration).
    private val eqConfigGeneration = AtomicLong(0L)
    @Volatile private var pendingEqGeneration = 0L
    private var eqDeferredWhileBusy = false

    /**
     * The convolver's commit key: bumped by [applyConvolverHotSwap]'s off, deferral and launch paths (never by its no-op
     * return, so a no-op cannot supersede a build in flight); checked with identity and the gate under [convolverHotSwapLock].
     */
    private val convGeneration = AtomicLong(0L)
    private var convDeferredWhileBusy = false
    companion object {
        private const val TAG = "DspChainManager"
        /** Trailing-edge debounce window for coalesced EQ configure batches. */
        internal const val EQ_DEBOUNCE_QUIESCENCE_MS = 50L
        /** How often the settle watchers look at a processor in a window (volatile flags only; nothing runs on the pacing thread). */
        private const val SETTLE_POLL_MS = 20L
        /** The phase-0 channel-shape stages ([channelTransformStages] maps to exactly these). */
        private val CHANNEL_STAGES = setOf(
            DspStage.MONO_TO_STEREO, DspStage.DOWNMIX_TO_STEREO, DspStage.STEREO_TO_MONO_FOLD,
        )
    }


    /**
     * Live auditory compensation configuration (master enable, reference level).
     * Seeded from the store by [seedDspSettings] when the service starts; then every
     * user toggle is pushed by the ViewModel. On or off; no mid-session bypass.
     */
    @Volatile var auditoryCompConfiguration: AuditoryCompConfiguration? = null

    /** Active [AuditoryCompProcessor] for the current session. Null under BIT_PERFECT,
     *  master-disabled, or no session active.
     *  Written by hot-swap logic and by PlaybackEngine session teardown. */
    @Volatile var activeAuditoryCompProcessor: AuditoryCompProcessor? = null
        internal set

    /**
     * Whether the stage the listener hears runs (its displayed resolution is tempered).
     * Written by PlaybackEngine from the publisher's display change, read by [recomputeLiveFidelity].
     */
    @Volatile var temperedStageActive: Boolean = false
        internal set

    /**
     * Private lock serializing [applyAuditoryCompHotSwap] callers.
     * Audio thread does NOT touch this lock.
     */
    private val auditoryCompHotSwapLock: Any = Any()


    /**
     * True for the full duration of session creation — from the top of the
     * [SessionCreationDispatcher.executeCreateSession] IO try-body until the
     * `finally` block after [adoptSessionProcessors] returns.
     *
     * **Purpose:** closes the [setActiveSession] → [adoptSessionProcessors] clobber
     * window. Each of the four DSP hot-swap methods checks this signal INSIDE its
     * own per-processor lock. If set, the hot-swap DROPs the mutation without
     * installing (policy = DROP for EQ, crossfeed and auditory comp; the UI is disabled during adoption,
     * so this only catches taps that land before the controls disable, and the user re-applies). The convolver does not lose its act: the delta act has already written the engine's intent, the apply drops, and [endSessionAdoption]
     * reconciles the intent against what was built when the count reaches zero.
     *
     * **Doctrine citations:** `arch.DSP.1` — DSP config binds at session-construction;
     * a stage MAY have a named, bounded live-apply path, but during this adoption window
     * there is no coherent session for any hot-swap to land on, so the gate DEFERS
     * (DROPs) the mutation rather than forbidding it categorically. DSP hot-swaps are
     * themselves LAWFUL (`arch.DSP.2`; Convolver mid-session IR hot-swap is the canonical
     * example). `diag.T1(b)` — DSP configuration (EQ master, Convolver IR, Resampler
     * filter, DVC level, Channel Balance) is dynamic state, NOT
     * §I.2 policy.
     *
     * **Derive-don't-latch note:** this is a genuine raise/clear SPAN for the
     * adoption window. No pre-existing live predicate covers [setActiveSession]→
     * [adoptSessionProcessors] ([isPrewarmActive] is already false before
     * [executeCreateSession] runs).
     * The dedicated signal does NOT regress against derive-from-live-truth doctrine.
     *
     * **Raised by:** [SessionCreationDispatcher] via [beginSessionAdoption].
     * **Cleared by:** [SessionCreationDispatcher] via [endSessionAdoption] in `finally`
     * (clears on success AND on every abort/throw site).
     *
     * The [StateFlow.value] is a volatile read; the in-lock check requires no
     * additional [Volatile] annotation.
     *
     * **Launch-counted.** A bare Boolean latch would be clearable by
     * ANY launch's `finally` — a predecessor's `finally` (reachable early, via a
     * builder's typed refusal or an installer drop) could clear the gate beneath a
     * successor still mid-adoption. [adoptionCount] tracks the number of launches currently between
     * [beginSessionAdoption] and [endSessionAdoption]; the published value is
     * `adoptionCount > 0`. Count mutation and the [StateFlow] publish happen in ONE
     * critical section under [adoptionLock] (an `AtomicInteger` plus an unlocked
     * publish would let two threads' increments/decrements and publishes interleave
     * out of order). [adoptionLock] is never taken while holding any of the four
     * hot-swap locks ([eqHotSwapLock], [convolverHotSwapLock], [crossfeedHotSwapLock],
     * [auditoryCompHotSwapLock]) — neither [beginSessionAdoption] nor
     * [endSessionAdoption] is ever called from inside one; both are called only by
     * [SessionCreationDispatcher], outside all four locks. [endSessionAdoption] itself takes
     * [convolverHotSwapLock] only after it has released [adoptionLock].
     */
    private val adoptionLock: Any = Any()

    /** Guarded by [adoptionLock]. Count of launches currently between begin/end. */
    private var adoptionCount: Int = 0

    private val _sessionAdopting = MutableStateFlow(false)

    /** Public read surface — exposed to [PlaybackEngine] for the VM gate. */
    val sessionAdopting: StateFlow<Boolean> = _sessionAdopting.asStateFlow()

    /**
     * Raise the session-adoption gate for one launch. Called by
     * [SessionCreationDispatcher] at the TOP of the [executeCreateSession] IO
     * try-body, before [setActiveSession]. Launch-counted: increments
     * [adoptionCount] and publishes `true` in one critical section under
     * [adoptionLock].
     */
    internal fun beginSessionAdoption() {
        synchronized(adoptionLock) {
            adoptionCount++
            _sessionAdopting.value = true
        }
    }

    /**
     * Clear the session-adoption gate for one launch. Called by
     * [SessionCreationDispatcher] in the `finally` block of [executeCreateSession] —
     * executes on success AND on every abort/throw/fenced-drop exit, exactly once per launch. Launch-counted: decrements
     * [adoptionCount] (clamped at zero — logs and does not go negative on a stray
     * extra call) and republishes `adoptionCount > 0` in one critical section under
     * [adoptionLock].
     *
     * When the count reaches zero (the LAST launch ended), the room is reconciled: an act the
     * gate dropped at [applyConvolverHotSwap]'s backstop, or a build the adoption voided at [convolverKeyHolds], is applied
     * now, against the intent the acts wrote. It is called outside [adoptionLock] and every other lock; the live-session check and the
     * apply share [convolverHotSwapLock], and [onDspStateChanged] follows it. It is a no-op when the adopted processor already holds the
     * wanted IR (or the failure record already names it), so a session start flips nothing. With no live paced session
     * (a failed or cancelled launch, a stop) it does not run: nothing can carry a room, the next build reads the intent live,
     * and the reconcile's off path would otherwise unlink the stopped session's room, which the box keeps stating.
     */
    internal fun endSessionAdoption() {
        var reachedZero = false
        synchronized(adoptionLock) {
            if (adoptionCount == 0) {
                Log.w(TAG, "endSessionAdoption without begin — clamped")
            } else {
                adoptionCount--
                reachedZero = adoptionCount == 0
            }
            _sessionAdopting.value = adoptionCount > 0
        }
        if (reachedZero) {
            // The live-session check and the apply share the hot-swap lock (reentrant), but a stop's activeSession = null does
            // not take it, so the check and the reconcile's own read are not atomic against a stop. The window is
            // sub-microsecond; and since the prior session is torn down before runLaunch, the only live session at adoption
            // end is the launch's own, whose processor holds the held IR, so the box does not visibly change.
            synchronized(convolverHotSwapLock) {
                if (currentSession() != null) applyConvolverHotSwap()
            }
            onDspStateChanged()
        }
    }

    /**
     * The rate at which post-resampler DSP processors operate.
     *
     * Equals [ctx.spec.sampleRateHz], invariant within a session. NOT the source/file rate.
     * Source-domain rate lives in [SourceMetadata.sampleRateHz].
     *
     * Set at session-build time to [ctx.spec.sampleRateHz]. Read by
     * hot-swap functions when hot-creating a processor mid-session so that the hot-create
     * uses the correct spec rate. Reset to spec rate (or safe 48000 fallback) on teardown.
     */
    @Volatile var activeDspProcessingRateHz: Int = 48000


    /**
     * Update EQ configuration with mid-session hot-swap.
     *
     * - EQ transitions to enabled + non-flat: creates processor if absent, configures
     *   if present.
     * - EQ transitions to disabled/flat: nulls the processor (next chunk is clean).
     * - Under BIT_PERFECT: refuses to create processor; current session continues with
     *   existing EQ if active (policy deferred to next track, Law T4).
     * - Coefficient smoothing prevents clicks on parameter changes (parametric mode);
     *   FIR rebuild on graphic-mode configure is heavy and is debounced when
     *   [immediate] is false.
     * - Updates diagnostics immediately so pipeline card and badge reflect truth.
     *
     * Trailing-edge debounce coalescer:
     * - When [immediate] is false (default), the configure is scheduled for
     *   [EQ_DEBOUNCE_QUIESCENCE_MS] (50 ms) of edit-stream quiescence; subsequent
     *   non-immediate calls within that window restart the timer. This coalesces
     *   slider-drag streams, parser-batch loads, and preset switches into one
     *   apply pass.
     * - When [immediate] is true, any pending debounced batch is flushed and the
     *   new config commits synchronously. Slider-release path uses this — the
     *   user's hand off the slider is the most-recent intent.
     * - The [eqConfiguration] field is updated synchronously regardless of
     *   debounce so observer-side reads (diagnostics, classification snapshot)
     *   never lag the most-recent intent.
     */
    fun updateEqConfiguration(config: EqConfiguration, immediate: Boolean = false) {
        eqConfiguration = config

        // Always-update the latest pending config so the coalescer fires the freshest. The monotone configuration
        // GENERATION is bumped with it, under the same lock, so a payload and its generation never separate.
        val gen: Long
        synchronized(eqDebounceLock) {
            gen = eqConfigGeneration.incrementAndGet()
            pendingEqConfig = config
            pendingEqGeneration = gen
            if (immediate) {
                // Slider-release / explicit-flush path: cancel any pending timer and
                // run synchronously below. The pending payload may be older than this
                // call, but `config` is what we apply (and pendingEqConfig is also set
                // to it above so a concurrent late-firing job no-ops or refires the
                // same config — idempotent).
                eqDebounceJob?.cancel()
                eqDebounceJob = null
            } else {
                // Trailing-edge debounce: cancel any in-flight timer, start a fresh
                // 50 ms quiescence window. If a new call arrives before this window
                // elapses, this branch runs again and the timer restarts. If
                // `immediate=true` arrives during the window, the cancel above pre-empts.
                eqDebounceJob?.cancel()
                val launched = scope.launch(Dispatchers.Default) {
                    try {
                        delay(EQ_DEBOUNCE_QUIESCENCE_MS)
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Pre-empted by immediate-fire path or a fresh debounce restart.
                        return@launch
                    }
                    var firedGeneration = 0L
                    val toApply = synchronized(eqDebounceLock) {
                        // Only fire if we are still the most recent debounce job; a fresh
                        // call after our delay could have replaced the job reference.
                        if (eqDebounceJob !== this.coroutineContext[Job]) return@launch
                        val p = pendingEqConfig
                        firedGeneration = pendingEqGeneration
                        eqDebounceJob = null
                        p
                    }
                    if (toApply != null) {
                        applyEqConfigurationLocked(toApply, firedGeneration)
                    }
                }
                eqDebounceJob = launched
                return
            }
        }

        applyEqConfigurationLocked(config, gen)
    }

    /**
     * Internal: apply an EQ configuration to the active processor + diagnostics.
     * Acquires [eqHotSwapLock] for the decision. Called from both the immediate path of
     * [updateEqConfiguration] and the debounce-fire path, each with the generation its payload was stamped
     * with: a request whose generation is no longer the latest is DROPPED under the lock (the newer request applies
     * itself), so an older payload can never land after a newer one on either path. Caller is responsible for stamping [eqConfiguration] before invocation.
     *
     * The edges: EQ off or flat fades to dry and RETIRES ([watchEq]); EQ on or non-flat enters with a
     * declared cold fade-in; a graphic edit (the stage FLIP: never a hard switch) and a graphic <-> parametric flip are PREPARED off every
     * lock on [scope] and committed keyed by (generation, processor identity, adoption gate) ([launchEqEdit]). An edit
     * arriving while a window runs WAITS ([eqDeferredWhileBusy]) and is re-applied when the window settles. With no live session no window can run
     * (only process() on the pacing thread advances one).
     */
    private fun applyEqConfigurationLocked(config: EqConfiguration, gen: Long) {
        val session = currentSession()
        val dspRefused = currentFidelityPolicy().refusesProcessorChain()
        // `wantEq` is a *processor-provisioning* hot-swap gate (allocate a biquad
        // cascade? destroy the existing one?) — NOT a DSD-route decision. DSD
        // route decisions gate on `eqConfiguration?.enabled` alone at
        // SessionCreationDispatcher.kt:834 per the "mere instantiation = DSP"
        // doctrine. Conflating these two gates
        // is a load-bearing error.
        val wantEq = config.enabled && !config.isFlat() && !dspRefused
        var preparedEditTarget: EqProcessor? = null

        // eqHotSwapLock: defense-in-depth serialization for concurrent EQ writers.
        // The former IO-thread writer (recomputeProcessorsForRateChange, §TR6(d)) is retired;
        // current writers are this method (Main/ViewModel thread, or the debounce job), the off-lock edit commit and
        // the retirement settle. Audio thread reads @Volatile activeEqProcessor directly — never holds this lock.
        synchronized(eqHotSwapLock) {
            // Adoption backstop: if session adoption is
            // mid-flight the active session's processors have not yet been mirrored by
            // adoptSessionProcessors — installing here would be clobbered immediately after.
            // DROP the hot-swap; the UI is disabled during adoption so this only catches
            // a tap that lands before the controls disable (adoption spans the whole session build,
            // not a sub-millisecond window). User re-applies when controls re-enable. (Only the room is
            // reconciled when adoption ends, in endSessionAdoption.)
            // Check is INSIDE the lock (co-located with adoption's own write atomicity) —
            // a call-site check would reinstate a TOCTOU.
            if (_sessionAdopting.value) return
            // Superseded by a newer request (either path): the newer request applies itself.
            if (gen != eqConfigGeneration.get()) return
            if (wantEq) {
                val existing = activeEqProcessor
                if (existing != null) {
                    if (session == null) {
                        // No live session: nothing runs this processor, so a window could never advance (only process() on the
                        // pacing thread advances one). A stranded window retires at once. An idle one takes the edit
                        // with no window: a same-mode graphic edit is the O(1) plan commit (nothing is playing, so nothing steps),
                        // anything else an in-place configure (the next session builds from the configuration regardless).
                        if (existing.isBusy) {
                            existing.destroy()
                            activeEqProcessor = null
                            eqDeferredWhileBusy = false
                        } else if (existing.supportsEdges && existing.mode == config.mode && config.mode == EqMode.GRAPHIC) {
                            preparedEditTarget = existing
                        } else {
                            existing.configure(config.bands, config.preampDb, config.userHeadroomDb, config.mode)
                        }
                    } else if (existing.isBusy) {
                        // A window is running (or the room is fading out): the edit WAITS and re-applies at settle.
                        eqDeferredWhileBusy = true
                        return
                    } else if (existing.supportsEdges && (existing.mode != config.mode || config.mode == EqMode.GRAPHIC)) {
                        // A graphic edit (same mode: the stage FLIP, never a hard switch) or a graphic <-> parametric flip: prepared OFF-lock below.
                        preparedEditTarget = existing
                    } else {
                        // Parametric -> parametric (and the JVM fallback): coefficient smoothing in place.
                        existing.configure(config.bands, config.preampDb, config.userHeadroomDb, config.mode)
                    }
                } else if (session != null) {
                    // Hot-create: EQ was off, now turning on mid-session.
                    // activeDspProcessingRateHz carries ctx.spec.sampleRateHz —
                    // the post-resampler (spec) rate, invariant within a session. Hot-creating
                    // the EQ processor here uses the same spec rate as the session-build site.
                    val sampleRate = activeDspProcessingRateHz
                        .takeIf { it > 0 }
                        ?: return  // Teardown in progress — no session to hot-create EQ for.
                    val newProcessor = try {
                        EqProcessor(
                            sampleRateHz = sampleRate,
                        ).also { it.configure(config.bands, config.preampDb, config.userHeadroomDb, config.mode) }
                    } catch (t: Throwable) {
                        // Fail-safe: if the EQ processor fails to construct mid-
                        // session, null any prior state and force cold-start on
                        // the next track via structuralConfigStale. Bail out of
                        // updateEqConfiguration entirely — the post-construction
                        // diagnostics publish and recomputeLiveFidelity() both
                        // assume a coherent processor state.
                        VoxLog.e(TAG, "EQ hot-swap failed", t)
                        activeEqProcessor?.destroy()
                        activeEqProcessor = null
                        session.activeEqProcessor = null
                        // Publish the post-failure
                        // diagnostics surface before the early return. Without this
                        // the EQ row would remain on its stale pre-failure state
                        // until the next user-driven updateEqConfiguration call.
                        diagnosticsPublisher.updateEq(
                            null,
                            EqStatus.ABSENT,
                        )
                        // Unconditionally force cold-start on next
                        // track boundary.
                        onStructuralConfigStale()
                        // Snapshot atomicity: rebuild the live fidelity snapshot so
                        // activeClassificationInput.structural.dspChain no longer
                        // projects EQUALIZER while activeEqProcessor is null.
                        onDspStateChanged()
                        return
                    }
                    // DECLARED cold fade-in (arch.DSP.1(a)(iii): declared, never silent): the stage enters fading in
                    // from dry, wet cold. Armed BEFORE the processor is published to the pacing loop.
                    val fading = newProcessor.declareColdFadeIn()
                    activeEqProcessor = newProcessor
                    // Inject into active session's pacing loop.
                    session.activeEqProcessor = newProcessor
                    Log.i(TAG, "EQ hot-swap: processor created mid-session (${config.bands.size} bands)" +
                        if (fading) "; declared cold fade-in from dry" else "")
                    if (fading) watchEq(newProcessor)
                }
            } else if (!dspRefused) {
                // EQ disabled or flat: the stage fades to dry and retires. The JVM fallback has no
                // windows, so it retires at once (a test double).
                val existing = activeEqProcessor
                if (existing != null && session == null) {
                    // No live session (stopped, detached): no window can run, and a fade to dry would never advance.
                    // Destroy and retire at once, whatever its state (even a window already stranded); nothing waits any more.
                    existing.destroy()
                    activeEqProcessor = null
                    eqDeferredWhileBusy = false
                } else if (existing != null && !existing.isFadingOut) {
                    if (existing.isBusy) {
                        eqDeferredWhileBusy = true
                        return
                    }
                    if (existing.beginFadeOut()) {
                        Log.i(TAG, "EQ off: fading to dry, then retiring")
                        watchEq(existing)
                    } else {
                        existing.destroy()
                        activeEqProcessor = null
                        session?.activeEqProcessor = null
                    }
                }
            }
            // Under BIT_PERFECT: don't touch activeEqProcessor. If EQ was active
            // before policy switch, let it continue until track ends (Law T4).
        }

        preparedEditTarget?.let { launchEqEdit(it, config, gen) }

        // Update diagnostics immediately (charter.§I.1 — truth in real time).
        publishEqDiagnostics(config)

        // Live fidelity recompute after hot-swap.
        onDspStateChanged()
    }

    /** Republishes the EQ idle diagnostics from the held configuration: the ViewModel calls it once at bind, as its bind-time EQ push did. It reads the live processor and the policy and writes only the diagnostics surface; no audio effect. */
    fun republishEqDiagnostics() {
        eqConfiguration?.let { publishEqDiagnostics(it) }
    }

    /** Publishes the EQ pipeline-card surface from the live processor (its diagnostic caches are set at commit). */
    private fun publishEqDiagnostics(config: EqConfiguration) {
        val eqProc = activeEqProcessor
        val eqDiag: EqDiagnostics?
        val eqStatus: EqStatus
        if (eqProc != null) {
            val activeBands = config.bands.filter { it.altersSignal() }
            val peakBand = activeBands.filter { !it.type.ignoresGain }.maxByOrNull { it.gainDb }
            eqDiag = EqDiagnostics(
                mode = config.mode,
                bandCount = config.bands.size,
                activeBandCount = activeBands.size,
                peakGainDb = eqProc.peakGainDb(),
                peakGainFrequencyHz = peakBand?.frequency ?: 0f,
                autoAttenuationDb = eqProc.autoAttenuationDb(),
                preampDb = eqProc.preampDb(),
                userHeadroomDb = eqProc.userHeadroomDb(),
                effectivePreGainDb = eqProc.effectivePreGainDb(),
            )
            // Five-state doctrine: ACTIVE if bands are doing work, GAIN_STAGING_ONLY if
            // only preamp/headroom.
            eqStatus = if (activeBands.isNotEmpty()) {
                EqStatus.ACTIVE
            } else {
                EqStatus.GAIN_STAGING_ONLY
            }
        } else {
            eqDiag = null
            eqStatus = when {
                currentFidelityPolicy().refusesProcessorChain() -> EqStatus.ABSENT  // a status read, not a hot-swap gate
                !config.enabled -> EqStatus.DISABLED
                config.isFlat() -> EqStatus.FLAT
                else -> EqStatus.ABSENT
            }
        }
        diagnosticsPublisher.updateEq(eqDiag, eqStatus)
    }

    /**
     * The off-lock prepare and the keyed commit of a graphic edit or a mode flip: on a
     * LIVE session the incoming form (a second native state at the new curve, the same geometry or not) is built on [scope]
     * (Dispatchers.Default), never on Main and never on the pacing thread, and published for the pacing thread to warm, catch
     * up and crossfade in: no graphic edit is a hard switch. With no live session a same-mode graphic edit is the kernel
     * plan's O(1) commit (nothing is playing). The commit takes [eqHotSwapLock] and installs only if the generation is still
     * the latest, the processor is still the active one and no session adoption is in flight; a window is only committed
     * while a session is live (it could never advance otherwise; the settle re-applies). A stale preparation is discarded.
     * A refused or failed preparation takes the lawful fallback: fade out, retire, then rebuild with a
     * declared cold fade-in. No in-place reconfigure on a live graphic stage (it would hold the pacing thread's lock through a synthesis).
     */
    private fun launchEqEdit(existing: EqProcessor, config: EqConfiguration, gen: Long) {
        scope.launch(Dispatchers.Default) {
            var prepared: EqPrepared? = null
            try {
                prepared = existing.prepareEdit(config, live = currentSession() != null)
            } catch (t: Throwable) {
                VoxLog.e(TAG, "EQ edit prepare failed; fading out, then rebuilding with a declared cold fade-in", t)
            }
            var committed = false
            var rebuildNow = false
            var resettle = false
            synchronized(eqHotSwapLock) {
                val keyed = !_sessionAdopting.value &&
                    gen == eqConfigGeneration.get() &&
                    activeEqProcessor === existing
                if (!keyed) {
                    // Stale: a newer request (or a session rebuild) owns the outcome.
                    prepared?.let { existing.discardEdit(it) }
                    return@launch
                }
                val sessionLive = currentSession() != null
                if (prepared is EqPrepared.Incoming && !sessionLive) {
                    // The session ended during the prepare: a window could never advance. Drop it; the settle re-applies with no session.
                    existing.discardEdit(prepared)
                    eqDeferredWhileBusy = true
                    resettle = true
                } else if (prepared != null) {
                    committed = existing.commitEdit(prepared)
                }
                if (!committed && !resettle) {
                    prepared?.let { existing.discardEdit(it) }
                    if (existing.isBusy) {
                        eqDeferredWhileBusy = true
                        return@launch
                    }
                    Log.w(TAG, "EQ edit not preparable or refused; fading out, then rebuilding with a declared cold fade-in")
                    eqDeferredWhileBusy = true
                    if (sessionLive && existing.beginFadeOut()) {
                        watchEq(existing)
                    } else {
                        // Destroyed under us: nothing to fade. Unlink, then rebuild at once (outside the lock below).
                        existing.destroy()
                        activeEqProcessor = null
                        currentSession()?.let { if (it.activeEqProcessor === existing) it.activeEqProcessor = null }
                        rebuildNow = true
                    }
                }
            }
            if (rebuildNow || resettle) {
                settleEq()
                return@launch
            }
            if (committed && existing.isBusy) watchEq(existing)
            publishEqDiagnostics(config)
            onDspStateChanged()
        }
    }

    /**
     * Polls an EQ processor that is in a window (cold fade-in, flip) or fading out, on [scope], and settles it when the
     * pacing thread has finished: no allocation and no callback on the pacing thread (it only flips volatile flags);
     * the retirement runs here, off it, reusing the deferred-retire idiom (500 ms defer, then destroy off the lock).
     *
     * A window only advances on the pacing thread, so it belongs to the session that was live when it began: the
     * watcher captures that session and, when [currentSession] is no longer it (stop, USB detach, teardown: [currentSession] is
     * the engine's `activeSession`, nulled by `cleanupSessionState`), ends the window cold ([EqProcessor.abandonWindow]) and settles
     * it, instead of polling for a completion that can never come. A watcher begun with no session settles at once. Whatever
     * way a watcher exits, it settles ([settleEq]), so the deferred flag and the diagnostics end true.
     */
    private fun watchEq(proc: EqProcessor) {
        val owner = currentSession()
        scope.launch(Dispatchers.Default) {
            while (true) {
                delay(SETTLE_POLL_MS)
                proc.reapRetiredForms()
                if (proc.isDestroyed || activeEqProcessor !== proc) {
                    // Rebuilt or replaced (a new session's adoption destroys it): its owner destroys it; a waiting edit still settles.
                    settleEq()
                    return@launch
                }
                if (owner == null || currentSession() !== owner) {
                    abandonEqWindow(proc)
                    return@launch
                }
                if (proc.isRetireDue) {
                    retireEq(proc)
                    return@launch
                }
                if (!proc.isBusy) {
                    proc.reapRetiredForms()  // a flip completed since the reap above: free its old state now, off the pacing thread
                    if (proc.warmFellCold) Log.i(TAG, "EQ flip: declared cold start (no input history to warm from)")
                    settleEq()
                    return@launch
                }
            }
        }
    }

    /**
     * The session a window belonged to is gone: the window is ended cold. A fade to dry (retire-due) retires at once; a cold
     * fade-in or a flip completes, leaving the processor idle and unlinked from nothing; then the settle re-applies any edit
     * that waited (with no session, [applyEqConfigurationLocked] retires or edits in place, never starts a window).
     */
    private fun abandonEqWindow(proc: EqProcessor) {
        proc.abandonWindow()
        if (proc.isRetireDue) {
            retireEq(proc)
            return
        }
        proc.reapRetiredForms()
        eqConfiguration?.let { publishEqDiagnostics(it) }
        onDspStateChanged()
        settleEq()
    }

    /**
     * Retirement after the fade to dry: the engine and session fields are nulled under the hot-swap lock,
     * [onDspStateChanged] republishes the chain (EQUALIZER leaves; the HeadroomApplier engages, its own 20 ms ramp),
     * and the native handle is destroyed deferred, off the pacing thread.
     */
    private fun retireEq(proc: EqProcessor) {
        synchronized(eqHotSwapLock) {
            if (activeEqProcessor === proc) {
                activeEqProcessor = null
                val session = currentSession()
                if (session != null && session.activeEqProcessor === proc) session.activeEqProcessor = null
            }
        }
        scope.launch(Dispatchers.IO) {
            delay(500L)
            proc.destroy()
        }
        eqConfiguration?.let { publishEqDiagnostics(it) }
        onDspStateChanged()
        settleEq()
    }

    /** A window ended or the processor retired: an edit that waited for it is re-applied with the latest configuration. */
    private fun settleEq() {
        var reapply: EqConfiguration? = null
        synchronized(eqHotSwapLock) {
            if (eqDeferredWhileBusy) {
                eqDeferredWhileBusy = false
                reapply = eqConfiguration
            }
        }
        reapply?.let { applyEqConfigurationLocked(it, eqConfigGeneration.get()) }
    }

    // The room's desired state is held in ONE place, [convolverConfiguration] with [loadedConvolverIr]
    // (the engine's intent). It is written only by the three delta acts below, the cold seed and the startup restore's commit, each under
    // [convolverHotSwapLock] and each followed by one [applyConvolverHotSwap], which is the reconcile of that intent against
    // what is built. Nothing built is recorded: "built" is read from the live processor, "failed" from [roomBuildFailureRecord].

    /**
     * The master switch, as a delta on the engine's intent: the wanted configuration with [enabled] set. Every config change
     * hot-swaps the processor so the new state takes effect on the next pacing-loop block; the reservoir still carries
     * pre-swap samples (the user's Apply Now tap drains it). An off act clears the failure record (its key changed), under the
     * lock and before the adoption backstop, so an off-then-on during adoption retries when adoption ends.
     */
    fun setRoomEnabled(enabled: Boolean) {
        synchronized(convolverHotSwapLock) {
            convolverConfiguration = (convolverConfiguration ?: ConvolverConfiguration()).copy(enabled = enabled)
            if (!enabled) clearRoomBuildFailure()
            applyConvolverHotSwap()
        }
        // Convolver is not a stale axis.
        onDspStateChanged()
    }

    /**
     * Load a freshly decoded [ir] as the wanted room, as a delta on the engine's intent: the IR, its [uri] and its
     * [displayName] are written together, under [convolverHotSwapLock] (the master switch is untouched), and the processor is
     * hot-swapped so the new IR is in the audio chain at once. Called by the ViewModel after [ConvolverIrLoader] decodes a
     * WAV file. A load changes the failure record's key, so it clears the record before the adoption backstop. It outranks the
     * startup restore: a restore still pending is dropped and the restore's own record is cleared; the pick owns
     * the card.
     */
    fun loadRoom(ir: ConvolverIr, displayName: String, uri: String) {
        synchronized(convolverHotSwapLock) {
            convolverConfiguration = (convolverConfiguration ?: ConvolverConfiguration())
                .copy(activeIrUri = uri, activeIrDisplayName = displayName)
            loadedConvolverIr = ir
            clearRoomBuildFailure()
            endRestoreForRoomActLocked()
            applyConvolverHotSwap()
        }
        onDspStateChanged()
    }

    /**
     * Drop the wanted room, as a delta on the engine's intent: the IR, its URI and its display name are cleared together
     * (the master switch is untouched) and the convolver processor fades to dry and retires. The reservoir still carries
     * convolved samples from before this call; the user's Apply Now tap drains it and replays the recent past dry. A clear
     * changes the failure record's key, so it clears the record before the adoption backstop. Like [loadRoom], it outranks
     * the startup restore.
     */
    fun clearRoom() {
        synchronized(convolverHotSwapLock) {
            convolverConfiguration = (convolverConfiguration ?: ConvolverConfiguration())
                .copy(activeIrUri = null, activeIrDisplayName = null)
            loadedConvolverIr = null
            clearRoomBuildFailure()
            endRestoreForRoomActLocked()
            applyConvolverHotSwap()
        }
        onDspStateChanged()
    }

    /**
     * The room's cold seed, called only by [seedDspSettings]: the stored configuration, handed over once per engine instance before
     * any act. FIRST WINS: when the engine already holds an intent nothing is written. The seed carries no IR: the startup restore
     * ([armRoomRestore], [restoreRoom]) opens the saved file again. A seed that took is recorded as
     * [roomSeedFromStore], the write-behind's first skip value. The caller publishes ([onDspStateChanged]).
     */
    private fun seedRoomIntent(config: ConvolverConfiguration) {
        synchronized(convolverHotSwapLock) {
            if (convolverConfiguration != null) return
            convolverConfiguration = config
            roomSeedFromStore = config
            applyConvolverHotSwap()
        }
    }

    /**
     * The stored room configuration this engine was seeded with, or null when no seed from a successful store read has landed.
     * The ViewModel's write-behind starts only when it is non-null, and skips an intent equal to it: an unseeded engine
     * default is never written over the store.
     */
    @Volatile var roomSeedFromStore: ConvolverConfiguration? = null
        private set

    /**
     * The four saved DSP settings, handed to the engine ONCE when the service starts, before any session. A null argument is a store that could not be read: that setting stays at the engine default and nothing is
     * written. EQ, crossfeed and auditory compensation are assigned through their plain fields (no hot-swap, no debounce: with
     * no session there is nothing to swap); the room goes through [seedRoomIntent]'s first-wins seed. It then publishes the idle
     * state ONCE, so the idle readouts read as they did when the app opened them: the EQ diagnostics surface
     * ([publishEqDiagnostics]) and the live-fidelity recompute ([onDspStateChanged], a no-op with no classification input).
     * Called after the fidelity-policy seed: the EQ status reads the policy.
     */
    fun seedDspSettings(
        eq: EqConfiguration?,
        crossfeed: CrossfeedConfiguration?,
        auditoryComp: AuditoryCompConfiguration?,
        room: ConvolverConfiguration?,
    ) {
        if (eq != null) eqConfiguration = eq
        if (crossfeed != null) crossfeedConfiguration = crossfeed
        if (auditoryComp != null) auditoryCompConfiguration = auditoryComp
        if (room != null) seedRoomIntent(room)
        eqConfiguration?.let { publishEqDiagnostics(it) }
        onDspStateChanged()
    }

    // The restore never makes a session wait. ONE flag,
    // [roomRestorePending], held under [convolverHotSwapLock]: set by [armRoomRestore], cleared by whichever act comes first: the
    // restore's own commit or failure, a pick or a Clear, or the first session start of either lane ([abandonRoomRestore]). Every later
    // act finds it false and does nothing. [onDspStateChanged] runs after the lock is released.

    private var roomRestorePending = false

    @VisibleForTesting
    internal val roomRestorePendingForTest: Boolean get() = synchronized(convolverHotSwapLock) { roomRestorePending }

    private val _roomRestoreFailure = MutableStateFlow<ConvolverIrLoader.LoadResult.Failure?>(null)

    /**
     * The startup restore's failure, stated on the card (the ViewModel derives its sentence from this flow): the saved file could not be opened, or could
     * not be opened in time. Null when there is none. It is published inside [convolverHotSwapLock] (a StateFlow set takes
     * no lock) so a later act's clear can never be overtaken by an earlier winner's publish. A pick or a Clear clears it; the
     * master switch ([setRoomEnabled]) leaves it standing, since the room is still not loaded. A pick's start clears it
     * ([clearRoomRestoreFailure]).
     */
    val roomRestoreFailure: StateFlow<ConvolverIrLoader.LoadResult.Failure?> = _roomRestoreFailure.asStateFlow()

    /**
     * Arms the startup restore when the seeded intent names a saved file and holds no IR: the restore becomes pending. Answers
     * whether it armed; when it did not, no restore is owed. Called once by the service after the seed, before any session.
     */
    fun armRoomRestore(): Boolean = synchronized(convolverHotSwapLock) {
        if (convolverConfiguration?.activeIrUri == null || loadedConvolverIr != null) return@synchronized false
        roomRestorePending = true
        true
    }

    /** Caller holds [convolverHotSwapLock]. A room act's effect on the restore: its record is cleared and a pending restore is dropped. */
    private fun endRestoreForRoomActLocked() {
        _roomRestoreFailure.value = null
        roomRestorePending = false
    }

    /**
     * A pick's start: clears the restore's failure record so the card's sentence is the pick's own. It clears the record only and
     * does NOT end a pending restore (the pick's own [loadRoom], or a Clear, does that). Under [convolverHotSwapLock], like every
     * record write.
     */
    fun clearRoomRestoreFailure() {
        synchronized(convolverHotSwapLock) { _roomRestoreFailure.value = null }
    }

    /** Caller holds [convolverHotSwapLock]. The restore's "not opened in time" failure, naming the saved file. */
    private fun notOpenedInTimeLocked() = ConvolverIrLoader.LoadResult.Failure(
        reason = ConvolverIrLoader.FailureReason.NOT_OPENED_IN_TIME,
        detail = "IR file was not opened before playback started",
        restore = true,
        name = convolverConfiguration?.activeIrDisplayName,
    )

    /**
     * The startup restore's commit: installs [ir] as the loaded room only while the restore is still pending. While it is
     * pending only a pick or a Clear can change the saved file or the IR (the master switch changes only `enabled`), and both end it, so a pending restore's intent is still the
     * saved room and holds no IR. It writes the IR and clears the failure record, and nothing more: NO reconcile runs here, so a
     * room can never be switched on mid-song by this act. The first session builds the room from the intent. It never marks
     * anything dirty. A restore that is no longer pending (a pick, a Clear, a session start, its own failure) finds the flag false
     * and installs nothing. Answers whether it installed.
     */
    fun restoreRoom(ir: ConvolverIr): Boolean {
        synchronized(convolverHotSwapLock) {
            if (!roomRestorePending) return false
            roomRestorePending = false
            loadedConvolverIr = ir
            clearRoomBuildFailure()
            _roomRestoreFailure.value = null
        }
        onDspStateChanged()
        return true
    }

    /**
     * The startup restore's own failure (the file could not be opened or read, or the loader refused it): stated, the stored URI
     * and name kept. Takes effect only while the restore is pending; otherwise it does nothing and publishes nothing.
     */
    fun failRoomRestore(failure: ConvolverIrLoader.LoadResult.Failure) {
        synchronized(convolverHotSwapLock) {
            if (!roomRestorePending) return
            roomRestorePending = false
            _roomRestoreFailure.value = failure
        }
    }

    /**
     * A session of either lane is starting and the restore is still pending: it is out of time. The restore is dropped and the "not opened in time" sentence is stated; the read already under way is left to
     * finish, finds the flag false and installs nothing. The room stays off until re-picked, and the stored URI and name are kept.
     * When the restore is not pending it does nothing.
     */
    fun abandonRoomRestore() {
        synchronized(convolverHotSwapLock) {
            if (!roomRestorePending) return
            roomRestorePending = false
            _roomRestoreFailure.value = notOpenedInTimeLocked()
        }
    }

    /**
     * Reconcile the engine's intent ([convolverConfiguration], [loadedConvolverIr]) with the live chain (arch.DSP.2 as amended). The decision is taken under
     * [convolverHotSwapLock]; every heavy step runs on [scope] (Dispatchers.Default) OFF it, never on Main and never on the
     * pacing thread. It is idempotent, and is called by each delta act, at a window's settle, and at the end of a session's
     * adoption ([endSessionAdoption]). In order:
     * - Adoption in flight: nothing (the backstop); [endSessionAdoption] reconciles when it ends.
     * - Room off, or no live session: the stage fades to dry and RETIRES ([watchConvolver], [retireConvolver]). With no live
     *   session nothing runs the processor and no window could advance, so it is unlinked and destroyed at once.
     *   The failure record is cleared when no room is wanted, and [convGeneration] is bumped, so a build in flight is superseded.
     * - A window runs (a fade, a flip): the request WAITS ([convDeferredWhileBusy]) and is re-applied at settle, after a
     *   [convGeneration] bump.
     * - Built or failed already matches the intent: nothing, and NO [convGeneration] bump, so a no-op never supersedes a build
     *   in flight. Built matches when the processor's committed kernel is the wanted IR (by [ConvolverIr.rawSamples]
     *   identity: [ConvolverIr.equals] excludes it on purpose) at the live rate; failed matches when the failure record names
     *   that identity and rate, so a failed room is not retried until its key changes.
     * - Otherwise the build is launched. Room absent: the IR is resampled to the session rate off-lock, the
     *   processor is constructed off-lock, and it is installed keyed by (generation, processor identity, adoption gate) with a
     *   DECLARED cold fade-in from dry. Room present (an IR swap): the new IR's state is built off-lock and published as the
     *   processor's incoming form ([ConvolverProcessor.commitFlip]); the pacing thread warms it from the input history,
     *   catches it up and crossfades the old room into the new (the stage FLIP): never a hard switch at a block
     *   boundary. A refused commit falls back to fade-out, retire, then a fresh cold fade-in, never a cut. A reconcile that
     *   launches while a build is in flight supersedes it by [convGeneration] at commit; only one ever commits.
     *
     * [onDspStateChanged] MUST be called by the caller AFTER this method returns (reentrancy ban); the
     * asynchronous steps call it themselves when they install or retire.
     *
     * **Use-after-free:** the native destroy of a retired processor is deferred 500 ms on
     * Dispatchers.IO; the structural close is [ConvolverProcessor.nativeCallLock].
     */
    fun applyConvolverHotSwap() {
        synchronized(convolverHotSwapLock) {
            // Adoption backstop: see applyEqConfigurationLocked.
            // Check is INSIDE convolverHotSwapLock — not at the call site — to avoid a TOCTOU.
            // The act is NOT lost: the delta act wrote the intent, and endSessionAdoption reconciles.
            if (_sessionAdopting.value) return
            val session = currentSession()
            val config = convolverConfiguration
            val ir = loadedConvolverIr
            val dspRefused = currentFidelityPolicy().refusesProcessorChain()
            // activeDspProcessingRateHz carries ctx.spec.sampleRateHz —
            // the post-resampler (spec) rate.
            val sampleRate = activeDspProcessingRateHz
                .takeIf { it > 0 }
            val channelCount = currentChannelCount()

            // "Want convolver in chain" predicate — mirrors the instantiation gate in
            // executeCreateFloatSession. No rate-match guard:
            // the off-lock resample handles any mismatch transparently.
            val wantConvolver = config != null
                && config.enabled
                && ir != null
                && !dspRefused
                && sampleRate != null

            val existing = activeConvolverProcessor

            // Nothing to build (convolver off, or no live session to inject into).
            if (!wantConvolver || session == null) {
                convGeneration.incrementAndGet()  // an in-flight build is superseded
                // No room wanted (room off, no IR, a refusing policy, or no live DSP rate): nothing wanted, nothing failed.
                if (!wantConvolver) clearRoomBuildFailure()
                if (existing != null) fadeOutOrRetireConvolver(existing, session)
                return
            }
            if (existing != null && existing.isBusy) {
                // A window is running (or the room is fading out): the request WAITS and re-applies at settle.
                convGeneration.incrementAndGet()
                convDeferredWhileBusy = true
                return
            }
            // The derived no-op (no record of what was built): the live processor already holds the wanted IR at this rate, or the
            // failure record already names it. No generation bump, so a build in flight is not superseded by a no-op.
            if (roomBuiltMatches(existing, ir!!, sampleRate!!) || roomFailedMatches(ir, sampleRate)) return
            val gen = convGeneration.incrementAndGet()
            launchConvolverBuild(gen, existing, session, ir, sampleRate, channelCount)
        }
    }

    /**
     * Caller holds [convolverHotSwapLock] and has found [existing] not busy. True when [existing] is a live processor whose
     * committed kernel is [ir] (reference identity of [ConvolverIr.rawSamples]; the re-fit preserves it) at [rateHz].
     */
    private fun roomBuiltMatches(existing: ConvolverProcessor?, ir: ConvolverIr, rateHz: Int): Boolean {
        if (existing == null || existing.isDestroyed) return false
        val facts = existing.committedIrFacts
        return facts.ir.rawSamples === ir.rawSamples && facts.finalRateHz == rateHz
    }

    /** Caller holds [convolverHotSwapLock]. True when the failure record names [ir]'s identity and [rateHz]: that room is stated, not retried. */
    private fun roomFailedMatches(ir: ConvolverIr, rateHz: Int): Boolean {
        val failure = roomBuildFailureRecord ?: return false
        return failure.rateHz == rateHz && roomBuildFailureIr === ir.rawSamples
    }

    /** Caller holds [convolverHotSwapLock]. Fades [existing] to dry and retires it; no live session retires at once. */
    private fun fadeOutOrRetireConvolver(existing: ConvolverProcessor, session: PacedStreamingSession?) {
        if (session == null) {
            // No live session: no window can advance (only process() on the pacing thread advances one), so whatever state the
            // processor is in, even a fade already stranded, it is unlinked and destroyed now, and nothing waits any more.
            convDeferredWhileBusy = false
            unlinkConvolver(existing, null)
            return
        }
        if (existing.isFadingOut) return
        if (existing.isBusy) {
            convDeferredWhileBusy = true
            return
        }
        if (existing.beginFadeOut()) {
            Log.i(TAG, "Convolver off: fading to dry, then retiring")
            watchConvolver(existing)
            return
        }
        unlinkConvolver(existing, session)
    }

    /**
     * Caller holds [convolverHotSwapLock]. Unlinks [existing] from the session; the native destroy is deferred to avoid
     * use-after-free with an in-flight pacing iteration (belt: nativeCallLock; suspender: the 500 ms defer).
     */
    private fun unlinkConvolver(existing: ConvolverProcessor, session: PacedStreamingSession?) {
        if (activeConvolverProcessor === existing) activeConvolverProcessor = null
        if (session != null && session.activeConvolverProcessor === existing) session.activeConvolverProcessor = null
        scope.launch(Dispatchers.IO) {
            delay(500L)
            existing.destroy()
        }
    }

    /** The key a prepared convolver build must still hold at its commit. Caller holds [convolverHotSwapLock]. */
    private fun convolverKeyHolds(gen: Long, existing: ConvolverProcessor?, session: PacedStreamingSession): Boolean =
        !_sessionAdopting.value &&
            gen == convGeneration.get() &&
            activeConvolverProcessor === existing &&
            currentSession() === session

    private fun launchConvolverBuild(
        gen: Long,
        existing: ConvolverProcessor?,
        session: PacedStreamingSession,
        ir: ConvolverIr,
        sampleRate: Int,
        channelCount: Int,
    ) {
        scope.launch(Dispatchers.Default) {
            try {
                // Re-resample the IR to the session rate OFF the hot-swap lock (as [reresampleIrIfNeeded] documents).
                val irForSession = reresampleIrIfNeeded(ir, sampleRate)
                if (irForSession == null) {
                    failConvolverBuild(gen, existing, session, sampleRate, ir.rawSamples, RoomBuildFailure.Reason.REFIT)
                } else if (existing != null) {
                    flipConvolverKernel(gen, existing, session, irForSession)
                } else {
                    installNewConvolver(gen, session, irForSession, sampleRate, channelCount)
                }
            } catch (t: Throwable) {
                VoxLog.e(TAG, "Convolver hot-swap failed", t)
                failConvolverBuild(gen, existing, session, sampleRate, ir.rawSamples, RoomBuildFailure.Reason.BUILD)
            }
            onDspStateChanged()
        }
    }

    /**
     * Resample or construction failed. A superseded request is silent (the newer one owns the outcome). Otherwise the
     * old processor's IR is no longer the configured one: it fades out and retires, and the fail-safe fires:
     * the next track boundary goes through TRANSPORT_CYCLE.
     * Must use forceStructuralConfigStale (unconditional), not markStructuralConfigStaleIfDiverged (OR-up only).
     * [irRawSamples] is the identity of the IR whose fit or build failed (the failure record's key, with [rateHz]).
     */
    private fun failConvolverBuild(
        gen: Long,
        existing: ConvolverProcessor?,
        session: PacedStreamingSession,
        rateHz: Int,
        irRawSamples: FloatArray,
        reason: RoomBuildFailure.Reason,
    ) {
        synchronized(convolverHotSwapLock) {
            if (!convolverKeyHolds(gen, existing, session)) return
            setRoomBuildFailure(RoomBuildFailure(rateHz, reason), irRawSamples)  // stated on the card while the room is wanted and none is built
            if (existing != null) fadeOutOrRetireConvolver(existing, session)
            onStructuralConfigStale()
        }
    }

    /** What [buildSessionConvolver] built: the room's processor, or null with the [RoomBuildFailure] when a wanted room failed. */
    internal data class SessionRoomBuild(
        val processor: ConvolverProcessor?,
        val failure: RoomBuildFailure?,
        /** The identity ([ConvolverIr.rawSamples]) of the IR whose fit or build failed; non-null exactly when [failure] is. */
        val failedIrRawSamples: FloatArray? = null,
    )

    /**
     * The session-build arm: a wanted room that could not be built is stated, never dropped. Builds the session's
     * convolver when [config] is enabled, [ir] is loaded and the policy does not [refusesProcessorChain]; otherwise no
     * processor and no failure. A null re-fit is REFIT and any Throwable is BUILD: each is recorded
     * ([recordRoomBuildFailure], at [sampleRateHz]) before it returns, and its fact rides to the card in the result; the
     * session's adoption re-writes the record to the adopted session's own outcome ([adoptSessionProcessors]).
     *
     * A SUPERSEDED IR is not a failure: [reresampleIrIfNeeded] also answers null when [loadedConvolverIr]
     * was replaced or cleared while it ran (its resurrection guard). Then the IR loaded NOW is fitted once instead (a
     * concurrent fit of the same IR that won answers at once, already at the rate); a cleared IR is a room not wanted. Only a
     * re-fit of the IR still loaded that answers null is REFIT; superseded again, nothing is stated. The failure names the IR whose
     * fit failed (its [ConvolverIr.rawSamples] identity), which in that supersede branch is the IR loaded NOW, not the snapshot;
     * the record and the result's failure carry the same identity, so adoption re-writes it unchanged.
     */
    internal fun buildSessionConvolver(
        config: ConvolverConfiguration?,
        ir: ConvolverIr?,
        sampleRateHz: Int,
        channelCount: Int,
        refusesProcessorChain: Boolean,
    ): SessionRoomBuild {
        if (config == null || !config.enabled || ir == null || refusesProcessorChain) return SessionRoomBuild(null, null)
        // The IR whose fit or build fails is the failure's identity: the snapshot, or [loadedConvolverIr] when that superseded it.
        var failedIr: ConvolverIr = ir
        return try {
            var irForSession = reresampleIrIfNeeded(ir, sampleRateHz)
            if (irForSession == null) {
                val current = loadedConvolverIr
                if (current?.rawSamples !== ir.rawSamples) {
                    if (current == null) return SessionRoomBuild(null, null)  // cleared while it was fitted: no room wanted
                    Log.i(TAG, "Convolver IR was superseded while it was fitted to $sampleRateHz Hz; fitting the IR loaded now")
                    failedIr = current
                    irForSession = reresampleIrIfNeeded(current, sampleRateHz)
                    if (irForSession == null && loadedConvolverIr?.rawSamples !== current.rawSamples) return SessionRoomBuild(null, null)
                }
            }
            if (irForSession == null) {
                Log.w(TAG, "Convolver IR could not be fitted to $sampleRateHz Hz; continuing without convolver")
                val failure = RoomBuildFailure(sampleRateHz, RoomBuildFailure.Reason.REFIT)
                recordRoomBuildFailure(failure.rateHz, failure.reason, failedIr.rawSamples)
                SessionRoomBuild(null, failure, failedIr.rawSamples)
            } else SessionRoomBuild(
                ConvolverProcessor(
                    sampleRateHz = sampleRateHz,
                    channelCount = channelCount,
                    blockSize = ConvolverProcessor.DEFAULT_BLOCK_SIZE,
                    ir = irForSession,
                ),
                null,
            )
        } catch (t: Throwable) {
            VoxLog.e(TAG, "Convolver instantiation failed; continuing without convolver", t)
            val failure = RoomBuildFailure(sampleRateHz, RoomBuildFailure.Reason.BUILD)
            recordRoomBuildFailure(failure.rateHz, failure.reason, failedIr.rawSamples)
            SessionRoomBuild(null, failure, failedIr.rawSamples)
        }
    }

    /** Room on, absent: construct off-lock, install keyed, with the declared cold fade-in from dry. */
    private fun installNewConvolver(
        gen: Long,
        session: PacedStreamingSession,
        irForSession: ConvolverIr,
        sampleRate: Int,
        channelCount: Int,
    ) {
        // The constructor runs the IR's double-double transforms (199 ms measured on the G8's prime core at 131,072 taps,
        // a best case; slower cores are unmeasured): OFF-lock, so a concurrent
        // request, the pacing loop and the adoption gate are never held behind it.
        val processor = ConvolverProcessor(
            sampleRateHz = sampleRate,
            channelCount = channelCount,
            blockSize = ConvolverProcessor.DEFAULT_BLOCK_SIZE,
            ir = irForSession,
        )
        var installed = false
        synchronized(convolverHotSwapLock) {
            if (convolverKeyHolds(gen, null, session)) {
                processor.declareColdFadeIn()
                activeConvolverProcessor = processor
                session.activeConvolverProcessor = processor
                clearRoomBuildFailure()
                installed = true
                Log.i(TAG, "Convolver hot-swap: processor created mid-session " +
                    "(${irForSession.taps} taps, ${irForSession.channels}ch, rate=$sampleRate); declared cold fade-in from dry")
                watchConvolver(processor)
            }
        }
        if (!installed) processor.destroy()  // stale: never published, never audible
    }

    /** Room on, present (an IR swap): the incoming state is built off-lock and committed keyed as the stage FLIP; a refusal falls back to retire then rebuild. */
    private fun flipConvolverKernel(
        gen: Long,
        existing: ConvolverProcessor,
        session: PacedStreamingSession,
        irForSession: ConvolverIr,
    ) {
        val kernel = existing.prepareFlip(irForSession)
        var rebuildNow = false
        synchronized(convolverHotSwapLock) {
            if (!convolverKeyHolds(gen, existing, session)) {
                kernel?.let { existing.discardFlip(it) }
                return
            }
            if (kernel != null && existing.commitFlip(kernel)) {
                republishRoomIr()  // the committed kernel is the room that plays now
                clearRoomBuildFailure()
                Log.i(TAG, "Convolver hot-swap: warm flip (crossfade) " +
                    "(${irForSession.taps} taps, ${irForSession.channels}ch, rate=${irForSession.finalRateHz})")
                watchConvolver(existing)  // the window runs on the pacing thread; the watcher settles it (and a waiting request)
                return
            }
            kernel?.let { existing.discardFlip(it) }
            // Refused (a window is running, destroyed) or not preparable: the old room fades out and retires; the settle then
            // rebuilds with a declared cold fade-in. No cut, no silent drop.
            Log.w(TAG, "Convolver flip refused; fading out, then rebuilding")
            if (existing.isBusy) {
                convDeferredWhileBusy = true
            } else if (existing.beginFadeOut()) {
                convDeferredWhileBusy = true
                watchConvolver(existing)
            } else {
                unlinkConvolver(existing, session)
                rebuildNow = true
            }
        }
        if (rebuildNow) {
            applyConvolverHotSwap()
        }
    }

    /**
     * See [watchEq], whose session rule applies unchanged: the convolver's window (cold fade-in, fade to dry, flip) is
     * watched for completion, and ended cold ([ConvolverProcessor.abandonWindow]) when the session it began under is gone.
     */
    private fun watchConvolver(proc: ConvolverProcessor) {
        val owner = currentSession()
        scope.launch(Dispatchers.Default) {
            while (true) {
                delay(SETTLE_POLL_MS)
                proc.reapRetiredForms()
                if (proc.isDestroyed || activeConvolverProcessor !== proc) {
                    settleConvolver()  // replaced or destroyed (a new session's adoption): a waiting request still settles
                    return@launch
                }
                if (owner == null || currentSession() !== owner) {
                    abandonConvolverWindow(proc)
                    return@launch
                }
                if (proc.isRetireDue) {
                    retireConvolver(proc)
                    return@launch
                }
                if (!proc.isBusy) {
                    proc.reapRetiredForms()  // a flip completed since the reap above: free its old state now, off the pacing thread
                    if (proc.warmFellCold) Log.i(TAG, "Convolver flip: declared cold start (not enough input history to warm from)")
                    settleConvolver()
                    return@launch
                }
            }
        }
    }

    /** The session a convolver window belonged to is gone: end it cold; a fade to dry retires at once, anything else settles. */
    private fun abandonConvolverWindow(proc: ConvolverProcessor) {
        proc.abandonWindow()
        if (proc.isRetireDue) {
            retireConvolver(proc)
            return
        }
        proc.reapRetiredForms()
        onDspStateChanged()
        settleConvolver()
    }

    /** Retirement after the fade to dry, reusing the deferred-retire idiom of [unlinkConvolver]. */
    private fun retireConvolver(proc: ConvolverProcessor) {
        synchronized(convolverHotSwapLock) {
            unlinkConvolver(proc, currentSession())
        }
        onDspStateChanged()
        settleConvolver()
    }

    /** A window ended or the processor retired: a request that waited for it is re-applied. */
    private fun settleConvolver() {
        var again = false
        synchronized(convolverHotSwapLock) {
            if (convDeferredWhileBusy) {
                convDeferredWhileBusy = false
                again = true
            }
        }
        if (again) {
            applyConvolverHotSwap()
            onDspStateChanged()
        }
    }


    /**
     * Update crossfeed configuration with mid-session hot-swap.
     *
     * Stores the new config, hot-swaps the processor, and signals [onDspStateChanged]
     * so the pipeline card and badge reflect truth immediately.
     */
    fun updateCrossfeedConfiguration(config: CrossfeedConfiguration) {
        crossfeedConfiguration = config
        applyCrossfeedHotSwap()
        onDspStateChanged()
    }

    /**
     * Hot-swap the crossfeed processor to reflect the current crossfeed configuration.
     * Mirrors [applyConvolverHotSwap] but simpler: no IR loading, no rate-matching —
     * just destroy old, construct new from the current config's preset and custom voicing.
     *
     * Body serialized on [crossfeedHotSwapLock]. [onDspStateChanged] MUST be called
     * by the caller AFTER this method returns (reentrancy ban).
     *
     * CrossfeedProcessor is pure Kotlin (no native resources); destroy() is a no-op.
     * We still null-then-create to match the Convolver pattern and ensure the pacing
     * loop never sees a half-configured processor.
     */
    fun applyCrossfeedHotSwap() = synchronized(crossfeedHotSwapLock) {
        // Adoption backstop: see applyEqConfigurationLocked.
        // Check is INSIDE crossfeedHotSwapLock — not at the call site — to avoid a TOCTOU.
        if (_sessionAdopting.value) return@synchronized
        val session = currentSession()
        val config = crossfeedConfiguration
        val dspRefused = currentFidelityPolicy().refusesProcessorChain()
        // activeDspProcessingRateHz carries ctx.spec.sampleRateHz —
        // the post-resampler (spec) rate, invariant within a session. Hot-create and
        // session-build CrossfeedProcessor both use this rate; they are always consistent.
        val sampleRate = activeDspProcessingRateHz
            .takeIf { it > 0 }
        val channelCount = currentChannelCount()

        val wantCrossfeed = config != null
            && config.enabled
            && !dspRefused
            && sampleRate != null

        // Unlink the existing processor from the session.
        val existing = activeCrossfeedProcessor
        if (existing != null) {
            activeCrossfeedProcessor = null
            session?.activeCrossfeedProcessor = null
            existing.destroy()
        }

        if (!wantCrossfeed) return@synchronized

        // Only attempt hot-create if there's a live session to inject into.
        if (session == null) return@synchronized

        try {
            val newProcessor = CrossfeedProcessor(
                sampleRateHz = sampleRate!!,
                preset = config!!.preset,
                custom = config.custom,
                channelCount = channelCount,
            )
            activeCrossfeedProcessor = newProcessor
            session.activeCrossfeedProcessor = newProcessor
            Log.i(TAG, "Crossfeed hot-swap: processor created mid-session " +
                "(preset=${config.preset.name}, voicing=${newProcessor.voicing}, rate=$sampleRate)")
        } catch (t: Throwable) {
            VoxLog.e(TAG, "Crossfeed hot-swap failed", t)
            activeCrossfeedProcessor = null
            session.activeCrossfeedProcessor = null
            onStructuralConfigStale()
        }
    }


    /**
     * Update auditory compensation configuration with mid-session hot-swap.
     *
     * Stores the new config, hot-swaps the processor, and signals [onDspStateChanged]
     * so the pipeline card and badge reflect truth immediately.
     */
    fun updateAuditoryCompConfiguration(config: AuditoryCompConfiguration) {
        auditoryCompConfiguration = config
        applyAuditoryCompHotSwap()
        onDspStateChanged()
    }

    /**
     * Hot-swap the auditory compensation processor to reflect the current configuration.
     * Mirrors [applyCrossfeedHotSwap].
     *
     * Body serialized on [auditoryCompHotSwapLock]. [onDspStateChanged] MUST be called
     * by the caller AFTER this method returns (reentrancy ban).
     *
     * AuditoryCompProcessor is pure Kotlin (no native resources); destroy() is a no-op.
     */
    fun applyAuditoryCompHotSwap() = synchronized(auditoryCompHotSwapLock) {
        // Adoption backstop: see applyEqConfigurationLocked.
        // Check is INSIDE auditoryCompHotSwapLock — not at the call site — to avoid a TOCTOU.
        if (_sessionAdopting.value) return@synchronized
        val session = currentSession()
        val config = auditoryCompConfiguration
        val dspRefused = currentFidelityPolicy().refusesProcessorChain()
        // activeDspProcessingRateHz carries ctx.spec.sampleRateHz —
        // the post-resampler (spec) rate, invariant within a session. Hot-create and
        // session-build AuditoryCompProcessor both use this rate; they are always consistent.
        val sampleRate = activeDspProcessingRateHz
            .takeIf { it > 0 }
        val channelCount = currentChannelCount()

        val wantAuditoryComp = config != null
            && config.enabled
            && !dspRefused
            && sampleRate != null

        // Unlink the existing processor from the session.
        val existing = activeAuditoryCompProcessor
        if (existing != null) {
            activeAuditoryCompProcessor = null
            session?.activeAuditoryCompProcessor = null
            existing.destroy()
        }

        if (!wantAuditoryComp) return@synchronized

        // Only attempt hot-create if there's a live session to inject into.
        if (session == null) return@synchronized

        try {
            val newProcessor = AuditoryCompProcessor(
                sampleRateHz = sampleRate!!,
                referenceLevelDb = config!!.referenceLevelDb,
                channelCount = channelCount,
            )
            activeAuditoryCompProcessor = newProcessor
            session.activeAuditoryCompProcessor = newProcessor
            Log.i(TAG, "AuditoryComp hot-swap: processor created mid-session " +
                "(refLevel=${config.referenceLevelDb}, rate=$sampleRate)")
        } catch (t: Throwable) {
            VoxLog.e(TAG, "AuditoryComp hot-swap failed", t)
            activeAuditoryCompProcessor = null
            session.activeAuditoryCompProcessor = null
            onStructuralConfigStale()
        }
    }

    // Post-resampler processors (EQ, Crossfeed, AuditoryComp, Convolver) are constructed at
    // ctx.spec.sampleRateHz at session-build time and remain at that rate for the life of the
    // session. activeDspProcessingRateHz carries the spec rate, invariant within a session.
    // Cross-rate same-regime drain-swaps do not touch post-resampler processors.
    // SessionCreationDispatcher.onResamplerReconfigured carries only recomputeLiveFidelity()
    // and ResamplerConfiguration diagnostics duties.

    /**
     * Live fidelity recompute after EQ/Convolver/Crossfeed/AuditoryComp
     * hot-swap.
     *
     * Rebuilds the seven hot-managed DSP stages (TEMPERED, EQUALIZER, CROSSFEED, AUDITORY_COMPENSATION,
     * CONVOLVER, RESAMPLER_IRON_FURNACE, HEADROOM_APPLIER) within the dspChain by stripping
     * and re-inserting them
     * at the correct anchors, and rebuilds the dynamic sub-states (dynamic.convolver,
     * dynamic.eq).
     *
     * The returned [RecomputeResult] carries the updated structural and dynamic sub-tier
     * values for PlaybackEngine to apply under [classificationInputLock]. This method does
     * NOT acquire [classificationInputLock] itself — it is a pure computation over the
     * live [@Volatile] processor fields.
     *
     * Called by PlaybackEngine's [onDspStateChanged] handler which holds
     * [classificationInputLock] for the snapshot assembly.
     *
     * No-op (null) for DSD paths (null cache).
     */
    fun recomputeLiveFidelity(
        cachedChain: List<DspStage>,
        cachedCrossfeedPreset: com.voxmachinaaudio.player.engine.dsp.CrossfeedPreset?,
        cachedCrossfeedVoicing: CrossfeedVoicing?,
        cachedAuditoryCompRefLevel: Float?,
        pipelineDomain: PipelineDomain,
        fidelityPolicy: FidelityPolicy,
        /** Current HotSwappableResamplerSource active state (AtomicReference-backed,
         *  safe for engine-thread reads). True when inner resampler is non-null (rate mismatch);
         *  false when bypass (same rate). Default false keeps all other call sites intact. */
        resamplerActive: Boolean = false,
        /** The phase-0 channel stages of the track now playing (an incoming swap's own),
         *  replacing the cached ones; null leaves the cached channel stages as they are (every other caller). */
        channelStages: List<DspStage>? = null,
        /** Whether the track now playing is a decimated DSD (DSD_TO_PCM_DECIMATION in the
         *  chain); null leaves the cached membership as it is (every other caller). */
        dsdDecimated: Boolean? = null,
    ): RecomputeResult? {
        if (pipelineDomain != PipelineDomain.FLOAT32) return null

        val dspRefused = fidelityPolicy.refusesProcessorChain()
        // Snapshot @Volatile activeEqProcessor once into a local so both reads
        // inside buildList observe the same processor state. Without the snapshot a
        // concurrent hot-swap between the two reads (the presence check and the
        // HEADROOM_APPLIER absence check) could build a transient chain that contains
        // both EQUALIZER and HEADROOM_APPLIER — a combination SessionFactory never
        // intends. The local read is safe here: this method is documented as a pure
        // computation over the live @Volatile fields (called with classificationInputLock
        // held by PlaybackEngine's handler); the snapshot is taken once at entry.
        val eqProcessorSnapshot = activeEqProcessor
        val newChain = buildList {
            for (s in cachedChain) {
                // Strip all seven hot-managed stages; re-add in correct order below.
                // RESAMPLER_IRON_FURNACE is hot-managed — its presence reflects
                // the live isResamplerActive state after T14 commits.
                if (s != DspStage.TEMPERED && s != DspStage.EQUALIZER && s != DspStage.CROSSFEED &&
                    s != DspStage.AUDITORY_COMPENSATION &&
                    s != DspStage.CONVOLVER && s != DspStage.HEADROOM_APPLIER &&
                    s != DspStage.RESAMPLER_IRON_FURNACE &&
                    !(channelStages != null && s in CHANNEL_STAGES) &&
                    !(dsdDecimated != null && s == DspStage.DSD_TO_PCM_DECIMATION)) add(s)
            }
            // Per-track source-shape stages (a gapless / immediate-cut swap changes them within one session): re-added
            // straight after SOURCE_DECODE, SessionFactory's build-time order (decode, DSD decimation, channel stages).
            val sourceShapeStages = buildList {
                if (dsdDecimated == true) add(DspStage.DSD_TO_PCM_DECIMATION)
                if (channelStages != null) addAll(channelStages)
            }
            if (sourceShapeStages.isNotEmpty()) {
                addAll(indexOf(DspStage.SOURCE_DECODE) + 1, sourceShapeStages)
            }
            // Two separate anchors for the re-inserted stages,
            // chosen to match SessionFactory's build-time ordering exactly.
            //
            // Build-time order (SessionFactory.kt):
            //   SOURCE → ?MONO → ?TEMPERED → ?EQ → ?CONV → ?RESAMPLER → ?HEADROOM → PACKER → ...
            //
            // EQ and CONVOLVER reinsert BEFORE the resampler anchor (PCM_PACKER_*
            // only, since RESAMPLER_IRON_FURNACE is now stripped from cachedChain).
            // HEADROOM_APPLIER reinserts AFTER the resampler position.
            // RESAMPLER_IRON_FURNACE reinserts between EQ/CONV group and HEADROOM.
            val eqConvAnchor = indexOfFirst {
                it == DspStage.PCM_PACKER_DITHERED || it == DspStage.PCM_PACKER_S32_LE
            }.let { if (it < 0) size else it }
            // Ordering is TEMPERED → EQUALIZER → CROSSFEED → AUDITORY_COMP →
            // CONVOLVER → RESAMPLER_IRON_FURNACE → HEADROOM_APPLIER → PCM_PACKER_*.
            // Insert in reverse order at the same anchor so each add(anchor, x)
            // shifts previous inserts right.
            if (activeConvolverProcessor != null) add(eqConvAnchor, DspStage.CONVOLVER)
            if (activeAuditoryCompProcessor != null) add(eqConvAnchor, DspStage.AUDITORY_COMPENSATION)
            if (activeCrossfeedProcessor != null) add(eqConvAnchor, DspStage.CROSSFEED)
            if (eqProcessorSnapshot != null) add(eqConvAnchor, DspStage.EQUALIZER)
            // The tempered stage, first of the group, while what is heard runs it.
            if (!dspRefused && temperedStageActive) add(eqConvAnchor, DspStage.TEMPERED)
            // RESAMPLER_IRON_FURNACE: re-add after EQ/CONV group and before HEADROOM.
            // Uses the packer-only anchor (RESAMPLER is already stripped) so it lands
            // at the same position as SessionFactory's build-time order.
            if (resamplerActive) {
                val resamplerAnchor = indexOfFirst {
                    it == DspStage.PCM_PACKER_DITHERED || it == DspStage.PCM_PACKER_S32_LE
                }.let { if (it < 0) size else it }
                add(resamplerAnchor, DspStage.RESAMPLER_IRON_FURNACE)
            }
            // HEADROOM_APPLIER re-added iff non-BP AND EQ absent. Uses its own
            // packer-only anchor so it lands AFTER the resampler (matching SessionFactory).
            if (!dspRefused && eqProcessorSnapshot == null) {
                val headroomAnchor = indexOfFirst {
                    it == DspStage.PCM_PACKER_DITHERED || it == DspStage.PCM_PACKER_S32_LE
                }.let { if (it < 0) size else it }
                add(headroomAnchor, DspStage.HEADROOM_APPLIER)
            }
        }
        val crossfeedSnapshot = activeCrossfeedProcessor
        val newCrossfeedPreset = crossfeedSnapshot?.preset
        val newCrossfeedVoicing = crossfeedSnapshot?.voicing
        val newAuditoryCompRefLevel = activeAuditoryCompProcessor?.referenceLevelDb

        return RecomputeResult(
            newChain = newChain,
            newCrossfeedPreset = newCrossfeedPreset,
            newCrossfeedVoicing = newCrossfeedVoicing,
            newAuditoryCompRefLevel = newAuditoryCompRefLevel,
            chainChanged = newChain != cachedChain,
            crossfeedPresetChanged = newCrossfeedPreset != cachedCrossfeedPreset,
            crossfeedVoicingChanged = newCrossfeedVoicing != cachedCrossfeedVoicing,
            auditoryCompRefChanged = newAuditoryCompRefLevel != cachedAuditoryCompRefLevel,
            newConvolverDynamic = buildLiveConvolverDynamicState(),
            newEqDynamic = buildLiveEqDynamicState(),
        )
    }

    /**
     * Result type returned by [recomputeLiveFidelity] for PlaybackEngine to apply
     * under [classificationInputLock].
     */
    data class RecomputeResult(
        val newChain: List<DspStage>,
        val newCrossfeedPreset: CrossfeedPreset?,
        val newCrossfeedVoicing: CrossfeedVoicing?,
        val newAuditoryCompRefLevel: Float?,
        val chainChanged: Boolean,
        val crossfeedPresetChanged: Boolean,
        val crossfeedVoicingChanged: Boolean,
        val auditoryCompRefChanged: Boolean,
        val newConvolverDynamic: ConvolverDynamicState,
        val newEqDynamic: EqDynamicState,
    )

    /**
     * Build a [ConvolverDynamicState] from the live post-hot-swap state. While a processor is active
     * every kernel fact (name, source and final rate, taps, file frames, partitions, peak gain dB and Hz) is read from its ONE
     * committed snapshot ([ConvolverProcessor.CommittedIrFacts], one volatile read), so the card never pairs one kernel's rates
     * with another's length, partitions or peak: [loadedConvolverIr] is set before the async flip commits and is
     * consulted only when no processor exists.
     */
    fun buildLiveConvolverDynamicState(): ConvolverDynamicState {
        val proc = activeConvolverProcessor
        val ir = loadedConvolverIr
        val facts = proc?.committedIrFacts
        // Derived, never latched: stated only while the room is wanted and no room is built.
        val roomWanted = convolverConfiguration?.enabled == true && ir != null && !currentFidelityPolicy().refusesProcessorChain()
        return ConvolverDynamicState(
            masterEnabled = proc != null,
            loadedIrName = if (proc != null) facts?.displayName else ir?.displayName,
            loadedIrSourceSampleRateHz = if (proc != null) facts?.sourceRateHz else ir?.originalRateHz,
            activeIrSampleRateHz = if (proc != null) facts?.finalRateHz else ir?.finalRateHz,
            activeIrTaps = if (proc != null) facts?.taps else ir?.taps,
            activeIrPartitions = facts?.partitions,
            activeIrPeakGainDb = if (proc != null) facts?.peakGain?.db else ir?.peakGainDb,
            activeIrPeakGainHz = if (proc != null) facts?.peakGain?.hz else ir?.peakGainHz,
            activeIrFileFrames = if (proc != null) facts?.fileFrames else ir?.let { it.rawSamples.size / it.channels },
            roomBuildFailure = if (proc == null && roomWanted) roomBuildFailureRecord else null,
        )
    }

    /**
     * Build an [EqDynamicState] from the live post-hot-swap state.
     * Reads [activeEqProcessor] for master-enable + gain knob values.
     */
    fun buildLiveEqDynamicState(): EqDynamicState {
        val proc = activeEqProcessor
        return if (proc != null) {
            EqDynamicState(
                masterEnabled = true,
                preampDb = proc.preampDb(),
                userHeadroomDb = proc.userHeadroomDb(),
            )
        } else {
            EqDynamicState(
                masterEnabled = false,
                preampDb = 0f,
                userHeadroomDb = 0f,
            )
        }
    }


    /**
     * Re-resample [ir] to [targetRateHz] via [IrResampleDispatcher] (the
     * resampler cascade, minimum phase; the leading portion the convolver keeps). Returns [ir] unchanged when rates already match.
     *
     * Also updates [loadedConvolverIr] so subsequent sessions see the refreshed IR
     * without re-parsing the WAV file.
     *
     * Returns null on resample failure; the caller should skip convolver instantiation.
     *
     * The heretical lane carries a copy in heretical/session/HereticalConvolverIrFit.kt
     * (`fitConvolverIrToRate`), so a change here must be diffed against it.
     *
     * Synchronization: the check-commit sequence for [loadedConvolverIr] is serialized
     * through [convolverHotSwapLock] internally. The expensive resample itself runs
     * OUTSIDE the lock, on every caller: the hot-swap path runs it from its off-lock prepare job
     * ([launchConvolverBuild]), and the session-build path
     * calls it with no hot-swap lock held. The resurrection guard keys on RAW identity: [loadedConvolverIr]'s
     * [ConvolverIr.rawSamples] against the captured [ir]'s. A cleared IR (null) or a newly loaded one (fresh rawSamples) is
     * superseded and answers null; but another re-fit of the SAME raw IR that wrote back first (a new object, the same
     * rawSamples) is not a supersession, so this fit commits as well (both are the same IR at the same rate).
     */
    fun reresampleIrIfNeeded(
        ir: ConvolverIr,
        targetRateHz: Int,
    ): ConvolverIr? {
        if (ir.finalRateHz == targetRateHz) return ir

        Log.i(TAG, "Iron Gift: re-resampling IR '${ir.displayName}' " +
            "${ir.originalRateHz} Hz (stored at ${ir.finalRateHz} Hz) -> $targetRateHz Hz")
        val resampled = irResampleDispatcher.resample(
            samples = ir.rawSamples,
            channels = ir.channels,
            sourceRate = ir.originalRateHz,
            targetRate = targetRateHz,
        )
        if (resampled == null) {
            Log.e(TAG, "Iron Gift: resample failed '${ir.displayName}' " +
                "${ir.originalRateHz} -> $targetRateHz; skipping convolver.")
            return null
        }
        val finalFrames = (resampled.size / ir.channels)
            .coerceAtMost(ceiling(targetRateHz))
        if (finalFrames == 0) {
            Log.e(TAG, "Iron Gift: post-resample IR has zero frames for '${ir.displayName}'")
            return null
        }
        val finalSamples = if (finalFrames * ir.channels == resampled.size) resampled
            else resampled.copyOf(finalFrames * ir.channels)
        val peakGain = irPeakGainMeasurer.measure(finalSamples, ir.channels, targetRateHz)
        if (peakGain == null) {
            Log.e(TAG, "Iron Gift: peak-gain measurement failed '${ir.displayName}' " +
                "at $targetRateHz; skipping convolver.")
            return null
        }
        val newIr = ConvolverIr(
            samples = finalSamples,
            taps = finalFrames,
            channels = ir.channels,
            originalRateHz = ir.originalRateHz,
            finalRateHz = targetRateHz,
            peakGainDb = peakGain.db,
            displayName = ir.displayName,
            sourceUri = ir.sourceUri,
            rawSamples = ir.rawSamples,
            spectrumDb = null,
            peakGainHz = peakGain.hz,
        )
        synchronized(convolverHotSwapLock) {
            // Resurrection guard: while the resample was running on Dispatchers.IO
            // (cold-build path), a concurrent loadRoom() or clearRoom()
            // may have replaced or cleared loadedConvolverIr. RAW identity against the ir parameter
            // captured at call entry is the test: a re-fit of the same raw IR (another build's write-back, a new object
            // sharing rawSamples) is not a supersession; a cleared or newly loaded IR is.
            if (loadedConvolverIr?.rawSamples !== ir.rawSamples) {
                Log.i(TAG, "Iron Gift: IR '${ir.displayName}' resample finished but " +
                    "loadedConvolverIr was cleared/replaced during resample; discarding.")
                return null
            }
            loadedConvolverIr = newIr
            Log.i(TAG, "Iron Gift: IR '${ir.displayName}' refreshed to $targetRateHz Hz " +
                "($finalFrames taps). loadedConvolverIr updated.")
            return newIr
        }
    }


    /**
     * Mirror the four session-built DSP processors into both the Manager-side `active*Processor`
     * fields and the session-side `active*Processor` fields, each under its respective hot-swap lock.
     *
     * Called from [SessionCreationDispatcher.adoptSession] — itself called only by the
     * session installer (`installBuild` section 3, under its `installLock`). The
     * [SessionCreationDispatcher] raises [sessionAdopting] before [setActiveSession] publishes
     * the session and clears it in `finally` strictly after this method returns. The gate is
     * launch-COUNTED: the signal clears only when the LAST in-flight launch ends, not on any
     * one launch's exit. That gate ensures no DSP hot-swap can install into the
     * [setActiveSession] → [adoptSessionProcessors] window: each hot-swap method checks
     * [_sessionAdopting] INSIDE its lock and DROPs if set.
     *
     * **destroy()-on-overwrite:** the
     * installer's section 3 destroys and nulls the four manager fields before publishing a
     * build (`SessionCreationDispatcher.installBuild`), and this method still guards each
     * overwrite with an explicit `existing?.destroy()` so a prior session's
     * EqProcessor/ConvolverProcessor native handles can never leak across a float→float
     * transition. EQ + Convolver hold native handles (real leak); Crossfeed/AuditoryComp are
     * pure-Kotlin (destroy() is a no-op but called for consistency). `existing` here can only
     * ever be a processor of a PRIOR ADOPTED session — a superseded build never reaches this
     * method: the installer consults the launch's guard under `installLock` immediately before
     * `adoptSession` (section 3) and, when tripped, drops the build's never-adopted locals via
     * `dropSupersededBuild` after leaving the lock, so the synchronous destroy below cannot
     * land on the live successor's processors.
     *
     * **Convolver destroy is synchronous here** (note for future maintainers): the `existing`
     * convolver came from the prior session and was never handed to the new one. The 500 ms
     * deferred-destroy convention in [applyConvolverHotSwap] exists for processors that are LIVE
     * (in active use by the pacing loop, potential in-flight `process()` call). Destroying the
     * build-time/prior-session processor synchronously here is safe not because the prior
     * session's pacing loop has exited — `PacedStreamingSession.stop()` does not join the pacing
     * thread, so that is not enforced — but because each processor's own `nativeCallLock`
     * serializes `destroy()` against every JNI entry point: `destroy()` zeroes the handle via
     * `nativeHandle.getAndSet(0L)` under the lock, and each entry point (`process()` included)
     * re-checks `handle == 0L` under the same lock before touching native state. A `process()`
     * call still in flight on the prior session's pacing thread either completes before this
     * `destroy()` takes the lock, or observes the zeroed handle and returns — never a use-after-
     * free. Do NOT add a delay here.
     *
     * Reentrancy note: [onDspStateChanged] is NOT called here. The caller
     * (adoptSession) publishes the full DSP state via [diagnosticsPublisher.updateEq]
     * and the existing session-creation snapshot — calling it here would invert the
     * hot-swap → classificationInputLock ordering.
     *
     * Null processor arguments are valid (processor absent for this session — BIT_PERFECT,
     * disabled, or config unavailable).
     *
     * [roomBuildFailure] is the adopted session's own room-build outcome ([buildSessionConvolver]'s failure, as the session's
     * seed carries it): it becomes [roomBuildFailureRecord] here, under [convolverHotSwapLock], so whatever a superseded build
     * or a live clear left before this point, the record is the adopted session's from here on; a built [convolver] clears it.
     * [roomBuildFailureIrRawSamples] is the failed IR's identity ([ConvolverIr.rawSamples], [SessionRoomBuild.failedIrRawSamples]),
     * threaded beside the failure because the public [RoomBuildFailure] carries none; it is held privately ([roomBuildFailureIr])
     * with the record. A failure without an identity is stated but never matched, so the reconcile would retry it.
     */
    internal fun adoptSessionProcessors(
        session: PacedStreamingSession,
        eq: com.voxmachinaaudio.player.engine.dsp.EqProcessor?,
        convolver: com.voxmachinaaudio.player.engine.dsp.ConvolverProcessor?,
        crossfeed: com.voxmachinaaudio.player.engine.dsp.CrossfeedProcessor?,
        auditoryComp: com.voxmachinaaudio.player.engine.dsp.AuditoryCompProcessor?,
        roomBuildFailure: RoomBuildFailure? = null,
        roomBuildFailureIrRawSamples: FloatArray? = null,
    ) {
        synchronized(eqHotSwapLock) {
            // destroy()-on-overwrite: EqProcessor holds native handles — prior session's
            // processor MUST be destroyed before the bare overwrite to prevent a native leak.
            activeEqProcessor?.destroy()
            activeEqProcessor = eq
            session.activeEqProcessor = eq
        }
        synchronized(convolverHotSwapLock) {
            // destroy()-on-overwrite: ConvolverProcessor holds native handles — same leak risk.
            // SYNCHRONOUS destroy is correct here (prior-session proc is not live — see KDoc).
            activeConvolverProcessor?.destroy()
            activeConvolverProcessor = convolver
            session.activeConvolverProcessor = convolver
            // The adopted session's own outcome: a built room states nothing; a room that failed at this session's build is stated.
            if (convolver != null || roomBuildFailure == null) clearRoomBuildFailure()
            else setRoomBuildFailure(roomBuildFailure, roomBuildFailureIrRawSamples)
        }
        synchronized(crossfeedHotSwapLock) {
            // destroy()-on-overwrite: CrossfeedProcessor is pure-Kotlin; destroy() is a no-op.
            // Called for consistency and to close the reverted-setting half of the defect.
            activeCrossfeedProcessor?.destroy()
            activeCrossfeedProcessor = crossfeed
            session.activeCrossfeedProcessor = crossfeed
        }
        synchronized(auditoryCompHotSwapLock) {
            // destroy()-on-overwrite: AuditoryCompProcessor is pure-Kotlin; destroy() is a no-op.
            activeAuditoryCompProcessor?.destroy()
            activeAuditoryCompProcessor = auditoryComp
            session.activeAuditoryCompProcessor = auditoryComp
        }
    }


    /** Cancel the DspChainManager's coroutine scope (third in the engine's shutdown order). */
    fun shutdown() {
        scope.coroutineContext[kotlinx.coroutines.Job]?.cancel()
    }
}
