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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [NormalizationSiblingFlip] — Rite of the Unbidden Level, Gate 5; REWRITTEN
 * for Rite of the Legible Gain, Gate A
 * (`memory/proposed/campaign_rite_of_the_legible_gain.md` §A3, §A4, §5, §11).
 *
 * **This is a rewrite, not an extension.** The prior revision of this suite
 * locked in the sink-blind bug as correct behavior: it asserted that turning
 * Loudness Normalization on with no sink selected claims a `DIGITAL` default,
 * and that turning it on while RG already held a sink "takes over the SAME
 * sink — no sink write." Both assertions encoded the defect §A1 describes
 * (the Loudness toggle inheriting whichever sink ReplayGain last held,
 * instead of claiming the sink the tapped SECTION represents). Gate A
 * collapses [NormalizationSiblingFlip.decideLoudnessToggle] to the same
 * 2-parameter shape as [NormalizationSiblingFlip.decideReplayGainToggle]
 * (`requestedSink`, `currentSource`) — the caller (a specific Settings
 * section) now resolves its OWN sink locally and hands it in directly, so
 * this decision core never again infers a sink from prior sibling state.
 *
 * Side-effect-free decision-table coverage for the I-LN-RG-SIBLING-FLIP
 * cross-feature mutual exclusion — no engine, no ViewModel, no Android
 * dependency (mirrors [ScanGovernor]'s own "side-effect-free, exhaustively
 * unit-tested core" discipline).
 */
class NormalizationSiblingFlipTest {

    // =========================================================================
    // ReplayGain toggle (unchanged surface — INV-LG-A2: RG byte-unchanged)
    // =========================================================================

    @Test
    fun `turning RG on with DIGITAL claims REPLAYGAIN as the source unconditionally`() {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = RgSink.DIGITAL,
            currentSource = NormalizationSource.LOUDNESS,
        )
        assertEquals(RgSink.DIGITAL, decision.rgSink)
        assertEquals(NormalizationSource.REPLAYGAIN, decision.normalizationSource)
    }

    @Test
    fun `turning RG on with HARDWARE claims REPLAYGAIN as the source unconditionally`() {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = RgSink.HARDWARE,
            currentSource = NormalizationSource.NONE,
        )
        assertEquals(RgSink.HARDWARE, decision.rgSink)
        assertEquals(NormalizationSource.REPLAYGAIN, decision.normalizationSource)
    }

    @Test
    fun `turning RG off clears the source to NONE when RG was the active source`() {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.REPLAYGAIN,
        )
        assertEquals(RgSink.DISABLED, decision.rgSink)
        assertEquals(NormalizationSource.NONE, decision.normalizationSource)
    }

    @Test
    fun `turning RG off does NOT touch the source when LOUDNESS is the active source — never clobbers the sibling feature`() {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.LOUDNESS,
        )
        assertEquals(RgSink.DISABLED, decision.rgSink)
        assertNull("must not clobber an independently-active LOUDNESS source", decision.normalizationSource)
    }

    @Test
    fun `turning RG off when the source was already NONE makes no redundant source write`() {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.NONE,
        )
        assertEquals(RgSink.DISABLED, decision.rgSink)
        assertNull(decision.normalizationSource)
    }

    // =========================================================================
    // Loudness Normalization toggle — Gate A collapsed 2-param shape
    // =========================================================================

    @Test
    fun `turning LN on with DIGITAL claims LOUDNESS as the source and DIGITAL as the sink unconditionally`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DIGITAL,
            currentSource = NormalizationSource.NONE,
        )
        assertEquals(RgSink.DIGITAL, decision.rgSink)
        assertEquals(NormalizationSource.LOUDNESS, decision.normalizationSource)
    }

    @Test
    fun `turning LN on with HARDWARE claims LOUDNESS as the source and HARDWARE as the sink unconditionally`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.HARDWARE,
            currentSource = NormalizationSource.NONE,
        )
        assertEquals(RgSink.HARDWARE, decision.rgSink)
        assertEquals(NormalizationSource.LOUDNESS, decision.normalizationSource)
    }

    @Test
    fun `turning LN on with DIGITAL while RG is active on HARDWARE claims DIGITAL — does not inherit RG's sink`() {
        // The defect §A1 describes: the old sink-blind decideLoudnessToggle would have
        // left rgSink untouched here (RG already held HARDWARE) and LN would have
        // silently ridden HARDWARE despite the listener tapping the DIGITAL section's
        // toggle. The collapsed, sink-aware form must claim the REQUESTED sink, full stop.
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DIGITAL,
            currentSource = NormalizationSource.REPLAYGAIN,
        )
        assertEquals("must claim the section's OWN requested sink, not inherit RG's HARDWARE", RgSink.DIGITAL, decision.rgSink)
        assertEquals(NormalizationSource.LOUDNESS, decision.normalizationSource)
    }

    @Test
    fun `turning LN on with HARDWARE while RG is active on DIGITAL claims HARDWARE — does not inherit RG's sink`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.HARDWARE,
            currentSource = NormalizationSource.REPLAYGAIN,
        )
        assertEquals("must claim the section's OWN requested sink, not inherit RG's DIGITAL", RgSink.HARDWARE, decision.rgSink)
        assertEquals(NormalizationSource.LOUDNESS, decision.normalizationSource)
    }

    @Test
    fun `turning LN off clears the source to NONE when LOUDNESS was the active source`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.LOUDNESS,
        )
        assertNull("INV-LG-A6: rgSink is never written by the LN off-branch", decision.rgSink)
        assertEquals(NormalizationSource.NONE, decision.normalizationSource)
    }

    @Test
    fun `turning LN off does NOT touch the source when REPLAYGAIN is the active source — never clobbers the sibling feature`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.REPLAYGAIN,
        )
        assertNull(decision.rgSink)
        assertNull("must not clobber an independently-active REPLAYGAIN source", decision.normalizationSource)
    }

    @Test
    fun `turning LN off when the source was already NONE makes no redundant source write`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.NONE,
        )
        assertNull(decision.rgSink)
        assertNull(decision.normalizationSource)
    }

    // =========================================================================
    // INV-LG-A6 — the critical off-branch divergence from decideReplayGainToggle.
    // RG-off WRITES rgSink=DISABLED (RG owns the sink); LN-off MUST NEVER write
    // rgSink=DISABLED (LN never owns the sink) — it must return rgSink=null.
    // =========================================================================

    @Test
    fun `INV-LG-A6 — LN off-branch returns rgSink=null, NEVER DISABLED, even while REPLAYGAIN is the active source`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.REPLAYGAIN,
        )
        // A Fabricator copy-pasting decideReplayGainToggle's off-branch line here would
        // return rgSink = RgSink.DISABLED, clobbering RG's independently-active sink the
        // instant a listener taps LN off elsewhere. This is the live sibling-clobber bug
        // INV-LG-A6 exists to prevent.
        assertNull(
            "decideLoudnessToggle's off-branch must NEVER write rgSink=DISABLED — LN does not own the sink selector (INV-LG-A3/INV-LG-A6)",
            decision.rgSink,
        )
        assertNull("REPLAYGAIN owns the source here — LN-off must not clobber it", decision.normalizationSource)
    }

    @Test
    fun `INV-LG-A6 — LN off-branch returns rgSink=null while NONE is the active source too`() {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(
            requestedSink = RgSink.DISABLED,
            currentSource = NormalizationSource.NONE,
        )
        assertNull(decision.rgSink)
        assertNull(decision.normalizationSource)
    }

    // =========================================================================
    // Four-way exclusion matrix — from each of the 5 prior (source, sink) states,
    // tap each of the four toggles (RG-digital, RG-hardware, LN-digital,
    // LN-hardware) and the off variant of whichever feature is active; assert
    // exactly one (source × sink) pair is active afterward (INV-LG-A1).
    // =========================================================================

    private data class State(val source: NormalizationSource, val sink: RgSink)

    private val priorStates = listOf(
        State(NormalizationSource.NONE, RgSink.DISABLED),
        State(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL),
        State(NormalizationSource.REPLAYGAIN, RgSink.HARDWARE),
        State(NormalizationSource.LOUDNESS, RgSink.DIGITAL),
        State(NormalizationSource.LOUDNESS, RgSink.HARDWARE),
    )

    private fun applyRg(prior: State, requestedSink: RgSink): State {
        val decision = NormalizationSiblingFlip.decideReplayGainToggle(requestedSink, prior.source)
        return State(
            source = decision.normalizationSource ?: prior.source,
            sink = decision.rgSink ?: prior.sink,
        )
    }

    private fun applyLn(prior: State, requestedSink: RgSink): State {
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(requestedSink, prior.source)
        return State(
            source = decision.normalizationSource ?: prior.source,
            sink = decision.rgSink ?: prior.sink,
        )
    }

    /** Exactly one of {RG-digital, RG-hardware, LN-digital, LN-hardware} active,
     *  OR the fully-off state (NONE / DISABLED) — never a source active on a
     *  sink that source does not own, never both features simultaneously
     *  (structurally unreachable since [NormalizationSource] is single-valued,
     *  but asserted explicitly per INV-LG-A1). */
    private fun assertFourWayExclusion(state: State) {
        when (state.source) {
            NormalizationSource.NONE -> {
                // No assertion on sink value here — off-branches may leave a sibling
                // feature's sink untouched (never clobbering an inactive-but-not-yet-
                // cleared selector is out of scope for a NONE-source state reached
                // via this matrix, since every entry path clears its own sink on off).
            }
            NormalizationSource.REPLAYGAIN, NormalizationSource.LOUDNESS -> {
                assertEquals(
                    "a non-NONE source must ride an actual sink, never DISABLED",
                    true,
                    state.sink == RgSink.DIGITAL || state.sink == RgSink.HARDWARE,
                )
            }
        }
    }

    @Test
    fun `four-way exclusion matrix — every toggle tap from every prior state lands on exactly one active pair`() {
        for (prior in priorStates) {
            // ON-taps are reachable from every prior state (any section's toggle can be
            // tapped ON regardless of what the sibling feature was doing).
            // RG-digital tap.
            assertFourWayExclusion(applyRg(prior, RgSink.DIGITAL))
            // RG-hardware tap.
            assertFourWayExclusion(applyRg(prior, RgSink.HARDWARE))
            // LN-digital tap.
            assertFourWayExclusion(applyLn(prior, RgSink.DIGITAL))
            // LN-hardware tap.
            assertFourWayExclusion(applyLn(prior, RgSink.HARDWARE))

            // OFF-taps are only UI-reachable from the state where that exact toggle is
            // DISPLAYED active — a Compose Switch's onCheckedChange only ever fires the
            // new (opposite) value on tap, so a toggle displayed OFF can only be tapped
            // to ON, never "tapped off" a second time. Exercising an off-tap from a prior
            // state where the OTHER feature owns the sink is not a real user gesture (see
            // `INV-LG-A6 …clobber…` tests above for the off-branch's decision-core
            // behavior on its own terms, independent of UI reachability).
            if (prior.source == NormalizationSource.REPLAYGAIN) {
                assertFourWayExclusion(applyRg(prior, RgSink.DISABLED))
            }
            if (prior.source == NormalizationSource.LOUDNESS) {
                assertFourWayExclusion(applyLn(prior, RgSink.DISABLED))
            }
        }
    }

    @Test
    fun `RG-digital tap from LOUDNESS-hardware reclaims REPLAYGAIN on DIGITAL — does not inherit LOUDNESS's HARDWARE sink`() {
        val prior = State(NormalizationSource.LOUDNESS, RgSink.HARDWARE)
        val result = applyRg(prior, RgSink.DIGITAL)
        assertEquals(NormalizationSource.REPLAYGAIN, result.source)
        assertEquals(RgSink.DIGITAL, result.sink)
    }

    @Test
    fun `LN-hardware tap from REPLAYGAIN-digital reclaims LOUDNESS on HARDWARE — does not inherit RG's DIGITAL sink`() {
        val prior = State(NormalizationSource.REPLAYGAIN, RgSink.DIGITAL)
        val result = applyLn(prior, RgSink.HARDWARE)
        assertEquals(NormalizationSource.LOUDNESS, result.source)
        assertEquals(RgSink.HARDWARE, result.sink)
    }

    @Test
    fun `LN-off from LOUDNESS-digital clears the source to NONE and leaves rgSink untouched (null write)`() {
        val prior = State(NormalizationSource.LOUDNESS, RgSink.DIGITAL)
        val decision = NormalizationSiblingFlip.decideLoudnessToggle(RgSink.DISABLED, prior.source)
        assertNull(decision.rgSink)
        assertEquals(NormalizationSource.NONE, decision.normalizationSource)
    }

    @Test
    fun `LN-off leaves a dangling (NONE, DIGITAL) sink state benign — source NONE means no card or predicate lights`() {
        // decision.rgSink is null (never written), so the caller's prior rgSink value
        // (DIGITAL, left over from before this LN-off gesture) is unchanged by
        // construction. The resulting composed State is (NONE, DIGITAL) — source ==
        // NONE means every hvcLnEnabled/dvcLnEnabled/hvcRgEnabled/dvcRgEnabled
        // predicate (all of which require normalizationSource == LOUDNESS/REPLAYGAIN)
        // reads false; the dangling sink value is inert, never surfaced to any toggle
        // display or the pipeline card (Errant P2 fold, §12).
        val prior = State(NormalizationSource.LOUDNESS, RgSink.DIGITAL)
        val result = applyLn(prior, RgSink.DISABLED)
        assertEquals(NormalizationSource.NONE, result.source)
        assertEquals(
            "the dangling sink is inert — no predicate anywhere lights while source == NONE",
            RgSink.DIGITAL,
            result.sink,
        )
        assertFourWayExclusion(result)
    }

    // =========================================================================
    // Round-trip: activating one, then the other, then back — both directions
    // of the sibling flip compose correctly across a sequence of gestures, now
    // exercising the sink-aware (non-inheriting) contract at every step.
    // =========================================================================

    @Test
    fun `round trip — RG on HARDWARE, then LN on DIGITAL (independent sink, takes over source), then RG on HARDWARE again (reclaims) — INV-LG-A1 holds at every step`() {
        var state = State(NormalizationSource.NONE, RgSink.DISABLED)

        // 1. RG on (HARDWARE).
        state = applyRg(state, RgSink.HARDWARE)
        assertEquals(RgSink.HARDWARE, state.sink)
        assertEquals(NormalizationSource.REPLAYGAIN, state.source)

        // 2. LN on DIGITAL — claims its OWN sink, does not inherit RG's HARDWARE.
        state = applyLn(state, RgSink.DIGITAL)
        assertEquals("LN must claim DIGITAL, not inherit RG's HARDWARE", RgSink.DIGITAL, state.sink)
        assertEquals(NormalizationSource.LOUDNESS, state.source)

        // 3. RG on HARDWARE again — reclaims the source, restores HARDWARE.
        state = applyRg(state, RgSink.HARDWARE)
        assertEquals(RgSink.HARDWARE, state.sink)
        assertEquals(NormalizationSource.REPLAYGAIN, state.source)
    }
}
