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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.audio.hvc.HvcVolumeRange
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.refusesSoftwareVolume
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Selects which audio sink carries ReplayGain normalization.
 *
 * RG is an exclusive normalization — it rides exactly one sink at any instant.
 * The Settings ViewModel cross-toggle path is the **sole runtime writer** of this enum
 * (enabling one RG side automatically disables the sibling); the ONE other writer is the single boot-time restore at
 * `PlaybackService.onCreate`, which re-applies the persisted selection at session start
 * before any session builds.
 *
 * - [DISABLED]  — RG is off entirely. Neither DVC scalar nor HVC sink applies track normalization.
 * - [DIGITAL]   — RG is applied via the DVC PCM scalar ([GainController.replayGainLinear]).
 *                 Also gated on [dvcEnabled] — DIGITAL RG cannot fire when the session was
 *                 built without DVC (structural gate: matches the existing per-session lock).
 * - [HARDWARE]  — RG is applied via the HVC Feature Unit (`SET_CUR` carries the dB offset).
 *                 Independent of [dvcEnabled]; fires whenever the HVC sink is active.
 */
public enum class RgSink { DISABLED, DIGITAL, HARDWARE }

/**
 * How a normalization write (a factor and its ceiling) reaches the native transport. The factor (ReplayGain or measured loudness, one scalar) and its ceiling (the pair, one unit) are
 * split out of the composed lever pair ([GainController.onGainChanged]) and
 * travel through [GainController.onNormalizationChanged] with one of:
 *
 * - [LIVE] — written to the native live factor at once. Non-boundary writers
 *   (cold start, toggles outside a pending window and outside a skip fade or a crossfade's
 *   pending edge) and a T14 whose step 1 flushed the reservoir: its seed runs outside the
 *   §TR6(a) bracket onto an emptied FIFO, so at-once is exact.
 * - [STAGE_AT_BOUNDARY] — pushed natively as a pending entry on the reservoir's
 *   current write cursor, the §TR6(a) commit's own instant (the boundary marker
 *   is set at the same cursor); promoted at that byte when the worker assembles
 *   it (§TR6(b), byte-exact).
 * - [UPDATE_PENDING] — overwrites the NEWEST pending entry's factor (a mode
 *   toggle or the async backstop landing while a boundary is pending re-levels
 *   the incoming track, never the outgoing one); natively a live write when
 *   nothing is pending.
 *   Also used while a skip fade is active (the T14 seed's write lands in the entry the withdrawal left at
 *   or ahead of the cut) and while a crossfade's edge is pending (a late measurement or toggle reaches the
 *   incoming track at the edge, never the outgoing one mid-fade).
 */
enum class NormalizationWrite { LIVE, STAGE_AT_BOUNDARY, UPDATE_PENDING }

/**
 * The DISPLAY-side normalization state — what the listener is hearing — as one
 * immutable value:
 * the selected [source], the live [sink], the ReplayGain linear and the sink-neutral measured [loudness] level (each sink derives its applied level from it, never a latched sink-specific value). Captured by
 * [GainController.stageBoundaryAround] at the §TR6(a) commit for the incoming
 * track, carried on `QueueEventBridge.PendingTransition.displayedNormalization`,
 * and published at §TR6(b) by [GainController.onBoundaryReached]. Inside a pending
 * window the card ([GainController.activeDigitalNormalization]) and the Legible Gain
 * rows derive label, gating and value from THIS, so a RG→LOUDNESS flip or a sink
 * flip 5 s into a 30 s window cannot relabel (or null) the card while the outgoing
 * factor still plays; outside a window it equals the live state. One reference
 * read, so label and value can never disagree within a diagnostics frame.
 */
data class DisplayedNormalization(
    val source: NormalizationSource,
    val sink: RgSink,
    val replayGainLinear: Float,
    val loudness: LoudnessLevel,
)

/**
 * Feature-level normalization SOURCE selector.
 *
 * **Orthogonal to [RgSink].** [RgSink] answers "which sink (DIGITAL PCM scalar
 * vs. HARDWARE Feature Unit) carries the active normalization" — a question
 * that applies identically regardless of WHICH feature is active. This enum
 * answers the separate question "which feature is currently the source of
 * that normalization." The two axes compose: a [NormalizationSource.LOUDNESS]
 * selection still rides DIGITAL or HARDWARE exactly as [NormalizationSource.REPLAYGAIN]
 * does today. Ducking / digital-volume / channel-balance are a THIRD, fully
 * independent axis that composes additively with whichever normalization
 * source is active (ducking
 * composes and is never excluded — this enum does not gate DVC/duck/balance
 * in any way, mirroring how [RgSink] never did either).
 *
 * **Mutual exclusion: at most one normalization source fires per
 * call.** This is definitional to the enum's own shape — a single-value
 * [kotlinx.coroutines.flow.StateFlow] can only ever hold ONE of
 * [NONE]/[REPLAYGAIN]/[LOUDNESS] at a time, exactly the same construction
 * [RgSink] already uses for its own single-value exclusivity. No dual-firing
 * is possible without a second write path, which does not exist.
 *
 * **Default is [REPLAYGAIN].** Defaulting this selector to [REPLAYGAIN] resolves
 * [GainController.computeLinearGain] and the HVC dB-offset path to the behavior they had before
 * the selector existed, for every listener who has not opted in.
 * [PlaybackEngine.setNormalizationSource] is wired from [PlaybackService] (persisted
 * store on session start) and from the Settings toggles — [LOUDNESS] is a live
 * production source, not merely a wiring target. The default remains [REPLAYGAIN]
 * (the listener's opt-in choice persists as [REPLAYGAIN] until they choose
 * otherwise).
 *
 * - [NONE] — no normalization source is active. Both [GainController.setReplayGain]'s
 *   effect and the measured-loudness effect resolve to unity on both sinks.
 * - [REPLAYGAIN] — the existing tag-based ReplayGain feature is the active
 *   source (the default selector value). [GainController.replayGainLinear] /
 *   [GainController.replayGainDb] carry the value, exactly as before this
 *   enum existed.
 * - [LOUDNESS] — measured R128 loudness
 *   is the active source. [GainController.loudnessLinear] /
 *   [GainController.loudnessDb] carry the value. **Live production source** — [data.loudness.GainSourceCascade] computes the selection,
 *   [GainController.setLoudnessLevel] receives it, and [PlaybackService] /
 *   [PlaybackEngine.setNormalizationSource] / the Settings toggles form the
 *   consent-gated writer chain.
 *
 * Write authority mirrors [RgSink]: the Settings ViewModel cross-toggle path
 * is the sole writer ("activating one deactivates the other" — the
 * mutual-exclusion mechanism generalizes unchanged to a three-way selector, since
 * only one write call is ever needed to replace the prior selection).
 */
public enum class NormalizationSource { NONE, REPLAYGAIN, LOUDNESS }

/**
 * Owns all gain computation: digital volume, channel balance, ducking, and
 * ReplayGain normalisation.
 *
 * **Thread model:** Primarily Main-thread-only (all writes via coordinator dispatch).
 * Exception: several fields are `@Volatile` because `SessionCreationDispatcher` reads
 * them from the IO thread during session assembly (`computeLinearGain`, gain snapshot
 * capture). Each such field carries an inline comment identifying both the write thread
 * and the IO read path — the `@Volatile` is a deliberate bolt-on, not a drift from the
 * baseline doctrine.
 *
 * [dvcEnabled] is a lambda queried at gain-push time to determine whether
 * the active session was built with DVC engaged. This reflects the
 * constitutional doctrine: gain gating is a function of [structuralDvcEnabled]
 * (the session-captured truth), not the live [digitalVolumeEnabledLive] toggle.
 *
 * **HVC sink extension:**
 * - [rgSink] selects which sink carries ReplayGain. Write authority: Settings ViewModel
 *   cross-toggle — OR the single boot-time restore at `PlaybackService.onCreate`. See [RgSink] KDoc for invariant details.
 * - [hvcVolumeDb] holds the current HVC setpoint in dB. Seeded from [PlaybackStateStore]
 *   on construction; mutated by first-attach safe-default, reattach re-sync, session-resume
 *   re-sync, and the HVC slider write API (Settings ViewModel). The [computeLinearGain]
 *   HVC path reads this field for hardware routing decisions only — it does NOT feed back
 *   into the PCM scalar path. Both fields are additive: no existing DVC scalar / balance /
 *   RG gating shape has been modified.
 *
 * **No double ReplayGain:** [computeLinearGain] gates DIGITAL normalization on
 * `rgSink == DIGITAL && dvcActive` (both conditions must hold). HARDWARE normalization
 * applies [replayGainDb] / [loudnessDb] to the HVC sink when `rgSink == HARDWARE`. At
 * most one normalization source fires per call.
 *
 * **NormalizationSource:**
 * - [normalizationSource] selects WHICH feature ([RgSink]-style: [rgSink] independently
 *   selects WHICH SINK) is the active normalization source — [NormalizationSource.NONE] /
 *   [NormalizationSource.REPLAYGAIN] / [NormalizationSource.LOUDNESS]. Orthogonal to
 *   [rgSink]: a [NormalizationSource.LOUDNESS] selection still rides DIGITAL or HARDWARE
 *   exactly as [NormalizationSource.REPLAYGAIN] does. See [NormalizationSource] KDoc.
 * - [loudnessLinear] / [loudnessDb] are the measured-loudness siblings of
 *   [replayGainLinear] / [replayGainDb]. They are written by [PlaybackEngine
 *   .setLoudnessLevel] ([PlaybackService]'s persisted-store wiring, Settings toggles),
 *   so they carry real production values whenever [normalizationSource] ==
 *   [NormalizationSource.LOUDNESS]. [normalizationSource] still DEFAULTS to
 *   [NormalizationSource.REPLAYGAIN] (behavior-preserving for a listener who has not
 *   opted in), so [computeLinearGain] and the HVC dB-offset path remain unchanged for
 *   any listener who has not chosen LOUDNESS.
 */
