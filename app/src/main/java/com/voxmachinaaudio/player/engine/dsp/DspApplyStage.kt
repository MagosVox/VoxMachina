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

import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME

/**
 * Types for the DSP "Apply Now" orchestrator.
 *
 * The orchestrator is the single source of truth for the user-driven seek-flush
 * mechanic that lets a DSP stage take effect mid-session without a full session
 * rebuild. Every stage in [DspApplyStage] shares the primitive.
 *
 * **Doctrine:**
 *
 * 1. **Per-stage display mode.** EQ stays HIDE_WHEN_BLOCKED (vanishes when not
 *    applicable, no reason text). Resampler stays GREY_WITH_REASON (shows a
 *    grey button with the blocking reason). Future stages register with one
 *    of the two modes — both are first-class. Per-stage policy field, not a
 *    global default.
 *
 * 2. **30 s visibility timer.** The auto-dismiss timer applies to
 *    EQ and Resampler alike. Both auto-hide after 30 s of
 *    inactivity; both reset on a new dirty change. The dirty flag is NOT
 *    cleared by the timer — only visibility is.
 *
 * 3. **EQ has no user-visible blocked-reason strings.** EQ's BP and DSD
 *    exclusions are enforced upstream by the EQ UI layer (the `showApply`
 *    `!isBitPerfect` predicate on EqScreen, plus the Alteration Forbidden dialog on the master
 *    switch that prevents `markDirty` from being called under BP). The
 *    orchestrator itself enforces only the two session-structural reasons:
 *    `NO_ACTIVE_SESSION` and `NON_RESERVOIR_TRANSPORT`. Resampler keeps its
 *    5-row reason table.
 *
 * 4. **Blocked-reason precedence is pinned in the enum's natural ordering.**
 *    Most-fundamental first: NO_ACTIVE_SESSION → STAGE_NOT_IN_CHAIN →
 *    BIT_PERFECT_MODE → DSD_TRANSPORT → NON_RESERVOIR_TRANSPORT. Multi-reason
 *    cases are vanishingly rare in practice; the cascade order is documented
 *    explicitly so future readers don't have to derive it.
 *
 * 5. **Per-stage rewind values.** The seek window is `reservoir depth +
 *    DSP impulse response tail`, which differs by stage. Biquad-based stages
 *    (EQ, Crossfeed, Auditory Comp) use 100 ms; the Resampler uses a 500 ms
 *    reservoir term plus the new kernel's own tail, read from its description
 *    per apply (DspApplyOrchestrator.rewindMsFor).
 *    The orchestrator carries `rewindMs` per stage; unifying would either
 *    glitch (100 ms for resampler leaks stale samples) or annoy (500 ms for
 *    EQ creates a pointless audible jump).
 */

/**
 * Identifies which DSP stage owns a particular Apply Now affordance. Each
 * stage has its own dirty StateFlow, its own [StagePolicy], and its own
 * consumer surface in the UI.
 *
 * **Convention:** a stage is declared here only when it has a live
 * consumer, never pre-declared as a dead enum entry.
 */
enum class DspApplyStage {
    /** The graphic/parametric EQ. 100 ms rewind, hide-when-blocked. */
    EQ,
    /** The resampler cascade. 500 ms reservoir term + the kernel's tail, grey-with-reason. */
    RESAMPLER,
    /**
     * The partitioned-overlap convolver. 500 ms rewind (the IR
     * may have a long tail, and the rebuffering layer's one-block prefill
     * adds ~21 ms on top of the reservoir drain). Grey-with-reason — the
     * convolver has meaningful blocked reasons (no IR loaded, rate mismatch,
     * BIT_PERFECT, DSD transport) and the user benefits from seeing them.
     *
     * Unlike EQ and Resampler, the convolver cannot hot-reconfigure — the
     * IR is baked in at native construction time. Apply Now for the convolver
     * triggers a stage-level hot-swap in PlaybackEngine (destroy old
     * processor, construct new with new IR, inject into the live
     * PacedStreamingSession.activeConvolverProcessor field) PLUS the
     * standard seek-flush to drain the reservoir. Same Apply Now UX as the
     * other stages from the user's seat.
     */
    CONVOLVER,
    /** Crossfeed. 100 ms rewind, hide-when-blocked. */
    CROSSFEED,
    /** Auditory compensation. 100 ms rewind, hide-when-blocked. */
    AUDITORY_COMP,
    /**
     * The tempered stage's slider release. 100 ms rewind, hide-when-blocked. The rewind is
     * a mid-track reset site, so the new resolution starts with its 10 ms fade; no gain write accompanies it.
     */
    TEMPERED,
}

