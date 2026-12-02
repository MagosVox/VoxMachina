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

/**
 * Pure decision logic for the DSP "Apply Now" orchestrator.
 *
 * The orchestrator class itself is impure (it owns dirty StateFlows, a
 * coroutine scope for timers, and an engine reference for the seek-flush
 * call), but the DECISION layer — given a snapshot of session conditions,
 * stage conditions, and a stage policy, what is the blocked reason and what
 * is the rendered button state — is fully testable as pure logic.
 *
 * This object is the analog of [com.voxmachinaaudio.player.audio.diagnostics.DistressCanary]:
 * a pure data-in, data-out helper with no Android, no engine, no coroutines,
 * no StateFlows. Hand-crafted POJO inputs, deterministic outputs, JUnit
 * tests in the project's standard idiom.
 */
object DspApplyDecisions {

    /**
     * Compute the blocked reason for a given stage, given a snapshot of the
     * session conditions and the stage's per-stage state.
     *
     * **Algorithm:** if the stage isn't dirty, no blocked-reason calculation
     * runs (the button isn't visible at all). Otherwise iterate the
     * [BlockedReason] enum's natural ordering (which IS the canonical
     * precedence — most-fundamental first), and for each reason check
     * whether (a) the stage's policy enforces this reason, and (b) the
     * session conditions match the reason. Return the first matching reason
     * or null if none apply.
     *
     * **Precedence rule:** the precedence order is the
     * declaration order in [BlockedReason]. Multi-condition cases are rare
     * in practice (almost the only realistic combo is BP + DSD), and the
     * "fundamental → derivative" cascade is the natural reading order.
     *
     * @param stagePolicy The per-stage policy. Determines which reasons are
     *   enforced for this stage. EQ's set is minimal; Resampler's is the full
     *   inventory.
     * @param dirty Whether the stage's settings have changed since the last
     *   apply. False short-circuits to null (clean stages have no reason).
     * @param inChain Whether the stage is structurally eligible for an Apply
     *   Now flush. The exact computation is per-stage and lives at the
     *   ViewModel action site (not in this pure decision function):
     *   - Resampler: structural rate mismatch — source rate ≠ DAC rate.
     *   - Convolver: convolver processor is loaded, master-enabled, and
     *     session is not BIT_PERFECT.
     *   - EQ: `!isBitPerfect` — the question for EQ is "can a flush have an
     *     audible effect in this session type?", NOT "is EQ currently active
     *     in the pipeline?". Per charter.D5 (doctrinal symmetry), EQ Apply Now must surface on BOTH
     *     enable AND disable transitions because the reservoir holds
     *     stale-relative-to-intent audio in either direction. The classical
     *     "is the stage's enabled toggle on" predicate was an overreach — it
     *     hid the button on disable. BIT_PERFECT is the hard exclusion: EQ is
     *     UI-locked under BP via the Alteration Forbidden dialog, so the
     *     reservoir never holds EQ'd audio under BP regardless of toggle
     *     state. Note: for EQ, `STAGE_NOT_IN_CHAIN` is NOT in the
     *     `enforcedReasons` set, so the value of this parameter does not
     *     affect the blocked-reason result for EQ — the BP exclusion is
     *     enforced at the EqScreen visibility layer, not here.
     * @param session Session-level conditions snapshot. See
     *   [DspApplySessionConditions].
     *
     * @return The first matching blocked reason in canonical precedence
     *   order, or null if the stage is fully ready to apply. A null result
     *   means [DspApplyOrchestrator.applyNow] will fire the seek-flush.
     */
    fun computeBlockedReason(
        stagePolicy: StagePolicy,
        dirty: Boolean,
        inChain: Boolean,
        session: DspApplySessionConditions,
    ): BlockedReason? {
        if (!dirty) return null
        // Iterate enum's natural ordering. This is the precedence.
        for (reason in BlockedReason.entries) {
            if (reason !in stagePolicy.enforcedReasons) continue
            val matches = when (reason) {
                BlockedReason.NO_ACTIVE_SESSION -> !session.sessionActive
                BlockedReason.STAGE_NOT_IN_CHAIN -> !inChain
                BlockedReason.BIT_PERFECT_MODE -> session.isBitPerfect
                BlockedReason.DSD_TRANSPORT -> session.isDsdTransport
                BlockedReason.NON_RESERVOIR_TRANSPORT -> !session.isReservoirStrategy
            }
            if (matches) return reason
        }
        return null
    }

    /**
     * Render-state for the Apply Now button. Consumers map this to their
     * actual Compose UI: HIDDEN means render no button at all,
     * VISIBLE_ENABLED means render the green-actionable button,
     * VISIBLE_DISABLED_WITH_REASON means render the grey button with the
     * reason text underneath.
     */
    enum class ButtonState {
        HIDDEN,
        VISIBLE_ENABLED,
        VISIBLE_DISABLED_WITH_REASON,
    }

    /**
     * Compute the rendered button state from the dirty flag, the blocked
     * reason (or null), the stage's display mode, and the visibility
     * timeout state.
     *
     * **Truth table:**
     *
     * | dirty | reason | displayMode       | timedOut | result                          |
     * |-------|--------|-------------------|----------|----------------------------------|
     * | false | -      | -                 | -        | HIDDEN                          |
     * | true  | null   | HIDE_WHEN_BLOCKED | false    | VISIBLE_ENABLED                 |
     * | true  | null   | HIDE_WHEN_BLOCKED | true     | HIDDEN                          |
     * | true  | null   | GREY_WITH_REASON  | false    | VISIBLE_ENABLED                 |
     * | true  | null   | GREY_WITH_REASON  | true     | HIDDEN                          |
     * | true  | non    | HIDE_WHEN_BLOCKED | -        | HIDDEN                          |
     * | true  | non    | GREY_WITH_REASON  | false    | VISIBLE_DISABLED_WITH_REASON    |
     * | true  | non    | GREY_WITH_REASON  | true     | HIDDEN                          |
     *
     * The visibility timeout overrides everything when fired (the dirty
     * flag stays true; only the visibility is hidden). This matches EQ's
     * 30 s auto-dismiss behavior, applied to all stages
     * with `visibilityTimeoutMs != null`.
     *
     * @param dirty Stage dirty flag.
     * @param reason Result of [computeBlockedReason]. Null if not blocked.
     * @param displayMode Stage's [DisplayMode]. From [StagePolicy.displayMode].
     * @param visibilityTimedOut True iff the visibility timeout has elapsed
     *   since the last dirty change. The orchestrator's timer manages this
     *   externally and passes the current state in.
     */
    fun computeButtonState(
        dirty: Boolean,
        reason: BlockedReason?,
        displayMode: DisplayMode,
        visibilityTimedOut: Boolean,
    ): ButtonState {
        if (!dirty) return ButtonState.HIDDEN
        if (visibilityTimedOut) return ButtonState.HIDDEN
        return when {
            reason == null -> ButtonState.VISIBLE_ENABLED
            displayMode == DisplayMode.HIDE_WHEN_BLOCKED -> ButtonState.HIDDEN
            displayMode == DisplayMode.GREY_WITH_REASON -> ButtonState.VISIBLE_DISABLED_WITH_REASON
            else -> ButtonState.HIDDEN  // unreachable, defensive
        }
    }
}
