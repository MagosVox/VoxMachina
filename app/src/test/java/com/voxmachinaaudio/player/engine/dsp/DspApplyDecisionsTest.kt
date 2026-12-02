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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Tests for [DspApplyDecisions] — the pure decision layer of the DSP
 * Apply Now orchestrator.
 *
 * Pure JUnit, hand-crafted POJO inputs, no Android, no engine, no
 * coroutines. Mirrors the [com.voxmachinaaudio.player.audio.diagnostics.DistressCanary]
 * pattern that the codebase uses for engine math.
 *
 * **What this contract locks** (the doctrine the orchestrator embeds):
 *
 * - Per-stage `enforcedReasons` set determines which blocked reasons are
 *   even checked. EQ's minimal set (`NO_ACTIVE_SESSION`,
 *   `NON_RESERVOIR_TRANSPORT`) ignores BIT_PERFECT and DSD_TRANSPORT at
 *   the orchestrator level. These conditions are enforced upstream by the
 *   EQ UI layer: the EqScreen `showApply` predicate uses `!isBitPerfect`
 *   (Gate II.7), the Alteration Forbidden dialog prevents `markDirty` from
 *   being called under BP, and band controls under BP are passed
 *   `enabled=false` to Compose so `onValueChange` cannot fire. The
 *   orchestrator does not enforce these reasons for EQ because the upstream
 *   UI prevents `markDirty` from being called in the first place.
 *   Resampler's full set checks all five.
 * - Precedence is the natural [BlockedReason] enum ordering: NO_ACTIVE_SESSION
 *   → STAGE_NOT_IN_CHAIN → BIT_PERFECT_MODE → DSD_TRANSPORT →
 *   NON_RESERVOIR_TRANSPORT.
 * - Display mode (HIDE_WHEN_BLOCKED vs GREY_WITH_REASON) controls the
 *   rendered button state, NOT the blocked-reason calculation itself.
 * - Visibility timeout overrides everything: when fired, the button is
 *   hidden regardless of blocked-reason, dirty, or display mode.
 * - Clean (non-dirty) stages always produce HIDDEN button state and null
 *   blocked reason. Short-circuit at the top.
 *
 * Sacred Imprint precursor rider — Day 2 (2026-04-07).
 */
class DspApplyDecisionsTest {

    private val eqPolicy = DefaultStagePolicies[DspApplyStage.EQ]!!
    private val resamplerPolicy = DefaultStagePolicies[DspApplyStage.RESAMPLER]!!

    /** Helper: build a session-conditions snapshot with sensible defaults. */
    private fun session(
        sessionActive: Boolean = true,
        isReservoirStrategy: Boolean = true,
        isBitPerfect: Boolean = false,
        isDsdTransport: Boolean = false,
    ) = DspApplySessionConditions(
        sessionActive = sessionActive,
        isReservoirStrategy = isReservoirStrategy,
        isBitPerfect = isBitPerfect,
        isDsdTransport = isDsdTransport,
    )

    // ---- Short-circuit on clean stages ----