/**
 * Why is the Apply Now affordance unavailable for a given stage right now?
 *
 * The enum's natural ordering IS the canonical precedence. When multiple
 * conditions are simultaneously true, [DspApplyDecisions.computeBlockedReason]
 * returns the FIRST matching reason in this declaration order. Most-fundamental
 * first (no session) → progressively more specific.
 *
 * The reasons are global to the orchestrator. Per-stage policy controls which
 * subset is enforced (see [StagePolicy.enforcedReasons]) and how the result
 * is rendered (see [StagePolicy.displayMode]).
 */
enum class BlockedReason(val displayText: String) {
    /** No session present (engine has nothing playing). */
    NO_ACTIVE_SESSION(displayText = "No active session"),

    /**
     * The stage is not currently in the audio chain. For Resampler this means
     * the source rate matches the DAC's rate (no resampling happening); for a
     * future Convolver it would mean the IR is unloaded; for a hypothetical
     * EQ usage it would mean the EQ toggle is off. The stage's `inChain`
     * predicate is supplied by the consumer at registration time.
     */
    STAGE_NOT_IN_CHAIN(displayText = "Not active in current session"),

    /**
     * Fidelity policy is BIT_PERFECT, which excludes any DSP-tier stage. EQ
     * does not enforce this reason at the orchestrator level — the BP
     * exclusion for EQ is enforced upstream by the EqScreen `showApply`
     * predicate (`!isBitPerfect`) and the Alteration Forbidden
     * dialog that prevents `markDirty` from being called under BP. Resampler
     * does enforce it at the orchestrator level.
     */
    BIT_PERFECT_MODE(displayText = "Bit Perfect mode"),

    /**
     * Active session is a DSD transport (DSD Native or DoP). DSD transports
     * cannot mid-session apply float-domain DSP changes — the session must
     * rebuild to take effect.
     *
     * **Per-stage enforcement:**
     * - **RESAMPLER:** orchestrator-enforced (still listed in
     *   `DefaultStagePolicies[RESAMPLER].enforcedReasons`). Resampler is
     *   structurally a PCM-to-PCM rate-change stage; it has no meaning on
     *   a DSD wire transport, so the master-on semantic is undefined for
     *   DSD source. Stays blocked.
     * - **CONVOLVER / CROSSFEED / EQ / AUDITORY_COMP:** orchestrator-level
     *   block REMOVED. These stages bypass via ViewModel-branch dispatch —
     *   `PlaybackViewModel.apply{Eq,Convolver,Crossfeed,AuditoryComp}Now`
     *   each branch above the orchestrator under
     *   `(isDsdTransport && !isBitPerfect && stageDirty && wantsContamination)`
     *   and call `PlaybackEngine.requestRegimeRebuild`. The rebuild forces
     *   full session re-acquisition through
     *   `SessionCreationDispatcher.maybeOverrideDsdSpecForDsp`, which reads
     *   the corresponding live `xxxConfiguration?.enabled` and coerces
     *   DSD → PCM when warranted.
     */
    DSD_TRANSPORT(displayText = "DSD transport"),

    /**
     * Active session is using INLINE strategy, not RESERVOIR. The seek-flush
     * primitive is RESERVOIR-only; on INLINE there is no buffered audio to
     * drain, so the apply takes effect on the next chunk anyway.
     */
    NON_RESERVOIR_TRANSPORT(displayText = "Non-reservoir transport"),
}

/**
 * How the consumer should render the Apply Now button when its stage is
 * blocked. Per-stage choice, picked at registration time and pinned in
 * [StagePolicy.displayMode].
 *
 * - [HIDE_WHEN_BLOCKED]: button is rendered only when the stage is fully
 *   ready (dirty, in chain, no blocking conditions). When blocked, no UI is
 *   shown — the user simply doesn't see the affordance. EQ's pattern.
 * - [GREY_WITH_REASON]: button is rendered whenever the stage is dirty, in
 *   one of two states: enabled (green) or disabled (grey, with the
 *   [BlockedReason.displayText] underneath). Resampler's pattern.
 */
enum class DisplayMode {
    HIDE_WHEN_BLOCKED,
    GREY_WITH_REASON,
}