class GainController(
    /**
     * Returns whether DVC is structurally enabled for the current session.
     * Maps to [PlaybackEngine.structuralDvcEnabled] at call sites.
     */
    private val dvcEnabled: () -> Boolean,
    /** Called after any gain change to push new values to the active session's native layer. */
    private val onGainChanged: (leftGain: Float, rightGain: Float) -> Unit,
    /**
     * The split normalization channel. When non-null the
     * lever pair handed to [onGainChanged] EXCLUDES normalization and the gated PAIR (factor and ceiling,
     * [effectiveNormalizationPair], one value) travels here with its [NormalizationWrite]. When null
     * (the default — every test site and any constructor site that has not opted in)
     * the controller composes the product into the pair exactly as before the split,
     * so [onGainChanged] consumers that expect the composed product are unchanged.
     */
    private val onNormalizationChanged: ((pair: NormalizationPair, write: NormalizationWrite) -> Unit)? = null,
    /**
     * The number of §TR6(a)
     * commits whose §TR6(b) boundary has not yet been reached or cleared — THE
     * bridge's own ledger (`QueueEventBridge.pendingTransitionCount`, wired at the
     * PlaybackEngine construction site), never a second count kept here. Every reset
     * of that ledger (cancelSpeculation, clearPendingTransitions,
     * resetSessionScopedFields) therefore closes this controller's pending window
     * with it, so the card cannot freeze on a stale figure after a teardown. Tests
     * inject a lambda over their own counter. Default `{ 0 }`: no window ever opens.
     */
    private val pendingBoundaries: () -> Int = { 0 },
    /**
     * True while a skip-loaded host is active, and until the skip span's end has
     * deployed (the session's derived state, never latched here). It is consulted ONLY at [pushNormalizationLocked]: while it holds,
     * a LIVE write goes down [NormalizationWrite.UPDATE_PENDING], which natively is "the newest pending entry, else live". The
     * withdrawal left one entry as the newest: staged at the cut (so the T14 seed's write re-levels every byte from the cut), or, under
     * the crossfade hold, the unplaced entry the level callback moves at the mix's first byte. An empty FIFO falls to live. It is
     * deliberately NOT part of [inPendingWindow] / [pendingBoundaries], whose other readers freeze the displayed state. Default
     * `{ false }`: no route ever opens.
     */
    private val skipFadeActive: () -> Boolean = { false },
    /**
     * True while a crossfade's normalization edge is still ahead of the wire (the session's published
     * edge pair, `PassageEdgeQueue.published`, never latched here). Consulted ONLY at [pushNormalizationLocked], beside [skipFadeActive]:
     * while it holds, a LIVE write goes down [NormalizationWrite.UPDATE_PENDING], so a late measurement or a toggle during a crossfade
     * into a quieter track reaches the incoming track at the edge and never re-levels the outgoing one mid-fade. Default `{ false }`.
     */
    private val edgePending: () -> Boolean = { false },
    /**
     * The HARDWARE hold. The outgoing track's state held for the crossfade edge now pending, from the session's
     * published pair (`PassageEdgeQueue.heldSnapshot`: the front entry's snapshot while it is pending; a toggle leaves the hold in place), or null.
     * Read ONLY by [heardSnapshot], which the dispatch's resolver ([heardHardwareNormalizationDb]), the skip's outgoing capture and the
     * skip's level callback all read, so they cannot drift. Lock-free, as the dispatch's read is. Default `{ null }`: nothing is held.
     */
    private val heldHardwareState: () -> DisplayedNormalization? = { null },
    /**
     * True when the attached DAC has a usable volume control (the dispatch's own condition,
     * `capability.isUsable`, the engine's `hvcPresent`). Read ONLY by [normalizationOnDac]. Default `{ true }`.
     */
    private val hvcUsable: () -> Boolean = { true },
    /**
     * The audio-focus duck as a LINEAR scale for the native transport, pushed beside the lever
     * pair (whose own values still include the duck). Natively the normalization bound is `ceiling x duckScale / max(gL, gR)`, so
     * the duck is applied in full AFTER the bound and never refunded to a boosted track. Default null: no native duck channel.
     */
    private val onDuckScaleChanged: ((scale: Float) -> Unit)? = null,
) {

    // @Volatile — read from IO by SessionCreationDispatcher
    // during session assembly (computeLinearGain, gain snapshot capture).
    // Main-thread WRITE, IO READ.
    @Volatile private var duckGainDb: Float = 0f

    @Volatile var digitalVolumeDb: Float = 0f
        private set

    @Volatile var channelBalanceLeftDb: Float = 0f
        private set

    @Volatile var channelBalanceRightDb: Float = 0f
        private set

    /** Live toggle state, updated by the service from DataStore via [setDigitalVolumeEnabled].
     *  @Volatile — read from IO by SCD (session assembly) and QEB (executeQueueStartTrack). */
    @Volatile var digitalVolumeEnabledLive: Boolean = false
        private set

    /**
     * THE ONE EFFECTIVE DERIVATION of "software volume is on".
     *
     * A pure function of a policy: `digitalVolumeEnabledLive && !policy.refusesSoftwareVolume()`.
     * While [policy]'s posture refuses the software volume, the EFFECTIVE value is off and the
     * STORED flag [digitalVolumeEnabledLive] is left exactly as the listener set it - it is never
     * written by the policy and is restored the instant the posture is left (the stored-preserved,
     * effective-derived precedent of the DSD-transport-override collapse under BIT_PERFECT).
     *
     * A policy change takes effect at the NEXT TRACK, as for the sacred three: the
     * derivation keys on the SESSION's policy. The engine evaluates it for the current session's
     * policy (`PlaybackEngine.digitalVolumeEffective`, read by the service, the rocker router and
     * the structural-stale detector, so inside the window the rockers stay on the sink the session
     * was built with), and for the policy of the regime BEING ASSEMBLED at the capture sites (the
     * dispatcher's and the queue bridge's snapshot lambdas). The greyed Settings controls are
     * session-keyed on the same base; the Settings switch inlines the formula as a presentation
     * projection (`stored && !policy.refusesSoftwareVolume()`) - the engine and service consume this
     * function itself. Derives ONLY the DVC flag: the ReplayGain sink, the HVC sink and the
     * hardware avenue are not touched (the digital avenue falls to unity by [computeLinearGain]'s
     * existing `dvcActive` gate).
     *
     * @Volatile-safe: reads one volatile flag; callable from Main, IO and the pacing thread.
     */
    fun digitalVolumeEffective(policy: FidelityPolicy): Boolean =
        effective(digitalVolumeEnabledLive, policy)

    companion object {
        /**
         * The pure core of [digitalVolumeEffective]: the
         * effective software-volume flag for a [stored] preference under [policy] -
         * `stored && !policy.refusesSoftwareVolume()`. It exists so that every caller that holds a
         * SNAPSHOT of the stored flag rather than the live one (the dispatcher's early DSP decision,
         * whose pending snapshot was captured under a possibly different policy) derives the effective
         * value from this one expression and none re-spells it.
         */
        fun effective(stored: Boolean, policy: FidelityPolicy): Boolean =
            stored && !policy.refusesSoftwareVolume()
    }

    // @Volatile — written on three thread paths:
    //   Main:          setReplayGainEnabled/setReplayGainMode → seedReplayGain (toggle + mode change).
    //   IO:            SCD onSessionMetaReady → seedReplayGain at session assembly (cold-start).
    //   Pacing thread: QueueEventBridge.commitCallback → onDrainSwapSourceAdvanced → seedReplayGain
    //                  at §TR6(a) causal-commit. That write holds the
    //                  INCOMING track's value here at once, but natively the DIGITAL factor
    //                  is STAGED on the boundary marker and promoted at the audible byte
    //                  (§TR6(b)); the HARDWARE FU SET_CUR callback (onHardwareRgBoundary) is
    //                  likewise deferred to the boundary (applyBoundaryTransition; the T14 cut and
    //                  the generation-stale discard also fire it), and the DAC reads the HEARD
    //                  state ([displayed]), never this live field, so no dispatch inside the window
    //                  carries the incoming value.
    // Read IO (SCD computeLinearGain snapshot).
    // Intentional bolt-on exception to the class-level "Main-thread-only" doctrine —
    // same justification as the existing @Volatile fields above (multi-thread write, IO read).
    @Volatile var replayGainLinear: Float = 1.0f
        private set


    /**
     * The measured-loudness level — the [NormalizationSource.LOUDNESS] sibling of [replayGainLinear], held SINK-NEUTRAL:
     * the track's want, the credit BassPrint's stage earned, and the file's ceiling, as one
     * immutable value, so a reader can never see a torn pair. No sink-specific value is stored: [effectiveNormalization] (DIGITAL)
     * and [displayedLoudnessApplied] / [liveAppliedNormalization] / [heardHardwareNormalizationDb] (HARDWARE) derive from it at read through
     * [appliedNormalization], so a sink or source toggle needs no re-seed. Same thread-safety contract as [replayGainLinear]
     * (Main / IO / Pacing writers, IO reader via the [computeLinearGain] snapshot); writes land under [normLock].
     *
     * **Live production field.** [setLoudnessLevel] is invoked by the
     * consent-gated writer chain ([PlaybackEngine], [PlaybackService]'s persisted-store wiring, Settings toggles) whenever
     * [data.loudness.GainSourceCascade]'s selection is pushed for a LOUDNESS-selecting listener. Defaults to unity, matching
     * [replayGainLinear]'s own pre-seed default, for every listener who has not opted in.
     */
    @Volatile private var loudnessLevel: LoudnessLevel = LoudnessLevel.UNITY

    /**
     * The DIGITAL linear of the measured level: [loudnessLevel] through the DIGITAL arm of [appliedNormalization] (the native min: the 0 dBFS
     * clamp law against the live USER lever pair, no duck). Derived at every read; with no credit and a unity lever it equals the selection's own capped
     * `gainLinear`, bit for bit.
     */
    val loudnessLinear: Float get() = digitalLoudnessLinear(loudnessLevel)

    /**
     * The sink-neutral measured level in dB: the track's want PLUS the credit, uncapped. It is the
     * change-detector the engine's late-seed correction compares, not an applied level: the applied level is sink-derived
     * ([liveAppliedNormalization]).
     */
    val loudnessDb: Float get() = loudnessLevel.wantDb + loudnessLevel.creditDb


    /**
     * HVC per-channel balance: left-channel additive attenuation in dB.
     *
     * Default 0 dB (no attenuation — unity balance). Applied additively to the base HVC
     * setpoint at SET_CUR dispatch time when the capability topology supports per-channel
     * control (HVC_CAPABLE_PER_CHANNEL or HVC_CAPABLE_BOTH). Coerced to [-24..0] on write,
     * matching the DVC channel-balance range ([setChannelBalanceDb]).
     *
     * Exposed as a [StateFlow] for the Settings ViewModel to observe and drive the
     * per-channel balance sliders.
     */
    private val _hvcBalanceLeftDb = MutableStateFlow(0f)

    /** Read-only view of [_hvcBalanceLeftDb]. */
    val hvcBalanceLeftDb: StateFlow<Float> = _hvcBalanceLeftDb.asStateFlow()

    /**
     * HVC per-channel balance: right-channel additive attenuation in dB.
     *
     * See [hvcBalanceLeftDb] for full contract. Both channels share the same write authority
     * and coercion range — the Settings ViewModel writes both through [GainControllerSettingsFacade].
     */
    private val _hvcBalanceRightDb = MutableStateFlow(0f)

    /** Read-only view of [_hvcBalanceRightDb]. */
    val hvcBalanceRightDb: StateFlow<Float> = _hvcBalanceRightDb.asStateFlow()

    /**
     * Update the HVC left-channel balance in dB.
     *
     * Coerces to [-24..0]. Write authority: Settings ViewModel via [GainControllerSettingsFacade]. Does NOT call [updateNativeGain] — balance is
     * applied at SET_CUR dispatch time by [PlaybackService.dispatchHvcSetCur], not in the
     * PCM-domain scalar. HVC is post-pipeline hardware control.
     *
     * @param db New left-channel balance offset in dB.
     */
    // internal — public write access via GainControllerSettingsFacade only.
    internal fun setHvcBalanceLeftDb(db: Float) {
        _hvcBalanceLeftDb.value = db.coerceIn(-24f, 0f)
    }

    /**
     * Update the HVC right-channel balance in dB.
     *
     * See [setHvcBalanceLeftDb] for full contract.
     *
     * @param db New right-channel balance offset in dB.
     */
    // internal — public write access via GainControllerSettingsFacade only.
    internal fun setHvcBalanceRightDb(db: Float) {
        _hvcBalanceRightDb.value = db.coerceIn(-24f, 0f)
    }


    /**
     * ReplayGain sink selector. The Settings ViewModel cross-toggle path is the **sole
     * runtime writer** — plus a single boot-time restore: [PlaybackService.onCreate] seeds
     * the persisted value at session start, mirroring the
     * [_normalizationSource] seed exactly.
     *
     * DO NOT write this field from any HVC-side transport path (the rgSink FORCER lives only in the Settings toggle + the boot seed, never in SET_CUR
     * dispatchers).
     *
     * Exposed as a [StateFlow] so the Settings ViewModel can observe cross-toggle flips.
     */
    // Default DIGITAL: RG is applied via the DVC-gated PCM scalar, which preserves the VERIFIED path for
    // listeners who haven't touched the RG cross-toggle. The Settings ViewModel cross-toggle can switch to
    // HARDWARE or DISABLED.
    private val _rgSink = MutableStateFlow(RgSink.DIGITAL)
    val rgSink: StateFlow<RgSink> = _rgSink.asStateFlow()


    /**
     * Feature-level normalization source selector. The Settings ViewModel cross-toggle
     * path is the **sole writer** — mirrors [_rgSink]'s own write-authority contract
     * exactly (see [NormalizationSource] KDoc for the full orthogonality argument).
     *
     * **Default [NormalizationSource.REPLAYGAIN].**
     * Matches [_rgSink]'s own "backward-compatible default" precedent: a listener who
     * has never touched the LOUDNESS toggle sees no behavior change. [setNormalizationSource] IS called with
     * [NormalizationSource.LOUDNESS] in production whenever a listener opts in via the
     * Settings toggle or a persisted LOUDNESS preference is restored at session start
     * ([PlaybackService]). The default value here describes the listener's starting
     * point, not an unreachable enum value.
     */
    private val _normalizationSource = MutableStateFlow(NormalizationSource.REPLAYGAIN)
    val normalizationSource: StateFlow<NormalizationSource> = _normalizationSource.asStateFlow()

    /**
     * Update the active normalization source.
     *
     * **Write authority: Settings ViewModel cross-toggle ONLY** (mirrors [setRgSink]).
     * Enabling one normalization side must immediately flip the sibling to NONE — the
     * cross-toggle is the enforcement mechanism, exactly as it
     * has always worked for [RgSink]. This method does not enforce the flip itself.
     *
     * Re-pushes the normalization PAIR (factor and ceiling) DERIVED for the new selection: the held scalars are sink- and source-neutral, so the pair a selection
     * carries is computed at the push, never read back from a value latched under the old
     * one. The caller still pushes the track's own gain value ([setReplayGain] /
     * [setLoudnessLevel]) as part of the same toggle gesture, as the existing RG toggle does.
     *
     * @param source The new [NormalizationSource] selection.
     */
    // Internal (mirrors setRgSink): called through PlaybackEngine.setNormalizationSource from
    // PlaybackService and the Settings toggles, as setRgSink is.
    internal fun setNormalizationSource(source: NormalizationSource) {
        synchronized(normLock) {
            _normalizationSource.value = source
            // The displayed label follows only
            // outside a pending window; inside it the outgoing track's source stays on the
            // card and the rows until §TR6(b) publishes the captured state.
            if (!inPendingWindow()) displayed = liveDisplay()
            pushNormalizationLocked()  // Re-push the factor DERIVED for the new selection, never a latched one
        }
    }

    /**
     * Update the active ReplayGain sink.
     *
     * **Write authority: Settings ViewModel cross-toggle — OR restored at session start**
     * ([PlaybackService.onCreate], mirroring [setNormalizationSource]).
     * Enabling one RG side must immediately flip the sibling to DISABLED — the cross-toggle
     * is the enforcement mechanism against double ReplayGain. This method does not enforce the
     * flip itself; the Settings ViewModel must call it twice (once per sibling) in the same
     * user gesture. At most one sink is DIGITAL or HARDWARE at any instant — invariant by
     * construction of the two-toggle cross-write.
     *
     * Re-pushes the normalization pair derived for the new sink:
     * [effectiveNormalizationPair] reads the sink at the push, so a flip to DIGITAL carries the
     * uncapped factor with its ceiling and a flip away carries unity (no ceiling), never a value latched under the old sink.
     * The hardware gain change itself is realized by SET_CUR to the HVC FU, dispatched by
     * PlaybackService.
     *
     * @param sink The new [RgSink] selection.
     */
    // Internal; public write access comes through
    // GainControllerSettingsFacade, implemented only by SettingsViewModel.
    internal fun setRgSink(sink: RgSink) {
        synchronized(normLock) {
            _rgSink.value = sink
            // As setNormalizationSource — the
            // displayed sink follows only outside a pending window.
            if (!inPendingWindow()) displayed = liveDisplay()
            pushNormalizationLocked()  // As setNormalizationSource - the derived factor, never a latched one
        }
    }

    /**
     * Hardware Volume Control setpoint in dB.
     *
     * Seeded from [PlaybackStateStore.hvcVolumeDb] at service construction.
     * Mutated by:
     * - First-attach safe-default (PlaybackService)
     * - Reattach re-sync (PlaybackService: inside ACTION_USB_DEVICE_ATTACHED receiver block)
     * - Session-resume re-sync (PlaybackService: audio-session resume hook)
     * - HVC slider write API (Settings ViewModel)
     *
     * Exposed as a [StateFlow] so the Settings ViewModel can observe live level changes.
     *
     * The PCM scalar path in [computeLinearGain] does NOT read this field. The HVC dB
     * setpoint drives [PlaybackService]'s SET_CUR dispatcher only — it is hardware-domain state.
     */
    private val _hvcVolumeDb = MutableStateFlow(-20.0f)
    val hvcVolumeDb: StateFlow<Float> = _hvcVolumeDb.asStateFlow()

    /**
     * Update the HVC volume setpoint in dB.
     *
     * Callers: first-attach, reattach, session-resume, and the HVC slider.
     * The value is coerced to the Q7.8-representable engine envelope `(-128f, 128f)` —
     * a defensive corruption guard, not a DAC-range narrower. The DAC's actual
     * `[wMIN, wMAX]` is enforced authoritatively at the dispatch site via
     * [com.voxmachinaaudio.player.audio.hvc.HvcRangeClamp.clampAndSnap] reading
     * `PlaybackEngine.hvcVolumeRange`. The caller (PlaybackService) is responsible for
     * also issuing the SET_CUR via HvcVolumeWriter and persisting the new value to
     * [PlaybackStateStore].
     *
     * @param db New setpoint in dB. Coerced to `(-128f, 128f)` Q7.8 envelope; DAC-range
     *           clamping is dispatch-site authoritative.
     */
    // Internal; public write access comes through
    // GainControllerSettingsFacade, implemented only by SettingsViewModel.
    //
    // The engine envelope is the Q7.8 representable range, NOT the
    // DVC envelope. The DAC's actual `[wMIN, wMAX]` is enforced authoritatively at the
    // dispatch site via `HvcRangeClamp.clampAndSnap(...)` reading `engine.hvcVolumeRange`.
    // Narrowing here to `(-60f, 0f)` would silently truncate `wMAX > 0 dB` headroom DACs
    // back to 0 dB and break engine-state-vs-wire convergence on the rocker / slider paths.
    // The bound below is the defensive corruption guard, kept
    // permissive enough to admit any DAC range the SET_CUR encoder can carry (Q7.8 word
    // range = ±128 dB).
    internal fun setHvcVolumeDb(db: Float) {
        _hvcVolumeDb.value = db.coerceIn(-128f, 128f)
    }

    /**
     * Seed the HVC volume setpoint directly from persisted storage during service init.
     *
     * Boot-time counterpart to [setHvcVolumeDb]: applies the same Q7.8-representable
     * envelope (defensive guard against a corrupted persisted value). Called once by
     * PlaybackService before any session is built; does not trigger any observer notification
     * beyond the StateFlow update itself.
     *
     * The coercion is intentional and identical to [setHvcVolumeDb] — the safety bracket
     * is preserved regardless of the persistence source. Wire-bound clamping to the DAC's
     * `[wMIN, wMAX]` happens at dispatch via `HvcRangeClamp.clampAndSnap`.
     */
    fun seedHvcVolumeDb(db: Float) {
        _hvcVolumeDb.value = db.coerceIn(-128f, 128f)
    }


    /**
     * The LIVE ReplayGain offset in dB (the most recently seeded track). Not the HVC SET_CUR
     * path's read: that dispatch reads the heard state ([heardHardwareNormalizationDb]).
     *
     * Derived from [replayGainLinear]: `20 * log10(linear)`. Returns 0.0 when linear is unity.
     * Callers must gate on [rgSink] before using this value.
     */
    val replayGainDb: Float
        get() {
            val linear = replayGainLinear
            return if (linear <= 0f) 0f
            else (20.0 * Math.log10(linear.toDouble())).toFloat()
        }



    /**
     * What [sink] applies of the LIVE selection right now, derived at read through [appliedNormalization]: for
     * [NormalizationSource.LOUDNESS] from the sink-neutral [loudnessLevel]; for [NormalizationSource.REPLAYGAIN] from
     * [replayGainDb] with no ceiling (its scalar is peak-bounded by its own law); for [NormalizationSource.NONE] nothing. The
     * HARDWARE arm reads the live setpoint ([hvcVolumeDb]) and [range]; pass `null` where no DAC range is in hand. Its one
     * reader is the leading-level getter (`PlaybackEngine.normalizationGainDbForHvc`); the skip fade's level reads the live state through
     * [passageLevelLinear] and the quantized arm. It is NOT what
     * the DAC receives: inside a pending window the live state already holds the committed track's level
     * ([heardHardwareNormalizationDb] is the DAC's read).
     */
    internal fun liveAppliedNormalization(sink: RgSink, range: HvcVolumeRange?): AppliedNormalization =
        appliedOf(_normalizationSource.value, replayGainLinear, loudnessLevel, sink, _hvcVolumeDb.value, range)

    /**
     * The HARDWARE normalization offset, in dB, of the track being HEARD — the one
     * value every HVC SET_CUR dispatch adds to its setpoint under the HARDWARE sink. It is the HARDWARE arm of
     * [appliedOf] over [displayed] (read once, so source, linear and level are one value), at the dispatch's own setpoint
     * [volumeDb] and DAC [range]; unquantized (the dispatch bounds and snaps the total itself). The sink is fixed to
     * HARDWARE here: the dispatch's sink gate stays live. Never routed through [displayedLoudnessApplied], which
     * zeroes ReplayGain and a null range and quantizes for the readout. Takes no lock: [displayed] and the held state are
     * @Volatile and replaced whole. While a crossfade's edge is pending the state read is the outgoing track's held snapshot
     * ([heardSnapshot]), not [displayed]. Outside a pending window or crossfade hold it equals [liveAppliedNormalization]'s HARDWARE arm when [volumeDb] is the
     * live setpoint, except the declared limits (rollback, cancel after the seed); inside one it is the outgoing track's level, never the committed track's.
     */
    internal fun heardHardwareNormalizationDb(volumeDb: Float, range: HvcVolumeRange?): Float {
        val d = heardSnapshot()
        return appliedOf(d.source, d.replayGainLinear, d.loudness, RgSink.HARDWARE, volumeDb, range).appliedDb
    }

    /**
     * The ONE heard-state selector under HARDWARE. While a crossfade's edge is pending the DAC is held at the outgoing
     * level, so this is the pending front entry's snapshot (the outgoing track's state, `displayed`'s value class, never a dB); with no hold up,
     * or an entry with no snapshot (created under DIGITAL), it is [displayed], which is live. Read once, so source, linear
     * and level are one value. Lock-free. The resolver ([heardHardwareNormalizationDb]), the skip's outgoing capture and the skip's level
     * callback ([passageHeardLevelLinear]) all read it.
     */
    internal fun heardSnapshot(): DisplayedNormalization = heldHardwareState() ?: displayed

    /**
     * The outgoing track's LIVE leading state, as a snapshot, for a natural fade's placement (read with A's level,
     * in one [normLock] hold, before the bracket seeds B). It is live, not [displayed], because an earlier hold may still be pending: the level
     * the DAC moves to when that earlier edge pops is the leading track's.
     */
    internal fun leadingSnapshot(): DisplayedNormalization = synchronized(normLock) { liveDisplay() }

    /**
     * [liveAppliedNormalization]'s display-side sibling: the applied level of the DISPLAYED state (source, sink, linear and
     * level captured together, see [displayed]) — what the Legible Gain rows and the readout state. Under the displayed sink
     * [RgSink.DISABLED] nothing is applied.
     */
    internal fun displayedLoudnessApplied(range: HvcVolumeRange?): AppliedNormalization {
        val shown = displayed
        if (shown.source != NormalizationSource.LOUDNESS) {
            return AppliedNormalization(0f, 0f, NormalizationLimit.NONE)
        }
        // The DIGITAL sink rides the structural DVC gate (as [effectiveNormalization] does): with it off nothing is applied,
        // so the readout states 0 applied and 0 returned, the truth, never a level that does not reach the listener.
        if (shown.sink == RgSink.DIGITAL && !dvcEnabled()) {
            return AppliedNormalization(0f, 0f, NormalizationLimit.NONE)
        }
        // The HARDWARE sink carries nothing without a usable volume control (a range in hand, the engine passing null when
        // no HVC is present): the dispatch applies no offset, so none is shown. The shown level is what the unit LANDS on its grid.
        if (shown.sink == RgSink.HARDWARE && range == null) {
            return AppliedNormalization(0f, 0f, NormalizationLimit.NONE)
        }
        return appliedOf(shown.source, shown.replayGainLinear, shown.loudness, shown.sink, _hvcVolumeDb.value, range, quantize = true)
    }

    private fun appliedOf(
        source: NormalizationSource,
        replayGainLinear: Float,
        level: LoudnessLevel,
        sink: RgSink,
        volumeDb: Float,
        range: HvcVolumeRange?,
        quantize: Boolean = false,
    ): AppliedNormalization {
        // The lever is read only where it is used (the DIGITAL arm), once.
        val lever = if (sink == RgSink.DIGITAL) digitalLeverMax() else 1f
        return when (source) {
            NormalizationSource.NONE -> AppliedNormalization(0f, 0f, NormalizationLimit.NONE)
            NormalizationSource.REPLAYGAIN ->
                appliedNormalization(sink, linearToDb(replayGainLinear), 0f, NO_CEILING_DB, true, volumeDb, range, lever, unbounded = true, quantize = quantize)
            NormalizationSource.LOUDNESS ->
                appliedNormalization(sink, level.wantDb, level.creditDb, level.ceilingDb, level.peakValid, volumeDb, range, lever, quantize = quantize, padDb = level.marginDb)
        }
    }

    /** The DIGITAL linear of [level]: the DIGITAL arm of [appliedNormalization], as `10^(dB/20)` (the cascade's own conversion). */
    private fun digitalLoudnessLinear(level: LoudnessLevel): Float {
        val db = appliedNormalization(
            RgSink.DIGITAL, level.wantDb, level.creditDb, level.ceilingDb, level.peakValid, 0f, null, digitalLeverMax(), padDb = level.marginDb,
        ).appliedDb
        return Math.pow(10.0, db.toDouble() / 20.0).toFloat()
    }


    /**
     * The [NormalizationSource] currently contributing a gain to the DIGITAL PCM
     * scalar, paired with its linear value — or `null` if no source is contributing
     * on DIGITAL right now.
     *
     * Mirrors [computeLinearGain]'s own DIGITAL gate EXACTLY: `rgSink == DIGITAL &&
     * dvcActive` (the same two-condition gate documented on [computeLinearGain]).
     * This is the single derivation point for "what is DIGITAL normalization doing
     * right now" — the pipeline-card projection ([SessionLifecycleManager]'s pacing-
     * diagnostics site) reads this rather than re-deriving the gate, so the card's
     * notion of "active" can never drift from what the native gain multiply actually
     * applies.
     *
     * `null` when: [rgSink] != [RgSink.DIGITAL] (HARDWARE or DISABLED:
     * HARDWARE never surfaces on the card, the bit-perfect thesis), OR [dvcEnabled]
     * is false (DVC not structurally engaged — no PCM scalar exists to carry
     * normalization), OR [normalizationSource] is [NormalizationSource.NONE].
     *
     * **Atomicity note.** The returned `Pair(source, linear)` is assembled
     * from a single [_normalizationSource] read, so the label and the value it pairs
     * with within THIS call can never disagree with each other. However, `source` and
     * the selected scalar ([replayGainLinear] / [loudnessLinear]) are two separate
     * `@Volatile` reads in sequence — during a live source-toggle (the Settings
     * cross-toggle path landing between the two reads), a single diagnostics frame may
     * pair the just-updated `source` with the *not-yet-updated* scalar for one seed
     * (or vice versa). This is transient and self-correcting on the next diagnostics
     * tick — never a persistent mislabel — the same posture the RG projection already
     * shipped with before this accessor existed.
     */
    val activeDigitalNormalization: Pair<NormalizationSource, Float>?
        get() {
            // The card
            // follows the AUDIBLE boundary — the DISPLAYED sink, source and linears, read
            // as ONE value, which inside a pending window still hold the outgoing track's
            // factor, label and gating while the live selectors and scalars already hold
            // the incoming ones. Outside a window displayed == live. The structural DVC
            // gate is session-captured and stays live.
            val shown = displayed
            if (shown.sink != RgSink.DIGITAL || !dvcEnabled()) return null
            val linear = when (shown.source) {
                NormalizationSource.NONE -> return null
                NormalizationSource.REPLAYGAIN -> shown.replayGainLinear
                NormalizationSource.LOUDNESS -> digitalLoudnessLinear(shown.loudness)
            }
            return shown.source to linear
        }


    /**
     * THE ONE LOCK of the boundary state machine. Every
     * decision-then-act on the normalization channel — [stageBoundaryAround]
     * (its arm and its close), [onBoundaryReached],
     * [boundaryCleared], and [pushNormalizationLocked] (the `when` that picks the
     * [NormalizationWrite] AND the [onNormalizationChanged] call, together) — runs
     * under it, so an IO backstop can no longer decide LIVE before the arm and land
     * after it (an early step), take the STAGE slot between the arm and the close, or
     * read `armed == true` beside another writer (a double stage). The lever pair
     * ([updateNativeGain]) is NOT under it: levers are live.
     *
     * Lock order: this lock → the native `g_transport_mutex` (taken inside the JNI
     * stage / update entries the channel reaches). The native side never calls back
     * into this controller — boundary events are polled by the pacing thread under
     * the native event mutex and reach [onBoundaryReached] with no native lock held —
     * and no caller takes the bridge's `queueLock` inside this lock, so the order is
     * acyclic and no deadlock is possible. The JVM monitor is re-entrant, so the seed
     * run inside [stageBoundaryAround] may call [setReplayGain] / [setLoudnessLevel].
     */
    private val normLock = Any()

    /**
     * AUDIBLE-BOUNDARY state: the normalization of the track the LISTENER is hearing. Equal to
     * the live state outside a pending drain-swap window (every writer refreshes it); inside the
     * window — between the §TR6(a) commit and the §TR6(b) audible boundary — it keeps the
     * OUTGOING track's source, sink and linears while the live fields already carry the
     * incoming ones (the native factor is staged, not live, in that window).
     *
     * Two readers:
     * - the DISPLAY: [activeDigitalNormalization] (the card) and the Legible Gain rows via
     *   [displayedNormalizationSource] / [displayedRgSink] / [displayedReplayGainDb] /
     *   [displayedLoudnessApplied];
     * - the DAC ACTUATOR: every HVC SET_CUR dispatch under the HARDWARE sink reads its offset
     *   from here through [heardHardwareNormalizationDb], inside the dispatch mutex.
     *
     * Obligations this field carries for the actuator:
     * 1. at a dispatch read it equals the audible track's state, within the declared limits (rollback, cancel after the seed);
     * 2. it is frozen from the commit's `count++` until that commit's boundary (every writer
     *    checks [inPendingWindow]);
     * 3. it is refreshed at every boundary publication ([onBoundaryReached]: natural and
     *    generation-stale; the T14 cut's live seed after [boundaryCleared]), at [boundaryCleared]
     *    and at a new transport.
     *
     * @Volatile: written under [normLock] on Main / IO / pacing, read lock-free on the
     * diagnostics tick and in the dispatch.
     */
    @Volatile private var displayed: DisplayedNormalization =
        DisplayedNormalization(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL, 1.0f, LoudnessLevel.UNITY)

    /** The whole displayed state as one value (see [displayed]). */
    val displayedNormalization: DisplayedNormalization get() = displayed

    /** The display-side ReplayGain scalar (see [displayed]). */
    val displayedReplayGainLinear: Float get() = displayed.replayGainLinear

    /** The [NormalizationSource.LOUDNESS] sibling of [displayedReplayGainLinear]: the displayed level through the DIGITAL arm. */
    val displayedLoudnessLinear: Float get() = digitalLoudnessLinear(displayed.loudness)

    /** The display-side [normalizationSource] — the Legible Gain rows' label and gate. */
    val displayedNormalizationSource: NormalizationSource get() = displayed.source

    /** The display-side [rgSink] — the Legible Gain rows' sink. */
    val displayedRgSink: RgSink get() = displayed.sink

    /** [replayGainDb]'s display-side sibling, derived from [displayedReplayGainLinear]. */
    val displayedReplayGainDb: Float
        get() = linearToDb(displayedReplayGainLinear)

    private fun linearToDb(linear: Float): Float =
        if (linear <= 0f) 0f else (20.0 * Math.log10(linear.toDouble())).toFloat()

    /** The live state as a display value — what `displayed` collapses to outside a window. */
    private fun liveDisplay(): DisplayedNormalization =
        DisplayedNormalization(_normalizationSource.value, _rgSink.value, replayGainLinear, loudnessLevel)

    /**
     * The commit's own half of the pending window: set by the §TR6(a) commit site
     * ([stageBoundaryAround]'s arm) immediately before the drain-swap
     * seed runs and held TRUE until the bridge has pushed its `PendingTransition` and
     * pushed its `PendingTransition` ([boundaryPushed]) — or the placement is abandoned
     * ([boundaryCleared]). The bridge raises its count at
     * the COMMIT and runs this bracket later, at the audible boundary, so the ledger is
     * already >= 1 when the arm is set; the arm still covers the span from the stage to
     * the push, so no writer on another thread can decide LIVE while the native FIFO
     * holds the stage. Which write STAGES is a separate matter ([boundaryStagePending]). Written
     * and cleared under [normLock]; @Volatile for the lock-free test read.
     */
    @Volatile var boundaryStagingArmed: Boolean = false
        private set

    /**
     * The next normalization write is the commit's STAGE: set with the arm, cleared by
     * that write ([pushNormalizationLocked]) or by the bracket's close if no write came
     * (then the close stages the current factor itself). Under [normLock].
     */
    private var boundaryStagePending: Boolean = false

    /**
     * The pending window: armed, or at least one §TR6(a) commit whose boundary the
     * bridge still counts ([pendingBoundaries] — the bridge's ledger, no second one
     * here). While open, every normalization write after the stage is
     * [NormalizationWrite.UPDATE_PENDING] and the displayed state is frozen.
     */
    private fun inPendingWindow(): Boolean = boundaryStagingArmed || pendingBoundaries() > 0

    /**
     * §TR6(a) commit, step 5 — THE bracket the drain-swap commit site uses
     * (`QueueEventBridge.commitCallback` via its `stageNormalizationAround` hook):
     * arm → [seed] → close, all under ONE hold of [normLock]. The arm opens the window
     * so the seed's write stages rather than lands live; the close, right after the
     * seed returned and before the boundary marker is set, guarantees EXACTLY ONE
     * staged entry per commit (if the seed wrote nothing, the current effective factor
     * is staged now, so the native FIFO and the marker FIFO stay in lockstep) and the
     * INCOMING track's display state is returned for `PendingTransition`, to be
     * published at §TR6(b) by [onBoundaryReached]. The close runs in a `finally` so a
     * throwing seed can neither skip the stage nor leave the commit without its one
     * staged entry. Holding the
     * lock across the seed is what makes the three races impossible: a
     * concurrent writer runs entirely before the arm (a live write of what was then the
     * truth) or entirely after the close (an UPDATE_PENDING of the newest staged
     * entry), never in between. The window stays ARMED on return — the bridge's count
     * was raised at the commit, before this bracket runs at the audible boundary, and
     * [boundaryStagingArmed] is what keeps a writer on another thread from deciding
     * LIVE with the stage already in the native FIFO; the boundary site calls
     * [boundaryPushed] right after the push (in a `finally`, so a throw before the push
     * clears the arm too). Returns the incoming track's display state. The T14 path
     * runs the same seed outside this bracket: after a flush its writes land live on an emptied FIFO, so they are exact; in a skip
     * fade the seed runs inside the fade, after the withdrawal, and its writes route UPDATE_PENDING (see [skipFadeActive]). Pacing thread.
     */
    fun stageBoundaryAround(seed: () -> Unit): DisplayedNormalization = synchronized(normLock) {
        boundaryStagingArmed = true
        boundaryStagePending = true
        try {
            seed()
        } finally {
            if (boundaryStagePending) pushNormalizationLocked()
        }
        liveDisplay()
    }

    /**
     * §TR6(a) boundary, the push has landed: the bridge's `PendingTransition` is in its
     * deque (its count was raised at the commit), so the window is now carried by
     * [pendingBoundaries] and the placement's own arm drops. Also reached from the
     * boundary site's `finally` when a throw lands before the push (nothing pushed; the
     * bridge takes its count back down — the arm must not outlive the placement). Under
     * [normLock]. Pacing thread.
     */
    fun boundaryPushed() {
        synchronized(normLock) { boundaryStagingArmed = false }
    }

    /**
     * §TR6(b) — the audible boundary (`QueueEventBridge.applyBoundaryTransition`, after
     * the bridge has already decremented its pending count for this transition). The
     * native worker has already promoted this boundary's factor at its byte; here the
     * DISPLAYED state follows. When this was the LAST pending boundary the displayed
     * state is the LIVE one (so a mode toggle or backstop that landed meanwhile — an
     * UPDATE_PENDING, promoted natively — is shown, not the stale capture); otherwise
     * (stacked swaps, A→B→C with C still pending) the captured state is B's and is
     * shown until C's own boundary. `null` (a discarded boundary) collapses to
     * live. Under [normLock]. Pacing thread.
     */
    fun onBoundaryReached(captured: DisplayedNormalization?) {
        synchronized(normLock) {
            displayed = if (captured == null || pendingBoundaries() <= 0) liveDisplay() else captured
        }
    }

    /**
     * Marker-loss rule: the bytes a pending factor waited behind have ceased,
     * or are about to cease, to exist (seek, skip, jump, stop, T14, a new transport).
     * Here the arm drops and the displayed state collapses to live (the bridge has
     * zeroed, or will zero, its own count — the window's other half). The NATIVE
     * promotion of the newest pending factor happens at the reservoir FLUSH
     * (`nativeFlushReservoir`) or at the transport reset/open — the events at which
     * the waited-behind bytes actually vanish — never at the marker clear
     * (`nativeClearBoundaryMarkers` leaves the pending FIFO untouched: it runs on Main
     * ahead of the pacing thread's flush, and promoting there would re-level the
     * outgoing tail for the dispatch latency). Every Kotlin caller of the sink's
     * flushReservoir / clearBoundaryMarkers / cancelSpeculation reaches this, and so
     * does the dispatcher's new-transport capture. Under [normLock].
     */
    fun boundaryCleared() {
        synchronized(normLock) {
            boundaryStagingArmed = false
            boundaryStagePending = false
            displayed = liveDisplay()
        }
    }

    /**
     * The APPLIED scalar (the native min, not the wire pair; see [effectiveNormalizationPair]): the gated normalization the DIGITAL PCM scalar carries — EXACTLY
     * [computeLinearGain]'s own DIGITAL gate (`rgSink == DIGITAL && dvcActive`,
     * one source read) — as one scalar. Natively multiplied
     * into the lever pair per channel; `1.0f` means no normalization on the wire.
     *
     * **Derived at read, never latched.** A measured level is derived from the
     * sink-neutral [loudnessLevel] through the DIGITAL arm of [appliedNormalization], the mirror of the native law
     * (`norm_eff = min(norm, ceiling / max(gL, gR))`): a boost is held at the file's ceiling against the live USER lever pair (no duck), a
     * cut is unbounded. So a sink or source toggle can never yield an uncapped DIGITAL factor, whatever the level holds. This is
     * the APPLIED scalar (what the stage multiplies in); what travels to the native transport is the unbounded pair,
     * [effectiveNormalizationPair], and the bound is formed natively against the actual lever pair.
     */
    fun effectiveNormalization(): Float {
        val normalizationLinear = when (_normalizationSource.value) {
            NormalizationSource.NONE -> 1.0f
            NormalizationSource.REPLAYGAIN -> replayGainLinear
            NormalizationSource.LOUDNESS -> loudnessLinear
        }
        return if (_rgSink.value == RgSink.DIGITAL && dvcEnabled()) normalizationLinear else 1.0f
    }

    /**
     * The pair the native transport carries, under [effectiveNormalization]'s own gate
     * (`rgSink == DIGITAL && dvcActive`): the factor UNBOUNDED (a measured level is want + credit, never pre-capped) and its
     * ceiling: a boost with a valid true peak `10^(-TP/20)`; a boost with no valid peak 1.0; a cut, ReplayGain, NONE or a
     * gated-off sink the [NO_CEILING_DB] sentinel (`FLT_MAX`, passes bit-exactly). One value: factor and ceiling are written,
     * staged and updated together.
     */
    internal fun effectiveNormalizationPair(): NormalizationPair {
        if (_rgSink.value != RgSink.DIGITAL || !dvcEnabled()) return NormalizationPair.UNITY
        return when (_normalizationSource.value) {
            NormalizationSource.NONE -> NormalizationPair.UNITY
            NormalizationSource.REPLAYGAIN -> NormalizationPair(replayGainLinear, NO_CEILING_DB)
            NormalizationSource.LOUDNESS -> {
                val level = loudnessLevel
                val totalDb = level.wantDb + level.creditDb
                // The clip pad scales the factor AND a finite ceiling by 10^(-pad/20), so the native min(factor, ceiling / lever) is exactly the
                // unpadded min lowered by the pad: the value the display mirror ([appliedNormalization]'s `padDb`) states, formed once, never doubled with the ceiling.
                val padDb = level.marginDb.coerceAtLeast(0f)
                val factor = Math.pow(10.0, (totalDb - padDb).toDouble() / 20.0).toFloat()
                // A boost whose ceiling overflows fails CLOSED (1.0, as the native sanitizer would), never to the sentinel.
                val ceiling =
                    if (totalDb <= 0f) NO_CEILING_DB else Math.pow(10.0, (failClosedCeilingDb(level.ceilingDb) - padDb).toDouble() / 20.0).toFloat()
                NormalizationPair(factor, ceiling)
            }
        }
    }

    /** [effectiveNormalizationPair] read under [normLock], for the new-transport capture. */
    internal fun effectiveNormalizationPairLocked(): NormalizationPair = synchronized(normLock) { effectiveNormalizationPair() }

    /**
     * `max(gL, gR)` of the LIVE USER lever pair (DVC x balance, NO duck: the duck is applied in full after the bound) — the divisor of the native ceiling.
     * `1` with DVC off (no user lever exists). Pure read of volatile fields.
     */
    internal fun digitalLeverMax(): Float {
        val (left, right) = leverPair(includeDuck = false)
        return maxOf(left, right)
    }

    /**
     * The level the live normalization gives the track now sounding, as one linear scalar, through
     * the one level function ([normalizationLevelLinear]) over the live pair, the live sink and the live USER lever. Read under
     * [normLock]. Under HARDWARE the arm is the quantized one, at the live setpoint and the DAC [range].
     */
    internal fun passageLevelLinear(range: HvcVolumeRange?): Float = synchronized(normLock) {
        passageLevelOfStateLocked(liveDisplay(), range)
    }

    /**
     * The level the state the DAC holds at the skip's cut gives, through the same level function: the skip's level
     * callback forms A's level from it at the mix's first byte under HARDWARE. [outgoingAtCut] is the snapshot the skip fade resolved for the cut's
     * byte (the hand-over entry's), carried by value from the skip fade: the one reading, never re-read from the queue. Read under [normLock].
     */
    internal fun passageHeardLevelLinear(range: HvcVolumeRange?, outgoingAtCut: DisplayedNormalization): Float = synchronized(normLock) {
        passageLevelOfStateLocked(outgoingAtCut, range)
    }

    /**
     * The one level function over [state] under the live sink. The HARDWARE arm is the quantized one: the state's offset as the dispatch's own
     * resolver forms it (`appliedOf` at the live setpoint and [range]) and landed as the dispatch forms its total. Caller holds [normLock].
     */
    private fun passageLevelOfStateLocked(state: DisplayedNormalization, range: HvcVolumeRange?): Float {
        // A HARDWARE sink on a DAC with no usable volume control sends nothing: every track is at unity, so no entry, hold or law follows.
        if (_rgSink.value == RgSink.HARDWARE && !hvcUsable()) return 1.0f
        val volumeDb = _hvcVolumeDb.value
        val offsetDb = if (_rgSink.value == RgSink.HARDWARE) {
            appliedOf(state.source, state.replayGainLinear, state.loudness, RgSink.HARDWARE, volumeDb, range).appliedDb
        } else {
            0f
        }
        return normalizationLevelLinear(_rgSink.value, effectiveNormalizationPair(), digitalLeverMax(), offsetDb, volumeDb, range)
    }

    /**
     * The level a PAIR gives under the live sink and the live USER lever, through the one level function
     * ([normalizationLevelLinear]): the skip's level callback forms A's level from the pair in force at the cut. DIGITAL only (the callback reads
     * it only while [normalizationOnWire] holds, so the HARDWARE dB is never consulted). Read under [normLock].
     */
    internal fun passageLevelLinearOfPair(factor: Float, ceiling: Float): Float = synchronized(normLock) {
        normalizationLevelLinear(_rgSink.value, NormalizationPair(factor, ceiling), digitalLeverMax(), 0f)
    }

    /** Runs [body] under [normLock] (reentrant), so the skip's level callback reads both levels and moves the entry as one step against the writers. */
    internal fun underNormLock(body: () -> Unit) = synchronized(normLock) { body() }

    /** True when the wire carries the normalization natively (the DIGITAL sink with DVC on), the one case where the native factor can move. */
    internal fun normalizationOnWire(): Boolean = _rgSink.value == RgSink.DIGITAL && dvcEnabled()

    /**
     * True when the DAC carries the normalization (the HARDWARE sink and a DAC with a usable volume control, the
     * dispatch's own condition). With no usable control the dispatch sends nothing, so no level is held, glided or queued for the DAC.
     */
    internal fun normalizationOnDac(): Boolean = _rgSink.value == RgSink.HARDWARE && hvcUsable()

    /** True when the split normalization channel is wired (see the constructor). */
    val normalizationSplitActive: Boolean get() = onNormalizationChanged != null


    /** Reduce volume for audio focus ducking. Component-based — compounds with user volume. */
    fun duck() {
        duckGainDb = -12f  // ~0.25 linear
        // Push order: ducking pushes the scale BEFORE the lever, so a tear between the two stores can only leave the native
        // bound tighter than its final value (an under-boost moment), never looser, and never above the ceiling.
        onDuckScaleChanged?.invoke(duckScaleLinear())
        updateNativeGain()
    }

    /** Restore volume after ducking. */
    fun unduck() {
        duckGainDb = 0f
        // Push order: unducking pushes the lever FIRST, then the scale (the scale is the smaller value until it lands).
        updateNativeGain()
        onDuckScaleChanged?.invoke(duckScaleLinear())
    }

    /** The audio-focus duck as a linear scale (1.0 when not ducked): what the native bound applies after the ceiling. */
    fun duckScaleLinear(): Float =
        if (duckGainDb >= 0f) 1.0f else Math.pow(10.0, (duckGainDb / 20f).toDouble()).toFloat()

    /**
     * True when a duck is currently applied (duckGainDb != 0f).
     *
     * Read by [PlaybackService.onSessionActiveChanged] to re-duck a recovered
     * session that was ducked at the time of session failure. Must NOT be keyed
     * on [resumeOnFocusGain] — a session paused-for-focus is a separate orthogonal
     * state from one that was ducked.
     */
    val isDucked: Boolean get() = duckGainDb != 0f

    /** Set digital volume from VolumeProvider (physical buttons). Immediate within session.
     *  Only the gain math — diagnostics/structural logic stays in PlaybackEngine. */
    fun setDigitalVolumeDb(db: Float) {
        digitalVolumeDb = db.coerceIn(-60f, 0f)
        updateNativeGain()
    }

    /** Push a new linear RG scalar and
     *  immediately update the native gain boundary. */
    fun setReplayGain(linear: Float) {
        synchronized(normLock) {
            replayGainLinear = linear
            // The displayed state follows only outside a
            // pending window; inside it the outgoing track stays on the card until §TR6(b).
            if (!inPendingWindow()) displayed = liveDisplay()
            pushNormalizationLocked()
        }
    }

    /**
     * Write the sink-neutral measured level and immediately
     * update the native gain boundary. Mirrors [setReplayGain]'s shape — the [NormalizationSource.LOUDNESS] sibling.
     *
     * [level] carries the track's want and ceiling ([data.loudness.GainSourceCascade.Selection.wantDb] / `ceilingDb`); its credit
     * is taken from [credit], evaluated INSIDE [normLock] and only for a [LoudnessLevel.creditable] level, so a credit read from
     * the publisher can never be older than a reset site's re-credit ([setLoudnessCredit]) that took the lock after it. A
     * negative credit is no credit. [margin] is the stage's clip pad, read inside the same
     * lock and, from the engine, from the SAME single evaluation of the stage's resolution as [credit] (a pair: one resolution, never two reads): it lowers the
     * DIGITAL applied level on every outcome ([LoudnessLevel.marginDb], [appliedNormalization]'s `padDb`), so it is read for a level that is not creditable too
     * (a SafeDuck or tag-bootstrap level is padded like a measured one). It precedes [credit] so a trailing lambda is still the credit.
     *
     * **Live production writer** — invoked by the consent-gated writer chain
     * ([PlaybackEngine], [PlaybackService], Settings toggles). See [loudnessLevel]'s KDoc.
     */
    fun setLoudnessLevel(level: LoudnessLevel, margin: () -> Float = { 0f }, credit: () -> Float = { 0f }) {
        synchronized(normLock) {
            loudnessLevel = level.copy(
                creditDb = if (level.creditable) credit().coerceAtLeast(0f) else 0f,
                marginDb = margin().coerceAtLeast(0f),
            )
            if (!inPendingWindow()) displayed = liveDisplay()
            pushNormalizationLocked()
        }
    }

    /**
     * A mid-track reset site (a seek, Apply Now's rewind, the withdrawal of a stage that failed to build) re-credits the track
     * whose level is held: the credit becomes [creditDb] (from the resolution the site just returned; held only by a creditable level) and the clip pad becomes
     * [marginDb] (the same resolution; held by every level of the track), the want and the ceiling
     * are untouched, and the derived factor is written at once (LIVE, outside a pending window), before the post-reset bytes.
     * A no-op, returning false, when the held level belongs to another track ([songId]) or already holds this
     * credit and pad. Under [normLock]: atomic against a seed that holds the lock.
     */
    fun setLoudnessCredit(songId: Long, creditDb: Float, marginDb: Float = 0f): Boolean {
        synchronized(normLock) {
            val level = loudnessLevel
            if (level.songId != songId) return false
            val credit = if (level.creditable) creditDb.coerceAtLeast(0f) else level.creditDb
            val margin = marginDb.coerceAtLeast(0f)
            if (level.creditDb == credit && level.marginDb == margin) return false
            loudnessLevel = level.copy(creditDb = credit, marginDb = margin)
            if (!inPendingWindow()) displayed = liveDisplay()
            pushNormalizationLocked()
            return true
        }
    }

    /**
     * Channel Balance: set per-channel attenuation in dB.
     * Both values are coerced to [-24.0, 0.0]. Only the gain math and native
     * push — diagnostics/structural logic stays in PlaybackEngine.
     */
    fun setChannelBalanceDb(leftDb: Float, rightDb: Float) {
        val newLeft = leftDb.coerceIn(-24f, 0f)
        val newRight = rightDb.coerceIn(-24f, 0f)
        if (newLeft == channelBalanceLeftDb && newRight == channelBalanceRightDb) return  // no-op guard

        channelBalanceLeftDb = newLeft
        channelBalanceRightDb = newRight
        updateNativeGain()
    }

    /**
     * Enable or disable digital volume control.
     *
     * Returns true if the DVC state actually changed (caller should proceed with
     * structural/diagnostic logic). Returns false if same-value write (caller
     * should no-op).
     *
     * Note: does NOT call [updateNativeGain]. Gain gating is structural
     * ([dvcEnabled] reflects the session-captured dvcEnabled, not this live
     * flag). A native gain push without a rebuilt session would have no
     * audible effect under the constitutional doctrine.
     */
    fun setDigitalVolumeEnabled(enabled: Boolean): Boolean {
        if (digitalVolumeEnabledLive == enabled) return false
        digitalVolumeEnabledLive = enabled
        return true
    }


    /**
     * Compute per-channel linear gain from dB components.
     * Returns Pair(left, right).
     *
     * **DVC scalar path (unchanged):**
     * Components: [digitalVolumeDb] + [duckGainDb] per channel; [channelBalanceLeftDb] /
     * [channelBalanceRightDb] for the per-channel delta.
     *
     * **ReplayGain gate:**
     * [replayGainLinear] is multiplied into the PCM scalar when `rgSink == DIGITAL && dvcActive`
     * — natively: at the production site (the split
     * channel wired, [normalizationSplitActive]) this method returns the LEVER pair alone and
     * the gated pair ([effectiveNormalizationPair]) travels separately through
     * [onNormalizationChanged] to be multiplied in by the transport at assembly, live or
     * at the audible boundary; only an unwired controller folds the product into this pair.
     * The DIGITAL-RG path requires BOTH conditions:
     *   1. [rgSink] == [RgSink.DIGITAL]  — the Settings ViewModel cross-toggle has selected
     *      the digital (software) sink for RG.
     *   2. [dvcActive] == true — the session was built with DVC engaged (structural gate,
     *      same as channel balance and digital volume).
     * When DVC is off and rgSink==DIGITAL, the scalar resolves to unity (RG not applied to PCM).
     * This matches the hardware-RG path, which operates via SET_CUR outside this method.
     *
     * **Hardware RG:** when `rgSink == HARDWARE`, the [replayGainDb] value is dispatched
     * by [PlaybackService] to the HVC Feature Unit via SET_CUR. This method does NOT touch
     * that path. The separation is by design: PCM scalar (here) vs. USB control transfer
     * (PlaybackService/HvcVolumeWriter).
     *
     * Channel Balance and [replayGainLinear] are gated on [dvcEnabled]
     * alongside DVC's own dB level, so the audible effect appears together with the LP_ATT
     * badge (no mid-session dishonest window). When DVC is off, all three resolve to unity
     * and the native side's unity-bypass fast path skips all per-sample math.
     *
     * **NormalizationSource.** [RgSink] gates ONLY "which sink carries the
     * active normalization." [normalizationSource] selects WHICH scalar is multiplied into the
     * DIGITAL arm: [replayGainLinear] ([NormalizationSource.REPLAYGAIN]) or [loudnessLinear]
     * ([NormalizationSource.LOUDNESS]), with [NormalizationSource.NONE] resolving to unity.
     * [normalizationSource] defaults to [NormalizationSource.REPLAYGAIN], so a listener who has
     * not opted into LOUDNESS gets the unconditional `replayGainLinear` read. A listener who opts in
     * flips [normalizationSource] to [NormalizationSource.LOUDNESS] and this branch selects
     * [loudnessLinear] for them; [GainState] on the Heretical fork carries whichever source is
     * active exactly as it carried RG, because at most one source ever fires.
     */
    fun computeLinearGain(): Pair<Float, Float> {
        val (leftLinear, rightLinear) = leverPair()
        // DIGITAL normalization is gated on BOTH rgSink==DIGITAL AND dvcActive.
        // Which scalar rides that gate is selected by normalizationSource — at most
        // one of replayGainLinear/loudnessLinear is ever read here (only one
        // NormalizationSource value exists at a time).
        // When rgSink==HARDWARE, normalization travels via SET_CUR — not via the PCM scalar.
        // When rgSink==DISABLED, no normalization applies regardless of source.
        //
        // When the split normalization channel
        // is wired (normalizationSplitActive) the factor is NOT folded in here — the
        // pair is the LIVE lever pair (DVC × ducking × balance) alone and the gated
        // factor travels separately via effectiveNormalizationPair() so it can be deferred
        // to the audible boundary while these levers stay live. Same gate, one read.
        if (normalizationSplitActive) return leftLinear to rightLinear
        val rgLinear = effectiveNormalization()
        return (leftLinear * rgLinear) to (rightLinear * rgLinear)
    }

    /** The live LEVER pair alone (DVC x ducking x balance, each at most 1), normalization excluded: what native `nativeSetGain` carries. [includeDuck] false yields the USER pair (DVC x balance), what the bound divides by. */
    private fun leverPair(includeDuck: Boolean = true): Pair<Float, Float> {
        val duckDb = if (includeDuck) duckGainDb else 0f
        val dvcActive = dvcEnabled()
        val userDb = if (dvcActive) digitalVolumeDb else 0f
        val balanceLeftDb = if (dvcActive) channelBalanceLeftDb else 0f
        val balanceRightDb = if (dvcActive) channelBalanceRightDb else 0f
        val totalLeftDb = userDb + duckDb + balanceLeftDb
        val totalRightDb = userDb + duckDb + balanceRightDb
        val leftLinear =
            if (totalLeftDb >= 0f) 1.0f
            else Math.pow(10.0, (totalLeftDb / 20f).toDouble()).toFloat()
        val rightLinear =
            if (totalRightDb >= 0f) 1.0f
            else Math.pow(10.0, (totalRightDb / 20f).toDouble()).toFloat()
        return leftLinear to rightLinear
    }

    /**
     * The USER lever max ([digitalLeverMax]) as a flow: refreshed wherever the lever is pushed ([updateNativeGain]), so the
     * boost disclosure that depends on it (Charta, Diagnostics) re-reads when the volume or the balance moves.
     */
    private val _digitalLeverMaxFlow = MutableStateFlow(1.0f)
    internal val digitalLeverMaxFlow: StateFlow<Float> = _digitalLeverMaxFlow.asStateFlow()

    private fun updateNativeGain() {
        _digitalLeverMaxFlow.value = digitalLeverMax()
        val (left, right) = computeLinearGain()
        onGainChanged(left, right)
    }

    /**
     * THE ONE OWNER of every normalization write: every path
     * that recomputes the factor — [setReplayGain] / [setLoudnessLevel] / [setLoudnessCredit], and through them
     * `seedReplayGain`, `seedLoudnessGain`, `setReplayGainMode`, `setReplayGainEnabled`,
     * `reseedLoudnessGainForCurrentTrack`, the drain-swap correction and the async prefetch
     * backstop in `PlaybackEngine` — lands here. The [NormalizationWrite] is decided by the
     * boundary state, never by the caller:
     *
     *  - [boundaryStagePending] (the §TR6(a) commit's first write) → [NormalizationWrite.STAGE_AT_BOUNDARY],
     *    clearing that flag (the arm itself stays up until [boundaryPushed]);
     *  - the window still open ([boundaryStagingArmed], or a boundary still pending on the
     *    bridge's ledger, [pendingBoundaries]), or a skip fade active ([skipFadeActive]), or a crossfade's
     *    normalization edge still pending ([edgePending], the session's published pair) → [NormalizationWrite.UPDATE_PENDING];
     *  - otherwise (the sole remaining case) → [NormalizationWrite.LIVE].
     *
     * Without the split channel the composed product goes to [onGainChanged] as it always did.
     *
     * Caller holds [normLock]: the decision and the channel call are one critical
     * section, so no two writers can both see `armed` and no writer can
     * decide LIVE before an arm and land after it.
     */
    private fun pushNormalizationLocked() {
        _digitalLeverMaxFlow.value = digitalLeverMax()  // Refreshed at every seed too (the DVC gate is session-captured)
        val channel = onNormalizationChanged
        if (channel == null) {
            updateNativeGain()
            return
        }
        val write = when {
            boundaryStagePending -> {
                boundaryStagePending = false
                NormalizationWrite.STAGE_AT_BOUNDARY
            }
            inPendingWindow() || skipFadeActive() || edgePending() -> NormalizationWrite.UPDATE_PENDING
            else -> NormalizationWrite.LIVE
        }
        channel(effectiveNormalizationPair(), write)
    }
}
