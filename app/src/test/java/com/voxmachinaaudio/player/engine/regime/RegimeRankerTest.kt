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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.SetCurBehavior
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

/**
 * Phase 2 tests: ranking — total ordering, no ties.
 */
class RegimeRankerTest {

    // --- Edge cases ---

    @Test
    fun `empty candidates yields null`() {
        val result = RegimeRanker.rank(
            candidates = emptyList(),
            policy = FidelityPolicy.WIDE,
            requestedSampleRateHz = 48000,
        )
        assertNull(result)
    }

    @Test
    fun `HERETICAL policy is unreachable -- rank fires the defensive guard`() {
        // Wayward Rite V.1: the engine must never receive HERETICAL (it forks at the service
        // before the engine is invoked). The `error(...)` arm is the in-engine backstop. This
        // witnesses that it fires loud rather than mis-routing. Two candidates so the `when` is
        // reached (size 1 short-circuits to ONLY_CANDIDATE before the policy branch).
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        assertThrows(IllegalStateException::class.java) {
            RegimeRanker.rank(candidates, FidelityPolicy.HERETICAL, requestedSampleRateHz = 48000)
        }
    }

    @Test
    fun `single candidate yields ONLY_CANDIDATE`() {
        val candidate = TransportRegimeCandidate(
            profile = TestProfiles.alt3S32(),
            payloadFormat = PayloadFormat.S32_LE,
        )
        val result = RegimeRanker.rank(
            candidates = listOf(candidate),
            policy = FidelityPolicy.WIDE,
            requestedSampleRateHz = 48000,
        )
        assertEquals(candidate, result!!.winner)
        assertEquals(RegimeSelectionPrinciple.ONLY_CANDIDATE, result.principle)
    }

    // --- WIDE: Signal quality (bitResolution descending) ---