/**
 * Per-stage configuration for the orchestrator. Each stage registers its
 * policy at engine init (or on first use); the orchestrator stores it and
 * uses it for every Apply Now decision.
 *
 * **Why per-stage and not global:** EQ and
 * Resampler differ deliberately on the rewind value, the display mode, and
 * the inventory of blocked reasons that get enforced. Forcing a single
 * global policy would either regress one of the consumers' UX or introduce
 * audible glitches (a 100 ms rewind on the resampler leaves stale
 * samples in the reservoir). Per-stage is the only correct shape.
 *
 * @property rewindMs Backward seek window in milliseconds. Computed by the
 *   stage as `reservoir depth worst-case + DSP impulse response tail`; it is
 *   the RESERVOIR term: EQ uses 100 ms (its biquad tail is short); Resampler
 *   uses 500 ms, and its apply ADDS the new kernel's tail per call
 *   ([DspApplyOrchestrator.rewindMsFor]: group delay + block latency from the
 *   kernel's description). The seek-target math then runs through
 *   [ApplyNowSeekMath.computeRewindTargetFrames] using the session's
 *   output sample rate.
 * @property displayMode Whether the consumer should hide the button or
 *   render a grey-with-reason state when blocked. See [DisplayMode].
 * @property visibilityTimeoutMs Auto-dismiss timeout in milliseconds for
 *   the visible state. After this many milliseconds with no new dirty
 *   change, the button is auto-hidden (the dirty flag stays true; only
 *   visibility is affected). 30 s for both EQ and Resampler. Null disables
 *   the timer entirely.
 * @property enforcedReasons Subset of [BlockedReason] entries that the
 *   stage actually checks during the visibility predicate. EQ's set is the
 *   minimal `{NO_ACTIVE_SESSION, NON_RESERVOIR_TRANSPORT}` because the
 *   other conditions are enforced UPSTREAM of the orchestrator by the EQ
 *   UI layer:
 *   - **BIT_PERFECT exclusion:** EQ's master toggle is UI-locked under BP
 *     via the Alteration Forbidden dialog (EqScreen.kt master switch), and
 *     the EqScreen `showApply` visibility predicate gates on `!isBitPerfect`. Band controls under BP
 *     are passed `enabled=false` to Compose, preventing `onValueChange` from
 *     firing — `markDirty` is never called under BP.
 *   - **DSD_TRANSPORT:** under DSD transport (non-BP),
 *     `PlaybackViewModel.applyEqNow` branches above the orchestrator and
 *     dispatches `PlaybackEngine.requestRegimeRebuild` — the orchestrator
 *     path is reserved for non-DSD reservoir flush. The rebuild forces
 *     full session re-acquisition through
 *     `SessionCreationDispatcher.maybeOverrideDsdSpecForDsp`, which reads
 *     `eqConfiguration?.enabled` live and coerces DSD → PCM when warranted.
 *     See `PlaybackViewModel.applyEqNow` for the branch.
 *   - **STAGE_NOT_IN_CHAIN:** irrelevant for EQ because charter.D5 (Apply
 *     Now is a reservoir-drain mechanic) means the EQ flush is meaningful
 *     on BOTH enable AND disable transitions — chain membership is
 *     orthogonal to flush eligibility. The ViewModel computes
 *     `inChain = !isBitPerfect`, not `inChain = eqEnabled`.
 *
 *   Resampler's set is the full inventory. **The set's iteration order is
 *   irrelevant** — precedence comes from the [BlockedReason] enum's natural
 *   declaration order, which [DspApplyDecisions.computeBlockedReason]
 *   iterates independently of the set.
 */
data class StagePolicy(
    val rewindMs: Long,
    val displayMode: DisplayMode,
    val visibilityTimeoutMs: Long?,
    val enforcedReasons: Set<BlockedReason>,
    /**
     * Per-stage display text overrides. When a [BlockedReason] appears in this
     * map, [displayTextFor] returns the overridden string instead of
     * [BlockedReason.displayText]. Used so the convolver can surface a
     * meaningful message for [BlockedReason.STAGE_NOT_IN_CHAIN] instead of the
     * generic "Not active in current session" default that lives on the enum
     * value.
     */
    val reasonDisplayOverrides: Map<BlockedReason, String> = emptyMap(),
) {
    /**
     * Stage-aware display text for [reason]. Returns the override from
     * [reasonDisplayOverrides] if present, otherwise falls back to
     * [BlockedReason.displayText].
     */
    fun displayTextFor(reason: BlockedReason): String =
        reasonDisplayOverrides[reason] ?: reason.displayText
}

