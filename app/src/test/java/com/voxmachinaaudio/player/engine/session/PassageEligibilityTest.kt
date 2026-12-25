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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.PassageSourceKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Passage's pure eligibility function (Rite of the Woven Passage, G1a; CII-0). Plain JVM; the fact
 * suppliers are the only inputs, so no declared fake is needed beyond lambdas.
 */
class PassageEligibilityTest {

    private val rate = 352_800
    private val entryId = 42L

    /** Test-side bundle: the two slider values plus the session facts. */
    private class Case(val l: Int, val s: Int, val facts: PassageSessionFacts)

    private fun session(
        l: Int = 6,
        s: Int = 0,
        float: Boolean = true,
        reservoir: Boolean = true,
        outRate: Int = rate,
        kind: PassageSourceKind = PassageSourceKind.PCM,
        srcRate: Int = 352_800,
        dA: Long? = 10_000_000L,
    ) = Case(l, s, PassageSessionFacts(float, reservoir, outRate, kind, srcRate, dA))

    private fun next(dB: Long? = 9_000_000L, id: Long? = entryId) = PassageNextFacts(id, dB, null, null)

    private fun eval(
        policy: FidelityPolicy?,
        s: Case = session(),
        n: PassageNextFacts? = next(),
    ) = PassageEligibility.evaluate(policy, { s.l }, { s.s }, { s.facts }, { n })

    private val nonWide = listOf(
        FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD,
        FidelityPolicy.HERETICAL, FidelityPolicy.PENITENT, null,
    )

    /**
     * TA1 (what tested): Calls PassageEligibility.evaluate with every non-Wide classification (SM, BP,
     *   MODULATED_DSD, HERETICAL, PENITENT, null) crossed with L in {0,1,6,12} and S in {0,1,3}, all
     *   other facts fully eligible; asserts the result is the canonical PassageConfig.NONE (same
     *   instance), both flags false.
     *
     * TA2 (user-observable): A listener on Bit-Perfect or Source-Matching (or a session with no
     *   classification) hears exactly today's gapless playback whatever the crossfade sliders say; no
     *   crossfade ever alters bits they chose to keep exact.
     *
     * TA3 (semantics): Preserves CII-0 "Wide only, zero regression" and the charter's fidelity-truth:
     *   null policyClassifiedUnder is ineligible; BP/SM never see the Passage.
     */
    @Test
    fun `non-Wide and null classifications give NONE for every L and S`() {
        for (p in nonWide) for (l in listOf(0, 1, 6, 12)) for (sk in listOf(0, 1, 3)) {
            val c = eval(p, session(l = l, s = sk))
            assertSame("policy=$p L=$l S=$sk", PassageConfig.NONE, c)
            assertFalse(c.naturalEligible)
            assertFalse(c.skipEligible)
        }
    }