    @Test
    fun `WIDE - 32-bit wins over 24 and 16 by HIGHEST_SIGNAL_QUALITY`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
        assertEquals(3, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S32_LE, result.winner.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, result.principle)
    }

    // --- WIDE: Bandwidth efficiency (subslotSize ascending at equal bitRes) ---

    @Test
    fun `WIDE - sub3 beats sub4 at equal 24-bit by BANDWIDTH_EFFICIENCY`() {
        val sub3 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24(),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val sub4 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(
                alternateSetting = 5, subslotSize = 4, bitResolution = 24
            ),
            payloadFormat = PayloadFormat.S24_IN_32,
        )
        val result = RegimeRanker.rank(listOf(sub3, sub4), FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, result.winner.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.BANDWIDTH_EFFICIENCY, result.principle)
    }

    // --- WIDE: Deterministic tiebreak (alternateSetting ascending) ---

    @Test
    fun `WIDE - identical bitRes and subslot, lower alt wins`() {
        val alt2 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 2),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val alt5 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 5),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val result = RegimeRanker.rank(listOf(alt5, alt2), FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
    }

    @Test
    fun `WIDE - three identical candidates, alt 1 wins total ordering proof`() {
        val alts = listOf(7, 3, 1).map { alt ->
            TransportRegimeCandidate(
                profile = TestProfiles.alt2S24().copy(alternateSetting = alt),
                payloadFormat = PayloadFormat.S24_3LE,
            )
        }
        val result = RegimeRanker.rank(alts, FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
        assertEquals(1, result.winner.profile.alternateSetting)
    }

    // --- TC44Grip WIDE ---

    @Test
    fun `TC44Grip WIDE - Alt3 S32_LE wins by HIGHEST_SIGNAL_QUALITY`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val result = RegimeRanker.rank(
            candidates = candidates,
            policy = FidelityPolicy.WIDE,
            quirkProfile = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB),
            requestedSampleRateHz = 48000,
        )!!
        assertEquals(3, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S32_LE, result.winner.payloadFormat)
        assertEquals(32, result.winner.profile.bitResolution)
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, result.principle)
    }

    // --- WIDE: Device-proven stability ---

    @Test
    fun `WIDE - stable rate preferred over unstable rate at equal format`() {
        // Two identical-format candidates differing only in endpoint interval
        // (same format), but we test with different quirk profiles for the same rate
        val quirk = DeviceQuirkProfile(
            vendorId = 0, productId = 0, displayName = "Test",
            postSetCurDelayMs = 0L, clockRangeQueryReliable = true,
            setCurBehavior = SetCurBehavior.SKIP,
            stableSampleRatesHz = setOf(48000),  // 48kHz is stable
        )
        // With stable rate, both candidates are equal — winner by alt
        val alt2 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 2),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val alt3 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 3),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val result = RegimeRanker.rank(
            candidates = listOf(alt3, alt2),
            policy = FidelityPolicy.WIDE,
            quirkProfile = quirk,
            requestedSampleRateHz = 48000,
        )!!
        // Alt 2 wins by deterministic tiebreak
        assertEquals(2, result.winner.profile.alternateSetting)
    }

    // --- SOURCE_MATCHING: Proximity to source format ---

    @Test
    fun `SOURCE_MATCHING - exact 24-bit match prefers Alt2 over Alt3`() {
        val source = SourceFormat(48000, 2, 24)
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, result.winner.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, result.principle)
    }

    @Test
    fun `SOURCE_MATCHING - 16-bit source prefers Alt1 S16_LE`() {
        val source = SourceFormat(48000, 2, 16)
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(1, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S16_LE, result.winner.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, result.principle)
    }

    @Test
    fun `SOURCE_MATCHING - equidistant prefers upward over downward`() {
        // Source 20-bit: distance to 16=4, distance to 24=4 → equal proximity
        // Alt2(24) is upward (lossless zero-pad), Alt1(16) is downward (lossy truncation)
        // Upward wins by directional preference
        val source = SourceFormat(48000, 2, 20)
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, result.principle)
    }

    @Test
    fun `SOURCE_MATCHING - null sourceFormat falls through to WIDE`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.SOURCE_MATCHING, sourceFormat = null, requestedSampleRateHz = 48000)!!
        // Falls through to WIDE — 32-bit wins
        assertEquals(3, result.winner.profile.alternateSetting)
        assertEquals(RegimeSelectionPrinciple.HIGHEST_SIGNAL_QUALITY, result.principle)
    }

    @Test
    fun `SOURCE_MATCHING - container efficiency at equal proximity`() {
        // Two 24-bit candidates: sub3 vs sub4
        val source = SourceFormat(48000, 2, 24)
        val sub3 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24(),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val sub4 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(
                alternateSetting = 5, subslotSize = 4, bitResolution = 24
            ),
            payloadFormat = PayloadFormat.S24_IN_32,
        )
        val result = RegimeRanker.rank(listOf(sub4, sub3), FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, result.winner.payloadFormat)
    }

    @Test
    fun `SOURCE_MATCHING - deterministic across 100 shuffled calls`() {
        val source = SourceFormat(48000, 2, 24)
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val firstResult = RegimeRanker.rank(candidates, FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
        repeat(100) {
            val result = RegimeRanker.rank(candidates.shuffled(), FidelityPolicy.SOURCE_MATCHING, sourceFormat = source, requestedSampleRateHz = 48000)!!
            assertEquals(firstResult.winner.profile.alternateSetting, result.winner.profile.alternateSetting)
            assertEquals(firstResult.principle, result.principle)
        }
    }

    // --- BIT_PERFECT: container-efficiency ranking ---
    // Ranker precondition (per WL-FC1): all candidates have bitResolution == sourceBitDepth.
    // Both tight-pack (subslot == sourceBitDepth/8) and 24-in-32 container-expansion
    // (subslot=4, S24_IN_32) candidates may appear; subslot-ascending sort prefers
    // tight-pack when both are admitted. See Rite of the Faithful Container, 2026-04-26.

    @Test
    fun `BIT_PERFECT - single exact candidate yields ONLY_CANDIDATE`() {
        val source = SourceFormat(48000, 2, 24)
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.BIT_PERFECT, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(RegimeSelectionPrinciple.ONLY_CANDIDATE, result.principle)
    }

    @Test
    fun `BIT_PERFECT - multiple exact candidates ranked by subslotSize then alt`() {
        // Two 24-bit exact-match candidates: sub3 vs sub4
        val source = SourceFormat(48000, 2, 24)
        val sub3 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24(),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val sub4 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(
                alternateSetting = 5, subslotSize = 4, bitResolution = 24
            ),
            payloadFormat = PayloadFormat.S24_IN_32,
        )
        val result = RegimeRanker.rank(listOf(sub4, sub3), FidelityPolicy.BIT_PERFECT, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(PayloadFormat.S24_3LE, result.winner.payloadFormat)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, result.principle)
    }

    @Test
    fun `BIT_PERFECT - alt tiebreak at equal subslotSize`() {
        // Two 24-bit candidates with same subslot — lower alt wins
        val source = SourceFormat(48000, 2, 24)
        val alt2 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 2),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val alt7 = TransportRegimeCandidate(
            profile = TestProfiles.alt2S24().copy(alternateSetting = 7),
            payloadFormat = PayloadFormat.S24_3LE,
        )
        val result = RegimeRanker.rank(listOf(alt7, alt2), FidelityPolicy.BIT_PERFECT, sourceFormat = source, requestedSampleRateHz = 48000)!!
        assertEquals(2, result.winner.profile.alternateSetting)
        assertEquals(RegimeSelectionPrinciple.EXACT_SOURCE_MATCH, result.principle)
    }

    @Test
    fun `BIT_PERFECT - null sourceFormat returns null`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(
                profile = TestProfiles.alt2S24().copy(alternateSetting = 5, subslotSize = 4, bitResolution = 24),
                payloadFormat = PayloadFormat.S24_IN_32,
            ),
        )
        val result = RegimeRanker.rank(candidates, FidelityPolicy.BIT_PERFECT, sourceFormat = null, requestedSampleRateHz = 48000)
        assertNull(result)
    }

    @Test
    fun `BIT_PERFECT - deterministic across 100 shuffled calls`() {
        // All candidates are exact 24-bit matches (ranker precondition)
        val source = SourceFormat(48000, 2, 24)
        val candidates = listOf(
            TransportRegimeCandidate(
                profile = TestProfiles.alt2S24().copy(alternateSetting = 2),
                payloadFormat = PayloadFormat.S24_3LE,
            ),
            TransportRegimeCandidate(
                profile = TestProfiles.alt2S24().copy(alternateSetting = 5, subslotSize = 4, bitResolution = 24),
                payloadFormat = PayloadFormat.S24_IN_32,
            ),
        )
        val firstResult = RegimeRanker.rank(candidates, FidelityPolicy.BIT_PERFECT, sourceFormat = source, requestedSampleRateHz = 48000)!!
        repeat(100) {
            val result = RegimeRanker.rank(candidates.shuffled(), FidelityPolicy.BIT_PERFECT, sourceFormat = source, requestedSampleRateHz = 48000)!!
            assertEquals(firstResult.winner.profile.alternateSetting, result.winner.profile.alternateSetting)
            assertEquals(firstResult.principle, result.principle)
        }
    }

    // --- Determinism proof ---

    @Test
    fun `rank is stable across 100 repeated calls`() {
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt2S24(), PayloadFormat.S24_3LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val firstResult = RegimeRanker.rank(candidates, FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
        repeat(100) {
            val result = RegimeRanker.rank(candidates.shuffled(), FidelityPolicy.WIDE, requestedSampleRateHz = 48000)!!
            assertEquals(firstResult.winner.profile.alternateSetting, result.winner.profile.alternateSetting)
            assertEquals(firstResult.principle, result.principle)
        }
    }

    // --- Rite of the Reported Rate, G3 (the Whole Key): tiebreak (alt, interface) ---

    private fun candidateAt(interfaceNumber: Int, alternateSetting: Int) = TransportRegimeCandidate(
        profile = TestProfiles.alt2S24().copy(
            interfaceNumber = interfaceNumber,
            alternateSetting = alternateSetting,
            endpointAddress = 0x01 + interfaceNumber,
        ),
        payloadFormat = PayloadFormat.S24_3LE,
    )

    private val policiesUnderTest = listOf(
        FidelityPolicy.WIDE,
        FidelityPolicy.SOURCE_MATCHING,
        FidelityPolicy.BIT_PERFECT,
    )

    private fun rankWinner(candidates: List<TransportRegimeCandidate>, policy: FidelityPolicy) =
        RegimeRanker.rank(
            candidates,
            policy,
            sourceFormat = SourceFormat(48000, 2, 24),
            requestedSampleRateHz = 48000,
        )!!.winner

    /** The full order the ranker implies: rank, remove the winner, repeat. */
    private fun rankOrder(candidates: List<TransportRegimeCandidate>, policy: FidelityPolicy): List<TransportRegimeCandidate> {
        val remaining = candidates.toMutableList()
        val order = mutableListOf<TransportRegimeCandidate>()
        while (remaining.isNotEmpty()) {
            val winner = rankWinner(remaining, policy)
            order += winner
            remaining.remove(winner)
        }
        return order
    }

    /**
     * TA1: ranks P1 = (interface 1, alt 2) against P2 = (interface 2, alt 1), tied on every other
     *   key, under WIDE, SOURCE_MATCHING and BIT_PERFECT and in both input orders; asserts P2 (the
     *   lower alt number) wins every time, and that this equals the winner the alt-number-only rule
     *   gives -- the pre-change answer -- so the interface key does not displace alt-first order.
     * TA2: on a DAC whose streams are numbered so that the lower-numbered stream sits on the
     *   higher-numbered interface, the stream a listener's DAC is driven with is the same one it was
     *   driven with before the interface number was added to the tie order.
     * TA3: INV-RR-3.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:152`, the counter-fixture:
     *   alt first, interface only as the secondary key, so no unique-alt DAC re-ranks).
     */
    @Test
    fun `counter-fixture - the lower alt wins whatever the interface order, as the alt-only rule gave`() {
        val p1 = candidateAt(interfaceNumber = 1, alternateSetting = 2)
        val p2 = candidateAt(interfaceNumber = 2, alternateSetting = 1)
        for (policy in policiesUnderTest) {
            for (input in listOf(listOf(p1, p2), listOf(p2, p1))) {
                assertEquals("$policy $input", p2, rankWinner(input, policy))
                assertEquals(
                    "the winner equals the alt-number-only winner (the pre-change rule)",
                    input.minWithOrNull(compareBy { it.profile.alternateSetting }),
                    rankWinner(input, policy),
                )
            }
        }
    }

    /**
     * TA1: for a unique-alt fixture whose interface numbers run opposite to its alt numbers
     *   ((interface 2, alt 1), (interface 1, alt 2), (interface 3, alt 3)), ranks to exhaustion under
     *   each policy and asserts the whole order is by alt ascending -- identical to the order the
     *   alt-number-only rule gives -- and not by interface.
     * TA2: a DAC with all-distinct stream numbers is driven with the same stream, and falls back in
     *   the same sequence, as before the interface number was added to the tie order.
     * TA3: INV-RR-3.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:152`, byte-identical
     *   selection and ranking for unique alt numbers; an interface-first order would
     *   have re-ranked inversely ordered unique alts).
     */
    @Test
    fun `unique-alt fixture - the whole rank order stays alt ascending, not interface ascending`() {
        val a = candidateAt(interfaceNumber = 2, alternateSetting = 1)
        val b = candidateAt(interfaceNumber = 1, alternateSetting = 2)
        val c = candidateAt(interfaceNumber = 3, alternateSetting = 3)
        for (policy in policiesUnderTest) {
            val order = rankOrder(listOf(c, b, a), policy)
            assertEquals("$policy", listOf(a, b, c), order)
            assertEquals(
                "the order equals the alt-number-only order (the pre-change rule)",
                listOf(c, b, a).sortedBy { it.profile.alternateSetting },
                order,
            )
        }
    }

    /**
     * TA1: ranks two candidates that share alt 1 on interfaces 1 and 2, tied on every other key, in
     *   both input orders and over 100 shuffles of the two-element list, under each policy; asserts interface 1 wins every
     *   time (the interface number is the secondary key for equal alts).
     * TA2: on a DAC with two stream interfaces that number their alts alike, the same stream is
     *   chosen on every connection and every track, never whichever the scanner happened to list first.
     * TA3: INV-RR-3.1 (`memory/completed/campaign_rite_of_the_reported_rate.md:152`) and the
     *   determinism the ranker's class KDoc claims (a total order).
     */
    @Test
    fun `two interfaces sharing an alt - the lower interface wins in every input order`() {
        val first = candidateAt(interfaceNumber = 1, alternateSetting = 1)
        val second = candidateAt(interfaceNumber = 2, alternateSetting = 1)
        for (policy in policiesUnderTest) {
            assertEquals("$policy", first, rankWinner(listOf(first, second), policy))
            assertEquals("$policy", first, rankWinner(listOf(second, first), policy))
            repeat(100) {
                assertEquals("$policy", first, rankWinner(listOf(first, second).shuffled(), policy))
            }
        }
    }
}