/**
 * Snapshot of the session-level conditions that the orchestrator's
 * visibility predicate consumes. Provided to [DspApplyDecisions.computeBlockedReason]
 * as a single struct so the pure decision logic stays a function of its
 * inputs only — fully testable without an engine.
 *
 * **Domain note:** none of these fields are stage-specific. The per-stage
 * `inChain` flag is supplied separately because each stage defines "in
 * chain" differently (Resampler: source rate ≠ DAC rate; future Convolver:
 * IR loaded; etc.).
 */
data class DspApplySessionConditions(
    val sessionActive: Boolean,
    val isReservoirStrategy: Boolean,
    val isBitPerfect: Boolean,
    val isDsdTransport: Boolean,
    /**
     * True when [isBitPerfect] (the processor-chain lock base) is held by the `MODULATED_DSD` creed
     * rather than by Bit Perfect. A COPY discriminator only: the
     * blocked-reason decision still reads [isBitPerfect]; the displayed reason names the creed.
     */
    val lockedByCreed: Boolean = false,
)

/**
 * The blocked-reason text beside a greyed Apply Now when the processor-chain lock is held by the DSD
 * Modulated creed rather than Bit Perfect: names the policy, claims
 * nothing about sound. Shown in place of [BlockedReason.BIT_PERFECT_MODE]'s "Bit Perfect mode".
 */
internal const val CREED_LOCK_DISPLAY_TEXT = "$MODULATED_DSD_DISPLAY_NAME policy"

/**
 * Outcome of a [DspApplyOrchestrator.applyNow] call. The success path
 * fires the seek-flush; the blocked path returns the matching
 * [BlockedReason] without side effects; the no-op path indicates that
 * the stage was clean (already-applied) so no work was needed.
 */
sealed class ApplyResult {
    object Success : ApplyResult()
    object NotDirty : ApplyResult()
    data class Blocked(val reason: BlockedReason) : ApplyResult()
}

/**
 * Default per-stage policies. A new stage appends its own entry here.
 *
 * Pinned values:
 * - **EQ:** 100 ms rewind, HIDE_WHEN_BLOCKED, 30 s visibility timeout,
 *   minimal enforced-reasons set (`{NO_ACTIVE_SESSION, NON_RESERVOIR_TRANSPORT}`
 *   only — BP/DSD exclusions are enforced upstream by the EQ UI layer per
 *   charter.D5 doctrinal symmetry; see the
 *   [StagePolicy.enforcedReasons] kdoc above for the full upstream mechanism).
 * - **RESAMPLER:** 500 ms rewind, GREY_WITH_REASON, 30 s visibility timeout,
 *   full enforced-reasons set (5 rows from the live MainActivity table).
 * - **CROSSFEED:** 100 ms rewind, HIDE_WHEN_BLOCKED, 30 s visibility timeout
 *   (same display mode and timer as EQ: the button vanishes when nothing can be
 *   applied, no reason text). Unlike EQ, crossfeed also hides under Bit Perfect:
 *   its set enforces BIT_PERFECT_MODE, which EQ enforces at its screen instead.
 * - **CONVOLVER:** 500 ms rewind, GREY_WITH_REASON, 30 s visibility timeout.
 *   Enforced-reasons set: `{NO_ACTIVE_SESSION, BIT_PERFECT_MODE, NON_RESERVOIR_TRANSPORT}` —
 *   deliberately omits [BlockedReason.STAGE_NOT_IN_CHAIN] AND
 *   [BlockedReason.DSD_TRANSPORT]. Same charter.D5 rationale as EQ: Apply Now is a reservoir-drain mechanic that is meaningful on
 *   BOTH enable AND disable transitions. When the user disables the convolver
 *   mid-session the reservoir may hold ~30 s of convolved audio; Apply Now
 *   should drain it. [STAGE_NOT_IN_CHAIN] cannot reliably distinguish
 *   "convolver was never active" from "convolver was just disabled" because
 *   [StructuralTruth.convolverActive] is baked at session assembly time and
 *   does not update on hot-creates — a session built without the convolver
 *   (IR loaded after playback started) keeps `convolverActive = false` in the
 *   structural truth even while the convolver is live mid-session (the render's
 *   own `convolverActive` is republished live at the hot-swap commit).
 *
 *   [BlockedReason.DSD_TRANSPORT] is not in the enforced-reasons set. Under DSD transport,
 *   `PlaybackViewModel.applyConvolverNow` branches above the orchestrator and
 *   dispatches `PlaybackEngine.requestRegimeRebuild` — the orchestrator path
 *   is reserved for non-DSD reservoir flush. The rebuild forces full session
 *   re-acquisition through `SessionCreationDispatcher.maybeOverrideDsdSpecForDsp`,
 *   which reads the room's intent (`roomIntent.config?.enabled && roomIntent.ir != null`: the build's one snapshot of the
 *   engine's wanted configuration and wanted IR) and coerces DSD → PCM when warranted. See
 *   `PlaybackViewModel.applyConvolverNow` for the branch.
 */