    @Test
    fun `clean stage returns null reason regardless of session state`() {
        // Even in a fully-broken session, a clean stage produces null.
        val brokenSession = session(
            sessionActive = false,
            isReservoirStrategy = false,
            isBitPerfect = true,
            isDsdTransport = true,
        )
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = false,
                inChain = false,
                session = brokenSession,
            ),
        )
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = false,
                inChain = false,
                session = brokenSession,
            ),
        )
    }

    @Test
    fun `clean stage button state is HIDDEN regardless of timeout`() {
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = false,
                reason = null,
                displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
                visibilityTimedOut = false,
            ),
        )
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = false,
                reason = null,
                displayMode = DisplayMode.GREY_WITH_REASON,
                visibilityTimedOut = false,
            ),
        )
    }

    // ---- EQ stage: minimal enforced reasons ----

    @Test
    fun `EQ in healthy reservoir session returns null reason`() {
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = true,
                session = session(),
            ),
        )
    }

    @Test
    fun `EQ blocks on NO_ACTIVE_SESSION`() {
        assertEquals(
            BlockedReason.NO_ACTIVE_SESSION,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = true,
                session = session(sessionActive = false),
            ),
        )
    }

    @Test
    fun `EQ blocks on NON_RESERVOIR_TRANSPORT`() {
        assertEquals(
            BlockedReason.NON_RESERVOIR_TRANSPORT,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = true,
                session = session(isReservoirStrategy = false),
            ),
        )
    }

    @Test
    fun `EQ does NOT enforce BIT_PERFECT_MODE because EqScreen visibility predicate handles it`() {
        // Even with BIT_PERFECT true, EQ's reason set ignores it at the
        // orchestrator level. The EqScreen showApply predicate uses
        // !isBitPerfect (Gate II.7), and the Alteration Forbidden dialog
        // prevents markDirty from being called under BP — the orchestrator
        // never needs to enforce the reason because the UI layer prevents the
        // dirty flag from transitioning to true under BP in the first place.
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = true,
                session = session(isBitPerfect = true),
            ),
        )
    }

    @Test
    fun `EQ does NOT enforce DSD_TRANSPORT because EqScreen UI layer handles it upstream`() {
        // Same upstream-UI doctrine as BIT_PERFECT: the EqScreen does not
        // present an Apply Now affordance in DSD sessions — the route decision
        // is structural and the EQ UI suppresses the apply path when DSD is
        // active, so markDirty is not called in reachable DSD scenarios.
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = true,
                session = session(isDsdTransport = true),
            ),
        )
    }

    @Test
    fun `EQ does NOT enforce STAGE_NOT_IN_CHAIN`() {
        // EQ's set is minimal — STAGE_NOT_IN_CHAIN is not in it. EqScreen
        // hides the button via the `!isBitPerfect && eqDirty &&
        // isSessionActive && isReservoirStrategy` predicate per Gate II.7 —
        // the local `enabled` state is no longer consulted at this site.
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = eqPolicy,
                dirty = true,
                inChain = false,  // EQ is not in chain (e.g., user toggled off)
                session = session(),
            ),
        )
    }

    // ---- Resampler stage: full enforced reasons ----

    @Test
    fun `Resampler in healthy resampling session returns null reason`() {
        assertNull(
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(),
            ),
        )
    }

    @Test
    fun `Resampler enforces all five reasons in precedence order`() {
        // Set all five conditions simultaneously. The most-fundamental reason
        // (NO_ACTIVE_SESSION) should win the precedence cascade.
        assertEquals(
            BlockedReason.NO_ACTIVE_SESSION,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = false,
                session = session(
                    sessionActive = false,
                    isReservoirStrategy = false,
                    isBitPerfect = true,
                    isDsdTransport = true,
                ),
            ),
        )
    }

    @Test
    fun `Resampler precedence STAGE_NOT_IN_CHAIN beats BIT_PERFECT`() {
        // With session active but stage not in chain AND BP active, the
        // STAGE_NOT_IN_CHAIN reason wins because it comes first in enum order.
        assertEquals(
            BlockedReason.STAGE_NOT_IN_CHAIN,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = false,
                session = session(isBitPerfect = true),
            ),
        )
    }

    @Test
    fun `Resampler precedence BIT_PERFECT beats DSD_TRANSPORT`() {
        // The most realistic multi-condition case: BP + DSD source. BP wins.
        assertEquals(
            BlockedReason.BIT_PERFECT_MODE,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(isBitPerfect = true, isDsdTransport = true),
            ),
        )
    }

    @Test
    fun `Resampler precedence DSD_TRANSPORT beats NON_RESERVOIR_TRANSPORT`() {
        assertEquals(
            BlockedReason.DSD_TRANSPORT,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(isDsdTransport = true, isReservoirStrategy = false),
            ),
        )
    }

    @Test
    fun `Resampler blocks on STAGE_NOT_IN_CHAIN when source matches DAC`() {
        assertEquals(
            BlockedReason.STAGE_NOT_IN_CHAIN,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = false,
                session = session(),
            ),
        )
    }

    @Test
    fun `Resampler blocks on BIT_PERFECT_MODE alone`() {
        assertEquals(
            BlockedReason.BIT_PERFECT_MODE,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(isBitPerfect = true),
            ),
        )
    }

    @Test
    fun `Resampler blocks on DSD_TRANSPORT alone`() {
        assertEquals(
            BlockedReason.DSD_TRANSPORT,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(isDsdTransport = true),
            ),
        )
    }

    @Test
    fun `Resampler blocks on NON_RESERVOIR_TRANSPORT alone`() {
        assertEquals(
            BlockedReason.NON_RESERVOIR_TRANSPORT,
            DspApplyDecisions.computeBlockedReason(
                stagePolicy = resamplerPolicy,
                dirty = true,
                inChain = true,
                session = session(isReservoirStrategy = false),
            ),
        )
    }

    // ---- Button state truth table ----

    @Test
    fun `button HIDE_WHEN_BLOCKED reason null shows VISIBLE_ENABLED`() {
        assertEquals(
            DspApplyDecisions.ButtonState.VISIBLE_ENABLED,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = null,
                displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
                visibilityTimedOut = false,
            ),
        )
    }

    @Test
    fun `button HIDE_WHEN_BLOCKED reason non-null shows HIDDEN`() {
        // EQ's pattern: when blocked, vanish entirely.
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = BlockedReason.NO_ACTIVE_SESSION,
                displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
                visibilityTimedOut = false,
            ),
        )
    }

    @Test
    fun `button GREY_WITH_REASON reason null shows VISIBLE_ENABLED`() {
        assertEquals(
            DspApplyDecisions.ButtonState.VISIBLE_ENABLED,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = null,
                displayMode = DisplayMode.GREY_WITH_REASON,
                visibilityTimedOut = false,
            ),
        )
    }

    @Test
    fun `button GREY_WITH_REASON reason non-null shows VISIBLE_DISABLED_WITH_REASON`() {
        // Resampler's pattern: when blocked, render the grey button with the reason.
        assertEquals(
            DspApplyDecisions.ButtonState.VISIBLE_DISABLED_WITH_REASON,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = BlockedReason.BIT_PERFECT_MODE,
                displayMode = DisplayMode.GREY_WITH_REASON,
                visibilityTimedOut = false,
            ),
        )
    }

    // ---- Visibility timeout override ----

    @Test
    fun `timeout fired hides button regardless of blocked reason`() {
        // EQ pattern (HIDE), no blocked reason, timeout fired → HIDDEN
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = null,
                displayMode = DisplayMode.HIDE_WHEN_BLOCKED,
                visibilityTimedOut = true,
            ),
        )
    }

    @Test
    fun `timeout fired hides Resampler grey button too`() {
        // Resampler pattern (GREY), with reason, timeout fired → HIDDEN
        // (the timer applies equally to both display modes — Regent ruling 2)
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = BlockedReason.BIT_PERFECT_MODE,
                displayMode = DisplayMode.GREY_WITH_REASON,
                visibilityTimedOut = true,
            ),
        )
    }

    @Test
    fun `timeout fired hides Resampler enabled button`() {
        // Even when actionable, if the user ignored the affordance for 30s,
        // it auto-hides. Stale-affordance protection (Regent ruling 2 + Note 2).
        assertEquals(
            DspApplyDecisions.ButtonState.HIDDEN,
            DspApplyDecisions.computeButtonState(
                dirty = true,
                reason = null,
                displayMode = DisplayMode.GREY_WITH_REASON,
                visibilityTimedOut = true,
            ),
        )
    }

    // ---- Default stage policies sanity checks ----

    @Test
    fun `EQ default policy uses 100ms rewind`() {
        assertEquals(100L, eqPolicy.rewindMs)
    }

    @Test
    fun `Resampler default policy uses 500ms rewind`() {
        assertEquals(500L, resamplerPolicy.rewindMs)
    }

    @Test
    fun `EQ default policy uses HIDE_WHEN_BLOCKED display mode`() {
        assertEquals(DisplayMode.HIDE_WHEN_BLOCKED, eqPolicy.displayMode)
    }

    @Test
    fun `Resampler default policy uses GREY_WITH_REASON display mode`() {
        assertEquals(DisplayMode.GREY_WITH_REASON, resamplerPolicy.displayMode)
    }

    @Test
    fun `both default policies have 30 second visibility timeout`() {
        assertEquals(30_000L, eqPolicy.visibilityTimeoutMs)
        assertEquals(30_000L, resamplerPolicy.visibilityTimeoutMs)
    }

    @Test
    fun `EQ enforced reasons set is minimal`() {
        assertEquals(
            setOf(BlockedReason.NO_ACTIVE_SESSION, BlockedReason.NON_RESERVOIR_TRANSPORT),
            eqPolicy.enforcedReasons,
        )
    }

    @Test
    fun `Resampler enforced reasons set is the full inventory`() {
        assertEquals(
            setOf(
                BlockedReason.NO_ACTIVE_SESSION,
                BlockedReason.STAGE_NOT_IN_CHAIN,
                BlockedReason.BIT_PERFECT_MODE,
                BlockedReason.DSD_TRANSPORT,
                BlockedReason.NON_RESERVOIR_TRANSPORT,
            ),
            resamplerPolicy.enforcedReasons,
        )
    }

    // ---- Reason display text ----

    @Test
    fun `display text matches the live consumer strings`() {
        // Regression contract: these strings appear in the live Resampler UI
        // today (DspApplyStage.kt:120-170). The orchestrator must reproduce
        // them verbatim during the migration.
        assertEquals("No active session", BlockedReason.NO_ACTIVE_SESSION.displayText)
        assertEquals("Not active in current session", BlockedReason.STAGE_NOT_IN_CHAIN.displayText)
        assertEquals("Bit Perfect mode", BlockedReason.BIT_PERFECT_MODE.displayText)
        assertEquals("DSD transport", BlockedReason.DSD_TRANSPORT.displayText)
        assertEquals("Non-reservoir transport", BlockedReason.NON_RESERVOIR_TRANSPORT.displayText)
    }
}
