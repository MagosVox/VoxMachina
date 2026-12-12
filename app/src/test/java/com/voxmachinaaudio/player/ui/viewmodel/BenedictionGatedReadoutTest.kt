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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedDisplay
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import com.voxmachinaaudio.player.data.loudness.TemperedTier
import com.voxmachinaaudio.player.engine.gain.NormalizationSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Gated Print, I4: the gate is its own readout input, tested ahead of "BassPrint is off". The two lines are pinned as LITERALS (the
 * Regent's rulings, 2026-11-15), never through the constants, so a drifting constant fails here.
 *
 * Built API: `BenedictionReadoutInputs(gate = BenedictionGate)`, `BenedictionGate { OPEN, NOT_LOUDNESS, PENITENT }`, `benedictionGateOf(source, penitent)`,
 * `BENEDICTION_GATED_LINE`, `BENEDICTION_GATED_PENITENT_LINE`.
 */
class BenedictionGatedReadoutTest {

    private val gatedLine = "BassPrint requires Loudness Normalization to be enabled, and reaches each track once it has been measured."
    private val penitentLine = "BassPrint is withheld under the Penitent fidelity policy."

    private fun lifted() = TemperedResolution.Tempered(
        liftDb = 3.2, shelfGain = 0.45, boundLinear = 1.1, headroomLinear = 0.9, netLevelDb = -0.6, reachesTarget = true,
        tiers = setOf(TemperedTier.LIFT, TemperedTier.SYNTHESIS, TemperedTier.SHAPING),
    )

    private fun inputs(
        gate: BenedictionGate,
        enabled: Boolean = true,
        display: TemperedDisplay? = TemperedDisplay(lifted(), 7),
        policyRefuses: Boolean = false,
        heretical: Boolean = false,
        demotes: Boolean = false,
        liveNotch: Int = 0,
        stale: Boolean = false,
    ) = BenedictionReadoutInputs(
        enabled = enabled, display = display, liveNotch = liveNotch, sourceIsDsd = false, policyRefuses = policyRefuses,
        heretical = heretical, demotesAtRememberedNotch = demotes, heardTrackHasStaleRow = stale, gate = gate,
    )

    private fun line(i: BenedictionReadoutInputs) = deriveBenedictionReadout(i).heardLine

    /** Every line a gated BassPrint must never read as: off, the policy lockout, the no-track line, every untouched-track line. */
    private val others: List<String> by lazy {
        val open = BenedictionGate.OPEN
        IdentityReason.entries.map { line(inputs(open, display = TemperedDisplay(TemperedResolution.Identity(it), 7))) } +
            listOf(
                line(inputs(open, display = null, enabled = true)), line(inputs(open, display = null, enabled = false)),
                line(inputs(open, policyRefuses = true, display = null)), line(inputs(open, heretical = true, liveNotch = 0)),
                "BassPrint is off, and leaves this track unaltered.",
                "Withheld under the present fidelity policy, which permits no alteration of the signal.",
                "BassPrint takes effect when a track begins to play.",
            )
    }

    /**
     * TA1 (what tested): over every state a gate can be in, each readout line: gate NOT_LOUDNESS reads exactly the gated line and PENITENT exactly the
     *   Penitent line, whatever the display (lifted, absent, every identity reason), the toggle, the live notch (0 or 7) and the lane (USB or heretical);
     *   neither line equals, nor contains, "BassPrint is off", the policy lockout, "takes effect when a track begins", or any untouched-track line; neither
     *   contains a digit (no notch is quoted); the gated line and the Penitent line differ; the DSD-conversion clause is never appended to either, even
     *   with `demotesAtRememberedNotch`; and `applying` is false for both.
     * TA2 (user-observable): a listener whose BassPrint is withheld is told why (or told the path withholds it), and is never told it is "off" or that it
     *   will convert their DSD, since nothing is being done to their music.
     * TA3 (semantics): campaign I4; section 4 ("the readout would call a gated BassPrint 'off'"); lock L1 (native DSD is not demoted for it).
     */
    @Test
    fun `a closed gate has its own two lines and never reads as off`() {
        val displays = listOf<TemperedDisplay?>(null, TemperedDisplay(lifted(), 7)) +
            IdentityReason.entries.map { TemperedDisplay(TemperedResolution.Identity(it), 7) }
        for ((gate, expected) in listOf(BenedictionGate.NOT_LOUDNESS to gatedLine, BenedictionGate.PENITENT to penitentLine)) {
            for (d in displays) for (enabled in listOf(false, true)) for (live in listOf(0, 7)) for (heretical in listOf(false, true)) for (demotes in listOf(false, true)) {
                val r = deriveBenedictionReadout(inputs(gate, enabled = enabled, display = d, liveNotch = live, heretical = heretical, demotes = demotes))
                val label = "$gate display=$d enabled=$enabled live=$live heretical=$heretical demotes=$demotes"
                assertEquals(label, expected, r.heardLine)
                assertFalse(label, r.applying)
            }
            assertFalse("no digit in: $expected", expected.any { it.isDigit() })
            for (o in others) {
                assertNotEquals(expected, o)
                assertFalse("\"$expected\" contains \"$o\"", expected.contains(o))
            }
            assertFalse(expected.contains("is off", ignoreCase = true))
            assertFalse(expected.contains("untouched", ignoreCase = true))
        }
        assertNotEquals(gatedLine, penitentLine)
    }

    /**
     * TA1 (what tested): the gate state is derived from the source and the path by the one predicate: LOUDNESS off Penitent is OPEN; any other source off
     *   Penitent is NOT_LOUDNESS; Penitent is PENITENT whatever the stored source says (LOUDNESS on Penitent too).
     * TA2 (user-observable): on Penitent, where ReplayGain is forced, the listener reads the path's line, not an invitation to switch a setting that
     *   cannot help.
     * TA3 (semantics): lock L1, L3 (Penitent has a line of its own, and no link); I3.
     */
    @Test
    fun `the gate state is the predicate's, with Penitent named apart`() {
        for (source in NormalizationSource.entries) {
            val expectedOff = if (source == NormalizationSource.LOUDNESS) BenedictionGate.OPEN else BenedictionGate.NOT_LOUDNESS
            assertEquals(source.name, expectedOff, benedictionGateOf(source, penitent = false))
            assertEquals("$source on Penitent", BenedictionGate.PENITENT, benedictionGateOf(source, penitent = true))
        }
    }

    /**
     * TA1 (what tested): the open gate changes nothing: with gate OPEN the pre-gate sentences read byte for byte as ruled before the rite: "off", "no
     *   track", the policy lockout, the heretical lane's off line, the lifted line, and the DSD clause (the full table of every other line is
     *   `BenedictionReadoutTest`, unchanged and still green with the gate defaulting to OPEN).
     * TA2 (user-observable): a listener whose gate is open reads every sentence they read before the rite.
     * TA3 (semantics): I4 ("with the gate open every pre-existing line is byte-for-byte what it was"); campaign section 9 (the stage's law untouched).
     */
    @Test
    fun `with the gate open every pre-existing line is what it was`() {
        assertEquals("BassPrint is off, and leaves this track unaltered.", line(inputs(BenedictionGate.OPEN, enabled = false, display = null)))
        assertEquals("BassPrint takes effect when a track begins to play.", line(inputs(BenedictionGate.OPEN, enabled = true, display = null)))
        assertEquals(
            "Withheld under the present fidelity policy, which permits no alteration of the signal.",
            line(inputs(BenedictionGate.OPEN, policyRefuses = true, display = null)),
        )
        assertEquals("BassPrint is off, and leaves this track unaltered.", line(inputs(BenedictionGate.OPEN, heretical = true, liveNotch = 0)))
        assertTrue(line(inputs(BenedictionGate.OPEN, demotes = true, liveNotch = 7)).endsWith("Engaging BassPrint converts native DSD to PCM."))
        assertEquals("Low bass raised +3.2 dB, loudness \u22120.6 dB.", line(inputs(BenedictionGate.OPEN, liveNotch = 7)))
    }

    /**
     * TA1 (what tested): a BIT_PERFECT policy (policyRefuses) AND a closed gate: the readout reads exactly ONE of the two withheld lines, never "off", the
     *   no-track line or a lifted line, whichever the gate state; and no track playing AND gated, and toggle off AND gated, read the gate's line (the
     *   gate is tested ahead of "off" and of "no track"). WHICH withheld line wins under BIT_PERFECT is deliberately not pinned here (see the report): the
     *   campaign's section 4 ("tested first"), section 5 ("ahead of `liveNotch == 0`") and the registry's lock-base clause (which "does not reach this
     *   gate") do not name the winner. The built code lets the policy's own line stand first; this test accepts either.
     * TA2 (user-observable): under the Bit Perfect creed with BassPrint also gated, the listener reads one truthful withheld line, not a contradiction.
     * TA3 (semantics): I4; lock L1; `registry.V` lock base (a fidelity-policy lockout is not replaced by the gate).
     */
    @Test
    fun `under a refusing policy and a closed gate one withheld line reads, and no track or off still reads the gate`() {
        val policyLine = "Withheld under the present fidelity policy, which permits no alteration of the signal."
        for (gate in listOf(BenedictionGate.NOT_LOUDNESS, BenedictionGate.PENITENT)) {
            val both = line(inputs(gate, policyRefuses = true, display = null))
            val gateLine = if (gate == BenedictionGate.PENITENT) penitentLine else gatedLine
            assertTrue("$gate: $both", both == policyLine || both == gateLine)
            assertFalse(both.contains("is off"))
            assertEquals(gateLine, line(inputs(gate, display = null, enabled = true)))
            assertEquals(gateLine, line(inputs(gate, display = null, enabled = false)))
            assertEquals(gateLine, line(inputs(gate, enabled = false, display = TemperedDisplay(lifted(), 7))))
        }
    }

    /**
     * TA1 (what tested): the gate is OPEN with Loudness Normalization in force and NO track measured (the predicate takes no measurement); the track
     *   then reads its existing "not yet measured" line (with and without the re-measure-pending and now-measured variants), never the gated line;
     *   and an unmeasured track under a CLOSED gate reads the gated line.
     * TA2 (user-observable): a listener who has just turned Loudness Normalization on, with nothing measured, is told the track has not yet been
     *   measured, not that BassPrint is withheld; the gated line's measurement clause is description, not a condition.
     * TA3 (semantics): the Regent's copy ruling 2026-11-15 ("the measurement clause is description, not a condition"); lock L1 (gate = source in force).
     */
    @Test
    fun `an unmeasured track with the gate open reads its own line, not the gated one`() {
        assertEquals(BenedictionGate.OPEN, benedictionGateOf(NormalizationSource.LOUDNESS, penitent = false))
        val unmeasured = TemperedDisplay(TemperedResolution.Identity(IdentityReason.NOT_MEASURED), 7)
        val open = line(inputs(BenedictionGate.OPEN, display = unmeasured, liveNotch = 7))
        assertEquals("This track has not yet been measured; BassPrint leaves it unaltered.", open)
        assertNotEquals(gatedLine, open)
        assertEquals(
            "This track's measurement is out of date and awaits renewal; BassPrint leaves it unaltered.",
            line(inputs(BenedictionGate.OPEN, display = unmeasured, liveNotch = 7, stale = true)),
        )
        assertEquals(gatedLine, line(inputs(BenedictionGate.NOT_LOUDNESS, display = unmeasured, liveNotch = 0)))
    }
}