    /**
     * TA1 (what tested): Calls evaluate with SOURCE_MATCHING, the policy a live SM session carries as its
     *   own classification while a scan-time or live selection would read Wide; the function has no other
     *   policy source, so the session's classification is the only policy input. Asserts NONE. The same
     *   facts under WIDE as the session's classification give an eligible config (control).
     *
     * TA2 (user-observable): Flipping the preference to Wide mid-track does not retroactively crossfade a
     *   session that was built under Source-Matching; the current session stays gapless and bit-honest.
     *
     * TA3 (semantics): Preserves CII-0 "Wide as the session's own policy (H7's policyClassifiedUnder)":
     *   a scan-time Wide beside a live SM session is ineligible.
     */
    @Test
    fun `scan-time Wide beside a live SM session gives NONE, the same facts under Wide are eligible`() {
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.SOURCE_MATCHING))
        assertTrue(eval(FidelityPolicy.WIDE).naturalEligible)
    }

    /**
     * TA1 (what tested): Calls evaluate under WIDE, float, RESERVOIR, L=6, S=0, a next entry id and both
     *   durations known; asserts naturalEligible true, skipEligible false, nextEntryId, both durations,
     *   the output rate and L carried unchanged.
     *
     * TA2 (user-observable): A Wide listener with a crossfade length and a known next track is offered
     *   the crossfade into that very next track.
     *
     * TA3 (semantics): Preserves CII-0's eligibility list and "The config" contents (L, next entry id,
     *   declared frames, eligibility facts).
     */
    @Test
    fun `Wide float RESERVOIR L positive with both durations gives natural true and carries the pair`() {
        val c = eval(FidelityPolicy.WIDE)
        assertTrue(c.naturalEligible)
        assertFalse(c.skipEligible)
        assertEquals(entryId, c.nextEntryId)
        assertEquals(9_000_000L, c.nextDurationFrames)
        assertEquals(10_000_000L, c.outgoingDurationFrames)
        assertEquals(rate, c.outputRateHz)
        assertEquals(6, c.transitionSeconds)
        assertEquals(0, c.skipSeconds)
    }

    /**
     * TA1 (what tested): Calls evaluate under Wide with L=6 where (a) the outgoing duration is unknown
     *   (null, and 0), (b) the next duration is unknown (null, and 0), (c) there is no next entry (null
     *   facts), (d) the next entry has a null id; asserts NONE (S=0). With S=2 and dA unknown, the skip
     *   fade survives, natural is false and no next pair is carried.
     *
     * TA2 (user-observable): When the length of either track is not known, the listener gets a clean
     *   gapless join, never a fade whose length would be a guess (and so never a cut-off tail).
     *
     * TA3 (semantics): Preserves F-II-4 (an unknown duration is a seamless cut) and CII-0 "for the
     *   natural fade: a next track, with dA and dB both known".
     */
    @Test
    fun `unknown dA or dB or next gives natural false`() {
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(dA = null)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(dA = 0L)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, n = next(dB = null)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, n = next(dB = 0L)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, n = null))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, n = next(id = null)))
        val c = eval(FidelityPolicy.WIDE, session(s = 2, dA = null))
        assertFalse(c.naturalEligible)
        assertTrue(c.skipEligible)
        assertNull(c.nextEntryId)
        assertNull(c.nextDurationFrames)
    }

    /**
     * TA1 (what tested): Calls evaluate under Wide with L=0, S=2 (next facts fully known, and also with
     *   a next supplier that returns null); asserts skipEligible true, naturalEligible false, no next
     *   pair carried. Then L=6, S=2: both true.
     *
     * TA2 (user-observable): A listener who sets only the skip fade gets a fade on a manual skip and
     *   gapless natural track ends; each slider acts on its own.
     *
     * TA3 (semantics): Preserves F-II-6 and CII-0: "for the skip fade (G2): S > 0, independent of L".
     */
    @Test
    fun `L zero with S positive gives skip true and natural false`() {
        for (n in listOf(next(), null)) {
            val c = eval(FidelityPolicy.WIDE, session(l = 0, s = 2), n)
            assertTrue(c.skipEligible)
            assertFalse(c.naturalEligible)
            assertNull(c.nextEntryId)
            assertEquals(2, c.skipSeconds)
        }
        val both = eval(FidelityPolicy.WIDE, session(l = 6, s = 2))
        assertTrue(both.naturalEligible)
        assertTrue(both.skipEligible)
    }

    /**
     * TA1 (what tested): Calls evaluate under WIDE with L=6, S=3 and (a) reservoirTransport=false (INLINE),
     *   (b) floatPayloadDomain=false (the integer-bypass, DoP and native or modulated DSD payloads are all
     *   non-float), (c) both false; asserts NONE.
     *
     * TA2 (user-observable): On a DAC running the INLINE transport, or when the stream is passed through
     *   as integer or DSD-over-PCM, no crossfade is attempted and playback is exactly today's.
     *
     * TA3 (semantics): Preserves CII-0 "the float domain" and "RESERVOIR, read live" and "Never reached:
     *   DSD (native, DoP, Modulated), INLINE, the byte and DoP T14 branches".
     */
    @Test
    fun `INLINE transport or a non-float payload gives NONE`() {
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(s = 3, reservoir = false)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(s = 3, float = false)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(s = 3, float = false, reservoir = false)))
    }

    /**
     * TA1 (what tested): Calls evaluate under Wide with both sliders 0; with an output rate above 768
     *   kHz; with a DSD512 source; with an unknown (0) source rate; and with a next track whose declared
     *   source is DSD512 (S=0, so only the natural fade is in question); asserts NONE each time. A DSD256
     *   source into 705.6 kHz, a DSD256 source into 768 kHz and a next entry declaring a PCM 384 kHz
     *   source stay eligible.
     *
     * TA2 (user-observable): Sliders at Seamless, or a pair beyond what the engine was measured to
     *   sustain, give today's gapless playback.
     *
     * TA3 (semantics): Preserves CII-0's cost-ceiling term and the admission table's "refused until
     *   CII-6 measures them".
     */
    @Test
    fun `sliders at zero and pairs outside admission give NONE`() {
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(l = 0, s = 0)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(outRate = 768_001)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(kind = PassageSourceKind.DSD, srcRate = 22_579_200)))
        assertSame(PassageConfig.NONE, eval(FidelityPolicy.WIDE, session(srcRate = 0)))
        assertSame(
            PassageConfig.NONE,
            eval(FidelityPolicy.WIDE, n = PassageNextFacts(entryId, 9_000_000L, PassageSourceKind.DSD, 22_579_200)),
        )
        assertTrue(
            eval(FidelityPolicy.WIDE, session(kind = PassageSourceKind.DSD, srcRate = 11_289_600, outRate = 705_600))
                .naturalEligible,
        )
        assertTrue(
            eval(FidelityPolicy.WIDE, session(kind = PassageSourceKind.DSD, srcRate = 11_289_600, outRate = 768_000))
                .naturalEligible,
        )
        assertTrue(
            eval(FidelityPolicy.WIDE, n = PassageNextFacts(entryId, 9_000_000L, PassageSourceKind.PCM, 384_000))
                .naturalEligible,
        )
    }

    /**
     * TA1 (what tested): Calls evaluate with each non-Wide policy (SM, BP, MODULATED_DSD, HERETICAL,
     *   PENITENT, null) and session and next suppliers that THROW and count invocations; asserts NONE is
     *   returned, no exception escapes, and neither supplier was ever invoked. Control: under WIDE the
     *   same throwing supplier IS invoked (so the probe is live) and its exception propagates to the
     *   caller (the bridge's fence is what catches it).
     *
     * TA2 (user-observable): A Bit-Perfect or Source-Matching listener pays nothing and risks nothing
     *   for the Passage: no queue peek, lock or duration read happens on their path, so a fault there
     *   can never interrupt their playback.
     *
     * TA3 (semantics): Preserves CII-0 "The eligibility test reads the policy FIRST, before any queue
     *   peek, lock or duration read" (Juris P2-1) and tc.Th4 hot-path hygiene.
     */
    @Test
    fun `policy is read first - a non-Wide policy never touches the throwing accessors`() {
        for (p in nonWide) {
            var touched = 0
            val c = PassageEligibility.evaluate(
                p,
                { touched++; throw IllegalStateException("L slider touched") },
                { touched++; throw IllegalStateException("S slider touched") },
                { touched++; throw IllegalStateException("session facts touched") },
                { touched++; throw IllegalStateException("queue peek touched") },
            )
            assertSame("policy=$p", PassageConfig.NONE, c)
            assertEquals("policy=$p suppliers must not be invoked", 0, touched)
        }
        var probe = 0
        try {
            PassageEligibility.evaluate(FidelityPolicy.WIDE, { 6 }, { 0 }, { probe++; throw IllegalStateException("x") }, { null })
            org.junit.Assert.fail("Wide must reach the session supplier")
        } catch (_: IllegalStateException) {
            assertEquals(1, probe)
        }
    }

    /**
     * TA1 (what tested): Calls evaluate under Wide with session facts that reject the pair (INLINE, a
     *   non-float payload, L=0 and S=0, an output above the ceiling, an unknown dA) or that make only the
     *   skip fade possible (L=0, S=2), and a next supplier that throws and counts; asserts the next
     *   supplier was never invoked.
     *
     * TA2 (user-observable): The queue is peeked (a lock taken) only when a crossfade is actually
     *   possible; a listener with the sliders at Seamless or a pair that cannot crossfade has no queue
     *   work added to their playback.
     *
     * TA3 (semantics): Preserves CII-0 lazy ordering (policy, then session facts, then the queue peek only
     *   when the natural fade is otherwise possible) and "Every new branch ... inert".
     */
    @Test
    fun `the queue peek is lazy - not invoked unless the natural fade is otherwise possible`() {
        var peeks = 0
        val throwingNext: () -> PassageNextFacts? = { peeks++; throw IllegalStateException("peek") }
        for (s in listOf(
            session(reservoir = false), session(float = false), session(l = 0, s = 0),
            session(outRate = 768_001), session(dA = null), session(l = 0, s = 2),
        )) {
            PassageEligibility.evaluate(FidelityPolicy.WIDE, { s.l }, { s.s }, { s.facts }, throwingNext)
        }
        assertEquals(0, peeks)
    }

    /**
     * TA1 (what tested): Calls evaluate under WIDE with both slider suppliers returning 0 and a session
     *   supplier and a next supplier that throw and count; asserts NONE, that neither the session nor the
     *   next supplier was invoked, and that exactly the two slider reads happened. Control: with L=1 the
     *   session supplier IS invoked.
     *
     * TA2 (user-observable): A default Wide listener (sliders at Seamless) has no diagnostics, sink or
     *   duration read added to their playback at every publish; the crossfade feature costs them nothing.
     *
     * TA3 (semantics): Preserves CII-0 "Wide only, zero regression": the both-sliders-zero test precedes
     *   the session facts, so a default Wide listener pays the policy test and two slider reads only.
     */
    @Test
    fun `Wide with L and S both zero never invokes the session supplier`() {
        var sliderReads = 0
        var sessionReads = 0
        var nextReads = 0
        val c = PassageEligibility.evaluate(
            FidelityPolicy.WIDE,
            { sliderReads++; 0 },
            { sliderReads++; 0 },
            { sessionReads++; throw IllegalStateException("session facts touched") },
            { nextReads++; throw IllegalStateException("queue peek touched") },
        )
        assertSame(PassageConfig.NONE, c)
        assertEquals(2, sliderReads)
        assertEquals(0, sessionReads)
        assertEquals(0, nextReads)
        PassageEligibility.evaluate(FidelityPolicy.WIDE, { 1 }, { 0 }, { sessionReads++; session().facts }, { next() })
        assertEquals(1, sessionReads)
    }
}