val DefaultStagePolicies: Map<DspApplyStage, StagePolicy> = mapOf(
    DspApplyStage.EQ to StagePolicy(
        rewindMs = 100L,
        displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
        visibilityTimeoutMs = 30_000L,
        enforcedReasons = setOf(
            BlockedReason.NO_ACTIVE_SESSION,
            BlockedReason.NON_RESERVOIR_TRANSPORT,
        ),
    ),
    DspApplyStage.RESAMPLER to StagePolicy(
        // The RESERVOIR term only. The resampler's apply adds the new kernel's tail per call
        // (DspApplyOrchestrator.rewindMsFor: group delay + block latency from the kernel's description).
        rewindMs = 500L,
        displayMode = DisplayMode.GREY_WITH_REASON,
        visibilityTimeoutMs = 30_000L,
        enforcedReasons = setOf(
            BlockedReason.NO_ACTIVE_SESSION,
            BlockedReason.STAGE_NOT_IN_CHAIN,
            BlockedReason.BIT_PERFECT_MODE,
            BlockedReason.DSD_TRANSPORT,
            BlockedReason.NON_RESERVOIR_TRANSPORT,
        ),
        reasonDisplayOverrides = mapOf(
            BlockedReason.STAGE_NOT_IN_CHAIN to "Source rate matches DAC",
        ),
    ),
    DspApplyStage.CONVOLVER to StagePolicy(
        rewindMs = 500L,
        displayMode = DisplayMode.GREY_WITH_REASON,
        visibilityTimeoutMs = 30_000L,
        enforcedReasons = setOf(
            // STAGE_NOT_IN_CHAIN intentionally absent — see KDoc above.
            // DSD_TRANSPORT intentionally absent —
            // PlaybackViewModel.applyConvolverNow branches above the
            // orchestrator and dispatches requestRegimeRebuild.
            BlockedReason.NO_ACTIVE_SESSION,
            BlockedReason.BIT_PERFECT_MODE,
            BlockedReason.NON_RESERVOIR_TRANSPORT,
        ),
    ),
    DspApplyStage.CROSSFEED to StagePolicy(
        rewindMs = 100L,
        displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
        visibilityTimeoutMs = 30_000L,
        enforcedReasons = setOf(
            // STAGE_NOT_IN_CHAIN intentionally absent — mirrors CONVOLVER's
            // charter.D5 doctrine. `crossfeedInChain` is session-truth derived
            // from StructuralTruth.crossfeedActive (baked at session assembly,
            // doesn't update on hot-creates). Under DSD render it is
            // unconditionally false via PlaybackViewModel.kt:1646
            // `staticDiag.render as? PcmRender ?: return@combine false`.
            // Using STAGE_NOT_IN_CHAIN here would silently block the
            // DSD branch: Crossfeed Apply Now under DSD Wide would hide the
            // button (this stage hides when blocked) because crossfeedInChain=false
            // on DSD render.
            // DSD_TRANSPORT intentionally absent —
            // PlaybackViewModel.applyCrossfeedNow branches above the
            // orchestrator and dispatches requestRegimeRebuild.
            BlockedReason.NO_ACTIVE_SESSION,
            BlockedReason.BIT_PERFECT_MODE,
            BlockedReason.NON_RESERVOIR_TRANSPORT,
        ),
    ),
    DspApplyStage.AUDITORY_COMP to StagePolicy(
        rewindMs = 100L,
        displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
        visibilityTimeoutMs = 30_000L,
        enforcedReasons = setOf(
            BlockedReason.NO_ACTIVE_SESSION,
            BlockedReason.NON_RESERVOIR_TRANSPORT,
        ),
    ),
    // EQ's policy. The stage has no
    // Apply Now button, so no visibility timer runs, and no INLINE lane exists, so the non-reservoir reason
    // has nothing to enforce.
    DspApplyStage.TEMPERED to StagePolicy(
        rewindMs = 100L,
        displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
        visibilityTimeoutMs = null,
        enforcedReasons = setOf(
            BlockedReason.NO_ACTIVE_SESSION,
        ),
    ),
)
